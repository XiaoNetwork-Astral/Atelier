package me.bluefunny.atelier.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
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
import net.minecraft.world.level.block.BarrelBlock;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;

import me.bluefunny.atelier.edit.BlockImage;
import me.bluefunny.atelier.edit.BlockLinks;
import me.bluefunny.atelier.edit.BuildAction;
import me.bluefunny.atelier.edit.BuildHistory;
import me.bluefunny.atelier.edit.BuildPlan;
import me.bluefunny.atelier.edit.EditPages;
import me.bluefunny.atelier.edit.NativeBatch.Change;
import me.bluefunny.atelier.edit.NativeBatch.Edit;
import me.bluefunny.atelier.edit.ObservedBlock;
import me.bluefunny.atelier.edit.SectionCells;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.server.AtelierPermission.Decision;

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
        return assembly(false);
    }

    private DraftAssembly assembly(boolean paged) {
        var data = new JsonObject();
        data.add("layers", new JsonArray());
        var marks = SiteMarks.CODEC.parse(JsonOps.INSTANCE, data).getOrThrow();
        var proposal = marks.new Proposal(new SiteMarks.Scope(owner, "project"));
        return new DraftAssembly(paged, null, proposal, List.of());
    }

    private static Edit edit(int x) {
        var before = new ObservedBlock(BlockImage.of(Blocks.AIR.defaultBlockState()), x);
        return new Edit(new BlockPos(x, 64, 0), before, BlockImage.of(Blocks.STONE.defaultBlockState()));
    }

    @Test
    void fullyReplacedEditsDoNotContributeStaleObservationsToApproval() {
        var reference = new BlockPos(9, 64, 0);
        var first = Map.of(reference, new ObservedBlock(BlockImage.of(Blocks.AIR.defaultBlockState()), 1));
        var latest = Map.of(reference, new ObservedBlock(BlockImage.of(Blocks.IRON_BLOCK.defaultBlockState()), 2));
        var original = preview(List.of(edit(7)), first);
        var replacement = preview(List.of(edit(8)), latest);
        var actions = List.of(original, replacement);
        assertThrows(IllegalStateException.class, () -> BuildAction.approveDesign(actions, 1));
        assertTrue(original.staged() && replacement.staged());

        original.restoreDraft(List.of());
        assertEquals(latest, BuildAction.approveDesign(actions, 2));
        assertEquals(Set.of(reference), original.referencePositions());
    }

    private BuildAction preview(List<Edit> edits) {
        return preview(edits, Map.of());
    }

    private BuildAction preview(List<Edit> edits, Map<BlockPos, ObservedBlock> references) {
        var action = new BuildAction(UUID.randomUUID(), owner, "MCP@" + design, "draft", 1, edits, references);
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
        var plan = new RewindPlan();
        if (exchange) {
            var replace = new ArrayList<Change>();
            var restore = new ArrayList<Change>();
            for (var pos : List.of(lower, upper)) {
                var state = pos.equals(lower) ? door : top;
                var changed = Blocks.SPRUCE_DOOR.defaultBlockState().setValue(DoorBlock.HALF,
                        state.getValue(DoorBlock.HALF));
                var oak = BlockImage.of(state).withBiome(Biomes.PLAINS);
                var spruce = new ObservedBlock(BlockImage.of(changed).withBiome(Biomes.PLAINS), 2);
                replace.add(new Change(pos, new ObservedBlock(oak, 1), spruce, null));
                restore.add(new Change(pos, spruce, new ObservedBlock(oak, 3), null));
            }
            plan.add(UUID.randomUUID(), replace, 0);
            plan.add(UUID.randomUUID(), restore, 0);
        }
        var log = new ArrayList<Change>();
        var repaint = new ArrayList<Change>();
        var end = exchange ? lower : upper.above(3);
        for (var pos : BlockPos.betweenClosed(lower.below(3), end.offset(3, 0, 3))) {
            var image = BlockImage.of(pos.equals(lower) ? door : pos.equals(upper) ? top : air);
            var before = new ObservedBlock(image.withBiome(Biomes.PLAINS), 3);
            var after = new ObservedBlock(image.withBiome(Biomes.FOREST), 4);
            log.add(new Change(pos.immutable(), before, after, null));
            if (pos.getY() >= upper.getY()) {
                repaint.add(new Change(pos.immutable(), after, new ObservedBlock(before.image(), 5), null));
            }
        }
        if (lower.getY() >> 4 != upper.getY() >> 4) {
            padForPaging(log);
        }
        plan.add(design, log, 0);
        plan.add(UUID.randomUUID(), repaint, 0);
        var slices = new WorkSlices();
        var pending = plan.prepare(slices, () -> false);
        while (!slices.idle()) {
            slices.advance();
        }
        var projection = pending.join();
        var inverse = preview(projection.edits());
        try {
            assertEquals(64, projection.writes());
            assertTrue(plan.conflicts.isEmpty());
            assertEquals(64, inverse.edits().size());
            assertTrue(inverse.edits().stream().allMatch(e -> e.onlyBiome() && e.pos().getY() < upper.getY()
                    && e.target().biome() == Biomes.PLAINS));
            BlockLinks.validate(List.of(inverse));
        } finally {
            projection.closeWitnesses();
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
        plan.add(design, log, 0);
        var slices = new WorkSlices();
        var pending = plan.prepare(slices, () -> false);
        while (!slices.idle()) {
            slices.advance();
        }
        var projection = pending.join();
        var inverse = preview(projection.edits());
        try {
            assertEquals(64, projection.writes());
            assertTrue(plan.conflicts.isEmpty());
            assertEquals(65, inverse.edits().size());
            var guard = inverse.pages().find(left.east());
            assertEquals(right, guard.before());
            assertEquals(right.image(), guard.target());
            assertEquals(old, inverse.pages().find(left).target());
            BlockLinks.validate(List.of(inverse));
        } finally {
            projection.closeWitnesses();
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
        plan.add(design, log, 0);
        var restored = plan.prepare(null, () -> false).join().edits();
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
    void companionObservationCanBeReplacedWithoutReplacingTheOppositeInventory() {
        var left = new BlockPos(15, 64, 0);
        var right = left.east();
        var chest = Blocks.CHEST.defaultBlockState().setValue(ChestBlock.FACING, Direction.NORTH);
        var west = new BlockImage(chest.setValue(ChestBlock.TYPE, ChestType.LEFT), new CompoundTag());
        var east = new BlockImage(chest.setValue(ChestBlock.TYPE, ChestType.RIGHT), new CompoundTag());
        var westBefore = new ObservedBlock(west, 1);
        var eastBefore = new ObservedBlock(east, 2);
        var westData = new CompoundTag();
        westData.putLong("LootTableSeed", 3L);
        var eastData = new CompoundTag();
        eastData.putLong("LootTableSeed", 4L);
        var leftEdit = new Edit(left, westBefore, new BlockImage(west.state(), westData));
        var rightEdit = new Edit(right, eastBefore, new BlockImage(east.state(), eastData));

        for (boolean paged : List.of(false, true)) {
            var originalEdits = List.of(leftEdit, new Edit(right, eastBefore, east));
            var original = history.add(new BuildAction(UUID.randomUUID(), owner, "MCP@" + design, "patch", 1,
                    paged ? EditPages.store(originalEdits) : originalEdits, Map.of()));
            original.stage(design);
            var dataTargets = new SectionCells();
            dataTargets.add(left);
            original.requireNbt(player -> Decision.ALLOWED, dataTargets);
            var finalAction = preview(List.of(rightEdit));
            try (var draft = assembly()) {
                var before = new DraftProjection();
                before.include(original);
                assertEquals(Map.of(left, west.state()), before);
                assertEquals(leftEdit, before.find(left));
                assertTrue(before.requiresNbt(left));
                assertNull(before.find(right));
                assertFalse(before.requiresNbt(right));

                draft.replaced.add(right);
                draft.revise(original);
                while (draft.advance(finalAction.edits())) {
                    assertEquals(originalEdits, original.edits());
                }
                assertEquals(List.of(original), draft.install(history, finalAction));
                BlockLinks.validate(List.of(original, finalAction));

                var after = new DraftProjection();
                after.include(original);
                after.include(finalAction);
                assertEquals(2, after.size());
                assertEquals(leftEdit, after.find(left));
                assertEquals(rightEdit, after.find(right));
                assertEquals(List.of(leftEdit), original.edits());
                assertEquals(List.of(rightEdit), finalAction.edits());
            } finally {
                original.releaseStorage();
                finalAction.releaseStorage();
            }
        }
    }

    private static List<Edit> chestPair(int x, long seed) {
        var left = new BlockPos(x, 64, 0);
        var chest = Blocks.CHEST.defaultBlockState().setValue(ChestBlock.FACING, Direction.NORTH);
        var west = new BlockImage(chest.setValue(ChestBlock.TYPE, ChestType.LEFT), new CompoundTag());
        var east = new BlockImage(chest.setValue(ChestBlock.TYPE, ChestType.RIGHT), new CompoundTag());
        var edited = new CompoundTag();
        edited.putLong("LootTableSeed", seed);
        return List.of(new Edit(left, new ObservedBlock(west, seed),
                new BlockImage(west.state(), edited)),
                new Edit(left.east(), new ObservedBlock(east, seed + 1), east));
    }

    @Test
    void editingOneInventoryDoesNotMakeOtherProjectedWritesNbtSources() {
        var patch = chestPair(15, 5).getFirst();
        var ordinary = edit(17);
        var barrel = Blocks.BARREL.defaultBlockState();
        var imported = new Edit(ordinary.pos().east(), ordinary.before(), new BlockImage(barrel, new CompoundTag()));
        for (boolean paged : List.of(false, true)) {
            var edits = List.of(patch, ordinary, imported);
            var action = preview(paged ? EditPages.store(edits) : edits);
            try {
                var dataTargets = new SectionCells();
                dataTargets.add(patch.pos());
                var nbtAccess = new AtomicReference<>(Decision.ALLOWED);
                action.requireNbt(player -> nbtAccess.get(), dataTargets);
                var projected = new DraftProjection();
                projected.include(action);

                assertEquals(patch.target(), projected.find(patch.pos()).target());
                assertEquals(imported.target(), projected.find(imported.pos()).target());
                assertEquals(ordinary.target(), projected.find(ordinary.pos()).target());
                assertTrue(projected.requiresNbt(patch.pos()));
                assertFalse(projected.requiresNbt(imported.pos()));
                assertFalse(projected.requiresNbt(ordinary.pos()));

                var retainedImport = new SectionCells();
                retainedImport.add(imported.pos());
                assertEquals(Decision.ALLOWED, projected.inheritedDataDecision(null, retainedImport));
                assertEquals(Decision.ALLOWED, projected.inheritedDataDecision(null, dataTargets));
                nbtAccess.set(Decision.UNAVAILABLE);
                assertEquals(Decision.UNAVAILABLE, projected.inheritedDataDecision(null, dataTargets));
                nbtAccess.set(Decision.DENIED);
                assertEquals(Decision.DENIED, projected.inheritedDataDecision(null, dataTargets));
                assertEquals(Decision.ALLOWED, projected.inheritedDataDecision(null, retainedImport));
                assertEquals(imported.target(), projected.find(imported.pos()).target());
                assertEquals(edits, action.edits());
            } finally {
                action.releaseStorage();
            }
        }
    }

    @Test
    void rotatingVerifiedContentsRetainsReadAuthorityUntilTheDataWriteIsReplaced() {
        var kept = new BlockPos(15, 64, 0);
        var shadowed = kept.east();
        var state = Blocks.BARREL.defaultBlockState().setValue(BarrelBlock.FACING, Direction.NORTH);
        var before = new ObservedBlock(new BlockImage(state, new CompoundTag(), Biomes.PLAINS), 1);
        var data = new CompoundTag();
        data.putLong("LootTableSeed", 7L);
        var originalImage = new BlockImage(state, data);
        var rotated = new BlockImage(state.setValue(BarrelBlock.FACING, Direction.EAST), data);
        var stone = BlockImage.of(Blocks.STONE.defaultBlockState());
        var painted = new Edit(shadowed, before, stone.withBiome(Biomes.FOREST));
        var originalEdits = List.of(new Edit(kept, before, originalImage),
                new Edit(shadowed, before, originalImage.withBiome(Biomes.FOREST)));
        var continuedEdits = List.of(new Edit(kept, before, rotated), painted);

        for (boolean paged : List.of(false, true)) {
            var original = history.add(preview(paged ? EditPages.store(originalEdits) : originalEdits));
            var continued = preview(paged ? EditPages.store(continuedEdits) : continuedEdits);
            var replacement = preview(List.of(new Edit(kept, before, stone)));
            try {
                var readTargets = new SectionCells();
                readTargets.addAll(List.of(kept, shadowed));
                original.requireNbtRead(readTargets);
                var carriedData = new SectionCells();
                carriedData.add(kept);
                try (var draft = assembly()) {
                    draft.replaced.addAll(readTargets);
                    draft.revise(original);
                    while (draft.advance(continued.edits())) {
                        // Prepare the revision before carrying its surviving source permissions.
                    }

                    draft.inherit(continued, readTargets, carriedData);
                    assertFalse(continued.requiresNbt());
                    assertTrue(continued.requiresNbtRead(kept));
                    assertFalse(continued.requiresNbtRead(shadowed));
                    var denied = assertThrows(IllegalStateException.class, () -> continued.checkInstruments(null));
                    assertEquals("Block entity read permission revoked", denied.getMessage());
                    draft.install(history, continued);
                }

                var projection = new DraftProjection();
                projection.include(continued);
                assertTrue(projection.protectedContents(kept));
                assertEquals(Decision.DENIED, projection.inheritedDataDecision(null, carriedData));

                try (var draft = assembly()) {
                    draft.replaced.add(kept);
                    draft.revise(continued);
                    while (draft.advance(replacement.edits())) {
                        // The blind replacement carries neither of the original data reads.
                    }

                    draft.inherit(replacement, draft.replaced, new SectionCells());
                    draft.install(history, replacement);
                    assertEquals(List.of(painted), continued.edits());
                    assertFalse(continued.requiresNbtRead(kept));
                    assertFalse(replacement.requiresNbtRead(kept));
                    continued.checkInstruments(null);
                    replacement.checkInstruments(null);
                }
            } finally {
                original.releaseStorage();
                continued.releaseStorage();
                replacement.releaseStorage();
            }
        }
    }

    private static BuildPlan patchPlan(BlockPos pos) {
        var args = JsonParser.parseString("""
                {"nbt":{"set":[{"path":["Items"],"value":"[{Slot:0b,id:'minecraft:stone',count:3}]"}]}}
                """).getAsJsonObject();
        args.add("at", Values.point(pos));
        return BuildPlan.patchExisting(args);
    }

    @Test
    void logicalReplacementsExcludeGuardsButPhysicalRevisionsKeepThem() {
        var pair = chestPair(15, 1);
        var write = pair.getFirst();
        var guard = pair.getLast();
        for (boolean paged : List.of(false, true)) {
            try (var draft = assembly(paged)) {
                var left = patchPlan(write.pos());
                var right = patchPlan(guard.pos());
                draft.append(left, new BuildPlan.Draft(List.of(write), Map.of(), Map.of(), (p, s) -> false), null);
                draft.append(right, new BuildPlan.Draft(List.of(guard), Map.of(), Map.of(), (p, s) -> false), null);
                var result = draft.finish(right);
                assertEquals(List.of(write, guard), result.edits());
                assertEquals(Set.of(write.pos(), guard.pos()), draft.replaced);
                assertEquals(Set.of(write.pos()), draft.logicalReplacements());
                assertTrue(result.dependencies().isEmpty());
                if (result.edits() instanceof EditPages pages) {
                    var retained = new SectionCells();
                    retained.add(guard.pos());
                    pages.addWrites(retained);
                    assertEquals(Set.of(write.pos(), guard.pos()), retained);

                    var newTargets = new SectionCells();
                    pages.addWrites(newTargets);
                    assertEquals(Set.of(write.pos()), newTargets);
                }
            }
        }
    }

    @Test
    void aVerificationRangeUsesOnlyItsApprovedCompanionAcrossPagedDispatchTails() {
        var first = chestPair(15, 1);
        var second = chestPair(31, 3);
        var later = chestPair(15, 5);
        var firstWrite = preview(EditPages.store(List.of(first.getFirst())));
        var secondWrite = preview(EditPages.store(List.of(second.getFirst())));
        var guards = preview(EditPages.store(List.of(first.getLast(), second.getLast(), edit(47))));
        var independent = preview(EditPages.store(later));
        var all = List.of(firstWrite, secondWrite, guards, independent);
        try {
            var original = UUID.randomUUID();
            var newer = UUID.randomUUID();
            var firstApproval = List.of(firstWrite, secondWrite, guards);
            BuildAction.approveDesign(firstApproval, 0);
            BuildAction.approveDesign(List.of(independent), 0);

            var index = new EditScan.CompanionIndex(all, action -> firstApproval.contains(action) ? original : newer);
            assertEquals(List.of(new EditScan.Companion(first.getFirst().pos(), first.getLast())),
                    index.find(firstWrite, firstWrite.edits()));
            assertEquals(List.of(new EditScan.Companion(second.getFirst().pos(), second.getLast())),
                    index.find(secondWrite, secondWrite.edits()));
            assertTrue(index.find(guards, guards.edits()).isEmpty());
            assertEquals(List.of(new EditScan.Companion(later.getFirst().pos(), later.getLast())),
                    index.find(independent, independent.edits()));

            var missingApproval = new EditScan.CompanionIndex(all, action -> null);
            assertTrue(missingApproval.find(firstWrite, firstWrite.edits()).isEmpty());
        } finally {
            all.forEach(BuildAction::releaseStorage);
        }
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
