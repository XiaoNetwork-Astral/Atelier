package me.bluefunny.atelier.geometry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.function.Consumer;

import com.google.gson.JsonParser;

import org.junit.jupiter.api.Test;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;

final class ScratchShapeTest {
    private static final BlockBox BOUNDS = BlockBox.of(BlockPos.ZERO, new BlockPos(1023, 381, 1023));

    private static void compare(String part, Consumer<Consumer<BlockPos>> build) {
        var expected = new HashSet<BlockPos>();
        build.accept(expected::add);
        var result = new HashSet<BlockPos>();
        var work = ScratchShape.write(JsonParser.parseString(part).getAsJsonObject(), BOUNDS, result::add);
        int slices = 0;
        while (work.getAsBoolean()) {
            assertTrue(++slices < 10000);
        }

        assertEquals(expected, result);
    }

    @Test
    void incrementalShellsAndCurvesMatchBuildGeometry() {
        var center = new BlockPos(32, 32, 32);
        for (int shell : List.of(0, 1, 4, 25)) {
            for (boolean dome : List.of(true, false)) {
                String name = dome ? "dome" : "ellipsoid";
                compare("{'shape':'" + name + "','radii':[28,17,24],'center':[32,32,32],'shell':" + shell + "}",
                        sink -> Shapes.ellipsoid(center, 28, 17, 24, shell, dome, sink));
            }

            var profile = List.of(new BlockPos(36, 12, 32), new BlockPos(44, 28, 32), new BlockPos(36, 45, 32));
            String part = "{'shape':'revolve','points':[[36,12,32],[44,28,32],[36,45,32]],"
                    + "'center':[32,32,32],'shell':" + shell;
            compare(part + "}", sink -> Shapes.revolve(center, profile, shell, sink));
            var axis = new BlockPos(0, 1, 0);
            compare(part + ",'axisDirection':[0,1,0]}",
                    sink -> Shapes.revolve(center, axis, profile, shell, 1, sink));
        }

        var points = List.of(new BlockPos(55, 10, 8), new BlockPos(41, 5, 23), new BlockPos(8, 39, 30));
        compare("{'shape':'bezier','points':[[55,10,8],[41,5,23],[8,39,30]],'width':5,'height':3}",
                sink -> Shapes.bezier(points, 5, 3, sink));
        compare("{'shape':'sweep','points':[[55,10,8],[41,5,23],[8,39,30]],'section':[[0,1,0],[0,0,1]]}",
                sink -> Shapes.sweep(points, List.of(new BlockPos(0, 1, 0), new BlockPos(0, 0, 1)), false, sink));
    }

    @Test
    void successiveSolidAndHollowProfilesReportOnlyTheirOwnFaces() {
        var axis = new BlockPos(0, 1, 0);
        var profile = List.of(new BlockPos(4, -5, 0), new BlockPos(4, 0, 0), new BlockPos(4, 5, 0));
        for (int shell : List.of(0, 1, 4, 25, 1, 0)) {
            var blocks = new HashSet<BlockPos>();
            var report = Shapes.revolve(BlockPos.ZERO, axis, profile, shell, 1, blocks::add);
            assertEquals(blocks.size(), report.blocks());
            assertTrue(blocks.contains(report.outerAt()));
            assertEquals(shell == 1, report.maxInnerDeviation() != null);
            assertEquals(shell == 1, report.innerAt() != null);
            if (report.innerAt() != null) {
                assertTrue(blocks.contains(report.innerAt()));
            }
        }
    }

    @Test
    void stagedProfileMeasuresBothSurfacesInTheOriginalOrder() {
        var axis = new BlockPos(1, 2, 0);
        var points = List.of(new BlockPos(1, -5, 3), new BlockPos(5, 0, 3), new BlockPos(4, 6, 2));
        for (int shell : List.of(0, 1, 2)) {
            var expected = new ArrayList<BlockPos>();
            var report = Shapes.revolve(BlockPos.ZERO, axis, points, shell, 1, expected::add);
            var actual = new ArrayList<BlockPos>();
            var reports = new ArrayList<Shapes.RevolutionReport>();
            var work = RevolvedProfile.incremental(BlockPos.ZERO, axis, points, shell, 1, actual::add, reports::add);
            while (work.getAsBoolean()) {
                assertTrue(reports.isEmpty());
            }
            assertEquals(expected, actual);
            assertEquals(List.of(report), reports);
        }
    }

