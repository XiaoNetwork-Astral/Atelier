package me.bluefunny.atelier.geometry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;

import com.google.gson.JsonParser;

import org.junit.jupiter.api.Test;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;

import me.bluefunny.atelier.axiom.CanvasPages;

final class CanvasStrokeTest {
    @Test
    void clippedHeadAndOverlappingStampsKeepFirstVisitOrder() {
        var area = BlockBox.of(BlockPos.ZERO, new BlockPos(2, 1, 0));
        var points = List.of(BlockPos.ZERO, new BlockPos(1, 0, 0), BlockPos.ZERO);
        // At the first stamp the corner (1,1,0) is already inside. The next stamp only adds the right column.
        var expected = List.of(BlockPos.ZERO, new BlockPos(1, 0, 0), new BlockPos(0, 1, 0),
                new BlockPos(1, 1, 0), new BlockPos(2, 0, 0), new BlockPos(2, 1, 0));
        assertEquals(expected, new ArrayList<>(new CanvasStroke(area, points, "sphere", 1, 1, 12)));
        assertEquals(expected, immediate("""
                {"radius":1,"brush":"sphere","points":[[0,0,0],[1,0,0],[0,0,0]]}
                """).stream().filter(area::contains).toList());
    }

    @Test
    void forwardAndReverseDiagonalsCrossXFirstIndependently() {
        var from = new BlockPos(0, 64, 0);
        var to = new BlockPos(1, 64, 1);
        var area = BlockBox.of(from, to);
        var forward = List.of(from, new BlockPos(1, 64, 0), to);
        var reverse = List.of(to, new BlockPos(0, 64, 1), from);
        assertEquals(forward, walk(List.of(from, to)));
        assertEquals(reverse, walk(List.of(to, from)));
        assertEquals(forward, new ArrayList<>(new CanvasStroke(area, List.of(from, to), "sphere", 0, 0, 4)));
        assertEquals(reverse, new ArrayList<>(new CanvasStroke(area, List.of(to, from), "sphere", 0, 0, 4)));
        assertEquals(reverse, immediate("""
                {"radius":0,"brush":"sphere","points":[[1,64,1],[0,64,0]]}
                """));
    }

    @Test
    void longDiagonalAndThreeAxisTiesTakeSeparateFaceSteps() {
        var start = BlockPos.ZERO;
        var turn = new BlockPos(3, 0, 3);
        var end = new BlockPos(4, 1, 4);
        assertEquals(List.of(start, new BlockPos(1, 0, 0), new BlockPos(1, 0, 1), new BlockPos(2, 0, 1),
                new BlockPos(2, 0, 2), new BlockPos(3, 0, 2), turn, new BlockPos(4, 0, 3),
                new BlockPos(4, 1, 3), end), walk(List.of(start, turn, turn, end)));
    }

    @Test
    void unevenSlopeCrossesBoundariesInTimeOrderNotAtRoundedSamples() {
        // For a 3:2 XZ jump, the crossing times are 1/6, 1/4, 1/2, 3/4, 5/6.
        var end = new BlockPos(3, 0, 2);
        assertEquals(List.of(BlockPos.ZERO, new BlockPos(1, 0, 0), new BlockPos(1, 0, 1),
                new BlockPos(2, 0, 1), new BlockPos(2, 0, 2), end), walk(List.of(BlockPos.ZERO, end)));
    }

