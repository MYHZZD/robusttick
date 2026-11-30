package com.robusttick;

import com.robusttick.mixin.BlockableEventLoopAccessor;
import com.robusttick.mixin.PlayerChunkSenderAccessor;
import com.robusttick.mixin.ServerCommonPacketListenerAccessor;
import com.robusttick.mixin.ServerTickRateManagerAccessor;
import com.robusttick.mixin.ThreadedLevelLightEngineAccessor;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.SectionPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerTickRateManager;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.DistanceManager;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.ThreadedLevelLightEngine;
import net.minecraft.server.network.PlayerChunkSender;
import net.minecraft.util.Util;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.border.WorldBorder;

import java.util.Locale;
import java.util.concurrent.locks.LockSupport;

/**
 * Controls the persistent robust-tick mode.
 *
 * <p>The mode turns one server tick and one client tick into a gear pair, and it
 * defines "one server tick" as everything the game would change between two
 * observations:
 *
 * <ol>
 *   <li>the vanilla tick runs, with the per-tick time budget disabled so that
 *       budgeted maintenance (chunk unloading, eager saves, POI work) is not
 *       skipped;</li>
 *   <li>all deferred work the tick started is drained to quiescence: chunk
 *       reads, generation and parsing, light initialisation and updates, entity
 *       loading, POI updates and the main-thread chunk queues. Quiescence is
 *       checked against the actual state, not against a queue counter: every
 *       chunk in every player's view ring must be present, and every chunk in
 *       the simulation ring must have reached the entity-ticking state, which is
 *       the only state in which its entities exist and are ticked;</li>
 *   <li>the terrain the client still lacks is streamed to it, and the barrier
 *       waits until the client has acknowledged every batch, so "the client has
 *       the chunk" is a fact rather than an assumption. The client acknowledges
 *       while it waits for its turn, so this does not need extra client ticks;</li>
 *   <li>the connections are flushed, so everything the tick and the drain
 *       produced is on its way before the client is asked to tick;</li>
 *   <li>one round of {@link ClientTickBarrier} is opened and the server waits for
 *       the client tick that serves it. The client applies its pending packets
 *       before that tick, so the client state the server waits for includes
 *       everything sent in step 4.</li>
 * </ol>
 *
 * <p>The loop has no rate limit of its own and imposes none: vanilla's fixed
 * inter-tick wait is removed (an unlimited sprint), nothing is added in its place,
 * and the next tick starts as soon as the client has served this one. The pace is
 * therefore exactly "as fast as the tick, its deferred work, the terrain transfer
 * and the client round trip allow", and a machine that cannot keep up simply takes
 * longer per pair, which dilates the world instead of replaying as a burst. The
 * configured tick rate is left untouched; the rate the loop actually reaches is the
 * one {@link #status(CommandSourceStack)} reports and the one a replay must use.
 *
 * <p>No timeout ever lets the loop continue unpaired. When the client does not
 * answer within {@link #CLIENT_WAIT_TIMEOUT_NANOS}, or the preparation phase does
 * not reach quiescence within {@link #PREPARE_TIMEOUT_NANOS}, the mode switches
 * itself off, reports the outstanding condition and lets the game run normally.
 * That is the only failure mode, and it is visible in the log and in chat.
 */
public final class RobustTick {
	/**
	 * Upper bound for one preparation phase (draining deferred work and streaming
	 * terrain to the client). It exists so that a genuinely stuck chunk load ends
	 * in a visible mode switch-off instead of a silent freeze; a world that
	 * legitimately needs longer than this will report what it was waiting for.
	 */
	private static final long PREPARE_TIMEOUT_NANOS = 60_000_000_000L;

	/**
	 * Upper bound for waiting on the client to serve an opened round. The client
	 * cannot serve a round while it is paused, disconnected or deadlocked, so this
	 * wait must be bounded; on expiry the mode switches off instead of letting the
	 * server continue without its client.
	 */
	private static final long CLIENT_WAIT_TIMEOUT_NANOS = 10_000_000_000L;

	/** How often a long preparation phase reports what it is waiting for. */
	private static final long REPORT_INTERVAL_NANOS = 10_000_000_000L;

	/** Park slice used while pumping queues, so worker threads can run. */
	private static final long PARK_NANOS = 1_000_000L;

