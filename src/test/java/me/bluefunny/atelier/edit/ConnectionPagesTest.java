package me.bluefunny.atelier.edit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;

import me.bluefunny.atelier.axiom.AxiomCanvas;
import me.bluefunny.atelier.edit.NativeBatch.Edit;

final class ConnectionPagesTest {
    @BeforeAll
    static void initializeBlocks() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    // Bootstrap alone does not load fence tags. Iron bars use the native block type for this connection.
    private static Edit bars(BlockPos pos) {
        var before = new ObservedBlock(BlockImage.of(Blocks.AIR.defaultBlockState()), pos.getY());
        return new Edit(pos, before, BlockImage.of(Blocks.IRON_BARS.defaultBlockState()), null, Set.of());
    }

    @Test
    void upperSectionsResolveFirstAndPatchesKeepPriorActionsSeparate() {
        var low = new BlockPos(4, 48, 5);
        var high = low.above(32);
        var previous = Map.of(low.west(), bars(low.west()), high.west(), bars(high.west()));
        var cells = new SectionCells();
        var observed = new SectionCells();
        var order = new ArrayList<Integer>();
        var unchanged = bars(low.above(16));
        try (var plan = new Connections.Plan(null, p -> previous.containsKey(p) || cells.contains(p),
                previous::get, (p, state) -> previous.get(p), null);
                var original = EditPages.store(List.of(bars(low), bars(high), unchanged));
                var revision = original.new Revision()) {
            for (var pos : List.of(low, high)) {
                cells.add(pos);
                plan.collect(List.of(bars(pos)), Set.of(pos), cells);
            }
            while (plan.pending()) {
                plan.window();
                plan.resolve(revision::find, cells, Set.of(), observed::add, (id, changes) -> {
                    order.add(SectionPos.of(id).y());
                    revision.apply(id, changes);
                });
            }
            assertEquals(List.of(5, 3), order);
            assertEquals(previous.keySet(), plan.updates().positions());
            assertEquals(previous.keySet(), observed);
            assertTrue(plan.updates().find(low.west()).target().state().getValue(BlockStateProperties.EAST));
            assertFalse(previous.get(low.west()).target().state().getValue(BlockStateProperties.EAST));
            while (revision.copyNext()) {
                // WorkSlices advances one source section per call.
            }
            try (var resolved = revision.finish()) {
                assertEquals(3, resolved.size());
                assertEquals(unchanged, resolved.find(unchanged.pos()));
                for (var pos : List.of(low, high)) {
                    assertTrue(resolved.find(pos).target().state().getValue(BlockStateProperties.WEST));
                    assertFalse(original.find(pos).target().state().getValue(BlockStateProperties.WEST));
                    assertEquals(original.find(pos).before(), resolved.find(pos).before());
                }
            }
        }
    }

    @Test
    void readableNeighborOutsideTheAssignmentCannotChangeAnEarlierPreview() {
        var old = new BlockPos(4, 48, 5);
        var added = old.east();
        var previous = Map.of(old, bars(old));
        var cells = new SectionCells();
        var observed = new SectionCells();
        cells.add(added);
        try (var plan = new Connections.Plan(null, p -> previous.containsKey(p) || cells.contains(p),
                previous::get, (p, state) -> null, null);
                var original = EditPages.store(List.of(bars(added)));
                var revision = original.new Revision()) {
            plan.collect(original, cells, Set.of());
            var failure = assertThrows(IllegalStateException.class, () -> {
                while (plan.pending()) {
                    plan.window();
                    plan.resolve(revision::find, cells, Set.of(), observed::add, revision::apply);
                }
            });
            assertTrue(failure.getMessage().contains(old.toShortString()));
            assertTrue(observed.isEmpty());
            assertTrue(plan.updates().positions().isEmpty());
            assertFalse(previous.get(old).target().state().getValue(BlockStateProperties.EAST));
            assertFalse(original.find(added).target().state().getValue(BlockStateProperties.WEST));
        }
    }

    @Test
    void aLaterPageExclusionPreventsReconnectingAnEarlierPreview() {
        var old = new BlockPos(4, 48, 5);
        var next = old.east();
        var previous = Map.of(old, bars(old));
        var replaced = new SectionCells();
        replaced.add(next);
        var observed = new SectionCells();
        try (var plan = new Connections.Plan(null, p -> previous.containsKey(p) || replaced.contains(p),
                previous::get, (p, state) -> previous.get(p), null);
                var original = EditPages.store(List.of(bars(next)));
                var revision = original.new Revision()) {
            plan.collect(original, replaced, Set.of());
            var excluded = new HistoryExceptions.Builder();
            excluded.append(Map.of(old, "filtered by only"));
            var blocked = excluded.finish().keySet();
            var failure = assertThrows(IllegalStateException.class, () -> {
                while (plan.pending()) {
                    plan.window();
                    plan.resolve(revision::find, replaced, blocked, observed::add, revision::apply);
                }
            });
            assertTrue(failure.getMessage().contains(old.toShortString()));
            assertTrue(observed.isEmpty());
            assertTrue(plan.updates().positions().isEmpty());
            assertFalse(previous.get(old).target().state().getValue(BlockStateProperties.EAST));
        }
    }

    private static BuildPlan shapeWorkspace(BlockPos pos, JsonElement only) {
        var args = new JsonObject();
        args.addProperty("op", "shape");
        var config = new JsonObject();
        config.add("only", only);
        args.add("config", config);
        return submittedShape(pos, args);
    }

    private static BuildPlan submittedShape(BlockPos pos, JsonObject args) {
        var workspace = new BuildPlan.Workspace(null, args);
        var page = BlockBox.of(pos);
        workspace.append(page, AxiomCanvas.encode(page, Map.of(pos, Blocks.IRON_BARS.defaultBlockState())));
        return workspace.finish();
    }

