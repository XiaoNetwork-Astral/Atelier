package me.bluefunny.atelier.client.axiom;

import java.util.Map;
import java.util.Set;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;

import me.bluefunny.atelier.axiom.AxiomTool;
import me.bluefunny.atelier.axiom.CanvasPages;

final class FluidBrushChecks {
    private static final BlockState STONE = Blocks.STONE.defaultBlockState();
    private static final BlockState WATER = Blocks.WATER.defaultBlockState();
    private static final BlockState LAVA = Blocks.LAVA.defaultBlockState();
    private static final BlockState SNOW = Blocks.SNOW.defaultBlockState();

    private FluidBrushChecks() {
    }

    static void run() {
        CanvasExamples.verify(
                FluidBrushChecks::rounding,
                FluidBrushChecks::downfill,
                FluidBrushChecks::horizontal,
                FluidBrushChecks::waterfalls,
                FluidBrushChecks::hostsAndWalls,
                FluidBrushChecks::masksAndUnknowns,
                FluidBrushChecks::unknownSupport,
                FluidBrushChecks::sourceCleanup,
                FluidBrushChecks::rejection);
    }

    private static void rounding() {
        var seed = p(0, 1);
        var floor = p(0, 0);
        String finite = "'amount':3.2,'infiniteSources':false,'removeFluidsWithoutSource':false";
        // A single supported volume is unchanged by simulation: 3.2 rounds to 3, not to 4.
        check(floor, seed, Map.of(floor, STONE), "{" + finite + "}", Set.of(seed), Map.of(seed, level(WATER, 5)));
        check(floor, seed, Map.of(floor, STONE), "{'block':'minecraft:lava'," + finite + "}", Set.of(seed),
                Map.of(seed, level(LAVA, 5)));
        check(floor, seed, Map.of(floor, STONE), "{'block':'snow'," + finite + "}", Set.of(seed),
                Map.of(seed, SNOW.setValue(BlockStateProperties.LAYERS, 3)));
        check(floor, seed, Map.of(floor, STONE), "{'amount':3.5,'removeFluidsWithoutSource':false}", Set.of(seed),
                Map.of(seed, level(WATER, 4)));
        check(floor, seed, Map.of(floor, STONE, seed, level(WATER, 5)), "{'amount':0}", Set.of(seed), Map.of());
    }

    private static void downfill() {
        var top = p(0, 2);
        var bottom = p(0, 1);
        var floor = p(0, 0);
        var walls = Map.of(floor, STONE);
        // Two finite 6-unit seeds share one column: bottom 8, top 4.
        check(floor, top, walls, "{'amount':6,'infiniteSources':false,'removeFluidsWithoutSource':false}",
                Set.of(top, bottom), Map.of(bottom, WATER, top, level(WATER, 4)));
        // The full lower cell cannot connect a partial upper cell through a vertical face during cleanup.
        check(floor, top, walls, "{'amount':6,'infiniteSources':false}", Set.of(top, bottom), Map.of(bottom, WATER));
        check(floor, top, walls, "{'amount':3.2,'removeFluidsWithoutSource':false}", Set.of(top),
                Map.of(bottom, level(WATER, 5)));
        check(floor, top, walls, "{'fillEdges':false}", Set.of(top), Map.of());

        // A one-step pulse of 7 crosses the lip and settles below the lip before any states are written.
        var cliff = Map.of(bottom, STONE, p(1, 0), STONE);
        check(floor, p(1, 2), cliff, "{'quality':1,'removeFluidsWithoutSource':false}", Set.of(top),
                Map.of(top, WATER, p(1, 1), level(WATER, 1)));
    }

    private static void horizontal() {
        var seed = p(0, 1);
        var target = p(1, 1);
        var walls = Map.of(p(0, 0), STONE, p(1, 0), STONE);
        // Decay = 8/8 = 1. Finite transfer is (8 - 0 - 1)/2 = 3.5, leaving 4.5 at the seed.
        check(p(0, 0), target, walls, "{'quality':1,'infiniteSources':false,'removeFluidsWithoutSource':false}",
                Set.of(seed), Map.of(seed, level(WATER, 3), target, level(WATER, 4)));
        // A pinned 8-unit source is not depleted; its one neighbor reaches 7.
        check(p(0, 0), target, walls, "{'quality':1}", Set.of(seed), Map.of(seed, WATER, target, level(WATER, 1)));
        check(p(0, 0), target, walls, "{'flowLength':0}", Set.of(seed), Map.of(seed, WATER));
        check(p(0, 0), target, walls, "{'flowLength':1}", Set.of(seed), Map.of(seed, WATER));
    }

