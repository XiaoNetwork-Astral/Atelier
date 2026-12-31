package me.bluefunny.atelier.client.axiom;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.function.Predicate;

import com.google.gson.JsonObject;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.SnowLayerBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.phys.shapes.Shapes;

import me.bluefunny.atelier.protocol.Values;

/** Region kernels keep traversal, source state, and the final write set separate. */
final class RegionNeighborhood {
    private static final Direction[] FACES = Direction.values();
    private static final Direction[] BOX_FACES = {
            Direction.UP, Direction.DOWN, Direction.SOUTH, Direction.NORTH, Direction.EAST, Direction.WEST
    };
    private static final Direction[] POINT_FACES = {
            Direction.EAST, Direction.WEST, Direction.UP, Direction.DOWN, Direction.SOUTH, Direction.NORTH
    };

    private RegionNeighborhood() {
    }

    private static BlockBox selection(Canvas c, boolean box) {
        var bounds = c.selectionBounds();
        if (box && bounds != null) {
            c.each(bounds, p -> {
                if (!c.selected(p)) {
                    throw new IllegalArgumentException("An irregular selection needs input=points");
                }
            });
        }
        return bounds;
    }

    private static int cells(Canvas c) {
        return c.area.sizeX() * c.area.sizeY() * c.area.sizeZ();
    }

    private static boolean material(BlockState state) {
        return !state.isAir() && !state.is(Blocks.VOID_AIR);
    }

    private static boolean open(BlockState state) {
        return state.isAir() && !state.is(Blocks.VOID_AIR);
    }

    private record Source(BlockPos pos, BlockState state) {
    }

    private static final class Nearest {
        private final Canvas canvas;
        private final Source[] sources;
        private final BitSet pending;
        private final ArrayDeque<BlockPos> queue = new ArrayDeque<>();

        Nearest(Canvas canvas) {
            this.canvas = canvas;
            sources = new Source[cells(canvas)];
            pending = new BitSet(sources.length);
        }

        void offer(BlockPos p, Source source) {
            int i = canvas.index(p);
            var previous = sources[i];
            if (previous != null && previous.pos.distSqr(p) <= source.pos.distSqr(p)) {
                return;
            }
            sources[i] = source;
            if (!pending.get(i)) {
                pending.set(i);
                queue.add(p);
            }
        }

        void spreadFrom(BlockPos p, Source source) {
            canvas.cost(FACES.length);
            for (var face : POINT_FACES) {
                var next = p.relative(face);
                if (canvas.selected(next) && open(canvas.at(next))) {
                    offer(next, source);
                }
            }
        }

        void spread() {
            while (!queue.isEmpty()) {
                var p = queue.remove();
                int i = canvas.index(p);
                pending.clear(i);
                spreadFrom(p, sources[i]);
            }
        }
    }

    static void fillNearest(Canvas c, JsonObject cfg) {
        boolean box = Canvas.choice(cfg, "input", "box", "points").equals("box");
        var bounds = selection(c, box);
        if (bounds == null) {
            return;
        }
        var sourceMatch = c.source(cfg);
        var nearest = new Nearest(c);
        c.each(bounds, p -> {
            var state = c.at(p);
            if (c.selected(p) && material(state) && sourceMatch.test(p)) {
                nearest.spreadFrom(p, new Source(p, state));
            }
        });
        if (box) {
            // Visit the six faces in axis order without scanning the whole interior for each face.
            for (var face : BOX_FACES) {
                var axis = face.getAxis();
                var min = bounds.min();
                var max = bounds.max();
                int edge = (face.getAxisDirection() == Direction.AxisDirection.POSITIVE ? max : min).get(axis);
                var from = new BlockPos(axis == Direction.Axis.X ? edge : min.getX(),
                        axis == Direction.Axis.Y ? edge : min.getY(), axis == Direction.Axis.Z ? edge : min.getZ());
                var to = new BlockPos(axis == Direction.Axis.X ? edge : max.getX(),
                        axis == Direction.Axis.Y ? edge : max.getY(), axis == Direction.Axis.Z ? edge : max.getZ());
                c.each(BlockBox.of(from, to), p -> offerOutside(c, nearest, sourceMatch, p, face));
            }
        } else {
            c.each(bounds, p -> {
                if (c.selected(p) && open(c.at(p))) {
                    for (var face : POINT_FACES) {
                        c.cost(1);
                        if (offerOutside(c, nearest, sourceMatch, p, face)) {
                            break;
                        }
                    }
                }
            });
        }
        nearest.spread();
        var edits = new LinkedHashMap<BlockPos, BlockState>();
        c.each(bounds, p -> {
            var source = nearest.sources[c.index(p)];
            if (source != null && open(c.at(p))) {
                if (source.state.hasBlockEntity() || carriesEntity(c, source.pos)) {
                    throw new IllegalArgumentException("Cannot copy block entity contents from "
                            + source.pos.toShortString());
                }
                edits.put(p, source.state);
            }
        });
        apply(c, edits);
    }

