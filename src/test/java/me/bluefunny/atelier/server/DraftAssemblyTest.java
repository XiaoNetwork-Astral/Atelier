package me.bluefunny.atelier.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.IntStream;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.serialization.JsonOps;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;

import me.bluefunny.atelier.edit.BlockImage;
import me.bluefunny.atelier.edit.BlockLinks;
import me.bluefunny.atelier.edit.BuildAction;
import me.bluefunny.atelier.edit.BuildHistory;
import me.bluefunny.atelier.edit.EditPages;
import me.bluefunny.atelier.edit.NativeBatch.Change;
import me.bluefunny.atelier.edit.NativeBatch.Edit;
import me.bluefunny.atelier.edit.ObservedBlock;

final class DraftAssemblyTest {
    private final UUID owner = UUID.randomUUID();
    private final BuildHistory history = new BuildHistory(owner);
    private final UUID design = UUID.randomUUID();

    @BeforeAll
    static void initializeBlocks() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private DraftAssembly assembly() {
        var data = new JsonObject();
        data.add("layers", new JsonArray());
        var marks = SiteMarks.CODEC.parse(JsonOps.INSTANCE, data).getOrThrow();
        var proposal = marks.new Proposal(new SiteMarks.Scope(owner, "project"));
        return new DraftAssembly(false, null, proposal, List.of());
    }

    private static Edit edit(int x) {
        var before = new ObservedBlock(BlockImage.of(Blocks.AIR.defaultBlockState()), x);
        return new Edit(new BlockPos(x, 64, 0), before, BlockImage.of(Blocks.STONE.defaultBlockState()));
    }

    private BuildAction preview(List<Edit> edits) {
        var action = new BuildAction(UUID.randomUUID(), owner, "MCP@" + design, "draft", 1, edits, Map.of());
        action.stage(design);
        return action;
    }

    @Test
    void replacingAndRestoringADoorDoesNotBlockALaterBiomeRewind() {
        for (int y : new int[]{63, 67}) {
            checkDoorRewind(new BlockPos(0, y, 0), true);
        }
    }

    @Test
    void cancelledBiomeChangesAcrossADoorDoNotLeaveASpuriousStructuralHalf() {
        checkDoorRewind(new BlockPos(0, 67, 0), false);
    }

    private void checkDoorRewind(BlockPos lower, boolean exchange) {
        var upper = lower.above();
        var door = Blocks.OAK_DOOR.defaultBlockState();
        var air = Blocks.AIR.defaultBlockState();
        var top = door.setValue(DoorBlock.HALF, DoubleBlockHalf.UPPER);
        var log = new ArrayList<Change>();
        if (exchange) {
            for (var pos : List.of(lower, upper)) {
                var state = pos.equals(lower) ? door : top;
                var changed = Blocks.SPRUCE_DOOR.defaultBlockState().setValue(DoorBlock.HALF,
                        state.getValue(DoorBlock.HALF));
                var oak = BlockImage.of(state).withBiome(Biomes.PLAINS);
                var spruce = new ObservedBlock(BlockImage.of(changed).withBiome(Biomes.PLAINS), 2);
                log.add(new Change(pos, new ObservedBlock(oak, 1), spruce, null));
                log.add(new Change(pos, spruce, new ObservedBlock(oak, 3), null));
            }
        }
        var end = exchange ? lower : upper.above(3);
        for (var pos : BlockPos.betweenClosed(lower.below(3), end.offset(3, 0, 3))) {
            var image = BlockImage.of(pos.equals(lower) ? door : pos.equals(upper) ? top : air);
            var before = new ObservedBlock(image.withBiome(Biomes.PLAINS), 3);
            var after = new ObservedBlock(image.withBiome(Biomes.FOREST), 4);
            log.add(new Change(pos.immutable(), before, after, null));
            if (pos.getY() >= upper.getY()) {
                log.add(new Change(pos.immutable(), after, new ObservedBlock(before.image(), 5), null));
            }
        }
        if (lower.getY() >> 4 != upper.getY() >> 4) {
            padForPaging(log);
        }
        var plan = new RewindPlan();
        plan.add(log, 0);
        var slices = new WorkSlices();
        var pending = plan.prepare(slices, () -> false);
        while (!slices.idle()) {
            slices.advance();
        }
        var inverse = preview(pending.join());
        try {
            assertTrue(plan.conflicts.isEmpty());
            assertEquals(64, inverse.edits().size());
            assertTrue(inverse.edits().stream().allMatch(e -> e.onlyBiome() && e.pos().getY() < upper.getY()
                    && e.target().biome() == Biomes.PLAINS));
            BlockLinks.validate(List.of(inverse));
        } finally {
            inverse.releaseStorage();
        }
    }

    private static void padForPaging(List<Change> log) {
        var empty = new ObservedBlock(BlockImage.of(Blocks.AIR.defaultBlockState()), 1);
        var stone = new ObservedBlock(BlockImage.of(Blocks.STONE.defaultBlockState()), 2);
        var cleared = new ObservedBlock(empty.image(), 3);
        for (var pos : BlockPos.betweenClosed(new BlockPos(32, 64, 0), new BlockPos(47, 79, 15))) {
            var key = pos.immutable();
            log.add(new Change(key, empty, stone, null));
            log.add(new Change(key, stone, cleared, null));
        }
    }

