package me.bluefunny.atelier.edit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.state.properties.ChestType;

import me.bluefunny.atelier.edit.NativeBatch.Change;
import me.bluefunny.atelier.edit.NativeBatch.Edit;
import me.bluefunny.atelier.edit.NativeBatch.Failure;
import me.bluefunny.atelier.edit.NativeBatch.Result;
import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.network.CellDelta;
import me.bluefunny.atelier.protocol.Values;

final class HistoryExceptionsTest {
    @BeforeAll
    static void initializeBlocks() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void aSparseReceiptCanCrossTheDisplayLimitWithoutEndingTheActionTwice() {
        var missed = new SectionCells();
        var confirmed = new SectionCells();
        for (int section = 0; section < 300; section++) {
            for (int i = 0; i < 48; i++) {
                // Force the last bit of each section into a separate full-size mask.
                missed.add(new BlockPos(section * 16 + 15 - i % 16, 79, 15 - i / 16));
                confirmed.add(new BlockPos(section * 16 + 15 - i % 16, 95, 15 - i / 16));
            }
        }
        var event = new JsonObject();
        event.addProperty("action", "paired-roof");
        event.addProperty("phase", "stopped");
        event.addProperty("verify", "roof");
        event.addProperty("personal", true);
        event.add("effects", new JsonArray());
        event.add("abandonedActions", new JsonArray());
        CellDelta.add(event, "missedAt", missed);
        CellDelta.add(event, "verifiedAt", confirmed);
        var packets = new ArrayList<AtelierPackets.Display>();
        AtelierPackets.Display.progress(event, packets::add);
        var lost = new SectionCells();
        var written = new SectionCells();
        int received = 0;
        for (var packet : packets) {
            var payload = JsonParser.parseString(packet.json()).getAsJsonObject();
            boolean last = packet == packets.getLast();
            assertEquals("paired-roof", payload.get("action").getAsString());
            assertEquals(last ? "stopped" : "running", payload.get("phase").getAsString());
            assertEquals(last ? "roof" : "", payload.get("verify").getAsString());
            assertEquals(last, payload.has("effects"));
            assertEquals(last, payload.has("abandonedActions"));
            if (payload.has("missedAt")) {
                received += CellDelta.each(payload.getAsJsonArray("missedAt"), lost::add);
            }
            if (payload.has("verifiedAt")) {
                received += CellDelta.each(payload.getAsJsonArray("verifiedAt"), written::add);
            }
        }
        assertEquals(missed.size() + confirmed.size(), received);
        assertEquals(missed, lost);
        assertEquals(confirmed, written);
    }

    @Test
    void nativeLinkedRejectionReportsOnlyTheRequestedWrite() {
        var at = BlockPos.ZERO;
        var left = Blocks.CHEST.defaultBlockState().setValue(ChestBlock.TYPE, ChestType.LEFT);
        var companion = BlockLinks.partner(at, left);
        var oldData = new CompoundTag();
        var newData = new CompoundTag();
        newData.putInt("fixture", 1);
        var before = new ObservedBlock(new BlockImage(left, oldData), 7);
        var peer = new BlockImage(left.setValue(ChestBlock.TYPE, ChestType.RIGHT), oldData);
        var write = new NativeBatch.Edit(at, before, new BlockImage(left, newData));
        var guard = new NativeBatch.Edit(companion, new ObservedBlock(peer, 8), peer);
        var owner = UUID.randomUUID();
        var action = new BuildAction(UUID.randomUUID(), owner, "test", "patch one half", 1, List.of(write, guard),
                Map.of());
        var live = action.writeConflicts();
        action.start(0);
        var writes = new SectionCells();
        action.addWrites(writes);
        assertEquals(Set.of(at), writes);
        action.receiveLinked(action.edits(), CompletableFuture.completedFuture(new NativeBatch.Result(List.of(),
                Map.of(companion, NativeBatch.CHANGED_SINCE_READ, at, NativeBatch.LINKED_BLOCK_CHANGED))));
        action.stop("fixture settled");

        assertEquals(NativeBatch.CHANGED_SINCE_READ, action.skipped().get(companion));
        assertEquals(Map.of(at, NativeBatch.LINKED_BLOCK_CHANGED), live);
        assertEquals(live, action.writeConflicts());

        var result = ActionReport.display(action, false);
        ActionReport.outcomes(result, action, 0, 0, true);
        ActionReport.addExceptions(result, action.writeConflicts(), "conflicts", 0, 1);
        assertEquals(1, result.get("planned").getAsInt());
        assertEquals(1, result.get("processed").getAsInt());
        assertEquals(1, result.get("skipped").getAsInt());
        var missed = new SectionCells();
        CellDelta.each(result.getAsJsonArray("missedAt"), missed::add);
        assertEquals(Set.of(at), missed);
        assertFalse(result.has("verifiedAt"));
        assertEquals(1, result.get("conflictsTotal").getAsInt());
        assertEquals(Values.point(at), result.getAsJsonArray("conflicts").get(0).getAsJsonObject().get("at"));
        assertFalse(result.has("conflictsNextOffset"));
    }