    private static boolean offerOutside(Canvas c, Nearest nearest, Predicate<BlockPos> sourceMatch,
            BlockPos p, Direction face) {
        if (!open(c.at(p))) {
            return false;
        }
        var q = p.relative(face);
        if (!c.area.contains(q) || c.selected(q)) {
            return false;
        }
        var state = c.at(q);
        if (!material(state) || !sourceMatch.test(q)) {
            return false;
        }
        nearest.offer(p, new Source(q, state));
        return true;
    }

    static void gravity(Canvas c, JsonObject cfg) {
        var sources = cfg.has("sourceSelector")
                ? ToolSelection.combine(c, cfg.getAsJsonObject("sourceSelector"))
                : null;
        var sourceMatch = c.source(cfg);
        var edits = new LinkedHashMap<BlockPos, BlockState>();
        var min = c.area.min();
        var max = c.area.max();
        c.cost(cells(c));
        for (int x = min.getX(); x <= max.getX(); x++) {
            for (int z = min.getZ(); z <= max.getZ(); z++) {
                int landing = min.getY();
                boolean supported = false;
                var unknown = new BlockPos(x, min.getY() - 1, z);
                for (int y = min.getY(); y <= max.getY(); y++) {
                    var p = new BlockPos(x, y, z);
                    var state = c.at(p);
                    if (state.is(Blocks.VOID_AIR)) {
                        unknown = p;
                        supported = false;
                    } else if (material(state) && (sources == null ? c.selected(p) : sources.contains(p))
                            && sourceMatch.test(p)) {
                        if (!supported) {
                            throw new IllegalArgumentException("No confirmed gravity support below " + p.toShortString()
                                    + ". Expand from/to below " + unknown.toShortString()
                                    + " to include solid support; unsupported blocks are not removed.");
                        }
                        if (landing != y) {
                            var target = new BlockPos(x, landing, z);
                            requireMoveCell(c, p);
                            requireMoveCell(c, target);
                            edits.put(p, Canvas.AIR);
                            edits.put(target, state);
                        }
                        landing++;
                    } else if (!state.canBeReplaced()) {
                        supported = true;
                        landing = y + 1;
                    }
                }
            }
        }
        apply(c, edits);
    }

    private static void requireMoveCell(Canvas c, BlockPos p) {
        if (!c.selected(p) || c.at(p).is(Blocks.VOID_AIR)) {
            throw new IllegalArgumentException("Gravity needs a writable source and destination: " + p.toShortString());
        }
        String issue = switch (c.entity(p)) {
            case Canvas.ENTITY_PRESENT -> "has a block entity whose data cannot be moved";
            case Canvas.ENTITY_MISSING -> "is missing its block entity";
            case Canvas.ENTITY_NONE -> c.at(p).hasBlockEntity() ? "has an unverified block entity" : null;
            default -> "has unknown block entity data";
        };
        if (issue != null) {
            throw new IllegalArgumentException("Gravity cannot edit " + p.toShortString() + ": " + issue);
        }
    }

