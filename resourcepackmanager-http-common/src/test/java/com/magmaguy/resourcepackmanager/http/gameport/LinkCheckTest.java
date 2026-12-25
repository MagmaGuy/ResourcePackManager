package com.magmaguy.resourcepackmanager.http.gameport;

import com.magmaguy.resourcepackmanager.http.gameport.LinkCheck.Result;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The proxy's proof on the Minecraft port. The stand-in for Minecraft sends back every byte it gets, so a login
 * that was touched in any way does not come back as it was sent.
 */
@Timeout(60)
class LinkCheckTest {
    private static final String KEY = "the-network-key";
    /** What BungeeCord and Velocity begin with: a length, packet 0, a protocol number, an address, a port, a state. */
    private static final byte[] HANDSHAKE = {16, 0, (byte) 0x83, 6, 9, '1', '2', '7', '.', '0', '.', '0', '.', '1', 99, (byte) 0xdd, 2};

    private final List<String> confirmed = new CopyOnWriteArrayList<>();
    private volatile String serverKey = KEY;
    private volatile String bringer = "127.0.0.1";
    private NioEventLoopGroup group;
    private Channel listener;
    private LinkCheck check;
    private int port;

    @BeforeEach
    void start() throws Exception {
        group = new NioEventLoopGroup(1);
        listener = new ServerBootstrap().group(group).channel(NioServerSocketChannel.class)
                .childHandler(new ChannelInitializer<Channel>() {
                    @Override
                    protected void initChannel(Channel channel) {
                        channel.pipeline().addLast("minecraft", new ChannelInboundHandlerAdapter() {
                            @Override
                            public void channelRead(ChannelHandlerContext ctx, Object bytes) {
                                ctx.writeAndFlush(((ByteBuf) bytes).retain());
                                ((ByteBuf) bytes).release();
                            }
                        });
                    }
                }).bind("127.0.0.1", 0).sync().channel();
        port = ((InetSocketAddress) listener.localAddress()).getPort();
        InetAddress allowed = InetAddress.getByName("127.0.0.1");
        check = new LinkCheck(() -> serverKey, address -> bringer.equals("127.0.0.1") && address.equals(allowed), confirmed::add);
        assertTrue(ServerChannelInjector.inject(listener, check));
    }

    @AfterEach
    void stop() {
        listener.close();
        group.shutdownGracefully(0, 1, java.util.concurrent.TimeUnit.SECONDS);
    }

    @Test
    void theProxyConfirmsTheKeyBothHave() {
        assertEquals(Result.SAME_KEY, ask(KEY));
        assertEquals(List.of(KEY), confirmed);
    }

    @Test
    void nobodyConfirmsAnotherKeyAndTheAnswersLookTheSame() throws Exception {
        assertEquals(Result.OTHER_KEY, ask("another-key"));
        List<List<String>> talks = new ArrayList<>();
        for (String key : new String[]{KEY, "a-key-from-a-player", null, " "}) {
            serverKey = key;
            talks.add(talk(LinkCheck.BEGIN + "x".repeat(43), "y".repeat(43)));
            assertEquals(Result.OTHER_KEY, ask("another-key"), String.valueOf(key));
        }
        assertEquals(List.of(), confirmed);
        for (List<String> talk : talks) {
            assertEquals(3, talk.size(), talks::toString);
            assertTrue(talk.get(0).matches("[0-9A-Za-z_-]{43}") && talk.get(1).matches("[0-9A-Za-z_-]{43}"), talks::toString);
            assertEquals("end", talk.get(2));
        }
        assertEquals(8, talks.stream().flatMap(talk -> talk.subList(0, 2).stream()).distinct().count(), "no answer comes twice");
    }

    /** Somebody saw all of a successful exchange, or was the server in one. */
    @Test
    void whatWasSeenOnceProvesNothingAgain() throws Exception {
        List<String> seen = new ArrayList<>();
        try (java.net.ServerSocket between = new java.net.ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            Thread middle = new Thread(() -> {
                try (Socket proxy = between.accept(); Socket server = new Socket("127.0.0.1", port)) {
                    BufferedReader fromProxy = reader(proxy), fromServer = reader(server);
                    for (int i = 0; i < 2; i++) {
                        seen.add(fromProxy.readLine());
                        server.getOutputStream().write((seen.get(seen.size() - 1) + "\n").getBytes());
                        proxy.getOutputStream().write((fromServer.readLine() + "\n").getBytes());
                    }
                } catch (java.io.IOException ignored) {
                    // The proxy has its answer.
                }
            });
            middle.start();
            assertEquals(Result.SAME_KEY, LinkCheck.ask("127.0.0.1", between.getLocalPort(), null, KEY, 5_000));
            middle.join();
        }
        assertEquals(1, confirmed.size());
        talk(seen.toArray(String[]::new));
        assertEquals(1, confirmed.size());
    }

