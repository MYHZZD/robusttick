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
 * <p>Before the admitted tick runs, {@code pump} is invoked once more. It
 * applies everything the client has received so far (packets and deferred
 * tasks) on the calling thread, so the tick begins with the world state the
 * server produced, not the state from before the packets arrived. The pump also
 * runs while the client waits, so a parked client can still acknowledge packets
 * the server is waiting for.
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
		active = value;
		if (value) {
			activatedAtNanos = System.nanoTime();
			roundsAtActivation = serverRounds.get();
			ticksAtActivation = clientTicks.get();
			cancelledAtActivation = cancelledRounds.get();
			unpairedAtActivation = unpairedTicks.get();
		} else {
			currentRound.set(null);
		}
	}

	/** True while robust mode owns the client tick. */
	public static boolean isActive() {
		return active;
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
	 * round becomes available, so the tick never starts on a state that predates
	 * the packets the server sent for that round.
	 *
	 * <p>Returns without admitting a tick when the handshake is inactive or the
	 * pairing is lost; the caller then runs the tick unpaired, which is counted
	 * by {@link #completeTurn()}.
	 */
	public static void awaitTurn(BooleanSupplier stillPaired, Runnable pump) {
		if (!active || !stillPaired.getAsBoolean()) {
			return;
		}

		// A leftover round from a tick that never returned (an exception in the
		// tick body) must not be counted twice.
		admitted.remove();

		while (true) {
			Round round = currentRound.get();
			boolean open = round != null && round.state.get() == OPEN;

			pump.run();
			if (!active || !stillPaired.getAsBoolean()) {
				return;
			}

			if (open && round.state.compareAndSet(OPEN, CLAIMED)) {
				admitted.set(round);
				return;
			}

			// Either the current round is already completed/cancelled, or another
			// thread claimed it between the check and the CAS. Wait for the next
			// round instead of spinning on the same one.
			LockSupport.parkNanos(PARK_NANOS);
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
}
