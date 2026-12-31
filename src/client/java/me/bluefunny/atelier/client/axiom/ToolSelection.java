package me.bluefunny.atelier.client.axiom;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Predicate;
import java.util.stream.Stream;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.moulberry.axiom.block_maps.FamilyMap;
import com.moulberry.axiom.collections.PositionSet;
import com.moulberry.axiom.mask.MaskElement;
import com.moulberry.axiom.rasterization.Rasterization2D;
import com.moulberry.axiom.tools.magic_select.MagicSelectionRangedTask;
import com.moulberry.axiom.tools.magic_select.MagicSelectionTask;

import org.joml.Vector2i;

import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.phys.Vec3;

import me.bluefunny.atelier.axiom.AxiomCanvas;
import me.bluefunny.atelier.axiom.AxiomTool;
import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.protocol.Values;

final class ToolSelection {
    private static final int SAMPLE_PAGE = 16;

    private ToolSelection() {
    }

    private record Connected(Set<BlockPos> cells, int limit, boolean truncated) {
        String limitMessage() {
            return "Connected selection exceeds limit " + limit
                    + ". Narrow the workspace or select a higher limit.";
        }

        Set<BlockPos> complete() {
            if (truncated) {
                throw new IllegalArgumentException(limitMessage());
            }
            return cells;
        }
    }

    static void fill(Canvas c, JsonObject cfg, BlockState target) {
        boolean water = target == Blocks.WATER.defaultBlockState();
        var wet = BlockStateProperties.WATERLOGGED;
        var cells = connection(c, cfg, true, water, null, null).complete();
        for (var p : cells) {
            var state = c.at(p);
            c.put(p, water && state.hasProperty(wet) ? state.setValue(wet, true) : target);
        }
    }

    static JsonObject leakCheck(Canvas c, JsonObject cfg) {
        return leakCheck(c, cfg, null);
    }

    static JsonObject leakCheck(Canvas c, JsonObject cfg, JsonObject selector) {
        var scan = new LeakScan(leakScope(c, selector));
        var connected = connection(c, cfg, true, Canvas.block(cfg) == Blocks.WATER.defaultBlockState(), scan, null);
        var min = c.area.min();
        var max = c.area.max();
        boolean down = Values.flag(cfg, "down", true);
        boolean up = Values.flag(cfg, "up", false);
        boolean horizontal = Values.flag(cfg, "horizontal", true);
        var sample = new JsonArray();
        for (var p : connected.cells()) {
            if (down && p.getY() == min.getY() || up && p.getY() == max.getY()
                    || horizontal && (p.getX() == min.getX() || p.getX() == max.getX()
                            || p.getZ() == min.getZ() || p.getZ() == max.getZ())) {
                sample.add(Values.point(p));
                if (sample.size() == SAMPLE_PAGE) {
                    break;
                }
            }
        }
        boolean boundary = !sample.isEmpty();
        var result = new JsonObject();
        result.addProperty("reached", connected.cells().size());
        result.addProperty("touchesBoundary", boundary);
        result.add("boundarySample", sample);
        result.addProperty("truncated", connected.truncated());
        result.addProperty("unknown", scan.unknown);
        result.addProperty("status", boundary
                ? "open"
                : connected.truncated() || scan.unknown
                        ? "indeterminate"
                        : connected.cells().isEmpty() ? "not_reached" : "contained_in_workspace");
        result.addProperty("boundaryMeaning", "Reached cells on workspace faces in an enabled direction. "
                + "The scan cannot determine conditions beyond the workspace; an incomplete scan cannot establish containment.");
        return result;
    }

    private static final class LeakScan {
        private final Predicate<BlockPos> scope;
        private boolean unknown;

        private LeakScan(Predicate<BlockPos> scope) {
            this.scope = scope;
        }
    }

    // Diagnostic bounds deliberately keep unread cells that cannot be actual selection members.
    private static Predicate<BlockPos> leakScope(Canvas c, JsonObject selector) {
        if (selector == null) {
            return null;
        }
        var scope = leakBox(c, selector);
        for (var step : AxiomTool.steps(selector)) {
            var box = leakBox(c, step);
            scope = switch (Values.required(step, "combine")) {
                case "replace" -> box;
                case "add" -> scope == null || box == null ? null : scope.or(box);
                // A non-geometric filter can only shrink an intersection or a difference.
                case "subtract" -> box == null ? scope : scope == null ? box.negate() : scope.and(box.negate());
                case "intersect" -> scope == null ? box : box == null ? scope : scope.and(box);
                default -> null;
            };
        }
        return scope;
    }

