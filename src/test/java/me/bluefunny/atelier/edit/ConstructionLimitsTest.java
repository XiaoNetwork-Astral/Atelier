package me.bluefunny.atelier.edit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import me.bluefunny.atelier.config.Toml;

final class ConstructionLimitsTest {
    @TempDir
    Path directory;

    @Test
    void thresholdsUseTheMoreRestrictiveBandAtEachExactBoundary() {
        var limits = ConstructionLimits.defaults();
        int[] boundariesMillis = {15, 25, 35, 40, 45, 50, 75, 100};
        ConstructionLimits.Band[] expected = {
                band(15_000, 32_768, 1), band(12_000, 16_384, 1), band(8_000, 8_192, 1), band(4_000, 4_096, 1),
                band(1_000, 1_024, 1), band(500, 512, 1), band(500, 256, 1), band(250, 128, 1), band(250, 32, 5)
        };
        assertEquals(expected[0], limits.band(0));
        for (int i = 0; i < boundariesMillis.length; i++) {
            long boundary = boundariesMillis[i] * 1_000_000L;
            assertEquals(expected[i], limits.band(boundary - 1));
            assertEquals(expected[i + 1], limits.band(boundary));
        }
        assertEquals(expected[8], limits.band(Long.MAX_VALUE));
    }

    @Test
    void firstReadCreatesACompleteEditableConfigAndNextReadLeavesItAlone() throws IOException {
        var file = configFile();
        assertDefaults(ConstructionLimits.read(file));
        var saved = Toml.read(file);
        assertEquals(10, saved.get("pauseTicks").getAsInt());
        assertEquals(32_768, saved.getAsJsonObject("under15").get("cells").getAsInt());
        assertEquals(5, saved.getAsJsonObject("overloaded").get("period").getAsInt());

        var source = Files.readString(file) + "\n# Kept as written by the administrator.\n";
        Files.writeString(file, source);
        assertDefaults(ConstructionLimits.read(file));
        assertEquals(source, Files.readString(file));
    }

    @Test
    void partialOverridesKeepOmittedValuesAndCanRaiseDefaults() throws IOException {
        var file = configFile();
        Files.createDirectories(file.getParent());
        String source = """
                maxBatch = 64
                pauseTicks = 22
                recoveryCells = 131_072

                [under15]
                micros = 40_000
                cells = 131_072

                [under50]
                micros = 700
                cells = 640

                [under75]
                cells = 512

                [under100]
                cells = 512

                [overloaded]
                micros = 125
                cells = 512
                period = 7
                """;
        Files.writeString(file, source);

        var limits = ConstructionLimits.read(file);
        assertEquals(64, limits.maxBatch());
        assertEquals(22, limits.pauseTicks());
        assertEquals(131_072, limits.recoveryCells());
        assertEquals(band(40_000, 131_072, 1), limits.band(0));
        assertEquals(band(12_000, 16_384, 1), limits.band(15_000_000));
        assertEquals(band(700, 640, 1), limits.band(45_000_000));
        assertEquals(band(500, 512, 1), limits.band(50_000_000));
        assertEquals(band(250, 512, 1), limits.band(75_000_000));
        assertEquals(band(125, 512, 7), limits.band(100_000_000));
        assertEquals(source, Files.readString(file));
    }

