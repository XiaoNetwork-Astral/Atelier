package me.bluefunny.atelier.client.axiom;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Predicate;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.block.state.properties.RailShape;
import net.minecraft.world.level.block.state.properties.StairsShape;

import me.bluefunny.atelier.axiom.CanvasPages;
import me.bluefunny.atelier.protocol.Values;

/** Persistent symmetry for one bounded Atelier task, independent of player and builder tool settings. */
final class TaskSymmetry {
    private static final int X = 1;
    private static final int Y = 2;
    private static final int Z = 4;
    private static final String AXES = "xyz";
    private static final Rotation[] ROTATIONS = {
            Rotation.NONE, Rotation.CLOCKWISE_90, Rotation.CLOCKWISE_180, Rotation.COUNTERCLOCKWISE_90
    };

    // The center coordinates are doubled to keep block-center transforms exact.
    private record Settings(BlockBox area, long x, long y, long z, int axes, boolean rotate) {
        static Settings read(JsonObject cfg) {
            var bounds = cfg.get("area");
            if (bounds == null || !bounds.isJsonObject() || !bounds.getAsJsonObject().has("to")) {
                throw new IllegalArgumentException("Task symmetry needs area with from and to");
            }
            var area = Values.box(bounds.getAsJsonObject());
            CanvasPages.workspaceCells(area);
            var pivot = cfg.get("center");
            if (pivot == null || !pivot.isJsonArray() || pivot.getAsJsonArray().size() != 3) {
                throw new IllegalArgumentException("Task symmetry center must be [x,y,z] in world coordinates");
            }
            var point = pivot.getAsJsonArray();
            long x = coordinate(point.get(0), area.min().getX(), area.max().getX());
            long y = coordinate(point.get(1), area.min().getY(), area.max().getY());
            long z = coordinate(point.get(2), area.min().getZ(), area.max().getZ());
            boolean rotate = Values.flag(cfg, "rotate", false);
            if (rotate && ((x ^ z) & 1) != 0) {
                throw new IllegalArgumentException("Task symmetry rotation needs center x and z both on block edges"
                        + " or both on half-block coordinates");
            }
            String requested = Values.text(cfg, "axes", "");
            int axes = 0;
            for (int i = 0; i < requested.length(); i++) {
                int axis = AXES.indexOf(requested.charAt(i));
                if (axis < 0 || (axes & (1 << axis)) != 0) {
                    throw new IllegalArgumentException("Task symmetry axes must be a combination of distinct x/y/z");
                }
                axes |= 1 << axis;
            }
            if (axes == 0 && !rotate) {
                throw new IllegalArgumentException("Task symmetry needs reflection axes or rotate=true");
            }
            return new Settings(area, x, y, z, axes, rotate);
        }

        private static long coordinate(JsonElement raw, int min, int max) {
            if (raw.isJsonPrimitive() && raw.getAsJsonPrimitive().isNumber()) {
                long doubled;
                try {
                    doubled = raw.getAsBigDecimal().multiply(BigDecimal.valueOf(2)).longValueExact();
                } catch (ArithmeticException | NumberFormatException failure) {
                    throw new IllegalArgumentException("Task symmetry center must be on the half-block grid", failure);
                }
                if (doubled >= 2L * min && doubled <= 2L * max + 2) {
                    return doubled;
                }
                throw new IllegalArgumentException("Task symmetry center is outside the task area");
            }
            throw new IllegalArgumentException("Task symmetry center must be on the half-block grid");
        }

        void describe(JsonObject reply) {
            reply.add("area", Values.box(area));
            var point = new JsonArray(3);
            point.add(x * .5);
            point.add(y * .5);
            point.add(z * .5);
            reply.add("center", point);
            var names = new StringBuilder(3);
            for (int i = 0; i < AXES.length(); i++) {
                if ((axes & (1 << i)) != 0) {
                    names.append(AXES.charAt(i));
                }
            }
            reply.addProperty("axes", names.toString());
            reply.addProperty("rotate", rotate);
        }