	/**
	 * Sprint budget installed while the mode is on.
	 *
	 * <p>A sprint is vanilla's own mechanism for removing the fixed inter-tick
	 * wait: while it is armed, {@code runServer} sets the period to zero and does
	 * not wait, so the next tick starts as soon as the tick and the barrier are
	 * done. It changes nothing about what a tick does - every loop iteration still
	 * calls the vanilla tick exactly once. It is not a speed target either: the
	 * barrier, not the budget, decides when the next tick may start.
	 */
	private static final long TICK_BUDGET = Integer.MAX_VALUE;

	/** Re-arm once the remaining budget falls below this many ticks. */
	private static final long REARM_THRESHOLD = 1_000_000L;

	/** Supplier that removes vanilla's per-tick time budget for maintenance. */
	private static final java.util.function.BooleanSupplier ALWAYS_TRUE = () -> true;

	private static final String ENABLED_FALLBACK =
			"Robust tick enabled: one server tick and one client tick now alternate one-for-one, every tick "
					+ "waits for all deferred work and for the client to receive and apply the terrain it "
					+ "needs, and the loop runs as fast as that allows.";
	private static final String DISABLED_FALLBACK =
			"Robust tick disabled: the client tick is no longer coupled to the server tick.";
	private static final String NOT_ENABLED_FALLBACK = "Robust tick is not enabled.";
	private static final String STATUS_FALLBACK =
			"Robust tick: %s server ticks, %s completed client ticks, %s cancelled rounds, %s unpaired "
					+ "client ticks in %s s, i.e. %s ticks per second.";
	private static final String MISMATCH_FALLBACK =
			"Robust tick: %s rounds have no completed client tick and %s client ticks were not admitted; "
					+ "the recording is not a clean one-to-one sequence.";
	private static final String STATUS_PHASES_FALLBACK =
			"Robust tick per round: deferred work %s ms, terrain %s ms, flush %s ms, client wait %s ms.";
	private static final String ABORTED_FALLBACK =
			"Robust tick switched itself off: %s";

	private static volatile boolean enabled;
	private static volatile MinecraftServer server;

	/**
	 * True while tracked entities must be synchronised every tick instead of on
	 * their entity type's update interval. Kept in sync with {@link #enabled} and
	 * read by the {@code ServerEntity} mixin.
	 */
	private static volatile boolean preciseEntitySync;

	/** Reason for the last self-inflicted switch-off, waiting to be reported. */
	private static volatile String abortReason;

	/** True while an abort still has to be reported on the server thread. */
	private static volatile boolean abortReportPending;

	/**
	 * Cumulative nanoseconds spent in each phase of the barrier since the mode was
	 * enabled, and the baseline of the current one-second throughput window. Plain
	 * fields: only the server thread touches them.
	 */
	private static long drainNanos;
	private static long streamNanos;
	private static long flushNanos;
	private static long clientWaitNanos;
	private static long reportStartNanos;
	private static long reportStartRounds;
	private static long reportStartGameTime;
	private static int reportStartTickCount;

	private RobustTick() {
	}

	/** True when this exact server instance is in robust mode. */
	public static boolean isEnabled(MinecraftServer candidate) {
		return enabled && candidate == server;
	}

	/** True while entity movement must be synchronised once per tick. */
	public static boolean isPreciseEntitySync() {
		return preciseEntitySync;
	}

	/**
	 * True while the integrated server has deliberately stopped advancing the
	 * world. The client tick driver must not force extra ticks in that state, or
	 * Flashback would record client frames that have no server tick behind them.
	 */
	public static boolean isClientPaused() {
		MinecraftServer current = server;
		return current != null && (current.isPaused() || current.tickRateManager().isFrozen());
	}

	/** Records the active server and, if the mode is on, couples the client loop to it. */
	public static void attach(MinecraftServer newServer) {
		server = newServer;
		if (enabled) {
			ClientTickBarrier.setActive(true);
			arm(newServer);
		}
	}

	/** Clears per-server state when that server stops. */
	public static void detach(MinecraftServer stoppingServer) {
		if (server == stoppingServer) {
			server = null;
			enabled = false;
			preciseEntitySync = false;
			abortReason = null;
			abortReportPending = false;
			ClientTickBarrier.setActive(false);
		}
	}

