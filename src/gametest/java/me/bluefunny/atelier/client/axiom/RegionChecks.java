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
import net.minecraft.world.level.block.SnowLayerBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;

import me.bluefunny.atelier.axiom.AxiomTool;

final class RegionChecks {
    private static final BlockPos CENTER = new BlockPos(0, 64, 0);
    private static final BlockState STONE = Blocks.STONE.defaultBlockState();
    private static final BlockState GOLD = Blocks.GOLD_BLOCK.defaultBlockState();
    private static final BlockState DIRT = Blocks.DIRT.defaultBlockState();
    private static final BlockState LOG_X = Blocks.OAK_LOG.defaultBlockState()
            .setValue(BlockStateProperties.AXIS, Direction.Axis.X);
    private static final BlockState GRASS = Blocks.GRASS_BLOCK.defaultBlockState();
    private static final BlockState SNOWY_GRASS = GRASS.setValue(BlockStateProperties.SNOWY, true);
    private static final String GRAVITY_SOURCE = """
            {"sourceSelector":{"op":"box_select","config":{"box":{"from":[0,5,0],"to":[0,7,0]}}}}
            """;

    private RegionChecks() {
    }

    static void run() {
        verify(() -> fillWithHole("interior"), () -> fillWithHole("shell"), () -> fillWithHole("walls"),
                () -> fillWithHole("top"), () -> fillWithHole("bottom"),
                RegionChecks::nearestTies, RegionChecks::nearestDistanceAndMask, RegionChecks::nearestInvalidInput,
                RegionChecks::gravityCompaction, RegionChecks::gravityHardGap, RegionChecks::gravityRejection,
                RegionChecks::hollowOutside, RegionChecks::hollowEnclosedAndPartial, RegionChecks::hollowFillGaps,
                RegionChecks::hollowUnknown, RegionChecks::hollowUnknownNeighbor,
                RegionChecks::snowRecomputed, RegionChecks::snowSelection,
                RegionChecks::snowSlope, RegionChecks::snowProtectedGround);
    }

    private static void fillWithHole(String mode) {
        var min = CENTER.offset(-2, -2, -2);
        var max = CENTER.offset(2, 2, 2);
        var states = Map.of(CENTER, Blocks.VOID_AIR.defaultBlockState());
        var expected = new HashMap<BlockPos, BlockState>();
        for (var p : BlockPos.betweenClosed(min, max)) {
            boolean side = Math.abs(p.getX() - CENTER.getX()) == 2 || Math.abs(p.getZ() - CENTER.getZ()) == 2;
            boolean top = p.getY() == max.getY();
            boolean bottom = p.getY() == min.getY();
            if (switch (mode) {
                case "interior" -> !side && !top && !bottom;
                case "shell" -> side || top || bottom;
                case "walls" -> side;
                case "top" -> top;
                case "bottom" -> bottom;
                default -> throw new AssertionError(mode);
            }) {
                expected.put(p.immutable(), STONE);
            }
        }
        switch (mode) {
            case "interior" -> {
                expected.remove(CENTER);
                for (var face : Direction.values()) {
                    expected.remove(CENTER.relative(face));
                }
            }
            case "shell" -> {
                for (var face : Direction.values()) {
                    expected.put(CENTER.relative(face), STONE);
                }
            }
            case "walls" -> {
                for (var face : Direction.Plane.HORIZONTAL) {
                    expected.put(CENTER.relative(face), STONE);
                }
            }
            case "top" -> expected.put(CENTER.below(), STONE);
            case "bottom" -> expected.put(CENTER.above(), STONE);
            default -> throw new AssertionError(mode);
        }

        var fill = config("{mode:'" + mode + "',block:'stone'}");
        var implicit = canvas(min, max, states);
        var explicit = canvas(min, max, states);
        var box = config("{op:'box_select',config:{box:{from:[-2,62,-2],to:[2,66,2]}}}");
        explicit.filter(ToolSelection.combine(explicit, box)::contains);
        RegionOperation.apply(implicit, AxiomTool.FILL, fill);
        RegionOperation.apply(explicit, AxiomTool.FILL, fill);
        changes(implicit, expected);
        changes(explicit, expected);
    }