    private static Predicate<BlockPos> leakBox(Canvas c, JsonObject selector) {
        var cfg = selector.getAsJsonObject("config");
        if (!"box_select".equals(Values.required(selector, "op")) || Values.flag(cfg, "fit", false)) {
            return null;
        }
        var box = configuredBox(c, cfg);
        return Values.flag(selector, "invert", false) ? p -> !box.contains(p) : box::contains;
    }

    private static Connected magic(Canvas c, JsonObject cfg, Set<BlockPos> scope) {
        var surface = Values.flag(cfg, "surface", false) ? new SurfaceScan() : null;
        var certain = connection(c, cfg, false, false, null, surface);
        if (scope != null) {
            certain.cells().retainAll(scope);
        }
        if (surface != null && surface.missing != null && !certain.truncated()
                && (scope == null || certain.cells().size() != scope.size())) {
            // Unknown exposure can change traversal even outside the output scope.
            surface.possible = true;
            var possible = connection(c, cfg, false, false, null, surface);
            if (scope != null) {
                possible.cells().retainAll(scope);
            }
            if (possible.truncated() || !certain.cells().equals(possible.cells())) {
                throw unobservedSurface(surface.missing);
            }
        }
        return certain;
    }

    static boolean selectable(Canvas c, BlockPos pos) {
        return c.known(pos) && !c.at(pos).is(Blocks.VOID_AIR);
    }

    private static boolean traversable(Canvas c, BlockPos pos, boolean fill, LeakScan scan) {
        if (scan == null) {
            return (!fill || c.selected(pos)) && selectable(c, pos);
        }
        if (selectable(c, pos)) {
            return !fill || c.selected(pos);
        }
        if (c.area.contains(pos) && (scan.scope == null || scan.scope.test(pos))) {
            scan.unknown = true;
        }
        return false;
    }

