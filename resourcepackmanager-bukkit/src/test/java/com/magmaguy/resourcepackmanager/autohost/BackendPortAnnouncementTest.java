package com.magmaguy.resourcepackmanager.autohost;

import com.magmaguy.resourcepackmanager.StandInServer;
import com.magmaguy.resourcepackmanager.config.DataConfig;
import com.magmaguy.resourcepackmanager.config.DefaultConfig;
import com.magmaguy.resourcepackmanager.http.MagmaguyRspClient;
import com.magmaguy.resourcepackmanager.http.NetworkAccessToken;
import com.magmaguy.resourcepackmanager.http.PackHttpServer;
import com.magmaguy.resourcepackmanager.http.delivery.BackendAddressMessage;
import com.magmaguy.resourcepackmanager.mixer.Mix;
import com.magmaguy.resourcepackmanager.network.NetworkMode;
import com.sun.net.httpserver.HttpServer;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Logger;

import static com.magmaguy.resourcepackmanager.StandInServer.set;
import static org.junit.jupiter.api.Assertions.*;

/** Which backends register their pack port for the proxy, and the notice for a pack nobody can get. */
final class BackendPortAnnouncementTest {
    @TempDir
    Path temp;
    private final AtomicBoolean uploadRejected = new AtomicBoolean();
    private final List<String> requests = new CopyOnWriteArrayList<>();
    /** What magmaguy.com holds for this backend: "endpoint", "zip" and "mappings". */
    private final Map<String, String> stored = new ConcurrentHashMap<>();
    private volatile boolean hosterDown;
    private StandInServer server;
    private HttpServer hoster;
    private AutoCloseable hosterOverride;
    private String previousRelay;
    private Object run;

    @BeforeEach
    void startBackend() throws Exception {
        server = new StandInServer(temp.toFile());
        hoster = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        // The rules of the real service: a deletion without a kind also removes the port registration.
        hoster.createContext("/", exchange -> {
            try (exchange) {
                String path = exchange.getRequestURI().getPath();
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                requests.add(path + " " + body);
                if (hosterDown) {
                    exchange.sendResponseHeaders(503, -1);
                    return;
                }
                String answer = "{\"success\":true}";
                if (path.endsWith("/bedrock/delete")) {
                    if (!field(body, "kind").isEmpty()) stored.remove(field(body, "kind"));
                    else stored.clear();
                } else if (path.endsWith("/bedrock/endpoint/announce")) {
                    stored.put("endpoint", field(body, "publicHost") + ":" + field(body, "mcPort") + ":" + field(body, "httpPort"));
                    answer = "{\"success\":true,\"entry\":{\"backendId\":\"backend-under-test\"}}";
                }
                exchange.sendResponseHeaders(200, answer.length());
                exchange.getResponseBody().write(answer.getBytes(StandardCharsets.UTF_8));
            }
        });
        hoster.start();
        previousRelay = System.clearProperty(MagmaguyRspClient.DISABLE_REMOTE_RELAY_PROPERTY);
        Method override = MagmaguyRspClient.class.getDeclaredMethod("useLoopbackBaseUrlForTests", URI.class);
        override.setAccessible(true);
        hosterOverride = (AutoCloseable) override.invoke(null,
                URI.create("http://127.0.0.1:" + hoster.getAddress().getPort() + "/rsp/"));

        set(NetworkMode.class, "cached", true);
        set(NetworkMode.class, "cachedNetworkKey", "test-network-key");
        set(AutoHost.class, "client", new MagmaguyRspClient(Logger.getAnonymousLogger(), 2, 2));
        set(AutoHost.class, "backendId", "backend-under-test");
        Class<?> type = Arrays.stream(AutoHost.class.getDeclaredClasses())
                .filter(nested -> nested.getSimpleName().equals("LifecycleRun")).findFirst().orElseThrow();
        Constructor<?> constructor = type.getDeclaredConstructors()[0];
        constructor.setAccessible(true);
        run = constructor.newInstance(((AtomicLong) get("LIFECYCLE_GENERATION")).get(),
                new AutoHost.RetryWindow(), new AutoHost.RetryWindow(), new ConcurrentHashMap<>(),
                uploadRejected, new AutoHost.RemoteAlternate());
        set(AutoHost.class, "lifecycleRun", run);
    }

