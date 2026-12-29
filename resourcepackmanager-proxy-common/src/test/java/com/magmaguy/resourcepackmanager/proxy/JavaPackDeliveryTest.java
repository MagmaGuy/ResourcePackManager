package com.magmaguy.resourcepackmanager.proxy;

import com.magmaguy.resourcepackmanager.http.PackHttpServer;
import com.magmaguy.resourcepackmanager.http.delivery.HostPort;
import com.magmaguy.resourcepackmanager.http.delivery.ProxyRouteMessage;
import com.magmaguy.resourcepackmanager.http.gameport.GamePortPackService;
import com.magmaguy.resourcepackmanager.http.gameport.ServerChannelInjector;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A proxy listener on loopback with two private backends behind it, each a real
 * {@link PackHttpServer} serving its own pack on {@code /rspm.zip}. No Geyser, no Bedrock
 * artifacts: the Java path must stand on its own.
 */
class JavaPackDeliveryTest {

    private static final String KEY = "test-network-key";

    @TempDir
    Path tempDir;

    private final List<BackendListProvider.Backend> backends = new ArrayList<>();
    private final List<PackHttpServer> servers = new ArrayList<>();
    private final List<String> changed = new CopyOnWriteArrayList<>();
    private EventLoopGroup group;
    private Channel listener;
    private JavaPackDelivery delivery;
    private int proxyPort;

    private static final ProxyLogger QUIET = new ProxyLogger() {
        @Override
        public void info(String message) {
        }

        @Override
        public void warn(String message) {
        }

        @Override
        public void warn(String message, Throwable t) {
        }
    };

    @BeforeEach
    void start() throws Exception {
        System.setProperty(com.magmaguy.resourcepackmanager.http.MagmaguyRspClient.DISABLE_REMOTE_RELAY_PROPERTY, "true");
        group = new NioEventLoopGroup(2);
        listener = new ServerBootstrap().group(group).channel(NioServerSocketChannel.class)
                .childHandler(new ChannelInitializer<Channel>() {
                    @Override
                    protected void initChannel(Channel channel) {
                        channel.pipeline().addLast(new ChannelInboundHandlerAdapter());
                    }
                }).bind(new InetSocketAddress("127.0.0.1", 0)).sync().channel();
        proxyPort = ((InetSocketAddress) listener.localAddress()).getPort();
        delivery = newDelivery(true);
        delivery.setOnBackendPackChanged(changed::add);
        assertTrue(ServerChannelInjector.inject(listener, delivery.service()));
        delivery.listenerHooked(true, null);
    }

    private JavaPackDelivery newDelivery(boolean enabled) {
        return newDelivery(enabled, RspmProxyConfig.defaults(0));
    }

    private JavaPackDelivery newDelivery(boolean enabled, RspmProxyConfig config) {
        // Offset 0: each fixture's HTTP server stands in for "Minecraft port + offset".
        return new JavaPackDelivery(QUIET, (task, delay, interval) -> () -> { }, () -> List.copyOf(backends),
                () -> 0, List::of, tempDir.resolve("work").toFile(), KEY, () -> proxyPort,
                () -> List.of((InetSocketAddress) listener.localAddress()), enabled, config);
    }

    private void disableOutsideChecks(HostPort address) {
        ServerChannelInjector.eject(listener);
        delivery.stop();
        delivery = newDelivery(true, new RspmProxyConfig(0, true, true, false, false, false, address));
        assertTrue(ServerChannelInjector.inject(listener, delivery.service()));
        delivery.listenerHooked(true, null);
        delivery.publicIpSource = () -> { throw new AssertionError("public IP lookup"); };
        delivery.publicPortProbe = url -> { throw new AssertionError("outside check"); };
    }

    @AfterEach
    void stop() throws Exception {
        delivery.stop();
        for (PackHttpServer server : servers) server.close();
        listener.close().sync();
        group.shutdownGracefully(0, 1, java.util.concurrent.TimeUnit.SECONDS).sync();
    }

    private File writePack(String name, long seed, int size) throws Exception {
        byte[] bytes = new byte[size];
        new Random(seed).nextBytes(bytes);
        Path file = tempDir.resolve(name);
        Files.write(file, bytes);
        return file.toFile();
    }

