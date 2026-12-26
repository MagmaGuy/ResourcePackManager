package com.magmaguy.resourcepackmanager.http.gameport;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.haproxy.HAProxyMessage;
import io.netty.handler.codec.haproxy.HAProxyMessageDecoder;
import io.netty.util.ReferenceCountUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The same-port handler on a listener that uses the PROXY protocol, with Netty's real
 * {@link HAProxyMessageDecoder} in the two places platforms put it: after the sniffer, where
 * Velocity and Paper add it inside their initializer, and ahead of it, where BungeeCord adds it
 * after the sniffer was attached to the accepted connection.
 */
class GamePortProxyProtocolTest {

    /** A front-end saying it accepted 203.0.113.7:51000 on its own 198.51.100.2:25565. */
    private static final String HEADER = "PROXY TCP4 203.0.113.7 198.51.100.2 51000 25565\r\n";
    private static final String NONCE = "abcdefghij0123456789klmnopqrstuv";

    @TempDir
    Path tempDir;

    private final Set<String> pending = ConcurrentHashMap.newKeySet();
    private final List<String> observed = new CopyOnWriteArrayList<>();
    private GamePortPackService service;
    private EventLoopGroup group;
    private Channel listener;

    @BeforeEach
    void start() throws Exception {
        service = new GamePortPackService(nonce -> {
            observed.add(nonce);
            return pending.contains(nonce);
        });
        pending.add(NONCE);
        Path pack = tempDir.resolve("pack.zip");
        Files.write(pack, new byte[]{1, 2, 3});
    }

    @AfterEach
    void stop() throws Exception {
        service.close();
        if (listener != null) listener.close().sync();
        if (group != null) group.shutdownGracefully(0, 1, java.util.concurrent.TimeUnit.SECONDS).sync();
    }

