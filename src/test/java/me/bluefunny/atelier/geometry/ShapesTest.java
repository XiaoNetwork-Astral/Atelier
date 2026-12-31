package me.bluefunny.atelier.geometry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

import com.google.gson.JsonParser;

import org.junit.jupiter.api.Test;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;

class ShapesTest {
    @Test
    void fiveWideBridgeCoversEveryBlockAcrossItsDeck() {
        Set<BlockPos> blocks = collect(out -> Shapes.line(pos(0, 20, 0), pos(0, 20, 8), 5, 1, out));

        assertEquals(45, blocks.size());
        for (int x = -2; x <= 2; x++) {
            for (int z = 0; z <= 8; z++) {
                assertTrue(blocks.contains(pos(x, 20, z)));
            }
        }
    }

    @Test
    void lineSupportsNegativeCoordinatesAndReverseDirectionHasSameCoverage() {
        BlockPos a = pos(-8, -5, -3);
        BlockPos b = pos(-3, -5, 1);
        Set<BlockPos> forward = collect(out -> Shapes.line(a, b, 3, 2, out));
        Set<BlockPos> reverse = collect(out -> Shapes.line(b, a, 3, 2, out));

        assertEquals(forward, reverse);
        assertTrue(forward.stream().anyMatch(block -> block.getX() < 0 && block.getY() < 0 && block.getZ() < 0));
        assertTrue(forward.stream().anyMatch(block -> block.getZ() > 0));
    }

    @Test
    void slopedLineUsesEveryStepAndBuildsUpward() {
        Set<BlockPos> blocks = collect(out -> Shapes.line(pos(2, -1, 4), pos(2, 2, 7), 1, 2, out));

        for (int offset = 0; offset <= 3; offset++) {
            assertTrue(blocks.contains(pos(2, -1 + offset, 4 + offset)));
            assertTrue(blocks.contains(pos(2, -1 + offset + 1, 4 + offset)));
        }
        assertEquals(11, blocks.size());
    }

    @Test
    void quadraticCurveIncludesBothEndpoints() {
        List<BlockPos> points = List.of(pos(-6, 2, 1), pos(0, 8, 1), pos(6, 2, 1));
        Set<BlockPos> blocks = collect(out -> Shapes.bezier(points, 1, 1, out));
        Set<BlockPos> reverse = collect(out -> Shapes.bezier(
                List.of(points.get(2), points.get(1), points.get(0)), 1, 1, out));

        assertEquals(blocks, reverse);
        assertTrue(blocks.contains(pos(-6, 2, 1)));
        assertTrue(blocks.contains(pos(6, 2, 1)));
        assertTrue(blocks.stream().anyMatch(block -> block.getY() > 2));
    }

    @Test
    void boxShellContainsTheBoundaryAndLeavesItsInteriorEmpty() {
        Set<BlockPos> blocks = collect(out -> emitBoxRegions(pos(-2, -2, -2), pos(2, 2, 2), 1, null, out));

        assertEquals(98, blocks.size());
        assertTrue(blocks.contains(pos(0, 0, 2)));
        assertFalse(blocks.contains(pos(0, 0, 0)));
    }

    @Test
    void tiledShellRejoinsWithoutAddingOrDuplicatingAnyBlocks() {
        BlockPos min = pos(-3, -2, -4);
        BlockPos max = pos(2, 4, 3);
        var left = BlockBox.of(min, pos(-1, 4, 3));
        var right = BlockBox.of(pos(0, -2, -4), max);
        for (int shell : new int[]{0, 1, 2, 4}) {
            Set<BlockPos> whole = collect(out -> emitBoxRegions(min, max, shell, null, out));
            for (boolean reverse : List.of(false, true)) {
                BlockPos from = reverse ? max : min;
                BlockPos to = reverse ? min : max;
                Set<BlockPos> tiled = new HashSet<>();
                emitBoxRegions(from, to, shell, left, block -> assertTrue(tiled.add(block)));
                emitBoxRegions(from, to, shell, right, block -> assertTrue(tiled.add(block)));
                assertEquals(whole, tiled);
            }
        }
    }

