package com.magmaguy.resourcepackmanager.bedrock.compact;

import com.magmaguy.resourcepackmanager.mixer.engine.internal.Cancellation;
import com.magmaguy.resourcepackmanager.mixer.optimize.PngOptimizer;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

/**
 * The lossless passes the {@code optimizeResourcePack} setting adds to a staged Bedrock pack.
 * Each one keeps what a Bedrock player sees: texture pixels, geometry, animations and every other
 * JSON value stay as they were; only encodings, whitespace and file boundaries change. Each pass
 * depends only on the staged files, in path order, so the same input still produces the same pack.
 */
public final class BedrockPackCompactor {
    /** PNG files above this size are left alone, as the Java pack's zip writer does. */
    static final long MAX_PNG_BYTES = 8L * 1024 * 1024;
    private static final int MAX_WORKERS = 4;
    private static final AtomicInteger POOL_INDEX = new AtomicInteger();

    private BedrockPackCompactor() {
    }

    /** What the texture and JSON passes did. */
    public record FileResult(int filesRewritten, long bytesBefore, long bytesAfter) {
    }

    /**
     * Re-encodes every PNG in the pack with {@link PngOptimizer}, which keeps every pixel, including
     * the colour under fully transparent pixels. Run it before the exact-duplicate texture pass:
     * once equal pixels encode to equal bytes, more copies collapse into one file.
     */
    public static FileResult recompressPngs(Path packRoot, BooleanSupplier cancellationRequested) throws IOException {
        List<Path> pngs = files(packRoot, ".png");
        return forEach(pngs, cancellationRequested, file -> {
            long size = Files.size(file);
            if (size > MAX_PNG_BYTES) return new long[]{size, size};
            byte[] original = Files.readAllBytes(file);
            byte[] optimized = PngOptimizer.optimize(original);
            if (optimized == original || optimized.length >= original.length) return new long[]{size, size};
            Path temporary = file.resolveSibling(file.getFileName() + ".rspm-png.tmp");
            Files.write(temporary, optimized);
            try {
                Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException atomicMoveFailed) {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
            }
            return new long[]{size, optimized.length};
        });
    }

    /** Minifies every {@code .json} file in the pack with {@link JsonMinifier}. */
    public static FileResult minifyJson(Path packRoot, BooleanSupplier cancellationRequested) throws IOException {
        List<Path> jsonFiles = files(packRoot, ".json");
        return forEach(jsonFiles, cancellationRequested, file -> {
            long before = Files.size(file);
            JsonMinifier.minifyFile(file);
            return new long[]{before, Files.size(file)};
        });
    }

    private interface FileTask {
        /** @return {bytes before, bytes after} */
        long[] apply(Path file) throws IOException;
    }

    private static FileResult forEach(List<Path> files, BooleanSupplier cancellationRequested, FileTask task)
            throws IOException {
        if (files.isEmpty()) return new FileResult(0, 0, 0);
        AtomicInteger rewritten = new AtomicInteger();
        AtomicLong before = new AtomicLong();
        AtomicLong after = new AtomicLong();
        int workers = Math.max(1, Math.min(MAX_WORKERS, Runtime.getRuntime().availableProcessors()));
        int poolId = POOL_INDEX.incrementAndGet();
        AtomicInteger threadId = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(workers, runnable -> {
            Thread thread = new Thread(runnable, "RSPM-bedrock-compact-" + poolId + "-" + threadId.incrementAndGet());
            thread.setDaemon(true);
            thread.setPriority(Thread.NORM_PRIORITY - 1);
            return thread;
        });
        try {
            List<Future<?>> futures = new ArrayList<>(workers);
            AtomicInteger next = new AtomicInteger();
            for (int worker = 0; worker < workers; worker++) {
                futures.add(pool.submit(() -> {
                    int index;
                    while ((index = next.getAndIncrement()) < files.size()) {
                        Cancellation.check(cancellationRequested, "Bedrock pack compaction cancelled");
                        long[] sizes = task.apply(files.get(index));
                        before.addAndGet(sizes[0]);
                        after.addAndGet(sizes[1]);
                        if (sizes[1] != sizes[0]) rewritten.incrementAndGet();
                    }
                    return null;
                }));
            }
            for (Future<?> future : futures) {
                try {
                    future.get();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new CancellationException("Bedrock pack compaction cancelled");
                } catch (ExecutionException failed) {
                    Throwable cause = failed.getCause();
                    if (cause instanceof CancellationException cancelled) throw cancelled;
                    if (cause instanceof IOException ioException) throw ioException;
                    if (cause instanceof RuntimeException runtime) throw runtime;
                    if (cause instanceof Error error) throw error;
                    throw new IOException(cause);
                }
            }
        } finally {
            pool.shutdownNow();
        }
        return new FileResult(rewritten.get(), before.get(), after.get());
    }

    private static List<Path> files(Path root, String extension) throws IOException {
        if (!Files.isDirectory(root)) return List.of();
        try (Stream<Path> stream = Files.walk(root)) {
            return stream.filter(Files::isRegularFile)
                    .filter(file -> file.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(extension))
                    .sorted(Comparator.comparing(file -> root.relativize(file).toString().replace('\\', '/')))
                    .toList();
        }
    }
}