    private static void waterfalls() {
        var source = p(0, 3);
        var fall = p(0, 2);
        var bottom = p(0, 1);
        var shelf = p(1, 3);
        var walls = Map.of(p(0, 0), STONE, p(1, 0), STONE, p(1, 1), STONE, p(1, 2), STONE);
        // The pinned spring fills the column, but the vertical stream does not support sideways flow at the top.
        check(p(0, 0), shelf, walls, "{'quality':1}", Set.of(source),
                Map.of(source, WATER, fall, level(WATER, 8), bottom, WATER));
        check(p(0, 0), shelf, walls, "{'quality':1,'requireSupportToFlow':false}", Set.of(source),
                Map.of(source, WATER, fall, level(WATER, 8), bottom, WATER, shelf, level(WATER, 1)));
    }

    private static void hostsAndWalls() {
        var dry = p(0, 1);
        var wet = p(1, 1);
        var wall = p(2, 1);
        var isolated = p(3, 1);
        var stairs = Blocks.OAK_STAIRS.defaultBlockState()
                .setValue(BlockStateProperties.HORIZONTAL_FACING, Direction.WEST);
        var wetStairs = stairs.setValue(BlockStateProperties.WATERLOGGED, true);
        var original = Map.of(dry, stairs, wet, wetStairs, wall, STONE, isolated, level(WATER, 4));
        // Waterlogging changes only the property on the dry staircase, even under default source cleanup.
        check(dry, isolated, original, "{}", Set.of(dry, wet), Map.of(dry, wetStairs));
        check(dry, isolated, original, "{'block':'lava'}", Set.of(dry, wet), Map.of());
        check(dry, isolated, Map.of(wet, stairs, wall, STONE, isolated, level(WATER, 4)),
                "{'quality':1}", Set.of(dry), Map.of(dry, WATER, wet, wetStairs));
    }

    private static void masksAndUnknowns() {
        var source = p(0, 1);
        var masked = p(1, 1);
        var behind = p(2, 1);
        var floor = p(0, 0);
        var original = Map.of(floor, STONE, p(1, 0), STONE, p(2, 0), STONE);
        var maskedCanvas = CanvasExamples.canvas(floor, behind, original);
        maskedCanvas.filter(pos -> !pos.equals(masked));
        FluidBrush.apply(maskedCanvas, CanvasExamples.config("{}"), Set.of(source, masked));
        CanvasExamples.changes(maskedCanvas, Map.of(source, WATER));

        var unknown = Map.of(floor, STONE, p(1, 0), STONE, p(2, 0), STONE,
                masked, Blocks.VOID_AIR.defaultBlockState());
        check(floor, behind, unknown, "{}", Set.of(source, masked), Map.of(source, WATER));
    }

    private static void unknownSupport() {
        var floor = p(0, 0);
        var source = p(0, 1);
        var target = p(1, 1);
        var cfg = CanvasExamples.config(
                "{'points':[[0,65,0]],'radius':0,'quality':1,'requireSupportToFlow':true}");
        var unknown = CanvasExamples.canvas(floor, target,
                Map.of(floor, Blocks.VOID_AIR.defaultBlockState(), target.below(), STONE));
        CanvasExamples.reject(() -> Landscape.apply(unknown, AxiomTool.FLUID_BALL, cfg), "Unknown fluid support");
        CanvasExamples.changes(unknown, Map.of());

        var walled = CanvasExamples.canvas(floor, target,
                Map.of(floor, Blocks.VOID_AIR.defaultBlockState(), target, STONE));
        Landscape.apply(walled, AxiomTool.FLUID_BALL, cfg);
        CanvasExamples.changes(walled, Map.of(source, WATER));

        var supported = CanvasExamples.canvas(floor, target, Map.of(floor, STONE, target.below(), STONE));
        Landscape.apply(supported, AxiomTool.FLUID_BALL, cfg);
        var spread = Map.of(source, WATER, target, level(WATER, 1));
        CanvasExamples.changes(supported, spread);

        var closedBoundary = CanvasExamples.canvas(source, target, Map.of());
        Landscape.apply(closedBoundary, AxiomTool.FLUID_BALL, cfg);
        CanvasExamples.changes(closedBoundary, spread);
    }