    @AfterEach
    void stopBackend() throws Exception {
        PackHttpServer own = (PackHttpServer) get("selfHostServer");
        if (own != null) own.close();
        ((MagmaguyRspClient) get("client")).close();
        for (String field : List.of("selfHostServer", "client", "lifecycleRun", "backendId", "selfHostedUrl",
                "selfPortUrl", "rspUUID")) set(AutoHost.class, field, null);
        set(NetworkMode.class, "cached", null);
        set(NetworkMode.class, "cachedNetworkKey", null);
        set(DataConfig.class, "instance", null);
        set(AutoHost.class, "cachedPublicIp", null);
        set(AutoHost.class, "unregisteredSinceNanos", null);
        set(AutoHost.class, "missingRegistrationExplained", false);
        set(Mix.class, "finalResourcePack", null);
        set(Mix.class, "finalSHA1", null);
        set(DefaultConfig.class, "autoHost", false);
        set(DefaultConfig.class, "remoteHosting", true);
        set(DefaultConfig.class, "endpointRegistry", true);
        set(DefaultConfig.class, "selfHostExternalHost", "");
        set(DefaultConfig.class, "selfHostPort", -1);
        set(DefaultConfig.class, "selfHostExternalUrl", "");
        set(DefaultConfig.class, "networkHttpOffset", 1);
        hosterOverride.close();
        hoster.stop(0);
        if (previousRelay != null) System.setProperty(MagmaguyRspClient.DISABLE_REMOTE_RELAY_PROPERTY, previousRelay);
        server.close();
    }

    /** A server without a network tries for as long as it runs. Each try used to print a whole stack trace. */
    @Test
    void anUnreachableHostIsSaidOnceAndWithoutAStackTrace() throws Exception {
        set(DefaultConfig.class, "autoHost", true);
        set(Mix.class, "finalResourcePack", Files.writeString(temp.resolve("pack.zip"), "pack").toFile());
        set(Mix.class, "finalSHA1", "a".repeat(40));
        StandInServer.dataFile(temp.resolve("data.yml").toFile());
        hoster.stop(0);
        Method register = AutoHost.class.getDeclaredMethod("registerRemote", run.getClass());
        register.setAccessible(true);
        java.io.ByteArrayOutputStream printed = new java.io.ByteArrayOutputStream();
        java.io.PrintStream console = System.err;
        System.setErr(new java.io.PrintStream(printed, true));
        try {
            for (int attempt = 0; attempt < 3; attempt++) assertEquals(false, register.invoke(null, run));
        } finally {
            System.setErr(console);
        }
        assertEquals("", printed.toString());
        List<String> said = server.warnings.stream().filter(line -> line.contains("remote server") || line.contains("magmaguy.com")).toList();
        assertEquals(1, said.size(), said::toString);
        assertTrue(said.get(0).contains("Players who join now may get no resource pack"), said::toString);
    }

    /** The proxy adds its offset to the Minecraft port, so magmaguy.com does not have to know this one. */
    @Test
    void aBackendOnTheDefaultPortWithoutBedrockOutputDoesNotRegisterIt() throws Exception {
        startPackServer();
        stored.put("endpoint", "left over from when it had a Bedrock pack");
        reconcile();
        assertEquals(List.of("/rsp/bedrock/delete"), paths());
        assertTrue(stored.isEmpty(), stored::toString);
    }

    @Test
    void aBackendWithItsOwnPortRegistersItAndTheRegistrationStays() throws Exception {
        PackHttpServer own = startPackServer();
        set(DefaultConfig.class, "selfHostPort", own.port());
        set(DefaultConfig.class, "selfHostExternalHost", "packs.example.com");
        stored.put("zip", "from an earlier Bedrock pack");
        stored.put("mappings", "from an earlier Bedrock pack");
        for (int renewal = 0; renewal < 2; renewal++) {
            reconcile();
            assertEquals(Map.of("endpoint", "packs.example.com:25565:" + own.port()), stored);
        }
        assertTrue(requests.stream().noneMatch(request -> request.contains("upload")), requests::toString);
    }

    @Test
    void aRegistrationThatFailedIsTriedAgain() throws Exception {
        PackHttpServer own = startPackServer();
        set(DefaultConfig.class, "selfHostPort", own.port());
        hosterDown = true;
        reconcile();
        assertTrue(stored.isEmpty());
        int asked = requests.size();
        reconcile();
        assertEquals(asked, requests.size(), "the retry waits");

        // The proxy hands over the key when a player joins, and the registration must not wait any longer.
        hosterDown = false;
        AutoHost.networkKeyArrived();
        runTasks();
        assertEquals(Map.of("endpoint", ":25565:" + own.port()), stored);
    }

