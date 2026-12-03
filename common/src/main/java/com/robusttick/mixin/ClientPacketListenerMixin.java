package com.robusttick.mixin;

import com.robusttick.ClientEntitySync;
import com.robusttick.ClientTickBarrier;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.protocol.game.ClientboundRotateHeadPacket;
import net.minecraft.network.protocol.game.ClientboundTeleportEntityPacket;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.PositionMoveRotation;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Captures authoritative entity state from packets whose layout is identical in
 * both target versions: absolute teleport and head yaw.
 *
 * <p>These handlers run on the network thread first and are then rescheduled on
 * the client thread by {@code PacketUtils.ensureRunningOnSameThread}. The
 * {@code isSameThread} guard makes the capture happen only on the rescheduled
 * run, where touching the client level is safe. Recording happens at HEAD,
 * before vanilla applies its own interpolation, so the previous position stored
 * in {@link ClientEntitySync} is the position at the start of the tick.
 */
@Mixin(ClientPacketListener.class)
public abstract class ClientPacketListenerMixin {
	@Inject(method = "handleTeleportEntity", at = @At("HEAD"))
	private void robusttick$captureTeleport(ClientboundTeleportEntityPacket packet, CallbackInfo callback) {
		Minecraft minecraft = robusttick$clientThread();
		if (minecraft == null) {
			return;
		}
		Entity entity = minecraft.level.getEntity(packet.id());
		if (entity == null || entity == minecraft.player) {
			return;
		}
		PositionMoveRotation target = PositionMoveRotation.calculateAbsolute(
				PositionMoveRotation.of(entity), packet.change(), packet.relatives());
		ClientEntitySync.recordPosition(entity, target.position(), target.yRot(), target.xRot(),
				target.deltaMovement(), packet.onGround());
	}

	@Inject(method = "handleRotateMob", at = @At("HEAD"))
	private void robusttick$captureHeadYaw(ClientboundRotateHeadPacket packet, CallbackInfo callback) {
		Minecraft minecraft = robusttick$clientThread();
		if (minecraft == null) {
			return;
		}
		Entity entity = packet.getEntity(minecraft.level);
		if (entity == null || entity == minecraft.player) {
			return;
		}
		ClientEntitySync.recordHeadYaw(entity, packet.getYHeadRot());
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