    static void hollow(Canvas c, JsonObject cfg) {
        var mode = cfg.has("thickness") && !cfg.has("mode")
                ? "shell"
                : Canvas.choice(cfg, "mode", "hollow", "fillGaps", "shell");
        if (cfg.has("thickness") && !mode.equals("shell")) {
            throw new IllegalArgumentException("A fixed thickness requires mode=shell");
        }
        if (mode.equals("hollow") && cfg.has("block")) {
            throw new IllegalArgumentException("Use mode=fillGaps or mode=shell to set a material");
        }
        boolean fillGaps = mode.equals("fillGaps");
        var fill = cfg.has("block") || fillGaps ? Canvas.block(cfg) : Canvas.AIR;
        if (fill.is(Blocks.VOID_AIR)) {
            throw new IllegalArgumentException("VOID_AIR is not a hollow material");
        }
        if (fillGaps && !material(fill)) {
            throw new IllegalArgumentException("mode=fillGaps requires a non-air block");
        }
        var bounds = c.selectionBounds();
        if (mode.equals("shell")) {
            int thickness = Values.integer(cfg, "thickness", 1, 1, 64);
            if (bounds != null) {
                fixedShell(c, bounds, fill, thickness);
            }
            return;
        }
        if (bounds == null) {
            return;
        }
        var reachable = new BitSet(cells(c));
        var visible = new BitSet(cells(c));
        var queue = new ArrayDeque<BlockPos>();
        c.each(bounds, p -> {
            if (!c.selected(p) || !c.known(p)) {
                return;
            }
            var state = c.at(p);
            if (state.is(Blocks.VOID_AIR)) {
                return;
            }
            c.cost(FACES.length);
            for (var dir : FACES) {
                var neighbor = p.relative(dir);
                // A selected unknown neighbor cannot prove that this face is enclosed, either.
                var neighborState = occluder(c, neighbor);
                if (!c.selected(neighbor)) {
                    exteriorFace(c, neighbor, neighborState, p, state, dir.getOpposite(), reachable, visible, queue);
                }
            }
        });
        while (!queue.isEmpty()) {
            var p = queue.remove();
            var state = c.at(p);
            c.cost(FACES.length);
            for (var dir : FACES) {
                var neighbor = p.relative(dir);
                if (c.selected(neighbor)) {
                    exteriorFace(c, p, state, neighbor, c.at(neighbor), dir, reachable, visible, queue);
                }
            }
        }
        var edits = new LinkedHashMap<BlockPos, BlockState>();
        c.each(bounds, p -> {
            if (!c.selected(p) || !c.known(p)) {
                return;
            }
            int i = c.index(p);
            var state = c.at(p);
            if (!reachable.get(i) && (fillGaps ? open(state) : material(state) && !visible.get(i))) {
                safeOverwrite(c, p, fill, edits);
            }
        });
        apply(c, edits);
    }

    private static void exteriorFace(Canvas c, BlockPos from, BlockState source, BlockPos to, BlockState target,
            Direction direction,
            BitSet reachable, BitSet visible, ArrayDeque<BlockPos> queue) {
        var near = source.canOcclude() ? source.getFaceOcclusionShape(c, from, direction) : Shapes.empty();
        if (Block.isShapeFullBlock(near)) {
            return;
        }
        int i = c.index(to);
        visible.set(i);
        if (!reachable.get(i) && !Shapes.faceShapeOccludes(near,
                target.canOcclude() ? target.getFaceOcclusionShape(c, to, direction.getOpposite()) : Shapes.empty())) {
            reachable.set(i);
            queue.add(to);
        }
    }

    private static BlockState occluder(Canvas c, BlockPos p) {
        var state = c.at(p);
        if (!c.known(p) || state.is(Blocks.VOID_AIR)) {
            throw new IllegalArgumentException("Unknown hollow occlusion at " + p.toShortString()
                    + ". Expand from/to to include the selection's readable face neighbors.");
        }
        return state;
    }

    private static void fixedShell(Canvas c, BlockBox bounds, BlockState fill, int thickness) {
        var inside = new LinkedHashSet<BlockPos>();
        c.each(bounds, p -> {
            if (c.selected(p) && material(c.at(p))) {
                inside.add(p);
            }
        });
        for (int i = 0; i < thickness && !inside.isEmpty(); i++) {
            var edge = new ArrayList<BlockPos>();
            for (var pos : inside) {
                c.cost(FACES.length);
                for (var d : FACES) {
                    if (!inside.contains(pos.relative(d))) {
                        edge.add(pos);
                        break;
                    }
                }
            }
            inside.removeAll(edge);
        }
        var edits = new LinkedHashMap<BlockPos, BlockState>();
        inside.forEach(p -> safeOverwrite(c, p, fill, edits));
        apply(c, edits);
    }

    private static final class SnowTop {
        private int high;
        private int low;
    }