    private static void nearestTies() {
        var states = Map.of(CENTER.above(), STONE, CENTER.east(), DIRT);
        var box = canvas(CENTER.offset(-1, -1, -1), CENTER.offset(1, 1, 1), states);
        box.filter(CENTER::equals);
        RegionOperation.apply(box, AxiomTool.FILL_NEAREST, config("{}"));
        changes(box, Map.of(CENTER, STONE));

        var points = canvas(box.area.min(), box.area.max(), states);
        points.filter(CENTER::equals);
        RegionOperation.apply(points, AxiomTool.FILL_NEAREST, config("{'input':'points'}"));
        changes(points, Map.of(CENTER, DIRT));

        var filtered = canvas(box.area.min(), box.area.max(), states);
        filtered.filter(CENTER::equals);
        RegionOperation.apply(filtered, AxiomTool.FILL_NEAREST,
                config("{'input':'points','sourceMatch':'minecraft:stone'}"));
        changes(filtered, Map.of(CENTER, STONE));
    }

    private static void nearestDistanceAndMask() {
        var p00 = CENTER;
        var p10 = CENTER.east();
        var p20 = CENTER.east(2);
        var p30 = CENTER.east(3);
        var c = canvas(CENTER, CENTER.offset(4, 0, 2), Map.of(CENTER.east(4), GOLD, p30.south(2), LOG_X));
        c.filter(Set.of(p00, p10, p20, p30, p00.south(), p10.south(), p20.south(), p30.south())::contains);
        RegionOperation.apply(c, AxiomTool.FILL_NEAREST, config("{'input':'points'}"));
        // From p00 the gold source is four walking steps away; the log is five but has squared distance 13.
        changes(c, Map.of(p00, LOG_X, p10, LOG_X, p20, GOLD, p30, GOLD,
                p00.south(), LOG_X, p10.south(), LOG_X, p20.south(), LOG_X, p30.south(), LOG_X));

        var gap = canvas(CENTER, CENTER.east(4),
                Map.of(CENTER, STONE, CENTER.east(3), Blocks.VOID_AIR.defaultBlockState(),
                        CENTER.east(4), GOLD));
        gap.filter(p -> !p.equals(CENTER.east(2)));
        RegionOperation.apply(gap, AxiomTool.FILL_NEAREST, config("{'input':'points'}"));
        changes(gap, Map.of(CENTER.east(), STONE));
    }

    private static void nearestInvalidInput() {
        var c = canvas(CENTER, CENTER.east(3), Map.of(CENTER, STONE));
        c.filter(Set.of(CENTER.east(), CENTER.east(3))::contains);
        reject(() -> RegionOperation.apply(c, AxiomTool.FILL_NEAREST, config("{}")), "input=points");
        changes(c, Map.of());
    }

    private static BlockPos column(int y) {
        return new BlockPos(0, y, 0);
    }

    private static void gravityCompaction() {
        var c = canvas(column(1), column(7), Map.of(column(1), STONE, column(5), LOG_X, column(7), GOLD));
        RegionOperation.apply(c, AxiomTool.SIMULATE_GRAVITY, config(GRAVITY_SOURCE));
        changes(c, Map.of(column(2), LOG_X, column(3), GOLD, column(5), Canvas.AIR, column(7), Canvas.AIR));
    }

    private static void gravityHardGap() {
        var c = canvas(column(1), column(7), Map.of(column(1), STONE, column(4), STONE, column(3), LOG_X,
                column(7), GOLD));
        RegionOperation.apply(c, AxiomTool.SIMULATE_GRAVITY, config("""
                {"sourceSelector":{"op":"box_select","config":{"box":{"from":[0,3,0]}},
                  "steps":[{"op":"box_select","combine":"add","config":{"box":{"from":[0,7,0]}}}]}}
                """));
        changes(c, Map.of(column(2), LOG_X, column(3), Canvas.AIR, column(5), GOLD, column(7), Canvas.AIR));

        var overlap = canvas(column(1), column(4), Map.of(column(1), STONE, column(3), LOG_X, column(4), GOLD));
        overlap.filter(p -> p.getY() >= 2);
        RegionOperation.apply(overlap, AxiomTool.SIMULATE_GRAVITY, config("{}"));
        changes(overlap, Map.of(column(2), LOG_X, column(3), GOLD, column(4), Canvas.AIR));
    }

