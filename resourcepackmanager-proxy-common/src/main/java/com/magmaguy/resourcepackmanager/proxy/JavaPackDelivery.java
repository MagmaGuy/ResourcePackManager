package com.magmaguy.resourcepackmanager.proxy;

import com.magmaguy.resourcepackmanager.http.MagmaguyRspClient;
import com.magmaguy.resourcepackmanager.http.delivery.BackendAddressMessage;
import com.magmaguy.resourcepackmanager.http.delivery.HostPort;
import com.magmaguy.resourcepackmanager.http.delivery.PlayerHostRoutes;
import com.magmaguy.resourcepackmanager.http.delivery.ProxyRouteMessage;
import com.magmaguy.resourcepackmanager.http.delivery.RouteVerifier;
import com.magmaguy.resourcepackmanager.http.gameport.GamePortPackService;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

/**
 * Java resource pack delivery at the proxy.
 *
 * <p>On a network only the proxy's port is public. Each backend still builds
 * and sends its own Java pack, but a player can only download it from an
 * address they can reach, so the proxy keeps a copy of every backend's current
 * pack and serves it on the port players already connect to. Backends stay
 * private: the proxy fetches {@code /rspm.zip} from each backend's HTTP server
 * over the same internal link it already uses for the Bedrock artifacts.</p>
 *
 * <p>The backend remains the only sender. For each player the proxy tells the
 * backend, in a signed {@link ProxyRouteMessage}, which SHA-1 it holds for that
 * backend and at which addresses. The backend uses the offer only when the
 * SHA-1 equals its current pack, so there is one send per backend per pack,
 * always with the backend's own hash, whichever server the player moves
 * to.</p>
 */
public final class JavaPackDelivery {

    /** Largest pack copied from a backend. Matches the size Minecraft clients accept. */
    static final long MAX_PACK_BYTES = 250L * 1024L * 1024L;
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration HEADERS_TIMEOUT = Duration.ofSeconds(10);
    private static final long MAX_BACKOFF_MILLIS = 60_000L;
    private static final long PRIMARY_RECHECK_MILLIS = 15L * 60L * 1000L;
    private static final long PRIMARY_RETRY_MILLIS = 2L * 60L * 1000L;
    /** How long a confirmed port stays offered while it cannot be checked again. */
    private static final long PRIMARY_TRUST_MILLIS = 6L * 60L * 60L * 1000L;
    private static final long MAX_FETCH_MILLIS = 10L * 60L * 1000L;
    private static final String PACK_ROUTE = "/rspm.zip";
    static final String PROXY_PROTOCOL_DETAIL = "not checked directly: this proxy's port only accepts connections"
            + " through a front-end that adds the PROXY header";

    /** The proxy's copy of one backend's pack and how the last fetch went. */
    public record BackendPack(String backend, String sha1, long size, long fetchedAtMillis, String lastOutcome,
                              long lastOutcomeAtMillis) {
    }

    /** State for {@code /rspm status}. */
    public record Snapshot(boolean enabled, boolean listenerHooked, int listenerPort, String hookFailure,
                           String publicBase, RouteVerifier.Result publicCheck, List<BackendPack> packs,
                           GamePortPackService.Stats transfers, List<PlayerHostRoutes.Entry> addresses,
                           long offersSent, boolean proxyProtocol) {
    }

    private static final class BackendState {
        /** The backend's name as the platform lists it, for the listener told about its offers. */
        volatile String name;
        volatile String sha1;
        volatile File file;
        volatile long size;
        volatile long fetchedAtMillis;
        volatile String lastOutcome = "not fetched yet";
        volatile long lastOutcomeAtMillis;
        int failures;
        long nextAttemptMillis;
        File previousFile;
    }

