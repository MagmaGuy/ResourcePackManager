package com.magmaguy.resourcepackmanager.bedrock;

import com.magmaguy.magmacore.util.Logger;
import com.magmaguy.resourcepackmanager.mixer.engine.internal.Sha1;

import java.io.File;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * The files Geyser reads the Bedrock pack from: one per version of the pack, and none is ever changed.
 *
 * <p>Geyser opens the pack's path again for every piece a player downloads. The published pack is replaced
 * under its own name, so a player who was downloading it got the first pieces of one version and the rest of
 * another. A copy stays until long after its last download, whatever is published in the meantime.</p>
 */
final class GeyserPackCopies {
    private static final String PREFIX = ".rspm-geyser-";
    /** This run of the server: copies of earlier runs have no downloads left. */
    private static final String THIS_RUN = ProcessHandle.current().pid() + "-"
            + ProcessHandle.current().info().startInstant().map(java.time.Instant::toEpochMilli).orElse(0L);
    /** Exactly the names written here, so nothing an admin put into the folder is taken for one. */
    private static final Pattern NAME = Pattern.compile("\\.rspm-geyser-[0-9]+-[0-9]+-[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}\\.zip");
    /** Geyser sends 256 KB up to five times a second: far longer than any pack takes. */
    private static final long LAST_DOWNLOAD_NANOS = TimeUnit.HOURS.toNanos(1);

    private record Replaced(Path copy, long nanos) {
    }

    private static final Deque<Replaced> REPLACED = new ArrayDeque<>();

    private GeyserPackCopies() {
    }

    /**
     * Keeps this version of the published pack under a name of its own.
     *
     * @throws IOException also when the pack was replaced meanwhile, so that the copy is not the expected version
     */
    static File keep(File pack, String expectedSha1) throws IOException {
        Path copy = pack.toPath().resolveSibling(PREFIX + THIS_RUN + "-" + UUID.randomUUID() + ".zip");
        try {
            try {
                // The published name only ever gets a new file, so a second name for this one is a copy
                // that costs neither time nor space.
                Files.createLink(copy, pack.toPath());
            } catch (IOException | UnsupportedOperationException noLinksHere) {
                Files.copy(pack.toPath(), copy);
            }
            if (!expectedSha1.equalsIgnoreCase(Sha1.hex(copy.toFile())))
                throw new IOException("the pack was replaced while a copy of it was made");
            return copy.toFile();
        } catch (IOException failure) {
            try {
                Files.deleteIfExists(copy);
            } catch (IOException leftover) {
                failure.addSuppressed(leftover);
            }
            throw failure;
        }
    }

    /** Players who join from now on get a newer version. The copy goes once every download of it has ended. */
    static synchronized void replaced(File copy) {
        long now = System.nanoTime();
        REPLACED.add(new Replaced(copy.toPath(), now));
        while (!REPLACED.isEmpty() && now - REPLACED.peek().nanos() > LAST_DOWNLOAD_NANOS) {
            Path old = REPLACED.poll().copy();
            try {
                Files.deleteIfExists(old);
            } catch (IOException inUse) {
                // Goes at the next start.
            }
        }
    }

    /** Removes the copies earlier runs of the server left in this folder. */
    static void deleteFromEarlierRuns(File outputDir) {
        if (!outputDir.isDirectory()) return;
        try (DirectoryStream<Path> files = Files.newDirectoryStream(outputDir.toPath(), PREFIX + "*.zip")) {
            for (Path file : files) {
                String name = file.getFileName().toString();
                if (!NAME.matcher(name).matches() || name.startsWith(PREFIX + THIS_RUN + "-")
                        || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) continue;
                Files.deleteIfExists(file);
            }
        } catch (IOException | java.nio.file.DirectoryIteratorException failure) {
            Logger.warn("Could not remove old copies of the Bedrock pack from " + outputDir + ": " + failure.getMessage());
        }
    }
}
