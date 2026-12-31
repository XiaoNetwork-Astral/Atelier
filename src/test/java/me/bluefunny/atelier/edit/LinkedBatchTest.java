package me.bluefunny.atelier.edit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BedPart;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;

import me.bluefunny.atelier.edit.NativeBatch.Change;
import me.bluefunny.atelier.edit.NativeBatch.Edit;
import me.bluefunny.atelier.edit.NativeBatch.Result;

final class LinkedBatchTest {
    @BeforeAll
    static void initializeBlocks() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void independentDoorsShareParticipantsButNotAQuotaException() {
        var lower = List.of(door(0, DoubleBlockHalf.LOWER), door(1, DoubleBlockHalf.LOWER));
        var upper = List.of(door(0, DoubleBlockHalf.UPPER), door(1, DoubleBlockHalf.UPPER));
        var fast = action(128, 0, lower);
        var slow = action(4, 6, upper);

        var batches = prepare(fast, slow);
        assertEquals(Set.of(Map.of(lower.get(0).pos(), fast, upper.get(0).pos(), slow),
                Map.of(lower.get(1).pos(), fast, upper.get(1).pos(), slow)),
                Set.copyOf(batches.stream().map(LinkedBatchTest::owners).toList()));
        assertEquals(2, batches.size());
        assertEquals(fast.edits().stream().map(edit -> edit.pos().above()).toList(),
                slow.edits().stream().map(Edit::pos).toList());
    }

    @Test
    void oversizedBeforeAndAfterBedPairingsStayOneComponent() {
        var even = new ArrayList<Edit>();
        var odd = new ArrayList<Edit>();
        for (int x = 0; x < 34; x++) {
            boolean foot = x % 2 == 0;
            var before = x == 0 || x == 33 ? Blocks.AIR.defaultBlockState() : bed(!foot);
            (foot ? even : odd).add(edit(new BlockPos(x, 64, 0), before, bed(foot)));
        }
        var fast = action(256, 0, even);
        var slow = action(1, 7, odd);

        var batches = prepare(fast, slow);
        assertEquals(1, batches.size());
        var members = owners(batches.getFirst());
        var expected = new HashMap<BlockPos, BuildAction>();
        even.forEach(edit -> expected.put(edit.pos(), fast));
        odd.forEach(edit -> expected.put(edit.pos(), slow));
        assertEquals(expected, members);
    }

    @Test
    void delayedReceiptPreservesOwnershipAndSharesLongestInterval() {
        var lower = door(0, DoubleBlockHalf.LOWER);
        var upper = door(0, DoubleBlockHalf.UPPER);
        var fast = action(128, 1, List.of(lower));
        var slow = action(1, 7, List.of(upper));
        var batches = prepare(fast, slow);
        var batch = batches.getFirst();
        var result = new CompletableFuture<Result>();
        batch.receive(result, owners(batch));
        fast.collectAt(12);
        slow.collectAt(12);
        assertEquals(1, fast.unconfirmed());
        assertEquals(1, slow.unconfirmed());
        assertEquals(0, fast.processed());
        assertEquals(0, slow.processed());

        var change = new Change(lower.pos(), lower.before(), new ObservedBlock(lower.target(), 2L), null);
        result.complete(new Result(List.of(change), Map.of(upper.pos(), NativeBatch.CHANGED_SINCE_READ)));
        fast.collectAt(20);
        slow.collectAt(21);
        assertEquals(List.of(change), fast.changes());
        assertTrue(fast.skipped().isEmpty());
        assertTrue(slow.changes().isEmpty());
        assertEquals(Map.of(upper.pos(), NativeBatch.CHANGED_SINCE_READ), slow.skipped());
        assertEquals(0, fast.unconfirmed());
        assertEquals(0, slow.unconfirmed());
        assertFalse(fast.cadenceReady(26, 1));
        assertTrue(fast.cadenceReady(27, 1));
        assertFalse(slow.cadenceReady(27, 1));
        assertTrue(slow.cadenceReady(28, 1));
    }

    @Test
    void explicitPaceCoversDelayedAndImmediateSlicesTogetherWithoutSplittingDoors() {
        var doors = List.of(door(0, DoubleBlockHalf.LOWER), door(0, DoubleBlockHalf.UPPER),
                door(1, DoubleBlockHalf.LOWER), door(1, DoubleBlockHalf.UPPER));
        for (int pace : List.of(1, 3, 4, BuildAction.AUTO_PACE)) {
            var action = action(pace, 0, doors);
            var batches = prepare(action);
            var first = new CompletableFuture<Result>();
            var batch = batches.getFirst();
            batch.receive(first, owners(batch));
            action.collectAt(4);
            first.complete(new Result(List.of(), Map.of()));
            action.collectAt(11);
            assertEquals(pace >= 3, action.cadenceReady(11, 1));
            assertEquals(pace >= 4, action.cadenceReady(11, 2));
            assertTrue(action.cadenceReady(12, 2));
            int next = pace < 4 ? 12 : 11;
            var second = batches.getLast();
            second.receive(CompletableFuture.completedFuture(new Result(List.of(), Map.of())), owners(second));
            action.collectAt(next);
            assertEquals(pace == BuildAction.AUTO_PACE, action.cadenceReady(next, 2));
            assertEquals(4, action.processed());
        }
    }

    @Test
    void stoppedParticipantRejectsOnlySurvivorSlotsWithoutSubmitting() {
        var lower = door(0, DoubleBlockHalf.LOWER);
        var upper = door(0, DoubleBlockHalf.UPPER);
        var survivor = action(128, 1, List.of(lower));
        var stopped = action(1, 7, List.of(upper));
        var batch = prepare(survivor, stopped).getFirst();

        stopped.stop("Cancelled");
        assertEquals(0, batch.dispatch(null, null, survivor));
        survivor.collectAt(12);
        assertEquals(Map.of(lower.pos(), NativeBatch.LINKED_BLOCK_CHANGED), survivor.skipped());
        assertEquals(1, survivor.processed());
        assertEquals(0, stopped.dispatched());
    }

    private static List<LinkedBatch> prepare(BuildAction... actions) {
        var participants = List.of(actions);
        BlockLinks.validate(participants);
        var batches = new ArrayList<LinkedBatch>();
        LinkedBatch.prepare(participants, batches::addAll);
        return batches;
    }

    private static Map<BlockPos, BuildAction> owners(LinkedBatch batch) {
        var owners = new HashMap<BlockPos, BuildAction>();
        batch.forEachPart((action, edits) -> edits.forEach(edit -> owners.put(edit.pos(), action)));
        return owners;
    }

    private static BuildAction action(int pace, int interval, List<Edit> edits) {
        return new BuildAction(new UUID(0L, pace), new UUID(0L, 0L), "Agent", "Preview", pace, interval,
                edits, Map.of());
    }

    private static Edit door(int x, DoubleBlockHalf half) {
        return edit(new BlockPos(x, half == DoubleBlockHalf.LOWER ? 64 : 65, 0), Blocks.AIR.defaultBlockState(),
                Blocks.OAK_DOOR.defaultBlockState().setValue(DoorBlock.HALF, half));
    }

    private static BlockState bed(boolean foot) {
        return Blocks.BED.red().defaultBlockState().setValue(BedBlock.FACING, Direction.EAST)
                .setValue(BedBlock.PART, foot ? BedPart.FOOT : BedPart.HEAD);
    }

    private static Edit edit(BlockPos pos, BlockState before, BlockState after) {
        return new Edit(pos, new ObservedBlock(BlockImage.of(before), 1L), BlockImage.of(after));
    }
}
