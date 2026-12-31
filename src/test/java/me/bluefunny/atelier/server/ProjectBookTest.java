package me.bluefunny.atelier.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.serialization.JsonOps;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import net.minecraft.SharedConstants;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.state.properties.ChestType;

import me.bluefunny.atelier.edit.ActionReport;
import me.bluefunny.atelier.edit.BlockImage;
import me.bluefunny.atelier.edit.BuildAction;
import me.bluefunny.atelier.edit.BuildHistory;
import me.bluefunny.atelier.edit.NativeBatch;
import me.bluefunny.atelier.edit.ObservedBlock;
import me.bluefunny.atelier.edit.TestReceipts;
import me.bluefunny.atelier.edit.UndoJournal;
import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.protocol.ProjectRegions;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.server.AtelierPermission.Decision;

final class ProjectBookTest {
    private static final SelectionAccess VISIBLE = new SelectionAccess(List.of(), List.of());

    @BeforeAll
    static void initializeBlocks() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void unknownToolsAndControlPacketsAreNotReads() {
        var args = new JsonObject();
        for (var op : List.of("rewind_apply", "selection_update", "repair_apply", "design_approve", "custom_tool")) {
            assertFalse(AtelierPackets.readOnly(op, args));
        }

        args.addProperty("op", "ack");
        assertFalse(AtelierPackets.readOnly("atelier_project", args));
        args.addProperty("op", "get");
        assertTrue(AtelierPackets.readOnly("atelier_project", args));
        assertTrue(AtelierPackets.readOnly("rewind_check", args));
        args.addProperty("op", "change_page");
        assertTrue(AtelierPackets.readOnly("atelier_action", args));
        args.addProperty("op", "unknown");
        assertFalse(AtelierPackets.readOnly("atelier_action", args));
    }

    private static ProjectRegions.Root region(int id, int from, int to) {
        return new ProjectRegions.Root(id, UUID.randomUUID(),
                BlockBox.of(new BlockPos(from, 64, 0), new BlockPos(to, 70, 4)));
    }

    private static ProjectRegions.Group group(ProjectRegions.Root root) {
        return ProjectRegions.groups(List.of(root)).getFirst();
    }

    private static JsonObject overview(ProjectBook book, ProjectBook.Overview query, ProjectRegions.Group group) {
        return book.overview(query, null, VISIBLE, group, false, "");
    }

    private static String put(ProjectBook book, JsonObject args, ProjectRegions.Group group) {
        String source = book.resolve(args, group, VISIBLE);
        book.command(args, "put", source);
        return source;
    }

    @Test
    void joiningAndSplittingFollowsCellsAndCreationOrder() {
        var oldest = region(9, 20, 30);
        var left = region(1, -10, 5);
        var bridge = region(5, 5, 20);
        var adjacent = region(6, 31, 41);
        var joined = ProjectRegions.groups(List.of(oldest, left, bridge, adjacent));
        assertEquals(2, joined.size());
        assertEquals(oldest, joined.getFirst().leader());
        assertEquals(List.of(oldest, left, bridge), joined.getFirst().members());
        assertEquals(3, ProjectRegions.groups(List.of(oldest, left, adjacent)).size());

        var gap = new ProjectRegions.Root(5, bridge.key(), region(5, 6, 19).area());
        assertEquals(4, ProjectRegions.groups(List.of(oldest, left, gap, adjacent)).size());
        var data = new JsonArray();
        data.add(bridge.encode());
        assertEquals(List.of(bridge), ProjectRegions.decode(data));
        data.add(bridge.encode());
        assertThrows(IllegalArgumentException.class, () -> ProjectRegions.decode(data));
    }

    @Test
    void oldProtectionsFollowOnePersistentSelectionAcrossReloadEditsAndRemoval() {
        var book = ProjectBook.CODEC.parse(JsonOps.INSTANCE, JsonParser.parseString("{\"records\":{}}"))
                .result().orElseThrow();
        var ledger = PersistentSelections.CODEC.parse(JsonOps.INSTANCE, JsonParser.parseString("{\"owners\":{}}"))
                .getOrThrow().inWorld(pos -> pos.getY() >= 0 && pos.getY() < 256);
        var owner = UUID.randomUUID();
        var land = region(1, 0, 12);
        var group = group(land);
        var record = JsonParser.parseString("{\"kind\":\"protect\",\"name\":\"roof\",\"note\":\"retain beams\"}")
                .getAsJsonObject();
        record.add("area", Values.box(land.area()));
        String scope = put(book, record, group);
        assertTrue(book.bindProtections(ledger, owner, "Builder"));
        var row = ledger.rows(owner).entrySet().iterator().next();
        assertTrue(row.getValue().ai());
        assertFalse(row.getValue().adopted());
        assertEquals(PersistentSelections.Permission.READ, row.getValue().permission());
        assertEquals(land.area(), row.getValue().bounds());
        var saved = ProjectBook.CODEC.encodeStart(JsonOps.INSTANCE, book).result().orElseThrow();
        var reloaded = ProjectBook.CODEC.parse(JsonOps.INSTANCE, saved).result().orElseThrow();
        assertFalse(reloaded.bindProtections(ledger, owner, "Builder"));
        assertEquals(1, ledger.rows(owner).size());
        var moved = region(2, 5, 10).area();
        var before = ledger.entries(owner);
        var after = before.deepCopy();
        after.add(row.getKey().toString(), row.getValue().moveProtection(moved).encode());
        assertTrue(ledger.replace(owner, "Builder", before, after));
        assertTrue(reloaded.reconcileProtections(ledger.rows(owner)));
        assertEquals(moved, reloaded.protections().get("roof"));
        assertEquals("retain beams", Values.required(reloaded.command(record, "get", scope), "note"));
        assertTrue(ledger.replace(owner, "Builder", after, new JsonObject()));
        var again = ProjectBook.CODEC.parse(JsonOps.INSTANCE,
                ProjectBook.CODEC.encodeStart(JsonOps.INSTANCE, reloaded).result().orElseThrow()).result()
                .orElseThrow();
        assertFalse(again.bindProtections(ledger, owner, "Builder"));
        assertTrue(again.reconcileProtections(ledger.rows(owner)));
        assertTrue(again.protections().isEmpty());
        assertTrue(ledger.rows(owner).isEmpty());
        assertThrows(IllegalArgumentException.class, () -> again.command(record, "get", scope));
        var prompt = again.protectionDecision(scope, record, "put");
        assertFalse(prompt.has("previous"));
        assertEquals(record.get("area"), prompt.get("proposed"));
    }

