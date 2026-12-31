package me.bluefunny.atelier.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class ScratchDiskTest {
    @Test
    void includesSidecarsAndRetainsTheExactQuota(@TempDir Path dir) throws IOException {
        var first = Files.createDirectory(dir.resolve("first"));
        var other = Files.createDirectory(dir.resolve("second"));
        var nested = Files.createDirectories(first.resolve("void").resolve("mod"));
        Files.write(first.resolve("cache.bin"), new byte[123]);
        Files.write(nested.resolve("data.bin"), new byte[133]);
        Files.write(other.resolve("unrelated.bin"), new byte[257]);

        assertEquals(new ScratchDisk.Measurement(256, false), ScratchDisk.measure(first, 256));
        assertEquals(new ScratchDisk.Measurement(256, true), ScratchDisk.measure(first, 255));
        assertEquals(new ScratchDisk.Measurement(257, true), ScratchDisk.measure(other, 256));
        ScratchDisk.discard(first);
        assertFalse(Files.exists(first));
        assertTrue(Files.exists(other.resolve("unrelated.bin")));
    }

    @Test
    void aMissingOrReplacedRootCannotPassAsAnEmptyDirectory(@TempDir Path dir) throws IOException {
        var root = dir.resolve("world");
        assertThrows(NoSuchFileException.class, () -> ScratchDisk.measure(root, 256));
        Files.createFile(root);
        assertThrows(NotDirectoryException.class, () -> ScratchDisk.measure(root, 256));
    }

    @Test
    void boundedRechecksNeverAcceptAnUnreadableOrOverQuotaDirectory(@TempDir Path dir) throws IOException {
        var root = dir.resolve("world");
        var disk = new ScratchDisk(root, Runnable::run);
        assertFalse(disk.exceeded(0, 1));
        for (int tick = 1; tick <= 1000; tick++) {
            assertFalse(disk.exceeded(tick, 1));
            assertNotNull(disk.pause());
        }

        Files.createDirectory(root);
        Files.write(root.resolve("sidecar.bin"), new byte[(1 << 20) + 1]);
        for (int tick = 1001; tick <= 2000; tick++) {
            assertFalse(disk.exceeded(tick, 1));
        }
        assertNotNull(disk.pause());
        assertTrue(disk.retryExhausted());
        assertNull(disk.measurement());

        disk.retry();
        assertFalse(disk.retryExhausted());
        assertFalse(disk.exceeded(2001, 1));
        assertNotNull(disk.pause());
        assertTrue(disk.exceeded(2002, 1));
        assertEquals(new ScratchDisk.Measurement((1 << 20) + 1, true), disk.measurement());
    }

    @Test
    void aSuccessfulRecheckResumesAfterATransientMeasurementFailure(@TempDir Path dir) throws IOException {
        var root = dir.resolve("world");
        var disk = new ScratchDisk(root, Runnable::run);
        assertFalse(disk.exceeded(0, 1));
        assertFalse(disk.exceeded(1, 1));
        assertNotNull(disk.pause());

        Files.createDirectory(root);
        Files.write(root.resolve("sidecar.bin"), new byte[10]);
        for (int tick = 2; tick <= 1000 && disk.pause() != null; tick++) {
            assertFalse(disk.exceeded(tick, 1));
        }
        assertNull(disk.pause());
        assertEquals(new ScratchDisk.Measurement(10, false), disk.measurement());
    }

    @Test
    void aChangedLimitCannotConsumeAResultFromTheOldLimit(@TempDir Path dir) throws IOException {
        Files.write(dir.resolve("sidecar.bin"), new byte[(1 << 20) + 1]);
        var disk = new ScratchDisk(dir, Runnable::run);
        assertFalse(disk.exceeded(0, 1));

        assertFalse(disk.exceeded(1, 2));
        assertNotNull(disk.pause());
        assertFalse(disk.exceeded(2, 2));
        assertNull(disk.pause());
        assertEquals(new ScratchDisk.Measurement((1 << 20) + 1, false), disk.measurement());

        assertFalse(disk.exceeded(3, 1));
        assertNotNull(disk.pause());
        assertTrue(disk.exceeded(4, 1));
    }
}
