package com.robusttick.mixin;

import com.robusttick.ClientTickBarrier;
import com.robusttick.ClientTickDiagnostics;
import com.robusttick.RobustTick;
import net.minecraft.client.Minecraft;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Couples the client tick loop to the robust-tick loop.
 *
 * <p>Four pieces:
 *
 * <ul>
 *   <li>the client publishes whether it is paused, once per frame and once per
 *       tick, so the server can cancel a round instead of waiting for a tick
 *       that a paused client will never produce;</li>
 *   <li>a client tick may only start when the server has opened a round it has
 *       not served yet;</li>
 *   <li>before that tick runs, and repeatedly while it waits, the client applies
 *       its pending packets and deferred tasks; after the end-of-tick marker is
 *       seen it drains once more, so the tick cannot start with part of the
 *       round still queued;</li>
 *   <li>the tick is counted when it returns, which is the signal the server's
 *       barrier waits for.</li>
 * </ul>
 *
 * <p>The number of client ticks per frame is decided by {@code DeltaTrackerMixin},
 * which forces the vanilla loop to ten ticks; this class no longer runs extra
 * ticks before the frame. Nothing here caps the rate: the loop runs as fast as
 * the work allows, and every admitted tick waits for the server, so a fast client
 * can never outrun it.
 *
 * <p>The barrier is skipped only when robust mode is off: then the tick runs
 * normally and is counted as unpaired for diagnostics. While robust mode is on
 * and the client is in a world, a tick that cannot be paired is cancelled rather
 * than allowed to run: the world is paused, frozen, unloading, or the wait ended
 * without an admitted round. This keeps Flashback from recording a client tick
 * that has no server tick behind it.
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
	 * Counts the frame before its ticks run. The frame count is diagnostic only;
	 * the tick count is forced by {@code DeltaTrackerMixin}, so the ratio the log
	 * shows is the ticks-per-frame the loop actually achieved.
	 */
	@Inject(method = "runTick", at = @At("HEAD"))
	private void robusttick$beginFrame(boolean renderLevel, CallbackInfo callback) {
		ClientTickDiagnostics.onFrame();
		robusttick$publishClientState((Minecraft) (Object) this);
	}

	/**
	 * Publishes the pause state again after the frame has applied it.
	 *
	 * <p>The game assigns its pause flag at the very end of {@code runTick}, after
	 * the ticks and the render. That assignment is what a paused client observes
	 * on its next frame, so the server has to learn about it here; a publish only
	 * at the start of a tick would never run, because a paused client produces no
	 * ticks at all.
	 */
	@Inject(method = "runTick", at = @At("RETURN"))
	private void robusttick$endFrame(boolean renderLevel, CallbackInfo callback) {
		robusttick$publishClientState((Minecraft) (Object) this);
	}

	@Inject(method = "tick", at = @At("HEAD"), cancellable = true)
	private void robusttick$awaitTurn(CallbackInfo callback) {
		Minecraft minecraft = (Minecraft) (Object) this;
		robusttick$publishClientState(minecraft);
		ClientTickBarrier.beginTurn();

		if (!ClientTickBarrier.isActive()) {
			// Robust mode is off; this is a normal vanilla client tick.
			ClientTickDiagnostics.onTick();
			return;
		}
		if (!robusttick$pairedWithServer(minecraft)) {
			// The world is paused, frozen, unloading or otherwise not opening
			// rounds. Do not run an unpaired tick: Flashback would record it and
			// the next paired tick would have to catch up with two server ticks.
			callback.cancel();
			return;
		}

		ClientTickBarrier.awaitTurn(
				() -> robusttick$pairedWithServer(minecraft),
				() -> robusttick$applyPendingWork(minecraft));

		if (ClientTickBarrier.isActive() && !ClientTickBarrier.hasAdmittedTurn()) {
			// The wait ended without a round (pause, freeze, cancellation or a mode
			// switch). Running the tick now would be unpaired; skip it instead.
			callback.cancel();
			return;
		}
		ClientTickDiagnostics.onTick();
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
	 * Records whether this client is in a state where it will not tick. The server
	 * thread reads the flag while it waits for a round, so the value must be
	 * published from the client thread wherever the game may enter or leave pause.
	 */
	@Unique
	private static void robusttick$publishClientState(Minecraft minecraft) {
		if (!ClientTickBarrier.isActive()) {
			return;
		}
		ClientTickBarrier.setClientSidePaused(minecraft.isPaused() || RobustTick.isClientPaused());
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
