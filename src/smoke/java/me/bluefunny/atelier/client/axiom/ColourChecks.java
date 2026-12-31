package me.bluefunny.atelier.client.axiom;

import static me.bluefunny.atelier.client.axiom.CanvasExamples.canvas;
import static me.bluefunny.atelier.client.axiom.CanvasExamples.changes;
import static me.bluefunny.atelier.client.axiom.CanvasExamples.config;
import static me.bluefunny.atelier.client.axiom.CanvasExamples.reject;
import static me.bluefunny.atelier.client.axiom.CanvasExamples.verify;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;

import me.bluefunny.atelier.axiom.AxiomTool;

final class ColourChecks {
    private static final BlockPos CENTRE = new BlockPos(0, 64, 0);
    private static final BlockState STONE = Blocks.STONE.defaultBlockState();
    private static final BlockState DARK = ToolBehaviorChecks.material("blue_concrete");
    private static final BlockState LIGHT = ToolBehaviorChecks.material("white_concrete");
    private static final String PALETTE = "'palette':['minecraft:blue_concrete','minecraft:white_concrete']";

    private ColourChecks() {
    }

    static void run() {
        verify(ColourChecks::projectsLab, ColourChecks::fieldCollisions, ColourChecks::fieldRejects,
                ColourChecks::ambient, ColourChecks::lights, ColourChecks::paletteBoundaries,
                ColourChecks::sourceAndAutomatic, ColourChecks::ditherThreshold, ColourChecks::shadeRejects);
    }

    private static void projectsLab() {
        var old = CENTRE.offset(1, 2, 3);
        var black = ToolBehaviorChecks.material("black_concrete");
        var red = ToolBehaviorChecks.material("red_concrete");
        String palette = "'minecraft:black_concrete','minecraft:white_concrete','minecraft:red_concrete'";
        // In OkLab the neutral colours bound L (.213 and 1) and are at about 75% of b between blue
        // and red. Their a is near the blue end. Red and blue are each roughly one third along L.
        var tied = canvas(CENTRE, CENTRE.offset(12, 10, 12), Map.of(old, Blocks.CAVE_AIR.defaultBlockState()));
        field(tied, "{'palette':[" + palette + ",'minecraft:blue_concrete']}");
        changes(tied, Map.of(CENTRE.offset(9, 0, 0), black, CENTRE.offset(9, 0, 12), LIGHT,
                CENTRE.offset(12, 10, 4), red, CENTRE.offset(0, 0, 4), DARK, old, Canvas.AIR));
        unplaced(tied, 0);

        var wider = canvas(CENTRE, CENTRE.offset(11, 10, 10), Map.of(old, STONE));
        field(wider, "{'palette':[" + palette + "]}");
        changes(wider, Map.of(CENTRE, black, CENTRE.offset(11, 0, 0), LIGHT, CENTRE.offset(4, 10, 10), red,
                old, Canvas.AIR));
    }

    private static void fieldCollisions() {
        var left = CENTRE.west(5);
        var right = CENTRE.east(5);
        var nearLeft = CENTRE.west();
        var nearRight = CENTRE.east();
        var c = canvas(left, right, Map.of(CENTRE, STONE, right, STONE));
        c.filter(Set.of(left, nearLeft, nearRight, right)::contains);
        field(c, "{'palette':['minecraft:quartz_pillar[axis=x]','minecraft:quartz_pillar[axis=z]',"
                + "'minecraft:quartz_pillar[axis=x]','minecraft:quartz_pillar[axis=y]']}");
        var pillar = Blocks.QUARTZ_PILLAR.defaultBlockState();
        // Every colour projects to the excluded centre. Only the two cells a unit away are within ±3.
        var x = pillar.setValue(BlockStateProperties.AXIS, Direction.Axis.X);
        changes(c, Map.of(nearLeft, x, nearRight, pillar.setValue(BlockStateProperties.AXIS, Direction.Axis.Z),
                right, Canvas.AIR));
        unplaced(c, 1);

        var squeezed = canvas(CENTRE, CENTRE, Map.of(CENTRE, x));
        field(squeezed, "{'palette':['minecraft:quartz_pillar[axis=x]','minecraft:quartz_pillar[axis=z]']}");
        changes(squeezed, Map.of());
        unplaced(squeezed, 1);
    }

