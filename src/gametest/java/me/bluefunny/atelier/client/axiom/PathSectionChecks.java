package me.bluefunny.atelier.client.axiom;

import static me.bluefunny.atelier.client.axiom.CanvasExamples.canvas;
import static me.bluefunny.atelier.client.axiom.CanvasExamples.changes;
import static me.bluefunny.atelier.client.axiom.CanvasExamples.config;
import static me.bluefunny.atelier.client.axiom.CanvasExamples.reject;

import java.util.HashMap;
import java.util.Map;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.Half;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.minecraft.world.level.block.state.properties.StairsShape;

import me.bluefunny.atelier.axiom.AxiomTool;

/** Independent coordinates and states for the oriented path sections. */
public final class PathSectionChecks {
    private static final BlockState STONE = Blocks.STONE.defaultBlockState();
    private static final BlockState GOLD = Blocks.GOLD_BLOCK.defaultBlockState();
    private static final BlockState LOG = Blocks.OAK_LOG.defaultBlockState();
    private static final BlockState STAIR = Blocks.OAK_STAIRS.defaultBlockState();
    private static final BlockState CHEST = Blocks.CHEST.defaultBlockState();
    private static final String TWO_CELL_TEMPLATE = """
            {"section":"template","points":[[0,10,0],[0,10,3]],"spacing":2,
             "source":{"from":[8,10,8],"to":[8,10,9]}}
            """;

    private PathSectionChecks() {
    }

    public static void run() {
        CanvasExamples.verify(PathSectionChecks::ribbonStraight, PathSectionChecks::ribbonBend,
                PathSectionChecks::ribbonPitch, PathSectionChecks::zeroRadius, PathSectionChecks::stairs,
                PathSectionChecks::slabs, PathSectionChecks::templateTurn, PathSectionChecks::templatePitch,
                PathSectionChecks::templateLoop, PathSectionChecks::templateAir, PathSectionChecks::shapeRejections,
                PathSectionChecks::templateRejections, PathSectionChecks::widthProfile);
    }

    private static void widthProfile() {
        // Inserting a control at x=1 cannot reset a whole-path easing curve.
        var whole = fixture(Map.of());
        path(whole, """
                {"points":[[0,10,0],[1,10,0],[8,10,0]],"section":"ribbon","endRadius":3,
                 "block":"stone","radiusEasing":"in"}
                """);
        widths(whole, 0, 0, 0, 0, 0, 1, 1, 2, 3);
        var individual = fixture(Map.of());
        path(individual, """
                {"points":[[0,10,0],[4,10,0],[8,10,0]],"section":"ribbon","pointRadii":[0,3,0],
                 "block":"stone","radiusEasing":["out","in"]}
                """);
        widths(individual, 0, 1, 2, 2, 3, 2, 2, 1, 0);
        rejected(fixture(Map.of()), """
                {"points":[[0,10,0],[1,10,0],[1,10,2]],"block":"stone","looped":true,
                 "radiusEasing":["smooth","linear"]}
                """, "including closure");
        rejected(fixture(Map.of()), """
                {"points":[[0,10,0],[4,10,0]],"rasterization":"bresenham","block":"stone","radiusEasing":"in"}
                """, "multi-point DDA");
        rejected(fixture(Map.of()), """
                {"section":"template","points":[[0,10,0],[4,10,0]],"radiusEasing":"smooth",
                 "source":{"from":[8,10,8],"to":[8,10,9]}}
                """, "radiusEasing requires a material section");
    }

    private static void widths(Canvas canvas, int... radii) {
        var expected = new HashMap<BlockPos, BlockState>();
        for (int x = 0; x < radii.length; x++) {
            for (int z = -radii[x]; z <= radii[x]; z++) {
                expected.put(p(x, 10, z), STONE);
            }
        }
        changes(canvas, expected);
    }

    private static void ribbonStraight() {
        var c = fixture(Map.of());
        path(c, """
                {"points":[[0,10,0],[2,10,0]],"section":"ribbon","radius":1,"thickness":2,
                 "block":"stone","pointBlocks":[null,"gold_block"]}
                """);
        var expected = new HashMap<BlockPos, BlockState>();
        for (int x = 0; x <= 2; x++) {
            for (int y = 10; y <= 11; y++) {
                for (int z = -1; z <= 1; z++) {
                    expected.put(p(x, y, z), x == 2 ? GOLD : STONE);
                }
            }
        }
        changes(c, expected);
    }

