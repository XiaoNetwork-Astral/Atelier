package me.bluefunny.atelier.client.axiom;

import java.util.ArrayList;
import java.util.Locale;

import com.google.gson.JsonObject;
import com.moulberry.axiom.rasterization.Rasterization3D;
import com.moulberry.axiom.render.regions.ChunkedBlockRegion;

import org.joml.Vector3d;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Rotation;

import me.bluefunny.atelier.axiom.AxiomTool;
import me.bluefunny.atelier.protocol.Values;

/** Clipboard operations use fresh native block regions with the origin at the low corner. */
final class Transform {
    private Transform() {
    }

    static void apply(Canvas c, AxiomTool tool, JsonObject cfg) {
        if (tool == AxiomTool.STAMP) {
            stamp(c, cfg);
            return;
        }

        var box = c.inside(Values.box(cfg.getAsJsonObject("source")));
        if (tool == AxiomTool.BUILDER_ERASE) {
            c.each(box, p -> c.put(p, Canvas.AIR));
            return;
        }

        boolean air = Values.flag(cfg, "air", false);
        if (tool == AxiomTool.BUILDER_EXTRUDE) {
            extrude(c, box, Canvas.direction(cfg), Values.integer(cfg, "count", 1, 1, 256), air);
            return;
        }
        if (tool == AxiomTool.BUILDER_MIRROR) {
            reflect(c, box, c.point(cfg, "center"), Canvas.axis(cfg), Values.flag(cfg, "even", false), air);
            return;
        }

        int angle = Values.integer(cfg, "rotate", 0, -360, 360);
        if (angle % 90 != 0) {
            throw new IllegalArgumentException("rotate must be a multiple of 90 degrees");
        }
        var source = read(c, box);
        String mirror = Canvas.choice(cfg, "mirror", "none", "x", "y", "z");
        if (!mirror.equals("none")) {
            source = source.flip(Direction.Axis.valueOf(mirror.toUpperCase(Locale.ROOT)));
        }

        source = source.rotate(Canvas.axis(cfg), angle / 90);
        if (tool == AxiomTool.MODIFY) {
            var at = cfg.has("at") ? c.point(cfg, "at") : box.min();
            if (cfg.has("mode") || cfg.has("revolve") || cfg.has("copies") || cfg.has("offset")) {
                modify(c, source, at, cfg, air);
            } else {
                paste(c, source, at, air, Values.integer(cfg, "scale", 1, 1, 8), false);
            }

            return;
        }
        var offset = Values.point(cfg, "offset");
        var at = box.min().offset(offset);
        c.inside(at);
        if (tool == AxiomTool.BUILDER_SMEAR) {
            var clip = source;
            Rasterization3D.bresenhamSkipFrom(box.min(), at,
                    (x, y, z) -> paste(c, clip, new BlockPos(x, y, z), air, 1, false));
            return;
        }
        if (tool == AxiomTool.BUILDER_MOVE) {
            c.each(box, p -> {
                if (c.at(p).hasBlockEntity()) {
                    throw new IllegalArgumentException("Move block entities using a structure with contents");
                }
                if (!c.selected(p)) {
                    throw new IllegalArgumentException("A move needs the complete source and destination");
                }

                c.put(p, Canvas.AIR);
            });
        }
        int count = tool == AxiomTool.BUILDER_STACK ? Values.integer(cfg, "count", 1, 1, 256) : 1;
        for (int i = 1; i <= count; i++) {
            paste(c, source, box.min().offset(offset.multiply(i)), air, 1, tool == AxiomTool.BUILDER_MOVE);
        }
    }

    static ChunkedBlockRegion read(Canvas c, BlockBox box) {
        var source = new ChunkedBlockRegion();
        c.each(box, p -> source.addBlock(p.subtract(box.min()), c.at(p)));
        if (source.isEmpty()) {
            throw new IllegalArgumentException("Empty source region");
        }

        return source;
    }

    static void paste(Canvas c, ChunkedBlockRegion region, BlockPos anchor, boolean air, int scale,
            boolean requireFull) {
        var low = region.min();
        region.forEachEntry((x, y, z, state) -> {
            c.cost(1);
            if (state.isAir() && !air) {
                return;
            }

            var at = anchor.offset((x - low.getX()) * scale, (y - low.getY()) * scale, (z - low.getZ()) * scale);
            for (int i = 0; i < scale; i++) {
                for (int j = 0; j < scale; j++) {
                    for (int k = 0; k < scale; k++) {
                        var pos = at.offset(i, j, k);
                        if (requireFull && !c.selected(pos)) {
                            throw new IllegalArgumentException("A move needs the complete source and destination");
                        }

                        c.put(pos, state);
                    }
                }
            }
        });
    }

