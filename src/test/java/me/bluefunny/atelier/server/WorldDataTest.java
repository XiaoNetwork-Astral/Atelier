package me.bluefunny.atelier.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.serialization.JsonOps;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.RegistryAccess;
import net.minecraft.util.datafix.DataFixers;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.storage.DimensionDataStorage;

import me.bluefunny.atelier.protocol.ProjectRegions;

final class WorldDataTest {
    @Test
    void oldBooksKeepTheirFileAcrossEditsAndNewPlayersUseAtelier(@TempDir Path folder) throws IOException {
        SharedConstants.tryDetectVersion();
        UUID owner = UUID.randomUUID();
        UUID newcomer = UUID.randomUUID();
        var data = new WorldData<>(ProjectBook.type(owner));
        var fresh = new WorldData<>(ProjectBook.type(newcomer));
        Path current = folder.resolve("atelier_" + owner + ".dat");
        Path legacy = folder.resolve("axiom_atelier_" + owner + ".dat");

        var records = new JsonObject();
        records.addProperty("current", "bridge");
        records.addProperty("project/bridge", "");
        records.addProperty("entry/bridge/goal/bridge", """
                {"kind":"goal","name":"bridge","note":"keep the old bridge intact","area":{"from":[0,64,0]}}
                """);
        var saved = new JsonObject();
        saved.add("records", records);
        var original = ProjectBook.CODEC.parse(JsonOps.INSTANCE, saved).result().orElseThrow();
        var root = new ProjectRegions.Root(1, UUID.randomUUID(), BlockBox.of(new BlockPos(0, 64, 0)));
        var group = ProjectRegions.groups(List.of(root)).getFirst();
        var access = new SelectionAccess(List.of(), List.of());
        var note = JsonParser.parseString("{\"kind\":\"goal\",\"name\":\"market\",\"note\":\"build a market\"}")
                .getAsJsonObject();

        try (var storage = open(folder)) {
            storage.set(data.legacy(), original);
            original.setDirty();

            var book = fresh.get(storage);
            book.command(note, "put", book.resolve(note, group, access));
        }

        assertTrue(Files.isRegularFile(legacy));
        assertTrue(Files.isRegularFile(folder.resolve("atelier_" + newcomer + ".dat")));
        assertFalse(Files.exists(folder.resolve("axiom_atelier_" + newcomer + ".dat")));
        try (var storage = open(folder)) {
            var book = data.get(storage);
            assertEquals("bridge", book.actionNamespace());
            var source = book.resolve(note, group, access);
            assertEquals(root.key().toString(), source);
            book.command(note, "put", source);
        }

        assertFalse(Files.exists(current));
        try (var storage = open(folder)) {
            var book = data.get(storage);
            assertEquals("bridge", book.actionNamespace());
            var query = ProjectBook.Overview.parse(new JsonObject());
            var entries = book.overview(query, null, access, group, false, "").getAsJsonArray("entries");
            assertEquals(2, entries.size());
            var notes = entries.asList().stream().map(item -> item.getAsJsonObject().get("note").getAsString())
                    .sorted().toList();
            assertEquals(List.of("build a market", "keep the old bridge intact"), notes);
            assertEquals("build a market", book.command(note, "get", book.resolve(note, group, access))
                    .get("note").getAsString());
        }
    }

    private static DimensionDataStorage open(Path folder) {
        return new DimensionDataStorage(new SavedData.Context(null, 0), folder, DataFixers.getDataFixer(),
                RegistryAccess.EMPTY);
    }
}
