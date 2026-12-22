package com.magmaguy.resourcepackmanager.http;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * Shows a proxy that the server offering it an update jar holds the network key.
 *
 * <p>The bearer token on {@link PackHttpServer#EXECUTABLE_UPDATE_PATH} only identifies the
 * proxy to the server, and it is readable by whoever answers. The proxy therefore sends a
 * nonce of its own, and the server answers with an HMAC over that nonce, the jar's version
 * and its SHA-256. The key is derived for this purpose alone, so the bearer token cannot be
 * used to compute a proof.</p>
 */
public final class ExecutableUpdateProof {
    public static final String NONCE_HEADER = "X-RSPM-Update-Nonce";
    public static final String PROOF_HEADER = "X-RSPM-Update-Proof";

    private static final String KEY_DOMAIN = "resourcepackmanager.network-executable-proof.v1";
    private static final String NONCE_FORMAT = "[0-9A-Za-z_-]{22,128}";
    private static final SecureRandom RANDOM = new SecureRandom();

    private ExecutableUpdateProof() {
    }

    /** A new value for one request; a proof made for any other request does not verify. */
    public static String newNonce() {
        byte[] nonce = new byte[32];
        RANDOM.nextBytes(nonce);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(nonce);
    }

    /** @return the proof, or {@code null} when anything it has to cover is missing */
    public static String sign(String networkKey, String nonce, String version, String sha256) {
        if (networkKey == null || networkKey.isBlank() || nonce == null || !nonce.matches(NONCE_FORMAT)
                || version == null || version.isBlank() || sha256 == null || sha256.isBlank()) return null;
        return NetworkAccessToken.derive(nonce + ":" + version + ":" + sha256,
                NetworkAccessToken.derive(KEY_DOMAIN, networkKey));
    }

    /** Whether {@code proof} covers exactly this nonce, version and SHA-256. Compared in constant time. */
    public static boolean verify(String networkKey, String nonce, String version, String sha256, String proof) {
        String expected = sign(networkKey, nonce, version, sha256);
        return expected != null && proof != null && MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8), proof.getBytes(StandardCharsets.UTF_8));
    }
}
