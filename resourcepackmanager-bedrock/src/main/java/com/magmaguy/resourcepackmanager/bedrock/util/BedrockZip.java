package com.magmaguy.resourcepackmanager.bedrock.util;

import com.magmaguy.resourcepackmanager.mixer.engine.internal.Cancellation;
import com.magmaguy.resourcepackmanager.mixer.engine.internal.PackFileIndex;
import com.magmaguy.resourcepackmanager.mixer.engine.internal.ParallelZipWriter;

import java.io.*;
import java.nio.file.*;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;

/**
 * Utility for zipping a Bedrock pack directory into a distributable .zip file.
 */
public class BedrockZip {

    /**
     * Zips a directory into a .zip file via temp-then-rename. The write goes to
     * {@code <zipName>.zip.tmp} first; only on a clean close is it moved to the final
     * path, so a reader of {@code <zipName>.zip} never sees a partially-written file.
     * BedrockConversion writes into a private per-conversion staging directory and then
     * publishes the finished zip to the served path itself, so in that use the
     * unchanged-zip short-circuit below never finds an earlier file.
     *
     * @param sourceDir the directory to zip
     * @param outputDir where to place the zip
     * @param zipName   the name of the zip file (without .zip extension)
     * @return the created zip File, or null on failure
     */
    public static File zip(File sourceDir, File outputDir, String zipName,
                           BooleanSupplier cancellationRequested) {
        return zip(sourceDir, outputDir, zipName, cancellationRequested, false);
    }

    /**
     * As {@link #zip(File, File, String, BooleanSupplier)}; {@code optimized} writes the smaller
     * layout of {@link ParallelZipWriter#writeOptimizedAsIs}: sizes in each local header instead of a
     * data descriptor, no timestamp extras, strongest deflate, and entries that deflate cannot shrink
     * stored as they are. The caller has already recompressed the PNG files.
     */
    public static File zip(File sourceDir, File outputDir, String zipName,
                           BooleanSupplier cancellationRequested, boolean optimized) {
        if (sourceDir == null || !sourceDir.isDirectory()) return null;
        if (outputDir == null) return null;
        if (zipName == null || zipName.isEmpty()) return null;

        if (!outputDir.exists()) outputDir.mkdirs();

        File zipFile = new File(outputDir, zipName + ".zip");
        File tmpFile = new File(outputDir, zipName + ".zip.tmp");
        Path sourcePath = sourceDir.toPath();

        try {
            // One traversal that keeps the attributes the directory read already produced, rather
            // than Files.walk + isRegularFile re-stat'ing every one of ~10k entries. Same sorted
            // order as before, so the archive bytes are unaffected.
            List<ParallelZipWriter.Entry> entries = PackFileIndex.sortedRegularFiles(sourcePath)
                    .stream()
                    .map(file -> new ParallelZipWriter.Entry(
                            file.relativePath(), file.path()))
                    .toList();
            checkCancelled(cancellationRequested);

            // Deflating the Bedrock bundle serially was the longest single step in a mix cycle.
            // ParallelZipWriter compresses entries on a bounded pool and splices them back in this
            // exact sorted order, reproducing ZipOutputStream's bytes exactly — which the
            // filesEqual() short-circuit below and Geyser's pack cache both depend on.
            try (OutputStream out = new BufferedOutputStream(new FileOutputStream(tmpFile), 1 << 16)) {
                if (optimized) {
                    ParallelZipWriter.writeOptimizedAsIs(entries, out, cancellationRequested);
                } else {
                    ParallelZipWriter.write(entries, out, cancellationRequested);
                }
            }
            checkCancelled(cancellationRequested);
        } catch (CancellationException cancelled) {
            try { Files.deleteIfExists(tmpFile.toPath()); } catch (IOException ignored) {}
            return null;
        } catch (IOException e) {
            com.magmaguy.resourcepackmanager.bedrock.BedrockLog.warn("Failed to zip Bedrock pack: " + e.getMessage());
            try { Files.deleteIfExists(tmpFile.toPath()); } catch (IOException ignored) {}
            return null;
        }

        try {
            checkCancelled(cancellationRequested);
            if (zipFile.isFile() && filesEqual(tmpFile.toPath(), zipFile.toPath(), cancellationRequested)) {
                Files.deleteIfExists(tmpFile.toPath());
                return zipFile;
            }
            Files.move(tmpFile.toPath(), zipFile.toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            // Fall back to non-atomic on filesystems that reject ATOMIC_MOVE; better to
            // ship a non-atomic write than to fail the whole pipeline.
            try {
                Files.move(tmpFile.toPath(), zipFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException e2) {
                com.magmaguy.resourcepackmanager.bedrock.BedrockLog.warn("Failed to publish Bedrock pack: " + e2.getMessage());
                try { Files.deleteIfExists(tmpFile.toPath()); } catch (IOException ignored) {}
                return null;
            }
        } catch (CancellationException cancelled) {
            try { Files.deleteIfExists(tmpFile.toPath()); } catch (IOException ignored) {}
            return null;
        }

        return zipFile;
    }

    private static boolean filesEqual(Path first, Path second,
                                      BooleanSupplier cancellationRequested) throws IOException {
        return Cancellation.contentEquals(first, second, cancellationRequested,
                "Bedrock pack archive operation cancelled");
    }

    private static void checkCancelled(BooleanSupplier cancellationRequested) {
        Cancellation.check(cancellationRequested, "Bedrock pack archive operation cancelled");
    }
}
