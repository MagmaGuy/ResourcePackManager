package com.magmaguy.resourcepackmanager.mixer.optimize;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Sound compression as the zip writer uses it: the recompressor behind a cache on disk. */
final class SoundCompressionTest {
    @TempDir
    Path cache;

    @Test
    void firstUseCompressesAndRemembersTheResult() throws Exception {
        byte[] track = OggVorbisRecompressorTest.fixture("stereo48_tones.ogg");
        SoundCompression compression = new SoundCompression(cache);

        byte[] result = compression.apply(track);

        assertTrue(result.length < track.length);
        assertEquals(1, entries(), "one entry for the one track");
        assertArrayEquals(result, new SoundCompression(cache).apply(track.clone()));
    }

    @Test
    void laterUseReadsTheStoredResultInsteadOfEncodingAgain() throws Exception {
        byte[] track = OggVorbisRecompressorTest.fixture("stereo48_tones.ogg");
        new SoundCompression(cache).apply(track);
        // Swap the stored result for something no encoder would produce: getting it back proves the cache answered.
        Path stored;
        try (Stream<Path> files = Files.list(cache.resolve(SoundCompression.GENERATION))) {
            stored = files.findFirst().orElseThrow();
        }
        byte[] marker = "stored result".getBytes();
        Files.write(stored, marker);

        assertArrayEquals(marker, new SoundCompression(cache).apply(track));
    }

    @Test
    void soundLeftAloneIsRememberedAsLeftAlone() throws Exception {
        byte[] effect = OggVorbisRecompressorTest.fixture("stereo48_short.ogg");
        SoundCompression compression = new SoundCompression(cache);

        assertSame(effect, compression.apply(effect));
        assertEquals(1, entries(), "the decision is stored, so the file is not decoded on every mix");
        assertSame(effect, new SoundCompression(cache).apply(effect));
    }

    @Test
    void entriesUnusedForAMonthAreRemovedAndUsedOnesKept() throws Exception {
        byte[] track = OggVorbisRecompressorTest.fixture("stereo48_tones.ogg");
        byte[] effect = OggVorbisRecompressorTest.fixture("stereo48_short.ogg");
        SoundCompression compression = new SoundCompression(cache);
        compression.apply(track);
        compression.apply(effect);
        FileTime longAgo = FileTime.from(Instant.now().minus(Duration.ofDays(45)));
        try (Stream<Path> files = Files.list(cache.resolve(SoundCompression.GENERATION))) {
            for (Path file : files.toList()) Files.setLastModifiedTime(file, longAgo);
        }

        SoundCompression later = new SoundCompression(cache);
        later.apply(track); // still in use: reading it marks it fresh
        later.removeUnused(Duration.ofDays(30));

        assertEquals(1, entries(), "only the track that was used again stays");
    }

    @Test
    void withoutAFolderItStillCompresses() throws Exception {
        byte[] track = OggVorbisRecompressorTest.fixture("stereo48_tones.ogg");

        assertTrue(new SoundCompression(null).apply(track).length < track.length);
    }

    @Test
    void unusableFolderDoesNotStopTheMix() throws Exception {
        byte[] track = OggVorbisRecompressorTest.fixture("stereo48_tones.ogg");
        Path file = cache.resolve("a-file-not-a-folder");
        Files.writeString(file, "x");

        assertTrue(new SoundCompression(file).apply(track).length < track.length);
        assertFalse(Files.isDirectory(file));
    }

    private long entries() throws Exception {
        Path generation = cache.resolve(SoundCompression.GENERATION);
        if (!Files.isDirectory(generation)) return 0;
        try (Stream<Path> files = Files.list(generation)) {
            return files.count();
        }
    }
}