    @Test
    void regionalNotesFollowTheirSourceAndSpatialRecordsFollowTheirArea() {
        var codec = ProjectBook.type(UUID.randomUUID()).codec();
        var book = codec.parse(JsonOps.INSTANCE, JsonParser.parseString("{\"records\":{}}")).result().orElseThrow();
        var left = region(1, -10, 5);
        var right = region(2, 20, 30);
        var groups = ProjectRegions.groups(List.of(left, right));
        var joined = ProjectRegions.groups(List.of(left, right, region(3, 5, 20))).getFirst();
        var query = ProjectBook.Overview.parse(new JsonObject());
        var note = JsonParser.parseString("{\"kind\":\"goal\",\"name\":\"goal\"}").getAsJsonObject();

        for (var group : groups) {
            note.addProperty("note", "region " + group.leader().id());
            assertEquals(group.leader().key().toString(), put(book, note, group));
        }
        assertThrows(IllegalArgumentException.class, () -> book.resolve(note, joined, VISIBLE));
        note.addProperty("source", right.key().toString());
        assertEquals("region 2", book.command(note, "get", book.resolve(note, joined, VISIBLE))
                .get("note").getAsString());
        assertThrows(IllegalArgumentException.class, () -> book.resolve(note, groups.getFirst(), VISIBLE));

        var protect = JsonParser.parseString("{\"kind\":\"protect\",\"name\":\"well\"}").getAsJsonObject();
        protect.add("area", Values.box(right.area()));
        String scope = put(book, protect, joined);
        assertEquals(left.key().toString(), scope);
        assertEquals(3, overview(book, query, joined).getAsJsonArray("entries").size());
        assertEquals(1, overview(book, query, groups.getFirst()).getAsJsonArray("entries").size());
        assertEquals(2, overview(book, query, groups.getLast()).getAsJsonArray("entries").size());

        var redrawn = group(new ProjectRegions.Root(right.id(), UUID.randomUUID(), right.area()));
        var redrawnRecords = overview(book, query, redrawn).getAsJsonArray("entries");
        assertEquals(1, redrawnRecords.size());
        assertEquals("well", redrawnRecords.get(0).getAsJsonObject().get("name").getAsString());
        assertEquals(scope, redrawnRecords.get(0).getAsJsonObject().get("source").getAsString());
        assertThrows(IllegalArgumentException.class, () -> book.resolve(note, redrawn, VISIBLE));

        var masked = new SelectionAccess(List.of(right.area()), List.of());
        assertEquals(1,
                book.overview(query, null, masked, groups.getLast(), false, "").getAsJsonArray("entries").size());
        assertEquals(scope, book.resolve(protect, groups.getLast(), VISIBLE));
        assertTrue(book.protections().containsValue(right.area()));
        assertNull(book.protectionDecision(scope, protect, "put"));
        protect.add("area", Values.box(BlockBox.of(right.area().min())));
        var approval = book.protectionDecision(scope, protect, "put");
        assertTrue(approval.has("previous"));
        protect.add("protectionVersion", approval.get("protectionVersion"));
        assertNull(book.protectionDecision(scope, protect, "put"));
        book.command(protect, "put", scope);
        assertThrows(IllegalStateException.class, () -> book.protectionDecision(scope, protect, "remove"));
    }

    @Test
    void minimalNoteIsAvailableOnResumeAndUnknownKindExplainsChoices() {
        var saved = new JsonObject();
        saved.add("records", new JsonObject());
        var codec = ProjectBook.type(UUID.randomUUID()).codec();
        var book = codec.parse(JsonOps.INSTANCE, saved).result().orElseThrow();
        var put = new JsonObject();
        put.addProperty("op", "put");
        put.addProperty("kind", "goal");
        put.addProperty("name", "bridge");
        put.addProperty("note", "connect the banks");
        var group = group(region(1, 0, 4));
        String source = put(book, put, group);
        var resume = overview(book, ProjectBook.Overview.parse(new JsonObject()), group);
        assertEquals("connect the banks",
                resume.getAsJsonArray("entries").get(0).getAsJsonObject().get("note").getAsString());
        assertEquals(0, resume.getAsJsonArray("recent").size());
        assertEquals(0, resume.get("actionCount").getAsInt());
        assertFalse(resume.has("unresolved"));
        assertFalse(resume.has("nextOffset"));
        assertFalse(resume.has("unresolvedNextOffset"));
        assertFalse(resume.has("openTasks"));
        assertFalse(resume.has("review"));
        put.addProperty("kind", "unknown");

        var error = assertThrows(IllegalArgumentException.class, () -> book.command(put, "put", source));
        assertTrue(error.getMessage().contains("goal"));
        assertTrue(error.getMessage().contains("name"));
        put.addProperty("kind", " protect ");
        assertThrows(IllegalArgumentException.class, () -> book.command(put, "put", source));
    }

