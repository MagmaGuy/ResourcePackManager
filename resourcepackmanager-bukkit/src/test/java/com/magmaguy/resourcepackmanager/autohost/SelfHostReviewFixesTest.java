package com.magmaguy.resourcepackmanager.autohost;

import com.magmaguy.resourcepackmanager.http.delivery.RouteVerifier;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The decisions around a repeated self-host check and the fallback used when magmaguy.com is unreachable.
 * AutoHost runs them against Bukkit and the network; these tests cover the decisions themselves.
 */
class SelfHostReviewFixesTest {

    private static final RouteVerifier.Result UNREACHABLE =
            new RouteVerifier.Result(RouteVerifier.Outcome.UNKNOWN, "magmaguy.com could not be reached", 0L);

    private static SelfHostRouteReport onlyFromInside(String label, String url, boolean fromProxy) {
        return AutoHost.decideRoute(label, url, UNREACHABLE, () -> null).withFromProxy(fromProxy);
    }

    @Test
    void anAddressFromTheProxyIsNeverUsedUncheckedWhenMagmaguyComIsUnreachable() {
        SelfHostRouteReport listed = onlyFromInside("self-host port 25900, address from the proxy",
                "http://play.example.net:25900/rspm.zip", true);
        assertTrue(listed.provenFromHere(), "this server downloads it, e.g. through NAT loopback or a private DNS answer");
        assertNull(AutoHost.unverifiedFallback(List.of(listed)), "only the outside check may confirm a proxy-listed host");

        SelfHostRouteReport detected = onlyFromInside("self-host port 25900", "http://203.0.113.50:25900/rspm.zip", false);
        assertSame(detected, AutoHost.unverifiedFallback(List.of(listed, detected)),
                "the detected address keeps the 2.4.17 fallback");
    }

    @Test
    void aRecheckThatPassesAddsTheRouteWithoutSendingThePackAgain() {
        assertEquals(AutoHost.SelfHostApply.ADD_ROUTE, AutoHost.selfHostApply(true, true));
        assertFalse(AutoHost.SelfHostApply.ADD_ROUTE.resendsPack());
        assertEquals(AutoHost.SelfHostApply.COMMIT, AutoHost.selfHostApply(false, true));
        assertTrue(AutoHost.SelfHostApply.COMMIT.resendsPack());
    }

    @Test
    void aRecheckThatFailsKeepsTheDeliveryPlayersHave() {
        assertEquals(AutoHost.SelfHostApply.KEEP_DELIVERY, AutoHost.selfHostApply(true, false));
        assertTrue(AutoHost.SelfHostApply.KEEP_DELIVERY.keepsDoneAndRemote());
        assertEquals(AutoHost.SelfHostApply.TEAR_DOWN, AutoHost.selfHostApply(false, false));
        assertFalse(AutoHost.SelfHostApply.TEAR_DOWN.keepsDoneAndRemote());
    }

    @Test
    void failedChecksAreRetriedOnlyOnABackendThatPrefersSelfHosting() {
        // network, uploadRejected, selfHostForce, preferSelfHost, selfHostEnabled
        assertTrue(AutoHost.selfHostRecheckApplies(true, false, false, true, true));
        assertFalse(AutoHost.selfHostRecheckApplies(false, false, false, true, true),
                "a standalone server checks once per lifecycle, as in 2.4.17");
        assertFalse(AutoHost.selfHostRecheckApplies(true, true, false, true, true),
                "an oversized pack retries self-hosting through its own loop");
        assertFalse(AutoHost.selfHostRecheckApplies(true, false, true, true, true), "forced self-hosting is not checked");
        assertFalse(AutoHost.selfHostRecheckApplies(true, false, false, false, true), "preferSelfHost: false");
        assertFalse(AutoHost.selfHostRecheckApplies(true, false, false, true, false), "selfHostEnabled: false");
    }

