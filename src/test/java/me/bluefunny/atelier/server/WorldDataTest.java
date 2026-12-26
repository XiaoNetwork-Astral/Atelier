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
import net.minecraft.world.level.storage.DimensionDataStorage;

final class WorldDataTest {
    @Test
    void oldBooksKeepTheirFileAcrossEditsAndNewPlayersUseAtelier(@TempDir Path folder) throws IOException {
        SharedConstants.tryDetectVersion();
        UUID owner = UUID.randomUUID();
        var data = new WorldData<>(ProjectBook.type(owner));
        Path current = folder.resolve("atelier_" + owner + ".dat");
        Path legacy = folder.resolve("axiom_atelier_" + owner + ".dat");
        {
            var storage = open(folder);
            data.get(storage).select(new ProjectBook.Overview("bridge", "", null, 0, false));
            storage.save();
        }

        assertTrue(Files.isRegularFile(current));
        Files.move(current, legacy);
        {
            var storage = open(folder);
            ProjectBook book = data.get(storage);
            assertEquals("bridge", book.selected());
            book.select(new ProjectBook.Overview("market", "", null, 0, false));
            storage.save();
        }

        assertFalse(Files.exists(current));
        {
            var storage = open(folder);
            assertEquals("market", data.get(storage).selected());
        }
    }

    private static DimensionDataStorage open(Path folder) {
        return new DimensionDataStorage(folder.toFile(), DataFixers.getDataFixer(),
                RegistryAccess.EMPTY);
    }
}
