package me.bluefunny.atelier.edit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BedPart;
import net.minecraft.world.level.block.state.properties.ChestType;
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

    @Test
    void areaUndoAndProtectionCannotLeaveTheOriginOfAPartialBiomeCellWritable() {
        var origin = new BlockPos(-4, 64, -8);
        var area = BlockBox.of(origin, origin.offset(3, 3, 3));
        var air = BlockImage.of(Blocks.AIR.defaultBlockState());
        var before = new ObservedBlock(air.withBiome(Biomes.PLAINS), 1);
        var edits = BlockPos.betweenClosedStream(area.min(), area.max())
                .map(p -> new Edit(p, before, air.withBiome(Biomes.DESERT))).toList();
        for (boolean cropped : List.of(true, false)) {
            try (var storage = new HistoryStorage()) {
                var history = new BuildHistory(owner, storage);
                var id = UUID.randomUUID();
                var original = history.add(new BuildAction(id, owner, "Agent", "Biome", 256, edits, Map.of()));
                original.start(0);
                recordAndStop(original, edits, Map.of(), 2);
                var scope = cropped ? BlockBox.of(origin, origin.east()) : area;
                var protectedAreas = cropped ? List.<BlockBox>of() : List.of(BlockBox.of(origin.offset(2, 1, 1)));
                var undo = history.inverse(UUID.randomUUID(), id, false, scope, "Player", protectedAreas);
                assertEquals(cropped ? 2 : 63, undo.edits().size());
                var batch = new LinkedHashMap<BlockPos, Edit>();
                undo.edits().forEach(edit -> batch.put(edit.pos(), edit));
                var independent = edit(0, 64, Blocks.STONE.defaultBlockState());
                batch.put(independent.pos(), independent);
                var rejected = new LinkedHashMap<BlockPos, String>();
                for (var edit : batch.values()) {
                    if (!BlockLinks.complete(edit, batch)) {
                        rejected.put(edit.pos(), "incomplete");
                    }
                }
                NativeBatch.propagateConflicts(batch, rejected);
                batch.keySet().removeAll(rejected.keySet());
                assertEquals(Map.of(independent.pos(), independent), batch);
            }
        }
    }

    private static List<Edit> biomeCell(BlockPos origin, BlockPos door, ResourceKey<Biome> from,
            ResourceKey<Biome> to, int revision) {
        var lower = Blocks.OAK_DOOR.defaultBlockState();
        var upper = lower.setValue(DoorBlock.HALF, DoubleBlockHalf.UPPER);
        var top = door.above();
        return BlockPos.betweenClosedStream(origin, origin.offset(3, 3, 3)).map(p -> {
            var image = BlockImage.of(p.equals(door) ? lower : p.equals(top) ? upper : Blocks.AIR.defaultBlockState());
            return new Edit(p, new ObservedBlock(image.withBiome(from), revision), image.withBiome(to));
        }).toList();
    }

    @Test
    void biomeCoverageDoesNotCountAsTheOtherHalfOfADoorRemoval() {
        var origin = new BlockPos(0, 64, 0);
        var batch = new LinkedHashMap<BlockPos, Edit>();
        biomeCell(origin, origin, Biomes.PLAINS, Biomes.DESERT, 1).forEach(e -> batch.put(e.pos(), e));
        assertTrue(batch.values().stream().allMatch(e -> BlockLinks.complete(e, batch)));
        var air = BlockImage.of(Blocks.AIR.defaultBlockState()).withBiome(Biomes.DESERT);
        batch.put(origin, new Edit(origin, batch.get(origin).before(), air));
        assertFalse(BlockLinks.complete(batch.get(origin), batch));
        batch.put(origin.above(), new Edit(origin.above(), batch.get(origin.above()).before(), air));
        assertTrue(batch.values().stream().allMatch(e -> BlockLinks.complete(e, batch)));
    }

    @Test
    void oneRevisionConflictRetiresTheWholeCellButNotAnUnrelatedRetry() {
        var origin = new BlockPos(-4, 64, -4);
        var other = origin.west(4);
        var first = biomeCell(origin, origin, Biomes.PLAINS, Biomes.DESERT, 1);
        var second = biomeCell(other, other, Biomes.PLAINS, Biomes.DESERT, 1);
        var edits = new ArrayList<>(first);
        edits.addAll(second);
        try (var storage = new HistoryStorage()) {
            var history = new BuildHistory(owner, storage);
            var id = UUID.randomUUID();
            var original = history.add(new BuildAction(id, owner, "Agent", "Two cells", 256, edits, Map.of()));
            original.start(0);
            recordAndStop(original, edits, Map.of(), 2);
            var undo = history.inverse(UUID.randomUUID(), id, false, null, "Player");
            undo.start(0);
            var batch = new LinkedHashMap<BlockPos, Edit>();
            undo.edits().forEach(edit -> batch.put(edit.pos(), edit));
            var skipped = new LinkedHashMap<BlockPos, String>();
            skipped.put(origin.offset(1, 2, 3), NativeBatch.CHANGED_SINCE_READ);
            skipped.put(other, "permission denied");
            NativeBatch.propagateConflicts(batch, skipped);
            recordAndStop(undo, List.of(), skipped, 3);
            assertThrows(IllegalStateException.class, () -> history.latest(false, BlockBox.of(origin), List.of()));
            assertThrows(IllegalStateException.class, () -> history.latest(false,
                    BlockBox.of(origin, origin.offset(3, 3, 3)), List.of()));
            assertThrows(IllegalStateException.class,
                    () -> history.latest(false, BlockBox.of(other.east()), List.of()));
            assertEquals(id, history.latest(false, BlockBox.of(other, other.offset(3, 3, 3)), List.of()));
        }
    }

    @Test
    void aConflictAtTheFarEndOfMovedBedsRetiresTheFirstHalfOnlyInThatChain() {
        var start = new BlockPos(-32, 64, 0);
        var foot = Blocks.BED.red().defaultBlockState().setValue(BedBlock.FACING, Direction.EAST)
                .setValue(BedBlock.PART, BedPart.FOOT);
        var head = foot.setValue(BedBlock.PART, BedPart.HEAD);
        var air = Blocks.AIR.defaultBlockState();
        var moves = new ArrayList<Edit>();
        for (int x = 0; x <= 120; x++) {
            var before = BlockImage.of(x == 0 ? air : x % 2 == 0 ? head : foot);
            var target = BlockImage.of(x == 120 ? air : x % 2 == 0 ? foot : head);
            moves.add(new Edit(start.east(x), new ObservedBlock(before, 1), target));
        }
        var separate = edit(144, 64, Blocks.STONE.defaultBlockState());
        moves.add(separate);
        try (var storage = new HistoryStorage()) {
            var history = new BuildHistory(owner, storage);
            var id = UUID.randomUUID();
            var original = history.add(new BuildAction(id, owner, "Agent", "Shift", 256, moves, Map.of()));
            original.start(0);
            recordAndStop(original, moves, Map.of(), 2);
            var undo = history.inverse(UUID.randomUUID(), id, false, null, "Player");
            undo.persist();
            undo.start(0);
            var batch = new LinkedHashMap<BlockPos, Edit>();
            undo.edits().forEach(e -> batch.put(e.pos(), e));
            var skipped = new LinkedHashMap<BlockPos, String>();
            skipped.put(start.east(120), NativeBatch.CHANGED_SINCE_READ);
            skipped.put(separate.pos(), "permission denied");
            NativeBatch.propagateConflicts(batch, skipped);
            assertEquals(NativeBatch.LINKED_BLOCK_CHANGED, skipped.get(start));
            recordAndStop(undo, List.of(), skipped, 3);
            assertThrows(IllegalStateException.class, () -> history.latest(false, BlockBox.of(start), List.of()));
            assertEquals(id, history.latest(false, BlockBox.of(separate.pos()), List.of()));
        }
    }

    @Test
    void pureBiomeUndoRestoresTheRevisionBeneathADoorSpanningTwoCells() {
        var origin = new BlockPos(0, 64, 0);
        var door = origin.above(3);
        try (var storage = new HistoryStorage()) {
            var history = new BuildHistory(owner, storage);
            var first = UUID.randomUUID();
            var second = UUID.randomUUID();
            var a = biomeCell(origin, door, Biomes.PLAINS, Biomes.DESERT, 1);
            var b = biomeCell(origin, door, Biomes.DESERT, Biomes.FOREST, 2);
            var initial = history.add(new BuildAction(first, owner, "Agent", "First", 256, a, Map.of()));
            initial.start(0);
            recordAndStop(initial, a, Map.of(), 2);
            var overlay = history.add(new BuildAction(second, owner, "Agent", "Second", 256, b, Map.of()));
            overlay.start(0);
            recordAndStop(overlay, b, Map.of(), 3);
            var undo = history.inverse(UUID.randomUUID(), second, false, null, "Player");
            undo.start(0);
            recordAndStop(undo, undo.edits(), Map.of(), 4);
            var earlier = history.inverse(UUID.randomUUID(), first, false, null, "Player");
            var lower = earlier.edits().stream().filter(e -> e.pos().equals(door)).findFirst().orElseThrow();
            assertEquals(4, lower.before().revision());
            assertTrue(lower.onlyBiome());
            assertFalse(positions(earlier.edits()).contains(door.above()));
        }
    }

    @Test
    void satisfiedBiomeConfirmationLeavesAnExistingDoorAlone() {
        var cell = new BlockPos(0, 64, 0);
        var paint = biomeCell(cell, cell.above(3), Biomes.PLAINS, Biomes.DESERT, 1);
        var changes = new LinkedHashMap<BlockPos, ObservedBlock>();
        paint.forEach(e -> changes.put(e.pos(), new ObservedBlock(e.target(), 2)));
        for (boolean paged : List.of(false, true)) {
            var action = new BuildAction(UUID.randomUUID(), owner, "Agent", "Paint", 256, paint, Map.of());
            try {
                if (paged) {
                    action.persist();
                }
                BuildAction.rebase(List.of(action), changes);
                assertTrue(action.edits().isEmpty());
                assertTrue(action.targetsFrom(0).isEmpty());
                BlockLinks.validate(List.of(action));
            } finally {
                action.releaseStorage();
            }
        }
    }

    @Test
    void automaticUndoSkipsACroppedPairButPreservesItForAWiderSelection() {
        var lower = Blocks.OAK_DOOR.defaultBlockState();
        var upper = lower.setValue(DoorBlock.HALF, DoubleBlockHalf.UPPER);
        var older = List.of(edit(1, 63, lower), edit(1, 64, upper));
        var newer = List.of(edit(2, 64, lower), edit(2, 65, upper));
        try (var storage = new HistoryStorage()) {
            var history = new BuildHistory(owner, storage);
            var ids = List.of(UUID.randomUUID(), UUID.randomUUID());
            for (int i = 0; i < 2; i++) {
                var edits = i == 0 ? older : newer;
                var action = history.add(new BuildAction(ids.get(i), owner, "Agent", "Pair", 8, edits, Map.of()));
                action.start(0);
                recordAndStop(action, edits, Map.of(), i + 2);
            }
            var low = older.getFirst().pos();
            var high = newer.getLast().pos();
            assertEquals(ids.getFirst(), history.latest(false, BlockBox.of(low, high.below()), List.of()));
            assertEquals(ids.getFirst(), history.latest(false, null, List.of(BlockBox.of(high))));
            assertEquals(ids.getLast(), history.latest(false, BlockBox.of(low, high), List.of()));
        }
    }

    private static List<Edit> chestCells(boolean both, boolean nbt) {
        var left = new BlockPos(15, 64, 0);
        var right = left.east();
        var chest = Blocks.CHEST.defaultBlockState().setValue(ChestBlock.FACING, Direction.NORTH);
        var origin = left.west(3);
        var end = origin.offset(both ? 7 : 3, 3, 3);
        var changed = new CompoundTag();
        changed.putLong("LootTableSeed", 3L);
        var edits = new ArrayList<Edit>();
        for (var p : BlockPos.betweenClosed(origin, end)) {
            var state = p.equals(left)
                    ? chest.setValue(ChestBlock.TYPE, ChestType.LEFT)
                    : p.equals(right)
                            ? chest.setValue(ChestBlock.TYPE, ChestType.RIGHT)
                            : Blocks.AIR.defaultBlockState();
            var image = new BlockImage(state, state.hasBlockEntity() ? new CompoundTag() : null, Biomes.PLAINS);
            var target = new BlockImage(state, p.equals(left) && nbt ? changed : image.data(), Biomes.DESERT);
            edits.add(new Edit(p, new ObservedBlock(image, 1), target));
        }
        return edits;
    }

    @Test
    void aStaleBiomeOnlyHalfRejectsBothCellsOnlyWhenThePartnerChangesInventory() {
        for (boolean mixed : List.of(true, false)) {
            var cells = chestCells(true, mixed);
            var first = new BlockPos(16, 64, 0);
            var batch = new LinkedHashMap<BlockPos, Edit>();
            cells.reversed().forEach(e -> batch.put(e.pos(), e));
            var skipped = new LinkedHashMap<BlockPos, String>();
            skipped.put(first.east(), NativeBatch.CHANGED_SINCE_READ);
            NativeBatch.propagateConflicts(batch, skipped);
            assertEquals(mixed ? 128 : 64, skipped.size());
            assertEquals(mixed, skipped.containsKey(first.west()));
            var ordered = new ArrayList<Edit>();
            ordered.addAll(cells.stream().filter(e -> e.pos().getX() >= 16).toList());
            var remote = new BlockPos(32, 64, 0);
            ordered.addAll(biomeCell(remote, remote, Biomes.PLAINS, Biomes.DESERT, 1));
            ordered.addAll(cells.stream().filter(e -> e.pos().getX() < 16).toList());
            var action = BuildAction.restoration(UUID.randomUUID(), owner, "Player", "Restore", 256, ordered);
            action.persist();
            try {
                action.start(0);
                var order = positions(action.edits());
                assertEquals(mixed, order.indexOf(first.west()) < order.indexOf(remote));
            } finally {
                action.stop("End grouping test");
                action.releaseStorage();
            }
        }
    }

    @Test
    void cuttingTheInventoryHalfCannotReleaseItsPartnersBiomeCell() {
        var left = new BlockPos(15, 64, 0);
        var right = left.east();
        var door = Blocks.OAK_DOOR.defaultBlockState();
        var unrelated = edit(25, 64, door);
        var upper = edit(25, 65, door.setValue(DoorBlock.HALF, DoubleBlockHalf.UPPER));
        for (boolean mixed : List.of(true, false)) {
            try (var storage = new HistoryStorage()) {
                var history = new BuildHistory(owner, storage);
                var older = history.add(new BuildAction(UUID.randomUUID(), owner, "Agent", "Older", 1,
                        List.of(unrelated, upper), Map.of()));
                older.start(0);
                recordAndStop(older, older.edits(), Map.of(), 1);
                var cells = chestCells(true, mixed);
                var newer = history
                        .add(new BuildAction(UUID.randomUUID(), owner, "Agent", "Paint", 256, cells, Map.of()));
                newer.start(0);
                recordAndStop(newer, cells, Map.of(), 2);
                var protectedAreas = List.of(BlockBox.of(left));
                var expected = mixed ? older.id() : newer.id();
                assertEquals(expected, history.latest(false, null, protectedAreas));
                assertEquals(expected, history.latest(false, BlockBox.of(right, unrelated.pos().offset(0, 3, 3)),
                        List.of()));
                assertEquals(newer.id(), history.latest(false, null, List.of()));
                var undo = history.inverse(UUID.randomUUID(), newer.id(), false, null, "Player", protectedAreas);
                var group = new LinkedHashMap<BlockPos, Edit>();
                undo.edits().forEach(e -> group.put(e.pos(), e));
                var blocked = new LinkedHashMap<BlockPos, String>();
                for (var e : undo.edits()) {
                    if (!BlockLinks.complete(e, group)) {
                        blocked.put(e.pos(), NativeBatch.LINKED_BLOCK_CHANGED);
                    }
                }
                NativeBatch.propagateConflicts(group, blocked);
                group.keySet().removeAll(blocked.keySet());
                assertEquals(mixed ? 0 : 64, group.size());
                assertEquals(!mixed, group.containsKey(right));
            }
        }
    }

    @Test
    void splittingAMixedChestDispatchKeepsIndependentReceiptsInDesignOrder() {
        var cells = chestCells(true, true);
        var left = new BlockPos(15, 64, 0);
        var right = left.east();
        var observed = cells.reversed().stream().map(e -> new Change(e.pos(), e.before(),
                new ObservedBlock(e.target(), 2), e.pinned())).toList();
        var result = new Result(observed, Map.of());
        assertEquals(result, LinkedBatch.withCompanions(result, pos -> 0));
        for (boolean inventoryFirst : List.of(true, false)) {
            var design = UUID.randomUUID();
            try (var storage = new HistoryStorage()) {
                var history = new BuildHistory(owner, storage);
                var actions = new ArrayList<BuildAction>();
                for (boolean inventory : List.of(inventoryFirst, !inventoryFirst)) {
                    var edits = cells.stream().filter(e -> (e.pos().getX() < 16) == inventory).toList();
                    var action = history.add(new BuildAction(UUID.randomUUID(), owner, "Agent", "Cell", 256,
                            edits, Map.of()));
                    action.stage(design);
                    actions.add(action);
                }
                BuildAction.approveDesign(actions, 0);
                var report = LinkedBatch.withCompanions(result, pos -> (pos.getX() < 16) == inventoryFirst ? 0 : 1);
                for (var action : actions) {
                    var owned = action.targetsFrom(0);
                    var own = report.changes().stream().filter(c -> owned.contains(c.pos())).toList();
                    action.receiveLinked(action.edits(), CompletableFuture.completedFuture(new Result(own, Map.of())));
                    action.stop("Cell confirmed");
                    assertEquals(64, action.changes().size());
                }
                var crop = BlockBox.of(right, right.offset(3, 3, 3));
                assertThrows(IllegalStateException.class, () -> history.latest(false, crop, List.of()));
                assertThrows(IllegalStateException.class,
                        () -> history.latest(false, null, List.of(BlockBox.of(left))));
                var last = actions.getLast();
                assertEquals(last.id(), history.latest(false, null, List.of()));
                var undo = history.inverse(UUID.randomUUID(), last.id(), false, null, "Player");
                BlockLinks.validate(List.of(undo));
                var guard = undo.edits().stream().filter(Edit::guard).findFirst().orElseThrow();
                assertEquals(inventoryFirst ? left : right, guard.pos());
                assertEquals(2, guard.before().revision());
                undo.start(0);
                var writes = undo.edits().stream().filter(e -> !e.guard()).map(e -> new Change(e.pos(), e.before(),
                        new ObservedBlock(e.target(), 3), e.pinned(), e.pos().equals(inventoryFirst ? right : left)
                                ? guard.before()
                                : null))
                        .toList();
                undo.receiveLinked(undo.edits(), CompletableFuture.completedFuture(new Result(writes, Map.of())));
                undo.stop("Second cell restored");
                var prior = history.inverse(UUID.randomUUID(), actions.getFirst().id(), false, null, "Player");
                BlockLinks.validate(List.of(prior));
                var restored = prior.edits().stream().filter(Edit::guard).findFirst().orElseThrow();
                assertEquals(inventoryFirst ? right : left, restored.pos());
                assertEquals(3, restored.before().revision());
            }
        }
    }

    @Test
    void restoringAPaintedChestHalfAdvancesTheInventoryUndosReadOnlyGuard() {
        var left = new BlockPos(15, 64, 0);
        var right = left.east();
        var cells = chestCells(true, true);
        var l = cells.stream().filter(e -> e.pos().equals(left)).findFirst().orElseThrow();
        var r = cells.stream().filter(e -> e.pos().equals(right)).findFirst().orElseThrow();
        var inventory = new Edit(left, l.before(), l.target().withBiome(Biomes.PLAINS));
        var guard = new Edit(right, r.before(), r.before().image());
        try (var storage = new HistoryStorage()) {
            var history = new BuildHistory(owner, storage);
            var first = history.add(new BuildAction(UUID.randomUUID(), owner, "Agent", "Chest", 2,
                    List.of(inventory, guard), Map.of()));
            first.start(0);
            var change = new Change(left, l.before(), new ObservedBlock(inventory.target(), 2), null, r.before());
            first.receiveLinked(first.edits(),
                    CompletableFuture.completedFuture(new Result(List.of(change), Map.of())));
            first.stop("Chest updated");
            var paint = cells.stream().filter(e -> e.pos().getX() >= 16).toList();
            var next = history.add(new BuildAction(UUID.randomUUID(), owner, "Agent", "Paint", 256, paint, Map.of()));
            next.start(0);
            recordAndStop(next, paint, Map.of(), 3);
            var undo = history.inverse(UUID.randomUUID(), next.id(), false, null, "Player");
            undo.start(0);
            recordAndStop(undo, undo.edits(), Map.of(), 4);
            var earlier = history.inverse(UUID.randomUUID(), first.id(), false, null, "Player");
            var companion = earlier.edits().getLast();
            assertTrue(companion.guard());
            assertEquals(right, companion.pos());
            assertEquals(new ObservedBlock(r.before().image(), 4), companion.before());
        }
    }

    @Test
    void restoringTheChangedDoorHalfReleasesItsPreviouslySkippedPartner() {
        var origin = new BlockPos(0, 64, 0);
        var low = origin.above(3);
        var high = low.above();
        var air = new ObservedBlock(BlockImage.of(Blocks.AIR.defaultBlockState()).withBiome(Biomes.PLAINS), 1);
        var door = Blocks.OAK_DOOR.defaultBlockState();
        var pair = List.of(new Edit(low, air, BlockImage.of(door).withBiome(Biomes.PLAINS)),
                new Edit(high, air, BlockImage.of(door.setValue(DoorBlock.HALF, DoubleBlockHalf.UPPER))
                        .withBiome(Biomes.PLAINS)));
        try (var storage = new HistoryStorage()) {
            var history = new BuildHistory(owner, storage);
            var first = history.add(new BuildAction(UUID.randomUUID(), owner, "Agent", "Door", 2, pair, Map.of()));
            first.start(0);
            recordAndStop(first, pair, Map.of(), 2);
            var paint = biomeCell(origin, low, Biomes.PLAINS, Biomes.FOREST, 2);
            var next = history.add(new BuildAction(UUID.randomUUID(), owner, "Agent", "Paint", 256, paint, Map.of()));
            next.start(0);
            recordAndStop(next, paint, Map.of(), 3);
            var failed = history.inverse(UUID.randomUUID(), first.id(), false, null, "Player");
            failed.start(0);
            recordAndStop(failed, List.of(), Map.of(low, NativeBatch.CHANGED_SINCE_READ,
                    high, NativeBatch.LINKED_BLOCK_CHANGED), 4);
            var box = BlockBox.of(low, high);
            assertThrows(IllegalStateException.class, () -> history.latest(false, box, List.of()));
            var undo = history.inverse(UUID.randomUUID(), next.id(), false, null, "Player");
            undo.start(0);
            recordAndStop(undo, undo.edits(), Map.of(), 5);
            assertEquals(first.id(), history.latest(false, box, List.of()));
        }
    }

    @Test
    void aSatisfiedPaintCanStillGuardAnInventoryEditInADifferentAction() {
        var cells = chestCells(true, true);
        var left = new BlockPos(15, 64, 0);
        var changes = new LinkedHashMap<BlockPos, ObservedBlock>();
        cells.forEach(e -> changes.put(e.pos(), new ObservedBlock(e.before().image().withBiome(Biomes.DESERT), 2)));
        for (boolean paged : List.of(false, true)) {
            var inventory = new BuildAction(UUID.randomUUID(), owner, "Agent", "Chest", 256,
                    cells.stream().filter(e -> e.pos().getX() < 16).toList(), Map.of());
            var paint = new BuildAction(UUID.randomUUID(), owner, "Agent", "Paint", 256,
                    cells.stream().filter(e -> e.pos().getX() >= 16).toList(), Map.of());
            var actions = List.of(paint, inventory);
            try {
                if (paged) {
                    actions.forEach(BuildAction::persist);
                }
                BuildAction.rebase(actions, changes);
                BlockLinks.validate(actions);
                assertEquals(List.of(left), positions(inventory.edits()));
                assertEquals(List.of(left.east()), positions(paint.edits()));
                assertTrue(paint.edits().getFirst().guard());
                assertEquals(changes.get(left.east()), paint.edits().getFirst().before());
            } finally {
                actions.forEach(BuildAction::releaseStorage);
            }
        }
    }

    @Test
    void redoReversesTheEntireObservedBiomeWriteEvenWhenTheInventoryWasRejected() {
        var left = new BlockPos(15, 64, 0);
        var edits = chestCells(true, true);
        try (var storage = new HistoryStorage()) {
            var history = new BuildHistory(owner, storage);
            var id = UUID.randomUUID();
            var action = history.add(new BuildAction(id, owner, "Agent", "Cell", 256, edits, Map.of()));
            action.start(0);
            recordAndStop(action, edits, Map.of(), 2);
            var undo = history.inverse(UUID.randomUUID(), id, false, null, "Player");
            undo.start(0);
            var observed = undo.edits().stream().map(e -> e.pos().equals(left)
                    ? new Edit(left, e.before(), e.before().image().withBiome(Biomes.PLAINS))
                    : e).toList();
            recordAndStop(undo, observed, Map.of(left, "readback differs"), 3);
            assertEquals("readback differs", undo.skipped().get(left));
            assertEquals(id, history.latest(true, null, List.of()));
            var redo = history.inverse(UUID.randomUUID(), id, true, null, "Player");
            assertEquals(128, redo.edits().size());
            assertTrue(redo.edits().stream().allMatch(Edit::onlyBiome));
            BlockLinks.validate(List.of(redo));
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
