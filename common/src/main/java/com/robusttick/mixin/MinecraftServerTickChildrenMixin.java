package com.robusttick.mixin;

import com.robusttick.RobustTick;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.function.BooleanSupplier;

/**
 * Gives robust ticks unlimited "remaining time" inside the tick.
 *
 * <p>Vanilla passes {@code () -> false} while sprinting, which makes every
 * time-budgeted part of the tick (chunk unloading, eager chunk saving, POI
 * ticking) do nothing. Robust mode promises that the tick's work is complete,
 * so those parts are allowed to run their normal per-tick quota instead of
 * being deferred. This does not create unbounded loops: each of those paths is
 * bounded by its own per-tick maximum; the supplier only stops them from
 * bailing out early.
 *
 * <p>Before the world tick runs, the set of chunks that are already
 * entity-ticking is snapshotted. The barrier only waits for entity loading of
 * those chunks; a chunk promoted because the player moved into new terrain
 * during this tick belongs to the next tick and must not freeze the barrier at
 * the simulation-distance border.
 */
@Mixin(MinecraftServer.class)
public abstract class MinecraftServerTickChildrenMixin {
	private static final BooleanSupplier ROBUSTTICK_ALWAYS_TRUE = () -> true;

	@Inject(method = "tickChildren", at = @At("HEAD"))
	private void robusttick$captureEntityTicking(BooleanSupplier hasTimeLeft, CallbackInfo callback) {
		RobustTick.captureEntityTickingChunks((MinecraftServer) (Object) this);
	}

	@ModifyVariable(method = "tickChildren", at = @At("HEAD"), argsOnly = true)
	private BooleanSupplier robusttick$runBudgetedWork(BooleanSupplier hasTimeLeft) {
		return RobustTick.isEnabled((MinecraftServer) (Object) this) ? ROBUSTTICK_ALWAYS_TRUE : hasTimeLeft;
	}
}
