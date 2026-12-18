package com.magmaguy.resourcepackmanager.mixer.optimize;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.Stream;

/**
 * {@link OggVorbisRecompressor} with its results kept on disk. Encoding a soundtrack takes a second or two, and a
 * mix runs whenever any pack changes, so each sound is encoded once and looked up by the SHA-256 of its bytes from
 * then on. A sound that is left alone is remembered too, as an empty entry, so it is not decoded again either.
 *
 * <p>The cache is a convenience, never a requirement: without a usable folder every call just encodes.</p>
 */
public final class SoundCompression {
    /** Folder under the cache root. Change it whenever the recompressor can give different bytes for a sound. */
    static final String GENERATION = "v1";
    private final Path entries;

    /** @param cacheDirectory where results are kept, or {@code null} to keep none */
    public SoundCompression(Path cacheDirectory) {
        Path usable = null;
        if (cacheDirectory != null) {
            try {
                usable = Files.createDirectories(cacheDirectory.resolve(GENERATION));
            } catch (IOException | RuntimeException unusable) {
                usable = null;
            }
        }
        this.entries = usable;
    }

    /** @return the compressed sound, or {@code ogg} itself when it is left alone. Safe to call from several threads. */
    public byte[] apply(byte[] ogg) {
        Path entry = entries == null ? null : entries.resolve(key(ogg));
        if (entry != null) {
            try {
                if (Files.isRegularFile(entry)) {
                    byte[] stored = Files.readAllBytes(entry);
                    Files.setLastModifiedTime(entry, FileTime.from(Instant.now()));
                    return stored.length == 0 ? ogg : stored;
                }
            } catch (IOException unreadable) {
                // encode below as if there were no entry
            }
        }
        byte[] result = OggVorbisRecompressor.recompress(ogg);
        if (entry != null) store(entry, result == ogg ? new byte[0] : result);
        return result;
    }

    /** Drops entries no mix has asked for in that long, and the entries of earlier generations. */
    public void removeUnused(Duration unusedFor) {
        if (entries == null) return;
        Instant oldest = Instant.now().minus(unusedFor);
        try {
            for (Path entry : list(entries)) {
                if (Files.isRegularFile(entry) && Files.getLastModifiedTime(entry).toInstant().isBefore(oldest))
                    Files.deleteIfExists(entry);
            }
            for (Path sibling : list(entries.getParent())) {
                String name = sibling.getFileName().toString();
                if (name.equals(GENERATION) || !name.matches("v\\d+") || Files.isSymbolicLink(sibling)
                        || !Files.isDirectory(sibling)) continue;
                for (Path stale : list(sibling)) {
                    if (Files.isRegularFile(stale)) Files.deleteIfExists(stale);
                }
                Files.deleteIfExists(sibling);
            }
        } catch (IOException | RuntimeException ignored) {
            // housekeeping only
        }
    }

    private static List<Path> list(Path directory) throws IOException {
        try (Stream<Path> files = Files.list(directory)) {
            return files.toList();
        }
    }

    private static void store(Path entry, byte[] content) {
        try {
            Path staged = Files.createTempFile(entry.getParent(), "entry-", ".tmp");
            try {
                Files.write(staged, content);
                try {
                    Files.move(staged, entry, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException unsupported) {
                    Files.move(staged, entry, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(staged);
            }
        } catch (IOException | RuntimeException unwritable) {
            // the result is still returned to the caller
        }
    }

    private static String key(byte[] content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