    @Test
    void aCrossChunkInventoryRewindKeepsTheVerifiedCompanionInItsOwnSection() {
        var left = new BlockPos(15, 64, 0);
        var chest = Blocks.CHEST.defaultBlockState().setValue(ChestBlock.FACING, Direction.NORTH);
        var old = new BlockImage(chest.setValue(ChestBlock.TYPE, ChestType.LEFT), new CompoundTag(), Biomes.PLAINS);
        var data = new CompoundTag();
        data.putLong("LootTableSeed", 42L);
        var updated = new BlockImage(old.state(), data, Biomes.DESERT);
        var right = new ObservedBlock(new BlockImage(chest.setValue(ChestBlock.TYPE, ChestType.RIGHT),
                new CompoundTag(), Biomes.PLAINS), 3);
        var log = new ArrayList<Change>();
        var origin = left.west(3);
        for (var p : BlockPos.betweenClosed(origin, origin.offset(3, 3, 3))) {
            if (p.equals(left)) {
                log.add(new Change(left, new ObservedBlock(old, 1), new ObservedBlock(updated, 4), null, right));
            } else {
                var air = BlockImage.of(Blocks.AIR.defaultBlockState());
                log.add(new Change(p.immutable(), new ObservedBlock(air.withBiome(Biomes.PLAINS), 1),
                        new ObservedBlock(air.withBiome(Biomes.DESERT), 4), null));
            }
        }
        padForPaging(log);
        var plan = new RewindPlan();
        plan.add(log, 0);
        var slices = new WorkSlices();
        var pending = plan.prepare(slices, () -> false);
        while (!slices.idle()) {
            slices.advance();
        }
        var inverse = preview(pending.join());
        try {
            assertTrue(plan.conflicts.isEmpty());
            assertEquals(65, inverse.edits().size());
            var guard = inverse.pages().find(left.east());
            assertEquals(right, guard.before());
            assertEquals(right.image(), guard.target());
            assertEquals(old, inverse.pages().find(left).target());
            BlockLinks.validate(List.of(inverse));
        } finally {
            inverse.releaseStorage();
        }
    }

    @Test
    void restoringOneChestInventoryKeepsItsBiomeOnlyPartner() {
        var cell = new BlockPos(0, 64, 0);
        var left = cell.east();
        var right = left.east();
        var chest = Blocks.CHEST.defaultBlockState().setValue(ChestBlock.FACING, Direction.NORTH);
        var oldData = new CompoundTag();
        oldData.putLong("LootTableSeed", 1L);
        var newData = new CompoundTag();
        newData.putLong("LootTableSeed", 2L);
        var log = new ArrayList<Change>();
        for (var pos : BlockPos.betweenClosed(cell, cell.offset(3, 3, 3))) {
            var state = pos.equals(left)
                    ? chest.setValue(ChestBlock.TYPE, ChestType.LEFT)
                    : pos.equals(right)
                            ? chest.setValue(ChestBlock.TYPE, ChestType.RIGHT)
                            : Blocks.AIR.defaultBlockState();
            var before = new BlockImage(state, pos.equals(left) ? oldData : null, Biomes.PLAINS);
            var after = new BlockImage(state, pos.equals(left) ? newData : null, Biomes.DESERT);
            log.add(new Change(pos.immutable(), new ObservedBlock(before, 1), new ObservedBlock(after, 2), null));
        }
        var plan = new RewindPlan();
        plan.add(log, 0);
        var restored = plan.prepare(null, () -> false).join();
        assertTrue(plan.conflicts.isEmpty());
        assertEquals(64, restored.size());
        var inventory = restored.stream().filter(e -> left.equals(e.pos())).findFirst().orElseThrow();
        assertEquals(oldData, inventory.target().data());
        assertEquals(newData, inventory.before().image().data());
        assertEquals(Biomes.PLAINS, inventory.target().biome());
        assertTrue(restored.stream().anyMatch(e -> right.equals(e.pos()) && e.onlyBiome()));
        BlockLinks.validate(List.of(preview(restored)));
    }

    @Test
    void cancellingBetweenSectionsKeepsEveryOriginalPageReadable() {
        try (var pages = EditPages.store(List.of(edit(1), edit(2), edit(17)))) {
            var action = preview(pages);
            var before = List.copyOf(action.edits());
            try (var draft = assembly()) {
                draft.replaced.add(edit(1).pos());
                draft.revise(action);
                assertTrue(draft.advance(List.of()));
                assertEquals(before, action.edits());
            }
            assertEquals(before, action.edits());
            assertEquals(BlockBox.of(edit(1).pos(), edit(17).pos()), action.bounds());
        }
    }

