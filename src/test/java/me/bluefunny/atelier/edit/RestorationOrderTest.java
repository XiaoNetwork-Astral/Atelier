package me.bluefunny.atelier.edit;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;

import me.bluefunny.atelier.edit.NativeBatch.Change;
import me.bluefunny.atelier.edit.NativeBatch.Edit;
import me.bluefunny.atelier.edit.NativeBatch.Result;

final class RestorationOrderTest {
    private final UUID owner = UUID.randomUUID();

    @BeforeAll
    static void initializeBlocks() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static Edit edit(int x, int y, BlockState state) {
        var before = new ObservedBlock(BlockImage.of(Blocks.AIR.defaultBlockState()), 0);
        return new Edit(new BlockPos(x, y, 0), before, BlockImage.of(state));
    }

    private static List<BlockPos> positions(List<Edit> edits) {
        return edits.stream().map(Edit::pos).toList();
    }

    @Test
    void aRewindGroupsChunksInReceiptOrderEvenWithLinkedCellsAndPagedStorage() {
        var door = Blocks.OAK_DOOR.defaultBlockState();
        var top = edit(23, 1, door.setValue(DoorBlock.HALF, DoubleBlockHalf.UPPER));
        var bottom = edit(23, 0, door);
        var stone = Blocks.STONE.defaultBlockState();
        var a = edit(30, 0, stone);
        var b = edit(17, 0, stone);
        var c = edit(1, 0, stone);
        var input = List.of(a, c, top, b, bottom);
        var expected = positions(List.of(a, b, c, top, bottom));
        for (boolean paged : List.of(false, true)) {
            var action = BuildAction.restoration(UUID.randomUUID(), owner, "Player", "Rewind", 1, input);
            try {
                if (paged) {
                    action.persist();
                }
                action.start(0);
                assertEquals(expected, positions(action.edits()));
            } finally {
                action.releaseStorage();
            }
        }

        try (var writer = EditPages.Writer.forHistory()) {
            writer.append(input);
            try (var pages = writer.finish()) {
                assertEquals(positions(List.of(a, top, b, bottom, c)), positions(pages));
            }
        }
    }

    @Test
    void aRedoIncludesOnlyTheDoorPairWhoseUndoWasConfirmed() {
        var door = Blocks.OAK_DOOR.defaultBlockState();
        var upper = door.setValue(DoorBlock.HALF, DoubleBlockHalf.UPPER);
        var first = List.of(edit(2, 0, door), edit(2, 1, upper));
        var last = List.of(edit(12, 0, door), edit(12, 1, upper));
        var input = List.of(last.getLast(), first.getFirst(), first.getLast(), last.getFirst());
        try (var storage = new HistoryStorage()) {
            var history = new BuildHistory(owner, storage);
            var request = UUID.randomUUID();
            var action = history.add(new BuildAction(request, owner, "Agent", "Build", 1, input, Map.of()));
            action.start(0);
            var ordered = List.of(first.getFirst(), first.getLast(), last.getFirst(), last.getLast());
            assertEquals(positions(ordered), positions(action.edits()));
            recordAndStop(action, ordered, Map.of(), 1);

            var undo = history.inverse(UUID.randomUUID(), request, false, null, "Player");
            undo.start(0);
            assertEquals(positions(ordered.reversed()), positions(undo.edits()));
            var skipped = Map.of(first.getFirst().pos(), NativeBatch.LINKED_BLOCK_CHANGED,
                    first.getLast().pos(), NativeBatch.LINKED_BLOCK_CHANGED);
            recordAndStop(undo, undo.edits().subList(0, 2), skipped, 2);

            var redo = history.inverse(UUID.randomUUID(), request, true, null, "Player");
            redo.start(0);
            assertEquals(positions(last), positions(redo.edits()));
        }
    }

    private static void recordAndStop(BuildAction action, List<Edit> applied,
            Map<BlockPos, String> skipped, int revision) {
        var changes = applied.stream().map(edit -> new Change(edit.pos(), edit.before(),
                new ObservedBlock(edit.target(), revision), edit.pinned())).toList();
        action.receiveLinked(action.edits(), CompletableFuture.completedFuture(new Result(changes, skipped)));
        action.stop("Stop after the verified changes");
    }
}