    @Test
    void clipsAnOtherwiseUnboundedBoxBeforeWorkAndRejectsOversizedTileBeforeEmission() {
        BlockPos min = pos(Integer.MIN_VALUE, 0, 0);
        BlockPos max = pos(Integer.MAX_VALUE, 4, 4);
        var small = BlockBox.of(pos(-1, 0, 0), pos(1, 1, 1));
        Set<BlockPos> clipped = collect(out -> emitBoxRegions(min, max, 1, small, out));
        assertEquals(clipped, collect(out -> emitBoxRegions(max, min, 1, small, out)));
        assertEquals(9, clipped.size());
        assertFalse(clipped.contains(pos(-1, 1, 1)));
        assertFalse(clipped.contains(pos(1, 1, 1)));

        for (int edge : new int[]{Integer.MIN_VALUE, Integer.MAX_VALUE}) {
            var edgeTile = BlockBox.of(pos(edge, 1, 1));
            assertEquals(Set.of(edgeTile.min()),
                    collect(out -> emitBoxRegions(max, min, 1, edgeTile, out)));
        }

        var noShell = BlockBox.of(pos(-1, 1, 1), pos(1, 3, 3));
        assertTrue(Shapes.boxRegions(min, max, 1, noShell).isEmpty());

        Set<BlockPos> partial = new HashSet<>();
        var oversized = BlockBox.of(BlockPos.ZERO, pos(180_000, 4, 4));
        assertThrows(IllegalArgumentException.class,
                () -> Shapes.box(min, max, 1, oversized, partial::add));
        assertTrue(partial.isEmpty());
    }

    @Test
    void hollowDomeStaysAboveItsBaseAndHasAnEmptyInterior() {
        Set<BlockPos> blocks = collect(out -> Shapes.ellipsoid(pos(-1, 4, 2), 4, 4, 4, 1, true, out));

        assertTrue(blocks.contains(pos(-1, 8, 2)));
        assertTrue(blocks.contains(pos(-5, 4, 2)));
        assertFalse(blocks.contains(pos(-1, 3, 2)));
        assertFalse(blocks.contains(pos(-1, 6, 2)));
        assertFalse(blocks.contains(pos(-1, 4, 2)));
    }

    @Test
    void revolveCylinderHasAnIndependentlyMeasuredCrossSectionAndCaps() {
        BlockPos axis = pos(10, 99, -4);
        List<BlockPos> profile = List.of(pos(13, 0, -4), pos(13, 2, -4), pos(13, 4, -4));
        Set<BlockPos> blocks = collect(out -> Shapes.revolve(axis, profile, 0, out));

        assertEquals(145, blocks.size());
        assertEquals(29, crossSection(blocks, 2).size());
        assertEquals(29, crossSection(blocks, 0).size());
        assertEquals(29, crossSection(blocks, 4).size());
        assertTrue(blocks.contains(pos(13, 2, -4)));
        assertFalse(blocks.contains(pos(14, 2, -4)));
    }

    @Test
    void revolveShellHasMeasuredRadialThicknessAndClosedEnds() {
        BlockPos axis = pos(10, -70, -4);
        List<BlockPos> profile = List.of(pos(13, 0, -4), pos(13, 2, -4), pos(13, 4, -4));
        Set<BlockPos> blocks = collect(out -> Shapes.revolve(axis, profile, 1, out));

        assertEquals(20, crossSection(blocks, 2).size());
        assertEquals(29, crossSection(blocks, 0).size());
        assertTrue(blocks.contains(pos(12, 2, -4)));
        assertFalse(blocks.contains(pos(11, 2, -4)));
        assertFalse(blocks.contains(pos(10, 2, -4)));
    }

    @Test
    void revolveRejectsNonMonotoneVerticalProfilesBeforeEmitting() {
        List<BlockPos> profile = List.of(pos(3, 0, 0), pos(4, 5, 0), pos(2, 3, 0));
        Set<BlockPos> blocks = new HashSet<>();

        assertThrows(IllegalArgumentException.class, () -> Shapes.revolve(pos(0, 0, 0), profile, 0, blocks::add));
        assertTrue(blocks.isEmpty());
    }

