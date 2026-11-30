package com.robusttick.mixin;

import com.robusttick.RobustTick;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.server.level.ServerEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Makes {@code ServerEntity.sendChanges} run its movement and metadata body once
 * per tick in robust mode.
 *
 * <p>The 1.21.11 gate is {@code tickCount % updateInterval != 0 && !needsSync &&
 * !data.isDirty()}. Redirecting the dirty check to true while robust mode is on
 * removes the per-type interval without touching the rest of the method; the
 * actual absolute position is sent by {@code ServerEntitySyncMixin}.
 */
@Mixin(ServerEntity.class)
public abstract class ServerEntityMixin {
	@Redirect(method = "sendChanges",
			at = @At(value = "INVOKE",
					target = "Lnet/minecraft/network/syncher/SynchedEntityData;isDirty()Z"))
	private boolean robusttick$forceDue(SynchedEntityData data) {
		return RobustTick.isPreciseEntitySync() || data.isDirty();
	}
}
