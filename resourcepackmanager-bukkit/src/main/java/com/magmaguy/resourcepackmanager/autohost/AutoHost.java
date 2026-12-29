package com.magmaguy.resourcepackmanager.autohost;

import com.magmaguy.easyminecraftgoals.thirdparty.BedrockChecker;

import com.magmaguy.magmacore.nightbreak.NightbreakSetup;
import com.magmaguy.magmacore.util.Logger;
import com.magmaguy.resourcepackmanager.ResourcePackManager;
import com.magmaguy.resourcepackmanager.bedrock.BedrockConversion;
import com.magmaguy.resourcepackmanager.bedrock.BedrockOutputPublication;
import com.magmaguy.resourcepackmanager.config.DataConfig;
import com.magmaguy.resourcepackmanager.config.DefaultConfig;
import com.magmaguy.resourcepackmanager.mixer.Mix;
import com.magmaguy.resourcepackmanager.network.NetworkMode;
import com.magmaguy.resourcepackmanager.utils.RSPLogger;
import com.magmaguy.resourcepackmanager.http.BackendIdentity;
import com.magmaguy.resourcepackmanager.http.ConnectionTrouble;
import com.magmaguy.resourcepackmanager.http.MagmaguyRspClient;
import com.magmaguy.resourcepackmanager.http.MagmaguyRspClient.UploadResult;
import com.magmaguy.resourcepackmanager.http.PackHttpServer;
import com.magmaguy.resourcepackmanager.http.RspError;
import com.magmaguy.resourcepackmanager.http.delivery.BackendAddressMessage;
import com.magmaguy.resourcepackmanager.http.delivery.ClientDeliveries;
import com.magmaguy.resourcepackmanager.http.delivery.HostPort;
import com.magmaguy.resourcepackmanager.http.delivery.PlayerHostRoutes;
import com.magmaguy.resourcepackmanager.http.delivery.ProxyRouteMessage;
import com.magmaguy.resourcepackmanager.http.delivery.RouteVerifier;
import com.magmaguy.resourcepackmanager.http.gameport.GamePortPackService;
import com.magmaguy.resourcepackmanager.update.BackendPluginUpdateArtifactProvider;
import lombok.Getter;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerResourcePackStatusEvent;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.scheduler.BukkitTask;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.zip.ZipFile;

/**
 * Bukkit-side orchestration for the magmaguy.com auto-hosting flow.
 *
 * <p>This class owns session state ({@link #rspUUID}, {@link #firstUpload},
 * {@link #done}), the keep-alive scheduler, and the Bukkit-specific player
 * notification path. The HTTP request/response plumbing is delegated to a
 * shared {@link MagmaguyRspClient} from {@code resourcepackmanager-http-common}.</p>
 *
 * <p>In network mode this class also runs a small always-on
 * {@link PackHttpServer} that exposes the backend's Bedrock-conversion outputs
 * ({@code /bedrock.zip} and {@code /mappings.json}) for the proxy plugin's
 * {@code NetworkSync} to pull. The pack-zip route (used by Java self-hosting)
 * 404s until {@link Mix#getFinalResourcePack()} appears; the Bedrock
 * routes 404 until BedrockConversion has produced output.</p>
 */
public class AutoHost {
    // Consistent UUID for identifying ResourcePackManager's pack when using multiple resource packs
    private static final UUID RESOURCE_PACK_UUID = UUID.fromString("a1b2c3d4-e5f6-4a5b-8c9d-0e1f2a3b4c5d");

    /**
     * Delay before the join-time send. Pushing the pack on the exact tick a
     * player enters the PLAY phase races the client's join handshake — the
     * client silently drops the pack and the player sees missing / black-and-
     * purple textures until a manual {@code /rspm reload}. Deferring ~1s lands
     * the send on a settled client, the same footing as
     * {@link #broadcastResourcePackSync()} (used by reload and the first-upload
     * broadcast), which has always worked.
     */
    private static final long JOIN_SEND_DELAY_TICKS = 20L;
    private static final Map<UUID, BukkitTask> joinSendTasks = new ConcurrentHashMap<>();
    private static final Map<UUID, Long> playerSessionGenerations = new ConcurrentHashMap<>();
    private static final AtomicLong playerSessionSequence = new AtomicLong();
    /**
     * Every Java player's delivery: the state machine that decides each send, and the scheduling, the
     * players waiting for a first route and the address each standalone player connected through.
     */
    private static final PackDelivery DELIVERY = new PackDelivery(new BukkitDeliveryHost(), new ClientDeliveries());

    static final String SAME_PORT_LABEL = "same port";
    static final String REMOTE_LABEL = "magmaguy.com";
    static final String PROXY_LABEL = "proxy";
    static final String PLAYER_ADDRESS_LABEL = "same port, player's address";
    private static final long STALL_CHECK_PERIOD_TICKS = 100L;
    /** Sees the one-time values of reachability checks arrive on either HTTP server. */
    private static final RouteVerifier ROUTE_VERIFIER = new RouteVerifier();
    /** The proxy's latest offer to serve each player's pack. */
    private static final Map<UUID, ProxyRouteMessage> proxyOffers = new ConcurrentHashMap<>();
    private static final Set<UUID> joinSendDeferred = ConcurrentHashMap.newKeySet();
    private static final Object REMOTE_LOCK = new Object();
    private static final AtomicLong selfPortCompleted = new AtomicLong();
    private static final AtomicLong selfPortAborted = new AtomicLong();
    private static volatile PlayerHostRoutes playerHostRoutes;
    private static volatile boolean proxyJavaDeliverySeen;
    private static volatile String remoteAlternateNote;
    private static volatile String primarySelfLabel = "self-hosting";
    /** URL of the separate-port or admin-supplied route, whether or not it is the one in use. */
    private static volatile String selfPortUrl;
    /** SHA-1 of the Java pack the last {@link #initialize} started delivering; a change reaches every player. */
    private static volatile String lastJavaSha1;
    @Getter
    private static volatile List<SelfHostRouteReport> selfHostRouteReports = List.of();
    /** When a failed self-host check runs again. */
    private static final SelfHostRecheck SELF_HOST_RECHECK = new SelfHostRecheck();
    /** The hosts proxies list for this backend and what they last said about their own port. */
    private static final ProxyAddressBook PROXY_ADDRESSES = new ProxyAddressBook();
    /** The last reason the pack web server could not start, so a retry repeats the warning only on a change. */
    private static volatile String lastSelfHostServerFailure;
    private static BukkitTask stallWatchTask;

    // Timeout settings for HTTP requests (in seconds)
    private static final int DEFAULT_SOCKET_TIMEOUT = 60;
    private static final int UPLOAD_SOCKET_TIMEOUT = 1020; // 17 minutes; exceeds edge and hoster deadlines

    @Getter
    private static volatile boolean done = false;

    private static BukkitTask keepAlive = null;
    /** What networkHttpOffset-v2 and the proxy's network-http-offset-v2 are until someone changes them. */
    private static final int DEFAULT_NETWORK_HTTP_OFFSET = 1;
    @Getter
    private static String rspUUID = null;
    private static boolean firstUpload = true;

    /** Shared HTTP client. Reconstructed on each {@link #initialize()} call. */
    private static volatile MagmaguyRspClient client = null;

    /** Local self-host server when the magmaguy.com upload fails or is force-skipped. */
    private static volatile PackHttpServer selfHostServer = null;
    /** Atomically published file/digest pair consumed by the HTTP worker threads. */
    private static volatile PackHttpServer.FileRouteDescriptor javaPackRouteDescriptor = null;
    private static volatile PackHttpServer.FileRouteDescriptor bedrockPackRouteDescriptor = null;
    @Getter
    private static volatile String selfHostedUrl = null;
    /**
     * Result of the latest self-host check, shown by /rspm status. A failed check is the normal path on
     * hosts without an open port, so the console only narrates it with verboseLogging on.
     */
    @Getter
    private static volatile String lastSelfHostCheck = null;
    /** Ensures the delivery outcome is announced once, not on every keep-alive tick. */
    private static boolean announcedDelivery = false;

    /**
     * Bedrock relay upload task. In network mode, this backend pushes its
     * {@code output/ResourcePackManager_Bedrock.zip} and
     * {@code output/rspm_geyser_mappings.json} to the magmaguy.com relay so
     * that a proxy which can't directly reach this backend's HTTP port still
     * has a path to fetch the files. Runs every {@link #RELAY_UPLOAD_PERIOD_TICKS}
     * to refresh the relay entry's TTL (server-side TTL is 30 min — we upload
     * well before that to be safe). Skipped if the files don't yet exist.
     */
    private static BukkitTask relayUploadTask = null;
    private static BukkitTask relayRetryTask = null;
    private static final java.util.concurrent.locks.ReentrantLock RELAY_IO_LOCK = new java.util.concurrent.locks.ReentrantLock();
    private static final AtomicLong BEDROCK_PUBLICATION_GENERATION = new AtomicLong();
    private static volatile boolean bedrockPublicationAuthorized = false;

    private static final AtomicLong LIFECYCLE_GENERATION = new AtomicLong();
    private static volatile LifecycleRun lifecycleRun = null;
    private static final long HOST_RETRY_PERIOD_TICKS = 20L;
    private static final long STILL_ALIVE_PERIOD_NANOS = 6L * 60L * 60L * 1_000_000_000L;
    /** What a report that is due may take before it counts as missing. */
    private static final long REPORT_GRACE_NANOS = 10L * 60L * 1_000_000_000L;

    /** One in-flight attempt and at most five retries per burst. */
    static final class RetryWindow {
        private final LongSupplier clock;
        private int failures;
        private long nextAttemptNanos;
        private boolean running;

        RetryWindow() { this(System::nanoTime); }

        RetryWindow(LongSupplier clock) { this.clock = clock; }

        synchronized boolean tryStart() {
            if (running || (nextAttemptNanos != 0 && clock.getAsLong() - nextAttemptNanos < 0)) return false;
            running = true;
            return true;
        }

        synchronized void finish(boolean success) {
            running = false;
            if (success) {
                failures = 0;
                nextAttemptNanos = 0;
                return;
            }
            failures++;
            long ceilingSeconds;
            if (failures >= 6) {
                ceilingSeconds = 30L * 60L;
                failures = 0;
            } else {
                ceilingSeconds = 30L << (failures - 1);
            }
            long delayNanos = ThreadLocalRandom.current().nextLong(
                    ceilingSeconds * 500_000_000L, ceilingSeconds * 1_000_000_000L + 1);
            nextAttemptNanos = clock.getAsLong() + delayNanos;
        }

        /** Allows the next attempt now; one that is running stays the only one. */
        synchronized void reset() {
            failures = 0;
            nextAttemptNanos = 0;
        }

        synchronized long remainingTicks() {
            // An active upload owns the attempt; polling never starts another one.
            if (running) return 20L;
            return Math.max(1L, (nextAttemptNanos - clock.getAsLong() + 49_999_999L) / 50_000_000L);
        }
    }

    /**
     * One lifetime of hosting: until {@link #initialize} starts another one or the plugin stops. It does not end
     * with the check or merge that started it. The check at the start is cancelled by the first merge, and the
     * timers that keep the pack on magmaguy.com and the files on the relay once ended with it.
     */
    private record LifecycleRun(long generation,
                                RetryWindow hostingRetry, RetryWindow relayRetry,
                                Map<String, RelayReceipt> relayReceipts,
                                AtomicBoolean remoteUploadRejected,
                                RemoteAlternate remoteAlternate) {
        private boolean active() {
            return lifecycleRun == this
                    && generation == LIFECYCLE_GENERATION.get()
                    && !com.magmaguy.magmacore.MagmaCore.isShutdownRequested(ResourcePackManager.plugin);
        }
    }
    /**
     * The registration with magmaguy.com started for clients that failed on every other route, and the
     * clients waiting for it. One per lifecycle: a new lifecycle starts its own, so a client that fails then
     * is never left waiting on a registration that will not serve it.
     */
    static final class RemoteAlternate {
        private final List<Runnable> waiters = new ArrayList<>();
        private boolean running;

        /** Adds a waiter; true when the caller is to start the registration. */
        synchronized boolean join(Runnable done) {
            waiters.add(done);
            if (running) return false;
            running = true;
            return true;
        }

        /** The registration ended: every waiter so far, each exactly once. */
        synchronized List<Runnable> finish() {
            running = false;
            List<Runnable> done = List.copyOf(waiters);
            waiters.clear();
            return done;
        }
    }

    /** Stable per-backend ID. Persisted under plugins/ResourcePackManager/backend-id.txt. */
    private static volatile String backendId = null;
    /**
     * Re-upload cadence for the relay. Hoster TTL is 30 min; we upload every
     * 25 to have a safety margin against scheduling jitter and brief network
     * outages. Successful artifacts are reused during a retry burst. Ordinary
     * renewal still uploads because the existing hoster protocol refreshes TTL
     * on upload only.
     */
    private static final long RELAY_UPLOAD_PERIOD_TICKS = 25L * 60L * 20L;

    private static String ensureBackendId() {
        if (backendId == null) {
            backendId = BackendIdentity.loadOrCreate(
                    ResourcePackManager.plugin.getDataFolder().toPath().resolve("backend-id.txt"));
            RSPLogger.detail("RSPM backend-id for Bedrock relay: " + backendId);
        }
        return backendId;
    }

    private AutoHost() {
    }

    /**
     * Announces, once per delivery, how players are actually getting the pack.
     * <p>
     * This is the line an admin is looking for, and for most servers it is the only one they should
     * need. The pack can arrive by two very different routes — uploaded to magmaguy.com, or served
     * straight off this machine — and which one won determines where to look when something is
     * wrong, so the route is named rather than left implicit.
     * <p>
     * Guarded so repeated keep-alive ticks and re-sends do not repeat it; {@link #initialize()}
     * clears the guard when a genuinely new pack starts being delivered.
     */
    private static void announceDelivery(LifecycleRun run, String method, String url) {
        if (!run.active() || announcedDelivery) return;
        announcedDelivery = true;
        RSPLogger.outcome("Resource pack is live via " + method
                + (url == null || url.isBlank() ? "." : " — " + url));
    }

    public static void sendResourcePack(Player player) {
        if (BedrockChecker.isBedrock(player)) {
            RSPLogger.detail("Skipping Java resource pack send for Bedrock/Floodgate player " + player.getName()
                    + "; proxy Geyser handles Bedrock pack delivery.");
            return;
        }
        DELIVERY.offer(player.getUniqueId());
    }

    /**
     * Every route this player can be sent right now, best first. All of them serve the same
     * bytes, so the SHA-1 sent with the pack is the same whichever one is used.
     */
    private static List<ClientDeliveries.Route> routesFor(UUID id, String sha1) {
        List<ClientDeliveries.Route> routes = new ArrayList<>();
        String packPath = GamePortPackService.packPath(sha1);
        String selfUrl = selfHostedUrl;
        // selfHostForce means this one address and nothing else, as the admin asked.
        if (DefaultConfig.isSelfHostForce()) {
            if (selfUrl != null) {
                routes.add(new ClientDeliveries.Route("self:" + selfUrl, primarySelfLabel, selfUrl, false));
            }
            return routes;
        }
        // An address the admin configured goes first; the automatic routes back it up.
        boolean adminUrl = selfUrl != null && "selfHostExternalUrl".equals(primarySelfLabel);
        boolean samePort = selfUrl != null && SAME_PORT_LABEL.equals(primarySelfLabel);
        // The Minecraft port serves each pack at a path of its own: after a new mix the address that passed the
        // checks serves the new pack at the new path, and the old path is gone.
        String currentSelfUrl = samePort ? samePortUrl(selfUrl, packPath) : selfUrl;
        if (adminUrl) routes.add(new ClientDeliveries.Route("self:" + selfUrl, primarySelfLabel, selfUrl, false));
        // The proxy's copy, when it is the pack this backend currently has.
        ProxyRouteMessage offer = proxyOffers.get(id);
        if (offer != null && sha1.equalsIgnoreCase(offer.sha1())) {
            for (String base : offer.baseUrls()) {
                routes.add(new ClientDeliveries.Route("proxy:" + base, PROXY_LABEL, base + packPath, false));
            }
        }
        // The address the player themselves connected to, once shown to lead here.
        PlayerHostRoutes hostRoutes = playerHostRoutes;
        HostPort claimed = DELIVERY.waits().host(id);
        if (hostRoutes != null && claimed != null && GamePortHosting.active()) {
            hostRoutes.prepare(claimed); // no-op while the last check is recent
            String base = hostRoutes.trustedBase(claimed);
            if (base != null && !(base + packPath).equals(currentSelfUrl)) {
                routes.add(new ClientDeliveries.Route("address:" + base, PLAYER_ADDRESS_LABEL,
                        GamePortHosting.deliveryUrl(base + packPath, id), true));
            }
        }
        if (currentSelfUrl != null && !adminUrl) {
            routes.add(new ClientDeliveries.Route("self:" + currentSelfUrl, primarySelfLabel,
                    samePort ? GamePortHosting.deliveryUrl(currentSelfUrl, id) : currentSelfUrl, samePort));
        }
        String remoteId = rspUUID;
        if (remoteJavaAllowed() && REMOTE_PUBLICATION.holds(remoteId, sha1)) {
            routes.add(new ClientDeliveries.Route("remote", REMOTE_LABEL, MagmaguyRspClient.hostedPackUrl(remoteId), false));
        }
        return routes;
    }

