package com.magmaguy.resourcepackmanager.bedrock;

import com.magmaguy.magmacore.util.Logger;
import com.magmaguy.resourcepackmanager.mixer.engine.internal.Sha1;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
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
    private static volatile boolean saidThatThereIsNoCopy;

    private GeyserPackCopies() {
    }

    /** Whether this is a file made here, and not the published one that {@link #keep} falls back to. */
    static boolean isCopy(File file) {
        return NAME.matcher(file.getName()).matches();
    }

    /**
     * Keeps this version of the published pack under a name of its own.
     *
     * @return the copy, or the published file itself where none can be made: no hard links and no room, for example
     * @throws IOException when the pack was replaced meanwhile, so that neither is the expected version
     */
    static File keep(File pack, String expectedSha1) throws IOException {
        File copy = pack.toPath().resolveSibling(PREFIX + THIS_RUN + "-" + UUID.randomUUID() + ".zip").toFile();
        IOException noCopy = null;
        try {
            linkOrCopy(pack.toPath(), copy.toPath());
        } catch (IOException failure) {
            noCopy = failure;
        }
        File kept = noCopy == null ? copy : pack;
        boolean expected = false;
        try {
            expected = expectedSha1.equalsIgnoreCase(Sha1.hex(kept));
        } finally {
            if (noCopy != null || !expected) deleteOrLeave(copy.toPath());
        }
        if (!expected) throw new IOException("the pack was replaced while a copy of it was made");
        if (noCopy != null && !saidThatThereIsNoCopy) {
            saidThatThereIsNoCopy = true;
            Logger.warn("Could not make a copy of the Bedrock pack in " + pack.getParent() + " (" + noCopy
                    + "), so Bedrock players get the published file itself. Who downloads it while a new version replaces"
                    + " it has to join again. A copy needs " + (pack.length() >> 20) + " MB of free disk space there.");
        }
        return kept;
    }

    private static void linkOrCopy(Path pack, Path copy) throws IOException {
        try {
            // The published name only ever gets a new file, so a second name for this one is a copy
            // that costs neither time nor space.
            Files.createLink(copy, pack);
        } catch (IOException | UnsupportedOperationException noLinksHere) {
            Files.copy(pack, copy);
        }
    }

    /** What stays goes at the next start. */
    private static void deleteOrLeave(Path copy) {
        try {
            Files.deleteIfExists(copy);
        } catch (IOException inUse) {
            // See above.
        }
    }

    /**
     * Players who join from now on get a newer version. A copy goes once every download of it has ended. The
     * published file is not ours to delete.
     */
    static synchronized void replaced(File offered) {
        long now = System.nanoTime();
        if (isCopy(offered)) REPLACED.add(new Replaced(offered.toPath(), now));
        while (!REPLACED.isEmpty() && now - REPLACED.peek().nanos() > LAST_DOWNLOAD_NANOS) deleteOrLeave(REPLACED.poll().copy());
    }

    /**
     * Removes the copies earlier runs of the server left in this folder.
     *
     * @return the names of those that could not be removed
     */
    static List<String> deleteFromEarlierRuns(File outputDir) {
        List<String> stuck = new ArrayList<>();
        File[] copies = outputDir.listFiles((folder, name) -> NAME.matcher(name).matches() && !name.startsWith(PREFIX + THIS_RUN + "-"));
        if (copies != null) for (File copy : copies) try {
            if (Files.isRegularFile(copy.toPath(), LinkOption.NOFOLLOW_LINKS)) Files.deleteIfExists(copy.toPath());
        } catch (IOException | RuntimeException inUse) {
            stuck.add(copy.getName());
        }
        return stuck;
    }
}