    @Test
    void emptyPathAndStationaryCentersDoNotInventSteps() {
        var empty = CanvasStroke.path(List.of());
        assertFalse(empty.hasNext());
        assertThrows(NoSuchElementException.class, empty::next);
        assertEquals(List.of(BlockPos.ZERO), walk(List.of(BlockPos.ZERO, BlockPos.ZERO, BlockPos.ZERO)));

        var area = BlockBox.of(BlockPos.ZERO, BlockPos.ZERO);
        assertThrows(IllegalArgumentException.class,
                () -> new CanvasStroke(area, List.of(), "sphere", 0, 0, 1));
        assertThrows(IllegalArgumentException.class,
                () -> new CanvasStroke(area, List.of(BlockPos.ZERO.east()), "sphere", 0, 0, 1));
        assertEquals(List.of(BlockPos.ZERO), new ArrayList<>(
                new CanvasStroke(area, List.of(BlockPos.ZERO, BlockPos.ZERO), "sphere", 0, 0, 1)));
        assertEquals(List.of(BlockPos.ZERO), immediate("""
                {"radius":0,"brush":"sphere","points":[[0,0,0]]}
                """));
    }

    @Test
    void zeroRadiusSphereWalksAVerticalLineAndZeroWidthCuboidStampsOne() {
        var center = new BlockPos(0, 64, 0);
        var low = new BlockPos(0, 62, 0);
        var high = new BlockPos(0, 66, 0);
        var expected = List.of(low, new BlockPos(0, 63, 0), center, new BlockPos(0, 65, 0), high);
        var area = BlockBox.of(low.offset(-1, 0, -1), high.offset(1, 0, 1));

        assertEquals(expected, new ArrayList<>(new CanvasStroke(area, List.of(low, high), "sphere", 0, 0, 45)));
        assertEquals(expected, new ArrayList<>(new CanvasStroke(area, List.of(center), "cuboid", 0, 2, 45)));
        assertEquals(expected, immediate("""
                {"radius":0,"height":2,"brush":"cuboid","center":[0,64,0]}
                """));
    }

    @Test
    void nativeBrushesHaveDistinctExactLayersAndHalfHeights() {
        String nine = "#########";
        String cross = ".#.###.#.";
        String axis = "....#....";
        assertStamp("sphere", 1, cross, nine, cross);
        assertStamp("cube", 1, nine, nine, nine);
        assertStamp("octahedron", 1, axis, cross, axis);
        assertStamp("cylinder", 2, nine, nine, nine, nine, nine);
        assertStamp("capsule", 2, cross, nine, nine, nine, nine, nine, cross);
        assertStamp("cone", 2, axis, axis, nine, axis, axis);
        assertStamp("cylinder", 0, nine);
        assertStamp("capsule", 0, cross, nine, cross);
    }

