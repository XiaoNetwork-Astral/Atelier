package me.bluefunny.atelier.client.axiom;

import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.function.BiPredicate;
import java.util.function.Predicate;

import com.google.gson.JsonObject;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import me.bluefunny.atelier.axiom.AxiomTool;
import me.bluefunny.atelier.protocol.Values;

final class FaceExtrusion {
    private FaceExtrusion() {
    }

    static void apply(Canvas c, AxiomTool tool, JsonObject cfg) {
        boolean builder = tool == AxiomTool.BUILDER_EXTRUDE;
        var origin = c.point(cfg, "at");
        var face = Canvas.direction(cfg);
        var inward = face.getOpposite();
        boolean shrink = Values.flag(cfg, "shrink", false);
        boolean displace = !builder && Values.flag(cfg, "displace", false);
        boolean corners = !builder && Values.flag(cfg, "corners", false) && !shrink;
        boolean keepExisting = builder && !shrink && Values.flag(cfg, "keepExisting", false);
        int count = builder ? 1 : Values.integer(cfg, "count", 1, 1, 128);
        int limit = builder ? 1_000_000 : Values.integer(cfg, "limit", 100_000, 1, 1_000_000);
        var compare = builder
                ? "block"
                : Canvas.choice(cfg, "compare", "block", "state", "collision", "non_air", "solid", "material");
        Predicate<BlockPos> source = builder ? p -> true : c.source(cfg);
        c.cost(1);
        var seed = c.at(origin);
        if (seed.isAir()) {
            throw new IllegalArgumentException("Choose a non-air extrusion source at " + origin.toShortString());
        }
        if (!source.test(origin)) {
            throw new IllegalArgumentException("sourceMatch excludes extrusion source at " + origin.toShortString());
        }
        // All faces on this plane look into the same adjacent plane of the workspace.
        c.inside(origin.relative(face));
        var matches = comparison(c, compare, origin, seed);
        var offsets = tangents(face, corners);
        var pending = new ArrayDeque<BlockPos>();
        var seen = new HashSet<BlockPos>();
        pending.add(origin);
        seen.add(origin);
        int faces = 0;

        while (!pending.isEmpty()) {
            var p = pending.removeFirst();
            boolean hit = p.equals(origin);
            var state = hit ? seed : c.at(p);
            if (!hit && (state.isAir() || !matches.test(p, state) || !source.test(p))) {
                continue;
            }
            var outside = p.relative(face);
            if (blocked(c, outside)) {
                if (hit) {
                    throw new IllegalArgumentException("The requested extrusion face is not exposed at "
                            + p.toShortString());
                }
                continue;
            }
            if (++faces > limit) {
                throw new IllegalArgumentException("Extrusion face exceeds limit of " + limit);
            }

            if (displace) {
                move(c, p, shrink ? c.inside(p.relative(inward)) : outside, state, shrink);
            } else if (shrink) {
                shorten(c, p, inward, count, source, matches);
            } else {
                extend(c, p, outside, face, state, count, keepExisting);
            }

            c.cost(offsets.length);
            for (var offset : offsets) {
                var next = p.offset(offset);
                if (c.area.contains(next) && seen.add(next)) {
                    pending.addLast(next);
                }
            }
        }
    }

    private static BiPredicate<BlockPos, BlockState> comparison(Canvas c, String compare, BlockPos origin,
            BlockState seed) {
        return switch (compare) {
            case "state" -> (p, state) -> state == seed;
            case "collision" -> {
                boolean solid = c.collision(origin);
                yield (p, state) -> c.collision(p) == solid;
            }
            case "non_air" -> (p, state) -> true;
            case "solid" -> {
                boolean solid = seed.isSolidRender(c, origin);
                yield (p, state) -> state.isSolidRender(c, p) == solid;
            }
            case "material" -> {
                var color = seed.getMapColor(c, origin);
                yield (p, state) -> state.getMapColor(c, p) == color;
            }
            default -> (p, state) -> state.is(seed.getBlock());
        };
    }

    private static BlockPos[] tangents(Direction face, boolean corners) {
        var first = face.getAxis() == Direction.Axis.X ? Direction.UP : Direction.EAST;
        var second = face.getAxis() == Direction.Axis.Z ? Direction.UP : Direction.SOUTH;
        var a = BlockPos.ZERO.relative(first);
        var b = BlockPos.ZERO.relative(first.getOpposite());
        var d = BlockPos.ZERO.relative(second);
        var e = BlockPos.ZERO.relative(second.getOpposite());
        return corners
                ? new BlockPos[]{a, b, d, e, a.offset(d), a.offset(e), b.offset(d), b.offset(e)}
                : new BlockPos[]{a, b, d, e};
    }

    private static boolean blocked(Canvas c, BlockPos pos) {
        return !c.known(pos) || c.at(pos).is(Blocks.VOID_AIR) || c.collision(pos);
    }

    private static void extend(Canvas c, BlockPos source, BlockPos target, Direction face, BlockState state,
            int count, boolean keepExisting) {
        boolean checkedSource = false;
        for (int step = 0; step < count; step++) {
            c.cost(1);
            if (step != 0) {
                target = c.inside(target.relative(face));
                if (blocked(c, target)) {
                    return;
                }
            }
            var old = c.at(target);
            if (keepExisting && !old.isAir()) {
                return;
            }
            if (old == state) {
                // Do not reject an unchanged cell, but never continue through an unauthorized or unverified one.
                if (step + 1 < count && (!c.selected(target) || c.entity(target) != Canvas.ENTITY_NONE)) {
                    return;
                }
                continue;
            }
            requireSelected(c, target);
            if (!checkedSource) {
                requireNoEntity(c, source, "Source");
                checkedSource = true;
            }
            requireNoEntity(c, target, "Destination");
            c.put(target, state);
        }
    }

    private static void shorten(Canvas c, BlockPos p, Direction inward, int count, Predicate<BlockPos> source,
            BiPredicate<BlockPos, BlockState> matches) {
        for (int step = 0; step < count; step++) {
            if (step != 0) {
                c.cost(1);
                p = c.inside(p.relative(inward));
                var state = c.at(p);
                if (state.isAir() || !matches.test(p, state) || !source.test(p)) {
                    return;
                }
            }
            requireSelected(c, p);
            requireNoEntity(c, p, "Shrink source");
            c.put(p, Canvas.AIR);
        }
    }

    private static void move(Canvas c, BlockPos source, BlockPos target, BlockState state, boolean shrink) {
        c.cost(1);
        if ((shrink && blocked(c, target)) || c.at(target) == state) {
            return;
        }
        requireSelected(c, source);
        requireSelected(c, target);
        requireNoEntity(c, source, "Source");
        requireNoEntity(c, target, "Destination");
        c.requireCost(2);
        c.put(target, state);
        c.put(source, Canvas.AIR);
    }

    private static void requireSelected(Canvas c, BlockPos pos) {
        if (!c.selected(pos)) {
            throw new IllegalArgumentException("Selector excludes extrusion write at " + pos.toShortString());
        }
    }

    private static void requireNoEntity(Canvas c, BlockPos pos, String role) {
        int presence = c.entity(pos);
        if (presence != Canvas.ENTITY_NONE) {
            var issue = switch (presence) {
                case Canvas.ENTITY_PRESENT -> " contains a block entity";
                case Canvas.ENTITY_MISSING -> " is missing its block entity";
                default -> " block entity could not be verified";
            };
            throw new IllegalArgumentException(role + issue + " at " + pos.toShortString());
        }
    }
}
