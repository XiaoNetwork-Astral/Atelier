package me.bluefunny.atelier.survey;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Function;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;

import me.bluefunny.atelier.protocol.Values;

/** Exact block-cell measurements within the requested bounds. */
final class SpatialMeasure {
    private static final int LIMIT = 32;
    private static final int[][] NEIGHBORS = {{1, 0, 0}, {-1, 0, 0}, {0, 1, 0}, {0, -1, 0}, {0, 0, 1}, {0, 0, -1}};

    private SpatialMeasure() {
    }

    static JsonObject measure(BlockBox box, String mode, Function<BlockPos, BlockState> read, JsonObject options,
            Consumer<BlockPos> observed) {
        boolean detail = Values.flag(options, "detail", false);
        return switch (mode) {
            case "corridor" -> columns(box, read, options, detail, false, null);
            case "terrain" -> columns(box, read, options, detail, true, observed);
            case "connectivity", "cavities" -> components(box, mode, read, options, detail);
            default -> throw new IllegalArgumentException("Unknown spatial measurement");
        };
    }

    private static JsonObject columns(BlockBox box, Function<BlockPos, BlockState> read, JsonObject options,
            boolean detail, boolean terrain, Consumer<BlockPos> observed) {
        var out = base(terrain ? "terrain" : "corridor");
        var columns = new JsonArray();
        int height = box.max().getY() - box.min().getY() + 1;
        int required = Values.integer(options, "requiredHeight", height, 1, height);
        boolean reference = options.has("referenceY");
        int referenceY = reference ? Values.integer(options, "referenceY", 0, Integer.MIN_VALUE, Integer.MAX_VALUE) : 0;
        int count = 0;
        int unknown = 0;
        int failed = 0;
        int shown = 0;
        long cut = 0;
        long fill = 0;
        var heights = new HashMap<Long, Integer>();

        for (long z = box.min().getZ(); z <= box.max().getZ(); z++) {
            for (long x = box.min().getX(); x <= box.max().getX(); x++) {
                int xx = (int) x;
                int zz = (int) z;
                count++;
                var col = new JsonObject();
                col.addProperty("x", xx);
                col.addProperty("z", zz);
                boolean uncertain = false;
                boolean issue;
                if (!terrain) {
                    int clear = 0;
                    BlockState blocker = null;
                    int blockerY = 0;

                    for (long y = box.min().getY(); y <= box.max().getY(); y++) {
                        var state = read.apply(new BlockPos(xx, (int) y, zz));
                        if (state == null) {
                            uncertain = true;
                            break;
                        }
                        if (!state.isAir()) {
                            blocker = state;
                            blockerY = (int) y;
                            break;
                        }

                        clear++;
                    }
                    col.addProperty("clearHeight", clear);
                    col.addProperty("heightIsLowerBound", uncertain || blocker == null);
                    if (blocker != null) {
                        col.add("blocker", Values.point(new BlockPos(xx, blockerY, zz)));
                        col.addProperty("state", BlockStateParser.serialize(blocker));
                    }
                    // Unknown above the required height cannot invalidate that requirement.
                    String status = clear >= required ? "pass" : uncertain ? "unknown" : "fail";
                    col.addProperty("status", status);
                    issue = !status.equals("pass");
                    if (status.equals("unknown")) {
                        unknown++;
                    }

                    if (status.equals("fail")) {
                        failed++;
                    }
                } else {
                    var profile = new ColumnProfile();
                    for (long y = box.max().getY(); y >= box.min().getY(); y--) {
                        var pos = new BlockPos(xx, (int) y, zz);
                        var state = read.apply(pos);
                        if (state != null && observed != null && profile.visible()) {
                            observed.accept(pos);
                        }

                        profile.visit((int) y, state);
                    }
                    Integer ground = profile.ground;
                    addHeight(col, "topY", profile.top, profile.unknown(profile.top));
                    addHeight(col, "canopyY", profile.canopy, profile.unknown(profile.canopy));
                    addHeight(col, "waterY", profile.water, profile.unknown(profile.water));
                    addHeight(col, "groundY", ground, profile.unknown(ground));
                    uncertain = profile.unknown(ground) || profile.unknown(profile.water)
                            || profile.unknown(profile.canopy);
                    if (uncertain) {
                        unknown++;
                    }

                    if (ground != null) {
                        heights.put(key(xx, zz), ground);
                        if (reference) {
                            long delta = (long) ground - referenceY;
                            if (delta > 0) {
                                cut += delta;
                            } else {
                                fill -= delta;
                            }
                        }
                    }

                    issue = uncertain;
                }
                if (detail || issue) {
                    if (shown < (detail ? 1024 : LIMIT)) {
                        columns.add(col);
                        shown++;
                    }
                }
            }
        }

        out.addProperty("columnsMeasured", count);
        out.addProperty("unknownColumns", unknown);
        out.addProperty("detail", detail);
        out.add("columns", columns);
        if (!terrain) {
            out.addProperty("requiredHeight", required);
            out.addProperty("failedColumns", failed);
            out.addProperty("allPass", failed == 0 && unknown == 0);
            out.addProperty("columnsTruncated", detail ? count > shown : failed + unknown > shown);
            out.addProperty("definition",
                    "Air cells upward from min.y; non-air blocks obstruct. All coordinates are block cells.");
        } else {
            var slopes = new JsonArray();
            int pairs = 0;
            int maxDelta = 0;

            for (long z = box.min().getZ(); z <= box.max().getZ(); z++) {
                for (long x = box.min().getX(); x <= box.max().getX(); x++) {
                    Integer a = heights.get(key((int) x, (int) z));
                    if (a == null) {
                        continue;
                    }

                    for (int[] d : new int[][]{{1, 0}, {0, 1}}) {
                        long nx = x + d[0];
                        long nz = z + d[1];
                        if (nx > box.max().getX() || nz > box.max().getZ()) {
                            continue;
                        }

                        Integer b = heights.get(key((int) nx, (int) nz));
                        if (b == null) {
                            continue;
                        }
                        int delta = b - a;
                        pairs++;
                        maxDelta = Math.max(maxDelta, Math.abs(delta));
                        if (delta != 0 && slopes.size() < LIMIT) {
                            var edge = new JsonObject();
                            edge.add("from", Values.point(new BlockPos((int) x, a, (int) z)));
                            edge.add("to", Values.point(new BlockPos((int) nx, b, (int) nz)));
                            edge.addProperty("rise", delta);
                            slopes.add(edge);
                        }
                    }
                }
            }

            long possiblePairs = ((long) box.max().getX() - box.min().getX())
                    * ((long) box.max().getZ() - box.min().getZ() + 1)
                    + ((long) box.max().getZ() - box.min().getZ())
                            * ((long) box.max().getX() - box.min().getX() + 1);
            out.addProperty("groundColumnsMeasured", heights.size());
            out.addProperty("groundColumnsUnmeasured", count - heights.size());
            out.addProperty("measuredAdjacentPairs", pairs);
            out.addProperty("unmeasuredAdjacentPairs", possiblePairs - pairs);
            out.addProperty("maxAbsoluteRise", maxDelta);
            out.add("slopeSamples", slopes);
            if (reference) {
                out.addProperty("referenceY", referenceY);
                out.addProperty("cutCells", cut);
                out.addProperty("fillCells", fill);
            }

            out.addProperty("columnsTruncated", detail ? count > shown : unknown > shown);
            out.addProperty("definition",
                    ColumnProfile.DEFINITION
                            + " Cut and fill count vertical height differences, not material volumes.");
        }

        return out;
    }