    @Test
    void aHostIsFromTheProxyOnlyWhenThisServerDidNotDetectItItself() {
        List<String> listed = List.of("play.example.net", "198.51.7.20");
        assertFalse(AutoHost.fromProxy("198.51.7.20", listed, "198.51.7.20"),
                "the detected address keeps the unchecked fallback even when a proxy lists it too");
        assertFalse(AutoHost.fromProxy("PLAY.example.net", listed, " play.EXAMPLE.net "),
                "detection matches in any case");
        assertTrue(AutoHost.fromProxy("play.example.net", listed, "10.0.0.5"),
                "detection found only a private address; the host came from the proxy");
        assertTrue(AutoHost.fromProxy("play.example.net", listed, null));
        assertTrue(AutoHost.fromProxy("Play.Example.NET", listed, "10.0.0.5"), "the proxy's list matches in any case");
        assertFalse(AutoHost.fromProxy("203.0.113.50", listed, "10.0.0.5"), "not in any proxy's list");
        assertFalse(AutoHost.fromProxy(null, listed, null));
    }

    @Test
    void theRetryLoopRunsACheckOnlyWhenStatusSaysOneIsPlannedAndItIsDue() {
        java.util.concurrent.atomic.AtomicLong now = new java.util.concurrent.atomic.AtomicLong(1_000_000L);
        SelfHostRecheck recheck = new SelfHostRecheck(now::get);
        // recheck, done, selfHostInUse, applies
        assertFalse(AutoHost.selfHostRecheckDue(recheck, true, false, true), "nothing failed yet");
        recheck.failed();
        assertFalse(AutoHost.selfHostRecheckDue(recheck, true, false, true), "not due yet");
        now.addAndGet(SelfHostRecheck.FIRST_RETRY_MILLIS);
        assertTrue(AutoHost.selfHostRecheckDue(recheck, true, false, true));
        assertFalse(AutoHost.selfHostRecheckDue(recheck, false, false, true), "delivery not done");
        assertFalse(AutoHost.selfHostRecheckDue(recheck, true, true, true), "self-hosting in use");
        assertFalse(AutoHost.selfHostRecheckDue(recheck, true, false, false), "rechecks do not apply");
    }

    @Test
    void statusNamesTheNextCheckOnlyWhileARetryIsPlanned() {
        long next = 1_000_000L;
        // next, done, selfHostInUse, applies
        assertEquals(next, AutoHost.nextSelfHostCheckMillis(next, true, false, true));
        assertTrue(AutoHost.nextSelfHostCheckMillis(-1L, true, false, true) < 0, "nothing failed");
        assertTrue(AutoHost.nextSelfHostCheckMillis(next, false, false, true) < 0, "delivery not done");
        assertTrue(AutoHost.nextSelfHostCheckMillis(next, true, true, true) < 0, "self-hosting in use");
        assertTrue(AutoHost.nextSelfHostCheckMillis(next, true, false, false) < 0, "a standalone server");
    }

    @Test
    void aPackServerStartFailureIsWarnedOncePerReason() {
        String first = AutoHost.selfHostServerFailureWarning("Address already in use", null);
        assertTrue(first != null && first.startsWith("Self-host fallback failed") && first.contains("Address already in use"),
                String.valueOf(first));
        assertNull(AutoHost.selfHostServerFailureWarning("Address already in use", "Address already in use"),
                "the same failure again stays quiet");
        assertTrue(AutoHost.selfHostServerFailureWarning("Permission denied", "Address already in use") != null,
                "a new reason is reported");
        assertTrue(AutoHost.selfHostServerFailureWarning(null, "Address already in use") != null);
        assertNull(AutoHost.selfHostServerFailureWarning(null, "null"), "a failure with no message is one reason");
    }

    @Test
    void aRetryIsPlannedOnlyWhileTheRetryLoopRunsIt() {
        // planned, done, selfHostInUse, applies
        assertTrue(AutoHost.selfHostRetryPlanned(true, true, false, true));
        assertFalse(AutoHost.selfHostRetryPlanned(false, true, false, true), "no failure recorded");
        assertFalse(AutoHost.selfHostRetryPlanned(true, false, false, true), "the retry loop runs only once delivery is done");
        assertFalse(AutoHost.selfHostRetryPlanned(true, true, true, true), "self-hosting is already in use");
        assertFalse(AutoHost.selfHostRetryPlanned(true, true, false, false), "rechecks do not apply here");
    }
}
