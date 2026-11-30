package com.robusttick.mixin;

import com.robusttick.RobustTick;
import net.minecraft.network.protocol.game.ClientboundRotateHeadPacket;
import net.minecraft.network.protocol.game.ClientboundTeleportEntityPacket;
import net.minecraft.server.level.ServerEntity;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.PositionMoveRotation;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Set;

/**
 * Sends an absolute end-of-tick state for every tracked entity in robust mode.
 *
 * <p>Vanilla only sends a position when the movement exceeds a tolerance and
 * only sends the type's update interval when it is due. That is fine for
 * ordinary play, but a recorder samples once per tick and cannot reconstruct a
 * position that was never sent. An absolute teleport packet every tick makes
 * the client's target unambiguous, and the head-yaw packet makes the recorded
 * rotation independent of interpolation steps.
 *
 * <p>The packet is sent at RETURN, after the vanilla changes and metadata
 * packets of this tick, so the target the client keeps is the final one. The
 * teleport packet also carries the delta movement, so velocity is exact without
 * a second packet.
 */
@Mixin(ServerEntity.class)
public abstract class ServerEntitySyncMixin {
	@Shadow
	@Final
	private Entity entity;

	@Shadow
	@Final
	private ServerEntity.Synchronizer synchronizer;

	@Inject(method = "sendChanges", at = @At("RETURN"))
	private void robusttick$sendAuthoritativeState(CallbackInfo callback) {
		if (!RobustTick.isPreciseEntitySync()) {
			return;
		}
		if (entity instanceof ServerPlayer) {
			// The local player's movement is client-authoritative and a teleport every
			// tick would fight prediction. Remote players keep vanilla tracking.
			return;
		}

		synchronizer.sendToTrackingPlayers(ClientboundTeleportEntityPacket.teleport(
				entity.getId(), PositionMoveRotation.of(entity), Set.of(), entity.onGround()));
		synchronizer.sendToTrackingPlayers(new ClientboundRotateHeadPacket(
				entity, Mth.packDegrees(entity.getYHeadRot())));
	}
}
