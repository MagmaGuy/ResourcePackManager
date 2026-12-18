package com.magmaguy.resourcepackmanager.autohost;

import java.util.function.LongSupplier;

/**
 * When a failed self-host check is run again, so an admin who opens the port, or a proxy that
 * names a new address, does not need a restart.
 *
 * <p>Each check asks magmaguy.com for an outside request, so retries back off: five minutes,
 * then doubling up to an hour. A new address from the proxy is tried two minutes after the last
 * check and starts the backoff over. Nothing is retried before a check failed, and a passed
 * check is not retried.</p>
 */
final class SelfHostRecheck {

    static final long FIRST_RETRY_MILLIS = 5L * 60L * 1000L;
    static final long MAX_RETRY_MILLIS = 60L * 60L * 1000L;
    static final long NEW_CANDIDATE_GAP_MILLIS = 2L * 60L * 1000L;

    private final LongSupplier clock;
    private int failures;
    private long lastAttemptMillis = -1L;
    private long nextAttemptMillis = -1L;

    SelfHostRecheck() {
        this(System::currentTimeMillis);
    }

    SelfHostRecheck(LongSupplier clock) {
        this.clock = clock;
    }

    synchronized boolean due() {
        return nextAttemptMillis >= 0 && clock.getAsLong() >= nextAttemptMillis;
    }

    synchronized void failed() {
        long now = clock.getAsLong();
        failures = Math.min(failures + 1, 31);
        long delay = FIRST_RETRY_MILLIS << Math.min(failures - 1, 10);
        lastAttemptMillis = now;
        nextAttemptMillis = now + Math.min(MAX_RETRY_MILLIS, delay);
    }

    synchronized void passed() {
        failures = 0;
        lastAttemptMillis = clock.getAsLong();
        nextAttemptMillis = -1L;
    }

    /** The proxy named an address not checked yet. */
    synchronized void newCandidate() {
        if (nextAttemptMillis < 0) return;
        failures = 0;
        nextAttemptMillis = Math.min(nextAttemptMillis, lastAttemptMillis + NEW_CANDIDATE_GAP_MILLIS);
    }

    synchronized void reset() {
        failures = 0;
        lastAttemptMillis = -1L;
        nextAttemptMillis = -1L;
    }

    /** When the next check runs, or a negative value when none is planned. */
    synchronized long nextAttemptMillis() {
        return nextAttemptMillis;
    }
}
