package com.robusttick.mixin;

import com.robusttick.RobustTick;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Runs the robust-tick barrier at the end of the server tick.
 *
 * <p>{@code processPacketsAndTick} runs the tick itself ({@code tickServer},
 * which ticks the world and flushes the connections) and nothing else; the
 * inter-tick wait lives one level up, in {@code runServer}. Injecting here means
 * the barrier runs after the tick's own work but still inside the tick's time
 * budget: the client tick it admits overlaps the wait that vanilla would
 * otherwise spend sleeping, so a coupled client costs no extra time per tick as
 * long as the work fits in the configured period.
 *
 * <p>Injecting into {@code waitUntilNextTick} instead would run the barrier after
 * that sleep, which adds the client's tick time on top of the period and makes
 * the loop slower than the configured tick rate for no benefit.
 */
@Mixin(MinecraftServer.class)
public abstract class MinecraftServerMixin {
	/**
	 * Applies gameplay packets that arrived while the previous tick's barrier was
	 * waiting, before the vanilla tick starts.
	 *
	 * <p>The barrier drains the inbound queue itself but handles only
	 * barrier-critical packets (chunk batch acknowledgements and keepalives);
	 * everything else is kept in {@link RobustTick}'s deferred queue. Running that
	 * queue here preserves arrival order with the packets that are still in the
	 * vanilla queue and keeps all gameplay effects inside a tick.
	 */
	@Inject(method = "processPacketsAndTick", at = @At("HEAD"))
	private void robusttick$flushDeferredPackets(boolean sprinting, CallbackInfo callback) {
		RobustTick.flushDeferredPackets();
	}

	@Inject(method = "processPacketsAndTick", at = @At("TAIL"))
	private void robusttick$awaitTickCompletion(boolean sprinting, CallbackInfo callback) {
		RobustTick.awaitTickCompletion((MinecraftServer) (Object) this);
	}
}
