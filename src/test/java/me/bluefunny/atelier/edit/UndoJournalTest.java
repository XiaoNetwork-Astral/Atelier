package me.bluefunny.atelier.edit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.zip.GZIPOutputStream;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import net.minecraft.SharedConstants;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;

import me.bluefunny.atelier.edit.NativeBatch.Change;
import me.bluefunny.atelier.edit.NativeBatch.Edit;
import me.bluefunny.atelier.edit.NativeBatch.Result;
import me.bluefunny.atelier.server.AtelierPermission.Decision;

final class UndoJournalTest {
    private final UUID owner = UUID.randomUUID();
    private final UUID world = UUID.randomUUID();
    private final String agent = "Builder@" + UUID.randomUUID();
    private final Map<String, String> records = new HashMap<>();

    @BeforeAll
    static void initializeBlocks() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static BlockState resolve(String state) {
        for (var block : List.of(Blocks.STONE, Blocks.CHEST)) {
            var candidate = block.defaultBlockState();
            if (BlockStateParser.serialize(candidate).equals(state)) {
                return candidate;
            }
        }
        for (var type : ChestType.values()) {
            var half = Blocks.CHEST.defaultBlockState().setValue(ChestBlock.FACING, Direction.NORTH)
                    .setValue(ChestBlock.TYPE, type);
            if (BlockStateParser.serialize(half).equals(state)) {
                return half;
            }
        }
        throw new AssertionError("Unexpected material " + state);
    }

    private static Edit edit(int x, long revision) {
        var data = new CompoundTag();
        data.putString("label", "original");
        var original = new BlockImage(Blocks.CHEST.defaultBlockState(), data, Biomes.PLAINS);
        return new Edit(new BlockPos(x, 68, -1), new ObservedBlock(original, revision),
                BlockImage.of(Blocks.STONE.defaultBlockState()).withBiome(Biomes.DESERT), null, Set.of("facing"));
    }

    private static List<Edit> wall(BlockPos start, int width, long revision) {
        var edits = new ArrayList<Edit>();
        var material = edit(start.getX(), revision);
        for (var pos : BlockPos.betweenClosed(start, start.offset(width - 1, 3, 3))) {
            edits.add(new Edit(pos, material.before(), material.target(), null, material.pinned()));
        }
        return edits;
    }

    private static void complete(BuildAction action, long revision) {
        action.start(0);
        var changes = new ArrayList<Change>();
        for (var edit : action.edits()) {
            changes.add(new Change(edit.pos(), edit.before(), new ObservedBlock(edit.target(), revision++),
                    edit.pinned()));
        }
        action.receiveLinked(action.edits(), CompletableFuture.completedFuture(new Result(changes, Map.of())));
        action.stop("Stopped after writes");
    }

    private void save(BuildHistory history, BuildAction action, long revision) throws IOException {
        complete(action, revision);
        saveReceipt(action, history.inverseOf(action.id()), history.approvalOf(action.id()));
    }

    private void saveReceipt(BuildAction action, BuildHistory.Inverse inverse, BuildHistory.Approval approval)
            throws IOException {
        try (var journal = new UndoJournal(world, action)) {
            journal.append(action);
            journal.append(action);
            journal.finish(records, action, inverse, approval);
        }
    }

    private void restore(BuildHistory target, BuildAction source, UUID expectedWorld, long through) throws IOException {
        restore(target, source, expectedWorld, through, new UndoJournal.Approvals(records));
    }

    private void restore(BuildHistory target, BuildAction source, UUID expectedWorld, long through,
            UndoJournal.Approvals approvals) throws IOException {
        var action = new BuildAction(source.id(), owner, source.agent(), source.label(), 1, List.of(), Map.of());
        var entry = new UndoJournal.Receipt(action, source.phase(), source.reason(), source.changes().size(),
                source.changes().getFirst().after().revision());
        try (var task = new UndoJournal.Recovery(records, expectedWorld, through, target, approvals, entry,
                UndoJournalTest::resolve, player -> Decision.DENIED)) {
            while (task.advance()) {
                assertFalse(target.recoverable(action.id()));
            }
        }
    }

