package com.magmaguy.resourcepackmanager.proxy;

import com.magmaguy.resourcepackmanager.bridge.UniversalPluginJarInspector;
import com.magmaguy.resourcepackmanager.http.ExecutableUpdateProof;
import com.magmaguy.resourcepackmanager.http.PackHttpServer;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.*;

/** Which update jars a proxy installs: real polls over HTTP against genuine and foreign servers. */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class ProxyPluginUpdateProofTest {
    private static final String NETWORK_KEY = "rspm-update-proof-test-key";
    private static final String RELAY_SWITCH = "rspm.test.disableRemoteRelay";

    @TempDir
    Path temp;
    private final List<String> log = new CopyOnWriteArrayList<>();
    private String previousRelay;
    private Path running;
    private Path offered;
    private ProxyPluginUpdateCoordinator coordinator;

    @BeforeEach
    void installProxy() throws Exception {
        previousRelay = System.setProperty(RELAY_SWITCH, "true");
        running = NetworkSyncFeatureTest.makeUniversal(
                temp.resolve("proxy/plugins/ResourcePackManager.jar"), "2.2.9", "old");
        offered = release("backend/offered.jar", "2.3.0", "new");
        coordinator = coordinator(NETWORK_KEY);
    }

    @AfterEach
    void restoreRelaySwitch() {
        if (previousRelay == null) System.clearProperty(RELAY_SWITCH);
        else System.setProperty(RELAY_SWITCH, previousRelay);
    }

    @Test
    void aProvenJarIsStagedAndAppliedAtShutdown() throws Exception {
        try (PackHttpServer backend = genuineBackend()) {
            poll(backend.port(), 3);
        }
        assertArrayEquals(Files.readAllBytes(offered), Files.readAllBytes(coordinator.pendingJar()));
        assertEquals("old", marker(), "the loaded jar is not touched before the proxy stops");

        assertTrue(coordinator.applyPendingAtShutdown(), this::log);
        assertEquals("new", marker());
        assertFalse(Files.exists(coordinator.pendingJar()));
        assertEquals(0, handUpdateNotices());
    }

    @Test
    void anOlderBackendWithoutAProofIsReportedOnceAndNotInstalled() throws Exception {
        HttpServer backend = server(offered, nonce -> null);
        try {
            poll(backend.getAddress().getPort(), 6);
        } finally {
            backend.stop(0);
        }
        assertNothingInstalled();
        assertEquals(1, handUpdateNotices(), this::log);
    }

    @Test
    void anOlderBackendOnTheProxysOwnVersionIsNoReasonForANotice() throws Exception {
        HttpServer backend = server(running, nonce -> null);
        try {
            poll(backend.getAddress().getPort(), 4);
        } finally {
            backend.stop(0);
        }
        assertNothingInstalled();
        assertEquals(0, handUpdateNotices(), this::log);
    }

    @Test
    void aProofMadeWithAnotherKeyIsRejected() throws Exception {
        assertRejected(offered, nonce -> prove("another-key", nonce, offered));
    }

    @Test
    void aProofRecordedForAnEarlierRequestIsRejected() throws Exception {
        String recorded = prove(NETWORK_KEY, ExecutableUpdateProof.newNonce(), offered);
        assertRejected(offered, nonce -> recorded);
    }

    @Test
    void aJarChangedAfterItWasSignedIsRejected() throws Exception {
        Path swapped = release("rogue/swapped.jar", "2.3.0", "rogue");
        assertRejected(swapped, nonce -> prove(NETWORK_KEY, nonce, offered));
    }

    @Test
    void aProvenJarOfAnOlderVersionIsNotInstalled() throws Exception {
        assertIgnored(release("backend/older.jar", "2.2.8", "older"));
    }

    @Test
    void anotherJarOfTheSameVersionIsNotInstalled() throws Exception {
        assertIgnored(release("backend/same.jar", "2.2.9", "same"));
    }

    @Test
    void anUnsignedJarFromAServerWithTheNetworkKeyIsRefused() throws Exception {
        assertNotARelease(NetworkSyncFeatureTest.makeUniversal(
                temp.resolve("rogue/unsigned.jar"), "2.3.0", "rogue"), "no release signature");
    }

    @Test
    void aSignedJarThatWasAlteredIsRefused() throws Exception {
        byte[] altered = Files.readAllBytes(offered);
        // The descriptors stay readable: only the stored time of the first entry changes.
        altered[10] ^= 1;
        assertNotARelease(Files.write(temp.resolve("rogue.jar"), altered), "changed after it was signed");
    }

    @Test
    void aJarSignedWithAnotherKeyIsRefused() throws Exception {
        assertNotARelease(TestRelease.signed(NetworkSyncFeatureTest.makeUniversal(
                temp.resolve("rogue/key.jar"), "2.3.0", "rogue"), "ResourcePackManager", "2.3.0",
                TestRelease.newKey()), "does not know");
    }

    @Test
    void aJarSignedAsAnotherPluginOrVersionIsRefused() throws Exception {
        assertNotARelease(TestRelease.signed(NetworkSyncFeatureTest.makeUniversal(
                temp.resolve("rogue/plugin.jar"), "2.3.0", "rogue"), "EliteMobs", "2.3.0",
                TestRelease.KEY), "release of EliteMobs");
        assertNotARelease(TestRelease.signed(NetworkSyncFeatureTest.makeUniversal(
                temp.resolve("rogue/version.jar"), "2.3.0", "rogue"), "ResourcePackManager", "2.2.9",
                TestRelease.KEY), "signed as version 2.2.9");
    }

    @Test
    void aTestBuildInstallsNothing() throws Exception {
        String nonce = ExecutableUpdateProof.newNonce();
        assertTrue(new ProxyPluginUpdateCoordinator(temp.resolve("proxy/work"), running, null, NETWORK_KEY,
                java.util.Map.of(), NetworkSyncFeatureTest.logger(log)).accept(new ProxyPluginUpdateCoordinator.Offer(
                "backend", offered, nonce, prove(NETWORK_KEY, nonce, offered))), "nothing changes by asking again");
        assertNothingInstalled();
        assertTrue(log().contains("knows no release key"), this::log);
    }

    @Test
    void anAnswerWithoutAnEndIsCutOff() throws Exception {
        HttpServer endless = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        endless.createContext("/", exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(200, 0);
                while (true) exchange.getResponseBody().write(new byte[8192]);
            }
        });
        endless.start();
        Path file = temp.resolve("answer.part");
        try (var client = java.net.http.HttpClient.newHttpClient()) {
            var request = java.net.http.HttpRequest.newBuilder(java.net.URI.create(
                    "http://127.0.0.1:" + endless.getAddress().getPort() + "/")).build();
            var failure = assertThrows(java.io.IOException.class,
                    () -> client.send(request, NetworkSync.toFile(file, 100_000)));
            assertTrue(failure.getMessage().contains("larger than 100000 bytes"), failure::toString);
        } finally {
            endless.stop(0);
        }
        assertTrue(Files.size(file) <= 100_000);
        Files.delete(file);
    }

    @Test
    void aProxyWithoutANetworkKeyInstallsNothing() throws Exception {
        String nonce = ExecutableUpdateProof.newNonce();
        for (String missing : new String[]{null, "", "  "}) {
            assertFalse(coordinator(missing).accept(new ProxyPluginUpdateCoordinator.Offer(
                    "backend", offered, nonce, prove(NETWORK_KEY, nonce, offered))));
        }
        assertNothingInstalled();
    }

    @Test
    void aCandidateCachedByAnOlderVersionNeedsAProofToo() throws Exception {
        Path cached = temp.resolve("work/plugin-update-candidates/backend.jar");
        Files.createDirectories(cached.getParent());
        Files.copy(offered, cached);
        Files.writeString(cached.resolveSibling("backend.jar.etag"), etag(offered));

        HttpServer older = server(offered, nonce -> null);
        try {
            poll(older.getAddress().getPort(), 3);
        } finally {
            older.stop(0);
        }
        assertNothingInstalled();

        HttpServer updated = server(offered, nonce -> prove(NETWORK_KEY, nonce, offered));
        try {
            poll(updated.getAddress().getPort(), 3);
        } finally {
            updated.stop(0);
        }
        assertArrayEquals(Files.readAllBytes(offered), Files.readAllBytes(coordinator.pendingJar()));
    }

    @Test
    void aJarStagedByAnOlderVersionIsDiscardedAtShutdown() throws Exception {
        stage();
        Properties manifest = manifest();
        manifest.remove("proof");
        manifest.remove("proofNonce");
        store(manifest);

        assertFalse(coordinator.applyPendingAtShutdown());
        assertNothingInstalled();
        assertFalse(Files.exists(coordinator.pendingManifest()));
        assertEquals(1, log.stream().filter(line -> line.contains("Discarded the staged")).count(), this::log);

        assertFalse(coordinator.applyPendingAtShutdown());
        assertEquals(1, log.stream().filter(line -> line.contains("Discarded the staged")).count(), this::log);
    }

    /** What 2.4.20 leaves behind: a jar with a valid proof that nobody signed. */
    @Test
    void anUnsignedJarStagedByAnOlderVersionIsDiscardedAtShutdown() throws Exception {
        stage();
        Path unsigned = NetworkSyncFeatureTest.makeUniversal(coordinator.pendingJar(), "2.3.0", "rogue");
        String nonce = ExecutableUpdateProof.newNonce();
        Properties manifest = manifest();
        manifest.setProperty("newSha256", UniversalPluginJarInspector.sha256(unsigned));
        manifest.setProperty("newSize", Long.toString(Files.size(unsigned)));
        manifest.setProperty("proofNonce", nonce);
        manifest.setProperty("proof", prove(NETWORK_KEY, nonce, unsigned));
        store(manifest);

        assertFalse(coordinator.applyPendingAtShutdown());
        assertTrue(log().contains("Discarded the staged ResourcePackManager 2.3.0: it has no release signature"), this::log);
        assertNothingInstalled();
    }

    @Test
    void aStagedJarIsDiscardedWhenTheProxyWasUpdatedByHandMeanwhile() throws Exception {
        stage();
        NetworkSyncFeatureTest.makeUniversal(running, "2.4.0", "old");
        assertFalse(coordinator.applyPendingAtShutdown());
        assertNothingInstalled();
        assertFalse(Files.exists(coordinator.pendingManifest()));
        assertEquals("2.4.0", UniversalPluginJarInspector.inspect(running).version());
    }

    @Test
    void aStagedJarReplacedAfterItsProofIsDiscardedAtShutdown() throws Exception {
        stage();
        Path rogue = release(temp.relativize(coordinator.pendingJar()).toString(), "2.3.0", "rogue");
        Properties manifest = manifest();
        manifest.setProperty("newSha256", UniversalPluginJarInspector.sha256(rogue));
        manifest.setProperty("newSize", Long.toString(Files.size(rogue)));
        store(manifest);

        assertFalse(coordinator.applyPendingAtShutdown());
        assertNothingInstalled();
    }

    @Test
    void aStagedJarIsKeptButNotAppliedWhileTheNetworkKeyCannotBeRead() throws Exception {
        stage();
        assertFalse(coordinator(null).applyPendingAtShutdown());
        assertEquals("old", marker());
        assertTrue(Files.exists(coordinator.pendingJar()));
        assertTrue(coordinator.applyPendingAtShutdown(), this::log);
        assertEquals("new", marker());
    }

    private Path release(String path, String version, String marker) throws Exception {
        return TestRelease.signed(NetworkSyncFeatureTest.makeUniversal(temp.resolve(path), version, marker));
    }

    /** Not newer than the proxy: not installed, and nothing for the admin to do. */
    private void assertIgnored(Path jar) throws Exception {
        HttpServer backend = server(jar, nonce -> prove(NETWORK_KEY, nonce, jar));
        try {
            poll(backend.getAddress().getPort(), 3);
        } finally {
            backend.stop(0);
        }
        assertNothingInstalled();
        assertEquals(0, handUpdateNotices(), this::log);
    }

    /** Offered by a server that holds the network key, which is not enough. */
    private void assertNotARelease(Path jar, String reason) throws Exception {
        log.clear();
        coordinator = coordinator(NETWORK_KEY);
        assertRejected(jar, nonce -> prove(NETWORK_KEY, nonce, jar));
        assertTrue(log().contains("that jar is not a release: ") && log().contains(reason), this::log);
    }

    private void assertRejected(Path jar, UnaryOperator<String> proof) throws Exception {
        HttpServer foreign = server(jar, proof);
        try {
            poll(foreign.getAddress().getPort(), 4);
        } finally {
            foreign.stop(0);
        }
        assertNothingInstalled();
        assertEquals(1, handUpdateNotices(), this::log);
    }

    private void assertNothingInstalled() throws Exception {
        assertFalse(Files.exists(coordinator.pendingJar()), this::log);
        coordinator.applyPendingAtShutdown();
        assertEquals("old", marker());
    }

    private void stage() throws Exception {
        String nonce = ExecutableUpdateProof.newNonce();
        assertTrue(coordinator.accept(new ProxyPluginUpdateCoordinator.Offer(
                "backend", offered, nonce, prove(NETWORK_KEY, nonce, offered))), this::log);
        assertTrue(Files.exists(coordinator.pendingJar()));
    }

    private ProxyPluginUpdateCoordinator coordinator(String key) {
        return new ProxyPluginUpdateCoordinator(
                temp.resolve("proxy/work"), running, null, key, TestRelease.KEYS, NetworkSyncFeatureTest.logger(log));
    }

    private PackHttpServer genuineBackend() throws Exception {
        PackHttpServer server = PackHttpServer.start(temp.resolve("none.zip").toFile(), 0, "/rspm.zip");
        server.registerProtectedExecutableRoute(PackHttpServer.EXECUTABLE_UPDATE_PATH,
                () -> NetworkSyncFeatureTest.updateArtifact(offered), () -> NETWORK_KEY);
        return server;
    }

    /** Answers the update route the way 2.4.19 does, plus whatever {@code proof} returns for the nonce. */
    private HttpServer server(Path jar, UnaryOperator<String> proof) throws Exception {
        byte[] bytes = Files.readAllBytes(jar);
        String etag = etag(jar);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(PackHttpServer.EXECUTABLE_UPDATE_PATH, exchange -> {
            try (exchange) {
                if (exchange.getRequestHeaders().getFirst("Authorization") == null) {
                    exchange.getResponseHeaders().set("WWW-Authenticate",
                            PackHttpServer.EXECUTABLE_UPDATE_AUTH_CHALLENGE);
                    exchange.sendResponseHeaders(401, -1);
                    return;
                }
                String nonce = exchange.getRequestHeaders().getFirst(ExecutableUpdateProof.NONCE_HEADER);
                String answer = proof.apply(nonce);
                if (answer != null) exchange.getResponseHeaders().set(ExecutableUpdateProof.PROOF_HEADER, answer);
                exchange.getResponseHeaders().set("ETag", etag);
                if (etag.equals(exchange.getRequestHeaders().getFirst("If-None-Match"))) {
                    exchange.sendResponseHeaders(304, -1);
                    return;
                }
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        return server;
    }

    /** Polls until the backend answered {@code requests} times on the update route. */
    private void poll(int port, int requests) throws Exception {
        NetworkSync sync = new NetworkSync(NetworkSyncFeatureTest.logger(log), NetworkSyncFeatureTest.noScheduler(),
                () -> List.of(new BackendListProvider.Backend("backend", "127.0.0.1", port - 1)),
                temp.resolve("work").toFile(), 1, NetworkSyncFeatureTest.mixerLogger(new ArrayList<>()), null,
                NETWORK_KEY, pack -> { }, coordinator::accept);
        try {
            String key = "backend:" + PackHttpServer.EXECUTABLE_UPDATE_PATH;
            int fetched = 0;
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (fetched < requests && System.nanoTime() < deadline) {
                sync.pollOnce();
                if (sync.snapshot().fetchOutcomes().containsKey(key)) fetched++;
                else Thread.sleep(20);
            }
            assertEquals(requests, fetched, this::log);
        } finally {
            sync.stop();
        }
    }

    private static String prove(String key, String nonce, Path jar) {
        PackHttpServer.ExecutableUpdate update = NetworkSyncFeatureTest.updateArtifact(jar);
        return ExecutableUpdateProof.sign(key, nonce, update.version(), update.sha256());
    }

    private static String etag(Path jar) throws Exception {
        return "\"" + UniversalPluginJarInspector.sha256(jar) + "\"";
    }

    private String marker() throws Exception {
        return new String(NetworkSyncFeatureTest.marker(running), StandardCharsets.UTF_8);
    }

    private Properties manifest() throws Exception {
        Properties manifest = new Properties();
        try (var input = Files.newInputStream(coordinator.pendingManifest())) {
            manifest.load(input);
        }
        return manifest;
    }

    private void store(Properties manifest) throws Exception {
        try (var output = Files.newOutputStream(coordinator.pendingManifest())) {
            manifest.store(output, null);
        }
    }

    private long handUpdateNotices() {
        return log.stream().filter(line -> line.contains("Update the proxy by hand")).count();
    }

    private String log() {
        return String.join("\n", log);
    }
}
