package me.bluefunny.atelier.client.axiom;

import static me.bluefunny.atelier.client.axiom.CanvasExamples.canvas;
import static me.bluefunny.atelier.client.axiom.CanvasExamples.changes;
import static me.bluefunny.atelier.client.axiom.CanvasExamples.config;
import static me.bluefunny.atelier.client.axiom.CanvasExamples.reject;

import java.util.HashMap;
import java.util.Map;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;

import me.bluefunny.atelier.axiom.AxiomTool;

final class ContourChecks {
    private static final BlockState AIR = Canvas.AIR;
    private static final BlockState VOID = Blocks.VOID_AIR.defaultBlockState();
    private static final BlockState STONE = Blocks.STONE.defaultBlockState();
    private static final BlockState DIRT = Blocks.DIRT.defaultBlockState();
    private static final BlockState GOLD = Blocks.GOLD_BLOCK.defaultBlockState();
    private static final BlockState WATER = Blocks.WATER.defaultBlockState().setValue(BlockStateProperties.LEVEL, 3);
    private static final BlockPos CENTER = pos(0, 0, 0);

    private ContourChecks() {
    }

    static void run() {
        CanvasExamples.verify(
                ContourChecks::smoothRatios,
                ContourChecks::smoothMaterialsAndEdges,
                ContourChecks::smoothUnknown,
                ContourChecks::smoothRejectsEntityDonor,
                ContourChecks::weldAndMelt,
                ContourChecks::meltSkipsUnknownSeed,
                ContourChecks::distort,
                ContourChecks::distortCuboidEdges,
                ContourChecks::distortRejectsUnreadableOrEntityDonor);
    }

    private static void smoothRatios() {
        // On the nine-cell line, weight order by X is 4, 3, 5, 2, 6, 1, 7, 0, 8.
        smoothRatio(-.25, Map.of());
        smoothRatio(0, Map.of());
        smoothRatio(.1, Map.of(pos(3), AIR, pos(5), AIR));
        smoothRatio(.5, Map.of(pos(5), AIR));
        smoothRatio(1, Map.of());
        smoothRatio(1.25, Map.of(pos(2), STONE));
        smoothRatio(1.5, Map.of(pos(1), STONE, pos(2), STONE, pos(6), STONE));
        var full = Map.of(pos(0), STONE, pos(1), STONE, pos(2), STONE, pos(6), STONE, pos(7), STONE, pos(8), STONE);
        smoothRatio(2, full);
        smoothRatio(2.5, full);
    }

    private static void smoothRatio(double ratio, Map<BlockPos, BlockState> expected) {
        var c = canvas(pos(-4), pos(12), Map.of(pos(3), STONE, pos(4), STONE, pos(5), STONE));
        var cfg = config("{'points':[[0,64,0],[8,64,0]],'radius':0,'smoothStrength':1,'fixEdges':false}");
        cfg.addProperty("blockRatio", ratio);
        Landscape.apply(c, AxiomTool.SMOOTH, cfg);
        changes(c, expected);
    }

    private static void smoothMaterialsAndEdges() {
        var in = Map.of(pos(0), STONE, pos(2), STONE);
        var edge = config("{'points':[[0,64,0],[1,64,0]],'radius':0,'smoothStrength':1}");
        var c = canvas(pos(-4), pos(6), in);
        Landscape.apply(c, AxiomTool.SMOOTH, edge);
        changes(c, Map.of(pos(0), AIR, pos(1), STONE));

        c = canvas(pos(-4), pos(6), in);
        c.filter(p -> !p.equals(pos(1)));
        Landscape.apply(c, AxiomTool.SMOOTH, edge);
        changes(c, Map.of());

        c = canvas(pos(-4), pos(6), in);
        edge.addProperty("fixEdges", false);
        Landscape.apply(c, AxiomTool.SMOOTH, edge);
        changes(c, Map.of());

        var liquid = canvas(pos(-4), pos(6), Map.of(pos(0), STONE, pos(1), STONE, pos(2), WATER));
        Landscape.apply(liquid, AxiomTool.SMOOTH, config("{'points':[[0,64,0],[2,64,0]],'radius':0,"
                + "'smoothStrength':1,'blockRatio':0.5,'fixEdges':false}"));
        changes(liquid, Map.of(pos(1), WATER));

        var growth = canvas(pos(-4), pos(7), Map.of(pos(0), STONE, pos(3), DIRT));
        Landscape.apply(growth, AxiomTool.SMOOTH, config("{'points':[[0,64,0],[3,64,0]],'radius':0,"
                + "'smoothStrength':1,'blockRatio':2,'meltStableGrowMode':'grow'}"));
        changes(growth, Map.of(pos(1), STONE, pos(2), DIRT));

        var unsupported = canvas(CENTER, CENTER, Map.of());
        reject(() -> Landscape.apply(unsupported, AxiomTool.SMOOTH,
                config("{'points':[[0,64,0]],'radius':0,'blockRatio':2}")), "eligible solid source");
        changes(unsupported, Map.of());
    }