    @Test
    void resumeMentionsMatchingProtectionsOnceEvenWhenTheyAreOnALaterPage() {
        var codec = ProjectBook.type(UUID.randomUUID()).codec();
        var book = codec.parse(JsonOps.INSTANCE, JsonParser.parseString("{\"records\":{}}")).result().orElseThrow();
        var plot = JsonParser.parseString("""
                {"kind":"task","name":"courtyard","area":{"from":[0,64,0],"to":[4,70,4]}}
                """).getAsJsonObject();
        var group = group(region(1, 0, 4));
        put(book, plot, group);
        var resume = ProjectBook.Overview.parse(new JsonObject());
        assertFalse(overview(book, resume, group).has("hint"));
        for (int i = 0; i < 16; i++) {
            var goal = new JsonObject();
            goal.addProperty("kind", "goal");
            goal.addProperty("name", "goal-" + i);
            put(book, goal, group);
        }

        plot.addProperty("kind", "protect");
        put(book, plot, group);
        var first = overview(book, resume, group);
        assertEquals(16, first.get("nextOffset").getAsInt());
        assertTrue(first.getAsJsonArray("entries").asList().stream()
                .allMatch(entry -> entry.getAsJsonObject().get("kind").getAsString().equals("goal")));
        var hint = first.get("hint").getAsString();

        for (String term : List.of("project list", "kind=protect", "area", "task", "玩家明确")) {
            assertTrue(hint.contains(term), hint);
        }
        var edge = JsonParser.parseString("""
                {"op":"resume","area":{"from":[4,70,4]}}
                """).getAsJsonObject();
        assertTrue(overview(book, ProjectBook.Overview.parse(edge), group).has("hint"));
        for (String args : List.of(
                "{\"area\":{\"from\":[5,70,4]}}",
                "{\"kind\":\"task\"}",
                "{\"op\":\"list\",\"kind\":\"protect\"}",
                "{\"offset\":16}")) {
            var query = ProjectBook.Overview.parse(JsonParser.parseString(args).getAsJsonObject());
            assertFalse(overview(book, query, group).has("hint"), args);
        }
    }

    @Test
    void invalidOverviewPreservesSavedRecords() {
        var records = new JsonObject();
        records.addProperty("current", "source");
        records.addProperty("project/source", "");
        var saved = new JsonObject();
        saved.add("records", records);
        var codec = ProjectBook.type(UUID.randomUUID()).codec();
        var book = codec.parse(JsonOps.INSTANCE, saved).result().orElseThrow();
        var group = group(region(1, 0, 4));
        var note = JsonParser.parseString("{\"kind\":\"goal\",\"name\":\"bridge\",\"note\":\"Keep this\"}")
                .getAsJsonObject();
        String source = put(book, note, group);
        var before = codec.encodeStart(JsonOps.INSTANCE, book).result().orElseThrow();

        for (String args : List.of(
                "{\"offset\":-1}",
                "{\"area\":{\"from\":[1,2]}}",
                "{\"area\":[]}",
                "{\"kind\":\"unknown\"}")) {
            var invalid = JsonParser.parseString(args).getAsJsonObject();
            assertThrows(IllegalArgumentException.class, () -> ProjectBook.Overview.parse(invalid));
        }
        note.addProperty("source", group(region(2, 10, 14)).leader().key().toString());
        assertThrows(IllegalArgumentException.class, () -> book.resolve(note, group, VISIBLE));
        assertEquals(before, codec.encodeStart(JsonOps.INSTANCE, book).result().orElseThrow());
        var reloaded = codec.parse(JsonOps.INSTANCE, before).result().orElseThrow();
        assertEquals("source", reloaded.actionNamespace());
        note.remove("source");
        assertEquals(source, reloaded.resolve(note, group, VISIBLE));
        assertEquals("Keep this", reloaded.command(note, "get", source).get("note").getAsString());
    }

