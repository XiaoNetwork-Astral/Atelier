package me.bluefunny.atelier.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.BitSet;
import java.util.UUID;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.serialization.JsonOps;

import org.junit.jupiter.api.Test;

import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.core.UUIDUtil;
import net.minecraft.util.ExtraCodecs;

final class SiteMarksTest {
    private static JsonObject layer(UUID owner, String project, UUID author, BlockPos... cells) {
        var result = new JsonObject();
        result.addProperty("project", project);
        result.addProperty("section", SectionPos.asLong(cells[0]));
        result.add("player", UUIDUtil.CODEC.encodeStart(JsonOps.INSTANCE, owner).getOrThrow());
        var mask = new BitSet();

        for (var pos : cells) {
            mask.set(SectionPos.sectionRelativePos(pos));
        }
        var bits = ExtraCodecs.BIT_SET.encodeStart(JsonOps.INSTANCE, mask).getOrThrow();
        result.add("watched", bits);
        result.add("changed", bits);
        var authors = new JsonObject();
        authors.add(author.toString(), bits);
        result.add("authors", authors);
        return result;
    }

    @Test
    void overlappingHistoricalMasksKeepEveryEditAndSeparatePlayers() {
        var one = UUID.randomUUID();
        var two = UUID.randomUUID();
        var cell = new BlockPos(0, 68, 1);
        var original = layer(one, "default", one, cell, cell.east());
        var task = layer(one, "city", two, cell.east(), cell.east(2));

        for (boolean reverse : new boolean[]{false, true}) {
            var data = new JsonObject();
            var layers = new JsonArray();
            layers.add(reverse ? task : original);
            layers.add(reverse ? original : task);
            layers.add(layer(one, "town", two, cell.east(2)));
            layers.add(layer(two, "city", one, cell.east(3)));
            data.add("layers", layers);
            var ledger = SiteMarks.CODEC.parse(JsonOps.INSTANCE, data).getOrThrow();
            var saved = SiteMarks.CODEC.encodeStart(JsonOps.INSTANCE, ledger).getOrThrow();
            assertEquals(2, saved.getAsJsonObject().getAsJsonArray("layers").size());

            var restored = SiteMarks.CODEC.parse(JsonOps.INSTANCE, saved).getOrThrow();
            var scope = new SiteMarks.Scope(one, "new");
            assertEquals(3, restored.visitChanges(scope, null, pos -> true));
            assertEquals(one.toString(), restored.author(scope, cell));
            assertNull(restored.author(scope, cell.east()));
            assertTrue(restored.stale(scope, "new-reader", cell.east()));
            assertEquals(two.toString(), restored.author(scope, cell.east(2)));
            assertFalse(restored.stale(scope, "new-reader", cell.east(3)));
            assertEquals(1, restored.visitChanges(new SiteMarks.Scope(two, "city"), null, pos -> true));
        }
    }
}
