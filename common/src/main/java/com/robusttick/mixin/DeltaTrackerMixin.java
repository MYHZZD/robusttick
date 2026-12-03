package com.robusttick.mixin;

import com.robusttick.ClientTickBarrier;
import com.robusttick.RobustTick;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Decides how many client ticks one frame runs: exactly ten while robust mode is
 * active, zero while the game is paused or the server is frozen.
 *
 * <p>{@code Minecraft.runTick} asks {@code DeltaTracker} how many ticks are due
 * and runs at most that many. Vanilla derives the number from the configured tick
 * rate (about one tick per frame at 20 TPS and 60 FPS), which is exactly the cap
 * robust mode must not impose. Returning ten here overrides that decision, so the
 * loop is willing to serve ten rounds per frame no matter how little wall time
 * the frame took; the client still cannot outrun the server, because every one of
 * those ticks waits in the barrier for a round the server must open first.
 *
 * <p>The value is a constant and not derived from elapsed time: a measured
 * period contains the time the server spent waiting for this very client, and
 * feeding it back would lock the loop at whatever rate it happened to start at.
 *
 * <p>The injection modifies the returned count only. The bookkeeping inside
 * {@code advanceGameTime} (elapsed time, residual, partial tick) still runs with
 * the vanilla calculation, so live rendering is not given a false tick length.
 */
@Mixin(DeltaTracker.Timer.class)
public abstract class DeltaTrackerMixin {
	/** Client ticks one frame runs; vanilla caps its loop at this value anyway. */
	private static final int ROBUSTTICK_TICKS_PER_FRAME = 10;

	@Inject(method = "advanceGameTime", at = @At("RETURN"), cancellable = true)
	private void robusttick$ticksPerFrame(long nowMs, CallbackInfoReturnable<Integer> callback) {
		if (!ClientTickBarrier.isActive()) {
			return;
		}
		Minecraft minecraft = Minecraft.getInstance();
		if (minecraft == null || minecraft.isPaused() || RobustTick.isClientPaused()) {
			// Pausing must produce zero client ticks, not ten. The normal fast path
			// below is deliberately unchanged.
			callback.setReturnValue(0);
			return;
		}
		Integer due = callback.getReturnValue();
		if (due != null && due < ROBUSTTICK_TICKS_PER_FRAME) {
			callback.setReturnValue(ROBUSTTICK_TICKS_PER_FRAME);
		}
	}
}
