package me.bluefunny.atelier.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.zip.GZIPOutputStream;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.serialization.JsonOps;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import net.minecraft.SharedConstants;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.state.properties.ChestType;

import me.bluefunny.atelier.edit.BlockImage;
import me.bluefunny.atelier.edit.BlockRevisions;
import me.bluefunny.atelier.edit.BuildAction;
import me.bluefunny.atelier.edit.BuildHistory;
import me.bluefunny.atelier.edit.HistoryStorage;
import me.bluefunny.atelier.edit.NativeBatch.Change;
import me.bluefunny.atelier.edit.ObservedBlock;
import me.bluefunny.atelier.edit.UndoJournal;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.server.AtelierPermission.Decision;

final class ProjectUndoTest {
    @BeforeAll
    static void initializeBlocks() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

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
    void rewindOffsetsExcludeAnEarlierWriteButKeepItsCrossSectionPartnerAsAReadOnlyGuard() {
        var left = new BlockPos(15, 64, 0);
        var right = left.east();
        var state = Blocks.CHEST.defaultBlockState().setValue(ChestBlock.FACING, Direction.NORTH);
        var leftBefore = new ObservedBlock(new BlockImage(state.setValue(ChestBlock.TYPE, ChestType.LEFT),
                new CompoundTag()), 1);
        var rightBefore = new ObservedBlock(new BlockImage(state.setValue(ChestBlock.TYPE, ChestType.RIGHT),
                new CompoundTag()), 2);
        var data = new CompoundTag();
        data.putLong("LootTableSeed", 12L);
        var rightWritten = new ObservedBlock(new BlockImage(rightBefore.image().state(), data), 3);
        var rightObserved = new ObservedBlock(rightWritten.image(), 4);
        var leftWritten = new ObservedBlock(new BlockImage(leftBefore.image().state(), data), 5);
        var log = List.of(new Change(right, rightBefore, rightWritten, null, leftBefore),
                new Change(left, leftBefore, leftWritten, null, rightObserved));
        var cohort = UUID.randomUUID();

        var whole = new RewindPlan();
        whole.add(cohort, log, 0);
        whole.prepare(new WorkSlices(), () -> false).join();
        assertEquals(1, whole.conflicts.size());
        assertTrue(whole.conflicts.contains(right));

        var afterFirst = new RewindPlan();
        afterFirst.add(cohort, log, 1);
        var projection = afterFirst.prepare(new WorkSlices(), () -> false).join();
        assertTrue(afterFirst.conflicts.isEmpty());
        assertEquals(1, projection.writes());
        assertEquals(2, projection.edits().size());
        var guard = projection.edits().stream().filter(edit -> edit.pos().equals(right)).findFirst().orElseThrow();
        assertTrue(guard.guard());
        assertEquals(rightObserved, guard.before());
        var write = projection.edits().stream().filter(edit -> edit.pos().equals(left)).findFirst().orElseThrow();
        assertEquals(leftWritten, write.before());
        assertEquals(leftBefore.image(), write.target());
    }

    @Test
    void anUnlicensedOrIncompleteRangeDoesNotExposeWorkRewind() {
        var records = new HashMap<String, String>();
        var archive = new ProjectUndo(records);
        var marker = UUID.randomUUID();
        var conversation = UUID.randomUUID().toString();
        var history = new BuildHistory(UUID.randomUUID());
        var id = UUID.randomUUID();
        assertFalse(archive.retainPoint(UUID.randomUUID(), conversation, "house", Map.of(), true).persistent());
        archive.accept(id);
        assertTrue(records.isEmpty());
        assertFalse(archive.tracking(id));
        assertEquals(ProjectUndo.EntryState.DISABLED, archive.entryState(id));
        archive.retain(new UndoRevisions());
        assertEquals(ProjectUndo.EntryState.MISSING, archive.entryState(id));
        assertTrue(archive.retainPoint(marker, conversation, "house", Map.of(), true).persistent());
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
                archive.rewind(marker, conversation, "house"), slices, player -> Decision.DENIED, () -> false);
        assertFalse(task.isDone());
        slices.tick(Long.MAX_VALUE);
        assertNull(task.join());