    @Test
    void archivedEditsRemainSeparateFromLiveActionsAndRetainPartialUndoState() throws IOException {
        try (var first = new HistoryStorage(); var second = new HistoryStorage()) {
            var live = new BuildHistory(owner, first);
            var cell = new BlockPos(8, 68, -4);
            var original = live.add(new BuildAction(UUID.randomUUID(), owner, agent, "Wall", 1, wall(cell, 8, 1),
                    Map.of()));
            original.requireNbt(player -> Decision.ALLOWED, original.targetsFrom(0));
            original.requireNbtRead(original.targetsFrom(0));
            save(live, original, 3);
            var undo = live.inverse(UUID.randomUUID(), original.id(), false,
                    BlockBox.of(cell, cell.offset(3, 3, 3)), agent);
            save(live, undo, 131);

            var after = new BuildHistory(owner, second);
            restore(after, original, world, 194);
            restore(after, undo, world, 194);
            assertTrue(after.undoAvailable(original.id()));
            assertFalse(after.undoAvailable(undo.id()));
            assertTrue(after.pending().isEmpty());
            assertThrows(IllegalStateException.class, () -> after.original(undo.id()).checkReverse(null));
            var rewind = BuildAction.restoration(UUID.randomUUID(), owner, "Player", "Rewind", 1, List.of());
            rewind.reverseOf(after.original(undo.id()));
            assertThrows(IllegalStateException.class, () -> rewind.checkInstruments(null));
            assertTrue(after.actions().isEmpty());
            assertTrue(after.agent(agent).isEmpty());
            assertEquals(original.changes(), after.original(original.id()).changes());
            assertThrows(IllegalStateException.class, () -> after.original(original.id()).checkNbt(null));
            assertTrue(after.original(original.id()).requiresNbtRead(original.changes().getFirst().pos()));
            after.archiveEnabled(false);
            assertFalse(after.undoAvailable(original.id()));
            assertFalse(after.recoverable(original.id()));
            assertFalse(after.recoverable(undo.id()));
            assertThrows(IllegalStateException.class, () -> after.latest(false, null, List.of()));
            assertThrows(IllegalStateException.class, () -> after.latest(true, null, List.of()));
            assertThrows(IllegalArgumentException.class,
                    () -> after.inverse(UUID.randomUUID(), original.id(), false, null, agent));

            var placed = wall(new BlockPos(32, 68, -4), 4, 195);
            var current = after.add(new BuildAction(UUID.randomUUID(), owner, agent, "Live", 1, placed, Map.of()));
            complete(current, 196);
            assertTrue(after.undoAvailable(current.id()));
            assertEquals(current.id(), after.latest(false, null, List.of()));
            var liveUndo = after.inverse(UUID.randomUUID(), current.id(), false, null, agent);
            assertFalse(after.undoAvailable(current.id()));
            assertEquals(placed.size(), liveUndo.edits().size());
            assertTrue(liveUndo.edits().stream().allMatch(e -> placed.getFirst().before().image().equals(e.target())));
            BlockLinks.validate(List.of(liveUndo));
            complete(liveUndo, 196 + placed.size());
            assertFalse(after.undoAvailable(current.id()));
            assertThrows(IllegalArgumentException.class,
                    () -> after.inverse(UUID.randomUUID(), current.id(), false, null, agent));
            assertEquals(current.id(), after.latest(true, null, List.of()));
            var liveRedo = after.inverse(UUID.randomUUID(), current.id(), true, null, agent);
            assertEquals(placed.size(), liveRedo.edits().size());
            assertTrue(liveRedo.edits().stream().allMatch(e -> placed.getFirst().target().equals(e.target())
                    && e.before().revision() >= 196 + placed.size()));
            BlockLinks.validate(List.of(liveRedo));
            complete(liveRedo, 196 + 2L * placed.size());
            assertTrue(after.undoAvailable(current.id()));

            after.archiveEnabled(true);
            assertEquals(original.id(), after.latest(true, original.bounds(), List.of()));
            assertEquals(original.id(), after.latest(false, original.bounds(), List.of()));
            var redo = after.inverse(UUID.randomUUID(), original.id(), true, null, agent);
            assertEquals(64, redo.edits().size());
            assertTrue(redo.edits().stream().allMatch(e -> e.pos().getX() < 12 && e.before().revision() >= 131));
            BlockLinks.validate(List.of(redo));
        }
    }

