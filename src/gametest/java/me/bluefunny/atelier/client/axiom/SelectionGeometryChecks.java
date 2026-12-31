package me.bluefunny.atelier.client.axiom;

import static me.bluefunny.atelier.client.axiom.CanvasExamples.canvas;
import static me.bluefunny.atelier.client.axiom.CanvasExamples.changes;
import static me.bluefunny.atelier.client.axiom.CanvasExamples.config;
import static me.bluefunny.atelier.client.axiom.CanvasExamples.reject;
import static me.bluefunny.atelier.client.axiom.CanvasExamples.verify;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import com.google.gson.JsonObject;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;

import me.bluefunny.atelier.axiom.AxiomTool;
import me.bluefunny.atelier.protocol.Values;

final class SelectionGeometryChecks {
    private static final String LASSO_OUTLINE = """
            {direction:'south',points:[[0,0,0],[1,0,0],[1,1,0],[0,1,0]]}
            """;

    private SelectionGeometryChecks() {
    }

    static void run() {
        verify(SelectionGeometryChecks::smoothConcavity, SelectionGeometryChecks::smoothThresholds,
                SelectionGeometryChecks::unchangedSelections, SelectionGeometryChecks::transformSparseVolume,
                SelectionGeometryChecks::transformParity, SelectionGeometryChecks::shrink,
                SelectionGeometryChecks::workspaceEdges, SelectionGeometryChecks::invalidParameters,
                SelectionGeometryChecks::voidMembership, SelectionGeometryChecks::lassoUnknownBeforeHit,
                SelectionGeometryChecks::lassoUnknownBeyondHit, SelectionGeometryChecks::workLimit);
    }

    private static void smoothConcavity() {
        var c = canvas(p(-1, -1, -1), p(1, 1, 1), Map.of(p(1, 1, 1), Blocks.STONE.defaultBlockState()));
        var input = new HashSet<BlockPos>();
        addBox(input, -1, -1, -1, 1, 1, 1);
        input.remove(BlockPos.ZERO);
        var before = Set.copyOf(input);
        // At sigma 1 the center is about .625, a face .504, an edge .403, and a corner .321.
        members(cross(), SelectionGeometry.smooth(c, config("{}"), input));
        members(before, input);
        changes(c, Map.of());
    }

    private static void smoothThresholds() {
        var c = canvas(p(-1, -1, -1), p(1, 1, 1), Map.of());
        var point = Set.of(BlockPos.ZERO);
        // An impulse at sigma 1 contributes about .0635 at its center, .0385 at faces, and .0234 at edges.
        members(Set.of(), SelectionGeometry.smooth(c, config("{}"), point));
        members(cross(), SelectionGeometry.smooth(c, config("{\"threshold\":0.03}"), point));
        var support = new HashSet<BlockPos>();
        addBox(support, -1, -1, -1, 1, 1, 1);
        members(support, SelectionGeometry.smooth(c, config("{\"sigma\":0.25,\"threshold\":0}"), point));

        var full = new HashSet<BlockPos>();
        addBox(full, -4, -4, -4, 4, 4, 4);
        var wide = canvas(p(-4, -4, -4), p(4, 4, 4), Map.of());
        // A radius-four kernel is fully occupied only at the center of this cube.
        members(point, SelectionGeometry.smooth(wide, config("{\"threshold\":1}"), full));
    }

    private static void unchangedSelections() {
        var c = canvas(p(0, 0, 0), p(2, 1, 1), Map.of());
        var input = Set.of(p(0, 0, 0), p(2, 0, 0));
        members(input, SelectionGeometry.smooth(c, config("{\"sigma\":0,\"threshold\":1}"), input));
        members(input, SelectionGeometry.transform(c,
                config("{\"offset\":[0,0,0],\"rotate\":360,\"mirror\":\"none\",\"scale\":1}"), input));
        members(Set.of(), SelectionGeometry.smooth(c, config("{\"threshold\":0}"), Set.of()));
        members(Set.of(), SelectionGeometry.transform(c, config("{\"offset\":[999,0,0]}"), Set.of()));
    }

    private static void transformSparseVolume() {
        var c = canvas(p(0, 0, -3), p(7, 3, 4), Map.of(p(3, 0, 1), Blocks.STONE.defaultBlockState()));
        var input = Set.of(p(1, 0, 1), p(3, 0, 1), p(1, 0, 2));
        // About (1,0,1), mirroring X then rotating Y sends +2X to +2Z and +Z to +X.
        // Scaling and translating put the three cell centers at (4,2,-1), (4,2,3), and (6,2,-1).
        var expected = new HashSet<BlockPos>();
        addBox(expected, 3, 1, -2, 4, 2, -1);
        addBox(expected, 3, 1, 2, 4, 2, 3);
        addBox(expected, 5, 1, -2, 6, 2, -1);
        members(expected, SelectionGeometry.transform(c,
                config("{\"center\":[1,0,1],\"mirror\":\"x\",\"rotate\":90,\"scale\":2,\"offset\":[3,2,-2]}"), input));
        changes(c, Map.of());
    }