    private static void sourceCleanup() {
        var touched = p(0, 1);
        var wall = p(1, 1);
        var isolated = p(2, 1);
        var original = Map.of(touched, level(WATER, 6), wall, STONE, isolated, level(WATER, 4));
        // 2 old units + 1 unit of paint is not a source. The wall prevents any contact with the old stream.
        check(touched, isolated, original, "{'amount':1}", Set.of(touched), Map.of(touched, Canvas.AIR));
        check(touched, isolated, original, "{'amount':1,'removeFluidsWithoutSource':false}", Set.of(touched),
                Map.of(touched, level(WATER, 5)));

        // A pre-existing source can feed an adjacent 1-unit seed up to 7 while preserving both states at cleanup.
        var source = p(0, 1);
        var target = p(1, 1);
        var connected = Map.of(p(0, 0), STONE, p(1, 0), STONE, source, WATER);
        check(p(0, 0), target, connected, "{'amount':1,'quality':1}", Set.of(target), Map.of(target, level(WATER, 1)));
        // The 7.1-unit seed cannot draw flow against a decay of 1, but it still has a same-height source.
        var stable = Map.of(p(0, 0), STONE, p(1, 0), STONE, source, WATER, target, level(WATER, 1));
        check(p(0, 0), target, stable, "{'amount':0.1}", Set.of(target), Map.of());

        // Cleanup sees the rounded 8-unit threshold, not the pre-rounding value.
        check(source, source, Map.of(), "{'amount':7.49}", Set.of(source), Map.of());
        check(source, source, Map.of(), "{'amount':7.5}", Set.of(source), Map.of(source, WATER));
    }

    private static void rejection() {
        var cell = p(0, 1);
        var c = CanvasExamples.canvas(cell, cell, Map.of());
        reject(c, cell, "{'block':'stone'}", "block");
        reject(c, cell, "{'block':'water[level=5]'}", "block");
        reject(c, cell, "{'amount':8.01}", "amount");
        reject(c, cell, "{'amount':-1}", "amount");
        reject(c, cell, "{'amount':'3.2'}", "amount");
        reject(c, cell, "{'amount':null}", "amount");
        reject(c, cell, "{'quality':0}", "quality");
        reject(c, cell, "{'quality':2.5}", "quality");
        reject(c, cell, "{'flowLength':33}", "flowLength");
        reject(c, cell, "{'flowLength':-1}", "flowLength");
        reject(c, cell, "{'infiniteSources':'true'}", "infiniteSources");
        reject(c, cell.east(), "{}", "from/to");
        CanvasExamples.changes(c, Map.of());

        var limited = CanvasExamples.canvas(cell, cell, Map.of());
        limited.cost(CanvasPages.OPERATIONS - 1);
        reject(limited, cell, "{}", "steps left");
        CanvasExamples.changes(limited, Map.of());
    }

    private static void check(BlockPos min, BlockPos max, Map<BlockPos, BlockState> original, String json,
            Set<BlockPos> seeds, Map<BlockPos, BlockState> expected) {
        var c = CanvasExamples.canvas(min, max, original);
        FluidBrush.apply(c, CanvasExamples.config(json), seeds);
        CanvasExamples.changes(c, expected);
    }

    private static void reject(Canvas c, BlockPos cell, String json, String message) {
        CanvasExamples.reject(() -> FluidBrush.apply(c, CanvasExamples.config(json), Set.of(cell)), message);
    }

    private static BlockState level(BlockState material, int level) {
        return material.setValue(BlockStateProperties.LEVEL, level);
    }

    private static BlockPos p(int x, int y) {
        return new BlockPos(x, 64 + y, 0);
    }
}