    private static void recordIndependent(BuildAction action, long revision) {
        for (var edit : action.edits()) {
            action.restoreChange(new Change(edit.pos(), edit.before(), new ObservedBlock(edit.target(), revision++),
                    edit.pinned()));
        }
        action.restoreReceipt(BuildAction.Phase.COMPLETE, "", action.requirements(), action.reverseRequirements(),
                List.of(), Map.of());
    }

    @Test
    void anIndependentTailCanAdvertiseUndoWithoutReadingColdReceiptPages() throws IOException {
        try (var first = new HistoryStorage(); var second = new HistoryStorage(4096)) {
            var live = new BuildHistory(owner, first);
            var edits = wall(new BlockPos(8, 68, -4), 65, 1).stream()
                    .map(edit -> new Edit(edit.pos(), edit.before(), edit.target().withBiome(Biomes.PLAINS)))
                    .toList();
            var original = live.add(new BuildAction(UUID.randomUUID(), owner, agent, "Wall", 1, edits, Map.of()));
            recordIndependent(original, 2);
            saveReceipt(original, null, null);

            var archive = new BuildHistory(owner, second);
            restore(archive, original, world, 1 + edits.size());
            var hot = second.store(ByteBuffer.allocate(1024));
            var resident = hot.read();
            assertTrue(archive.undoAvailable(original.id()));
            assertSame(resident, hot.read());

            var undo = archive.inverse(UUID.randomUUID(), original.id(), false, null, agent);
            assertEquals(edits.size(), undo.edits().size());
            assertFalse(archive.undoAvailable(original.id()));
        }
    }

    @Test
    void manualUndoAvailabilityFollowsFailedAndSuccessfulIndependentReversals() {
        try (var storage = new HistoryStorage()) {
            var live = new BuildHistory(owner, storage);
            var source = edit(12, 3);
            var edit = new Edit(source.pos(), source.before(), source.target().withBiome(Biomes.PLAINS));
            var original = live.add(new BuildAction(UUID.randomUUID(), owner, agent, "Stone", 1,
                    List.of(edit), Map.of()));
            recordIndependent(original, 4);

            var failed = live.inverse(UUID.randomUUID(), original.id(), false, null, agent);
            failed.restoreReceipt(BuildAction.Phase.CONFLICT, "No writes confirmed", failed.requirements(),
                    failed.reverseRequirements(), List.copyOf(failed.edits()),
                    Map.of(edit.pos(), NativeBatch.CHANGED_SINCE_READ));
            assertTrue(live.undoAvailable(original.id()));
            assertThrows(IllegalStateException.class, () -> live.latest(false, null, List.of()));

            var undo = live.inverse(UUID.randomUUID(), original.id(), false, null, agent);
            assertEquals(List.of(edit.before().image()), undo.edits().stream().map(Edit::target).toList());
            recordIndependent(undo, 5);
            assertFalse(live.undoAvailable(original.id()));

            var redo = live.inverse(UUID.randomUUID(), original.id(), true, null, agent);
            assertEquals(List.of(edit.target()), redo.edits().stream().map(Edit::target).toList());
            recordIndependent(redo, 6);
            assertTrue(live.undoAvailable(original.id()));
        }
    }