    static void reflect(Canvas c, BlockBox source, BlockPos center, Direction.Axis axis, boolean even, boolean air) {
        var region = read(c, source).flip(axis);
        int amount = 2 * center.get(axis) - source.min().get(axis) - source.max().get(axis) + (even ? 1 : 0);
        var at = source.min().relative(Direction.fromAxisAndDirection(axis, Direction.AxisDirection.POSITIVE), amount);
        paste(c, region, at, air, 1, false);
    }

    private static void extrude(Canvas c, BlockBox box, Direction direction, int count, boolean air) {
        var axis = direction.getAxis();
        var edge = direction.getAxisDirection() == Direction.AxisDirection.POSITIVE ? box.max() : box.min();
        c.each(box, p -> {
            if (p.get(axis) != edge.get(axis) || !air && c.at(p).isAir()) {
                return;
            }

            for (int i = 1; i <= count; i++) {
                c.put(p.relative(direction, i), c.at(p));
            }
        });
    }

    private static Vector3d vector(JsonObject cfg, String field) {
        if (!cfg.has(field)) {
            return new Vector3d();
        }
        if (!cfg.get(field).isJsonArray() || cfg.getAsJsonArray(field).size() != 3) {
            throw new IllegalArgumentException("Use [x,y,z] for " + field);
        }

        var raw = cfg.getAsJsonArray(field);
        return new Vector3d(Canvas.number(raw.get(0), field, -30000000, 30000000),
                Canvas.number(raw.get(1), field, -65536, 65536), Canvas.number(raw.get(2), field, -30000000, 30000000));
    }

    private static void modify(Canvas c, ChunkedBlockRegion source, BlockPos at, JsonObject cfg, boolean air) {
        String mode = Canvas.choice(cfg, "mode", cfg.has("revolve") ? "revolve" : "translate", "translate", "rotate",
                "twist", "revolve");
        var axis = Canvas.axis(cfg);
        var orientation = Direction.fromAxisAndDirection(axis, Direction.AxisDirection.POSITIVE);
        boolean sweep = mode.equals("revolve");
        boolean twist = mode.equals("twist");
        boolean translate = mode.equals("translate");
        if (cfg.has("scale")) {
            throw new IllegalArgumentException("Use scale separately from a compound transform");
        }

        int copies = Values.integer(cfg, "copies", 1, 1, 256);
        if ((sweep || twist) && copies != 1) {
            throw new IllegalArgumentException("Use copies for translate or rotate");
        }
        double degrees = Canvas.number(cfg, "angle", Canvas.number(cfg, "revolve", 360, -360, 360), -3600, 3600);
        var offset = vector(cfg, "offset");
        var translation = vector(cfg, "translation");
        var lo = source.min();
        var size = source.max().subtract(lo);
        if (offset.length() > 131072 || translation.length() > 131072) {
            throw new IllegalArgumentException("Offset exceeds workspace");
        }
        if (Values.flag(cfg, "relative", false)) {
            offset.mul(size.getX() + 1, size.getY() + 1, size.getZ() + 1);
        }

        var pivot = cfg.has("center")
                ? vector(cfg, "center").sub(at.getX(), at.getY(), at.getZ())
                : sweep
                        ? new Vector3d()
                        : new Vector3d(size.getX() * .5, size.getY() * .5, size.getZ() * .5);
        if (cfg.has("center")) {
            var center = vector(cfg, "center");
            c.inside(BlockPos.containing(center.x, center.y, center.z));
        }

        if (translate && offset.lengthSquared() == 0 && copies > 1) {
            throw new IllegalArgumentException("Give the copies an offset");
        }
        double radians = Math.toRadians(degrees);
        source.forEachEntry((x, y, z, state) -> {
            c.cost(1);
            if (state.isAir() && !air) {
                return;
            }

            var delta = new Vector3d(x - lo.getX(), y - lo.getY(), z - lo.getZ());
            double fraction = delta.get(axis.ordinal()) / Math.max(1, size.get(axis));
            delta.sub(pivot);
            var result = new Vector3d();
            int samples = sweep
                    ? Math.max(1, (int) Math.ceil(Math.abs(radians) * delta.length() * 2 + translation.length() * 2))
                    : copies;
            c.cost(samples);

            for (int i = sweep ? 0 : 1; i <= samples; i++) {
                double t = twist ? fraction : (double) i / samples;
                double angle = translate ? 0 : !sweep && !twist && cfg.has("angle") ? radians * i : radians * t;
                delta.rotateAxis(angle, orientation.getStepX(), orientation.getStepY(), orientation.getStepZ(), result);
                result.add(pivot).fma(t, translation).fma(sweep || twist ? t : i, offset);
                if (result.lengthSquared() > 1e14) {
                    throw new IllegalArgumentException("Offset exceeds workspace");
                }

                var pos = at.offset((int) Math.round(result.x), (int) Math.round(result.y), (int) Math.round(result.z));
                var rotated = axis == Direction.Axis.Y
                        ? state.rotate(Rotation.values()[Math.floorMod(-(int) Math.round(angle * 2 / Math.PI), 4)])
                        : state;
                c.put(pos, rotated);
            }
        });
    }