    private static Connected connection(Canvas c, JsonObject cfg, boolean fill, boolean water, LeakScan scan,
            SurfaceScan surface) {
        var start = c.point(cfg, "at");
        int limit = Values.integer(cfg, "limit", 100000, 1, 100000);
        int range = Math.clamp(Values.integer(cfg, "range", 1, 0, 127), 1, 5);
        boolean up = Values.flag(cfg, "up", !fill);
        boolean down = Values.flag(cfg, "down", true);
        boolean horizontal = Values.flag(cfg, "horizontal", true);
        var result = new LinkedHashSet<BlockPos>();
        if (!traversable(c, start, fill, scan)) {
            return new Connected(result, limit, false);
        }
        boolean collision = surface != null && c.collision(start);
        var seedExposure = surface == null ? Exposure.OPEN : surface.inspect(c, start, collision);
        if (seedExposure == Exposure.CLOSED) {
            result.add(start);
            return new Connected(result, limit, false);
        }
        boolean expand = seedExposure != Exposure.UNKNOWN || surface.possible;

        var compare = Canvas.choice(cfg, "compare", "block", "state", "collision", "material", "solid");
        boolean free = fill && !cfg.has("compare");
        var seed = c.at(start);
        boolean corners = range == 1 && Values.flag(cfg, "corners", !fill && !compare.equals("material"));
        if (compare.equals("material") && corners) {
            throw new IllegalArgumentException("Material comparison supports face neighbors only");
        }
        var family = compare.equals("material") ? FamilyMap.getFamilyForBase(seed.getBlock()) : null;
        if (compare.equals("material") && family == null) {
            if (!expand) {
                result.add(start);
                return new Connected(result, limit, false);
            }
            MaskElement allowed = context -> {
                var pos = new BlockPos(context.getX(), context.getY(), context.getZ());
                return traversable(c, pos, fill, scan)
                        && (surface == null || pos.equals(start) || surface.open(c, pos, collision));
            };
            int flags = (up ? MagicSelectionTask.PROPAGATION_FLAG_UP : 0)
                    | (down ? MagicSelectionTask.PROPAGATION_FLAG_DOWN : 0)
                    | (horizontal ? MagicSelectionTask.PROPAGATION_FLAG_HORIZONTAL : 0);
            var positions = new PositionSet();
            var level = AtelierClient.workLevel();
            return EditorInput.run(c, Canvas.AIR, allowed, () -> {
                var task = range > 1
                        ? new MagicSelectionRangedTask(positions, level, start, 3, allowed, range, flags)
                        : new MagicSelectionTask(positions, level, start, 3, allowed, flags);
                task.fill(limit + 1);
                positions.forEach((x, y, z) -> {
                    var pos = c.inside(new BlockPos(x, y, z));
                    if (result.size() < limit && traversable(c, pos, fill, scan)) {
                        result.add(pos);
                    }
                });
                c.cost(result.size());
                return new Connected(result, limit, positions.count() > limit);
            });
        }

        Predicate<BlockPos> blockMatches = p -> {
            var state = c.at(p);
            if (free) {
                if (water && state.hasProperty(BlockStateProperties.WATERLOGGED)) {
                    return !state.getValue(BlockStateProperties.WATERLOGGED);
                }
                return !c.collision(p) && !(water && state.getFluidState().isSource());
            }
            return switch (compare) {
                case "state" -> state == seed;
                case "collision" -> c.collision(p);
                case "solid" -> !state.isAir();
                case "material" -> {
                    if (state.is(seed.getBlock())) {
                        yield true;
                    }
                    var member = FamilyMap.typeReplace(state, family, p, c);
                    yield member != null && state.is(member.getBlock());
                }
                default -> state.is(seed.getBlock());
            };
        };
        if (!blockMatches.test(start)) {
            // A closed seed is kept even when the comparison would reject an exposed seed.
            if (seedExposure == Exposure.UNKNOWN && surface.possible) {
                result.add(start);
            }
            return new Connected(result, limit, false);
        }
        if (!expand) {
            result.add(start);
            return new Connected(result, limit, false);
        }
        Predicate<BlockPos> matches = surface == null
                ? blockMatches
                : p -> blockMatches.test(p) && surface.open(c, p, collision);
        var steps = new ArrayList<BlockPos>();
        if (down) {
            steps.add(BlockPos.ZERO.below());
        }
        if (up) {
            steps.add(BlockPos.ZERO.above());
        }
        if (horizontal) {
            for (var d : Direction.Plane.HORIZONTAL) {
                steps.add(BlockPos.ZERO.relative(d));
            }
            if (corners) {
                for (int y = down ? -1 : 0; y <= (up ? 1 : 0); y++) {
                    for (int z = -1; z <= 1; z++) {
                        for (int x = -1; x <= 1; x++) {
                            if (Math.abs(x) + Math.abs(y) + Math.abs(z) > 1) {
                                steps.add(new BlockPos(x, y, z));
                            }
                        }
                    }
                }
            }
        }
        if (range > 1) {
            Predicate<BlockPos> rangedMatches = fill ? p -> c.selected(p) && matches.test(p) : matches;
            return ranged(c, start, limit, range, steps, rangedMatches, scan);
        }
        var pending = new ArrayDeque<BlockPos>();
        pending.add(start);
        var visited = new BitSet();
        visited.set(c.index(start));
        var cursor = new BlockPos.MutableBlockPos();
        // With the magic wand a reached face will continue around its own corners. Flood fill tests all offsets.
        var reached = corners && !fill ? new BitSet() : null;
        while (!pending.isEmpty()) {
            if (result.size() == limit) {
                return new Connected(result, limit, true);
            }
            var pos = pending.removeFirst();
            result.add(pos);
            for (var delta : steps) {
                cursor.set(pos.getX() + delta.getX(), pos.getY() + delta.getY(), pos.getZ() + delta.getZ());
                if (!c.area.contains(cursor)) {
                    continue;
                }
                int index = c.index(cursor);
                if (visited.get(index) || reached != null && coveredByFace(c, pos, delta, reached)) {
                    continue;
                }
                c.cost(1);
                visited.set(index);
                if (traversable(c, cursor, fill, scan) && matches.test(cursor)) {
                    pending.addLast(cursor.immutable());
                    if (reached != null) {
                        reached.set(c.index(cursor));
                    }
                }
            }
        }
        return new Connected(result, limit, false);
    }

    // Distance is measured in face steps since the last match, not from the original seed.
    // A shorter route to an already explored gap can expose a still-unseen matching cell.
    private static Connected ranged(Canvas c, BlockPos start, int limit, int range, Iterable<BlockPos> steps,
            Predicate<BlockPos> matches, LeakScan scan) {
        var distance = new byte[c.area.sizeX() * c.area.sizeY() * c.area.sizeZ()];
        var selected = new LinkedHashSet<BlockPos>();
        var pending = new ArrayDeque<BlockPos>();
        pending.add(start);
        selected.add(start);
        distance[c.index(start)] = 1;
        var cursor = new BlockPos.MutableBlockPos();
        while (!pending.isEmpty()) {
            var pos = pending.removeFirst();
            int gap = distance[c.index(pos)];
            for (var delta : steps) {
                cursor.set(pos.getX() + delta.getX(), pos.getY() + delta.getY(), pos.getZ() + delta.getZ());
                if (!c.area.contains(cursor)) {
                    continue;
                }
                int index = c.index(cursor);
                int earlier = distance[index];
                if (earlier > 0 && earlier <= gap + 1) {
                    continue;
                }
                c.cost(1);
                if (!traversable(c, cursor, false, scan)) {
                    continue;
                }
                if (earlier == 0 && matches.test(cursor)) {
                    if (selected.size() == limit) {
                        return new Connected(selected, limit, true);
                    }
                    var match = cursor.immutable();
                    selected.add(match);
                    pending.addLast(match);
                    distance[index] = 1;
                } else {
                    distance[index] = (byte) (gap + 1);
                    if (gap < range) {
                        pending.addLast(cursor.immutable());
                    }
                }
            }
        }
        return new Connected(selected, limit, false);
    }