    @Test
    void olderUnresolvedReceiptsCanBeDiscoveredAndPagedAfterReload() {
        var owner = UUID.randomUUID();
        var ids = new ArrayList<UUID>();
        var current = new ArrayList<UUID>();
        var root = region(1, 0, 4);
        var group = group(root);
        var records = new JsonObject();
        records.addProperty("current", "bridge");
        for (int sequence = 1; sequence <= 41; sequence++) {
            var id = UUID.randomUUID();
            ids.add(id);
            var receipt = new JsonObject();
            receipt.addProperty("action", id.toString());
            if (sequence % 2 == 0) {
                current.add(id);
            }
            receipt.addProperty("project", sequence % 2 == 0 ? "bridge" : "market");
            receipt.addProperty("sequence", sequence);
            receipt.addProperty("phase", sequence <= 33 || sequence == 41 ? "running" : "complete");
            receipt.add("bounds", Values.box(root.area()));
            records.addProperty("receipt/" + id, receipt.toString());
        }

        var saved = new JsonObject();
        saved.add("records", records);
        var codec = ProjectBook.type(owner).codec();
        var original = codec.parse(JsonOps.INSTANCE, saved).result().orElseThrow();
        var notes = new ArrayList<String>();
        for (int i = 10; i < 35; i++) {
            var name = "plot-" + i;
            notes.add(name);
            var entry = new JsonObject();
            entry.addProperty("kind", "task");
            entry.addProperty("name", name);
            entry.add("area", JsonParser.parseString("{\"from\":[0,64,0]}"));
            put(original, entry, group);
        }

        original.reviewChange(root.key().toString(), "task/plot-10");
        var encoded = codec.encodeStart(JsonOps.INSTANCE, original).result().orElseThrow();
        var book = codec.parse(JsonOps.INSTANCE, encoded).result().orElseThrow();
        var history = new BuildHistory(owner);
        assertEquals(current, book.actionOrder());
        assertThrows(IllegalArgumentException.class, () -> book.previous(ids.getFirst()));

        var args = new JsonObject();
        var pagedNotes = new ArrayList<String>();
        var pagedActions = new ArrayList<UUID>();
        for (int page = 0; page < 3; page++) {
            var result = book.overview(ProjectBook.Overview.parse(args), history, VISIBLE, group, false, "");
            if (page == 0) {
                assertEquals(41, result.get("actionCount").getAsInt());
                var recent = result.getAsJsonArray("recent");
                assertEquals(ids.subList(33, 41), recent.asList().stream()
                        .map(item -> UUID.fromString(item.getAsJsonObject().get("action").getAsString())).toList());
                assertEquals("unresolved", recent.get(7).getAsJsonObject().get("phase").getAsString());
                assertEquals(6, result.getAsJsonArray("openTasks").size());
                assertEquals("plot-10", result.getAsJsonArray("review").get(0).getAsJsonObject()
                        .get("name").getAsString());
            } else {
                for (String summary : List.of("recent", "actionCount", "openTasks", "review")) {
                    assertFalse(result.has(summary));
                }
            }

            var entries = result.getAsJsonArray("entries");
            assertEquals(List.of(16, 9, 0).get(page).intValue(), entries.size());
            for (var item : entries) {
                pagedNotes.add(item.getAsJsonObject().get("name").getAsString());
            }

            var unresolved = result.getAsJsonArray("unresolved");
            assertEquals(page < 2 ? 16 : 1, unresolved.size());
            for (var value : unresolved) {
                var item = value.getAsJsonObject();
                pagedActions.add(UUID.fromString(item.get("action").getAsString()));
                assertEquals("unresolved", item.get("phase").getAsString());
                assertEquals("running", item.get("lastKnownPhase").getAsString());
            }

            if (page < 2) {
                assertEquals((page + 1) * 16, result.get("nextOffset").getAsInt());
                assertEquals(result.get("nextOffset"), result.get("unresolvedNextOffset"));
                args.add("offset", result.get("unresolvedNextOffset"));
            } else {
                assertFalse(result.has("nextOffset"));
                assertFalse(result.has("unresolvedNextOffset"));
            }
        }

        assertEquals(notes, pagedNotes);
        assertEquals(ids.subList(0, 33), pagedActions);
    }

    @Test
    void acknowledgingAReviewPreservesTheRecordAndRejectsUnknownNames() {
        var saved = new JsonObject();
        saved.add("records", new JsonObject());
        var codec = ProjectBook.type(UUID.randomUUID()).codec();
        var book = codec.parse(JsonOps.INSTANCE, saved).result().orElseThrow();
        var put = JsonParser.parseString("""
                {"kind":"camera","name":"bridge-view","state":"ready","note":"Look from the dock",
                 "area":{"from":[0,64,0],"to":[4,70,4]},"data":{"eye":[1.5,64,1.5],"width":1280}}
                """).getAsJsonObject();
        var group = group(region(1, 0, 4));
        String source = book.resolve(put, group, VISIBLE);
        var original = book.command(put, "put", source);
        book.reviewChange(source, "camera/bridge-view");
        var waiting = codec.encodeStart(JsonOps.INSTANCE, book).result().orElseThrow();
        assertTrue(book.command(put, "get", source).has("review"));
        for (String invalid : List.of("missing-view", "invalid/name")) {
            var ack = put.deepCopy();
            ack.addProperty("name", invalid);
            assertThrows(IllegalArgumentException.class, () -> book.command(ack, "ack",
                    book.resolve(ack, group, VISIBLE)));
            assertEquals(waiting, codec.encodeStart(JsonOps.INSTANCE, book).result().orElseThrow());
        }

        var ack = book.command(put, "ack", book.resolve(put, group, VISIBLE));
        assertEquals(JsonParser.parseString("""
                {"kind":"camera","name":"bridge-view","acknowledged":true}
                """), ack);
        var cleared = codec.encodeStart(JsonOps.INSTANCE, book).result().orElseThrow();
        var reloaded = codec.parse(JsonOps.INSTANCE, cleared).result().orElseThrow();
        String reloadedSource = reloaded.resolve(put, group, VISIBLE);
        assertEquals(original, reloaded.command(put, "get", reloadedSource));
        reloaded.reviewChange(reloadedSource, "camera/bridge-view");
        assertEquals("site changed", reloaded.command(put, "get", reloadedSource).get("review").getAsString());
    }