    private static String sha1(File file) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(Files.readAllBytes(file.toPath())));
    }

    private void addBackend(String name, File pack) throws Exception {
        PackHttpServer server = PackHttpServer.start(pack, 0, "/rspm.zip");
        servers.add(server);
        backends.add(new BackendListProvider.Backend(name, "127.0.0.1", server.port()));
    }

    private ProxyRouteMessage offer(UUID player, HostPort claimed, String backend) {
        return ProxyRouteMessage.decode(delivery.offerFor(player, claimed, backend), KEY, player,
                System.currentTimeMillis());
    }

    private HttpResponse<byte[]> download(String url) throws Exception {
        return HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(url)).GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());
    }

    @Test
    void privateProxyUsesOnlyItsConfiguredAddressAndSignsTheCurrentCopy() throws Exception {
        HostPort configured = HostPort.parse("127.0.0.1", proxyPort);
        disableOutsideChecks(configured);
        UUID player = UUID.randomUUID();
        HostPort claim = HostPort.parse("other.example.org", 25565);
        delivery.playerConnecting(claim);
        assertTrue(offer(player, claim, "lobby").baseUrls().isEmpty(), "no copy yet");
        File pack = writePack("private.zip", 43, 32000);
        addBackend("lobby", pack);
        delivery.poll();
        String payload = delivery.offerFor(player, claim, "lobby");
        assertNull(ProxyRouteMessage.decode(payload, "wrong-key", player, System.currentTimeMillis()));
        assertNull(ProxyRouteMessage.decode(payload, KEY, UUID.randomUUID(), System.currentTimeMillis()));
        ProxyRouteMessage message = ProxyRouteMessage.decode(payload, KEY, player, System.currentTimeMillis());
        assertEquals(sha1(pack), message.sha1());
        assertEquals(List.of(configured.httpBase()), message.baseUrls());
        assertFalse(message.pending());
        assertTrue(delivery.snapshot().addresses().isEmpty());
        var response = download(message.baseUrls().get(0) + GamePortPackService.packPath(message.sha1()));
        assertEquals(200, response.statusCode());
        assertArrayEquals(Files.readAllBytes(pack.toPath()), response.body());
        delivery.listenerHooked(false, null);
        assertTrue(offer(player, claim, "lobby").baseUrls().isEmpty(), "detached listener");
    }

    @Test
    void withoutAnOutsideCheckOrExplicitAddressOnlyLocalProofCounts() throws Exception {
        disableOutsideChecks(null);
        addBackend("lobby", writePack("private.zip", 44, 32000));
        delivery.poll();
        UUID player = UUID.randomUUID();
        HostPort claim = HostPort.parse("203.0.113.1", proxyPort);
        waitFor(() -> !offer(player, claim, "lobby").pending());
        assertTrue(offer(player, claim, "lobby").baseUrls().isEmpty());
        HostPort local = HostPort.parse("127.0.0.1", proxyPort);
        waitFor(() -> !offer(player, local, "lobby").baseUrls().isEmpty());
        assertEquals(List.of(local.httpBase()), offer(player, local, "lobby").baseUrls());
    }

    @Test
    void servesEachBackendsOwnPackOnTheProxyPortAcrossSwitches() throws Exception {
        File packA = writePack("a.zip", 1, 700_000);
        File packB = writePack("b.zip", 2, 400_000);
        addBackend("lobby", packA);
        addBackend("survival", packB);
        delivery.poll();
        assertEquals(List.of("lobby", "survival"), changed);

        UUID player = UUID.randomUUID();
        HostPort claimed = HostPort.parse("127.0.0.1", proxyPort);
        delivery.playerConnecting(claimed);
        waitFor(() -> !offer(player, claimed, "lobby").baseUrls().isEmpty());

        // A -> B -> A: every stop gets that backend's hash and bytes, from the proxy's port only.
        for (String[] hop : new String[][]{{"lobby", "a.zip"}, {"survival", "b.zip"}, {"lobby", "a.zip"}}) {
            File expected = tempDir.resolve(hop[1]).toFile();
            ProxyRouteMessage message = offer(player, claimed, hop[0]);
            assertEquals(sha1(expected), message.sha1());
            assertEquals(List.of("http://127.0.0.1:" + proxyPort), message.baseUrls());
            HttpResponse<byte[]> response = download(message.baseUrls().get(0) + GamePortPackService.packPath(message.sha1()));
            assertEquals(200, response.statusCode());
            assertArrayEquals(Files.readAllBytes(expected.toPath()), response.body());
        }
        assertEquals(3, delivery.snapshot().transfers().completed());
    }

    @Test
    void aRebuiltPackReplacesTheOldCopyAndTheOldHashStopsBeingServed() throws Exception {
        File pack = writePack("a.zip", 1, 300_000);
        addBackend("lobby", pack);
        delivery.poll();
        String first = delivery.snapshot().packs().get(0).sha1();
        assertEquals(sha1(pack), first);

        delivery.poll();
        assertEquals(List.of("lobby"), changed, "an unchanged pack is not copied or announced again");
        assertEquals("unchanged", delivery.snapshot().packs().get(0).lastOutcome());

        byte[] rebuilt = new byte[350_000];
        new Random(99).nextBytes(rebuilt);
        Files.write(pack.toPath(), rebuilt);
        delivery.poll();
        String second = delivery.snapshot().packs().get(0).sha1();
        assertNotEquals(first, second);
        assertEquals(List.of("lobby", "lobby"), changed);
        String base = "http://127.0.0.1:" + proxyPort;
        assertEquals(404, download(base + GamePortPackService.packPath(first)).statusCode(), "no stale pack");
        assertArrayEquals(rebuilt, download(base + GamePortPackService.packPath(second)).body());
    }

    @Test
    void aBackendThatGoesAwayKeepsItsLastCopyAndABackendWithoutAPackOffersNone() throws Exception {
        File pack = writePack("a.zip", 1, 100_000);
        addBackend("lobby", pack);
        backends.add(new BackendListProvider.Backend("closed", "127.0.0.1", 1));
        delivery.poll();
        servers.get(0).close();
        delivery.poll();
        JavaPackDelivery.Snapshot snapshot = delivery.snapshot();
        JavaPackDelivery.BackendPack lobby = snapshot.packs().stream().filter(p -> p.backend().equals("lobby")).findFirst().orElseThrow();
        assertEquals(sha1(pack), lobby.sha1(), "the backend decides whether this copy is still current");
        JavaPackDelivery.BackendPack closed = snapshot.packs().stream().filter(p -> p.backend().equals("closed")).findFirst().orElseThrow();
        assertNull(closed.sha1());
        assertTrue(closed.lastOutcome().contains("could not reach"));

        UUID player = UUID.randomUUID();
        ProxyRouteMessage none = offer(player, null, "closed");
        assertNotNull(none, "the backend is still told that the proxy has nothing for it");
        assertNull(none.sha1());
        assertTrue(none.baseUrls().isEmpty());
        assertFalse(none.pending());
    }

    @Test
    void aPublicRouteConfirmedAfterTheOfferWentOutIsOfferedToPlayersAlreadyThere() throws Exception {
        UUID player = UUID.randomUUID();
        // The player is on lobby already, connected through an address that does not lead here.
        HostPort unusable = HostPort.parse("127.0.0.1", 1);
        List<ProxyRouteMessage> sentToLobby = new CopyOnWriteArrayList<>();
        // What the Velocity and BungeeCord plugins do with these two events.
        delivery.setOnBackendPackChanged(backend -> {
            if (backend.equals("lobby")) sentToLobby.add(offer(player, unusable, backend));
        });
        delivery.setOnAddressChecked(address -> {
            if (address.equals(unusable)) sentToLobby.add(offer(player, unusable, "lobby"));
        });
        delivery.playerConnecting(unusable);
        waitFor(() -> !offer(player, unusable, "lobby").pending());
        sentToLobby.clear();
        // The proxy's own port can be reached from outside, on loopback here.
        String publicBase = "http://127.0.0.1:" + proxyPort;
        delivery.publicIpSource = () -> java.util.Optional.of("127.0.0.1");
        delivery.publicPortProbe = url -> {
            try {
                long started = System.nanoTime();
                int status = download(url).statusCode();
                return new com.magmaguy.resourcepackmanager.http.MagmaguyRspClient.ProbeResult(true, status,
                        (System.nanoTime() - started) / 1_000_000L, null);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new java.io.IOException(interrupted);
            } catch (Exception failure) {
                throw new java.io.IOException(failure);
            }
        };

        // One poll copies the backend's new pack, which sends the offer, and only then confirms
        // the proxy's own port.
        addBackend("lobby", writePack("a.zip", 1, 50_000));
        delivery.poll();

        assertEquals(publicBase, delivery.snapshot().publicBase());
        assertEquals(com.magmaguy.resourcepackmanager.http.delivery.RouteVerifier.Outcome.VERIFIED,
                delivery.snapshot().publicCheck().outcome());
        assertEquals(com.magmaguy.resourcepackmanager.http.delivery.BackendAddressMessage.ProxyPort.VERIFIED,
                delivery.ownPortState());
        assertFalse(sentToLobby.isEmpty());
        assertTrue(sentToLobby.get(0).baseUrls().isEmpty(), "the first offer had no route yet");
        ProxyRouteMessage last = sentToLobby.get(sentToLobby.size() - 1);
        assertEquals(List.of(publicBase), last.baseUrls(), "the player is told about the confirmed port");

        // Later polls change nothing, so nothing more is sent.
        int sent = sentToLobby.size();
        delivery.poll();
        assertEquals(sent, sentToLobby.size());
    }

    @Test
    void aConfirmedPortStaysOfferedWhileItCannotBeCheckedAgain() throws Exception {
        java.util.concurrent.atomic.AtomicReference<String> trouble = new java.util.concurrent.atomic.AtomicReference<>("");
        delivery.publicIpSource = () -> trouble.get().equals("no address")
                ? java.util.Optional.empty() : java.util.Optional.of("127.0.0.1");
        delivery.publicPortProbe = url -> {
            if (trouble.get().equals("checker down")) throw new java.io.IOException("magmaguy.com is down");
            if (trouble.get().equals("closed")) {
                return new com.magmaguy.resourcepackmanager.http.MagmaguyRspClient.ProbeResult(false, 0, 3, "CONNECT_TIMEOUT");
            }
            try {
                return new com.magmaguy.resourcepackmanager.http.MagmaguyRspClient.ProbeResult(true,
                        download(url).statusCode(), 1, null);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new java.io.IOException(interrupted);
            } catch (Exception failure) {
                throw new java.io.IOException(failure);
            }
        };
        addBackend("lobby", writePack("a.zip", 1, 50_000));
        delivery.poll();
        String publicBase = "http://127.0.0.1:" + proxyPort;
        assertEquals(List.of(publicBase), offer(UUID.randomUUID(), null, "lobby").baseUrls());

        changed.clear();
        for (String passing : new String[]{"checker down", "no address"}) {
            trouble.set(passing);
            portCheckDue();
            delivery.poll();
            assertEquals(List.of(publicBase), offer(UUID.randomUUID(), null, "lobby").baseUrls(), passing);
            assertTrue(changed.isEmpty(), "nobody is sent a new offer because of " + passing);
        }
        // A check that did run and found the port closed still counts.
        trouble.set("closed");
        portCheckDue();
        delivery.poll();
        assertTrue(offer(UUID.randomUUID(), null, "lobby").baseUrls().isEmpty());
        assertEquals(List.of("lobby"), changed);
    }

    private void portCheckDue() throws Exception {
        var next = JavaPackDelivery.class.getDeclaredField("nextPublicCheckMillis");
        next.setAccessible(true);
        next.setLong(delivery, 0L);
    }

    @Test
    void theCopyOfAServerThatLeftTheNetworkIsDeleted() throws Exception {
        byte[] pack = Files.readAllBytes(writePack("a.zip", 1, 50_000).toPath());
        addBackend("arena-1", tempDir.resolve("a.zip").toFile());
        addBackend("arena-2", tempDir.resolve("a.zip").toFile());
        delivery.poll();
        assertEquals(2, packCopies());

        backends.removeIf(backend -> backend.name().equals("arena-1"));
        delivery.poll();
        assertEquals(1, packCopies());
        // Both had the same pack; the one still here goes on being served.
        assertArrayEquals(pack, download("http://127.0.0.1:" + proxyPort
                + GamePortPackService.packPath(sha1(tempDir.resolve("a.zip").toFile()))).body());
    }

    private long packCopies() throws Exception {
        try (var files = Files.walk(tempDir.resolve("work"))) {
            return files.filter(file -> file.toString().endsWith(".zip")).count();
        }
    }

    @Test
    void aPassedPortIsNotOfferedOnceThePlatformRequiresTheHeader() throws Exception {
        UUID player = UUID.randomUUID();
        HostPort unusable = HostPort.parse("127.0.0.1", 1);
        delivery.playerConnecting(unusable);
        waitFor(() -> !offer(player, unusable, "lobby").pending());
        String publicBase = "http://127.0.0.1:" + proxyPort;
        delivery.publicIpSource = () -> java.util.Optional.of("127.0.0.1");
        delivery.publicPortProbe = url -> {
            try {
                return new com.magmaguy.resourcepackmanager.http.MagmaguyRspClient.ProbeResult(true,
                        download(url).statusCode(), 1, null);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new java.io.IOException(interrupted);
            } catch (Exception failure) {
                throw new java.io.IOException(failure);
            }
        };
        addBackend("lobby", writePack("a.zip", 1, 50_000));
        delivery.poll();
        assertEquals(List.of(publicBase), offer(player, unusable, "lobby").baseUrls());

        // A reload turns the PROXY protocol on before the next check is due: direct requests to
        // the port now fail at the platform's decoder.
        delivery.setProxyProtocolListener(() -> true);
        assertTrue(offer(player, unusable, "lobby").baseUrls().isEmpty(), "the old route is no longer offered");
        assertEquals(com.magmaguy.resourcepackmanager.http.delivery.BackendAddressMessage.ProxyPort.NOT_VERIFIED,
                delivery.ownPortState());
    }

    @Test
    void aPortCheckRunningDuringAReloadRecordsNothingAndRunsAgain() throws Exception {
        java.util.concurrent.atomic.AtomicInteger probes = new java.util.concurrent.atomic.AtomicInteger();
        delivery.publicIpSource = () -> java.util.Optional.of("127.0.0.1");
        delivery.publicPortProbe = url -> {
            // The first check is still out when the platform reloads its settings.
            if (probes.incrementAndGet() == 1) delivery.proxySettingsReloaded();
            try {
                return new com.magmaguy.resourcepackmanager.http.MagmaguyRspClient.ProbeResult(true,
                        download(url).statusCode(), 1, null);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new java.io.IOException(interrupted);
            } catch (Exception failure) {
                throw new java.io.IOException(failure);
            }
        };
        addBackend("lobby", writePack("a.zip", 1, 50_000));
        delivery.poll();
        assertEquals(1, probes.get());
        assertNull(delivery.snapshot().publicCheck(), "a result from before the reload is not kept");

        delivery.poll();
        assertEquals(2, probes.get(), "checked again on the next poll, not minutes later");
        assertEquals(com.magmaguy.resourcepackmanager.http.delivery.RouteVerifier.Outcome.VERIFIED,
                delivery.snapshot().publicCheck().outcome());
    }

    @Test
    void backendsAreToldWhetherTheProxyPortServesEveryPlayer() throws Exception {
        assertEquals(com.magmaguy.resourcepackmanager.http.delivery.BackendAddressMessage.ProxyPort.UNKNOWN,
                delivery.ownPortState(), "nothing is known before the check ran");
        addBackend("lobby", writePack("a.zip", 1, 50_000));

        // A filter in front of the port: the outside request never arrives.
        delivery.publicIpSource = () -> java.util.Optional.of("127.0.0.1");
        delivery.publicPortProbe = url -> new com.magmaguy.resourcepackmanager.http.MagmaguyRspClient.ProbeResult(
                false, 0, 3, "FETCH_FAILED");
        delivery.poll();
        assertEquals(com.magmaguy.resourcepackmanager.http.delivery.BackendAddressMessage.ProxyPort.NOT_VERIFIED,
                delivery.ownPortState());

        JavaPackDelivery disabled = newDelivery(false);
        try {
            assertEquals(com.magmaguy.resourcepackmanager.http.delivery.BackendAddressMessage.ProxyPort.UNKNOWN,
                    disabled.ownPortState(), "with delivery off the proxy port serves nobody's pack");
        } finally {
            disabled.stop();
        }
    }

    @Test
    void anAddressThatDoesNotLeadToThisProxyIsNeverOffered() throws Exception {
        addBackend("lobby", writePack("a.zip", 1, 50_000));
        delivery.poll();
        UUID player = UUID.randomUUID();
        // A client lying about where it connected: nothing of ours listens there.
        HostPort forged = HostPort.parse("127.0.0.1", servers.get(0).port());
        delivery.playerConnecting(forged);
        waitFor(() -> !offer(player, forged, "lobby").pending());
        assertTrue(offer(player, forged, "lobby").baseUrls().isEmpty());
    }

    @Test
    void offersAreBoundToThePlayerAndTheNetworkKey() throws Exception {
        addBackend("lobby", writePack("a.zip", 1, 50_000));
        delivery.poll();
        UUID player = UUID.randomUUID();
        String payload = delivery.offerFor(player, null, "lobby");
        assertNotNull(ProxyRouteMessage.decode(payload, KEY, player, System.currentTimeMillis()));
        assertNull(ProxyRouteMessage.decode(payload, KEY, UUID.randomUUID(), System.currentTimeMillis()));
        assertNull(ProxyRouteMessage.decode(payload, "other-network", player, System.currentTimeMillis()));
    }

    @Test
    void disabledDeliveryOffersNothingAndFetchesNothing() throws Exception {
        JavaPackDelivery off = newDelivery(false);
        try {
            addBackend("lobby", writePack("a.zip", 1, 50_000));
            assertFalse(off.enabled());
            assertNull(off.offerFor(UUID.randomUUID(), null, "lobby"));
        } finally {
            off.stop();
        }
    }

    @Test
    void aHashTwoBackendsShareIsStillServedAfterTheFirstMovesOn() throws Exception {
        File lobbyPack = writePack("a.zip", 1, 200_000);
        File survivalPack = writePack("b.zip", 1, 200_000); // the same bytes
        addBackend("lobby", lobbyPack);
        addBackend("survival", survivalPack);
        delivery.poll();
        String shared = sha1(survivalPack);
        // lobby changes twice; its copy of the shared pack is deleted on the second change.
        for (int seed : new int[]{7, 8}) {
            byte[] rebuilt = new byte[210_000];
            new Random(seed).nextBytes(rebuilt);
            Files.write(lobbyPack.toPath(), rebuilt);
            delivery.poll();
        }
        assertEquals(shared, delivery.snapshot().packs().stream()
                .filter(p -> p.backend().equals("survival")).findFirst().orElseThrow().sha1());

        HttpResponse<byte[]> response = download("http://127.0.0.1:" + proxyPort + GamePortPackService.packPath(shared));
        assertEquals(200, response.statusCode(), "survival still holds that pack");
        assertArrayEquals(Files.readAllBytes(survivalPack.toPath()), response.body());
    }

    /** A backend that sends the headers of a large pack, a few bytes, then nothing. */
    private java.net.ServerSocket stalledBackend(String name) throws Exception {
        java.net.ServerSocket server = new java.net.ServerSocket(0, 4, java.net.InetAddress.getLoopbackAddress());
        Thread thread = new Thread(() -> {
            try (java.net.Socket socket = server.accept()) {
                byte[] head = new byte[4096];
                socket.getInputStream().read(head);
                socket.getOutputStream().write(("HTTP/1.1 200 OK\r\nContent-Length: 5000000\r\n"
                        + "Content-Type: application/zip\r\n\r\n").getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                socket.getOutputStream().write(new byte[1024]);
                socket.getOutputStream().flush();
                while (!server.isClosed()) Thread.sleep(50);
            } catch (Exception ignored) {
                // closed by the test
            }
        }, "stalled-backend");
        thread.setDaemon(true);
        thread.start();
        backends.add(new BackendListProvider.Backend(name, "127.0.0.1", server.getLocalPort()));
        return server;
    }

    @Test
    void aBackendThatStopsSendingMidPackCannotHoldPollingUp() throws Exception {
        delivery.maxFetchMillis = 500;
        try (java.net.ServerSocket ignored = stalledBackend("stalled")) {
            org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(java.time.Duration.ofSeconds(8),
                    () -> delivery.poll(), "one serialised poll must end on its own");
            assertNull(delivery.snapshot().packs().get(0).sha1());
        }
    }

    @Test
    void stoppingClosesADownloadThatIsStillRunning() throws Exception {
        try (java.net.ServerSocket ignored = stalledBackend("stalled")) {
            Thread poller = new Thread(delivery::poll, "poller");
            poller.setDaemon(true);
            poller.start();
            Thread.sleep(1000);
            assertTrue(poller.isAlive(), "the fixture must hold the download open");
            delivery.stop();
            poller.join(5000);
            assertFalse(poller.isAlive(), "stop() must end the blocked read");
        }
    }

    // ------------------------------------------------------------------
    // A listener that only accepts connections carrying a PROXY header
    // ------------------------------------------------------------------

    private static ProxyLogger recording(List<String> lines) {
        return new ProxyLogger() {
            @Override
            public void info(String message) {
                lines.add(message);
            }

            @Override
            public void warn(String message) {
                lines.add(message);
            }

            @Override
            public void warn(String message, Throwable t) {
                lines.add(message);
            }
        };
    }

    @Test
    void aProxyProtocolListenerIsNotCheckedDirectlyFromOutside() throws Exception {
        List<String> logged = new CopyOnWriteArrayList<>();
        JavaPackDelivery behindFrontEnd = new JavaPackDelivery(recording(logged), (task, delay, interval) -> () -> { },
                () -> List.copyOf(backends), () -> 0, List::of, tempDir.resolve("front").toFile(), KEY,
                () -> proxyPort, () -> List.of((InetSocketAddress) listener.localAddress()), true, RspmProxyConfig.defaults(0));
        try {
            behindFrontEnd.setProxyProtocolListener(() -> true);
            behindFrontEnd.listenerHooked(true, null);
            java.util.concurrent.atomic.AtomicInteger asked = new java.util.concurrent.atomic.AtomicInteger();
            behindFrontEnd.publicIpSource = () -> {
                asked.incrementAndGet();
                return java.util.Optional.of("127.0.0.1");
            };
            behindFrontEnd.publicPortProbe = url -> {
                asked.incrementAndGet();
                return new com.magmaguy.resourcepackmanager.http.MagmaguyRspClient.ProbeResult(false, 0, 3,
                        "FETCH_FAILED");
            };
            addBackend("lobby", writePack("a.zip", 1, 50_000));
            behindFrontEnd.poll();
            behindFrontEnd.poll();

            assertEquals(0, asked.get(), "a direct request can only make the PROXY decoder throw");
            JavaPackDelivery.Snapshot snapshot = behindFrontEnd.snapshot();
            assertTrue(snapshot.proxyProtocol());
            assertNull(snapshot.publicBase());
            assertEquals(com.magmaguy.resourcepackmanager.http.delivery.RouteVerifier.Outcome.UNKNOWN,
                    snapshot.publicCheck().outcome());
            assertTrue(snapshot.publicCheck().detail().contains("PROXY header"), snapshot.publicCheck().detail());
            assertEquals(com.magmaguy.resourcepackmanager.http.delivery.BackendAddressMessage.ProxyPort.NOT_VERIFIED,
                    behindFrontEnd.ownPortState(), "no address on the proxy's port serves every player");
            List<String> said = logged.stream().filter(line -> line.contains("PROXY header")).toList();
            assertEquals(1, said.size(), "said once: " + logged);
            assertFalse(said.get(0).contains("filter or tunnel"), said.get(0));
            assertTrue(logged.stream().noneMatch(line -> line.contains("does not carry HTTP")
                    || line.contains("answers no web request")), logged.toString());
        } finally {
            behindFrontEnd.stop();
        }
    }

    @Test
    void aListenerSeenRequiringTheHeaderIsNotCheckedDirectlyEither() throws Exception {
        // The platform's setting could not be read, but the listener's connections show the decoder.
        Channel frontEnded = new ServerBootstrap().group(group).channel(NioServerSocketChannel.class)
                .childHandler(new ChannelInitializer<Channel>() {
                    @Override
                    protected void initChannel(Channel channel) {
                        channel.pipeline().addLast(new io.netty.handler.codec.haproxy.HAProxyMessageDecoder());
                        channel.pipeline().addLast(new ChannelInboundHandlerAdapter());
                    }
                }).bind(new InetSocketAddress("127.0.0.1", 0)).sync().channel();
        try {
            assertTrue(ServerChannelInjector.inject(frontEnded, delivery.service()));
            proxyPort = ((InetSocketAddress) frontEnded.localAddress()).getPort();
            java.util.concurrent.atomic.AtomicInteger asked = new java.util.concurrent.atomic.AtomicInteger();
            delivery.publicIpSource = () -> {
                asked.incrementAndGet();
                return java.util.Optional.of("127.0.0.1");
            };
            delivery.publicPortProbe = url -> {
                asked.incrementAndGet();
                return new com.magmaguy.resourcepackmanager.http.MagmaguyRspClient.ProbeResult(false, 0, 3,
                        "FETCH_FAILED");
            };
            try (java.net.Socket player = new java.net.Socket("127.0.0.1", proxyPort)) {
                player.getOutputStream().write("PROXY TCP4 203.0.113.7 198.51.100.2 51000 25565\r\n\u0010\u0000"
                        .getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
                player.getOutputStream().flush();
                waitFor(() -> delivery.service().proxyProtocolSeenOn(proxyPort));
            }
            delivery.poll();
            assertEquals(0, asked.get());
            assertTrue(delivery.snapshot().proxyProtocol());

            // The platform reloads with the PROXY protocol switched off. Nothing that was seen before
            // counts, and the port is checked on the next poll instead of minutes later.
            delivery.proxySettingsReloaded();
            assertFalse(delivery.snapshot().proxyProtocol(), "no stale PROXY state after a reload");
            delivery.poll();
            assertTrue(asked.get() > 0, "the proxy's port is checked again right after the reload");
        } finally {
            frontEnded.close().sync();
        }
    }

    @Test
    void etagParsingAcceptsOnlyOurOwnForm() {
        String sha = "0123456789abcdef0123456789abcdef01234567";
        assertEquals(sha, JavaPackDelivery.sha1FromEtag("\"sha1-" + sha + "\""));
        assertEquals(sha, JavaPackDelivery.sha1FromEtag("W/\"sha1-" + sha.toUpperCase() + "\""));
        assertNull(JavaPackDelivery.sha1FromEtag("\"abc\""));
        assertNull(JavaPackDelivery.sha1FromEtag(null));
    }

    private static void waitFor(java.util.function.BooleanSupplier condition) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 8000;
        while (!condition.getAsBoolean()) {
            assertTrue(System.currentTimeMillis() < deadline, "condition not reached in time");
            Thread.sleep(25);
        }
    }

    @Test
    void anAddressCheckRunningThroughAReloadWaitsUntilHostingIsAttachedAgain() throws Exception {
        // One of this proxy's own listeners that accepts and never answers, so the check of an
        // address on it is still out when the reload comes.
        try (java.net.ServerSocket stalled = new java.net.ServerSocket(0, 8,
                java.net.InetAddress.getByName("127.0.0.1"))) {
            JavaPackDelivery proxy = new JavaPackDelivery(QUIET, (task, delay, interval) -> () -> { },
                    () -> List.copyOf(backends), () -> 0, List::of, tempDir.resolve("reload").toFile(), KEY,
                    () -> proxyPort, () -> List.of((InetSocketAddress) listener.localAddress(),
                    (InetSocketAddress) stalled.getLocalSocketAddress()), true, RspmProxyConfig.defaults(0));
            try {
                proxy.listenerHooked(true, null);
                List<HostPort> checked = new CopyOnWriteArrayList<>();
                proxy.setOnAddressChecked(checked::add);
                HostPort joined = HostPort.parse("127.0.0.1", stalled.getLocalPort());
                stalled.setSoTimeout(5000);
                proxy.playerConnecting(joined);
                try (java.net.Socket first = stalled.accept()) {
                    // BungeeCord's greload: the listeners close, then the settings reload.
                    proxy.listenerHooked(false, null);
                    proxy.proxySettingsReloaded();
                }
                // The check ends with the old settings; nothing is sent while hosting is detached.
                stalled.setSoTimeout(1500);
                assertThrows(java.net.SocketTimeoutException.class, stalled::accept,
                        "no address is checked through a port that serves no pack request");
                assertTrue(checked.isEmpty(), "nothing is recorded against the address: " + checked);

                proxy.listenerHooked(true, null);
                stalled.setSoTimeout(5000);
                try (java.net.Socket again = stalled.accept()) {
                    assertNotNull(again, "checked again once hosting is attached");
                }
                waitFor(() -> checked.contains(joined));
                assertEquals(1, checked.size(), "reported once, so offers waiting on it are resent");
            } finally {
                proxy.stop();
            }
        }
    }

    @Test
    void aReloadForgetsWhatThePortCheckFoundUntilItRunsAgain() throws Exception {
        delivery.publicIpSource = () -> java.util.Optional.of("127.0.0.1");
        delivery.publicPortProbe = url -> {
            try {
                return new com.magmaguy.resourcepackmanager.http.MagmaguyRspClient.ProbeResult(true,
                        download(url).statusCode(), 1, null);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new java.io.IOException(interrupted);
            } catch (Exception failure) {
                throw new java.io.IOException(failure);
            }
        };
        addBackend("lobby", writePack("a.zip", 1, 50_000));
        delivery.poll();
        assertEquals(com.magmaguy.resourcepackmanager.http.delivery.RouteVerifier.Outcome.VERIFIED,
                delivery.snapshot().publicCheck().outcome());

        // The result was under the old settings, which may have named another port.
        delivery.proxySettingsReloaded();
        assertNull(delivery.snapshot().publicCheck(), "status says the check has not run yet");
        assertNull(delivery.snapshot().publicBase());

        delivery.poll();
        assertEquals(com.magmaguy.resourcepackmanager.http.delivery.RouteVerifier.Outcome.VERIFIED,
                delivery.snapshot().publicCheck().outcome());
    }
}