    @Test
    void readbackDetectsAnUnchangedLookingCompanionWithoutLosingActualWrites() {
        var at = new BlockPos(15, 64, 0);
        var peer = at.east();
        var independent = at.south(2);
        var chest = Blocks.CHEST.defaultBlockState().setValue(ChestBlock.FACING, Direction.NORTH);
        var left = chest.setValue(ChestBlock.TYPE, ChestType.LEFT);
        var right = chest.setValue(ChestBlock.TYPE, ChestType.RIGHT);
        var inventory = new CompoundTag();
        inventory.putLong("LootTableSeed", 42);
        var write = new Edit(at, new ObservedBlock(new BlockImage(left, new CompoundTag()), 1),
                new BlockImage(left, inventory));
        var guardImage = new BlockImage(right, new CompoundTag());
        var guard = new Edit(peer, new ObservedBlock(guardImage, 2), guardImage);
        var place = new Edit(independent, new ObservedBlock(BlockImage.of(Blocks.AIR.defaultBlockState()), 3),
                BlockImage.of(Blocks.STONE.defaultBlockState()));
        var edits = List.of(write, guard, place);
        var after = Map.of(at, new ObservedBlock(write.target(), 4), peer, new ObservedBlock(guardImage, 6),
                independent, new ObservedBlock(place.target(), 7));
        var verified = new ArrayList<Change>();
        var result = readback(edits, after, verified);

        assertEquals(List.of(independent), verified.stream().map(Change::pos).toList());
        var owner = UUID.randomUUID();
        try (var storage = new HistoryStorage()) {
            var history = new BuildHistory(owner, storage);
            var action = history.add(new BuildAction(UUID.randomUUID(), owner, "test", "partial", 2, edits, Map.of()));
            action.start(0);
            action.receiveLinked(action.edits(), CompletableFuture.completedFuture(result));
            action.stop("fixture settled");

            assertEquals(2, action.changes().size());
            var affected = action.changes().getFirst();
            assertEquals(after.get(at), affected.after());
            assertNull(affected.companion());
            assertEquals("readback differs", action.skipped().get(peer));
            assertEquals(Set.of(at), action.writeConflicts().keySet());
            assertTrue(action.linkedReadbackFailed(at));
            assertFalse(action.linkedReadbackFailed(peer));

            var report = ActionReport.display(action, false);
            ActionReport.outcomes(report, action, 0, 0, true);
            assertEquals(2, report.get("planned").getAsInt());
            assertEquals(2, report.get("changed").getAsInt());
            assertEquals(1, report.get("skipped").getAsInt());
            var missed = new SectionCells();
            CellDelta.each(report.getAsJsonArray("missedAt"), missed::add);
            assertEquals(Set.of(at), missed);
            var confirmed = new SectionCells();
            CellDelta.each(report.getAsJsonArray("verifiedAt"), confirmed::add);
            assertEquals(Set.of(independent), confirmed);

            var inverse = history.inverse(UUID.randomUUID(), action.id(), false, null, "test");
            assertEquals(List.of(independent), inverse.edits().stream().map(Edit::pos).toList());
        }
    }