    @Test
    void invalidatingTheLastActionPreventsEverySwap() {
        try (var pages = EditPages.store(List.of(edit(1), edit(17)))) {
            var first = preview(pages);
            var before = List.copyOf(first.edits());
            var last = preview(List.of(edit(18)));
            try (var draft = assembly()) {
                draft.replaced.add(edit(1).pos());
                draft.replaced.add(edit(18).pos());
                draft.revise(first);
                draft.revise(last);
                var addition = preview(List.of(edit(1)));
                while (draft.advance(addition.edits())) {
                    assertEquals(before, first.edits());
                }
                last.restoreDraft(List.of(edit(19)));
                assertThrows(IllegalStateException.class, () -> draft.install(history, addition));
                assertFalse(history.contains(addition.id()));
            }
            assertEquals(before, first.edits());
            assertEquals(List.of(edit(19)), last.edits());
        }
    }

    private static List<Edit> row(int x, int count) {
        return IntStream.range(x, x + count).mapToObj(DraftAssemblyTest::edit).toList();
    }

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    void failedAdditionSpillLeavesOriginalPreviewsAndHistoryUntouched(@TempDir Path directory) {
        for (int prior : new int[]{1, EditPages.THRESHOLD / 2}) {
            var before = row(0, prior);
            var original = history.add(preview(before));
            var addition = preview(row(prior - 1, EditPages.THRESHOLD - prior + 2));
            try (var draft = assembly()) {
                draft.replaced.add(edit(prior - 1).pos());
                draft.revise(original);
                while (draft.advance(addition.edits())) {
                    assertEquals(before, original.edits());
                }
                var temp = System.setProperty("java.io.tmpdir", directory.resolve("missing").toString());
                try {
                    assertThrows(UncheckedIOException.class, () -> draft.install(history, addition));
                } finally {
                    System.setProperty("java.io.tmpdir", temp);
                }
            }
            assertFalse(history.contains(addition.id()));
            assertEquals(before, history.get(original.id()).edits());
            assertFalse(original.edits() instanceof EditPages);
            assertEquals(design, original.design());
        }
    }

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    void replacingEveryPageDoesNotNeedAnotherFileForTheRetiredPreview(@TempDir Path directory) {
        var prior = List.of(edit(1), edit(17));
        var original = preview(EditPages.store(prior));
        var glass = BlockImage.of(Blocks.GLASS.defaultBlockState());
        var replacement = prior.stream().map(e -> new Edit(e.pos(), e.before(), glass)).toList();
        var addition = preview(replacement);
        try (var draft = assembly()) {
            prior.forEach(e -> draft.replaced.add(e.pos()));
            draft.revise(original);
            var temp = System.setProperty("java.io.tmpdir", directory.resolve("missing").toString());
            try {
                assertTrue(draft.advance(addition.edits()));
                assertEquals(prior, original.edits());
                assertFalse(draft.advance(addition.edits()));
                assertEquals(List.of(original), draft.install(history, addition));
            } finally {
                System.setProperty("java.io.tmpdir", temp);
            }
            assertTrue(original.edits().isEmpty());
            assertEquals(replacement, history.get(addition.id()).edits());
        } finally {
            original.releaseStorage();
            addition.releaseStorage();
        }
    }

    @Test
    void onlyTheFinalDesignSizeSwitchesAllPartsToDisk() {
        int half = EditPages.THRESHOLD / 2;
        for (int extra = 0; extra <= 1; extra++) {
            var untouched = preview(List.of(edit(-1)));
            var original = preview(row(0, half));
            var addition = preview(row(half - 1, half + extra));
            try (var draft = assembly()) {
                draft.replaced.add(edit(half - 1).pos());
                draft.revise(untouched);
                draft.revise(original);
                while (draft.advance(addition.edits())) {
                    assertEquals(half, original.edits().size());
                    assertFalse(untouched.edits() instanceof EditPages);
                }
                assertEquals(List.of(original), draft.install(history, addition));
                assertEquals(half - 1, original.edits().size());
                for (var action : List.of(untouched, original, addition)) {
                    assertEquals(extra == 1, action.edits() instanceof EditPages);
                }
            } finally {
                untouched.releaseStorage();
                original.releaseStorage();
                addition.releaseStorage();
            }
        }
    }

    @Test
    void acceptedRevisionKeepsUnchangedCellsAfterTheAssemblyCloses() {
        var action = preview(EditPages.store(List.of(edit(1), edit(2), edit(17))));
        var addition = preview(List.of(edit(1), edit(17)));
        try {
            try (var draft = assembly()) {
                draft.replaced.add(edit(1).pos());
                draft.replaced.add(edit(17).pos());
                draft.revise(action);
                assertTrue(draft.advance(addition.edits()));
                assertFalse(draft.advance(addition.edits()));
                assertEquals(3, action.edits().size());
                assertEquals(List.of(action), draft.install(history, addition));
                assertEquals(addition, history.get(addition.id()));
            }
            assertEquals(List.of(edit(2)), action.edits());
            assertEquals(BlockBox.of(edit(2).pos()), action.bounds());
        } finally {
            action.releaseStorage();
            addition.releaseStorage();
        }
    }
}
