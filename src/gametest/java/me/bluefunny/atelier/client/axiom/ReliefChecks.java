package me.bluefunny.atelier.client.axiom;

import static me.bluefunny.atelier.client.axiom.CanvasExamples.canvas;
import static me.bluefunny.atelier.client.axiom.CanvasExamples.changes;
import static me.bluefunny.atelier.client.axiom.CanvasExamples.config;
import static me.bluefunny.atelier.client.axiom.CanvasExamples.reject;
import static me.bluefunny.atelier.client.axiom.CanvasExamples.verify;

import java.util.Map;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;

import me.bluefunny.atelier.axiom.AxiomTool;

final class ReliefChecks {
    private static final BlockState DIRT = Blocks.DIRT.defaultBlockState();
    private static final BlockState STONE = Blocks.STONE.defaultBlockState();
    private static final BlockState GRASS = Blocks.GRASS_BLOCK.defaultBlockState()
            .setValue(BlockStateProperties.SNOWY, true);

    private ReliefChecks() {
    }

    static void run() {
        verify(ReliefChecks::levelWithCap, ReliefChecks::lowerWithoutOvershooting, ReliefChecks::cornerFalloff,
                ReliefChecks::rasterCentersUseFullWeight, ReliefChecks::verticalSearchFollowsRasterCenters,
                ReliefChecks::zeroRadiusUsesOnlyRasterCenterHeights, ReliefChecks::higherShoulderKeepsItsWeight,
                ReliefChecks::overlapUsesClosestVisit, ReliefChecks::surfaceSearchAndTargetMask,
                ReliefChecks::collisionSurfaces, ReliefChecks::smoothingRetreats, ReliefChecks::timedLowering,
                ReliefChecks::legacyElevationHeightmap, ReliefChecks::planeAndCone, ReliefChecks::planeBeyondEnd,
                ReliefChecks::legacySlopeHeight, ReliefChecks::moveStrata, ReliefChecks::rejectMoveCropping,
                ReliefChecks::rejectRangeBeforeWriting, ReliefChecks::rejectEntityBeforeWriting,
                ReliefChecks::rejectUnknown, ReliefChecks::rejectAmbiguousSlope);
    }

    private static void levelWithCap() {
        var c = canvas(p(0, 59, 0), p(1, 65, 0), Map.of(p(0, 60, 0), GRASS, p(1, 60, 0), STONE));
        apply(c, AxiomTool.ELEVATION, """
                {"points":[[0,63,0]],"radius":0,"mode":"level","rate":8,"smoothing":0,"falloffType":"none"}
                """);
        changes(c, Map.of(p(0, 60, 0), DIRT, p(0, 61, 0), DIRT, p(0, 62, 0), DIRT, p(0, 63, 0), GRASS));
    }

    private static void lowerWithoutOvershooting() {
        var c = canvas(p(0, 62, 0), p(0, 67, 0), Map.of(p(0, 62, 0), STONE,
                p(0, 63, 0), DIRT, p(0, 64, 0), DIRT, p(0, 65, 0), GRASS));
        apply(c, AxiomTool.ELEVATION, """
                {"points":[[0,65,0]],"radius":0,"targetY":63,"rate":8,"raiseLowerMode":"lower"}
                """);
        changes(c, Map.of(p(0, 63, 0), GRASS, p(0, 64, 0), Canvas.AIR, p(0, 65, 0), Canvas.AIR));
    }

    private static void cornerFalloff() {
        var c = canvas(p(0, 64, 0), p(4, 70, 4), Map.of(
                p(0, 65, 4), STONE, p(1, 65, 3), STONE, p(2, 65, 2), STONE));
        apply(c, AxiomTool.ELEVATION, """
                {"points":[[0,65,0],[0,65,4],[4,65,4]],"radius":1,"amount":4,"falloffType":"linear"}
                """);
        // The bend has unit weight, one block from either leg has 1/2 weight, and the diagonal is not painted.
        changes(c, Map.of(p(0, 66, 4), STONE, p(0, 67, 4), STONE, p(0, 68, 4), STONE, p(0, 69, 4), STONE,
                p(1, 66, 3), STONE, p(1, 67, 3), STONE));
    }

