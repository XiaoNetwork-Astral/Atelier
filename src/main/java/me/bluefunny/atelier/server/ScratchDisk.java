package me.bluefunny.atelier.server;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.concurrent.CompletableFuture;

/** The fallback covers all files in one temporary root, including mod sidecars. */
final class ScratchDisk {
    private final Path root;
    private CompletableFuture<Boolean> scan;
    private int previousLimit;
    private int lastStarted;

    ScratchDisk(Path root) {
        this.root = root;
    }

    boolean exceeded(int tick, int limitMiB) {
        if (scan != null) {
            if (!scan.isDone()) {
                return false;
            }

            boolean over = scan.join();
            scan = null;
            if (over && previousLimit == limitMiB) {
                return true;
            }
        }

        // Never walk a mod's directory tree on the server thread. Apply a changed limit to a fresh measurement.
        if (previousLimit != limitMiB || tick - lastStarted >= 20) {
            lastStarted = tick;
            previousLimit = limitMiB;
            scan = CompletableFuture.supplyAsync(() -> exceeds(root, (long) limitMiB << 20));
        }

        return false;
    }

    static boolean exceeds(Path root, long limit) {
        class Counter extends SimpleFileVisitor<Path> {
            private long remaining = limit;

            @Override
            public FileVisitResult visitFile(Path path, BasicFileAttributes attributes) {
                if (attributes.isRegularFile()) {
                    remaining -= attributes.size();
                }

                return remaining < 0 ? FileVisitResult.TERMINATE : FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path path, IOException failure) throws IOException {
                // A sidecar can disappear between listing its parent and reading its attributes.
                if (failure instanceof NoSuchFileException) {
                    return FileVisitResult.CONTINUE;
                }
                throw failure;
            }
        }

        var counter = new Counter();
        try {
            Files.walkFileTree(root, counter);
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }

        return counter.remaining < 0;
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