    @Test
    void cubicRevolveAllowsAChangingRadiusAlongAMonotoneProfile() {
        List<BlockPos> profile = List.of(pos(2, 0, 0), pos(4, 2, 0), pos(1, 5, 0), pos(3, 8, 0));
        Set<BlockPos> blocks = collect(out -> Shapes.revolve(pos(0, 0, 0), profile, 0, out));

        assertTrue(blocks.contains(pos(2, 0, 0)));
        assertTrue(blocks.contains(pos(3, 8, 0)));
        assertTrue(blocks.stream().anyMatch(block -> block.getY() == 4));
    }

    @Test
    void obliqueShellMatchesIndependentCylinderAndBoundsItsFaceErrors() {
        BlockPos axis = pos(1, 1, 0);
        List<BlockPos> profile = List.of(pos(0, 0, 4), pos(3, 3, 4), pos(6, 6, 4));
        Set<BlockPos> blocks = new HashSet<>();
        var report = Shapes.revolve(BlockPos.ZERO, axis, profile, 1, 1, blocks::add);
        Set<BlockPos> reversed = collect(out -> Shapes.revolve(BlockPos.ZERO, pos(-2, -2, 0), profile.reversed(),
                1, 1, out));

        Set<BlockPos> expected = new HashSet<>();
        for (int x = -5; x <= 11; x++) {
            for (int y = -5; y <= 11; y++) {
                for (int z = -5; z <= 5; z++) {
                    double depth = cylinderDepth(x, y, z);
                    if (depth >= -1e-9 && depth <= 1 + 1e-9) {
                        expected.add(pos(x, y, z));
                    }
                }
            }
        }

        assertEquals(expected, blocks);
        assertEquals(expected, reversed);
        assertEquals(blocks.size(), report.blocks());
        assertEquals(pos(-2, -2, -4), report.min());
        assertEquals(pos(8, 8, 4), report.max());
        assertNotNull(report.maxInnerDeviation());
        assertTrue(blocks.contains(report.outerAt()));
        assertTrue(blocks.contains(report.innerAt()));
        assertTrue(report.maxOuterDeviation() <= 1);
        assertTrue(report.maxInnerDeviation() <= 1);
        assertFalse(blocks.contains(pos(3, 3, 0)));
        assertTrue(blocks.contains(pos(0, 0, 0)));
        assertTrue(blocks.contains(pos(3, 3, 3)));

        for (BlockPos block : blocks) {
            for (Direction face : Direction.values()) {
                BlockPos neighbor = block.relative(face);
                if (blocks.contains(neighbor)) {
                    continue;
                }

                boolean cavity = cylinderDepth(neighbor.getX(), neighbor.getY(), neighbor.getZ()) > 1;
                double level = cavity ? 1 : 0;
                double bound = cavity ? report.maxInnerDeviation() : report.maxOuterDeviation();
                for (double a : new double[]{-0.5, 0, 0.5}) {
                    for (double b : new double[]{-0.5, 0, 0.5}) {
                        double x = block.getX() + 0.5 * face.getStepX() + (face.getStepX() == 0 ? a : 0);
                        double y = block.getY() + 0.5 * face.getStepY()
                                + (face.getStepX() != 0 ? a : face.getStepZ() != 0 ? b : 0);
                        double z = block.getZ() + 0.5 * face.getStepZ() + (face.getStepZ() == 0 ? b : 0);
                        assertTrue(Math.abs(cylinderDepth(x, y, z) - level) <= bound + 1e-9);
                    }
                }
            }
        }
    }

    @Test
    void quadraticRevolutionMatchesAnalyticSlicesOnAnExplicitYAxis() {
        List<BlockPos> profile = List.of(pos(4, 0, 0), pos(2, 4, 0), pos(4, 8, 0));
        Set<BlockPos> blocks = collect(out -> Shapes.revolve(BlockPos.ZERO, pos(0, 1, 0), profile, 0, 1, out));

        Set<BlockPos> expected = new HashSet<>();
        for (int y = 0; y <= 8; y++) {
            double t = y / 8.0;
            double radius = 4 - 4 * t + 4 * t * t;
            for (int x = -4; x <= 4; x++) {
                for (int z = -4; z <= 4; z++) {
                    if (x * x + z * z <= radius * radius) {
                        expected.add(pos(x, y, z));
                    }
                }
            }
        }

        assertEquals(expected, blocks);
    }