    private static void rasterCentersUseFullWeight() {
        var from = p(0, 64, 0);
        var to = p(1, 68, 1);
        // Tied crossings step along X first, so opposite directions use different middle columns.
        diagonalStroke(from, to, p(1, 64, 0), "[[0,64,0],[1,64,1]]");
        diagonalStroke(from, to, p(0, 64, 1), "[[1,64,1],[0,64,0]]");
    }

    private static void diagonalStroke(BlockPos from, BlockPos to, BlockPos center, String path) {
        var elevation = canvas(from, to, Map.of(center, STONE));
        apply(elevation, AxiomTool.ELEVATION, """
                {"points":%s,"radius":1,"amount":4,"falloffType":"linear"}
                """.formatted(path));
        var slope = canvas(from, to, Map.of(center, STONE));
        apply(slope, AxiomTool.SLOPE, """
                {"points":%s,"radius":1,"start":[0,68,0],"end":[1,68,1],"falloffType":"linear"}
                """.formatted(path));
        var expected = Map.of(center.above(), STONE, center.above(2), STONE, center.above(3), STONE,
                center.above(4), STONE);
        changes(elevation, expected);
        changes(slope, expected);
    }

    private static void verticalSearchFollowsRasterCenters() {
        var center = p(1, 64, 0);
        var c = canvas(p(0, 64, 0), p(1, 66, 1), Map.of(center, STONE));
        apply(c, AxiomTool.ELEVATION, """
                {"points":[[0,64,0],[1,65,1]],"radius":0,"verticalSearch":0,"amount":1}
                """);
        changes(c, Map.of(center.above(), STONE));
    }

    private static void zeroRadiusUsesOnlyRasterCenterHeights() {
        var shoulder = canvas(p(0, 60, 0), p(1, 68, 0), Map.of(p(0, 64, 0), STONE));
        apply(shoulder, AxiomTool.ELEVATION, """
                {"points":[[0,60,0],[1,60,0],[1,64,0]],"radius":0,"verticalSearch":0,"amount":4}
                """);
        changes(shoulder, Map.of());

        // The path crosses (2,63,0), but projecting the column onto the diagonal would search Y=64.
        var projected = canvas(p(0, 60, 0), p(3, 68, 1), Map.of(p(2, 64, 0), STONE));
        apply(projected, AxiomTool.ELEVATION, """
                {"points":[[0,60,0],[3,66,1]],"radius":0,"verticalSearch":0,"amount":1,"falloffType":"none"}
                """);
        changes(projected, Map.of());
    }

    private static void higherShoulderKeepsItsWeight() {
        var low = p(0, 60, 0);
        var high = p(0, 64, 0);
        var max = p(1, 68, 0);
        var stroke = """
                {"points":[[0,60,0],[1,60,0],[1,64,0]],"radius":1,"verticalSearch":0,"amount":4}
                """;
        var expected = Map.of(high.above(), STONE, high.above(2), STONE);

        var emptyCenter = canvas(low, max, Map.of(high, STONE));
        apply(emptyCenter, AxiomTool.ELEVATION, stroke);
        changes(emptyCenter, expected);

        // Even a valid lower center must not suppress or donate its full weight to the higher surface.
        var solidCenter = canvas(low, max, Map.of(low, DIRT, high, STONE));
        apply(solidCenter, AxiomTool.ELEVATION, stroke);
        changes(solidCenter, expected);
    }

    private static void overlapUsesClosestVisit() {
        var c = canvas(p(0, 59, 0), p(2, 65, 1), Map.of(p(0, 60, 1), STONE));
        apply(c, AxiomTool.ELEVATION, """
                {"points":[[0,60,0],[2,60,0],[2,60,1],[0,60,1]],"radius":1,"amount":4}
                """);
        changes(c, Map.of(p(0, 61, 1), STONE, p(0, 62, 1), STONE, p(0, 63, 1), STONE, p(0, 64, 1), STONE));
    }

