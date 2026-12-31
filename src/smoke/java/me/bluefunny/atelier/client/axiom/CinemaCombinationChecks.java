package me.bluefunny.atelier.client.axiom;

import static java.util.Map.entry;
import static me.bluefunny.atelier.client.axiom.CanvasExamples.canvas;
import static me.bluefunny.atelier.client.axiom.CanvasExamples.changes;
import static me.bluefunny.atelier.client.axiom.CanvasExamples.config;
import static me.bluefunny.atelier.client.axiom.CanvasExamples.reject;
import static me.bluefunny.atelier.client.axiom.CanvasExamples.verify;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.RotatedPillarBlock;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.Half;
import net.minecraft.world.level.block.state.properties.StairsShape;

import me.bluefunny.atelier.axiom.AxiomTool;
import me.bluefunny.atelier.protocol.Values;

public final class CinemaCombinationChecks {
    private static final BlockPos MIN = p(-1, 7, -4);
    private static final BlockPos MAX = p(13, 16, 9);
    private static final BlockPos FENCE_CENTER = p(5, 10, 2);
    private static final BlockPos AISLE = p(3, 10, -2);
    private static final BlockState EAST_TOP_WET = seat(Direction.EAST, Half.TOP, true);
    private static final BlockState WEST_TOP_WET = seat(Direction.WEST, Half.TOP, true);
    private static final BlockState WEST_BOTTOM = seat(Direction.WEST, Half.BOTTOM, false);
    private static final BlockState WEST_BOTTOM_WET = seat(Direction.WEST, Half.BOTTOM, true);
    private static final BlockState EAST_BOTTOM_WET = seat(Direction.EAST, Half.BOTTOM, true);
    private static final BlockState LOG_Y = Blocks.OAK_LOG.defaultBlockState();
    private static final BlockState LOG_X = LOG_Y.setValue(RotatedPillarBlock.AXIS, Direction.Axis.X);
    private static final BlockState STONE = Blocks.STONE.defaultBlockState();
    private static final BlockState GOLD = Blocks.GOLD_BLOCK.defaultBlockState();
    private static final BlockState DIRT = Blocks.DIRT.defaultBlockState();
    private static final BlockState FENCE = Blocks.OAK_FENCE.defaultBlockState();
    private static final BlockState CONNECTED = FENCE.setValue(BlockStateProperties.EAST, true)
            .setValue(BlockStateProperties.WEST, true);

    private static final Map<BlockPos, BlockState> MODULE = Map.of(
            p(0, 10, 0), EAST_TOP_WET, p(1, 10, 0), WEST_BOTTOM,
            p(0, 10, 1), LOG_X, p(1, 10, 1), LOG_Y,
            p(0, 10, 2), STONE, p(1, 10, 2), WEST_BOTTOM_WET);
    private static final Map<BlockPos, BlockState> ORIGINAL = with(MODULE, Map.of(
            p(7, 10, 1), EAST_TOP_WET, p(8, 10, 0), GOLD, p(9, 10, 2), GOLD,
            p(0, 8, 8), DIRT, p(5, 8, 8), DIRT, p(2, 15, 8), GOLD, p(0, 8, 9), DIRT,
            p(4, 10, 2), FENCE, FENCE_CENTER, FENCE, p(6, 10, 2), FENCE));
    private static final Map<BlockPos, BlockState> MIRROR = Map.of(
            p(9, 10, 0), WEST_TOP_WET, p(8, 10, 2), EAST_BOTTOM_WET);
    private static final Map<BlockPos, BlockState> SECOND_MIRROR = Map.of(
            p(12, 10, 0), WEST_TOP_WET, p(11, 10, 2), EAST_BOTTOM_WET);
    // The three additional modules begin at (2,10,0), (0,10,-3) and (2,10,-3).
    private static final Map<BlockPos, BlockState> ROWS = Map.ofEntries(
            entry(p(2, 10, 0), EAST_TOP_WET), entry(p(3, 10, 0), WEST_BOTTOM),
            entry(p(2, 10, 1), LOG_X), entry(p(3, 10, 1), LOG_Y),
            entry(p(2, 10, 2), STONE), entry(p(3, 10, 2), WEST_BOTTOM_WET),
            entry(p(0, 10, -3), EAST_TOP_WET), entry(p(1, 10, -3), WEST_BOTTOM),
            entry(p(0, 10, -2), LOG_X), entry(p(1, 10, -2), LOG_Y),
            entry(p(0, 10, -1), STONE), entry(p(1, 10, -1), WEST_BOTTOM_WET),
            entry(p(2, 10, -3), EAST_TOP_WET), entry(p(3, 10, -3), WEST_BOTTOM),
            entry(p(2, 10, -2), LOG_X), entry(AISLE, LOG_Y),
            entry(p(2, 10, -1), STONE), entry(p(3, 10, -1), WEST_BOTTOM_WET));
    private static final Map<BlockPos, BlockState> RAMP = Map.of(
            p(0, 9, 8), DIRT, p(0, 10, 8), DIRT,
            p(5, 9, 8), DIRT, p(5, 10, 8), DIRT, p(5, 11, 8), DIRT, p(5, 12, 8), DIRT,
            p(5, 13, 8), DIRT, p(5, 14, 8), DIRT, p(5, 15, 8), DIRT);

