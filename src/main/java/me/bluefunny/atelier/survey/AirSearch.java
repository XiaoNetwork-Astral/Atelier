package me.bluefunny.atelier.survey;

import java.util.ArrayDeque;
import java.util.function.Function;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;

import me.bluefunny.atelier.protocol.Values;

/** A single flood fill across all read windows. Only the outside of the complete box is a boundary. */
final class AirSearch {
    private static final int[][] NEIGHBORS = {{1, 0, 0}, {-1, 0, 0}, {0, 1, 0}, {0, -1, 0}, {0, 0, 1}, {0, 0, -1}};
    private static final int AIR = 1;
    private static final int SOLID = 2;
    private static final int VISITED = 3;
    private static final int BACK = 4;
    private static final int START = 10;
    private static final int PAGE = 8192;
    private final BlockBox box;
    private final int sx;
    private final int sy;
    private final int sz;
    private final int cells;
    private final byte[][] pages;
    private final boolean detail;
    private final boolean connectivity;
    private final JsonObject result = new JsonObject();
    private final JsonArray samples = new JsonArray();
    private final ArrayDeque<BlockPos> path = new ArrayDeque<>();
    private final ArrayDeque<int[]> queue = new ArrayDeque<>();
    private int head;
    private int tail;
    private int unknown;
    private int cursor;
    private int component = -1;
    private int count;
    private boolean boundary;
    private boolean missing;
    private int open;
    private int enclosed;
    private int uncertain;
    private int start;
    private int end;
    private boolean allowUnknown;
    private boolean searching;
    private int trace = -1;
    private boolean finished;

    AirSearch(BlockBox box, String mode, JsonObject options, boolean detail) {
        this.box = box;
        this.detail = detail;
        connectivity = mode.equals("connectivity");
        sx = box.sizeX();
        sy = box.sizeY();
        sz = box.sizeZ();
        // Global reachability needs at least the material and visitation state across every seam.
        if (new WorldSurvey.Dimensions(box).exceeds(2 * ExactSurvey.SNAPSHOT_BYTES)) {
            throw new IllegalArgumentException("This search needs more than 32 MiB of live cell state. "
                    + "Independent searches could miss routes and cavities crossing a window boundary.");
        }

        cells = sx * sy * sz;
        pages = new byte[(cells + PAGE - 1) / PAGE][];
        result.addProperty("ok", true);
        result.addProperty("mode", mode);
        result.addProperty("definition",
                "Six-neighbor air cells within bounds; outside is unmeasured. Non-air, including water, blocks" +
                        " connectivity.");
        if (connectivity) {
            var from = Values.point(options, "start");
            var to = Values.point(options, "end");
            if (!box.contains(from) || !box.contains(to)) {
                throw new IllegalArgumentException("start and end must be inside bounds");
            }
            start = index(from);
            end = index(to);
        }
    }

    void add(BlockBox part, Function<BlockPos, BlockState> read) {
        for (var p : part) {
            var state = read.apply(p);
            if (state == null) {
                unknown++;
            } else {
                set(index(p), state.isAir() ? AIR : SOLID);
            }
        }
    }

    private int index(BlockPos p) {
        return ((p.getZ() - box.min().getZ()) * sy + p.getY() - box.min().getY()) * sx
                + p.getX() - box.min().getX();
    }

    private BlockPos position(int cell) {
        return box.min().offset(cell % sx, cell / sx % sy, cell / (sx * sy));
    }

    private int get(int cell) {
        var page = pages[cell / PAGE];
        return page == null ? 0 : page[cell % PAGE / 2] >>> (cell % 2 * 4) & 15;
    }

    private void set(int cell, int value) {
        int id = cell / PAGE;
        if (pages[id] == null) {
            pages[id] = new byte[PAGE / 2];
        }

        int index = cell % PAGE / 2;
        int shift = cell % 2 * 4;
        pages[id][index] = (byte) (pages[id][index] & ~(15 << shift) | value << shift);
    }

    private void enqueue(int cell) {
        if (tail % PAGE == 0) {
            if (queue.size() >= ExactSurvey.SNAPSHOT_BYTES / (Integer.BYTES * PAGE)) {
                throw new IllegalArgumentException("The live search frontier exceeds 32 MiB. "
                        + "Dropping pending neighbors would change connectivity.");
            }
            queue.add(new int[PAGE]);
        }
        queue.getLast()[tail++ % PAGE] = cell;
    }

