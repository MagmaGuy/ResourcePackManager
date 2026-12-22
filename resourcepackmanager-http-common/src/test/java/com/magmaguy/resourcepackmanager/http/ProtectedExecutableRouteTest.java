package com.magmaguy.resourcepackmanager.http;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Route-level coverage for {@link PackHttpServer#registerProtectedExecutableRoute}:
 * the real HTTP listener, real requests, and the real bearer-token check. This
 * is the in-process half of the update-transport story; the Docker lab covers
 * the same contract against remote containers.
 */
class ProtectedExecutableRouteTest {

    private static final String NETWORK_KEY = "0f7c9ac0-1111-2222-3333-444455556666";

    private record Fixture(PackHttpServer server, byte[] jarBytes, String url) {
    }

    private static Fixture startFixture(Path tempDir, AtomicInteger keyResolutions,
                                        String networkKey) throws Exception {
        Path jar = tempDir.resolve("update.jar");
        byte[] bytes = "fake-universal-jar-bytes".getBytes();
        Files.write(jar, bytes);
        Path pack = tempDir.resolve("pack.zip");
        Files.write(pack, new byte[]{1, 2, 3});

        PackHttpServer server = PackHttpServer.start(pack.toFile(), 0, "/rspm.zip");
        server.registerProtectedExecutableRoute(
                PackHttpServer.EXECUTABLE_UPDATE_PATH,
                () -> new PackHttpServer.ExecutableUpdate(jar.toFile(), "9.9.9", sha256(bytes)),
                () -> {
                    keyResolutions.incrementAndGet();
                    return networkKey;
                });
        String url = server.urlOn("127.0.0.1").replace("/rspm.zip",
                PackHttpServer.EXECUTABLE_UPDATE_PATH);
        return new Fixture(server, bytes, url);
    }

    private static String sha256(byte[] bytes) {
        try {
            return java.util.HexFormat.of().formatHex(
                    java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static HttpResponse<byte[]> get(String url, String authorization, String... headers) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(url)).GET();
        if (authorization != null) request.header("Authorization", authorization);
        if (headers.length > 0) request.headers(headers);
        return HttpClient.newHttpClient()
                .send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    @Test
    void credentiallessRequestGets401WithoutResolvingTheNetworkKey(@TempDir Path tempDir)
            throws Exception {
        AtomicInteger keyResolutions = new AtomicInteger();
        Fixture fixture = startFixture(tempDir, keyResolutions, NETWORK_KEY);
        try (PackHttpServer ignored = fixture.server()) {
            HttpResponse<byte[]> response = get(fixture.url(), null);
            assertEquals(401, response.statusCode());
            assertEquals("Bearer realm=\"rspm-network-update\"",
                    response.headers().firstValue("WWW-Authenticate").orElse(null));
            assertEquals(0, keyResolutions.get(),
                    "unauthenticated probes must not trigger network-key resolution");
        }
    }

    @Test
    void wrongBearerAndRawNetworkKeyAreBothRejected(@TempDir Path tempDir) throws Exception {
        Fixture fixture = startFixture(tempDir, new AtomicInteger(), NETWORK_KEY);
        try (PackHttpServer ignored = fixture.server()) {
            assertEquals(401, get(fixture.url(), "Bearer not-the-token").statusCode());
            assertEquals(401, get(fixture.url(), "Bearer " + NETWORK_KEY).statusCode(),
                    "the raw network key must never work as a bearer token");
        }
    }

    @Test
    void derivedBearerTokenDownloadsTheExactJarBytes(@TempDir Path tempDir) throws Exception {
        Fixture fixture = startFixture(tempDir, new AtomicInteger(), NETWORK_KEY);
        try (PackHttpServer ignored = fixture.server()) {
            HttpResponse<byte[]> response = get(fixture.url(),
                    NetworkAccessToken.authorizationValue(
                            PackHttpServer.EXECUTABLE_UPDATE_TOKEN_DOMAIN, NETWORK_KEY));
            assertEquals(200, response.statusCode());
            assertArrayEquals(fixture.jarBytes(), response.body());
            assertEquals("application/java-archive",
                    response.headers().firstValue("Content-Type").orElse(null));
            assertEquals("no-store",
                    response.headers().firstValue("Cache-Control").orElse(null));
            assertEquals("nosniff",
                    response.headers().firstValue("X-Content-Type-Options").orElse(null));
        }
    }

    @Test
    void answersProveTheNetworkKeyForTheRequestsOwnNonce(@TempDir Path tempDir) throws Exception {
        Fixture fixture = startFixture(tempDir, new AtomicInteger(), NETWORK_KEY);
        String token = NetworkAccessToken.authorizationValue(
                PackHttpServer.EXECUTABLE_UPDATE_TOKEN_DOMAIN, NETWORK_KEY);
        String sha256 = sha256(fixture.jarBytes());
        try (PackHttpServer ignored = fixture.server()) {
            String nonce = ExecutableUpdateProof.newNonce();
            HttpResponse<byte[]> download = get(fixture.url(), token,
                    ExecutableUpdateProof.NONCE_HEADER, nonce);
            assertEquals(200, download.statusCode());
            String proof = download.headers().firstValue(ExecutableUpdateProof.PROOF_HEADER).orElse(null);
            assertTrue(ExecutableUpdateProof.verify(NETWORK_KEY, nonce, "9.9.9", sha256, proof));
            assertFalse(ExecutableUpdateProof.verify(NETWORK_KEY, ExecutableUpdateProof.newNonce(),
                    "9.9.9", sha256, proof));
            assertFalse(ExecutableUpdateProof.verify(NETWORK_KEY, nonce, "9.9.8", sha256, proof));
            assertFalse(ExecutableUpdateProof.verify(NETWORK_KEY, nonce, "9.9.9",
                    sha256("other".getBytes()), proof));
            assertFalse(ExecutableUpdateProof.verify("another-key", nonce, "9.9.9", sha256, proof));

            String cachedNonce = ExecutableUpdateProof.newNonce();
            HttpResponse<byte[]> notModified = get(fixture.url(), token,
                    ExecutableUpdateProof.NONCE_HEADER, cachedNonce,
                    "If-None-Match", download.headers().firstValue("ETag").orElseThrow());
            assertEquals(304, notModified.statusCode());
            assertTrue(ExecutableUpdateProof.verify(NETWORK_KEY, cachedNonce, "9.9.9", sha256,
                    notModified.headers().firstValue(ExecutableUpdateProof.PROOF_HEADER).orElse(null)));

            // An older proxy sends no nonce and still gets the jar.
            HttpResponse<byte[]> olderProxy = get(fixture.url(), token);
            assertEquals(200, olderProxy.statusCode());
            assertTrue(olderProxy.headers().firstValue(ExecutableUpdateProof.PROOF_HEADER).isEmpty());

            // Nothing is signed for a caller that does not hold the key.
            HttpResponse<byte[]> stranger = get(fixture.url(), "Bearer not-the-token",
                    ExecutableUpdateProof.NONCE_HEADER, nonce);
            assertEquals(401, stranger.statusCode());
            assertTrue(stranger.headers().firstValue(ExecutableUpdateProof.PROOF_HEADER).isEmpty());
        }
    }

    @Test
    void theBearerTokenCannotStandInForTheNetworkKey() {
        String token = NetworkAccessToken.derive(PackHttpServer.EXECUTABLE_UPDATE_TOKEN_DOMAIN, NETWORK_KEY);
        String nonce = ExecutableUpdateProof.newNonce();
        String forged = ExecutableUpdateProof.sign(token, nonce, "9.9.9", "abc");
        assertFalse(ExecutableUpdateProof.verify(NETWORK_KEY, nonce, "9.9.9", "abc", forged));
        assertFalse(ExecutableUpdateProof.verify(NETWORK_KEY, nonce, "9.9.9", "abc", token));
        assertFalse(ExecutableUpdateProof.verify(NETWORK_KEY, nonce, "9.9.9", "abc", null));
        assertFalse(ExecutableUpdateProof.verify(null, nonce, "9.9.9", "abc", forged));
    }

    @Test
    void missingNetworkKeyFailsClosedWith503(@TempDir Path tempDir) throws Exception {
        Fixture fixture = startFixture(tempDir, new AtomicInteger(), null);
        try (PackHttpServer ignored = fixture.server()) {
            HttpResponse<byte[]> response = get(fixture.url(), "Bearer anything");
            assertEquals(503, response.statusCode());
        }
    }
}
