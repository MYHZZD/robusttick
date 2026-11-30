package com.robusttick.mixin;

import net.minecraft.server.network.PlayerChunkSender;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Read-only view of the per-player chunk stream.
 *
 * <p>Two pieces of it matter to robust mode:
 *
 * <ul>
 *   <li>{@code memoryConnection} identifies the integrated client, which is the
 *       only connection whose tick the barrier may wait for. A dedicated server
 *       has no such connection, and an unresponsive network client must never be
 *       able to freeze the tick loop by withholding its tick.</li>
 *   <li>{@code unacknowledgedBatches} counts batches the client has not
 *       acknowledged yet. An acknowledgement is sent only after the client has
 *       applied the batch, so a count of zero is what turns "the server sent the
 *       terrain" into "the client has the terrain".</li>
 * </ul>
 */
@Mixin(PlayerChunkSender.class)
public interface PlayerChunkSenderAccessor {
	/** True for the integrated (single-player) server connection. */
	@Accessor("memoryConnection")
	boolean robusttick$isMemoryConnection();

	/** Batches sent to the client that it has not acknowledged yet. */
	@Accessor("unacknowledgedBatches")
	int robusttick$unacknowledgedBatches();
}
