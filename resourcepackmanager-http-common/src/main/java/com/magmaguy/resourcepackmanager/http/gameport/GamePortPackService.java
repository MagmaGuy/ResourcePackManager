package com.magmaguy.resourcepackmanager.http.gameport;

import io.netty.channel.ChannelHandler;

import java.io.File;
import java.net.InetAddress;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Serves Java resource packs over HTTP on the port the Minecraft server (or
 * proxy) already listens on, so no second port has to be opened.
 *
 * <p>A {@link GamePortSniffer} sits at the head of every accepted connection.
 * A connection whose first bytes are an HTTP {@code GET} or {@code HEAD} is
 * taken over and answered here; every other connection passes through
 * untouched after its first packet.</p>
 *
 * <p>The only things reachable this way are:</p>
 * <ul>
 *   <li>{@code /rspm-pack/<sha1>.zip} for a pack that is currently published,
 *       addressed by its SHA-1 so a client always gets the bytes whose hash
 *       the server sent it;</li>
 *   <li>{@code /rspm-pack/verify-<nonce>} for a reachability check this
 *       server started itself.</li>
 * </ul>
 * <p>Bedrock artifacts, plugin updates and every administrative route stay on
 * the backend HTTP server and are never served here.</p>
 */
public final class GamePortPackService implements AutoCloseable {

    public static final String PACK_PREFIX = "/rspm-pack/";
    public static final String VERIFY_PREFIX = PACK_PREFIX + "verify-";

    /** Concurrent HTTP connections across all clients: a whole network can be sent a new pack at once. */
    static final int MAX_CONNECTIONS = 256;
    /** Concurrent HTTP connections from one address. */
    static final int MAX_CONNECTIONS_PER_ADDRESS = 6;
    static final int MAX_REQUEST_BYTES = 8 * 1024;
    static final long REQUEST_DEADLINE_MILLIS = 10_000L;
    /** A download that moves no bytes for this long is closed. */
    static final long STALL_MILLIS = 45_000L;
    static final int CHUNK_BYTES = 128 * 1024;
    private static final int IO_THREADS = 4;
    private static final int RECENT_TRANSFERS = 24;
    private static final AtomicInteger THREAD_INDEX = new AtomicInteger();
    /** Players with a pack URL from this server outstanding; more than any server has online at once. */
    static final int MAX_DELIVERIES = 4096;
    public static final String DELIVERY_PARAMETER = "rspm-delivery";
    private static final java.security.SecureRandom RANDOM = new java.security.SecureRandom();
    private static final char[] TOKEN_ALPHABET = "abcdefghijklmnopqrstuvwxyz0123456789".toCharArray();

    private static final class Delivery {
        final String token;
        volatile boolean lastAborted;

        Delivery(String token) {
            this.token = token;
        }
    }

    /** A published pack. The file is served only while it still has this size and timestamp. */
    public record PackEntry(String sha1, File file, long size, long lastModifiedMillis) {
    }

    /** One finished pack download, complete or not. */
    public record Transfer(String sha1, long bytesSent, long size, boolean complete, long millis,
                           boolean minecraftClient, UUID playerId, long finishedAtMillis) {
    }

    /** Counters for {@code /rspm status}. */
    public record Stats(long connections, long completed, long aborted, long notFound, long refused,
                        long verifications, int active, List<Transfer> recent) {
    }

    private final Map<String, PackEntry> packs = new ConcurrentHashMap<>();
    private final Map<InetAddress, AtomicInteger> perAddress = new ConcurrentHashMap<>();
    /**
     * Local addresses (interface and port) whose connections went through a PROXY-protocol decoder.
     * Kept per address, not per port, so two listeners on one port with different settings do not
     * undo each other.
     */
    private final Set<java.net.InetSocketAddress> proxyProtocolAddresses = ConcurrentHashMap.newKeySet();
    private final Map<UUID, AtomicLong> activeByPlayer = new ConcurrentHashMap<>();
    /** By player, oldest first; guards {@link #playersByToken} too. */
    private final java.util.LinkedHashMap<UUID, Delivery> deliveries = new java.util.LinkedHashMap<>();
    private final Map<String, UUID> playersByToken = new java.util.HashMap<>();
    private final AtomicInteger active = new AtomicInteger();
    private final AtomicLong connections = new AtomicLong();
    private final AtomicLong completed = new AtomicLong();
    private final AtomicLong aborted = new AtomicLong();
    private final AtomicLong notFound = new AtomicLong();
    private final AtomicLong refused = new AtomicLong();
    private final AtomicLong verifications = new AtomicLong();
    private volatile java.util.function.Consumer<java.net.SocketAddress> httpConnectionListener;
    private final ArrayDeque<Transfer> recent = new ArrayDeque<>();
    private final ExecutorService io;
    private final Predicate<String> nonceObserver;
    private volatile Consumer<Transfer> transferListener;
    private volatile boolean closed;