    private static long key(int x, int z) {
        return ((long) x << 32) ^ (z & 0xffffffffL);
    }

    private static void addHeight(JsonObject out, String name, Integer y, boolean unknown) {
        if (unknown) {
            out.addProperty(name, "?");
        } else if (y == null) {
            out.add(name, null);
        } else {
            out.addProperty(name, y);
        }
    }

    private static JsonObject components(BlockBox box, String mode, Function<BlockPos, BlockState> read,
            JsonObject options, boolean detail) {
        int sx = box.max().getX() - box.min().getX() + 1;
        int sy = box.max().getY() - box.min().getY() + 1;
        int sz = box.max().getZ() - box.min().getZ() + 1;
        int n = sx * sy * sz;
        byte[] cells = new byte[n];
        int unknown = 0;

        for (int i = 0; i < n; i++) {
            var state = read.apply(position(box, i, sx, sy));
            cells[i] = state == null ? (byte) 0 : state.isAir() ? (byte) 1 : (byte) 2;
            if (state == null) {
                unknown++;
            }
        }

        var out = base(mode);
        out.addProperty("unknownCells", unknown);
        out.addProperty("definition",
                "Six-neighbor air cells within bounds; outside is unmeasured. Non-air, including water, blocks" +
                        " connectivity.");
        if (mode.equals("connectivity")) {
            BlockPos start = Values.point(options, "start");
            BlockPos end = Values.point(options, "end");
            if (!inside(box, start) || !inside(box, end)) {
                throw new IllegalArgumentException("start and end must be inside bounds");
            }

            int a = index(box, start, sx, sy);
            int b = index(box, end, sx, sy);
            int[] path = search(cells, a, b, sx, sy, sz, false);
            String status = path != null
                    ? "connected"
                    : search(cells, a, b, sx, sy, sz, true) != null ? "unknown" : "disconnected";
            out.addProperty("status", status);
            out.addProperty("pathLength", path == null ? -1 : path.length - 1);
            if (path != null && detail) {
                var points = new JsonArray();

                for (int i = 0; i < Math.min(path.length, 1024); i++) {
                    points.add(Values.point(position(box, path[i], sx, sy)));
                }
                out.add("path", points);
                out.addProperty("pathTruncated", path.length > 1024);
            }

            return out;
        }
        boolean[] seen = new boolean[n];
        var examples = new JsonArray();
        int enclosed = 0;
        int open = 0;
        int uncertain = 0;
        int total = 0;

        for (int i = 0; i < n; i++) {
            if (cells[i] != 1 || seen[i]) {
                continue;
            }
            total++;
            var queue = new ArrayDeque<Integer>();
            queue.add(i);
            seen[i] = true;
            int count = 0;
            boolean boundary = false;
            boolean missing = false;

            while (!queue.isEmpty()) {
                int p = queue.remove();
                count++;
                int x = p % sx;
                int y = (p / sx) % sy;
                int z = p / (sx * sy);
                if (x == 0 || y == 0 || z == 0 || x == sx - 1 || y == sy - 1 || z == sz - 1) {
                    boundary = true;
                }

                for (int[] d : NEIGHBORS) {
                    int nx = x + d[0];
                    int ny = y + d[1];
                    int nz = z + d[2];
                    if (nx < 0 || ny < 0 || nz < 0 || nx >= sx || ny >= sy || nz >= sz) {
                        continue;
                    }

                    int q = (nz * sy + ny) * sx + nx;
                    if (cells[q] == 0) {
                        missing = true;
                    }
                    if (cells[q] == 1 && !seen[q]) {
                        seen[q] = true;
                        queue.add(q);
                    }
                }
            }

            String status = boundary ? "touches_boundary" : missing ? "unknown" : "enclosed";
            if (boundary) {
                open++;
            } else if (missing) {
                uncertain++;
            } else {
                enclosed++;
            }

            if (examples.size() < (detail ? 1024 : LIMIT)) {
                var c = new JsonObject();
                c.add("sample", Values.point(position(box, i, sx, sy)));
                c.addProperty("cells", count);
                c.addProperty("status", status);
                examples.add(c);
            }
        }

        out.addProperty("components", total);
        out.addProperty("enclosed", enclosed);
        out.addProperty("touchingBoundary", open);
        out.addProperty("unknownComponents", uncertain);
        out.add("samples", examples);
        out.addProperty("samplesTruncated", total > examples.size());
        return out;
    }

