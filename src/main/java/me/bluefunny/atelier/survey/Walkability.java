package me.bluefunny.atelier.survey;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.function.Function;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;

import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Half;
import net.minecraft.world.level.block.state.properties.StairsShape;

import me.bluefunny.atelier.protocol.Values;

/** Bounded connectivity of dry, one-cell-wide standing positions. */
final class Walkability {
    private static final int HORIZONTAL_MARGIN = 4;
    private static final int VERTICAL_MARGIN = 2;
    private static final int HEADROOM = 2;
    private static final int[] HEIGHT_CHANGES = {0, 1, -1};

    private enum Kind {
        UNREAD,
        CLEAR,
        FULL,
        STAIR,
        PARTIAL,
        FLUID
    }

    private record Cell(Kind kind, BlockState state) {
    }

    private record Issue(BlockPos at, String reason, BlockState state) {
        boolean unread() {
            return reason.equals("unread");
        }
    }

    private record Step(BlockPos floor, int distance) {
    }

    private final BlockBox bounds;
    private final Function<BlockPos, BlockState> read;
    private final HashMap<BlockPos, Cell> cells = new HashMap<>();
    private int unknownCells;

    private Walkability(BlockBox bounds, Function<BlockPos, BlockState> read) {
        this.bounds = bounds;
        this.read = read;
    }

    static BlockBox bounds(ServerLevel level, JsonObject options) {
        var from = Values.point(options, "from");
        var to = Values.point(options, "to");
        BlockBox area;
        if (options.has("area")) {
            if (!options.get("area").isJsonObject()) {
                throw new IllegalArgumentException("Walk options.area must be an object with from and to coordinates");
            }

            area = Values.box(options.getAsJsonObject("area"));
        } else {
            var endpoints = BlockBox.of(from, to);
            var min = endpoints.min();
            var max = endpoints.max();
            var border = level.getWorldBorder();
            area = BlockBox.of(
                    border.clampToBounds((double) min.getX() - HORIZONTAL_MARGIN,
                            Math.max(level.getMinBuildHeight(), (long) min.getY() - VERTICAL_MARGIN),
                            (double) min.getZ() - HORIZONTAL_MARGIN),
                    border.clampToBounds((double) max.getX() + HORIZONTAL_MARGIN,
                            Math.min(level.getMaxBuildHeight() - 1, (long) max.getY() + VERTICAL_MARGIN + HEADROOM),
                            (double) max.getZ() + HORIZONTAL_MARGIN));
        }

        validateEndpoints(area, from, to);
        return area;
    }

    static JsonObject measure(BlockBox bounds, Function<BlockPos, BlockState> read, JsonObject options) {
        var from = Values.point(options, "from");
        var to = Values.point(options, "to");
        validateEndpoints(bounds, from, to);
        return new Walkability(bounds, read).walk(from, to, Values.flag(options, "detail", false));
    }

    private static void validateEndpoints(BlockBox area, BlockPos from, BlockPos to) {
        if (!canStandInside(area, from) || !canStandInside(area, to)) {
            throw new IllegalArgumentException(
                    "Walk bounds must contain both floor coordinates and two cells above them");
        }
    }

    private static boolean canStandInside(BlockBox area, BlockPos floor) {
        return area.contains(floor) && (long) floor.getY() + HEADROOM <= area.max().getY();
    }

