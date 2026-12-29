package com.magmaguy.resourcepackmanager.http.gameport;

import com.magmaguy.resourcepackmanager.http.ExecutableUpdateProof;
import com.magmaguy.resourcepackmanager.http.NetworkAccessToken;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * The proxy shows a server, on the server's Minecraft port, that both have the same network key.
 *
 * <p>BungeeCord cannot sign the key it hands out, so a server cannot tell it from one that a player sent. The proxy
 * can prove it on the pack port, but many hosts open only the Minecraft port. There it takes one short exchange on
 * a connection of its own, with a line break after each part:</p>
 * <pre>
 * proxy   RSPM-LINK 1 (a random number)
 * server  (a random number of its own)
 * proxy   (an HMAC over both numbers)
 * server  (another HMAC over both, or as many random characters)
 * </pre>
 *
 * <ul>
 *   <li>The server's number is good for this connection only, so what somebody saw or was given of another
 *       exchange proves nothing. Who passes the lines on between the two can only have the proxy prove the
 *       proxy's own key.</li>
 *   <li>The answers look the same whatever the server's key is, and nothing else can be asked here.</li>
 *   <li>Only a connection from an address that players bring the key from is looked at. Every other one goes on
 *       to Minecraft untouched, and so does one from there that begins like Minecraft.</li>
 *   <li>A player behind a proxy cannot begin it: the proxy opens the connection to the server and starts it with
 *       Minecraft's handshake.</li>
 * </ul>
 */
public final class LinkCheck {
    static final String NAME = "rspm-link-check";
    static final String BEGIN = "RSPM-LINK 1 ";
    /** The whole exchange, so that nobody keeps a connection here. */
    static final long DEADLINE_MILLIS = 5_000L;
    static final int MAX_OPEN = 8;
    static final int MAX_PER_ADDRESS_AND_MINUTE = 12;
    private static final int MAX_LINE = 128;
    private static final String KEY_DOMAIN = "resourcepackmanager.link-check.v1";
    private static final byte[] BEGIN_BYTES = BEGIN.getBytes(StandardCharsets.US_ASCII);

    private final Supplier<String> networkKey;
    private final Predicate<InetAddress> bringsTheKey;
    private final Consumer<String> confirmed;
    private final AtomicInteger open = new AtomicInteger();
    private final Map<InetAddress, Integer> asked = new HashMap<>();
    private long minuteStartedNanos = System.nanoTime();
    private volatile boolean closed;

    /**
     * @param networkKey   the server's key, or null while it has none
     * @param bringsTheKey whether players who brought that key came from an address, as the connection shows it
     * @param confirmed    told the key that was proven, on a network thread
     */
    public LinkCheck(Supplier<String> networkKey, Predicate<InetAddress> bringsTheKey, Consumer<String> confirmed) {
        this.networkKey = networkKey;
        this.bringsTheKey = bringsTheKey;
        this.confirmed = confirmed;
    }

    public void close() {
        closed = true;
    }

    /** Looks at one accepted connection, if it can be the proxy's at all. */
    void accepted(Channel connection) {
        if (!closed && connection.remoteAddress() instanceof InetSocketAddress remote && bringsTheKey.test(remote.getAddress()))
            connection.pipeline().addFirst(NAME, new Exchange(remote.getAddress()));
    }

    private synchronized boolean admit(InetAddress address) {
        long now = System.nanoTime();
        if (now - minuteStartedNanos > TimeUnit.MINUTES.toNanos(1)) {
            minuteStartedNanos = now;
            asked.clear();
        }
        return asked.merge(address, 1, Integer::sum) <= MAX_PER_ADDRESS_AND_MINUTE;
    }

    private static String proof(String side, String networkKey, String serverNumber, String proxyNumber) {
        return NetworkAccessToken.derive(side + ":" + serverNumber + ":" + proxyNumber,
                NetworkAccessToken.derive(KEY_DOMAIN, networkKey));
    }