    private static void ribbonBend() {
        var c = fixture(Map.of());
        path(c, """
                {"points":[[0,10,0],[3,10,0],[3,10,3]],"section":"ribbon","radius":2,"block":"stone"}
                """);
        var expected = new HashMap<BlockPos, BlockState>();
        for (int x = 0; x <= 3; x++) {
            for (int z = -2; z <= 2; z++) {
                expected.put(p(x, 10, z), STONE);
            }
        }
        for (int x = 1; x <= 5; x++) {
            for (int z = 0; z <= 3; z++) {
                expected.put(p(x, 10, z), STONE);
            }
        }
        // The only extra integer center in the round exterior corner is one step out on each axis.
        expected.put(p(4, 10, -1), STONE);
        changes(c, expected);
    }

    private static void ribbonPitch() {
        var c = fixture(Map.of());
        path(c, """
                {"points":[[0,10,0],[2,12,0]],"section":"ribbon","radius":1,"block":"stone"}
                """);
        changes(c, Map.ofEntries(
                Map.entry(p(0, 10, -1), STONE), Map.entry(p(0, 10, 0), STONE), Map.entry(p(0, 10, 1), STONE),
                Map.entry(p(1, 11, -1), STONE), Map.entry(p(1, 11, 0), STONE), Map.entry(p(1, 11, 1), STONE),
                Map.entry(p(2, 12, -1), STONE), Map.entry(p(2, 12, 0), STONE), Map.entry(p(2, 12, 1), STONE),
                Map.entry(p(1, 10, 0), STONE), Map.entry(p(2, 11, 0), STONE)));
    }

    private static void zeroRadius() {
        var one = fixture(Map.of());
        path(one, """
                {"points":[[0,10,0]],"section":"ribbon","radius":0,"thickness":3,"block":"stone"}
                """);
        changes(one, Map.of(p(0, 10, 0), STONE, p(0, 11, 0), STONE, p(0, 12, 0), STONE));
        var rolled = fixture(Map.of());
        path(rolled, """
                {"points":[[0,10,0]],"section":"ribbon","radius":0,"thickness":3,"roll":90,"block":"stone"}
                """);
        changes(rolled, Map.of(p(0, 10, 0), STONE, p(-1, 10, 0), STONE, p(-2, 10, 0), STONE));
        var many = fixture(Map.of());
        path(many, """
                {"points":[[0,10,0],[2,10,0]],"section":"ribbon","radius":0,"thickness":3,"block":"stone"}
                """);
        changes(many, Map.of(p(0, 10, 0), STONE, p(1, 10, 0), STONE, p(2, 10, 0), STONE));
    }

    private static void stairs() {
        var c = fixture(Map.of());
        path(c, """
                {"points":[[-2,10,0],[0,12,0],[0,10,2]],"section":"stairs",
                 "block":"oak_stairs[facing=west,half=top,shape=outer_left,waterlogged=true]"}
                """);
        var stair = STAIR.setValue(StairBlock.HALF, Half.TOP).setValue(StairBlock.SHAPE, StairsShape.OUTER_LEFT)
                .setValue(BlockStateProperties.WATERLOGGED, true);
        var east = stair.setValue(StairBlock.FACING, Direction.EAST);
        var north = stair.setValue(StairBlock.FACING, Direction.NORTH);
        changes(c, Map.of(p(-2, 10, 0), east, p(-1, 11, 0), east, p(0, 12, 0), east,
                p(0, 11, 1), north, p(0, 10, 2), north));
    }

    private static void slabs() {
        var c = fixture(Map.of());
        path(c, """
                {"points":[[0,10,0],[4,12,0]],"section":"slabs","block":"stone_slab[type=top,waterlogged=true]"}
                """);
        var top = Blocks.STONE_SLAB.defaultBlockState().setValue(BlockStateProperties.SLAB_TYPE, SlabType.TOP)
                .setValue(BlockStateProperties.WATERLOGGED, true);
        var bottom = top.setValue(BlockStateProperties.SLAB_TYPE, SlabType.BOTTOM);
        changes(c, Map.of(p(0, 10, 0), bottom, p(1, 10, 0), top, p(2, 11, 0), bottom,
                p(3, 11, 0), top, p(4, 12, 0), bottom));
    }