    private final ProxyLogger logger;
    private final ProxySchedulerAdapter scheduler;
    private final BackendListProvider backendList;
    private final IntSupplier networkHttpOffset;
    private final Supplier<List<MagmaguyRspClient.BedrockEndpoint>> announcedEndpoints;
    private final File storeDir;
    private final String networkKey;
    private final IntSupplier listenerPort;
    private final boolean enabled;
    private final RouteVerifier verifier = new RouteVerifier();
    private final GamePortPackService service = new GamePortPackService(verifier::observe);
    private final ExecutorService io;
    private final PlayerHostRoutes hostRoutes;
    private final boolean outsideChecks;
    private final String configuredBase;
    private final HttpClient http;
    private final Map<String, BackendState> backends = new ConcurrentHashMap<>();
    private final AtomicBoolean polling = new AtomicBoolean();
    private final Set<String> announcedDownloads = ConcurrentHashMap.newKeySet();
    private final Set<String> reportedAddresses = ConcurrentHashMap.newKeySet();
    private volatile Consumer<String> onBackendPackChanged = backend -> { };
    private volatile Consumer<HostPort> onAddressChecked = address -> { };
    private volatile java.util.function.BooleanSupplier proxyProtocolSetting = () -> false;
    /** Whether the last pass over the proxy's own port found it a PROXY-protocol listener. */
    private volatile boolean portBehindFrontEnd;
    private volatile boolean listenerHooked;
    private volatile String hookFailure;
    private volatile String publicBase;
    private volatile RouteVerifier.Result publicCheck;
    private volatile long nextPublicCheckMillis;
    private volatile MagmaguyRspClient hoster;
    private volatile long offersSent;
    private volatile InputStream inFlight;
    private final java.util.concurrent.ScheduledExecutorService watchdog =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(runnable, "RSPM-java-delivery-watchdog");
                thread.setDaemon(true);
                return thread;
            });
    private ProxySchedulerAdapter.Cancellable pollTask;
    /** Longest one pack copy may take before its download is closed. */
    volatile long maxFetchMillis = MAX_FETCH_MILLIS;
    /** Finds this proxy's public IP for the check of its own port; the tests give their own. */
    volatile Supplier<Optional<String>> publicIpSource = this::detectPublicIp;
    /** Fetches a URL from outside for the check of this proxy's own port; the tests give their own. */
    volatile RouteVerifier.OutsideProbe publicPortProbe = this::probeFromOutside;

    /**
     * @param sync         supplies the backend HTTP ports learned from announcements
     * @param listenerPort the port players connect to on this proxy
     */
    public JavaPackDelivery(ProxyLogger logger, ProxySchedulerAdapter scheduler, BackendListProvider backendList,
                            NetworkSync sync, File workingDir, String networkKey, IntSupplier listenerPort,
                            Supplier<? extends java.util.Collection<java.net.InetSocketAddress>> boundListeners,
                            boolean enabled) {
        this(logger, scheduler, backendList, sync::networkHttpOffset, sync::announcedEndpoints, workingDir,
                networkKey, listenerPort, boundListeners, enabled, sync.config());
    }

    JavaPackDelivery(ProxyLogger logger, ProxySchedulerAdapter scheduler, BackendListProvider backendList,
                     IntSupplier networkHttpOffset,
                     Supplier<List<MagmaguyRspClient.BedrockEndpoint>> announcedEndpoints,
                     File workingDir, String networkKey, IntSupplier listenerPort,
                     Supplier<? extends java.util.Collection<java.net.InetSocketAddress>> boundListeners,
                     boolean enabled, RspmProxyConfig config) {
        this.logger = logger;
        this.scheduler = scheduler;
        this.backendList = backendList;
        this.networkHttpOffset = networkHttpOffset;
        this.announcedEndpoints = announcedEndpoints;
        this.storeDir = new File(workingDir, "java-packs");
        this.networkKey = networkKey;
        this.listenerPort = listenerPort;
        this.enabled = enabled;
        this.outsideChecks = config.outsideChecks();
        this.configuredBase = outsideChecks || config.javaPackAddress() == null
                ? null : config.javaPackAddress().httpBase();
        ThreadPoolExecutor pool = new ThreadPoolExecutor(2, 2, 30L, TimeUnit.SECONDS, new LinkedBlockingQueue<>(64),
                runnable -> {
                    Thread thread = new Thread(runnable, "RSPM-java-delivery");
                    thread.setDaemon(true);
                    return thread;
                });
        pool.allowCoreThreadTimeOut(true);
        this.io = pool;
        // A player's address is checked against the sockets this proxy really listens on, and
        // otherwise only against the one public address the proxy confirmed for itself.
        this.hostRoutes = new PlayerHostRoutes(verifier, io, outsideChecks ? this::probeFromOutside : null,
                new com.magmaguy.resourcepackmanager.http.delivery.LocalListeners(boundListeners),
                this::confirmedAuthorities);
        // On a PROXY-protocol listener a player's address is confirmed only through its front-end.
        this.hostRoutes.setProxyProtocolListener(this::proxyProtocol);
        // A reload can leave the port without pack hosting for a moment; checks wait it out.
        this.hostRoutes.setPortServed(() -> enabled() && listenerHooked);
        this.hostRoutes.setOnChecked(entry -> {
            // Said once per address: why players who typed it are not served on it.
            if (outsideChecks && entry.trust() == PlayerHostRoutes.Trust.UNTRUSTED && reportedAddresses.size() < 64
                    && reportedAddresses.add(entry.address().authority())) {
                logger.info("Java packs are not offered on " + entry.address().authority()
                        + ", an address a player connected to: " + entry.detail() + ".");
            }
            onAddressChecked.accept(entry.address());
        });
        // One line per pack, the first time a player's client gets all of it from this proxy:
        // the confirmation an admin looks for, without a line per player.
        this.service.setTransferListener(transfer -> {
            if (transfer.complete() && transfer.minecraftClient() && announcedDownloads.add(transfer.sha1())) {
                logger.info("A player downloaded a Java pack from this proxy's port (sha1 "
                        + transfer.sha1().substring(0, 8) + ", " + (transfer.size() / 1024) + " KiB).");
            }
        });
        this.http = HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT)
                .followRedirects(HttpClient.Redirect.NEVER).build();
    }

    public boolean enabled() {
        return enabled && networkKey != null && !networkKey.isBlank();
    }

    /** The service the platform attaches to its listener. */
    public GamePortPackService service() {
        return service;
    }

    /** Told by the platform once connections on its listener reach {@link #service()}. */
    public void listenerHooked(boolean hooked, String failure) {
        this.listenerHooked = hooked;
        this.hookFailure = failure;
        if (!hooked) {
            // A join-address check running now may have reached the port without pack hosting.
            hostRoutes.portUnserved(failure != null);
            if (failure != null) {
                logger.warn("Java resource packs cannot be served on the proxy's port: " + failure
                        + ". Backends keep using their own delivery routes.");
            }
            return;
        }
        // Set before, so a check that ends now either sees the port served or is in this round.
        hostRoutes.portServedAgain();
    }

    /**
     * Called with a backend name whenever what the proxy offers that backend's players changes:
     * its copy of the backend's pack, or the address on the proxy's own port every player can be
     * given. The platform sends a new offer to each player on that backend.
     */
    public void setOnBackendPackChanged(Consumer<String> listener) {
        this.onBackendPackChanged = listener == null ? backend -> { } : listener;
    }

    /**
     * Tells this proxy how to read whether its listener uses the PROXY protocol (Velocity's
     * {@code haproxy-protocol}, BungeeCord's {@code proxy_protocol}). Read again before each check,
     * so a reloaded setting counts. A listener whose connections show a PROXY-header decoder counts
     * as one too, for a platform whose setting cannot be read.
     */
    public void setProxyProtocolListener(java.util.function.BooleanSupplier listener) {
        this.proxyProtocolSetting = listener == null ? () -> false : listener;
    }

    /**
     * Whether the proxy's port only accepts connections that a front-end sends with a PROXY header.
     * A request sent to that port directly, as the outside check of the port would be, is refused by
     * the platform's decoder, so such a check can never pass.
     */
    boolean proxyProtocol() {
        boolean configured;
        try {
            configured = proxyProtocolSetting.getAsBoolean();
        } catch (RuntimeException unreadable) {
            configured = false;
        }
        return configured || service.proxyProtocolSeenOn(listenerPort.getAsInt());
    }

    /**
     * The platform reloaded its configuration, which can switch the PROXY protocol on or off. What
     * was seen on the listener before no longer counts, and the proxy's own port is checked again
     * on the next poll instead of after the usual wait.
     */
    public void proxySettingsReloaded() {
        synchronized (portCheckStore) {
            reloads.incrementAndGet();
            // What the last check found was under the old settings, which may name another port.
            // Until the next poll checks again, status says the check has not run.
            publicCheck = null;
            publicBase = null;
        }
        service.forgetProxyProtocolSeen();
        // Join addresses confirmed under the old settings may no longer lead here.
        hostRoutes.forgetAll();
        // Why an address is not used can change with the settings, so it is said again.
        reportedAddresses.clear();
        nextPublicCheckMillis = 0L;
    }

    /** Counts reloads, so a port check that was running during one does not record its result. */
    private final java.util.concurrent.atomic.AtomicLong reloads = new java.util.concurrent.atomic.AtomicLong();
    /** Held while a port check stores its result and while a reload is counted, so neither splits the other. */
    private final Object portCheckStore = new Object();

    /** Called with an address once its check finished, so offers that waited on it can be resent. */
    public void setOnAddressChecked(Consumer<HostPort> listener) {
        this.onAddressChecked = listener == null ? address -> { } : listener;
    }

    public void start(long initialDelayMillis, long intervalMillis) {
        if (!enabled()) return;
        //noinspection ResultOfMethodCallIgnored
        storeDir.mkdirs();
        clearStore();
        pollTask = scheduler.scheduleRepeating(this::poll, initialDelayMillis, intervalMillis);
    }

    public void stop() {
        if (pollTask != null) pollTask.cancel();
        pollTask = null;
        // A copy still downloading would otherwise keep its thread blocked after shutdown.
        closeQuietly(inFlight);
        watchdog.shutdownNow();
        service.close();
        io.shutdownNow();
        MagmaguyRspClient client = hoster;
        hoster = null;
        if (client != null) {
            try {
                client.close();
            } catch (Exception ignored) {
                // Shutting down.
            }
        }
    }

    /** Copies are refetched after a restart, so whatever an earlier run left behind is dropped. */
    private void clearStore() {
        File[] directories = storeDir.listFiles(File::isDirectory);
        if (directories == null) return;
        for (File directory : directories) deleteCopies(directory);
    }

    private static void deleteCopies(File directory) {
        File[] files = directory.listFiles((dir, name) -> name.endsWith(".zip") || name.endsWith(".part"));
        if (files == null) return;
        for (File file : files) deleteQuietly(file);
    }

    /** Starts checking the address a player's client says it connected to. Never blocks. */
    public void playerConnecting(HostPort claimed) {
        if (configuredBase == null && enabled() && listenerHooked && claimed != null) hostRoutes.prepare(claimed);
    }

    /**
     * The signed offer to send a backend for one player, or null when Java delivery is off.
     *
     * @param claimed the address the player's client says it connected to; may be null
     */
    public String offerFor(UUID player, HostPort claimed, String backendName) {
        if (!enabled() || player == null || backendName == null) return null;
        BackendState state = backends.get(NetworkSync.sanitizeBackendName(backendName));
        String sha1 = state == null ? null : state.sha1;
        List<String> bases = new ArrayList<>();
        boolean pending = false;
        if (listenerHooked && sha1 != null) {
            if (configuredBase != null) {
                // The administrator vouches for this front-end. Never substitute the handshake's host.
                bases.add(configuredBase);
            } else {
                hostRoutes.prepare(claimed); // no-op while the last check is recent
                String own = hostRoutes.trustedBase(claimed);
                if (own != null) bases.add(own);
                else pending = hostRoutes.isChecking(claimed);
                String shared = usablePublicBase();
                if (shared != null && !bases.contains(shared)) bases.add(shared);
            }
        }
        offersSent++;
        return new ProxyRouteMessage(player, System.currentTimeMillis(), sha1, bases, pending).encode(networkKey);
    }

    public Snapshot snapshot() {
        List<BackendPack> packs = new ArrayList<>();
        for (Map.Entry<String, BackendState> entry : backends.entrySet()) {
            BackendState state = entry.getValue();
            packs.add(new BackendPack(entry.getKey(), state.sha1, state.size, state.fetchedAtMillis,
                    state.lastOutcome, state.lastOutcomeAtMillis));
        }
        return new Snapshot(enabled(), listenerHooked, listenerPort.getAsInt(), hookFailure, publicBase,
                publicCheck, packs, service.stats(), hostRoutes.snapshot(), offersSent, proxyProtocol());
    }

    // ------------------------------------------------------------------
    // Polling
    // ------------------------------------------------------------------

    /** One fetch pass over every backend. Scheduled by {@link #start}; callable directly in tests. */
    void poll() {
        if (!polling.compareAndSet(false, true)) return;
        try {
            List<BackendListProvider.Backend> listed;
            try {
                listed = backendList.listBackends();
            } catch (RuntimeException failure) {
                return;
            }
            Set<String> live = new HashSet<>();
            for (BackendListProvider.Backend backend : listed) {
                String key = NetworkSync.sanitizeBackendName(backend.name());
                live.add(key);
                BackendState state = backends.computeIfAbsent(key, ignored -> new BackendState());
                state.name = backend.name();
                fetch(backend, state, key);
            }
            for (String gone : List.copyOf(backends.keySet())) {
                if (live.contains(gone)) continue;
                backends.remove(gone);
                deleteCopies(new File(storeDir, gone));
            }
            republish();
            if (outsideChecks && listenerHooked && System.currentTimeMillis() >= nextPublicCheckMillis) checkPublicAddress();
        } catch (RuntimeException failure) {
            logger.warn("Java pack sync failed: " + failure.getMessage(), failure);
        } finally {
            polling.set(false);
        }
    }

    private void fetch(BackendListProvider.Backend backend, BackendState state, String key) {
        long now = System.currentTimeMillis();
        if (now < state.nextAttemptMillis) return;
        NetworkSync.ResolvedBackendEndpoint endpoint = NetworkSync.resolveBackendHttpEndpoint(
                backend, networkHttpOffset.getAsInt(), announcedEndpoints.get());
        String host = endpoint.host();
        if (host != null && host.indexOf(':') >= 0 && !host.startsWith("[")) host = "[" + host + "]";
        Path temp = null;
        java.util.concurrent.ScheduledFuture<?> guard = null;
        try {
            HttpRequest.Builder request = HttpRequest.newBuilder(
                            URI.create("http://" + host + ":" + endpoint.port() + PACK_ROUTE))
                    .timeout(HEADERS_TIMEOUT).GET();
            String held = state.sha1;
            if (held != null && state.file != null && state.file.isFile()) {
                request.header("If-None-Match", "\"sha1-" + held + "\"");
            }
            HttpResponse<InputStream> response = http.send(request.build(), HttpResponse.BodyHandlers.ofInputStream());
            int status = response.statusCode();
            try (InputStream body = response.body()) {
                inFlight = body;
                // The request timeout only covers the headers. A backend that stops sending mid-pack must not
                // hold this thread, and every later poll behind it, so its body is closed from outside.
                guard = watchdog.schedule(() -> closeQuietly(body), maxFetchMillis, TimeUnit.MILLISECONDS);
                if (status == 304) {
                    outcome(state, "unchanged", true);
                    return;
                }
                if (status == 404) {
                    // The backend has no Java pack to send (not mixed yet, or hosting is off there).
                    outcome(state, "the backend has no Java pack yet (HTTP 404)", true);
                    return;
                }
                if (status != 200) {
                    outcome(state, "HTTP " + status + " from " + host + ":" + endpoint.port(), false);
                    return;
                }
                long declared = response.headers().firstValueAsLong("Content-Length").orElse(-1L);
                if (declared > MAX_PACK_BYTES) {
                    outcome(state, "pack is larger than " + (MAX_PACK_BYTES / (1024 * 1024)) + " MiB", false);
                    return;
                }
                String expected = sha1FromEtag(response.headers().firstValue("ETag").orElse(null));
                File directory = new File(storeDir, key);
                //noinspection ResultOfMethodCallIgnored
                directory.mkdirs();
                temp = Files.createTempFile(directory.toPath(), "fetch-", ".part");
                String actual = copyAndHash(body, temp, declared);
                if (actual == null) {
                    outcome(state, "the download from the backend broke off or was too large", false);
                    return;
                }
                if (expected != null && !expected.equals(actual)) {
                    // The backend replaced its pack mid-download. The next poll gets the new one whole.
                    outcome(state, "the pack changed while it was being copied", false);
                    return;
                }
                File target = new File(directory, actual + ".zip");
                Files.move(temp, target.toPath(), StandardCopyOption.REPLACE_EXISTING);
                temp = null;
                File replaced = state.file;
                File older = state.previousFile;
                state.file = target;
                state.size = target.length();
                state.fetchedAtMillis = System.currentTimeMillis();
                boolean changed = !actual.equals(state.sha1);
                state.sha1 = actual;
                // Keep the pack just replaced for downloads still running; drop the one before it.
                state.previousFile = replaced != null && !replaced.equals(target) ? replaced : null;
                if (older != null && !older.equals(target)) deleteQuietly(older);
                outcome(state, "copied " + (state.size / 1024) + " KiB", true);
                if (changed) {
                    logger.info("Java pack of backend '" + backend.name() + "' is now served by this proxy (sha1 "
                            + actual.substring(0, 8) + ", " + (state.size / 1024) + " KiB).");
                    republish();
                    onBackendPackChanged.accept(backend.name());
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException failure) {
            outcome(state, "could not reach the backend's pack server at " + host + ":" + endpoint.port()
                    + " (" + (failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage())
                    + ")", false);
        } finally {
            if (guard != null) guard.cancel(false);
            inFlight = null;
            if (temp != null) deleteQuietly(temp.toFile());
        }
    }

    private void outcome(BackendState state, String text, boolean ok) {
        long now = System.currentTimeMillis();
        state.lastOutcome = text;
        state.lastOutcomeAtMillis = now;
        if (ok) {
            state.failures = 0;
            state.nextAttemptMillis = 0L;
        } else {
            state.failures = Math.min(state.failures + 1, 6);
            state.nextAttemptMillis = now + Math.min(MAX_BACKOFF_MILLIS, 5_000L << (state.failures - 1));
        }
    }

    /** Publishes exactly the packs currently held; anything else stops being downloadable. */
    private void republish() {
        Set<String> current = new HashSet<>();
        for (BackendState state : backends.values()) {
            String sha1 = state.sha1;
            File file = state.file;
            if (sha1 == null || file == null || !file.isFile()) continue;
            current.add(sha1);
            // Two backends may hold the same hash; the file published for it may be one the other has since deleted.
            if (!service.isPublished(sha1)) service.publish(sha1, file);
        }
        service.retainOnly(current);
    }

    /** Copies the body to {@code target}, returning its SHA-1, or null when it is cut short or oversized. */
    private static String copyAndHash(InputStream body, Path target, long declaredLength) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-1");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-1 is unavailable", impossible);
        }
        long total = 0L;
        byte[] buffer = new byte[64 * 1024];
        try (OutputStream out = Files.newOutputStream(target)) {
            int read;
            while ((read = body.read(buffer)) >= 0) {
                total += read;
                if (total > MAX_PACK_BYTES) return null;
                digest.update(buffer, 0, read);
                out.write(buffer, 0, read);
            }
        }
        if (total == 0L || (declaredLength >= 0 && total != declaredLength)) return null;
        return HexFormat.of().formatHex(digest.digest());
    }

    static String sha1FromEtag(String etag) {
        if (etag == null) return null;
        String value = etag.trim();
        if (value.startsWith("W/")) value = value.substring(2);
        value = value.replace("\"", "");
        return value.startsWith("sha1-") ? GamePortPackService.normalizeSha1(value.substring(5)) : null;
    }

    private static void closeQuietly(InputStream stream) {
        if (stream == null) return;
        try {
            stream.close();
        } catch (IOException | RuntimeException ignored) {
            // The blocked read fails either way.
        }
    }

    private static void deleteQuietly(File file) {
        try {
            Files.deleteIfExists(file.toPath());
        } catch (IOException | RuntimeException inUse) {
            // A download may still hold it open; the next replacement tries again.
        }
    }

    // ------------------------------------------------------------------
    // The address every player can be given
    // ------------------------------------------------------------------

    /**
     * Checks from outside whether this proxy's public IP and listener port carry HTTP to this
     * proxy. When they do, players whose own address could not be confirmed still get a route.
     */
    private void checkPublicAddress() {
        String usableBefore = usablePublicBase();
        try {
            runPublicAddressCheck();
        } finally {
            String usableAfter = usablePublicBase();
            if (!java.util.Objects.equals(usableBefore, usableAfter)) offersChangedForEveryBackend();
        }
    }

    /**
     * What the check of this proxy's own port found, as backends are told it: they suggest
     * fixing their own route only when the proxy's port cannot serve their players.
     */
    public BackendAddressMessage.ProxyPort ownPortState() {
        RouteVerifier.Result check = publicCheck;
        if (!enabled() || !listenerHooked || check == null) {
            return BackendAddressMessage.ProxyPort.UNKNOWN;
        }
        return usablePublicBase() != null
                ? BackendAddressMessage.ProxyPort.VERIFIED
                : BackendAddressMessage.ProxyPort.NOT_VERIFIED;
    }

    /** The address on this proxy's own port every player can be given, or null. */
    private String usablePublicBase() {
        RouteVerifier.Result check = publicCheck;
        String base = publicBase;
        if (base == null || check == null || check.outcome() != RouteVerifier.Outcome.VERIFIED) return null;
        // A reload that turned the PROXY protocol on makes the passed address fail at the decoder
        // before the next check is due.
        return proxyProtocol() ? null : base;
    }

    /**
     * Offers already sent were made without the route that just appeared, or name one that just
     * went away. A player whose own address could not be confirmed may have no other route.
     */
    private void offersChangedForEveryBackend() {
        for (BackendState state : backends.values()) {
            String name = state.name;
            if (name != null && state.sha1 != null) onBackendPackChanged.accept(name);
        }
    }

    private void runPublicAddressCheck() {
        // Scheduled first, so a reload that lands in between still brings the next check forward.
        nextPublicCheckMillis = System.currentTimeMillis() + PRIMARY_RETRY_MILLIS;
        long startedIn = reloads.get();
        if (proxyProtocol()) {
            // A direct request cannot pass and only makes the platform's decoder log a failure.
            publicBase = null;
            publicCheck = new RouteVerifier.Result(RouteVerifier.Outcome.UNKNOWN, PROXY_PROTOCOL_DETAIL,
                    System.currentTimeMillis());
            if (!portBehindFrontEnd) {
                portBehindFrontEnd = true;
                logger.info("Proxy port check for Java pack delivery: not run. This proxy's listener uses the PROXY"
                        + " protocol, so its port only accepts connections through a front-end that adds the PROXY"
                        + " header, and a direct check from outside cannot pass. Players are offered the pack on the"
                        + " address they joined with once that address passes its check; otherwise their backend's"
                        + " route is used.");
            }
            return;
        }
        portBehindFrontEnd = false;
        Optional<String> ip;
        try {
            ip = publicIpSource.get();
        } catch (RuntimeException failure) {
            ip = Optional.empty();
        }
        if (ip.isEmpty()) {
            if (stillConfirmed(publicBase)) return;
            publicBase = null;
            publicCheck = new RouteVerifier.Result(RouteVerifier.Outcome.UNKNOWN,
                    "this proxy's public IP could not be detected", System.currentTimeMillis());
            return;
        }
        HostPort address = HostPort.parse(ip.get(), listenerPort.getAsInt());
        if (address == null) return;
        String base = address.httpBase();
        RouteVerifier.Result result = verifier.verifyFromOutside(
                nonce -> base + GamePortPackService.VERIFY_PREFIX + nonce, publicPortProbe);
        RouteVerifier.Result previous;
        synchronized (portCheckStore) {
            // The proxy reloaded while the check ran; the next poll checks again under the new settings.
            // A reload counted after this stores nothing of its own, then brings the next check forward.
            if (reloads.get() != startedIn) return;
            if (result.outcome() == RouteVerifier.Outcome.UNKNOWN && stillConfirmed(base)) return;
            previous = publicCheck;
            publicBase = base;
            publicCheck = result;
            if (result.outcome() == RouteVerifier.Outcome.VERIFIED) {
                nextPublicCheckMillis = System.currentTimeMillis() + PRIMARY_RECHECK_MILLIS;
            }
        }
        if (previous == null || previous.outcome() != result.outcome()) {
            if (result.outcome() == RouteVerifier.Outcome.VERIFIED) {
                logger.info("Java resource packs are reachable from outside on the proxy's own port (" + base + ").");
            } else {
                logger.info("Proxy port check for Java pack delivery: " + result.detail()
                        + ". Players are still served on an address confirmed for them, or by their backend's route.");
            }
        }
    }

    /**
     * Whether the last check that ran confirmed this address and is recent enough to go by. A check
     * that could not run says nothing against it, and withdrawing it would cost players who have no
     * other route their pack whenever the outside checker is away for a moment.
     */
    private boolean stillConfirmed(String base) {
        RouteVerifier.Result check = publicCheck;
        return base != null && base.equals(publicBase) && check != null
                && check.outcome() == RouteVerifier.Outcome.VERIFIED
                && System.currentTimeMillis() - check.atMillis() < PRIMARY_TRUST_MILLIS;
    }

    private List<String> confirmedAuthorities() {
        String base = usablePublicBase();
        return base == null ? List.of() : List.of(base.substring("http://".length()));
    }

    private Optional<String> detectPublicIp() {
        return MagmaguyRspClient.isRemoteRelayDisabled() ? Optional.empty() : hoster().detectPublicIp();
    }

    private MagmaguyRspClient.ProbeResult probeFromOutside(String url) throws IOException {
        if (MagmaguyRspClient.isRemoteRelayDisabled()) throw new IOException("outside checks are disabled");
        return hoster().probe(url);
    }

    private MagmaguyRspClient hoster() {
        MagmaguyRspClient client = hoster;
        if (client == null) {
            synchronized (this) {
                client = hoster;
                if (client == null) {
                    client = new MagmaguyRspClient(java.util.logging.Logger.getLogger("RSPM-JavaDelivery"), 15, 30);
                    hoster = client;
                }
            }
        }
        return client;
    }
}
