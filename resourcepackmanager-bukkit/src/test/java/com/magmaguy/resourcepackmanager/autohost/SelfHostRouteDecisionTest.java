package com.magmaguy.resourcepackmanager.autohost;

import com.magmaguy.resourcepackmanager.http.MagmaguyRspClient.ProbeResult;
import com.magmaguy.resourcepackmanager.http.delivery.RouteVerifier;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The verdict on a self-hosted route for each combination of the outside check and this
 * server's own download through its public address.
 */
class SelfHostRouteDecisionTest {

    private static final String URL = "http://203.0.113.5:25565/rspm-pack/x.zip";

    private static RouteVerifier.Result outside(ProbeResult answer, boolean arrivedHere) {
        return RouteVerifier.classify(answer, arrivedHere);
    }

    @Test
    void noHairpinDoesNotRuleOutARouteTheOutsideCheckConfirmed() {
        // The motivating case: port open, router cannot reach its own public address.
        SelfHostRouteReport report = AutoHost.decideRoute("same port", URL,
                outside(new ProbeResult(true, 200, 30, null), true), () -> "connect timed out");
        assertTrue(report.accepted());
        assertEquals("connect timed out", report.ownFetchFailure());
        assertFalse(report.blocked());
    }

    @Test
    void aClosedPortIsRejectedWithoutConsultingThisServersOwnDownload() {
        AtomicInteger ownFetches = new AtomicInteger();
        SelfHostRouteReport report = AutoHost.decideRoute("same port", URL,
                outside(new ProbeResult(false, 0, 5000, "CONNECT_TIMEOUT"), false), () -> {
                    ownFetches.incrementAndGet();
                    return null;
                });
        assertFalse(report.accepted());
        assertFalse(report.provenFromHere(), "a LAN-only success must not stand in for outside reachability");
        assertTrue(report.blocked());
        assertEquals(0, ownFetches.get());
    }

    @Test
    void anotherServerAnsweringIsRejected() {
        SelfHostRouteReport report = AutoHost.decideRoute("self-host port 25566", URL,
                outside(new ProbeResult(true, 200, 30, null), false), () -> "it served different data from the pack");
        assertFalse(report.accepted());
        assertFalse(report.provenFromHere());
    }

    @Test
    void anAdminReverseProxyThatHidesTheOutsideRequestKeepsWorking() {
        // As before this change: an outside 200 plus this server's own matching download.
        SelfHostRouteReport report = AutoHost.decideRoute("selfHostExternalUrl", "https://packs.example.com/rspm.zip",
                outside(new ProbeResult(true, 200, 30, null), false), () -> null);
        assertTrue(report.accepted());
        assertNull(report.ownFetchFailure());
    }

    @Test
    void anOutsideRefusalIsNeverTakenForAReverseProxy() {
        // Split-horizon DNS: this server fetches its own pack, outside players get 403 or 404.
        for (int status : new int[]{403, 404}) {
            SelfHostRouteReport report = AutoHost.decideRoute("selfHostExternalUrl", "https://packs.example.com/rspm.zip",
                    outside(new ProbeResult(true, status, 30, null), false), () -> null);
            assertFalse(report.accepted(), "HTTP " + status + " from outside");
        }
    }

    @Test
    void onlyTheConfiguredExternalUrlMayBeAReverseProxy() {
        // On an address RSPM derived itself, an outside 200 that never arrived here is another server.
        SelfHostRouteReport report = AutoHost.decideRoute("same port", URL,
                outside(new ProbeResult(true, 200, 30, null), false), () -> null);
        assertFalse(report.accepted());
    }

    @Test
    void anUnavailableProbeNeverCountsAsOutsideSuccess() {
        SelfHostRouteReport reachableFromHere = AutoHost.decideRoute("same port", URL,
                outside(new ProbeResult(false, 0, 0, "RATE_LIMITED"), false), () -> null);
        assertFalse(reachableFromHere.accepted());
        assertTrue(reachableFromHere.provenFromHere(), "usable only once remote hosting is unavailable too");

        SelfHostRouteReport unreachable = AutoHost.decideRoute("same port", URL,
                outside(new ProbeResult(false, 0, 0, "RATE_LIMITED"), false), () -> "connect timed out");
        assertFalse(unreachable.accepted());
        assertFalse(unreachable.provenFromHere());
    }
}
