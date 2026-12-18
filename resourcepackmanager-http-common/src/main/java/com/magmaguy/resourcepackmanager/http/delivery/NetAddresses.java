package com.magmaguy.resourcepackmanager.http.delivery;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Set;

/**
 * Classifies a host a client claimed, without touching the network.
 *
 * <p>Nothing here resolves a name. An IP literal is parsed from its text, and a
 * name is sorted by its shape only, so that the caller can decide what, if
 * anything, may be done with it.</p>
 */
public final class NetAddresses {

    /** What a claimed host is, judged from its text alone. */
    public enum Kind {
        /** An IPv4 or IPv6 literal; {@link #literal(String)} returns it. */
        LITERAL,
        /** The name {@code localhost}. */
        LOCALHOST,
        /** A name only a local network can resolve: one label, or a suffix such as {@code .lan}. */
        PRIVATE_NAME,
        /** A name shaped like a public DNS name. Says nothing about where it leads. */
        PUBLIC_NAME,
        /** Numeric text that is not a plain dotted quad, or otherwise unusable. */
        INVALID
    }

    private static final Set<String> PRIVATE_SUFFIXES = Set.of(
            "local", "lan", "localdomain", "internal", "intranet", "home", "corp", "private", "arpa", "test",
            "invalid", "example", "onion", "localhost");

    private NetAddresses() {
    }

    public static Kind kind(String host) {
        if (host == null || host.isEmpty()) return Kind.INVALID;
        if (host.indexOf(':') >= 0) return literal(host) != null ? Kind.LITERAL : Kind.INVALID;
        String[] labels = host.split("\\.", -1);
        String last = labels[labels.length - 1];
        // "127.1", "2130706433" and "0x7f.0.0.1" are addresses to some resolvers. Only a plain
        // dotted quad is accepted as one; any other numeric-looking text is refused outright.
        if (last.isEmpty() || isNumericLooking(last)) return literal(host) != null ? Kind.LITERAL : Kind.INVALID;
        if (host.equals("localhost")) return Kind.LOCALHOST;
        if (labels.length == 1 || PRIVATE_SUFFIXES.contains(last)) return Kind.PRIVATE_NAME;
        return Kind.PUBLIC_NAME;
    }

    private static boolean isNumericLooking(String label) {
        if (label.startsWith("0x")) return true;
        for (int index = 0; index < label.length(); index++) {
            char c = label.charAt(index);
            if (c < '0' || c > '9') return false;
        }
        return true;
    }

    /**
     * The address a literal names, or null when the text is not a literal. Never resolves a
     * name. An IPv4-mapped IPv6 literal comes back as its IPv4 address.
     */
    public static InetAddress literal(String host) {
        if (host == null || host.isEmpty()) return null;
        try {
            if (host.indexOf(':') >= 0) {
                if (host.indexOf('%') >= 0) return null; // no scoped addresses
                // In brackets the JDK parses a literal or fails; it never looks the text up.
                return InetAddress.getByName("[" + host + "]");
            }
            byte[] quad = dottedQuad(host);
            return quad == null ? null : InetAddress.getByAddress(quad);
        } catch (UnknownHostException | RuntimeException notALiteral) {
            return null;
        }
    }

    private static byte[] dottedQuad(String host) {
        String[] parts = host.split("\\.", -1);
        if (parts.length != 4) return null;
        byte[] bytes = new byte[4];
        for (int index = 0; index < 4; index++) {
            String part = parts[index];
            if (part.isEmpty() || part.length() > 3 || (part.length() > 1 && part.charAt(0) == '0')) return null;
            int value = 0;
            for (int position = 0; position < part.length(); position++) {
                char c = part.charAt(position);
                if (c < '0' || c > '9') return null;
                value = value * 10 + (c - '0');
            }
            if (value > 255) return null;
            bytes[index] = (byte) value;
        }
        return bytes;
    }

    /**
     * Whether an address is a public Internet address: one an outside checker could reach and
     * that names nothing inside a private network.
     */
    public static boolean isPublic(InetAddress address) {
        if (address == null) return false;
        if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()
                || address.isSiteLocalAddress() || address.isMulticastAddress()) {
            return false;
        }
        byte[] raw = address.getAddress();
        if (address instanceof Inet4Address) {
            int a = raw[0] & 0xff;
            int b = raw[1] & 0xff;
            int c = raw[2] & 0xff;
            if (a == 0 || a >= 224) return false;                    // "this" network, multicast, reserved
            if (a == 100 && b >= 64 && b <= 127) return false;       // carrier-grade NAT
            if (a == 192 && b == 0 && (c == 0 || c == 2)) return false; // protocol assignments, TEST-NET-1
            if (a == 198 && (b == 18 || b == 19)) return false;      // benchmarking
            if (a == 198 && b == 51 && c == 100) return false;       // TEST-NET-2
            if (a == 203 && b == 0 && c == 113) return false;        // TEST-NET-3
            return true;
        }
        if (address instanceof Inet6Address) {
            int first = raw[0] & 0xff;
            if ((first & 0xfe) == 0xfc) return false;                // unique local fc00::/7
            if (first == 0) return false;                            // unspecified, loopback, mapped, 64:ff9b
            if (first == 0x20 && (raw[1] & 0xff) == 0x01 && (raw[2] & 0xff) == 0x0d && (raw[3] & 0xff) == 0xb8) {
                return false;                                        // documentation 2001:db8::/32
            }
            // Tunnel prefixes carry an IPv4 address that decides where the traffic ends up.
            if (first == 0x20 && (raw[1] & 0xff) == 0x02) {          // 6to4 2002::/16
                return isPublic(ipv4(raw[2], raw[3], raw[4], raw[5]));
            }
            if (first == 0x20 && (raw[1] & 0xff) == 0x01 && raw[2] == 0 && raw[3] == 0) { // Teredo 2001::/32
                return isPublic(ipv4(raw[4], raw[5], raw[6], raw[7]))
                        && isPublic(ipv4((byte) ~raw[12], (byte) ~raw[13], (byte) ~raw[14], (byte) ~raw[15]));
            }
            return (first & 0xe0) == 0x20;                           // global unicast 2000::/3
        }
        return false;
    }

    private static InetAddress ipv4(byte a, byte b, byte c, byte d) {
        try {
            return InetAddress.getByAddress(new byte[]{a, b, c, d});
        } catch (UnknownHostException impossible) {
            return null;
        }
    }
}