    @Test
    void invalidConfigUsesOnlyDefaultsAndPreservesTheOriginal() throws IOException {
        var file = configFile();
        Files.createDirectories(file.getParent());
        var invalidEntries = List.of(
                "maxBatch = 513", "maxBatch = 256.0", "maxBatch = 120\nmaxBatch = 122",
                "pauseTicks = 201", "recoveryCells = 0", "recoveryCells = 9223372036854775807", "unknown = 1",
                "[unknown]", "under15 = 20", "[under15", "[under15]\n[under15]",
                "[under15]\nmicros = 40001", "[under15]\ncells = 131073", "[under15]\nperiod = 2",
                "[under15]\ncells = \"32768\"", "[under25]\ncells = 1000", "[under40]\nmicros = 500",
                "[overloaded]\nperiod = true", "[overloaded]\nperiod = 201", "[overloaded]\nperiod = 0",
                "[overloaded]\nmicros = 251",
                "[under50]\ncells = 600\n[under75]\ncells = 600\n[under100]\ncells = 600\n[overloaded]\ncells = 513");
        for (var invalid : invalidEntries) {
            var source = (invalid.startsWith("maxBatch") ? "pauseTicks = 22\n" : "maxBatch = 256\n") + invalid;
            Files.writeString(file, source);
            var limits = ConstructionLimits.read(file);
            assertEquals(512, limits.maxBatch(), invalid);
            assertEquals(10, limits.pauseTicks(), invalid);
            assertEquals(256, limits.recoveryCells(), invalid);
            assertEquals(band(15_000, 32_768, 1), limits.band(0), invalid);
            assertEquals(band(250, 32, 5), limits.band(100_000_000), invalid);
            assertEquals(source, Files.readString(file), invalid);
        }

        byte[] malformed = {(byte) 0xc3, 0x28};
        Files.write(file, malformed);
        assertDefaults(ConstructionLimits.read(file));
        assertArrayEquals(malformed, Files.readAllBytes(file));
    }

    @Test
    void blockedDirectoryAndNonRegularConfigAreNeverReplaced() throws IOException {
        var file = configFile();
        var folder = file.getParent();
        Files.createDirectory(folder.getParent());
        Files.writeString(folder, "not a directory");
        assertDefaults(ConstructionLimits.read(file));
        assertEquals("not a directory", Files.readString(folder));

        Files.delete(folder);
        Files.createDirectories(file);
        var marker = Files.writeString(file.resolve("keep"), "not a config file");
        assertDefaults(ConstructionLimits.read(file));
        assertEquals("not a config file", Files.readString(marker));
    }

    @Test
    void linkedConfigPathsAreNeverFollowedOrReplaced() throws IOException {
        var file = configFile();
        var config = file.getParent().getParent();
        var target = Files.createDirectories(directory.resolve("elsewhere"));
        var targetConfig = Files.createDirectories(target.resolve("atelier")).resolve(file.getFileName());
        link(config, target);
        assertDefaults(ConstructionLimits.read(file));
        assertTrue(Files.notExists(targetConfig));
        assertTrue(Files.isSymbolicLink(config));

        Files.delete(config);
        Files.createDirectory(config);
        link(file.getParent(), targetConfig.getParent());
        assertDefaults(ConstructionLimits.read(file));
        assertTrue(Files.notExists(targetConfig));
        assertTrue(Files.isSymbolicLink(file.getParent()));

        Files.delete(file.getParent());
        Files.createDirectory(file.getParent());
        link(file, targetConfig);
        assertDefaults(ConstructionLimits.read(file));
        assertTrue(Files.notExists(targetConfig));
        assertTrue(Files.isSymbolicLink(file));
        Files.writeString(targetConfig, "maxBatch = 128\n");
        assertDefaults(ConstructionLimits.read(file));
        assertTrue(Files.isSymbolicLink(file));
        assertEquals("maxBatch = 128\n", Files.readString(targetConfig));
    }

    private Path configFile() {
        return directory.resolve("config/atelier/construction.toml");
    }

    private static void link(Path link, Path target) {
        try {
            Files.createSymbolicLink(link, target);
        } catch (IOException | UnsupportedOperationException | SecurityException unsupported) {
            assumeTrue(false, "Symbolic links are unavailable");
        }
    }

    private static ConstructionLimits.Band band(int micros, int cells, int period) {
        return new ConstructionLimits.Band(micros * 1_000L, cells, period);
    }

    private static void assertDefaults(ConstructionLimits limits) {
        assertEquals(512, limits.maxBatch());
        assertEquals(10, limits.pauseTicks());
        assertEquals(256, limits.recoveryCells());
        assertEquals(band(15_000, 32_768, 1), limits.band(0));
        assertEquals(band(250, 32, 5), limits.band(100_000_000));
    }
}
