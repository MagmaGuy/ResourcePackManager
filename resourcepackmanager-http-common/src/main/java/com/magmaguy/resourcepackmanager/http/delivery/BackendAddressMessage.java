package com.magmaguy.resourcepackmanager.http.delivery;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HexFormat;
import java.util.UUID;

/**
 * The proxy telling a backend the address it reaches that backend on, as written in the
 * proxy's server list ({@code velocity.toml} or BungeeCord's {@code config.yml}), and how the
 * check of the proxy's own port went.
 *
 * <p>A backend's auto-detected public IP is the address its outgoing traffic leaves from. On
 * rented hosts that is often not the address the panel gives the server for incoming
 * connections, while the proxy's server list holds the address that does work. A backend uses
 * that host only as one more candidate for its self-host check, which accepts nothing that a
 * request from outside did not reach, so a wrong host here never becomes a pack link.</p>
 *
 * <p>Sent on {@code rspm:network} like {@link ProxyRouteMessage}, and authenticated the same
 * way: signed with the network key under a key of its own, bound to the player whose
 * connection carries it and to a short time window.</p>
 */
public record BackendAddressMessage(UUID player, long issuedAtMillis, String host, ProxyPort proxyPort) {

    public static final String PREFIX = "BACKEND_ADDRESS";
    private static final String VERSION = "1";
    private static final String KEY_DOMAIN = "resourcepackmanager.backend-address.v1";
    static final int MAX_HOST_LENGTH = 253;
    static final long MAX_AGE_MILLIS = 15L * 60L * 1000L;

    /** What the proxy's check of its own port found, for the backend's status hint. */
    public enum ProxyPort {
        /** The proxy's own port carries web traffic from outside: every player can be served there. */
        VERIFIED("V"),
        /** The check ran and did not confirm the port. */
        NOT_VERIFIED("N"),
        /** No check result: Java delivery is off on the proxy, or the check has not finished. */
        UNKNOWN("-");

        private final String code;

        ProxyPort(String code) {
            this.code = code;
        }

        static ProxyPort fromCode(String code) {
            for (ProxyPort value : values()) {
                if (value.code.equals(code)) return value;
            }
            return null;
        }
    }

    public String encode(String networkKey) {
        String encodedHost = Base64.getUrlEncoder().withoutPadding()
                .encodeToString((host == null ? "" : host).getBytes(StandardCharsets.UTF_8));
        String body = PREFIX + ":" + VERSION + ":" + player + ":" + issuedAtMillis + ":" + encodedHost + ":"
                + (proxyPort == null ? ProxyPort.UNKNOWN : proxyPort).code;
        return body + ":" + sign(networkKey, body);
    }

    /**
     * @return the message, or null when the payload is malformed, was not signed with this
     * network's key, is for another player, or is too old
     */
    public static BackendAddressMessage decode(String payload, String networkKey, UUID expectedPlayer, long nowMillis) {
        if (payload == null || networkKey == null || networkKey.isBlank() || expectedPlayer == null) return null;
        String[] parts = payload.split(":", -1);
        if (parts.length != 7 || !PREFIX.equals(parts[0]) || !VERSION.equals(parts[1])) return null;
        String body = payload.substring(0, payload.lastIndexOf(':'));
        byte[] expected = sign(networkKey, body).getBytes(StandardCharsets.US_ASCII);
        if (!MessageDigest.isEqual(expected, parts[6].getBytes(StandardCharsets.US_ASCII))) return null;
        try {
            UUID player = UUID.fromString(parts[2]);
            long issued = Long.parseLong(parts[3]);
            if (!player.equals(expectedPlayer) || Math.abs(nowMillis - issued) > MAX_AGE_MILLIS) return null;
            String host = new String(Base64.getUrlDecoder().decode(parts[4]), StandardCharsets.UTF_8);
            if (host.length() > MAX_HOST_LENGTH) return null;
            ProxyPort proxyPort = ProxyPort.fromCode(parts[5]);
            if (proxyPort == null) return null;
            return new BackendAddressMessage(player, issued, host, proxyPort);
        } catch (RuntimeException malformed) {
            return null;
        }
    }

    /**
     * The host as a self-host candidate: an IP literal that is a public Internet address, or a
     * name shaped like a public DNS name. Private, loopback, link-local and other non-public
     * addresses, and names only a local network resolves, give null. Nothing is resolved here.
     */
    public static String selfHostCandidate(String host) {
        if (host == null) return null;
        String trimmed = host.trim();
        if (trimmed.startsWith("[") && trimmed.endsWith("]") && trimmed.length() > 2) {
            trimmed = trimmed.substring(1, trimmed.length() - 1);
        }
        if (!plainHost(trimmed)) return null;
        String lower = trimmed.toLowerCase(java.util.Locale.ROOT);
        if (lower.indexOf(':') < 0) {
            // An international name is checked, and used, in the form DNS resolves.
            try {
                lower = java.net.IDN.toASCII(lower).toLowerCase(java.util.Locale.ROOT);
            } catch (IllegalArgumentException notAName) {
                return null;
            }
            // The ASCII form is checked again: a full-width "／" or "＠" becomes the ASCII one.
            if (!plainHost(lower)) return null;
        }
        return switch (NetAddresses.kind(lower)) {
            case LITERAL -> {
                InetAddress address = NetAddresses.literal(lower);
                yield NetAddresses.isPublic(address) ? lower : null;
            }
            case PUBLIC_NAME -> lower;
            default -> null;
        };
    }

    /**
     * Whether the text can only be a host: no whitespace, and none of the characters that end a host
     * in a URL ({@code / ? # @}). Such text would make the pack link point somewhere else.
     */
    private static boolean plainHost(String host) {
        for (int index = 0; index < host.length(); index++) {
            char c = host.charAt(index);
            if (Character.isWhitespace(c) || Character.isSpaceChar(c) || Character.isISOControl(c)
                    || c == '/' || c == '?' || c == '#' || c == '@' || c == '\\') {
                return false;
            }
        }
        return true;
    }

    private static String sign(String networkKey, String body) {
        try {
            Mac derive = Mac.getInstance("HmacSHA256");
            derive.init(new SecretKeySpec(networkKey.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] messageKey = derive.doFinal(KEY_DOMAIN.getBytes(StandardCharsets.UTF_8));
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(messageKey, "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(body.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException impossible) {
            throw new IllegalStateException("HmacSHA256 is unavailable", impossible);
        }
    }
}
