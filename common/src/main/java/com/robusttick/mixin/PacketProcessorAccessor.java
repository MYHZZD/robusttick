package com.robusttick.mixin;

import net.minecraft.network.PacketProcessor;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.Queue;

/**
 * Exposes the server packet processor's inbound queue.
 *
 * <p>Robust mode must process chunk-batch acknowledgements while it is waiting
 * for the client, but must not run gameplay packets between ticks. The queue is
 * the only place where both kinds wait, so the barrier drains it itself and puts
 * non-barrier tasks back into a deferred queue. The field is private in vanilla,
 * hence the accessor.
 */
@Mixin(PacketProcessor.class)
public interface PacketProcessorAccessor {
	/** Pending inbound packet tasks, in arrival order. */
	@Accessor("packetsToBeHandled")
	Queue<Object> robusttick$queuedPackets();
}
