package com.robusttick;

import com.robusttick.mixin.LivingEntityAccessor;
import net.minecraft.client.Minecraft;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * Client-side authoritative position bookkeeping for robust mode.
 *
 * <p>Sending an absolute position every tick is not enough on its own: the
 * vanilla packet handlers either queue a stepped interpolation for living
 * entities or apply the position immediately for other entities, and
 * {@code Entity.tick()} resets the render-old position at the start of every
 * tick. Either way the client's logical position at the end of the tick is not
 * necessarily the server's end-of-tick position, which is exactly what
 * Flashback samples.
 *
 * <p>The packet handlers therefore only record a target here. At the end of
 * {@code Minecraft.tick()}, after every entity has been ticked and before
 * Flashback's recorder runs, the target is applied as the logical position and
 * the previous position is kept in {@code xo/yo/zo} and the old rotations. The
 * renderer then interpolates between the previous server tick and the current
 * server tick normally, while the per-tick snapshot is exact.
 *
 * <p>Only the client thread touches this class. The map is weak so an entity
 * that is removed before the end of the tick cannot keep its target alive.
 */
public final class ClientEntitySync {
	/** Pending end-of-tick targets, keyed by entity; only touched on the client thread. */
	private static final Map<Entity, Target> TARGETS = new WeakHashMap<>();

	private ClientEntitySync() {
	}

	/** Records the absolute position/rotation the entity must have at the end of this client tick. */
	public static void recordPosition(Entity entity, Vec3 position, float yRot, float xRot,
			Vec3 deltaMovement, boolean onGround) {
		Target target = targetFor(entity);
		if (target == null) {
			return;
		}
		target.position = position;
		target.yRot = yRot;
		target.xRot = xRot;
		target.deltaMovement = deltaMovement;
		target.onGround = onGround;
	}

	/** Records the absolute velocity target carried by a motion packet. */
	public static void recordMovement(Entity entity, Vec3 deltaMovement) {
		Target target = targetFor(entity);
		if (target == null) {
			return;
		}
		target.deltaMovement = deltaMovement;
	}

	/** Records the absolute head yaw target carried by a rotate-head packet. */
	public static void recordHeadYaw(Entity entity, float headYaw) {
		Target target = targetFor(entity);
		if (target == null) {
			return;
		}
		target.headYaw = headYaw;
	}

	/**
	 * Applies every target recorded during this client tick and clears the map.
	 *
	 * <p>Called from {@code Minecraft.tick()} RETURN with a higher mixin priority
	 * than Flashback's recorder, so the recorded position is the applied one.
	 */
	public static void applyAll() {
		if (TARGETS.isEmpty()) {
			return;
		}

		List<Map.Entry<Entity, Target>> entries = new ArrayList<>(TARGETS.entrySet());
		TARGETS.clear();
		for (Map.Entry<Entity, Target> entry : entries) {
			Entity entity = entry.getKey();
			Target target = entry.getValue();
			if (entity == null || entity.isRemoved()) {
				continue;
			}

			// Drop any stepped interpolation the vanilla handlers may have queued;
			// the authoritative target replaces it.
			entity.getInterpolation().cancel();
			entity.setPos(target.position.x, target.position.y, target.position.z);
			entity.setYRot(target.yRot);
			entity.setXRot(target.xRot);
			entity.setDeltaMovement(target.deltaMovement);
			entity.setOnGround(target.onGround);

			if (entity instanceof LivingEntity living) {
				living.setYHeadRot(target.headYaw);
				living.yHeadRotO = target.oldHeadYaw;
				((LivingEntityAccessor) (Object) living).robusttick$setLerpHeadSteps(0);
			}

			// The renderer interpolates from the previous server tick to this one;
			// Flashback reads the current position, which is now exact.
			entity.setOldPosAndRot(target.oldPosition, target.oldYRot, target.oldXRot);
		}
	}

	/**
	 * Returns the target for {@code entity}, creating it on the first packet of the
	 * tick. The first packet captures the previous position, which is what the
	 * renderer must interpolate from.
	 *
	 * <p>Displays are included: a display's position is controlled by the server's
	 * deferred sync, and the recorder must see that end-of-tick target. Their own
	 * interpolation is cancelled by {@link #applyAll} just like any other entity,
	 * so the recorded tick is the server state rather than a partial interpolation
	 * step.
	 */
	private static Target targetFor(Entity entity) {
		if (entity == null) {
			return null;
		}
		Minecraft minecraft = Minecraft.getInstance();
		if (minecraft == null || minecraft.player == entity) {
			// The local player is client-authoritative and deliberately untouched.
			return null;
		}

		Target target = TARGETS.get(entity);
		if (target == null) {
			target = new Target(entity);
			TARGETS.put(entity, target);
		}
		return target;
	}

	/** Previous and target state for one entity during one client tick. */
	private static final class Target {
		private final Vec3 oldPosition;
		private final float oldYRot;
		private final float oldXRot;
		private final float oldHeadYaw;

		private Vec3 position;
		private float yRot;
		private float xRot;
		private float headYaw;
		private Vec3 deltaMovement;
		private boolean onGround;

		private Target(Entity entity) {
			this.oldPosition = entity.position();
			this.oldYRot = entity.getYRot();
			this.oldXRot = entity.getXRot();
			this.oldHeadYaw = entity.getYHeadRot();
			this.position = this.oldPosition;
			this.yRot = this.oldYRot;
			this.xRot = this.oldXRot;
			this.headYaw = this.oldHeadYaw;
			this.deltaMovement = entity.getDeltaMovement();
			this.onGround = entity.onGround();
		}
	}
}
