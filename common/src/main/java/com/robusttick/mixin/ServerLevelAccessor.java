package com.robusttick.mixin;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.entity.PersistentEntitySectionManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Exposes the server level's entity manager so the barrier can process entity
 * loads and unloads while it waits.
 *
 * <p>Entity sections become tickable during the world tick, and pending entity
 * loads are applied by {@code PersistentEntitySectionManager.tick}. A chunk that
 * only became visible during this tick (player join, teleport, border crossing)
 * therefore cannot reach the "entities actually loaded and ticking" state while
 * the server is blocked in the drain unless the manager is ticked there too.
 */
@Mixin(ServerLevel.class)
public interface ServerLevelAccessor {
	/** The level's persistent entity manager. */
	@Accessor("entityManager")
	PersistentEntitySectionManager<Entity> robusttick$entityManager();
}