    /**
     * @param nonceObserver told the nonce of every verification request; returns
     *                      whether that nonce belongs to a check in progress
     */
    public GamePortPackService(Predicate<String> nonceObserver) {
        this.nonceObserver = nonceObserver == null ? nonce -> false : nonceObserver;
        this.io = new ThreadPoolExecutor(IO_THREADS, IO_THREADS, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(MAX_CONNECTIONS * 2),
                runnable -> {
                    Thread thread = new Thread(runnable, "RSPM-gameport-io-" + THREAD_INDEX.incrementAndGet());
                    thread.setDaemon(true);
                    return thread;
                },
                new ThreadPoolExecutor.AbortPolicy());
    }

    /**
     * Whether a connection accepted on this local port went through a PROXY-protocol decoder. Such
     * a listener only accepts connections that start with a PROXY header, which a front-end in
     * front of it adds; a request sent to it directly is refused by the platform's decoder.
     */
    public boolean proxyProtocolSeenOn(int port) {
        for (java.net.InetSocketAddress address : proxyProtocolAddresses) {
            if (address.getPort() == port) return true;
        }
        return false;
    }

    /** Told by a sniffer whose connection has a PROXY-protocol decoder. */
    synchronized void proxyProtocolSeen(java.net.SocketAddress local, long acceptedIn) {
        // A connection accepted before a reload says nothing about the listener's new settings.
        if (acceptedIn != proxyProtocolGeneration) return;
        if (local instanceof java.net.InetSocketAddress inet && proxyProtocolAddresses.size() < 64) {
            proxyProtocolAddresses.add(inet);
        }
    }

    /** Raised by {@link #forgetProxyProtocolSeen()}; connections accepted before it no longer count. */
    private long proxyProtocolGeneration;

    /** Forgets every listener seen requiring the header, after the platform reloaded its settings. */
    public synchronized void forgetProxyProtocolSeen() {
        proxyProtocolAddresses.clear();
        proxyProtocolGeneration++;
    }

    synchronized long proxyProtocolGeneration() {
        return proxyProtocolGeneration;
    }

    /** Told by a sniffer whose connection has no PROXY-protocol decoder. */
    synchronized void proxyProtocolNotSeen(java.net.SocketAddress local, long acceptedIn) {
        if (acceptedIn != proxyProtocolGeneration) return;
        if (local instanceof java.net.InetSocketAddress inet) proxyProtocolAddresses.remove(inet);
    }

    /** A new handler for one accepted connection. */
    public ChannelHandler newSniffer() {
        return new GamePortSniffer(this, false, proxyProtocolGeneration());
    }

    /** Publishes a pack under its SHA-1. Replaces an earlier entry for the same hash. */
    public void publish(String sha1, File file) {
        String key = normalizeSha1(sha1);
        if (key == null || file == null || !file.isFile()) return;
        packs.put(key, new PackEntry(key, file, file.length(), file.lastModified()));
    }

    /** Withdraws every pack whose hash is not in {@code keep}. */
    public void retainOnly(Set<String> keep) {
        packs.keySet().removeIf(sha1 -> keep == null || !keep.contains(sha1));
    }