    private static int[] search(byte[] cells, int start, int end, int sx, int sy, int sz, boolean allowUnknown) {
        if (cells[start] == 2 || cells[end] == 2 || (!allowUnknown && (cells[start] == 0 || cells[end] == 0))) {
            return null;
        }
        int[] parent = new int[cells.length];
        Arrays.fill(parent, -1);
        parent[start] = start;
        var queue = new ArrayDeque<Integer>();
        queue.add(start);

        while (!queue.isEmpty() && parent[end] == -1) {
            int p = queue.remove();
            int x = p % sx;
            int y = (p / sx) % sy;
            int z = p / (sx * sy);
            for (int[] d : NEIGHBORS) {
                int nx = x + d[0];
                int ny = y + d[1];
                int nz = z + d[2];
                if (nx < 0 || ny < 0 || nz < 0 || nx >= sx || ny >= sy || nz >= sz) {
                    continue;
                }

                int q = (nz * sy + ny) * sx + nx;
                if (parent[q] == -1 && cells[q] != 2 && (allowUnknown || cells[q] == 1)) {
                    parent[q] = p;
                    queue.add(q);
                }
            }
        }

        if (parent[end] == -1) {
            return null;
        }
        List<Integer> reverse = new ArrayList<>();
        for (int p = end;; p = parent[p]) {
            reverse.add(p);
            if (p == start) {
                break;
            }
        }

        int[] result = new int[reverse.size()];
        for (int i = 0; i < result.length; i++) {
            result[i] = reverse.get(result.length - 1 - i);
        }
        return result;
    }

    private static int index(BlockBox box, BlockPos p, int sx, int sy) {
        return ((p.getZ() - box.min().getZ()) * sy + p.getY() - box.min().getY()) * sx + p.getX() - box.min().getX();
    }

    private static BlockPos position(BlockBox box, int i, int sx, int sy) {
        return new BlockPos(box.min().getX() + i % sx, box.min().getY() + (i / sx) % sy,
                box.min().getZ() + i / (sx * sy));
    }

    private static boolean inside(BlockBox box, BlockPos p) {
        return p.getX() >= box.min().getX() && p.getX() <= box.max().getX()
                && p.getY() >= box.min().getY() && p.getY() <= box.max().getY()
                && p.getZ() >= box.min().getZ() && p.getZ() <= box.max().getZ();
    }

    private static JsonObject base(String mode) {
        var result = new JsonObject();
        result.addProperty("ok", true);
        result.addProperty("mode", mode);
        return result;
    }
}
