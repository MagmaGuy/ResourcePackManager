package com.magmaguy.resourcepackmanager.http.gameport;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelPipeline;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * First handler of an accepted game-port connection. Decides from the first
 * bytes whether the peer speaks HTTP.
 *
 * <p>A Minecraft handshake starts with a length prefix followed by packet id
 * {@code 0x00}, and a legacy ping with {@code 0xFE}; neither can spell
 * {@code "GET "} or {@code "HEAD "}. Anything that is not one of those two
 * words is handed on unchanged and this handler removes itself, so game
 * traffic pays for one comparison of its first packet.</p>
 *
 * <p>An HTTP connection has every other handler removed and is answered
 * entirely here. File reads run on the service's own threads; the network
 * threads only write buffers that are already in memory.</p>
 *
 * <p>On a listener that uses the PROXY protocol the platform puts a PROXY-header
 * decoder on each connection: Velocity and Paper after this handler, BungeeCord
 * ahead of it. Either way this handler compares the bytes that follow the
 * header, passes the decoded header on to the platform, and tells the service
 * that the listener only accepts connections a front-end sends with a header.
 * A connection without one is left to the platform's decoder to refuse.</p>
 */
final class GamePortSniffer extends ChannelInboundHandlerAdapter {

    static final String NAME = "rspm-gameport";
    private static final byte[] GET = "GET ".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] HEAD = "HEAD ".getBytes(StandardCharsets.US_ASCII);
    private static final String HAPROXY_DECODER = "HAProxyMessageDecoder";
    private static final String HAPROXY_MESSAGE = "HAProxyMessage";
    /** The longest request head accepted, with its blank-line terminator. */
    private static final int REQUEST_CAPACITY = GamePortPackService.MAX_REQUEST_BYTES + 4;

    private final GamePortPackService service;
    /**
     * True once a PROXY-protocol decoder is known to come before this handler. Every connection
     * then arrives from the front-end's address, so the limit per address would hold every player
     * behind that front-end to one address's share.
     */
    private boolean behindProxyProtocol;
    /**
     * The client's address from the decoded PROXY header, which only the platform's decoder can
     * produce. Null without a header, or for one that names no client (UNKNOWN, LOCAL).
     */
    private InetAddress proxiedClient;
    /** The address and limit a request was admitted under, so it is released under the same. */
    private InetAddress limitedAddress;
    private boolean limitedPerAddress;
    private boolean positionChecked;
    private boolean http;
    private boolean answered;
    private boolean admitted;
    private ByteBuf pending;
    /** The HTTP request head collected so far, and how much of it was already searched for its end. */
    private ByteBuf request;
    private int scanned;
    private InetAddress remote;
    private ScheduledFuture<?> deadline;
    private ScheduledFuture<?> stallWatch;

    // Download state. Written on the I/O thread before a write, read on the event loop after it.
    private volatile FileChannel file;
    /** Set first thing by cleanUp; a file opened after it is closed by whoever opened it. */
    private volatile boolean closed;
    private volatile long lastProgressNanos;
    private GamePortPackService.PackEntry entry;
    private long sent;
    private long startedNanos;
    private boolean minecraftClient;
    private UUID playerId;
    private boolean recorded;

    /** The service's PROXY-protocol generation when this connection was accepted. */
    private final long acceptedIn;

    GamePortSniffer(GamePortPackService service, boolean behindProxyProtocol, long acceptedIn) {
        this.service = service;
        this.acceptedIn = acceptedIn;
        this.behindProxyProtocol = behindProxyProtocol;
        this.positionChecked = behindProxyProtocol;
    }

    @Override
    public void channelActive(ChannelHandlerContext ctx) {
        // The platform's initializer has run by now, so a PROXY-protocol decoder is in place if the listener has one.
        boolean beforeSelf = true;
        boolean decoder = false;
        for (Map.Entry<String, ChannelHandler> handler : ctx.pipeline()) {
            if (handler.getValue() == this) {
                beforeSelf = false;
            } else if (isProxyProtocolDecoder(handler.getValue())) {
                decoder = true;
                service.proxyProtocolSeen(ctx.channel().localAddress(), acceptedIn);
                if (beforeSelf) behindProxyProtocol = true;
                break;
            }
        }
        // A connection without one means the listener no longer requires the header, as after a
        // reload that switched the PROXY protocol off.
        if (!decoder) service.proxyProtocolNotSeen(ctx.channel().localAddress(), acceptedIn);
        ctx.fireChannelActive();
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) {
        if (http) {
            if (msg instanceof ByteBuf buffer) readHttp(ctx, buffer);
            else io.netty.util.ReferenceCountUtil.release(msg);
            return;
        }
        if (!(msg instanceof ByteBuf buffer)) {
            if (msg.getClass().getSimpleName().equals(HAPROXY_MESSAGE)) {
                // A decoded PROXY header: the platform needs it for the player's address, and the
                // bytes after it are the client's own.
                behindProxyProtocol = true;
                proxiedClient = sourceAddress(msg);
                service.proxyProtocolSeen(ctx.channel().localAddress(), acceptedIn);
            }
            ctx.fireChannelRead(msg);
            return;
        }
        if (!positionChecked) {
            positionChecked = true;
            String decoder = laterProxyProtocolDecoder(ctx);
            if (decoder != null) {
                // The PROXY header comes first on this listener. Step behind its decoder so the
                // first bytes this handler compares are the client's own.
                service.proxyProtocolSeen(ctx.channel().localAddress(), acceptedIn);
                ChannelPipeline pipeline = ctx.pipeline();
                pipeline.remove(this);
                pipeline.addAfter(decoder, NAME, new GamePortSniffer(service, true, acceptedIn));
                ctx.fireChannelRead(buffer);
                return;
            }
        }
        pending = pending == null ? buffer : Unpooled.wrappedBuffer(pending, buffer);
        int match = httpPrefix(pending);
        if (match == 0) return; // Still a possible prefix of GET/HEAD; wait for more bytes.
        if (match < 0 || service.isClosed()) {
            ByteBuf passed = pending;
            pending = null;
            ctx.pipeline().remove(this);
            ctx.fireChannelRead(passed);
            return;
        }
        ByteBuf first = pending;
        pending = null;
        takeOver(ctx);
        readHttp(ctx, first);
    }

    /** 1 when the bytes start an HTTP GET or HEAD, -1 when they cannot, 0 when more bytes are needed. */
    static int httpPrefix(ByteBuf buffer) {
        int get = prefix(buffer, GET);
        if (get > 0) return 1;
        int head = prefix(buffer, HEAD);
        if (head > 0) return 1;
        return get == 0 || head == 0 ? 0 : -1;
    }

    /** 1 when the bytes begin with {@code word}, -1 when they cannot, 0 when more bytes are needed. */
    static int prefix(ByteBuf buffer, byte[] word) {
        int available = buffer.readableBytes();
        int start = buffer.readerIndex();
        for (int index = 0; index < Math.min(available, word.length); index++) {
            if (buffer.getByte(start + index) != word[index]) return -1;
        }
        return available >= word.length ? 1 : 0;
    }

    private String laterProxyProtocolDecoder(ChannelHandlerContext ctx) {
        boolean afterSelf = false;
        for (Map.Entry<String, ChannelHandler> handler : ctx.pipeline()) {
            if (handler.getValue() == this) {
                afterSelf = true;
            } else if (afterSelf && isProxyProtocolDecoder(handler.getValue())) {
                return handler.getKey();
            }
        }
        return null;
    }

    /**
     * The client address a decoded PROXY header names, read by name like the decoder. The header
     * carries an IP literal, which is only parsed, never looked up; anything else gives null.
     */
    static InetAddress sourceAddress(Object message) {
        try {
            Object source = message.getClass().getMethod("sourceAddress").invoke(message);
            if (!(source instanceof String literal) || literal.isEmpty() || literal.length() > 45) return null;
            // Netty's own parser: null for anything that is not an address literal, never a lookup.
            byte[] bytes = io.netty.util.NetUtil.createByteArrayFromIpAddressString(literal);
            return bytes == null ? null : InetAddress.getByAddress(bytes);
        } catch (ReflectiveOperationException | RuntimeException | java.io.IOException | LinkageError unreadable) {
            return null;
        }
    }

    /** Netty's decoder, by name: the platform supplies the class and this module does not link against it. */
    private static boolean isProxyProtocolDecoder(ChannelHandler handler) {
        return handler.getClass().getSimpleName().equals(HAPROXY_DECODER);
    }

    private void takeOver(ChannelHandlerContext ctx) {
        http = true;
        removeOthers(ctx, this);
        SocketAddress address = ctx.channel().remoteAddress();
        remote = address instanceof InetSocketAddress inet ? inet.getAddress() : null;
        service.httpConnection(address);
        // Behind a decoder every connection comes from the front-end, so the client the header names
        // is the one limited. A header that names no client leaves only the overall limit.
        limitedAddress = behindProxyProtocol ? proxiedClient : remote;
        limitedPerAddress = !behindProxyProtocol || proxiedClient != null;
        admitted = service.admit(limitedAddress, limitedPerAddress);
        if (!admitted) {
            respond(ctx, 503, "Service Unavailable", "Retry-After: 5\r\n");
            return;
        }
        deadline = ctx.executor().schedule(() -> {
            if (!answered) respond(ctx, 408, "Request Timeout", "");
        }, GamePortPackService.REQUEST_DEADLINE_MILLIS, TimeUnit.MILLISECONDS);
    }

    /** Takes a connection that is not Minecraft's away from Minecraft. */
    static void removeOthers(ChannelHandlerContext ctx, ChannelHandler kept) {
        ChannelPipeline pipeline = ctx.pipeline();
        for (String name : new ArrayList<>(pipeline.names())) {
            ChannelHandler handler = pipeline.get(name);
            if (handler == null || handler == kept) continue;
            try {
                pipeline.remove(handler);
            } catch (RuntimeException alreadyGone) {
                // Another handler removed it while reacting to an earlier removal.
            }
        }
    }

    /**
     * Collects the request head into one buffer of at most {@link GamePortPackService#MAX_REQUEST_BYTES} plus its
     * terminator. Bytes past that are never kept, and each read scans only what it added (and the three bytes
     * before it, where a terminator may have started), so a request sent a byte at a time costs no more than one
     * sent whole.
     */
    private void readHttp(ChannelHandlerContext ctx, ByteBuf buffer) {
        if (answered) {
            buffer.release();
            return;
        }
        try {
            if (request == null) {
                request = Unpooled.buffer(Math.min(512, REQUEST_CAPACITY), REQUEST_CAPACITY);
            }
            request.writeBytes(buffer, buffer.readerIndex(),
                    Math.min(buffer.readableBytes(), REQUEST_CAPACITY - request.writerIndex()));
        } finally {
            buffer.release();
        }
        int end = headerEnd(request, Math.max(0, scanned - 3));
        if (end < 0) {
            scanned = request.writerIndex();
            if (scanned >= REQUEST_CAPACITY) respond(ctx, 431, "Request Header Fields Too Large", "");
            return;
        }
        if (end > GamePortPackService.MAX_REQUEST_BYTES) {
            respond(ctx, 431, "Request Header Fields Too Large", "");
            return;
        }
        String head = request.toString(0, end, StandardCharsets.ISO_8859_1);
        releasePending();
        handle(ctx, head);
    }

    private static int headerEnd(ByteBuf buffer, int from) {
        int start = buffer.readerIndex();
        int limit = buffer.writerIndex() - 3;
        for (int index = start + from; index < limit; index++) {
            if (buffer.getByte(index) == '\r' && buffer.getByte(index + 1) == '\n'
                    && buffer.getByte(index + 2) == '\r' && buffer.getByte(index + 3) == '\n') {
                return index - start;
            }
        }
        return -1;
    }

    private void handle(ChannelHandlerContext ctx, String head) {
        String[] lines = head.split("\r\n");
        String[] request = lines[0].split(" ");
        if (request.length != 3 || !request[2].startsWith("HTTP/1.")) {
            respond(ctx, 400, "Bad Request", "");
            return;
        }
        boolean headOnly = request[0].equals("HEAD");
        String target = request[1];
        int query = target.indexOf('?');
        String path = query < 0 ? target : target.substring(0, query);

        if (path.startsWith(GamePortPackService.VERIFY_PREFIX)) {
            String nonce = path.substring(GamePortPackService.VERIFY_PREFIX.length());
            if (isNonce(nonce) && service.observeNonce(nonce)) {
                respond(ctx, 200, "OK", "Content-Type: text/plain\r\nCache-Control: no-store\r\n");
            } else {
                service.countNotFound();
                respond(ctx, 404, "Not Found", "");
            }
            return;
        }

        String sha1 = packSha1(path);
        GamePortPackService.PackEntry found = sha1 == null ? null : service.lookup(sha1);
        if (found == null) {
            service.countNotFound();
            respond(ctx, 404, "Not Found", "");
            return;
        }
        for (int index = 1; index < lines.length; index++) {
            String line = lines[index];
            int colon = line.indexOf(':');
            if (colon <= 0) continue;
            String name = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
            String value = line.substring(colon + 1).trim();
            if (name.equals("user-agent")) minecraftClient = value.startsWith("Minecraft Java/");
        }
        // Only a token this server issued names the player; a client's own UUID header is a claim anyone can make.
        playerId = query < 0 ? null : service.playerForDelivery(deliveryToken(target.substring(query + 1)));
        String headers = "Content-Type: application/zip\r\n"
                + "Content-Length: " + found.size() + "\r\n"
                + "ETag: \"sha1-" + found.sha1() + "\"\r\n"
                + "Cache-Control: public, max-age=86400, immutable\r\n"
                + "X-Content-Type-Options: nosniff\r\n";
        if (headOnly) {
            respondRaw(ctx, 200, "OK", headers);
            return;
        }
        entry = found;
        answered = true;
        cancel(deadline);
        startedNanos = System.nanoTime();
        lastProgressNanos = startedNanos;
        service.transferStarted(playerId);
        ctx.write(Unpooled.copiedBuffer(statusLine(200, "OK") + headers + "Connection: close\r\n\r\n",
                StandardCharsets.ISO_8859_1));
        stallWatch = ctx.executor().scheduleAtFixedRate(() -> {
            if (System.nanoTime() - lastProgressNanos > GamePortPackService.STALL_MILLIS * 1_000_000L) {
                ctx.close();
            }
        }, 10, 10, TimeUnit.SECONDS);
        pump(ctx);
    }

    /** Reads the next chunk off the network threads and writes it; the write's completion asks for the next. */
    private void pump(ChannelHandlerContext ctx) {
        try {
            service.io().execute(() -> {
                // The connection may have ended while this task waited; cleanUp has then run already.
                if (closed) return;
                try {
                    FileChannel channel = file;
                    if (channel == null) {
                        channel = service.openPack(entry.file());
                        file = channel;
                        // cleanUp sets closed before it takes the file, so one of the two always closes it.
                        if (closed) {
                            file = null;
                            service.closePack(channel);
                            return;
                        }
                        if (channel.size() != entry.size()) throw new IOException("pack replaced");
                    }
                    int length = (int) Math.min(GamePortPackService.CHUNK_BYTES, entry.size() - sent);
                    if (length <= 0) {
                        ctx.close();
                        return;
                    }
                    ByteBuffer chunk = ByteBuffer.allocate(length);
                    long position = sent;
                    while (chunk.hasRemaining()) {
                        int read = channel.read(chunk, position + chunk.position());
                        if (read < 0) throw new IOException("pack ended early");
                    }
                    chunk.flip();
                    ctx.writeAndFlush(Unpooled.wrappedBuffer(chunk)).addListener(result -> {
                        if (!result.isSuccess()) {
                            ctx.close();
                            return;
                        }
                        sent += length;
                        lastProgressNanos = System.nanoTime();
                        service.transferProgress(playerId);
                        if (sent < entry.size()) pump(ctx);
                        else ctx.close();
                    });
                } catch (IOException | RuntimeException failure) {
                    ctx.close();
                }
            });
        } catch (RejectedExecutionException overloaded) {
            ctx.close();
        }
    }

    private static String packSha1(String path) {
        if (!path.startsWith(GamePortPackService.PACK_PREFIX) || !path.endsWith(".zip")) return null;
        String name = path.substring(GamePortPackService.PACK_PREFIX.length(), path.length() - 4);
        // Hex is hex in either case; a hash written in capitals names the same pack.
        return name.length() == 40 ? GamePortPackService.normalizeSha1(name) : null;
    }

    static boolean isNonce(String nonce) {
        if (nonce.length() < 16 || nonce.length() > 64) return false;
        for (int index = 0; index < nonce.length(); index++) {
            char c = nonce.charAt(index);
            if ((c < '0' || c > '9') && (c < 'a' || c > 'z')) return false;
        }
        return true;
    }

    private static String deliveryToken(String query) {
        String prefix = GamePortPackService.DELIVERY_PARAMETER + "=";
        for (String part : query.split("&")) {
            if (part.startsWith(prefix)) {
                String token = part.substring(prefix.length());
                return isNonce(token) ? token : null;
            }
        }
        return null;
    }

    private static String statusLine(int status, String reason) {
        return "HTTP/1.1 " + status + " " + reason + "\r\n";
    }

    private void respond(ChannelHandlerContext ctx, int status, String reason, String headers) {
        respondRaw(ctx, status, reason, headers + "Content-Length: 0\r\n");
    }

    private void respondRaw(ChannelHandlerContext ctx, int status, String reason, String headers) {
        if (answered) return;
        answered = true;
        cancel(deadline);
        releasePending();
        ctx.writeAndFlush(Unpooled.copiedBuffer(statusLine(status, reason) + headers + "Connection: close\r\n\r\n",
                StandardCharsets.ISO_8859_1)).addListener(ChannelFutureListener.CLOSE);
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) {
        cleanUp();
        if (!http) ctx.fireChannelInactive();
    }

    @Override
    public void handlerRemoved(ChannelHandlerContext ctx) {
        if (!http) releasePending();
        else if (!ctx.channel().isActive()) cleanUp();
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        if (http) ctx.close();
        else ctx.fireExceptionCaught(cause);
    }

    private void cleanUp() {
        closed = true;
        cancel(deadline);
        cancel(stallWatch);
        releasePending();
        FileChannel channel = file;
        file = null;
        service.closePack(channel);
        if (entry != null && !recorded) {
            recorded = true;
            service.transferFinished(new GamePortPackService.Transfer(entry.sha1(), sent, entry.size(),
                    sent == entry.size(), (System.nanoTime() - startedNanos) / 1_000_000L,
                    minecraftClient, playerId, System.currentTimeMillis()));
        }
        if (admitted) {
            admitted = false;
            service.release(limitedAddress, limitedPerAddress);
        }
    }

    private void releasePending() {
        if (pending != null) {
            pending.release();
            pending = null;
        }
        if (request != null) {
            request.release();
            request = null;
        }
    }

    private static void cancel(ScheduledFuture<?> task) {
        if (task != null) task.cancel(false);
    }
}
