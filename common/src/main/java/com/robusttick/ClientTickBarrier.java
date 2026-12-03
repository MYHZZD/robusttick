package com.robusttick;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

/**
 * Gear-like turn taking: exactly one client tick per server tick, with no way
 * to skip, double up or drift.
 *
 * <p>Each round is a small state machine rather than a pair of counters that can
 * be adjusted after the fact:
 *
 * <ul>
 *   <li>OPEN: the server has finished a tick and is waiting for the client;</li>
 *   <li>CLAIMED: a client tick has taken the round and is running;</li>
 *   <li>COMPLETED: that client tick returned;</li>
 *   <li>CANCELLED: the round was opened but can never be served (pause,
 *       shutdown, mode change) and the client must not take it.</li>
 * </ul>
 *
 * <p>The difference from a "retract"-based design is that a round is never
 * removed after being opened. The server and the client race only on the
 * OPEN to CLAIMED/CANCELLED transition, which is a single atomic state change,
 * so a client tick can never be completed "too late" and release a subsequent
 * server tick without being counted.
 *
 * <p>Before the admitted tick runs, {@code pump} is invoked once more after the
 * end-of-tick marker has been observed. The marker is queued behind every packet
 * of the round, so this second drain applies those packets on the client thread
 * before the tick starts; the tick therefore begins with the world state the
 * server produced, not the state from before the packets arrived. The pump also
 * runs while the client waits, so a parked client can still acknowledge packets
 * the server is waiting for.
 *
 * <p>The client's own pause state is published here as well. It is set from the
 * client thread at the end of every frame, where the game applies the pause
 * flag, and is read by the server thread inside the round wait; without it the
 * server would keep waiting for a client tick that a paused client will never
 * produce.
 *
 * <p>Threading: the server thread opens rounds and cancels them; the client
 * thread claims and completes them. The round state, the counters and the
 * current round are atomic, so neither side holds a lock while waiting.
 */
public final class ClientTickBarrier {
	/** Park slice of both wait loops: short enough to react immediately, long enough to idle. */
	private static final long PARK_NANOS = 500_000L;

	/** A round that the server has finished a tick for, waiting for its client tick. */
	private static final int OPEN = 0;
	/** A round whose client tick has started. */
	private static final int CLAIMED = 1;
	/** A round whose client tick has returned. */
	private static final int COMPLETED = 2;
	/** A round that was opened but cannot be served. */
	private static final int CANCELLED = 3;

	/**
	 * One server tick's handshake. The number is diagnostic only; correctness is
	 * carried by the state transition.
	 */
	public static final class Round {
		private final long number;
		private final AtomicInteger state = new AtomicInteger(OPEN);

		private Round(long number) {
			this.number = number;
		}

		/** Diagnostic round number, monotonically increasing across the process. */
		public long number() {
			return number;
		}
	}

	/** Rounds the server has opened since the process started. */
	private static final AtomicLong serverRounds = new AtomicLong();

	/** Client ticks that completed a round. */
	private static final AtomicLong clientTicks = new AtomicLong();

	/** Rounds cancelled before a client tick could claim them. */
	private static final AtomicLong cancelledRounds = new AtomicLong();

	/** Client ticks that were not admitted by the barrier (pause, mode off, abort). */
	private static final AtomicLong unpairedTicks = new AtomicLong();

	/** The round the server is currently waiting for, or null. */
	private static final AtomicReference<Round> currentRound = new AtomicReference<>();

	/**
	 * Highest server round whose end-of-tick packet has been processed by this
	 * client.
	 *
	 * <p>The round counter alone only says that the server started waiting. It
	 * does not say that the packets produced by that server tick have crossed the
	 * connection and been applied. The server therefore sends a marker after all
	 * other packets of the tick and before opening the round; this field is that
	 * marker's sequence. A round may be claimed only when its marker is visible;
	 * the packet queue is then drained once more on the client thread, which makes
	 * "the client has applied the tick's data" a fact rather than a timing
	 * assumption.
	 */
	private static final AtomicLong lastTickMarker = new AtomicLong();

	/**
	 * Set by the client thread when the game reaches a state in which it will not
	 * produce a tick (pause screen, frozen server). The server thread reads it
	 * while waiting for a round and cancels the round instead of waiting for the
	 * ten-second timeout.
	 */
	private static volatile boolean clientSidePaused;

	/** Set by the client tick that claimed a round, so only admitted ticks are counted. */
	private static final ThreadLocal<Round> admitted = new ThreadLocal<>();

	/** True while robust mode is on and the handshake is meaningful. */
	private static volatile boolean active;

	/** Nanotime of the last activation, zero when the handshake was never activated. */
	private static volatile long activatedAtNanos;

	/** Counter values at activation, so the status report covers one session. */
	private static volatile long roundsAtActivation;
	private static volatile long ticksAtActivation;
	private static volatile long cancelledAtActivation;
	private static volatile long unpairedAtActivation;