    private static void smoothUnknown() {
        var cfg = config("{'points':[[0,64,0],[6,64,0]],'radius':0,'smoothStrength':1}");
        var stone = Map.of(pos(-1), STONE, pos(1), STONE, pos(6), STONE);
        var min = pos(-4);
        var max = pos(10);
        var c = canvas(min, max, stone);
        c.filter(p -> p.equals(CENTER) || p.equals(pos(6)));
        Landscape.apply(c, AxiomTool.SMOOTH, cfg);
        changes(c, Map.of(CENTER, STONE, pos(6), AIR));

        var blocked = new HashMap<>(stone);
        blocked.put(CENTER, VOID);
        c = canvas(min, max, blocked);
        c.filter(p -> p.equals(CENTER) || p.equals(pos(6)));
        Landscape.apply(c, AxiomTool.SMOOTH, cfg);
        changes(c, Map.of());

        // A marker outside the editable stroke can still be inside the blur's input stencil.
        var adjacent = canvas(min, max, Map.of(CENTER, STONE, pos(1), VOID));
        var single = config("{'points':[[0,64,0]],'radius':0,'smoothStrength':1}");
        reject(() -> Landscape.apply(adjacent, AxiomTool.SMOOTH, single), "void air");
        changes(adjacent, Map.of());
        single.addProperty("fixEdges", false);
        Landscape.apply(adjacent, AxiomTool.SMOOTH, single);
        changes(adjacent, Map.of());
    }

    private static void smoothRejectsEntityDonor() {
        var chest = pos(4);
        var c = canvas(pos(-4), pos(8), Map.of(CENTER, STONE, chest, Blocks.CHEST.defaultBlockState()),
                Map.of(chest, Canvas.ENTITY_PRESENT));
        var cfg = config("{'points':[[0,64,0],[4,64,0]],'radius':0,'smoothStrength':1,'blockRatio':2}");
        reject(() -> Landscape.apply(c, AxiomTool.SMOOTH, cfg), "block entity data");
        changes(c, Map.of());
    }