    @Test
    void omittingBothPrecisionInputsKeepsTheVerticalSamplerButAnExplicitAxisCertifies() {
        var part = JsonParser.parseString("""
                {"shape":"revolve","center":[0,0,0],"points":[[4,0,0],[2,4,0],[4,8,0]]}
                """).getAsJsonObject();
        var sampled = new HashSet<BlockPos>();
        var reports = new java.util.ArrayList<Shapes.RevolutionReport>();
        var work = ShapeSteps.plan(part, sampled::add, reports::add);
        while (work.getAsBoolean()) {
        }
        assertTrue(reports.isEmpty());

        part.add("axisDirection", JsonParser.parseString("[0,1,0]"));
        var certified = new HashSet<BlockPos>();
        work = ShapeSteps.plan(part, certified::add, reports::add);
        while (work.getAsBoolean()) {
        }
        assertEquals(1, reports.size());
        assertTrue(reports.getFirst().maxOuterDeviation() <= 1);
        assertTrue(sampled.contains(pos(3, 1, 2)));
        assertFalse(certified.contains(pos(3, 1, 2)));
        for (var end : List.of(pos(4, 0, 0), pos(4, 8, 0))) {
            assertTrue(sampled.contains(end));
            assertTrue(certified.contains(end));
        }
    }

    @Test
    void cubicRevolutionMatchesAnalyticSlicesOnTheXAxis() {
        List<BlockPos> profile = List.of(pos(0, 1, 0), pos(4, 5, 0), pos(8, 5, 0), pos(12, 1, 0));
        Set<BlockPos> blocks = collect(out -> Shapes.revolve(BlockPos.ZERO, pos(1, 0, 0), profile, 0, 1, out));

        Set<BlockPos> expected = new HashSet<>();
        for (int x = 0; x <= 12; x++) {
            double t = x / 12.0;
            double radius = 1 + 12 * t * (1 - t);
            for (int y = -4; y <= 4; y++) {
                for (int z = -4; z <= 4; z++) {
                    if (y * y + z * z <= radius * radius) {
                        expected.add(pos(x, y, z));
                    }
                }
            }
        }

        assertEquals(expected, blocks);
    }

    @Test
    void exactRevolutionReportsFailingFaceWithoutEmittingPartialGeometry() {
        List<BlockPos> profile = List.of(pos(3, 0, 0), pos(3, 2, 0), pos(3, 4, 0));
        Set<BlockPos> blocks = new HashSet<>();
        var failure = assertThrows(IllegalArgumentException.class,
                () -> Shapes.revolve(BlockPos.ZERO, pos(0, 1, 0), profile, 1, 0.1, blocks::add));

        assertTrue(failure.getMessage().contains("outer face at ("));
        assertTrue(failure.getMessage().contains("deviation exceeds tolerance 0.1"));
        assertTrue(failure.getMessage().contains("proven lower bound"));
        assertThrows(IllegalArgumentException.class,
                () -> Shapes.revolve(BlockPos.ZERO, BlockPos.ZERO, profile, 1, 1, blocks::add));
        assertThrows(IllegalArgumentException.class,
                () -> Shapes.revolve(BlockPos.ZERO, pos(1, 1, 0),
                        List.of(pos(0, 0, 4), pos(6, 2, 4), pos(1, 4, 4)), 0, 1, blocks::add));
        assertTrue(blocks.isEmpty());
    }