	/** Nanoseconds the client spent waiting for a round and draining the post-marker packets. */
	private static final AtomicLong clientWaitNanos = new AtomicLong();
	private static final AtomicLong clientApplyNanos = new AtomicLong();

	/** Counter values at activation, so the status report covers one session. */
	private static volatile long waitAtActivation;
	private static volatile long applyAtActivation;

	private ClientTickBarrier() {
	}

	/**
	 * Enables or disables the handshake. Called from the server thread when
	 * robust mode is toggled, attached, detached or aborted.
	 *
	 * <p>Disabling only flips the flag and drops the current round: a client that
	 * is parked in {@link #awaitTurn} re-checks the flag and returns without
	 * taking a round. An already claimed round is still allowed to complete, so a
	 * client tick that is in flight is not cut in half.
	 */
	public static void setActive(boolean value) {
		if (active == value) {
			return;
		}
		if (value) {
			// Reset the marker before making the handshake visible. A marker that
			// arrives after this point belongs to the new session; one that arrives
			// during a previous session must not make the first round claimable.
			lastTickMarker.set(0L);
			activatedAtNanos = System.nanoTime();
			roundsAtActivation = serverRounds.get();
			ticksAtActivation = clientTicks.get();
			cancelledAtActivation = cancelledRounds.get();
			unpairedAtActivation = unpairedTicks.get();
			waitAtActivation = clientWaitNanos.get();
			applyAtActivation = clientApplyNanos.get();
			clientSidePaused = false;
			active = true;
		} else {
			active = false;
			clientSidePaused = false;
			currentRound.set(null);
		}
	}

	/** True while robust mode owns the client tick. */
	public static boolean isActive() {
		return active;
	}

	/**
	 * Records whether the client is currently in a state in which it will not
	 * produce a tick. Called from the client thread once per frame and once per
	 * tick; read from the server thread inside the round wait.
	 */
	public static void setClientSidePaused(boolean paused) {
		clientSidePaused = paused;
	}

	/** True while the client has published that it is paused or frozen. */
	public static boolean isClientSidePaused() {
		return clientSidePaused;
	}

	/**
	 * Opens the next round. Called once per server tick, after the tick, after all
	 * deferred work is done and after everything the tick produced has been
	 * flushed to the client.
	 */
	public static Round openRound() {
		Round round = new Round(serverRounds.incrementAndGet());
		currentRound.set(round);
		return round;
	}

	/**
	 * Number the next {@link #openRound()} will use.
	 *
	 * <p>Called on the server thread to put the same number in the tick-end
	 * marker before the round is published. The server is the only writer of
	 * {@link #serverRounds}, so the value cannot change between this call and
	 * {@code openRound()}.
	 */
	public static long nextRoundNumber() {
		return serverRounds.get() + 1L;
	}

	/**
	 * Client side: records that all packets of server round {@code number} have
	 * been processed.
	 *
	 * <p>Called from the marker packet handler. Only the highest number is kept;
	 * markers cannot arrive out of order on one connection, but keeping a maximum
	 * also makes a duplicate or replayed marker harmless. While the handshake is
	 * inactive (multiplayer, replay, mode off) the marker is ignored.
	 */
	public static void markServerTick(long number) {
		if (!active || number <= 0L) {
			return;
		}
		lastTickMarker.accumulateAndGet(number, Math::max);
	}

	/** True once the end-of-tick marker for {@code round} has been processed. */
	public static boolean hasSeenTickMarker(long round) {
		return lastTickMarker.get() >= round;
	}

	/** True once a client tick has claimed and completed {@code round}, or it was cancelled. */
	public static boolean isRoundSatisfied(Round round) {
		int state = round.state.get();
		return state == COMPLETED || state == CANCELLED;
	}

	/**
	 * Marks an open round as unservable without decrementing any counter.
	 *
	 * <p>Returns {@code true} when the round was still OPEN and is now CANCELLED.
	 * Returns {@code false} when a client tick already CLAIMED or COMPLETED it:
	 * in that case the server must wait for the client tick, because the tick is
	 * already running and cannot be taken back without breaking the pairing.
	 */
	public static boolean cancelRound(Round round) {
		if (round.state.compareAndSet(OPEN, CANCELLED)) {
			cancelledRounds.incrementAndGet();
			return true;
		}
		return false;
	}

	/** Server ticks (rounds opened) admitted since the handshake was activated. */
	public static long admittedRounds() {
		return serverRounds.get() - roundsAtActivation;
	}

	/** Client ticks that completed a round since the handshake was activated. */
	public static long completedTicks() {
		return clientTicks.get() - ticksAtActivation;
	}

	/** Rounds cancelled before being served since the handshake was activated. */
	public static long cancelledRounds() {
		return cancelledRounds.get() - cancelledAtActivation;
	}

