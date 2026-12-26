package me.bluefunny.atelier.client.axiom;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;

import com.google.gson.JsonObject;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.SnowLayerBlock;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;

import me.bluefunny.atelier.axiom.AxiomTool;
import me.bluefunny.atelier.edit.Connections;
import me.bluefunny.atelier.protocol.Values;

/** Operations use a single immutable input, including the neighbors of the selection. */
final class RegionOperation {
    private RegionOperation() {
    }

    static void apply(Canvas c, AxiomTool tool, JsonObject cfg) {
        switch (tool) {
            case FLOODFILL -> {
                var target = Canvas.block(cfg);
                ToolSelection.connected(c, cfg, true).forEach(p -> c.put(p, target));
            }

            case EXTRUDE -> extrude(c, cfg);
            case FILL -> {
                var target = Canvas.block(cfg);
                c.each(p -> c.put(p, target));
            }

            case DRAIN, WATERLOG -> {
                var key = BlockStateProperties.WATERLOGGED;
                boolean wet = tool == AxiomTool.WATERLOG && Values.flag(cfg, "water", true);
                c.each(p -> {
                    var state = c.at(p);
                    if (state.hasProperty(key)) {
                        c.put(p, state.setValue(key, wet));
                    } else if (tool == AxiomTool.DRAIN && state.getBlock() instanceof LiquidBlock) {
                        c.put(p, Canvas.AIR);
                    }
                });
            }

            case REPLACE, REPLACE_COPY_PROPERTIES, TYPE_REPLACE -> {
                var flags = new JsonObject();
                flags.addProperty("copyProperties", tool == AxiomTool.REPLACE_COPY_PROPERTIES);
                flags.addProperty("typeReplace", tool == AxiomTool.TYPE_REPLACE);
                var target = Canvas.block(cfg);
                ToolSelection.mask(c, AxiomTool.MASK, cfg).forEach(p -> Paint.paint(c, p, target, flags));
            }

            case FILL_NEAREST -> fillNearest(c);
            case GENERATE_COLOUR_FIELD, AUTOSHADE -> colour(c, tool, cfg);
            case DISTORT_SELECTION -> {
                var set = new LinkedHashSet<BlockPos>();
                c.each(p -> {
                    if (c.selected(p)) {
                        set.add(p);
                    }
                });

                Landscape.distort(c, cfg, set);
            }
            case SIMULATE_GRAVITY -> gravity(c);
            case HOLLOW -> hollow(c, cfg);
            case SMOOTH_SNOW -> smoothSnow(c);
            case UPDATE_BLOCKS -> c.each(p -> c.put(p, Connections.update(c, p)));
            default -> throw new IllegalArgumentException("Not a selection operation: " + tool.id());
        }
    }

    private static void extrude(Canvas c, JsonObject cfg) {
        var face = Canvas.direction(cfg);
        var origin = c.point(cfg, "at");
        var compare = Canvas.choice(cfg, "compare", "block", "state", "solid", "material");
        var seed = c.at(origin);
        if (seed.isAir()) {
            throw new IllegalArgumentException("Choose a solid face");
        }

        var count = Values.integer(cfg, "count", 1, 1, 128);
        var limit = Values.integer(cfg, "limit", 32768, 1, 65536);
        var shrink = Values.flag(cfg, "shrink", false);
        var displace = Values.flag(cfg, "displace", false);
        var queue = new ArrayDeque<BlockPos>();
        var seen = new HashSet<BlockPos>();
        queue.add(origin);
        int used = 0;

        while (!queue.isEmpty()) {
            var p = queue.remove();
            if (!c.selected(p) || !seen.add(p)) {
                continue;
            }

            var state = c.at(p);
            if (state.isAir() || !c.at(p.relative(face)).isAir()) {
                continue;
            }
            if (!switch (compare) {
                case "state" -> state == seed;
                case "solid" -> state.isSolidRender(c, p) == seed.isSolidRender(c, origin);
                case "material" -> state.getMapColor(c, p) == seed.getMapColor(c, origin);
                default -> state.is(seed.getBlock());
            }) {
                continue;
            }
            if (++used > limit) {
                throw new IllegalArgumentException("Face exceeds limit");
            }

            for (var side : Direction.values()) {
                if (side.getAxis() != face.getAxis()) {
                    queue.add(p.relative(side));
                }
            }

            if (displace) {
                c.put(p, Canvas.AIR);
            }
            for (int i = displace ? count : 1; i <= count; i++) {
                if (shrink) {
                    c.put(p.relative(face, 1 - i), Canvas.AIR);
                } else {
                    c.put(p.relative(face, i), state);
                }
            }
        }
    }

