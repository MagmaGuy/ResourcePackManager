package com.magmaguy.resourcepackmanager.http.delivery;

import com.magmaguy.resourcepackmanager.http.MagmaguyRspClient.ProbeResult;
import com.magmaguy.resourcepackmanager.http.delivery.RouteVerifier.Outcome;
import org.junit.jupiter.api.Test;

import java.io.IOException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RouteVerifierTest {

    private static String nonceOf(String url) {
        return url.substring(url.lastIndexOf('=') + 1);
    }

    @Test
    void anOutsideRequestSeenArrivingVerifiesTheRoute() {
        RouteVerifier verifier = new RouteVerifier();
        RouteVerifier.Result result = verifier.verifyFromOutside(
                nonce -> RouteVerifier.withQueryNonce("http://203.0.113.5:25565/rspm.zip", nonce),
                url -> {
                    // The probe's request reaches this server, which reports the value it carried.
                    assertTrue(verifier.observe(nonceOf(url)));
                    return new ProbeResult(true, 200, 40, null);
                });
        assertEquals(Outcome.VERIFIED, result.outcome());
        assertTrue(result.usable());
    }

    @Test
    void aStatusCodeAloneDoesNotProveTheRouteIsOurs() {
        RouteVerifier verifier = new RouteVerifier();
        // Some other machine on that address answered 200; nothing arrived here.
        RouteVerifier.Result result = verifier.verifyFromOutside(nonce -> "http://203.0.113.5/x?v=" + nonce,
                url -> new ProbeResult(true, 200, 40, null));
        assertEquals(Outcome.WRONG_DESTINATION, result.outcome());
        assertFalse(result.usable());
    }

    @Test
    void aPortThatOpensButAnswersNoWebRequestNamesEveryLikelyCause() {
        String detail = RouteVerifier.classify(new ProbeResult(false, 0, 3, "FETCH_FAILED"), false).detail();
        // Not only a filter: another proxy plugin that takes connections first looks the same from outside.
        assertTrue(detail.contains("filter or tunnel"), detail);
        assertTrue(detail.contains("another proxy plugin"), detail);
        assertFalse(detail.contains("only passes Minecraft"), "the outside check cannot tell which: " + detail);
    }

    @Test
    void aClosedPortIsBlockedAndAnUnavailableProbeIsUnknown() {
        assertEquals(Outcome.BLOCKED, RouteVerifier.classify(new ProbeResult(false, 0, 5000, "CONNECT_TIMEOUT"), false).outcome());
        assertEquals(Outcome.BLOCKED, RouteVerifier.classify(new ProbeResult(false, 0, 3, "CONNECT_FAILED"), false).outcome());
        assertEquals(Outcome.BLOCKED, RouteVerifier.classify(new ProbeResult(false, 0, 3, "FETCH_FAILED"), false).outcome());
        assertEquals(Outcome.BLOCKED, RouteVerifier.classify(new ProbeResult(false, 0, 3, "ENOTFOUND"), false).outcome());
        assertEquals(Outcome.BLOCKED, RouteVerifier.classify(new ProbeResult(false, 0, 0, "PRIVATE_HOST_REJECTED"), false).outcome());
        assertEquals(Outcome.UNKNOWN, RouteVerifier.classify(new ProbeResult(false, 0, 0, "RATE_LIMITED"), false).outcome());
        assertEquals(Outcome.UNKNOWN, RouteVerifier.classify(new ProbeResult(false, 0, 0, "HTTP_503"), false).outcome());
        assertEquals(Outcome.UNKNOWN, RouteVerifier.classify(null, false).outcome());

        RouteVerifier verifier = new RouteVerifier();
        assertEquals(Outcome.UNKNOWN, verifier.verifyFromOutside(nonce -> "http://x/" + nonce, url -> {
            throw new IOException("magmaguy.com is down");
        }).outcome());
        assertEquals(Outcome.UNKNOWN, verifier.verifyFromOutside(nonce -> "http://x/" + nonce, null).outcome());
    }

    @Test
    void aRequestThatArrivedButWasAnsweredBadlyIsNotVerified() {
        assertEquals(Outcome.UNKNOWN, RouteVerifier.classify(new ProbeResult(true, 404, 10, null), true).outcome());
        assertEquals(Outcome.WRONG_DESTINATION, RouteVerifier.classify(new ProbeResult(true, 404, 10, null), false).outcome());
    }

    @Test
    void onlyAValueFromACheckInProgressIsObserved() {
        RouteVerifier verifier = new RouteVerifier();
        assertFalse(verifier.observe("neverissued0123456789"));
        assertFalse(verifier.observe(null));
        String[] seen = new String[1];
        verifier.verifyFromOutside(nonce -> {
            seen[0] = nonce;
            return "http://x/" + nonce;
        }, url -> new ProbeResult(false, 0, 0, "CONNECT_TIMEOUT"));
        assertFalse(verifier.observe(seen[0]), "a finished check's value is spent");
    }

    @Test
    void theValueTravelsAsAQueryParameter() {
        assertEquals("https://p.example.com/rspm.zip?rspm-verify=abc",
                RouteVerifier.withQueryNonce("https://p.example.com/rspm.zip", "abc"));
        assertEquals("https://p.example.com/pack?a=1&rspm-verify=abc",
                RouteVerifier.withQueryNonce("https://p.example.com/pack?a=1#frag", "abc"));
        assertEquals("abc", RouteVerifier.nonceFromQuery("a=1&rspm-verify=abc"));
        assertNull(RouteVerifier.nonceFromQuery("a=1"));
        assertNull(RouteVerifier.nonceFromQuery(null));
    }
}