    /** Behind a proxy every player comes from the proxy's address, and the proxy speaks first. */
    @Test
    void aLoginIsPassedOnByteForByte() throws Exception {
        byte[] login = join(HANDSHAKE, (LinkCheck.BEGIN + "x".repeat(43) + "\n").getBytes(), new byte[300]);
        assertArrayEquals(login, echo(login, login.length));
        assertArrayEquals(login, echo(login, 1), "one byte at a time");
        // Its own length can be the letter this exchange begins with.
        byte[] longer = join(new byte[]{'R'}, new byte[]{0}, new byte[80]);
        assertArrayEquals(longer, echo(longer, 1));
        byte[] almost = "RSPM-LINK 2 something else".getBytes();
        assertArrayEquals(almost, echo(almost, 5));
        // A front-end that adds PROXY lines: the check cannot be made, and the port does what it always does.
        byte[] proxied = join("PROXY TCP4 10.0.0.1 10.0.0.2 1 2\r\n".getBytes(), (LinkCheck.BEGIN + "x".repeat(43) + "\n").getBytes());
        assertArrayEquals(proxied, echo(proxied, proxied.length));
        assertEquals(List.of(), confirmed);
    }

    @Test
    void whoeverIsNotTheProxyOnlyFindsMinecraft() throws Exception {
        byte[] question = (LinkCheck.BEGIN + "x".repeat(43) + "\n").getBytes();
        bringer = "somewhere else";
        assertArrayEquals(question, echo(question, question.length));
        assertEquals(Result.NO_ANSWER, ask(KEY));
        bringer = "127.0.0.1";
        assertEquals(Result.SAME_KEY, ask(KEY));
        // Once the key is confirmed there is nothing to ask any more, on a port that is still attached too.
        check.close();
        assertArrayEquals(question, echo(question, question.length));
        ServerChannelInjector.ejectLinkCheck(listener);
        assertArrayEquals(question, echo(question, question.length));
        assertEquals(1, confirmed.size());
    }

    @Test
    void nobodyKeepsConnectionsOrAsksWithoutEnd() throws Exception {
        List<Socket> idle = new ArrayList<>();
        long start = System.nanoTime();
        for (int i = 0; i < LinkCheck.MAX_OPEN; i++) {
            Socket socket = new Socket("127.0.0.1", port);
            socket.getOutputStream().write(LinkCheck.BEGIN.getBytes());
            idle.add(socket);
        }
        Thread.sleep(300);
        assertEquals(Result.NO_ANSWER, ask(KEY), "all places are taken");
        assertArrayEquals(HANDSHAKE, echo(HANDSHAKE, HANDSHAKE.length), "and players still get in");
        for (Socket socket : idle) {
            socket.setSoTimeout(9_000);
            assertEquals(-1, socket.getInputStream().read());
            socket.close();
        }
        assertTrue(System.nanoTime() - start < 9_000_000_000L);
        List<Result> results = new ArrayList<>();
        for (int i = 0; i < LinkCheck.MAX_PER_ADDRESS_AND_MINUTE; i++) results.add(ask(KEY));
        assertTrue(results.contains(Result.SAME_KEY), results::toString);
        assertEquals(Result.NO_ANSWER, results.get(results.size() - 1));
        assertArrayEquals(HANDSHAKE, echo(HANDSHAKE, HANDSHAKE.length));
        assertEquals(List.of("end"), talk(LinkCheck.BEGIN + "z".repeat(4_000)));
    }

    private Result ask(String key) {
        return LinkCheck.ask("127.0.0.1", port, null, key, 3_000);
    }

    /** Sends each line and returns what comes back, with "end" when the server closes. */
    private List<String> talk(String... lines) throws Exception {
        List<String> answers = new ArrayList<>();
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(3_000);
            BufferedReader in = reader(socket);
            for (String line : lines) {
                socket.getOutputStream().write((line + "\n").getBytes());
                String answer = in.readLine();
                answers.add(answer == null ? "end" : answer);
                if (answer == null) return answers;
            }
            answers.add(in.readLine() == null ? "end" : "more");
        } catch (java.net.SocketException reset) {
            answers.add("end");
        }
        return answers;
    }

    private byte[] echo(byte[] bytes, int step) throws Exception {
        ByteArrayOutputStream back = new ByteArrayOutputStream();
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setTcpNoDelay(true);
            for (int sent = 0; sent < bytes.length; sent += step) {
                socket.getOutputStream().write(bytes, sent, Math.min(step, bytes.length - sent));
                if (step < bytes.length && sent < 40) Thread.sleep(3);
            }
            socket.setSoTimeout(2_000);
            while (back.size() < bytes.length) {
                int next = socket.getInputStream().read();
                if (next < 0) break;
                back.write(next);
            }
            socket.setSoTimeout(100);
            try {
                assertEquals(-1, socket.getInputStream().read(), "nothing more than was sent");
            } catch (SocketTimeoutException nothingMore) {
                // As it should be.
            }
        }
        return back.toByteArray();
    }

    private static BufferedReader reader(Socket socket) throws java.io.IOException {
        return new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
    }

    private static byte[] join(byte[]... parts) {
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        for (byte[] part : parts) all.writeBytes(part);
        return all.toByteArray();
    }
}
