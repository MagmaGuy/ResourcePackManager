package com.magmaguy.resourcepackmanager.proxy;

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
        NetworkSync.Snapshot sync = new NetworkSync.Snapshot(List.of(), Map.of(), 0, false, null, null, null, 1,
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
