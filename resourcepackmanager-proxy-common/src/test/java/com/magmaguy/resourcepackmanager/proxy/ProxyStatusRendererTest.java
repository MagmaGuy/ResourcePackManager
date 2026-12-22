package com.magmaguy.resourcepackmanager.proxy;

import com.magmaguy.resourcepackmanager.http.delivery.HostPort;
import com.magmaguy.resourcepackmanager.http.delivery.PlayerHostRoutes;
import com.magmaguy.resourcepackmanager.http.delivery.RouteVerifier;
import com.magmaguy.resourcepackmanager.http.gameport.GamePortPackService;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The Java pack delivery block of {@code /rspm status} on a proxy. */
class ProxyStatusRendererTest {

    private static List<String> render(JavaPackDelivery.Snapshot java) {
        return render(java, RspmProxyConfig.defaults(1));
    }

    private static List<String> render(JavaPackDelivery.Snapshot java, RspmProxyConfig config) {
        NetworkSync.Snapshot sync = new NetworkSync.Snapshot(List.of(), Map.of(), 0, false, null, null, null, config,
                List.of(), Set.of(), Map.of());
        List<String> lines = new ArrayList<>();
        new ProxyStatusRenderer("test", "key", sync, true, true, null).withJavaDelivery(java).render(lines::add);
        return lines;
    }

    private static JavaPackDelivery.Snapshot snapshot(String publicBase, RouteVerifier.Result check,
                                                      boolean proxyProtocol) {
        return new JavaPackDelivery.Snapshot(true, true, 25681, null, publicBase, check, List.of(),
                new GamePortPackService.Stats(0, 0, 0, 0, 0, 0, 0, List.of()), List.of(), 0, proxyProtocol);
    }

    @Test
    void showsTheOptOutsAndConfiguredFrontEndWithoutClaimingVerification() {
        var config = new RspmProxyConfig(3, true, true, false, false, false, new HostPort("play.example.org", 25565));
        String text = String.join("\n", render(snapshot(null, null, true), config));
        assertTrue(text.contains("remote-hosting: false"));
        assertTrue(text.contains("endpoint-registry: false"));
        assertTrue(text.contains("Minecraft port + 3"));
        assertTrue(text.contains("outside-checks: false"));
        assertTrue(text.contains("play.example.org:25565"));
        assertFalse(text.contains("not run yet"));
        assertFalse(text.contains("passes its check"));
    }

    @Test
    void aProxyProtocolListenerIsShownAsNotCheckedDirectly() {
        List<String> lines = render(snapshot(null, new RouteVerifier.Result(RouteVerifier.Outcome.UNKNOWN,
                "not checked directly", System.currentTimeMillis()), true));
        String text = String.join("\n", lines);
        assertTrue(text.contains("PROXY header"), text);
        assertTrue(text.contains("not checked directly"), text);
        assertTrue(text.contains("address they joined with"), text);
        assertFalse(text.contains("filter or tunnel"), text);
        assertFalse(text.contains("UNKNOWN"), "no check ran, so no outcome is shown: " + text);
    }

    private static JavaPackDelivery.Snapshot withAddresses(boolean proxyProtocol, PlayerHostRoutes.Entry... entries) {
        return new JavaPackDelivery.Snapshot(true, true, 25681, null, null, new RouteVerifier.Result(
                RouteVerifier.Outcome.UNKNOWN, "not checked directly", System.currentTimeMillis()), List.of(),
                new GamePortPackService.Stats(0, 0, 0, 0, 0, 0, 0, List.of()), List.of(entries), 0, proxyProtocol);
    }

    private static PlayerHostRoutes.Entry entry(String host, int port, PlayerHostRoutes.Trust trust, String detail,
                                                long at) {
        // An address turned down here was checked unless a test says otherwise.
        return new PlayerHostRoutes.Entry(new HostPort(host, port), trust, detail, at,
                trust == PlayerHostRoutes.Trust.UNTRUSTED);
    }

    private static PlayerHostRoutes.Entry notChecked(String host, String detail, long at) {
        return new PlayerHostRoutes.Entry(new HostPort(host, 25565), PlayerHostRoutes.Trust.UNTRUSTED, detail, at, false);
    }

