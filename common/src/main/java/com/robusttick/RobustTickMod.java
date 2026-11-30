package com.robusttick;

import net.fabricmc.api.ModInitializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Common entry point.
 *
 * <p>Registering the Carpet extension is enough for a dedicated server. On a
 * single-player client the same entry point also runs, and the client-side mixin
 * couples the client tick loop to the robust-tick loop; the two halves talk
 * through {@link ClientTickBarrier}, which needs no loader entry point of its
 * own because client and server share one JVM there.
 */
public final class RobustTickMod implements ModInitializer {
	public static final String MOD_ID = "robusttick";
	public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

	@Override
	public void onInitialize() {
		carpet.CarpetServer.manageExtension(new RobustTickExtension());
		LOGGER.info("Robust Tick initialized");
	}
}
