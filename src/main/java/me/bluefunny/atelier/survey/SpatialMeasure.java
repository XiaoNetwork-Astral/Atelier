package me.bluefunny.atelier.survey;

import java.util.Arrays;
import java.util.HashMap;
import java.util.TreeMap;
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
        var scan = new Columns(box, options, detail, terrain);
        scan.add(box, read, observed);
        return scan.result();
    }

    /** Stream complete columns in Z, X order. Only the preceding row is needed for cross-page slopes. */
    static final class Columns {
        private static final int MISSING = Integer.MIN_VALUE;
        private final BlockBox box;
        private final boolean detail;
        private final boolean terrain;
        private final int required;
        private final long offset;
        private final boolean reference;
        private final int referenceY;
        private final JsonArray columns = new JsonArray();
        private final HashMap<Integer, int[]> row = new HashMap<>();
        private final TreeMap<Long, JsonObject> samples = new TreeMap<>();
        private long count;
        private long unknown;
        private long failed;
        private long cut;
        private long fill;
        private long groundCount;
        private long unknownGroundCount;
        private long pairs;
        private long rises;
        private int columnChars;
        private boolean columnsFull;
        private int maxDelta;
        private int west = MISSING;

        Columns(BlockBox box, JsonObject options, boolean detail, boolean terrain) {
            this.box = box;
            this.detail = detail;
            this.terrain = terrain;
            required = Values.integer(options, "requiredHeight", box.sizeY(), 1, box.sizeY());
            offset = detail ? Values.whole(options, "offset", 0) : 0;
            if (offset >= (long) box.sizeX() * box.sizeZ()) {
                throw new IllegalArgumentException("Column offset must identify a column within the requested bounds");
            }
            reference = options.has("referenceY");
            referenceY = reference ? Values.integer(options, "referenceY", 0, Integer.MIN_VALUE, Integer.MAX_VALUE) : 0;
        }

        void add(BlockBox page, Function<BlockPos, BlockState> read, Consumer<BlockPos> observed) {
            for (long z = page.min().getZ(); z <= page.max().getZ(); z++) {
                for (long x = page.min().getX(); x <= page.max().getX(); x++) {
                    column((int) x, (int) z, read, observed);
                }
            }
        }

        private void column(int x, int z, Function<BlockPos, BlockState> read, Consumer<BlockPos> observed) {
            count++;
            if (terrain) {
                terrainColumn(x, z, read, observed);
            } else {
                corridorColumn(x, z, read);
            }
        }

        private void corridorColumn(int x, int z, Function<BlockPos, BlockState> read) {
            int clear = 0;
            BlockState blocker = null;
            int blockerY = 0;
            boolean uncertain = false;
            for (long y = box.min().getY(); y <= box.max().getY(); y++) {
                var state = read.apply(new BlockPos(x, (int) y, z));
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

            // Unknown above the required height cannot invalidate that requirement.
            boolean pass = clear >= required;
            if (!pass) {
                if (uncertain) {
                    unknown++;
                } else {
                    failed++;
                }
            }

            if (showColumn(!pass)) {
                var col = columnPosition(x, z);
                col.addProperty("clearHeight", clear);
                col.addProperty("heightIsLowerBound", uncertain || blocker == null);
                if (blocker != null) {
                    col.add("blocker", Values.point(new BlockPos(x, blockerY, z)));
                    col.addProperty("state", BlockStateParser.serialize(blocker));
                }
                col.addProperty("status", pass ? "pass" : uncertain ? "unknown" : "fail");
                appendColumn(col);
            }
        }

        private void terrainColumn(int x, int z, Function<BlockPos, BlockState> read, Consumer<BlockPos> observed) {
            var profile = new ColumnProfile();
            for (long y = box.max().getY(); y >= box.min().getY(); y--) {
                var pos = new BlockPos(x, (int) y, z);
                var state = read.apply(pos);
                if (state != null && observed != null && profile.visible()) {
                    observed.accept(pos);
                }

                profile.visit((int) y, state);
            }
            Integer ground = profile.ground;
            boolean unknownGround = profile.unknown(ground);
            boolean unknownWater = profile.unknown(profile.water);
            boolean unknownCanopy = profile.unknown(profile.canopy);
            boolean uncertain = unknownGround || unknownWater || unknownCanopy;
            if (uncertain) {
                unknown++;
            }

            slope(x, z, ground);
            if (unknownGround) {
                unknownGroundCount++;
            }
            if (ground != null) {
                groundCount++;
                if (reference) {
                    long delta = (long) ground - referenceY;
                    if (delta > 0) {
                        cut += delta;
                    } else {
                        fill -= delta;
                    }
                }
            }

            if (showColumn(uncertain)) {
                var col = columnPosition(x, z);
                addHeight(col, "topY", profile.top, profile.unknown(profile.top));
                addHeight(col, "canopyY", profile.canopy, unknownCanopy);
                addHeight(col, "waterY", profile.water, unknownWater);
                addHeight(col, "groundY", ground, unknownGround);
                appendColumn(col);
            }
        }

        private boolean showColumn(boolean issue) {
            return !columnsFull && (detail ? count > offset : issue && columns.size() < LIMIT);
        }

        private static JsonObject columnPosition(int x, int z) {
            var col = new JsonObject();
            col.addProperty("x", x);
            col.addProperty("z", z);
            return col;
        }

        private void appendColumn(JsonObject col) {
            int chars = col.toString().length() + (columns.isEmpty() ? 0 : 1);
            if (columns.isEmpty() || chars <= Survey.MAX_RESPONSE_CHARS - columnChars) {
                columns.add(col);
                columnChars += chars;
            } else {
                columnsFull = true;
            }
        }

        private void slope(int x, int z, Integer ground) {
            int value = ground == null ? MISSING : ground;
            if (x == box.min().getX()) {
                west = MISSING;
            }
            if (west != MISSING && value != MISSING) {
                compare(x - 1, z, west, x, z, value);
            }
            west = value;
            if (box.sizeZ() == 1) {
                return;
            }

            int[] heights = row.computeIfAbsent(x >> 12, key -> {
                var segment = new int[4096];
                Arrays.fill(segment, MISSING);
                return segment;
            });
            int north = heights[x & 4095];
            if (north != MISSING && value != MISSING) {
                compare(x, z - 1, north, x, z, value);
            }
            heights[x & 4095] = value;
        }

        private void compare(int x, int z, int a, int nx, int nz, int b) {
            int delta = b - a;
            pairs++;
            maxDelta = Math.max(maxDelta, Math.abs(delta));
            if (delta == 0) {
                return;
            }
            rises++;
            // Sort by starting column in Z, X order, with east before south at each start.
            long order = (((long) z - box.min().getZ()) * box.sizeX() + x - box.min().getX()) * 2
                    + (x == nx ? 1 : 0);
            if (samples.size() == LIMIT && samples.lastKey() < order) {
                return;
            }

            var edge = new JsonObject();
            edge.add("from", Values.point(new BlockPos(x, a, z)));
            edge.add("to", Values.point(new BlockPos(nx, b, nz)));
            edge.addProperty("rise", delta);
            samples.put(order, edge);
            if (samples.size() > LIMIT) {
                samples.pollLastEntry();
            }
        }

        JsonObject result() {
            var out = base(terrain ? "terrain" : "corridor");
            out.addProperty("columnsMeasured", count);
            out.addProperty("unknownColumns", unknown);
            out.addProperty("step", 1);
            out.addProperty("samplingRate", 1.0);
            out.addProperty("detail", detail);
            out.add("columns", columns);
            out.addProperty("columnsTruncated",
                    (detail ? count : terrain ? unknown : failed + unknown) > columns.size());
            if (detail) {
                out.addProperty("columnOffset", offset);
                Survey.columnPage(out);
            }
            if (!terrain) {
                out.addProperty("requiredHeight", required);
                out.addProperty("failedColumns", failed);
                out.addProperty("allPass", failed == 0 && unknown == 0);
                out.addProperty("definition",
                        "Air cells upward from min.y; non-air blocks obstruct. All coordinates are block cells.");
            } else {
                var slopes = new JsonArray();
                samples.values().forEach(slopes::add);
                long possiblePairs = ((long) box.max().getX() - box.min().getX())
                        * ((long) box.max().getZ() - box.min().getZ() + 1)
                        + ((long) box.max().getZ() - box.min().getZ())
                                * ((long) box.max().getX() - box.min().getX() + 1);
                out.addProperty("groundColumnsMeasured", groundCount);
                out.addProperty("groundColumnsUnmeasured", count - groundCount);
                out.addProperty("unknownGroundColumns", unknownGroundCount);
                out.addProperty("noGroundColumns", count - groundCount - unknownGroundCount);
                out.addProperty("measuredAdjacentPairs", pairs);
                out.addProperty("unmeasuredAdjacentPairs", possiblePairs - pairs);
                out.addProperty("nonflatAdjacentPairs", rises);
                out.addProperty("maxAbsoluteRise", maxDelta);
                out.add("slopeSamples", slopes);
                out.addProperty("slopeSamplesTruncated", rises > slopes.size());
                if (reference) {
                    out.addProperty("referenceY", referenceY);
                    out.addProperty("cutCells", cut);
                    out.addProperty("fillCells", fill);
                }

                out.addProperty("definition",
                        ColumnProfile.DEFINITION
                                + " Cut and fill count vertical height differences, not material volumes.");
            }

            return out;
        }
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
        var scan = new AirSearch(box, mode, options, detail);
        scan.add(box, read);
        while (scan.advance()) {
            // The immediate caller has already checked the direct read budget.
        }
        return scan.result();
    }

    private static JsonObject base(String mode) {
        var result = new JsonObject();
        result.addProperty("ok", true);
        result.addProperty("mode", mode);
        return result;
    }
}
