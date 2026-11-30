package com.robusttick.mixin;

import net.minecraft.network.Connection;
import net.minecraft.server.network.ServerCommonPacketListenerImpl;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Exposes the connection behind a server packet listener.
 *
 * <p>Robust mode flushes the connection after the tick, after all deferred work
 * and after the terrain has been queued, so that the packets the client is about
 * to receive are exactly the packets of this tick. The field is protected in the
 * vanilla class, hence the accessor.
 */
@Mixin(ServerCommonPacketListenerImpl.class)
public interface ServerCommonPacketListenerAccessor {
	@Accessor("connection")
	Connection robusttick$connection();
}