    private static boolean coveredByFace(Canvas c, BlockPos p, BlockPos delta, BitSet reached) {
        int dx = delta.getX();
        int dy = delta.getY();
        int dz = delta.getZ();
        return Math.abs(dx) + Math.abs(dy) + Math.abs(dz) > 1
                && (dx != 0 && reached.get(c.index(p.offset(dx, 0, 0)))
                        || dy != 0 && reached.get(c.index(p.offset(0, dy, 0)))
                        || dz != 0 && reached.get(c.index(p.offset(0, 0, dz))));
    }

    private enum Exposure {
        OPEN,
        CLOSED,
        UNKNOWN
    }

    private static Exposure exposure(Canvas c, BlockPos p, boolean collision) {
        boolean missing = false;
        for (var direction : Direction.values()) {
            var q = p.relative(direction);
            if (!selectable(c, q)) {
                missing = true;
            } else if (collision ? !c.collision(q) : c.at(q).isAir()) {
                return Exposure.OPEN;
            }
        }
        return missing ? Exposure.UNKNOWN : Exposure.CLOSED;
    }

    private static final class SurfaceScan {
        private BlockPos missing;
        private boolean possible;

        private Exposure inspect(Canvas c, BlockPos p, boolean collision) {
            var state = exposure(c, p, collision);
            if (state == Exposure.UNKNOWN && missing == null) {
                missing = p.immutable();
            }
            return state;
        }

        private boolean open(Canvas c, BlockPos p, boolean collision) {
            var state = inspect(c, p, collision);
            return state == Exposure.OPEN || possible && state == Exposure.UNKNOWN;
        }
    }

    private static IllegalArgumentException unobservedSurface(BlockPos p) {
        return new IllegalArgumentException("Surface selection needs observed neighbors of " + p.toShortString()
                + ". Expand from/to or read the missing cells before retrying.");
    }

    private static Set<BlockPos> selected(Canvas c, JsonObject selector, Set<BlockPos> input) {
        var tool = AxiomTool.find(Values.required(selector, "op"));
        var scope = tool == AxiomTool.MASK || tool == AxiomTool.MAGIC_SELECT ? input : null;
        var result = mask(c, tool, selector.getAsJsonObject("config"), scope);
        if (!Values.flag(selector, "invert", false)) {
            return result;
        }

        var inverse = new LinkedHashSet<BlockPos>();
        if (scope == null) {
            c.each(p -> {
                if (selectable(c, p) && !result.contains(p)) {
                    inverse.add(p);
                }
            });
        } else {
            for (var p : scope) {
                if (!result.contains(p)) {
                    inverse.add(p);
                }
            }
        }
        return inverse;
    }

    static Set<BlockPos> combine(Canvas c, JsonObject selector) {
        var result = selected(c, selector, null);
        for (var step : AxiomTool.steps(selector)) {
            String combine = Values.required(step, "combine");
            if (combine.equals("transform")) {
                var op = AxiomTool.find(Values.required(step, "op"));
                result = SelectionShape.apply(c, op, step.getAsJsonObject("config"), result);
                continue;
            }
            var scope = combine.equals("intersect") || combine.equals("subtract") ? result : null;
            var extra = selected(c, step, scope);
            switch (combine) {
                case "add" -> result.addAll(extra);
                case "subtract" -> result.removeAll(extra);
                case "intersect" -> result.retainAll(extra);
                case "replace" -> result = extra;
                default -> throw new IllegalArgumentException("Unknown selection combination");
            }
        }

        return result;
    }

    private static Set<BlockPos> mask(Canvas canvas, AxiomTool tool, JsonObject cfg, Set<BlockPos> input) {
        if (tool.selectionTransform()) {
            return SelectionShape.apply(canvas, tool, cfg, null);
        }
        return switch (tool) {
            case MAGIC_SELECT -> magic(canvas, cfg, input).complete();
            case FREEHAND_SELECT -> {
                var out = new LinkedHashSet<BlockPos>();
                for (var p : canvas.stroke(cfg).cells()) {
                    if (selectable(canvas, p)) {
                        out.add(p);
                    }
                }
                yield out;
            }
            case BOX_SELECT -> {
                var box = selectionBox(canvas, cfg);
                if (box == null) {
                    throw new IllegalArgumentException("A cancelled fitted box cannot be used as a selector");
                }
                yield boxCells(canvas, box);
            }
            case ANALYZE -> boxCells(canvas, configuredBox(canvas, cfg));
            case LASSO_SELECT -> lasso(canvas, cfg).complete();
            case MASK -> {
                var match = CellCondition.compile(canvas, cfg.get("match"));
                var box = configuredBox(canvas, cfg);
                var out = new LinkedHashSet<BlockPos>();
                if (input == null) {
                    canvas.each(box, p -> {
                        if (match.test(p)) {
                            out.add(p);
                        }
                    });
                } else {
                    // Only candidate positions are scoped; conditions may read other observed cells.
                    canvas.cost(input.size());
                    for (var p : input) {
                        if (box.contains(p) && match.test(p)) {
                            out.add(p);
                        }
                    }
                }
                yield out;
            }
            default -> throw new IllegalArgumentException("Choose an Axiom selection tool");
        };
    }