    private static void fillNearest(Canvas c) {
        var queue = new ArrayDeque<BlockPos>();
        c.each(p -> {
            if (!c.at(p).isAir()) {
                queue.add(p);
            }
        });

        while (!queue.isEmpty()) {
            var p = queue.remove();
            for (var dir : Direction.values()) {
                var next = p.relative(dir);
                if (!c.selected(next) || !c.result(next).isAir()) {
                    continue;
                }

                c.put(next, c.result(p));
                queue.add(next);
            }
        }
    }

    private static void gravity(Canvas c) {
        var base = c.area.min();
        var max = c.area.max();
        for (int x = base.getX(); x <= max.getX(); x++) {
            for (int z = base.getZ(); z <= max.getZ(); z++) {
                int bottom = base.getY();
                for (int y = bottom; y <= max.getY(); y++) {
                    var p = new BlockPos(x, y, z);
                    if (!c.selected(p)) {
                        bottom = y + 1;
                        continue;
                    }

                    var state = c.at(p);
                    if (state.isAir()) {
                        continue;
                    }
                    if (y != bottom) {
                        c.put(new BlockPos(x, bottom, z), state);
                        c.put(p, Canvas.AIR);
                    }

                    bottom++;
                }
            }
        }
    }

    private static void hollow(Canvas c, JsonObject cfg) {
        var fill = cfg.has("block") ? Canvas.block(cfg) : Canvas.AIR;
        var thickness = Values.integer(cfg, "thickness", 1, 1, 64);
        var inside = new LinkedHashSet<BlockPos>();
        c.each(p -> {
            if (c.selected(p) && !c.at(p).isAir()) {
                inside.add(p);
            }
        });

        for (int i = 0; i < thickness && !inside.isEmpty(); i++) {
            var edge = new ArrayList<BlockPos>();
            for (var pos : inside) {
                c.cost(1);
                for (var d : Direction.values()) {
                    if (!inside.contains(pos.relative(d))) {
                        edge.add(pos);
                        break;
                    }
                }
            }

            inside.removeAll(edge);
        }
        inside.forEach(p -> c.put(p, fill));
    }

    private static void smoothSnow(Canvas c) {
        var layers = SnowLayerBlock.LAYERS;
        c.each(p -> {
            var state = c.at(p);
            if (!state.is(Blocks.SNOW)) {
                return;
            }

            int sum = state.getValue(layers) * 2;
            int total = 2;
            for (var dir : Direction.Plane.HORIZONTAL) {
                var near = p.relative(dir);
                if (!c.area.contains(near)) {
                    continue;
                }

                var block = c.at(near);
                sum += block.is(Blocks.SNOW) ? block.getValue(layers) : block.isAir() ? 0 : 8;
                total++;
            }
            c.put(p, state.setValue(layers, Math.clamp(Math.round((float) sum / total), 1, 8)));
        });
    }

    private static void colour(Canvas c, AxiomTool tool, JsonObject cfg) {
        var palette = Canvas.palette(cfg);
        var axis = Canvas.axis(cfg);
        var light = Canvas.direction(cfg);
        var start = c.area.min().get(axis);
        var span = Math.max(1, c.area.max().get(axis) - start);
        c.each(p -> {
            if (tool == AxiomTool.GENERATE_COLOUR_FIELD) {
                c.put(p, Canvas.mix(palette, (p.get(axis) - start) / (double) span));
            } else if (tool == AxiomTool.AUTOSHADE) {
                if (!c.surface(p)) {
                    return;
                }

                int amount = 0;
                for (var side : Direction.values()) {
                    if (c.at(p.relative(side)).isAir()) {
                        amount += side == light ? 4 : side == light.getOpposite() ? 0 : 1;
                    }
                }

                c.put(p, Canvas.mix(palette, amount / 8d));
            }
        });
    }
}
