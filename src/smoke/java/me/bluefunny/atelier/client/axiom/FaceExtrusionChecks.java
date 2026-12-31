package me.bluefunny.atelier.client.axiom;

import static me.bluefunny.atelier.client.axiom.CanvasExamples.canvas;
import static me.bluefunny.atelier.client.axiom.CanvasExamples.changes;
import static me.bluefunny.atelier.client.axiom.CanvasExamples.config;
import static me.bluefunny.atelier.client.axiom.CanvasExamples.reject;

import java.util.Map;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.RotatedPillarBlock;
import net.minecraft.world.level.block.state.BlockState;

import me.bluefunny.atelier.axiom.AxiomTool;
import me.bluefunny.atelier.axiom.CanvasPages;

final class FaceExtrusionChecks {
    private static final BlockPos MIN = new BlockPos(-2, 8, -2);
    private static final BlockPos MAX = new BlockPos(5, 14, 2);
    private static final BlockPos HIT = new BlockPos(0, 10, 0);
    private static final BlockState AIR = Canvas.AIR;
    private static final BlockState STONE = Blocks.STONE.defaultBlockState();
    private static final BlockState GOLD = Blocks.GOLD_BLOCK.defaultBlockState();
    private static final BlockState WATER = Blocks.WATER.defaultBlockState();
    private static final BlockState LOG_X = Blocks.OAK_LOG.defaultBlockState()
            .setValue(RotatedPillarBlock.AXIS, Direction.Axis.X);
    private static final BlockState LOG_Z = LOG_X.setValue(RotatedPillarBlock.AXIS, Direction.Axis.Z);

    private FaceExtrusionChecks() {
    }

    static void run() {
        CanvasExamples.verify(
                FaceExtrusionChecks::columns,
                FaceExtrusionChecks::displacement,
                FaceExtrusionChecks::comparisons,
                FaceExtrusionChecks::corners,
                FaceExtrusionChecks::builder,
                FaceExtrusionChecks::selectorsAndRejections,
                FaceExtrusionChecks::unknownBoundaries,
                FaceExtrusionChecks::entityProtection);
    }

    private static void columns() {
        var next = HIT.east();
        var c = scene(Map.of(HIT, STONE, HIT.above(2), GOLD, next, STONE));
        editor(c, ", 'count':4");
        changes(c, Map.of(HIT.above(), STONE, next.above(), STONE, next.above(2), STONE,
                next.above(3), STONE, next.above(4), STONE));

        c = scene(Map.of(HIT, STONE, HIT.below(), GOLD, HIT.below(2), STONE));
        editor(c, ", 'shrink':true, 'count':3");
        changes(c, Map.of(HIT, AIR));

        var logs = Map.of(HIT, LOG_X, HIT.below(), LOG_Z, HIT.below(2), LOG_X);
        c = scene(logs);
        editor(c, ", 'shrink':true, 'count':3");
        changes(c, Map.of(HIT, AIR, HIT.below(), AIR, HIT.below(2), AIR));

        c = scene(logs);
        editor(c, ", 'shrink':true, 'count':3, 'sourceMatch':'oak_log[axis=x]'");
        changes(c, Map.of(HIT, AIR));

        c = scene(Map.of(HIT, LOG_X, next, LOG_Z, next.east(), LOG_X));
        editor(c, ", 'sourceMatch':'oak_log[axis=x]'");
        changes(c, Map.of(HIT.above(), LOG_X));
    }

    private static void displacement() {
        var c = scene(Map.of(HIT, LOG_X));
        editor(c, ", 'count':4, 'displace':true");
        changes(c, Map.of(HIT, AIR, HIT.above(), LOG_X));

        c = scene(Map.of(HIT, LOG_X));
        editor(c, ", 'count':4, 'shrink':true, 'displace':true");
        changes(c, Map.of(HIT, AIR, HIT.below(), LOG_X));

        c = scene(Map.of(HIT, LOG_X, HIT.below(), GOLD));
        editor(c, ", 'shrink':true, 'displace':true");
        changes(c, Map.of());

        c = scene(Map.of(HIT, WATER, HIT.above(), WATER));
        editor(c, ", 'displace':true");
        changes(c, Map.of());
    }

