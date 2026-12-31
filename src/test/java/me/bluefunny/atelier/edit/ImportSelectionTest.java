package me.bluefunny.atelier.edit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Blocks;

import me.bluefunny.atelier.edit.NativeBatch.Edit;
import me.bluefunny.atelier.geometry.ShapeMask;
import me.bluefunny.atelier.protocol.Values;

final class ImportSelectionTest {
    @BeforeAll
    static void initializeBlocks() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void readableConnectionInputsStayOutsideTheWriteSet() {
        var here = new BlockPos(15, 64, 0);
        var stone = Blocks.STONE.defaultBlockState();
        var input = Map.of(here, BlockImage.of(stone));
        var options = JsonParser.parseString("""
                {"tile":{"from":[14,64,0],"to":[16,64,2]},"depends":[[15,64,1]],
                 "select":[{"from":[15,64,0],"to":[17,64,2]}]}
                """).getAsJsonObject();
        var plan = BuildPlan.imported(input, options);
        assertTrue(plan.allowsNeighbor(null, here.east(), stone));
        assertFalse(plan.allowsNeighbor(null, here.west(), stone));
        assertFalse(plan.allowsNeighbor(null, here.east(2), stone));
        assertFalse(plan.allowsNeighbor(null, here.south(), stone));
    }

    @Test
    void approvedProtectionRetainsGeometryWithoutTurningAnExclusionIntoAConstraint() {
        var hidden = new BlockPos(19, 64, 7);
        var outsideFootprint = hidden.east();
        var filtered = hidden.south();
        var projectCell = hidden.north();
        var stone = BlockImage.of(Blocks.STONE.defaultBlockState());
        var options = new JsonObject();
        var protectedAreas = new JsonArray();
        protectedAreas.add(Values.box(BlockBox.of(hidden, outsideFootprint)));
        options.add("protect", protectedAreas);
        var plan = BuildPlan.imported(Map.of(hidden, stone, filtered, stone), options);
        var protections = new HashMap<>(Map.of("Keep support", BlockBox.of(projectCell)));
        var guard = plan.spatialProtection(protections);
        protections.clear();

        var before = new ObservedBlock(BlockImage.of(Blocks.AIR.defaultBlockState()), 1);
        var approved = new BuildAction(UUID.randomUUID(), UUID.randomUUID(), "Test", "Original", 1,
                List.of(new Edit(filtered.east(), before, stone)), Map.of());
        approved.recordPlan(new BuildPlan.Draft(List.of(), Map.of(), Map.of(filtered, "filtered by only"),
                (pos, image) -> false, guard), new JsonObject());
        var correction = new BuildAction(UUID.randomUUID(), approved.owner(), "Test", "Correction", 1,
                List.of(new Edit(filtered, before, stone)), Map.of());
        correction.applyProtections(List.of(approved));

        assertEquals(Map.of(filtered, "filtered by only"), approved.excluded());
        assertTrue(correction.protectedAt(hidden, before.image()));
        assertTrue(correction.protectedAt(outsideFootprint, before.image()));
        assertTrue(correction.protectedAt(projectCell, before.image()));
        assertFalse(correction.protectedAt(filtered, before.image()));
    }

    @Test
    void distinctReferencesBeyondTheFirstWindowDoNotRequireReadsForFilteredGeometry() {
        var source = new BlockPos(64 * 16, 64, 0);
        var args = referenceColumns(source);
        for (int repeated = 0; repeated < 65; repeated++) {
            args.getAsJsonArray("depends").add(Values.point(source));
        }
        var stone = BlockImage.of(Blocks.STONE.defaultBlockState());
        var plan = BuildPlan.imported(Map.of(source, stone), args);

        assertEquals(Set.of(source), plan.targets());
        assertFalse(plan.allowsNeighbor(null, source, stone.state()));
        assertTrue(plan.allowsNeighbor(null, source.east(), stone.state()));

        var kept = new BuildPlan.Draft(List.of(), Map.of(), Map.of(source, "filtered by only"), (pos, image) -> false);
        assertTrue(plan.surveyDependencies(null, () -> false, kept, (view, cells) -> {
            throw new AssertionError("Filtered geometry must not trigger a reference read");
        }).join());
    }

    @Test
    void finalWriteCannotBeItsOwnReferenceInALaterWindow() {
        var source = new BlockPos(64 * 16, 64, 0);
        var air = BlockImage.of(Blocks.AIR.defaultBlockState());
        var stone = BlockImage.of(Blocks.STONE.defaultBlockState());
        var plan = BuildPlan.imported(Map.of(source, stone), referenceColumns(source));
        var edit = new Edit(source, new ObservedBlock(air, 1), stone);
        try (var pages = EditPages.store(List.of(edit))) {
            for (var edits : List.<List<Edit>>of(List.of(edit), pages)) {
                var draft = new BuildPlan.Draft(edits, Map.of(), Map.of(), (pos, image) -> false);
                var error = assertThrows(IllegalArgumentException.class, () -> plan.checkDependencies(draft));
                assertTrue(error.getMessage().contains(source.toShortString()));
            }
        }
    }

