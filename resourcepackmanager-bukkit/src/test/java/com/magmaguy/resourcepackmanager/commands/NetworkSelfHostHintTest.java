package com.magmaguy.resourcepackmanager.commands;

import com.magmaguy.resourcepackmanager.http.delivery.BackendAddressMessage.ProxyPort;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NetworkSelfHostHintTest {

    /** A backend whose own check failed, served by magmaguy.com, behind a proxy whose port did not pass. */
    private static NetworkSelfHostHint.State failing() {
        return new NetworkSelfHostHint.State(true, true, true, ProxyPort.NOT_VERIFIED, null, 25900, List.of(), true);
    }

    private static String text(NetworkSelfHostHint.State state) {
        return String.join("\n", NetworkSelfHostHint.lines(state));
    }

    @Test
    void aBackendWithNoWorkingRouteOfItsOwnIsToldWhatToSetAndWhatToGiveTheHost() {
        String hint = text(failing());
        assertTrue(hint.contains("⚠"), hint);
        assertTrue(hint.contains("selfHostExternalHost"), hint);
        assertTrue(hint.contains("public IP"), hint);
        assertTrue(hint.contains("panel"), hint);
        assertTrue(hint.contains("http://<ip>:25900/rspm.zip"), hint);
        assertTrue(hint.contains("retried"), hint);
    }

    @Test
    void itDoesNotClaimEveryPlayerUsesMagmaguyCom() {
        String hint = text(failing());
        assertTrue(hint.contains("confirmed"), "players with a proxy route confirmed for them are served there: " + hint);
        assertFalse(hint.contains("so players download it from"), hint);
    }

    @Test
    void anUnknownProxyPortGetsANeutralLineInsteadOfTheWarning() {
        NetworkSelfHostHint.State unknown = new NetworkSelfHostHint.State(true, true, true, ProxyPort.UNKNOWN,
                null, 25900, List.of(), true);
        List<String> lines = NetworkSelfHostHint.lines(unknown);
        assertEquals(1, lines.size(), String.join("\n", lines));
        assertTrue(lines.get(0).startsWith("&7"), lines.get(0));
        assertTrue(lines.get(0).contains("has not reported its own port check yet"), lines.get(0));
        assertFalse(lines.get(0).contains("⚠"), lines.get(0));
    }

    @Test
    void nothingIsShownUnlessMagmaguyComServesThePackAfterAFailedCheck() {
        // network, servedFromMagmaguy, selfHostCheckFailed
        assertTrue(NetworkSelfHostHint.lines(new NetworkSelfHostHint.State(false, true, true, ProxyPort.NOT_VERIFIED,
                null, 25900, List.of(), true)).isEmpty(), "standalone servers have their own hint");
        assertTrue(NetworkSelfHostHint.lines(new NetworkSelfHostHint.State(true, false, true, ProxyPort.NOT_VERIFIED,
                null, 25900, List.of(), true)).isEmpty(),
                "autoHost: false, a pack over the upload limit, or this backend serving the pack itself");
        assertTrue(NetworkSelfHostHint.lines(new NetworkSelfHostHint.State(true, true, false, ProxyPort.NOT_VERIFIED,
                null, 25900, List.of(), true)).isEmpty(), "no self-host check ran, or it passed");
        assertTrue(NetworkSelfHostHint.lines(new NetworkSelfHostHint.State(true, true, true, ProxyPort.VERIFIED,
                null, 25900, List.of(), true)).isEmpty(), "the proxy serves every player on its own port");
        assertTrue(NetworkSelfHostHint.lines(new NetworkSelfHostHint.State(true, true, false, ProxyPort.UNKNOWN,
                null, 25900, List.of(), true)).isEmpty(), "no grey line either before a check failed");
    }

    @Test
    void theRetryIsMentionedOnlyWhenOneIsPlanned() {
        String noRetry = text(new NetworkSelfHostHint.State(true, true, true, ProxyPort.NOT_VERIFIED,
                null, 25900, List.of(), false));
        assertFalse(noRetry.contains("retried"), noRetry);
        assertTrue(noRetry.contains("/rspm reload"), noRetry);
    }

    @Test
    void theAddressesTheProxyListsAreNamed() {
        String hint = text(new NetworkSelfHostHint.State(true, true, true, ProxyPort.NOT_VERIFIED,
                null, 25900, List.of("198.51.7.20", "172.18.0.3"), true));
        assertTrue(hint.contains("198.51.7.20"), hint);
        assertTrue(hint.contains("http://<ip>:25900/rspm.zip"), "the panel's IP is what to set, not a guess: " + hint);
        assertTrue(hint.contains("172.18.0.3") && hint.contains("private"), hint);
    }

    @Test
    void anAdminWhoAlreadySetTheHostIsGivenTheLinkToCheck() {
        String hint = text(new NetworkSelfHostHint.State(true, true, true, ProxyPort.NOT_VERIFIED,
                "198.51.7.20", 25900, List.of(), true));
        assertTrue(hint.contains("http://198.51.7.20:25900/rspm.zip"), hint);
        assertFalse(hint.contains("Set selfHostExternalHost"), hint);
    }

    @Test
    void withoutAPackServerThereIsNoPortToName() {
        String hint = text(new NetworkSelfHostHint.State(true, true, true, ProxyPort.NOT_VERIFIED,
                null, -1, List.of(), true));
        assertTrue(hint.contains("selfHostExternalHost"), hint);
        assertTrue(hint.contains("selfHostPort"), hint);
    }

    @Test
    void theNextCheckLineNamesTheTimeLeftAndIsAbsentWithoutATime() {
        // Whether a retry is planned is decided by AutoHost.nextSelfHostCheckMillis (SelfHostReviewFixesTest).
        assertEquals(null, NetworkSelfHostHint.nextCheckLine(-1, 1_000L));
        assertTrue(NetworkSelfHostHint.nextCheckLine(1_000L + 5 * 60_000L, 1_000L).contains("in 5 min"));
        assertTrue(NetworkSelfHostHint.nextCheckLine(1_000L, 1_000L).contains("under a minute"));
    }

    @Test
    void theProxyHostLineSaysWhetherTheHostIsActuallyTried() {
        // host, autoHost, selfHostEnabled, selfHostForce, preferSelfHost, externalHostSet, externalUrlSet
        assertTrue(NetworkSelfHostHint.proxyHostNote("198.51.7.20", true, true, false, true, false, false)
                .contains("tried by the self-host check"));
        assertTrue(NetworkSelfHostHint.proxyHostNote("172.18.0.3", true, true, false, true, false, false)
                .contains("private"));
        assertTrue(NetworkSelfHostHint.proxyHostNote("198.51.7.20", true, true, false, true, true, false)
                .contains("not tried: selfHostExternalHost is set"));
        assertTrue(NetworkSelfHostHint.proxyHostNote("198.51.7.20", true, true, false, true, false, true)
                .contains("not tried: selfHostExternalUrl is set"));
        assertTrue(NetworkSelfHostHint.proxyHostNote("198.51.7.20", true, false, false, true, false, false)
                .contains("not tried: selfHostEnabled is false"));
        assertTrue(NetworkSelfHostHint.proxyHostNote("198.51.7.20", true, true, true, true, false, false)
                .contains("not tried: selfHostForce"));
        assertTrue(NetworkSelfHostHint.proxyHostNote("198.51.7.20", false, true, false, true, false, false)
                .contains("not tried: autoHost is false"));
        String notPreferred = NetworkSelfHostHint.proxyHostNote("198.51.7.20", true, true, false, false, false, false);
        assertTrue(notPreferred.contains("only") && notPreferred.contains("preferSelfHost"), notPreferred);
    }
}