    private static void templateTurn() {
        var zLog = LOG.setValue(BlockStateProperties.AXIS, Direction.Axis.Z);
        var xLog = LOG.setValue(BlockStateProperties.AXIS, Direction.Axis.X);
        var south = STAIR.setValue(StairBlock.FACING, Direction.SOUTH).setValue(StairBlock.HALF, Half.TOP);
        var east = south.setValue(StairBlock.FACING, Direction.EAST);
        var excluded = p(11, 10, 8);
        var c = canvas(p(-2, 8, -3), p(12, 14, 9),
                Map.of(p(8, 10, 8), GOLD, p(10, 10, 8), zLog, p(12, 10, 8), south, excluded, CHEST),
                Map.of(excluded, Canvas.ENTITY_PRESENT));
        c.filter(pos -> pos.getX() <= 5 && !pos.equals(p(4, 10, 4)));
        path(c, """
                {"points":[[0,10,0],[2,10,0],[2,10,5]],"section":"template","spacing":3,
                 "source":{"from":[8,10,8],"to":[12,11,8]},
                 "sourceSelector":{"op":"box_select","config":{"box":{"from":[8,10,8],"to":[12,10,8]}},
                 "steps":[{"combine":"subtract","op":"box_select","config":{"box":{"from":[11,10,8]}}}]}}
                """);
        // Arc offsets 0, 3 and 6 yield centers (0,0), (2,1) and (2,4) in X/Z.
        changes(c, Map.of(p(0, 10, 2), GOLD, p(0, 10, 0), xLog, p(0, 10, -2), east,
                p(0, 10, 1), GOLD, p(2, 10, 1), zLog, p(4, 10, 1), south,
                p(0, 10, 4), GOLD, p(2, 10, 4), zLog));
        count(c, "templateCells", 3);
        count(c, "templateStations", 3);
    }

    private static void templatePitch() {
        var zLog = LOG.setValue(BlockStateProperties.AXIS, Direction.Axis.Z);
        var yLog = LOG.setValue(BlockStateProperties.AXIS, Direction.Axis.Y);
        var c = fixture(Map.of(p(8, 10, 8), GOLD, p(8, 10, 9), zLog));
        path(c, """
                {"points":[[0,10,0],[0,14,2]],"section":"template","spacing":3,
                 "source":{"from":[8,10,8],"to":[8,10,9]}}
                """);
        // One unit forward projects to 2/sqrt(5) up and 1/sqrt(5) south, including for the log axis.
        changes(c, Map.of(p(0, 10, 0), GOLD, p(0, 11, 0), yLog, p(0, 13, 1), GOLD, p(0, 14, 2), yLog));
    }

    private static void templateLoop() {
        var c = fixture(Map.of(p(8, 10, 8), GOLD));
        path(c, """
                {"points":[[0,10,0],[3,10,0],[3,10,4]],"looped":true,"section":"template","spacing":3,
                 "source":{"from":[8,10,8],"to":[8,10,8]}}
                """);
        // The 3, 4, 5 triangle has stations at 0, 3, 6 and 9, not a second stamp at its seam.
        changes(c, Map.of(p(0, 10, 0), GOLD, p(3, 10, 0), GOLD, p(3, 10, 3), GOLD, p(2, 10, 2), GOLD));
        count(c, "templateStations", 4);
    }

    private static void templateAir() {
        var source = p(9, 10, 8);
        var origin = p(0, 10, 0);
        var c = fixture(Map.of(source, GOLD, origin, STONE));
        path(c, """
                {"points":[[0,10,0]],"section":"template","air":true,
                 "source":{"from":[8,10,8],"to":[9,10,8]}}
                """);
        changes(c, Map.of(origin, Canvas.AIR, p(1, 10, 0), GOLD));
        var sparse = fixture(Map.of(source, GOLD, origin, STONE));
        path(sparse, """
                {"points":[[0,10,0]],"section":"template","air":true,
                 "source":{"from":[8,10,8],"to":[9,10,8]},
                 "sourceSelector":{"op":"box_select","config":{"box":{"from":[9,10,8]}}}}
                """);
        changes(sparse, Map.of(p(1, 10, 0), GOLD));
        var empty = fixture(Map.of(source, GOLD, origin, STONE));
        path(empty, """
                {"points":[[0,10,0]],"section":"template","air":true,
                 "source":{"from":[8,10,8],"to":[9,10,8]},
                 "sourceSelector":{"op":"box_select","config":{"box":{"from":[0,10,0]}}}}
                """);
        changes(empty, Map.of());
        count(empty, "templateCells", 0);
    }