	/** Applies a command request. Returns the Brigadier result code. */
	public static int setEnabled(CommandSourceStack source, boolean value) {
		MinecraftServer target = source.getServer();
		boolean wasEnabled = enabled && server == target;

		if (value) {
			enabled = true;
			preciseEntitySync = true;
			server = target;
			drainNanos = 0L;
			streamNanos = 0L;
			flushNanos = 0L;
			clientWaitNanos = 0L;
			reportStartNanos = 0L;
			reportStartRounds = 0L;
			reportStartGameTime = 0L;
			reportStartTickCount = 0;

			// From this point the client may not start a tick on its own timer, the
			// server may not start the next tick before the client served this one,
			// and vanilla's fixed inter-tick wait is removed so the loop runs as fast
			// as the work allows.
			ClientTickBarrier.setActive(true);
			boolean sprintArmed = arm(target);

			source.sendSuccess(() -> Component.translatableWithFallback(
					"robusttick.command.enabled", ENABLED_FALLBACK), true);
			RobustTickMod.LOGGER.info(
					"Robust tick enabled by {} (sprint armed={}, sprinting={}, configured tick rate={})",
					source.getTextName(), sprintArmed, target.tickRateManager().isSprinting(),
					target.tickRateManager().tickrate());
		} else {
			if (!wasEnabled) {
				source.sendSuccess(() -> Component.translatableWithFallback(
						"robusttick.command.not_enabled", NOT_ENABLED_FALLBACK), true);
				return 1;
			}

			enabled = false;
			preciseEntitySync = false;
			ClientTickBarrier.setActive(false);
			// Removing the sprint restores vanilla's own pacing.
			disarm(target);
			source.sendSuccess(() -> Component.translatableWithFallback(
					"robusttick.command.disabled", DISABLED_FALLBACK), true);
			RobustTickMod.LOGGER.info("Robust tick disabled by {}", source.getTextName());
		}

		return 1;
	}

	/**
	 * Reports how many server ticks were admitted and how many client ticks served
	 * one, since the mode was switched on.
	 *
	 * <p>This is the direct check that the pairing holds: both counters are
	 * incremented exactly once per tick by the two sides of the handshake, so equal
	 * counts mean every recorded frame contains exactly one server tick, and the
	 * quotient is the rate a replay has to use to reproduce real time.
	 */
	public static int status(CommandSourceStack source) {
		if (!isEnabled(source.getServer())) {
			source.sendFailure(Component.translatableWithFallback(
					"robusttick.command.status_not_enabled", NOT_ENABLED_FALLBACK));
			return 0;
		}

		long serverTicks = ClientTickBarrier.admittedRounds();
		long clientTicks = ClientTickBarrier.completedTicks();
		long cancelledTicks = ClientTickBarrier.cancelledRounds();
		long unpaired = ClientTickBarrier.unpairedTicks();
		long millis = ClientTickBarrier.millisecondsSinceActivation();
		double seconds = millis / 1000.0D;
		String rate = seconds > 0.05D
				? String.format(Locale.ROOT, "%.1f", serverTicks / seconds)
				: "?";

		source.sendSuccess(() -> Component.translatableWithFallback(
				"robusttick.command.status", STATUS_FALLBACK,
				Long.toString(serverTicks),
				Long.toString(clientTicks),
				Long.toString(cancelledTicks),
				Long.toString(unpaired),
				String.format(Locale.ROOT, "%.1f", seconds),
				rate), false);

		if (serverTicks != clientTicks + cancelledTicks || unpaired > 0L) {
			source.sendSuccess(() -> Component.translatableWithFallback(
					"robusttick.command.status_mismatch", MISMATCH_FALLBACK,
					Long.toString(Math.abs(serverTicks - clientTicks - cancelledTicks)),
					Long.toString(unpaired)), false);
		}

		// Where the time of one round goes. This is what turns "the loop is slower
		// than expected" into a concrete bottleneck instead of a guess.
		if (serverTicks > 0L) {
			String perRoundDrain = format(drainNanos / 1.0E6D / serverTicks);
			String perRoundStream = format(streamNanos / 1.0E6D / serverTicks);
			String perRoundFlush = format(flushNanos / 1.0E6D / serverTicks);
			String perRoundWait = format(clientWaitNanos / 1.0E6D / serverTicks);
			source.sendSuccess(() -> Component.translatableWithFallback(
					"robusttick.command.status_phases", STATUS_PHASES_FALLBACK,
					perRoundDrain, perRoundStream, perRoundFlush, perRoundWait), false);
		}

		return 1;
	}

