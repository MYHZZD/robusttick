package com.robusttick.mixin;

import net.minecraft.world.entity.LivingEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Lets the client entity sync stop the stepped head-yaw interpolation.
 *
 * <p>{@code LivingEntity.lerpHeadTo} records a target and a number of steps.
 * Flashback reads the target while steps are pending, but the recorded value can
 * still be one tick behind the body. Setting the step count to zero after the
 * authoritative head yaw has been applied makes {@code getYHeadRot()} the value
 * the recorder sees.
 */
@Mixin(LivingEntity.class)
public interface LivingEntityAccessor {
	@Accessor("lerpHeadSteps")
	void robusttick$setLerpHeadSteps(int steps);
}