    @Test
    void revolutionSeparatesUnresolvedPatchesFromProvedViolationsFurtherAlongTheBoundary() {
        var axis = pos(0, 1, 0);
        var profile = List.of(pos(3, 0, 0), pos(3, 2, 0), pos(3, 4, 0));
        var blocks = new HashSet<BlockPos>();

        // This cylinder's voxel faces deviate by less than 0.74, but the final corner patch bounds still straddle it.
        var unresolved = assertThrows(IllegalArgumentException.class,
                () -> Shapes.revolve(BlockPos.ZERO, axis, profile, 0, 0.74, blocks::add));
        assertTrue(unresolved.getMessage().contains("cannot certify tolerance 0.74"));
        assertTrue(unresolved.getMessage().contains("patch upper bound"));

        // At this tolerance a cap patch is inconclusive, but a side patch can prove a violation.
        var exceeded = assertThrows(IllegalArgumentException.class,
                () -> Shapes.revolve(BlockPos.ZERO, axis, profile, 0, 0.7075, blocks::add));
        assertTrue(exceeded.getMessage().contains("deviation exceeds tolerance 0.7075"));
        assertTrue(blocks.isEmpty());

        var work = RevolvedProfile.incremental(BlockPos.ZERO, axis, profile, 0, 0.7075, blocks::add, null);
        var staged = assertThrows(IllegalArgumentException.class, () -> {
            while (work.getAsBoolean()) {
            }
        });
        assertEquals(exceeded.getMessage(), staged.getMessage());
    }

    @Test
    void scheduledBrushKeepsBothDiagonalCrossingsAndOnlyEmitsFirstVisits() {
        var cells = new ArrayList<BlockPos>();
        emitScheduled("""
                {"shape":"brush","brush":"sphere","radius":0,"points":[[1,64,1],[0,64,0],[1,64,1]]}
                """, cells::add);
        assertEquals(List.of(pos(1, 64, 1), pos(0, 64, 1), pos(0, 64, 0), pos(1, 64, 0)), cells);
    }

    @Test
    void scheduledCuboidWithZeroWidthKeepsItsHalfHeightAndOverlapOrder() {
        var cells = new ArrayList<BlockPos>();
        emitScheduled("""
                {"shape":"brush","brush":"cuboid","radius":0,"height":2,"points":[[0,64,0],[0,63,0]]}
                """, cells::add);
        assertEquals(List.of(pos(0, 62, 0), pos(0, 63, 0), pos(0, 64, 0), pos(0, 65, 0),
                pos(0, 66, 0), pos(0, 61, 0)), cells);
    }

    @Test
    void scheduledBrushKeepsNativeBoundariesAboveImmediateDimensionLimits() {
        var disk = collect(out -> emitScheduled("""
                {"shape":"brush","brush":"disk","radius":129,"center":[0,300,0]}
                """, out));
        assertTrue(disk.contains(pos(-129, 300, 0)));
        assertTrue(disk.contains(pos(129, 300, 0)));
        assertFalse(disk.contains(pos(130, 300, 0)));

        var capsule = collect(out -> emitScheduled("""
                {"shape":"brush","brush":"capsule","radius":1,"height":129,"center":[0,300,0]}
                """, out));
        assertTrue(capsule.contains(pos(0, 170, 0)));
        assertTrue(capsule.contains(pos(0, 430, 0)));
        assertFalse(capsule.contains(pos(0, 431, 0)));
    }

    @Test
    void sweepTranslatesTheSameSectionAlongBendsAndReportsCoordinateOverflowBeforeEmission() {
        List<BlockPos> path = List.of(pos(0, 0, 0), pos(2, 0, 0), pos(2, 0, 2));
        List<BlockPos> section = List.of(BlockPos.ZERO, pos(0, 1, 0), pos(0, 1, 0), pos(-1, 0, 0));
        Set<BlockPos> blocks = new HashSet<>();
        Shapes.sweep(path, section, false, block -> assertTrue(blocks.add(block)));

        Set<BlockPos> expected = new HashSet<>();
        for (BlockPos point : List.of(BlockPos.ZERO, pos(1, 0, 0), pos(2, 0, 0), pos(2, 0, 1), pos(2, 0, 2))) {
            for (BlockPos offset : section) {
                expected.add(point.offset(offset.getX(), offset.getY(), offset.getZ()));
            }
        }

        assertEquals(expected, blocks);
        assertEquals(expected, collect(out -> Shapes.sweep(path.reversed(), section, false, out)));

        Set<BlockPos> partial = new HashSet<>();
        assertThrows(IllegalArgumentException.class, () -> Shapes.sweep(
                List.of(pos(Integer.MAX_VALUE - 1, 0, 0), pos(Integer.MAX_VALUE, 0, 0)),
                List.of(pos(1, 0, 0)), false, partial::add));
        assertTrue(partial.isEmpty());
    }