    private static BlockBox configuredBox(Canvas canvas, JsonObject cfg) {
        return cfg.has("box") ? canvas.inside(Values.box(cfg.getAsJsonObject("box"))) : canvas.area;
    }

    private static BlockBox selectionBox(Canvas canvas, JsonObject cfg) {
        var box = configuredBox(canvas, cfg);
        if (!Values.flag(cfg, "fit", false)) {
            return box;
        }
        canvas.cost(box.sizeX() * box.sizeY() * box.sizeZ());
        BlockBox bounds = null;
        for (var p : BlockPos.betweenClosed(box.min(), box.max())) {
            if (canvas.known(p) && !canvas.at(p).isAir()) {
                if (bounds == null) {
                    bounds = BlockBox.of(p.immutable());
                } else if (!bounds.contains(p)) {
                    bounds = bounds.include(p.immutable());
                }
            }
        }
        return bounds;
    }

    private static Set<BlockPos> boxCells(Canvas canvas, BlockBox box) {
        var out = new LinkedHashSet<BlockPos>();
        canvas.each(box, p -> {
            if (selectable(canvas, p)) {
                out.add(p);
            }
        });
        return out;
    }

    private static int depth(JsonObject cfg) {
        return Values.integer(cfg, "depth", 1, -4096, 4096);
    }

    private static boolean throughLasso(JsonObject cfg) {
        boolean through = Canvas.choice(cfg, "mode", "visible", "through").equals("through");
        if (through && cfg.has("depth")) {
            throw new IllegalArgumentException("Depth requires the visible lasso");
        }
        return through;
    }

    private record Lasso(Set<BlockPos> cells, BlockPos unobserved) {
        String unavailable() {
            return unobserved == null
                    ? null
                    : "Visible lasso needs an observed cell at " + unobserved.toShortString()
                            + ". Read the missing cells before retrying.";
        }

        Set<BlockPos> complete() {
            var reason = unavailable();
            if (reason != null) {
                throw new IllegalArgumentException(reason);
            }
            return cells;
        }
    }

    private static Lasso lasso(Canvas canvas, JsonObject cfg) {
        var axis = Canvas.axis(cfg);
        var direction = cfg.has("direction")
                ? Canvas.direction(cfg)
                : Direction.fromAxisAndDirection(axis, Direction.AxisDirection.NEGATIVE);
        if (cfg.has("axis") && direction.getAxis() != axis) {
            throw new IllegalArgumentException("The viewing direction must be along the projected axis");
        }
        var view = direction.getAxis();
        boolean through = throughLasso(cfg);
        int depth = depth(cfg);
        if (depth == 0) {
            throw new IllegalArgumentException("A cancelled lasso cannot be used as a selector");
        }
        var vertices = canvas.points(cfg.getAsJsonArray("points"), 3).stream().map(p -> project(p, view)).toList();
        var border = new HashSet<Vector2i>();
        for (int i = 0; i < vertices.size(); i++) {
            var a = vertices.get(i);
            var b = vertices.get((i + 1) % vertices.size());
            canvas.cost(Math.max(Math.abs(a.x - b.x), Math.abs(a.y - b.y)) + 1);
            if (a.equals(b)) {
                border.add(a);
            } else {
                Rasterization2D.dda(a, b, (x, y) -> border.add(new Vector2i(x, y)));
            }
        }

        var min = canvas.area.min();
        var max = canvas.area.max();
        boolean positive = direction.getAxisDirection() == Direction.AxisDirection.POSITIVE;
        int face = (positive ? min : max).get(view);
        var first = switch (view) {
            case X -> new BlockPos(face, min.getY(), min.getZ());
            case Y -> new BlockPos(min.getX(), face, min.getZ());
            case Z -> new BlockPos(min.getX(), min.getY(), face);
        };
        var last = switch (view) {
            case X -> new BlockPos(face, max.getY(), max.getZ());
            case Y -> new BlockPos(max.getX(), face, max.getZ());
            case Z -> new BlockPos(max.getX(), max.getY(), face);
        };
        var out = new LinkedHashSet<BlockPos>();
        BlockPos unobserved = null;
        for (var start : BlockPos.betweenClosed(first, last)) {
            canvas.cost(vertices.size());
            var q = project(start, view);
            boolean inside = border.contains(q);
            if (!inside) {
                for (int i = 0, j = vertices.size() - 1; i < vertices.size(); j = i++) {
                    var a = vertices.get(i);
                    var b = vertices.get(j);
                    if ((a.y > q.y) != (b.y > q.y) && q.x < a.x + (double) (b.x - a.x) * (q.y - a.y) / (b.y - a.y)) {
                        inside = !inside;
                    }
                }
            }
            if (!inside) {
                continue;
            }
            if (through) {
                for (var p = start.immutable(); canvas.area.contains(p); p = p.relative(direction)) {
                    canvas.cost(1);
                    if (selectable(canvas, p)) {
                        out.add(p);
                    }
                }
            } else {
                var missing = visibleLassoRay(canvas, start.immutable(), direction, depth, out);
                if (unobserved == null) {
                    unobserved = missing;
                }
            }
        }
        return new Lasso(out, unobserved);
    }

