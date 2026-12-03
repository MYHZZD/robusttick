package com.robusttick;

import net.minecraft.network.protocol.Packet;

/**
 * Bridge to one queued serverbound packet in {@code PacketProcessor}.
 *
 * <p>The vanilla processor keeps a concurrent queue of private
 * {@code ListenerAndPacket} records. Robust mode must drain that queue while it
 * waits for chunk acknowledgements, but gameplay packets that arrive in the same
 * window must not run between ticks. The mixin on the private record implements
 * this interface so the queue can be partitioned without touching the vanilla
 * class: matching packets are handled immediately, everything else is kept in
 * {@link RobustTick}'s deferred queue and handled at the head of the next
 * server tick, in arrival order.
 */
public interface RobustTickPacketTask {
	/** Runs the packet on the calling (server) thread. */
	void robusttick$handle();

	/** The packet carried by this task, used to decide whether it is barrier-critical. */
	Packet<?> robusttick$packet();
}