    @Test
    void legacyReceiptsStayReadOnlyOutsideTheCurrentUndoNamespace() throws Exception {
        var bridge = region(1, 0, 4);
        var market = region(2, 20, 24);
        var roots = ProjectRegions.groups(List.of(bridge, market));
        var revisions = new UndoRevisions();
        var owner = UUID.randomUUID();
        var records = new HashMap<String, String>();
        records.put("current", "bridge");
        records.put("sequence", "2");
        var actions = List.of(chestAction(owner, bridge.area().min()), chestAction(owner, market.area().min()));
        for (int i = 0; i < actions.size(); i++) {
            var action = actions.get(i);
            TestReceipts.confirm(action, 2);
            var receipt = ActionReport.historySummary(action);
            receipt.addProperty("project", i == 0 ? "bridge" : "market");
            receipt.addProperty("sequence", i + 1);
            receipt.addProperty("agent", action.agent());
            records.put("receipt/" + action.id(), receipt.toString());
            ActionFootprint.save(records, action);
            action.changes().forEach(c -> revisions.remember(c.pos(), c.after().revision(), true));
            try (var journal = new UndoJournal(revisions.world(), action)) {
                journal.append(action);
                journal.finish(records, action, null, null);
            }
        }

        var saved = new JsonObject();
        var serialized = new JsonObject();
        records.forEach(serialized::addProperty);
        saved.add("records", serialized);
        var codec = ProjectBook.type(UUID.randomUUID()).codec();
        var original = codec.parse(JsonOps.INSTANCE, saved).result().orElseThrow();
        var bridgeMarker = UUID.randomUUID();
        var marketMarker = UUID.randomUUID();
        String conversation = UUID.randomUUID().toString();
        UUID bridgeAction = actions.getFirst().id();
        UUID marketAction = actions.getLast().id();
        original.undo().retain(revisions);
        assertTrue(original.undo().retainPoint(bridgeMarker, conversation, "bridge", Map.of(bridgeAction, 1), true)
                .persistent());
        assertTrue(original.undo().retainPoint(marketMarker, conversation, "market", Map.of(marketAction, 2), true)
                .persistent());

        var encoded = codec.encodeStart(JsonOps.INSTANCE, original).result().orElseThrow();
        var book = codec.parse(JsonOps.INSTANCE, encoded).result().orElseThrow();
        book.undo().retain(revisions);
        var query = ProjectBook.Overview.parse(new JsonObject());
        for (int i = 0; i < actions.size(); i++) {
            var action = actions.get(i);
            var restored = new BuildHistory(owner);
            restoreArchived(restored, action, revisions, i + 1, records);
            var recent = book.overview(query, restored, VISIBLE, roots.get(i), false, "").getAsJsonArray("recent");
            assertEquals(1, recent.size());
            var receipt = book.historySummary(action.id(), restored, VISIBLE, "");
            assertEquals(receipt, recent.get(0));
            assertEquals(action.id(), Values.id(receipt, "action"));
            assertEquals(i == 0 ? "bridge" : "market", receipt.get("source").getAsString());
            assertTrue(receipt.get("archived").getAsBoolean());
            assertTrue(receipt.get("persistentUndo").getAsBoolean());
            assertTrue(receipt.get("changesAvailable").getAsBoolean());
            assertEquals("verified", receipt.get("changesState").getAsString());
            assertEquals(i == 0, receipt.get("undoAvailable").getAsBoolean());
            assertFalse(receipt.has("agent"));

            var details = book.historyDetails(action.id(), restored, null, VISIBLE, 0, 1, (before, after) -> true, "");
            assertEquals("Builder", details.get("agent").getAsString());
            assertEquals(1, details.get("nextOffset").getAsInt());
            var row = details.getAsJsonArray("changes").get(0).getAsJsonObject();
            assertEquals(row.get("from"), row.get("to"));
            assertEquals(2, row.get("nbtFieldCount").getAsInt());
            assertEquals(List.of("CustomName", "components"),
                    row.getAsJsonArray("nbtFields").asList().stream().map(value -> value.getAsString()).toList());
            for (var sensitive : List.of("old title", "new title", "private component", "private item")) {
                assertFalse(details.toString().contains(sensitive));
            }

            var denied = book.historyDetails(action.id(), restored, null, VISIBLE, 1, 1, (before, after) -> false, "");
            var deniedRow = denied.getAsJsonArray("changes").get(0).getAsJsonObject();
            var next = action.changes().getLast().pos();
            assertEquals(Values.point(next), deniedRow.get("at"));
            assertFalse(deniedRow.has("nbtFieldCount"));
            assertFalse(deniedRow.has("nbtFields"));
            assertFalse(denied.has("nextOffset"));

            var snapshot = book.historyDetails(action.id(), null, restored.original(action.id()), VISIBLE, 0, 1,
                    (before, after) -> true, "");
            assertEquals(details.get("changes"), snapshot.get("changes"));
            assertFalse(snapshot.get("undoAvailable").getAsBoolean());

            var hidden = new SelectionAccess(List.of(BlockBox.of(next)), List.of());
            assertNull(book.historySummary(action.id(), restored, hidden, ""));
            assertNull(book.historyDetails(action.id(), restored, null, hidden, 0, 1, (before, after) -> true, ""));
            var hiddenLog = book.overview(query, restored, hidden, roots.get(i), true, "");
            assertEquals(0, hiddenLog.get("actionCount").getAsInt());
        }
        assertEquals(List.of(bridgeAction), book.actionOrder());
        assertEquals(Map.of(bridgeAction, 1),
                book.undo().rewind(bridgeMarker, conversation, book.actionNamespace()).offsets());
        assertNull(book.undo().rewind(marketMarker, conversation, book.actionNamespace()));
        assertNull(book.undo().rewind(bridgeMarker, UUID.randomUUID().toString(), book.actionNamespace()));
        assertThrows(IllegalArgumentException.class, () -> book.previous(marketAction));
        assertEquals(encoded, codec.encodeStart(JsonOps.INSTANCE, book).result().orElseThrow());
    }

