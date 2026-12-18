package com.magmaguy.resourcepackmanager.autohost;

import java.util.function.LongSupplier;

/**
 * When a failed self-host check is run again, so an admin who opens the port, or a proxy that
 * names a new address, does not need a restart.
 *
 * <p>Each check asks magmaguy.com for an outside request, so retries back off: five minutes,
 * then doubling up to an hour. A new address from the proxy is tried two minutes after the last
 * check and starts the backoff over, also when it arrives while a check is running. Nothing is
 * retried before a check failed, and a passed check is not retried.</p>
 */
final class SelfHostRecheck {

    static final long FIRST_RETRY_MILLIS = 5L * 60L * 1000L;
    static final long MAX_RETRY_MILLIS = 60L * 60L * 1000L;
    static final long NEW_CANDIDATE_GAP_MILLIS = 2L * 60L * 1000L;

    private final LongSupplier clock;
    private int failures;
    private long lastAttemptMillis = -1L;
    private long nextAttemptMillis = -1L;
    /** A check has read the candidate hosts and not finished yet. */
    private boolean attempting;
    /** The proxy named a new address while {@link #attempting}. */
    private boolean candidateDuringAttempt;

    SelfHostRecheck() {
        this(System::currentTimeMillis);
    }

    SelfHostRecheck(LongSupplier clock) {
        this.clock = clock;
    }

    synchronized boolean due() {
        return nextAttemptMillis >= 0 && clock.getAsLong() >= nextAttemptMillis;
    }

    /**
     * A check is about to read the candidate hosts. A new address that arrives after this point is not part
     * of it, so a failure of this check still tries that address two minutes later.
     */
    synchronized void attemptStarted() {
        attempting = true;
        candidateDuringAttempt = false;
    }

    /** A repeated check failed: the backoff grows. */
    synchronized void failed() {
        scheduleAfterFailure(failures + 1);
    }

    /**
     * The lifecycle's startup check failed. Startup runs again after magmaguy.com drops the session, and its
     * failure starts the schedule fresh instead of adding to failures from before.
     */
    synchronized void startupFailed() {
        scheduleAfterFailure(1);
    }

    private void scheduleAfterFailure(int failureCount) {
        long now = clock.getAsLong();
        lastAttemptMillis = now;
        if (attempting && candidateDuringAttempt) {
            // A new address came too late for this check: it is tried soon, and its own backoff starts over.
            failures = 0;
            nextAttemptMillis = now + NEW_CANDIDATE_GAP_MILLIS;
        } else {
            failures = Math.min(failureCount, 31);
            long delay = FIRST_RETRY_MILLIS << Math.min(failures - 1, 10);
            nextAttemptMillis = now + Math.min(MAX_RETRY_MILLIS, delay);
        }
        attempting = false;
        candidateDuringAttempt = false;
    }

    synchronized void passed() {
        attempting = false;
        candidateDuringAttempt = false;
        failures = 0;
        lastAttemptMillis = clock.getAsLong();
        nextAttemptMillis = -1L;
    }

    /** The proxy named an address not checked yet. */
    synchronized void newCandidate() {
        if (attempting) candidateDuringAttempt = true;
        if (nextAttemptMillis < 0) return;
        failures = 0;
        nextAttemptMillis = Math.min(nextAttemptMillis, lastAttemptMillis + NEW_CANDIDATE_GAP_MILLIS);
    }

    synchronized void reset() {
        attempting = false;
        candidateDuringAttempt = false;
        failures = 0;
        lastAttemptMillis = -1L;
        nextAttemptMillis = -1L;
    }

    /** When the next check runs, or a negative value when none is planned. */
    synchronized long nextAttemptMillis() {
        return nextAttemptMillis;
    }
}