    private static void transformParity() {
        var c = canvas(p(-2, -2, -2), p(3, 3, 3), Map.of());
        // A 2-by-3 bounding grid pivots at (.5,0,1); half-grid centers take the lower lattice site.
        members(Set.of(p(-1, 0, 1), p(-1, 0, 0), p(1, 0, 0)), SelectionGeometry.transform(c,
                config("{\"rotate\":90}"), Set.of(p(0, 0, 0), p(1, 0, 0), p(1, 0, 2))));
        members(Set.of(p(0, 0, 1), p(0, 0, 0), p(1, 0, 0)), SelectionGeometry.transform(c,
                config("{\"rotate\":90}"), Set.of(p(0, 0, 0), p(1, 0, 0), p(1, 0, 1))));
        members(Set.of(p(0, 0, 1)), SelectionGeometry.transform(c,
                config("{\"axis\":\"x\",\"rotate\":90,\"center\":[0,0,0]}"), Set.of(p(0, 1, 0))));
        members(Set.of(p(1, 0, 0)), SelectionGeometry.transform(c,
                config("{\"axis\":\"z\",\"rotate\":-90,\"center\":[1.5,0.5,0]}"), Set.of(p(2, 0, 0))));
        members(Set.of(p(0, 0, 0), p(2, 1, -1)), SelectionGeometry.transform(c,
                config("{\"offset\":[1,1,-1]}"), Set.of(p(-1, -1, 1), p(1, 0, 0))));
    }

    private static void shrink() {
        var c = canvas(p(-2, -1, -1), p(2, 1, 1), Map.of());
        // The cell at +1 shrinks to [.25,.75), covering no lattice site. The hole stays empty.
        members(Set.of(p(-1, 0, 0), p(1, 0, 0)), SelectionGeometry.transform(c, config("{\"scale\":0.5}"),
                Set.of(p(-2, 0, 0), p(1, 0, 0), p(2, 0, 0))));
        members(Set.of(BlockPos.ZERO), SelectionGeometry.transform(c, config("{\"scale\":5e-324}"),
                Set.of(BlockPos.ZERO)));
    }

    private static void workspaceEdges() {
        var c = canvas(p(0, 0, 0), p(2, 2, 2), Map.of());
        var point = Set.of(BlockPos.ZERO);
        reject(() -> SelectionGeometry.smooth(c, config("{\"threshold\":0.03}"), point), "from/to");
        reject(() -> SelectionGeometry.transform(c, config("{\"offset\":[1,0,0]}"),
                Set.of(BlockPos.ZERO, p(2, 0, 0))), "from/to");
        reject(() -> SelectionGeometry.transform(c, config("{\"scale\":2}"), point), "from/to");
        reject(() -> SelectionGeometry.transform(c, config("{\"scale\":1e300}"), point), "from/to");
        reject(() -> SelectionGeometry.transform(c, config("{\"offset\":[2147483647,0,0]}"),
                Set.of(p(2, 0, 0))), "from/to");
        changes(c, Map.of());
    }

    private static void invalidParameters() {
        var c = canvas(p(-1, -1, -1), p(1, 1, 1), Map.of());
        var point = Set.of(BlockPos.ZERO);
        reject(() -> SelectionGeometry.smooth(c, config("{\"sigma\":-1}"), point), "sigma");
        reject(() -> SelectionGeometry.smooth(c, config("{\"threshold\":1.01}"), point), "threshold");
        reject(() -> SelectionGeometry.transform(c, config("{\"rotate\":45}"), point), "multiple of 90");
        reject(() -> SelectionGeometry.transform(c, config("{\"scale\":0}"), point), "scale");
    }

    private static void voidMembership() {
        var air = p(1, 0, 0);
        var c = canvas(BlockPos.ZERO, p(2, 0, 0), Map.of(BlockPos.ZERO, Blocks.VOID_AIR.defaultBlockState()));
        var template = """
                {op:'box_select',config:{box:{from:[1,0,0]}},
                 steps:[{combine:'%s',op:'box_select',config:{box:{from:[0,0,0]}}}]}
                """;
        members(Set.of(air), ToolSelection.combine(c, config(template.formatted("add"))));
        members(Set.of(air), ToolSelection.combine(c, config(template.formatted("subtract"))));
        members(Set.of(), ToolSelection.combine(c, config(template.formatted("intersect"))));
        members(Set.of(), ToolSelection.combine(c, config(template.formatted("replace"))));
        members(Set.of(p(2, 0, 0)), ToolSelection.combine(c,
                config("{op:'box_select',config:{box:{from:[1,0,0]}},invert:true}")));
        members(Set.of(), ToolSelection.combine(c, config("""
                {op:'box_select',config:{box:{from:[1,0,0]}},steps:[
                    {combine:'transform',op:'move_selection',config:{offset:[-1,0,0]}},
                    {combine:'transform',op:'move_selection',config:{offset:[1,0,0]}}]}
                """)));
        members(Set.of(), ToolSelection.combine(c,
                config("{op:'move_selection',config:{source:{from:[0,0,0]},offset:[1,0,0]}}")));
        changes(c, Map.of());
    }

