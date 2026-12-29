package com.magmaguy.resourcepackmanager.bedrock;

import com.magmaguy.resourcepackmanager.StandInServer;
import com.magmaguy.resourcepackmanager.config.DefaultConfig;
import com.magmaguy.resourcepackmanager.network.NetworkMode;
import org.bukkit.Bukkit;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginManager;
import org.geysermc.geyser.api.GeyserApi;
import org.geysermc.geyser.api.event.EventRegistrar;
import org.geysermc.geyser.api.event.bedrock.SessionLoadResourcePacksEvent;
import org.geysermc.geyser.api.pack.PathPackCodec;
import org.geysermc.geyser.api.pack.ResourcePack;
import org.geysermc.geyser.api.pack.option.ResourcePackOption;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static com.magmaguy.resourcepackmanager.StandInServer.set;
import static com.magmaguy.resourcepackmanager.StandInServer.stub;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What Bedrock players get from a server that runs Geyser itself. Geyser is a stand-in that reads files as it does. */
class GeyserPackProviderTest {
    /** Geyser opens the pack's path again for each piece of this size. */
    private static final int PIECE = 256 * 1024;

    @TempDir
    Path temp;
    private StandInServer server;
    private File output;
    private Consumer<SessionLoadResourcePacksEvent> joins;
    /** How often Geyser had to read a pack in. */
    private int packsRead;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void start() throws Exception {
        server = new StandInServer(temp.toFile());
        PluginManager plugins = stub(PluginManager.class, Map.of("isPluginEnabled", true,
                "getPlugin", stub(Plugin.class, Map.of("isEnabled", true))));
        set(Bukkit.class, "server", stub(org.bukkit.Server.class, Map.of("getLogger", Bukkit.getLogger(),
                "getScheduler", Bukkit.getScheduler(), "getPluginManager", plugins, "getOnlinePlayers", List.of(), "getPort", 25565)));
        set(NetworkMode.class, "cached", false);
        set(DefaultConfig.class, "bedrockConversionEnabled", true);
        Object bus = Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{GeyserApi.class.getMethod("eventBus").getReturnType()}, (proxy, method, arguments) -> {
                    if (method.getName().equals("subscribe")) joins = (Consumer<SessionLoadResourcePacksEvent>) arguments[2];
                    if (method.getName().equals("unregisterAll")) joins = null;
                    return null;
                });
        set(org.geysermc.api.Geyser.class, "api", Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{GeyserApi.class}, (proxy, method, arguments) -> switch (method.getName()) {
                    case "eventBus" -> bus;
                    case "provider" -> arguments[0] == EventRegistrar.class
                            ? stub(EventRegistrar.class, Map.of()) : new FileCodec((Path) ((Object[]) arguments[1])[0]);
                    default -> null;
                }));
        output = Files.createDirectories(temp.resolve("output")).toFile();
    }

    @AfterEach
    void stop() throws Exception {
        takesNewFiles(true);
        GeyserPackProvider.unregister();
        BedrockOutputPublication.revokeAuthority(output); // leaves nothing behind for the next test
        set(BedrockOutputPublication.class, "revokedInThisJvm", false);
        set(NetworkMode.class, "cached", null);
        set(org.geysermc.api.Geyser.class, "api", null);
        server.close();
    }

    @Test
    void aPlayerWhoJoinsRightAfterTheStartGetsThePackOfTheLastRun() throws Exception {
        byte[] lastRun = publish(1);
        GeyserPackProvider.register();
        // Before anything the server scheduled has run, and before the plugin is initialized.
        assertArrayEquals(lastRun, download(join()));
    }

    @Test
    void aDownloadEndsWithTheVersionItBeganWith() throws Exception {
        byte[] first = publish(1);
        GeyserPackProvider.register();
        ResourcePack downloading = join();
        ByteArrayOutputStream received = new ByteArrayOutputStream();
        read(downloading, 0, 2, received);

        byte[] second = publish(2);
        assertArrayEquals(second, download(join()), "who joins now gets the new version");
        read(downloading, 2, Integer.MAX_VALUE, received);
        assertArrayEquals(first, received.toByteArray());
    }

    @Test
    void aPlayerWhoJoinsWhileANewVersionIsWrittenGetsTheCurrentOne() throws Exception {
        byte[] first = publish(1);
        GeyserPackProvider.register();
        join();
        // The new file is in place, and its marker is not written yet.
        BedrockOutputPublication.invalidateCache();
        write(2);
        assertArrayEquals(first, download(join()));
        assertTrue(new BukkitBedrockConverterContext().commitPublishedArtifactSet(output));
        assertFalse(java.util.Arrays.equals(first, download(join())));
    }

    @Test
    void aWithdrawnPackIsNotOfferedAnyMore() throws Exception {
        publish(1);
        GeyserPackProvider.register();
        join();
        BedrockOutputPublication.withdraw(output);
        assertEquals(null, join());
        assertTrue(publish(2).length > 0);
        assertFalse(join() == null, "a new version is offered again");
    }

    @Test
    void everyPlayerSharesOnePackOfAVersion() throws Exception {
        publish(1);
        GeyserPackProvider.register();
        assertSame(join(), join());
        // The same content again, as after a restart without changes.
        publish(1);
        join();
        assertEquals(1, packsRead);
    }

    @Test
    void anEmptiedOutputFolderOnlyCostsThePackUntilTheNextOne() throws Exception {
        publish(1);
        GeyserPackProvider.register();
        join();
        for (File file : output.listFiles()) Files.delete(file.toPath());
        byte[] next = publish(2);
        assertArrayEquals(next, download(join()));
    }

    @Test
    void onlyCopiesOfEarlierRunsAreRemovedAtTheStart() throws Exception {
        String earlier = ".rspm-geyser-4242-1766600000000-" + UUID.randomUUID() + ".zip";
        String admins = ".rspm-geyser-backup of my pack.zip";
        Files.writeString(output.toPath().resolve(earlier), "old");
        Files.writeString(output.toPath().resolve(admins), "mine");
        Files.writeString(output.toPath().resolve("my pack.zip"), "mine");
        Files.createDirectory(output.toPath().resolve(".rspm-geyser-1-2-" + UUID.randomUUID() + ".zip"));
        byte[] pack = publish(1);
        GeyserPackProvider.register();
        ResourcePack offered = join();

        BedrockOutputPublication.deleteLeftovers(output);

        assertFalse(Files.exists(output.toPath().resolve(earlier)));
        assertEquals("mine", Files.readString(output.toPath().resolve(admins)));
        assertEquals("mine", Files.readString(output.toPath().resolve("my pack.zip")));
        assertEquals(1, output.listFiles(File::isDirectory).length);
        assertArrayEquals(pack, download(offered), "the copy of this run stays");
    }

    @Test
    void halfAConversionOfAKilledServerIsRemovedAtTheStart() throws Exception {
        Path killed = Files.createDirectories(output.toPath().resolve(".rspm-bedrock-publication-" + UUID.randomUUID()));
        Files.writeString(killed.resolve("ResourcePackManager_Bedrock.zip"), "half");
        // The console names these when a restore failed.
        Path rollback = Files.createDirectories(output.toPath().resolve(".rspm-bedrock-rollback-123"));
        Path running = Files.createDirectories(output.toPath().resolve(".rspm-bedrock-publication-" + UUID.randomUUID()));
        var yesterday = java.nio.file.attribute.FileTime.from(java.time.Instant.now().minus(java.time.Duration.ofDays(1)));
        Files.setLastModifiedTime(killed, yesterday);
        Files.setLastModifiedTime(rollback, yesterday);
        BedrockOutputPublication.deleteLeftovers(output);
        for (int wait = 0; wait < 100 && Files.exists(killed); wait++) Thread.sleep(20);
        assertFalse(Files.exists(killed));
        assertTrue(Files.isDirectory(rollback));
        assertTrue(Files.isDirectory(running), "of a conversion that is running");
    }

    /** Windows neither renames nor deletes what a backup program holds open. Linux does, so there is nothing left there. */
    @Test
    void aLeftoverThatIsInUseStopsNeitherTheStartNorTheOthers() throws Exception {
        List<Path> folders = new ArrayList<>(), copies = new ArrayList<>();
        for (int number = 0; number < 3; number++) {
            folders.add(Files.createDirectories(output.toPath().resolve(".rspm-bedrock-publication-" + number)));
            Files.writeString(folders.get(number).resolve("half.zip"), "half");
            Files.setLastModifiedTime(folders.get(number), java.nio.file.attribute.FileTime.fromMillis(0L));
            copies.add(Files.writeString(output.toPath().resolve(".rspm-geyser-4242-" + number + "-" + UUID.randomUUID() + ".zip"), "old"));
        }
        try (var folderInUse = new java.io.FileInputStream(folders.get(0).resolve("half.zip").toFile());
             var copyInUse = new java.io.FileInputStream(copies.get(0).toFile())) {
            BedrockOutputPublication.deleteLeftovers(output);
            assertTrue(com.magmaguy.resourcepackmanager.mixer.engine.internal.AsyncDirectoryCleaner.awaitIdle(10_000L));
            for (Path free : List.of(folders.get(1), folders.get(2), copies.get(1), copies.get(2))) assertFalse(Files.exists(free), free.toString());
            boolean windows = File.separatorChar == '\\';
            assertEquals(windows, Files.exists(folders.get(0)));
            assertEquals(windows ? 1 : 0, warnings("Could not remove").size(), server.warnings::toString);
            for (Path held : List.of(folders.get(0), copies.get(0)))
                assertEquals(windows, warnings(held.getFileName().toString()).size() == 1, server.warnings::toString);
        }
        // The next start.
        if (Files.exists(folders.get(0))) Files.setLastModifiedTime(folders.get(0), java.nio.file.attribute.FileTime.fromMillis(0L));
        BedrockOutputPublication.deleteLeftovers(output);
        assertTrue(com.magmaguy.resourcepackmanager.mixer.engine.internal.AsyncDirectoryCleaner.awaitIdle(10_000L));
        assertEquals(0, output.list().length);
    }

    private List<String> warnings(String about) {
        return server.warnings.stream().filter(line -> line.contains(about)).toList();
    }

    /** No hard links and no room for a copy, or a folder that takes no new file: then the published file is offered, as in earlier versions. */
    @Test
    void withoutRoomForACopyPlayersGetThePublishedFile() throws Exception {
        File published = output.toPath().resolve(BedrockConversion.BEDROCK_PACK_NAME + ".zip").toFile();
        byte[] first = publish(1);
        takesNewFiles(false);
        set(GeyserPackCopies.class, "saidThatThereIsNoCopy", false);
        GeyserPackProvider.register();
        ResourcePack offered = join();
        assertArrayEquals(first, download(offered));
        assertEquals(published.toPath(), ((PathPackCodec) offered.codec()).path());
        assertSame(offered, join());
        assertEquals(1, warnings("published file").size(), server.warnings::toString);

        // It is no copy: neither the clean-up at a start nor the one after a new version may take it.
        BedrockOutputPublication.deleteLeftovers(output);
        GeyserPackCopies.replaced(published);
        assertTrue(published.isFile());
        java.lang.reflect.Field waiting = GeyserPackCopies.class.getDeclaredField("REPLACED");
        waiting.setAccessible(true);
        assertFalse(waiting.get(null).toString().contains(published.getName()), "it would be deleted an hour later");

        takesNewFiles(true);
        byte[] second = publish(2);
        ResourcePack next = join();
        assertArrayEquals(second, download(next));
        assertFalse(published.toPath().equals(((PathPackCodec) next.codec()).path()), "there is room for a copy again");
        assertTrue(published.isFile());
    }

    /** The published file is replaced under its name, so what was offered can be another version by now. */
    @Test
    void thePublishedFileIsOnlyOfferedAsTheVersionItIs() throws Exception {
        publish(1);
        takesNewFiles(false);
        GeyserPackProvider.register();
        assertFalse(join() == null);
        takesNewFiles(true);
        // The new file is in place, and its marker is not written yet.
        BedrockOutputPublication.invalidateCache();
        byte[] second = write(2);
        assertEquals(null, join(), "the checksum of the first version with the bytes of the second");
        assertTrue(new BukkitBedrockConverterContext().commitPublishedArtifactSet(output));
        assertArrayEquals(second, download(join()));

        takesNewFiles(false);
        File published = output.toPath().resolve(BedrockConversion.BEDROCK_PACK_NAME + ".zip").toFile();
        org.junit.jupiter.api.Assertions.assertThrows(IOException.class, () -> GeyserPackCopies.keep(published, "0".repeat(40)));
    }

    /** Neither links nor copies can be made in the output folder while this is false. */
    private void takesNewFiles(boolean allowed) throws IOException {
        var permissions = Files.getFileAttributeView(output.toPath(), java.nio.file.attribute.PosixFileAttributeView.class);
        if (permissions != null) {
            permissions.setPermissions(java.nio.file.attribute.PosixFilePermissions.fromString(allowed ? "rwxr-xr-x" : "r-xr-xr-x"));
            return;
        }
        var list = Files.getFileAttributeView(output.toPath(), java.nio.file.attribute.AclFileAttributeView.class);
        List<java.nio.file.attribute.AclEntry> entries = new ArrayList<>(list.getAcl());
        entries.removeIf(entry -> entry.type() == java.nio.file.attribute.AclEntryType.DENY);
        if (!allowed) entries.add(0, java.nio.file.attribute.AclEntry.newBuilder().setType(java.nio.file.attribute.AclEntryType.DENY)
                .setPrincipal(output.toPath().getFileSystem().getUserPrincipalLookupService().lookupPrincipalByName(System.getProperty("user.name")))
                .setPermissions(java.nio.file.attribute.AclEntryPermission.ADD_FILE).build());
        list.setAcl(entries);
    }

    /** Publishes a version the way a conversion does, and returns its bytes. */
    private byte[] publish(int version) throws Exception {
        byte[] pack = write(version);
        assertTrue(new BukkitBedrockConverterContext().commitPublishedArtifactSet(output));
        return pack;
    }

    private byte[] write(int version) throws Exception {
        byte[] noise = new byte[5 * PIECE];
        new Random(version).nextBytes(noise);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            for (String name : List.of(BedrockConversion.ARTIFACT_SET_MANIFEST_NAME, "noise")) {
                ZipEntry entry = new ZipEntry(name);
                entry.setTime(0L);
                zip.putNextEntry(entry);
                zip.write(name.equals("noise") ? noise : "{}".getBytes());
                zip.closeEntry();
            }
        }
        Path staged = Files.write(temp.resolve("staged.zip"), bytes.toByteArray());
        Files.move(staged, output.toPath().resolve(BedrockConversion.BEDROCK_PACK_NAME + ".zip"),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        return bytes.toByteArray();
    }

    /** The pack a player who joins now is given, or null. */
    private ResourcePack join() {
        List<ResourcePack> given = new ArrayList<>();
        joins.accept(new SessionLoadResourcePacksEvent(null) {
            @Override
            public List<ResourcePack> resourcePacks() {
                return given;
            }

            @Override
            public boolean register(ResourcePack pack) {
                throw new NoSuchMethodError("Geyser 2.13 removed register(ResourcePack)");
            }

            @Override
            public void register(ResourcePack pack, ResourcePackOption<?>... options) {
                given.add(pack);
            }

            @Override
            public void registerOptions(UUID uuid, ResourcePackOption<?>... options) {
            }

            @Override
            public Collection<ResourcePackOption<?>> options(UUID uuid) {
                return List.of();
            }

            @Override
            public ResourcePackOption<?> option(UUID uuid, ResourcePackOption.Type type) {
                return null;
            }

            @Override
            public boolean unregister(UUID uuid) {
                return false;
            }

            @Override
            public void allowVibrantVisuals(boolean enabled) {
            }
        });
        return given.isEmpty() ? null : given.get(0);
    }

    private static byte[] download(ResourcePack pack) throws IOException {
        ByteArrayOutputStream received = new ByteArrayOutputStream();
        read(pack, 0, Integer.MAX_VALUE, received);
        return received.toByteArray();
    }

    /** Reads pieces as Geyser does: the file is opened again for each one. */
    private static void read(ResourcePack pack, int from, int to, ByteArrayOutputStream into) throws IOException {
        for (int piece = from; piece < to; piece++) {
            ByteBuffer buffer = ByteBuffer.allocate(PIECE);
            try (SeekableByteChannel channel = pack.codec().serialize()) {
                channel.position((long) piece * PIECE);
                while (buffer.hasRemaining() && channel.read(buffer) >= 0) {
                }
            }
            into.write(buffer.array(), 0, buffer.position());
            if (buffer.hasRemaining()) return;
        }
    }

    private final class FileCodec extends PathPackCodec {
        private final Path file;

        private FileCodec(Path file) {
            this.file = file;
        }

        @Override
        public Path path() {
            return file;
        }

        @Override
        public byte[] sha256() {
            return new byte[32];
        }

        @Override
        public long size() {
            return file.toFile().length();
        }

        @Override
        public SeekableByteChannel serialize() throws IOException {
            return Files.newByteChannel(file);
        }

        @Override
        protected ResourcePack create() {
            packsRead++;
            return stub(ResourcePack.class, Map.of("uuid", new UUID(1, 2), "codec", this));
        }

        @Override
        protected ResourcePack.Builder createBuilder() {
            throw new UnsupportedOperationException();
        }
    }
}
