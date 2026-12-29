package com.magmaguy.resourcepackmanager.thirdparty;

import com.magmaguy.resourcepackmanager.StandInServer;
import com.magmaguy.resourcepackmanager.api.ResourcePackManagerAPI;
import com.magmaguy.resourcepackmanager.config.DefaultConfig;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import static com.magmaguy.resourcepackmanager.StandInServer.set;
import static org.junit.jupiter.api.Assertions.*;

/**
 * One dead download, deleted file or empty folder used to stop every merge for as long as it lasted, and a failed
 * download deleted the copy of the last good one. Runs the real watchdog, staging and mixer on a folder; only the
 * server around them is a stand-in that records what is scheduled.
 */
final class FailedSourceTest {
    @TempDir
    Path plugins;
    private StandInServer server;
    private HttpServer http;
    private volatile int status = 200;
    private volatile byte[] body = new byte[0];

    @BeforeEach
    void startServer() throws Exception {
        server = new StandInServer(Files.createDirectories(plugins.resolve("ResourcePackManager")).toFile());
        set(DefaultConfig.class, "priorityOrder", List.of("Good", "Broken"));
        set(DefaultConfig.class, "autoHost", false);
        set(DefaultConfig.class, "bedrockConversionEnabled", false);

        http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        http.createContext("/", exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
                if (body.length > 0) exchange.getResponseBody().write(body);
            }
        });
        http.start();
        zip(plugins.resolve("Good/pack.zip"), "good.txt", "good");
    }

    @AfterEach
    void stopServer() throws Exception {
        http.stop(0);
        ThirdPartyResourcePack.shutdown();
        ResourcePackManagerAPI.thirdPartyResourcePackHashMap.clear();
        server.close();
    }

    @Test
    void aDownloadThatNeverWorkedIsLeftOutAndTheOtherPacksAreMerged() throws Exception {
        status = 404;
        good();
        download();
        runUntilMerged();

        assertEquals("good", merged("good.txt"));
        assertNotices(1, "It is missing from the merged pack");
    }

    @Test
    void anEmptyClusterFolderDoesNotStopTheMerge() throws Exception {
        Files.createDirectories(plugins.resolve("Broken/resource_pack"));
        good();
        new ThirdPartyResourcePack("Broken", "Broken/resource_pack", null, false, true, null);
        runUntilMerged();

        assertEquals("good", merged("good.txt"));
        assertNotices(1, "Broken");
    }

    @Test
    void aFailedDownloadKeepsTheLastGoodCopyWhateverTheServerAnswers() throws Exception {
        body = zip("broken.txt", "first");
        good();
        download();
        runUntilMerged();
        assertEquals("first", merged("broken.txt"));

        for (Object[] answer : new Object[][]{{404, new byte[0]}, {500, new byte[0]},
                {200, "<html>file not found</html>".getBytes()}, {200, java.util.Arrays.copyOf(body, 40)}}) {
            status = (int) answer[0];
            body = (byte[]) answer[1];
            for (int attempt = 0; attempt < 3; attempt++) prepare();
            assertTrue(prepare(), "the merge goes on after repeated failures");
            assertEquals("first", read(plugins.resolve("ResourcePackManager/mixer/Broken_resource_pack.zip"), "broken.txt"));
        }

        Files.delete(plugins.resolve("Good/pack.zip"));
        zip(plugins.resolve("Good/pack.zip"), "good.txt", "changed");
        runUntilMerged();
        assertEquals("changed", merged("good.txt"));
        assertEquals("first", merged("broken.txt"));
        assertNotices(1, "Its last good copy stays in the merged pack");
    }

    @Test
    void aSourceDeletedWhileTheServerRunsNoLongerStopsLaterMerges() throws Exception {
        Path source = plugins.resolve("Broken/pack.zip");
        zip(source, "broken.txt", "first");
        good();
        new ThirdPartyResourcePack("Broken", "Broken/pack.zip", null, true, false, null);
        runUntilMerged();

        Files.delete(source);
        zip(plugins.resolve("Good/pack.zip"), "good.txt", "changed");
        runUntilMerged();
        assertEquals("changed", merged("good.txt"));
        assertEquals("first", merged("broken.txt"));
        assertNotices(1, "Broken");

        zip(source, "broken.txt", "second");
        runUntilMerged();
        assertEquals("second", merged("broken.txt"), "the pack rejoins once its file is back");
    }

    @Test
    void anUnreadableSourceZipDoesNotReplaceTheLastGoodCopy() throws Exception {
        Path source = plugins.resolve("Broken/pack.zip");
        zip(source, "broken.txt", "first");
        good();
        new ThirdPartyResourcePack("Broken", "Broken/pack.zip", null, true, false, null);
        runUntilMerged();

        Files.writeString(source, "half written");
        runUntilMerged();
        assertEquals("first", merged("broken.txt"));
    }

    @Test
    void aDownloadThatWorksAgainIsMergedWithoutAnyOtherChange() throws Exception {
        status = 503;
        good();
        ThirdPartyResourcePack pack = download();
        runUntilMerged();

        status = 200;
        body = zip("broken.txt", "back");
        for (int tick = 0; tick < 5; tick++) server.asyncTimer.run();
        assertTrue(server.asyncTasks.isEmpty(), "not asked again at once");

        rewind(pack, "lastAttemptNanos");
        server.asyncTimer.run();
        assertEquals(1, server.asyncTasks.size());
        server.asyncTasks.poll().run();
        runUntilMerged();
        assertEquals("back", merged("broken.txt"));
    }

    @Test
    void anEmptiedFolderKeepsItsLastGoodCopy() throws Exception {
        for (boolean cluster : new boolean[]{false, true}) {
            String name = cluster ? "Cluster" : "Folder";
            Path pack = plugins.resolve(name + "/resource_pack/" + (cluster ? "part/assets" : "assets"));
            Path file = Files.createDirectories(pack).resolve(name + ".txt");
            Files.writeString(file, "first");
            ThirdPartyResourcePack source = new ThirdPartyResourcePack(name, name + "/resource_pack", null, false, cluster, null);
            runUntilMerged();
            String entry = "assets/" + name + ".txt";
            assertEquals("first", merged(entry), server.warnings::toString);

            // The folders stay, as after a clean-up that a plugin did not finish.
            Files.delete(file);
            rewind(source, "lastObservationNanos");
            runUntilMerged();
            assertEquals("first", merged(entry), server.warnings::toString);

            Files.writeString(file, "second");
            rewind(source, "lastObservationNanos");
            runUntilMerged();
            assertEquals("second", merged(entry), server.warnings::toString);
        }
    }

    @Test
    void aZipWithADamagedEntryDoesNotReplaceTheLastGoodCopy() throws Exception {
        Path source = plugins.resolve("Broken/pack.zip");
        zip(source, "broken.txt", "first");
        good();
        new ThirdPartyResourcePack("Broken", "Broken/pack.zip", null, true, false, null);
        runUntilMerged();

        // The file list is intact, so the zip opens; the content of broken.txt cannot be unpacked.
        byte[] damaged = zip("broken.txt", "second");
        int content = new String(damaged, java.nio.charset.StandardCharsets.ISO_8859_1).indexOf("broken.txt") + "broken.txt".length();
        java.util.Arrays.fill(damaged, content, content + 4, (byte) 0xFF);
        Files.write(source, damaged);
        runUntilMerged();
        assertEquals("good", merged("good.txt"));
        assertEquals("first", merged("broken.txt"), server.warnings::toString);
    }

    /** The file itself never changes here, so only another attempt can show that the obstacle is gone. */
    @Test
    void aLocalPackThatCouldNotBeCopiedIsMergedOnceItCan() throws Exception {
        zip(plugins.resolve("Broken/pack.zip"), "broken.txt", "local");
        Path obstacle = Files.createDirectories(plugins.resolve("ResourcePackManager/mixer/Broken_resource_pack.zip"));
        Files.writeString(obstacle.resolve("in-the-way.txt"), "x");
        good();
        ThirdPartyResourcePack pack = new ThirdPartyResourcePack("Broken", "Broken/pack.zip", null, true, false, null);
        runUntilMerged();
        assertEquals("good", merged("good.txt"));
        assertNull(merged("broken.txt"));

        Files.delete(obstacle.resolve("in-the-way.txt"));
        Files.delete(obstacle);
        for (int tick = 0; tick < 5; tick++) server.asyncTimer.run();
        assertTrue(server.asyncTasks.isEmpty(), "not tried again at once");
        rewind(pack, "lastAttemptNanos");
        runUntilMerged();
        assertEquals("local", merged("broken.txt"), server.warnings::toString);
    }

    @Test
    void anApiPackMissingDuringTheReloadRejoinsWhenItsFileIsBack() throws Exception {
        Path source = plugins.resolve("Broken/pack.zip");
        zip(source, "broken.txt", "first");
        ResourcePackManagerAPI.registerLocalResourcePack("Broken", "Broken/pack.zip", false, false, true, null);
        good();
        runUntilMerged();

        Files.delete(source);
        ThirdPartyResourcePack.shutdown();
        server.asyncTimer = null;
        good();
        ThirdPartyResourcePack.restoreApiRegistrations(ResourcePackManagerAPI.thirdPartyResourcePackHashMap);
        runUntilMerged();
        assertEquals("good", merged("good.txt"));
        assertEquals("first", merged("broken.txt"));

        zip(source, "broken.txt", "second");
        runUntilMerged();
        assertEquals("second", merged("broken.txt"), server.warnings::toString);
    }

    @Test
    void apiRegistrationsSurviveAReload() throws Exception {
        zip(plugins.resolve("Broken/pack.zip"), "broken.txt", "api");
        // What /etd install does: register, then reload at once.
        ResourcePackManagerAPI.registerLocalResourcePack("Broken", "Broken/pack.zip", false, false, true, null);
        ThirdPartyResourcePack.shutdown();
        good();
        ThirdPartyResourcePack.restoreApiRegistrations(ResourcePackManagerAPI.thirdPartyResourcePackHashMap);
        runUntilMerged();
        assertEquals("api", merged("broken.txt"));

        ThirdPartyResourcePack registered = ResourcePackManagerAPI.thirdPartyResourcePackHashMap.get("Broken");
        ThirdPartyResourcePack.restoreApiRegistrations(ResourcePackManagerAPI.thirdPartyResourcePackHashMap);
        assertSame(registered, ResourcePackManagerAPI.thirdPartyResourcePackHashMap.get("Broken"));
        assertEquals(2, ThirdPartyResourcePack.thirdPartyResourcePacks.size());
    }

    @Test
    void theLatestRegistrationOfANameReplacesTheEarlierOne() throws Exception {
        zip(plugins.resolve("Broken/old.zip"), "broken.txt", "old");
        zip(plugins.resolve("Broken/new.zip"), "broken.txt", "new");
        ResourcePackManagerAPI.registerLocalResourcePack("Broken", "Broken/old.zip", false, false, true, null);
        ResourcePackManagerAPI.registerLocalResourcePack("Broken", "Broken/new.zip", false, false, true, null);
        assertEquals(1, ThirdPartyResourcePack.thirdPartyResourcePacks.size());
        runUntilMerged();
        assertEquals("new", merged("broken.txt"));
    }

    /** A failure that no pack causes, such as a full disk, used to repeat the whole merge every second for good. */
    @Test
    void aMergeThatKeepsFailingWaitsForAChange() throws Exception {
        Path obstacle = Files.createDirectories(plugins.resolve("ResourcePackManager/output/ResourcePackManager_RSP.zip"));
        Files.writeString(obstacle.resolve("in-the-way.txt"), "x");
        good();
        ThirdPartyResourcePack.startResourcePackChangeWatchdog();
        assertEquals(3, mergesWithin(60), server.warnings::toString);
        assertNotices(1, "5 minutes");

        Files.delete(plugins.resolve("Good/pack.zip"));
        zip(plugins.resolve("Good/pack.zip"), "good.txt", "changed");
        assertEquals(3, mergesWithin(60), "a changed pack is worth new attempts");

        Files.delete(obstacle.resolve("in-the-way.txt"));
        Files.delete(obstacle);
        assertEquals(0, mergesWithin(60));
        Field moment = ThirdPartyResourcePack.class.getDeclaredField("lastFailedMergeNanos");
        moment.setAccessible(true);
        moment.setLong(null, System.nanoTime() - java.util.concurrent.TimeUnit.MINUTES.toNanos(6));
        runUntilMerged();
        assertEquals("changed", merged("good.txt"));
    }

    @Test
    void aPackThatCannotBeUsedIsNamedAndLeftOut() throws Exception {
        good();
        Path mixer = Files.createDirectories(plugins.resolve("ResourcePackManager/mixer"));
        zip(mixer.resolve("Outside.zip"), "assets/outside.txt", "outside");
        zip(mixer.resolve("OwnOutput.zip"), "assets/resourcepackmanager_internal/textures/a.png", "own");
        Files.write(mixer.resolve("Outside.zip"), zip("outside.txt", "outside",
                "{\"pack\":{\"pack_format\":46,\"description\":\"\"},\"overlays\":{\"entries\":[{\"directory\":\"../up\",\"formats\":46}]}}"));
        runUntilMerged();
        assertEquals("good", merged("good.txt"));
        assertNull(merged("outside.txt"));
        for (String name : List.of("Outside.zip", "OwnOutput.zip"))
            assertEquals(1, server.warnings.stream().filter(line -> line.contains(name) && line.contains("excluded from the merge")).count(),
                    server.warnings::toString);
    }

    @Test
    void aDownloadWithoutAnEndDoesNotHoldBackTheOtherPacks() throws Exception {
        http.removeContext("/");
        http.createContext("/", exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(200, 0);
                for (byte[] chunk = new byte[64 << 10]; ; ) exchange.getResponseBody().write(chunk);
            }
        });
        set(ThirdPartyResourcePack.class, "maxDownloadBytes", 4L << 20);
        try {
            good();
            download();
            org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(java.time.Duration.ofSeconds(30), this::runUntilMerged);
            assertEquals("good", merged("good.txt"));
            assertNotices(1, "It is missing from the merged pack");
            assertTrue(server.warnings.stream().anyMatch(line -> line.contains("too large")), server.warnings::toString);
        } finally {
            set(ThirdPartyResourcePack.class, "maxDownloadBytes", 1L << 30);
        }
    }

    @Test
    void aReloadEndsADownloadThatIsRunning() throws Exception {
        var started = new java.util.concurrent.CountDownLatch(1);
        http.removeContext("/");
        http.createContext("/", exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(200, 0);
                started.countDown();
                for (byte[] chunk = new byte[1024]; ; Thread.sleep(20)) {
                    exchange.getResponseBody().write(chunk);
                    exchange.getResponseBody().flush();
                }
            } catch (InterruptedException ended) {
                Thread.currentThread().interrupt();
            }
        });
        download();
        var staging = java.util.concurrent.CompletableFuture.supplyAsync(FailedSourceTest::prepare);
        assertTrue(started.await(10, java.util.concurrent.TimeUnit.SECONDS));
        ThirdPartyResourcePack.shutdown();
        assertFalse(staging.get(10, java.util.concurrent.TimeUnit.SECONDS));
    }

    /** What a server that was killed while it packed a plugin's folder leaves behind. */
    @Test
    void anUnfinishedCopyIsNeverMerged() throws Exception {
        Path mixer = Files.createDirectories(plugins.resolve("ResourcePackManager/mixer"));
        Path complete = mixer.resolve(".rspm-source-1.zip");
        Path cutOff = mixer.resolve(".rspm-source-2.zip");
        zip(complete, "good.txt", "outdated");
        Files.write(cutOff, java.util.Arrays.copyOf(zip("good.txt", "outdated"), 60));
        good();
        runUntilMerged();
        assertEquals("good", merged("good.txt"));
        assertTrue(server.warnings.stream().noneMatch(line -> line.contains("excluded from the merge")), server.warnings::toString);

        ThirdPartyResourcePack.removeUnfinishedCopies(mixer.toFile());
        assertFalse(Files.exists(complete) || Files.exists(cutOff));
        assertTrue(Files.exists(mixer.resolve("Good_resource_pack.zip")));
    }

    /** Out of memory, or a class that is gone after the jar was swapped, is no RuntimeException. */
    @Test
    void anErrorCountsAsAFailedMergeToo() throws Exception {
        good();
        zip(plugins.resolve("ResourcePackManager/mixer/Extra.zip"), "extra.txt", "extra");
        ThirdPartyResourcePack.startResourcePackChangeWatchdog();
        set(DefaultConfig.class, "priorityOrder", new java.util.AbstractList<String>() {
            @Override public String get(int index) { throw new NoClassDefFoundError("test"); }
            @Override public int size() { return 1; }
        });
        assertEquals(3, mergesWithin(60), server.warnings::toString);
        assertNotices(1, "5 minutes");
    }

    /** How many merges the watchdog starts in so many seconds. */
    private int mergesWithin(int seconds) {
        int merges = 0;
        for (int tick = 0; tick < seconds; tick++) {
            server.asyncTimer.run();
            for (; !server.asyncTasks.isEmpty(); merges++) server.asyncTasks.poll().run();
        }
        return merges;
    }

    /** Linux stores names of up to 255 bytes, and some protected packs have longer ones. */
    @Test
    void aFileNameThatIsTooLongOnlyCostsThatFile() throws Exception {
        good();
        Path mixer = Files.createDirectories(plugins.resolve("ResourcePackManager/mixer"));
        try (var out = new java.util.zip.ZipOutputStream(Files.newOutputStream(mixer.resolve("LongName.zip")))) {
            for (String name : List.of("assets/x/" + "n".repeat(300) + ".txt", "assets/x/" + "f".repeat(300) + "/a.txt", "short.txt")) {
                out.putNextEntry(new java.util.zip.ZipEntry(name));
                out.write("from the same pack".getBytes());
                out.closeEntry();
            }
        }
        ThirdPartyResourcePack.startResourcePackChangeWatchdog();
        mergesWithin(10);
        assertEquals("from the same pack", merged("short.txt"));
        assertTrue(server.warnings.stream().anyMatch(line -> line.contains("LongName.zip has 2 file(s)")), server.warnings::toString);
    }

    /** The file list is intact, and the packed content ends too early. */
    @Test
    void aPackWhoseContentEndsEarlyIsLeftOutByName() throws Exception {
        good();
        Path mixer = Files.createDirectories(plugins.resolve("ResourcePackManager/mixer"));
        byte[] pack = zip("cut.txt", "some text, some text, some text and more of it");
        int content = new String(pack, java.nio.charset.StandardCharsets.ISO_8859_1).indexOf("cut.txt") + "cut.txt".length();
        // A deflate block that announces more stored bytes than the entry holds.
        byte[] stored = {0x01, (byte) 0xff, 0x0f, 0x00, (byte) 0xf0};
        System.arraycopy(stored, 0, pack, content, stored.length);
        Files.write(mixer.resolve("Cut.zip"), pack);
        ThirdPartyResourcePack.startResourcePackChangeWatchdog();
        mergesWithin(15);
        assertTrue(Files.exists(plugins.resolve("ResourcePackManager/output/ResourcePackManager_RSP.zip")), server.warnings::toString);
        assertTrue(server.warnings.stream().anyMatch(line -> line.contains("Cut.zip") && line.contains("excluded")), server.warnings::toString);
    }

    private void good() {
        new ThirdPartyResourcePack("Good", "Good/pack.zip", null, true, false, null);
    }

    private ThirdPartyResourcePack download() {
        return new ThirdPartyResourcePack("Broken", null,
                "http://127.0.0.1:" + http.getAddress().getPort() + "/pack.zip", true, false, null);
    }

    /** As if six minutes had passed since the moment kept in {@code field}. */
    private static void rewind(ThirdPartyResourcePack pack, String field) throws ReflectiveOperationException {
        Field moment = ThirdPartyResourcePack.class.getDeclaredField(field);
        moment.setAccessible(true);
        moment.setLong(pack, System.nanoTime() - java.util.concurrent.TimeUnit.MINUTES.toNanos(6));
    }

    private static boolean prepare() {
        return ThirdPartyResourcePack.prepareResourcePacksForMix(() -> false);
    }

    /** Ticks the watchdog, running each merge it schedules, until everything it knows is sent. */
    private void runUntilMerged() {
        if (server.asyncTimer == null) ThirdPartyResourcePack.startResourcePackChangeWatchdog();
        int quietTicks = 0;
        for (int tick = 0; tick < 60 && quietTicks < 5; tick++) {
            server.asyncTimer.run();
            quietTicks++;
            while (!server.asyncTasks.isEmpty()) {
                server.asyncTasks.poll().run();
                quietTicks = 0;
            }
        }
        assertEquals(5, quietTicks, () -> "still merging: " + server.warnings);
    }

    private String merged(String entry) throws IOException {
        return read(plugins.resolve("ResourcePackManager/output/ResourcePackManager_RSP.zip"), entry);
    }

    private void assertNotices(int count, String text) {
        List<String> notices = server.warnings.stream().filter(line -> line.contains("times in a row")).toList();
        assertEquals(count, notices.size(), server.warnings::toString);
        assertTrue(notices.getFirst().contains(text), notices.getFirst());
    }

    private static byte[] zip(String entry, String content) throws IOException {
        return zip(entry, content, "{\"pack\":{\"pack_format\":46,\"description\":\"test\"}}");
    }

    private static byte[] zip(String entry, String content, String metadata) throws IOException {
        var bytes = new java.io.ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            for (String[] file : new String[][]{
                    {"pack.mcmeta", metadata}, {entry, content}}) {
                zip.putNextEntry(new ZipEntry(file[0]));
                zip.write(file[1].getBytes());
                zip.closeEntry();
            }
        }
        return bytes.toByteArray();
    }

    private static void zip(Path target, String entry, String content) throws IOException {
        Files.createDirectories(target.getParent());
        Files.write(target, zip(entry, content));
    }

    private static String read(Path zip, String entry) throws IOException {
        try (ZipFile file = new ZipFile(zip.toFile())) {
            ZipEntry found = file.getEntry(entry);
            return found == null ? null : new String(file.getInputStream(found).readAllBytes());
        }
    }
}