    @Test
    void anIncompleteLinkCanRejectANeighborWithoutAnOutgoingLink() throws IOException {
        var broken = edit(12, 3);
        var adjacent = new Edit(BiomePatch.next(broken.pos()), broken.before(),
                broken.target().withBiome(Biomes.PLAINS));
        try (var first = new HistoryStorage(); var second = new HistoryStorage()) {
            var live = new BuildHistory(owner, first);
            var original = live.add(new BuildAction(UUID.randomUUID(), owner, agent, "Partial", 1,
                    List.of(broken, adjacent), Map.of()));
            save(live, original, 4);

            var archive = new BuildHistory(owner, second);
            restore(archive, original, world, 5);
            assertFalse(archive.undoAvailable(original.id()));
            assertThrows(IllegalArgumentException.class,
                    () -> archive.inverse(UUID.randomUUID(), original.id(), false, null, agent));
        }
    }

    @Test
    void aReadOnlyChestPartnerSurvivesTheJournalWithoutBecomingAChange() throws IOException {
        var left = new BlockPos(15, 64, 0);
        var state = Blocks.CHEST.defaultBlockState().setValue(ChestBlock.FACING, Direction.NORTH);
        var old = new ObservedBlock(new BlockImage(state.setValue(ChestBlock.TYPE, ChestType.LEFT), new CompoundTag()),
                1);
        var other = new ObservedBlock(
                new BlockImage(state.setValue(ChestBlock.TYPE, ChestType.RIGHT), new CompoundTag()), 2);
        var data = new CompoundTag();
        data.putLong("LootTableSeed", 12L);
        var updated = new ObservedBlock(new BlockImage(old.image().state(), data), 3);
        var edits = List.of(new Edit(left, old, updated.image()), new Edit(left.east(), other, other.image()));
        try (var first = new HistoryStorage(); var second = new HistoryStorage()) {
            var live = new BuildHistory(owner, first);
            var action = live.add(new BuildAction(UUID.randomUUID(), owner, agent, "Inventory", 2, edits, Map.of()));
            action.start(0);
            var receipt = new Change(left, old, updated, null, other);
            action.receiveLinked(action.edits(),
                    CompletableFuture.completedFuture(new Result(List.of(receipt), Map.of())));
            action.stop("Saved");
            try (var journal = new UndoJournal(world, action)) {
                journal.append(action);
                journal.finish(records, action, null, null);
            }
            var after = new BuildHistory(owner, second);
            restore(after, action, world, 3);
            assertEquals(List.of(receipt), after.original(action.id()).changes());
            assertTrue(after.undoAvailable(action.id()));
            assertThrows(IllegalStateException.class, () -> after.latest(false, BlockBox.of(left), List.of()));
            assertEquals(action.id(), after.latest(false, null, List.of()));
            var undo = after.inverse(UUID.randomUUID(), action.id(), false, null, agent);
            assertEquals(2, undo.edits().size());
            var guard = undo.edits().getLast();
            assertTrue(guard.guard());
            assertEquals(other, guard.before());
            assertEquals(left.east(), guard.pos());
            BlockLinks.validate(List.of(undo));
        }
    }

    @Test
    void compressibleEntityOverTheDecodedBudgetDoesNotPublishAnyPartOfTheReceipt() throws IOException {
        var data = new CompoundTag();
        data.putByteArray("payload", new byte[16 * 1024 * 1024]);
        rejectEntity(data);
    }

    @Test
    void excessiveEntityDepthDoesNotPublishAnyPartOfTheReceipt() throws IOException {
        var nested = new ListTag();
        for (int i = 0; i < 513; i++) {
            var parent = new ListTag();
            parent.add(nested);
            nested = parent;
        }
        var data = new CompoundTag();
        data.put("nested", nested);
        rejectEntity(data);
    }

    private void rejectEntity(CompoundTag data) throws IOException {
        var ordinary = edit(12, 3);
        var image = new BlockImage(Blocks.CHEST.defaultBlockState(), data);
        var tooLarge = new Edit(ordinary.pos().east(), new ObservedBlock(image, 3), ordinary.target());
        var action = new BuildAction(UUID.randomUUID(), owner, agent, "Wall", 1, List.of(ordinary, tooLarge), Map.of());
        complete(action, 4);

        try (var journal = new UndoJournal(world, action)) {
            assertThrows(IOException.class, () -> journal.append(action));
            assertThrows(IOException.class, () -> journal.finish(records, action, null, null));
        }
        assertTrue(records.isEmpty());
    }

