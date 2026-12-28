package me.bluefunny.atelier.client.axiom;

import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.moulberry.axiom.collections.PositionSet;
import com.moulberry.axiom.mask.MaskElement;
import com.moulberry.axiom.rasterization.Rasterization2D;
import com.moulberry.axiom.tools.floodfill.FloodfillTask;
import com.moulberry.axiom.tools.magic_select.MagicSelectionRangedTask;
import com.moulberry.axiom.tools.magic_select.MagicSelectionTask;

import org.joml.Vector2i;

import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.phys.Vec3;

import me.bluefunny.atelier.axiom.AxiomTool;
import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.protocol.Values;

final class ToolSelection {
    private ToolSelection() {
    }

    static Set<BlockPos> connected(Canvas canvas, JsonObject cfg, boolean fill) {
        var start = canvas.point(cfg, "at");
        var positions = new PositionSet();
        int limit = Values.integer(cfg, "limit", 65536, 1, 65536);
        int range = Values.integer(cfg, "range", 0, 0, 127);
        boolean surface = Values.flag(cfg, "surface", false);
        var compare = Canvas.choice(cfg, "compare", "block", "state", "collision", "material", "solid");
        int mode = switch (compare) {
            case "state" -> 1;
            case "collision" -> 2;
            case "material" -> 3;
            case "solid" -> 4;
            default -> 0;
        };

        MaskElement allowed = context -> {
            var pos = new BlockPos(context.getX(), context.getY(), context.getZ());
            return canvas.area.contains(pos) && (!surface || canvas.surface(pos));
        };
        var level = AtelierClient.workLevel();
        int flags = (Values.flag(cfg, "up", true) ? MagicSelectionTask.PROPAGATION_FLAG_UP : 0)
                | (Values.flag(cfg, "down", true) ? MagicSelectionTask.PROPAGATION_FLAG_DOWN : 0)
                | (Values.flag(cfg, "horizontal", true) ? MagicSelectionTask.PROPAGATION_FLAG_HORIZONTAL : 0);
        return EditorInput.run(canvas, Canvas.AIR, allowed, () -> {
            if (fill && !cfg.has("compare") && canvas.at(start).isAir()) {
                new FloodfillTask(positions, level, start, flags).fill(limit);
            } else {
                var task = range > 0
                        ? new MagicSelectionRangedTask(positions, level, start, mode, allowed, range, flags)
                        : new MagicSelectionTask(positions, level, start, mode, allowed, flags);
                task.fill(limit);
            }

            var result = new LinkedHashSet<BlockPos>();
            positions.forEach((x, y, z) -> {
                if (result.size() < limit) {
                    result.add(canvas.inside(new BlockPos(x, y, z)));
                }
            });
            return result;
        });
    }

    private static Set<BlockPos> selected(Canvas c, JsonObject selector) {
        var result = mask(c, AxiomTool.find(Values.required(selector, "op")), selector.getAsJsonObject("config"));
        if (!Values.flag(selector, "invert", false)) {
            return result;
        }

        var inverse = new LinkedHashSet<BlockPos>();
        c.each(p -> {
            if (!result.contains(p)) {
                inverse.add(p);
            }
        });
        return inverse;
    }

    static Set<BlockPos> combine(Canvas c, JsonObject selector) {
        var result = selected(c, selector);
        for (var step : AxiomTool.steps(selector)) {
            var extra = selected(c, step);
            switch (Values.required(step, "combine")) {
                case "add" -> result.addAll(extra);
                case "subtract" -> result.removeAll(extra);
                case "intersect" -> result.retainAll(extra);
                case "replace" -> result = extra;
                default -> throw new IllegalArgumentException("Unknown selection combination");
            }
        }

        return result;
    }

