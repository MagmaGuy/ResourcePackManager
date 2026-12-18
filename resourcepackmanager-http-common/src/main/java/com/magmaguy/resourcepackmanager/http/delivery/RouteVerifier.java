package com.magmaguy.resourcepackmanager.http.delivery;

import com.magmaguy.resourcepackmanager.http.MagmaguyRspClient;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.security.SecureRandom;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * Decides whether a pack URL leads to this server, by sending a request that
 * carries a one-time value and checking that the request arrives here.
 *
 * <p>A status code from an outside probe cannot tell this server from another
 * one that happens to answer on the same address, and a server that cannot
 * fetch its own public address (no NAT hairpin) is still reachable from
 * outside. Watching for the one-time value on the serving side answers both:
 * the URL is ours only if the request reached us.</p>
 */
public final class RouteVerifier {

    public static final String QUERY_PARAMETER = "rspm-verify";

    /** What a check established. */
    public enum Outcome {
        /** A request sent from outside this network arrived here. */
        VERIFIED,
        /** A request this server sent to the URL arrived here; outside access was not checked. */
        VERIFIED_LOCALLY,
        /** The outside probe could not get an HTTP answer from the address. */
        BLOCKED,
        /** Something answered the outside probe, and it was not this server. */
        WRONG_DESTINATION,
        /** The check could not be carried out; says nothing about the route. */
        UNKNOWN
    }

    /**
     * @param status         the HTTP status the outside probe got, or 0 when it got none
     * @param reachedAddress whether the outside request got as far as the address: no answer from it,
     *                       a refused connection, no web answer, or an answer from something else.
     *                       False when the name did not resolve, the address was not public, or the
     *                       check itself could not run. Also false when the request arrived here and
     *                       got an answer other than 200: the address leads here, so it is not blamed.
     */
    public record Result(Outcome outcome, String detail, long atMillis, int status, boolean reachedAddress) {
        public Result(Outcome outcome, String detail, long atMillis) {
            this(outcome, detail, atMillis, 0, false);
        }

        public Result(Outcome outcome, String detail, long atMillis, int status) {
            this(outcome, detail, atMillis, status, false);
        }

        /** Whether the outside probe was served the URL (200 or 206). */
        public boolean outsideServed() {
            return status == 200 || status == 206;
        }

        public boolean usable() {
            return outcome == Outcome.VERIFIED || outcome == Outcome.VERIFIED_LOCALLY;
        }
    }

    /** The outside vantage point; in production the magmaguy.com probe. */
    @FunctionalInterface
    public interface OutsideProbe {
        MagmaguyRspClient.ProbeResult probe(String url) throws IOException;
    }

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final char[] ALPHABET = "abcdefghijklmnopqrstuvwxyz0123456789".toCharArray();
    private static final long OBSERVATION_GRACE_MILLIS = 1_500L;

    private final Map<String, CountDownLatch> pending = new ConcurrentHashMap<>();

    /** Called by the HTTP servers for every verification value they receive. */
    public boolean observe(String nonce) {
        CountDownLatch latch = nonce == null ? null : pending.get(nonce);
        if (latch == null) return false;
        latch.countDown();
        return true;
    }

    /** Reads the verification value out of a raw query string, or null. */
    public static String nonceFromQuery(String rawQuery) {
        if (rawQuery == null) return null;
        for (String part : rawQuery.split("&")) {
            if (part.startsWith(QUERY_PARAMETER + "=")) return part.substring(QUERY_PARAMETER.length() + 1);
        }
        return null;
    }

    /** Adds the verification value to a URL as a query parameter. */
    public static String withQueryNonce(String url, String nonce) {
        int fragment = url.indexOf('#');
        String base = fragment < 0 ? url : url.substring(0, fragment);
        return base + (base.indexOf('?') < 0 ? "?" : "&") + QUERY_PARAMETER + "=" + nonce;
    }

    /**
     * Asks the outside probe to request the URL and waits for that request to arrive here.
     *
     * @param urlForNonce builds the URL to request from a fresh one-time value
     */
    public Result verifyFromOutside(Function<String, String> urlForNonce, OutsideProbe probe) {
        return verifyFromOutside(urlForNonce, probe, false);
    }