    /**
     * The value this server puts in a pack URL it sends one player. A download is attributed to a player only
     * through it: what a client says about itself (its UUID header) is not used, so a stranger can neither add
     * entries here nor move another player's delivery along.
     *
     * @return the player's token, the same one until {@link #forgetDelivery} or eviction
     */
    public String deliveryFor(UUID player) {
        synchronized (deliveries) {
            Delivery delivery = deliveries.get(player);
            if (delivery != null) return delivery.token;
            delivery = new Delivery(newToken());
            deliveries.put(player, delivery);
            playersByToken.put(delivery.token, player);
            // Players leave through forgetDelivery; this only keeps a missed quit from growing the map.
            while (deliveries.size() > MAX_DELIVERIES) {
                Map.Entry<UUID, Delivery> eldest = deliveries.entrySet().iterator().next();
                playersByToken.remove(eldest.getValue().token);
                deliveries.remove(eldest.getKey());
            }
            return delivery.token;
        }
    }

    public void forgetDelivery(UUID player) {
        synchronized (deliveries) {
            Delivery delivery = deliveries.remove(player);
            if (delivery != null) playersByToken.remove(delivery.token);
        }
    }

    /** {@code url} with a delivery token added as a query parameter. */
    public static String withDelivery(String url, String token) {
        return url + (url.indexOf('?') < 0 ? "?" : "&") + DELIVERY_PARAMETER + "=" + token;
    }

    int deliveryCount() {
        synchronized (deliveries) {
            return deliveries.size();
        }
    }

    /** Whether the latest download sent with this player's token ended incomplete. */
    public boolean lastTransferAborted(UUID player) {
        synchronized (deliveries) {
            Delivery delivery = player == null ? null : deliveries.get(player);
            return delivery != null && delivery.lastAborted;
        }
    }

    /** The player a token was issued to, or null. */
    UUID playerForDelivery(String token) {
        if (token == null) return null;
        synchronized (deliveries) {
            return playersByToken.get(token);
        }
    }

    private static String newToken() {
        char[] value = new char[32];
        for (int index = 0; index < value.length; index++) {
            value[index] = TOKEN_ALPHABET[RANDOM.nextInt(TOKEN_ALPHABET.length)];
        }
        return new String(value);
    }

    private final AtomicInteger openFiles = new AtomicInteger();

    /** Pack files currently held open by downloads. */
    int openFiles() {
        return openFiles.get();
    }

    java.nio.channels.FileChannel openPack(File file) throws java.io.IOException {
        java.nio.channels.FileChannel channel = java.nio.channels.FileChannel.open(file.toPath(),
                java.nio.file.StandardOpenOption.READ);
        openFiles.incrementAndGet();
        return channel;
    }

    /** Closes a channel from {@link #openPack}. Safe to call more than once, from any thread. */
    void closePack(java.nio.channels.FileChannel channel) {
        if (channel == null) return;
        synchronized (channel) {
            if (!channel.isOpen()) return;
            try {
                channel.close();
            } catch (java.io.IOException ignored) {
                // Nothing to recover: the download is over either way.
            }
            openFiles.decrementAndGet();
        }
    }

    /** Whether the hash is published and its file is still the one published, so it can be served. */
    public boolean isPublished(String sha1) {
        String key = normalizeSha1(sha1);
        return key != null && lookup(key) != null;
    }

    public void setTransferListener(Consumer<Transfer> listener) {
        this.transferListener = listener;
    }

    /** Whether a download by this player has moved bytes within {@code withinMillis}. */
    public boolean isProgressing(UUID playerId, long withinMillis) {
        AtomicLong last = playerId == null ? null : activeByPlayer.get(playerId);
        return last != null && System.currentTimeMillis() - last.get() <= withinMillis;
    }

    public Stats stats() {
        List<Transfer> copy;
        synchronized (recent) {
            copy = new ArrayList<>(recent);
        }
        return new Stats(connections.get(), completed.get(), aborted.get(), notFound.get(), refused.get(),
                verifications.get(), active.get(), copy);
    }

    @Override
    public void close() {
        closed = true;
        packs.clear();
        io.shutdownNow();
    }

    // ------------------------------------------------------------------
    // Used by GamePortSniffer
    // ------------------------------------------------------------------

    boolean isClosed() {
        return closed;
    }

    ExecutorService io() {
        return io;
    }