	/**
	 * Runs once per server tick, after the tick and before the vanilla loop starts
	 * waiting for the next scheduled tick.
	 *
	 * <p>Returning from this method is the only way the loop can start the next
	 * tick, so everything here is part of "the tick" as far as the client and the
	 * recording are concerned.
	 */
	public static void awaitTickCompletion(MinecraftServer tickingServer) {
		reportAbortIfPending(tickingServer);

		if (!isEnabled(tickingServer)) {
			return;
		}
		if (!tickingServer.isRunning() || tickingServer.isPaused()) {
			// Pausing stops both sides: no rounds are opened and the client's pairing
			// check fails on its own, so the game does not tick at all while paused
			// and resumes on the next round after unpausing.
			return;
		}
		if (tickingServer.tickRateManager().isFrozen()) {
			// Frozen ticks do not advance the world; waiting for chunk work here
			// would only delay /tick step.
			return;
		}

		long phaseStart = Util.getNanos();
		drainDeferredWork(tickingServer);
		long phaseDrain = Util.getNanos();
		if (!isEnabled(tickingServer)) {
			return;
		}
		drainNanos += phaseDrain - phaseStart;

		if (hasIntegratedClient(tickingServer)) {
			streamTerrainToClient(tickingServer);
			long phaseStream = Util.getNanos();
			streamNanos += phaseStream - phaseDrain;
			if (!isEnabled(tickingServer)) {
				return;
			}

			flushConnections(tickingServer);
			long phaseFlush = Util.getNanos();
			flushNanos += phaseFlush - phaseStream;

			awaitClientTick(tickingServer);
			clientWaitNanos += Util.getNanos() - phaseFlush;
		}

		reportThroughputIfDue(tickingServer);
	}

	/**
	 * Writes one diagnostic line per second: how fast the loop is actually running
	 * and where the time of one round goes.
	 *
	 * <p>This exists because the loop's rate is an outcome, not a setting: when the
	 * observed world speed does not match expectations, the only way to tell a slow
	 * phase from a stalled handshake is the per-phase breakdown. The counters are
	 * plain fields because everything here runs on the server thread.
	 */
	private static void reportThroughputIfDue(MinecraftServer tickingServer) {
		long now = Util.getNanos();
		ServerLevel overworld = tickingServer.overworld();
		if (reportStartNanos == 0L) {
			reportStartNanos = now;
			reportStartRounds = ClientTickBarrier.admittedRounds();
			reportStartGameTime = overworld == null ? 0L : overworld.getGameTime();
			reportStartTickCount = tickingServer.getTickCount();
			return;
		}
		if (now - reportStartNanos < REPORT_INTERVAL_NANOS) {
			return;
		}

		long rounds = ClientTickBarrier.admittedRounds() - reportStartRounds;
		long gameTicks = (overworld == null ? 0L : overworld.getGameTime()) - reportStartGameTime;
		long serverTicks = tickingServer.getTickCount() - reportStartTickCount;
		double seconds = (now - reportStartNanos) / 1_000_000_000.0D;
		long perRoundDrain = rounds > 0 ? drainNanos / rounds : 0L;
		long perRoundStream = rounds > 0 ? streamNanos / rounds : 0L;
		long perRoundFlush = rounds > 0 ? flushNanos / rounds : 0L;
		long perRoundWait = rounds > 0 ? clientWaitNanos / rounds : 0L;

		RobustTickMod.LOGGER.info(
				"Robust tick: {} rounds/s, {} client ticks/s, {} world ticks/s, {} server ticks/s; per round: "
						+ "drain {} ms, terrain {} ms, flush {} ms, client wait {} ms",
				format(rounds / seconds),
				format((ClientTickBarrier.completedTicks()) / Math.max(seconds, 1.0E-9D)),
				format(gameTicks / seconds),
				format(serverTicks / seconds),
				format(perRoundDrain / 1.0E6D),
				format(perRoundStream / 1.0E6D),
				format(perRoundFlush / 1.0E6D),
				format(perRoundWait / 1.0E6D));

		reportStartNanos = now;
		reportStartRounds = ClientTickBarrier.admittedRounds();
		reportStartGameTime = overworld == null ? 0L : overworld.getGameTime();
		reportStartTickCount = tickingServer.getTickCount();
	}