    @Test
    void splittingReadbackDoesNotSynthesizeCompanionsFromFailedWrites() {
        var at = new BlockPos(15, 64, 0);
        var peer = at.east();
        var chest = Blocks.CHEST.defaultBlockState().setValue(ChestBlock.FACING, Direction.NORTH);
        var left = chest.setValue(ChestBlock.TYPE, ChestType.LEFT);
        var right = chest.setValue(ChestBlock.TYPE, ChestType.RIGHT);
        var inventory = new CompoundTag();
        inventory.putLong("LootTableSeed", 42);
        var write = new Edit(at, new ObservedBlock(new BlockImage(left, new CompoundTag()), 1),
                new BlockImage(left, inventory));
        var repaint = new ArrayList<Edit>();
        var after = new LinkedHashMap<BlockPos, ObservedBlock>();
        after.put(at, new ObservedBlock(write.target(), 3));
        for (var p : BlockPos.betweenClosed(peer, peer.offset(3, 3, 3))) {
            var cell = p.immutable();
            var old = cell.equals(peer)
                    ? new BlockImage(right, new CompoundTag())
                    : BlockImage.of(Blocks.AIR.defaultBlockState());
            repaint.add(new Edit(cell, new ObservedBlock(old.withBiome(Biomes.PLAINS), 2),
                    old.withBiome(Biomes.DESERT)));
            after.put(cell, new ObservedBlock(old.withBiome(Biomes.SAVANNA), 4));
        }
        var edits = new ArrayList<>(List.of(write));
        edits.addAll(repaint);
        var verified = new ArrayList<Change>();
        var report = LinkedBatch.withCompanions(readback(edits, after, verified), p -> p.equals(at) ? 0 : 1);
        var inventoryPart = LinkedBatch.receipt(report, List.of(write), at::equals);
        var biomePart = LinkedBatch.receipt(report, repaint, p -> !at.equals(p));

        assertEquals(Failure.INTERRUPTED, inventoryPart.failure());
        assertEquals(Failure.INTERRUPTED, biomePart.failure());
        assertTrue(verified.isEmpty());
        assertEquals(Set.of(at), inventoryPart.skipped().keySet());
        assertEquals(64, biomePart.skipped().size());
        assertEquals(64, biomePart.changes().size());
        assertEquals(after.get(at), inventoryPart.changes().getFirst().after());
        assertNull(inventoryPart.changes().getFirst().companion());
        assertNull(biomePart.changes().getFirst().companion());
    }

    private static Result readback(List<Edit> edits, Map<BlockPos, ObservedBlock> after, List<Change> verified) {
        var pending = new LinkedHashMap<BlockPos, Edit>();
        edits.forEach(e -> pending.put(e.pos(), e));
        var skipped = new LinkedHashMap<BlockPos, String>();
        var changes = new ArrayList<Change>();
        boolean interrupted = NativeBatch.reconcileReadback(pending, e -> after.get(e.pos()), changes, skipped,
                verified::add);
        return new Result(changes, skipped, interrupted ? Failure.INTERRUPTED : Failure.NONE, 0);
    }

