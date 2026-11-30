package com.robusttick.mixin;

import com.robusttick.ClientEntitySync;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Applies the authoritative entity targets at the end of every client tick.
 *
 * <p>{@code @Mixin} sorts ascending by priority before applying, so a lower
 * number runs earlier at the same injection point. This mixin uses 900, below
 * Flashback's default 1000, so the targets are applied before Flashback's
 * {@code Recorder.endTickWithContext}. The recorder then samples the exact
 * server position rather than a stepped client interpolation.
 */
@Mixin(value = Minecraft.class, priority = 900)
public abstract class ClientEntitySyncMixin {
	@Inject(method = "tick", at = @At("RETURN"))
	private void robusttick$applyEntityTargets(CallbackInfo callback) {
		ClientEntitySync.applyAll();
	}
}