    @Test
    void addressesTurnedDownWithoutACheckAreCountedButDoNotBlameTheFrontEnd() {
        String text = String.join("\n", render(withAddresses(true,
                notChecked("10.0.0.5", "a private address", 5L),
                notChecked("play.example.net", "a public address; outside checks are used up for now", 6L))));
        assertTrue(text.contains("Join addresses not checked: 2"), text);
        assertFalse(text.contains("Join addresses that failed"), text);
        assertFalse(text.contains("Fix: have the front-end"), "nothing was checked, so nothing is blamed: " + text);
    }

    @Test
    void unCheckedAddressesDoNotPushAFailedOneOutOfTheList() {
        List<PlayerHostRoutes.Entry> entries = new ArrayList<>();
        entries.add(entry("real.example.net", 25565, PlayerHostRoutes.Trust.UNTRUSTED, "front-end passes no web request", 1L));
        for (int index = 0; index < 5; index++) {
            entries.add(notChecked("junk" + index + ".example.net", "not a usable address", 10L + index));
        }
        String text = String.join("\n", render(withAddresses(true, entries.toArray(PlayerHostRoutes.Entry[]::new))));
        assertTrue(text.contains("real.example.net:25565"), text);
        assertFalse(text.contains("junk0.example.net"), text);
        assertTrue(text.contains("Join addresses not checked: 5"), text);
    }

    @Test
    void aJoinAddressThatFailedBehindAFrontEndIsNamedWithItsCauseAndFix() {
        String cause = "the front-end at this address accepts connections but passes no web request on";
        String text = String.join("\n", render(withAddresses(true,
                entry("play.example.net", 25565, PlayerHostRoutes.Trust.UNTRUSTED, cause, 1_000L),
                entry("ok.example.net", 25565, PlayerHostRoutes.Trust.TRUSTED, "an outside request arrived here", 2_000L))));
        assertTrue(text.contains("Join addresses that failed their check"), text);
        assertTrue(text.contains("play.example.net:25565&7: " + cause), text);
        assertFalse(text.contains("ok.example.net:25565&7:"), "a confirmed address is not listed as failed: " + text);
        assertTrue(text.contains("Fix: have the front-end pass web (HTTP) requests on"), text);
        assertTrue(text.contains("set selfHostExternalHost"), text);
        assertTrue(text.contains("1 confirmed") && text.contains("1 not used"), text);
    }

    @Test
    void onlyTheNewestFailedAddressesAreListed() {
        List<PlayerHostRoutes.Entry> failed = new ArrayList<>();
        for (int index = 0; index < 5; index++) {
            failed.add(entry("host" + index + ".example.net", 25565, PlayerHostRoutes.Trust.UNTRUSTED, "failed", index));
        }
        String text = String.join("\n", render(withAddresses(true, failed.toArray(PlayerHostRoutes.Entry[]::new))));
        assertTrue(text.contains("host4.example.net") && text.contains("host3.example.net")
                && text.contains("host2.example.net"), text);
        assertFalse(text.contains("host1.example.net") || text.contains("host0.example.net"), text);
        assertTrue(text.contains("and 2 more"), text);
    }

    @Test
    void noFailedAddressNoFixLines() {
        String text = String.join("\n", render(withAddresses(true,
                entry("ok.example.net", 25565, PlayerHostRoutes.Trust.TRUSTED, "an outside request arrived here", 1L),
                entry("new.example.net", 25565, PlayerHostRoutes.Trust.CHECKING, "check in progress", 2L))));
        assertFalse(text.contains("Join addresses that failed"), text);
        assertFalse(text.contains("Fix: have the front-end"), text);
    }

    @Test
    void anOrdinaryListenerDoesNotListFailedJoinAddresses() {
        String text = String.join("\n", render(withAddresses(false,
                entry("play.example.net", 25565, PlayerHostRoutes.Trust.UNTRUSTED, "failed", 1L))));
        assertFalse(text.contains("Join addresses that failed"), text);
    }

    @Test
    void aBlockedCheckOnAnOrdinaryListenerKeepsItsAdvice() {
        List<String> lines = render(snapshot("http://203.0.113.9:25577", new RouteVerifier.Result(
                RouteVerifier.Outcome.BLOCKED, "the port opens from outside but answers no web request",
                System.currentTimeMillis()), false));
        String text = String.join("\n", lines);
        assertTrue(text.contains("BLOCKED"), text);
        assertFalse(text.contains("PROXY header"), text);
    }
}
