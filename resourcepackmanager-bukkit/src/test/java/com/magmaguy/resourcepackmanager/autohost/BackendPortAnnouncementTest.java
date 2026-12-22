package com.magmaguy.resourcepackmanager.autohost;

import com.magmaguy.resourcepackmanager.StandInServer;
import com.magmaguy.resourcepackmanager.config.DefaultConfig;
import com.magmaguy.resourcepackmanager.http.MagmaguyRspClient;
import com.magmaguy.resourcepackmanager.http.PackHttpServer;
import com.magmaguy.resourcepackmanager.mixer.Mix;
import com.magmaguy.resourcepackmanager.network.NetworkMode;
import com.sun.net.httpserver.HttpServer;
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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Logger;

import static com.magmaguy.resourcepackmanager.StandInServer.set;
import static org.junit.jupiter.api.Assertions.*;

/** What a proxy backend tells the proxy about its HTTP port, and the notice for a pack nobody can get. */
final class BackendPortAnnouncementTest {
    @TempDir
    Path temp;
    private final AtomicBoolean uploadRejected = new AtomicBoolean();
    private final List<String> requests = new CopyOnWriteArrayList<>();
    private StandInServer server;
    private HttpServer hoster;
    private AutoCloseable hosterOverride;
    private String previousRelay;
    private Object run;

    @BeforeEach
    void startBackend() throws Exception {
        server = new StandInServer(temp.toFile());
        hoster = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        hoster.createContext("/", exchange -> {
            try (exchange) {
                requests.add(exchange.getRequestURI().getPath() + " "
                        + new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                exchange.sendResponseHeaders(500, -1);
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
        run = constructor.newInstance(((AtomicLong) get("LIFECYCLE_GENERATION")).get(), null,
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
        set(Mix.class, "finalResourcePack", null);
        set(Mix.class, "finalSHA1", null);
        set(DefaultConfig.class, "autoHost", false);
        set(DefaultConfig.class, "remoteHosting", true);
        set(DefaultConfig.class, "selfHostPort", -1);
        set(DefaultConfig.class, "selfHostExternalUrl", "");
        hosterOverride.close();
        hoster.stop(0);
        if (previousRelay != null) System.setProperty(MagmaguyRspClient.DISABLE_REMOTE_RELAY_PROPERTY, previousRelay);
        server.close();
    }

    /** Registering it would send magmaguy.com a server's ports and address that it does not get otherwise. */
    @Test
    void aBackendWithoutBedrockOutputDoesNotRegisterItsPort() throws Exception {
        set(AutoHost.class, "selfHostServer", PackHttpServer.start(temp.resolve("none.zip").toFile(), 0, "/rspm.zip"));

        AutoHost.withdrawBedrockOutputs();
        for (Runnable task : new ArrayList<>(server.asyncTasks)) task.run();

        assertEquals(List.of("/rsp/bedrock/delete"),
                requests.stream().map(request -> request.substring(0, request.indexOf(' '))).toList());
    }

    @Test
    void withRemoteHostingOffTheRegistryStillLearnsThePort() throws Exception {
        set(DefaultConfig.class, "remoteHosting", false);
        PackHttpServer own = PackHttpServer.start(temp.resolve("none.zip").toFile(), 0, "/rspm.zip");
        set(AutoHost.class, "selfHostServer", own);

        AutoHost.withdrawBedrockOutputs();
        for (Runnable task : new ArrayList<>(server.asyncTasks)) task.run();

        List<String> announcements = requests.stream()
                .filter(request -> request.startsWith("/rsp/bedrock/endpoint/announce ")).toList();
        assertEquals(1, announcements.size(), requests::toString);
        assertTrue(announcements.getFirst().contains(Integer.toString(own.port())), announcements::toString);
        assertTrue(requests.stream().noneMatch(request -> request.contains("upload")), requests::toString);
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
        assertEquals(1, server.asyncTasks.size(), "and the relay task runs, which announces the port of a backend with a Bedrock pack");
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