    /** The current entry for a hash, or null when it is unknown or its file was replaced. */
    PackEntry lookup(String sha1) {
        PackEntry entry = packs.get(sha1);
        if (entry == null) return null;
        File file = entry.file();
        if (!file.isFile() || file.length() != entry.size() || file.lastModified() != entry.lastModifiedMillis()) {
            return null;
        }
        return entry;
    }

    /**
     * Sets a listener told the remote address of every connection that turned out to carry a web
     * request. A platform that counts connections per address against a login limit uses it to
     * take web requests back out of that count. Called on the connection's event loop.
     */
    public void setHttpConnectionListener(java.util.function.Consumer<java.net.SocketAddress> listener) {
        this.httpConnectionListener = listener;
    }

    void httpConnection(java.net.SocketAddress remote) {
        java.util.function.Consumer<java.net.SocketAddress> listener = httpConnectionListener;
        if (listener == null || remote == null) return;
        try {
            listener.accept(remote);
        } catch (RuntimeException ignored) {
            // Bookkeeping for the platform only; the request is served either way.
        }
    }

    boolean observeNonce(String nonce) {
        boolean known = nonceObserver.test(nonce);
        if (known) verifications.incrementAndGet();
        return known;
    }

    /** Admits one HTTP connection, or refuses it when a limit is reached. */
    boolean admit(InetAddress address, boolean perAddressLimit) {
        connections.incrementAndGet();
        if (closed || active.incrementAndGet() > MAX_CONNECTIONS) {
            if (!closed) active.decrementAndGet();
            refused.incrementAndGet();
            return false;
        }
        if (perAddressLimit && address != null) {
            AtomicInteger count = perAddress.computeIfAbsent(address, ignored -> new AtomicInteger());
            if (count.incrementAndGet() > MAX_CONNECTIONS_PER_ADDRESS) {
                count.decrementAndGet();
                active.decrementAndGet();
                refused.incrementAndGet();
                return false;
            }
        }
        return true;
    }

    /** How many client addresses hold a per-address count right now. */
    int addressesLimited() {
        return perAddress.size();
    }

    void release(InetAddress address, boolean perAddressLimit) {
        active.decrementAndGet();
        if (perAddressLimit && address != null) {
            perAddress.computeIfPresent(address, (ignored, count) -> count.decrementAndGet() <= 0 ? null : count);
        }
    }

    void countNotFound() {
        notFound.incrementAndGet();
    }

    void transferStarted(UUID playerId) {
        if (playerId != null) activeByPlayer.put(playerId, new AtomicLong(System.currentTimeMillis()));
    }

    void transferProgress(UUID playerId) {
        AtomicLong last = playerId == null ? null : activeByPlayer.get(playerId);
        if (last != null) last.set(System.currentTimeMillis());
    }

    void transferFinished(Transfer transfer) {
        if (transfer.playerId() != null) {
            activeByPlayer.remove(transfer.playerId());
            synchronized (deliveries) {
                Delivery delivery = deliveries.get(transfer.playerId());
                if (delivery != null) delivery.lastAborted = !transfer.complete();
            }
        }
        (transfer.complete() ? completed : aborted).incrementAndGet();
        synchronized (recent) {
            if (recent.size() >= RECENT_TRANSFERS) recent.removeFirst();
            recent.addLast(transfer);
        }
        Consumer<Transfer> listener = transferListener;
        if (listener != null) {
            try {
                listener.accept(transfer);
            } catch (RuntimeException ignored) {
                // Diagnostics must never affect a connection.
            }
        }
    }

    /** Lower-case 40-character hex, or null. */
    public static String normalizeSha1(String value) {
        if (value == null) return null;
        String sha1 = value.trim().toLowerCase(Locale.ROOT);
        if (sha1.length() != 40) return null;
        for (int index = 0; index < sha1.length(); index++) {
            char c = sha1.charAt(index);
            if ((c < '0' || c > '9') && (c < 'a' || c > 'f')) return null;
        }
        return sha1;
    }

    /** The request path of a published pack. Always lower-case, whatever case the hash came in. */
    public static String packPath(String sha1) {
        String normalized = normalizeSha1(sha1);
        return PACK_PREFIX + (normalized == null ? sha1 : normalized) + ".zip";
    }
}