    @Test
    void endpointRegistryOffRegistersNothingAndRemovesWhatWasThere() throws Exception {
        PackHttpServer own = startPackServer();
        set(DefaultConfig.class, "selfHostPort", own.port());
        set(DefaultConfig.class, "endpointRegistry", false);
        stored.put("endpoint", "from before it was turned off");
        reconcile();
        assertEquals(List.of("/rsp/bedrock/delete"), paths());
        assertTrue(stored.isEmpty(), stored::toString);
    }

    @Test
    void remoteHostingOffContactsNobody() throws Exception {
        PackHttpServer own = startPackServer();
        set(DefaultConfig.class, "selfHostPort", own.port());
        set(DefaultConfig.class, "remoteHosting", false);
        reconcile();
        AutoHost.networkKeyArrived();
        runTasks();
        assertEquals(List.of(), requests);
    }

    /** A player can have sent such a key and could read this server's address with it on magmaguy.com. */
    @Test
    void nothingIsRegisteredUnderAnUnsignedKeyBeforeAProxyUsedIt() throws Exception {
        PackHttpServer own = startPackServer();
        set(DefaultConfig.class, "selfHostPort", own.port());
        Method routes = AutoHost.class.getDeclaredMethod("registerBedrockOutputRoutes", PackHttpServer.class);
        routes.setAccessible(true);
        routes.invoke(null, own);
        YamlConfiguration data = unsignedKey();
        reconcile();
        AutoHost.networkKeyArrived();
        runTasks();
        assertEquals(List.of(), requests);
        assertTrue(server.warnings.stream().noneMatch(line -> line.contains("network key")), server.warnings::toString);
        set(AutoHost.class, "unregisteredSinceNanos", System.nanoTime() - TimeUnit.MINUTES.toNanos(17));
        reconcile();
        reconcile();
        assertEquals(1, server.warnings.stream().filter(line -> line.contains("networkKeyUnconfirmed")).count(), server.warnings::toString);

        assertEquals(401, ask(own, "another-key"));
        assertTrue(NetworkMode.isKeyUnconfirmed());
        assertNotEquals(401, ask(own, "test-network-key"));
        assertFalse(NetworkMode.isKeyUnconfirmed());
        assertFalse(data.contains("networkKeyUnconfirmed"));
        reconcile();
        assertEquals(Map.of("endpoint", ":25565:" + own.port()), stored);
    }

    /**
     * Checking an address means contacting it, and its owner would see this server's own. A player also knows the
     * server's public address when it is the proxy's, so naming that one proves nothing either.
     */
    @Test
    void anAddressNamedUnderAnUnsignedKeyWaitsUntilTheKeyIsConfirmed() throws Exception {
        unsignedKey();
        java.util.UUID id = java.util.UUID.randomUUID();
        Player player = StandInServer.stub(Player.class, Map.of("getUniqueId", id, "getName", "player", "isOnline", true));
        int known = AutoHost.getProxyListedHosts().size();
        set(AutoHost.class, "cachedPublicIp", java.util.Optional.of("8.8.4.4"));
        for (String host : List.of("trap.example.com", "203.0.113.9", "192.168.1.2", "127.0.0.1", "8.8.4.4")) {
            AutoHost.acceptProxyAddress(player, new BackendAddressMessage(id, System.currentTimeMillis(), host,
                    BackendAddressMessage.ProxyPort.UNKNOWN).encode("test-network-key"));
            assertTrue(NetworkMode.isKeyUnconfirmed(), host);
            assertEquals(known, AutoHost.getProxyListedHosts().size(), host);
        }
        NetworkMode.confirmKey("test-network-key");
        AutoHost.acceptProxyAddress(player, new BackendAddressMessage(id, System.currentTimeMillis(), "8.8.4.4",
                BackendAddressMessage.ProxyPort.UNKNOWN).encode("test-network-key"));
        assertTrue(AutoHost.getProxyListedHosts().contains("8.8.4.4"));
    }

    private YamlConfiguration unsignedKey() throws Exception {
        return StandInServer.dataFile(Files.writeString(temp.resolve("data.yml"),
                "networkKey: test-network-key\nnetworkKeyUnconfirmed: true\n").toFile());
    }