    static void smoothSnow(Canvas c, JsonObject cfg) {
        boolean box = Canvas.choice(cfg, "input", "box", "points").equals("box");
        var bounds = selection(c, box);
        if (bounds == null) {
            return;
        }
        var tops = new HashMap<BlockPos, SnowTop>();
        var readMin = c.area.min();
        var readMax = c.area.max();
        var elevations = BlockBox.of(new BlockPos(readMin.getX(), bounds.min().getY(), readMin.getZ()),
                new BlockPos(readMax.getX(), bounds.max().getY(), readMax.getZ()));
        c.each(elevations, p -> {
            if (snowSpace(c.at(p)) && terrain(c, p.below())) {
                tops.put(p, new SnowTop());
            }
        });
        snowDistances(c, tops, true);
        snowDistances(c, tops, false);
        var edits = new LinkedHashMap<BlockPos, BlockState>();
        var snowy = BlockStateProperties.SNOWY;
        c.each(bounds, p -> {
            if (!c.selected(p)) {
                return;
            }
            var state = c.at(p);
            var top = tops.get(p);
            if (top == null && !state.is(Blocks.SNOW)) {
                return;
            }
            var support = p.below();
            if (!known(c, support)) {
                throw new IllegalArgumentException("Unknown ground below snow at " + p.toShortString()
                        + ". Expand from/to to include " + support.toShortString());
            }
            var ground = c.at(support);
            if (ground.hasProperty(snowy) && ground.getValue(snowy) != (top != null)) {
                if (!c.selected(support)) {
                    throw new IllegalArgumentException("Snow needs writable ground at " + support.toShortString());
                }
                safeOverwrite(c, support, ground.setValue(snowy, top != null), edits);
            }
            var snow = top == null
                    ? Canvas.AIR
                    : Blocks.SNOW.defaultBlockState()
                            .setValue(SnowLayerBlock.LAYERS, snowLayers(top));
            safeOverwrite(c, p, snow, edits);
        });
        apply(c, edits);
    }

    private static boolean known(Canvas c, BlockPos p) {
        return c.area.contains(p) && !c.at(p).is(Blocks.VOID_AIR);
    }

    private static boolean snowSpace(BlockState state) {
        return open(state) || state.is(Blocks.SNOW);
    }

    private static boolean terrain(Canvas c, BlockPos p) {
        if (!c.area.contains(p)) {
            return false;
        }
        var state = c.at(p);
        return material(state) && !state.is(Blocks.SNOW) && c.collision(p);
    }

    private static void snowDistances(Canvas c, Map<BlockPos, SnowTop> tops, boolean high) {
        var queue = new ArrayDeque<BlockPos>();
        for (var entry : tops.entrySet()) {
            var p = entry.getKey();
            c.cost(4);
            for (var face : Direction.Plane.HORIZONTAL) {
                var next = p.relative(face);
                if (high
                        ? terrain(c, next)
                        : known(c, next) && snowSpace(c.at(next))
                                && known(c, next.below()) && !terrain(c, next.below())) {
                    if (high) {
                        entry.getValue().high = 1;
                    } else {
                        entry.getValue().low = 1;
                    }
                    queue.add(p);
                    break;
                }
            }
        }
        while (!queue.isEmpty()) {
            var p = queue.remove();
            var top = tops.get(p);
            int distance = (high ? top.high : top.low) + 1;
            c.cost(4);
            for (var face : Direction.Plane.HORIZONTAL) {
                var next = p.relative(face);
                var neighbor = tops.get(next);
                if (neighbor != null && (high ? neighbor.high : neighbor.low) == 0) {
                    if (high) {
                        neighbor.high = distance;
                    } else {
                        neighbor.low = distance;
                    }
                    queue.add(next);
                }
            }
        }
    }

    private static int snowLayers(SnowTop top) {
        // A plateau without an uphill edge stays at one layer.
        if (top.high == 0) {
            return 1;
        }
        if (top.low == 0) {
            return Math.max(1, 9 - top.high);
        }
        int span = top.high + top.low - 2;
        return span == 0 ? 4 : 1 + (int) Math.round(7.0 * (top.low - 1) / span);
    }

    private static boolean carriesEntity(Canvas c, BlockPos p) {
        int entity = c.entity(p);
        return entity == Canvas.ENTITY_PRESENT || entity == Canvas.ENTITY_MISSING;
    }

    private static void safeOverwrite(Canvas c, BlockPos p, BlockState state, Map<BlockPos, BlockState> edits) {
        var old = c.at(p);
        if (old == state) {
            return;
        }
        if (old.hasBlockEntity() || state.hasBlockEntity() || carriesEntity(c, p)) {
            throw new IllegalArgumentException("Cannot replace block entity data at " + p.toShortString());
        }
        edits.put(p, state);
    }

    private static void apply(Canvas c, Map<BlockPos, BlockState> edits) {
        c.requireCost(edits.size());
        edits.forEach(c::put);
    }
}