    @Test
    void fusionKeepsCollisionTerrainAndIntersectsTheExplicitDestination() {
        var pos = new BlockPos(4, 48, 5);
        var args = JsonParser.parseString("""
                {"op":"shape","taskSymmetry":true,"config":{"metaballRange":2}}
                """).getAsJsonObject();
        var fusion = submittedShape(pos, args);
        assertFalse(fusion.allowsNeighbor(null, pos, Blocks.STONE.defaultBlockState()));
        assertFalse(fusion.allowsNeighbor(null, pos, Blocks.OAK_SLAB.defaultBlockState()));
        assertTrue(fusion.allowsNeighbor(null, pos, Blocks.WATER.defaultBlockState()));
        var config = args.getAsJsonObject("config");
        config.addProperty("only", "air");
        var air = submittedShape(pos, args);
        assertFalse(air.allowsNeighbor(null, pos, Blocks.WATER.defaultBlockState()));
        assertTrue(air.allowsNeighbor(null, pos, Blocks.CAVE_AIR.defaultBlockState()));
        config.addProperty("only", "all");
        assertFalse(submittedShape(pos, args).allowsNeighbor(null, pos, Blocks.STONE.defaultBlockState()));
        config.addProperty("metaballRange", 0);
        assertTrue(submittedShape(pos, args).allowsNeighbor(null, pos, Blocks.STONE.defaultBlockState()));
        config.addProperty("metaballRange", 1);
        assertThrows(IllegalArgumentException.class, () -> new BuildPlan.Workspace(null, args));
    }

    @Test
    void shapeWorkspaceCombinesPresetMatchesForConnectionCandidates() {
        var pos = new BlockPos(4, 48, 5);
        var plan = shapeWorkspace(pos, JsonParser.parseString("[\"air\",\"solid\"]"));
        var dry = Blocks.IRON_BARS.defaultBlockState();
        var wet = dry.setValue(BlockStateProperties.WATERLOGGED, true);
        assertTrue(plan.allowsNeighbor(null, pos.west(), dry));
        assertFalse(plan.allowsNeighbor(null, pos.west(), wet));
        assertTrue(plan.allowsNeighbor(null, pos.west(), Blocks.CAVE_AIR.defaultBlockState()));
    }

    @Test
    void shapeWorkspaceCannotReconnectProjectedBarsJustBecauseTheLiveCellIsAir() {
        var old = new BlockPos(4, 48, 5);
        var next = old.east();
        var previous = Map.of(old, bars(old));
        var replaced = new SectionCells();
        replaced.add(next);
        var observed = new SectionCells();
        var workspace = shapeWorkspace(next, JsonParser.parseString("\"air\""));
        try (var plan = new Connections.Plan(null, p -> previous.containsKey(p) || replaced.contains(p),
                previous::get, (p, state) -> workspace.allowsNeighbor(null, p, state) ? previous.get(p) : null, null);
                var original = EditPages.store(List.of(bars(next)));
                var revision = original.new Revision()) {
            plan.collect(original, replaced, Set.of());
            var failure = assertThrows(IllegalStateException.class, () -> {
                while (plan.pending()) {
                    plan.window();
                    plan.resolve(revision::find, replaced, Set.of(), observed::add, revision::apply);
                }
            });
            assertTrue(failure.getMessage().contains(old.toShortString()));
            assertTrue(observed.isEmpty());
            assertTrue(plan.updates().positions().isEmpty());
        }
    }

    @Test
    void copyingAnUntouchedPagePreservesItsPaletteAfterAnEarlierMaterialChange() {
        var edited = new BlockPos(-16, 64, 0);
        var first = new BlockPos(0, 64, 0);
        var second = first.east();
        var stone = new Edit(first, bars(first).before(), BlockImage.of(Blocks.STONE.defaultBlockState()));
        var glass = new Edit(second, bars(second).before(), BlockImage.of(Blocks.GLASS.defaultBlockState()));
        var changed = new Edit(edited, bars(edited).before(), BlockImage.of(Blocks.DIRT.defaultBlockState()));
        try (var original = EditPages.store(List.of(bars(edited), stone, glass));
                var revision = original.new Revision()) {
            revision.apply(SectionPos.asLong(edited), Map.of(edited, changed));
            assertTrue(revision.copyNext());
            assertFalse(revision.copyNext());
            try (var result = revision.finish()) {
                assertEquals(changed, result.find(edited));
                assertEquals(stone, result.find(first));
                assertEquals(glass, result.find(second));
                assertEquals(bars(edited), original.find(edited));
            }
        }
    }

    @Test
    void revisingOnlyTheBoundaryRetainsUnchangedPagesAndNewSections() {
        var origin = new BlockPos(-1, 66, 0);
        var next = origin.east();
        var extra = origin.west();
        try (var original = EditPages.store(List.of(bars(origin)));
                var unchanged = original.new Revision();
                var revision = original.new Revision()) {
            assertFalse(unchanged.copyNext());
            assertSame(original, unchanged.finish());
            revision.apply(SectionPos.asLong(origin), Map.of(extra, bars(extra)));
            revision.apply(SectionPos.asLong(next), Map.of(next, bars(next)));
            assertEquals(bars(extra), revision.find(extra));
            assertFalse(revision.copyNext());
            try (var result = revision.finish()) {
                assertEquals(3, result.size());
                assertEquals(bars(origin), result.find(origin));
                assertEquals(bars(next), result.find(next));
                assertEquals(bars(extra), result.find(extra));
            }
        }
    }
}