    private static JsonObject referenceColumns(BlockPos last) {
        var points = new JsonArray();
        for (int column = 0; column <= 64; column++) {
            points.add(Values.point(last.west((64 - column) * 16)));
        }
        var args = new JsonObject();
        args.add("depends", points);
        return args;
    }

    @Test
    void finalWritesCannotFormACycleThroughAnotherPagesGroundSupport() {
        var a = new BlockPos(0, 64, 0);
        var b = a.east(64 * 16);
        var stone = BlockImage.of(Blocks.STONE.defaultBlockState());
        var dirt = BlockImage.of(Blocks.DIRT.defaultBlockState());
        var plan = BuildPlan.imported(Map.of(a, dirt, b, dirt), new JsonObject());
        var before = new ObservedBlock(stone, 1);
        var first = new Edit(a, before, dirt, new NativeBatch.Support(b, before));
        var second = new Edit(b, before, dirt, new NativeBatch.Support(a, before));

        try (var pages = EditPages.store(List.of(first, second))) {
            for (var edits : List.<List<Edit>>of(List.of(first, second), pages)) {
                var draft = new BuildPlan.Draft(edits, Map.of(), Map.of(), (pos, image) -> false);
                var error = assertThrows(IllegalArgumentException.class, () -> plan.checkDependencies(draft));
                assertTrue(error.getMessage().startsWith("Placement overlaps ground support"));
            }
        }
    }

    @Test
    void verifiedReplacementRetainsOnlyEffectiveLiveReadsWithoutAddingTrials() {
        var occupied = new BlockPos(15, 64, 0);
        var empty = occupied.east();
        var painted = empty.east();
        var withdrawn = painted.east();
        var stateOnly = withdrawn.east();
        var state = Blocks.BARREL.defaultBlockState();
        var current = new BlockImage(state, new CompoundTag(), Biomes.PLAINS);
        var data = new CompoundTag();
        data.putLong("LootTableSeed", 7L);
        var imported = new BlockImage(state, data);
        var existing = new ObservedBlock(current, 1);
        var air = new ObservedBlock(BlockImage.of(Blocks.AIR.defaultBlockState()), 2);
        var edits = List.of(
                new Edit(occupied, existing, imported),
                new Edit(empty, air, imported),
                new Edit(painted, existing, current.withBiome(Biomes.FOREST)),
                new Edit(stateOnly, existing, BlockImage.of(Blocks.STONE.defaultBlockState())));
        var contents = Map.of(occupied, imported, empty, imported, withdrawn, imported);
        var args = new JsonObject();
        args.addProperty("contents", true);

        for (boolean paged : List.of(false, true)) {
            var plan = BuildPlan.imported(contents, args);
            contents.forEach(plan.nbtBatch()::inheritVerified);
            plan.recordNbtRead(occupied);
            plan.recordNbtRead(painted);
            plan.recordNbtRead(withdrawn);
            plan.recordNbtRead(stateOnly);

            if (paged) {
                try (var pages = EditPages.store(edits)) {
                    plan.finishNbt(pages);
                }
            } else {
                plan.finishNbt(edits);
            }

            assertEquals(Set.of(occupied), plan.netNbtReadTargets());
            assertFalse(plan.requiresNbt());
            assertTrue(plan.samples().isEmpty());
        }
    }

    @Test
    void bothClipboardPathsFinishDeferredMasksEvenForOneBlock() {
        var here = new BlockPos(0, 64, 0);
        var stone = Blocks.STONE.defaultBlockState();
        var input = Map.of(here, BlockImage.of(stone));
        var nativeMask = new JsonObject();
        nativeMask.addProperty("shape", "native");
        nativeMask.add("mask", ShapeMask.encode(List.of(here)));
        var positions = JsonParser.parseString("""
                {"positions":[[0,64,0]]}
                """);
        var brush = JsonParser.parseString("""
                {"shape":"brush","brush":"cube","radius":1,"center":[0,64,0]}
                """);

        for (var mask : List.of(positions, brush, nativeMask)) {
            var masks = new JsonArray();
            masks.add(mask);
            var args = new JsonObject();
            args.add("protect", masks);
            args.add("select", masks);
            var stream = new BuildPlan.Import();
            stream.append(input);
            for (var plan : List.of(BuildPlan.imported(input, args), stream.finish(args))) {
                assertTrue(plan.paged());
                var targets = new HashSet<BlockPos>();
                while (plan.nextPage()) {
                    if (plan.hasPage()) {
                        assertFalse(plan.allowsNeighbor(null, here, stone));
                        assertFalse(plan.allowsNeighbor(null, here.above(3), stone));
                        targets.addAll(plan.targets());
                    }
                }
                assertEquals(input.keySet(), targets);
            }
        }
    }
}