    private static JsonObject lassoDepth(int depth) {
        var cfg = config(LASSO_OUTLINE);
        cfg.addProperty("depth", depth);
        return cfg;
    }

    private static JsonObject lassoResult(Canvas c, JsonObject cfg, boolean incomplete, Set<BlockPos> expected) {
        var result = ToolSelection.query(c, AxiomTool.LASSO_SELECT, cfg, null, new JsonObject());
        var sample = result.getAsJsonArray("sample");
        if (result.get("truncated").getAsBoolean() != incomplete || result.has("selector") == incomplete
                || result.has("selectorUnavailable") != incomplete || result.get("count").getAsInt() != expected.size()
                || expected.stream().anyMatch(p -> !sample.contains(Values.point(p)))) {
            throw new AssertionError(
                    "Expected lasso cells " + expected + " with incomplete=" + incomplete + ": " + result);
        }
        return result;
    }

    private static void lassoUnknownBeforeHit() {
        var missing = p(0, 0, 1);
        var wall = p(0, 0, 3);
        var knownHit = p(1, 0, 2);
        var c = canvas(BlockPos.ZERO, p(1, 1, 4), Map.of(
                missing, Blocks.VOID_AIR.defaultBlockState(),
                wall, Blocks.STONE.defaultBlockState(),
                knownHit, Blocks.STONE.defaultBlockState()));
        lassoResult(c, lassoDepth(1), true, Set.of(knownHit));
        lassoResult(c, lassoDepth(-1), true, Set.of(knownHit.north()));

        var combined = config("""
                {op:'box_select',config:{},steps:[{op:'lasso_select',combine:'intersect',invert:true}]}
                """);
        combined.getAsJsonArray("steps").get(0).getAsJsonObject().add("config", lassoDepth(1));
        reject(() -> ToolSelection.combine(c, combined), "Visible lasso needs an observed cell");

        var through = config(LASSO_OUTLINE);
        through.addProperty("mode", "through");
        var result = ToolSelection.query(c, AxiomTool.LASSO_SELECT, through, null, new JsonObject());
        if (result.get("truncated").getAsBoolean() || !result.has("selector")) {
            throw new AssertionError("Through lasso should remain reusable: " + result);
        }
        var allKnown = new HashSet<BlockPos>();
        addBox(allKnown, 0, 0, 0, 1, 1, 4);
        allKnown.remove(missing);
        members(allKnown, ToolSelection.combine(c, result.getAsJsonObject("selector")));
        changes(c, Map.of());
    }

    private static void lassoUnknownBeyondHit() {
        var hit = p(0, 0, 1);
        var flower = p(1, 1, 1);
        var farWall = p(1, 1, 4);
        var c = canvas(BlockPos.ZERO, p(1, 1, 4), Map.of(
                hit, Blocks.STONE.defaultBlockState(),
                hit.south(2), Blocks.VOID_AIR.defaultBlockState(),
                hit.south(3), Blocks.STONE.defaultBlockState(),
                flower, Blocks.DANDELION.defaultBlockState(),
                farWall, Blocks.STONE.defaultBlockState()));
        var observed = Set.of(hit, hit.south(), farWall);
        var shallow = lassoResult(c, lassoDepth(2), false, observed);
        members(observed, ToolSelection.combine(c, shallow.getAsJsonObject("selector")));
        lassoResult(c, lassoDepth(4), true, observed);
        lassoResult(c, lassoDepth(-1), false, Set.of(hit.north(), flower.north()));

        var selector = config("{op:'lasso_select'}");
        selector.add("config", lassoDepth(4));
        reject(() -> ToolSelection.combine(c, selector), "Visible lasso needs an observed cell");
        changes(c, Map.of());
    }

    private static void workLimit() {
        var far = p(50, 50, 50);
        var c = canvas(BlockPos.ZERO, far, Map.of());
        reject(() -> SelectionGeometry.smooth(c, config("{}"), Set.of(BlockPos.ZERO, far)), "steps left");
        changes(c, Map.of());
    }

    private static Set<BlockPos> cross() {
        return Set.of(BlockPos.ZERO, p(-1, 0, 0), p(1, 0, 0), p(0, -1, 0), p(0, 1, 0), p(0, 0, -1), p(0, 0, 1));
    }

    private static void addBox(Set<BlockPos> positions, int x0, int y0, int z0, int x1, int y1, int z1) {
        for (int y = y0; y <= y1; y++) {
            for (int z = z0; z <= z1; z++) {
                for (int x = x0; x <= x1; x++) {
                    positions.add(p(x, y, z));
                }
            }
        }
    }

    private static BlockPos p(int x, int y, int z) {
        return new BlockPos(x, y, z);
    }

    private static void members(Set<BlockPos> expected, Set<BlockPos> actual) {
        if (!actual.equals(expected)) {
            throw new AssertionError("Expected selection " + expected + ", got " + actual);
        }
    }
}
