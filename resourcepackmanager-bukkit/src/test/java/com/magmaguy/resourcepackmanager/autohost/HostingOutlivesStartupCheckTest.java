package com.magmaguy.resourcepackmanager.autohost;

import com.magmaguy.resourcepackmanager.StandInServer;
import com.magmaguy.resourcepackmanager.config.DataConfig;
import com.magmaguy.resourcepackmanager.config.DefaultConfig;
import com.magmaguy.resourcepackmanager.http.MagmaguyRspClient;
import com.magmaguy.resourcepackmanager.http.PackHttpServer;
import com.magmaguy.resourcepackmanager.mixer.Mix;
import com.magmaguy.resourcepackmanager.network.NetworkMode;
import com.sun.net.httpserver.HttpServer;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.magmaguy.resourcepackmanager.StandInServer.set;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A restart publishes the saved pack at once, and the first merge cancels that startup check. What the check
 * had started has to go on: magmaguy.com deletes a pack a day after the last report about it. The host is a
 * stand-in on this machine.
 */
class HostingOutlivesStartupCheckTest {
    private static final String ID = "11111111-2222-4333-8444-555555555555";
    private static final String SHA1 = "0123456789abcdef0123456789abcdef01234567";

    @TempDir
    Path temp;
    private static final String SECRET = "0123456789abcdef".repeat(4);
    private final List<String> requests = new CopyOnWriteArrayList<>();
    private final List<String> forms = new CopyOnWriteArrayList<>();
    private final YamlConfiguration saved = new YamlConfiguration();
    private volatile String assignedId = ID;
    private final AtomicBoolean startupCheckCancelled = new AtomicBoolean();
    private StandInServer server;
    private HttpServer hoster;
    private AutoCloseable hosterOverride;