    /** {@code url} on the Minecraft port with the path of the current pack, or null if it is not such a URL. */
    static String samePortUrl(String url, String packPath) {
        try {
            java.net.URI uri = java.net.URI.create(url);
            if (uri.getScheme() == null || uri.getRawAuthority() == null) return null;
            return uri.getScheme() + "://" + uri.getRawAuthority() + packPath;
        } catch (RuntimeException unparsable) {
            return null;
        }
    }

    /**
     * Every route failed for a client. If magmaguy.com can still be added as a route for this pack, register
     * it there, or join the registration already running in this lifecycle; {@code done} runs when it ends.
     *
     * @return false when there is nothing to prepare
     */
    private static boolean prepareRemoteAlternate(String sha1, String lastFailure, Runnable done) {
        LifecycleRun run = lifecycleRun;
        if (run == null || !canPrepareRemoteAlternate(run, sha1)) return false;
        if (!run.remoteAlternate().join(done)) return true;
        remoteAlternateNote = "registering with magmaguy.com after a client failed on self-hosting (" + lastFailure + ")";
        try {
            Bukkit.getScheduler().runTaskAsynchronously(ResourcePackManager.plugin, () -> {
                boolean registered = false;
                try {
                    registered = registerRemote(run);
                } finally {
                    if (run.active()) {
                        remoteAlternateNote = registered ? "registered with magmaguy.com as a second route"
                                : "magmaguy.com could not take the pack as a second route";
                    }
                    // Every waiter is resumed, with or without the new route; the delivery decides whether
                    // anything is still to be sent. Then everyone else hears of the new route.
                    for (Runnable waiter : run.remoteAlternate().finish()) waiter.run();
                    if (registered) runOnServerThread(DELIVERY::routesChangedForAll);
                }
            });
        } catch (RuntimeException disabled) {
            for (Runnable waiter : run.remoteAlternate().finish()) waiter.run();
        }
        return true;
    }

    // Delivery and publication have different lifetimes. Apply the same permission to a cached session,
    // the first publication and a later client failure, including work queued before a reload.
    private static boolean remoteJavaAllowed() {
        return DefaultConfig.isAutoHost() && javaHostingRoute().allowsRemote();
    }

    private static JavaHostingRoute javaHostingRoute() {
        return resolveJavaHostingRoute(DefaultConfig.isSelfHostForce(), DefaultConfig.isPreferSelfHost(),
                DefaultConfig.isSelfHostEnabled(), DefaultConfig.isRemoteHosting());
    }

    private static boolean canPrepareRemoteAlternate(LifecycleRun run, String sha1) {
        File pack = Mix.getFinalResourcePack();
        return run.active()
                && remoteJavaAllowed()
                && client != null
                && !run.remoteUploadRejected().get()
                && pack != null && pack.length() <= MagmaguyRspClient.MAX_JAVA_UPLOAD_BYTES
                && sha1 != null && sha1.equals(Mix.getFinalSHA1())
                && !REMOTE_PUBLICATION.holds(rspUUID, sha1);
    }

    /** The server as {@link PackDelivery} sees it. */
    private static final class BukkitDeliveryHost implements PackDelivery.Host {
        @Override
        public String sha1() {
            return Mix.getFinalResourcePack() == null ? null : Mix.getFinalSHA1();
        }

        @Override
        public long packSize() {
            File pack = Mix.getFinalResourcePack();
            return pack == null ? 0L : pack.length();
        }

        @Override
        public List<ClientDeliveries.Route> routes(UUID player, String sha1) {
            return Mix.getFinalResourcePack() == null || sha1 == null ? List.of() : routesFor(player, sha1);
        }

        @Override
        public boolean javaOnline(UUID id) {
            Player player = Bukkit.getPlayer(id);
            return player != null && player.isOnline() && !BedrockChecker.isBedrock(player);
        }

        @Override
        public java.util.Collection<UUID> javaPlayersOnline() {
            List<UUID> online = new ArrayList<>();
            for (Player player : Bukkit.getOnlinePlayers()) {
                if (!BedrockChecker.isBedrock(player)) online.add(player.getUniqueId());
            }
            return online;
        }

        @Override
        public String name(UUID id) {
            Player player = Bukkit.getPlayer(id);
            return player == null ? id.toString() : player.getName();
        }

        @Override
        public void send(UUID id, ClientDeliveries.Route route, String sha1) {
            Player player = Bukkit.getPlayer(id);
            if (player == null || sha1 == null) return;
            // addResourcePack lets our pack coexist with other plugins' packs. The hash is the one the route was
            // chosen for, not whatever a mix running on another thread has just written.
            player.addResourcePack(RESOURCE_PACK_UUID, route.url(), java.util.HexFormat.of().parseHex(sha1),
                    DefaultConfig.getResourcePackPrompt(), DefaultConfig.isForceResourcePack());
        }

        @Override
        public void notReady(UUID id) {
            Player player = Bukkit.getPlayer(id);
            if (player != null && !done && remoteJavaAllowed()) warnPackNotReady(player);
        }

        @Override
        public void warn(String message) {
            Logger.warn(message);
        }

        @Override
        public void detail(String message) {
            RSPLogger.detail(message);
        }

        @Override
        public long nowMillis() {
            return System.currentTimeMillis();
        }

        @Override
        public PackDelivery.Cancellable later(long ticks, Runnable task) {
            BukkitTask scheduled = Bukkit.getScheduler().runTaskLater(ResourcePackManager.plugin, task, ticks);
            return scheduled::cancel;
        }

        @Override
        public void onServerThread(Runnable task) {
            runOnServerThread(task);
        }

        @Override
        public boolean prepareAlternate(String sha1, String lastFailure, Runnable done) {
            return prepareRemoteAlternate(sha1, lastFailure, done);
        }

        @Override
        public boolean progressing(UUID player) {
            return GamePortHosting.progressing(player);
        }

        @Override
        public boolean aborted(UUID player) {
            return GamePortHosting.lastTransferAborted(player);
        }
    }

    /**
     * Send the pack to a joining player, deferred off the join tick. Called from
     * {@code PlayerManager#onPlayerJoin} instead of {@link #sendResourcePack}
     * directly. See {@link #JOIN_SEND_DELAY_TICKS} for why the delay exists.
     *
     * <p>Cross-platform: uses only the core Bukkit scheduler, no Paper API.</p>
     */
    public static void scheduleJoinSend(Player player) {
        UUID id = player.getUniqueId();
        if ((DefaultConfig.isAutoHost() || DefaultConfig.isSelfHostForce()) && !BedrockChecker.isBedrock(player))
            NightbreakSetup.packModels(player, false);
        cancelJoinTask(id);
        DELIVERY.newSession(id);
        joinSendDeferred.remove(id);
        rememberPlayerAddress(player);
        long session = playerSessionSequence.incrementAndGet();
        playerSessionGenerations.put(id, session);
        scheduleJoinSendTask(player, session, JOIN_SEND_DELAY_TICKS);
    }

    private static void scheduleJoinSendTask(Player player, long session, long delayTicks) {
        UUID id = player.getUniqueId();
        AtomicReference<BukkitTask> ownTask = new AtomicReference<>();
        BukkitTask task = Bukkit.getScheduler().runTaskLater(ResourcePackManager.plugin, () -> {
            boolean deferred = false;
            try {
                if (!player.isOnline() || playerSessionGenerations.getOrDefault(id, -1L) != session) return;
                // Behind a proxy that serves Java packs, its offer for this player arrives over the
                // same connection moments after the join. Wait for it once instead of sending the
                // player to another route first.
                ProxyRouteMessage offer = proxyOffers.get(id);
                boolean offerExpected = offer == null || (offer.pending() && offer.baseUrls().isEmpty());
                boolean offerHeld = heldOffers.containsKey(id);
                if ((proxyJavaDeliverySeen || offerHeld) && offerExpected && joinSendDeferred.add(id)) {
                    deferred = true;
                    return;
                }
                sendResourcePack(player);
            } finally {
                joinSendTasks.remove(id, ownTask.get());
                if (deferred) scheduleJoinSendTask(player, session, PROXY_OFFER_WAIT_TICKS);
            }
        }, delayTicks);
        ownTask.set(task);
        joinSendTasks.put(id, task);
    }

    /**
     * Notes the address a standalone player's client says it connected to and, once the Minecraft
     * port answers, starts checking that it leads there. A player who joins before that, during
     * the first mix for one, keeps the address for when it does. Behind a proxy the address a
     * backend sees is the proxy's internal one, so the proxy does this instead.
     */
    private static void rememberPlayerAddress(Player player) {
        if (NetworkMode.isActive()) return;
        java.net.InetSocketAddress address =
                com.magmaguy.easyminecraftgoals.network.ServerNetworkAccess.virtualHost(player);
        HostPort claimed = address == null ? loginHosts.remove(player.getUniqueId())
                : HostPort.parse(address.getHostString(), address.getPort());
        PlayerHostRoutes hostRoutes = playerHostRoutes;
        DELIVERY.waits().remember(player.getUniqueId(), claimed,
                hostRoutes != null && GamePortHosting.active() ? hostRoutes : null);
    }

    /** Runs a task on the server thread, or drops it once the plugin is disabled. */
    private static void runOnServerThread(Runnable task) {
        if (ResourcePackManager.plugin == null || !ResourcePackManager.plugin.isEnabled()) return;
        try {
            Bukkit.getScheduler().runTask(ResourcePackManager.plugin, task);
        } catch (IllegalStateException | org.bukkit.plugin.IllegalPluginAccessException disabled) {
            // Disabled between the check and the call.
        }
    }

    /** The Minecraft port answers with the current pack: waiting players' addresses can be checked. */
    private static void gamePortListening() {
        if (GamePortHosting.active() && !NetworkMode.isActive()) DELIVERY.waits().hostingStarted();
    }

    /**
     * {@code host:port} of the self-hosted route in use. It passed this server's own checks or
     * was set by the admin, so a player who names the same address needs no further check.
     */
    private static List<String> confirmedRouteAuthorities() {
        String url = selfHostedUrl;
        if (url == null) return List.of();
        try {
            java.net.URI uri = java.net.URI.create(url);
            if (!"http".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null) return List.of();
            HostPort route = HostPort.parse(uri.getHost(), uri.getPort() < 0 ? 80 : uri.getPort());
            // Only a route on the Minecraft port serves the paths a player's address is sent with.
            if (route == null || !SAME_PORT_LABEL.equals(primarySelfLabel)) return List.of();
            return List.of(route.authority());
        } catch (RuntimeException unparsable) {
            return List.of();
        }
    }

    /** Addresses read from the login event on servers that expose them nowhere else. */
    private static final Map<UUID, HostPort> loginHosts = new ConcurrentHashMap<>();
    private static final long PROXY_OFFER_WAIT_TICKS = 40L;

    /** Records the address from a login event's {@code host:port} string. */
    public static void rememberLoginHost(UUID playerId, String hostname) {
        if (playerId == null || hostname == null) return;
        int colon = hostname.lastIndexOf(':');
        if (colon <= 0) return;
        try {
            HostPort claimed = HostPort.parse(hostname.substring(0, colon),
                    Integer.parseInt(hostname.substring(colon + 1).trim()));
            if (claimed != null) loginHosts.put(playerId, claimed);
        } catch (NumberFormatException malformed) {
            // Not an address we can use.
        }
    }

    /**
     * Takes the proxy's signed offer to serve this player's pack. Called for every
     * {@code JAVA_ROUTE} message on the network channel; anything not signed with this
     * network's key, or meant for another player, is dropped.
     */
    public static void acceptProxyRoute(Player player, String payload) {
        if (!acceptsProxyRoutes(DefaultConfig.isAutoHost(), DefaultConfig.isSelfHostForce())) return;
        UUID id = player.getUniqueId();
        String key = NetworkMode.getNetworkKey();
        if (key == null || key.isBlank()) {
            // The first player through a proxy carries both the network key and this offer, and
            // BungeeCord delivers the offer first. It cannot be checked yet, so it is kept as
            // received and checked the moment the key arrives. Nothing in it is used before then.
            if (payload != null && payload.length() <= MAX_HELD_OFFER_CHARS
                    && (heldOffers.size() < MAX_HELD_OFFERS || heldOffers.containsKey(id))) {
                heldOffers.put(id, payload);
                RSPLogger.detail("The proxy's pack offer for " + player.getName()
                        + " arrived before the network key; it is checked when the key arrives.");
            }
            return;
        }
        ProxyRouteMessage offer = ProxyRouteMessage.decode(payload, key, id, System.currentTimeMillis());
        if (offer == null) {
            RSPLogger.detail("Ignored a pack offer on the proxy channel for " + player.getName()
                    + ": it is not signed with this network's key, or is not for this player.");
            return;
        }
        RSPLogger.detail("The proxy offers " + player.getName() + " this pack at " + offer.baseUrls().size()
                + " address(es)" + (offer.pending() ? ", with a check still running" : "") + ".");
        proxyJavaDeliverySeen = true;
        proxyOffers.put(id, offer);
        // A player still waiting for a first route is offered the pack; one who has it on its way, or is
        // waiting for another route after a failure, gets this route as well.
        if (player.isOnline()) DELIVERY.routesChanged(id);
    }

    /**
     * Whether this backend sends Java packs and so keeps the proxy's offers. Matches where the plugin registers
     * the quit listener that forgets them; with Java delivery off an offer would never be used or removed.
     */
    static boolean acceptsProxyRoutes(boolean autoHost, boolean selfHostForce) {
        return autoHost || selfHostForce;
    }

    /**
     * Takes the proxy's signed message naming the address it reaches this backend on. A public one
     * becomes one more host the self-host check tries; a new one has a failed check run again soon.
     * Anything not signed with this network's key, or meant for another player, is dropped.
     */
    public static void acceptProxyAddress(Player player, String payload) {
        // Arrives right behind the key; one that comes first is kept as received until the key is there. So is one
        // that comes under a key a player may have sent: checking the address would show its owner where this server is.
        String key = NetworkMode.isKeyUnconfirmed() ? null : NetworkMode.getNetworkKey();
        ProxyAddressBook.Outcome outcome = PROXY_ADDRESSES.offer(player.getUniqueId(), payload,
                key, System.currentTimeMillis());
        String host = PROXY_ADDRESSES.latestHost();
        switch (outcome) {
            case REJECTED -> RSPLogger.detail("Ignored an address message on the proxy channel for " + player.getName()
                    + ": it is not signed with this network's key, or is not for this player.");
            case NOT_PUBLIC -> RSPLogger.detail("The proxy reaches this backend at " + host
                    + ", which is not a public address, so it is not used for the pack link.");
            case NEW_CANDIDATE -> {
                RSPLogger.detail("The proxy reaches this backend at " + host
                        + "; the self-host check tries it as this backend's public address too.");
                // Only a host not tried before: two proxies listing different hosts do not restart the retries.
                if (selfHostedUrl == null) SELF_HOST_RECHECK.newCandidate();
            }
            case FULL -> RSPLogger.detail("The proxy reaches this backend at " + host + ", but "
                    + ProxyAddressBook.MAX_HOSTS + " addresses from proxies are tried already; /rspm reload starts"
                    + " over from this one.");
            default -> {
            }
        }
    }

    /** Offers that arrived before this backend had a key to check them with, as received. */
    private static final Map<UUID, String> heldOffers = new ConcurrentHashMap<>();
    private static final int MAX_HELD_OFFERS = 64;
    private static final int MAX_HELD_OFFER_CHARS = 2048;