    static Set<BlockPos> mask(Canvas canvas, AxiomTool tool, JsonObject cfg) {
        var out = new LinkedHashSet<BlockPos>();
        switch (tool) {
            case MAGIC_SELECT -> {
                return connected(canvas, cfg, false);
            }

            case BOX_SELECT ->
                canvas.each(cfg.has("box") ? Values.box(cfg.getAsJsonObject("box")) : canvas.area, out::add);
            case FREEHAND_SELECT -> {
                return canvas.stroke(cfg);
            }

            case LASSO_SELECT -> lasso(canvas, cfg, out);
            case MASK -> {
                var match = Canvas.state(Values.required(cfg, "match"));
                boolean exact = cfg.get("match").getAsString().contains("[");
                canvas.each(p -> {
                    var state = canvas.at(p);
                    if (exact ? state == match : state.is(match.getBlock())) {
                        out.add(p);
                    }
                });
            }

            case EXPAND -> {
                var box = canvas.inside(Values.box(cfg.getAsJsonObject("source")));
                int by = Values.integer(cfg, "amount", 1, -256, 256);
                var delta = cfg.has("axis")
                        ? BlockPos.ZERO.relative(
                                Direction.fromAxisAndDirection(Canvas.axis(cfg), Direction.AxisDirection.POSITIVE), by)
                        : new BlockPos(by, by, by);
                var min = box.min().subtract(delta);
                var max = box.max().offset(delta);
                if (min.getX() <= max.getX() && min.getY() <= max.getY() && min.getZ() <= max.getZ()) {
                    canvas.each(new BlockBox(min, max), out::add);
                }
            }

            default -> throw new IllegalArgumentException("Choose an Axiom selection tool");
        }
        return out;
    }

    private static void lasso(Canvas canvas, JsonObject cfg, Set<BlockPos> out) {
        var axis = Canvas.axis(cfg);
        var vertices = canvas.points(cfg.getAsJsonArray("points"), 3).stream().map(p -> project(p, axis)).toList();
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

        canvas.each(p -> {
            var q = project(p, axis);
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

            if (inside) {
                out.add(p);
            }
        });
    }

    private static Vector2i project(BlockPos pos, Direction.Axis axis) {
        return new Vector2i(axis == Direction.Axis.X ? pos.getY() : pos.getX(),
                axis == Direction.Axis.Z ? pos.getY() : pos.getZ());
    }

    static JsonObject query(Canvas canvas, AxiomTool tool, JsonObject cfg) {
        if (tool == AxiomTool.RULER) {
            return ruler(canvas, cfg);
        }
        var set = tool == AxiomTool.ANALYZE
                ? mask(canvas, AxiomTool.BOX_SELECT, new JsonObject())
                : mask(canvas, tool, cfg);
        set.removeIf(p -> !canvas.selected(p));
        var result = new JsonObject();
        result.addProperty("count", set.size());
        var sample = new JsonArray();
        Map<String, Integer> histogram = new HashMap<>();
        var biomes = new TreeMap<String, Integer>();
        BlockBox box = null;

        for (var p : set) {
            if (sample.size() < 16) {
                sample.add(Values.point(p));
            }
            box = box == null ? new BlockBox(p, p) : box.include(p);
            histogram.merge(BlockStateParser.serialize(canvas.at(p)), 1, Integer::sum);
            var biome = canvas.biome(p);
            if (biome != null) {
                biomes.merge(biome, 1, Integer::sum);
            }
        }

        if (box != null) {
            result.add("bounds", Values.box(box));
        }
        result.add("sample", sample);
        var counts = new JsonObject();
        histogram.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed().thenComparing(Map.Entry::getKey))
                .limit(48).forEach(e -> counts.addProperty(e.getKey(), e.getValue()));
        result.add("states", counts);
        if (!biomes.isEmpty()) {
            var names = new JsonObject();
            biomes.entrySet().stream().limit(48).forEach(e -> names.addProperty(e.getKey(), e.getValue()));
            result.add("biomes", names);
        }

        result.addProperty("distinct", histogram.size());
        if (tool.kind == AxiomTool.Kind.SELECT) {
            var selector = new JsonObject();
            selector.addProperty("op", tool.id());
            selector.add("config", cfg);
            result.add("selector", selector);
        }

        return result;
    }

    private static JsonObject ruler(Canvas canvas, JsonObject cfg) {
        var path = canvas.points(cfg.getAsJsonArray("points"), 2);
        boolean closed = Values.flag(cfg, "closed", false);
        var segments = new JsonArray();
        var angles = new JsonArray();
        double length = 0;
        Vec3 cross = Vec3.ZERO;

        for (int i = 1; i < path.size() + (closed ? 1 : 0); i++) {
            var a = Vec3.atCenterOf(path.get(i - 1));
            var b = Vec3.atCenterOf(path.get(i % path.size()));
            double delta = a.distanceTo(b);
            segments.add(delta);
            length += delta;
            cross = cross.add(a.cross(b));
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
        result.add("anglesDegrees", angles);
        if (closed) {
            result.addProperty("projectedArea", cross.length() / 2);
        }

        result.add("delta", Values.point(path.getLast().subtract(path.getFirst())));
        return result;
    }
}