    static BuildAction chestAction(UUID owner, BlockPos pos) {
        var state = Blocks.CHEST.defaultBlockState();
        var beforeTag = new CompoundTag();
        beforeTag.putString("CustomName", "old title");
        var afterTag = new CompoundTag();
        afterTag.putString("CustomName", "new title");
        var components = new CompoundTag();
        components.putString("private component", "private item");
        afterTag.put("components", components);
        var before = new ObservedBlock(new BlockImage(state, beforeTag), 1);
        var target = new BlockImage(state, afterTag);
        return new BuildAction(UUID.randomUUID(), owner, "Builder@" + UUID.randomUUID(), "Storage", 1,
                List.of(new NativeBatch.Edit(pos, before, target), new NativeBatch.Edit(pos.east(), before, target)),
                Map.of());
    }

    private static void restoreArchived(BuildHistory history, BuildAction action, UndoRevisions revisions,
            long order, Map<String, String> records) throws IOException {
        var placeholder = new BuildAction(action.id(), action.owner(), action.agent(), action.label(),
                1, List.of(), Map.of());
        var receipt = new UndoJournal.Receipt(placeholder, action.phase(), action.reason(), action.changes().size(),
                order);
        var material = Blocks.CHEST.defaultBlockState();
        try (var recovering = new UndoJournal.Recovery(records, revisions.world(), revisions.through(), history,
                new UndoJournal.Approvals(records), receipt, state -> {
                    assertEquals(BlockStateParser.serialize(material), state);
                    return material;
                }, player -> Decision.DENIED)) {
            while (recovering.advance()) {
                assertFalse(history.recoverable(action.id()));
            }
        }
    }

    @Test
    void previewDetailsDoNotPresentAnUnchangedCompanionAsAWrite() {
        var saved = new JsonObject();
        saved.add("records", new JsonObject());
        var book = ProjectBook.CODEC.parse(JsonOps.INSTANCE, saved).getOrThrow();
        var owner = UUID.randomUUID();
        var history = new BuildHistory(owner);
        var pos = new BlockPos(0, 64, 0);
        var partner = pos.east();
        var state = Blocks.CHEST.defaultBlockState().setValue(ChestBlock.FACING, Direction.NORTH);
        var left = state.setValue(ChestBlock.TYPE, ChestType.LEFT);
        var before = new ObservedBlock(new BlockImage(left, new CompoundTag()), 1);
        var right = new ObservedBlock(new BlockImage(state.setValue(ChestBlock.TYPE, ChestType.RIGHT),
                new CompoundTag()), 2);
        var contents = new CompoundTag();
        contents.putInt("LootTableSeed", 5);
        var proposed = new NativeBatch.Edit(pos, before, new BlockImage(left, contents));
        var guard = new NativeBatch.Edit(partner, right, right.image());
        var action = history.add(new BuildAction(UUID.randomUUID(), owner, "Builder", "Storage", 1,
                List.of(guard, proposed), Map.of(partner, right)));
        book.accept(action, new JsonObject());

        var first = book.historyDetails(action.id(), history, null, VISIBLE, 0, 1, (previous, next) -> false, "");
        assertTrue(first.getAsJsonArray("proposed").isEmpty());
        assertEquals(1, first.get("nextOffset").getAsInt());
        var second = book.historyDetails(action.id(), history, null, VISIBLE, 1, 1, (previous, next) -> false, "");
        var writes = second.getAsJsonArray("proposed");
        assertEquals(1, writes.size());
        assertEquals(Values.point(pos), writes.get(0).getAsJsonObject().get("at"));
        assertFalse(second.has("nextOffset"));
    }

    @Test
    void archivedSpatialHistorySeparatesWritesFromCompanionEvidence() {
        var owner = UUID.randomUUID();
        var codec = ProjectBook.type(owner).codec();
        var saved = new JsonObject();
        saved.add("records", new JsonObject());
        var book = codec.parse(JsonOps.INSTANCE, saved).getOrThrow();
        var pos = new BlockPos(15, 64, 0);
        var partner = pos.east();
        var chest = Blocks.CHEST.defaultBlockState().setValue(ChestBlock.FACING, Direction.NORTH);
        var left = chest.setValue(ChestBlock.TYPE, ChestType.LEFT);
        var before = new ObservedBlock(new BlockImage(left, new CompoundTag()), 1);
        var right = new ObservedBlock(new BlockImage(chest.setValue(ChestBlock.TYPE, ChestType.RIGHT),
                new CompoundTag()), 2);
        var contents = new CompoundTag();
        contents.putInt("LootTableSeed", 5);
        var air = new ObservedBlock(BlockImage.of(Blocks.AIR.defaultBlockState()), 3);
        var action = new BuildAction(UUID.randomUUID(), owner, "Builder", "Sparse works", 1, List.of(
                new NativeBatch.Edit(pos, before, new BlockImage(left, contents)),
                new NativeBatch.Edit(partner, right, right.image()),
                new NativeBatch.Edit(pos.east(24), air, BlockImage.of(Blocks.STONE.defaultBlockState()))), Map.of());
        book.accept(action, new JsonObject());
        action.stop("Stopped");
        book.progress(null, action);

        var encoded = codec.encodeStart(JsonOps.INSTANCE, book).getOrThrow();
        var reloaded = codec.parse(JsonOps.INSTANCE, encoded).getOrThrow();
        var hiddenGap = new SelectionAccess(List.of(BlockBox.of(pos.east(8))), List.of());
        var hiddenPartner = new SelectionAccess(List.of(BlockBox.of(partner)), List.of());
        var id = action.id();
        var receipt = reloaded.historySummary(id, null, hiddenGap, "");
        assertTrue(receipt.get("archived").getAsBoolean());
        assertEquals(2, receipt.get("planned").getAsInt());
        assertNull(reloaded.historySummary(id, null, hiddenPartner, ""));
        assertThrows(IllegalArgumentException.class, () -> reloaded.parameters(id, hiddenPartner));

        var query = ProjectBook.Overview.parse(new JsonObject());
        var writeRegion = group(region(1, pos.getX(), pos.getX()));
        var partnerRegion = group(region(2, partner.getX(), partner.getX()));
        var writes = reloaded.overview(query, null, hiddenGap, writeRegion, true, "");
        assertEquals(1, writes.get("actionCount").getAsInt());
        var hidden = reloaded.overview(query, null, hiddenPartner, writeRegion, true, "");
        assertEquals(0, hidden.get("actionCount").getAsInt());
        var companions = reloaded.overview(query, null, VISIBLE, partnerRegion, true, "");
        assertEquals(0, companions.get("actionCount").getAsInt());
    }

