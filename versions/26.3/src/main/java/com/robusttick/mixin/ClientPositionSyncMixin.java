package com.robusttick.mixin;

import com.robusttick.ClientEntitySync;
import com.robusttick.ClientTickBarrier;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.protocol.game.ClientboundEntityPositionSyncPacket;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Captures 26.3's absolute position-sync packet, which the vanilla
 * {@code ServerEntity} sends instead of a relative move when the full-precision
 * position is required (teleports, precise entities).
 *
 * <p>Without this capture a display synchronized from the server at tick end
 * would be applied by the vanilla handler but would never enter
 * {@link ClientEntitySync}; the recorder would then sample the vanilla
 * interpolation instead of the server's end-of-tick target. The packet layout is
 * 26.3-only, so this mixin lives in the version-specific source set.
 */
@Mixin(ClientPacketListener.class)
public abstract class ClientPositionSyncMixin {
	@Inject(method = "handleEntityPositionSync", at = @At("HEAD"))
	private void robusttick$capturePositionSync(ClientboundEntityPositionSyncPacket packet,
			CallbackInfo callback) {
		Minecraft minecraft = robusttick$clientThread();
		if (minecraft == null) {
			return;
		}
		Entity entity = minecraft.level.getEntity(packet.id());
		if (entity == null || entity == minecraft.player) {
			return;
		}
		ClientEntitySync.recordPosition(entity, packet.position().endPosition(),
				packet.yRot(), packet.xRot(), entity.getDeltaMovement(), packet.onGround());
	}

	/** Null unless the handshake is active and this is the client thread with a level. */
	private static Minecraft robusttick$clientThread() {
		if (!ClientTickBarrier.isActive()) {
			return null;
		}
		Minecraft minecraft = Minecraft.getInstance();
		if (minecraft == null || minecraft.level == null || !minecraft.isSameThread()) {
			return null;
		}
		return minecraft;
	}
}