    private static void stamp(Canvas c, JsonObject cfg) {
        var clips = new ArrayList<ChunkedBlockRegion>();
        if (cfg.has("source")) {
            clips.add(read(c, c.inside(Values.box(cfg.getAsJsonObject("source")))));
        }

        if (cfg.has("blueprints")) {
            var sources = cfg.getAsJsonArray("blueprints");
            if (sources.size() > 8) {
                throw new IllegalArgumentException("Use at most 8 local blueprint sources");
            }

            for (var source : sources) {
                clips.add(read(c, c.inside(Values.box(source.getAsJsonObject()))));
            }
        }
        if (clips.isEmpty()) {
            throw new IllegalArgumentException("Provide source or blueprints as workspace boxes");
        }

        var random = Canvas.random(cfg);
        double chance = Canvas.number(cfg, "baseChance", 1, 0, 1);
        double spacing = Canvas.number(cfg, "minSpacingPercentage", 100, 0, 400) / 100;
        boolean yaw = Values.flag(cfg, "randomYaw", false);
        boolean flip = Values.flag(cfg, "randomXZFlip", false);
        var direction = Canvas.direction(cfg);
        var mode = Canvas.choice(cfg, "placeMode", "point", "surface", "replace");
        var mask = Canvas.choice(cfg, "maskMode", "blocks", "all", "origin");
        var points = cfg.has("radius") || cfg.has("brush") ? c.stroke(cfg) : c.path(cfg);
        var placed = new ArrayList<BlockPos>();

        for (var p : points) {
            if (random.nextDouble() > chance || mask.equals("origin") && !c.selected(p)) {
                continue;
            }
            var clip = clips.get(random.nextInt(clips.size()));
            double step = spacing
                    * Math.max(clip.max().getX() - clip.min().getX() + 1, clip.max().getZ() - clip.min().getZ() + 1);
            c.cost(placed.size());
            if (placed.stream().anyMatch(other -> other.distSqr(p) < step * step)) {
                continue;
            }
            var at = p;
            if (mode.equals("surface")) {
                while (c.at(at).isAir() && c.area.contains(at.relative(direction.getOpposite()))) {
                    c.cost(1);
                    at = at.relative(direction.getOpposite());
                }

                if (c.at(at).isAir()) {
                    continue;
                }
                at = at.relative(direction);
            }

            if (flip && random.nextBoolean()) {
                clip = clip.flip(Direction.Axis.X);
            }
            if (flip && random.nextBoolean()) {
                clip = clip.flip(Direction.Axis.Z);
            }

            if (yaw) {
                clip = clip.rotate(Direction.Axis.Y, random.nextInt(4));
            }
            if (direction != Direction.UP) {
                clip = switch (direction) {
                    case DOWN -> clip.flip(Direction.Axis.Y);
                    case EAST, WEST -> clip.rotate(Direction.Axis.Z, direction == Direction.EAST ? -1 : 1);
                    case NORTH, SOUTH -> clip.rotate(Direction.Axis.X, direction == Direction.NORTH ? -1 : 1);
                    default -> clip;
                };
            }

            paste(c, clip, at, mode.equals("replace") || mask.equals("all"), 1, false);
            placed.add(p);
        }
    }
}