    private CinemaCombinationChecks() {
    }

    public static void run() {
        verify(CinemaCombinationChecks::cinema, CinemaCombinationChecks::protectedAisle,
                CinemaCombinationChecks::unreadableFenceNeighbor);
    }

    private static void cinema() {
        var input = canvas(MIN, MAX, ORIGINAL);
        measure(input);
        var module = selectModule(input);
        var sparse = without(module, p(1, 10, 1));
        require(ToolSelection.combine(input, sparse).equals(Set.of(
                p(0, 10, 0), p(1, 10, 0), p(0, 10, 1), p(0, 10, 2), p(1, 10, 2))), sparse);
        var wetSeats = config("{\"match\":\"minecraft:oak_stairs[waterlogged=true]\"}");
        var filtered = selection(input, query(input, AxiomTool.MASK, wetSeats, sparse),
                Set.of(p(0, 10, 0), p(1, 10, 2)));
        layer(input, ORIGINAL, Map.of());

        var mirror = next(input);
        edit(mirror, AxiomTool.BUILDER_CLONE, cloneConfig(filtered, 8), boxSelector(p(8, 10, 0), p(9, 10, 2)));
        layer(mirror, ORIGINAL, MIRROR);
        var second = next(mirror);
        edit(second, AxiomTool.BUILDER_CLONE, cloneConfig(filtered, 11), boxSelector(p(11, 10, 0), p(12, 10, 2)));
        layer(second, with(ORIGINAL, MIRROR), SECOND_MIRROR);
        layer(mirror, ORIGINAL, MIRROR);
        layer(input, ORIGINAL, Map.of());

        // The mirrors were previews only: the unmodified source feeds the full, unfiltered stack.
        var stack = next(input);
        edit(stack, AxiomTool.BUILDER_STACK, stackConfig(module), boxSelector(p(0, 10, -3), p(3, 10, 2)));
        layer(stack, ORIGINAL, ROWS);
        var flat = next(stack);
        materials(flat, boxSelector(p(0, 10, -3), p(3, 10, 2)), 24, 6,
                Map.of("minecraft:oak_stairs", 12, "minecraft:oak_log", 8, "minecraft:stone", 4));
        var stacked = with(ORIGINAL, ROWS);
        layer(flat, stacked, Map.of());

        // A plane rising one per X reaches Y=10 and Y=15 at the two low columns, even beyond its end.
        // The brush is offset in Z, the higher column must not be lowered, and the side column is off the stroke.
        var slope = next(flat);
        edit(slope, AxiomTool.SLOPE, config("""
                {"points":[[0,11,8],[5,11,8]],"radius":0,"start":[0,10,6],"end":[4,14,6],
                 "shape":"plane","raiseLowerMode":"raise","smoothing":0,"falloffType":"none","verticalSearch":8}
                """), null);
        layer(slope, stacked, RAMP);
        layer(stack, ORIGINAL, ROWS);

        var sloped = with(stacked, RAMP);
        var repair = next(slope);
        edit(repair, AxiomTool.UPDATE_BLOCKS, new JsonObject(), boxSelector(FENCE_CENTER, FENCE_CENTER));
        layer(repair, sloped, Map.of(FENCE_CENTER, CONNECTED));
        layer(slope, stacked, RAMP);
        var finished = next(repair);
        // Deliberately include the air cell immediately above the lower ramp landing.
        materials(finished, config("""
                {"op":"box_select","config":{"box":{"from":[0,10,-3],"to":[3,10,2]}},"steps":[
                  {"combine":"add","op":"box_select","config":{"box":{"from":[4,10,2],"to":[6,10,2]}}},
                  {"combine":"add","op":"box_select","config":{"box":{"from":[0,8,8],"to":[0,11,8]}}},
                  {"combine":"add","op":"box_select","config":{"box":{"from":[5,8,8],"to":[5,15,8]}}}
                ]}
                """), 39, 10, Map.of("minecraft:oak_stairs", 12, "minecraft:oak_log", 8,
                "minecraft:stone", 4, "minecraft:dirt", 11, "minecraft:oak_fence", 3, "minecraft:air", 1));
        layer(finished, with(sloped, Map.of(FENCE_CENTER, CONNECTED)), Map.of());
        layer(repair, sloped, Map.of(FENCE_CENTER, CONNECTED));
        layer(mirror, ORIGINAL, MIRROR);
        layer(second, with(ORIGINAL, MIRROR), SECOND_MIRROR);
        layer(input, ORIGINAL, Map.of());
    }

