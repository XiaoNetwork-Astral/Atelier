package me.bluefunny.atelier.edit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import net.minecraft.SharedConstants;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;

import me.bluefunny.atelier.edit.NativeBatch.Change;
import me.bluefunny.atelier.edit.NativeBatch.Edit;
import me.bluefunny.atelier.edit.NativeBatch.Result;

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
        for (var block : List.of(Blocks.AIR, Blocks.STONE, Blocks.CHEST)) {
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

    private void save(BuildHistory history, BuildAction action, long revision) throws IOException {
        action.start(0);
        var changes = new ArrayList<Change>();
        for (var edit : action.edits()) {
            changes.add(new Change(edit.pos(), edit.before(), new ObservedBlock(edit.target(), revision++),
                    edit.pinned()));
        }
        action.receiveLinked(action.edits(), CompletableFuture.completedFuture(new Result(changes, Map.of())));
        action.stop("Stopped after writes");
        try (var journal = new UndoJournal(world, action)) {
            journal.append(action);
            journal.append(action);
            journal.finish(records, action, history.inverseOf(action.id()));
        }
    }

    private void restore(BuildHistory target, BuildAction source, UUID expectedWorld, long through) throws IOException {
        var action = new BuildAction(source.id(), owner, source.agent(), source.label(), 1, List.of(), Map.of());
        var entry = new UndoJournal.Receipt(action, source.phase(), source.reason(), source.changes().size(),
                source.changes().getFirst().after().revision());
        try (var task = new UndoJournal.Recovery(records, expectedWorld, through, target, entry,
                UndoJournalTest::resolve, player -> false)) {
            while (task.advance()) {
                assertFalse(target.recoverable(action.id()));
            }
        }
    }

    @Test
    void archivedEditsRemainSeparateFromLiveActionsAndRetainPartialUndoState() throws IOException {
        try (var first = new HistoryStorage(); var second = new HistoryStorage()) {
            var live = new BuildHistory(owner, first);
            var edits = new ArrayList<Edit>();
            var cell = new BlockPos(8, 68, -4);
            for (var pos : BlockPos.betweenClosed(cell, cell.offset(7, 3, 3))) {
                var e = edit(pos.getX(), 1);
                edits.add(new Edit(pos, e.before(), e.target(), null, e.pinned()));
            }
            var original = live.add(new BuildAction(UUID.randomUUID(), owner, agent, "Wall", 1, edits, Map.of()));
            original.requireNbt(player -> true);
            save(live, original, 3);
            var undo = live.inverse(UUID.randomUUID(), original.id(), false,
                    BlockBox.of(cell, cell.offset(3, 3, 3)), agent);
            save(live, undo, 131);

            var after = new BuildHistory(owner, second);
            restore(after, original, world, 194);
            restore(after, undo, world, 194);
            assertTrue(after.pending().isEmpty());
            assertThrows(IllegalStateException.class, () -> after.original(undo.id()).checkReverse(null));
            var rewind = BuildAction.restoration(UUID.randomUUID(), owner, "Player", "Rewind", 1, List.of());
            rewind.reverseOf(after.original(undo.id()));
            assertThrows(IllegalStateException.class, () -> rewind.checkInstruments(null));
            assertTrue(after.actions().isEmpty());
            assertTrue(after.agent(agent).isEmpty());
            assertEquals(original.changes(), after.original(original.id()).changes());
            assertThrows(IllegalStateException.class, () -> after.original(original.id()).checkNbt(null));
            assertEquals(original.id(), after.latest(true, null, List.of()));
            assertEquals(original.id(), after.latest(false, null, List.of()));
            var redo = after.inverse(UUID.randomUUID(), original.id(), true, null, agent);
            assertEquals(64, redo.edits().size());
            assertTrue(redo.edits().stream().allMatch(e -> e.pos().getX() < 12 && e.before().revision() >= 131));
            BlockLinks.validate(List.of(redo));
            after.clearArchive();
            assertFalse(after.recoverable(original.id()));
            assertTrue(after.contains(redo.id()));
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
                journal.finish(records, action, null);
            }
            var after = new BuildHistory(owner, second);
            restore(after, action, world, 3);
            assertEquals(List.of(receipt), after.original(action.id()).changes());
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
    void invalidOrIncompleteHistoryNeverCreatesAnUndoCandidate() throws IOException {
        try (var storage = new HistoryStorage()) {
            var live = new BuildHistory(owner, storage);
            var original = live.add(new BuildAction(UUID.randomUUID(), owner, agent, "Wall", 1,
                    List.of(edit(12, 3)), Map.of()));
            try (var journal = new UndoJournal(world, original)) {
                assertThrows(IllegalStateException.class, () -> journal.finish(records, original, null));
            }
            assertTrue(records.isEmpty());
            save(live, original, 4);
            var after = new BuildHistory(owner, storage);
            assertThrows(IOException.class, () -> restore(after, original, UUID.randomUUID(), 4));
            assertThrows(IOException.class, () -> restore(after, original, world, 3));
            records.put("undo/" + original.id() + "/0", "AAAA");
            assertThrows(IOException.class, () -> restore(after, original, world, 4));
            assertFalse(after.recoverable(original.id()));
            assertTrue(after.pending().isEmpty());
        }
    }
}
