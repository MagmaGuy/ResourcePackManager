package com.magmaguy.resourcepackmanager.http.gameport;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Runs the same-port handler on a real loopback listener whose "game" side echoes whatever
 * reaches it, the way a Minecraft pipeline would consume its packets.
 */
@org.junit.jupiter.api.Timeout(60)
class GamePortPackServiceTest {

    @TempDir
    Path tempDir;

    private EventLoopGroup group;
    private Channel listener;
    private GamePortPackService service;
    private final List<String> observedNonces = new CopyOnWriteArrayList<>();
    private final Set<String> pendingNonces = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private int port;
    private byte[] pack;
    private String sha1;

    @BeforeEach
    void start() throws Exception {
        pack = new byte[3 * 1024 * 1024 + 517];
        new Random(42).nextBytes(pack);
        Path file = tempDir.resolve("pack.zip");
        Files.write(file, pack);
        sha1 = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(pack));

        service = new GamePortPackService(nonce -> {
            observedNonces.add(nonce);
            return pendingNonces.contains(nonce);
        });
        service.publish(sha1, file.toFile());

        group = new NioEventLoopGroup(2);
        listener = new ServerBootstrap().group(group).channel(NioServerSocketChannel.class)
                .childHandler(new ChannelInitializer<Channel>() {
                    @Override
                    protected void initChannel(Channel channel) {
                        channel.pipeline().addLast("game", new Echo());
                    }
                }).bind(new InetSocketAddress("127.0.0.1", 0)).sync().channel();
        port = ((InetSocketAddress) listener.localAddress()).getPort();
        assertTrue(ServerChannelInjector.inject(listener, service));
        assertFalse(ServerChannelInjector.inject(listener, service), "a second attach must be a no-op");
    }

    @AfterEach
    void stop() throws Exception {
        service.close();
        listener.close().sync();
        group.shutdownGracefully(0, 1, java.util.concurrent.TimeUnit.SECONDS).sync();
    }

    /** Stand-in for the platform's protocol handlers: sends back every byte it is given. */
    private static final class Echo extends ChannelInboundHandlerAdapter {
        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) {
            ctx.writeAndFlush(msg);
        }
    }

    private String url(String path) {
        return "http://127.0.0.1:" + port + path;
    }

    private HttpResponse<byte[]> get(String path) throws Exception {
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        return client.send(HttpRequest.newBuilder(URI.create(url(path))).timeout(Duration.ofSeconds(20))
                .header("User-Agent", "Minecraft Java/1.21.11")
                .header("X-Minecraft-UUID", "0f7c4a4e5b7d4c0a9d3b6f2f1a2b3c4d").GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());
    }

    private byte[] exchange(byte[] send, int expect) throws Exception {
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(5000);
            OutputStream out = socket.getOutputStream();
            out.write(send);
            out.flush();
            return socket.getInputStream().readNBytes(expect);
        }
    }

    /** The plugin checks its own port right after attaching to it, while the server is still busy starting. */
    @Test
    void aConnectionMadeRightAfterAttachingIsServed() throws Exception {
        NioEventLoopGroup busy = new NioEventLoopGroup(1);
        Channel fresh = new ServerBootstrap().group(busy, group).channel(NioServerSocketChannel.class)
                .childHandler(new ChannelInitializer<Channel>() {
                    @Override
                    protected void initChannel(Channel channel) {
                        channel.pipeline().addLast("game", new Echo());
                    }
                }).bind(new InetSocketAddress("127.0.0.1", 0)).sync().channel();
        try {
            // Netty looks for new connections again after every 64 tasks, with the rest still queued.
            for (int task = 0; task < 64; task++) {
                fresh.eventLoop().execute(() -> java.util.concurrent.locks.LockSupport.parkNanos(5_000_000L));
            }
            assertTrue(ServerChannelInjector.inject(fresh, service));
            try (Socket socket = new Socket("127.0.0.1", ((InetSocketAddress) fresh.localAddress()).getPort())) {
                socket.setSoTimeout(5000);
                socket.getOutputStream().write("GET /nothing HTTP/1.1\r\nHost: x\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                assertEquals("HTTP/1.1 404", new String(socket.getInputStream().readNBytes(12), StandardCharsets.US_ASCII));
            }
        } finally {
            fresh.close().sync();
            busy.shutdownGracefully(0, 1, java.util.concurrent.TimeUnit.SECONDS).sync();
        }
    }

    @Test
    void aHundredPlayersCanDownloadAtOnce() throws Exception {
        for (int player = 1; player <= 100; player++) {
            assertTrue(service.admit(java.net.InetAddress.getByAddress(new byte[]{10, 0, 0, (byte) player}), true),
                    "player " + player + " is refused");
        }
    }

    @Test
    void servesThePublishedPackCompleteWithItsHash() throws Exception {
        HttpResponse<byte[]> response = get(GamePortPackService.packPath(sha1));
        assertEquals(200, response.statusCode());
        assertEquals("application/zip", response.headers().firstValue("Content-Type").orElseThrow());
        assertEquals(String.valueOf(pack.length), response.headers().firstValue("Content-Length").orElseThrow());
        assertEquals("\"sha1-" + sha1 + "\"", response.headers().firstValue("ETag").orElseThrow());
        assertArrayEquals(pack, response.body());

        waitFor(() -> service.stats().completed() == 1);
        GamePortPackService.Transfer transfer = service.stats().recent().get(0);
        assertTrue(transfer.complete());
        assertEquals(pack.length, transfer.bytesSent());
        assertTrue(transfer.minecraftClient());
        assertNull(transfer.playerId(), "a UUID header is the client's claim and identifies no one");
    }

    @Test
    void aSuppliedUuidLeavesNoTraceOfThatPlayer() throws Exception {
        UUID claimed = UUID.fromString("0f7c4a4e-5b7d-4c0a-9d3b-6f2f1a2b3c4d");
        service.deliveryFor(claimed); // a real player with a delivery of their own
        // Someone else names that player and breaks off: the real player's tracking must not move.
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(5000);
            socket.setReceiveBufferSize(4096);
            socket.getOutputStream().write(("GET " + GamePortPackService.packPath(sha1) + " HTTP/1.1\r\nHost: x\r\n"
                    + "X-Minecraft-UUID: " + claimed + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            socket.getInputStream().readNBytes(2048);
            waitFor(() -> service.stats().active() == 1);
            assertFalse(service.isProgressing(claimed, 60_000L));
        }
        waitFor(() -> service.stats().aborted() == 1);
        assertFalse(service.lastTransferAborted(claimed));
        // Strangers' UUIDs are not stored anywhere either.
        for (int index = 0; index < 20; index++) {
            HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(url(GamePortPackService.packPath(sha1))))
                    .header("X-Minecraft-UUID", UUID.randomUUID().toString())
                    .method("HEAD", HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.discarding());
        }
        assertEquals(1, service.deliveryCount());
    }

    @Test
    void aDeliveryTokenIdentifiesItsPlayerUntilForgotten() throws Exception {
        UUID player = UUID.randomUUID();
        String url = GamePortPackService.withDelivery(GamePortPackService.packPath(sha1), service.deliveryFor(player));
        assertEquals(service.deliveryFor(player), service.deliveryFor(player), "one token per player");

        assertArrayEquals(pack, get(url).body());
        waitFor(() -> service.stats().completed() == 1);
        assertEquals(player, service.stats().recent().get(0).playerId());
        assertFalse(service.lastTransferAborted(player));

        service.forgetDelivery(player);
        assertEquals(0, service.deliveryCount());
        assertEquals(200, get(url).statusCode(), "a stale token still downloads the pack");
        waitFor(() -> service.stats().completed() == 2);
        assertNull(service.stats().recent().get(1).playerId());
    }

    @Test
    void aBrokenOffDeliveryIsRememberedForItsPlayerOnly() throws Exception {
        UUID player = UUID.randomUUID();
        String path = GamePortPackService.withDelivery(GamePortPackService.packPath(sha1), service.deliveryFor(player));
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(5000);
            socket.setReceiveBufferSize(4096);
            socket.getOutputStream().write(("GET " + path + " HTTP/1.1\r\nHost: x\r\n\r\n")
                    .getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            socket.getInputStream().readNBytes(2048);
        }
        waitFor(() -> service.stats().aborted() == 1);
        assertTrue(service.lastTransferAborted(player));
    }

    @Test
    void deliveriesAreBoundedWhateverHappensToQuits() {
        for (int index = 0; index < GamePortPackService.MAX_DELIVERIES + 50; index++) {
            service.deliveryFor(UUID.randomUUID());
        }
        assertEquals(GamePortPackService.MAX_DELIVERIES, service.deliveryCount());
    }

    @Test
    void headerBytesArrivingOneAtATimeAreScannedOnce() {
        io.netty.channel.embedded.EmbeddedChannel channel = new io.netty.channel.embedded.EmbeddedChannel(
                service.newSniffer());
        org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
            channel.writeInbound(io.netty.buffer.Unpooled.copiedBuffer("GET /nothing HTTP/1.1\r\n",
                    StandardCharsets.US_ASCII));
            for (int index = 0; index < 7000; index++) {
                channel.writeInbound(io.netty.buffer.Unpooled.wrappedBuffer(new byte[]{'a'}));
            }
            channel.writeInbound(io.netty.buffer.Unpooled.copiedBuffer(": x\r\n\r\n", StandardCharsets.US_ASCII));
        });
        io.netty.buffer.ByteBuf answer = channel.readOutbound();
        assertNotNull(answer, "the request must still be answered");
        assertTrue(answer.toString(StandardCharsets.US_ASCII).startsWith("HTTP/1.1 404"));
        answer.release();
        channel.finishAndReleaseAll();
    }

    @Test
    void headerBytesPastTheLimitAreRefusedWithoutBeingKept() {
        io.netty.channel.embedded.EmbeddedChannel channel = new io.netty.channel.embedded.EmbeddedChannel(
                service.newSniffer());
        channel.writeInbound(io.netty.buffer.Unpooled.copiedBuffer("GET /", StandardCharsets.US_ASCII));
        byte[] chunk = new byte[1024];
        java.util.Arrays.fill(chunk, (byte) 'a');
        for (int index = 0; index < 9 && channel.outboundMessages().isEmpty(); index++) {
            channel.writeInbound(io.netty.buffer.Unpooled.wrappedBuffer(chunk.clone()));
        }
        io.netty.buffer.ByteBuf answer = channel.readOutbound();
        assertNotNull(answer);
        assertTrue(answer.toString(StandardCharsets.US_ASCII).startsWith("HTTP/1.1 431"));
        answer.release();
        channel.finishAndReleaseAll();
    }

    @Test
    void aClientGoneBeforeItsFirstChunkLeavesThePackFileClosed() throws Exception {
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        for (int index = 0; index < 4; index++) {
            service.io().execute(() -> {
                try {
                    release.await();
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            });
        }
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(5000);
            socket.getOutputStream().write(("GET " + GamePortPackService.packPath(sha1)
                    + " HTTP/1.1\r\nHost: x\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            waitFor(() -> ((java.util.concurrent.ThreadPoolExecutor) service.io()).getQueue().size() == 1);
        }
        waitFor(() -> service.stats().aborted() == 1);
        release.countDown();
        java.util.concurrent.ThreadPoolExecutor io = (java.util.concurrent.ThreadPoolExecutor) service.io();
        waitFor(() -> io.getQueue().isEmpty() && io.getActiveCount() == 0);
        Thread.sleep(200);
        assertEquals(0, service.openFiles(), "the late worker must not keep the pack open");
    }

    @Test
    void finishedAndBrokenOffDownloadsCloseTheirFile() throws Exception {
        assertArrayEquals(pack, get(GamePortPackService.packPath(sha1)).body());
        waitFor(() -> service.stats().completed() == 1);
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(5000);
            socket.setReceiveBufferSize(4096);
            socket.getOutputStream().write(("GET " + GamePortPackService.packPath(sha1)
                    + " HTTP/1.1\r\nHost: x\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            socket.getInputStream().readNBytes(2048);
        }
        waitFor(() -> service.stats().aborted() == 1);
        waitFor(() -> service.openFiles() == 0);
    }

    @Test
    void headAnswersWithoutABody() throws Exception {
        HttpClient client = HttpClient.newHttpClient();
        HttpResponse<byte[]> response = client.send(HttpRequest.newBuilder(URI.create(url(GamePortPackService.packPath(sha1))))
                .method("HEAD", HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, response.statusCode());
        assertEquals(String.valueOf(pack.length), response.headers().firstValue("Content-Length").orElseThrow());
        assertEquals(0, response.body().length);
    }

    @Test
    void minecraftTrafficPassesThroughUntouched() throws Exception {
        // A handshake (length 16, packet id 0), a legacy ping, and bytes that merely start like "GET".
        byte[] handshake = {0x10, 0x00, (byte) 0xFF, 0x05, 0x09, 'l', 'o', 'c', 'a', 'l', 'h', 'o', 's', 't', 0x63, (byte) 0xDD, 0x01};
        assertArrayEquals(handshake, exchange(handshake, handshake.length));
        byte[] legacyPing = {(byte) 0xFE, 0x01, (byte) 0xFA};
        assertArrayEquals(legacyPing, exchange(legacyPing, legacyPing.length));
        byte[] almost = "GEX /rspm-pack/".getBytes(StandardCharsets.US_ASCII);
        assertArrayEquals(almost, exchange(almost, almost.length));
        byte[] post = "POST /rspm-pack/x HTTP/1.1\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
        assertArrayEquals(post, exchange(post, post.length), "only GET and HEAD are answered; the rest is game traffic");
        assertEquals(0, service.stats().connections(), "none of these may count as an HTTP connection");
    }

    @Test
    void aRequestSplitAcrossPacketsIsStillRecognised() throws Exception {
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(5000);
            socket.setTcpNoDelay(true);
            OutputStream out = socket.getOutputStream();
            out.write("GE".getBytes(StandardCharsets.US_ASCII));
            out.flush();
            Thread.sleep(150);
            out.write(("T /nothing HTTP/1.1\r\nHost: x\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            out.flush();
            String head = new String(socket.getInputStream().readNBytes(12), StandardCharsets.US_ASCII);
            assertEquals("HTTP/1.1 404", head);
        }
    }

    @Test
    void nothingButThePackIsReachable() throws Exception {
        for (String path : List.of("/", "/rspm.zip", "/bedrock.zip", "/mappings.json", "/rspm-update.jar",
                "/rspm-pack/", "/rspm-pack/../pack.zip", "/rspm-pack/" + sha1,
                GamePortPackService.packPath("0000000000000000000000000000000000000000"))) {
            assertEquals(404, get(path).statusCode(), path);
        }
    }

    @Test
    void aHashWrittenInCapitalsNamesTheSamePack() throws Exception {
        // The plugin's own SHA-1 strings are upper-case; a URL built from one must still work.
        assertEquals(GamePortPackService.packPath(sha1), GamePortPackService.packPath(sha1.toUpperCase()));
        HttpResponse<byte[]> response = get("/rspm-pack/" + sha1.toUpperCase() + ".zip");
        assertEquals(200, response.statusCode());
        assertArrayEquals(pack, response.body());
        service.publish(sha1.toUpperCase(), tempDir.resolve("pack.zip").toFile());
        assertTrue(service.isPublished(sha1));
    }

    @Test
    void aReplacedFileIsNotServedUnderTheOldHash() throws Exception {
        Path file = tempDir.resolve("pack.zip");
        Files.write(file, new byte[]{1, 2, 3});
        assertEquals(404, get(GamePortPackService.packPath(sha1)).statusCode());
        service.retainOnly(Set.of());
        assertFalse(service.isPublished(sha1));
    }

    @Test
    void verificationAnswersOnlyForAPendingValue() throws Exception {
        String known = "abcdefghij0123456789";
        pendingNonces.add(known);
        assertEquals(200, get(GamePortPackService.VERIFY_PREFIX + known).statusCode());
        assertEquals(404, get(GamePortPackService.VERIFY_PREFIX + "zyxwvutsrq9876543210").statusCode());
        assertEquals(404, get(GamePortPackService.VERIFY_PREFIX + "short").statusCode());
        assertTrue(observedNonces.contains(known));
        assertEquals(1, service.stats().verifications());
    }

    @Test
    void oversizedAndSlowRequestsAreBounded() throws Exception {
        byte[] huge = new byte[GamePortPackService.MAX_REQUEST_BYTES + 512];
        java.util.Arrays.fill(huge, (byte) 'a');
        System.arraycopy("GET /".getBytes(StandardCharsets.US_ASCII), 0, huge, 0, 5);
        String answer = new String(exchange(huge, 12), StandardCharsets.US_ASCII);
        assertEquals("HTTP/1.1 431", answer);
    }

    /** However a request is cut up on its way, the answer and the size limit are the same. */
    @Test
    void aRequestInPiecesIsAnsweredLikeAWholeOne() {
        String huge = "GET /" + "a".repeat(GamePortPackService.MAX_REQUEST_BYTES + 512);
        // Just over the limit, with its end in the last piece.
        String overByOne = "GET /" + "a".repeat(GamePortPackService.MAX_REQUEST_BYTES - 4) + "\r\n\r\n";
        for (int piece : new int[]{1, 2, 3, 5, 100, 8191, 8192, 8193, 20_000}) {
            assertEquals("HTTP/1.1 431", answerInPieces(huge, piece), "pieces of " + piece);
            assertEquals("HTTP/1.1 431", answerInPieces(overByOne, piece), "pieces of " + piece);
            assertEquals("HTTP/1.1 404", answerInPieces("GET /nothing HTTP/1.1\r\nHost: x\r\n\r\n", piece), "pieces of " + piece);
            assertEquals("GEX /nothing", answerInPieces("GEX /nothing HTTP/1.1\r\n\r\n", piece), "game traffic, pieces of " + piece);
        }
    }

    private String answerInPieces(String request, int piece) {
        var channel = new io.netty.channel.embedded.EmbeddedChannel(service.newSniffer(), new Echo());
        byte[] bytes = request.getBytes(StandardCharsets.US_ASCII);
        for (int from = 0; from < bytes.length && channel.isOpen(); from += piece)
            channel.writeInbound(io.netty.buffer.Unpooled.copiedBuffer(bytes, from, Math.min(piece, bytes.length - from)));
        StringBuilder answer = new StringBuilder();
        for (io.netty.buffer.ByteBuf part; (part = channel.readOutbound()) != null; part.release())
            answer.append(part.toString(StandardCharsets.US_ASCII));
        channel.finishAndReleaseAll();
        return answer.substring(0, 12);
    }

    @Test
    void connectionsPerAddressAreLimited() throws Exception {
        List<Socket> held = new ArrayList<>();
        try {
            for (int index = 0; index < GamePortPackService.MAX_CONNECTIONS_PER_ADDRESS; index++) {
                Socket socket = new Socket("127.0.0.1", port);
                socket.getOutputStream().write("GET /waiting".getBytes(StandardCharsets.US_ASCII));
                socket.getOutputStream().flush();
                held.add(socket);
            }
            waitFor(() -> service.stats().active() == GamePortPackService.MAX_CONNECTIONS_PER_ADDRESS);
            String refused = new String(exchange("GET / HTTP/1.1\r\n\r\n".getBytes(StandardCharsets.US_ASCII), 12),
                    StandardCharsets.US_ASCII);
            assertEquals("HTTP/1.1 503", refused);
        } finally {
            for (Socket socket : held) socket.close();
        }
        waitFor(() -> service.stats().active() == 0);
        assertEquals(200, get(GamePortPackService.packPath(sha1)).statusCode(), "capacity returns when clients leave");
    }

    @Test
    void aClientThatLeavesMidDownloadIsRecordedAsBrokenOff() throws Exception {
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(5000);
            socket.setReceiveBufferSize(4096);
            socket.getOutputStream().write(("GET " + GamePortPackService.packPath(sha1)
                    + " HTTP/1.1\r\nHost: x\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            InputStream in = socket.getInputStream();
            ByteArrayOutputStream head = new ByteArrayOutputStream();
            while (head.size() < 2048) head.write(in.read());
        }
        waitFor(() -> service.stats().aborted() == 1);
        GamePortPackService.Transfer transfer = service.stats().recent().get(0);
        assertFalse(transfer.complete());
        assertTrue(transfer.bytesSent() < pack.length);
    }

    @Test
    void aClosedServicePassesEverythingThrough() throws Exception {
        service.close();
        byte[] request = "GET / HTTP/1.1\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
        assertArrayEquals(request, exchange(request, request.length));
    }

    private static void waitFor(java.util.function.BooleanSupplier condition) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000;
        while (!condition.getAsBoolean()) {
            assertTrue(System.currentTimeMillis() < deadline, "condition not reached in time");
            Thread.sleep(20);
        }
    }
}
