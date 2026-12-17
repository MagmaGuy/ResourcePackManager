package com.magmaguy.resourcepackmanager.http.delivery;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProxyRouteMessageTest {

    private static final String KEY = "network-key-of-this-network";
    private static final String SHA = "0123456789abcdef0123456789abcdef01234567";
    private final UUID player = UUID.randomUUID();
    private final long now = 1_800_000_000_000L;

    private String encoded(List<String> bases, boolean pending) {
        return new ProxyRouteMessage(player, now, SHA, bases, pending).encode(KEY);
    }

    @Test
    void roundTripsForTheIntendedPlayer() {
        ProxyRouteMessage decoded = ProxyRouteMessage.decode(
                encoded(List.of("http://play.example.com:25565", "http://203.0.113.9:25565"), false), KEY, player, now + 1000);
        assertNotNull(decoded);
        assertEquals(SHA, decoded.sha1());
        assertEquals(List.of("http://play.example.com:25565", "http://203.0.113.9:25565"), decoded.baseUrls());
        assertFalse(decoded.pending());
        assertTrue(ProxyRouteMessage.decode(encoded(List.of(), true), KEY, player, now).pending());
    }

    @Test
    void anOfferWithoutAPackCarriesNoHash() {
        String payload = new ProxyRouteMessage(player, now, null, List.of(), false).encode(KEY);
        ProxyRouteMessage decoded = ProxyRouteMessage.decode(payload, KEY, player, now);
        assertNotNull(decoded);
        assertNull(decoded.sha1());
    }

    @Test
    void rejectsWhatAClientCouldForgeOrReplay() {
        String payload = encoded(List.of("http://play.example.com:25565"), false);
        assertNull(ProxyRouteMessage.decode(payload, "another-key", player, now), "not signed with this network's key");
        assertNull(ProxyRouteMessage.decode(payload, KEY, UUID.randomUUID(), now), "meant for another player");
        assertNull(ProxyRouteMessage.decode(payload, KEY, player, now + ProxyRouteMessage.MAX_AGE_MILLIS + 1), "too old");
        assertNull(ProxyRouteMessage.decode(payload.replace(SHA, "f" + SHA.substring(1)), KEY, player, now),
                "a changed hash breaks the signature");
        String swapped = payload.replace(":F:", ":P:");
        assertNull(ProxyRouteMessage.decode(swapped, KEY, player, now), "every field is covered by the signature");
        assertNull(ProxyRouteMessage.decode("JAVA_ROUTE:1:x", KEY, player, now));
        assertNull(ProxyRouteMessage.decode(payload, null, player, now), "an unkeyed backend accepts nothing");
        assertNull(ProxyRouteMessage.decode(null, KEY, player, now));
    }

    @Test
    void rejectsSignedOffersThatAreNotPlainWebAddresses() {
        assertNull(ProxyRouteMessage.decode(encoded(List.of("ftp://x"), false), KEY, player, now));
        assertNull(ProxyRouteMessage.decode(encoded(List.of("http://" + "a".repeat(400)), false), KEY, player, now));
        assertNull(ProxyRouteMessage.decode(encoded(List.of("http://a", "http://b", "http://c", "http://d", "http://e"),
                false), KEY, player, now));
    }
}
