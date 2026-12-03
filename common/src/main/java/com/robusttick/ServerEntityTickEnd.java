package com.robusttick;

/**
 * A tracked entity whose vanilla sync was postponed to the end of the tick.
 *
 * <p>{@code ServerEntity.sendChanges} normally runs from {@code ChunkMap.tick},
 * which vanilla calls before entities are ticked, so every position, metadata,
 * passenger and equipment packet it produces describes the state from the
 * previous tick. Robust mode cancels that mid-tick call and invokes it again
 * through this interface after the world tick, so the deferred sync and the
 * absolute state that follows it describe the same end-of-tick state.
 */
public interface ServerEntityTickEnd {
	/** Runs the postponed vanilla sync; the hook that deferred it must not defer it again. */
	void robusttick$sendDeferredChanges();
}