    private static void fieldRejects() {
        var left = CENTRE.west(2);
        var right = CENTRE.east(2);
        var entity = canvas(left, right, Map.of(left, STONE, right, STONE), Map.of(right, Canvas.ENTITY_PRESENT));
        reject(() -> field(entity, "{'block':'minecraft:white_concrete'}"), "block entity");
        changes(entity, Map.of());

        var unknown = canvas(left, right, Map.of(left, STONE, right, Blocks.VOID_AIR.defaultBlockState()));
        reject(() -> field(unknown, "{'block':'minecraft:white_concrete'}"), "Unknown colour field");
        changes(unknown, Map.of());

        var transparent = canvas(left, right, Map.of(left, STONE));
        reject(() -> field(transparent, "{'block':'minecraft:glass'}"), "opaque, full blocks");
        changes(transparent, Map.of());
    }

    private static void ambient() {
        String ambient = PALETTE + ",'sunlight':false,'dither':0";
        var isolated = single(CENTRE, Map.of(CENTRE, STONE));
        shade(isolated, ambient);
        changes(isolated, Map.of(CENTRE, LIGHT));

        var diagonal = CENTRE.offset(1, 1, 1);
        var corner = single(CENTRE, Map.of(CENTRE, STONE, diagonal, STONE));
        // 25 open samples of 26 is less than .98; none of the six axial samples changed.
        shade(corner, ambient + ",'paletteWeights':[0.98,0.02]");
        changes(corner, Map.of(CENTRE, DARK));

        var buried = new HashMap<BlockPos, BlockState>();
        buried.put(CENTRE, STONE);
        for (var direction : Direction.values()) {
            buried.put(CENTRE.relative(direction), Blocks.OAK_FENCE.defaultBlockState());
        }
        var enclosed = single(CENTRE, buried);
        shade(enclosed, ambient);
        changes(enclosed, Map.of());
    }

    private static void lights() {
        var west = CENTRE.west();
        var fiveWalls = Map.of(CENTRE, STONE, CENTRE.above(), STONE, CENTRE.below(), STONE,
                CENTRE.north(), STONE, CENTRE.south(), STONE, west, STONE);
        var settings = PALETTE + ",'ambientOcclusion':false,'dither':0,'paletteWeights':[0.65,0.35]";
        var east = single(CENTRE, fiveWalls);
        shade(east, settings + ",'direction':'east'");
        changes(east, Map.of(CENTRE, LIGHT));

        var covered = single(CENTRE, fiveWalls);
        shade(covered, settings + ",'direction':'west','globalLight':1");
        changes(covered, Map.of(CENTRE, DARK));

        // Only east is exposed: the normalised [3,4,0] direction and the corresponding point both give .6.
        var oblique = single(CENTRE, fiveWalls);
        shade(oblique, settings + ",'lightDirection':[30,40,0]");
        changes(oblique, Map.of(CENTRE, DARK));

        var local = single(CENTRE, fiveWalls);
        shade(local, settings + ",'lightPosition':[3,68,0]");
        changes(local, Map.of(CENTRE, DARK));

        var localEast = single(CENTRE, fiveWalls);
        shade(localEast, settings + ",'lightPosition':[3,64,0]");
        changes(localEast, Map.of(CENTRE, LIGHT));
    }

    private static void paletteBoundaries() {
        var threshold = single(CENTRE, Map.of(CENTRE, STONE));
        shade(threshold, PALETTE + ",'ambientOcclusion':false,'lightStrength':0.5,'dither':0");
        changes(threshold, Map.of(CENTRE, LIGHT));

        var end = single(CENTRE, Map.of(CENTRE, STONE));
        shade(end, PALETTE + ",'paletteWeights':[1,0],'sunlight':false,'dither':0");
        changes(end, Map.of(CENTRE, DARK));

        var start = single(CENTRE, Map.of(CENTRE, STONE));
        shade(start, PALETTE + ",'paletteWeights':[0,1],'lightStrength':0,'dither':0");
        changes(start, Map.of(CENTRE, LIGHT));
    }