    private static BlockPos visibleLassoRay(Canvas canvas, BlockPos start, Direction direction, int depth,
            Set<BlockPos> out) {
        boolean forward = depth > 0;
        for (var p = start; canvas.area.contains(p); p = p.relative(direction)) {
            canvas.cost(1);
            if (!selectable(canvas, p)) {
                return p;
            }
            if (forward ? !canvas.collision(p) : canvas.at(p).getShape(canvas, p).isEmpty()) {
                continue;
            }

            // Positive depth starts at the hit; negative depth samples back toward the viewer.
            for (int i = 0; i < Math.abs(depth); i++) {
                var hit = p.relative(direction, forward ? i : -i - 1);
                if (!canvas.area.contains(hit)) {
                    break;
                }
                canvas.cost(1);
                if (!selectable(canvas, hit)) {
                    return hit;
                }
                if (!forward && canvas.collision(hit)) {
                    break;
                }
                out.add(hit);
            }
            break;
        }
        return null;
    }

    private static Vector2i project(BlockPos pos, Direction.Axis axis) {
        return new Vector2i(axis == Direction.Axis.X ? pos.getY() : pos.getX(),
                axis == Direction.Axis.Z ? pos.getY() : pos.getZ());
    }

    static JsonObject query(Canvas canvas, AxiomTool tool, JsonObject cfg, Set<BlockPos> input, JsonObject args) {
        var outer = args.getAsJsonObject("selector");
        if (tool == AxiomTool.LASSO_SELECT && !throughLasso(cfg) && depth(cfg) == 0) {
            return cancelled(outer);
        }
        var selectedBox = tool == AxiomTool.BOX_SELECT ? selectionBox(canvas, cfg) : null;
        if (tool == AxiomTool.BOX_SELECT && selectedBox == null) {
            return cancelled(outer);
        }
        int sampleOffset = Values.integer(args, "sampleOffset", 0, 0, Integer.MAX_VALUE);
        int stateOffset = Values.integer(args, "stateOffset", 0, 0, Integer.MAX_VALUE);
        int biomeOffset = Values.integer(args, "biomeOffset", 0, 0, Integer.MAX_VALUE);
        var connected = tool == AxiomTool.MAGIC_SELECT ? magic(canvas, cfg, input) : null;
        var projected = tool == AxiomTool.LASSO_SELECT ? lasso(canvas, cfg) : null;
        var set = connected != null
                ? connected.cells()
                : projected != null
                        ? projected.cells()
                        : selectedBox != null
                                ? boxCells(canvas, selectedBox)
                                : tool.transformsSelection(cfg)
                                        ? SelectionShape.apply(canvas, tool, cfg, input)
                                        : mask(canvas, tool, cfg, input);
        var unavailable = connected != null && connected.truncated()
                ? connected.limitMessage()
                : projected != null ? projected.unavailable() : null;
        var result = new JsonObject();
        var sample = new JsonArray();
        Map<String, Integer> histogram = new HashMap<>();
        var biomes = tool == AxiomTool.ANALYZE ? new TreeMap<String, Integer>() : null;
        var blocks = tool == AxiomTool.ANALYZE ? new HashMap<String, Integer>() : null;
        var version = biomes == null ? null : new AnalysisVersion();
        boolean entitiesOnly = tool == AxiomTool.ANALYZE && Values.flag(cfg, "blockEntitiesOnly", false);
        BlockBox box = null;
        int count = 0;
        int unknownBiomes = 0;

        for (var p : set) {
            var state = canvas.at(p);
            if (!canvas.selected(p) || state.is(Blocks.VOID_AIR) || entitiesOnly && !state.hasBlockEntity()) {
                continue;
            }
            if (count++ >= sampleOffset && sample.size() < SAMPLE_PAGE) {
                sample.add(Values.point(p));
            }
            box = box == null ? new BlockBox(p, p) : box.include(p);
            histogram.merge(BlockStateParser.serialize(state), 1, Integer::sum);
            if (biomes != null) {
                version.include(p, state);
                blocks.merge(BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString(), 1, Integer::sum);
                var biome = canvas.biome(p);
                if (biome == null) {
                    unknownBiomes++;
                } else {
                    biomes.merge(biome, 1, Integer::sum);
                }
            }
        }

        if (box != null) {
            result.add("bounds", Values.box(box));
        }
        result.addProperty("truncated", unavailable != null);
        result.addProperty("count", count);
        result.add("sample", sample);
        if (count - sampleOffset > sample.size()) {
            result.addProperty("sampleNextOffset", sampleOffset + sample.size());
        }
        result.addProperty("distinct", histogram.size());
        classes(result, "states", "stateNextOffset", stateOffset, histogram.size(), histogram.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed().thenComparing(Map.Entry::getKey)));
        if (biomes != null) {
            version.publish(args, result, biomes);
            result.addProperty("distinctBlocks", blocks.size());
            int blockOffset = Values.integer(args, "blockOffset", 0, 0, Integer.MAX_VALUE);
            classes(result, "blocks", "blockNextOffset", blockOffset, blocks.size(), blocks.entrySet().stream()
                    .sorted(Map.Entry.<String, Integer>comparingByValue().reversed().thenComparing(Map.Entry::getKey)));
            var percentages = new JsonObject();
            for (var entry : result.getAsJsonObject("blocks").entrySet()) {
                percentages.addProperty(entry.getKey(), 100d * entry.getValue().getAsInt() / count);
            }
            result.add("blockPercent", percentages);
            result.addProperty("distinctBiomes", biomes.size());
            if (unknownBiomes > 0) {
                result.addProperty("unknownBiomes", unknownBiomes);
            }
            classes(result, "biomes", "biomeNextOffset", biomeOffset, biomes.size(), biomes.entrySet().stream());
        }