    @Test
    void sweepUsesBezierControlsAndKeepsTheSectionInWorldAlignment() {
        List<BlockPos> curve = List.of(pos(-4, 0, 0), pos(0, 6, 0), pos(4, 0, 0));
        List<BlockPos> section = List.of(BlockPos.ZERO, pos(0, 0, 2));
        Set<BlockPos> blocks = collect(out -> Shapes.sweep(curve, section, true, out));

        assertTrue(blocks.contains(pos(0, 3, 0)));
        assertTrue(blocks.contains(pos(0, 3, 2)));
        assertFalse(blocks.contains(pos(0, 6, 0)));
        assertEquals(blocks, collect(out -> Shapes.sweep(curve.reversed(), section, true, out)));
    }

    @Test
    void allShapesRejectExtremeWorkBeforeCallingTheSink() {
        Set<BlockPos> blocks = new HashSet<>();
        BlockPos low = pos(Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE);
        BlockPos high = pos(Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE);

        assertThrows(IllegalArgumentException.class, () -> Shapes.line(low, high, 1, 1, blocks::add));
        assertThrows(IllegalArgumentException.class,
                () -> Shapes.bezier(List.of(low, pos(0, 0, 0), high), 1, 1, blocks::add));
        assertThrows(IllegalArgumentException.class, () -> Shapes.box(low, high, 1, blocks::add));
        assertThrows(IllegalArgumentException.class,
                () -> Shapes.ellipsoid(pos(0, 0, 0), 1_000_000_000, 1_000_000_000, 1_000_000_000, 1, false,
                        blocks::add));
        assertThrows(IllegalArgumentException.class,
                () -> Shapes.revolve(pos(0, 0, 0),
                        List.of(pos(Integer.MAX_VALUE, 0, 0), pos(Integer.MAX_VALUE, 1, 0),
                                pos(Integer.MAX_VALUE, 2, 0)),
                        0, blocks::add));
        assertThrows(IllegalArgumentException.class,
                () -> Shapes.revolve(pos(0, 0, 0),
                        List.of(pos(1, 0, 0), pos(1, 100_000, 0), pos(1, 200_000, 0)), 0, blocks::add));
        assertTrue(blocks.isEmpty());
    }

    private static void emitBoxRegions(BlockPos from, BlockPos to, int shell, BlockBox tile, Consumer<BlockPos> out) {
        for (var region : Shapes.boxRegions(from, to, shell, tile)) {
            Shapes.positions(region).forEachRemaining(out);
        }
    }

    private static void emitScheduled(String part, Consumer<BlockPos> out) {
        var work = ShapeSteps.plan(JsonParser.parseString(part).getAsJsonObject(), out, null);
        while (work.getAsBoolean()) {
        }
    }

    private static Set<BlockPos> collect(Consumer<Consumer<BlockPos>> draw) {
        Set<BlockPos> blocks = new HashSet<>();
        draw.accept(blocks::add);
        return blocks;
    }

    private static BlockPos pos(int x, int y, int z) {
        return new BlockPos(x, y, z);
    }

    private static double cylinderDepth(double x, double y, double z) {
        double axial = (x + y) / Math.sqrt(2);
        double radial = Math.hypot((x - y) / Math.sqrt(2), z);
        double axialDepth = Math.min(axial, 6 * Math.sqrt(2) - axial);
        double radialDepth = 4 - radial;
        if (axialDepth >= 0 && radialDepth >= 0) {
            return Math.min(axialDepth, radialDepth);
        }

        return -Math.hypot(Math.min(axialDepth, 0), Math.min(radialDepth, 0));
    }

    private static Set<BlockPos> crossSection(Set<BlockPos> blocks, int y) {
        Set<BlockPos> section = new HashSet<>();
        for (BlockPos block : blocks) {
            if (block.getY() == y) {
                section.add(block);
            }
        }

        return section;
    }
}