    private static void weldAndMelt() {
        var min = pos(-1, -1, -1);
        var max = pos(1, 1, 1);
        var masked = pos(0, 1, 0);
        var occupied = pos(0, -1, 0);
        var torch = Blocks.TORCH.defaultBlockState();
        var weld = config("{'points':[[0,64,0]],'radius':0,'smoothStrength':1,"
                + "'smoothThreshold':0.03,'block':'minecraft:gold_block','sourceMatch':'minecraft:stone'}");

        // For sigma one, the center is about .064, a face .039, and an edge .023.
        var c = canvas(min, max, Map.of(CENTER, STONE, pos(1), WATER, occupied, torch));
        c.filter(p -> !p.equals(masked) && !p.equals(CENTER));
        Landscape.apply(c, AxiomTool.WELD, weld);
        changes(c, Map.of(pos(-1), GOLD, pos(1), GOLD, pos(0, 0, -1), GOLD, pos(0, 0, 1), GOLD));

        c = canvas(min, max, Map.of(CENTER, STONE, occupied, torch));
        weld.addProperty("replaceSolidBlocks", true);
        Landscape.apply(c, AxiomTool.WELD, weld);
        var weldExpected = faces(GOLD);
        weldExpected.put(CENTER, GOLD);
        changes(c, weldExpected);

        c = canvas(min, max, Map.of(CENTER, STONE));
        weld.addProperty("sourceMatch", "minecraft:dirt");
        Landscape.apply(c, AxiomTool.WELD, weld);
        changes(c, Map.of());

        c = canvas(min, max, Map.of(CENTER, torch));
        weld.remove("sourceMatch");
        Landscape.apply(c, AxiomTool.WELD, weld);
        changes(c, Map.of());

        // At sigma .1 only the center survives kernel truncation, so its weight is exactly one.
        c = canvas(min, max, Map.of(CENTER, STONE));
        weld.addProperty("smoothStrength", .1);
        weld.addProperty("smoothThreshold", 1);
        Landscape.apply(c, AxiomTool.WELD, weld);
        changes(c, Map.of(CENTER, GOLD));

        var missing = canvas(min, max, Map.of(CENTER, STONE));
        var noMaterial = config("{'points':[[0,64,0]],'radius':0}");
        reject(() -> Landscape.apply(missing, AxiomTool.WELD, noMaterial), "block");
        changes(missing, Map.of());

        var stones = new HashMap<BlockPos, BlockState>();
        for (int x = -1; x <= 1; x++) {
            for (int y = -1; y <= 1; y++) {
                for (int z = -1; z <= 1; z++) {
                    stones.put(pos(x, y, z), STONE);
                }
            }
        }
        var melt = config("{'points':[[0,64,0]],'radius':0,'smoothStrength':1,'smoothThreshold':0.03}");
        c = canvas(min, max, stones);
        Landscape.apply(c, AxiomTool.MELT, melt);
        changes(c, Map.of());

        stones.remove(CENTER);
        c = canvas(min, max, stones);
        c.filter(p -> !p.equals(masked));
        Landscape.apply(c, AxiomTool.MELT, melt);
        var meltExpected = faces(AIR);
        meltExpected.remove(masked);
        changes(c, meltExpected);

        c = canvas(min, max, stones);
        melt.addProperty("smoothThreshold", .05);
        Landscape.apply(c, AxiomTool.MELT, melt);
        changes(c, Map.of());

        stones.put(CENTER, WATER);
        c = canvas(min, max, stones);
        melt.addProperty("smoothThreshold", .03);
        meltExpected = faces(AIR);
        meltExpected.put(CENTER, AIR);
        Landscape.apply(c, AxiomTool.MELT, melt);
        changes(c, meltExpected);

        c = canvas(min, max, stones);
        melt.addProperty("sourceMatch", "minecraft:air");
        Landscape.apply(c, AxiomTool.MELT, melt);
        changes(c, Map.of());
    }

    private static void meltSkipsUnknownSeed() {
        var stones = faces(STONE);
        stones.put(CENTER, VOID);
        var c = canvas(pos(-1, -1, -1), pos(1, 1, 1), stones);
        Landscape.apply(c, AxiomTool.MELT, config("""
                {"points":[[0,64,0]],"radius":0,"smoothStrength":1,"smoothThreshold":0.03}
                """));
        changes(c, Map.of());
    }

    private static void distort() {
        var top = pos(0, 1, 0);
        var back = pos(0, 0, 1);
        var ceiling = pos(1, 1, 1);
        var c = canvas(CENTER, ceiling, Map.of(CENTER, WATER, top, DIRT));
        Landscape.apply(c, AxiomTool.DISTORT, config("{'points':[[0,64,0]],'radius':0,'distance':[0,0,0]}"));
        changes(c, Map.of());

        // Half stone and half air must resolve to air, not whichever tap is visited first.
        c = canvas(CENTER, ceiling, Map.of(CENTER, STONE));
        controlledWarp(c, .5, 0, 1);
        changes(c, Map.of(CENTER, AIR));

        // With X disabled, Y and Z each contribute .4: stone gets .36, air gets .64.
        c = canvas(CENTER, ceiling, Map.of(CENTER, STONE, pos(1, 1, 1), GOLD));
        controlledWarp(c, .4, .4, 1);
        changes(c, Map.of(CENTER, AIR));

        // The two identical dirt taps together get .48, exceeding the individual stone tap's .36.
        c = canvas(CENTER, ceiling, Map.of(CENTER, STONE, top, DIRT, back, DIRT));
        controlledWarp(c, .4, .4, 1);
        changes(c, Map.of(CENTER, DIRT));

        // Two .3 pulls reach .6 without any intermediate rounding.
        c = canvas(CENTER, ceiling, Map.of(CENTER, STONE, top, DIRT));
        controlledWarp(c, .3, 0, 2);
        changes(c, Map.of(CENTER, DIRT));

        // At .6 of the cube radius the pull is .8, at .8 it is .4, and at 1 it is zero.
        var edge = config("{'points':[[0,64,0]],'brush':'cube','radius':5}");
        c = canvas(CENTER, pos(5, 1, 0), Map.of(pos(3), STONE, pos(4), STONE, pos(5), STONE,
                pos(3, 1, 0), DIRT, pos(4, 1, 0), DIRT, pos(5, 1, 0), DIRT));
        c.filter(p -> p.getY() == 64 && p.getX() >= 3);
        ContourKernels.distort(c, c.stroke(edge), c.source(edge), (x, y, z) -> 0, 0, .8, 0, 1, true);
        changes(c, Map.of(pos(3), DIRT));

        c = canvas(CENTER, ceiling, Map.of(CENTER, STONE, top, DIRT));
        c.filter(p -> false);
        controlledWarp(c, .3, 0, 2);
        changes(c, Map.of());

        c = canvas(CENTER, ceiling, Map.of(CENTER, STONE));
        Landscape.apply(c, AxiomTool.DISTORT, config("{'points':[[0,64,0]],'radius':0,"
                + "'distance':0,'sourceMatch':'minecraft:dirt'}"));
        changes(c, Map.of(CENTER, AIR));

        var outside = canvas(CENTER, CENTER, Map.of(CENTER, STONE));
        reject(() -> controlledWarp(outside, .25, 0, 1), "from/to");
        changes(outside, Map.of());

        var malformed = canvas(CENTER, ceiling, Map.of(CENTER, STONE));
        reject(() -> Landscape.apply(malformed, AxiomTool.DISTORT,
                config("{'points':[[0,64,0]],'radius':0,'distance':[1,2]}")), "[x,y,z]");
        changes(malformed, Map.of());
    }