        if (connected != null) {
            int requested = Values.integer(cfg, "range", 1, 0, 127);
            result.addProperty("appliedRange", Math.clamp(requested, 1, 5));
        }
        if (unavailable != null) {
            result.addProperty("selectorUnavailable", unavailable);
        } else if (tool.kind == AxiomTool.Kind.SELECT) {
            boolean wholeWorkspace = tool == AxiomTool.BOX_SELECT
                    && !Values.flag(cfg, "fit", false) && canvas.area.equals(selectedBox);
            result.addProperty("source", Values.text(args, "source", "design"));
            result.addProperty("selectorBasis", "expression");
            if (tool.selectionTransform()) {
                cfg = cfg.deepCopy();
                cfg.addProperty("members", SelectionShape.version(canvas, set));
                if (tool == AxiomTool.EXPAND) {
                    int requested = SelectionShape.amount(cfg);
                    int amount = Math.clamp(requested, -1000, 1000);
                    cfg.addProperty("amount", amount);
                    result.addProperty("appliedAmount", amount);
                    result.addProperty("clamped", requested != amount);
                } else if (tool == AxiomTool.DISTORT_SELECTION) {
                    int seed = Values.integer(cfg, "seed", 0, Integer.MIN_VALUE, Integer.MAX_VALUE);
                    cfg.addProperty("seed", seed);
                    result.addProperty("seed", seed);
                }
            }
            var selector = reusable(tool, cfg, outer, wholeWorkspace);
            if (selector != null) {
                result.add("selector", selector);
            } else {
                result.addProperty("selectorUnavailable", "The result exceeds the selector step limit.");
            }
        }

