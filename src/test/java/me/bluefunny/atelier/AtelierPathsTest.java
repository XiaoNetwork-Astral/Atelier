package me.bluefunny.atelier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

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
}
