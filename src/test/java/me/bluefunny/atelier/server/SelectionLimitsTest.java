package me.bluefunny.atelier.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class SelectionLimitsTest {
    @Test
    void migratesShutdownOnceAndUsesHandEditedToml(@TempDir Path dir) throws Exception {
        var file = dir.resolve("atelier/selection-limits.toml");
        var legacy = dir.resolve("atelier-selections.txt");
        Files.writeString(legacy, "0\n");

        assertEquals(0, ManagementServer.loadLimit(file, legacy));
        assertEquals("0\n", Files.readString(legacy));
        Files.writeString(legacy, "256\n");
        assertEquals(0, ManagementServer.loadLimit(file, legacy));

        String edited = "# Limit new AI selections.\n\nselectionLimit = 1_28 # Per player\n";
        Files.writeString(file, edited);
        assertEquals(128, ManagementServer.loadLimit(file, legacy));
        assertEquals(edited, Files.readString(file));
    }

    @Test
    void invalidTomlDisablesNewSelectionsWithoutFallingBackAndAllowsExplicitRepair(@TempDir Path dir)
            throws Exception {
        var file = Files.createDirectory(dir.resolve("atelier")).resolve("selection-limits.toml");
        var legacy = dir.resolve("atelier-selections.txt");
        Files.writeString(legacy, "256\n");
        for (String invalid : List.of("selectionLimit = -1\n", "selectionLimit = 257\n",
                "selectionLimit = 4.0\n", "selectionLimit = \"4\"\n", "selectionLimit =\n",
                "selectionLimit = 0\nselectionLimit = 256\n", "# Missing limit\n")) {
            Files.writeString(file, invalid);
            assertEquals(0, ManagementServer.loadLimit(file, legacy));
            assertEquals(invalid, Files.readString(file));
        }
        ManagementServer.storeLimit(file, 12);
        assertEquals(12, ManagementServer.loadLimit(file, legacy));
        assertEquals("256\n", Files.readString(legacy));
    }

    @Test
    void invalidLegacyFileIsNotReplacedWithPermissiveDefaults(@TempDir Path dir) throws Exception {
        var file = dir.resolve("atelier/selection-limits.toml");
        var legacy = dir.resolve("atelier-selections.txt");
        for (String invalid : List.of("not a limit\n", "-1\n", "257\n")) {
            Files.writeString(legacy, invalid);
            assertEquals(0, ManagementServer.loadLimit(file, legacy));
            assertTrue(Files.notExists(file));
            assertEquals(invalid, Files.readString(legacy));
        }
        Files.delete(legacy);
        assertEquals(32, ManagementServer.loadLimit(file, legacy));
        assertTrue(Files.notExists(legacy));
    }
}