    private static void protectedAisle() {
        var c = canvas(MIN, MAX, ORIGINAL);
        var source = stackConfig(selectModule(c));
        var writeMask = without(boxSelector(MIN, MAX), AISLE);
        reject(() -> edit(c, AxiomTool.BUILDER_STACK, source, writeMask),
                "Selector excludes builder write at 3, 10, -2");
        layer(c, ORIGINAL, Map.of());
    }

    private static void unreadableFenceNeighbor() {
        var c = canvas(FENCE_CENTER, FENCE_CENTER, Map.of(FENCE_CENTER, FENCE));
        reject(() -> edit(c, AxiomTool.UPDATE_BLOCKS, new JsonObject(), boxSelector(FENCE_CENTER, FENCE_CENTER)),
                "Shape input is unknown");
        layer(c, Map.of(FENCE_CENTER, FENCE), Map.of());
    }

    private static void measure(Canvas c) {
        var cfg = config("""
                {"points":[[0,10,0],[0,10,-3]]}
                """);
        request(c, AxiomTool.RULER, cfg, null);
        var ruler = ToolSelection.ruler(c.area, cfg);
        require(ruler.get("unit").getAsString().equals("block") && ruler.get("length").getAsDouble() == 3
                && ruler.get("manhattan").getAsLong() == 3
                && ruler.getAsJsonArray("segmentBlocks").get(0).getAsInt() == 4
                && Set.copyOf(Values.points(ruler, "centers")).equals(Set.of(p(0, 10, -2), p(0, 10, -1))), ruler);
        layer(c, ORIGINAL, Map.of());
    }

    private static JsonObject selectModule(Canvas c) {
        return selection(c, query(c, AxiomTool.BOX_SELECT, config("""
                {"box":{"from":[1,10,2],"to":[0,10,0]}}
                """), null), MODULE.keySet());
    }

    private static JsonObject selection(Canvas c, JsonObject reply, Set<BlockPos> expected) {
        require(reply.has("selector") && !reply.get("truncated").getAsBoolean()
                && reply.get("count").getAsInt() == expected.size()
                && Set.copyOf(Values.points(reply, "sample")).equals(expected), reply);
        var selector = reply.getAsJsonObject("selector");
        require(ToolSelection.combine(c, selector).equals(expected), selector);
        return selector;
    }

    private static void materials(Canvas c, JsonObject selector, int total, int states, Map<String, Integer> counts) {
        var result = query(c, AxiomTool.ANALYZE, new JsonObject(), selector);
        var blocks = result.getAsJsonObject("blocks");
        var percent = result.getAsJsonObject("blockPercent");
        require(result.get("count").getAsInt() == total && result.get("distinct").getAsInt() == states
                && result.get("distinctBlocks").getAsInt() == counts.size() && blocks.keySet().equals(counts.keySet())
                && percent.keySet().equals(counts.keySet()), result);
        counts.forEach((id, n) -> require(blocks.get(id).getAsInt() == n
                && Math.abs(percent.get(id).getAsDouble() - 100.0 * n / total) < 1e-9, result));
    }

