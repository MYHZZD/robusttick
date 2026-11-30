package com.robusttick.mixin;

import it.unimi.dsi.fastutil.objects.ObjectList;
import net.minecraft.server.level.ThreadedLevelLightEngine;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Read-only view of the threaded light engine's private work queues.
 *
 * <p>{@code LevelLightEngine.hasLightWork()} only reports the light propagation
 * queues. {@link ThreadedLevelLightEngine} first moves work into {@code lightTasks}
 * and schedules a single run on its executor; that work is invisible through the
 * inherited method. The barrier must wait for it as well, or a chunk can be
 * considered complete while its light update is still queued.
 */
@Mixin(ThreadedLevelLightEngine.class)
public interface ThreadedLevelLightEngineAccessor {
	/** Queued light tasks that have not been moved to the executor yet. */
	@Accessor("lightTasks")
	ObjectList<?> robusttick$lightTasks();

	/** True while the engine has scheduled a run of {@code runUpdate}. */
	@Accessor("scheduled")
	AtomicBoolean robusttick$scheduled();
}
