package me.bluefunny.atelier.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import net.minecraft.SharedConstants;
import net.minecraft.core.RegistryAccess;
import net.minecraft.util.datafix.DataFixers;
import net.minecraft.world.level.storage.SavedDataStorage;

final class WorldDataTest {
    @Test
    void oldBooksKeepTheirFileAcrossEditsAndNewPlayersUseAtelier(@TempDir Path folder) throws IOException {
        SharedConstants.tryDetectVersion();
        UUID owner = UUID.randomUUID();
        var data = new WorldData<>(ProjectBook.type(owner));
        Path current = folder.resolve("minecraft/atelier_" + owner + ".dat");
        Path legacy = folder.resolve("minecraft/axiom_atelier_" + owner + ".dat");
        try (var storage = open(folder)) {
            data.get(storage).select(new ProjectBook.Overview("bridge", "", null, 0, false));
        }

        assertTrue(Files.isRegularFile(current));
        Files.move(current, legacy);
        try (var storage = open(folder)) {
            ProjectBook book = data.get(storage);
            assertEquals("bridge", book.selected());
            book.select(new ProjectBook.Overview("market", "", null, 0, false));
        }

        assertFalse(Files.exists(current));
        try (var storage = open(folder)) {
            assertEquals("market", data.get(storage).selected());
        }
    }

    private static SavedDataStorage open(Path folder) {
        return new SavedDataStorage(folder, DataFixers.getDataFixer(),
                RegistryAccess.EMPTY);
    }
}