    @BeforeEach
    void start() throws Exception {
        server = new StandInServer(temp.toFile());
        hoster = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        hoster.createContext("/", exchange -> {
            try (exchange) {
                forms.add(new String(exchange.getRequestBody().readAllBytes()));
                String path = exchange.getRequestURI().getPath();
                requests.add(path);
                byte[] answer = (path.equals("/sha1") ? "{\"success\":true,\"uploadNeeded\":false}"
                        : "{\"success\":true,\"uuid\":\"" + assignedId + "\"}").getBytes();
                exchange.sendResponseHeaders(200, answer.length);
                exchange.getResponseBody().write(answer);
            }
        });
        hoster.start();
        Method use = MagmaguyRspClient.class.getDeclaredMethod("useLoopbackBaseUrlForTests", URI.class);
        use.setAccessible(true);
        hosterOverride = (AutoCloseable) use.invoke(null, URI.create("http://127.0.0.1:" + hoster.getAddress().getPort() + "/"));
        set(NetworkMode.class, "cached", false);
        set(DefaultConfig.class, "autoHost", true);
        set(DefaultConfig.class, "remoteHosting", true);
        set(DefaultConfig.class, "selfHostEnabled", false);
        set(DefaultConfig.class, "samePortHosting", false);
        set(DefaultConfig.class, "outsideChecks", false);
        // data.yml already names the session, as after a restart.
        Field unsafe = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        unsafe.setAccessible(true);
        Object data = ((sun.misc.Unsafe) unsafe.get(null)).allocateInstance(DataConfig.class);
        saved.set("uuid", ID);
        saved.set("uploadSecret", SECRET);
        for (Class<?> type = data.getClass(); type != null; type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                if (field.getType() == java.io.File.class) {
                    field.setAccessible(true);
                    field.set(data, temp.resolve("data.yml").toFile());
                }
                if (!FileConfiguration.class.isAssignableFrom(field.getType())) continue;
                field.setAccessible(true);
                field.set(data, saved);
            }
        }
        set(DataConfig.class, "instance", data);
        set(Mix.class, "finalResourcePack", Files.writeString(temp.resolve("pack.zip"), "the pack").toFile());
        set(Mix.class, "finalSHA1", SHA1);
    }

    @AfterEach
    void stop() throws Exception {
        set(DefaultConfig.class, "remoteHosting", false); // the shutdown then has nothing to take back
        AutoHost.shutdown();
        set(Mix.class, "finalResourcePack", null);
        set(Mix.class, "finalSHA1", null);
        set(NetworkMode.class, "cached", null);
        set(NetworkMode.class, "cachedNetworkKey", null);
        set(AutoHost.class, "backendId", null);
        set(DefaultConfig.class, "autoHost", false);
        set(DefaultConfig.class, "remoteHosting", true);
        set(DefaultConfig.class, "selfHostEnabled", true);
        set(DefaultConfig.class, "samePortHosting", true);
        set(DefaultConfig.class, "outsideChecks", true);
        hosterOverride.close();
        hoster.stop(0);
        server.close();
    }

    @Test
    void theServerGoesOnReportingWhenTheMergeFindsTheSamePack() throws Exception {
        savedPackIsPublished();
        firstMergeStarts();
        AutoHost.initialize(() -> false);
        server.asyncTimer.run();
        timePasses();
        server.asyncTimer.run();
        // Nothing is asked twice: the pack is where it was a second ago.
        assertEquals(List.of("/initialize", "/sha1", "/still_alive"), requests);
        assertTrue(AutoHost.isRemoteHoldingPack());
    }

    /** A damaged pack or a full disk: no merge ends, so nothing else starts hosting again. */
    @Test
    void theServerGoesOnReportingWhenTheMergeFails() throws Exception {
        savedPackIsPublished();
        firstMergeStarts();
        timePasses();
        server.asyncTimer.run();
        assertEquals(List.of("/initialize", "/sha1", "/still_alive"), requests);
    }

    @Test
    void aStartupCheckThatIsCancelledBeforeItIsDoneStartsNothing() {
        startupCheckCancelled.set(true);
        AutoHost.initialize(startupCheckCancelled::get);
        assertEquals(null, server.asyncTimer);
    }

    /** The id of an older version's session is known to players, so magmaguy.com opens another one. */
    @Test
    void theServerGoesOnWithTheSessionItGetsAndShowsItsSecret() throws Exception {
        assignedId = "99999999-2222-4333-8444-555555555555";
        savedPackIsPublished();
        timePasses();
        server.asyncTimer.run();
        assertEquals(List.of("/initialize", "/sha1", "/still_alive"), requests);
        assertTrue(forms.stream().allMatch(form -> form.contains(SECRET)), forms::toString);
        assertTrue(forms.get(0).contains(ID), forms.get(0));
        assertTrue(forms.stream().skip(1).allMatch(form -> form.contains(assignedId) && !form.contains(ID)), forms::toString);
        assertEquals(assignedId, saved.getString("uuid"));
    }

    /** Behind a proxy the same check starts the timer that renews the Bedrock files and the pack port. */
    @Test
    void theNetworkRenewalGoesOnWhenTheMergeFails() throws Exception {
        set(NetworkMode.class, "cached", true);
        set(NetworkMode.class, "cachedNetworkKey", "test-network-key");
        set(AutoHost.class, "backendId", "backend-under-test");
        set(DefaultConfig.class, "autoHost", false);
        set(AutoHost.class, "selfHostServer", PackHttpServer.start(temp.resolve("none.zip").toFile(), 0, "/rspm.zip"));
        AutoHost.initialize(startupCheckCancelled::get);
        Runnable renewal = server.asyncTimer;
        renewal.run();
        assertEquals(1, server.asyncTasks.size());
        server.asyncTasks.clear();
        firstMergeStarts();
        renewal.run();
        assertEquals(1, server.asyncTasks.size(), "the renewal stopped with the startup check");
    }

    /** What /rspm status goes by. However it came about, a pack nobody reported for longer may be gone. */
    @Test
    void theHostIsNotSaidToHoldAPackThatWasNotReportedInTime() throws Exception {
        savedPackIsPublished();
        assertTrue(AutoHost.isRemoteHoldingPack());
        assertFalse(AutoHost.isRemoteReportOverdue());
        Object publication = field(AutoHost.class, "REMOTE_PUBLICATION").get(null);
        Field reported = field(RemotePublication.class, "reportedNanos");
        reported.setLong(publication, reported.getLong(publication) - TimeUnit.HOURS.toNanos(7));
        assertTrue(AutoHost.isRemoteReportOverdue());
        assertFalse(AutoHost.isRemoteHoldingPack());
        // The next report that is answered settles it.
        timePasses();
        server.asyncTimer.run();
        assertFalse(AutoHost.isRemoteReportOverdue());
        assertTrue(AutoHost.isRemoteHoldingPack());
    }

    /** {@link Mix#publishVerifiedExistingMixAsync}, and the first second of hosting. */
    private void savedPackIsPublished() {
        AutoHost.initialize(startupCheckCancelled::get);
        server.asyncTimer.run();
        assertEquals(List.of("/initialize", "/sha1"), requests);
        assertTrue(AutoHost.isDone());
    }

    /** The first line of {@link Mix#mixResourcePacks}. */
    private void firstMergeStarts() {
        startupCheckCancelled.set(true);
    }

    /** Six hours, as the hosting timer sees them. */
    private void timePasses() throws Exception {
        field(server.asyncTimer.getClass(), "nextStillAliveNanos").setLong(server.asyncTimer, System.nanoTime() - 1);
    }

    private static Field field(Class<?> owner, String name) throws Exception {
        Field field = owner.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }
}
