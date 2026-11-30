package com.robusttick.mixin;

import com.robusttick.RobustTick;
import net.minecraft.server.level.ServerEntity;
import net.minecraft.world.entity.UpdateInterval;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Makes every tracked entity report its position and rotation once per tick.
 *
 * <p>Vanilla gates a tracked entity's movement packet on the update interval of
 * its entity type ({@code UpdateInterval}): most types are due every tick, but
 * some are due only every few ticks. When a type is not due, the client keeps
 * interpolating towards the older position, so the client's idea of where that
 * entity is lags behind the server by a whole interval. A recording takes one
 * snapshot per client tick, which means those entities would be recorded with a
 * stale position on every tick they are not due.
 *
 * <p>Redirecting the interval check to "due" while robust mode is on removes that
 * lag: the client receives the exact position of every tracked entity once per
 * tick, so the per-tick snapshot is the server's state. The rest of the vanilla
 * method is untouched - it still decides between a delta move, a full-precision
 * packet and a teleport, and it still sends only what actually changed.
 */
@Mixin(ServerEntity.class)
public abstract class ServerEntityMixin {
	@Redirect(method = "sendChanges",
			at = @At(value = "INVOKE",
					target = "Lnet/minecraft/world/entity/UpdateInterval;test(I)Z"))
	private boolean robusttick$sendEveryTick(UpdateInterval interval, int tickCount) {
		return RobustTick.isPreciseEntitySync() || interval.test(tickCount);
	}
}
