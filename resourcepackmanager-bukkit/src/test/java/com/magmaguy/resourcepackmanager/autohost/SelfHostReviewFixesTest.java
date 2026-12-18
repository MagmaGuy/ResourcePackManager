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
    void aRetryIsPlannedOnlyWhileTheRetryLoopRunsIt() {
        // planned, done, selfHostInUse, applies
        assertTrue(AutoHost.selfHostRetryPlanned(true, true, false, true));
        assertFalse(AutoHost.selfHostRetryPlanned(false, true, false, true), "no failure recorded");
        assertFalse(AutoHost.selfHostRetryPlanned(true, false, false, true), "the retry loop runs only once delivery is done");
        assertFalse(AutoHost.selfHostRetryPlanned(true, true, true, true), "self-hosting is already in use");
        assertFalse(AutoHost.selfHostRetryPlanned(true, true, false, false), "rechecks do not apply here");
    }
}