    private static JsonObject boxSelector(BlockPos min, BlockPos max) {
        var box = new JsonObject();
        box.add("from", Values.point(min));
        box.add("to", Values.point(max));
        var cfg = new JsonObject();
        cfg.add("box", box);
        var selector = new JsonObject();
        selector.addProperty("op", AxiomTool.BOX_SELECT.id());
        selector.add("config", cfg);
        return selector;
    }

    private static JsonObject without(JsonObject original, BlockPos pos) {
        var selector = original.deepCopy();
        var exclusion = boxSelector(pos, pos);
        exclusion.addProperty("combine", "subtract");
        var steps = new JsonArray();
        steps.add(exclusion);
        selector.add("steps", steps);
        return selector;
    }

    private static JsonObject cloneConfig(JsonObject source, int offset) {
        var cfg = config("""
                {"mirror":"x","air":true}
                """);
        cfg.add("offset", Values.point(p(offset, 0, 0)));
        cfg.add("sourceSelector", source);
        return cfg;
    }

    private static JsonObject stackConfig(JsonObject source) {
        var cfg = config("""
                {"repeat":[1,0,-1]}
                """);
        cfg.add("sourceSelector", source);
        return cfg;
    }

    private static JsonObject request(Canvas c, AxiomTool op, JsonObject cfg, JsonObject selector) {
        var args = Values.box(c.area);
        args.addProperty("op", op.id());
        args.add("config", cfg);
        if (selector != null) {
            args.add("selector", selector);
        }
        AxiomTool.check(args, op.edit());
        return args;
    }

    private static Set<BlockPos> writeMask(Canvas c, JsonObject selector) {
        var mask = selector == null ? null : ToolSelection.combine(c, selector);
        c.filter(mask == null ? p -> true : mask::contains);
        return mask;
    }

    private static JsonObject query(Canvas c, AxiomTool op, JsonObject cfg, JsonObject selector) {
        var args = request(c, op, cfg, selector);
        return ToolSelection.query(c, op, cfg, writeMask(c, selector), args);
    }

    private static void edit(Canvas c, AxiomTool op, JsonObject cfg, JsonObject selector) {
        request(c, op, cfg, selector);
        writeMask(c, selector);
        switch (op) {
            case BUILDER_CLONE, BUILDER_STACK -> Transform.apply(c, op, cfg);
            case SLOPE -> Landscape.apply(c, op, cfg);
            case UPDATE_BLOCKS -> RegionOperation.apply(c, op, cfg);
            default -> throw new AssertionError(op);
        }
    }

    private static Canvas next(Canvas preview) {
        var states = new HashMap<BlockPos, BlockState>();
        for (var pos : BlockPos.betweenClosed(preview.area.min(), preview.area.max())) {
            var state = preview.result(pos);
            if (state != Canvas.AIR) {
                states.put(pos.immutable(), state);
            }
        }
        return canvas(preview.area.min(), preview.area.max(), states);
    }

    private static void layer(Canvas c, Map<BlockPos, BlockState> before, Map<BlockPos, BlockState> edits) {
        changes(c, edits);
        for (var pos : BlockPos.betweenClosed(c.area.min(), c.area.max())) {
            var source = before.getOrDefault(pos, Canvas.AIR);
            var result = edits.getOrDefault(pos, source);
            if (c.at(pos) != source || c.result(pos) != result) {
                throw new AssertionError("Wrong source or result at " + pos + ": expected " + source + " -> "
                        + result + ", got " + c.at(pos) + " -> " + c.result(pos));
            }
        }
    }

    private static Map<BlockPos, BlockState> with(Map<BlockPos, BlockState> before, Map<BlockPos, BlockState> edits) {
        var result = new HashMap<>(before);
        result.putAll(edits);
        return result;
    }

    private static BlockState seat(Direction facing, Half half, boolean wet) {
        return Blocks.OAK_STAIRS.defaultBlockState().setValue(StairBlock.FACING, facing)
                .setValue(StairBlock.HALF, half).setValue(StairBlock.SHAPE, StairsShape.STRAIGHT)
                .setValue(BlockStateProperties.WATERLOGGED, wet);
    }

    private static BlockPos p(int x, int y, int z) {
        return new BlockPos(x, y, z);
    }

    private static void require(boolean condition, Object detail) {
        if (!condition) {
            throw new AssertionError(detail);
        }
    }
}