	/** Formats a number with two decimals, independent of the default locale. */
	private static String format(double value) {
		return String.format(Locale.ROOT, "%.2f", value);
	}

	/**
	 * Drains the deferred work the tick started until nothing is outstanding, then
	 * verifies the result against the actual world state.
	 *
	 * <p>The verification is deliberately state-based. A view chunk is ready only
	 * when {@link ChunkMap#getChunkToSend(long)} returns it: that future completes
	 * after the chunk has been read, generated, parsed, lit and prepared for the
	 * client, unlike a ticket-level check which becomes true while generation is
	 * still running. A simulation chunk is ready only when
	 * {@link ServerLevel#areEntitiesActuallyLoadedAndTicking(ChunkPos)} is true,
	 * which requires both the entity section to be ticking and its entities to be
	 * loaded. Queue counters alone would miss work that is still in flight on a
	 * worker thread.
	 *
	 * <p>The view ring is the set the server sends to that player. Which chunks of
	 * that ring vanilla ticks entities in is read from
	 * {@link DistanceManager#inEntityTickingRange(long)} per chunk instead of
	 * being guessed from a measured radius: a guessed radius that is too small
	 * would silently skip entity work, and one that is too large would wait
	 * forever at the border between simulation and view distance.
	 */
	private static void drainDeferredWork(MinecraftServer tickingServer) {
		long deadline = Util.getNanos() + PREPARE_TIMEOUT_NANOS;
		long nextReport = Util.getNanos() + REPORT_INTERVAL_NANOS;

		String outstanding;
		while ((outstanding = describeOutstandingWork(tickingServer)) != null) {
			pump(tickingServer);
			long now = Util.getNanos();
			if (now > deadline) {
				abort("the server could not finish preparing a tick: " + outstanding);
				return;
			}
			if (now > nextReport) {
				nextReport = now + REPORT_INTERVAL_NANOS;
				RobustTickMod.LOGGER.info("Robust tick still waiting for {}", outstanding);
			}
		}
	}

	/**
	 * Describes the first piece of deferred work that is still outstanding, or
	 * {@code null} when the tick is complete.
	 *
	 * <p>The order matters only for the message: the queue and the rings are all
	 * checked, and any single outstanding item keeps the loop waiting.
	 */
	private static String describeOutstandingWork(MinecraftServer tickingServer) {
		int viewDistance = tickingServer.getPlayerList().getViewDistance();
		int simulationDistance = tickingServer.getPlayerList().getSimulationDistance();

		for (ServerLevel level : tickingServer.getAllLevels()) {
			ServerChunkCache chunkSource = level.getChunkSource();
			if (chunkSource.getPendingTasksCount() > 0) {
				return "pending main-thread chunk tasks in " + level.dimension().identifier();
			}

			// hasLightWork only covers the light engine's own queues; the threaded
			// engine keeps a separate task list and a scheduled flag for work that is
			// about to run on its executor.
			ThreadedLevelLightEngine lightEngine = chunkSource.getLightEngine();
			if (lightEngine.hasLightWork() || hasPendingLightTasks(lightEngine)) {
				return "pending light work in " + level.dimension().identifier();
			}

			if (chunkSource.getPoiManager().hasWork()) {
				return "pending point-of-interest work in " + level.dimension().identifier();
			}

			ChunkMap chunkMap = chunkSource.chunkMap;
			DistanceManager distanceManager = chunkMap.getDistanceManager();
			WorldBorder border = level.getWorldBorder();
			for (ServerPlayer player : level.players()) {
				// Same radius the server uses to decide what this player can see.
				int view = Math.min(viewDistance, Math.max(2, player.requestedViewDistance()));
				int centerX = SectionPos.blockToSectionCoord(player.getBlockX());
				int centerZ = SectionPos.blockToSectionCoord(player.getBlockZ());
				int scan = Math.max(view, simulationDistance);

				for (int dx = -scan; dx <= scan; dx++) {
					for (int dz = -scan; dz <= scan; dz++) {
						int chunkX = centerX + dx;
						int chunkZ = centerZ + dz;
						if (!border.isWithinBounds(chunkX * 16.0 + 8.0, chunkZ * 16.0 + 8.0)) {
							continue;
						}

						long chunkKey = packChunkPos(chunkX, chunkZ);
						if (Math.abs(dx) <= view && Math.abs(dz) <= view
								&& chunkMap.getChunkToSend(chunkKey) == null) {
							return "chunk " + chunkX + ", " + chunkZ + " not ready to send to "
									+ player.getScoreboardName() + " in "
									+ level.dimension().identifier();
						}

						// Only chunks vanilla itself grants entity-ticking status are
						// required to have their entities loaded; the outer view ring is
						// intentionally not in this set.
						if (distanceManager.inEntityTickingRange(chunkKey)
								&& !level.areEntitiesActuallyLoadedAndTicking(
										new ChunkPos(chunkX, chunkZ))) {
							return "entity-ticking chunk " + chunkX + ", " + chunkZ + " of "
									+ player.getScoreboardName() + " in "
									+ level.dimension().identifier();
						}
					}
				}
			}
		}
		return null;
	}

