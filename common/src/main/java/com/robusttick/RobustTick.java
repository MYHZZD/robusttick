package com.robusttick;

import com.robusttick.mixin.BlockableEventLoopAccessor;
import com.robusttick.mixin.ChunkMapAccessor;
import com.robusttick.mixin.PacketProcessorAccessor;
import com.robusttick.mixin.PlayerChunkSenderAccessor;
import com.robusttick.mixin.ServerChunkCacheAccessor;
import com.robusttick.mixin.ServerCommonPacketListenerAccessor;
import com.robusttick.mixin.ServerLevelAccessor;
import com.robusttick.mixin.ServerTickRateManagerAccessor;
import com.robusttick.mixin.ThreadedLevelLightEngineAccessor;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.SectionPos;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket;
import net.minecraft.network.protocol.common.ServerboundKeepAlivePacket;
import net.minecraft.network.protocol.common.custom.DiscardedPayload;
import net.minecraft.network.protocol.game.ClientboundRotateHeadPacket;
import net.minecraft.network.protocol.game.ClientboundTeleportEntityPacket;
import net.minecraft.network.protocol.game.ServerboundChunkBatchReceivedPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerTickRateManager;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.DistanceManager;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.ThreadedLevelLightEngine;
import net.minecraft.server.network.PlayerChunkSender;
import net.minecraft.util.Mth;
import net.minecraft.util.Util;
import net.minecraft.util.profiling.Profiler;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.PositionMoveRotation;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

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
 *   <li>player chunk tracking is refreshed, then all deferred work the tick
 *       started is drained to quiescence: chunk reads, generation and parsing,
 *       light initialisation and updates, entity loading, POI updates and the
 *       main-thread chunk queues. Quiescence is checked against the actual state,
 *       not against a queue counter: every chunk in every player's view ring must
 *       be present, and every chunk that was already loaded and entity-ticking
 *       when this tick started must have its entities loaded and ticking. A chunk
 *       that only enters the simulation ring during this tick belongs to the next
 *       tick and is not waited for;</li>
 *   <li>every chunk write scheduled by the tick is awaited, and the terrain the
 *       client still lacks is streamed to it until every batch is acknowledged.
 *       Draining, writing and streaming can each start new work, so they repeat
 *       until a complete pass starts nothing new;</li>
 *   <li>only then is the end-of-tick state synchronised: every tracked non-player
 *       entity once, so position, metadata, passengers and equipment all describe
 *       the same end-of-tick state, the block and block-entity changes queued by
 *       entity ticks are broadcast, and the absolute state packet is sent. The
 *       sync happens after the fixed point so entities and blocks created by the
 *       drain are included in this tick rather than the next one;</li>
 *   <li>the connections are flushed, the end-of-tick marker is sent and flushed,
 *       and one round of {@link ClientTickBarrier} is opened. The server waits,
 *       without touching packets or tasks, for the client tick that serves it.
 *       The client applies the round's packets (including a second drain after
 *       the marker) before that tick, so the state the server waits for includes
 *       everything sent in the previous step. The server releases the next tick
 *       only after the client tick has returned and the recorder has sampled
 *       it.</li>
 * </ol>
 *
 * <p>The loop has no rate limit of its own: the client runs ten ticks per
 * rendered frame (see {@code DeltaTrackerMixin}), every one of them waits for a
 * server round, and the server waits for each of them. The pace is therefore
 * exactly "as fast as the tick, its deferred work, the chunk writes, the terrain
 * transfer and the client round trip allow"; a machine that cannot keep up simply
 * takes longer per pair, which dilates the world instead of replaying as a burst.
 * The configured tick rate is left untouched.
 *
 * <p>Pausing or freezing stops both sides without ending the mode. The client
 * publishes its pause state from the end of the frame, and the server cancels a
 * round that is still open instead of waiting for a tick that will never come;
 * while the game is stopped the sprint budget is disarmed so a long pause does
 * not spin the CPU. {@code /tick step} is refused while the mode is on, because
 * a step would advance the server without a client tick.
 *
 * <p>No timeout ever lets the loop continue unpaired. When the client does not
 * answer within {@link #CLIENT_WAIT_TIMEOUT_NANOS}, the preparation phase does
 * not reach quiescence within {@link #PREPARE_TIMEOUT_NANOS}, or the chunk writes
 * do not finish within {@link #CHUNK_WRITE_TIMEOUT_NANOS}, the mode switches
 * itself off, reports the outstanding condition and lets the game run normally.
 * All three bounds are five minutes: a production scene can make one tick take
 * seconds, and a slow but progressing tick must not be treated as a deadlock.
 */
public final class RobustTick {
	/**
	 * Upper bound for one preparation phase (draining deferred work and streaming
	 * terrain to the client). It exists so that a genuinely stuck chunk load ends
	 * in a visible mode switch-off instead of a silent freeze; a world that
	 * legitimately needs longer than this will report what it was waiting for.
	 */
	private static final long PREPARE_TIMEOUT_NANOS = 300_000_000_000L;

	/**
	 * Upper bound for waiting on the chunk writes scheduled by a tick. Region
	 * writes are slower than the rest of the tick and a busy disk can legitimately
	 * stall, so this wait has its own bound; all three waits use the same
	 * five-minute bound so a slow but progressing production scene is not aborted
	 * by an arbitrary per-phase difference.
	 */
	private static final long CHUNK_WRITE_TIMEOUT_NANOS = 300_000_000_000L;

	/**
	 * Upper bound for waiting on the client to serve an opened round. The client
	 * cannot serve a round while it is paused, disconnected or deadlocked, so this
	 * wait must be bounded; on expiry the mode switches off instead of letting the
	 * server continue without its client. Large scenes can make one client tick
	 * take seconds, so the same five-minute bound is used here as well.
	 */
	private static final long CLIENT_WAIT_TIMEOUT_NANOS = 300_000_000_000L;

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
	private static final BooleanSupplier ALWAYS_TRUE = () -> true;

	private static final String ENABLED_FALLBACK =
			"Robust tick enabled: one server tick and one client tick now alternate one-for-one, the client "
					+ "runs ten ticks per frame, every tick waits for all deferred work, chunk writes and for the "
					+ "client to apply the tick's packets before its own tick. The loop runs as fast as that allows.";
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
			"Robust tick per round: entity sync %s ms, deferred work %s ms, chunk writes %s ms, terrain "
					+ "%s ms, flush %s ms, client wait %s ms.";
	private static final String STATUS_CLIENT_FALLBACK =
			"Robust tick client: waited %s ms for rounds and spent %s ms applying packets since activation.";
	private static final String ABORTED_FALLBACK =
			"Robust tick switched itself off: %s";

	private static volatile boolean enabled;
	private static volatile MinecraftServer server;

	/**
	 * True while tracked entities must be synchronised at the end of the tick
	 * instead of on the vanilla mid-tick schedule. Kept in sync with
	 * {@link #enabled} and read by the {@code ServerEntity} mixin.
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
	private static long syncNanos;
	private static long drainNanos;
	private static long ioWaitNanos;
	private static long streamNanos;
	private static long flushNanos;
	private static long clientWaitNanos;
	private static long reportStartNanos;
	private static long reportStartRounds;
	private static long reportStartGameTime;
	private static int reportStartTickCount;

	/**
	 * Tracked entities whose vanilla sync was cancelled mid-tick and must run at
	 * the end of this tick. Identity semantics: one entry per {@code ServerEntity}.
	 * Only the server thread touches it.
	 */
	private static final Set<ServerEntityTickEnd> pendingEntityChanges =
			Collections.newSetFromMap(new IdentityHashMap<>());

	/**
	 * Last state sent to the client for each tracked non-player entity, used to
	 * suppress identical absolute packets. Weak keys so an entity removed from the
	 * world cannot keep its snapshot alive; only the server thread touches it.
	 */
	private static final Map<Entity, EntitySnapshot> entitySnapshots = new WeakHashMap<>();

	/**
	 * Gameplay packets that arrived while a barrier wait was pumping the inbound
	 * queue. They are handled at the head of the next server tick, before the
	 * vanilla queue, so their effects stay inside a tick and their arrival order is
	 * preserved. Only the server thread touches this queue.
	 */
	private static final Queue<RobustTickPacketTask> deferredServerPackets =
			new ConcurrentLinkedQueue<>();

	/**
	 * Chunks that were already loaded and entity-ticking when the world tick
	 * started.
	 *
	 * <p>Vanilla may promote a newly visible chunk to entity-ticking during the
	 * tick or while the barrier is draining, and its entity data load then runs on
	 * the entity storage worker. A chunk that was not loaded at the start of the
	 * tick was not ticked by vanilla in this tick, and waiting for its load would
	 * block the barrier on next tick's work - exactly what happened when a player
	 * moved far enough to bring new simulation-distance chunks in. The snapshot is
	 * taken before {@code tickChildren}; the barrier only requires entity loading
	 * for chunks that were already loaded and ticking at that point and are still
	 * entity-ticking when it checks.
	 *
	 * <p>Only the server thread touches this set.
	 */
	private static final LongSet entityTickingAtTickStart = new LongOpenHashSet();

	private RobustTick() {
	}

	/** Last state sent for one entity, plus the one-shot settle packet. */
	private static final class EntitySnapshot {
		private boolean sent;
		private Vec3 position;
		private float yRot;
		private float xRot;
		private float headYaw;
		private Vec3 deltaMovement;
		private boolean onGround;

		/**
		 * True after a changed state was sent, until one more identical teleport has
		 * been sent. The client may still be interpolating towards the last target
		 * when the server value stops changing; one settle packet snaps it to the
		 * final value so the recorded tick is exact on the stopping tick too.
		 */
		private boolean settlePending;
	}

	/** True when this exact server instance is in robust mode. */
	public static boolean isEnabled(MinecraftServer candidate) {
		return enabled && candidate == server;
	}

	/** True while entity movement must be synchronised once per tick, at tick end. */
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
			resetEntitySync();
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
			resetEntitySync();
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
			syncNanos = 0L;
			drainNanos = 0L;
			ioWaitNanos = 0L;
			streamNanos = 0L;
			flushNanos = 0L;
			clientWaitNanos = 0L;
			reportStartNanos = 0L;
			reportStartRounds = 0L;
			reportStartGameTime = 0L;
			reportStartTickCount = 0;
			resetEntitySync();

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
			resetEntitySync();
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
	 * counts mean every recorded frame contains exactly one server tick. The
	 * per-phase timings show where a round's time goes, and the client line shows
	 * how much of that time the client spent waiting versus applying packets.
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

		// Where the time of one round goes. This turns "the loop is slower than
		// expected" into a concrete bottleneck instead of a guess.
		if (serverTicks > 0L) {
			String perRoundSync = format(syncNanos / 1.0E6D / serverTicks);
			String perRoundDrain = format(drainNanos / 1.0E6D / serverTicks);
			String perRoundIo = format(ioWaitNanos / 1.0E6D / serverTicks);
			String perRoundStream = format(streamNanos / 1.0E6D / serverTicks);
			String perRoundFlush = format(flushNanos / 1.0E6D / serverTicks);
			String perRoundWait = format(clientWaitNanos / 1.0E6D / serverTicks);
			source.sendSuccess(() -> Component.translatableWithFallback(
					"robusttick.command.status_phases", STATUS_PHASES_FALLBACK,
					perRoundSync, perRoundDrain, perRoundIo, perRoundStream, perRoundFlush,
					perRoundWait), false);
		}

		source.sendSuccess(() -> Component.translatableWithFallback(
				"robusttick.command.status_client", STATUS_CLIENT_FALLBACK,
				Long.toString(ClientTickBarrier.clientWaitMillis()),
				Long.toString(ClientTickBarrier.clientApplyMillis())), false);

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
		if (isWorldHalted(tickingServer)) {
			// Pausing stops both sides: no rounds are opened, no client ticks are
			// forced, and the next tick after the pause resumes normally.
			clearTickEndChanges();
			disarmIfSprinting(tickingServer);
			return;
		}

		long prepareStart = Util.getNanos();

		// Fixed point: draining deferred work, waiting for chunk writes and
		// streaming terrain each pump the server, and that pump can start new
		// chunk, light, entity or POI work. Repeat until a complete pass starts
		// nothing new, then synchronise and release the client.
		while (true) {
			updateChunkTracking(tickingServer);
			if (!isEnabled(tickingServer) || isWorldHalted(tickingServer)) {
				clearTickEndChanges();
				return;
			}

			long phaseStart = Util.getNanos();
			boolean progressed = drainDeferredWork(tickingServer);
			drainNanos += Util.getNanos() - phaseStart;
			if (!isEnabled(tickingServer) || isWorldHalted(tickingServer)) {
				clearTickEndChanges();
				return;
			}

			phaseStart = Util.getNanos();
			progressed |= waitForChunkWrites(tickingServer);
			ioWaitNanos += Util.getNanos() - phaseStart;
			if (!isEnabled(tickingServer) || isWorldHalted(tickingServer)) {
				clearTickEndChanges();
				return;
			}

			if (hasIntegratedClient(tickingServer)) {
				phaseStart = Util.getNanos();
				progressed |= streamTerrainToClient(tickingServer);
				streamNanos += Util.getNanos() - phaseStart;
				if (!isEnabled(tickingServer) || isWorldHalted(tickingServer)) {
					clearTickEndChanges();
					return;
				}
			}

			if (!progressed) {
				break;
			}
			long now = Util.getNanos();
			if (now - prepareStart > PREPARE_TIMEOUT_NANOS) {
				abort("the server could not finish preparing a tick: "
						+ describeOutstandingWork(tickingServer));
				return;
			}
		}

		long syncStart = Util.getNanos();
		syncTickEnd(tickingServer);
		syncNanos += Util.getNanos() - syncStart;
		if (!isEnabled(tickingServer) || isWorldHalted(tickingServer)) {
			clearTickEndChanges();
			return;
		}

		if (hasIntegratedClient(tickingServer)) {
			long flushStart = Util.getNanos();
			flushConnections(tickingServer);

			// The marker is sent after the first flush, so every packet the tick
			// produced is already queued behind it on the connection. The second
			// flush pushes the marker itself before the round becomes visible.
			long expectedRound = ClientTickBarrier.nextRoundNumber();
			sendTickEndMarkers(tickingServer, expectedRound);
			flushConnections(tickingServer);
			long afterFlush = Util.getNanos();
			flushNanos += afterFlush - flushStart;

			awaitClientTick(tickingServer, expectedRound);
			clientWaitNanos += Util.getNanos() - afterFlush;
		}

		reportThroughputIfDue(tickingServer);
	}

	/**
	 * Runs the parts of player chunk tracking that the barrier needs after a
	 * player moved or was teleported during the tick.
	 *
	 * <p>The vanilla tick updates each player's view while the level tick runs,
	 * but the ticket centre is only moved by {@code ServerChunkCache.move}, which
	 * a command or datapack teleport does not call until the client acknowledges
	 * it. The barrier cannot advance to the next tick, so it moves the tickets to
	 * the current server-side position first, then applies the view update itself
	 * before it checks the view ring.
	 */
	private static void updateChunkTracking(MinecraftServer tickingServer) {
		refreshPlayerChunkTracking(tickingServer);
		for (ServerLevel level : tickingServer.getAllLevels()) {
			((ChunkMapAccessor) level.getChunkSource().chunkMap).robusttick$tick();
		}
	}

	/**
	 * Moves each player's chunk ticket to the player's current section when the
	 * server-side position changed without a movement packet.
	 *
	 * <p>Vanilla updates the ticket only in {@code ServerChunkCache.move}, which
	 * is called from movement packet handling and from the acknowledgement of a
	 * teleport. A command or datapack teleport changes the entity position
	 * immediately but leaves the ticket at the old section until that
	 * acknowledgement arrives. Robust mode defers the acknowledgement, so without
	 * this refresh the barrier would build its ring from the new position while
	 * every ticket still described the old one.
	 *
	 * <p>The section comparison is the same one {@code ChunkMap.move} uses
	 * internally; a player who did not cross a section boundary needs no ticket
	 * change, and calling {@code move} for every player every tick would only
	 * repeat entity-tracking work.
	 */
	private static void refreshPlayerChunkTracking(MinecraftServer tickingServer) {
		for (ServerLevel level : tickingServer.getAllLevels()) {
			ServerChunkCache chunkSource = level.getChunkSource();
			for (ServerPlayer player : level.players()) {
				if (player.isRemoved()) {
					continue;
				}
				SectionPos current = SectionPos.of(player);
				if (current.asLong() != player.getLastSectionPos().asLong()) {
					chunkSource.move(player);
				}
			}
		}
	}

	/**
	 * Records the chunks that are loaded and entity-ticking before the world tick
	 * runs.
	 *
	 * <p>Called from the server's {@code tickChildren} HEAD. The player tickets are
	 * aligned with the server-side positions before the scan, because a teleport
	 * performed since the last movement packet has already changed the position
	 * but not the ticket centre. A chunk that only becomes entity-ticking later
	 * (because the player moved or was teleported, or because the barrier promoted
	 * a ticket) is deliberately not in this set: vanilla did not tick it in this
	 * tick, and its entity load belongs to the next tick. The drain must not wait
	 * for it while holding the client back. Requiring the entities to be loaded at
	 * capture time also excludes a chunk whose entity load was still pending when
	 * the tick started; it was not ticked in this tick either.
	 */
	public static void captureEntityTickingChunks(MinecraftServer tickingServer) {
		entityTickingAtTickStart.clear();
		if (!isEnabled(tickingServer)) {
			return;
		}

		// A teleport performed before this tick (by a command, a datapack function
		// or the previous tick's final movement) may have changed the player's
		// section without moving its ticket. Align the tickets before the world
		// tick so the chunks around the player are the ones that actually tick.
		refreshPlayerChunkTracking(tickingServer);

		int viewDistance = tickingServer.getPlayerList().getViewDistance();
		int simulationDistance = tickingServer.getPlayerList().getSimulationDistance();

		for (ServerLevel level : tickingServer.getAllLevels()) {
			ServerChunkCache chunkSource = level.getChunkSource();
			ChunkMap chunkMap = chunkSource.chunkMap;
			DistanceManager distanceManager = chunkMap.getDistanceManager();
			WorldBorder border = level.getWorldBorder();

			for (ServerPlayer player : level.players()) {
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
						if (distanceManager.inEntityTickingRange(chunkKey)
								&& isActuallyEntityTicking(level, chunkX, chunkZ)
								&& level.areEntitiesActuallyLoadedAndTicking(
										new ChunkPos(chunkX, chunkZ))) {
							entityTickingAtTickStart.add(chunkKey);
						}
					}
				}
			}
		}
	}

	/**
	 * True while the server must not advance the world or wait for a client tick:
	 * paused, frozen, stopping, or the client has published that it cannot tick.
	 */
	private static boolean isWorldHalted(MinecraftServer tickingServer) {
		return !tickingServer.isRunning()
				|| tickingServer.isPaused()
				|| tickingServer.tickRateManager().isFrozen()
				|| ClientTickBarrier.isClientSidePaused();
	}

	/**
	 * Sends everything that must describe the state at the end of this tick.
	 *
	 * <p>Three groups, in order:
	 *
	 * <ol>
	 *   <li>the block and block-entity changes queued by entity ticks, which
	 *       vanilla would otherwise broadcast at the start of the next tick;</li>
	 *   <li>the postponed vanilla sync of every tracked non-player entity
	 *       (relative position, metadata, passengers, equipment, item frames);</li>
	 *   <li>one absolute teleport per tracked non-player entity whose observable
	 *       state changed, so the recorder sees the exact position, rotation,
	 *       velocity and on-ground flag instead of an interpolated or
	 *       tolerance-suppressed value.</li>
	 * </ol>
	 *
	 * <p>The absolute packet is last, so it wins over any relative packet the
	 * deferred sync produced for the same entity in this tick.
	 */
	private static void syncTickEnd(MinecraftServer tickingServer) {
		for (ServerLevel level : tickingServer.getAllLevels()) {
			((ServerChunkCacheAccessor) level.getChunkSource())
					.robusttick$broadcastChangedChunks(Profiler.get());
		}
		flushDeferredEntityChanges();
		for (ServerLevel level : tickingServer.getAllLevels()) {
			sendAbsoluteEntityStates(level);
		}
	}

	/** Runs the vanilla sync that was postponed at its normal mid-tick call site. */
	private static void flushDeferredEntityChanges() {
		if (pendingEntityChanges.isEmpty()) {
			return;
		}
		List<ServerEntityTickEnd> pending = new ArrayList<>(pendingEntityChanges);
		pendingEntityChanges.clear();
		for (ServerEntityTickEnd entity : pending) {
			entity.robusttick$sendDeferredChanges();
		}
	}

	/**
	 * Registers a tracked entity whose vanilla sync must run at the end of the
	 * tick. Called from the {@code ServerEntity} mixin on the server thread.
	 */
	public static void deferServerEntity(ServerEntityTickEnd entity) {
		pendingEntityChanges.add(entity);
	}

	/** Drops postponed syncs that will not be run because the tick is being stopped. */
	private static void clearTickEndChanges() {
		pendingEntityChanges.clear();
	}

	/** Forgets all per-entity sync state, so the next enabled tick sends a full snapshot. */
	private static void resetEntitySync() {
		pendingEntityChanges.clear();
		entitySnapshots.clear();
	}

	/**
	 * Sends the exact end-of-tick state of every non-player, non-display entity
	 * tracked by at least one player in this level.
	 *
	 * <p>Entities outside every player's tracking range are skipped: no client can
	 * observe them, so sending them would only be traffic. Players are skipped by
	 * design: the local player is client-authoritative and remote players keep
	 * vanilla tracking.
	 *
	 * <p>Display entities are excluded from this absolute pass, but they are no
	 * longer excluded from the end-of-tick sync: their vanilla
	 * {@code ServerEntity.sendChanges} call is postponed like every other
	 * non-player entity, so the relative move and metadata packets already describe
	 * the end-of-tick state. Sending an additional absolute teleport would double
	 * the packet count of a scene with thousands of displays, so the deferred
	 * vanilla packet is the only position packet they receive. The client records
	 * its target and applies it before the recorder samples the tick.
	 */
	private static void sendAbsoluteEntityStates(ServerLevel level) {
		ChunkMap chunkMap = level.getChunkSource().chunkMap;
		for (Entity entity : level.getAllEntities()) {
			if (entity instanceof ServerPlayer || entity instanceof Display || entity.isRemoved()
					|| !chunkMap.isTrackedByAnyPlayer(entity)) {
				continue;
			}
			sendAbsoluteState(level, entity);
		}
	}

	/** Sends one entity's absolute state if it changed since the last packet. */
	private static void sendAbsoluteState(ServerLevel level, Entity entity) {
		Vec3 position = entity.position();
		float yRot = entity.getYRot();
		float xRot = entity.getXRot();
		float headYaw = entity.getYHeadRot();
		Vec3 deltaMovement = entity.getDeltaMovement();
		boolean onGround = entity.onGround();

		EntitySnapshot snapshot = entitySnapshots.get(entity);
		if (snapshot == null) {
			snapshot = new EntitySnapshot();
			entitySnapshots.put(entity, snapshot);
		}

		boolean bodyChanged = !snapshot.sent
				|| !position.equals(snapshot.position)
				|| Float.compare(yRot, snapshot.yRot) != 0
				|| Float.compare(xRot, snapshot.xRot) != 0
				|| !deltaMovement.equals(snapshot.deltaMovement)
				|| onGround != snapshot.onGround;
		boolean headChanged = !snapshot.sent || Float.compare(headYaw, snapshot.headYaw) != 0;

		if (bodyChanged || snapshot.settlePending) {
			level.getChunkSource().sendToTrackingPlayers(entity,
					ClientboundTeleportEntityPacket.teleport(
							entity.getId(),
							new PositionMoveRotation(position, deltaMovement, yRot, xRot),
							Set.of(), onGround));
			snapshot.settlePending = bodyChanged;
		}
		if (headChanged) {
			level.getChunkSource().sendToTrackingPlayers(entity,
					new ClientboundRotateHeadPacket(entity, Mth.packDegrees(headYaw)));
		}

		snapshot.sent = true;
		snapshot.position = position;
		snapshot.yRot = yRot;
		snapshot.xRot = xRot;
		snapshot.headYaw = headYaw;
		snapshot.deltaMovement = deltaMovement;
		snapshot.onGround = onGround;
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
		long perRoundSync = rounds > 0 ? syncNanos / rounds : 0L;
		long perRoundDrain = rounds > 0 ? drainNanos / rounds : 0L;
		long perRoundIo = rounds > 0 ? ioWaitNanos / rounds : 0L;
		long perRoundStream = rounds > 0 ? streamNanos / rounds : 0L;
		long perRoundFlush = rounds > 0 ? flushNanos / rounds : 0L;
		long perRoundWait = rounds > 0 ? clientWaitNanos / rounds : 0L;

		RobustTickMod.LOGGER.info(
				"Robust tick: {} rounds/s, {} client ticks/s, {} world ticks/s, {} server ticks/s; per round: "
						+ "sync {} ms, drain {} ms, writes {} ms, terrain {} ms, flush {} ms, client wait {} ms",
				format(rounds / seconds),
				format((ClientTickBarrier.completedTicks()) / Math.max(seconds, 1.0E-9D)),
				format(gameTicks / seconds),
				format(serverTicks / seconds),
				format(perRoundSync / 1.0E6D),
				format(perRoundDrain / 1.0E6D),
				format(perRoundIo / 1.0E6D),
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
	 * <p>The view ring is the set the server sends to that player. Entity work is
	 * required only for chunks that were already entity-ticking when the world tick
	 * started ({@link #captureEntityTickingChunks}); a chunk promoted by a player
	 * moving into new terrain during the tick belongs to the next tick, so waiting
	 * for its entity load would freeze the barrier at the simulation-distance
	 * border. The {@link DistanceManager#inEntityTickingRange(long)} and
	 * entity-manager checks still guard against a chunk that left the ticking state
	 * while the barrier was draining.
	 *
	 * @return true if this call pumped the server at least once, so the caller can
	 *         run another fixed-point pass and catch work started by the pump
	 */
	private static boolean drainDeferredWork(MinecraftServer tickingServer) {
		long deadline = Util.getNanos() + PREPARE_TIMEOUT_NANOS;
		long nextReport = Util.getNanos() + REPORT_INTERVAL_NANOS;
		boolean worked = false;

		String outstanding;
		while ((outstanding = describeOutstandingWork(tickingServer)) != null) {
			if (isWorldHalted(tickingServer)) {
				return worked;
			}
			pump(tickingServer);
			worked = true;
			if (!isEnabled(tickingServer) || isWorldHalted(tickingServer)) {
				return worked;
			}
			long now = Util.getNanos();
			if (now > deadline) {
				abort("the server could not finish preparing a tick: " + outstanding);
				return worked;
			}
			if (now > nextReport) {
				nextReport = now + REPORT_INTERVAL_NANOS;
				RobustTickMod.LOGGER.info("Robust tick still waiting for {}", outstanding);
			}
		}
		return worked;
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

						// Only chunks that were already entity-ticking before the
						// world tick ran are required to have their entities loaded.
						// A chunk promoted during this tick, or while the barrier is
						// draining, is next tick's work: vanilla did not tick it in
						// this tick either, and waiting for its entity load would
						// deadlock the barrier until the next tick could run.
						if (entityTickingAtTickStart.contains(chunkKey)
								&& distanceManager.inEntityTickingRange(chunkKey)
								&& isActuallyEntityTicking(level, chunkX, chunkZ)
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
	 * True once the level's entity manager has actually promoted this chunk to
	 * ticking. A ticket level alone is not enough: a chunk that was ticketed after
	 * this tick's distance-manager pass has not been ticked by vanilla either, and
	 * its promotion will happen on the next tick.
	 */
	private static boolean isActuallyEntityTicking(ServerLevel level, int chunkX, int chunkZ) {
		return ((ServerLevelAccessor) level).robusttick$entityManager()
				.isTicking(new ChunkPos(chunkX, chunkZ));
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
	 * Waits until no chunk write scheduled by this tick is still in flight.
	 *
	 * <p>Chunk data is written to the region files on worker threads. Waiting for
	 * them makes "the tick is done" include "its data has reached the disk", at the
	 * cost of a slower loop when the disk is busy; a write that never completes ends
	 * in a visible mode switch-off instead of a silent freeze.
	 *
	 * @return true if at least one write was pending and this call pumped the server
	 */
	private static boolean waitForChunkWrites(MinecraftServer tickingServer) {
		long deadline = Util.getNanos() + CHUNK_WRITE_TIMEOUT_NANOS;
		long nextReport = Util.getNanos() + REPORT_INTERVAL_NANOS;
		boolean waited = false;

		while (true) {
			int pending = 0;
			for (ServerLevel level : tickingServer.getAllLevels()) {
				pending += ((ChunkMapAccessor) level.getChunkSource().chunkMap)
						.robusttick$activeChunkWrites().get();
			}
			if (pending == 0) {
				return waited;
			}

			waited = true;
			pump(tickingServer);
			if (!isEnabled(tickingServer) || isWorldHalted(tickingServer)) {
				return waited;
			}

			long now = Util.getNanos();
			if (now > deadline) {
				abort("the server could not finish writing chunks: " + pending
						+ " writes still in flight");
				return waited;
			}
			if (now > nextReport) {
				nextReport = now + REPORT_INTERVAL_NANOS;
				RobustTickMod.LOGGER.info("Robust tick still waiting for {} chunk writes", pending);
			}
		}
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
	 *
	 * @return true if this call sent, pumped or waited at least once, so the
	 *         caller can run another fixed-point pass
	 */
	private static boolean streamTerrainToClient(MinecraftServer tickingServer) {
		long deadline = Util.getNanos() + PREPARE_TIMEOUT_NANOS;
		long nextReport = Util.getNanos() + REPORT_INTERVAL_NANOS;
		boolean worked = false;

		while (true) {
			if (isWorldHalted(tickingServer)) {
				return worked;
			}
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
				return worked;
			}

			worked = true;
			pump(tickingServer);
			if (!isEnabled(tickingServer) || isWorldHalted(tickingServer)) {
				return worked;
			}
			long now = Util.getNanos();
			if (now > deadline) {
				abort("the terrain the client needs could not be transferred within "
						+ (PREPARE_TIMEOUT_NANOS / 1_000_000_000L) + " s");
				return worked;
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
	 * Sends the end-of-tick marker to the integrated client.
	 *
	 * <p>The marker is a custom payload whose path is {@code tick_end/<round>}.
	 * It is deliberately sent only over the memory connection: the 1:1 handshake
	 * is defined for single-player, and sending it to ordinary network clients
	 * would make every one of them wait for a round nobody will serve.
	 */
	private static void sendTickEndMarkers(MinecraftServer tickingServer, long round) {
		Identifier id = Identifier.fromNamespaceAndPath("robusttick", "tick_end/" + round);
		ClientboundCustomPayloadPacket marker =
				new ClientboundCustomPayloadPacket(new DiscardedPayload(id));
		for (ServerLevel level : tickingServer.getAllLevels()) {
			for (ServerPlayer player : level.players()) {
				PlayerChunkSender sender = player.connection.chunkSender;
				if (sender instanceof PlayerChunkSenderAccessor accessor
						&& accessor.robusttick$isMemoryConnection()) {
					player.connection.send(marker);
				}
			}
		}
	}

	/**
	 * Opens one round and waits for the client tick that serves it.
	 *
	 * <p>The wait is deliberately sealed: no packets are processed and no tasks
	 * are run on the server thread while the client tick is in flight, so the
	 * next tick's server work cannot overlap the current client tick. The client
	 * tick itself is signalled through the shared barrier, not through a packet,
	 * so nothing has to be pumped for the handshake to complete.
	 *
	 * <p>The round is opened after everything has been sent, including the
	 * end-of-tick marker whose number is {@code expectedRound}. The client will
	 * not claim the round until it has processed that marker and drained the
	 * packets queued behind it. On timeout the mode switches off: continuing would
	 * mean ticking the server without its client, which is exactly what the mode
	 * exists to prevent.
	 */
	private static void awaitClientTick(MinecraftServer tickingServer, long expectedRound) {
		ClientTickBarrier.Round round = ClientTickBarrier.openRound();
		if (round.number() != expectedRound) {
			abort("internal round sequence mismatch: expected " + expectedRound
					+ " but opened " + round.number());
			return;
		}
		long deadline = Util.getNanos() + CLIENT_WAIT_TIMEOUT_NANOS;

		while (!ClientTickBarrier.isRoundSatisfied(round)) {
			// Pausing, freezing, stopping or switching the mode off happens on other
			// threads. If the round is still OPEN it can be cancelled; if a client
			// tick has already CLAIMED it, the server must let that tick finish
			// because it is already running. Either way the counter is never rewound.
			if (!isEnabled(tickingServer) || isWorldHalted(tickingServer)) {
				if (ClientTickBarrier.cancelRound(round)) {
					return;
				}
			}
			if (Util.getNanos() > deadline) {
				ClientTickBarrier.cancelRound(round);
				abort("the client did not complete a tick within "
						+ (CLIENT_WAIT_TIMEOUT_NANOS / 1_000_000_000L) + " s");
				return;
			}
			LockSupport.parkNanos(PARK_NANOS);
		}
	}

	/**
	 * Lets the server make progress before the client is admitted: barrier-critical
	 * network packets (chunk batch acknowledgements and keepalives), the server's
	 * deferred task queue, the chunk ticket/generation pipeline, the per-level chunk
	 * task queues, pending entity loads and unloads, one POI batch (the normal tick
	 * only runs POI work once, so leaving it to the next tick would deadlock the
	 * barrier), and a short park so the worker threads get CPU time.
	 *
	 * <p>Every other inbound packet is moved to {@link #deferredServerPackets} and
	 * handled at the head of the next tick. That is what keeps movement, attacks,
	 * item use and commands from changing the world between two ticks while the
	 * barrier waits for chunk acknowledgements.
	 *
	 * <p>The distance-manager and entity-manager steps matter when a chunk became
	 * visible during this tick (a player joined, was teleported, or crossed a chunk
	 * border): their promotion and entity loading normally happen in the next
	 * world tick, which the barrier deliberately prevents, so the pump advances
	 * them here instead of waiting for a timeout.
	 *
	 * <p>This is used only while draining deferred work, waiting for chunk writes
	 * and streaming terrain. The wait for the client tick deliberately does not
	 * pump, so no server-side packet or task runs while the client tick is executing.
	 */
	private static void pump(MinecraftServer tickingServer) {
		processBarrierPackets(tickingServer.packetProcessor());
		((BlockableEventLoopAccessor) (Object) tickingServer).robusttick$runAllTasks();
		for (ServerLevel level : tickingServer.getAllLevels()) {
			ServerChunkCache chunkSource = level.getChunkSource();
			((ServerChunkCacheAccessor) chunkSource).robusttick$runDistanceManagerUpdates();
			while (chunkSource.pollTask()) {
				// Drain every queued chunk/light maintenance task.
			}
			((ServerLevelAccessor) level).robusttick$entityManager().tick();
			// Light tasks live on a separate executor; ask the engine to schedule
			// them and let the park below give that executor a chance to run.
			chunkSource.getLightEngine().tryScheduleUpdate();
			chunkSource.getPoiManager().tick(ALWAYS_TRUE);
		}
		LockSupport.parkNanos(PARK_NANOS);
	}

	/**
	 * Handles only the inbound tasks the barrier itself needs, deferring the rest.
	 *
	 * <p>The chunk batch acknowledgement is what turns a sent terrain batch into
	 * "the client has it", so it must be handled while the terrain loop waits. The
	 * keepalive response is also cheap and prevents a long preparation from looking
	 * like a dead connection. Everything else is game input and must wait for a
	 * real tick.
	 */
	private static void processBarrierPackets(net.minecraft.network.PacketProcessor processor) {
		Queue<Object> queue = ((PacketProcessorAccessor) processor).robusttick$queuedPackets();
		List<Object> unrecognised = null;
		Object entry;
		while ((entry = queue.poll()) != null) {
			if (!(entry instanceof RobustTickPacketTask task)) {
				// Should not happen: the mixin on ListenerAndPacket adds the
				// interface. Put it back rather than dropping or mis-handling it.
				if (unrecognised == null) {
					unrecognised = new ArrayList<>();
				}
				unrecognised.add(entry);
				continue;
			}
			if (isBarrierPacket(task.robusttick$packet())) {
				task.robusttick$handle();
			} else {
				deferredServerPackets.add(task);
			}
		}
		if (unrecognised != null) {
			queue.addAll(unrecognised);
		}
	}

	/** True for the two inbound packets the barrier may handle between ticks. */
	private static boolean isBarrierPacket(Packet<?> packet) {
		return packet instanceof ServerboundChunkBatchReceivedPacket
				|| packet instanceof ServerboundKeepAlivePacket;
	}

	/**
	 * Handles gameplay packets that were deferred by the previous barrier wait.
	 *
	 * <p>Called at the head of {@code processPacketsAndTick}, before vanilla drains
	 * the inbound queue, so the deferred packets are applied before packets that
	 * arrived later, and all of them are applied before the world tick.
	 */
	public static void flushDeferredPackets() {
		RobustTickPacketTask task;
		while ((task = deferredServerPackets.poll()) != null) {
			task.robusttick$handle();
		}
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
		clearTickEndChanges();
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
	 *
	 * <p>While the game is paused or frozen the sprint is disarmed, so a long pause
	 * does not run the server loop at full speed for nothing; the next active tick
	 * arms it again.
	 */
	public static void onServerTick(MinecraftServer tickingServer) {
		if (!isEnabled(tickingServer)) {
			return;
		}
		if (isWorldHalted(tickingServer)) {
			disarmIfSprinting(tickingServer);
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

	/** Removes the unlimited sprint while the world is not advancing. */
	private static void disarmIfSprinting(MinecraftServer target) {
		if (target.tickRateManager().isSprinting()) {
			disarm(target);
		}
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
