package com.robusttick.mixin;

import com.robusttick.ClientTickBarrier;
import com.robusttick.ClientTickDiagnostics;
import com.robusttick.RobustTick;
import com.robusttick.RobustTickMod;
import net.minecraft.client.Minecraft;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Couples the client tick loop to the robust-tick loop.
 *
 * <p>Four pieces:
 *
 * <ul>
 *   <li>the client's tick target is lowered to the floor, so it is willing to run
 *       as many ticks per frame as vanilla allows instead of one per configured
 *       period (the companion change in {@code DeltaTrackerMixin} makes the frame
 *       actually ask for that many);</li>
 *   <li>a client tick may only start when the server has opened a round it has
 *       not served yet;</li>
 *   <li>before that tick runs, and repeatedly while it waits, the client applies
 *       its pending packets and deferred tasks. This is what makes "the server
 *       opened a round" mean "the client has processed everything the server sent
 *       for this tick" instead of "the client happens to be due for a tick";</li>
 *   <li>the tick is counted when it returns, which is the signal the server's
 *       barrier waits for.</li>
 * </ul>
 *
 * <p>Nothing here caps the rate: the loop runs as fast as the work allows, and
 * every admitted tick waits for the server, so a fast client can never outrun it.
 *
 * <p>The barrier is skipped whenever the client could not possibly be paired with
 * a tick: no integrated server (multiplayer or a replay server), not in a level,
 * robust mode off, or the server paused/frozen. In those states the tick runs
 * unpaired, which is correct because the world is not advancing on either side.
 *
 * <p>{@code @Mixin} sorts ascending by priority before applying, so a higher
 * number is applied later and its callback runs later at the same injection
 * point. This mixin therefore uses 1100, above Flashback's default 1000: the
 * recorder must finish the current tick before this mod releases the server for
 * the next one, otherwise the next tick's packets can be recorded into the
 * current tick.
 */
@Mixin(value = Minecraft.class, priority = 1100)
public abstract class MinecraftClientMixin {
	/**
	 * Smallest tick target in milliseconds, i.e. the client asks for a tick at most
	 * once per millisecond. This is not a rate limit: vanilla already caps how many
	 * ticks one frame may run, and every tick still waits for a round from the
	 * server, so the loop cannot outrun the work.
	 */
	@Unique
	private static final float ROBUSTTICK_MIN_TARGET_MS = 1.0F;

	/** True once the tick target has been reported, so the log gets one line. */
	@Unique
	private static final AtomicBoolean ROBUSTTICK_TARGET_REPORTED = new AtomicBoolean();

	/**
	 * Ticks this injection runs at the start of every frame, in addition to the up
	 * to ten vanilla runs afterwards. Every one of them waits for a server round,
	 * so the total is bounded by the server, not by this constant.
	 */
	@Unique
	private static final int ROBUSTTICK_TICKS_PER_FRAME = 10;

	/**
	 * Removes the client's tick-rate cap by lowering its tick target to the floor.
	 *
	 * <p>Vanilla derives the target from {@code 1000 / tick rate}, which is exactly
	 * the cap robust mode must not impose: with it the client only offers one tick
	 * every 50 ms at 20 TPS, so the barrier can serve at most 20 rounds per second
	 * no matter how fast the server is.
	 *
	 * <p>The target is deliberately a constant and not a measured period. A measured
	 * period contains the time the server spent waiting for this very client, so
	 * feeding it back as the target makes the loop lock itself at whatever rate it
	 * happened to start at.
	 */
	@Inject(method = "getTickTargetMillis", at = @At("RETURN"), cancellable = true)
	private void robusttick$removeTickRateCap(float defaultMs, CallbackInfoReturnable<Float> callback) {
		Float vanillaTarget = callback.getReturnValue();
		if (!ClientTickBarrier.isActive() || vanillaTarget == null) {
			return;
		}

		ClientTickDiagnostics.onTargetQuery();
		if (ROBUSTTICK_TARGET_REPORTED.compareAndSet(false, true)) {
			RobustTickMod.LOGGER.info(
					"Robust tick: client tick target consulted (default {} ms, vanilla {} ms, using {} ms)",
					defaultMs, vanillaTarget, ROBUSTTICK_MIN_TARGET_MS);
		}

		if (ROBUSTTICK_MIN_TARGET_MS < vanillaTarget) {
			callback.setReturnValue(ROBUSTTICK_MIN_TARGET_MS);
		}
	}