    private static void shapeRejections() {
        rejected(fixture(Map.of()), """
                {"points":[[0,10,0],[3,10,0]],"section":"ribbon","rasterization":"bresenham","block":"stone"}
                """, "centerline only");
        rejected(fixture(Map.of()), """
                {"points":[[0,10,0],[2,10,0],[3,12,0]],"section":"stairs","block":"oak_stairs"}
                """, "too steep");
        rejected(fixture(Map.of()), """
                {"points":[[0,10,0],[2,11,0]],"section":"slabs","block":"stone_slab[type=double]"}
                """, "single-slab materials");
        rejected(fixture(Map.of()), """
                {"points":[[0,10,0],[2,11,0]],"section":"slabs","roll":30,"block":"stone_slab"}
                """, "ribbon section");
        rejected(canvas(p(0, 10, 0), p(2, 10, 0), Map.of()), """
                {"points":[[0,10,0],[2,10,0]],"section":"ribbon","radius":1,"block":"stone"}
                """, "Include");
    }

    private static void templateRejections() {
        var first = p(8, 10, 8);
        var second = p(8, 10, 9);
        var destination = p(0, 10, 3);
        var min = p(-3, 8, -3);
        var max = p(12, 14, 12);
        rejected(canvas(min, max, Map.of(first, STONE, second, CHEST), Map.of(second, Canvas.ENTITY_PRESENT)),
                TWO_CELL_TEMPLATE, "Template source contains a block entity");
        rejected(canvas(min, max, Map.of(first, STONE, second, GOLD, destination, CHEST),
                Map.of(destination, Canvas.ENTITY_PRESENT)), TWO_CELL_TEMPLATE,
                "Template destination contains a block entity");
        rejected(canvas(min, max, Map.of(first, STONE), Map.of(second, Canvas.ENTITY_UNKNOWN)),
                TWO_CELL_TEMPLATE, "presence is unverified");
        rejected(fixture(Map.of(first, STONE, second, STAIR)), """
                {"points":[[0,10,0],[0,10,2],[0,12,4]],"section":"template","spacing":2,
                 "source":{"from":[8,10,8],"to":[8,10,9]}}
                """, "Cannot pitch");
        rejected(fixture(Map.of(first, STONE, second, GOLD)), """
                {"points":[[0,10,0],[0,10,3]],"section":"template","spacing":1,
                 "source":{"from":[8,10,8],"to":[8,10,9]}}
                """, "Conflicting template repetitions");
        rejected(fixture(Map.of()), """
                {"points":[[0,10,0]],"section":"template","sourceSelector":{"op":"box_select","config":{}}}
                """, "explicit source");
        rejected(fixture(Map.of()), """
                {"points":[[0,10,0]],"section":"template","block":"stone",
                 "source":{"from":[8,10,8],"to":[8,10,9]}}
                """, "block requires a material section");
        rejected(fixture(Map.of()), """
                {"points":[[0,10,0]],"section":"template","extendToGround":true,
                 "source":{"from":[8,10,8],"to":[8,10,9]}}
                """, "extendToGround does not support");
    }

    private static Canvas fixture(Map<BlockPos, BlockState> states) {
        return canvas(p(-3, 8, -3), p(12, 14, 12), states);
    }

    private static BlockPos p(int x, int y, int z) {
        return new BlockPos(x, y, z);
    }

    private static void path(Canvas c, String options) {
        Geometry.apply(c, AxiomTool.PATH, config(options));
    }

    private static void rejected(Canvas c, String options, String reason) {
        reject(() -> path(c, options), reason);
        changes(c, Map.of());
    }

    private static void count(Canvas c, String key, int expected) {
        var report = c.report();
        if (report == null || !report.has(key) || report.get(key).getAsInt() != expected) {
            throw new AssertionError("Expected " + key + " = " + expected + ", got " + report);
        }
    }
}
