package com.robusttick.mixin;

import com.robusttick.RobustTickPacketTask;
import net.minecraft.network.protocol.Packet;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/**
 * Implements {@link RobustTickPacketTask} on the packet processor's private
 * queued-packet record.
 *
 * <p>The record itself is package-private and cannot be referenced by name from
 * common code, so the mixin is selected by its binary target name and exposes
 * only the two operations the barrier needs: which packet this task carries, and
 * how to run it. Running it with {@code handle()} preserves vanilla's
 * {@code shouldHandleMessage} and error handling.
 */
@Mixin(targets = "net.minecraft.network.PacketProcessor$ListenerAndPacket")
public abstract class ListenerAndPacketMixin implements RobustTickPacketTask {
	@Shadow
	public abstract void handle();

	@Shadow
	public abstract Packet<?> packet();

	@Override
	public void robusttick$handle() {
		handle();
	}

	@Override
	public Packet<?> robusttick$packet() {
		return packet();
	}
}
