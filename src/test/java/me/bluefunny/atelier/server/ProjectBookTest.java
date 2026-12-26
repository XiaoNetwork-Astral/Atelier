package me.bluefunny.atelier.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.serialization.JsonOps;

import org.junit.jupiter.api.Test;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.saveddata.SavedData;

import me.bluefunny.atelier.edit.BuildHistory;
import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.protocol.ProjectRegions;
import me.bluefunny.atelier.protocol.Values;

final class ProjectBookTest {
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
    }

    private static ProjectRegions.Root region(int id, int from, int to) {
        return new ProjectRegions.Root(id, UUID.randomUUID(),
                BlockBox.of(new BlockPos(from, 64, 0), new BlockPos(to, 65, 0)));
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
    void regionalNotesFollowTheirSourceAndSpatialRecordsFollowTheirArea() {
        var codec = ProjectBook.type(UUID.randomUUID()).codec().apply(new SavedData.Context(null, 0));
        var book = codec.parse(JsonOps.INSTANCE, JsonParser.parseString("{\"records\":{}}")).result().orElseThrow();
        var left = region(1, -10, 5);
        var right = region(2, 20, 30);
        var groups = ProjectRegions.groups(List.of(left, right));
        var joined = ProjectRegions.groups(List.of(left, right, region(3, 5, 20))).getFirst();
        var access = new SelectionAccess(List.of(), List.of());
        var query = ProjectBook.Overview.parse(new JsonObject(), false);
        var note = JsonParser.parseString("{\"kind\":\"goal\",\"name\":\"goal\"}").getAsJsonObject();

        for (var group : groups) {
            book.command(note, "put", book.resolve(note, group, access));
        }
        assertThrows(IllegalArgumentException.class, () -> book.resolve(note, joined, access));
        var protect = JsonParser.parseString("{\"kind\":\"protect\",\"name\":\"well\"}").getAsJsonObject();
        protect.add("area", Values.box(right.area()));
        String scope = book.resolve(protect, joined, access);
        book.command(protect, "put", scope);
        assertEquals(3, book.overview(query, null, access, joined, false).getAsJsonArray("entries").size());
        assertEquals(1, book.overview(query, null, access, groups.getFirst(), false).getAsJsonArray("entries").size());
        assertEquals(2, book.overview(query, null, access, groups.getLast(), false).getAsJsonArray("entries").size());

        var masked = new SelectionAccess(List.of(right.area()), List.of());
        assertEquals(1, book.overview(query, null, masked, groups.getLast(), false).getAsJsonArray("entries").size());
        assertEquals(scope, book.resolve(protect, groups.getLast(), access));
        assertTrue(book.protections().containsValue(right.area()));
        assertEquals(null, book.protectionDecision(scope, protect, "put"));
        protect.add("area", Values.box(BlockBox.of(right.area().min())));
        var approval = book.protectionDecision(scope, protect, "put");
        assertTrue(approval.has("previous"));
        protect.add("protectionVersion", approval.get("protectionVersion"));
        assertEquals(null, book.protectionDecision(scope, protect, "put"));
        book.command(protect, "put", scope);
        assertThrows(IllegalStateException.class, () -> book.protectionDecision(scope, protect, "remove"));
    }

    @Test
    void minimalNoteIsAvailableOnResumeAndUnknownKindExplainsChoices() {
        var saved = new JsonObject();
        saved.add("records", new JsonObject());
        var codec = ProjectBook.type(UUID.randomUUID()).codec().apply(new SavedData.Context(null, 0));
        var book = codec.parse(JsonOps.INSTANCE, saved).result().orElseThrow();
        var put = new JsonObject();
        put.addProperty("op", "put");
        put.addProperty("kind", "goal");
        put.addProperty("name", "bridge");
        put.addProperty("note", "connect the banks");
        book.command(put, "put");
        var resume = book.overview(ProjectBook.Overview.parse(new JsonObject(), false), null);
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

        var error = assertThrows(IllegalArgumentException.class, () -> book.command(put, "put"));
        assertTrue(error.getMessage().contains("goal"));
        assertTrue(error.getMessage().contains("name"));
        put.addProperty("kind", " protect ");
        assertThrows(IllegalArgumentException.class, () -> book.command(put, "put"));
    }

    @Test
    void resumeMentionsMatchingProtectionsOnceEvenWhenTheyAreOnALaterPage() {
        var codec = ProjectBook.type(UUID.randomUUID()).codec().apply(new SavedData.Context(null, 0));
        var book = codec.parse(JsonOps.INSTANCE, JsonParser.parseString("{\"records\":{}}")).result().orElseThrow();
        var plot = JsonParser.parseString("""
                {"kind":"task","name":"courtyard","area":{"from":[0,64,0],"to":[4,70,4]}}
                """).getAsJsonObject();
        book.command(plot, "put");
        var resume = ProjectBook.Overview.parse(new JsonObject(), false);
        assertFalse(book.overview(resume, null).has("hint"));
        for (int i = 0; i < 16; i++) {
            var goal = new JsonObject();
            goal.addProperty("kind", "goal");
            goal.addProperty("name", "goal-" + i);
            book.command(goal, "put");
        }

        plot.addProperty("kind", "protect");
        book.command(plot, "put");
        var first = book.overview(resume, null);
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
        assertTrue(book.overview(ProjectBook.Overview.parse(edge, false), null).has("hint"));
        for (String args : List.of(
                "{\"area\":{\"from\":[5,70,4]}}",
                "{\"kind\":\"task\"}",
                "{\"op\":\"list\",\"kind\":\"protect\"}",
                "{\"offset\":16}")) {
            var query = ProjectBook.Overview.parse(JsonParser.parseString(args).getAsJsonObject(), false);
            assertFalse(book.overview(query, null).has("hint"), args);
        }
    }

    @Test
    void invalidSelectionLeavesTheCurrentAndSavedProjectsUntouched() {
        var records = new JsonObject();
        records.addProperty("current", "source");
        records.addProperty("project/source", "");
        var saved = new JsonObject();
        saved.add("records", records);
        var codec = ProjectBook.type(UUID.randomUUID()).codec().apply(new SavedData.Context(null, 0));
        var book = codec.parse(JsonOps.INSTANCE, saved).result().orElseThrow();

        for (String args : List.of(
                "{\"project\":\"rejected\",\"offset\":-1}",
                "{\"project\":\"rejected\",\"area\":{\"from\":[1,2]}}",
                "{\"project\":\"rejected\",\"area\":[]}",
                "{\"project\":\"rejected\",\"kind\":\"unknown\"}")) {
            var select = JsonParser.parseString(args).getAsJsonObject();
            assertThrows(IllegalArgumentException.class, () -> book.select(ProjectBook.Overview.parse(select, true)));
            assertEquals("source", book.selected());
            assertEquals(saved, codec.encodeStart(JsonOps.INSTANCE, book).result().orElseThrow());
        }
    }

    @Test
    void olderUnresolvedReceiptsCanBeDiscoveredAndPagedAfterReload() {
        var owner = UUID.randomUUID();
        var ids = new ArrayList<UUID>();
        var records = new JsonObject();
        for (int sequence = 1; sequence <= 41; sequence++) {
            var id = UUID.randomUUID();
            ids.add(id);
            var receipt = new JsonObject();
            receipt.addProperty("action", id.toString());
            receipt.addProperty("project", "default");
            receipt.addProperty("sequence", sequence);
            receipt.addProperty("phase", sequence <= 33 || sequence == 41 ? "running" : "complete");
            records.addProperty("receipt/" + id, receipt.toString());
        }

        var saved = new JsonObject();
        saved.add("records", records);
        var codec = ProjectBook.type(owner).codec().apply(new SavedData.Context(null, 0));
        var original = codec.parse(JsonOps.INSTANCE, saved).result().orElseThrow();
        var notes = new ArrayList<String>();
        for (int i = 10; i < 35; i++) {
            var name = "plot-" + i;
            notes.add(name);
            var entry = new JsonObject();
            entry.addProperty("kind", "task");
            entry.addProperty("name", name);
            entry.add("area", JsonParser.parseString("{\"from\":[0,64,0]}"));
            original.command(entry, "put");
        }

        original.reviewChange("default", "task/plot-10");
        var encoded = codec.encodeStart(JsonOps.INSTANCE, original).result().orElseThrow();
        var book = codec.parse(JsonOps.INSTANCE, encoded).result().orElseThrow();
        var history = new BuildHistory(owner);

        var args = new JsonObject();
        var pagedNotes = new ArrayList<String>();
        var pagedActions = new ArrayList<UUID>();
        for (int page = 0; page < 3; page++) {
            var result = book.overview(ProjectBook.Overview.parse(args, false), history);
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
        var codec = ProjectBook.type(UUID.randomUUID()).codec().apply(new SavedData.Context(null, 0));
        var book = codec.parse(JsonOps.INSTANCE, saved).result().orElseThrow();
        var put = JsonParser.parseString("""
                {"kind":"camera","name":"bridge-view","state":"ready","note":"Look from the dock",
                 "area":{"from":[0,64,0],"to":[4,70,4]},"data":{"eye":[1.5,64,1.5],"width":1280}}
                """).getAsJsonObject();
        var original = book.command(put, "put");
        book.reviewChange("default", "camera/bridge-view");
        var waiting = codec.encodeStart(JsonOps.INSTANCE, book).result().orElseThrow();
        assertTrue(book.command(put, "get").has("review"));
        for (String invalid : List.of("missing-view", "invalid/name")) {
            var ack = put.deepCopy();
            ack.addProperty("name", invalid);
            assertThrows(IllegalArgumentException.class, () -> book.command(ack, "ack"));
            assertEquals(waiting, codec.encodeStart(JsonOps.INSTANCE, book).result().orElseThrow());
        }

        var ack = book.command(put, "ack");
        assertEquals(JsonParser.parseString("""
                {"kind":"camera","name":"bridge-view","acknowledged":true}
                """), ack);
        var cleared = codec.encodeStart(JsonOps.INSTANCE, book).result().orElseThrow();
        var reloaded = codec.parse(JsonOps.INSTANCE, cleared).result().orElseThrow();
        assertEquals(original, reloaded.command(put, "get"));
        reloaded.reviewChange("default", "camera/bridge-view");
        assertEquals("site changed", reloaded.command(put, "get").get("review").getAsString());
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
        var codec = ProjectBook.type(UUID.randomUUID()).codec().apply(new SavedData.Context(null, 0));
        var book = codec.parse(JsonOps.INSTANCE, saved).result().orElseThrow();

        var details = book.archivedDetails(id, 0, 32);
        assertEquals("unresolved", details.get("phase").getAsString());
        assertEquals(2, details.get("conflictsTotal").getAsInt());
        assertFalse(details.get("conflictsAvailable").getAsBoolean());
        assertFalse(details.has("conflicts"));
    }
}