    private static void sourceAndAutomatic() {
        var other = CENTRE.east(2);
        var c = canvas(CENTRE.offset(-1, -1, -1), other.offset(1, 1, 1),
                Map.of(CENTRE, STONE, other, Blocks.DIRT.defaultBlockState()));
        c.filter(Set.of(CENTRE, other)::contains);
        shade(c, PALETTE + ",'sunlight':false,'dither':0,'sourceMatch':'minecraft:stone'");
        changes(c, Map.of(CENTRE, LIGHT));

        var state = Blocks.OAK_LOG.defaultBlockState().setValue(BlockStateProperties.AXIS, Direction.Axis.X);
        var auto = single(CENTRE, Map.of(CENTRE, state));
        shade(auto, "'sunlight':false,'dither':0");
        changes(auto, Map.of());
    }

    private static void ditherThreshold() {
        var atOrigin = Map.of(BlockPos.ZERO, STONE);
        var undithered = single(BlockPos.ZERO, atOrigin);
        var settings = PALETTE + ",'ambientOcclusion':false,'lightStrength':0.5,'seed':0";
        shade(undithered, settings + ",'dither':0.01");
        changes(undithered, Map.of(BlockPos.ZERO, LIGHT));

        // At the seed-zero origin the centre sample is zero and its signed residual is negative.
        // Any enabled amplitude moves exactly .5 into the lower segment, identically on replay.
        var dithered = single(BlockPos.ZERO, atOrigin);
        var replay = single(BlockPos.ZERO, atOrigin);
        shade(dithered, settings + ",'dither':0.011");
        shade(replay, settings + ",'dither':0.011");
        changes(dithered, Map.of(BlockPos.ZERO, DARK));
        changes(replay, Map.of(BlockPos.ZERO, DARK));
    }

    private static void shadeRejects() {
        var edge = CENTRE.east(2);
        var halo = canvas(CENTRE.offset(-1, -1, -1), edge.offset(0, 1, 1), Map.of(CENTRE, STONE, edge, STONE));
        halo.filter(Set.of(CENTRE, edge)::contains);
        reject(() -> shade(halo, PALETTE + ",'sunlight':false,'dither':0"), "snapshot halo");
        changes(halo, Map.of());

        var sentinel = single(CENTRE, Map.of(CENTRE, STONE, CENTRE.east(), Blocks.VOID_AIR.defaultBlockState()));
        reject(() -> shade(sentinel, PALETTE + ",'sunlight':false,'dither':0"), "unknown neighbour");
        changes(sentinel, Map.of());

        var c = single(CENTRE, Map.of(CENTRE, STONE));
        reject(() -> shade(c, PALETTE + ",'paletteWeights':[0,0]"), "positive weight");
        reject(() -> shade(c, PALETTE + ",'lightDirection':[0,0,0]"), "must not be zero");
        changes(c, Map.of());
    }

    private static Canvas single(BlockPos pos, Map<BlockPos, BlockState> states) {
        var c = canvas(pos.offset(-1, -1, -1), pos.offset(1, 1, 1), states);
        c.filter(pos::equals);
        return c;
    }

    private static void unplaced(Canvas c, int expected) {
        var report = c.report();
        if (report == null || !report.has("unplacedColours") || report.get("unplacedColours").getAsInt() != expected) {
            throw new AssertionError("Expected " + expected + " unplaced colours; got " + report);
        }
    }

    private static void field(Canvas c, String cfg) {
        ColourRegion.apply(c, AxiomTool.GENERATE_COLOUR_FIELD, config(cfg));
    }

    private static void shade(Canvas c, String cfg) {
        ColourRegion.apply(c, AxiomTool.AUTOSHADE, config("{" + cfg + "}"));
    }
}
