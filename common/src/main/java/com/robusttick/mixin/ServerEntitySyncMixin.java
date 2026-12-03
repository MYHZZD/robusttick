package com.robusttick.mixin;

import com.robusttick.RobustTick;
import com.robusttick.ServerEntityTickEnd;
import net.minecraft.server.level.ServerEntity;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Postpones the vanilla entity sync to the end of the server tick.
 *
 * <p>Vanilla calls {@code ServerEntity.sendChanges} from {@code ChunkMap.tick},
 * which runs before {@code ServerLevel} ticks its entities. Everything that call
 * sends - relative position and rotation, metadata, passengers, equipment, item
 * frame maps - therefore describes the entity state from the previous tick, while
 * block changes queued during this tick are broadcast later. A recorder that
 * samples once per tick would see entities one tick behind the world.
 *
 * <p>Robust mode cancels the mid-tick call for non-player entities and runs it
 * again through {@link ServerEntityTickEnd} after the world tick, immediately
 * before the absolute state packet is sent. Position, metadata, passengers and
 * equipment then all describe the same end-of-tick state. Players keep their
 * vanilla timing: the local player is client-authoritative and a teleport every
 * tick would fight prediction, and remote players keep vanilla tracking.
 *
 * <p>Display entities are included in this postpone: a scene with thousands of
 * block displays is updated by server-side functions before the level tick, and
 * the client must see the end-of-tick target rather than the previous tick's
 * position. The display keeps only this one sync path; the absolute pass in
 * {@link RobustTick} still skips displays so their position packets are not
 * duplicated.
 *
 * <p>The re-entry guard is required because the deferred call goes through the
 * same method; the head injection must let it pass exactly once.
 */
@Mixin(ServerEntity.class)
public abstract class ServerEntitySyncMixin implements ServerEntityTickEnd {
	@Shadow
	@Final
	private Entity entity;

	/** True only while the postponed call is running, so the head injection lets it through. */
	@Unique
	private boolean robusttick$inTickEndSync;

	@Inject(method = "sendChanges", at = @At("HEAD"), cancellable = true)
	private void robusttick$deferToTickEnd(CallbackInfo callback) {
		if (robusttick$inTickEndSync || !RobustTick.isPreciseEntitySync()
				|| entity instanceof ServerPlayer) {
			return;
		}
		callback.cancel();
		RobustTick.deferServerEntity((ServerEntityTickEnd) (Object) this);
	}

	@Shadow
	public abstract void sendChanges();

	@Override
	public void robusttick$sendDeferredChanges() {
		if (entity.isRemoved()) {
			return;
		}
		robusttick$inTickEndSync = true;
		try {
			this.sendChanges();
		} finally {
			robusttick$inTickEndSync = false;
		}
	}
}
