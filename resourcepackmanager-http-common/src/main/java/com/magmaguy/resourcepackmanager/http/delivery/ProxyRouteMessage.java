package com.magmaguy.resourcepackmanager.http.delivery;

import com.magmaguy.resourcepackmanager.http.gameport.GamePortPackService;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

/**
 * The proxy's offer to a backend: "for this player, I hold your pack with this
 * SHA-1 and serve it at these addresses."
 *
 * <p>It travels on the {@code rspm:network} plugin channel over the player's
 * backend connection. A client can put its own messages on that channel, so
 * the offer is authenticated with the network key that only the proxy and its
 * backends hold, and is bound to one player and a short time window. A backend
 * uses an offer only when the SHA-1 in it equals its own current pack, so a
 * proxy copy that lags behind a rebuild is never advertised.</p>
 *
 * <p>{@code pending} tells the backend that the proxy is still checking the
 * player's address and will send a fuller offer shortly, so an offer without
 * addresses is worth a short wait.</p>
 */
public record ProxyRouteMessage(UUID player, long issuedAtMillis, String sha1, List<String> baseUrls,
                                boolean pending) {

    public static final String PREFIX = "JAVA_ROUTE";
    private static final String VERSION = "1";
    private static final String KEY_DOMAIN = "resourcepackmanager.java-route.v1";
    static final int MAX_BASES = 4;
    static final int MAX_BASE_LENGTH = 300;
    static final long MAX_AGE_MILLIS = 15L * 60L * 1000L;

    /** A base with no route: the proxy holds no pack for this backend yet. */
    public static final String NO_PACK = "-";

    public String encode(String networkKey) {
        StringBuilder bases = new StringBuilder();
        for (String base : baseUrls) {
            if (bases.length() > 0) bases.append(',');
            bases.append(Base64.getUrlEncoder().withoutPadding().encodeToString(base.getBytes(StandardCharsets.UTF_8)));
        }
        String body = PREFIX + ":" + VERSION + ":" + player + ":" + issuedAtMillis + ":"
                + (sha1 == null ? NO_PACK : sha1) + ":" + bases + ":" + (pending ? "P" : "F");
        return body + ":" + sign(networkKey, body);
    }

    /**
     * @return the offer, or null when the payload is malformed, was not signed
     * with this network's key, is for another player, or is too old
     */
    public static ProxyRouteMessage decode(String payload, String networkKey, UUID expectedPlayer, long nowMillis) {
        if (payload == null || networkKey == null || networkKey.isBlank() || expectedPlayer == null) return null;
        String[] parts = payload.split(":", -1);
        if (parts.length != 8 || !PREFIX.equals(parts[0]) || !VERSION.equals(parts[1])) return null;
        String body = payload.substring(0, payload.lastIndexOf(':'));
        byte[] expected = sign(networkKey, body).getBytes(StandardCharsets.US_ASCII);
        if (!MessageDigest.isEqual(expected, parts[7].getBytes(StandardCharsets.US_ASCII))) return null;
        try {
            UUID player = UUID.fromString(parts[2]);
            long issued = Long.parseLong(parts[3]);
            if (!player.equals(expectedPlayer) || Math.abs(nowMillis - issued) > MAX_AGE_MILLIS) return null;
            String sha1 = NO_PACK.equals(parts[4]) ? null : GamePortPackService.normalizeSha1(parts[4]);
            List<String> bases = new ArrayList<>();
            if (!parts[5].isEmpty()) {
                for (String encoded : parts[5].split(",")) {
                    String base = new String(Base64.getUrlDecoder().decode(encoded), StandardCharsets.UTF_8);
                    if (base.length() > MAX_BASE_LENGTH || !(base.startsWith("http://") || base.startsWith("https://"))) {
                        return null;
                    }
                    bases.add(base);
                    if (bases.size() > MAX_BASES) return null;
                }
            }
            return new ProxyRouteMessage(player, issued, sha1, List.copyOf(bases), "P".equals(parts[6]));
        } catch (RuntimeException malformed) {
            return null;
        }
    }

    private static String sign(String networkKey, String body) {
        try {
            Mac derive = Mac.getInstance("HmacSHA256");
            derive.init(new SecretKeySpec(networkKey.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] routeKey = derive.doFinal(KEY_DOMAIN.getBytes(StandardCharsets.UTF_8));
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(routeKey, "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(body.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException impossible) {
            throw new IllegalStateException("HmacSHA256 is unavailable", impossible);
        }
    }
}