    private int dequeue() {
        int cell = queue.getFirst()[head++ % PAGE];
        if (head % PAGE == 0) {
            queue.remove();
        }
        return cell;
    }

    boolean advance() {
        long deadline = System.nanoTime() + 500_000L;
        for (int i = 0; i < 4096 && !finished; i++) {
            if (connectivity) {
                search();
            } else {
                component();
            }
            if ((i & 63) == 63 && System.nanoTime() >= deadline) {
                break;
            }
        }
        return !finished;
    }

    private void component() {
        if (head != tail) {
            int cell = dequeue();
            int x = cell % sx;
            int y = cell / sx % sy;
            int z = cell / (sx * sy);
            count++;
            boundary |= x == 0 || y == 0 || z == 0 || x == sx - 1 || y == sy - 1 || z == sz - 1;
            visit(x, y, z);
            return;
        }
        if (component >= 0) {
            if (boundary) {
                open++;
            } else if (missing) {
                uncertain++;
            } else {
                enclosed++;
            }
            if (samples.size() < (detail ? 1024 : 32)) {
                var sample = new JsonObject();
                sample.add("sample", Values.point(position(component)));
                sample.addProperty("cells", count);
                sample.addProperty("status", boundary ? "touches_boundary" : missing ? "unknown" : "enclosed");
                samples.add(sample);
            }
            component = -1;
        }
        if (cursor == cells) {
            int total = enclosed + open + uncertain;
            result.addProperty("components", total);
            result.addProperty("enclosed", enclosed);
            result.addProperty("touchingBoundary", open);
            result.addProperty("unknownComponents", uncertain);
            result.add("samples", samples);
            result.addProperty("samplesTruncated", total > samples.size());
            finished = true;
        } else if (get(cursor++) == AIR) {
            component = cursor - 1;
            boundary = false;
            missing = false;
            count = 0;
            set(component, VISITED);
            enqueue(component);
        }
    }

    private void visit(int x, int y, int z) {
        for (int i = 0; i < NEIGHBORS.length; i++) {
            int[] delta = NEIGHBORS[i];
            int nx = x + delta[0];
            int ny = y + delta[1];
            int nz = z + delta[2];
            if (nx < 0 || ny < 0 || nz < 0 || nx >= sx || ny >= sy || nz >= sz) {
                continue;
            }
            int next = (nz * sy + ny) * sx + nx;
            int type = get(next);
            missing |= type == 0;
            if (allowUnknown ? type != SOLID && type != VISITED : type == AIR) {
                set(next, connectivity && !allowUnknown ? BACK + i : VISITED);
                enqueue(next);
            }
        }
    }

    private void search() {
        if (trace >= 0) {
            if (detail) {
                if (path.size() == 1024) {
                    path.removeLast();
                }
                path.addFirst(position(trace));
            }
            if (trace == start) {
                result.addProperty("status", "connected");
                result.addProperty("pathLength", count);
                if (detail) {
                    path.forEach(pos -> samples.add(Values.point(pos)));
                    result.add("path", samples);
                    result.addProperty("pathTruncated", count >= 1024);
                }
                finished = true;
                return;
            }
            int[] delta = NEIGHBORS[get(trace) - BACK];
            trace -= (delta[2] * sy + delta[1]) * sx + delta[0];
            count++;
            return;
        }

        if (!searching) {
            if (get(start) == SOLID || get(end) == SOLID) {
                disconnected();
                return;
            }
            allowUnknown = get(start) == 0 || get(end) == 0;
            set(start, allowUnknown ? VISITED : START);
            enqueue(start);
            searching = true;
        }
        if (allowUnknown ? get(end) == VISITED : get(end) >= BACK) {
            if (allowUnknown) {
                result.addProperty("status", "unknown");
                result.addProperty("pathLength", -1);
                finished = true;
            } else {
                trace = end;
            }
            return;
        }

        if (head == tail) {
            if (allowUnknown || unknown == 0) {
                disconnected();
                return;
            }
            // The second search may pass through unknown cells. It never returns a path as verified.
            allowUnknown = true;
            set(start, VISITED);
            enqueue(start);
        }
        int cell = dequeue();
        visit(cell % sx, cell / sx % sy, cell / (sx * sy));
    }

    private void disconnected() {
        result.addProperty("status", "disconnected");
        result.addProperty("pathLength", -1);
        finished = true;
    }

    JsonObject result() {
        if (!finished) {
            throw new IllegalStateException("Incomplete reachability search");
        }
        result.addProperty("unknownCells", unknown);
        return result;
    }
}