	/**
	 * Runs the frame's shared ticks before vanilla decides how many ticks are due.
	 *
	 * <p>Vanilla asks the delta tracker how many ticks a frame owes and runs at most
	 * that many. That number is derived from the tick target, but it is the single
	 * place that decides the client's whole tick rate, and in practice it kept the
	 * client at one tick per frame regardless of the target. Running the extra ticks
	 * here removes the dependency on that decision entirely.
	 *
	 * <p>This is safe in either direction: every one of these ticks waits in the
	 * barrier for a round the server must open first, so the client cannot outrun the
	 * server, and a slow server simply makes the frame longer instead of accumulating
	 * a backlog.
	 */
	@Inject(method = "runTick", at = @At("HEAD"))
	private void robusttick$runTicksBeforeFrame(boolean renderLevel, CallbackInfo callback) {
		ClientTickDiagnostics.onFrame();
		if (!renderLevel || !ClientTickBarrier.isActive()) {
			return;
		}
		Minecraft minecraft = (Minecraft) (Object) this;
		if (minecraft.level == null || minecraft.getSingleplayerServer() == null) {
			return;
		}
		if (minecraft.isPaused() || RobustTick.isClientPaused()) {
			// Pausing stops both sides. Extra client ticks here would make Flashback
			// record frames without a matching server tick.
			return;
		}
		for (int i = 0; i < ROBUSTTICK_TICKS_PER_FRAME; i++) {
			minecraft.tick();
		}
	}

	@Inject(method = "tick", at = @At("HEAD"))
	private void robusttick$awaitTurn(CallbackInfo callback) {
		ClientTickDiagnostics.onTick();
		ClientTickBarrier.beginTurn();
		Minecraft minecraft = (Minecraft) (Object) this;
		if (!robusttick$pairedWithServer(minecraft)) {
			return;
		}
		ClientTickBarrier.awaitTurn(
				() -> robusttick$pairedWithServer(minecraft),
				() -> robusttick$applyPendingWork(minecraft));
	}

	@Inject(method = "tick", at = @At("RETURN"))
	private void robusttick$completeTurn(CallbackInfo callback) {
		ClientTickBarrier.completeTurn();
	}

	/**
	 * Applies everything the client has already received: packets that were
	 * deferred to the event loop and tasks those packets scheduled.
	 *
	 * <p>This is the same pair of calls that {@code Minecraft.runTick} performs
	 * between frames, on the same thread, so applying them here is not a new kind
	 * of mutation - it only moves the point at which it happens to before the
	 * admitted tick.
	 */
	@Unique
	private static void robusttick$applyPendingWork(Minecraft minecraft) {
		minecraft.packetProcessor().processQueuedPackets();
		((BlockableEventLoopAccessor) (Object) minecraft).robusttick$runAllTasks();
	}

	/**
	 * True when this tick can be paired with a server tick. Kept deliberately
	 * narrow: any state in which the server stops opening rounds (pause, freeze,
	 * world unload, dedicated connection, mode off) must not make the client wait,
	 * because nothing would ever release it.
	 */
	@Unique
	private static boolean robusttick$pairedWithServer(Minecraft minecraft) {
		if (!ClientTickBarrier.isActive() || minecraft.level == null || minecraft.isPaused()) {
			return false;
		}
		MinecraftServer server = minecraft.getSingleplayerServer();
		if (server == null || !server.isRunning() || !RobustTick.isEnabled(server)) {
			return false;
		}
		return !server.isPaused() && !server.tickRateManager().isFrozen();
	}
}