	/**
	 * True while the threaded light engine has queued or scheduled work.
	 *
	 * <p>{@code LevelLightEngine.hasLightWork()} only reflects the light propagation
	 * queues. {@code ThreadedLevelLightEngine} moves work into its own {@code
	 * lightTasks} list and an executor; those tasks are not visible through
	 * {@code hasLightWork()} and must be waited for separately.
	 */
	private static boolean hasPendingLightTasks(ThreadedLevelLightEngine lightEngine) {
		if (lightEngine instanceof ThreadedLevelLightEngineAccessor accessor) {
			return accessor.robusttick$scheduled().get()
					|| !accessor.robusttick$lightTasks().isEmpty();
		}
		return false;
	}

	/**
	 * Streams terrain until the client has acknowledged everything the server
	 * wants it to have.
	 *
	 * <p>The condition is per player and has two halves: no chunk of the view ring
	 * may still be queued for sending, and no batch may be unacknowledged. A batch
	 * is acknowledged by the client after it has applied it, so the second half is
	 * what turns "sent" into "the client has it".
	 *
	 * <p>While this waits, {@link #pump} processes the acknowledgements, and the
	 * parked client applies the batches and sends new acknowledgements, so the loop
	 * converges without needing extra client ticks.
	 */
	private static void streamTerrainToClient(MinecraftServer tickingServer) {
		long deadline = Util.getNanos() + PREPARE_TIMEOUT_NANOS;
		long nextReport = Util.getNanos() + REPORT_INTERVAL_NANOS;

		while (true) {
			boolean incomplete = false;
			for (ServerLevel level : tickingServer.getAllLevels()) {
				for (ServerPlayer player : level.players()) {
					PlayerChunkSender sender = player.connection.chunkSender;
					if (!(sender instanceof PlayerChunkSenderAccessor accessor)
							|| !accessor.robusttick$isMemoryConnection()) {
						continue;
					}
					if (!chunksInFlight(accessor, sender, player)) {
						continue;
					}
					incomplete = true;
					sender.sendNextChunks(player);
				}
			}
			if (!incomplete) {
				return;
			}

			pump(tickingServer);
			long now = Util.getNanos();
			if (now > deadline) {
				abort("the terrain the client needs could not be transferred within "
						+ (PREPARE_TIMEOUT_NANOS / 1_000_000_000L) + " s");
				return;
			}
			if (now > nextReport) {
				nextReport = now + REPORT_INTERVAL_NANOS;
				RobustTickMod.LOGGER.info("Robust tick still transferring terrain to the client");
			}
		}
	}

	/**
	 * True while the client is missing terrain the server has not finished handing
	 * over: a batch is still unacknowledged, or a chunk of the view ring is queued
	 * for sending.
	 */
	private static boolean chunksInFlight(PlayerChunkSenderAccessor accessor, PlayerChunkSender sender,
			ServerPlayer player) {
		if (accessor.robusttick$unacknowledgedBatches() > 0) {
			return true;
		}

		int view = Math.min(player.level().getServer().getPlayerList().getViewDistance(),
				Math.max(2, player.requestedViewDistance()));
		int centerX = SectionPos.blockToSectionCoord(player.getBlockX());
		int centerZ = SectionPos.blockToSectionCoord(player.getBlockZ());
		WorldBorder border = player.level().getWorldBorder();

		for (int dx = -view; dx <= view; dx++) {
			for (int dz = -view; dz <= view; dz++) {
				int chunkX = centerX + dx;
				int chunkZ = centerZ + dz;
				if (!border.isWithinBounds(chunkX * 16.0 + 8.0, chunkZ * 16.0 + 8.0)) {
					continue;
				}
				if (sender.isPending(packChunkPos(chunkX, chunkZ))) {
					return true;
				}
			}
		}
		return false;
	}

