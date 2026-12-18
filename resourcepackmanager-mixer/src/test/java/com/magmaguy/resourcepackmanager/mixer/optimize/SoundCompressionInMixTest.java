package com.magmaguy.resourcepackmanager.mixer.optimize;

import com.magmaguy.resourcepackmanager.mixer.engine.MixEngine;
import com.magmaguy.resourcepackmanager.mixer.engine.MixInput;
import com.magmaguy.resourcepackmanager.mixer.engine.MixOutput;
import com.magmaguy.resourcepackmanager.mixer.engine.MixerLogger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A whole mix with sound compression on and off. */
final class SoundCompressionInMixTest {
    private static final String MUSIC = "assets/test/sounds/music.ogg";
    private static final String EFFECT = "assets/test/sounds/effect.ogg";
    private Path root;

    @BeforeEach
    void createRoot() throws Exception {
        root = Files.createTempDirectory("rspm-sound-mix-test");
    }

    /** The mixer deletes its staging trees on a background thread, so this retries instead of failing on a race. */
    @AfterEach
    void deleteRoot() throws Exception {
        for (int attempt = 0; attempt < 50 && Files.exists(root); attempt++) {
            try (Stream<Path> paths = Files.walk(root)) {
                paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
            } catch (java.io.IOException | java.io.UncheckedIOException racing) {
                // retried below
            }
            if (Files.exists(root)) Thread.sleep(100);
        }
    }

    @Test
    void soundtrackIsSmallerInTheArchiveAndTheSameLength() throws Exception {
        byte[] music = OggVorbisRecompressorTest.fixture("stereo48_tones.ogg");
        byte[] effect = OggVorbisRecompressorTest.fixture("stereo48_short.ogg");
        MixOutput output = mix("on", true, music, effect);

        byte[] published = read(output.mergedZip(), MUSIC);
        assertTrue(published.length < music.length, "published " + published.length + " bytes, source " + music.length);
        assertEquals(OggVorbisRecompressor.decode(music).samples(), OggVorbisRecompressor.decode(published).samples());
        assertArrayEquals(effect, read(output.mergedZip(), EFFECT), "the short effect is published as it came");
        assertArrayEquals(music, Files.readAllBytes(output.mergedDir().toPath().resolve(MUSIC)),
                "the merged folder keeps the source for the Bedrock converter");
    }

    @Test
    void resultIsKeptForTheNextMixAndTheNextMixGivesTheSameArchive() throws Exception {
        byte[] music = OggVorbisRecompressorTest.fixture("stereo48_tones.ogg");
        byte[] effect = OggVorbisRecompressorTest.fixture("stereo48_short.ogg");

        MixOutput first = mix("first", true, music, effect);
        long kept;
        try (Stream<Path> entries = Files.list(root.resolve("sound-cache").resolve(SoundCompression.GENERATION))) {
            kept = entries.count();
        }
        MixOutput second = mix("second", true, music, effect);

        assertEquals(2, kept, "one entry for the soundtrack, one for the effect that was left alone");
        assertEquals(first.sha1Hex(), second.sha1Hex());
    }

    @Test
    void switchedOffTheSoundtrackIsPublishedAsItCame() throws Exception {
        byte[] music = OggVorbisRecompressorTest.fixture("stereo48_tones.ogg");
        MixOutput output = mix("off", false, music, OggVorbisRecompressorTest.fixture("stereo48_short.ogg"));

        assertArrayEquals(music, read(output.mergedZip(), MUSIC));
    }

    private MixOutput mix(String name, boolean compressSounds, byte[] music, byte[] effect) throws Exception {
        Path pack = root.resolve("pack-" + name + ".zip");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(pack))) {
            entry(zip, "pack.mcmeta", "{\"pack\":{\"pack_format\":75,\"description\":\"test\"}}".getBytes(StandardCharsets.UTF_8));
            entry(zip, MUSIC, music);
            entry(zip, EFFECT, effect);
        }
        MixerLogger silent = new MixerLogger() {
            public void info(String message) { }
            public void warn(String message) { }
            public void collision(String message) { }
        };
        return new MixEngine(silent, () -> false).run(new MixInput(
                List.of(pack.toFile()), root.resolve(name).toFile(), root.resolve(name + "-logs").toFile(), "mixed",
                false, null, Set.of(), false, Set.of(), true, compressSounds, root.resolve("sound-cache").toFile()));
    }

    private static void entry(ZipOutputStream zip, String name, byte[] content) throws Exception {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(content);
        zip.closeEntry();
    }

    private static byte[] read(File zipFile, String name) throws Exception {
        try (ZipFile zip = new ZipFile(zipFile); InputStream in = zip.getInputStream(zip.getEntry(name))) {
            return in.readAllBytes();
        }
    }
}
