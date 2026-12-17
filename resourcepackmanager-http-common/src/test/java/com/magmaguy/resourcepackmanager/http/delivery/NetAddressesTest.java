package com.magmaguy.resourcepackmanager.http.delivery;

import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NetAddressesTest {

    @Test
    void hostsAreSortedByShapeWithoutAnyLookup() {
        assertEquals(NetAddresses.Kind.LITERAL, NetAddresses.kind("192.168.1.20"));
        assertEquals(NetAddresses.Kind.LITERAL, NetAddresses.kind("::1"));
        assertEquals(NetAddresses.Kind.LITERAL, NetAddresses.kind("2606:4700::1111"));
        assertEquals(NetAddresses.Kind.LOCALHOST, NetAddresses.kind("localhost"));
        assertEquals(NetAddresses.Kind.PUBLIC_NAME, NetAddresses.kind("play.example.com"));
        for (String local : new String[]{"gameserver", "nas.lan", "pc.local", "db.internal", "x.home.arpa",
                "a.localhost", "panel.corp"}) {
            assertEquals(NetAddresses.Kind.PRIVATE_NAME, NetAddresses.kind(local), local);
        }
        for (String invalid : new String[]{"2130706433", "127.1", "0x7f.0.0.1", "0177.0.0.1", "256.1.1.1", "1.2.3.4.5",
                "example.123", "", "fe80::1%eth0", "::zz"}) {
            assertEquals(NetAddresses.Kind.INVALID, NetAddresses.kind(invalid), invalid);
        }
        assertEquals(NetAddresses.Kind.INVALID, NetAddresses.kind(null));
    }

    @Test
    void onlyPlainLiteralsParse() throws Exception {
        assertEquals(InetAddress.getByAddress(new byte[]{127, 0, 0, 1}), NetAddresses.literal("127.0.0.1"));
        assertEquals(InetAddress.getByAddress(new byte[]{127, 0, 0, 1}), NetAddresses.literal("::ffff:127.0.0.1"),
                "an IPv4-mapped literal is its IPv4 address");
        assertNull(NetAddresses.literal("localhost"));
        assertNull(NetAddresses.literal("play.example.com"));
        assertNull(NetAddresses.literal("127.1"));
        assertNull(NetAddresses.literal("010.0.0.1"));
    }

    @Test
    void publicMeansReachableFromTheInternetAndNothingElse() {
        for (String internal : new String[]{"127.0.0.1", "10.1.2.3", "172.16.0.1", "172.31.255.255", "192.168.0.1",
                "169.254.169.254", "100.64.0.1", "100.127.255.255", "0.0.0.0", "0.1.2.3", "224.0.0.1",
                "255.255.255.255", "192.0.2.1", "198.51.100.7", "203.0.113.9", "198.18.0.1", "192.0.0.8", "::1", "::",
                "fc00::1", "fd12:3456::1", "fe80::1", "ff02::1", "2001:db8::1", "::ffff:10.0.0.1", "64:ff9b::a00:1"}) {
            assertFalse(NetAddresses.isPublic(NetAddresses.literal(internal)), internal);
        }
        for (String external : new String[]{"8.8.8.8", "1.1.1.1", "172.32.0.1", "100.63.0.1", "2606:4700::1111"}) {
            assertTrue(NetAddresses.isPublic(NetAddresses.literal(external)), external);
        }
        assertFalse(NetAddresses.isPublic(null));
    }

    @Test
    void listenersOwnOnlyWhatTheyAreBoundTo() {
        InetAddress loopback = NetAddresses.literal("127.0.0.1");
        InetAddress lan = NetAddresses.literal("192.168.1.20");
        InetAddress other = NetAddresses.literal("192.168.1.1");
        Set<InetAddress> machine = Set.of(loopback, lan);

        LocalListeners wildcard = new LocalListeners(
                () -> List.of(new InetSocketAddress(NetAddresses.literal("0.0.0.0"), 25565)), () -> machine);
        assertTrue(wildcard.owns(loopback, 25565));
        assertTrue(wildcard.owns(lan, 25565));
        assertFalse(wildcard.owns(other, 25565));
        assertFalse(wildcard.owns(lan, 25566));
        assertFalse(wildcard.owns(NetAddresses.literal("0.0.0.0"), 25565));
        assertFalse(wildcard.owns(null, 25565));

        LocalListeners single = new LocalListeners(() -> List.of(new InetSocketAddress(lan, 25565)), () -> machine);
        assertTrue(single.owns(lan, 25565));
        assertFalse(single.owns(loopback, 25565), "bound to one address: the others are not this listener");

        assertFalse(new LocalListeners(List::of, () -> machine).owns(loopback, 25565), "nothing bound, nothing owned");
        assertFalse(new LocalListeners(() -> {
            throw new IllegalStateException("listeners unreadable");
        }, () -> machine).owns(loopback, 25565));
    }
}