    private JsonObject walk(BlockPos from, BlockPos to, boolean detail) {
        var open = new ArrayDeque<Step>();
        var reached = new HashSet<BlockPos>();
        var previous = new HashMap<BlockPos, BlockPos>();
        var originIssue = standingIssue(from);
        var targetIssue = standingIssue(to);
        boolean unknownFrontier = false;
        if (originIssue == null) {
            reached.add(from);
            open.add(new Step(from, 0));
        }

        BlockPos nearest = null;
        while (!open.isEmpty()) {
            var step = open.removeFirst();
            var floor = step.floor();
            if (floor.equals(to)) {
                var result = report(from, to, "connected");
                result.addProperty("steps", step.distance());
                int direct = Math.abs(from.getX() - to.getX()) + Math.abs(from.getZ() - to.getZ());
                result.addProperty("directXZ", direct);
                result.addProperty("extraSteps", step.distance() - direct);
                var narrow = new JsonArray();
                int count = 0;

                for (var p = to; previous.containsKey(p); p = previous.get(p)) {
                    var last = previous.get(p);
                    var side = p.getX() == last.getX() ? Direction.EAST : Direction.SOUTH;
                    if (blockedSide(p.relative(side)) && blockedSide(p.relative(side.getOpposite()))) {
                        count++;
                        if (narrow.size() < 6) {
                            narrow.add(Values.point(p));
                        }
                    }
                }

                result.addProperty("pinchedSteps", count);
                if (count > 0) {
                    result.add("pinchSamples", narrow);
                }
                addDetail(result, detail, reached.size());
                return result;
            }

            if (nearest == null || distance(floor, to) < distance(nearest, to)) {
                nearest = floor;
            }
            for (var direction : Direction.Plane.HORIZONTAL) {
                var adjacent = floor.relative(direction);
                for (int height : HEIGHT_CHANGES) {
                    var next = adjacent.above(height);
                    if (!canStandInside(bounds, next) || reached.contains(next)) {
                        continue;
                    }

                    var issue = movementIssue(floor, next);
                    if (issue == null) {
                        reached.add(next);
                        previous.put(next, floor);
                        open.addLast(new Step(next, step.distance() + 1));
                    } else if (issue.unread()) {
                        unknownFrontier = true;
                    }
                }
            }
        }

        boolean knownEndpointBlocked = blocked(originIssue) || blocked(targetIssue);
        boolean unknown = !knownEndpointBlocked && (unknownFrontier || originIssue != null);
        var result = report(from, to, unknown ? "unknown" : "disconnected");
        if (nearest != null) {
            result.add("nearest", Values.point(nearest));
        }

        addObstacles(result, nearest, to, originIssue, targetIssue, detail ? 12 : 4);
        addDetail(result, detail, reached.size());
        return result;
    }

    private void addObstacles(JsonObject result, BlockPos nearest, BlockPos to, Issue origin, Issue target, int limit) {
        var issues = new LinkedHashMap<BlockPos, Issue>();
        if (origin != null) {
            issues.put(origin.at(), origin);
        }

        if (target != null) {
            issues.putIfAbsent(target.at(), target);
        }
        if (nearest != null) {
            var candidates = new ArrayList<BlockPos>(12);
            for (var direction : Direction.Plane.HORIZONTAL) {
                var adjacent = nearest.relative(direction);

                for (int height : HEIGHT_CHANGES) {
                    candidates.add(adjacent.above(height));
                }
            }
            candidates.sort(Comparator.comparingLong(next -> distance(next, to)));
            for (var next : candidates) {
                var issue = movementIssue(nearest, next);
                if (issue != null) {
                    issues.putIfAbsent(issue.at(), issue);
                }
            }
        }

        var samples = new JsonArray();
        for (var issue : issues.values()) {
            var sample = new JsonObject();
            sample.add("at", Values.point(issue.at()));
            sample.addProperty("reason", issue.reason());
            if (issue.state() != null) {
                sample.addProperty("block", BlockStateParser.serialize(issue.state()));
            }

            samples.add(sample);
            if (samples.size() == limit) {
                break;
            }
        }

        result.add("obstacles", samples);
        result.addProperty("obstacleSamplesTruncated", samples.size() < issues.size());
    }

    private static JsonObject report(BlockPos from, BlockPos to, String status) {
        var result = new JsonObject();
        result.addProperty("ok", true);
        result.addProperty("mode", "walk");
        result.add("from", Values.point(from));
        result.add("to", Values.point(to));
        result.addProperty("status", status);
        if (status.equals("unknown")) {
            result.add("connected", JsonNull.INSTANCE);
        } else {
            result.addProperty("connected", status.equals("connected"));
        }

        result.addProperty("definition",
                "Four directions within bounds. Dry full blocks and straight stairs, one-cell width, two clear cells, one-level steps"
                        +
                        " with jump clearance. Partial or dynamic shapes are conservative; no climbing, swimming or" +
                        " opening blocks.");
        return result;
    }