        return result;
    }

    private static JsonObject cancelled(JsonObject outer) {
        var result = new JsonObject();
        result.addProperty("cancelled", true);
        if (outer != null) {
            result.add("selector", outer);
        }
        return result;
    }

    private static void classes(JsonObject result, String key, String next, int offset, int total,
            Stream<Map.Entry<String, Integer>> entries) {
        var page = new JsonObject();
        entries.skip(offset).limit(AxiomCanvas.CLASS_PAGE).forEach(e -> page.addProperty(e.getKey(), e.getValue()));
        result.add(key, page);
        if (total - offset > page.size()) {
            result.addProperty(next, offset + page.size());
        }
    }

    private static JsonObject reusable(AxiomTool tool, JsonObject cfg, JsonObject outer, boolean wholeWorkspace) {
        var query = new JsonObject();
        query.addProperty("op", tool.id());
        query.add("config", cfg);
        if (outer == null) {
            return query;
        }
        if (wholeWorkspace) {
            return outer;
        }

        var steps = AxiomTool.steps(outer);
        var base = outer;
        int first = 0;
        if (steps.size() == AxiomTool.MAX_SELECTOR_STEPS) {
            // A replacement discards the preceding mask, so its suffix can still accept an intersection.
            for (int i = steps.size() - 1; i >= 0; i--) {
                if ("replace".equals(Values.required(steps.get(i), "combine"))) {
                    base = steps.get(i);
                    first = i + 1;
                    break;
                }
            }
            if (first == 0) {
                return null;
            }
        }

        var selector = new JsonObject();
        selector.add("op", base.get("op"));
        selector.add("config", base.get("config"));
        if (base.has("invert")) {
            selector.add("invert", base.get("invert"));
        }

        var combined = new JsonArray();
        for (int i = first; i < steps.size(); i++) {
            combined.add(steps.get(i));
        }
        query.addProperty("combine", tool.transformsSelection(cfg) ? "transform" : "intersect");
        combined.add(query);
        selector.add("steps", combined);
        return selector;
    }

    static JsonObject ruler(BlockBox area, JsonObject cfg) {
        var raw = cfg.get("points");
        if (!(raw instanceof JsonArray points) || points.size() < 2 || points.size() > 64) {
            throw new IllegalArgumentException("Provide 2..64 absolute points");
        }
        var path = Values.points(cfg, "points");
        if (area != null) {
            for (var point : path) {
                if (!area.contains(point)) {
                    throw new IllegalArgumentException("Include " + point.toShortString() + " in from/to");
                }
            }
        }
        boolean closed = Values.flag(cfg, "closed", false);
        var segments = new JsonArray();
        var sizes = new JsonArray();
        long manhattan = 0;
        var bounds = BlockBox.of(path.getFirst());
        var previous = closed ? path.getLast() : null;
        for (var p : path) {
            if (p.equals(previous)) {
                throw new IllegalArgumentException("Ruler segments must have distinct endpoints");
            }
            previous = p;
            bounds = bounds.include(p);
        }
        var angles = new JsonArray();
        double length = 0;
        Vec3 cross = Vec3.ZERO;
        var origin = closed ? Vec3.atCenterOf(path.getFirst()) : Vec3.ZERO;

        for (int i = 1; i < path.size() + (closed ? 1 : 0); i++) {
            var a = Vec3.atCenterOf(path.get(i - 1));
            var b = Vec3.atCenterOf(path.get(i % path.size()));
            long dx = Math.abs((long) (b.x - a.x));
            long dy = Math.abs((long) (b.y - a.y));
            long dz = Math.abs((long) (b.z - a.z));
            manhattan += dx + dy + dz;
            sizes.add(Math.max(dx, Math.max(dy, dz)) + 1);
            double delta = a.distanceTo(b);
            segments.add(delta);
            length += delta;
            if (closed) {
                cross = cross.add(a.subtract(origin).cross(b.subtract(origin)));
            }
            if (i >= 2 || closed) {
                var prev = Vec3.atCenterOf(path.get((i + path.size() - 2) % path.size()))
                        .subtract(a);
                angles.add(
                        Math.toDegrees(Math.acos(Math.clamp(prev.normalize().dot(b.subtract(a).normalize()), -1, 1))));
            }
        }

        var result = new JsonObject();
        result.addProperty("length", length);
        result.add("segments", segments);
        result.add("segmentBlocks", sizes);
        result.addProperty("manhattan", manhattan);
        result.addProperty("unit", "block");
        var centers = new JsonArray();
        long x = (long) bounds.min().getX() + bounds.max().getX();
        long y = (long) bounds.min().getY() + bounds.max().getY();
        long z = (long) bounds.min().getZ() + bounds.max().getZ();
        var low = new BlockPos((int) (x >> 1), (int) (y >> 1), (int) (z >> 1));
        var high = low.offset((int) (x & 1), (int) (y & 1), (int) (z & 1));
        for (var p : BlockPos.betweenClosed(low, high)) {
            centers.add(Values.point(p));
        }
        result.add("centers", centers);
        result.add("anglesDegrees", angles);
        if (closed) {
            result.addProperty("projectedArea", cross.length() / 2);
        }

        var start = path.getFirst();
        var end = path.getLast();
        var delta = new JsonArray(3);
        delta.add((long) end.getX() - start.getX());
        delta.add((long) end.getY() - start.getY());
        delta.add((long) end.getZ() - start.getZ());
        result.add("delta", delta);
        return result;
    }
}