    @Test
    void interruptedRewindDoesNotReportAWorldConflictWhenAccessChanges() {
        var saved = new JsonObject();
        saved.add("records", new JsonObject());
        var book = ProjectBook.CODEC.parse(JsonOps.INSTANCE, saved).getOrThrow();
        var owner = UUID.randomUUID();
        var history = new BuildHistory(owner);
        var action = history.add(chestAction(owner, new BlockPos(0, 64, 0)));
        action.guardRewind(() -> 0, () -> BuildAction.RewindInterruption.ACCESS, 2);
        book.accept(action, new JsonObject());
        action.stop("Rewind access changed", BuildAction.RewindInterruption.ACCESS);

        var receipt = book.historySummary(action.id(), history, VISIBLE, "");
        assertEquals("access_changed", receipt.get("reasonCode").getAsString());
        assertEquals(2, receipt.get("remaining").getAsInt());
        assertEquals(0, receipt.get("changed").getAsInt());
        assertFalse(receipt.has("conflict"));
    }

    @Test
    void onlyActualHistoryInTheCurrentConversationCanSupplyAnInverseSource() {
        var saved = new JsonObject();
        saved.add("records", new JsonObject());
        var book = ProjectBook.CODEC.parse(JsonOps.INSTANCE, saved).getOrThrow();
        var owner = UUID.randomUUID();
        var history = new BuildHistory(owner);
        var action = history.add(chestAction(owner, new BlockPos(0, 64, 0)));
        book.accept(action, new JsonObject());
        TestReceipts.confirm(action, 2);
        book.progress(null, action);

        var owned = book.historySummary(action.id(), history, VISIBLE, action.conversation());
        assertTrue(owned.get("undoAvailable").getAsBoolean());
        assertTrue(book.historySummary(action.id(), history, VISIBLE, "").get("undoAvailable").getAsBoolean());
        var other = book.historyDetails(action.id(), history, null, VISIBLE, 0, 1, (before, after) -> false,
                "new-conversation");
        assertFalse(other.get("undoAvailable").getAsBoolean());
        assertEquals(1, other.getAsJsonArray("changes").size());
        var region = group(region(1, 0, 4));
        var overview = book.overview(ProjectBook.Overview.parse(new JsonObject()), history, VISIBLE, region, true,
                "new-conversation");
        var entry = overview.getAsJsonArray("history").get(0).getAsJsonObject();
        assertEquals(other.get("undoAvailable"), entry.get("undoAvailable"));

        var inverse = history.inverse(UUID.randomUUID(), action.id(), false, null, action.agent());
        book.accept(inverse, new JsonObject());
        TestReceipts.confirm(inverse, 4);
        book.progress(null, inverse);
        var inverseReceipt = book.historySummary(inverse.id(), history, VISIBLE, inverse.conversation());
        assertEquals(2, inverseReceipt.get("changed").getAsInt());
        assertTrue(inverseReceipt.get("changesAvailable").getAsBoolean());
        assertFalse(inverseReceipt.get("undoAvailable").getAsBoolean());
    }

