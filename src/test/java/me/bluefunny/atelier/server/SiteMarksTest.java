package me.bluefunny.atelier.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.BitSet;
import java.util.List;
import java.util.UUID;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.serialization.JsonOps;

import org.junit.jupiter.api.Test;

import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.core.UUIDUtil;
import net.minecraft.util.ExtraCodecs;

import me.bluefunny.atelier.edit.ObservedBlock.Fields;
import me.bluefunny.atelier.edit.SectionCells;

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

    @Test
    void cancelledProposalsLeaveNoWatchAndAcceptedOnesDoNotGrantARead() {
        var id = UUID.randomUUID();
        var scope = new SiteMarks.Scope(id, "project");
        var old = new BlockPos(0, 64, 0);
        var next = old.east();
        var data = new JsonObject();
        var layers = new JsonArray();
        layers.add(layer(id, "project", id, old));
        data.add("layers", layers);
        var ledger = SiteMarks.CODEC.parse(JsonOps.INSTANCE, data).getOrThrow();
        var original = SiteMarks.CODEC.encodeStart(JsonOps.INSTANCE, ledger).getOrThrow();
        var both = new BitSet();
        both.set(SectionPos.sectionRelativePos(old));
        both.set(SectionPos.sectionRelativePos(next));
        try (var cancelled = ledger.new Proposal(scope)) {
            cancelled.stage(SectionPos.asLong(next), both);
            assertEquals(original, SiteMarks.CODEC.encodeStart(JsonOps.INSTANCE, ledger).getOrThrow());
        }
        assertEquals(original, SiteMarks.CODEC.encodeStart(JsonOps.INSTANCE, ledger).getOrThrow());

        try (var accepted = ledger.new Proposal(scope)) {
            accepted.stage(SectionPos.asLong(next), both);
            accepted.accept();
        }
        var saved = SiteMarks.CODEC.encodeStart(JsonOps.INSTANCE, ledger).getOrThrow();
        var loaded = SiteMarks.CODEC.parse(JsonOps.INSTANCE, saved).getOrThrow();
        for (var active : List.of(ledger, loaded)) {
            assertTrue(active.stale(scope, "", old));
            assertFalse(active.stale(scope, "", next));
            var snapshot = SiteMarks.CODEC.encodeStart(JsonOps.INSTANCE, active).getOrThrow();
            var layer = snapshot.getAsJsonObject().getAsJsonArray("layers").get(0).getAsJsonObject();
            assertEquals(both, ExtraCodecs.BIT_SET.parse(JsonOps.INSTANCE, layer.get("watched")).getOrThrow());
        }
    }

    @Test
    void stagedReadsAreAtomicAndSurviveSavingBeforeMaintenance() {
        var id = UUID.randomUUID();
        var scope = new SiteMarks.Scope(id, "site");
        var cell = new BlockPos(0, 64, 0);
        var other = cell.east(64);
        var data = new JsonObject();
        var layers = new JsonArray();
        layers.add(layer(id, "project", id, cell, cell.east()));
        data.add("layers", layers);
        var ledger = SiteMarks.CODEC.parse(JsonOps.INSTANCE, data).getOrThrow();
        var inspection = ledger.new Inspection();
        var first = new SectionCells();
        first.add(cell);
        first.add(other);
        var tail = new SectionCells();
        tail.add(other.east());
        inspection.source(first, Fields.STATE);
        inspection.source(tail, Fields.STATE);
        var slices = new WorkSlices();
        var grant = ledger.observe(scope, "one", inspection, List.of(first, tail), slices, () -> false);

        assertTrue(ledger.stale(scope, "one", cell));
        slices.tick(Long.MAX_VALUE);
        grant.join();
        inspection.close();
        var saved = SiteMarks.CODEC.encodeStart(JsonOps.INSTANCE, ledger).getOrThrow();
        assertFalse(ledger.stale(scope, "one", cell, Fields.STATE));
        assertTrue(ledger.stale(scope, "one", cell, Fields.CONTENTS));
        assertTrue(ledger.stale(scope, "one", cell, Fields.BIOME));
        assertTrue(ledger.stale(scope, "two", cell, Fields.STATE));
        assertTrue(ledger.stale(scope, "one", cell.east(), Fields.STATE));

        var restored = SiteMarks.CODEC.parse(JsonOps.INSTANCE, saved).getOrThrow();
        assertTrue(restored.stale(scope, "one", cell));
        assertEquals(id.toString(), restored.author(scope, cell));
        var merged = SiteMarks.CODEC.encodeStart(JsonOps.INSTANCE, restored).getOrThrow();
        var rows = merged.getAsJsonObject().getAsJsonArray("layers");
        assertEquals(2, rows.size());
        int observed = 0;
        for (var row : rows) {
            var bits = ExtraCodecs.BIT_SET.parse(JsonOps.INSTANCE, row.getAsJsonObject().get("surveyed")).getOrThrow();
            observed += bits.cardinality();
        }
        assertEquals(3, observed);
    }

    @Test
    void changedOrCancelledInspectionNeverPublishesAReceipt() {
        var id = UUID.randomUUID();
        var scope = new SiteMarks.Scope(id, "site");
        var cell = new BlockPos(0, 64, 0);
        var data = new JsonObject();
        var layers = new JsonArray();
        layers.add(layer(id, "project", id, cell));
        data.add("layers", layers);
        var ledger = SiteMarks.CODEC.parse(JsonOps.INSTANCE, data).getOrThrow();
        for (boolean cancel : List.of(false, true)) {
            var inspection = ledger.new Inspection();
            var known = new SectionCells();
            known.add(cell);
            inspection.source(known, Fields.STATE);
            var slices = new WorkSlices();
            var grant = ledger.observe(scope, "reader", inspection, List.of(known), slices, () -> cancel);
            if (!cancel) {
                inspection.changed.add(cell);
            }
            slices.tick(Long.MAX_VALUE);
            assertTrue(grant.isCompletedExceptionally());
            inspection.close();
            assertTrue(ledger.stale(scope, "reader", cell, Fields.STATE));
        }
    }

    @Test
    void readOnlyUndoEvidenceSurvivesWithoutAnOwnershipLayerAndExpiresPerCell() {
        var data = new JsonObject();
        data.add("layers", new JsonArray());
        var ledger = SiteMarks.CODEC.parse(JsonOps.INSTANCE, data).getOrThrow();
        var companion = new BlockPos(16, 67, 0);
        var other = companion.east();
        var staleCompanion = new BlockPos(15, 67, 0);
        long section = SectionPos.asLong(companion);

        ledger.undo().remember(companion, 41, true);
        ledger.undo().remember(other, 42, true);
        ledger.undo().remember(staleCompanion, 43, false);

        var saved = SiteMarks.CODEC.encodeStart(JsonOps.INSTANCE, ledger).getOrThrow();
        assertTrue(saved.getAsJsonObject().getAsJsonArray("layers").isEmpty());
        var restored = SiteMarks.CODEC.parse(JsonOps.INSTANCE, saved).getOrThrow().undo();
        assertFalse(restored.hasSection(SectionPos.asLong(staleCompanion)));
        assertEquals(43, restored.through());
        assertTrue(restored.invalidate(section, SectionPos.sectionRelativePos(companion)));
        assertTrue(restored.hasSection(section));
        assertTrue(restored.invalidate(section, SectionPos.sectionRelativePos(other)));
        assertFalse(restored.hasSection(section));
    }

    @Test
    void aPartialMeasurementDoesNotAcknowledgeAnUnmeasuredCell() {
        var id = UUID.randomUUID();
        var scope = new SiteMarks.Scope(id, "site");
        var cell = new BlockPos(0, 64, 0);
        var remote = cell.east(64);
        var data = new JsonObject();
        var layers = new JsonArray();
        layers.add(layer(id, "project", id, cell));
        layers.add(layer(id, "project", id, remote));
        data.add("layers", layers);
        var ledger = SiteMarks.CODEC.parse(JsonOps.INSTANCE, data).getOrThrow();

        try (var inspection = ledger.new Inspection()) {
            var measured = new SectionCells();
            measured.add(cell);
            inspection.source(measured, Fields.STATE);
            measured.add(remote);

            var slices = new WorkSlices();
            var grant = ledger.observe(scope, "reader", inspection, List.of(measured), slices, () -> false);
            slices.tick(Long.MAX_VALUE);
            assertTrue(grant.isCompletedExceptionally());
            assertTrue(ledger.stale(scope, "reader", cell, Fields.STATE));
            assertTrue(ledger.stale(scope, "reader", remote, Fields.STATE));
        }
    }
}
