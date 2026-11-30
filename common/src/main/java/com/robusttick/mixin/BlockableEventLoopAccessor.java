package com.robusttick.mixin;

import net.minecraft.util.thread.BlockableEventLoop;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/**
 * Runs the deferred task queue of an event loop on the calling thread.
 *
 * <p>Both the integrated server and the client extend {@link BlockableEventLoop}
 * and both defer inbound packets to its task queue, because a packet that arrives
 * on a network thread cannot be applied on that thread. Vanilla drains the queue
 * once per frame or per tick.
 *
 * <p>Robust mode drains it from the barrier as well. That is what lets the parked
 * client apply the server's packets before its tick and acknowledge chunk
 * batches, and what lets the server consume those acknowledgements while it is
 * waiting: without it, both sides would only make progress at their own tick
 * boundaries, which is the deadlock the barrier would otherwise hit.
 *
 * <p>{@code runAllTasks} is protected in the vanilla class, so it is reached
 * through an invoker rather than by widening the vanilla class itself.
 */
@Mixin(BlockableEventLoop.class)
public interface BlockableEventLoopAccessor {
	@Invoker("runAllTasks")
	void robusttick$runAllTasks();
}