	/**
	 * Flushes every integrated connection, so the packets produced by the tick and
	 * by the drain are pushed out before the client is admitted.
	 *
	 * <p>On the integrated (memory) connection a send is delivered straight away,
	 * so this is mostly a no-op; it matters for the general case and it makes the
	 * "everything is on its way before the round opens" invariant explicit.
	 */
	private static void flushConnections(MinecraftServer tickingServer) {
		for (ServerLevel level : tickingServer.getAllLevels()) {
			for (ServerPlayer player : level.players()) {
				PlayerChunkSender sender = player.connection.chunkSender;
				if (sender instanceof PlayerChunkSenderAccessor accessor
						&& accessor.robusttick$isMemoryConnection()) {
					((ServerCommonPacketListenerAccessor) player.connection)
							.robusttick$connection().flushChannel();
				}
			}
		}
	}

	/**
	 * Opens one round and waits for the client tick that serves it.
	 *
	 * <p>The round is opened after everything has been sent, so the client cannot
	 * take a round that belongs to packets it has not received. On expiry the mode
	 * switches off: continuing would mean ticking the server without its client,
	 * which is exactly what the mode exists to prevent.
	 */
	private static void awaitClientTick(MinecraftServer tickingServer) {
		ClientTickBarrier.Round round = ClientTickBarrier.openRound();
		long deadline = Util.getNanos() + CLIENT_WAIT_TIMEOUT_NANOS;

		while (!ClientTickBarrier.isRoundSatisfied(round)) {
			// Pausing, stopping or switching the mode off happens on another thread.
			// If the round is still OPEN it can be cancelled; if a client tick has
			// already CLAIMED it, the server must let that tick finish because it is
			// already running. Either way the counter is never rewound.
			if (!isEnabled(tickingServer) || !tickingServer.isRunning() || tickingServer.isPaused()) {
				if (ClientTickBarrier.cancelRound(round)) {
					return;
				}
			}
			pump(tickingServer);
			if (Util.getNanos() > deadline) {
				ClientTickBarrier.cancelRound(round);
				abort("the client did not complete a tick within "
						+ (CLIENT_WAIT_TIMEOUT_NANOS / 1_000_000_000L) + " s");
				return;
			}
		}
	}

	/**
	 * Lets both sides make progress while the barrier waits: network packets in
	 * both directions (including the client's batch acknowledgements and the
	 * position packets it sends back), the server's deferred task queue, the
	 * per-level chunk task queues, one POI batch (the normal tick only runs POI
	 * work once, so leaving it to the next tick would deadlock the barrier), and a
	 * short park so the worker threads get CPU time.
	 */
	private static void pump(MinecraftServer tickingServer) {
		tickingServer.packetProcessor().processQueuedPackets();
		((BlockableEventLoopAccessor) (Object) tickingServer).robusttick$runAllTasks();
		for (ServerLevel level : tickingServer.getAllLevels()) {
			ServerChunkCache chunkSource = level.getChunkSource();
			while (chunkSource.pollTask()) {
				// Drain every queued chunk/light maintenance task.
			}
			// Light tasks live on a separate executor; ask the engine to schedule
			// them and let the park below give that executor a chance to run.
			chunkSource.getLightEngine().tryScheduleUpdate();
			chunkSource.getPoiManager().tick(ALWAYS_TRUE);
		}
		LockSupport.parkNanos(PARK_NANOS);
	}

	/** True when at least one player is the integrated server's client. */
	private static boolean hasIntegratedClient(MinecraftServer tickingServer) {
		for (ServerLevel level : tickingServer.getAllLevels()) {
			for (ServerPlayer player : level.players()) {
				PlayerChunkSender sender = player.connection.chunkSender;
				if (sender instanceof PlayerChunkSenderAccessor accessor
						&& accessor.robusttick$isMemoryConnection()) {
					return true;
				}
			}
		}
		return false;
	}

