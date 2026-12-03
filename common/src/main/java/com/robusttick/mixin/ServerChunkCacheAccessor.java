package com.robusttick.mixin;

import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.util.profiling.ProfilerFiller;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/**
 * Exposes the two chunk-pipeline steps the barrier has to run while it waits.
 *
 * <p>{@code broadcastChangedChunks} is invoked once at the end of the tick so
 * that block and block-entity changes caused by entity ticks are sent with the
 * tick that produced them instead of at the start of the next tick.
 *
 * <p>{@code runDistanceManagerUpdates} applies pending chunk tickets and starts
 * their generation, exactly as the vanilla tick does at its beginning. The
 * barrier needs it because it can be waiting for a chunk that only became
 * visible during this tick (a player joined, was teleported, or crossed a chunk
 * border): without this call the chunk would never be promoted while the server
 * is blocked, and the drain would wait until its timeout.
 */
@Mixin(ServerChunkCache.class)
public interface ServerChunkCacheAccessor {
	/** Sends the queued block and block-entity changes of this chunk source. */
	@Invoker("broadcastChangedChunks")
	void robusttick$broadcastChangedChunks(ProfilerFiller profiler);

	/** Applies pending ticket changes and starts the resulting chunk generation. */
	@Invoker("runDistanceManagerUpdates")
	boolean robusttick$runDistanceManagerUpdates();
}