    private static void gravityRejection() {
        var unknown = canvas(column(2), column(7), Map.of(column(5), STONE, column(7), GOLD));
        reject(() -> RegionOperation.apply(unknown, AxiomTool.SIMULATE_GRAVITY, config("{}")), "Expand from/to");
        changes(unknown, Map.of());

        var states = Map.of(column(1), STONE, column(5), STONE, column(7), GOLD);
        var protectedCell = canvas(column(1), column(7), states);
        protectedCell.filter(p -> !p.equals(column(2)));
        reject(() -> RegionOperation.apply(protectedCell, AxiomTool.SIMULATE_GRAVITY, config(GRAVITY_SOURCE)),
                "writable source and destination");
        changes(protectedCell, Map.of());

        var entity = canvas(column(1), column(7), states, Map.of(column(7), Canvas.ENTITY_PRESENT));
        reject(() -> RegionOperation.apply(entity, AxiomTool.SIMULATE_GRAVITY, config(GRAVITY_SOURCE)), "block entity");
        changes(entity, Map.of());
        var unverified = canvas(column(1), column(7), states, Map.of(column(3), Canvas.ENTITY_UNKNOWN));
        reject(() -> RegionOperation.apply(unverified, AxiomTool.SIMULATE_GRAVITY, config(GRAVITY_SOURCE)),
                "block entity");
        changes(unverified, Map.of());
    }

    private static Map<BlockPos, BlockState> stoneCube() {
        var states = new HashMap<BlockPos, BlockState>();
        for (var p : BlockPos.betweenClosed(CENTER.offset(-1, -1, -1), CENTER.offset(1, 1, 1))) {
            states.put(p.immutable(), STONE);
        }
        return states;
    }

    private static Canvas hollowCanvas(Map<BlockPos, BlockState> states) {
        var c = canvas(CENTER.offset(-2, -2, -2), CENTER.offset(2, 2, 2), states);
        c.filter(p -> Math.abs(p.getX()) <= 1 && Math.abs(p.getY() - 64) <= 1 && Math.abs(p.getZ()) <= 1);
        return c;
    }

    private static void hollowOutside() {
        var solid = hollowCanvas(stoneCube());
        RegionOperation.apply(solid, AxiomTool.HOLLOW, config("{}"));
        changes(solid, Map.of(CENTER, Canvas.AIR));

        var tunnel = stoneCube();
        tunnel.remove(CENTER.east());
        var open = hollowCanvas(tunnel);
        RegionOperation.apply(open, AxiomTool.HOLLOW, config("{}"));
        changes(open, Map.of());
    }

    private static void hollowEnclosedAndPartial() {
        var states = new HashMap<BlockPos, BlockState>();
        states.put(CENTER, STONE);
        for (var d : Direction.values()) {
            states.put(CENTER.relative(d), STONE);
        }
        var c = canvas(CENTER.offset(-1, -1, -1), CENTER.offset(1, 1, 1), states);
        c.filter(CENTER::equals);
        RegionOperation.apply(c, AxiomTool.HOLLOW, config("{}"));
        changes(c, Map.of(CENTER, Canvas.AIR));

        states.put(CENTER.east(), Blocks.STONE_SLAB.defaultBlockState());
        var partial = canvas(c.area.min(), c.area.max(), states);
        partial.filter(CENTER::equals);
        RegionOperation.apply(partial, AxiomTool.HOLLOW, config("{}"));
        changes(partial, Map.of());
    }

    private static void hollowFillGaps() {
        var cavity = stoneCube();
        cavity.remove(CENTER);
        var sealed = hollowCanvas(cavity);
        RegionOperation.apply(sealed, AxiomTool.HOLLOW,
                config("{'mode':'fillGaps','block':'minecraft:gold_block'}"));
        changes(sealed, Map.of(CENTER, GOLD));

        var shell = canvas(CENTER.offset(-1, -1, -1), CENTER.offset(1, 1, 1), stoneCube());
        RegionOperation.apply(shell, AxiomTool.HOLLOW, config("{'mode':'shell','thickness':1}"));
        changes(shell, Map.of(CENTER, Canvas.AIR));
    }

    private static void hollowUnknown() {
        var c = canvas(CENTER, CENTER, Map.of(CENTER, STONE));
        reject(() -> RegionOperation.apply(c, AxiomTool.HOLLOW, config("{}")), "Expand from/to");
        changes(c, Map.of());
        reject(() -> RegionOperation.apply(c, AxiomTool.HOLLOW, config("{'mode':'hollow','thickness':2}")),
                "mode=shell");
        changes(c, Map.of());
    }

