package me.bluefunny.atelier.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.UUID;

import com.google.gson.JsonObject;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.server.Bootstrap;

import me.bluefunny.atelier.edit.BuildHistory;
import me.bluefunny.atelier.edit.TestReceipts;

class ProjectRecordsTest {
    @BeforeAll
    static void initializeBlocks() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void onlineChangesDoNotClaimPersistenceBeforeTheJournalIsReadBack() {
        var initial = new CompoundTag();
        initial.put("records", new CompoundTag());
        var book = ProjectBook.CODEC.parse(NbtOps.INSTANCE, initial).getOrThrow();
        var revisions = new UndoRevisions();
        book.undo().retain(revisions);
        var owner = UUID.randomUUID();
        var history = new BuildHistory(owner);
        var action = history.add(ProjectBookTest.chestAction(owner, new BlockPos(0, 64, 0)));
        var access = new SelectionAccess(List.of(), List.of());
        book.accept(action, new JsonObject());
        TestReceipts.confirm(action, 2);
        book.undo().progress(history, action);
        book.progress(null, action);

        var live = book.historySummary(action.id(), history, access, action.conversation());
        assertTrue(live.get("undoAvailable").getAsBoolean());
        assertTrue(live.get("changesAvailable").getAsBoolean());
        assertEquals("verified", live.get("changesState").getAsString());
        assertFalse(live.get("archived").getAsBoolean());
        assertFalse(live.get("persistentUndo").getAsBoolean());
        assertTrue(live.get("persistenceUnconfirmed").getAsBoolean());

        var encoded = ProjectBook.CODEC.encodeStart(NbtOps.INSTANCE, book).getOrThrow();
        var reloaded = ProjectBook.CODEC.parse(NbtOps.INSTANCE, encoded).getOrThrow();
        var closed = reloaded.historySummary(action.id(), null, access, "");
        assertTrue(closed.get("archived").getAsBoolean());
        assertFalse(closed.get("undoAvailable").getAsBoolean());
        assertFalse(closed.get("persistentUndo").getAsBoolean());
        assertFalse(closed.get("changesAvailable").getAsBoolean());
        assertEquals("receiptOnly", closed.get("changesState").getAsString());
        reloaded.undo().retain(revisions);
        var retained = reloaded.historySummary(action.id(), null, access, "");
        assertTrue(retained.get("persistentUndo").getAsBoolean());
        assertTrue(retained.get("changesAvailable").getAsBoolean());
        assertEquals("onDemand", retained.get("changesState").getAsString());
        assertFalse(retained.get("undoAvailable").getAsBoolean());
        assertFalse(retained.has("persistenceUnconfirmed"));
        for (String key : List.of("source", "phase", "planned", "processed", "changed", "lastChanged")) {
            assertEquals(live.get(key), retained.get(key));
        }

        var broken = ((CompoundTag) encoded).copy();
        broken.getCompound("records").orElseThrow().remove("undo/" + action.id() + "/0");
        var missingPage = ProjectBook.CODEC.parse(NbtOps.INSTANCE, broken).getOrThrow();
        missingPage.undo().retain(revisions);
        var incomplete = missingPage.historySummary(action.id(), null, access, "");
        assertFalse(incomplete.get("persistentUndo").getAsBoolean());
        assertFalse(incomplete.get("undoAvailable").getAsBoolean());
        assertFalse(incomplete.get("changesAvailable").getAsBoolean());
        assertEquals("damaged", incomplete.get("changesState").getAsString());
        assertFalse(incomplete.has("persistenceUnconfirmed"));
    }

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
    void restoreOnlyConfirmsVisibleSelectionsFromTheLatestDelivery() {
        var tag = new CompoundTag();
        var records = new CompoundTag();
        var visible = UUID.randomUUID().toString();
        var blocked = UUID.randomUUID().toString();
        var invalid = UUID.randomUUID().toString();
        records.putString("selectionStash", """
                {"version":"saved","entries":{
                   "%s":{"from":[1,64,1],"to":[1,64,1]},
                   "%s":{"from":[7,64,8],"to":[9,64,8],"box":true},
                   "%s":{"from":[3,64,4]}}}
                """.formatted(visible, blocked, invalid));
        tag.put("records", records);
        var book = ProjectBook.CODEC.parse(NbtOps.INSTANCE, tag).result().orElseThrow();
        var open = new SelectionAccess(List.of(), List.of());
        var restricted = new SelectionAccess(List.of(BlockBox.of(new BlockPos(8, 64, 8))), List.of());
        var stale = book.restoreSelections(open);
        assertEquals(2, stale.getAsJsonObject("entries").size());

        var sent = book.restoreSelections(restricted);
        assertEquals(1, sent.getAsJsonObject("entries").size());
        assertTrue(sent.getAsJsonObject("entries").has(visible));
        assertFalse(sent.toString().contains(blocked));
        book.acknowledgeSelections(stale, open);
        assertEquals(3, book.stashedSelections().getAsJsonObject("entries").size());

        var ack = new JsonObject();
        ack.add("version", sent.get("version"));
        book.acknowledgeSelections(ack, open);
        book.acknowledgeSelections(ack, open);
        assertEquals(2, book.stashedSelections().getAsJsonObject("entries").size());
        assertEquals(0, book.restoreSelections(restricted).size());
        var again = book.restoreSelections(open);
        assertTrue(again.getAsJsonObject("entries").has(blocked));
        book.acknowledgeSelections(again, restricted);
        assertEquals(2, book.stashedSelections().getAsJsonObject("entries").size());
        book.acknowledgeSelections(book.restoreSelections(open), open);
        var remaining = book.stashedSelections().getAsJsonObject("entries");
        assertEquals(1, remaining.size());
        assertTrue(remaining.has(invalid));
    }

    @Test
    void malformedRecordsStillProduceDecoderErrors() {
        var tag = new CompoundTag();
        tag.putInt("unexpected", 12);
        assertTrue(ProjectRecords.CODEC.parse(NbtOps.INSTANCE, tag).error().isPresent());
    }
}