    @Test
    void aSavedMultiActionInverseRequiresItsSourcesExceptWhenOnlyReadingConfirmedChanges() throws IOException {
        var pos = new BlockPos(15, 64, 0);
        var state = Blocks.CHEST.defaultBlockState().setValue(ChestBlock.FACING, Direction.NORTH);
        var leftState = state.setValue(ChestBlock.TYPE, ChestType.LEFT);
        var rightState = state.setValue(ChestBlock.TYPE, ChestType.RIGHT);
        var updated = new CompoundTag();
        updated.putLong("LootTableSeed", 12L);
        var leftEdit = new Edit(pos, new ObservedBlock(new BlockImage(leftState, new CompoundTag()), 2),
                new BlockImage(leftState, updated));
        var rightEdit = new Edit(pos.east(), new ObservedBlock(new BlockImage(rightState, new CompoundTag()), 3),
                new BlockImage(rightState, updated));
        var left = new BuildAction(UUID.randomUUID(), owner, agent, "Left", 1, List.of(leftEdit), Map.of());
        var right = new BuildAction(UUID.randomUUID(), owner, agent, "Right", 1, List.of(rightEdit), Map.of());
        TestReceipts.confirm(left, 4);
        TestReceipts.confirm(right, 5);
        var approval = new BuildHistory.Approval(UUID.randomUUID(), left.conversation(),
                List.of(left.id(), right.id()));
        saveReceipt(left, null, approval);
        saveReceipt(right, null, approval);

        var edits = List.of(left.changes().getFirst(), right.changes().getFirst()).stream()
                .map(change -> new Edit(change.pos(), change.after(), change.before().image(), null, change.pinned()))
                .toList();
        var inverse = new BuildAction(UUID.randomUUID(), owner, agent, "Undo", 1, edits, Map.of());
        complete(inverse, 6);
        var sources = new BuildHistory.Inverse(left.id(), true, List.of(right.id()));
        saveReceipt(inverse, sources, null);

        try (var storage = new HistoryStorage()) {
            var archive = new BuildHistory(owner, storage);
            var approvals = new UndoJournal.Approvals(records);
            restore(archive, left, world, 7, approvals);
            assertFalse(archive.undoAvailable(left.id()));
            assertThrows(IllegalArgumentException.class, () -> restore(archive, inverse, world, 7, approvals));
            assertFalse(archive.recoverable(inverse.id()));
            restore(archive, right, world, 7, approvals);
            assertTrue(archive.undoAvailable(left.id()));
            assertTrue(archive.undoAvailable(right.id()));
            restore(archive, inverse, world, 7, approvals);
            assertEquals(approval, archive.approvalOf(right.id()));
            assertEquals(sources, archive.inverseOf(inverse.id()));
            assertFalse(archive.undoAvailable(left.id()));
            assertFalse(archive.undoAvailable(right.id()));

            var details = new BuildHistory(owner, storage);
            restore(details, inverse, world, 7, null);
            assertEquals(inverse.changes(), details.original(inverse.id()).changes());
            assertNull(details.inverseOf(inverse.id()));
            assertFalse(details.recoverable(left.id()));
            assertFalse(details.recoverable(right.id()));
        }
    }

    @Test
    void legacyReceiptsStillRestoreBlockEntityDataAndPins() throws IOException {
        var original = edit(12, 3);
        var wall = new Edit(original.pos(), original.before(), original.target().withBiome(Biomes.PLAINS), null,
                original.pinned());
        var action = new BuildAction(UUID.randomUUID(), owner, agent, "Legacy wall", 1, List.of(wall), Map.of());
        TestReceipts.confirm(action, 4);
        try (var storage = new HistoryStorage()) {
            for (int version : List.of(1, 2)) {
                writeLegacyReceipt(action, version);
                var target = new BuildHistory(owner, storage);
                restore(target, action, world, 4);
                assertEquals(action.changes(), target.original(action.id()).changes());
                assertTrue(target.undoAvailable(action.id()));
                assertEquals(action.id(), target.latest(false, null, List.of()));
            }
        }
    }