    /**
     * Called once this backend has just received its network key: checks the offers that arrived
     * ahead of it. One that was not signed with the key is dropped like any other. The proxy may need
     * this backend's port to serve that very player, so it is registered now and not after the retry
     * delay that has built up while there was no key.
     */
    public static void networkKeyArrived() {
        for (UUID id : Set.copyOf(heldOffers.keySet())) {
            String payload = heldOffers.remove(id);
            Player player = Bukkit.getPlayer(id);
            if (payload != null && player != null && player.isOnline()) acceptProxyRoute(player, payload);
        }
        ProxyAddressBook.Held held = PROXY_ADDRESSES.takeHeld();
        if (held != null) {
            Player player = Bukkit.getPlayer(held.player());
            if (player != null && player.isOnline()) acceptProxyAddress(player, held.payload());
        }
        LifecycleRun run = lifecycleRun;
        if (run == null || !run.active()) return;
        run.relayRetry().reset();
        requestRelayReconcile(run, BEDROCK_PUBLICATION_GENERATION.get());
    }

    /** The proxy has used the key: what waited for that goes on. Called on any thread. */
    public static void networkKeyConfirmed() {
        runOnServerThread(() -> {
            com.magmaguy.resourcepackmanager.network.NetworkKeyProvisioning.confirmed();
            networkKeyArrived();
        });
    }

    /** Drop a player's delivery bookkeeping when they leave. */
    public static void forgetPlayer(UUID playerId) {
        playerSessionGenerations.remove(playerId);
        cancelJoinTask(playerId);
        DELIVERY.forget(playerId);
        loginHosts.remove(playerId);
        proxyOffers.remove(playerId);
        heldOffers.remove(playerId);
        joinSendDeferred.remove(playerId);
        GamePortHosting.forget(playerId);
    }

    private static void cancelJoinTask(UUID playerId) {
        BukkitTask joinTask = joinSendTasks.remove(playerId);
        if (joinTask != null) joinTask.cancel();
    }

    /**
     * Self-heal a failed pack delivery by reacting to the client's own status
     * report. Some clients (notably heavily-modded ones) can still drop the pack
     * even after the deferred join send. RSPM kept no delivery state before, so
     * the only recovery was a manual {@code /rspm reload}; here we re-push our
     * pack a bounded number of times before giving up — no operator action, no
     * rejoin needed.
     *
     * <p>Cross-platform: driven by the stock Bukkit
     * {@link PlayerResourcePackStatusEvent}, matched by status name.</p>
     */
    public static void handleResourcePackStatus(PlayerResourcePackStatusEvent event) {
        Player player = event.getPlayer();
        UUID id = player.getUniqueId();
        if (BedrockChecker.isBedrock(player)) {
            cancelJoinTask(id);
            DELIVERY.newSession(id);
            return;
        }

        // Ignore reports for other plugins' packs (we tag ours with RESOURCE_PACK_UUID).
        UUID packId = event.getID();
        if (packId != null && !packId.equals(RESOURCE_PACK_UUID)) return;
        String status = event.getStatus().name();
        DELIVERY.status(id, status);
        switch (status) {
            case "SUCCESSFULLY_LOADED" -> NightbreakSetup.packModels(player, true);
            case "DECLINED", "FAILED_DOWNLOAD", "FAILED_RELOAD", "INVALID_URL", "DISCARDED" ->
                    NightbreakSetup.packModels(player, false);
        }
    }

    /**
     * The pack magmaguy.com is known to hold, tied to the session it was confirmed for. Also used to
     * recognise a reload that produced a byte-identical pack.
     */
    private static final RemotePublication REMOTE_PUBLICATION = new RemotePublication();

    private static final ConnectionTrouble REMOTE_TROUBLE = new ConnectionTrouble("Players who join now may get no resource"
            + " pack, unless this server hands it out itself.", Logger::warn, Logger::info);
    private static final ConnectionTrouble PORT_TROUBLE = new ConnectionTrouble("The proxy may not find this server's packs.",
            Logger::warn, Logger::info);
    private static final ConnectionTrouble RELAY_TROUBLE = new ConnectionTrouble("Bedrock players keep the last pack of this"
            + " server, if the proxy cannot open its pack port.", Logger::warn, Logger::info);

    /** Unexpected failures keep their stack trace. */
    private static void remoteFailed(String doing, Exception failure) {
        if (REMOTE_TROUBLE.failed(failure)) return;
        Logger.warn("Failed to communicate with magmaguy.com " + doing + "!");
        failure.printStackTrace();
    }

    public static void initialize() {
        initialize(() -> false);
    }

    /** @param runCancellation whether the check or merge that calls this was cancelled; nothing is started then */
    public static synchronized void initialize(BooleanSupplier runCancellation) {
        BooleanSupplier cancellation = runCancellation == null ? () -> false : runCancellation;
        if (cancellation.getAsBoolean()) return;
        File currentPack = Mix.getFinalResourcePack();
        javaPackRouteDescriptor = currentPack == null
                ? null
                : new PackHttpServer.FileRouteDescriptor(currentPack, Mix.getFinalSHA1());
        refreshBedrockPublicationAuthority();
        boolean javaDeliveryEnabled =
                DefaultConfig.isAutoHost() || DefaultConfig.isSelfHostForce();
        boolean networkModeActive = NetworkMode.isActive();
        if (!javaDeliveryEnabled && !networkModeActive) return;
        if (javaDeliveryEnabled) {
            startDeliveryServices();
            GamePortHosting.publish(Mix.getFinalSHA1(), currentPack);
            // Players who joined while there was nothing to serve, the first mix for one.
            gamePortListening();
            // A new pack reaches every player online, including those whose only route is their own: the first
            // publication of the lifecycle below reaches everyone only through a route that serves everyone.
            String sha1 = currentPack == null ? null : Mix.getFinalSHA1();
            String previous = lastJavaSha1;
            if (sha1 != null) lastJavaSha1 = sha1;
            if (previous != null && sha1 != null && !previous.equals(sha1)) runOnServerThread(DELIVERY::packChanged);
        }

        // A reload re-runs this path even when the pack did not change, and re-registering costs
        // two sequential round trips to the host (initialize, then sha1) before the second one
        // answers "already have it". That was most of what an admin waited through on /em reload.
        // If this JVM already published exactly this pack and still holds a live registration,
        // there is nothing to renegotiate — just re-offer it to whoever is online.
        // Deliberately not applied to self-hosting or network mode, which own extra state
        // (local HTTP server, relay uploads) that initialize() is responsible for rebuilding.
        if (done
                && rspUUID != null
                && remoteJavaAllowed()
                && !networkModeActive
                && selfHostedUrl == null
                && REMOTE_PUBLICATION.holds(rspUUID, Mix.getFinalSHA1())) {
            RSPLogger.detail("Resource pack is unchanged and already hosted; skipping re-registration.");
            LifecycleRun currentRun = lifecycleRun;
            if (currentRun != null) broadcastResourcePackSync(currentRun);
            return;
        }

        long generation = LIFECYCLE_GENERATION.incrementAndGet();
        LifecycleRun run = new LifecycleRun(generation,
                new RetryWindow(), new RetryWindow(), new ConcurrentHashMap<>(), new AtomicBoolean(),
                new RemoteAlternate());
        lifecycleRun = run;
        if (!run.active()) {
            LIFECYCLE_GENERATION.incrementAndGet();
            lifecycleRun = null;
            return;
        }

        firstUpload = true;
        announcedDelivery = false;
        done = false;
        rspUUID = null;
        REMOTE_PUBLICATION.forget();
        // An admin who reloads wants to see whether it works now.
        REMOTE_TROUBLE.forget();
        PORT_TROUBLE.forget();
        RELAY_TROUBLE.forget();
        remoteAlternateNote = null;
        SELF_HOST_RECHECK.reset();
        PROXY_ADDRESSES.newLifecycle();
        lastSelfHostServerFailure = null;
        // Reset the public-IP cache so /rspm reload re-detects (admin may have
        // moved the server to a new network between boots / reloads).
        cachedPublicIp = null;
        if (keepAlive != null) {
            keepAlive.cancel();
            keepAlive = null;
        }
        if (relayUploadTask != null) {
            relayUploadTask.cancel();
            relayUploadTask = null;
        }
        if (relayRetryTask != null) {
            relayRetryTask.cancel();
            relayRetryTask = null;
        }

        // Close any client lingering from a previous initialize() (e.g. /rspm reload).
        if (client != null) {
            try {
                client.abortInFlight();
                client.close();
            } catch (Exception ignored) {
            }
        }
        boolean needsClient = remoteJavaAllowed() || (javaDeliveryEnabled && DefaultConfig.isOutsideChecks())
                || (networkModeActive && networkServicesEnabled());
        client = needsClient ? new MagmaguyRspClient(ResourcePackManager.plugin.getLogger(),
                DEFAULT_SOCKET_TIMEOUT, UPLOAD_SOCKET_TIMEOUT, DataConfig.getUploadSecret()) : null;

        // In network mode, start the always-on backend HTTP server immediately so the
        // proxy plugin's NetworkSync can pull /bedrock.zip and /mappings.json from
        // the very first poll, even before this backend has produced any output.
        // The routes 404 cleanly until the underlying files appear.
        if (networkModeActive) {
            startBackendHttpServerIfNeeded(run);
            // Direct proxy delivery needs the local key too. Resolve it and report an unlinked
            // backend at startup even when no relay or registry task will run.
            NetworkMode.getNetworkKey();
            startBedrockRelayUploadTask(run);
        }

        // Network mode still needs the backend HTTP/relay path when remote Java
        // pack hosting is disabled. Do not accidentally upload or push the Java
        // pack in that configuration.
        if (!javaDeliveryEnabled || Mix.getFinalResourcePack() == null) return;
        if (javaHostingRoute() == JavaHostingRoute.LOCAL_ONLY) {
            // A private backend may never have a URL of its own. Offer to players already online
            // (including after reload) and keep them waiting for a matching signed proxy offer.
            broadcastResourcePackSync(run);
            if (!DefaultConfig.isSelfHostEnabled() || !canCheckSelfHost()) {
                lastSelfHostCheck = !DefaultConfig.isSelfHostEnabled() ? "off (selfHostEnabled: false)"
                        : "outside checks off and no explicit self-host address";
                return;
            }
        }
        RSPLogger.detail("Starting autohost!");

        keepAlive = new BukkitRunnable() {
            int counter = 0;
            long nextStillAliveNanos = System.nanoTime() + STILL_ALIVE_PERIOD_NANOS;

            @Override
            public void run() {
                // Bail before doing any blocking HTTP work if the plugin is
                // disabling. cancel() alone doesn't interrupt a task that's
                // already mid-execution; without this check, an in-flight
                // upload (10s+ blocking) keeps the task alive past onDisable
                // and Bukkit nags about un-shutdown async tasks.
                if (!run.active() || isCancelled()) {
                    cancel();
                    return;
                }

                if (!run.hostingRetry().tryStart()) return;
                try {
                    if (done) {
                        counter = 0;
                        // Remote hosting needs a periodic keep-alive. Self-hosting does not: the
                        // PackHttpServer remains live for this lifecycle and serves the current file
                        // directly. Falling through here when rspUUID is null used to re-run
                        // commitSelfHost() every 30 seconds, which re-sent the pack to every online
                        // Java player and left clients stuck in an endless resource-pack reload loop.
                        if (selfHostRecheckDue(SELF_HOST_RECHECK, done, selfHostedUrl != null,
                                selfHostRecheckApplies(run))) {
                            recheckSelfHost(run);
                        }
                        if (!remoteJavaAllowed() || rspUUID == null) return;
                        if (System.nanoTime() < nextStillAliveNanos) return;
                        try {
                            sendStillAlive(run);
                            nextStillAliveNanos = System.nanoTime() + STILL_ALIVE_PERIOD_NANOS;
                        } catch (Exception e) {
                            if (run.active()) {
                                rspUUID = null;
                                REMOTE_PUBLICATION.forget();
                                // With a self-hosted route in use, magmaguy.com was only the second
                                // route; losing it must not restart hosting or resend the pack.
                                if (selfHostedUrl == null) {
                                    done = false;
                                    remoteFailed("to keep the resource pack there", e);
                                }
                            }
                        }
                    } else {
                        checkFileExistence(run);
                        if (remoteJavaAllowed() && !done && rspUUID == null && counter % 10 == 0 && !REMOTE_TROUBLE.isGoingOn()) {
                            Logger.warn("Failed to connect to remote server to autohost the resource pack!");
                        }
                        counter++;
                    }
                } finally {
                    run.hostingRetry().finish(done);
                }
            }
        }.runTaskTimerAsynchronously(ResourcePackManager.plugin, 0, HOST_RETRY_PERIOD_TICKS);
    }

    /** Whether a failed self-host check is run again while players are served another way. */
    private static boolean selfHostRecheckApplies(LifecycleRun run) {
        return remoteJavaAllowed() && canCheckSelfHost()
                && selfHostRecheckApplies(NetworkMode.isActive(), run.remoteUploadRejected().get(),
                DefaultConfig.isSelfHostForce(), DefaultConfig.isPreferSelfHost(), DefaultConfig.isSelfHostEnabled());
    }

    /**
     * Failed self-host checks are retried only on a backend behind an RSPM proxy that prefers self-hosting and
     * has magmaguy.com serving its players. A standalone server checks once per lifecycle: its teardown closes
     * the pack web server, so each retry would bind the port again, and each asks magmaguy.com for an outside
     * request for the whole uptime. A pack over the upload limit already retries through its own loop.
     */
    static boolean selfHostRecheckApplies(boolean network, boolean uploadRejected, boolean selfHostForce,
                                          boolean preferSelfHost, boolean selfHostEnabled) {
        return network && !uploadRejected
                && resolveJavaHostingRoute(selfHostForce, preferSelfHost, selfHostEnabled, true) == JavaHostingRoute.SELF_HOST_FIRST;
    }

    /**
     * Whether a retry of the self-host check will actually run: one is planned, delivery is done (the retry
     * runs in the keep-alive branch), self-hosting is not in use yet, and retries apply here.
     */
    static boolean selfHostRetryPlanned(boolean planned, boolean done, boolean selfHostInUse, boolean applies) {
        return planned && done && !selfHostInUse && applies;
    }

    /** Whether the keep-alive loop runs the self-host check now: a retry is planned, as status says, and due. */
    static boolean selfHostRecheckDue(SelfHostRecheck recheck, boolean done, boolean selfHostInUse, boolean applies) {
        return selfHostRetryPlanned(recheck.nextAttemptMillis() >= 0, done, selfHostInUse, applies) && recheck.due();
    }

    /** When the next self-host check runs, as status shows it, or -1 when no retry will run. */
    static long nextSelfHostCheckMillis(long next, boolean done, boolean selfHostInUse, boolean applies) {
        return selfHostRetryPlanned(next >= 0, done, selfHostInUse, applies) ? next : -1L;
    }

    /** The warning for a pack web server that failed to start, or null when the same reason was warned already. */
    static String selfHostServerFailureWarning(String reason, String previousReason) {
        String failure = String.valueOf(reason);
        return failure.equals(previousReason) ? null : "Self-host fallback failed: " + reason;
    }

    /**
     * Runs the self-host check again while players get the pack another way. Only a change is logged:
     * a check that keeps failing stays quiet, as the first one did.
     */
    private static void recheckSelfHost(LifecycleRun run) {
        // A detection that failed earlier may work now; a detected address is kept for the lifecycle.
        Optional<String> detectedIp = cachedPublicIp;
        if (detectedIp != null && detectedIp.isEmpty()) cachedPublicIp = null;
        RSPLogger.detail("Running the self-host check again.");
        boolean passed = tryVerifiedSelfHost(run, false, true);
        if (!run.active()) return;
        if (passed) {
            RSPLogger.outcome("Self-hosting passes its checks now; players joining from here on get the pack from "
                    + selfHostedUrl + ".");
        } else {
            SELF_HOST_RECHECK.failed();
        }
    }

    /**
     * Adds a self-hosted route that passed a repeated check. Players already have the pack another way, so
     * nothing is sent again; anyone still waiting for a route gets this one.
     */
    private static void addSelfHostRoute(LifecycleRun run, String url, String label) {
        if (!run.active()) return;
        // The label first: a reader that sees the new URL then sees its label too.
        primarySelfLabel = label;
        selfHostedUrl = url;
        Bukkit.getScheduler().runTask(ResourcePackManager.plugin, () -> {
            if (run.active()) DELIVERY.routesChangedForAll();
        });
    }