    private static void surfaceSearchAndTargetMask() {
        var from = p(0, 58, 0);
        var to = p(0, 65, 0);
        var states = Map.of(p(0, 59, 0), DIRT, p(0, 63, 0), Blocks.GOLD_BLOCK.defaultBlockState());
        var c = canvas(from, to, states);
        c.filter(p(0, 61, 0)::equals);
        apply(c, AxiomTool.ELEVATION, """
                {"points":[[0,62,0]],"radius":0,"verticalSearch":3,"sourceMatch":"minecraft:dirt","amount":2}
                """);
        // The selected layer is not the source; the masked layer and the nonmatching surface stay unchanged.
        changes(c, Map.of(p(0, 61, 0), DIRT));
        var shallow = canvas(from, to, states);
        apply(shallow, AxiomTool.ELEVATION, """
                {"points":[[0,62,0]],"radius":0,"verticalSearch":2,"sourceMatch":"minecraft:dirt","amount":2}
                """);
        changes(shallow, Map.of());
    }

    private static void collisionSurfaces() {
        var c = canvas(p(0, 59, 0), p(0, 64, 0), Map.of(
                p(0, 60, 0), GRASS, p(0, 62, 0), Blocks.WATER.defaultBlockState()));
        apply(c, AxiomTool.ELEVATION, """
                {"points":[[0,62,0]],"radius":0,"amount":1}
                """);
        changes(c, Map.of(p(0, 60, 0), DIRT, p(0, 61, 0), GRASS));
    }

    private static void smoothingRetreats() {
        var c = canvas(p(0, 60, 0), p(1, 64, 0), Map.of(p(0, 60, 0), STONE, p(1, 62, 0), STONE));
        apply(c, AxiomTool.ELEVATION, """
                {"points":[[0,63,0],[1,63,0]],"radius":0,"mode":"level","rate":2,"smoothing":1}
                """);
        // The requested heights are 62 and 63. Smoothing cannot increase the first or lower the second below 62.
        changes(c, Map.of(p(0, 61, 0), STONE, p(0, 62, 0), STONE));
    }

    private static void timedLowering() {
        var c = canvas(p(0, 60, 0), p(0, 65, 0), Map.of(p(0, 61, 0), STONE, p(0, 62, 0), DIRT, p(0, 63, 0), GRASS));
        apply(c, AxiomTool.ELEVATION, """
                {"points":[[0,63,0]],"radius":0,"rate":4,"duration":0.5,"raiseLowerMode":"lower"}
                """);
        changes(c, Map.of(p(0, 61, 0), GRASS, p(0, 62, 0), Canvas.AIR, p(0, 63, 0), Canvas.AIR));
    }

    private static void legacyElevationHeightmap() {
        var c = canvas(p(0, 60, 0), p(1, 65, 0), Map.of(p(0, 60, 0), STONE, p(1, 60, 0), DIRT));
        apply(c, AxiomTool.ELEVATION, """
                {"points":[[0,60,0],[1,60,0]],"radius":0,"height":2,"rate":2,"heightmap":[[0.5,0]]}
                """);
        changes(c, Map.of(p(0, 61, 0), STONE, p(0, 62, 0), STONE));
    }

    private static void planeAndCone() {
        var from = p(0, 8, 2);
        var to = p(1, 16, 2);
        var states = Map.of(p(0, 8, 2), STONE, p(1, 15, 2), DIRT);
        var path = """
                {"points":[[0,10,2],[1,10,2]],"radius":0,"start":[0,10,0],"end":[4,14,0],
                 "raiseLowerMode":"raise","smoothing":0,"falloffType":"none","shape":"%s"}
                """;
        var plane = canvas(from, to, states);
        apply(plane, AxiomTool.SLOPE, path.formatted("plane"));
        changes(plane, Map.of(p(0, 9, 2), STONE, p(0, 10, 2), STONE));
        var cone = canvas(from, to, states);
        apply(cone, AxiomTool.SLOPE, path.formatted("cone"));
        changes(cone, Map.of(p(0, 9, 2), STONE, p(0, 10, 2), STONE, p(0, 11, 2), STONE, p(0, 12, 2), STONE));
    }

    private static void planeBeyondEnd() {
        var c = canvas(p(6, 12, 0), p(6, 16, 0), Map.of(p(6, 12, 0), STONE));
        apply(c, AxiomTool.SLOPE, """
                {"points":[[6,12,0]],"radius":0,"start":[0,10,0],"end":[4,13,0]}
                """);
        // The unbounded plane reaches Y=14.5; the quantized result is neither the endpoint's 13 nor rounded 15.
        changes(c, Map.of(p(6, 13, 0), STONE, p(6, 14, 0), STONE));
    }

