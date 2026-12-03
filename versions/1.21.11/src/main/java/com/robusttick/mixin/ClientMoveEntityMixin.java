package com.robusttick.mixin;

import com.robusttick.ClientEntitySync;
import com.robusttick.ClientTickBarrier;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.protocol.game.ClientboundMoveEntityPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityMotionPacket;
import net.minecraft.network.protocol.game.VecDeltaCodec;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Captures relative movement and motion on 1.21.11, where the movement packet
 * carries three fixed-point deltas and the motion packet exposes getter names.
 */
@Mixin(ClientPacketListener.class)
public abstract class ClientMoveEntityMixin {
	@Inject(method = "handleMoveEntity", at = @At("HEAD"))
	private void robusttick$captureMove(ClientboundMoveEntityPacket packet, CallbackInfo callback) {
		Minecraft minecraft = robusttick$moveClientThread();
		if (minecraft == null) {
			return;
		}
		Entity entity = packet.getEntity(minecraft.level);
		if (entity == null || entity == minecraft.player) {
			return;
		}

		Vec3 position = entity.position();
		if (packet.hasPosition()) {
			VecDeltaCodec codec = entity.getPositionCodec();
			position = codec.decode(packet.getXa(), packet.getYa(), packet.getZa());
		}
		float yRot = packet.hasRotation() ? packet.getYRot() : entity.getYRot();
		float xRot = packet.hasRotation() ? packet.getXRot() : entity.getXRot();
		ClientEntitySync.recordPosition(entity, position, yRot, xRot,
				entity.getDeltaMovement(), packet.isOnGround());
	}

	@Inject(method = "handleSetEntityMotion", at = @At("HEAD"))
	private void robusttick$captureMotion(ClientboundSetEntityMotionPacket packet, CallbackInfo callback) {
		Minecraft minecraft = robusttick$moveClientThread();
		if (minecraft == null) {
			return;
		}
		Entity entity = minecraft.level.getEntity(packet.getId());
		if (entity == null || entity == minecraft.player) {
			return;
		}
		ClientEntitySync.recordMovement(entity, packet.getMovement());
	}

	private static Minecraft robusttick$moveClientThread() {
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