    private static void comparisons() {
        var logs = Map.of(HIT, LOG_X, HIT.east(), LOG_Z);
        var c = scene(logs);
        editor(c, "");
        changes(c, Map.of(HIT.above(), LOG_X, HIT.east().above(), LOG_Z));

        c = scene(logs);
        editor(c, ", 'compare':'state'");
        changes(c, Map.of(HIT.above(), LOG_X));

        var cobble = Blocks.COBBLESTONE.defaultBlockState();
        var fence = Blocks.OAK_FENCE.defaultBlockState();
        var row = Map.of(HIT, STONE, HIT.east(), cobble, HIT.east(2), GOLD,
                HIT.east(3), fence, HIT.east(4), WATER, HIT.east(5), STONE);
        c = scene(row);
        editor(c, ", 'compare':'material'");
        changes(c, Map.of(HIT.above(), STONE, HIT.east().above(), cobble));

        c = scene(row);
        editor(c, ", 'compare':'solid'");
        changes(c, Map.of(HIT.above(), STONE, HIT.east().above(), cobble, HIT.east(2).above(), GOLD));

        c = scene(row);
        editor(c, ", 'compare':'collision'");
        changes(c, Map.of(HIT.above(), STONE, HIT.east().above(), cobble, HIT.east(2).above(), GOLD,
                HIT.east(3).above(), fence));

        c = scene(row);
        editor(c, ", 'compare':'non_air'");
        changes(c, Map.of(HIT.above(), STONE, HIT.east().above(), cobble, HIT.east(2).above(), GOLD,
                HIT.east(3).above(), fence, HIT.east(4).above(), WATER, HIT.east(5).above(), STONE));
    }

    private static void corners() {
        var diagonal = HIT.east().south();
        var face = Map.of(HIT, STONE, diagonal, STONE);
        var c = scene(face);
        editor(c, "");
        changes(c, Map.of(HIT.above(), STONE));

        c = scene(face);
        editor(c, ", 'corners':true");
        changes(c, Map.of(HIT.above(), STONE, diagonal.above(), STONE));

        c = scene(face);
        editor(c, ", 'corners':true, 'shrink':true");
        changes(c, Map.of(HIT, AIR));
    }

    private static void builder() {
        var row = Map.of(HIT, STONE, HIT.east(), STONE, HIT.east(2), GOLD, HIT.east(3), STONE);
        var c = scene(row);
        quick(c, "");
        changes(c, Map.of(HIT.above(), STONE, HIT.east().above(), STONE));

        c = scene(row);
        quick(c, ", 'shrink':true");
        changes(c, Map.of(HIT, AIR, HIT.east(), AIR));

        var covered = HIT.above();
        var edge = Map.of(HIT, STONE, HIT.south(), STONE, covered, STONE, covered.west(), GOLD,
                covered.above(), STONE, HIT.east(), GOLD);
        c = canvas(new BlockPos(-2, 10, 0), new BlockPos(1, 12, 1), edge);
        quick(c, ", 'direction':'west'");
        changes(c, Map.of(HIT.west(), STONE, HIT.south().west(), STONE));
        reject(() -> quick(scene(edge), ", 'direction':'east'"), "not exposed");

        var occupied = Map.of(HIT, STONE, HIT.above(), WATER);
        c = scene(occupied);
        quick(c, ", 'keepExisting':true");
        changes(c, Map.of());

        c = scene(occupied);
        quick(c, "");
        changes(c, Map.of(HIT.above(), STONE));
        reject(() -> quick(scene(Map.of(HIT, STONE, HIT.above(), GOLD)), ", 'keepExisting':false"), "not exposed");
    }

    private static void selectorsAndRejections() {
        var one = Map.of(HIT, STONE);
        var c = scene(one);
        c.filter(HIT.above()::equals);
        quick(c, "");
        changes(c, Map.of(HIT.above(), STONE));

        var builderTarget = scene(Map.of(HIT, STONE, HIT.above(), WATER));
        builderTarget.filter(HIT::equals);
        reject(() -> quick(builderTarget, ", 'keepExisting':false"), "Selector excludes extrusion write");
        changes(builderTarget, Map.of());

        var shift = scene(one);
        shift.filter(HIT::equals);
        reject(() -> editor(shift, ", 'displace':true"), "Selector excludes extrusion write");
        changes(shift, Map.of());

        var gap = scene(one);
        gap.filter(p -> !p.equals(HIT.above(2)));
        reject(() -> editor(gap, ", 'count':4"), "Selector excludes extrusion write");

        var shrink = scene(Map.of(HIT, STONE, HIT.below(), STONE, HIT.below(2), STONE));
        shrink.filter(p -> !p.equals(HIT.below()));
        reject(() -> editor(shrink, ", 'shrink':true, 'count':3"), "Selector excludes extrusion write");

        var budget = scene(one);
        budget.cost(CanvasPages.OPERATIONS - 1);
        reject(() -> editor(budget, ""), "steps left");
        reject(() -> editor(scene(Map.of(HIT, STONE, HIT.east(), STONE)), ", 'limit':1"), "face exceeds limit");
        reject(() -> editor(scene(one), ", 'limit':0"), "limit");
        reject(() -> editor(scene(one), ", 'count':0"), "count");
        reject(() -> editor(scene(one), ", 'compare':'invalid'"), "compare");
        reject(() -> editor(scene(one), ", 'direction':'sideways'"), "Unknown direction");
        reject(() -> editor(scene(one), ", 'sourceMatch':'gold_block'"), "sourceMatch excludes");
        reject(() -> quick(scene(one), ", 'keepExisting':1"), "keepExisting");
        reject(() -> editor(scene(Map.of()), ""), "non-air extrusion source");
        reject(() -> FaceExtrusion.apply(scene(one), AxiomTool.BUILDER_EXTRUDE,
                config("{'source':{'from':[0,10,0],'to':[1,10,0]}}")), "Expected at");
        reject(() -> FaceExtrusion.apply(scene(one), AxiomTool.EXTRUDE, config("{'at':[0,10]}")), "Expected at");
        reject(() -> FaceExtrusion.apply(scene(one), AxiomTool.EXTRUDE, config("{'at':[0,15,0]}")), "from/to");
        reject(() -> editor(canvas(MIN, HIT, one), ""), "from/to");
        reject(() -> editor(scene(one), ", 'count':5"), "from/to");
    }

