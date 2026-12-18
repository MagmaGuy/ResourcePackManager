package com.magmaguy.resourcepackmanager.autohost;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SelfHostRecheckTest {

    private static final long MINUTE = 60_000L;
    private final AtomicLong now = new AtomicLong(1_000_000L);
    private final SelfHostRecheck recheck = new SelfHostRecheck(now::get);

    private void advance(long millis) {
        now.addAndGet(millis);
    }

    /** Minutes from now until the next check is due. */
    private long waitMinutes() {
        long start = now.get();
        long minutes = 0;
        while (!recheck.due()) {
            advance(MINUTE);
            minutes++;
            if (minutes > 24 * 60) throw new AssertionError("never due");
        }
        now.set(start);
        return minutes;
    }

    @Test
    void nothingIsRetriedBeforeACheckFailed() {
        assertFalse(recheck.due());
        advance(24 * 60 * MINUTE);
        assertFalse(recheck.due());
    }

    @Test
    void aFailedCheckIsRetriedWithBackoffNeverMoreOftenThanEveryFiveMinutes() {
        long[] expected = {5, 10, 20, 40, 60, 60, 60};
        for (long minutes : expected) {
            recheck.failed();
            assertFalse(recheck.due(), "never straight after a failure");
            assertEquals(minutes, waitMinutes());
            advance(minutes * MINUTE);
        }
    }

    @Test
    void aPassedCheckIsNotRetried() {
        recheck.failed();
        advance(5 * MINUTE);
        recheck.passed();
        advance(24 * 60 * MINUTE);
        assertFalse(recheck.due());
    }

    @Test
    void aNewAddressFromTheProxyIsTriedSoonAndRestartsTheBackoff() {
        for (int i = 0; i < 4; i++) recheck.failed(); // next one would be 40 minutes out
        advance(30_000L);
        recheck.newCandidate();
        assertEquals(2, waitMinutes(), "soon, but never sooner than two minutes after the last check");
        advance(2 * MINUTE);
        recheck.failed();
        assertEquals(5, waitMinutes(), "the backoff starts over for the new address");
    }

    @Test
    void aNewAddressThatArrivesDuringARunningCheckIsTriedTwoMinutesAfterIt() {
        recheck.failed();
        advance(5 * MINUTE);
        assertTrue(recheck.due());
        recheck.attemptStarted(); // the check reads the candidates here
        advance(10_000L);
        recheck.newCandidate(); // too late for this check
        advance(20_000L);
        recheck.failed();
        assertEquals(2, waitMinutes(), "the new address is not left waiting out the backoff");
        advance(2 * MINUTE);
        recheck.attemptStarted();
        recheck.failed();
        assertEquals(5, waitMinutes(), "the backoff starts over for the new address");
    }

    @Test
    void aCheckWithoutANewAddressKeepsTheBackoff() {
        recheck.failed();
        advance(5 * MINUTE);
        recheck.attemptStarted();
        recheck.failed();
        assertEquals(10, waitMinutes());
    }

    @Test
    void aStartupAttemptStartsTheScheduleFresh() {
        // Rechecks failed earlier; then magmaguy.com dropped the session and startup ran again.
        for (int i = 0; i < 3; i++) {
            recheck.attemptStarted();
            recheck.failed();
        }
        recheck.attemptStarted();
        recheck.startupFailed();
        assertEquals(5, waitMinutes(), "earlier failures do not count toward this one");
        advance(5 * MINUTE);
        recheck.attemptStarted();
        recheck.failed();
        assertEquals(10, waitMinutes());
    }

    @Test
    void aNewAddressDuringTheStartupAttemptIsTriedTwoMinutesAfterIt() {
        recheck.attemptStarted();
        recheck.newCandidate();
        recheck.startupFailed();
        assertEquals(2, waitMinutes());
    }

    @Test
    void aNewAddressBeforeAnyCheckDoesNotStartOne() {
        // The lifecycle's own first check runs anyway and will include the address.
        recheck.newCandidate();
        advance(24 * 60 * MINUTE);
        assertFalse(recheck.due());
    }

    @Test
    void aNewLifecycleForgetsEverything() {
        recheck.failed();
        recheck.reset();
        advance(24 * 60 * MINUTE);
        assertFalse(recheck.due());
        assertTrue(recheck.nextAttemptMillis() < 0);
    }
}