	/**
	 * Switches the mode off after a failed wait.
	 *
	 * <p>Called from the server thread (or from a client thread that shares this
	 * JVM in single-player, which is why the flags are volatile). The server thread
	 * turns the pending reason into a chat message the next time the barrier runs,
	 * so no server state is touched from the client thread.
	 */
	static void abort(String reason) {
		if (!enabled) {
			return;
		}
		enabled = false;
		preciseEntitySync = false;
		ClientTickBarrier.setActive(false);
		abortReason = reason;
		abortReportPending = true;
		RobustTickMod.LOGGER.error("Robust tick switched itself off: {}", reason);
	}

	/**
	 * Reports a pending switch-off to the players. Runs on the server thread at the
	 * start of the barrier, before the mode check, so the message is delivered even
	 * though the mode is already off.
	 */
	private static void reportAbortIfPending(MinecraftServer tickingServer) {
		if (!abortReportPending) {
			return;
		}
		abortReportPending = false;
		String reason = abortReason;
		abortReason = null;
		if (reason == null) {
			return;
		}
		// The mode is off now, so vanilla's pacing has to come back.
		disarm(tickingServer);
		tickingServer.getPlayerList().broadcastSystemMessage(
				Component.translatableWithFallback("robusttick.command.aborted", ABORTED_FALLBACK, reason),
				false);
	}

	/**
	 * Called once per server tick by the Carpet hook, immediately before the world
	 * is ticked. It only keeps the sprint budget topped up; the pacing is decided by
	 * {@link #awaitTickCompletion}.
	 */
	public static void onServerTick(MinecraftServer tickingServer) {
		if (!isEnabled(tickingServer)) {
			return;
		}

		ServerTickRateManager rateManager = tickingServer.tickRateManager();
		if (rateManager instanceof ServerTickRateManagerAccessor accessor
				&& rateManager.isSprinting()
				&& accessor.robusttick$getRemainingSprintTicks() >= REARM_THRESHOLD) {
			return;
		}
		arm(tickingServer);
	}

	/**
	 * Arms an unlimited sprint so vanilla does not insert its fixed inter-tick
	 * wait. The flag does not change what a tick does - every loop iteration still
	 * calls the vanilla tick once - and it is not a speed target: the barrier is
	 * what decides when the next tick may start, so the loop runs as fast as the
	 * tick, its deferred work and the client round trip allow, and no faster.
	 *
	 * <p>If the tick rate manager does not expose the sprint fields the mode still
	 * works, but at vanilla's pacing; that is reported as an error so it cannot go
	 * unnoticed.
	 */
	private static boolean arm(MinecraftServer target) {
		ServerTickRateManager rateManager = target.tickRateManager();
		if (!(rateManager instanceof ServerTickRateManagerAccessor accessor)) {
			RobustTickMod.LOGGER.error(
					"Robust tick could not arm the sprint budget; the loop keeps vanilla's tick rate");
			return false;
		}

		accessor.robusttick$setScheduledSprintTicks(TICK_BUDGET);
		accessor.robusttick$setRemainingSprintTicks(TICK_BUDGET);
		target.onTickRateChanged();
		return true;
	}

	/**
	 * Stops the sprint without letting vanilla report a completed sprint, so the
	 * configured tick-rate schedule resumes on the next loop iteration.
	 */
	private static void disarm(MinecraftServer target) {
		ServerTickRateManager rateManager = target.tickRateManager();
		if (rateManager instanceof ServerTickRateManagerAccessor accessor) {
			accessor.robusttick$setScheduledSprintTicks(0L);
			accessor.robusttick$setRemainingSprintTicks(0L);
		}
		target.onTickRateChanged();
	}

	/**
	 * Packs a chunk coordinate the way the chunk sender keys its pending set.
	 *
	 * <p>Written out instead of using the vanilla helper because that helper is
	 * named differently in the two target versions ({@code ChunkPos.pack} in 26.3,
	 * {@code ChunkPos.asLong} in 1.21.11) while the layout is the same in both: x in
	 * the low 32 bits, z in the high 32 bits, each treated as unsigned.
	 */
	private static long packChunkPos(int chunkX, int chunkZ) {
		return (chunkX & 0xFFFFFFFFL) | ((chunkZ & 0xFFFFFFFFL) << 32);
	}
}