	/** Client ticks that were not admitted since the handshake was activated. */
	public static long unpairedTicks() {
		return unpairedTicks.get() - unpairedAtActivation;
	}

	/** Milliseconds since the handshake was activated; zero when it is not active. */
	public static long millisecondsSinceActivation() {
		long start = activatedAtNanos;
		if (!active || start == 0L) {
			return 0L;
		}
		return (System.nanoTime() - start) / 1_000_000L;
	}

	/** Milliseconds the client spent waiting for a round since activation. */
	public static long clientWaitMillis() {
		return (clientWaitNanos.get() - waitAtActivation) / 1_000_000L;
	}

	/** Milliseconds the client spent applying post-marker packets since activation. */
	public static long clientApplyMillis() {
		return (clientApplyNanos.get() - applyAtActivation) / 1_000_000L;
	}

	/**
	 * Client side: clears any admission left over from a tick that did not return
	 * normally.
	 *
	 * <p>Called at the start of every {@code Minecraft.tick()}, before the paired
	 * check. Without this, an exception thrown by a previous tick body could leave
	 * its round in the thread-local and a later unpaired tick would count it as
	 * completed.
	 */
	public static void beginTurn() {
		admitted.remove();
	}

	/**
	 * Client side: waits until the server has opened a round this client has not
	 * served yet, applies every pending packet and task, and then lets the tick
	 * run.
	 *
	 * <p>{@code stillPaired} is re-evaluated on every pass; it must report whether
	 * the server is still in a state that opens rounds (level loaded, mode on,
	 * server running and not paused). {@code pump} applies pending work on the
	 * calling thread and is called both while waiting and once more right after a
	 * round becomes available.
	 *
	 * <p>A round is claimable only after its end-of-tick marker has been observed.
	 * The marker is sent after every other packet of that server tick and before
	 * the round is opened, so seeing it proves the client already has the tick's
	 * packets queued. The pump then runs a second time, which applies those packets
	 * before the tick starts; without that second drain the client could begin a
	 * tick with part of the round still in its queue, and the per-entity target map
	 * would keep only the next packet seen later.
	 *
	 * <p>Returns without admitting a tick when the handshake is inactive or the
	 * pairing is lost. The caller checks {@link #hasAdmittedTurn()}: while robust
	 * mode is still active it cancels the tick instead of recording an unpaired
	 * client tick; when the mode was switched off it lets the normal tick run.
	 */
	public static void awaitTurn(BooleanSupplier stillPaired, Runnable pump) {
		if (!active || !stillPaired.getAsBoolean()) {
			return;
		}

		// A leftover round from a tick that never returned (an exception in the
		// tick body) must not be counted twice.
		admitted.remove();

		long waitStart = System.nanoTime();
		boolean admittedRound = false;
		try {
			while (true) {
				Round round = currentRound.get();
				boolean open = round != null && round.state.get() == OPEN;

				pump.run();
				if (!active || !stillPaired.getAsBoolean()) {
					return;
				}

				if (open && hasSeenTickMarker(round.number())) {
					// The marker is observed on the network thread after every packet
					// of the round has been enqueued. Draining again here applies them
					// on the client thread before the tick starts.
					long applyStart = System.nanoTime();
					pump.run();
					clientApplyNanos.addAndGet(System.nanoTime() - applyStart);

					if (!active || !stillPaired.getAsBoolean()) {
						return;
					}
					if (round.state.compareAndSet(OPEN, CLAIMED)) {
						admitted.set(round);
						admittedRound = true;
						return;
					}
				}

				// Either the current round is already completed/cancelled, or another
				// thread claimed it between the check and the CAS. Wait for the next
				// round instead of spinning on the same one.
				LockSupport.parkNanos(PARK_NANOS);
			}
		} finally {
			if (admittedRound) {
				clientWaitNanos.addAndGet(System.nanoTime() - waitStart);
			}
		}
	}

	/**
	 * Client side: counts the tick that was just admitted.
	 *
	 * <p>Safe for ticks that were never admitted (paused game, mode off, or a tick
	 * whose admission was revoked): those are counted as unpaired so the status
	 * report can expose them instead of silently treating them as paired.
	 */
	public static void completeTurn() {
		Round round = admitted.get();
		if (round == null) {
			unpairedTicks.incrementAndGet();
			return;
		}
		admitted.remove();
		if (round.state.compareAndSet(CLAIMED, COMPLETED)) {
			clientTicks.incrementAndGet();
		}
	}

	/**
	 * Client side: true when the current client tick has claimed a server round.
	 *
	 * <p>The client mixin uses this immediately after {@link #awaitTurn}: if the
	 * handshake is still active but the wait returned without an admission (pause,
	 * freeze, or a round cancelled before it could be claimed), the tick must be
	 * cancelled rather than run unpaired and recorded by Flashback.
	 */
	public static boolean hasAdmittedTurn() {
		return admitted.get() != null;
	}
}