    private static void distortCuboidEdges() {
        var cfg = config("{'points':[[0,64,0]],'brush':'cuboid','radius':5,'brushHeight':1}");
        var top = pos(0, 1, 0);
        var side = pos(5);
        var shoulder = pos(4);
        var interior = pos(3, 0, 3);
        var targets = Map.of(top, DIRT, side, DIRT, shoulder, DIRT, interior, DIRT);
        var states = new HashMap<BlockPos, BlockState>();
        targets.forEach((p, donor) -> {
            states.put(p, STONE);
            states.put(p.south(), donor);
        });

        // A .8 pull is zero on the faces, .4 at the shoulder, and .8 at the interior corner.
        var c = canvas(CENTER, pos(5, 1, 4), states);
        c.filter(targets::containsKey);
        ContourKernels.distort(c, c.stroke(cfg), c.source(cfg), (x, y, z) -> 0, 0, 0, .8, 1, true);
        changes(c, Map.of(interior, DIRT));

        // Without falloff, the exact same footprint and noise must also move the edge targets.
        c = canvas(CENTER, pos(5, 1, 4), states);
        c.filter(targets::containsKey);
        ContourKernels.distort(c, c.stroke(cfg), c.source(cfg), (x, y, z) -> 0, 0, 0, .8, 1, false);
        changes(c, targets);
    }

    private static void distortRejectsUnreadableOrEntityDonor() {
        var top = CENTER.above();
        var unknown = canvas(CENTER, top, Map.of(CENTER, STONE, top, VOID));
        reject(() -> controlledWarp(unknown, .75, 0, 1), "void air");
        changes(unknown, Map.of());

        var chest = canvas(CENTER, top, Map.of(CENTER, STONE, top, Blocks.CHEST.defaultBlockState()),
                Map.of(top, Canvas.ENTITY_PRESENT));
        controlledWarp(chest, .25, 0, 1);
        changes(chest, Map.of());
        reject(() -> controlledWarp(chest, .75, 0, 1), "block entity data");
        changes(chest, Map.of());
    }

    private static void controlledWarp(Canvas c, double dy, double dz, int iterations) {
        var cfg = config("{'points':[[0,64,0]],'radius':0}");
        ContourKernels.distort(c, c.stroke(cfg), c.source(cfg), (x, y, z) -> 0, 0, dy, dz, iterations, false);
    }

    private static HashMap<BlockPos, BlockState> faces(BlockState state) {
        return new HashMap<>(Map.of(pos(-1), state, pos(1), state, pos(0, -1, 0), state,
                pos(0, 1, 0), state, pos(0, 0, -1), state, pos(0, 0, 1), state));
    }

    private static BlockPos pos(int x) {
        return pos(x, 0, 0);
    }

    private static BlockPos pos(int x, int dy, int z) {
        return new BlockPos(x, 64 + dy, z);
    }
}