    private static void unknownBoundaries() {
        var unknown = Blocks.VOID_AIR.defaultBlockState();
        var face = scene(Map.of(HIT, STONE, HIT.above(), unknown));
        for (var mode : new String[]{"", ", 'shrink':true"}) {
            reject(() -> editor(face, mode), "not exposed");
            reject(() -> quick(face, mode), "not exposed");
        }
        reject(() -> editor(face, ", 'displace':true"), "not exposed");
        changes(face, Map.of());

        var inward = scene(Map.of(HIT, STONE, HIT.below(), unknown));
        editor(inward, ", 'shrink':true, 'displace':true");
        changes(inward, Map.of());

        var depth = scene(Map.of(HIT, STONE, HIT.above(2), unknown));
        editor(depth, ", 'count':4");
        changes(depth, Map.of(HIT.above(), STONE));

        var next = HIT.east();
        var nextCovered = scene(Map.of(HIT, STONE, next, STONE, next.above(), unknown, next.east(), STONE));
        quick(nextCovered, ", 'shrink':true");
        changes(nextCovered, Map.of(HIT, AIR));
    }

    private static void entityProtection() {
        var chest = Blocks.CHEST.defaultBlockState();
        var sign = Blocks.OAK_SIGN.defaultBlockState();
        reject(() -> quick(canvas(MIN, MAX, Map.of(HIT, chest), Map.of(HIT, Canvas.ENTITY_PRESENT)), ""),
                "Source contains a block entity");
        reject(() -> editor(canvas(MIN, MAX, Map.of(HIT, STONE), Map.of(HIT, Canvas.ENTITY_UNKNOWN)), ""),
                "Source block entity could not be verified");
        reject(() -> editor(canvas(MIN, MAX, Map.of(HIT, STONE), Map.of(HIT.above(), Canvas.ENTITY_UNKNOWN)), ""),
                "Destination block entity could not be verified");
        var shift = canvas(MIN, MAX, Map.of(HIT, LOG_X), Map.of(HIT.below(), Canvas.ENTITY_UNKNOWN));
        reject(() -> editor(shift, ", 'shrink':true, 'displace':true"),
                "Destination block entity could not be verified");
        changes(shift, Map.of());
        var signAbove = Map.of(HIT, STONE, HIT.above(), sign);
        var present = Map.of(HIT.above(), Canvas.ENTITY_PRESENT);
        reject(() -> quick(canvas(MIN, MAX, signAbove, present), ", 'keepExisting':false"),
                "Destination contains a block entity");
        var c = canvas(MIN, MAX, signAbove, present);
        quick(c, ", 'keepExisting':true");
        changes(c, Map.of());

        var buried = HIT.above(2);
        c = canvas(MIN, MAX, Map.of(HIT, STONE, buried, chest), Map.of(buried, Canvas.ENTITY_PRESENT));
        editor(c, ", 'count':4");
        changes(c, Map.of(HIT.above(), STONE));

        c = canvas(MIN, MAX, Map.of(HIT, WATER, HIT.above(), WATER),
                Map.of(HIT, Canvas.ENTITY_UNKNOWN, HIT.above(), Canvas.ENTITY_UNKNOWN));
        editor(c, ", 'count':2");
        changes(c, Map.of());
    }

    private static Canvas scene(Map<BlockPos, BlockState> states) {
        return canvas(MIN, MAX, states);
    }

    private static void editor(Canvas c, String fields) {
        FaceExtrusion.apply(c, AxiomTool.EXTRUDE, config("{'at':[0,10,0]" + fields + "}"));
    }

    private static void quick(Canvas c, String fields) {
        FaceExtrusion.apply(c, AxiomTool.BUILDER_EXTRUDE, config("{'at':[0,10,0]" + fields + "}"));
    }
}
