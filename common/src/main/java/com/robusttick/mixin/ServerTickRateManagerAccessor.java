package com.robusttick.mixin;

import net.minecraft.server.ServerTickRateManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Exposes the sprint bookkeeping of the vanilla tick rate manager.
 *
 * <p>Robust mode keeps a sprint armed so that vanilla does not insert its fixed
 * inter-tick wait; the barrier, not the budget, decides when the next tick may
 * start. Neither field has a public API, so they are reached through accessors
 * rather than by copying the sprint state.
 *
 * <p>A missing field makes Mixin fail at load time with a message naming this
 * interface, which is the intended, loud failure mode: without the fields the
 * mode could not remove the inter-tick wait at all.
 */
@Mixin(ServerTickRateManager.class)
public interface ServerTickRateManagerAccessor {
	@Accessor("scheduledCurrentSprintTicks")
	void robusttick$setScheduledSprintTicks(long ticks);

	@Accessor("remainingSprintTicks")
	void robusttick$setRemainingSprintTicks(long ticks);

	@Accessor("remainingSprintTicks")
	long robusttick$getRemainingSprintTicks();
}
