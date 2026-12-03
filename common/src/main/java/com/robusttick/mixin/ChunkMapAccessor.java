package com.robusttick.mixin;

import net.minecraft.server.level.ChunkMap;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * Read-only view of the chunk map's in-flight disk writes, plus the tracking
 * step the barrier must run while it waits.
 *
 * <p>{@code activeChunkWrites} counts region-file writes that have been
 * scheduled but not completed. A tick that starts while a write is still in
 * flight has produced state that is not yet durable, so robust mode waits for
 * this count to reach zero before the client is asked to tick. The field is
 * private, hence the accessor.
 *
 * <p>{@code tick()} is the part of the vanilla chunk-map tick that updates every
 * player's chunk tracking view and every tracked entity's visibility. The
 * barrier calls it after a player has moved or been teleported during the tick,
 * so the new view ring is ticketed and marked for sending before the drain
 * checks it. Without that call the view ring could wait for chunks that the
 * vanilla tick has not tracked yet, until the preparation timeout.
 */
@Mixin(ChunkMap.class)
public interface ChunkMapAccessor {
	/** Writes scheduled by this chunk map that have not completed yet. */
	@Accessor("activeChunkWrites")
	AtomicInteger robusttick$activeChunkWrites();

	/** Updates player chunk tracking and entity visibility for the current tick. */
	@Invoker("tick")
	void robusttick$tick();
}