    @Test
    void canvasBudgetsWorkspacePathVisitsAndMembershipSeparately() {
        var start = BlockPos.ZERO;
        var next = new BlockPos(1, 0, 0);
        var last = new BlockPos(2, 0, 0);
        var area = BlockBox.of(start, last);
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> new CanvasStroke(area, List.of(start), "sphere", 0, 0, 2))
                .getMessage().contains("workspace"));
        var oversized = BlockBox.of(new BlockPos(0, Integer.MIN_VALUE, 0), new BlockPos(0, Integer.MAX_VALUE, 0));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> new CanvasStroke(oversized, List.of(start), "sphere", 0, 0, 3))
                .getMessage().contains("workspace"));

        var retrace = List.of(start, next, start);
        var pair = BlockBox.of(start, next);
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> new CanvasStroke(pair, retrace, "sphere", 0, 0, 2))
                .getMessage().contains("stroke path"));
        assertEquals(List.of(start, next),
                new ArrayList<>(new CanvasStroke(pair, retrace, "sphere", 0, 0, 3)));

        var points = List.of(start, next);
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> new CanvasStroke(area, points, "cube", 1, 1, 4))
                .getMessage().contains("Brush membership"));
        assertEquals(List.of(start, next, last),
                new ArrayList<>(new CanvasStroke(area, points, "cube", 1, 1, 5)));
    }

    @Test
    void immediateBrushRejectsEmptyAndOverBudgetWithoutEmitting() {
        var emitted = new ArrayList<BlockPos>();
        var empty = JsonParser.parseString("""
                {"radius":0,"brush":"sphere","points":[]}
                """).getAsJsonObject();
        var large = JsonParser.parseString("""
                {"radius":64,"brush":"cube","center":[0,0,0]}
                """).getAsJsonObject();
        assertTrue(assertThrows(IllegalArgumentException.class, () -> NativeBrush.emit(empty, emitted::add))
                .getMessage().contains("path needs"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> NativeBrush.emit(large, emitted::add))
                .getMessage().contains("candidate checks"));
        assertTrue(emitted.isEmpty());
    }

    @Test
    void unionsAndSubtractionsKeepFirstVisitOrderWithinTheWorkspace() {
        var origin = new BlockPos(-3, 0, 0);
        var last = origin.offset(6, 0, 0);
        var other = last.west();
        var area = BlockBox.of(origin, last);
        var cells = new CanvasStroke(area, List.of(origin), "cube", 1, 1, CanvasPages.OPERATIONS);
        assertTrue(cells.addAll(List.of(last, origin, other)));
        assertEquals(List.of(origin, origin.east(), last, other), new ArrayList<>(cells));

        assertTrue(cells.removeAll(List.of(last, origin.west())));
        assertEquals(List.of(origin, origin.east(), other), new ArrayList<>(cells));
        assertTrue(cells.retainAll(List.of(other)));
        assertEquals(List.of(other), new ArrayList<>(cells));

        assertThrows(IllegalArgumentException.class, () -> cells.add(last.east()));
        assertEquals(List.of(other), new ArrayList<>(cells));
    }

    @Test
    void aStrokeCanGainCellsAfterSubtractionEmptiesIt() {
        var area = BlockBox.of(BlockPos.ZERO, BlockPos.ZERO.east());
        var cells = new CanvasStroke(area, List.of(BlockPos.ZERO), "cube", 1, 1, CanvasPages.OPERATIONS);
        cells.removeAll(List.of(BlockPos.ZERO, BlockPos.ZERO.east()));
        assertTrue(cells.isEmpty());
        cells.addAll(List.of(area.max()));
        assertEquals(List.of(area.max()), new ArrayList<>(cells));
    }

    @Test
    void aSingleLargeBrushMaySpanManyTransportPages() {
        var center = new BlockPos(0, 100, 0);
        var area = BlockBox.of(center.offset(-17, -17, -17), center.offset(17, 17, 17));
        var visited = new CanvasStroke(area, List.of(center), "cube", 18, 18, CanvasPages.OPERATIONS);
        assertEquals(35 * 35 * 35, visited.size());
        assertThrows(IllegalArgumentException.class,
                () -> new CanvasStroke(area, List.of(center), "cube", 18, 18, 1024));
    }

    private static List<BlockPos> walk(List<BlockPos> points) {
        var output = new ArrayList<BlockPos>();
        CanvasStroke.path(points).forEachRemaining(output::add);
        return output;
    }

    private static List<BlockPos> immediate(String brush) {
        var output = new ArrayList<BlockPos>();
        NativeBrush.emit(JsonParser.parseString(brush).getAsJsonObject(), output::add);
        return output;
    }

    private static void assertStamp(String brush, int height, String... layers) {
        var center = new BlockPos(0, 64, 0);
        var area = BlockBox.of(center.offset(-2, -4, -2), center.offset(2, 4, 2));
        var expected = new ArrayList<BlockPos>();
        for (int layer = 0; layer < layers.length; layer++) {
            for (int cell = 0; cell < 9; cell++) {
                if (layers[layer].charAt(cell) == '#') {
                    expected.add(center.offset(cell % 3 - 1, layer - layers.length / 2, cell / 3 - 1));
                }
            }
        }
        assertEquals(expected, new ArrayList<>(new CanvasStroke(area, List.of(center), brush, 1, height, 225)), brush);
        assertEquals(expected, immediate("""
                {"radius":1,"height":%d,"brush":"%s","center":[0,64,0]}
                """.formatted(height, brush)), brush);
    }
}