    /** What the proxy does at every poll. */
    private static int ask(PackHttpServer server, String key) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) URI.create("http://127.0.0.1:" + server.port()
                + PackHttpServer.EXECUTABLE_UPDATE_PATH).toURL().openConnection();
        connection.setRequestProperty("Authorization",
                NetworkAccessToken.authorizationValue(PackHttpServer.EXECUTABLE_UPDATE_TOKEN_DOMAIN, key));
        return connection.getResponseCode();
    }

    @Test
    void theConsoleSaysHowTheProxyFindsAPortThatIsNotRegistered() throws Exception {
        assertNull(AutoHost.unknownPortAdvice(25999, 25565), "registered");
        set(DefaultConfig.class, "remoteHosting", false);
        assertNull(AutoHost.unknownPortAdvice(25566, 25565), "the proxy works it out");
        String advice = String.join(" ", AutoHost.unknownPortAdvice(25999, 25565));
        assertTrue(advice.contains("because remoteHosting is false") && advice.contains("selfHostPort: -1")
                && advice.contains("network-http-offset-v2"), advice);
        set(DefaultConfig.class, "remoteHosting", true);
        set(DefaultConfig.class, "endpointRegistry", false);
        assertTrue(String.join(" ", AutoHost.unknownPortAdvice(25999, 25565)).contains("because endpointRegistry is false"));
    }

    @Test
    void theConsoleSaysThatTheProxyNeedsTheSameOffset() throws Exception {
        set(DefaultConfig.class, "networkHttpOffset", 3);
        assertNull(AutoHost.unknownPortAdvice(25568, 25565), "registered when the proxy needs it");
        set(DefaultConfig.class, "remoteHosting", false);
        String advice = String.join(" ", AutoHost.unknownPortAdvice(25568, 25565));
        assertTrue(advice.contains("25568") && advice.contains("network-http-offset-v2") && advice.contains(" 3")
                && advice.contains("because remoteHosting is false"), advice);
        // The value both sides start with needs no word.
        set(DefaultConfig.class, "networkHttpOffset", 1);
        assertNull(AutoHost.unknownPortAdvice(25566, 25565));
    }

    private PackHttpServer startPackServer() throws Exception {
        PackHttpServer own = PackHttpServer.start(temp.resolve("none.zip").toFile(), 0, "/rspm.zip");
        set(AutoHost.class, "selfHostServer", own);
        return own;
    }

    private void reconcile() {
        AutoHost.withdrawBedrockOutputs();
        runTasks();
    }

    private void runTasks() {
        for (Runnable task; (task = server.asyncTasks.poll()) != null; ) task.run();
    }

    private List<String> paths() {
        return requests.stream().map(request -> request.substring(0, request.indexOf(' '))).toList();
    }

    /** One text field of a multipart form, or an empty string. */
    private static String field(String form, String name) {
        int start = form.indexOf("name=\"" + name + "\"");
        if (start < 0) return "";
        int value = form.indexOf("\r\n\r\n", start) + 4;
        return form.substring(value, form.indexOf("\r\n", value));
    }

    @Test
    void aPortThatWasTakenAtStartupServesTheProxyOnceItIsFree() throws Exception {
        Path pack = Files.write(temp.resolve("pack.zip"), new byte[]{1, 2, 3});
        set(Mix.class, "finalResourcePack", pack.toFile());
        set(DefaultConfig.class, "selfHostExternalUrl", "http://packs.example.com/rspm.zip");
        try (ServerSocket free = new ServerSocket(0)) {
            set(DefaultConfig.class, "selfHostPort", free.getLocalPort());
        }
        Method ensure = Arrays.stream(AutoHost.class.getDeclaredMethods())
                .filter(method -> method.getName().equals("ensureSelfHostServer")).findFirst().orElseThrow();
        ensure.setAccessible(true);
        assertEquals(true, ensure.invoke(null, run), server.warnings::toString);

        HttpURLConnection connection = (HttpURLConnection) URI.create("http://127.0.0.1:"
                + DefaultConfig.getSelfHostPort() + PackHttpServer.EXECUTABLE_UPDATE_PATH).toURL().openConnection();
        assertEquals(401, connection.getResponseCode(), "the route a proxy recognizes this backend by");
        assertEquals(1, server.asyncTasks.size(), "and the task runs that registers it");
    }

    @Test
    void aPackNobodyCanGetIsReportedAlthoughMagmaguyHoldsASession() throws Exception {
        set(DefaultConfig.class, "autoHost", true);
        set(Mix.class, "finalSHA1", "0123456789012345678901234567890123456789");
        // The size is refused only after a session was opened.
        set(AutoHost.class, "rspUUID", "session");
        Player player = StandInServer.stub(Player.class, Map.of("getUniqueId", UUID.randomUUID()));

        assertFalse(AutoHost.isPackUndeliverable(player), "still being prepared");
        uploadRejected.set(true);
        assertTrue(AutoHost.isPackUndeliverable(player));
        set(AutoHost.class, "selfHostedUrl", "http://packs.example.com/rspm.zip");
        assertFalse(AutoHost.isPackUndeliverable(player), "self-hosting serves it");
    }

    private static Object get(String name) throws ReflectiveOperationException {
        Field field = AutoHost.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(null);
    }
}
