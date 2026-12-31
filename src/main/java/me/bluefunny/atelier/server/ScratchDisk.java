package me.bluefunny.atelier.server;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;

/** The fallback covers all files in one temporary root, including mod sidecars. */
final class ScratchDisk {
    static final int MAX_RETRIES = 3;
    private static final int SCAN_INTERVAL = 20;
    private static final int RETRY_INTERVAL = 100;

    record Measurement(long usedBytes, boolean exceeded) {
    }

    private final Path root;
    private final Executor executor;
    private CompletableFuture<Measurement> scan;
    private Measurement measurement;
    private int limitMiB;
    private int lastStarted;
    private int failures;
    private boolean freshScan;
    private String error;
    private String pause;

    ScratchDisk(Path root, Executor executor) {
        this.root = root;
        this.executor = executor;
    }

    boolean exceeded(int tick, int requestedLimitMiB) {
        if (requestedLimitMiB != limitMiB) {
            if (limitMiB != 0) {
                recheck();
            }
            limitMiB = requestedLimitMiB;
            freshScan = true;
        }

        if (scan != null) {
            if (!scan.isDone()) {
                return false;
            }

            var completed = scan;
            scan = null;
            if (!freshScan) {
                try {
                    measurement = completed.join();
                    failures = 0;
                    error = null;
                    pause = null;
                    if (measurement.exceeded()) {
                        return true;
                    }
                } catch (CompletionException failure) {
                    var cause = failure.getCause();
                    if (cause instanceof Error fatal) {
                        throw fatal;
                    }
                    if (cause instanceof UncheckedIOException io) {
                        cause = io.getCause();
                    }
                    error = cause.getClass().getSimpleName();
                    String next = ++failures <= MAX_RETRIES
                            ? "retrying at " + RETRY_INTERVAL + "-server-tick intervals"
                            : "reapply valid scratch settings to retry";
                    pause = "Scratch storage measurement unavailable (" + error + "); " + next;
                }
            }
        }

        // Keep one scan in flight; a result for a superseded limit cannot lift a pause.
        int interval = failures == 0 ? SCAN_INTERVAL : RETRY_INTERVAL;
        if (freshScan || failures <= MAX_RETRIES && tick - lastStarted >= interval) {
            lastStarted = tick;
            freshScan = false;
            scan = CompletableFuture.supplyAsync(() -> {
                try {
                    return measure(root, (long) requestedLimitMiB << 20);
                } catch (IOException failure) {
                    throw new UncheckedIOException(failure);
                }
            }, executor);
        }

        return false;
    }

    int limitMiB() {
        return limitMiB;
    }

    Measurement measurement() {
        return measurement;
    }

    String error() {
        return error;
    }

    String pause() {
        return pause;
    }

    boolean retryExhausted() {
        return failures > MAX_RETRIES;
    }

    void retry() {
        if (error != null) {
            recheck();
        }
    }

    private void recheck() {
        freshScan = true;
        failures = 0;
        error = null;
        pause = "Rechecking private scratch storage against the configured limit";
    }

    static Measurement measure(Path root, long limit) throws IOException {
        class Counter extends SimpleFileVisitor<Path> {
            private Object rootKey;
            private long used;
            private boolean exceeded;

            @Override
            public FileVisitResult preVisitDirectory(Path path, BasicFileAttributes attributes) {
                if (root.equals(path)) {
                    rootKey = attributes.fileKey();
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path path, BasicFileAttributes attributes) throws IOException {
                if (root.equals(path)) {
                    throw new NotDirectoryException(path.toString());
                }
                if (attributes.isRegularFile()) {
                    long size = attributes.size();
                    exceeded = size > limit - used;
                    used = size > Long.MAX_VALUE - used ? Long.MAX_VALUE : used + size;
                }
                return exceeded ? FileVisitResult.TERMINATE : FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path path, IOException failure) throws IOException {
                // Sidecars can vanish during traversal, but losing the root makes the sample unusable.
                if (!root.equals(path) && failure instanceof NoSuchFileException) {
                    return FileVisitResult.CONTINUE;
                }
                throw failure;
            }
        }

        var counter = new Counter();
        Files.walkFileTree(root, counter);
        var attributes = Files.readAttributes(root, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isDirectory() || !Objects.equals(counter.rootKey, attributes.fileKey())) {
            throw new IOException("Temporary storage root changed during measurement");
        }
        return new Measurement(counter.used, counter.exceeded);
    }

    // The path comes exclusively from createTempDirectory. Never follow links to a mod's own storage.
    static void discard(Path root) throws IOException {
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                Files.deleteIfExists(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path dir, IOException failure) throws IOException {
                if (failure != null) {
                    throw failure;
                }

                Files.deleteIfExists(dir);
                return FileVisitResult.CONTINUE;
            }
        });
    }
}