    @Test
    void archivedHistoryReportsRemainingUndoCandidatesAfterPartialUndoFullUndoAndRedo() throws IOException {
        var owner = UUID.randomUUID();
        var codec = ProjectBook.type(owner).codec();
        var saved = new JsonObject();
        saved.add("records", new JsonObject());
        var book = codec.parse(JsonOps.INSTANCE, saved).getOrThrow();
        var revisions = new UndoRevisions();
        book.undo().retain(revisions);
        var history = new BuildHistory(owner);
        var pos = new BlockPos(0, 64, 0);
        var action = history.add(chestAction(owner, pos));
        persist(book, history, action, revisions, 2);
        var id = action.id();
        var ordered = new ArrayList<>(List.of(action));

        for (int step = 0; step < 3; step++) {
            var inverse = history.inverse(UUID.randomUUID(), id, step == 2, step == 0 ? BlockBox.of(pos) : null,
                    action.agent());
            assertFalse(book.historySummary(id, history, VISIBLE, "").get("undoAvailable").getAsBoolean());
            persist(book, history, inverse, revisions, 4 + 2 * step);
            ordered.add(inverse);

            var encoded = codec.encodeStart(JsonOps.INSTANCE, book).getOrThrow();
            var reloaded = codec.parse(JsonOps.INSTANCE, encoded).getOrThrow();
            reloaded.undo().retain(revisions);
            var records = new HashMap<String, String>();
            encoded.getAsJsonObject().getAsJsonObject("records").entrySet()
                    .forEach(entry -> records.put(entry.getKey(), entry.getValue().getAsString()));
            var restored = new BuildHistory(owner);
            for (int index = 0; index < ordered.size(); index++) {
                restoreArchived(restored, ordered.get(index), revisions, index + 1, records);
            }

            var receipt = reloaded.historySummary(id, restored, VISIBLE, action.conversation());
            assertTrue(receipt.get("persistentUndo").getAsBoolean());
            assertTrue(receipt.get("changesAvailable").getAsBoolean());
            assertEquals(step != 1, receipt.get("undoAvailable").getAsBoolean());
        }
    }

    private static void persist(ProjectBook book, BuildHistory history, BuildAction action, UndoRevisions revisions,
            long revision) {
        book.accept(action, new JsonObject());
        TestReceipts.confirm(action, revision);
        action.changes().forEach(change -> revisions.remember(change.pos(), change.after().revision(), true));
        book.progress(null, action);
        book.undo().progress(history, action);
    }

    @Test
    void archivedConflictPagesNeverGuessWhichLegacyRowsToDiscardOrOfferMissingContinuations() {
        var id = UUID.randomUUID();
        var receipt = new JsonObject();
        receipt.addProperty("action", id.toString());
        receipt.addProperty("project", "default");
        receipt.addProperty("sequence", 1);
        receipt.addProperty("phase", "complete");
        receipt.addProperty("skipped", 129);
        var records = new JsonObject();
        records.addProperty("receipt/" + id, receipt.toString());
        String prefix = "conflicts/" + id + "/";
        records.addProperty(prefix + "0", conflictRows(0, 128).toString());
        var saved = new JsonObject();
        saved.add("records", records);

        for (int ending : List.of(0, 2, 1)) {
            if (ending == 0) {
                records.remove(prefix + "128");
            } else {
                records.addProperty(prefix + "128", conflictRows(128, ending).toString());
            }
            var book = ProjectBook.CODEC.parse(JsonOps.INSTANCE, saved).getOrThrow();
            var detail = book.historyDetails(id, null, null, VISIBLE, 127, 1, (before, after) -> false, "");
            assertEquals(129, detail.get("conflictsTotal").getAsInt());
            assertEquals(ending == 1, detail.get("conflictsAvailable").getAsBoolean());
            if (ending == 1) {
                assertEquals(conflictRows(127, 1), detail.getAsJsonArray("conflicts"));
                assertEquals(128, detail.get("conflictsNextOffset").getAsInt());
                var next = book.historyDetails(id, null, null, VISIBLE, 128, 1, (before, after) -> false, "");
                assertEquals(conflictRows(128, 1), next.getAsJsonArray("conflicts"));
                assertFalse(next.has("conflictsNextOffset"));
            } else {
                assertFalse(detail.has("conflicts"));
                assertFalse(detail.has("conflictsNextOffset"));
            }
        }

        receipt.addProperty("skipped", 257);
        records.addProperty("receipt/" + id, receipt.toString());
        records.addProperty(prefix + "256", conflictRows(256, 1).toString());
        var damaged = ProjectBook.CODEC.parse(JsonOps.INSTANCE, saved).getOrThrow();
        var detail = damaged.historyDetails(id, null, null, VISIBLE, 127, 1, (before, after) -> false, "");
        assertEquals(257, detail.get("conflictsTotal").getAsInt());
        assertFalse(detail.get("conflictsAvailable").getAsBoolean());
        assertFalse(detail.has("conflicts"));
        assertFalse(detail.has("conflictsNextOffset"));
    }

    private static JsonArray conflictRows(int offset, int count) {
        var rows = new JsonArray();
        for (int i = offset; i < offset + count; i++) {
            var row = new JsonObject();
            row.add("at", Values.point(new BlockPos(i, 64, 0)));
            row.addProperty("reason", "changed since read");
            rows.add(row);
        }
        return rows;
    }

    @Test
    void archivedConflictCountCanOutliveItsDetails() {
        var id = UUID.randomUUID();
        var receipt = new JsonObject();
        receipt.addProperty("action", id.toString());
        receipt.addProperty("project", "default");
        receipt.addProperty("sequence", 1);
        receipt.addProperty("phase", "running");
        receipt.addProperty("skipped", 2);

        var records = new JsonObject();
        records.addProperty("receipt/" + id, receipt.toString());
        var saved = new JsonObject();
        saved.add("records", records);
        var codec = ProjectBook.type(UUID.randomUUID()).codec();
        var book = codec.parse(JsonOps.INSTANCE, saved).result().orElseThrow();

        var details = book.historyDetails(id, null, null, VISIBLE, 0, 32, (before, after) -> false, "");
        assertEquals("unresolved", details.get("phase").getAsString());
        assertEquals(2, details.get("conflictsTotal").getAsInt());
        assertFalse(details.get("conflictsAvailable").getAsBoolean());
        assertFalse(details.has("conflicts"));
    }
}
