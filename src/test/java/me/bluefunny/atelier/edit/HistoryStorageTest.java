package me.bluefunny.atelier.edit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;

import me.bluefunny.atelier.edit.NativeBatch.Change;
import me.bluefunny.atelier.edit.NativeBatch.Edit;
import me.bluefunny.atelier.edit.NativeBatch.Support;

final class HistoryStorageTest {
    @BeforeAll
    static void initializeBlocks() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void coldPagesKeepTheirOffsetsAcrossEvictionsAndCloseWithTheLevel() {
        var store = new HistoryStorage(96);
        var pages = new ArrayList<HistoryStorage.Block>();
        try (store) {
            for (int i = 0; i < 800; i++) {
                pages.add(store.store(ByteBuffer.allocate(16).putLong(i).putLong(~i).flip()));
                assertTrue(store.residentBytes() <= 96);
            }

            for (int pass = 0; pass < 3; pass++) {
                for (int i = 799; i >= 0; i--) {
                    var bytes = pages.get(i).read();
                    assertEquals(i, bytes.getLong(0));
                    assertEquals(~i, bytes.getLong(8));
                    assertTrue(store.residentBytes() <= 96);
                }
            }
        }

        assertEquals(0, store.residentBytes());
        assertThrows(IllegalStateException.class, pages.getFirst()::read);
    }

    @Test
    void oversizedBlockCanBeReadEvenWhenItCannotStayResident() {
        try (var store = new HistoryStorage(1)) {
            var page = store.store(ByteBuffer.allocate(1024).putLong(0, 41L));
            assertEquals(0, store.residentBytes());
            assertEquals(41L, page.read().getLong(0));
            assertEquals(0, store.residentBytes());
        }
    }

    @Test
    void projectedSupportAdvancesOnlyOnItsApprovedPredecessorsExactReadback() {
        var pos = BlockPos.ZERO;
        var owner = UUID.randomUUID();
        var design = UUID.randomUUID();
        var before = new ObservedBlock(BlockImage.of(Blocks.AIR.defaultBlockState()), 10);
        var after = new ObservedBlock(BlockImage.of(Blocks.STONE.defaultBlockState()), 12);
        var provider = new BuildAction(UUID.randomUUID(), owner, "test", "Foundation", 1,
                List.of(new Edit(pos, before, after.image())), Map.of());
        var support = new Support(pos, before, after.image().state());
        var target = new Edit(pos.above(), before, after.image(), support);
        var consumer = new BuildAction(UUID.randomUUID(), owner, "test", "Floor", 1, List.of(target), Map.of());
        provider.stage(design);
        consumer.stage(design);
        BuildAction.approveDesign(List.of(provider, consumer), 0);

        consumer.verified(new Change(pos, before, after, null));
        var replacedBaseline = new ObservedBlock(before.image(), 11);
        provider.verified(new Change(pos, replacedBaseline, after, null));
        assertEquals(support, consumer.runtimeEdit(target).support());

        provider.verified(new Change(pos, before, after, null));
        assertEquals(new Support(pos, after), consumer.runtimeEdit(target).support());
    }

    @Test
    void circularProjectedSupportsLeaveBothPlansUnapproved() {
        var pos = BlockPos.ZERO;
        var owner = UUID.randomUUID();
        var design = UUID.randomUUID();
        var before = new ObservedBlock(BlockImage.of(Blocks.AIR.defaultBlockState()), 10);
        var stone = BlockImage.of(Blocks.STONE.defaultBlockState());
        var firstEdit = new Edit(pos, before, stone, new Support(pos.east(), before, stone.state()));
        var secondEdit = new Edit(pos.east(), before, stone, new Support(pos, before, stone.state()));
        var first = new BuildAction(UUID.randomUUID(), owner, "test", "First", 1, List.of(firstEdit), Map.of());
        var second = new BuildAction(UUID.randomUUID(), owner, "test", "Second", 1, List.of(secondEdit), Map.of());
        first.stage(design);
        second.stage(design);

        assertThrows(IllegalStateException.class, () -> BuildAction.approveDesign(List.of(first, second), 0));
        assertEquals(BuildAction.Phase.PREVIEW, first.phase());
        assertEquals(BuildAction.Phase.PREVIEW, second.phase());
    }

    @Test
    void ordinarySupportCannotWaitOnALinkedDispatchItPrevents() {
        var pos = BlockPos.ZERO;
        var owner = UUID.randomUUID();
        var design = UUID.randomUUID();
        var lower = Blocks.OAK_DOOR.defaultBlockState().setValue(DoorBlock.HALF, DoubleBlockHalf.LOWER);
        var upper = lower.setValue(DoorBlock.HALF, DoubleBlockHalf.UPPER);
        var before = new ObservedBlock(BlockImage.of(lower), 10);
        var beforeUpper = new ObservedBlock(BlockImage.of(upper), 11);
        var air = BlockImage.of(Blocks.AIR.defaultBlockState());
        var stone = BlockImage.of(Blocks.STONE.defaultBlockState());
        var foundation = new Edit(pos, before, stone);
        var floor = new Edit(pos.east(), new ObservedBlock(air, 12), stone, new Support(pos, before, stone.state()));
        var removeUpper = new Edit(pos.above(), beforeUpper, air);
        var first = new BuildAction(UUID.randomUUID(), owner, "test", "Foundation", 1, List.of(foundation), Map.of());
        var second = new BuildAction(UUID.randomUUID(), owner, "test", "Floor", 1,
                List.of(floor, removeUpper), Map.of());
        first.stage(design);
        second.stage(design);

        assertThrows(IllegalStateException.class, () -> BuildAction.approveDesign(List.of(first, second), 0));
        assertEquals(List.of(foundation), first.edits());
        assertEquals(List.of(floor, removeUpper), second.edits());
    }

    @Test
    void stoppedPlanIsAbandonedOnlyByAFullUndoEvenWhenACropCoversEveryWrite() {
        var pos = BlockPos.ZERO;
        var owner = UUID.randomUUID();
        var air = BlockImage.of(Blocks.AIR.defaultBlockState());
        var stone = BlockImage.of(Blocks.STONE.defaultBlockState());
        var before = new ObservedBlock(air, 10);
        var after = new ObservedBlock(stone, 11);
        for (boolean cropped : List.of(false, true)) {
            try (var storage = new HistoryStorage(96)) {
                var history = new BuildHistory(owner, storage);
                var original = history.add(new BuildAction(UUID.randomUUID(), owner, "test", "Paving", 1,
                        List.of(new Edit(pos, before, stone), new Edit(pos.east(), before, stone)), Map.of()));
                original.restoreChange(new Change(pos, before, after, null));
                original.restoreReceipt(BuildAction.Phase.STOPPED, "Stopped by player", original.requirements(),
                        original.reverseRequirements(), List.of(new Edit(pos.east(), before, stone)), Map.of());

                var undo = history.inverse(UUID.randomUUID(), original.id(), false,
                        cropped ? BlockBox.of(pos) : null, "test");
                undo.restoreChange(new Change(pos, after, new ObservedBlock(air, 12), null));
                undo.restoreReceipt(BuildAction.Phase.COMPLETE, "", undo.requirements(), undo.reverseRequirements(),
                        List.of(), Map.of());

                assertEquals(cropped ? List.of() : List.of(original.id()), history.abandonedActions(undo));
            }
        }
    }
}