    private static void legacySlopeHeight() {
        var c = canvas(p(0, 8, 0), p(4, 14, 0), Map.of(p(2, 8, 0), STONE));
        apply(c, AxiomTool.SLOPE, """
                {"points":[[0,10,0],[4,10,0]],"radius":0,"height":4,"shape":"linear"}
                """);
        changes(c, Map.of(p(2, 9, 0), STONE, p(2, 10, 0), STONE, p(2, 11, 0), STONE, p(2, 12, 0), STONE));
    }

    private static void moveStrata() {
        var c = canvas(p(0, 58, 0), p(0, 65, 0), Map.of(p(0, 59, 0), STONE, p(0, 60, 0), DIRT, p(0, 61, 0), GRASS));
        apply(c, AxiomTool.ELEVATION, """
                {"points":[[0,61,0]],"radius":0,"amount":2,"applyMode":"move"}
                """);
        changes(c, Map.of(p(0, 59, 0), Canvas.AIR, p(0, 60, 0), Canvas.AIR, p(0, 61, 0), STONE,
                p(0, 62, 0), DIRT, p(0, 63, 0), GRASS));
    }

    private static void rejectMoveCropping() {
        var c = canvas(p(0, 60, 0), p(0, 64, 0), Map.of(
                p(0, 61, 0), STONE, p(0, 64, 0), Blocks.WATER.defaultBlockState()));
        reject(() -> apply(c, AxiomTool.ELEVATION, """
                {"points":[[0,61,0]],"radius":0,"amount":1,"applyMode":"move"}
                """), "lose a block outside");
        changes(c, Map.of());
    }

    private static void rejectRangeBeforeWriting() {
        var c = canvas(p(0, 60, 0), p(1, 63, 0), Map.of(p(0, 60, 0), STONE, p(1, 63, 0), STONE));
        reject(() -> apply(c, AxiomTool.ELEVATION, """
                {"points":[[0,61,0],[1,61,0]],"radius":0,"amount":2}
                """), "relief target");
        changes(c, Map.of());
    }

    private static void rejectEntityBeforeWriting() {
        var c = canvas(p(0, 60, 0), p(1, 64, 0), Map.of(p(0, 60, 0), STONE, p(1, 60, 0), STONE,
                p(1, 61, 0), Blocks.BARREL.defaultBlockState()), Map.of(p(1, 61, 0), Canvas.ENTITY_PRESENT));
        reject(() -> apply(c, AxiomTool.ELEVATION, """
                {"points":[[0,60,0],[1,60,0]],"radius":0,"amount":2,"sourceMatch":"minecraft:stone"}
                """), "block entity");
        changes(c, Map.of());
    }

    private static void rejectUnknown() {
        var from = p(0, 60, 0);
        var to = p(0, 64, 0);
        String args = """
                {"points":[[0,60,0]],"radius":0,"amount":2}
                """;
        var unknown = canvas(from, to, Map.of(p(0, 60, 0), STONE, p(0, 63, 0), Blocks.VOID_AIR.defaultBlockState()));
        reject(() -> apply(unknown, AxiomTool.ELEVATION, args), "void air");
        changes(unknown, Map.of());
        var unverified = canvas(from, to, Map.of(p(0, 60, 0), STONE), Map.of(p(0, 62, 0), Canvas.ENTITY_UNKNOWN));
        reject(() -> apply(unverified, AxiomTool.ELEVATION, args), "unverified block entity data");
        changes(unverified, Map.of());
    }

    private static void rejectAmbiguousSlope() {
        var c = canvas(p(0, 8, 0), p(0, 14, 0), Map.of(p(0, 8, 0), STONE));
        reject(() -> apply(c, AxiomTool.SLOPE, """
                {"points":[[0,10,0]],"radius":0,"start":[0,10,0],"end":[0,14,0],"shape":"cone"}
                """), "different X or Z");
        reject(() -> apply(c, AxiomTool.SLOPE, """
                {"points":[[0,10,0]],"radius":0,"start":[0,10,0],"end":[4,14,0],"height":4}
                """), "cannot be combined");
        changes(c, Map.of());
    }

    private static void apply(Canvas c, AxiomTool tool, String json) {
        var cfg = config(json);
        ReliefKernel.apply(c, tool, cfg, c.stroke(cfg));
    }

    private static BlockPos p(int x, int y, int z) {
        return new BlockPos(x, y, z);
    }
}