    /** What a self-host check does with its result. */
    enum SelfHostApply {
        /** First check passed: self-hosting becomes the delivery and the pack is sent to online players. */
        COMMIT(true, false),
        /** A retry passed: the route is added for players still waiting; nobody is sent the pack again. */
        ADD_ROUTE(false, true),
        /** First check failed: self-hosting is torn down and the caller moves on to magmaguy.com. */
        TEAR_DOWN(false, false),
        /** A retry failed: the delivery players have, and {@code done}, stay as they are. */
        KEEP_DELIVERY(false, true);

        private final boolean resendsPack;
        private final boolean keepsDoneAndRemote;

        SelfHostApply(boolean resendsPack, boolean keepsDoneAndRemote) {
            this.resendsPack = resendsPack;
            this.keepsDoneAndRemote = keepsDoneAndRemote;
        }

        boolean resendsPack() {
            return resendsPack;
        }

        boolean keepsDoneAndRemote() {
            return keepsDoneAndRemote;
        }
    }

    static SelfHostApply selfHostApply(boolean recheck, boolean passed) {
        if (passed) return recheck ? SelfHostApply.ADD_ROUTE : SelfHostApply.COMMIT;
        return recheck ? SelfHostApply.KEEP_DELIVERY : SelfHostApply.TEAR_DOWN;
    }

    /**
     * The route used unchecked when magmaguy.com can neither host the pack nor run the outside check: the first
     * this server could download through its public URL. A host from the proxy's server list is never used this
     * way: it can resolve privately inside the host's network or work only through NAT loopback, so this
     * server reaching it says nothing about players reaching it.
     */
    static SelfHostRouteReport unverifiedFallback(List<SelfHostRouteReport> reports) {
        for (SelfHostRouteReport report : reports) {
            if (report.provenFromHere() && !report.fromProxy()) return report;
        }
        return null;
    }

    /** How the Java pack reaches players this lifecycle. */
    enum JavaHostingRoute {
        FORCED_SELF_HOST, LOCAL_ONLY, SELF_HOST_FIRST, REMOTE;

        boolean allowsRemote() {
            return this == SELF_HOST_FIRST || this == REMOTE;
        }
    }

    /** Selects Java delivery from hosting preferences; network topology owns HTTP lifetime separately. */
    static JavaHostingRoute resolveJavaHostingRoute(boolean selfHostForce,
                                                    boolean preferSelfHost,
                                                    boolean selfHostEnabled,
                                                    boolean remoteHosting) {
        if (selfHostForce) return JavaHostingRoute.FORCED_SELF_HOST;
        if (!remoteHosting) return JavaHostingRoute.LOCAL_ONLY;
        if (preferSelfHost && selfHostEnabled) return JavaHostingRoute.SELF_HOST_FIRST;
        return JavaHostingRoute.REMOTE;
    }

    /**
     * Whether the Minecraft port answers pack downloads: the listener hook, the pack published on it, and the
     * checks of the addresses players connected to.
     */
    static boolean shouldHostOnGamePort(boolean samePortHosting, boolean networkModeActive,
                                        boolean selfHostEnabled, boolean selfHostForce) {
        // selfHostEnabled: false opts out of self-hosting altogether; selfHostForce uses its one fixed address.
        return samePortHosting && !networkModeActive && selfHostEnabled && !selfHostForce;
    }

    private static boolean gamePortHostingAllowed() {
        return shouldHostOnGamePort(DefaultConfig.isSamePortHosting(), NetworkMode.isActive(),
                DefaultConfig.isSelfHostEnabled(), DefaultConfig.isSelfHostForce());
    }

    /**
     * Whether {@link #tearDownSelfHost()} may close the HTTP server. Standalone
     * it must (release the port); in network mode it must not — the same server
     * is the proxy-facing backend endpoint for {@code /bedrock.zip} and
     * {@code /mappings.json}, and a failed Java probe must not sever that.
     */
    static boolean shouldCloseServerOnTeardown(boolean networkModeActive) {
        return !networkModeActive;
    }

    private static void checkFileExistence(LifecycleRun run) {
        if (!run.active()) return;
        if (run.remoteUploadRejected().get()) {
            // Keep retrying verified self-hosting if it was temporarily unavailable,
            // without reopening a remote session or resending an oversized pack.
            fallbackToSelfHost(run);
            return;
        }
        JavaHostingRoute route = javaHostingRoute();

        // selfHostForce short-circuits everything — straight to self-host, no probe, no remote.
        if (route == JavaHostingRoute.FORCED_SELF_HOST) {
            fallbackToSelfHost(run);
            return;
        }
        if (route == JavaHostingRoute.LOCAL_ONLY) {
            tryVerifiedSelfHost(run, false);
            return;
        }

        // Self-host-first (the preferSelfHost default): commit only after the
        // reachability checks in tryVerifiedSelfHost pass, falling back
        // to remote upload when any layer fails. See resolveJavaHostingRoute for
        // why proxy topology deliberately plays no part in this decision.
        if (route == JavaHostingRoute.SELF_HOST_FIRST) {
            if (tryVerifiedSelfHost(run, false)) {
                return; // Self-host passed the reachability checks — we're done.
            }
            // Either the host looked non-routable, or the local HTTP server didn't
            // respond correctly to a localhost probe. Fall through to remote.
            RSPLogger.detail("Using magmaguy.com hosting for this resource pack.");
        }

        if (registerRemote(run)) {
            if (!run.active()) return;
            announceDelivery(run, "automatic hosting", MagmaguyRspClient.hostedPackUrl(rspUUID));
            done = true;
            // The self-host check above failed. Where retries apply, the next one runs while magmaguy.com serves
            // players. Startup runs again when magmaguy.com drops the session; each time the schedule starts fresh.
            if (selfHostRecheckApplies(run)) SELF_HOST_RECHECK.startupFailed();
            sendToOnlinePlayersIfFirstUpload(run);
        } else if (run.active()) {
            fallbackToSelfHost(run);
        }
    }

    /**
     * Makes magmaguy.com hold the current pack: opens or resumes the session, and uploads unless
     * the host already has these bytes. Changes no delivery state, so it serves both as the
     * main remote path and as the second route prepared when a client fails on self-hosting.
     *
     * @return true when magmaguy.com now serves the current pack
     */
    private static boolean registerRemote(LifecycleRun run) {
        synchronized (REMOTE_LOCK) {
            MagmaguyRspClient c = client;
            if (c == null || !run.active() || !remoteJavaAllowed()) return false;
            String sha1 = Mix.getFinalSHA1();
            if (REMOTE_PUBLICATION.holds(rspUUID, sha1)) return true;

            Optional<String> initResult;
            try {
                initResult = c.initialize(DataConfig.getRspUUID());
            } catch (IOException e) {
                if (!run.active()) return false;
                remoteFailed("to host the resource pack", e);
                rspUUID = null;
                return false;
            }
            if (!run.active()) return false;
            if (initResult.isEmpty()) {
                // It answered, so whatever is wrong now is no matter of the connection.
                REMOTE_TROUBLE.worked();
                rspUUID = null;
                RSPLogger.detail("No resource pack found on the server! Uploading resource pack to the server...");
                return false;
            }
            // A session opened or resumed here is not known to hold anything, whatever an earlier one was given:
            // only the check or the upload below says so.
            REMOTE_PUBLICATION.forget();
            rspUUID = initResult.get();
            DataConfig.setRspUUID(rspUUID);

            try {
                MagmaguyRspClient.Sha1Result sha1Result = c.sha1Check(rspUUID, sha1);
                if (!run.active()) return false;
                if (sha1Result.matched()) {
                    RSPLogger.detail("Remote server already has this resource pack!");
                    REMOTE_PUBLICATION.confirmed(rspUUID, sha1);
                    REMOTE_TROUBLE.worked();
                    return true;
                }
                if (sha1Result.errorOrNull() != null) {
                    // A structured error during the sha1 check: react before wasting a multi-MB
                    // upload. SESSION_NOT_FOUND clears rspUUID so the next attempt reinitializes.
                    handleUploadError(run, sha1Result.errorOrNull());
                    return false;
                }
                return uploadFile(run);
            } catch (IOException e) {
                if (!run.active()) return false;
                remoteFailed("to compare the resource pack", e);
                return false;
            }
        }
    }

    /**
     * Decides whether this server can serve the pack itself, and on which route.
     *
     * <p>Routes are tried in order: the Minecraft port itself (standalone servers, no second
     * port needed), then the separate self-host port or the admin's {@code selfHostExternalUrl}.
     * Each route gets the same three checks:</p>
     * <ol>
     *   <li><b>Inside.</b> This server downloads a sample of the pack from its own listener and
     *       compares it with the file. Catches a missing pack, a wrong route or a dead
     *       listener.</li>
     *   <li><b>Outside.</b> magmaguy.com requests the route carrying a one-time value, and this
     *       server watches for that request arriving ({@link RouteVerifier}). Only this
     *       establishes that players elsewhere can reach the route and that it is this server
     *       answering, not another machine on the same address.</li>
     *   <li><b>Own public address.</b> This server downloads the sample through the public URL.
     *       Failing here is not a verdict: many routers cannot reach their own public address
     *       (no NAT hairpin) while outside players connect fine. It decides only the cases the
     *       outside check could not, and is reported for the admin's information.</li>
     * </ol>
     *
     * <p>These checks cover this server's network and one outside vantage point. They cannot
     * establish reachability from every player's network; a client that fails anyway is moved
     * to another route (see {@link ClientDeliveries}). Forced self-hosting bypasses them.</p>
     *
     * @param remoteUnavailable {@code true} when remote hosting has already failed. If
     *                          magmaguy.com then can't run the outside check either, a route
     *                          this server can download through its public URL is used, since
     *                          the alternative is no pack at all.
     * @return {@code true} when a route passed and self-hosting is now active; {@code false}
     * when the caller should use remote hosting.
     */
    private static boolean tryVerifiedSelfHost(LifecycleRun run, boolean remoteUnavailable) {
        return tryVerifiedSelfHost(run, remoteUnavailable, false);
    }

    /**
     * @param recheck {@code true} when this runs again after a failed check while players are already served
     *                another way: a failure then leaves that delivery alone, and a pass adds the route
     *                without sending the pack again to players who have it.
     */
    private static boolean tryVerifiedSelfHost(LifecycleRun run, boolean remoteUnavailable, boolean recheck) {
        boolean passed = runSelfHostCheck(run, remoteUnavailable, recheck);
        // A failure is recorded where a retry will actually run: see recheckSelfHost and checkFileExistence.
        if (passed && run.active()) SELF_HOST_RECHECK.passed();
        return passed;
    }

    private static boolean canCheckSelfHost() {
        return DefaultConfig.isOutsideChecks() || !DefaultConfig.getSelfHostExternalHost().isBlank()
                || !DefaultConfig.getSelfHostExternalUrl().isBlank();
    }

    private static boolean runSelfHostCheck(LifecycleRun run, boolean remoteUnavailable, boolean recheck) {
        if (!run.active() || Mix.getFinalResourcePack() == null) return false;
        if (!DefaultConfig.isSelfHostEnabled()) {
            lastSelfHostCheck = "not attempted, selfHostEnabled is false";
            return false;
        }
        if (!canCheckSelfHost()) {
            lastSelfHostCheck = "outside checks off and no explicit self-host address";
            return false;
        }
        java.net.URI externalUrl;
        try {
            externalUrl = SelfHostPublicUrl.parse(DefaultConfig.getSelfHostExternalUrl());
        } catch (IllegalArgumentException exception) {
            Logger.warn(exception.getMessage());
            lastSelfHostCheck = "failed: " + exception.getMessage();
            return false;
        }
        // The hosts the pack link is checked on: an admin-set host alone, otherwise the detected public
        // address and, behind a proxy, the address the proxy's server list gives for this backend.
        List<String> hosts = List.of();
        String host = null;
        String detected = null;
        String configuredHost = DefaultConfig.getSelfHostExternalHost();
        // A proxy address that arrives after this point is not in this check; a failure retries it soon.
        SELF_HOST_RECHECK.attemptStarted();
        List<String> listedCandidates = DefaultConfig.isOutsideChecks() && NetworkMode.isActive()
                && (configuredHost == null || configuredHost.isBlank())
                ? PROXY_ADDRESSES.candidates() : List.of();
        if (externalUrl == null) {
            detected = resolveExternalHost(run);
            if (!run.active()) return false;
            hosts = SelfHostCandidates.fromProxies(configuredHost, detected, listedCandidates).stream()
                    .filter(candidate -> !isNonRoutableHost(candidate)).toList();
            if (hosts.isEmpty()) {
                RSPLogger.detail("Self-host check: local pack link is not public"
                        + formatOptionalDetail(detected) + ". This is OK.");
                lastSelfHostCheck = "failed: no public address for the pack link" + formatOptionalDetail(detected)
                        + ". Set selfHostExternalHost or selfHostExternalUrl.";
                selfHostRouteReports = List.of();
                tearDownSelfHost(selfHostApply(recheck, false).keepsDoneAndRemote());
                return false;
            }
            host = hosts.get(0);
        }
        // Nothing is announced to players until a route has passed.
        selfHostedUrl = null;
        File pack = Mix.getFinalResourcePack();
        String sha1 = GamePortPackService.normalizeSha1(Mix.getFinalSHA1());
        List<SelfHostRouteReport> reports = new ArrayList<>();
        SelfHostRouteReport chosen = null;

        if (externalUrl == null && sha1 != null && samePortHostingUsable()) {
            int port = Bukkit.getServer().getPort();
            String base = "http://" + urlHost(host) + ":" + port;
            SelfHostRouteReport report = checkRoute(run, SAME_PORT_LABEL,
                    base + GamePortPackService.packPath(sha1),
                    "http://" + localListenerHost() + ":" + port + GamePortPackService.packPath(sha1),
                    nonce -> base + GamePortPackService.VERIFY_PREFIX + nonce, pack)
                    .withFromProxy(fromProxy(host, listedCandidates, detected));
            if (!run.active()) return false;
            reports.add(report);
            if (report.accepted()) chosen = report;
        }
        if (chosen == null && ensureSelfHostServer(run) && selfPortUrl != null) {
            PackHttpServer server = selfHostServer;
            int port = server == null ? -1 : server.port();
            record CandidateRoute(String label, String url, boolean fromProxy) {
            }
            List<CandidateRoute> routes = new ArrayList<>();
            if (externalUrl != null) {
                routes.add(new CandidateRoute("selfHostExternalUrl", selfPortUrl, false));
            } else if (server != null) {
                for (String candidate : hosts) {
                    boolean listedByProxy = fromProxy(candidate, listedCandidates, detected);
                    routes.add(new CandidateRoute("self-host port " + port
                            + (listedByProxy ? ", address from the proxy" : ""), server.urlOn(candidate), listedByProxy));
                }
            }
            for (CandidateRoute route : routes) {
                String url = route.url();
                SelfHostRouteReport report = checkRoute(run, route.label(), url,
                        "http://127.0.0.1:" + port + "/rspm.zip",
                        nonce -> RouteVerifier.withQueryNonce(url, nonce), pack)
                        .withFromProxy(route.fromProxy());
                if (!run.active()) return false;
                reports.add(report);
                if (report.accepted()) {
                    chosen = report;
                    break;
                }
            }
        }
        if (!run.active()) return false;
        boolean usedUnverifiedFallback = false;
        if (chosen == null && remoteUnavailable) {
            chosen = unverifiedFallback(reports);
            usedUnverifiedFallback = chosen != null;
        }
        selfHostRouteReports = List.copyOf(reports);
        if (chosen == null) {
            RSPLogger.detail("Self-host check: no self-hosted route passed. This is OK.");
            lastSelfHostCheck = reports.isEmpty() ? "failed: no self-hosted route could be set up."
                    : "failed: " + describeFailures(reports);
            tearDownSelfHost(selfHostApply(recheck, false).keepsDoneAndRemote());
            return false;
        }
        if (SAME_PORT_LABEL.equals(chosen.label())) closeUnusedSelfHostServer();
        if (selfHostApply(recheck, true).resendsPack()) {
            commitSelfHost(run, chosen.url(), chosen.label());
        } else {
            addSelfHostRoute(run, chosen.url(), chosen.label());
        }
        if (usedUnverifiedFallback) {
            Logger.warn("magmaguy.com can't be reached, so the resource pack is self-hosted at " + chosen.url()
                    + " after this server downloaded it from that address. Players outside your network can't"
                    + " download it if the port isn't open to them.");
            lastSelfHostCheck = "passed locally, self-hosting at " + chosen.url()
                    + ". magmaguy.com was unreachable, so outside access is unverified.";
            return true;
        }
        RSPLogger.detail("Self-host checks passed; using " + chosen.label() + " at " + chosen.url());
        lastSelfHostCheck = "passed, " + chosen.label() + " at " + chosen.url() + " (" + chosen.note() + ")";
        return true;
    }