    private static void hollowUnknownNeighbor() {
        var states = new HashMap<BlockPos, BlockState>();
        states.put(CENTER, STONE);
        for (var d : Direction.values()) {
            states.put(CENTER.relative(d), STONE);
        }
        var unknown = CENTER.east();
        states.put(unknown, Blocks.VOID_AIR.defaultBlockState());
        var min = CENTER.offset(-1, -1, -1);
        var max = CENTER.offset(1, 1, 1);
        var cfg = config("{}");
        var outsideSelection = canvas(min, max, states);
        outsideSelection.filter(CENTER::equals);
        reject(() -> RegionOperation.apply(outsideSelection, AxiomTool.HOLLOW, cfg), "Unknown hollow occlusion");
        changes(outsideSelection, Map.of());

        var insideSelection = canvas(min, max, states);
        insideSelection.filter(Set.of(CENTER, unknown)::contains);
        reject(() -> RegionOperation.apply(insideSelection, AxiomTool.HOLLOW, cfg), "Unknown hollow occlusion");
        changes(insideSelection, Map.of());
    }

    private static BlockState snow(int layers) {
        return Blocks.SNOW.defaultBlockState().setValue(SnowLayerBlock.LAYERS, layers);
    }

    private static void snowRecomputed() {
        var c = canvas(CENTER.offset(-1, 0, -1), CENTER.offset(1, 1, 1),
                Map.of(CENTER, GRASS, CENTER.above(), snow(5)));
        c.filter(Set.of(CENTER, CENTER.above())::contains);
        RegionOperation.apply(c, AxiomTool.SMOOTH_SNOW, config("{}"));
        changes(c, Map.of(CENTER, SNOWY_GRASS, CENTER.above(), snow(1)));

        var unsupported = canvas(CENTER, CENTER.above(), Map.of(CENTER.above(), snow(3)));
        RegionOperation.apply(unsupported, AxiomTool.SMOOTH_SNOW, config("{}"));
        changes(unsupported, Map.of(CENTER.above(), Canvas.AIR));
    }

    private static void snowSelection() {
        var c = canvas(CENTER, CENTER.above(), Map.of(CENTER, GRASS));
        c.filter(CENTER::equals);
        RegionOperation.apply(c, AxiomTool.SMOOTH_SNOW, config("{}"));
        changes(c, Map.of());

        var points = canvas(CENTER, CENTER.offset(1, 1, 0), Map.of(CENTER, GRASS, CENTER.east(), GRASS));
        points.filter(Set.of(CENTER, CENTER.east(), CENTER.above())::contains);
        RegionOperation.apply(points, AxiomTool.SMOOTH_SNOW, config("{'input':'points'}"));
        changes(points, Map.of(CENTER, SNOWY_GRASS, CENTER.above(), snow(1)));
    }

    private static void snowSlope() {
        var states = new HashMap<BlockPos, BlockState>();
        var expected = new HashMap<BlockPos, BlockState>();
        for (int z = -1; z <= 1; z++) {
            states.put(new BlockPos(0, 64, z), STONE);
            states.put(new BlockPos(1, 64, z), STONE);
            states.put(new BlockPos(2, 64, z), STONE);
            states.put(new BlockPos(3, 65, z), STONE);
            expected.put(new BlockPos(0, 65, z), snow(1));
            expected.put(new BlockPos(1, 65, z), snow(5));
            expected.put(new BlockPos(2, 65, z), snow(8));
        }
        var c = canvas(new BlockPos(-1, 64, -1), new BlockPos(3, 66, 1), states);
        c.filter(p -> p.getX() >= 0 && p.getX() <= 2 && p.getY() <= 65);
        RegionOperation.apply(c, AxiomTool.SMOOTH_SNOW, config("{}"));
        changes(c, expected);
    }

    private static void snowProtectedGround() {
        var c = canvas(CENTER, CENTER.above(), Map.of(CENTER, GRASS));
        c.filter(CENTER.above()::equals);
        reject(() -> RegionOperation.apply(c, AxiomTool.SMOOTH_SNOW, config("{'input':'points'}")),
                "writable ground");
        changes(c, Map.of());
    }
}