        BlockPos target(long dx, long dy, long dz) {
            long tx = (x + dx) >> 1;
            long ty = (y + dy) >> 1;
            long tz = (z + dz) >> 1;
            if (tx < area.min().getX() || tx > area.max().getX() || ty < area.min().getY()
                    || ty > area.max().getY() || tz < area.min().getZ() || tz > area.max().getZ()) {
                throw new IllegalArgumentException("Task symmetry target outside the task area: "
                        + tx + ", " + ty + ", " + tz);
            }
            return new BlockPos((int) tx, (int) ty, (int) tz);
        }
    }

    private volatile Settings settings;

    JsonObject configure(JsonObject cfg) {
        Settings current = switch (Canvas.choice(cfg, "mode", "get", "set", "clear")) {
            case "set" -> settings = Settings.read(cfg);
            case "clear" -> {
                clear();
                yield null;
            }
            default -> settings;
        };
        var reply = new JsonObject();
        reply.addProperty("active", current != null);
        if (current != null) {
            current.describe(reply);
        }
        return reply;
    }

    boolean active() {
        return settings != null;
    }

    void clear() {
        settings = null;
    }

    void expand(Canvas c, Predicate<BlockState> destination) {
        var current = settings;
        if (current == null) {
            return;
        }
        var originals = c.changed(c.area);
        if (originals.isEmpty()) {
            return;
        }
        int turns = current.rotate ? ROTATIONS.length : 1;
        long work = (long) originals.size() * (1 << Integer.bitCount(current.axes)) * turns;
        c.requireCost(work);
        var copies = new LinkedHashMap<BlockPos, BlockState>();
        int added = 0;
        for (var edit : originals.entrySet()) {
            var pos = edit.getKey();
            var state = edit.getValue();
            if (!current.area.contains(pos)) {
                throw new IllegalArgumentException("Task symmetry original outside the task area: "
                        + pos.toShortString());
            }
            requireCell(c, pos, state);
            long dx = 2L * pos.getX() + 1 - current.x;
            long dy = 2L * pos.getY() + 1 - current.y;
            long dz = 2L * pos.getZ() + 1 - current.z;
            // For each subset, reflect in X, Y, Z order, then take its clockwise Y rotations.
            for (int axes = 0; axes <= current.axes; axes++) {
                if ((axes & current.axes) != axes) {
                    continue;
                }
                var reflected = state;
                long x = dx, y = dy, z = dz;
                if ((axes & X) != 0) {
                    x = -x;
                    reflected = mirror(reflected, Mirror.FRONT_BACK);
                }
                if ((axes & Y) != 0) {
                    y = -y;
                    reflected = mirrorVertical(reflected);
                }
                if ((axes & Z) != 0) {
                    z = -z;
                    reflected = mirror(reflected, Mirror.LEFT_RIGHT);
                }
                for (int turn = 0; turn < turns; turn++) {
                    if (axes != 0 || turn != 0) {
                        var target = current.target(x, y, z);
                        var oriented = turn == 0 ? reflected : reflected.rotate(ROTATIONS[turn]);
                        var before = requireCell(c, target, oriented);
                        // Even an already matching target must satisfy the destination filter before it can be omitted.
                        if (destination != null && !destination.test(before)) {
                            throw new IllegalArgumentException(
                                    "Task symmetry target is blocked by the destination filter at "
                                            + target.toShortString() + ". No changes staged.");
                        }
                        var previous = originals.get(target);
                        if (previous == null) {
                            previous = copies.putIfAbsent(target, oriented);
                            if (previous == null && before != oriented) {
                                added++;
                            }
                        }
                        if (previous != null && previous != oriented) {
                            throw new IllegalArgumentException("Task symmetry conflict at " + target.toShortString()
                                    + ": " + previous + " versus " + oriented);
                        }
                    }
                    long next = -z;
                    z = x;
                    x = next;
                }
            }
        }

        c.requireCost(work + added);
        c.cost((int) work);
        for (Map.Entry<BlockPos, BlockState> copy : copies.entrySet()) {
            if (c.at(copy.getKey()) != copy.getValue()) {
                c.put(copy.getKey(), copy.getValue(), false);
            }
        }
        c.report("symmetryAdded", added);
    }