        var missing = UUID.randomUUID();
        archive.retainPoint(missing, conversation, "house", Map.of(id, 1), true);
        var gap = archive.load(null, UUID.randomUUID(), history, List.of(),
                archive.rewind(missing, conversation, "house"), slices, player -> Decision.DENIED, () -> false);
        slices.tick(Long.MAX_VALUE);
        assertNull(gap.join());

        archive.retain(null);
        assertNull(archive.rewind(marker, conversation, "house"));
    }

    @Test
    void incompleteAndUnreadableSavedEntriesAreNotReportedAsAvailable() throws IOException {
        var records = new HashMap<String, String>();
        var archive = new ProjectUndo(records);
        var revisions = new UndoRevisions();
        archive.retain(revisions);
        var owner = UUID.randomUUID();
        var id = UUID.randomUUID();
        var action = new BuildAction(id, owner, "Builder", "Saved", 1, List.of(), Map.of());
        action.stop("Saved");
        try (var journal = new UndoJournal(revisions.world(), action)) {
            journal.append(action);
            journal.finish(records, action, null, null);
        }
        assertEquals(ProjectUndo.EntryState.AVAILABLE, archive.entryState(id));
        String page = "undo/" + id + "/0";
        records.remove(page);
        assertEquals(ProjectUndo.EntryState.DAMAGED, archive.entryState(id));
        records.put(page, "AAAA");
        var receipt = new JsonObject();
        receipt.addProperty("phase", "stopped");
        receipt.addProperty("agent", "Builder");
        receipt.addProperty("label", "Saved");
        receipt.addProperty("changed", 0);
        receipt.addProperty("sequence", 1);
        records.put("receipt/" + id, receipt.toString());
        var args = new JsonObject();
        args.addProperty("action", id.toString());
        var slices = new WorkSlices();
        var history = new BuildHistory(owner);
        var task = archive.load(null, owner, history, List.of(id), archive.inverse(args), slices,
                player -> Decision.DENIED,
                () -> false);
        slices.tick(Long.MAX_VALUE);
        assertNull(task.join());
        assertFalse(history.recoverable(id));
        assertEquals(ProjectUndo.EntryState.DAMAGED, archive.entryState(id));
    }

    @Test
    void firstArchivedDetailsIncludeConfirmedChangesAndEverySavedWriteConflict() throws IOException {
        int conflictCount = 130;
        var owner = UUID.randomUUID();
        var id = UUID.randomUUID();
        var conversation = UUID.randomUUID().toString();
        var confirmed = new BlockPos(0, 70, 0);
        var companion = confirmed.east(conflictCount + 1);
        var revisions = new UndoRevisions();
        revisions.remember(confirmed, 2, true);

        var receipt = new JsonObject();
        receipt.addProperty("action", id.toString());
        receipt.addProperty("phase", "stopped");
        receipt.addProperty("agent", "Builder@" + conversation);
        receipt.addProperty("label", "Partial construction");
        receipt.addProperty("project", "default");
        receipt.addProperty("sequence", 1);
        receipt.addProperty("planned", conflictCount + 1);
        receipt.addProperty("changed", 1);
        receipt.addProperty("skipped", conflictCount);
        receipt.addProperty("unconfirmed", 0);
        receipt.add("bounds", Values.box(BlockBox.of(confirmed, companion)));

        var air = Blocks.AIR.defaultBlockState();
        var stone = Blocks.STONE.defaultBlockState();
        String from = BlockStateParser.serialize(air);
        String to = BlockStateParser.serialize(stone);
        var records = new HashMap<String, String>();
        records.put("receipt/" + id, receipt.toString());
        writeLegacyMixedJournal(records, id, owner, revisions.world(), confirmed, companion, from, to, conflictCount);
        var page = new JsonArray();
        for (int i = 0; i < conflictCount; i++) {
            var row = new JsonObject();
            row.add("at", Values.point(confirmed.east(i + 1)));
            row.addProperty("reason", writeConflictReason(i + 1, conflictCount));
            page.add(row);
            if (page.size() == 128 || i + 1 == conflictCount) {
                records.put("conflicts/" + id + "/" + (i + 1 - page.size()), page.toString());
                page = new JsonArray();
            }
        }

        var packed = new JsonObject();
        records.forEach(packed::addProperty);
        var saved = new JsonObject();
        saved.add("records", packed);
        var book = ProjectBook.CODEC.parse(JsonOps.INSTANCE, saved).getOrThrow();
        book.undo().retain(revisions);
        var access = new SelectionAccess(List.of(), List.of());
        try (var storage = new HistoryStorage()) {
            var real = new BuildHistory(owner, storage);
            var isolated = new BuildHistory(owner, storage);
            var action = new BuildAction(id, owner, receipt.get("agent").getAsString(),
                    receipt.get("label").getAsString(), 1, List.of(), Map.of());
            var entry = new UndoJournal.Receipt(action, BuildAction.Phase.STOPPED, "", 1, 1);
            try (var read = new UndoJournal.Recovery(records, revisions.world(), revisions.through(), isolated,
                    null, entry, state -> {
                        assertTrue(from.equals(state) || to.equals(state));
                        return from.equals(state) ? air : stone;
                    }, player -> Decision.DENIED)) {
                while (read.advance()) {
                    assertFalse(isolated.recoverable(id));
                }
            }

            var snapshot = isolated.original(id);
            var first = book.historyDetails(id, real, snapshot, access, 0, 1, (before, after) -> false, conversation);
            var change = first.getAsJsonArray("changes").get(0).getAsJsonObject();
            assertEquals(Values.point(confirmed), change.get("at"));
            assertEquals(from, change.get("from").getAsString());
            assertEquals(to, change.get("to").getAsString());
            assertEquals(conflictCount, first.get("conflictsTotal").getAsInt());
            assertTrue(first.get("conflictsAvailable").getAsBoolean());
            assertFalse(first.get("undoAvailable").getAsBoolean());
            assertEquals(List.of(confirmed.east()), conflictPositions(first));
            assertEquals(1, first.get("conflictsNextOffset").getAsInt());

            var crossing = book.historyDetails(id, real, snapshot, access, 127, 2,
                    (before, after) -> false, conversation);
            assertEquals(List.of(confirmed.east(128), confirmed.east(129)), conflictPositions(crossing));
            var last = book.historyDetails(id, real, snapshot, access, crossing.get("conflictsNextOffset").getAsInt(),
                    2, (before, after) -> false, conversation);
            assertEquals(List.of(confirmed.east(conflictCount)), conflictPositions(last));
            assertEquals("linked block changed",
                    last.getAsJsonArray("conflicts").get(0).getAsJsonObject().get("reason").getAsString());
            assertFalse(last.has("conflictsNextOffset"));
            assertFalse(real.recoverable(id));
        }
    }

    private static List<BlockPos> conflictPositions(JsonObject details) {
        return details.getAsJsonArray("conflicts").asList().stream()
                .map(row -> Values.point(row.getAsJsonObject(), "at")).toList();
    }

    private static void writeLegacyMixedJournal(Map<String, String> records, UUID id, UUID owner, UUID world,
            BlockPos confirmed, BlockPos companion, String from, String to, int conflicts) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(new GZIPOutputStream(bytes))) {
            out.writeInt(2);
            out.writeUTF(world.toString());
            out.writeUTF(owner.toString());
            out.writeUTF(id.toString());
            out.writeLong(confirmed.asLong());
            writeObservation(out, 1, from);
            writeObservation(out, 2, to);
            out.writeInt(-1);
            out.writeBoolean(false);
            for (int i = 0; i < 2; i++) {
                out.writeBoolean(false);
                out.writeBoolean(false);
                out.writeUTF("NONE");
                out.writeInt(0);
            }
            out.writeBoolean(false);
            out.writeInt(conflicts + 1);
            out.writeLong(companion.asLong());
            out.writeUTF("changed since read");
            for (int i = 1; i <= conflicts; i++) {
                out.writeLong(confirmed.east(i).asLong());
                out.writeUTF(writeConflictReason(i, conflicts));
            }
            out.writeBoolean(false);
        }
        records.put("undo/" + id, "1");
        records.put("undo/" + id + "/0", Base64.getEncoder().encodeToString(bytes.toByteArray()));
    }

    private static String writeConflictReason(int conflict, int total) {
        return conflict == total ? "linked block changed" : "changed since read";
    }

    private static void writeObservation(DataOutputStream out, long revision, String state) throws IOException {
        out.writeLong(revision);
        out.writeInt(-1);
        out.writeUTF(state);
        out.writeUTF("");
        out.writeInt(0);
    }

    @Test
    void onlineAndSavedBoundariesShareTheCapWithoutEvictingAnotherConversationsLastSavedPoint() {
        var records = new HashMap<String, String>();
        var archive = new ProjectUndo(records);
        var revisions = new UndoRevisions();
        archive.retain(revisions);
        var quiet = new UUID(0, 1);
        var oldBusy = new UUID(0, 2);
        var newBusy = new UUID(0, 3);
        archive.retainPoint(quiet, "quiet", "house", Map.of(), true);
        archive.retainPoint(oldBusy, "busy", "house", Map.of(), true);
        archive.retainPoint(newBusy, "busy", "house", Map.of(), true);
        for (int i = 3; i < ProjectUndo.POINTS; i++) {
            assertTrue(archive.retainPoint(new UUID(1, i), "other-" + i, "house", Map.of(), false).created());
        }

        var online = new UUID(0, 4);
        var same = archive.retainPoint(online, "busy", "house", Map.of(), false);
        assertEquals(oldBusy, same.evicted());
        assertFalse(same.persistent());
        assertNull(archive.rewind(oldBusy, "busy", "house"));
        assertNotNull(archive.rewind(quiet, "quiet", "house"));
        assertNotNull(archive.rewind(newBusy, "busy", "house"));
        assertNull(archive.rewind(online, "busy", "house"));

        var newcomer = new UUID(0, 5);
        var repeated = archive.retainPoint(newcomer, "new", "house", Map.of(), true);
        assertEquals(online, repeated.evicted());
        assertTrue(repeated.persistent());
        assertNotNull(archive.rewind(newBusy, "busy", "house"));
        assertFalse(archive.retainPoint(new UUID(0, 6), "full", "house", Map.of(), true).accepted());

        archive.clearOnlinePoints();
        assertTrue(archive.retainPoint(new UUID(0, 6), "full", "house", Map.of(), false).created());
        var restored = new ProjectUndo(records);
        restored.retain(revisions);
        assertNotNull(restored.rewind(quiet, "quiet", "house"));
        assertNotNull(restored.rewind(newBusy, "busy", "house"));
        assertNotNull(restored.rewind(newcomer, "new", "house"));
        assertFalse(restored.retainPoint(quiet, "quiet", "house", Map.of(), true).created());
        assertFalse(restored.retainPoint(quiet, "other", "house", Map.of(), true).accepted());
    }

    @Test
    void aLegacyArchiveKeepsItsOrderAndSavedPointsWhilePersistenceIsDisabled() {
        var records = new HashMap<String, String>();
        for (int i = 1; i <= ProjectUndo.POINTS; i++) {
            var marker = new UUID(0, i);
            var point = new JsonObject();
            point.addProperty("conversation", i == 3 ? "session-2" : "session-" + i);
            point.addProperty("project", "house");
            point.addProperty("through", i);
            point.add("offsets", new JsonObject());
            records.put("undoPoint/" + marker, point.toString());
            records.put("undoOrder/" + i, marker.toString());
        }
        records.put("undoOrder", Integer.toString(ProjectUndo.POINTS));

        var archive = new ProjectUndo(records);
        var incoming = new UUID(1, 1);
        assertFalse(archive.retainPoint(incoming, "new", "house", Map.of(), false).accepted());
        archive.retain(new UndoRevisions());
        assertNotNull(archive.rewind(new UUID(0, 2), "session-2", "house"));
        assertEquals(new UUID(0, 2), archive.retainPoint(incoming, "new", "house", Map.of(), true).evicted());
        assertNull(archive.rewind(new UUID(0, 2), "session-2", "house"));
        assertNotNull(archive.rewind(new UUID(0, 1), "session-1", "house"));
        assertNotNull(archive.rewind(new UUID(0, 3), "session-2", "house"));
        assertNotNull(archive.rewind(incoming, "new", "house"));
    }
}