    /**
     * As {@link #verifyFromOutside(Function, OutsideProbe)}, for an address that leads through a
     * front-end to a listener that only accepts connections carrying a PROXY header.
     *
     * @param throughFrontEnd whether this server's listener requires the PROXY header, so that an
     *                        outside request can only reach it through the front-end at the address
     */
    public Result verifyFromOutside(Function<String, String> urlForNonce, OutsideProbe probe,
                                    boolean throughFrontEnd) {
        if (probe == null) return result(Outcome.UNKNOWN, "no outside check is available");
        String nonce = newNonce();
        CountDownLatch latch = new CountDownLatch(1);
        pending.put(nonce, latch);
        try {
            MagmaguyRspClient.ProbeResult answer;
            try {
                answer = probe.probe(urlForNonce.apply(nonce));
            } catch (IOException | RuntimeException failure) {
                return result(Outcome.UNKNOWN, "magmaguy.com could not be reached for the outside check"
                        + detail(failure.getMessage()));
            }
            boolean observed = await(latch);
            return classify(answer, observed, throughFrontEnd);
        } finally {
            pending.remove(nonce);
        }
    }

    /**
     * Sends a request carrying a one-time value to one of this server's own listener addresses
     * and reports whether it arrived here.
     *
     * <p>The destination must already be established as this server's own: the caller passes a
     * resolved address it took from its bound listeners, not a name and not anything a client
     * supplied unchecked. The request goes to exactly that address.</p>
     *
     * @param ownListener a resolved address of a listener of this process
     * @param pathPrefix  the path the one-time value is appended to
     */
    public boolean reachesThisServer(InetSocketAddress ownListener, String pathPrefix, PinnedTransport transport,
                                     int timeoutMillis) {
        if (ownListener == null || ownListener.isUnresolved() || transport == null) return false;
        String nonce = newNonce();
        CountDownLatch latch = new CountDownLatch(1);
        pending.put(nonce, latch);
        try {
            transport.get(ownListener, pathPrefix + nonce, timeoutMillis);
            return latch.getCount() == 0 || await(latch);
        } catch (IOException | RuntimeException unreachable) {
            return latch.getCount() == 0;
        } finally {
            pending.remove(nonce);
        }
    }

    /** The decision itself, separated from I/O so every combination can be tested. */
    public static Result classify(MagmaguyRspClient.ProbeResult answer, boolean observedHere) {
        return classify(answer, observedHere, false);
    }

    /** @param throughFrontEnd see {@link #verifyFromOutside(Function, OutsideProbe, boolean)} */
    public static Result classify(MagmaguyRspClient.ProbeResult answer, boolean observedHere,
                                  boolean throughFrontEnd) {
        if (answer == null) return result(Outcome.UNKNOWN, "the outside check returned nothing");
        String reason = answer.reasonOrNull();
        boolean ok = answer.reachable() && (answer.status() == 200 || answer.status() == 206);
        if (observedHere) {
            return ok ? result(Outcome.VERIFIED, "an outside request arrived here (HTTP " + answer.status() + ")")
                    : result(Outcome.UNKNOWN, "an outside request arrived here but got HTTP " + answer.status());
        }
        if (reason == null) {
            return new Result(Outcome.WRONG_DESTINATION, "the address answered an outside request with HTTP "
                    + answer.status() + ", but that request never arrived at this server", System.currentTimeMillis(),
                    answer.status(), true);
        }
        return switch (reason) {
            case "CONNECT_TIMEOUT" -> reached(
                    "no answer from outside: the port is closed, filtered or not forwarded");
            case "CONNECT_FAILED" -> reached(
                    "connection refused from outside: nothing listens on that address and port");
            case "FETCH_FAILED" -> reached(throughFrontEnd
                    ? "the front-end at this address accepts connections but passes no web request on; it may"
                            + " forward only Minecraft traffic. This server's port only accepts connections that"
                            + " carry the PROXY header the front-end adds, so downloads have to come through it too"
                    : "the port opens from outside but answers no web request: a filter or tunnel in front of it"
                            + " may pass only Minecraft, or another proxy plugin takes the connections first");
            case "ENOTFOUND" -> result(Outcome.BLOCKED, "the host name does not resolve");
            case "PRIVATE_HOST_REJECTED" -> result(Outcome.BLOCKED, "the address is not a public one");
            default -> result(Outcome.UNKNOWN, "the outside check could not run (" + reason + ")");
        };
    }

    private static boolean await(CountDownLatch latch) {
        try {
            return latch.await(OBSERVATION_GRACE_MILLIS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static Result result(Outcome outcome, String detail) {
        return new Result(outcome, detail, System.currentTimeMillis());
    }

    /** The outside request reached the address and was not served there. */
    private static Result reached(String detail) {
        return new Result(Outcome.BLOCKED, detail, System.currentTimeMillis(), 0, true);
    }

    private static String detail(String message) {
        return message == null || message.isBlank() ? "" : " (" + message + ")";
    }

    static String newNonce() {
        char[] value = new char[32];
        for (int index = 0; index < value.length; index++) value[index] = ALPHABET[RANDOM.nextInt(ALPHABET.length)];
        return new String(value);
    }
}
