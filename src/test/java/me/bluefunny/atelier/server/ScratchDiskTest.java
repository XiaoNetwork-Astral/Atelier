package me.bluefunny.atelier.server;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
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

        assertFalse(ScratchDisk.exceeds(first, 256));
        assertTrue(ScratchDisk.exceeds(first, 255));
        assertTrue(ScratchDisk.exceeds(other, 256));
        ScratchDisk.discard(first);
        assertFalse(Files.exists(first));
        assertTrue(Files.exists(other.resolve("unrelated.bin")));
    }
}
