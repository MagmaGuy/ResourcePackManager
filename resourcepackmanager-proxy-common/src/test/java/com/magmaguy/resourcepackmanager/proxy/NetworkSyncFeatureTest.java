package com.magmaguy.resourcepackmanager.proxy;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.magmaguy.resourcepackmanager.bridge.UniversalPluginJarInspector;
import com.magmaguy.resourcepackmanager.http.MagmaguyRspClient;
import com.magmaguy.resourcepackmanager.http.PackHttpServer;
import com.sun.net.httpserver.HttpServer;
import com.magmaguy.resourcepackmanager.mixer.engine.MixerLogger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

import java.io.FileOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/** Production HTTP/poll/merge/deploy/update behavior; no proxy or Geyser process is simulated. */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class NetworkSyncFeatureTest {
    private static final int OFFSET = 1;
    private static final String NETWORK_KEY = "rspm-local-sync-test-key";

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void privateNetworkUsesOffsetAndNeverConsultsRegistryOrRelayEvenAfterFailure(@TempDir Path tempDir)
            throws Exception {
        Fixture fixture = writeFixture(tempDir.resolve("backend"), "private_backend");
        var config = new RspmProxyConfig(OFFSET, true, true, false, false, false, null);
        List<String> diagnostics = new CopyOnWriteArrayList<>();
        List<String> requests = new CopyOnWriteArrayList<>();
        HttpServer hoster = HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        hoster.createContext("/", exchange -> {
            try (exchange) {
                requests.add(exchange.getRequestURI().getPath());
                exchange.sendResponseHeaders(503, -1);
            }
        });
        var override = MagmaguyRspClient.class.getDeclaredMethod("useLoopbackBaseUrlForTests", URI.class);
        override.setAccessible(true);
        URI base = URI.create("http://127.0.0.1:" + hoster.getAddress().getPort() + "/rsp/");
        String previous = System.clearProperty(MagmaguyRspClient.DISABLE_REMOTE_RELAY_PROPERTY);
        hoster.start();
        try (AutoCloseable ignored = (AutoCloseable) override.invoke(null, base);
             PackHttpServer backend = backend(fixture, null)) {
            var descriptor = descriptor("private", backend);
            NetworkSync sync = new NetworkSync(logger(diagnostics), noScheduler(), () -> List.of(descriptor),
                    tempDir.resolve("work").toFile(), config, mixerLogger(diagnostics), null, NETWORK_KEY,
                    pack -> { }, null);
            try {
                awaitFirstFetches(sync, 1);
                assertTrue(sync.snapshot().announcedEndpoints().isEmpty());
                backend.close();
                sync.pollOnce();
                var result = sync.snapshot().fetchOutcomes().get("private:" + PackHttpServer.BEDROCK_PACK_PATH);
                assertEquals(NetworkSync.FetchOutcome.Kind.CONNECT_FAILED, result.kind());
                assertEquals(List.of(), requests);
            } finally {
                sync.stop();
            }
        } finally {
            hoster.stop(0);
            if (previous != null) System.setProperty(MagmaguyRspClient.DISABLE_REMOTE_RELAY_PROPERTY, previous);
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void overlappingPollsDoNotRepeatMergeOrAccumulateScratch(@TempDir Path tempDir) throws Exception {
        Fixture fixture = writeFixture(tempDir.resolve("backend"), "single_backend");
        List<String> diagnostics = new CopyOnWriteArrayList<>();
        AtomicInteger merges = new AtomicInteger();
        AtomicInteger publications = new AtomicInteger();
        CountDownLatch mergeEntered = new CountDownLatch(1);
        CountDownLatch finishMerge = new CountDownLatch(1);
        ProxyLogger blockingLogger = new ProxyLogger() {
            public void info(String message) {
                diagnostics.add(message);
                if (!message.startsWith("NetworkSync: inbox stabilized")) return;
                if (merges.incrementAndGet() != 1) return;
                mergeEntered.countDown();
                try {
                    if (!finishMerge.await(10, TimeUnit.SECONDS))
                        throw new AssertionError("merge was never released");
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(exception);
                }
            }
            public void warn(String message) { diagnostics.add(message); }
            public void warn(String message, Throwable failure) { diagnostics.add(message + ": " + failure); }
        };
        String previousRelay = System.setProperty("rspm.test.disableRemoteRelay", "true");
        var workers = Executors.newFixedThreadPool(4);
        NetworkSync sync = null;
        try (PackHttpServer backend = backend(fixture, null)) {
            Path work = tempDir.resolve("work");
            Path geyser = tempDir.resolve("Geyser-Velocity");
            Files.createDirectories(geyser);
            sync = new NetworkSync(blockingLogger, noScheduler(),
                    () -> List.of(descriptor("single", backend)), work.toFile(), OFFSET,
                    mixerLogger(diagnostics), geyser.toFile(), NETWORK_KEY,
                    pack -> publications.incrementAndGet(), ignored -> false);
            awaitFirstFetches(sync, 1); // Discover the participant and establish stable input hashes.
            NetworkSync active = sync;
            Future<?> firstMerge = workers.submit(active::pollOnce);
            assertTrue(mergeEntered.await(5, TimeUnit.SECONDS), () -> String.join("\n", diagnostics));
            List<Future<?>> overlapping = new ArrayList<>();
            for (int i = 0; i < 12; i++) overlapping.add(workers.submit(active::pollOnce));
            for (Future<?> poll : overlapping) poll.get(3, TimeUnit.SECONDS);
            assertEquals(1, merges.get(), "overlapping scheduler dispatch must not start another merge");
            assertEquals(0, publications.get());
            assertTrue(diagnostics.stream().anyMatch(line -> line.contains("skipping overlapping poll")));
            finishMerge.countDown();
            firstMerge.get(10, TimeUnit.SECONDS);
            assertEquals(1, publications.get(), () -> String.join("\n", diagnostics));
            assertPackContains(active.current().packFile().toPath(), fixture);
            assertMappingsContain(work.resolve("merged/rspm_geyser_mappings.json"), fixture);
            for (int i = 0; i < 20; i++) active.pollOnce();
            assertEquals(1, merges.get(), "unchanged inputs must not repeatedly merge");
            assertEquals(1, publications.get());
            try (var paths = Files.walk(work)) {
                assertEquals(List.of(), paths.filter(path -> path.getFileName().toString()
                        .startsWith("_bedrock_merge_scratch_") || path.getFileName().toString()
                        .startsWith(".rspm-network-merge-")).toList(), "completed merges must clean staging");
            }
        } finally {
            finishMerge.countDown();
            workers.shutdownNow();
            assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS));
            if (sync != null) sync.stop();
            if (previousRelay == null) System.clearProperty("rspm.test.disableRemoteRelay");
            else System.setProperty("rspm.test.disableRemoteRelay", previousRelay);
        }
    }

    @Test
    @Timeout(value = 3, unit = TimeUnit.MINUTES)
    void mergesTwoBackendsAndStagesProtectedExecutableUpdate(
            @TempDir Path tempDir) throws Exception {
        Fixture a = writeFixture(tempDir.resolve("backend-a"), "backend_a");
        Fixture b = writeFixture(tempDir.resolve("backend-b"), "backend_b");
        Path offeredUpdate = TestRelease.signed(makeUniversal(
                tempDir.resolve("backend-a/ResourcePackManager.jar"),
                "2.3.0", "backend-new"));
        Path running = makeUniversal(
                tempDir.resolve("proxy-root/plugins/ResourcePackManager.jar"),
                "2.2.9", "proxy-old");

        String previousRelay = System.setProperty("rspm.test.disableRemoteRelay", "true");
        try (PackHttpServer backendA = backend(a, offeredUpdate);
             PackHttpServer backendB = backend(b, null)) {
            assertNotEquals(backendA.port(), backendB.port());
            assertUpdateRouteRejectsMissingToken(backendA);

            BackendListProvider backends = () -> List.of(
                     descriptor("backend-a", backendA), descriptor("backend-b", backendB));
            Path work = tempDir.resolve("proxy-work");
            Path geyser = tempDir.resolve("proxy-plugins/Geyser-Velocity");
            Files.createDirectories(geyser);
            AtomicReference<MergedPack> published = new AtomicReference<>();
            List<String> diagnostics = new ArrayList<>();
            ProxyPluginUpdateCoordinator coordinator = new ProxyPluginUpdateCoordinator(
                    tempDir.resolve("proxy-root/update-work"),
                    running,
                    geyser,
                    NETWORK_KEY,
                    TestRelease.KEYS,
                    logger(diagnostics));
            NetworkSync sync = new NetworkSync(
                    logger(diagnostics), noScheduler(), backends, work.toFile(), OFFSET,
                    mixerLogger(diagnostics), geyser.toFile(), NETWORK_KEY, published::set,
                    coordinator::accept);

            try {
                awaitFirstFetches(sync, 2);
                diagnostics.add("First poll: " + sync.snapshot().fetchOutcomes());
                assertTrue(Files.isRegularFile(coordinator.pendingJar()));
                assertTrue(Files.isRegularFile(coordinator.pendingManifest()));
                assertArrayEquals(Files.readAllBytes(offeredUpdate),
                        Files.readAllBytes(coordinator.pendingJar()));
                assertArrayEquals("proxy-old".getBytes(StandardCharsets.UTF_8), marker(running));
                assertFalse(Files.exists(
                        geyser.resolve("extensions/update/ResourcePackManager.jar")));
                sync.pollOnce();

                MergedPack merged = published.get();
                assertNotNull(merged, () -> String.join("\n", diagnostics) + "\nSecond poll: " + sync.snapshot().fetchOutcomes());
                assertTrue(merged.packFile().isFile());
                assertPackContains(merged.packFile().toPath(), a, b);

                Path mappings = work.resolve("merged/rspm_geyser_mappings.json");
                Path deployed = geyser.resolve("custom_mappings/rspm_geyser_mappings.json");
                assertMappingsContain(mappings, a, b);
                assertTrue(Files.isRegularFile(deployed));
                assertEquals(-1L, Files.mismatch(mappings, deployed));
            } finally {
                sync.stop();
            }
        } finally {
            if (previousRelay == null) System.clearProperty("rspm.test.disableRemoteRelay");
            else System.setProperty("rspm.test.disableRemoteRelay", previousRelay);
        }
    }

    /** Containers often all use port 25565, and the registry then cannot say which server is which. */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void aServerThatStopsDoesNotCostTheNetworkItsPackWhenServersShareAMinecraftPort(@TempDir Path tempDir)
            throws Exception {
        Fixture fixture = writeFixture(tempDir.resolve("backend"), "shared_port");
        List<String> diagnostics = new CopyOnWriteArrayList<>();
        List<MergedPack> published = new CopyOnWriteArrayList<>();
        AtomicInteger withdrawn = new AtomicInteger();
        // Answers for both 127.0.0.1 and 127.0.0.2, as two containers with the same ports would.
        try (PackHttpServer backend = backend(fixture, null); Registry registry = new Registry()) {
            int mcPort = backend.port() - OFFSET;
            registry.announce("backend-a", mcPort, backend.port());
            registry.announce("backend-b", mcPort, backend.port());
            NetworkSync sync = new NetworkSync(logger(diagnostics), noScheduler(),
                    () -> List.of(new BackendListProvider.Backend("lobby", "127.0.0.1", mcPort),
                            new BackendListProvider.Backend("survival", "127.0.0.2", mcPort)),
                    tempDir.resolve("work").toFile(), new RspmProxyConfig(OFFSET, true, true, false, true, false, null),
                    mixerLogger(diagnostics), null, NETWORK_KEY,
                    pack -> { if (pack == null) withdrawn.incrementAndGet(); else published.add(pack); }, null);
            try {
                awaitFirstFetches(sync, 2);
                for (int poll = 0; poll < 6 && published.isEmpty(); poll++) sync.pollOnce();
                assertEquals(1, published.size(), diagnostics.toString());

                registry.forget("backend-a");
                for (int poll = 0; poll < 3; poll++) sync.pollOnce();

                assertEquals(0, withdrawn.get(), "the pack was withdrawn from Bedrock players: " + diagnostics);
                assertNotNull(sync.snapshot().currentMergedPack());
            } finally {
                sync.stop();
            }
        }
    }

    /** A login server without the plugin has the same Minecraft port, and the relay still has an older upload. */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void anOlderUploadDoesNotJoinThePackCopiedFromTheServerItself(@TempDir Path tempDir) throws Exception {
        Fixture current = writeFixture(tempDir.resolve("current"), "current_pack");
        Fixture older = writeFixture(tempDir.resolve("older"), "older_upload");
        List<String> diagnostics = new CopyOnWriteArrayList<>();
        List<MergedPack> published = new CopyOnWriteArrayList<>();
        // Bound to 127.0.0.1 alone, so nothing answers for the login server on 127.0.0.2.
        HttpServer server = HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                String path = exchange.getRequestURI().getPath();
                Path file = path.equals(PackHttpServer.BEDROCK_PACK_PATH) ? current.pack()
                        : path.equals(PackHttpServer.GEYSER_MAPPINGS_PATH) ? current.mappings() : null;
                byte[] body = file == null ? new byte[0] : Files.readAllBytes(file);
                exchange.sendResponseHeaders(file == null ? 404 : 200, file == null ? -1 : body.length);
                if (file != null) exchange.getResponseBody().write(body);
            }
        });
        server.start();
        int httpPort = server.getAddress().getPort();
        try (Registry registry = new Registry()) {
            registry.announce("backend-a", httpPort - OFFSET, httpPort);
            registry.relay("backend-a", older);
            NetworkSync sync = new NetworkSync(logger(diagnostics), noScheduler(),
                    () -> List.of(new BackendListProvider.Backend("lobby", "127.0.0.1", httpPort - OFFSET),
                            new BackendListProvider.Backend("login", "127.0.0.2", httpPort - OFFSET)),
                    tempDir.resolve("work").toFile(), new RspmProxyConfig(OFFSET, true, true, true, true, false, null),
                    mixerLogger(diagnostics), null, NETWORK_KEY, pack -> { if (pack != null) published.add(pack); }, null);
            try {
                for (int poll = 0; poll < 6; poll++) sync.pollOnce();
                Path merged = published.get(published.size() - 1).packFile().toPath();
                assertPackContains(merged, current);
                try (ZipFile zip = new ZipFile(merged.toFile())) {
                    assertNull(zip.getEntry(older.texture()), "from an upload the server itself has replaced since");
                }
            } finally {
                sync.stop();
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void theConsoleSaysOnceWhichServersTheProxyCannotTellApart(@TempDir Path tempDir) throws Exception {
        List<String> diagnostics = new CopyOnWriteArrayList<>();
        try (Registry registry = new Registry()) {
            registry.announce("backend-a", 1, 8163);
            registry.announce("backend-b", 1, 8164);
            NetworkSync sync = new NetworkSync(logger(diagnostics), noScheduler(),
                    () -> List.of(new BackendListProvider.Backend("lobby", "127.0.0.1", 1),
                            new BackendListProvider.Backend("survival", "127.0.0.2", 1)),
                    tempDir.resolve("work").toFile(), new RspmProxyConfig(OFFSET, true, true, false, true, false, null),
                    mixerLogger(diagnostics), null, NETWORK_KEY, pack -> { }, null);
            try {
                for (int poll = 0; poll < 3; poll++) sync.pollOnce();
                List<String> said = diagnostics.stream().filter(line -> line.contains("8163")).toList();
                assertEquals(1, said.size(), diagnostics.toString());
                for (String part : List.of("lobby", "survival", "8164", "networkHttpOffset-v2"))
                    assertTrue(said.get(0).contains(part), said.get(0));
            } finally {
                sync.stop();
            }
        }
    }

    /** The proxy cannot reach the server's own port, and another listed server has the same Minecraft port. */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void aServerOnlyTheRelayReachesIsMergedWhenServersShareAMinecraftPort(@TempDir Path tempDir) throws Exception {
        Fixture fixture = writeFixture(tempDir.resolve("backend"), "relayed");
        List<String> diagnostics = new CopyOnWriteArrayList<>();
        List<MergedPack> published = new CopyOnWriteArrayList<>();
        int closed;
        try (java.net.ServerSocket free = new java.net.ServerSocket(0)) {
            closed = free.getLocalPort();
        }
        try (Registry registry = new Registry()) {
            registry.announce("backend-a", closed - OFFSET, closed);
            registry.relay("backend-a", fixture);
            NetworkSync sync = new NetworkSync(logger(diagnostics), noScheduler(),
                    () -> List.of(new BackendListProvider.Backend("lobby", "127.0.0.1", closed - OFFSET),
                            new BackendListProvider.Backend("survival", "127.0.0.2", closed - OFFSET)),
                    tempDir.resolve("work").toFile(), new RspmProxyConfig(OFFSET, true, true, true, true, false, null),
                    mixerLogger(diagnostics), null, NETWORK_KEY, pack -> { if (pack != null) published.add(pack); }, null);
            try {
                for (int poll = 0; poll < 8 && published.isEmpty(); poll++) sync.pollOnce();
                assertEquals(1, published.size(), diagnostics.toString());
                assertPackContains(published.get(0).packFile().toPath(), fixture);
            } finally {
                sync.stop();
            }
        }
    }

    /** A backend announces itself a moment after its files were already copied by port offset. */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void aServersFirstAnnouncementKeepsThePackAlreadyCopiedFromIt(@TempDir Path tempDir) throws Exception {
        Fixture fixture = writeFixture(tempDir.resolve("backend"), "late_announcement");
        List<String> diagnostics = new CopyOnWriteArrayList<>();
        List<MergedPack> published = new CopyOnWriteArrayList<>();
        AtomicInteger withdrawn = new AtomicInteger();
        try (PackHttpServer backend = backend(fixture, null); Registry registry = new Registry()) {
            NetworkSync sync = new NetworkSync(logger(diagnostics), (task, delay, interval) -> () -> { },
                    () -> List.of(descriptor("lobby", backend)), tempDir.resolve("work").toFile(),
                    new RspmProxyConfig(OFFSET, true, true, false, true, false, null),
                    mixerLogger(diagnostics), null, NETWORK_KEY,
                    pack -> { if (pack == null) withdrawn.incrementAndGet(); else published.add(pack); }, null);
            try {
                awaitFirstFetches(sync, 1);
                for (int poll = 0; poll < 6 && published.isEmpty(); poll++) sync.pollOnce();
                assertEquals(1, published.size(), diagnostics.toString());

                registry.announce("backend-a", backend.port() - OFFSET, backend.port());
                for (int poll = 0; poll < 3; poll++) sync.pollOnce();
                assertEquals(0, withdrawn.get(), "the pack was withdrawn from Bedrock players: " + diagnostics);

                // Another server answering under the same name still starts over.
                registry.forget("backend-a");
                registry.announce("backend-b", backend.port() - OFFSET, backend.port());
                sync.pollOnce();
                assertEquals(1, withdrawn.get(), diagnostics.toString());

                // What it copied from the first one is set aside until the next start.
                Path setAside = tempDir.resolve("work/direct-inbox-quarantine");
                assertTrue(Files.isDirectory(setAside));
                sync.start(0L, 5_000L);
                assertFalse(Files.exists(setAside));
            } finally {
                sync.stop();
            }
        }
    }

    /** Set aside in an earlier run, and a folder in it cannot be opened. */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void aSetAsideFolderThatCannotBeReadDoesNotStopTheStart(@TempDir Path tempDir) throws Exception {
        Path locked = Files.createDirectories(tempDir.resolve("work/direct-inbox-quarantine/lobby/closed"));
        Files.writeString(locked.resolve("bedrock.zip"), "old");
        NetworkSync sync = new NetworkSync(logger(new ArrayList<>()), (task, delay, interval) -> () -> { }, List::of,
                tempDir.resolve("work").toFile(), new RspmProxyConfig(OFFSET, true, true, false, false, false, null),
                mixerLogger(new ArrayList<>()), null, NETWORK_KEY, ready -> { }, null);
        readable(locked, false);
        try {
            sync.start(0L, 5_000L);
        } finally {
            readable(locked, true);
            sync.stop();
        }
        sync.start(0L, 5_000L);
        sync.stop();
        assertFalse(Files.exists(tempDir.resolve("work/direct-inbox-quarantine")), "the next start");
    }

    private static void readable(Path folder, boolean allowed) throws IOException {
        var permissions = Files.getFileAttributeView(folder, java.nio.file.attribute.PosixFileAttributeView.class);
        if (permissions != null) {
            permissions.setPermissions(java.nio.file.attribute.PosixFilePermissions.fromString(allowed ? "rwxr-xr-x" : "---------"));
            return;
        }
        var list = Files.getFileAttributeView(folder, java.nio.file.attribute.AclFileAttributeView.class);
        List<java.nio.file.attribute.AclEntry> entries = new ArrayList<>(list.getAcl());
        entries.removeIf(entry -> entry.type() == java.nio.file.attribute.AclEntryType.DENY);
        if (!allowed) entries.add(0, java.nio.file.attribute.AclEntry.newBuilder().setType(java.nio.file.attribute.AclEntryType.DENY)
                .setPrincipal(folder.getFileSystem().getUserPrincipalLookupService().lookupPrincipalByName(System.getProperty("user.name")))
                .setPermissions(java.nio.file.attribute.AclEntryPermission.LIST_DIRECTORY).build());
        list.setAcl(entries);
    }

    /** Bedrock conversion off, or packs that only change vanilla textures: a normal setup that needs no notice. */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void theProxyKnowsWhenNoServerHasABedrockPack(@TempDir Path tempDir) throws Exception {
        java.util.concurrent.atomic.AtomicReference<java.io.File> pack = new AtomicReference<>();
        try (PackHttpServer lobby = without(null); PackHttpServer survival = without(pack);
             java.net.ServerSocket silent = new java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))) {
            List<BackendListProvider.Backend> listed = new CopyOnWriteArrayList<>(List.of(descriptor("lobby", lobby),
                    descriptor("survival", survival)));
            NetworkSync sync = new NetworkSync(logger(new ArrayList<>()), noScheduler(), () -> List.copyOf(listed),
                    tempDir.resolve("work").toFile(), new RspmProxyConfig(OFFSET, true, true, false, false, false, null),
                    mixerLogger(new ArrayList<>()), null, NETWORK_KEY, ready -> { }, null);
            try {
                sync.pollOnce();
                assertFalse(sync.knowsThatNoServerHasABedrockPack(), "nobody has answered yet");
                pollUntilAnswered(sync, 2);
                assertFalse(sync.knowsThatNoServerHasABedrockPack(), "a server that is starting has no pack yet either");
                aMinuteLater(sync);
                assertTrue(sync.knowsThatNoServerHasABedrockPack());

                // It said so before it went down.
                survival.close();
                sync.pollOnce();
                assertTrue(sync.knowsThatNoServerHasABedrockPack());

                // A listed server that has not been looked at yet may have one.
                listed.add(new BackendListProvider.Backend("event", "127.0.0.1", silent.getLocalPort() - OFFSET));
                sync.pollOnce();
                assertFalse(sync.knowsThatNoServerHasABedrockPack());
            } finally {
                sync.stop();
            }
        }
    }

    private static PackHttpServer without(AtomicReference<java.io.File> pack) throws IOException {
        PackHttpServer server = PackHttpServer.start(() -> pack == null ? null : pack.get(), 0, PackHttpServer.BEDROCK_PACK_PATH);
        server.registerProtectedExecutableRoute(PackHttpServer.EXECUTABLE_UPDATE_PATH, () -> null, () -> NETWORK_KEY);
        return server;
    }

    private static void pollUntilAnswered(NetworkSync sync, int servers) throws InterruptedException {
        for (int poll = 0; poll < 200; poll++) {
            sync.pollOnce();
            if (sync.snapshot().fetchOutcomes().entrySet().stream().filter(entry -> entry.getKey().endsWith(PackHttpServer.BEDROCK_PACK_PATH)
                    && entry.getValue().kind() == NetworkSync.FetchOutcome.Kind.NOT_FOUND_404).count() == servers) return;
            Thread.sleep(20);
        }
        fail(sync.snapshot().toString());
    }

    private static void aMinuteLater(NetworkSync sync) throws Exception {
        var since = NetworkSync.class.getDeclaredField("noBedrockPackSinceNanos");
        since.setAccessible(true);
        since.setLong(sync, since.getLong(sync) - TimeUnit.MINUTES.toNanos(1));
        sync.pollOnce();
    }

    /** An outage of the list's host must not hold up every poll for as long as a request can take. */
    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void theWaitAfterAFailedEndpointListStartsWhenItFailed(@TempDir Path tempDir) throws Exception {
        try (Registry registry = new Registry()) {
            registry.failAfterMillis = 1_500L;
            NetworkSync sync = new NetworkSync(logger(new ArrayList<>()), noScheduler(),
                    () -> List.of(new BackendListProvider.Backend("lobby", "127.0.0.1", 1)),
                    tempDir.resolve("work").toFile(), new RspmProxyConfig(OFFSET, true, true, false, true, false, null),
                    mixerLogger(new ArrayList<>()), null, NETWORK_KEY, pack -> { }, null);
            try {
                java.time.Instant started = java.time.Instant.now();
                sync.pollOnce();
                var next = NetworkSync.class.getDeclaredField("nextEndpointListAttemptAt");
                next.setAccessible(true);
                java.time.Duration wait = java.time.Duration.between(started, (java.time.Instant) next.get(sync));
                assertTrue(wait.toMillis() >= 31_500L, "the next attempt is due " + wait + " after the failed one began");
            } finally {
                sync.stop();
            }
        }
    }

    /** A server that crashes or loses its network halfway through leaves the connection open and silent. */
    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void aDownloadThatFallsSilentEnds(@TempDir Path tempDir) throws Exception {
        try (java.net.ServerSocket silent = new java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))) {
            Thread server = new Thread(() -> {
                try (java.net.Socket client = silent.accept()) {
                    client.getInputStream().read(new byte[4096]);
                    java.io.OutputStream out = client.getOutputStream();
                    out.write("HTTP/1.1 200 OK\r\nContent-Length: 1000000\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                    // Slow but steady for longer than the allowed silence, then nothing more.
                    for (int part = 0; part < 8; part++) {
                        out.write(new byte[1000]);
                        out.flush();
                        Thread.sleep(150);
                    }
                    client.getInputStream().read();
                } catch (IOException | InterruptedException ended) {
                    // The client gave up, as it should.
                }
            });
            server.setDaemon(true);
            server.start();
            Path file = tempDir.resolve("pack.part");
            var request = java.net.http.HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + silent.getLocalPort() + "/"))
                    .timeout(java.time.Duration.ofSeconds(5)).build();
            long started = System.nanoTime();
            IOException failure = assertThrows(IOException.class, () -> java.net.http.HttpClient.newHttpClient()
                    .send(request, NetworkSync.toFile(file, 2_000_000L, java.time.Duration.ofMillis(700))));
            long millis = (System.nanoTime() - started) / 1_000_000L;
            assertTrue(failure.getMessage().contains("stopped sending"), failure.toString());
            assertTrue(millis >= 1_500L && millis < 10_000L, millis + " ms");
            assertEquals(8000L, Files.size(file));
        }
    }

    /** The hoster's list of announced backends, on loopback. */
    private static final class Registry implements AutoCloseable {
        private final java.util.Map<String, String> announced = new java.util.concurrent.ConcurrentSkipListMap<>();
        private final java.util.Map<String, Path> relayed = new java.util.concurrent.ConcurrentSkipListMap<>();
        private final HttpServer server;
        private final AutoCloseable override;
        private final String previous;
        volatile long failAfterMillis;

        Registry() throws Exception {
            server = HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", exchange -> {
                try (exchange) {
                    exchange.getRequestBody().readAllBytes();
                    if (failAfterMillis > 0) {
                        Thread.sleep(failAfterMillis);
                        exchange.sendResponseHeaders(503, -1);
                        return;
                    }
                    String path = exchange.getRequestURI().getPath();
                    byte[] body = path.endsWith("/bedrock/list") ? relayList()
                            : path.contains("/bedrock/file/") ? Files.readAllBytes(relayed.get(path.substring(path.indexOf("/backend-") + 1)))
                            : ("{\"success\":true,\"endpoints\":[" + String.join(",", announced.values()) + "]}")
                            .getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            });
            server.start();
            var method = MagmaguyRspClient.class.getDeclaredMethod("useLoopbackBaseUrlForTests", URI.class);
            method.setAccessible(true);
            previous = System.clearProperty(MagmaguyRspClient.DISABLE_REMOTE_RELAY_PROPERTY);
            override = (AutoCloseable) method.invoke(null,
                    URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/rsp/"));
        }

        void announce(String backendId, int mcPort, int httpPort) {
            JsonObject endpoint = new JsonObject();
            endpoint.addProperty("backendId", backendId);
            endpoint.addProperty("publicHost", "203.0.113.20");
            endpoint.addProperty("mcPort", mcPort);
            endpoint.addProperty("httpPort", httpPort);
            announced.put(backendId, endpoint.toString());
        }

        void forget(String backendId) {
            announced.remove(backendId);
        }

        /** What this backend has uploaded for proxies that cannot reach it. */
        void relay(String backendId, Fixture fixture) {
            relayed.put(backendId + "/zip", fixture.pack());
            relayed.put(backendId + "/mappings", fixture.mappings());
        }

        private byte[] relayList() throws IOException {
            JsonArray entries = new JsonArray();
            for (var file : relayed.entrySet()) {
                byte[] bytes = Files.readAllBytes(file.getValue());
                JsonObject entry = new JsonObject();
                entry.addProperty("backendId", file.getKey().substring(0, file.getKey().indexOf('/')));
                entry.addProperty("kind", file.getKey().substring(file.getKey().indexOf('/') + 1));
                entry.addProperty("sizeBytes", bytes.length);
                entry.addProperty("sha1", sha1(bytes));
                entries.add(entry);
            }
            return ("{\"success\":true,\"entries\":" + entries + "}").getBytes(StandardCharsets.UTF_8);
        }

        private static String sha1(byte[] bytes) {
            try {
                return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-1").digest(bytes));
            } catch (java.security.NoSuchAlgorithmException impossible) {
                throw new IllegalStateException(impossible);
            }
        }

        @Override
        public void close() throws Exception {
            override.close();
            server.stop(0);
            if (previous != null) System.setProperty(MagmaguyRspClient.DISABLE_REMOTE_RELAY_PROPERTY, previous);
        }
    }

    private static PackHttpServer backend(Fixture fixture, Path executableUpdate) throws IOException {
        PackHttpServer server = PackHttpServer.start(fixture.pack().toFile(), 0, PackHttpServer.BEDROCK_PACK_PATH);
        try {
            server.registerFileRoute(PackHttpServer.GEYSER_MAPPINGS_PATH, fixture.mappings().toFile(), "application/json");
            server.registerProtectedExecutableRoute(PackHttpServer.EXECUTABLE_UPDATE_PATH,
                    () -> executableUpdate == null ? null : updateArtifact(executableUpdate), () -> NETWORK_KEY);
            return server;
        } catch (RuntimeException | Error failure) {
            server.close();
            throw failure;
        }
    }

    static PackHttpServer.ExecutableUpdate updateArtifact(Path jar) {
        try {
            var inspection = UniversalPluginJarInspector.inspect(jar);
            return new PackHttpServer.ExecutableUpdate(jar.toFile(), inspection.version(), inspection.sha256());
        } catch (IOException exception) {
            throw new java.io.UncheckedIOException(exception);
        }
    }

    private static BackendListProvider.Backend descriptor(String name, PackHttpServer server) {
        return new BackendListProvider.Backend(name, "127.0.0.1", server.port() - OFFSET);
    }

    private static void awaitFirstFetches(NetworkSync sync, int backends) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        do {
            sync.pollOnce();
            long fetched = sync.snapshot().fetchOutcomes().entrySet().stream()
                    .filter(entry -> entry.getKey().endsWith(":" + PackHttpServer.BEDROCK_PACK_PATH)
                            && (entry.getValue().kind() == NetworkSync.FetchOutcome.Kind.OK_200
                            || entry.getValue().kind() == NetworkSync.FetchOutcome.Kind.NOT_MODIFIED_304)).count();
            if (fetched == backends) return;
            Thread.sleep(20);
        } while (System.nanoTime() < deadline);
        fail("Participants did not produce their first pack fetch: " + sync.snapshot());
    }

    private static void assertUpdateRouteRejectsMissingToken(PackHttpServer backend) throws Exception {
        URI updateUri = URI.create("http://127.0.0.1:" + backend.port() + PackHttpServer.EXECUTABLE_UPDATE_PATH);
        HttpURLConnection connection = (HttpURLConnection) updateUri.toURL().openConnection();
        connection.setConnectTimeout(2000);
        connection.setReadTimeout(2000);
        try {
            assertEquals(401, connection.getResponseCode());
        } finally {
            connection.disconnect();
        }
    }

    private static Fixture writeFixture(Path directory, String marker)
            throws Exception {
        Files.createDirectories(directory);
        Path pack = directory.resolve("bedrock.zip");
        String texture = "textures/items/" + marker + ".png";
        UUID header = UUID.nameUUIDFromBytes((marker + ":header").getBytes(StandardCharsets.UTF_8));
        UUID module = UUID.nameUUIDFromBytes((marker + ":module").getBytes(StandardCharsets.UTF_8));
        String identifier = "rspm:" + marker;
        Path mappings = directory.resolve("mappings.json");
        Files.writeString(mappings, """
                {"format_version":2,"items":{"minecraft:leather_horse_armor":[{
                "type":"definition","bedrock_identifier":"%s",
                "bedrock_options":{"icon":"%s_item"},"model":"%s"}]}}
                """.formatted(identifier, marker, identifier), StandardCharsets.UTF_8);
        try (ZipOutputStream zip = new ZipOutputStream(new FileOutputStream(pack.toFile()))) {
            entry(zip, "manifest.json", """
                    {"format_version":2,"header":{"name":"%s","description":"system test",
                    "uuid":"%s","version":[1,0,0],"min_engine_version":[1,21,0]},
                    "modules":[{"type":"resources","uuid":"%s","version":[1,0,0]}]}
                    """.formatted(marker, header, module));
            entry(zip, "textures/item_texture.json", """
                    {"resource_pack_name":"%s","texture_name":"atlas.items","texture_data":{
                    "%s_item":{"textures":"textures/items/%s"}}}
                    """.formatted(marker, marker, marker));
            entry(zip, texture, marker);
            byte[] mappingBytes = Files.readAllBytes(mappings);
            entry(zip, "rspm_artifact_set.json", """
                    {"formatVersion":1,"generationId":"%s","mappingsPresent":true,
                    "mappingsSha1":"%s","mappingsSize":%d}
                    """.formatted(header, java.util.HexFormat.of().formatHex(
                    java.security.MessageDigest.getInstance("SHA-1").digest(mappingBytes)), mappingBytes.length));
        }
        return new Fixture(pack, mappings, texture, marker, identifier);
    }

    private static void entry(ZipOutputStream zip, String name, String content) throws IOException {
        ZipEntry entry = new ZipEntry(name);
        entry.setTime(0L);
        zip.putNextEntry(entry);
        zip.write(content.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }

    static Path makeUniversal(Path path, String version, String marker)
            throws IOException {
        Files.createDirectories(path.getParent());
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(path))) {
            entry(zip, "plugin.yml",
                    "name: ResourcePackManager\nversion: " + version + "\n");
            entry(zip, "velocity-plugin.json",
                    "{\"id\":\"resourcepackmanager\",\"version\":\"" + version + "\"}");
            entry(zip, "bungee.yml",
                    "name: ResourcePackManager\nversion: " + version + "\n");
            entry(zip, "extension.yml",
                    "name: ResourcePackManagerGeyserBridge\nversion: " + version + "\n");
            for (String entrypoint : UniversalPluginJarInspector.ENTRYPOINT_ENTRIES) {
                entry(zip, entrypoint, "class");
            }
            entry(zip, "fixture-marker.txt", marker);
        }
        return path;
    }

    static byte[] marker(Path jar) throws IOException {
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            return zip.getInputStream(zip.getEntry("fixture-marker.txt")).readAllBytes();
        }
    }

    private static void assertPackContains(Path merged, Fixture... fixtures) throws IOException {
        try (ZipFile zip = new ZipFile(merged.toFile())) {
            for (Fixture fixture : fixtures) {
                ZipEntry entry = zip.getEntry(fixture.texture());
                assertNotNull(entry, "missing " + fixture.texture());
                try (var input = zip.getInputStream(entry)) {
                    assertArrayEquals(fixture.marker().getBytes(StandardCharsets.UTF_8), input.readAllBytes());
                }
            }
        }
    }

    private static void assertMappingsContain(Path mappings, Fixture... fixtures) throws IOException {
        assertTrue(Files.isRegularFile(mappings));
        JsonObject root = JsonParser.parseString(Files.readString(mappings)).getAsJsonObject();
        JsonArray definitions = root.getAsJsonObject("items")
                .getAsJsonArray("minecraft:leather_horse_armor");
        for (Fixture fixture : fixtures) {
            boolean found = false;
            for (var definition : definitions) {
                if (definition.isJsonObject()
                        && fixture.identifier().equals(definition.getAsJsonObject()
                        .get("bedrock_identifier").getAsString())) {
                    found = true;
                    break;
                }
            }
            assertTrue(found, "missing " + fixture.identifier());
        }
    }

    static ProxyLogger logger(List<String> diagnostics) {
        return new ProxyLogger() {
            public void info(String message) { diagnostics.add(message); }
            public void warn(String message) { diagnostics.add(message); }
            public void warn(String message, Throwable throwable) { diagnostics.add(message + ": " + throwable); }
        };
    }

    static MixerLogger mixerLogger(List<String> diagnostics) {
        return new MixerLogger() {
            public void info(String message) { diagnostics.add(message); }
            public void warn(String message) { diagnostics.add(message); }
            public void collision(String message) { diagnostics.add(message); }
        };
    }

    static ProxySchedulerAdapter noScheduler() {
        return new ProxySchedulerAdapter() {
            public Cancellable scheduleRepeating(Runnable task, long initialDelayMillis, long intervalMillis) {
                throw new AssertionError("unexpected scheduling");
            }
        };
    }

    private record Fixture(Path pack, Path mappings, String texture, String marker, String identifier) { }
}
