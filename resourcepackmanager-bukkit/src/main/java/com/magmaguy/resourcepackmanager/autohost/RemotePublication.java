package com.magmaguy.resourcepackmanager.autohost;

/**
 * What magmaguy.com is known to hold for this server: a session, and the hash of the pack that a check or an
 * upload confirmed that session has. The two are kept as one fact, because either one alone says nothing: a
 * session opened again after it expired holds no pack until it is checked, whatever was uploaded to it or to the
 * session before it.
 *
 * <p>Kept apart, as a session id and a "last published hash", they once said a freshly opened session held the
 * pack because the hash still matched the pack that an earlier session had been given: hosting was reported as
 * working, and every player was sent a link with nothing behind it.</p>
 */
final class RemotePublication {
    private record Held(String session, String sha1) {
    }

    private volatile Held held;
    /** When the host last answered a check, an upload or a report about the pack. */
    private volatile long reportedNanos;

    /** A check or an upload confirmed that this session holds this pack. */
    void confirmed(String session, String sha1) {
        reported();
        held = session == null || sha1 == null ? null : new Held(session, sha1);
    }

    /** The host answered the regular report that this server still uses the pack. */
    void reported() {
        reportedNanos = System.nanoTime();
    }

    /** Whether the last answered contact about the pack is longer ago than this. */
    boolean lastReportOlderThan(long nanos) {
        return System.nanoTime() - reportedNanos > nanos;
    }

    /**
     * Nothing is known to be held any more: the session was lost, or one was opened or resumed and has not been
     * checked yet. A session id that comes back after an expiry is a session to check again, not the one that was
     * confirmed.
     */
    void forget() {
        held = null;
    }

    /** Whether the session in use now is the one confirmed to hold this pack. */
    boolean holds(String sessionInUse, String sha1) {
        Held known = held;
        return known != null && sessionInUse != null && sha1 != null
                && known.session().equals(sessionInUse) && known.sha1().equals(sha1);
    }

    /** The hash confirmed for the session in use now, or null. */
    String heldBy(String sessionInUse) {
        Held known = held;
        return known != null && known.session().equals(sessionInUse) ? known.sha1() : null;
    }
}