    @Test
    void writeConflictOffsetsSkipFullPagesOfGuardEvidence() {
        var raw = new LinkedHashMap<BlockPos, String>();
        var guards = new SectionCells();
        var live = HistoryExceptions.writeConflicts(raw, guards);
        int boundary = 2 * HistoryExceptions.PAGE;
        for (int i = 0; i < boundary + 3; i++) {
            var pos = BlockPos.ZERO.east(i);
            boolean guard = i > 0 && i < boundary || i == boundary + 1;
            raw.put(pos, guard ? "changed observation" : "rejected write");
            if (guard) {
                guards.add(pos);
            }
        }

        try (var storage = new HistoryStorage(HistoryExceptions.PAGE * Long.BYTES)) {
            var packed = HistoryExceptions.pack(raw, storage, guards);
            for (var writes : List.of(live, HistoryExceptions.writeConflicts(packed, guards))) {
                var first = new JsonObject();
                ActionReport.addExceptions(first, writes, "conflicts", 0, 2);
                assertEquals(3, first.get("conflictsTotal").getAsInt());
                assertEquals(2, first.get("conflictsNextOffset").getAsInt());
                var firstPage = first.getAsJsonArray("conflicts");
                assertEquals(Values.point(BlockPos.ZERO), firstPage.get(0).getAsJsonObject().get("at"));
                assertEquals(Values.point(BlockPos.ZERO.east(boundary)), firstPage.get(1).getAsJsonObject().get("at"));

                var continuation = new JsonObject();
                ActionReport.addExceptions(continuation, writes, "conflicts", 2, 2);
                var nextPage = continuation.getAsJsonArray("conflicts");
                assertEquals(1, nextPage.size());
                assertEquals(Values.point(BlockPos.ZERO.east(boundary + 2)),
                        nextPage.get(0).getAsJsonObject().get("at"));
                assertFalse(continuation.has("conflictsNextOffset"));
                assertFalse(writes.containsKey(BlockPos.ZERO.east(boundary - 1)));
            }

            assertEquals("changed observation", packed.get(BlockPos.ZERO.east(boundary - 1)));
        }
    }

    @Test
    void samplesSkipFiltersEvenWhenTheyFillTheFirstPages() {
        var builder = new HistoryExceptions.Builder();
        for (int page = 0; page < 6; page++) {
            var cells = new LinkedHashMap<BlockPos, String>();
            for (int i = 0; i < 400; i++) {
                int x = page * 400 + i;
                cells.put(BlockPos.ZERO.east(x), x < 2100 ? "filtered by only" : "protected");
            }
            builder.append(cells);
        }

        var result = (HistoryExceptions) builder.finish();
        assertEquals(2400, result.size());
        assertEquals("filtered by only、protected", HistoryExceptions.reasons(result));
        assertEquals(3, result.encodedPages().size());
        var visible = HistoryExceptions.retained(result);
        assertEquals(128, visible.size());
        assertEquals(BlockPos.ZERO.east(2100), visible.getFirst());
        assertEquals(BlockPos.ZERO.east(2227), visible.getLast());
        var tail = result.from(2047);
        assertEquals(Map.entry(BlockPos.ZERO.east(2047), "filtered by only"), tail.next());
        assertEquals(Map.entry(BlockPos.ZERO.east(2048), "filtered by only"), tail.next());

        var archived = new JsonArray();
        HistoryExceptions.appendDetails(archived, result.encodedPages().getLast(), 52, 2);
        assertEquals(2, archived.size());
        assertEquals(Values.point(BlockPos.ZERO.east(2100)), archived.get(0).getAsJsonObject().get("at"));
        assertTrue(result.overlaps(List.of(BlockBox.of(BlockPos.ZERO.east(2200)))));
        assertFalse(result.overlaps(List.of(BlockBox.of(BlockPos.ZERO.north()))));
    }

    @Test
    void duplicateExclusionsCannotChangeAnExistingReceipt() {
        var builder = new HistoryExceptions.Builder();
        builder.append(Map.of(BlockPos.ZERO, "protected"));
        assertThrows(IllegalStateException.class, () -> builder.append(Map.of(BlockPos.ZERO, "protected")));
    }
}