    private static boolean same(String expected, String given) {
        return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), given.getBytes(StandardCharsets.UTF_8));
    }

    private static boolean isNumber(String text) {
        return text != null && text.matches("[0-9A-Za-z_-]{43}");
    }

    private final class Exchange extends ChannelInboundHandlerAdapter {
        private final InetAddress remote;
        private final String serverNumber = ExecutableUpdateProof.newNonce();
        private final StringBuilder line = new StringBuilder();
        private ByteBuf pending;
        private String proxyNumber;
        private boolean taken;
        private boolean counted;
        private boolean answered;

        private Exchange(InetAddress remote) {
            this.remote = remote;
        }

        @Override
        public void channelRead(ChannelHandlerContext ctx, Object message) {
            if (taken) {
                if (message instanceof ByteBuf buffer && !answered) read(ctx, buffer);
                io.netty.util.ReferenceCountUtil.release(message);
                return;
            }
            // Anything but bytes is a decoded PROXY header: a front-end stands between, and this is not the proxy.
            int match = -1;
            if (message instanceof ByteBuf buffer) {
                message = pending = pending == null ? buffer : Unpooled.wrappedBuffer(pending, buffer);
                if (!closed) match = GamePortSniffer.prefix(pending, BEGIN_BYTES);
            }
            if (match == 0) return;
            if (match < 0) {
                ByteBuf held = pending == message ? null : pending;
                pending = null;
                ctx.pipeline().remove(this);
                if (held != null) ctx.fireChannelRead(held);
                ctx.fireChannelRead(message);
                return;
            }
            ByteBuf first = pending;
            pending = null;
            taken = true;
            GamePortSniffer.removeOthers(ctx, this);
            counted = true;
            if (open.incrementAndGet() > MAX_OPEN || !admit(remote)) {
                first.release();
                ctx.close();
                return;
            }
            ctx.executor().schedule(() -> ctx.close(), DEADLINE_MILLIS, TimeUnit.MILLISECONDS);
            read(ctx, first);
            first.release();
        }

        private void read(ChannelHandlerContext ctx, ByteBuf buffer) {
            while (buffer.isReadable() && !answered) {
                char next = (char) (buffer.readByte() & 0xff);
                if (next == '\n') {
                    String complete = line.toString();
                    line.setLength(0);
                    lineRead(ctx, complete);
                } else if (line.append(next).length() > MAX_LINE) {
                    answered = true;
                    ctx.close();
                }
            }
        }

        private void lineRead(ChannelHandlerContext ctx, String text) {
            if (proxyNumber == null) {
                proxyNumber = text.substring(Math.min(text.length(), BEGIN.length()));
                if (isNumber(proxyNumber)) {
                    write(ctx, serverNumber);
                    return;
                }
                answered = true;
                ctx.close();
                return;
            }
            answered = true;
            // The same work is done without a key, so that the time it takes says nothing either.
            String key = networkKey.get();
            String used = key == null || key.isBlank() ? ExecutableUpdateProof.newNonce() : key;
            boolean proven = same(proof("proxy", used, serverNumber, proxyNumber), text) && used.equals(key) && !closed;
            String answer = proof("server", proven ? used : ExecutableUpdateProof.newNonce(), serverNumber, proxyNumber);
            if (proven) confirmed.accept(key);
            write(ctx, answer).addListener(ChannelFutureListener.CLOSE);
        }

        private io.netty.channel.ChannelFuture write(ChannelHandlerContext ctx, String text) {
            return ctx.writeAndFlush(Unpooled.copiedBuffer(text + "\n", StandardCharsets.US_ASCII));
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) {
            finish();
            if (!taken) ctx.fireChannelInactive();
        }

        @Override
        public void handlerRemoved(ChannelHandlerContext ctx) {
            finish();
        }

        private void finish() {
            if (pending != null) pending.release();
            pending = null;
            if (counted) open.decrementAndGet();
            counted = false;
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            if (taken) ctx.close();
            else ctx.fireExceptionCaught(cause);
        }
    }

    // ------------------------------------------------------------------
    // The proxy's side
    // ------------------------------------------------------------------

    public enum Result {
        /** The server has the same key and knows now that this is the proxy's. */
        SAME_KEY,
        /** It answered, but has another key, or did not get it from this address. */
        OTHER_KEY,
        /** Not reachable, without the plugin, or it does not wait for a proof. */
        NO_ANSWER
    }

    /**
     * Asks the server behind a Minecraft port. A server without the plugin only sees a connection that ends before
     * its first packet is complete.
     *
     * @param from the address the proxy connects its players from, or null for the system's choice
     */
    public static Result ask(String host, int port, InetAddress from, String networkKey, int timeoutMillis) {
        long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        try (Socket socket = new Socket()) {
            if (from != null) socket.bind(new InetSocketAddress(from, 0));
            socket.connect(new InetSocketAddress(host, port), timeoutMillis);
            String proxyNumber = ExecutableUpdateProof.newNonce();
            socket.getOutputStream().write((BEGIN + proxyNumber + "\n").getBytes(StandardCharsets.US_ASCII));
            String serverNumber = readLine(socket, end);
            if (!isNumber(serverNumber)) return Result.NO_ANSWER;
            socket.getOutputStream().write((proof("proxy", networkKey, serverNumber, proxyNumber) + "\n")
                    .getBytes(StandardCharsets.US_ASCII));
            String answer = readLine(socket, end);
            if (answer == null) return Result.NO_ANSWER;
            return same(proof("server", networkKey, serverNumber, proxyNumber), answer) ? Result.SAME_KEY : Result.OTHER_KEY;
        } catch (IOException | RuntimeException unreachable) {
            return Result.NO_ANSWER;
        }
    }

    private static String readLine(Socket socket, long endNanos) throws IOException {
        InputStream in = socket.getInputStream();
        StringBuilder line = new StringBuilder();
        while (line.length() <= MAX_LINE) {
            long left = TimeUnit.NANOSECONDS.toMillis(endNanos - System.nanoTime());
            if (left <= 0) return null;
            socket.setSoTimeout((int) left);
            int next = in.read();
            if (next < 0) return null;
            if (next == '\n') return line.toString();
            line.append((char) next);
        }
        return null;
    }
}
