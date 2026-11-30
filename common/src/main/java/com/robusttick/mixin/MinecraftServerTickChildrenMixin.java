package com.robusttick.mixin;

import com.robusttick.RobustTick;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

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
 */
@Mixin(MinecraftServer.class)
public abstract class MinecraftServerTickChildrenMixin {
	private static final BooleanSupplier ROBUSTTICK_ALWAYS_TRUE = () -> true;

	@ModifyVariable(method = "tickChildren", at = @At("HEAD"), argsOnly = true)
	private BooleanSupplier robusttick$runBudgetedWork(BooleanSupplier hasTimeLeft) {
		return RobustTick.isEnabled((MinecraftServer) (Object) this) ? ROBUSTTICK_ALWAYS_TRUE : hasTimeLeft;
	}
}