    @Test
    void anIncompleteLegacyBiomeCellIsReadableButNotUndoable() throws IOException {
        var action = new BuildAction(UUID.randomUUID(), owner, agent, "Paint", 1, List.of(edit(12, 3)), Map.of());
        TestReceipts.confirm(action, 4);
        try (var storage = new HistoryStorage()) {
            for (int version : List.of(1, 2)) {
                writeLegacyReceipt(action, version);
                var target = new BuildHistory(owner, storage);
                restore(target, action, world, 4);
                assertEquals(action.changes(), target.original(action.id()).changes());
                assertFalse(target.undoAvailable(action.id()));
                assertThrows(IllegalStateException.class, () -> target.latest(false, null, List.of()));
                assertThrows(IllegalArgumentException.class,
                        () -> target.inverse(UUID.randomUUID(), action.id(), false, null, agent));
            }
        }
    }

    private void writeLegacyReceipt(BuildAction action, int version) throws IOException {
        var change = action.changes().getFirst();
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(new GZIPOutputStream(bytes))) {
            out.writeInt(version);
            out.writeUTF(world.toString());
            out.writeUTF(owner.toString());
            out.writeUTF(action.id().toString());
            out.writeLong(change.pos().asLong());
            writeLegacyObservation(out, change.before());
            writeLegacyObservation(out, change.after());
            out.writeInt(1);
            out.writeUTF("facing");
            if (version >= 2) {
                out.writeBoolean(false);
            }
            for (int i = 0; i < 2; i++) {
                out.writeBoolean(false);
                out.writeBoolean(false);
                out.writeUTF("NONE");
                out.writeInt(0);
            }
            out.writeBoolean(false);
            out.writeInt(0);
            out.writeBoolean(false);
        }
        var key = "undo/" + action.id();
        records.put(key, "1");
        records.put(key + "/0", Base64.getEncoder().encodeToString(bytes.toByteArray()));
    }

    private static void writeLegacyObservation(DataOutputStream out, ObservedBlock observation) throws IOException {
        var image = observation.image();
        out.writeLong(observation.revision());
        out.writeInt(-1);
        out.writeUTF(BlockStateParser.serialize(image.state()));
        out.writeUTF(image.biome().identifier().toString());
        var bytes = new ByteArrayOutputStream();
        if (image.data() != null) {
            NbtIo.writeCompressed(image.data(), bytes);
        }
        out.writeInt(bytes.size());
        bytes.writeTo(out);
    }

    @Test
    void invalidOrIncompleteHistoryNeverCreatesAnUndoCandidate() throws IOException {
        try (var storage = new HistoryStorage()) {
            var live = new BuildHistory(owner, storage);
            var original = live.add(new BuildAction(UUID.randomUUID(), owner, agent, "Wall", 1,
                    List.of(edit(12, 3)), Map.of()));
            try (var journal = new UndoJournal(world, original)) {
                assertThrows(IllegalStateException.class, () -> journal.finish(records, original, null, null));
            }
            assertTrue(records.isEmpty());
            save(live, original, 4);
            var after = new BuildHistory(owner, storage);
            assertThrows(IOException.class, () -> restore(after, original, UUID.randomUUID(), 4));
            assertThrows(IOException.class, () -> restore(after, original, world, 3));
            records.put("undo/" + original.id() + "/0", "AAAA");
            assertThrows(IOException.class, () -> restore(after, original, world, 4));
            assertFalse(after.recoverable(original.id()));
            assertFalse(after.undoAvailable(original.id()));
            assertTrue(after.pending().isEmpty());
        }
    }
}