    /** Stand-in for the platform's handlers: keeps what reaches it. */
    private static final class Game extends ChannelInboundHandlerAdapter {
        final List<Object> received = new CopyOnWriteArrayList<>();

        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) {
            if (msg instanceof ByteBuf buffer) {
                received.add(buffer.toString(StandardCharsets.ISO_8859_1));
                buffer.release();
            } else {
                received.add(msg);
                if (msg instanceof HAProxyMessage message) {
                    // Velocity and BungeeCord read the client's address here; keep a copy of it.
                    received.set(received.size() - 1, message.sourceAddress());
                }
                ReferenceCountUtil.release(msg);
            }
        }
    }

    /** Velocity and Paper: their initializer adds the decoder, then RSPM puts its sniffer first. */
    private static EmbeddedChannel decoderAfterSniffer(GamePortPackService service, Game game) {
        EmbeddedChannel channel = new EmbeddedChannel();
        channel.pipeline().addLast("haproxy-decoder", new HAProxyMessageDecoder());
        channel.pipeline().addLast("game", game);
        ServerChannelInjector.addSniffer(channel, service);
        return channel;
    }

    /** BungeeCord: the sniffer was attached on accept, then the initializer puts the decoder first. */
    private static EmbeddedChannel decoderBeforeSniffer(GamePortPackService service, Game game) {
        EmbeddedChannel channel = new EmbeddedChannel();
        ServerChannelInjector.addSniffer(channel, service);
        channel.pipeline().addLast("game", game);
        channel.pipeline().addFirst("haproxy-decoder", new HAProxyMessageDecoder());
        return channel;
    }

    private static ByteBuf ascii(String text) {
        return Unpooled.copiedBuffer(text, StandardCharsets.US_ASCII);
    }

    private static String answer(EmbeddedChannel channel) {
        StringBuilder text = new StringBuilder();
        Object out;
        while ((out = channel.readOutbound()) != null) {
            ByteBuf buffer = (ByteBuf) out;
            text.append(buffer.toString(StandardCharsets.ISO_8859_1));
            buffer.release();
        }
        return text.toString();
    }

    private void aCheckThroughTheFrontEndArrives(java.util.function.BiFunction<GamePortPackService, Game,
            EmbeddedChannel> pipeline) {
        Game game = new Game();
        EmbeddedChannel channel = pipeline.apply(service, game);
        channel.writeInbound(ascii(HEADER + "GET " + GamePortPackService.VERIFY_PREFIX + NONCE
                + " HTTP/1.1\r\nHost: play.example.com:25565\r\n\r\n"));
        channel.checkException();
        assertTrue(answer(channel).startsWith("HTTP/1.1 200"), "the request behind the header is answered");
        assertEquals(List.of(NONCE), observed, "and the check sees its value arrive");
        assertEquals(List.of("203.0.113.7"), game.received,
                "the platform still gets the header, so it knows the player's real address");
        channel.finishAndReleaseAll();
    }

    @Test
    void aCheckThroughTheFrontEndArrivesWhenTheDecoderFollowsTheSniffer() {
        aCheckThroughTheFrontEndArrives(GamePortProxyProtocolTest::decoderAfterSniffer);
    }

    @Test
    void aCheckThroughTheFrontEndArrivesWhenTheDecoderComesFirst() {
        aCheckThroughTheFrontEndArrives(GamePortProxyProtocolTest::decoderBeforeSniffer);
    }

    @Test
    void aHeaderAndRequestSplitAcrossReadsAreStillAnswered() {
        Game game = new Game();
        EmbeddedChannel channel = decoderAfterSniffer(service, game);
        String all = HEADER + "HEAD " + GamePortPackService.VERIFY_PREFIX + NONCE + " HTTP/1.1\r\n\r\n";
        for (int index = 0; index < all.length(); index += 7) {
            channel.writeInbound(ascii(all.substring(index, Math.min(all.length(), index + 7))));
        }
        channel.checkException();
        assertTrue(answer(channel).startsWith("HTTP/1.1 200"));
        assertEquals(List.of(NONCE), observed);
        channel.finishAndReleaseAll();
    }

    @Test
    void minecraftTrafficThroughTheFrontEndReachesTheGameUntouched() {
        for (boolean decoderFirst : new boolean[]{false, true}) {
            Game game = new Game();
            EmbeddedChannel channel = decoderFirst ? decoderBeforeSniffer(service, game)
                    : decoderAfterSniffer(service, game);
            // A handshake: length 16, packet 0x00, then payload bytes.
            String handshake = "\u0010\u0000" + "x".repeat(16);
            channel.writeInbound(Unpooled.wrappedBuffer(HEADER.getBytes(StandardCharsets.US_ASCII),
                    handshake.getBytes(StandardCharsets.ISO_8859_1)));
            channel.checkException();
            assertEquals("", answer(channel), "nothing is answered over HTTP");
            assertEquals(2, game.received.size(), "decoderFirst=" + decoderFirst);
            assertEquals("203.0.113.7", game.received.get(0));
            assertEquals(handshake, game.received.get(1));
            assertFalse(channel.pipeline().names().contains(GamePortSniffer.NAME), "the sniffer left the connection");
            channel.finishAndReleaseAll();
        }
    }

    @Test
    void aDirectRequestWithoutTheHeaderIsNeverServed() {
        Game game = new Game();
        EmbeddedChannel channel = decoderAfterSniffer(service, game);
        // The platform's decoder refuses it, exactly as it would without RSPM.
        org.junit.jupiter.api.Assertions.assertThrows(io.netty.handler.codec.DecoderException.class, () ->
                channel.writeInbound(ascii("GET " + GamePortPackService.VERIFY_PREFIX + NONCE + " HTTP/1.1\r\n\r\n")));
        assertFalse(answer(channel).startsWith("HTTP/"), "a listener that requires the header keeps requiring it");
        assertTrue(observed.isEmpty());
        // Closing makes the decoder fail once more on what it still holds, as in a real log.
        org.junit.jupiter.api.Assertions.assertThrows(io.netty.handler.codec.DecoderException.class,
                channel::finishAndReleaseAll);
    }

    @Test
    void aDirectRequestWithoutTheHeaderIsNeverServedWhenTheDecoderComesFirst() {
        Game game = new Game();
        EmbeddedChannel channel = decoderBeforeSniffer(service, game);
        org.junit.jupiter.api.Assertions.assertThrows(io.netty.handler.codec.DecoderException.class, () ->
                channel.writeInbound(ascii("GET " + GamePortPackService.VERIFY_PREFIX + NONCE + " HTTP/1.1\r\n\r\n")));
        assertFalse(answer(channel).startsWith("HTTP/"), "a listener that requires the header keeps requiring it");
        assertTrue(observed.isEmpty());
        try {
            channel.finishAndReleaseAll();
        } catch (io.netty.handler.codec.DecoderException expected) {
            // The decoder may fail again on what it still holds, as on the other order.
        }
    }

    // ------------------------------------------------------------------
    // On a real listener
    // ------------------------------------------------------------------

    private int listen(boolean decoderFirst) throws Exception {
        group = new NioEventLoopGroup(2);
        listener = new ServerBootstrap().group(group).channel(NioServerSocketChannel.class)
                .childHandler(new ChannelInitializer<Channel>() {
                    @Override
                    protected void initChannel(Channel channel) {
                        if (decoderFirst) channel.pipeline().addFirst("haproxy-decoder", new HAProxyMessageDecoder());
                        else channel.pipeline().addLast("haproxy-decoder", new HAProxyMessageDecoder());
                        channel.pipeline().addLast("game", new Game());
                    }
                }).bind(new InetSocketAddress("127.0.0.1", 0)).sync().channel();
        // BungeeCord's order comes from attaching to the listening channel; Velocity's from its initializer.
        assertTrue(ServerChannelInjector.inject(listener, service));
        return ((InetSocketAddress) listener.localAddress()).getPort();
    }

    @Test
    void aListenerIsKnownToRequireTheHeaderFromItsFirstConnection() throws Exception {
        for (boolean decoderFirst : new boolean[]{false, true}) {
            int port = listen(decoderFirst);
            assertFalse(service.proxyProtocolSeenOn(port));
            try (Socket socket = new Socket("127.0.0.1", port)) {
                socket.getOutputStream().write((HEADER + "\u0010\u0000").getBytes(StandardCharsets.ISO_8859_1));
                socket.getOutputStream().flush();
                waitFor(() -> service.proxyProtocolSeenOn(port));
            }
            assertTrue(service.proxyProtocolSeenOn(port), "decoderFirst=" + decoderFirst);
            assertFalse(service.proxyProtocolSeenOn(port + 1), "only the listener it was seen on");
            stop();
            service = new GamePortPackService(nonce -> pending.contains(nonce));
            listener = null;
            group = null;
        }
    }

    @Test
    void playersBehindOneFrontEndAreNotLimitedAsOneAddress() throws Exception {
        for (boolean decoderFirst : new boolean[]{false, true}) {
            int port = listen(decoderFirst);
            List<Socket> held = new ArrayList<>();
            int wanted = GamePortPackService.MAX_CONNECTIONS_PER_ADDRESS + 2;
            try {
                // Every connection comes from the front-end's one address, each for another player.
                for (int index = 0; index < wanted; index++) {
                    Socket socket = new Socket("127.0.0.1", port);
                    socket.setSoTimeout(5000);
                    socket.getOutputStream().write(("PROXY TCP4 203.0.113." + (index + 1)
                            + " 198.51.100.2 51000 25565\r\nGET /waiting").getBytes(StandardCharsets.US_ASCII));
                    socket.getOutputStream().flush();
                    held.add(socket);
                }
                waitFor(() -> service.stats().active() + service.stats().refused() >= wanted);
                assertEquals(0, service.stats().refused(), "decoderFirst=" + decoderFirst);
                assertEquals(wanted, service.stats().active(), "decoderFirst=" + decoderFirst);
            } finally {
                for (Socket socket : held) socket.close();
            }
            stop();
            service = new GamePortPackService(nonce -> pending.contains(nonce));
            listener = null;
            group = null;
        }
    }

    @Test
    void oneClientBehindTheFrontEndIsStillLimitedByItsOwnAddress() throws Exception {
        for (boolean decoderFirst : new boolean[]{false, true}) {
            int port = listen(decoderFirst);
            List<Socket> held = new ArrayList<>();
            int wanted = GamePortPackService.MAX_CONNECTIONS_PER_ADDRESS + 2;
            try {
                // One client, named by the header, opens more requests than its address may hold.
                for (int index = 0; index < wanted; index++) {
                    Socket socket = new Socket("127.0.0.1", port);
                    socket.setSoTimeout(5000);
                    socket.getOutputStream().write(("PROXY TCP4 203.0.113.9 198.51.100.2 " + (51000 + index)
                            + " 25565\r\nGET /waiting").getBytes(StandardCharsets.US_ASCII));
                    socket.getOutputStream().flush();
                    held.add(socket);
                }
                // A refused one counts as active for a moment, so only the last count tells that all are through.
                waitFor(() -> service.stats().refused() >= 2);
                assertEquals(2, service.stats().refused(), "decoderFirst=" + decoderFirst);
                assertEquals(GamePortPackService.MAX_CONNECTIONS_PER_ADDRESS, service.stats().active(),
                        "decoderFirst=" + decoderFirst);
            } finally {
                for (Socket socket : held) socket.close();
            }
            stop();
            service = new GamePortPackService(nonce -> pending.contains(nonce));
            listener = null;
            group = null;
        }
    }

    @Test
    void aListenerThatStopsRequiringTheHeaderIsNoLongerCountedAsOne() throws Exception {
        java.util.concurrent.atomic.AtomicBoolean decoder = new java.util.concurrent.atomic.AtomicBoolean(true);
        group = new NioEventLoopGroup(2);
        listener = new ServerBootstrap().group(group).channel(NioServerSocketChannel.class)
                .childHandler(new ChannelInitializer<Channel>() {
                    @Override
                    protected void initChannel(Channel channel) {
                        if (decoder.get()) channel.pipeline().addLast("haproxy-decoder", new HAProxyMessageDecoder());
                        channel.pipeline().addLast("game", new Game());
                    }
                }).bind(new InetSocketAddress("127.0.0.1", 0)).sync().channel();
        assertTrue(ServerChannelInjector.inject(listener, service));
        int port = ((InetSocketAddress) listener.localAddress()).getPort();
        try (Socket socket = new Socket("127.0.0.1", port)) {
            waitFor(() -> service.proxyProtocolSeenOn(port));
        }
        // The platform reloaded with the PROXY protocol switched off.
        decoder.set(false);
        try (Socket socket = new Socket("127.0.0.1", port)) {
            waitFor(() -> !service.proxyProtocolSeenOn(port));
        }
        assertFalse(service.proxyProtocolSeenOn(port));
    }

    @Test
    void aRealRequestThroughTheFrontEndGetsItsAnswer() throws Exception {
        int port = listen(false);
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(5000);
            socket.getOutputStream().write((HEADER + "GET " + GamePortPackService.VERIFY_PREFIX + NONCE
                    + " HTTP/1.1\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            ByteArrayOutputStream read = new ByteArrayOutputStream();
            read.write(socket.getInputStream().readAllBytes());
            String text = read.toString(StandardCharsets.US_ASCII);
            assertTrue(text.startsWith("HTTP/1.1 200"), text);
        }
        assertEquals(List.of(NONCE), observed);
    }

    private static void waitFor(java.util.function.BooleanSupplier condition) throws InterruptedException {
        long until = System.currentTimeMillis() + 5000;
        while (!condition.getAsBoolean() && System.currentTimeMillis() < until) Thread.sleep(20);
        assertTrue(condition.getAsBoolean(), "condition not reached in time");
    }

    /** Stands in for a decoded header whose source address is whatever a test gives. */
    public static final class FakeHeader {
        private final String source;

        FakeHeader(String source) {
            this.source = source;
        }

        public String sourceAddress() {
            return source;
        }
    }

    @Test
    void aHeaderSourceIsOnlyEverParsedAsAnAddress() throws Exception {
        assertEquals(java.net.InetAddress.getByName("203.0.113.7"),
                GamePortSniffer.sourceAddress(new FakeHeader("203.0.113.7")));
        assertEquals(java.net.InetAddress.getByName("2001:db8::1"),
                GamePortSniffer.sourceAddress(new FakeHeader("2001:db8::1")));
        // Strings that are not address literals would be looked up by InetAddress.getByName.
        for (String notAnAddress : new String[]{"999.1.1.1", "1..2", ".", "localhost", "example.com", "", null}) {
            assertEquals(null, GamePortSniffer.sourceAddress(new FakeHeader(notAnAddress)), String.valueOf(notAnAddress));
        }
    }

    @Test
    void twoListenersOnOnePortDoNotUndoEachOther() {
        InetSocketAddress fronted = new InetSocketAddress("198.51.100.2", 25565);
        InetSocketAddress direct = new InetSocketAddress("192.0.2.9", 25565);
        service.proxyProtocolSeen(fronted, service.proxyProtocolGeneration());
        service.proxyProtocolNotSeen(direct, service.proxyProtocolGeneration());
        assertTrue(service.proxyProtocolSeenOn(25565), "the listener behind the front-end still requires the header");
        service.proxyProtocolNotSeen(fronted, service.proxyProtocolGeneration());
        assertFalse(service.proxyProtocolSeenOn(25565));
    }

    @Test
    void aHeaderThatNamesNoClientKeepsOnlyTheOverallLimit() throws Exception {
        for (boolean decoderFirst : new boolean[]{false, true}) {
            int port = listen(decoderFirst);
            List<Socket> held = new ArrayList<>();
            int wanted = GamePortPackService.MAX_CONNECTIONS_PER_ADDRESS + 2;
            try {
                for (int index = 0; index < wanted; index++) {
                    Socket socket = new Socket("127.0.0.1", port);
                    socket.setSoTimeout(5000);
                    socket.getOutputStream().write("PROXY UNKNOWN\r\nGET /waiting".getBytes(StandardCharsets.US_ASCII));
                    socket.getOutputStream().flush();
                    held.add(socket);
                }
                waitFor(() -> service.stats().active() + service.stats().refused() >= wanted);
                assertEquals(0, service.stats().refused(), "decoderFirst=" + decoderFirst);
            } finally {
                for (Socket socket : held) socket.close();
            }
            waitFor(() -> service.stats().active() == 0);
            stop();
            service = new GamePortPackService(nonce -> pending.contains(nonce));
            listener = null;
            group = null;
        }
    }

    @Test
    void everyAdmittedRequestIsReleasedUnderItsOwnKey() throws Exception {
        int port = listen(true);
        List<Socket> held = new ArrayList<>();
        for (int index = 0; index < 4; index++) {
            Socket socket = new Socket("127.0.0.1", port);
            socket.getOutputStream().write(("PROXY TCP4 203.0.113." + (index % 2 + 1)
                    + " 198.51.100.2 51000 25565\r\nGET /waiting").getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            held.add(socket);
        }
        waitFor(() -> service.stats().active() == 4);
        assertEquals(2, service.addressesLimited(), "one count per client the headers named");
        for (Socket socket : held) socket.close();
        waitFor(() -> service.stats().active() == 0);
        waitFor(() -> service.addressesLimited() == 0);
    }

    @Test
    void aConnectionAcceptedBeforeAReloadDoesNotMarkTheListenerAgain() {
        InetSocketAddress local = new InetSocketAddress("198.51.100.2", 25565);
        long before = service.proxyProtocolGeneration();
        service.proxyProtocolSeen(local, before);
        assertTrue(service.proxyProtocolSeenOn(25565));
        service.forgetProxyProtocolSeen();
        // Its header is decoded only now, after the reload switched the PROXY protocol off.
        service.proxyProtocolSeen(local, before);
        assertFalse(service.proxyProtocolSeenOn(25565));
        service.proxyProtocolSeen(local, service.proxyProtocolGeneration());
        assertTrue(service.proxyProtocolSeenOn(25565), "a connection accepted after the reload still counts");
    }

    @Test
    void aHeaderDecodedAfterAReloadOnAnOlderConnectionDoesNotMarkTheListener() throws Exception {
        for (boolean decoderFirst : new boolean[]{false, true}) {
            int port = listen(decoderFirst);
            try (Socket early = new Socket("127.0.0.1", port)) {
                // Accepted before the reload. Velocity's order marks the listener on accept already.
                if (!decoderFirst) waitFor(() -> service.proxyProtocolSeenOn(port));
                Thread.sleep(200);
                service.forgetProxyProtocolSeen();
                early.getOutputStream().write((HEADER + "\u0010\u0000").getBytes(StandardCharsets.ISO_8859_1));
                early.getOutputStream().flush();
                Thread.sleep(400);
                assertFalse(service.proxyProtocolSeenOn(port),
                        "the old connection's header says nothing about the reloaded listener; decoderFirst=" + decoderFirst);
                try (Socket late = new Socket("127.0.0.1", port)) {
                    late.getOutputStream().write((HEADER + "\u0010\u0000").getBytes(StandardCharsets.ISO_8859_1));
                    late.getOutputStream().flush();
                    waitFor(() -> service.proxyProtocolSeenOn(port));
                }
            }
            stop();
            service = new GamePortPackService(nonce -> pending.contains(nonce));
            listener = null;
            group = null;
        }
    }

    @Test
    void aConnectionWithoutTheDecoderFromBeforeAReloadDoesNotUnmarkTheListener() {
        InetSocketAddress local = new InetSocketAddress("127.0.0.1", 25565);
        long before = service.proxyProtocolGeneration();
        service.forgetProxyProtocolSeen();
        long after = service.proxyProtocolGeneration();
        service.proxyProtocolSeen(local, after);
        assertTrue(service.proxyProtocolSeenOn(25565));
        // A connection the old listener accepted, without a decoder, says nothing about the new one.
        service.proxyProtocolNotSeen(local, before);
        assertTrue(service.proxyProtocolSeenOn(25565), "a stale connection must not undo the reloaded listener's mark");
        service.proxyProtocolNotSeen(local, after);
        assertFalse(service.proxyProtocolSeenOn(25565), "a connection on the reloaded listener still does");
    }
}