    @Test
    void largeFormalEllipsoidAndSweepKeepTheirFullCoordinates() {
        var part = JsonParser.parseString("""
                {"shape":"ellipsoid","center":[1,1,1],"radii":[200,1,0]}
                """).getAsJsonObject();
        var points = new HashSet<BlockPos>();
        var work = ShapeSteps.plan(part, points::add, null);
        while (work.getAsBoolean()) {
            // Count distinct cells only after every slice.
        }
        assertEquals(403, points.size());
        assertTrue(points.contains(new BlockPos(-199, 1, 1)));
        assertTrue(points.contains(new BlockPos(201, 1, 1)));

        var path = JsonParser.parseString("""
                {"shape":"sweep","points":[],"section":[[1,1,1]]}
                """).getAsJsonObject();
        for (int i = 0; i <= 96; i++) {
            path.getAsJsonArray("points").add(JsonParser.parseString("[" + i + ",0,0]"));
        }
        points.clear();
        work = ShapeSteps.plan(path, points::add, null);
        while (work.getAsBoolean()) {
            // Repeated endpoints coalesce in the section index.
        }
        assertEquals(97, points.size());
        assertTrue(points.contains(new BlockPos(97, 1, 1)));
    }

    @Test
    void giantShapesYieldBeforeMaterializingTheirWholeVolume() {
        for (String shape : List.of(
                "{'shape':'ellipsoid','radii':[511,180,511],'center':[512,190,512]}",
                "{'shape':'line','from':[512,0,0],'to':[512,0,1023],'width':1023,'height':382}",
                "{'shape':'revolve','center':[512,0,512],'points':[[1023,0,512],[1023,128,512],[1023,381,512]]}",
                "{'shape':'box','from':[0,0,0],'to':[1023,381,1023]}")) {
            int[] count = {0};
            var work = ScratchShape.write(JsonParser.parseString(shape).getAsJsonObject(), BOUNDS,
                    pos -> count[0]++);
            assertTrue(work.getAsBoolean());
            assertTrue(count[0] <= 4096);
        }
    }

    @Test
    void aLongProfileCanYieldDuringSubdivision() {
        var part = JsonParser.parseString("""
                {"shape":"revolve","center":[0,1,1],"axisDirection":[1,0,0],
                "points":[[0,2,1],[0,2,1],[10000,2,1]]}
                """).getAsJsonObject();
        var large = BlockBox.of(BlockPos.ZERO, new BlockPos(10000, 2, 2));
        int[] count = {0};
        var work = ScratchShape.write(part, large, pos -> {
            assertTrue(large.contains(pos));
            count[0]++;
        });
        // This profile requires 8192 segments and has a five-cell cross-section from end to end.
        int slices = 0;
        while (work.getAsBoolean()) {
            assertTrue(++slices < 10000);
        }
        assertTrue(slices > 4);
        assertEquals(50005, count[0]);
    }

    @Test
    void largeDomeFitsWithoutReservingSpaceBelowItsEquator() {
        String shape = "{'shape':'dome','center':[512,0,512],'radii':[200,12,200]}";
        int[] count = {0};
        var work = ScratchShape.write(JsonParser.parseString(shape).getAsJsonObject(), BOUNDS, pos -> count[0]++);
        int slices = 0;
        while (work.getAsBoolean()) {
            assertTrue(++slices < 10000);
        }

        assertTrue(count[0] > 1_000_000);
        var full = JsonParser.parseString(shape.replace("dome", "ellipsoid")).getAsJsonObject();
        assertThrows(IllegalArgumentException.class, () -> ScratchShape.write(full, BOUNDS, pos -> {
        }));
    }
}
