package com.magmaguy.resourcepackmanager.autohost;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the remote host is known to hold, through the sequences that once went wrong. The calls are the ones
 * AutoHost makes: {@code forget} when a session is lost and again when one is opened, {@code confirmed} after a
 * hash check or an upload succeeded.
 */
final class RemotePublicationTest {
    private static final String PACK = "a".repeat(40);
    private static final String OTHER_PACK = "b".repeat(40);
    private final RemotePublication publication = new RemotePublication();

    @Test
    void aSessionHoldsThePackOnlyOnceItWasConfirmed() {
        assertFalse(publication.holds("first", PACK));

        publication.confirmed("first", PACK);

        assertTrue(publication.holds("first", PACK));
        assertFalse(publication.holds("first", OTHER_PACK), "another pack");
        assertFalse(publication.holds(null, PACK), "no session in use");
        assertEquals(PACK, publication.heldBy("first"));
    }

    /**
     * The registration expires, a new session is opened, and its upload fails. The hash still matches the pack the
     * old session had, and the new session has nothing: it must not count as holding the pack, at the next
     * attempt or for any player in between.
     */
    @Test
    void aNewSessionWhoseUploadFailedHoldsNothing() {
        publication.confirmed("first", PACK);

        publication.forget(); // the keep-alive found the session gone
        publication.forget(); // a new session is opened; the upload that follows fails

        assertFalse(publication.holds("second", PACK));
        assertNull(publication.heldBy("second"));

        publication.confirmed("second", PACK); // the retry uploads
        assertTrue(publication.holds("second", PACK));
    }

    /** The host can hand the same id back after an expiry; it is a session to check again all the same. */
    @Test
    void theSameIdOpenedAgainAfterAnExpiryHoldsNothingUntilChecked() {
        publication.confirmed("first", PACK);

        publication.forget();

        assertFalse(publication.holds("first", PACK));
    }

    /** While a replacement is still uploading, the session in use is not the one that was confirmed. */
    @Test
    void whatAnEarlierSessionHeldDoesNotCountForTheSessionInUse() {
        publication.confirmed("first", PACK);

        assertFalse(publication.holds("second", PACK));
        assertNull(publication.heldBy("second"));
    }

    @Test
    void aConfirmationWithoutASessionOrAHashConfirmsNothing() {
        publication.confirmed(null, PACK);
        assertFalse(publication.holds("first", PACK));

        publication.confirmed("first", null);
        assertFalse(publication.holds("first", PACK));
    }
}