    private static BlockState requireCell(Canvas c, BlockPos pos, BlockState state) {
        if (!c.area.contains(pos)) {
            throw new IllegalArgumentException("Task symmetry outside the canvas at " + pos.toShortString());
        }
        if (!c.selected(pos)) {
            throw new IllegalArgumentException("Task symmetry outside the selection mask at " + pos.toShortString());
        }
        var before = c.at(pos);
        if (before.is(Blocks.VOID_AIR) || state.is(Blocks.VOID_AIR)) {
            throw new IllegalArgumentException("Task symmetry cannot include a canvas hole at " + pos.toShortString());
        }
        if (before.hasBlockEntity() || state.hasBlockEntity() || c.entity(pos) != Canvas.ENTITY_NONE) {
            throw new IllegalArgumentException("Task symmetry cannot include present or unverified block entities at "
                    + pos.toShortString());
        }
        return before;
    }

    private static BlockState mirror(BlockState state, Mirror mirror) {
        var result = state.mirror(mirror);
        if (state.getBlock() instanceof StairBlock) {
            // A horizontal reflection reverses stair handedness even when the facing stays the same.
            StairsShape shape = switch (state.getValue(StairBlock.SHAPE)) {
                case STRAIGHT -> StairsShape.STRAIGHT;
                case INNER_LEFT -> StairsShape.INNER_RIGHT;
                case INNER_RIGHT -> StairsShape.INNER_LEFT;
                case OUTER_LEFT -> StairsShape.OUTER_RIGHT;
                case OUTER_RIGHT -> StairsShape.OUTER_LEFT;
            };
            return result.setValue(StairBlock.SHAPE, shape);
        }
        return result;
    }

    private static BlockState mirrorVertical(BlockState state) {
        var result = state;
        for (var property : state.getProperties()) {
            result = mirrorVertical(state, result, property);
        }
        return result;
    }

    private static <T extends Comparable<T>> BlockState mirrorVertical(BlockState source, BlockState target,
            Property<T> property) {
        T old = source.getValue(property);
        String value = property.getName(old);
        String translated;
        if (old instanceof Direction direction) {
            translated = direction == Direction.UP ? "down" : direction == Direction.DOWN ? "up" : value;
        } else if (old instanceof RailShape) {
            throw unsupportedY(source, property);
        } else {
            translated = switch (property.getName()) {
                case "half", "type" -> switch (value) {
                    case "top" -> "bottom";
                    case "bottom" -> "top";
                    case "upper" -> "lower";
                    case "lower" -> "upper";
                    default -> value;
                };
                case "face", "attachment" -> switch (value) {
                    case "floor" -> "ceiling";
                    case "ceiling" -> "floor";
                    default -> value;
                };
                case "hanging" -> old instanceof Boolean b ? Boolean.toString(!b) : value;
                case "up", "down" -> oppositeVerticalFace(source, property, value);
                default -> value;
            };
        }
        if (translated.equals(value)) {
            return target;
        }
        return target.setValue(property,
                property.getValue(translated).orElseThrow(() -> unsupportedY(source, property)));
    }

    private static String oppositeVerticalFace(BlockState source, Property<?> property, String value) {
        var opposite = source.getBlock().getStateDefinition()
                .getProperty(property.getName().equals("up") ? "down" : "up");
        if (opposite == null) {
            if (!value.equals("false")) {
                throw unsupportedY(source, property);
            }
            return value;
        }
        return serialized(source, opposite);
    }

    private static <T extends Comparable<T>> String serialized(BlockState state, Property<T> property) {
        return property.getName(state.getValue(property));
    }

    private static IllegalArgumentException unsupportedY(BlockState state, Property<?> property) {
        return new IllegalArgumentException("Task symmetry cannot reflect " + property.getName()
                + " across Y for " + state);
    }
}
