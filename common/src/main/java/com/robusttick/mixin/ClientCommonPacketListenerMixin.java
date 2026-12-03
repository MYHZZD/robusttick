package com.robusttick.mixin;

import com.robusttick.ClientTickBarrier;
import net.minecraft.client.multiplayer.ClientCommonPacketListenerImpl;
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Reads the per-tick end marker sent by the server.
 *
 * <p>The marker is an unknown custom payload; its type identity carries the
 * round number. This handler runs at HEAD with priority 100, before Fabric API's
 * networking handler, so an unregistered payload is observed rather than
 * discarded. It deliberately matches on the type id rather than on
 * {@code DiscardedPayload}: a networking layer may wrap an unknown payload in
 * its own class while preserving the id. The handler only records the number; it
 * does not touch the world, which makes it safe both on the client thread and
 * during a replay (where the barrier is inactive).
 */
@Mixin(value = ClientCommonPacketListenerImpl.class, priority = 100)
public abstract class ClientCommonPacketListenerMixin {
	private static final String ROBUSTTICK_NAMESPACE = "robusttick";
	private static final String TICK_END_PREFIX = "tick_end/";

	@Inject(method = "handleCustomPayload(Lnet/minecraft/network/protocol/common/ClientboundCustomPayloadPacket;)V",
			at = @At("HEAD"))
	private void robusttick$observeTickEnd(ClientboundCustomPayloadPacket packet, CallbackInfo callback) {
		Identifier id = packet.payload().type().id();
		if (!ROBUSTTICK_NAMESPACE.equals(id.getNamespace())) {
			return;
		}
		String path = id.getPath();
		if (!path.startsWith(TICK_END_PREFIX)) {
			return;
		}
		try {
			ClientTickBarrier.markServerTick(Long.parseLong(path.substring(TICK_END_PREFIX.length())));
		} catch (NumberFormatException ignored) {
			// A malformed marker is not a tick boundary; leaving the barrier
			// waiting is safer than releasing a client tick on unknown data.
		}
	}
}