    /** Whether a candidate host came from a proxy's server list and not from this server's own detection. */
    static boolean fromProxy(String candidate, List<String> listedCandidates, String detected) {
        if (candidate == null || (detected != null && candidate.equalsIgnoreCase(detected.trim()))) return false;
        for (String listed : listedCandidates) {
            if (candidate.equalsIgnoreCase(listed)) return true;
        }
        return false;
    }

    /** Runs the three checks of {@link #tryVerifiedSelfHost} on one route. */
    private static SelfHostRouteReport checkRoute(LifecycleRun run, String label, String url, String localUrl,
                                                  java.util.function.Function<String, String> verificationUrl,
                                                  File pack) {
        String internal = packDownloadFailure(localUrl, pack);
        if (internal != null || !run.active()) {
            return new SelfHostRouteReport(label, url, internal, null, null, false, false,
                    "this server could not download the pack from its own listener ("
                            + (internal == null ? "interrupted" : internal) + ")");
        }
        if (!DefaultConfig.isOutsideChecks()) {
            // Only an explicit administrator address can reach this branch. Never publish a player claim
            // or a proxy-listed backend merely because the server can reach it from inside its own network.
            return locallyCheckedRoute(label, url, packDownloadFailure(url, pack));
        }
        MagmaguyRspClient c = client;
        RouteVerifier.Result outside = ROUTE_VERIFIER.verifyFromOutside(verificationUrl, c == null ? null : c::probe);
        if (!run.active()) return new SelfHostRouteReport(label, url, null, outside, null, false, false, "interrupted");
        RSPLogger.detail("Self-host check, " + label + ": outside check " + outside.outcome() + " — " + outside.detail());
        return decideRoute(label, url, outside, () -> packDownloadFailure(url, pack));
    }

    static SelfHostRouteReport locallyCheckedRoute(String label, String url, String failure) {
        return new SelfHostRouteReport(label, url, null, null, failure, failure == null, false,
                failure == null ? "outside checks off, configured address passed a local download check"
                        : "outside checks off, configured address failed a local download check (" + failure + ")");
    }

    /**
     * Turns the outside check into a verdict on one route. {@code ownFetch} downloads the pack
     * sample through the public URL from this server and returns why it failed, or null; it is
     * only run where its answer matters, and never decides against a route the outside check
     * confirmed.
     */
    static SelfHostRouteReport decideRoute(String label, String url, RouteVerifier.Result outside,
                                           java.util.function.Supplier<String> ownFetch) {
        switch (outside.outcome()) {
            case VERIFIED: {
                // Informational only: no hairpin is normal and does not affect outside players.
                String own = ownFetch.get();
                return new SelfHostRouteReport(label, url, null, outside, own, true, false, own == null
                        ? "an outside request arrived here"
                        : "an outside request arrived here; this server can't reach its own public address ("
                        + own + "), which some routers don't allow and outside players don't need");
            }
            case WRONG_DESTINATION: {
                // A reverse proxy or cache in front of the admin's own URL can serve the outside request
                // without passing it on. If outside players were served and this server gets its own pack
                // through that URL, the route is still ours. Anything else answering is another server.
                if (!"selfHostExternalUrl".equals(label) || !outside.outsideServed()) {
                    return new SelfHostRouteReport(label, url, null, outside, null, false, false,
                            "something answers on this address from outside, but it is not this server");
                }
                String own = ownFetch.get();
                return new SelfHostRouteReport(label, url, null, outside, own, own == null, false, own == null
                        ? "the address answers from outside and serves this pack to this server"
                        : "something answers on this address from outside, but it is not this server");
            }
            case BLOCKED:
                return new SelfHostRouteReport(label, url, null, outside, null, false, false, outside.detail());
            default: {
                String own = ownFetch.get();
                return new SelfHostRouteReport(label, url, null, outside, own, false, own == null,
                        outside.detail() + (own == null ? "; this server can download the pack from the address" : ""));
            }
        }
    }

    private static String describeFailures(List<SelfHostRouteReport> reports) {
        StringBuilder text = new StringBuilder();
        for (SelfHostRouteReport report : reports) {
            if (text.length() > 0) text.append(" ");
            text.append(report.label()).append(" at ").append(report.url()).append(": ").append(report.note()).append(".");
        }
        return text.toString();
    }

    /** Whether this server may answer pack downloads on its Minecraft port. */
    private static boolean samePortHostingUsable() {
        return gamePortHostingAllowed() && GamePortHosting.active();
    }

    /** The address this server's own listener answers on, for the inside check. */
    private static String localListenerHost() {
        String bound = Bukkit.getIp();
        if (bound == null || bound.isBlank() || bound.equals("0.0.0.0") || bound.equals("::")) return "127.0.0.1";
        return urlHost(bound);
    }

    private static String urlHost(String host) {
        String trimmed = host == null ? "" : host.trim();
        return trimmed.indexOf(':') >= 0 && !trimmed.startsWith("[") ? "[" + trimmed + "]" : trimmed;
    }

    /** Standalone only: releases the separate port once the Minecraft port carries the pack. */
    private static void closeUnusedSelfHostServer() {
        if (!shouldCloseServerOnTeardown(NetworkMode.isActive())) return;
        PackHttpServer server = selfHostServer;
        selfHostServer = null;
        selfPortUrl = null;
        if (server != null) {
            try {
                server.close();
            } catch (Exception ignored) {
                // expected during teardown
            }
        }
    }

    private static String formatOptionalDetail(String detail) {
        if (detail == null || detail.isBlank()) return "";
        return " (" + detail + ")";
    }

