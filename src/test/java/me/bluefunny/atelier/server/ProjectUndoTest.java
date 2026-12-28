package me.bluefunny.atelier.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.google.gson.JsonObject;
import com.mojang.serialization.JsonOps;

import org.junit.jupiter.api.Test;

import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;

import me.bluefunny.atelier.edit.BlockRevisions;
import me.bluefunny.atelier.edit.BuildHistory;

final class ProjectUndoTest {
    @Test
    void anInterveningWriteInvalidatesTheSavedVersionEvenWhenItRestoresTheSameImage() {
        var original = new UndoRevisions();
        var pos = new BlockPos(-17, 71, 20);
        original.remember(pos, 71, true);
        original.remember(pos.east(), 72, true);
        var encoded = UndoRevisions.CODEC.encodeStart(JsonOps.INSTANCE, original).getOrThrow();
        var restored = UndoRevisions.CODEC.parse(JsonOps.INSTANCE, encoded).getOrThrow();
        assertEquals(original.world(), restored.world());
        assertTrue(BlockRevisions.Clock.next() > 72);
        assertTrue(restored.invalidate(SectionPos.asLong(pos), SectionPos.sectionRelativePos(pos)));
        var saved = UndoRevisions.CODEC.encodeStart(JsonOps.INSTANCE, restored).getOrThrow();
        var next = UndoRevisions.CODEC.parse(JsonOps.INSTANCE, saved).getOrThrow();
        assertFalse(next.invalidate(SectionPos.asLong(pos), SectionPos.sectionRelativePos(pos)));
        assertTrue(next.invalidate(SectionPos.asLong(pos.east()), SectionPos.sectionRelativePos(pos.east())));
        assertEquals(72, next.through());
    }

    @Test
    void anUnlicensedOrIncompleteRangeDoesNotExposeWorkRewind() {
        var records = new HashMap<String, String>();
        var archive = new ProjectUndo(records);
        var marker = UUID.randomUUID();
        var conversation = UUID.randomUUID().toString();
        var history = new BuildHistory(UUID.randomUUID());
        var id = UUID.randomUUID();
        archive.mark(marker, conversation, "house", Map.of());
        archive.accept(id);
        assertTrue(records.isEmpty());
        assertFalse(archive.tracking(id));
        archive.retain(new UndoRevisions());
        archive.mark(marker, conversation, "house", Map.of());
        assertNotNull(archive.rewind(marker, conversation, "house"));
        assertNull(archive.rewind(marker, "other", "house"));
        assertNull(archive.rewind(marker, conversation, "other"));

        var receipt = new JsonObject();
        receipt.addProperty("agent", "Agent@" + conversation);
        receipt.addProperty("sequence", 1);
        receipt.addProperty("changed", 1);
        records.put("receipt/" + id, receipt.toString());
        var slices = new WorkSlices();
        var task = archive.load(null, UUID.randomUUID(), history, List.of(id),
                archive.rewind(marker, conversation, "house"), slices, player -> false, () -> false);
        assertFalse(task.isDone());
        slices.tick(Long.MAX_VALUE);
        assertNull(task.join());
        archive.retain(null);
        assertNull(archive.rewind(marker, conversation, "house"));
    }
}
