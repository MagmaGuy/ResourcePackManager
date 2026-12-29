package com.magmaguy.resourcepackmanager.proxy;

import org.geysermc.geyser.api.GeyserApi;
import org.geysermc.geyser.api.event.bedrock.SessionLoadResourcePacksEvent;
import org.geysermc.geyser.api.pack.PathPackCodec;
import org.geysermc.geyser.api.pack.ResourcePack;
import org.geysermc.geyser.api.pack.option.ResourcePackOption;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** What a Bedrock player who joins is given while the merged pack changes. Geyser itself is a stand-in. */
class GeyserBinderTest {

    @Test
    void aPlayerWhoJoinsWhileANewPackIsBeingWrittenGetsTheCurrentOne(@TempDir Path tempDir) throws Exception {
        org.geysermc.api.Geyser.set(geyser());
        File merged = tempDir.resolve("merged").toFile();
        Files.createDirectories(merged.toPath());
        Files.writeString(merged.toPath().resolve(MergedOutputPublication.PACK_NAME), "the current pack");
        MergedOutputPublication.Snapshot current = MergedOutputPublication.commit(merged);
        File generation = MergedOutputPublication.retainForGeyser(merged, current.pack(), current.packSha1());

        List<String> told = new ArrayList<>();
        GeyserBinder binder = new GeyserBinder(NetworkSyncFeatureTest.logger(new ArrayList<>()), null,
                (player, reason) -> told.add(reason));
        binder.onMergedPackReady(new MergedPack(generation, current.packSha1()));
        assertEquals(1, packsGiven(binder), told.toString());

        // The next merge replaces the files under their fixed names; the copy handed out stays as it is.
        MergedOutputPublication.beginMutation(merged);
        assertEquals(1, packsGiven(binder), "while the new pack is being written: " + told);
        Files.writeString(merged.toPath().resolve(MergedOutputPublication.PACK_NAME), "the next pack");
        MergedOutputPublication.commit(merged);
        assertEquals(1, packsGiven(binder), "before the new pack is announced: " + told);

        // Withdrawing it is what takes it away.
        binder.onMergedPackReady(null);
        assertEquals(0, packsGiven(binder));
    }

    @Test
    void nobodyIsToldToReconnectForAPackThatNoServerHas() throws Exception {
        List<String> told = new ArrayList<>();
        List<String> console = new ArrayList<>();
        java.util.concurrent.atomic.AtomicBoolean known = new java.util.concurrent.atomic.AtomicBoolean();
        GeyserBinder binder = new GeyserBinder(NetworkSyncFeatureTest.logger(console), null, (player, reason) -> told.add(reason));
        binder.setNoPackExpected(known::get);
        // Not known yet, or a server cannot be reached: the player is told, as before.
        packsGiven(binder);
        assertEquals(1, told.size());
        known.set(true);
        console.clear();
        packsGiven(binder);
        assertEquals(1, told.size());
        assertEquals(List.of(), console);
    }

    private static int packsGiven(GeyserBinder binder) throws Exception {
        List<ResourcePack> given = new ArrayList<>();
        var onSession = GeyserBinder.class.getDeclaredMethod("onSession", SessionLoadResourcePacksEvent.class);
        onSession.setAccessible(true);
        onSession.invoke(binder, new SessionLoadResourcePacksEvent(null) {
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
        return given.size();
    }

    /** Answers only what building a pack asks of Geyser. */
    private static GeyserApi geyser() {
        return (GeyserApi) Proxy.newProxyInstance(GeyserBinderTest.class.getClassLoader(), new Class<?>[]{GeyserApi.class},
                (proxy, method, arguments) -> method.getName().equals("provider") ? new StandInCodec((Path) ((Object[]) arguments[1])[0]) : null);
    }

    private static final class StandInCodec extends PathPackCodec {
        private final Path file;

        StandInCodec(Path file) {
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
            return (ResourcePack) Proxy.newProxyInstance(GeyserBinderTest.class.getClassLoader(),
                    new Class<?>[]{ResourcePack.class}, (proxy, method, arguments) ->
                            method.getName().equals("uuid") ? MergedPack.NETWORK_PACK_UUID : null);
        }

        @Override
        protected ResourcePack.Builder createBuilder() {
            throw new UnsupportedOperationException();
        }
    }
}
