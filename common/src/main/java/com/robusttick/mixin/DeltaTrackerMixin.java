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
 * Makes every frame ask for the maximum number of ticks vanilla allows.
 *
 * <p>{@code Minecraft.runTick} asks {@code DeltaTracker} how many ticks are due and
 * then runs at most that many (capped at ten). The number is derived from the tick
 * target, which {@code MinecraftClientMixin} already lowers, but the decision is
 * made here: keeping the result at the cap makes the client willing to serve a
 * round on every one of those ticks even if something else restores the vanilla
 * target.
 *
 * <p>This cannot let the client outrun the server: each of those ticks still waits
 * in the barrier for a round the server must open first.
 *
 * <p>The injection modifies the returned value only; the bookkeeping inside
 * {@code advanceGameTime} (elapsed time, residual, partial tick) still runs with the
 * vanilla result, so rendering interpolation is unaffected.
 */
@Mixin(DeltaTracker.Timer.class)
public abstract class DeltaTrackerMixin {
	/** Ticks one frame may run; vanilla caps its loop at this value anyway. */
	private static final int ROBUSTTICK_TICKS_PER_FRAME = 10;

	@Inject(method = "advanceGameTime", at = @At("RETURN"), cancellable = true)
	private void robusttick$atLeastTicksPerFrame(long nowMs, CallbackInfoReturnable<Integer> callback) {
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
