package me.bluefunny.atelier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class AtelierPathsTest {
    @Test
    void newInstancesAndUpgradesResolveEachDirectoryIndependently(@TempDir Path game) throws IOException {
        var config = game.resolve("config");
        assertEquals(game.resolve("atelier"), AtelierPaths.directory(game));
        assertEquals(config.resolve("atelier"), AtelierPaths.directory(config));
        assertEquals(game.resolve(".atelier/chatgpt"), AtelierPaths.registrations(game));

        var old = Files.createDirectories(config.resolve("axiom-atelier"));
        Files.writeString(old.resolve("http-consents.txt"), "test");
        assertEquals("test", Files.readString(AtelierPaths.directory(config).resolve("http-consents.txt")));
        assertEquals(game.resolve("atelier"), AtelierPaths.directory(game));
        var structures = Files.createDirectories(game.resolve("axiom-atelier/structures"));
        assertEquals(structures, AtelierPaths.directory(game).resolve("structures"));
        assertFalse(Files.exists(config.resolve("atelier")));
        assertFalse(Files.exists(game.resolve("atelier")));

        var current = Files.createDirectories(config.resolve("atelier"));
        assertEquals(current, AtelierPaths.directory(config));
        assertFalse(Files.exists(current.resolve("http-consents.txt")));
        assertEquals("test", Files.readString(old.resolve("http-consents.txt")));
    }

    @Test
    void newSettingsDoNotHideTheLegacyInstallationAcrossRestarts(@TempDir Path config) throws IOException {
        var current = AtelierPaths.configuration(config);
        var legacy = Files.createDirectories(AtelierPaths.legacy(config));
        Files.writeString(legacy.resolve("workspace.properties"), "connection=SUBSCRIPTION");
        assertEquals(legacy, AtelierPaths.legacyConfiguration(current, legacy));

        Files.createDirectories(current);
        for (String name : List.of("selection-limits.toml", "scratch.toml", "workspace.toml",
                "placement.toml", "mcp.toml", "api.toml")) {
            Files.writeString(current.resolve(name), "");
        }
        assertEquals(legacy, AtelierPaths.legacyConfiguration(AtelierPaths.configuration(config),
                AtelierPaths.legacy(config)));
    }

    @Test
    void anyOldFileChoosesOneInstallationWithoutMixingItsPrivateData(@TempDir Path config) throws IOException {
        var oldFiles = List.of("workspace.properties", "placement-rules.json", "mcp-settings.json",
                "api-profiles.json", "http-consents.txt");
        for (String name : oldFiles) {
            var instance = config.resolve(name);
            var current = Files.createDirectories(AtelierPaths.configuration(instance));
            var legacy = Files.createDirectories(AtelierPaths.legacy(instance));
            Files.writeString(current.resolve(name), "current");
            Files.writeString(current.resolve("selection-limits.toml"), "");
            for (String oldFile : oldFiles) {
                Files.writeString(legacy.resolve(oldFile), "old");
            }
            Files.createDirectories(legacy.resolve("conversations"));

            assertEquals(current, AtelierPaths.legacyConfiguration(current, legacy));
            assertEquals(legacy, AtelierPaths.conversationDirectory(current, legacy));
        }
    }

    @Test
    void danglingCurrentMarkerBlocksFallbackAndLinkedInstallationsAreNotUsed(@TempDir Path config)
            throws IOException {
        var current = Files.createDirectories(AtelierPaths.configuration(config));
        var legacy = Files.createDirectories(AtelierPaths.legacy(config));
        Files.writeString(legacy.resolve("workspace.properties"), "old");
        var broken = current.resolve("workspace.properties");
        var other = Files.createDirectories(config.resolve("another/config"));
        Files.createDirectories(other.resolve("conversations"));
        Files.writeString(other.resolve("workspace.properties"), "unrelated");
        var secondConfig = Files.createDirectories(config.resolve("second"));
        var linkedLegacy = AtelierPaths.legacy(secondConfig);
        try {
            Files.createSymbolicLink(broken, current.resolve("missing"));
            Files.createSymbolicLink(linkedLegacy, other);
        } catch (IOException | UnsupportedOperationException | SecurityException unsupported) {
            assumeTrue(false, "Symbolic links are unavailable");
        }

        assertEquals(current, AtelierPaths.legacyConfiguration(current, legacy));
        var secondCurrent = AtelierPaths.configuration(secondConfig);
        assertEquals(secondCurrent, AtelierPaths.legacyConfiguration(secondCurrent, linkedLegacy));
        assertEquals(secondCurrent, AtelierPaths.conversationDirectory(secondCurrent, linkedLegacy));
    }

    @Test
    void historyRemainsInPlaceWhenTheNewConfigurationRootIsCreated(@TempDir Path game) throws IOException {
        var config = game.resolve("config");
        var current = AtelierPaths.configuration(config);
        var legacy = AtelierPaths.legacy(config);
        assertEquals(config.resolve("atelier"), current);
        assertEquals(config.resolve("axiom-atelier"), legacy);
        assertEquals(current, AtelierPaths.conversationDirectory(current, legacy));

        var oldHistory = Files.createDirectories(legacy.resolve("conversations"));
        var oldArchive = Files.writeString(oldHistory.resolve("world.json"), "legacy");
        Files.createDirectories(current);

        assertEquals(legacy, AtelierPaths.conversationDirectory(current, legacy));
        assertFalse(Files.exists(current.resolve("conversations")));

        var newHistory = Files.createDirectories(current.resolve("conversations"));
        Files.writeString(newHistory.resolve("world.json"), "current");
        assertEquals(current, AtelierPaths.conversationDirectory(current, legacy));
        assertEquals("legacy", Files.readString(oldArchive));
        assertEquals("current", Files.readString(newHistory.resolve("world.json")));
    }
}
