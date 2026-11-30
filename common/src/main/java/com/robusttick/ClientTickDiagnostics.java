package com.robusttick;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Per-second counters for the client side of the loop.
 *
 * <p>The server reports how long it waited for the client, but not how often the
 * client was actually willing to tick. When the world does not speed up, the
 * decisive question is whether the client produced ticks and frames at all, or
 * whether it was blocked in the barrier; these counters answer it without a
 * profiler.
 *
 * <p>Written from the render thread only; the counters are atomic because they are
 * read across the window swap.
 */
public final class ClientTickDiagnostics {
	/** How often a summary line is written. */
	private static final long INTERVAL_NANOS = 5_000_000_000L;

	private static final AtomicLong ticks = new AtomicLong();
	private static final AtomicLong frames = new AtomicLong();
	private static final AtomicLong targetQueries = new AtomicLong();

	private static volatile long windowStartNanos;
	private static volatile long windowTicks;
	private static volatile long windowFrames;
	private static volatile long windowTargetQueries;

	private ClientTickDiagnostics() {
	}

	/** One {@code Minecraft.tick()} call. */
	public static void onTick() {
		ticks.incrementAndGet();
	}

	/** One {@code Minecraft.runTick} call, i.e. one frame. */
	public static void onFrame() {
		frames.incrementAndGet();
		maybeReport(System.nanoTime());
	}

	/** One consultation of the client tick target. */
	public static void onTargetQuery() {
		targetQueries.incrementAndGet();
	}

	private static void maybeReport(long now) {
		long start = windowStartNanos;
		if (start == 0L) {
			windowStartNanos = now;
			return;
		}
		if (now - start < INTERVAL_NANOS) {
			return;
		}

		long totalTicks = ticks.get();
		long totalFrames = frames.get();
		long totalQueries = targetQueries.get();
		long deltaTicks = totalTicks - windowTicks;
		long deltaFrames = totalFrames - windowFrames;
		long deltaQueries = totalQueries - windowTargetQueries;
		double seconds = (now - start) / 1_000_000_000.0D;

		windowStartNanos = now;
		windowTicks = totalTicks;
		windowFrames = totalFrames;
		windowTargetQueries = totalQueries;

		RobustTickMod.LOGGER.info(
				"Robust tick client: {} frames/s, {} ticks/s, {} tick target queries/s",
				format(deltaFrames / seconds), format(deltaTicks / seconds), format(deltaQueries / seconds));
	}

	private static String format(double value) {
		return String.format(java.util.Locale.ROOT, "%.1f", value);
	}
}
