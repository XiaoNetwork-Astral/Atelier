package me.bluefunny.atelier.survey;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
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

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;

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

    private final BlockBox bounds;
    private final Function<BlockPos, BlockState> read;
    private final Long2ObjectOpenHashMap<Page> pages = new Long2ObjectOpenHashMap<>();
    private int bytes;
    private int reached;
    private int unknownCells;

    private Walkability(BlockBox bounds, Function<BlockPos, BlockState> read) {
        this.bounds = bounds;
        this.read = read;
    }

    // One 32x32 horizontal layer per page. The low 12 bits index its palette. The high four
    // encode the incoming horizontal direction and rise, or a unique marker for the start.
    private static final class Page {
        final short[] cells = new short[1024];
        final ArrayList<Cell> palette = new ArrayList<>();
        final HashMap<Cell, Integer> codes = new HashMap<>();
    }

    private static int index(BlockPos at) {
        return (at.getZ() & 31) * 32 + (at.getX() & 31);
    }

    private void reserve(int amount) {
        if (amount > ExactSurvey.SNAPSHOT_BYTES - bytes) {
            throw new IllegalArgumentException("The walk needs more than 32 MiB of live search state. "
                    + "Discarding earlier cells or predecessors could change the shortest path.");
        }
        bytes += amount;
    }

    private Page page(BlockPos at) {
        long key = new BlockPos(at.getX() >> 5, at.getY(), at.getZ() >> 5).asLong();
        var page = pages.get(key);
        if (page == null) {
            reserve(1024 * Short.BYTES + 320);
            page = new Page();
            pages.put(key, page);
        }
        return page;
    }

    private Cell cell(BlockPos at) {
        var page = page(at);
        int index = index(at);
        int code = page.cells[index] & 0xfff;
        if (code == 0) {
            var cell = readCell(at);
            code = page.codes.computeIfAbsent(cell, value -> {
                reserve(128);
                page.palette.add(value);
                return page.palette.size();
            });
            page.cells[index] |= (short) code;
        }
        return page.palette.get(code - 1);
    }

    private int direction(BlockPos at) {
        return (page(at).cells[index(at)] & 0xffff) >>> 12;
    }

    private void visit(BlockPos at, BlockPos prior) {
        int code = 1;
        if (!at.equals(prior)) {
            int dx = prior.getX() - at.getX();
            int dz = prior.getZ() - at.getZ();
            int side = dx == 1 ? 0 : dx == -1 ? 1 : dz == 1 ? 2 : 3;
            code = 3 + side * 3 + prior.getY() - at.getY();
        }
        page(at).cells[index(at)] |= (short) (code << 12);
        reached++;
    }

    private BlockPos previous(BlockPos at) {
        int code = direction(at) - 2;
        int rise = code % 3 - 1;
        return switch (code / 3) {
            case 0 -> at.offset(1, rise, 0);
            case 1 -> at.offset(-1, rise, 0);
            case 2 -> at.offset(0, rise, 1);
            default -> at.offset(0, rise, -1);
        };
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
        var search = begin(bounds, read, options);
        while (search.advance()) {
            // Direct measurements have already passed the single-window size check.
        }
        return search.result();
    }

    static Search begin(BlockBox bounds, Function<BlockPos, BlockState> read, JsonObject options) {
        var from = Values.point(options, "from");
        var to = Values.point(options, "to");
        validateEndpoints(bounds, from, to);
        return new Walkability(bounds, read).new Search(from, to, Values.flag(options, "detail", false));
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

    /** A missing read may suspend a step. Its queue entry remains at the head until every neighbor is checked. */
    final class Search {
        private final BlockPos from;
        private final BlockPos to;
        private final boolean detail;
        private static final int QUEUE_PAGE = 4096;
        private final ArrayDeque<long[]> open = new ArrayDeque<>();
        private int head;
        private int tail;
        private int edge;
        private int depth;
        private final JsonArray narrow = new JsonArray();
        private Issue originIssue;
        private Issue targetIssue;
        private boolean started;
        private boolean unknownFrontier;
        private BlockPos nearest;
        private BlockPos trace;
        private int distance;
        private int pinches;
        private JsonObject result;

        private Search(BlockPos from, BlockPos to, boolean detail) {
            this.from = from;
            this.to = to;
            this.detail = detail;
        }

        private void enqueue(BlockPos at) {
            if (tail % QUEUE_PAGE == 0) {
                reserve(QUEUE_PAGE * Long.BYTES);
                open.addLast(new long[QUEUE_PAGE]);
            }
            open.getLast()[tail++ % QUEUE_PAGE] = at.asLong();
        }

        boolean advance() {
            if (!started) {
                originIssue = standingIssue(from);
                targetIssue = standingIssue(to);
                if (originIssue == null) {
                    visit(from, from);
                    enqueue(from);
                    edge = tail;
                }
                started = true;
            }

            long deadline = System.nanoTime() + 500_000L;
            for (int i = 0; i < 512 && result == null; i++) {
                if (trace != null) {
                    trace();
                } else if (head == tail) {
                    unreachable();
                } else {
                    step(BlockPos.of(open.getFirst()[head % QUEUE_PAGE]));
                    if (++head % QUEUE_PAGE == 0) {
                        open.removeFirst();
                        bytes -= QUEUE_PAGE * Long.BYTES;
                    }
                    if (head == edge) {
                        edge = tail;
                        depth++;
                    }
                }

                if (System.nanoTime() >= deadline) {
                    break;
                }
            }
            return result == null;
        }

        private void step(BlockPos floor) {
            if (floor.equals(to)) {
                trace = to;
                distance = depth;
                return;
            }
            if (nearest == null || distance(floor, to) < distance(nearest, to)) {
                nearest = floor;
            }

            for (var direction : Direction.Plane.HORIZONTAL) {
                var adjacent = floor.relative(direction);
                for (int height : HEIGHT_CHANGES) {
                    var next = adjacent.above(height);
                    if (!canStandInside(bounds, next) || direction(next) != 0) {
                        continue;
                    }

                    var issue = movementIssue(floor, next);
                    if (issue == null) {
                        visit(next, floor);
                        enqueue(next);
                    } else if (issue.unread()) {
                        unknownFrontier = true;
                    }
                }
            }
        }

        private void trace() {
            if (!trace.equals(from)) {
                var last = previous(trace);
                var side = trace.getX() == last.getX() ? Direction.EAST : Direction.SOUTH;
                if (blockedSide(trace.relative(side)) && blockedSide(trace.relative(side.getOpposite()))) {
                    pinches++;
                    if (narrow.size() < 6) {
                        narrow.add(Values.point(trace));
                    }
                }
                trace = last;
                return;
            }

            result = report(from, to, "connected");
            result.addProperty("steps", distance);
            int direct = Math.abs(from.getX() - to.getX()) + Math.abs(from.getZ() - to.getZ());
            result.addProperty("directXZ", direct);
            result.addProperty("extraSteps", distance - direct);
            result.addProperty("pinchedSteps", pinches);
            if (pinches > 0) {
                result.add("pinchSamples", narrow);
            }
            addDetail(result, detail, reached);
        }

        private void unreachable() {
            boolean knownEndpointBlocked = blocked(originIssue) || blocked(targetIssue);
            boolean unknown = !knownEndpointBlocked && (unknownFrontier || originIssue != null);
            var report = report(from, to, unknown ? "unknown" : "disconnected");
            if (nearest != null) {
                report.add("nearest", Values.point(nearest));
            }
            addObstacles(report, nearest, to, originIssue, targetIssue, detail ? 12 : 4);
            addDetail(report, detail, reached);
            result = report;
        }

        JsonObject result() {
            if (result == null) {
                throw new IllegalStateException("Incomplete walk");
            }
            return result;
        }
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
        var stair = cell(higher);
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
        var cell = cell(pos);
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
