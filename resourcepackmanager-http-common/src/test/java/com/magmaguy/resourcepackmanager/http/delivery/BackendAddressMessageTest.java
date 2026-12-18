package com.magmaguy.resourcepackmanager.http.delivery;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

class BackendAddressMessageTest {

    private static final String KEY = "network-key-of-this-network";
    private final UUID player = UUID.randomUUID();
    private final long now = 1_800_000_000_000L;

    private String encoded(String host, BackendAddressMessage.ProxyPort proxyPort) {
        return new BackendAddressMessage(player, now, host, proxyPort).encode(KEY);
    }

    @Test
    void roundTripsTheHostAndTheProxyPortCheck() {
        for (BackendAddressMessage.ProxyPort state : BackendAddressMessage.ProxyPort.values()) {
            BackendAddressMessage decoded = BackendAddressMessage.decode(encoded("198.51.7.20", state), KEY, player,
                    now + 1000);
            assertNotNull(decoded);
            assertEquals("198.51.7.20", decoded.host());
            assertEquals(state, decoded.proxyPort());
        }
        BackendAddressMessage ipv6 = BackendAddressMessage.decode(
                encoded("2a01:4f8::1", BackendAddressMessage.ProxyPort.UNKNOWN), KEY, player, now);
        assertNotNull(ipv6);
        assertEquals("2a01:4f8::1", ipv6.host());
    }

    @Test
    void rejectsWhatAClientCouldForgeOrReplay() {
        String payload = encoded("198.51.7.20", BackendAddressMessage.ProxyPort.NOT_VERIFIED);
        assertNull(BackendAddressMessage.decode(payload, "another-key", player, now), "not signed with this network's key");
        assertNull(BackendAddressMessage.decode(payload, KEY, UUID.randomUUID(), now), "meant for another player");
        assertNull(BackendAddressMessage.decode(payload, KEY, player, now + BackendAddressMessage.MAX_AGE_MILLIS + 1),
                "too old");
        String[] parts = payload.split(":");
        parts[5] = "V";
        assertNull(BackendAddressMessage.decode(String.join(":", parts), KEY, player, now),
                "every field is covered by the signature");
        assertNull(BackendAddressMessage.decode("BACKEND_ADDRESS:1:x", KEY, player, now));
        assertNull(BackendAddressMessage.decode(payload, null, player, now), "an unkeyed backend accepts nothing");
        assertNull(BackendAddressMessage.decode(null, KEY, player, now));
        // An offer and an address message are signed under different keys, so neither passes as the other.
        String offer = new ProxyRouteMessage(player, now, null, java.util.List.of(), false).encode(KEY);
        assertNull(BackendAddressMessage.decode(offer, KEY, player, now));
    }

    @Test
    void anOverlongHostIsRefusedEvenWhenSigned() {
        String host = "a".repeat(BackendAddressMessage.MAX_HOST_LENGTH + 1) + ".example.com";
        assertNull(BackendAddressMessage.decode(encoded(host, BackendAddressMessage.ProxyPort.UNKNOWN), KEY, player, now));
    }

    @Test
    void onlyPublicAddressesBecomeSelfHostCandidates() {
        assertEquals("198.51.7.20", BackendAddressMessage.selfHostCandidate("198.51.7.20"));
        assertEquals("8.8.4.4", BackendAddressMessage.selfHostCandidate(" 8.8.4.4 "));
        assertEquals("play.example.net", BackendAddressMessage.selfHostCandidate("play.example.net"));
        assertEquals("2a01:4f8::1", BackendAddressMessage.selfHostCandidate("2a01:4f8::1"));
        assertEquals("2a01:4f8::1", BackendAddressMessage.selfHostCandidate("[2a01:4f8::1]"));

        for (String skipped : new String[]{null, "", "127.0.0.1", "localhost", "10.0.0.5", "172.18.0.3",
                "192.168.1.20", "169.254.1.1", "100.64.0.9", "0.0.0.0", "::1", "fe80::1", "fd00::5",
                "backend-1", "survival.lan", "paper.internal", "127.1", "2130706433"}) {
            assertNull(BackendAddressMessage.selfHostCandidate(skipped), skipped);
        }
    }
}