    private void addDetail(JsonObject result, boolean detail, int reached) {
        if (detail) {
            result.addProperty("reachablePositions", reached);
            result.addProperty("unknownCells", unknownCells);
        }
    }

    private Issue movementIssue(BlockPos from, BlockPos to) {
        var standing = standingIssue(to);
        if (from.getY() == to.getY() || blocked(standing)) {
            return standing;
        }

        var lower = from.getY() < to.getY() ? from : to;
        var higher = lower == from ? to : from;
        var stair = cells.computeIfAbsent(higher, this::readCell);
        if (stair.kind() == Kind.STAIR) {
            // A correctly oriented stair rises in half steps and requires no jump.
            var facing = stair.state().getValue(StairBlock.FACING);
            if (!lower.relative(facing).above().equals(higher)) {
                return new Issue(higher, "stair_orientation", stair.state());
            }
            return standing;
        }

        var overhead = cellIssue(lower.above(HEADROOM + 1), Kind.CLEAR, "step_headroom");
        return blocked(overhead) || standing == null ? overhead : standing;
    }

    private boolean blockedSide(BlockPos pos) {
        if (!canStandInside(bounds, pos)) {
            return false;
        }
        var issue = standingIssue(pos);
        return issue != null && !issue.unread();
    }

    private Issue standingIssue(BlockPos floor) {
        if (!canStandInside(bounds, floor)) {
            return new Issue(floor, "outside_bounds", null);
        }
        var base = cellIssue(floor, Kind.FULL, "no_full_floor");
        if (blocked(base)) {
            return base;
        }

        var feet = cellIssue(floor.above(), Kind.CLEAR, "foot_obstruction");
        if (blocked(feet)) {
            return feet;
        }
        var head = cellIssue(floor.above(HEADROOM), Kind.CLEAR, "head_obstruction");
        if (blocked(head)) {
            return head;
        }

        return base != null ? base : feet != null ? feet : head;
    }

    private Issue cellIssue(BlockPos pos, Kind required, String reason) {
        if (!bounds.contains(pos)) {
            return new Issue(pos, "outside_bounds", null);
        }
        var cell = cells.computeIfAbsent(pos, this::readCell);
        if (cell.kind() == required || required == Kind.FULL && cell.kind() == Kind.STAIR) {
            return null;
        }

        return new Issue(pos, cell.kind() == Kind.UNREAD ? "unread" : reason, cell.state());
    }

    private Cell readCell(BlockPos pos) {
        var state = read.apply(pos);
        if (state == null) {
            unknownCells++;
            return new Cell(Kind.UNREAD, null);
        }

        if (!state.getFluidState().isEmpty()) {
            return new Cell(Kind.FLUID, state);
        }
        if (state.getBlock() instanceof StairBlock && state.getValue(StairBlock.SHAPE) == StairsShape.STRAIGHT) {
            return new Cell(state.getValue(StairBlock.HALF) == Half.TOP ? Kind.FULL : Kind.STAIR, state);
        }

        if (state.getBlock().hasDynamicShape()) {
            return new Cell(Kind.PARTIAL, state);
        }
        var shape = state.getCollisionShape(EmptyBlockGetter.INSTANCE, pos);
        Kind kind = shape.isEmpty() ? Kind.CLEAR : Block.isShapeFullBlock(shape) ? Kind.FULL : Kind.PARTIAL;
        return new Cell(kind, state);
    }

    private static boolean blocked(Issue issue) {
        return issue != null && !issue.unread();
    }

    private static long distance(BlockPos from, BlockPos to) {
        return Math.abs((long) from.getX() - to.getX()) + Math.abs((long) from.getY() - to.getY())
                + Math.abs((long) from.getZ() - to.getZ());
    }
}
