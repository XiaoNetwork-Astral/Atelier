package me.bluefunny.atelier.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.UUID;

import org.junit.jupiter.api.Test;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtOps;

class ProjectRecordsTest {
    @Test
    void legacyStringMapSurvivesSelectionRestoreAndSaveIncludingUnknownKeys() {
        var tag = new CompoundTag();
        var records = new CompoundTag();
        records.putString("selectionStash", "{\"version\":\"test\",\"entries\":{}}");
        records.putString("current", "世界");
        records.putString("future/unknown", "untouched");

        for (int i = 0; i < 8192; i++) {
            var id = new UUID(i, i * 19L);
            records.putString("receipt/" + id, "{\"action\":\"" + id
                    + "\",\"sequence\":" + i + ",\"phase\":\"complete\",\"project\":\"世界\"}");
            records.putString("parameters/" + id, "{\"parts\":[]}");
            records.putString("footprint/" + id, "test");
            records.putString("history/" + id, "{}");
        }

        tag.put("records", records);
        var ops = NbtOps.INSTANCE;
        var book = ProjectBook.CODEC.parse(ops, tag).result().orElseThrow();
        assertEquals("test", book.stashedSelections().get("version").getAsString());
        assertEquals(tag, ProjectBook.CODEC.encodeStart(ops, book).result().orElseThrow());
    }

    @Test
    void malformedRecordsStillProduceDecoderErrors() {
        var tag = new CompoundTag();
        tag.putInt("unexpected", 12);
        assertTrue(ProjectRecords.CODEC.parse(NbtOps.INSTANCE, tag).error().isPresent());
    }
}