    /**
     * Fetch at most 1 KiB and compare it with the pack, rather than accepting a
     * HEAD response or an HTML error page as proof of delivery. Range-aware
     * proxies may return 206; servers ignoring Range may return 200. Neither
     * path reads the whole pack. Redirects are rejected conservatively.
     *
     * @return {@code null} when the URL served the pack, otherwise why it didn't
     */
    private static String packDownloadFailure(String url, File pack) {
        java.net.HttpURLConnection conn = null;
        try {
            if (pack == null || !pack.isFile() || pack.length() == 0) return "the merged pack file is missing";
            long packLength = pack.length();
            byte[] expected;
            try (InputStream input = Files.newInputStream(pack.toPath())) {
                expected = input.readNBytes((int) Math.min(1024, packLength));
            }
            if (expected.length == 0) return "the merged pack file is empty";
            java.net.URI uri = new java.net.URI(url);
            conn = (java.net.HttpURLConnection) uri.toURL().openConnection();
            conn.setRequestMethod("GET");
            conn.setInstanceFollowRedirects(false);
            conn.setUseCaches(false);
            conn.setRequestProperty("Range", "bytes=0-" + (expected.length - 1));
            conn.setRequestProperty("Accept-Encoding", "identity");
            conn.setConnectTimeout(3000);
            conn.setReadTimeout(3000);
            int code = conn.getResponseCode();
            long length = conn.getContentLengthLong();
            if (code != 200 && code != 206) {
                RSPLogger.detail("Self-host download check returned HTTP " + code + ".");
                return "HTTP " + code;
            }
            long expectedLength = code == 206 ? expected.length : packLength;
            String expectedRange = "bytes 0-" + (expected.length - 1) + "/" + packLength;
            if ((length >= 0 && length != expectedLength)
                    || (code == 206 && !expectedRange.equals(conn.getHeaderField("Content-Range")))) {
                RSPLogger.detail("Self-host download check returned an unexpected pack size or byte range.");
                return "unexpected pack size or byte range";
            }
            byte[] actual = new byte[expected.length];
            long deadline = System.nanoTime() + 3_000_000_000L;
            try (InputStream input = conn.getInputStream()) {
                int offset = 0;
                while (offset < actual.length) {
                    long remaining = deadline - System.nanoTime();
                    if (remaining <= 0) return "timed out reading the pack";
                    conn.setReadTimeout((int) Math.max(1, remaining / 1_000_000L));
                    int read = input.read(actual, offset, actual.length - offset);
                    if (read < 0) return "the connection closed before the pack arrived";
                    offset += read;
                }
            }
            if (!Arrays.equals(expected, actual)) {
                RSPLogger.detail("Self-host download check returned different data from the resource pack.");
                return "it served different data from the pack";
            }
            return null;
        } catch (java.io.IOException | java.net.URISyntaxException e) {
            RSPLogger.detail("Self-host download check failed"
                    + formatOptionalDetail(e.getMessage()) + ".");
            return e.getMessage() == null || e.getMessage().isBlank()
                    ? e.getClass().getSimpleName() : e.getMessage();
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /**
     * Tear down the self-host server we started speculatively before the
     * hybrid sanity checks failed, so the subsequent remote-upload path
     * doesn't accidentally announce a URL that nobody on the internet can
     * reach.
     *
     * <p>Resets {@link #selfHostedUrl} + {@link #done} so the caller's
     * remote-upload path can re-enter cleanly. Standalone, the server itself is
     * also closed (and its port released) — we'll re-create it on demand if a
     * later upload-failure path calls {@link #fallbackToSelfHost} again. In
     * network mode the server MUST survive: it doubles as the always-on backend
     * server the proxy pulls {@code /bedrock.zip} and {@code /mappings.json}
     * from, so a failed <em>Java</em> reachability probe only stops the Java
     * URL from being announced.</p>
     */
    private static void tearDownSelfHost() {
        tearDownSelfHost(false);
    }

    /**
     * @param keepDelivery {@code true} after a repeated check that failed while players are served another
     *                     way: that delivery stays as it is.
     */
    private static void tearDownSelfHost(boolean keepDelivery) {
        if (shouldCloseServerOnTeardown(NetworkMode.isActive())) {
            PackHttpServer server = selfHostServer;
            if (server != null) {
                try {
                    server.close();
                } catch (Exception ignored) {
                    // expected during teardown
                }
            }
            selfHostServer = null;
            selfPortUrl = null;
        }
        if (keepDelivery) return;
        selfHostedUrl = null;
        done = false;
    }

    /**
     * @return true if the host string is RFC1918, loopback, link-local, or
     * the unspecified address. Used to skip the reachability probe entirely
     * when the auto-detected host obviously isn't reachable from outside.
     */
    static boolean isNonRoutableHost(String host) {
        if (host == null || host.isBlank()) return true;
        String h = host.trim().toLowerCase(java.util.Locale.ROOT);
        if (h.startsWith("[") && h.endsWith("]") && h.length() > 2) {
            h = h.substring(1, h.length() - 1);
        }
        int zoneIndex = h.indexOf('%');
        if (zoneIndex >= 0) {
            h = h.substring(0, zoneIndex);
        }
        if (h.equals("localhost") || h.equals("0.0.0.0")) return true;
        if (h.startsWith("127.")) return true;
        if (h.startsWith("10.")) return true;
        if (h.startsWith("192.168.")) return true;
        if (h.startsWith("169.254.")) return true; // link-local
        // 172.16.0.0/12 → 172.16.* through 172.31.*
        if (h.startsWith("172.")) {
            String[] parts = h.split("\\.");
            if (parts.length >= 2) {
                try {
                    int second = Integer.parseInt(parts[1]);
                    if (second >= 16 && second <= 31) return true;
                } catch (NumberFormatException ignored) {}
            }
        }
        if (h.indexOf(':') >= 0) {
            try {
                java.net.InetAddress address = java.net.InetAddress.getByName(h);
                if (address.isAnyLocalAddress()
                        || address.isLoopbackAddress()
                        || address.isLinkLocalAddress()
                        || address.isSiteLocalAddress()) {
                    return true;
                }
                byte[] bytes = address.getAddress();
                // fc00::/7 — IPv6 unique-local addresses. InetAddress does not
                // classify these as site-local even though they are never
                // globally routable.
                return bytes.length == 16 && (bytes[0] & 0xfe) == 0xfc;
            } catch (java.net.UnknownHostException ignored) {
                // A malformed configured hostname is handled by the later URL
                // and reachability checks. It is not evidence of a private IP.
            }
        }
        return false;
    }

    /** @return true when the upload succeeded and magmaguy.com now serves the current pack */
    private static boolean uploadFile(LifecycleRun run) {
        // The session and the pack this upload is for: what gets confirmed below is exactly that pair.
        String session = rspUUID;
        String sha1 = Mix.getFinalSHA1();
        MagmaguyRspClient activeClient = client;
        if (!run.active() || !remoteJavaAllowed() || activeClient == null || session == null) return false;
        RSPLogger.detail("Uploading resource!");

        UploadResult result;
        try {
            result = activeClient.upload(session, Mix.getFinalResourcePack(), sha1);
        } catch (IOException e) {
            if (!run.active()) return false;
            remoteFailed("to upload the resource pack", e);
            return false;
        }

        if (!run.active()) return false;

        if (result.success()) {
            RSPLogger.detail("Uploaded resource pack for automatic hosting! url: " + result.urlOrNull());
            REMOTE_PUBLICATION.confirmed(session, sha1);
            REMOTE_TROUBLE.worked();
            return true;
        }
        handleUploadError(run, result.errorOrNull());
        return false;
    }

    private static void sendStillAlive(LifecycleRun run) throws IOException {
        MagmaguyRspClient activeClient = client;
        if (!run.active() || !remoteJavaAllowed() || activeClient == null || rspUUID == null) return;
        try {
            if (!activeClient.stillAlive(rspUUID)) {
                if (!run.active()) return;
                // Non-2xx — session may have expired. Reset UUID to trigger re-initialization.
                // With a self-hosted route in use this was only the second route: drop it quietly.
                rspUUID = null;
                REMOTE_PUBLICATION.forget();
                if (selfHostedUrl == null) done = false;
                return;
            }
            REMOTE_PUBLICATION.reported();
        } catch (IOException e) {
            if (!run.active()) return;
            throw e;
        }
    }

    /**
     * Saves a copy of what magmaguy.com holds for this server and its network, with the data policy. It asks
     * there also when the hosting settings are off, because the admin asked and earlier data may remain.
     *
     * @return one line for each kind of data, saying what was found
     */
    public static List<String> dataComplianceRequest() throws IOException {
        Path folder = Files.createDirectories(
                ResourcePackManager.plugin.getDataFolder().toPath().resolve("data_compliance"));
        List<String> found = new ArrayList<>();
        // A client of its own: the hosting client is closed and replaced by reloads, and absent when hosting is off.
        try (MagmaguyRspClient ownClient = new MagmaguyRspClient(
                ResourcePackManager.plugin.getLogger(), DEFAULT_SOCKET_TIMEOUT, UPLOAD_SOCKET_TIMEOUT,
                DataConfig.getUploadSecret())) {
            String session = rspUUID != null ? rspUUID : DataConfig.getRspUUID();
            Path data = folder.resolve("data.zip");
            Files.deleteIfExists(data);
            if (session != null && !session.isBlank()) {
                ownClient.downloadDataCompliance(session, data.toFile());
                try (ZipFile zip = new ZipFile(data.toFile())) {
                    if (zip.size() > 0) found.add("Java pack data: data.zip");
                }
                if (found.isEmpty()) Files.deleteIfExists(data);
            }
            if (found.isEmpty()) found.add("Java pack data: none stored");

            String networkKey = NetworkMode.isActive() ? NetworkMode.getNetworkKey() : null;
            if (networkKey != null) {
                List<String> stored = new ArrayList<>();
                for (MagmaguyRspClient.BedrockEndpoint port : ownClient.listBedrockEndpoints(networkKey)) {
                    stored.add("Port and address of server " + port.backendId() + ": Minecraft port " + port.mcPort()
                            + ", pack port " + port.httpPort() + ", IP address " + port.sourceIp() + ", selfHostExternalHost "
                            + port.publicHost() + ", renewed " + port.lastAnnouncedAt());
                }
                for (MagmaguyRspClient.BedrockRelayEntry file : ownClient.listBedrockRelay(networkKey)) {
                    stored.add("Bedrock file of server " + file.backendId() + ": " + file.kind() + ", " + file.sizeBytes()
                            + " bytes, SHA-1 " + file.sha1OrNull() + ", uploaded " + file.lastUploadedAt());
                }
                Files.write(folder.resolve("network.txt"), stored.isEmpty() ? List.of("Nothing is stored.") : stored);
                found.add("Bedrock files, ports and addresses of this network: "
                        + (stored.isEmpty() ? "none stored" : stored.size() + " entries in network.txt"));
            }
        }
        try (InputStream policy = ResourcePackManager.plugin.getResource("ReadMe.txt")) {
            if (policy != null) Files.copy(policy, folder.resolve("ReadMe.md"), StandardCopyOption.REPLACE_EXISTING);
        }
        return found;
    }

    public static synchronized void shutdown() {
        // Invalidate every task before cancelling/aborting it. Any runnable that
        // was already inside blocking I/O will fail its post-I/O generation check
        // and cannot resurrect hosting state in the next enable cycle.
        LIFECYCLE_GENERATION.incrementAndGet();
        lifecycleRun = null;
        BEDROCK_PUBLICATION_GENERATION.incrementAndGet();
        bedrockPublicationAuthorized = false;
        for (BukkitTask task : joinSendTasks.values()) task.cancel();
        joinSendTasks.clear();
        playerSessionGenerations.clear();
        // A reload disables and enables the plugin with the same players online. The pack is sent
        // again to everyone, as a reload always did, except to players who declined it; where
        // each player connected stays known. Every resend scheduled before is cancelled.
        DELIVERY.restart();
        joinSendDeferred.clear();
        proxyJavaDeliverySeen = false;
        heldOffers.clear();
        PROXY_ADDRESSES.dropHeld();
        remoteAlternateNote = null;
        selfHostRouteReports = List.of();
        if (stallWatchTask != null) {
            stallWatchTask.cancel();
            stallWatchTask = null;
        }
        GamePortHosting.stop();
        playerHostRoutes = null;
        // Cleared so that a re-enable does a full registration again. The skip in initialize()
        // assumes the keepAlive task below is still running; leaving this set across a shutdown
        // would skip re-registering and leave the host entry with nothing keeping it alive.
        REMOTE_PUBLICATION.forget();
        announcedDelivery = false;
        if (keepAlive != null) keepAlive.cancel();
        if (relayUploadTask != null) {
            relayUploadTask.cancel();
            relayUploadTask = null;
        }
        if (relayRetryTask != null) {
            relayRetryTask.cancel();
            relayRetryTask = null;
        }
        MagmaguyRspClient c = client;
        if (c != null) c.abortInFlight();
        // Best-effort: drop this backend's relay entry on clean shutdown so
        // the proxy stops seeing it immediately rather than waiting up to
        // 30 min for TTL. The client uses a dedicated two-second request here;
        // if it fails, the hoster's TTL sweep will catch up.
        if (NetworkMode.isActive() && backendId != null && DefaultConfig.isRemoteHosting()
                && !MagmaguyRspClient.isRemoteRelayDisabled()) {
            try {
                String networkKey = NetworkMode.getNetworkKey();
                if (networkKey != null && !networkKey.isBlank() && !NetworkMode.isKeyUnconfirmed()) {
                    // This client is deliberately independent of the already
                    // aborted lifecycle client above. Keep the shutdown delete
                    // bounded and serialized with any upload that is finishing.
                    try (MagmaguyRspClient deleteClient = new MagmaguyRspClient(
                            ResourcePackManager.plugin.getLogger(), 2, 2)) {
                        if (RELAY_IO_LOCK.tryLock(250, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                            try { deleteClient.deleteBedrockRelayOnShutdown(networkKey, backendId); }
                            finally { RELAY_IO_LOCK.unlock(); }
                        }
                    }
                }
            } catch (Exception ignored) {
                // One bounded attempt only on shutdown; TTL covers us.
            }
        }
        // Abort any in-flight HTTP request (initialize / sha1 / upload). Without
        // this, a multi-MB upload can keep the async task alive past onDisable
        // and Bukkit nags about un-shutdown async tasks.
        if (c != null) {
            try {
                c.close();
            } catch (Exception ignored) {
            }
            client = null;
        }
        if (selfHostServer != null) {
            try {
                selfHostServer.close();
            } catch (Exception ignored) {
            }
            selfHostServer = null;
        }
        selfHostedUrl = null;
        selfPortUrl = null;
        lastSelfHostCheck = null;
        javaPackRouteDescriptor = null;
        bedrockPackRouteDescriptor = null;
        done = false;
        rspUUID = null;
    }

    /**
     * Start the recurring Bedrock relay upload in network mode. Runs immediately
     * (so the first proxy poll has something to fetch) and then every
     * {@link #RELAY_UPLOAD_PERIOD_TICKS} ticks. Skipped silently if the Bedrock
     * conversion output files aren't on disk yet — a later tick will succeed
     * once {@code BedrockConversion.generate} has run.
     *
     * <p>The relay is a bridge for setups where the proxy can't directly reach
     * this backend's HTTP port (typical of shared / managed Minecraft hosting
     * where the MC port is exposed but adjacent ports are firewalled). On a
     * dedicated host where direct fetch works, the relay entries are simply
     * never used by the proxy — they expire on the hoster after 30 min idle
     * and the only cost is the periodic upload of a small Bedrock zip.</p>
     */
    private static void startBedrockRelayUploadTask(LifecycleRun run) {
        if (!networkServicesEnabled()) return;
        if (relayUploadTask != null) return;
        ensureBackendId();
        relayUploadTask = new BukkitRunnable() {
            @Override
            public void run() {
                if (!run.active() || isCancelled()) {
                    cancel();
                    return;
                }
                requestRelayReconcile(run, BEDROCK_PUBLICATION_GENERATION.get());
            }
        }.runTaskTimerAsynchronously(ResourcePackManager.plugin, 1L, RELAY_UPLOAD_PERIOD_TICKS);
    }

    /**
     * Called by the mix pipeline immediately after {@code BedrockConversion.generate()}
     * produces fresh output. Because Java hosting now starts BEFORE Bedrock conversion
     * (so Java clients don't wait on it), {@link #initialize()} — and with it the
     * recurring relay task's first tick — runs while the Bedrock files don't exist yet.
     * Without this explicit push, the relay would skip and not retry for ~25 min,
     * delaying the proxy's view of this backend's Bedrock content. No-op in standalone
     * mode (no network key) and harmless if the relay task isn't running.
     */
    public static void publishBedrockOutputs() {
        refreshBedrockPublicationAuthority();
        long publicationGeneration = BEDROCK_PUBLICATION_GENERATION.incrementAndGet();
        bedrockPublicationAuthorized = bedrockPackRouteDescriptor != null
                && DefaultConfig.isBedrockConversionEnabled();
        LifecycleRun run = lifecycleRun;
        if (run != null && run.active() && NetworkMode.isActive()) {
            requestRelayReconcile(run, publicationGeneration);
        }
    }

    /**
     * Withdraws both relay artifacts after an ordinary conversion failure. The
     * conversion may have been unable to delete a locked local file, so this is
     * deliberately unconditional instead of deriving relay state from disk.
     * Cancellation does not call this path and therefore retains last-good data.
     */
    public static void withdrawBedrockOutputs() {
        bedrockPackRouteDescriptor = null;
        bedrockPublicationAuthorized = false;
        long publicationGeneration = BEDROCK_PUBLICATION_GENERATION.incrementAndGet();
        LifecycleRun run = lifecycleRun;
        if (run != null && run.active() && NetworkMode.isActive()) {
            requestRelayReconcile(run, publicationGeneration);
        }
    }

    /**
     * One-shot push of bedrock.zip + mappings.json to the relay. Called by the
     * recurring relay task and on demand via {@link #publishBedrockOutputs()} after
     * a fresh BedrockConversion.
     */
    private static void requestRelayReconcile(LifecycleRun run, long publicationGeneration) {
        if (!networkServicesEnabled() || !run.active()) return;
        Bukkit.getScheduler().runTaskAsynchronously(ResourcePackManager.plugin,
                () -> reconcileRelay(run, publicationGeneration));
    }

    private static void reconcileRelay(LifecycleRun run, long requestedGeneration) {
        if (!run.active() || requestedGeneration != BEDROCK_PUBLICATION_GENERATION.get()) return;
        if (!run.relayRetry().tryStart()) {
            scheduleRelayRetry(run, requestedGeneration);
            return;
        }
        boolean success = false;
        try {
            success = reconcileRelayOnce(run, requestedGeneration);
        } finally {
            run.relayRetry().finish(success);
            if (!success && run.active()
                    && requestedGeneration == BEDROCK_PUBLICATION_GENERATION.get()) {
                scheduleRelayRetry(run, requestedGeneration);
            }
        }
    }

    private record RelayReceipt(String sha1, long validUntilNanos) {}

    private static boolean uploadRelayIfNeeded(LifecycleRun run, MagmaguyRspClient relayClient,
                                                String networkKey, String id, String kind,
                                                File file, String sha1) throws IOException {
        RelayReceipt receipt = run.relayReceipts().get(kind);
        if (receipt != null && sha1 != null && sha1.equals(receipt.sha1())
                && System.nanoTime() < receipt.validUntilNanos()) return true;
        if (relayClient.uploadBedrockRelay(networkKey, id, kind, file, sha1).isEmpty()) return false;
        // Preserve successful pieces of a publication across retries. Refresh before
        // the hoster's 30-minute TTL; the ordinary 25-minute renewal still uploads.
        run.relayReceipts().put(kind, new RelayReceipt(sha1,
                System.nanoTime() + 20L * 60L * 1_000_000_000L));
        return true;
    }

    /**
     * Whether this backend uses magmaguy.com to reach its proxy at all. With remoteHosting off the admin
     * asked to keep the server's data to itself, so its port is not registered either.
     */
    private static boolean networkServicesEnabled() {
        return !MagmaguyRspClient.isRemoteRelayDisabled() && DefaultConfig.isRemoteHosting();
    }

    /**
     * Whether magmaguy.com is told this backend's ports and address, so that the proxy finds its pack port.
     * That is needed for a Bedrock pack that comes from the relay and for a port the admin chose; the proxy
     * works out every other port from its own offset. What is stored, and for how long, is in ReadMe.txt.
     */
    private static boolean registersPort() {
        return networkServicesEnabled() && DefaultConfig.isEndpointRegistry()
                && (bedrockPublicationAuthorized || DefaultConfig.getSelfHostPort() != -1);
    }

    private static boolean reconcileRelayOnce(LifecycleRun run, long requestedGeneration) {
        boolean retry = false;
        RELAY_IO_LOCK.lock();
        try {
            if (!run.active()
                    || requestedGeneration != BEDROCK_PUBLICATION_GENERATION.get()
                    || !networkServicesEnabled()) return false;
            MagmaguyRspClient relayClient = client;
            String id = backendId;
            String networkKey = NetworkMode.getNetworkKey();
            if (relayClient == null || id == null || networkKey == null || networkKey.isBlank()) return false;
            if (NetworkMode.isKeyUnconfirmed()) {
                explainMissingRegistration();
                return true; // nothing to repeat: confirming the key starts this again
            }

            if (!bedrockPublicationAuthorized) {
                run.relayReceipts().clear();
                retry = withdrawRelay(relayClient, networkKey, id);
            } else {
                File outputDir = new File(ResourcePackManager.plugin.getDataFolder(), "output");
                BedrockOutputPublication.Snapshot publication = BedrockOutputPublication.current(outputDir);
                if (publication == null) {
                    if (requestedGeneration == BEDROCK_PUBLICATION_GENERATION.get()) {
                        run.relayReceipts().clear();
                        bedrockPublicationAuthorized = false;
                        bedrockPackRouteDescriptor = null;
                        retry = withdrawRelay(relayClient, networkKey, id);
                    }
                } else {
                    boolean registered = registerPort(relayClient, networkKey);
                    if (!run.active() || requestedGeneration != BEDROCK_PUBLICATION_GENERATION.get()) return false;

                    try {
                        // The ZIP embeds the complete set manifest and is uploaded
                        // last as the commit artifact. Until it changes, a new
                        // mappings entry cannot match the old ZIP manifest.
                        boolean sidecarReady;
                        boolean sidecarRetryable = true;
                        if (publication.hasMappings()) {
                            sidecarReady = uploadRelayIfNeeded(run, relayClient, networkKey, id, "mappings",
                                    publication.mappings(), publication.mappingsSha1());
                        } else {
                            run.relayReceipts().remove("mappings");
                            MagmaguyRspClient.RelayDeleteResult deletion =
                                    relayClient.deleteBedrockRelay(
                                            networkKey, id, "mappings");
                            sidecarReady = deletion.confirmed();
                            sidecarRetryable = deletion.retryable();
                        }
                        if (!sidecarReady) {
                            retry = sidecarRetryable;
                        } else if (!run.active()
                                || requestedGeneration != BEDROCK_PUBLICATION_GENERATION.get()) {
                            return false;
                        } else {
                            boolean zipCommitted = uploadRelayIfNeeded(run, relayClient, networkKey, id, "zip",
                                    publication.pack(), publication.packSha1());
                            retry = !zipCommitted || !registered;
                            if (zipCommitted) RELAY_TROUBLE.worked();
                            if (zipCommitted) RSPLogger.detail(
                                    "Pushed authoritative Bedrock artifact set to relay for proxy fallback.");
                        }
                    } catch (IOException e) {
                        if (run.active() && !RELAY_TROUBLE.failed(e))
                            Logger.warn("Bedrock relay artifact-set upload failed: " + e.getMessage());
                        retry = true;
                    }
                }
            }
        } finally {
            RELAY_IO_LOCK.unlock();
        }
        return !retry;
    }

    /** When a registration was first left out, or null. */
    private static Long unregisteredSinceNanos;
    private static boolean missingRegistrationExplained;

    /** Said once, and only later: a proxy with this version that reaches this server directly has confirmed the key within minutes. */
    private static void explainMissingRegistration() {
        if (!registersPort() || missingRegistrationExplained) return;
        long now = System.nanoTime();
        if (unregisteredSinceNanos == null) unregisteredSinceNanos = now;
        if (now - unregisteredSinceNanos < 16L * 60L * 1_000_000_000L) return;
        missingRegistrationExplained = true;
        PackHttpServer server = selfHostServer;
        Logger.warn("The proxy has not confirmed this server's network key yet, so its pack port "
                + (server == null ? "" : server.port() + " ") + "and Bedrock pack are not registered with magmaguy.com.");
        Logger.warn("Update ResourcePackManager on the proxy too. It then confirms the key by itself, unless something");
        Logger.warn("between the proxy and this server adds PROXY lines.");
        Logger.warn("If '/rspm status' shows the same key fingerprint here and on the proxy, delete the line");
        Logger.warn("networkKeyUnconfirmed from plugins/ResourcePackManager/data.yml and run /rspm reload.");
    }

    /**
     * Deletes this backend's Bedrock files from the relay, and registers the port of one the proxy needs it for.
     * A deletion that names no kind of file also deletes the registration.
     *
     * @return whether to try again
     */
    private static boolean withdrawRelay(MagmaguyRspClient relayClient, String networkKey, String id) {
        if (!registersPort()) return isRetryable(relayClient.deleteBedrockRelay(networkKey, id, null));
        boolean retry = isRetryable(relayClient.deleteBedrockRelay(networkKey, id, "zip"));
        retry |= isRetryable(relayClient.deleteBedrockRelay(networkKey, id, "mappings"));
        return !registerPort(relayClient, networkKey) || retry;
    }

    private static boolean isRetryable(MagmaguyRspClient.RelayDeleteResult deletion) {
        return !deletion.confirmed() && deletion.retryable();
    }

    private static synchronized void scheduleRelayRetry(LifecycleRun run, long publicationGeneration) {
        if (!run.active()
                || publicationGeneration != BEDROCK_PUBLICATION_GENERATION.get()) return;
        if (relayRetryTask != null) relayRetryTask.cancel();
        AtomicReference<BukkitTask> ownTask = new AtomicReference<>();
        BukkitTask task = Bukkit.getScheduler().runTaskLaterAsynchronously(
                ResourcePackManager.plugin,
                () -> {
                    synchronized (AutoHost.class) {
                        if (relayRetryTask == ownTask.get()) relayRetryTask = null;
                    }
                    if (run.active()
                            && publicationGeneration == BEDROCK_PUBLICATION_GENERATION.get()) {
                        reconcileRelay(run, publicationGeneration);
                    }
                },
                run.relayRetry().remainingTicks());
        ownTask.set(task);
        relayRetryTask = task;
    }

    private static void refreshBedrockPublicationAuthority() {
        File outputDir = new File(ResourcePackManager.plugin.getDataFolder(), "output");
        BedrockOutputPublication.Snapshot publication = DefaultConfig.isBedrockConversionEnabled()
                ? BedrockOutputPublication.servable(outputDir)
                : null;
        if (publication == null) {
            bedrockPackRouteDescriptor = null;
            bedrockPublicationAuthorized = false;
            return;
        }
        bedrockPackRouteDescriptor = new PackHttpServer.FileRouteDescriptor(
                publication.pack(), publication.packSha1());
        bedrockPublicationAuthorized = true;
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    /**
     * Notify a player + the operator when {@link #sendResourcePack} fired before
     * the pack is ready (mix still running, upload not yet succeeded). The player
     * will get the pack automatically once {@link #sendToOnlinePlayersIfFirstUpload}
     * fires — they don't need to rejoin — but they need to KNOW the pack is
     * still being built rather than silently see no prompt and assume the server
     * is broken or the plugin is misconfigured.
     *
     * <p>This is the ROOT-CAUSE warning for "no resource pack visible on this
     * server." If the backend's pack isn't built yet, neither Java nor Bedrock
     * delivery can ever succeed — so the operator should see this BEFORE chasing
     * the Bedrock-side "pack not ready" modal Geyser fires on the proxy.</p>
     */
    private static void warnPackNotReady(Player player) {
        // A pack over the automatic hosting limit is never uploaded, so only working self-hosting
        // can deliver it and no amount of waiting will.
        boolean blocked = isRemoteUploadRejected() && selfHostedUrl == null;
        // Operator-facing: loud console banner so it's hard to miss.
        Logger.warn("=====================================================================");
        Logger.warn("⚠  RSPM: '" + player.getName() + "' joined before the resource pack is ready.");
        Logger.warn("⚠  Pack state: mixed=" + (Mix.getFinalResourcePack() != null)
                + ", uploadedOrSelfHosted=" + (done || selfHostedUrl != null));
        Logger.warn("⚠  Effect: they're connected with NO resource pack right now.");
        if (blocked) {
            File pack = Mix.getFinalResourcePack();
            Logger.warn("⚠  Cause: the pack" + (pack == null ? "" : " (" + megabytes(pack.length()) + " MB)")
                    + " is over the " + megabytes(MagmaguyRspClient.MAX_JAVA_UPLOAD_BYTES)
                    + " MB limit for automatic hosting,");
            Logger.warn("⚠         and self-hosting is not serving it either.");
            Logger.warn("⚠  Self-host check: " + (lastSelfHostCheck == null ? "not run yet." : lastSelfHostCheck));
            Logger.warn("⚠  Fix: make self-hosting reachable (selfHostPort in config.yml, checked by");
            Logger.warn("⚠       /rspm status) or shrink the pack below the limit, then run /rspm reload.");
        } else {
            Logger.warn("⚠  Auto-recovery: they'll receive the pack automatically as soon as");
            Logger.warn("⚠                 mixing+upload finish (typically <30s after boot).");
            Logger.warn("⚠                 No need for them to rejoin.");
        }
        Logger.warn("=====================================================================");

        // Admin-facing: deferred 1 tick so the join greeting/welcome messages
        // don't shove our warning off-screen. Regular players never see this —
        // the pack arrives automatically either way, so the chat copy is a
        // staff diagnostic, not a player notice.
        Bukkit.getScheduler().runTaskLater(ResourcePackManager.plugin, () -> {
            if (!player.isOnline()) return;
            if (!player.isOp() && !player.hasPermission("resourcepackmanager.*")) return;
            if (blocked) {
                player.sendMessage("§c§l⚠ §e§l[RSPM] §r§eThe resource pack is too large for automatic hosting,"
                        + " and self-hosting isn't serving it.");
                player.sendMessage("§7Nobody gets the pack until that changes. See the console or /rspm status.");
                return;
            }
            player.sendMessage("§c§l⚠ §e§l[RSPM] §r§eResource pack still building on this server.");
            player.sendMessage("§7You'll receive it automatically in a few seconds — no need to rejoin.");
        }, 20L);
    }

    private static String megabytes(long bytes) {
        return String.format(Locale.ROOT, "%.1f", bytes / 1_000_000.0);
    }

    /**
     * On first success after (re)initialize(), push the pack to any players
     * already online — covers the /reload scenario where players don't trigger
     * a fresh PlayerJoinEvent.
     */
    private static void sendToOnlinePlayersIfFirstUpload(LifecycleRun run) {
        if (!run.active()) return;
        if (firstUpload) {
            broadcastResourcePackSync(run);
            firstUpload = false;
        } else {
            // Hosting was re-registered later in this lifecycle (an expired session, for one).
            // Everyone who already had the pack keeps it: players held back meanwhile are offered it, and a
            // delivery under way, or waiting for a route after a failure, gets the route.
            Bukkit.getScheduler().runTask(ResourcePackManager.plugin, () -> {
                if (!run.active()) return;
                DELIVERY.routesChangedForAll();
            });
        }
    }

    /**
     * Broadcast the current pack to all online players on the main thread.
     * Player#addResourcePack / setResourcePack are sync-only per the Spigot API
     * contract; callers from async contexts (the keep-alive runnable, upload
     * error paths) must hop to the main thread before iterating online players.
     */
    private static void broadcastResourcePackSync(LifecycleRun run) {
        if (!run.active()) return;
        Bukkit.getScheduler().runTask(ResourcePackManager.plugin, () -> {
            if (!run.active()) return;
            for (Player p : Bukkit.getOnlinePlayers()) {
                sendResourcePack(p);
            }
        });
    }

    /**
     * Apply orchestration-level reactions to an upload error returned by the
     * client (e.g. resetting {@link #rspUUID} on {@code SESSION_NOT_FOUND} so
     * the next keep-alive tick reinitializes the session). The client itself
     * has already emitted detailed log lines for the operator.
     */
    private static void handleUploadError(LifecycleRun run, RspError error) {
        if (!run.active() || error == null) return;
        String code = error.code();
        if (code != null && code.equals("SESSION_NOT_FOUND")) {
            rspUUID = null; // Trigger re-initialization on next keep-alive tick
            REMOTE_PUBLICATION.forget();
        } else if ("FILE_TOO_LARGE".equals(code)) {
            // Retrying cannot make this pack fit. The caller still tries the
            // existing self-host fallback, which has no remote upload limit.
            run.remoteUploadRejected().set(true);
        }
    }

    /**
     * Start a local HTTP server (or reuse an already-running one) that serves
     * the current {@link Mix#getFinalResourcePack()} zip. Called from any
     * upload-error path and from the {@code selfHostForce} short-circuit.
     * Automatic fallback uses the same verification as self-host-first, except
     * that a magmaguy.com outage cannot block it: remote hosting has just failed,
     * so the local download checks are enough. Only the explicit force setting
     * may skip those too.
     *
     * <p>The server is started once and left running for the plugin's lifetime;
     * {@code PackHttpServer} reads the file per-request, so a re-mix that
     * rewrites the same zip path is picked up automatically without
     * restarting the server.</p>
     *
     * @return {@code true} if a server is now serving the pack (whether newly
     * started or already running), {@code false} if self-host is disabled,
     * the pack file is missing, the port is unavailable, or verification fails.
     */
    private static boolean fallbackToSelfHost(LifecycleRun run) {
        if (!DefaultConfig.isSelfHostForce()) return tryVerifiedSelfHost(run, true);
        if (!run.active() || !ensureSelfHostServer(run) || selfPortUrl == null) return false;
        if (!run.active()) return false;
        selfHostRouteReports = List.of();
        commitSelfHost(run, selfPortUrl, "self-hosting (forced)");
        lastSelfHostCheck = "skipped because selfHostForce is on, self-hosting unverified at " + selfHostedUrl;
        return true;
    }

    /**
     * Ensure the self-host {@link PackHttpServer} is running and {@link #selfHostedUrl}
     * is populated, WITHOUT marking {@link #done} or broadcasting to players.
     *
     * <p>Split out from {@link #fallbackToSelfHost()} so {@link #tryVerifiedSelfHost()}
     * can stand the server up purely to <em>probe</em> it (localhost + external
     * reachability) before deciding whether to commit. The previous code broadcast
     * the unverified self-host URL to every online player the moment the server
     * bound, then — if the reachability probe failed — tore it down and re-announced
     * the remote URL seconds later. Players saw a broken pack send followed by the
     * real one. Broadcasting is now deferred to {@link #commitSelfHost()}, which the
     * caller only invokes once the URL is proven reachable.</p>
     *
     * @return {@code true} if a server is serving the pack (newly started or reused),
     * {@code false} if self-host is disabled, the pack is missing, or the port is in use.
     */
    private static boolean ensureSelfHostServer(LifecycleRun run) {
        if (!run.active()) return false;
        if (!DefaultConfig.isSelfHostEnabled() && !DefaultConfig.isSelfHostForce()) return false;
        File pack = Mix.getFinalResourcePack();
        if (pack == null) return false;
        java.net.URI externalUrl;
        try {
            externalUrl = SelfHostPublicUrl.parse(DefaultConfig.getSelfHostExternalUrl());
        } catch (IllegalArgumentException exception) {
            Logger.warn(exception.getMessage());
            return false;
        }
        // In network mode the server may already be running (started by
        // startBackendHttpServerIfNeeded for the Bedrock-output routes). Reuse it.
        if (selfHostServer != null) {
            if (!run.active()) return false;
            String url = selfHostUrl(run, selfHostServer, externalUrl);
            if (!run.active() || url == null) return false;
            selfPortUrl = url;
            return true;
        }
        try {
            int port = resolveHttpPort();
            PackHttpServer server = startPackHttpServer(port);
            if (!run.active()) {
                server.close();
                return false;
            }
            selfHostServer = server;
            String url = selfHostUrl(run, server, externalUrl);
            if (!run.active() || url == null) {
                server.close();
                selfHostServer = null;
                return false;
            }
            selfPortUrl = url;
            lastSelfHostServerFailure = null;
            if (NetworkMode.isActive()) {
                // The port was taken when the plugin started. The proxy uses the same server.
                registerBedrockOutputRoutes(server);
                requestRelayReconcile(run, BEDROCK_PUBLICATION_GENERATION.get());
            }
            return true;
        } catch (IOException e) {
            // A retry that hits the same failure again stays quiet; a new reason is reported.
            String warning = selfHostServerFailureWarning(e.getMessage(), lastSelfHostServerFailure);
            if (warning != null) Logger.warn(warning);
            lastSelfHostServerFailure = String.valueOf(e.getMessage());
            lastSelfHostCheck = "failed: could not start the pack web server" + formatOptionalDetail(e.getMessage()) + ".";
            return false;
        }
    }

    private static String selfHostUrl(LifecycleRun run, PackHttpServer server, java.net.URI externalUrl) {
        if (externalUrl != null) return externalUrl.toASCIIString();
        String host = resolveExternalHost(run);
        return host == null ? null : server.urlOn(host);
    }

    /**
     * Mark self-host as the active delivery path and push the (already-verified)
     * URL to every online player. Only call after {@link #ensureSelfHostServer()}
     * succeeded AND the URL passed its reachability checks.
     */
    private static void commitSelfHost(LifecycleRun run, String url, String label) {
        if (!run.active()) return;
        // The label first: a reader that sees the new URL then sees its label too.
        primarySelfLabel = label;
        selfHostedUrl = url;
        announceDelivery(run, SAME_PORT_LABEL.equals(label) ? "self-hosting on the Minecraft port" : "self-hosting", url);
        done = true;
        broadcastResourcePackSync(run);
    }

    /**
     * Network-mode only: start a {@link PackHttpServer} immediately so the
     * proxy plugin's NetworkSync can pull this backend's Bedrock-conversion
     * outputs from the very first poll, even before this backend has produced
     * any output. The pack-zip route 404s until {@link Mix#getFinalResourcePack()}
     * appears.
     *
     * <p>Also registers two Bedrock-conversion output routes
     * ({@link PackHttpServer#BEDROCK_PACK_PATH} and
     * {@link PackHttpServer#GEYSER_MAPPINGS_PATH}) so the proxy can pull the
     * latest converted pack + Geyser mappings on each poll. Both routes read
     * the file fresh per request and 404 cleanly until BedrockConversion has
     * produced output, so they're safe to wire up before the first conversion
     * has run.</p>
     */
    private static void startBackendHttpServerIfNeeded(LifecycleRun run) {
        if (!run.active()) return;
        if (selfHostServer != null) {
            registerBedrockOutputRoutes(selfHostServer);
            return;
        }
        final int port;
        try {
            port = resolveHttpPort();
        } catch (IOException e) {
            Logger.warn("[ERROR] Backend HTTP server configuration is invalid: " + e.getMessage());
            Logger.warn("[ERROR] This backend's Bedrock resource pack will NOT reach the proxy directly.");
            return;
        }
        try {
            PackHttpServer server = startPackHttpServer(port);
            if (!run.active()) {
                server.close();
                return;
            }
            selfHostServer = server;
            registerBedrockOutputRoutes(server);
            RSPLogger.detail("Started backend HTTP server on port " + server.port()
                    + " (serving /rspm.zip, " + PackHttpServer.BEDROCK_PACK_PATH
                    + ", " + PackHttpServer.GEYSER_MAPPINGS_PATH + ", and protected "
                    + PackHttpServer.EXECUTABLE_UPDATE_PATH + ")");
            int minecraftPort = Bukkit.getServer().getPort();
            List<String> advice = unknownPortAdvice(server.port(), minecraftPort);
            // A port that follows the offset is fine as long as the proxy has the same one.
            if (advice != null) advice.forEach(server.port() == minecraftPort + DefaultConfig.getNetworkHttpOffset()
                    ? Logger::info : Logger::warn);
            // The existing relay task registers the port on its first asynchronous tick.
            // Never hold initialize/shutdown's monitor across the HTTP request.
        } catch (IOException e) {
            // Loud multi-line ERROR: this backend is now invisible to the proxy.
            // Bedrock players will not get its content in the merged pack.
            Logger.warn("[ERROR] Backend HTTP server failed to bind on port " + port
                    + ": " + e.getMessage());
            Logger.warn("[ERROR] The proxy gets no packs from this backend, neither directly nor through magmaguy.com.");
            Logger.warn("[ERROR] If another process is using port " + port + ", stop it, or change networkHttpOffset-v2");
            Logger.warn("[ERROR] in plugins/ResourcePackManager/config.yml and network-http-offset-v2 on the proxy to the");
            Logger.warn("[ERROR] same new value. Setting another selfHostPort works too, unless remoteHosting or");
            Logger.warn("[ERROR] endpointRegistry is false: the proxy learns that port from magmaguy.com. Then restart.");
            // The relay cannot stand in: a proxy uses relay files only for a backend it knows by
            // its registered port, and there is no port to register.
        }
    }

    /**
     * Resolve the HTTP port for the backend's {@link PackHttpServer}.
     * <ul>
     *   <li>{@code selfHostPort != -1}: explicit admin-configured port, which the proxy learns
     *       from the registry; see {@link #registersPort()}.</li>
     *   <li>{@code selfHostPort == -1} (default sentinel): auto-derive as
     *       {@code Bukkit.getServer().getPort() + networkHttpOffset}. This guarantees
     *       a unique HTTP port per backend on a single-host deployment without any
     *       admin configuration, because each backend already has a unique MC port.
     *       The proxy adds its own offset to the same Minecraft port.</li>
     * </ul>
     */
    private static int resolveHttpPort() throws IOException {
        int explicit = DefaultConfig.getSelfHostPort();
        return resolveHttpPort(
                explicit,
                Bukkit.getServer().getPort(),
                DefaultConfig.getNetworkHttpOffset());
    }

    static int resolveHttpPort(int explicit, int minecraftPort, int networkHttpOffset)
            throws IOException {
        if (explicit != -1) {
            return requireValidHttpPort(explicit, "configured selfHostPort");
        }
        long derived = (long) minecraftPort + networkHttpOffset;
        return requireValidHttpPort(
                derived,
                "derived HTTP port (Minecraft port " + minecraftPort
                        + " + networkHttpOffset-v2 " + networkHttpOffset + ")");
    }

    private static int requireValidHttpPort(long port, String source) throws IOException {
        if (port < 1 || port > 65535) {
            throw new IOException(source + " resolved to " + port
                    + "; HTTP ports must be between 1 and 65535");
        }
        return (int) port;
    }

    /**
     * Register the two Bedrock-conversion output routes on the running server.
     * Files are resolved to absolute paths under the plugin data folder's
     * {@code output/} subdirectory — the same paths {@code BedrockConversion}
     * writes to. {@link PackHttpServer#registerFileRoute(String, java.util.function.Supplier, String)}
     * reads per-request so a fresh BedrockConversion run is visible immediately
     * to the next proxy poll without restarting anything.
     */
    private static void registerBedrockOutputRoutes(PackHttpServer server) {
        server.registerFileRoute(
                PackHttpServer.BEDROCK_PACK_PATH,
                () -> currentBedrockRouteDescriptor(false),
                "application/zip");
        server.registerFileRoute(
                PackHttpServer.GEYSER_MAPPINGS_PATH,
                () -> currentBedrockRouteDescriptor(true),
                "application/json");
        server.registerProtectedExecutableRoute(
                PackHttpServer.EXECUTABLE_UPDATE_PATH,
                () -> {
                    // Only reached by a request that carried the token made from the key.
                    NetworkMode.confirmKey(NetworkMode.getNetworkKey());
                    return BackendPluginUpdateArtifactProvider.current(ResourcePackManager.plugin);
                },
                NetworkMode::getNetworkKey);
    }

    private static PackHttpServer.FileRouteDescriptor currentBedrockRouteDescriptor(
            boolean mappings) {
        if (!bedrockPublicationAuthorized || !DefaultConfig.isBedrockConversionEnabled()) return null;
        File outputDir = new File(ResourcePackManager.plugin.getDataFolder(), "output");
        BedrockOutputPublication.Snapshot publication = BedrockOutputPublication.current(outputDir);
        if (publication == null || (mappings && !publication.hasMappings())) return null;
        return mappings
                ? new PackHttpServer.FileRouteDescriptor(
                publication.mappings(), publication.mappingsSha1())
                : new PackHttpServer.FileRouteDescriptor(
                publication.pack(), publication.packSha1());
    }

    /**
     * Construct + start the {@link PackHttpServer}. Centralises so the
     * network-mode startup path and the fallback-self-host path can't drift apart.
     */
    private static PackHttpServer startPackHttpServer(int port) throws IOException {
        PackHttpServer server = PackHttpServer.startWithDescriptor(
                () -> javaPackRouteDescriptor,
                port,
                "/rspm.zip");
        server.setRequestObserver(new PackHttpServer.RequestObserver() {
            @Override
            public void onVerification(String nonce) {
                ROUTE_VERIFIER.observe(nonce);
            }

            @Override
            public void onTransfer(String routePath, long bytesSent, long size, boolean complete,
                                   boolean minecraftClient, String minecraftUuid) {
                if (!"/rspm.zip".equals(routePath) || !minecraftClient) return;
                (complete ? selfPortCompleted : selfPortAborted).incrementAndGet();
            }
        });
        return server;
    }

    /**
     * Starts what per-player delivery needs for the plugin's lifetime: the hook on the Minecraft
     * port (see {@link #shouldHostOnGamePort}) and the check for stalled downloads. Without the hook nothing is
     * published on the port and no player address is checked: both need {@link GamePortHosting#active()}.
     */
    private static void startDeliveryServices() {
        if (ResourcePackManager.plugin == null) return;
        if (gamePortHostingAllowed()) {
            GamePortHosting.start(ROUTE_VERIFIER, AutoHost::gamePortListening);
            if (playerHostRoutes == null) {
                playerHostRoutes = new PlayerHostRoutes(ROUTE_VERIFIER,
                        task -> Bukkit.getScheduler().runTaskAsynchronously(ResourcePackManager.plugin, task),
                        !DefaultConfig.isOutsideChecks() ? null : url -> {
                            MagmaguyRspClient c = client;
                            if (c == null || !DefaultConfig.isOutsideChecks()) throw new IOException("outside checks unavailable");
                            return c.probe(url);
                        },
                        new com.magmaguy.resourcepackmanager.http.delivery.LocalListeners(
                                GamePortHosting::boundAddresses),
                        AutoHost::confirmedRouteAuthorities);
                playerHostRoutes.setOnChecked(DELIVERY.waits()::checked);
            }
        } else {
            GamePortHosting.stop();
            playerHostRoutes = null;
        }
        if (stallWatchTask == null) {
            stallWatchTask = Bukkit.getScheduler().runTaskTimer(ResourcePackManager.plugin,
                    DELIVERY::checkStalls, STALL_CHECK_PERIOD_TICKS, STALL_CHECK_PERIOD_TICKS);
        }
    }

    // ------------------------------------------------------------------
    // Diagnostics for /rspm status
    // ------------------------------------------------------------------

    /** Whether the Minecraft port answers pack downloads right now. */
    public static boolean isSamePortHostingActive() {
        return GamePortHosting.active();
    }

    /** Name of the self-hosted route in use, meaningful while {@link #getSelfHostedUrl()} is set. */
    public static String getPrimarySelfLabel() {
        return primarySelfLabel;
    }

    /** Whether magmaguy.com holds the current pack, as the main route or as the second one. */
    public static boolean isRemoteHoldingPack() {
        return isRemotePackConfirmed() && !isRemoteReportOverdue();
    }

    /**
     * Whether the pack was put on magmaguy.com, and no report about it was answered for longer than reports are
     * apart. The host deletes a pack a day after the last one, so it cannot be said to hold it any more.
     */
    public static boolean isRemoteReportOverdue() {
        return isRemotePackConfirmed() && REMOTE_PUBLICATION.lastReportOlderThan(STILL_ALIVE_PERIOD_NANOS + REPORT_GRACE_NANOS);
    }

    private static boolean isRemotePackConfirmed() {
        return remoteJavaAllowed() && REMOTE_PUBLICATION.holds(rspUUID, Mix.getFinalSHA1());
    }

    public static String getRemoteAlternateNote() {
        return remoteAlternateNote;
    }

    public static boolean isRemoteUploadRejected() {
        LifecycleRun run = lifecycleRun;
        return run != null && run.remoteUploadRejected().get();
    }

    /** Whether this player cannot be sent the pack and waiting does not help: magmaguy.com refuses its size and nothing else serves it. */
    public static boolean isPackUndeliverable(Player player) {
        String sha1 = Mix.getFinalSHA1();
        return sha1 != null && isRemoteUploadRejected() && routesFor(player.getUniqueId(), sha1).isEmpty();
    }

    public static List<ClientDeliveries.RouteStats> getClientRouteStats() {
        return DELIVERY.deliveries().stats();
    }

    public static List<String> getRecentClientFailures() {
        return DELIVERY.deliveries().recentFailures();
    }

    public static GamePortPackService.Stats getSamePortStats() {
        return GamePortHosting.stats();
    }

    /** Completed and broken-off Minecraft client downloads on the separate self-host port. */
    public static long[] getSelfPortDownloads() {
        return new long[]{selfPortCompleted.get(), selfPortAborted.get()};
    }

    /** Online players the proxy currently offers to serve, and whether any offer was ever seen. */
    public static int[] getProxyOfferCounts() {
        String sha1 = Mix.getFinalSHA1();
        int current = 0;
        for (ProxyRouteMessage offer : proxyOffers.values()) {
            if (sha1 != null && sha1.equalsIgnoreCase(offer.sha1()) && !offer.baseUrls().isEmpty()) current++;
        }
        return new int[]{current, proxyOffers.size(), proxyJavaDeliverySeen || !proxyOffers.isEmpty() ? 1 : 0};
    }

    /** The hosts proxies' server lists give for this backend, oldest first; empty before any proxy said so. */
    public static List<String> getProxyListedHosts() {
        return PROXY_ADDRESSES.hosts();
    }

    /** What the proxies say about the checks of their own ports; see {@link ProxyAddressBook#portState()}. */
    public static BackendAddressMessage.ProxyPort getProxyPortState() {
        return PROXY_ADDRESSES.portState();
    }

    /** Whether the latest self-host check of this lifecycle ran and found no route. */
    public static boolean isSelfHostCheckFailed() {
        String check = lastSelfHostCheck;
        return check != null && check.startsWith("failed");
    }

    /** The port this backend's pack web server listens on, or -1 when none runs. */
    public static int getSelfHostServerPort() {
        PackHttpServer server = selfHostServer;
        return server == null ? -1 : server.port();
    }

    /** When a failed self-host check runs again, or a negative value when none will run. */
    public static long getNextSelfHostCheckMillis() {
        LifecycleRun run = lifecycleRun;
        long next = SELF_HOST_RECHECK.nextAttemptMillis();
        boolean applies = run != null && run.active() && selfHostRecheckApplies(run);
        return nextSelfHostCheckMillis(next, done, selfHostedUrl != null, applies);
    }

    public static List<PlayerHostRoutes.Entry> getPlayerAddressChecks() {
        PlayerHostRoutes hostRoutes = playerHostRoutes;
        return hostRoutes == null ? List.of() : hostRoutes.snapshot();
    }

    /**
     * The addresses players joined with that are confirmed to lead to this server. Whoever joins with one gets the
     * pack there, also when no address works for everyone, as on a home network.
     */
    public static List<String> getPlayerAddressesInUse() {
        PlayerHostRoutes hostRoutes = playerHostRoutes;
        if (hostRoutes == null || DefaultConfig.isSelfHostForce() || !GamePortHosting.active()
                || Mix.getFinalResourcePack() == null || Mix.getFinalSHA1() == null) return List.of();
        return hostRoutes.snapshot().stream().map(PlayerHostRoutes.Entry::address)
                .filter(address -> hostRoutes.trustedBase(address) != null).map(HostPort::authority).toList();
    }

    /** @return whether the port is registered, or does not have to be */
    private static boolean registerPort(MagmaguyRspClient relayClient, String networkKey) {
        PackHttpServer server = selfHostServer;
        if (server == null || !registersPort()) return true;
        String configuredHost = DefaultConfig.getSelfHostExternalHost();
        if (configuredHost != null && configuredHost.isBlank()) configuredHost = null;
        try {
            boolean registered = relayClient.announceBedrockEndpoint(networkKey, ensureBackendId(), configuredHost,
                    Bukkit.getServer().getPort(), server.port()).isPresent();
            if (registered) PORT_TROUBLE.worked();
            return registered;
        } catch (IOException e) {
            if (!PORT_TROUBLE.failed(e))
                Logger.warn("Could not register this server's pack port for the proxy: " + e.getMessage());
            return false;
        }
    }

    /**
     * What to do when the proxy may have no way to learn this backend's pack port, or {@code null} when it has
     * one: the port is registered with magmaguy.com, or follows the offset that both sides start with. The proxy's
     * own offset is not known here, so another one is named for the admin to compare.
     */
    static List<String> unknownPortAdvice(int port, int minecraftPort) {
        if (DefaultConfig.isRemoteHosting() && DefaultConfig.isEndpointRegistry()) return null;
        int offset = DefaultConfig.getNetworkHttpOffset();
        if (port == minecraftPort + offset) {
            if (offset == DEFAULT_NETWORK_HTTP_OFFSET) return null;
            return List.of("The proxy finds this server's pack port " + port + " only when network-http-offset-v2 in "
                    + "the proxy's config is " + offset + " too, like networkHttpOffset-v2 here. The port is not "
                    + "registered with magmaguy.com because "
                    + (DefaultConfig.isRemoteHosting() ? "endpointRegistry" : "remoteHosting") + " is false.");
        }
        return List.of("The proxy does not know this server's pack port " + port + ", so players who join through "
                        + "the proxy may not get this server's resource pack. The port is not registered with "
                        + "magmaguy.com because " + (DefaultConfig.isRemoteHosting() ? "endpointRegistry" : "remoteHosting")
                        + " is false.",
                "To fix it without magmaguy.com: set selfHostPort: -1 in plugins/ResourcePackManager/config.yml, give "
                        + "networkHttpOffset-v2 there and network-http-offset-v2 in the proxy's config the same value, "
                        + "and restart both.");
    }

    /**
     * Cached public-IP result from {@link MagmaguyRspClient#detectPublicIp()},
     * computed once per {@link #initialize()} and reused thereafter so the
     * outbound call to api.ipify.org isn't repeated on every keep-alive tick.
     * {@code null} = not yet attempted, {@code Optional.empty()} = attempted
     * and failed (don't retry until next initialize).
     */
    private static volatile Optional<String> cachedPublicIp = null;

    /**
     * Exposes the cached public-IP detection result for diagnostic commands
     * (e.g. {@code /rspm status}). Returns {@code null} if detection hasn't
     * been attempted yet for this session, {@code Optional.empty()} if it
     * was attempted but failed, or {@code Optional.of(ip)} on success.
     */
    public static Optional<String> getCachedPublicIp() {
        return cachedPublicIp;
    }

    /**
     * Returns the host string the plugin would publish to clients right now.
     * Mainly for diagnostic display — does NOT run the public-IP probe if it
     * hasn't already (returns a {@code "(not yet resolved)"} placeholder in
     * that case), so calling this from a command thread is safe and cheap.
     */
    public static String currentResolvedHost() {
        try {
            java.net.URI externalUrl = SelfHostPublicUrl.parse(DefaultConfig.getSelfHostExternalUrl());
            if (externalUrl != null) return externalUrl.getHost();
        } catch (IllegalArgumentException exception) {
            return "(invalid selfHostExternalUrl)";
        }
        return resolveExternalHost(false);
    }

    /**
     * Resolve the public host for the self-host URL. Order of preference:
     * <ol>
     *   <li>{@code selfHostExternalHost} config (admin-set; required for any
     *       non-LAN scenario where auto-detection can't reach the IP services).</li>
     *   <li>Cached result of {@link MagmaguyRspClient#detectPublicIp()} — the
     *       public IPv4 reported by api.ipify.org / checkip.amazonaws.com.
     *       Computed once per initialize() to avoid hammering the IP services.</li>
     *   <li>{@link Bukkit#getIp()} when non-empty and not {@code 0.0.0.0}
     *       (usually a LAN address, but better than nothing for self-host
     *       on a LAN-only deployment).</li>
     *   <li>{@link java.net.InetAddress#getLocalHost()} as a best-effort.</li>
     *   <li>{@code localhost} as a last resort.</li>
     * </ol>
     * When the new {@code preferSelfHost} flow is active, a non-routable result
     * (LAN/loopback) causes the reachability probe to be skipped and the
     * plugin falls through to remote hosting. See {@link #isNonRoutableHost(String)}.
     */
    private static String resolveExternalHost(LifecycleRun run) {
        return resolveExternalHost(true, run);
    }

    /**
     * @param probeIfUnresolved when {@code true}, run (and cache) the public-IP
     *                          probe if it hasn't been attempted yet this session.
     *                          When {@code false} (diagnostic display), never
     *                          probe — return a {@code "(not yet resolved)"}
     *                          placeholder instead.
     */
    private static String resolveExternalHost(boolean probeIfUnresolved) {
        return resolveExternalHost(probeIfUnresolved, null);
    }

    private static String resolveExternalHost(boolean probeIfUnresolved, LifecycleRun run) {
        String configured = DefaultConfig.getSelfHostExternalHost();
        if (configured != null && !configured.isBlank()) return configured;

        // Auto-detect via ipify / AWS check-ip. Cached for the session.
        Optional<String> publicIp = cachedPublicIp;
        if (publicIp == null && DefaultConfig.isOutsideChecks()) {
            if (!probeIfUnresolved) return "(not yet resolved)";
            MagmaguyRspClient c = client;
            publicIp = (c != null) ? c.detectPublicIp() : Optional.empty();
            if (run != null && !run.active()) return null;
            cachedPublicIp = publicIp;
            publicIp.ifPresent(ip -> RSPLogger.detail("Auto-detected public IPv4 for self-host URL: " + ip));
        }
        if (publicIp != null && publicIp.isPresent()) return publicIp.get();

        String bukkitIp = Bukkit.getIp();
        if (bukkitIp != null && !bukkitIp.isBlank() && !bukkitIp.equals("0.0.0.0")) return bukkitIp;
        try {
            return java.net.InetAddress.getLocalHost().getHostAddress();
        } catch (java.net.UnknownHostException e) {
            return "localhost";
        }
    }
}
