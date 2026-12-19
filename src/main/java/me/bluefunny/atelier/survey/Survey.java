package me.bluefunny.atelier.survey;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.function.Consumer;
import java.util.function.Function;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;

import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import me.bluefunny.atelier.protocol.Values;

public final class Survey {
    static final int MAX_VOLUME = 32_768;
    static final int MAX_STEP = 256;
    private static final int MAX_HEIGHTMAP_COLUMNS = 1_024;
    private static final int MAX_OVERVIEW_COLUMNS = 256;
    private static final int MAX_SECTION_RUNS = 512;
    private static final int MAX_EXAMPLES = 32;
    private static final int RARE_MATERIAL_MAX_COUNT = 4;
    private static final int MAX_RARE_MATERIALS = 8;
    private static final int MAX_RARE_POSITIONS = 2;
    private static final int MAX_RESPONSE_CHARS = 48_000;

    record Sampling(int step, List<Integer> xs, List<Integer> zs, List<Integer> chunkXs, List<Integer> chunkZs) {
        long columns() {
            return (long) xs.size() * zs.size();
        }
    }

    private Survey() {
    }

    /**
     * Measures a bounded block region without modifying the world. A null state returned by {@code read} is unknown.
     * Summary and heightmap can sample columns using {@code step}; other modes read exact cells.
     */
    public static JsonObject measure(
            BlockBox bounds,
            String mode,
            int step,
            Function<BlockPos, BlockState> read) {
        return measure(bounds, mode, step, read, new JsonObject());
    }

    public static JsonObject measure(BlockBox bounds, String mode, int step,
            Function<BlockPos, BlockState> read, JsonObject options) {
        if (bounds == null || mode == null || read == null) {
            return error("invalid_request", "Bounds, mode, and reader are required.");
        }
        var size = new WorldSurvey.Dimensions(bounds);
        var sampling = sampling(bounds, size, mode, step);
        var sizeError = checkSize(bounds, size, mode, step, sampling);
        if (sizeError != null) {
            return sizeError;
        }
        return measure(bounds, size, mode, sampling, read, options, null);
    }

    static JsonObject measure(BlockBox bounds, WorldSurvey.Dimensions size, String mode, Sampling sampling,
            Function<BlockPos, BlockState> read, JsonObject options, Consumer<BlockPos> observed) {
        long volume = size.x() * size.y() * size.z();

        var known = observing(read, observed);
        JsonObject result = switch (mode) {
            case "map" -> SurveyMap.flat(size)
                    ? SurveyMap.slice(bounds, known)
                    : SurveyMap.terrain(bounds, heightmap(bounds, read, sampling, volume, observed, true),
                            Values.integer(options, "interval", 2, 1, 1024));
            case "summary" -> summarize(bounds, known, sampling, volume);
            case "heightmap" -> heightmap(bounds, read, sampling, volume, observed,
                    Values.flag(options, "detail", false));
            case "section" -> section(bounds, known, volume);
            case "clearance" -> clearance(bounds, known, volume);
            case "corridor", "connectivity", "cavities" -> SpatialMeasure.measure(bounds, mode, known, options, null);
            case "terrain" -> SpatialMeasure.measure(bounds, mode, read, options, observed);
            case "walk" -> Walkability.measure(bounds, known, options);
            default -> error("invalid_mode",
                    "Mode must be summary, map, heightmap, section, clearance, corridor, terrain, connectivity, cavities,"
                            +
                            " or walk.");
        };
        result.add("bounds", boundsJson(bounds.min(), bounds.max()));
        if (sampling != null) {
            addCoverage(result, size, sampling);
        }
        if (result.toString().length() > MAX_RESPONSE_CHARS) {
            if (result.remove("rareMaterials") != null && result.toString().length() <= MAX_RESPONSE_CHARS) {
                return result;
            }
            JsonObject tooLarge = error("response_limit", "Result exceeds the response limit; split the bounds.");
            tooLarge.addProperty("requestedVolume", volume);
            tooLarge.addProperty("maximumResponseCharacters", MAX_RESPONSE_CHARS);
            tooLarge.add("bounds", boundsJson(bounds.min(), bounds.max()));
            return tooLarge;
        }
        return result;
    }

    static Sampling sampling(BlockBox bounds, WorldSurvey.Dimensions size, String mode, int step) {
        if (mode.equals("map") && SurveyMap.flat(size) || !overviewMode(mode) || step < 1 || step > MAX_STEP
                || size.x() < 1 || size.y() < 1 || size.z() < 1) {
            return null;
        }
        long openColumns = MAX_VOLUME / size.y();
        long requestedLimit = !mode.equals("summary") ? Math.min(openColumns, MAX_HEIGHTMAP_COLUMNS) : openColumns;
        var requested = fitSampling(bounds, size, step, requestedLimit);
        if (requested != null
                && (!mode.equals("map") || Math.max(requested.xs().size(), requested.zs().size()) <= 256)) {
            return requested;
        }
        long overviewLimit = Math.min(openColumns, MAX_OVERVIEW_COLUMNS);
        for (int coarser = step + 1; coarser <= MAX_STEP; coarser++) {
            var sampling = fitSampling(bounds, size, coarser, overviewLimit);
            if (sampling != null) {
                return sampling;
            }
        }
        return null;
    }

    private static Sampling fitSampling(BlockBox bounds, WorldSurvey.Dimensions size, int step, long columnLimit) {
        if (samplesOnAxis(size.x(), step) > columnLimit / samplesOnAxis(size.z(), step)) {
            return null;
        }
        var xs = sampleAxis(bounds.min().getX(), bounds.max().getX(), step);
        var zs = sampleAxis(bounds.min().getZ(), bounds.max().getZ(), step);
        var chunkXs = chunkAxis(xs);
        var chunkZs = chunkAxis(zs);
        if ((long) chunkXs.size() * chunkZs.size() > WorldSurvey.MAX_CHUNKS) {
            return null;
        }
        return new Sampling(step, xs, zs, chunkXs, chunkZs);
    }

    private static List<Integer> chunkAxis(List<Integer> axis) {
        var chunks = new ArrayList<Integer>();
        for (int coordinate : axis) {
            int chunk = coordinate >> 4;
            if (chunks.isEmpty() || chunks.getLast() != chunk) {
                chunks.add(chunk);
            }
        }
        return chunks;
    }

    private static boolean overviewMode(String mode) {
        return mode.equals("summary") || mode.equals("heightmap") || mode.equals("map");
    }

    static JsonObject checkSize(BlockBox bounds, WorldSurvey.Dimensions size, String mode, int step,
            Sampling sampling) {
        if (step < 1 || step > MAX_STEP) {
            return error("invalid_step", "Step must be between 1 and " + MAX_STEP + ".");
        }
        if (size.x() < 1 || size.y() < 1 || size.z() < 1) {
            return error("invalid_bounds", "Bounds must have ordered minimum and maximum coordinates.");
        }
        JsonObject result;
        boolean slice = mode.equals("map") && SurveyMap.flat(size);
        if (slice && (size.exceeds(4096) || size.x() > 256 || size.y() > 256 || size.z() > 256))
            return error("map_limit", "Split the slice into at most 4096 cells and 256 per axis.");
        if (overviewMode(mode) && !slice) {
            if (sampling != null) {
                return null;
            }
            result = error("sample_limit", "Split from/to into smaller regions. Overview sampling includes both ends"
                    + " and needs full columns within " + MAX_VOLUME + " blocks and " + WorldSurvey.MAX_CHUNKS
                    + " chunks.");
            result.addProperty("maximumVolume", MAX_VOLUME);
            result.addProperty("maximumChunks", WorldSurvey.MAX_CHUNKS);
        } else if (size.exceeds(MAX_VOLUME)) {
            result = error("volume_limit", "Narrow from/to or divide the region into groups of at most "
                    + MAX_VOLUME + " blocks.");
            result.addProperty("maximumVolume", MAX_VOLUME);
        } else if (WorldSurvey.exceedsChunkLimit(bounds)) {
            result = error("chunk_limit", "Split the requested region into parts covering at most "
                    + WorldSurvey.MAX_CHUNKS + " chunks.");
            result.addProperty("maximumChunks", WorldSurvey.MAX_CHUNKS);
        } else {
            return null;
        }
        var dimensions = new JsonArray(3);
        dimensions.add(size.x());
        dimensions.add(size.y());
        dimensions.add(size.z());
        result.add("requestedSize", dimensions);
        result.addProperty("requestedVolume", BigInteger.valueOf(size.x()).multiply(BigInteger.valueOf(size.y()))
                .multiply(BigInteger.valueOf(size.z())));
        result.add("bounds", boundsJson(bounds.min(), bounds.max()));
        boolean suggestFirstPart = switch (mode) {
            case "summary", "section", "clearance", "match", "heightmap" -> true;
            case "terrain", "corridor" -> size.y() <= MAX_VOLUME;
            default -> false;
        };
        if (suggestFirstPart) {
            result.add("suggestedFirstPart",
                    Values.box(firstPart(bounds.min(), size, MAX_VOLUME, mode, step)));
        }
        return result;
    }

    private static BlockBox firstPart(BlockPos from, WorldSurvey.Dimensions size, int limit, String mode, int step) {
        int offsetX = Math.floorMod(from.getX(), 16);
        int offsetZ = Math.floorMod(from.getZ(), 16);
        long columns = switch (mode) {
            case "summary", "heightmap" -> limit / Math.min(size.y(), limit);
            case "terrain", "corridor" -> limit / size.y();
            default -> limit;
        };
        long x = Math.min(size.x(), Math.min(columns, 16L * WorldSurvey.MAX_CHUNKS - offsetX));
        long chunksX = Math.ceilDiv(x + offsetX, 16);
        long z = Math.min(size.z(), Math.min(columns / x, 16L * (WorldSurvey.MAX_CHUNKS / chunksX) - offsetZ));
        if (mode.equals("heightmap")) {
            long maxSamplesZ = MAX_HEIGHTMAP_COLUMNS / samplesOnAxis(x, step);
            z = Math.min(z, (maxSamplesZ - 1) * step + 1);
        }
        long y = Math.min(size.y(), limit / x / z);
        return BlockBox.of(from, new BlockPos((int) (from.getX() + x - 1), (int) (from.getY() + y - 1),
                (int) (from.getZ() + z - 1)));
    }

    private static long samplesOnAxis(long size, int step) {
        return Math.ceilDiv(size - 1, step) + 1;
    }

    static Function<BlockPos, BlockState> observing(Function<BlockPos, BlockState> read, Consumer<BlockPos> observed) {
        if (observed == null) {
            return read;
        }
        return pos -> {
            var state = read.apply(pos);
            if (state != null) {
                observed.accept(pos);
            }
            return state;
        };
    }

    private static JsonObject summarize(BlockBox bounds, Function<BlockPos, BlockState> read, Sampling sampling,
            long volume) {
        BlockPos min = bounds.min();
        BlockPos max = bounds.max();
        Map<String, Long> histogram = new TreeMap<>();
        Map<String, List<BlockPos>> rarePositions = new HashMap<>();
        JsonArray missingSamples = new JsonArray();
        long known = 0;
        long unknown = 0;
        long missingColumns = 0;
        long groundColumns = 0;
        long waterColumns = 0;
        int minGroundY = Integer.MAX_VALUE;
        int maxGroundY = Integer.MIN_VALUE;
        int minWaterY = Integer.MAX_VALUE;
        int maxWaterY = Integer.MIN_VALUE;

        for (int z : sampling.zs()) {
            for (int x : sampling.xs()) {
                boolean columnUnknown = false;
                boolean unknownAbove = false;
                boolean foundGround = false;
                boolean foundWater = false;
                int groundY = 0;
                int waterY = 0;
                boolean groundUncertain = false;
                boolean waterUncertain = false;

                for (long y = max.getY(); y >= min.getY(); y--) {
                    var pos = new BlockPos(x, (int) y, z);
                    BlockState state = read.apply(pos);
                    if (state == null) {
                        unknown++;
                        columnUnknown = true;
                        unknownAbove = true;
                        continue;
                    }
                    known++;
                    String blockId = BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
                    long count = histogram.merge(blockId, 1L, Long::sum);

                    if (state.isAir()) {
                        continue;
                    }
                    if (count <= MAX_RARE_POSITIONS) {
                        rarePositions.computeIfAbsent(blockId, key -> new ArrayList<>(MAX_RARE_POSITIONS)).add(pos);
                    } else if (count == RARE_MATERIAL_MAX_COUNT + 1) {
                        rarePositions.remove(blockId);
                    }
                    if (state.is(Blocks.WATER) && !foundWater) {
                        foundWater = true;
                        waterY = (int) y;
                        waterUncertain = unknownAbove;
                    }
                    if (!state.is(Blocks.WATER) && !foundGround) {
                        foundGround = true;
                        groundY = (int) y;
                        groundUncertain = unknownAbove;
                    }
                }

                if (columnUnknown) {
                    missingColumns++;
                    if (missingSamples.size() < MAX_EXAMPLES) {
                        JsonObject sample = new JsonObject();
                        sample.addProperty("x", x);
                        sample.addProperty("z", z);
                        missingSamples.add(sample);
                    }
                }
                if (foundGround && !groundUncertain) {
                    groundColumns++;
                    minGroundY = Math.min(minGroundY, groundY);
                    maxGroundY = Math.max(maxGroundY, groundY);
                }
                if (foundWater && !waterUncertain) {
                    waterColumns++;
                    minWaterY = Math.min(minWaterY, waterY);
                    maxWaterY = Math.max(maxWaterY, waterY);
                }
            }
        }

        JsonObject result = new JsonObject();
        result.addProperty("ok", true);
        result.addProperty("mode", "summary");
        addVolume(result, volume, known, unknown);
        JsonObject counts = new JsonObject();
        for (Map.Entry<String, Long> entry : histogram.entrySet()) {
            counts.addProperty(entry.getKey(), entry.getValue());
        }
        result.add("materialHistogram", counts);
        if (unknown == 0 && !rarePositions.isEmpty()) {
            result.add("rareMaterials", rareMaterials(histogram, rarePositions));
        }
        JsonObject ground = new JsonObject();
        ground.addProperty("measuredColumns", groundColumns);
        addRange(ground, minGroundY, maxGroundY, groundColumns);
        JsonObject water = new JsonObject();
        water.addProperty("measuredColumns", waterColumns);
        addRange(water, minWaterY, maxWaterY, waterColumns);
        JsonObject terrain = new JsonObject();
        terrain.add("groundY", ground);
        terrain.add("waterSurfaceY", water);
        result.add("terrain", terrain);
        result.addProperty("missingColumnCount", missingColumns);
        result.add("missingColumnSamples", missingSamples);
        result.addProperty("missingColumnSamplesTruncated", missingColumns > missingSamples.size());
        return result;
    }

    private static JsonObject rareMaterials(Map<String, Long> histogram, Map<String, List<BlockPos>> rarePositions) {
        var blocks = new ArrayList<>(rarePositions.keySet());
        blocks.sort(Comparator.comparingLong((String block) -> histogram.get(block))
                .thenComparing(Comparator.naturalOrder()));
        var samples = new JsonArray();
        for (String block : blocks.subList(0, Math.min(blocks.size(), MAX_RARE_MATERIALS))) {
            long count = histogram.get(block);
            var positions = new JsonArray();
            for (var pos : rarePositions.get(block)) {
                positions.add(posJson(pos.getX(), pos.getY(), pos.getZ()));
            }
            var sample = new JsonObject();
            sample.addProperty("block", block);
            sample.addProperty("count", count);
            sample.add("positions", positions);
            sample.addProperty("truncated", count > positions.size());
            samples.add(sample);
        }
        var result = new JsonObject();
        result.addProperty("count", blocks.size());
        result.addProperty("truncated", blocks.size() > samples.size());
        result.add("samples", samples);
        return result;
    }

    private static JsonObject heightmap(
            BlockBox bounds,
            Function<BlockPos, BlockState> read,
            Sampling sampling,
            long volume,
            Consumer<BlockPos> observed, boolean detail) {
        List<Integer> xs = sampling.xs();
        List<Integer> zs = sampling.zs();
        JsonArray topRows = new JsonArray();
        JsonArray waterRows = new JsonArray();
        long known = 0;
        long unknown = 0;
        long missingColumns = 0;
        for (int z : zs) {
            JsonArray topRow = new JsonArray();
            JsonArray waterRow = new JsonArray();
            for (int x : xs) {
                boolean unknownAbove = false;
                boolean topFound = false;
                boolean waterFound = false;
                boolean topUncertain = false;
                boolean waterUncertain = false;
                boolean columnUnknown = false;
                Integer topY = null;
                Integer waterY = null;
                for (long y = bounds.max().getY(); y >= bounds.min().getY(); y--) {
                    var pos = new BlockPos(x, (int) y, z);
                    BlockState state = read.apply(pos);
                    if (state == null) {
                        unknown++;
                        columnUnknown = true;
                        unknownAbove = true;
                        continue;
                    }
                    known++;
                    // The reported surface does not refresh block states concealed beneath it.
                    if (observed != null && !topFound && !unknownAbove) {
                        observed.accept(pos);
                    }
                    if (state.isAir()) {
                        continue;
                    }
                    if (!topFound) {
                        topFound = true;
                        topY = (int) y;
                        topUncertain = unknownAbove;
                    }
                    if (state.is(Blocks.WATER) && !waterFound) {
                        waterFound = true;
                        waterY = (int) y;
                        waterUncertain = unknownAbove;
                    }
                }
                if (columnUnknown) {
                    missingColumns++;
                }
                addHeightValue(topRow, topY, topFound ? topUncertain : columnUnknown);
                addHeightValue(waterRow, waterY, waterFound ? waterUncertain : columnUnknown);
            }
            topRows.add(topRow);
            waterRows.add(waterRow);
        }
        JsonObject result = new JsonObject();
        result.addProperty("ok", true);
        result.addProperty("mode", "heightmap");
        JsonObject axes = new JsonObject();
        axes.add("x", integerArray(xs));
        axes.add("z", integerArray(zs));
        axes.add("y", posJson(bounds.min().getY(), bounds.max().getY()));
        result.add("axes", axes);
        JsonObject legend = new JsonObject();
        legend.addProperty("null", "Known to have no surface or water in the requested height range.");
        legend.addProperty("?", "Unknown or uncertain because unreadable cells may change this value.");
        result.add("legend", legend);
        var payload = new JsonObject();
        payload.addProperty("layout", "Rows follow axes.z; values in each row follow axes.x.");
        payload.add("topY", topRows);
        payload.add("waterSurfaceY", waterRows);
        if (!detail) {
            var compact = new JsonObject();
            compact.addProperty("layout", "bands: [x0,z0,x1,z1,topY,waterSurfaceY], inclusive; "
                    + "only points in axes.x and axes.z are sampled. options.detail=true returns the grids.");
            compact.add("bands", heightBands(xs, zs, topRows, waterRows));
            if (compact.toString().length() < payload.toString().length()) {
                payload = compact;
            }
        }
        for (var entry : payload.entrySet()) {
            result.add(entry.getKey(), entry.getValue());
        }
        addVolume(result, volume, known, unknown);
        result.addProperty("missingColumnCount", missingColumns);
        return result;
    }

    private static JsonArray heightBands(List<Integer> xs, List<Integer> zs, JsonArray top, JsonArray water) {
        var bands = new JsonArray();
        for (int z = 0; z < zs.size();) {
            var topRow = top.get(z).getAsJsonArray();
            var waterRow = water.get(z).getAsJsonArray();
            int endZ = z;
            while (endZ + 1 < zs.size() && topRow.equals(top.get(endZ + 1))
                    && waterRow.equals(water.get(endZ + 1))) {
                endZ++;
            }
            for (int x = 0; x < xs.size();) {
                int endX = x;
                while (endX + 1 < xs.size() && topRow.get(x).equals(topRow.get(endX + 1))
                        && waterRow.get(x).equals(waterRow.get(endX + 1))) {
                    endX++;
                }
                var band = new JsonArray();
                band.add(xs.get(x));
                band.add(zs.get(z));
                band.add(xs.get(endX));
                band.add(zs.get(endZ));
                band.add(topRow.get(x));
                band.add(waterRow.get(x));
                bands.add(band);
                x = endX + 1;
            }
            z = endZ + 1;
        }
        return bands;
    }

    private static void addCoverage(JsonObject result, WorldSurvey.Dimensions size, Sampling sampling) {
        long columns = size.x() * size.z();
        long skipped = columns - sampling.columns();
        result.addProperty("step", sampling.step());
        result.addProperty("requestedColumns", columns);
        result.addProperty("sampledColumns", sampling.columns());
        result.addProperty("unsampledColumns", skipped);
        result.getAsJsonObject("volume").addProperty("unsampled", skipped * size.y());
        if (skipped > 0) {
            result.addProperty("coverage", "Only sampled columns contribute to counts and samples.");
        }
    }

    private static JsonObject section(BlockBox bounds, Function<BlockPos, BlockState> read, long volume) {
        JsonArray runs = new JsonArray();
        BlockState previousState = null;
        long runLength = 0;
        int runX = 0;
        int runY = 0;
        int runZ = 0;
        long known = 0;
        long unknown = 0;
        for (long y = bounds.min().getY(); y <= bounds.max().getY(); y++) {
            for (long z = bounds.min().getZ(); z <= bounds.max().getZ(); z++) {
                for (long x = bounds.min().getX(); x <= bounds.max().getX(); x++) {
                    BlockState state = read.apply(new BlockPos((int) x, (int) y, (int) z));
                    boolean isUnknown = state == null;
                    if (isUnknown) {
                        unknown++;
                    } else {
                        known++;
                    }
                    if (runLength == 0) {
                        runX = (int) x;
                        runY = (int) y;
                        runZ = (int) z;
                        previousState = state;
                        runLength = 1;
                    } else if (Objects.equals(previousState, state)) {
                        runLength++;
                    } else {
                        runs.add(sectionRun(runX, runY, runZ, runLength, previousState));
                        if (runs.size() == MAX_SECTION_RUNS) {
                            var result = error("section_limit", "Section exceeds " + MAX_SECTION_RUNS
                                    + " runs; split the bounds.");
                            result.addProperty("maximumSectionRuns", MAX_SECTION_RUNS);
                            result.add("suggestedFirstPart", Values.box(firstPart(bounds.min(),
                                    new WorldSurvey.Dimensions(bounds), MAX_SECTION_RUNS, "section", 1)));
                            return result;
                        }
                        runX = (int) x;
                        runY = (int) y;
                        runZ = (int) z;
                        previousState = state;
                        runLength = 1;
                    }
                }
            }
        }
        if (runLength > 0) {
            runs.add(sectionRun(runX, runY, runZ, runLength, previousState));
        }

        JsonObject result = new JsonObject();
        result.addProperty("ok", true);
        result.addProperty("mode", "section");
        result.addProperty("traversal", "y,z,x (x fastest); each run continues across rows in this order");
        result.addProperty("runFields", "[x,y,z,length,state]; x,y,z are absolute; ? means unreadable");
        addVolume(result, volume, known, unknown);
        result.add("runs", runs);
        return result;
    }

    private static JsonObject clearance(BlockBox bounds, Function<BlockPos, BlockState> read, long volume) {
        JsonArray blockerSamples = new JsonArray();
        long known = 0;
        long unknown = 0;
        long clear = 0;
        long blocked = 0;
        for (long y = bounds.min().getY(); y <= bounds.max().getY(); y++) {
            for (long z = bounds.min().getZ(); z <= bounds.max().getZ(); z++) {
                for (long x = bounds.min().getX(); x <= bounds.max().getX(); x++) {
                    BlockState state = read.apply(new BlockPos((int) x, (int) y, (int) z));
                    if (state == null) {
                        unknown++;
                    } else if (state.isAir()) {
                        known++;
                        clear++;
                    } else {
                        known++;
                        blocked++;
                        if (blockerSamples.size() < MAX_EXAMPLES) {
                            JsonObject sample = new JsonObject();
                            sample.addProperty("x", (int) x);
                            sample.addProperty("y", (int) y);
                            sample.addProperty("z", (int) z);
                            sample.addProperty("state", BlockStateParser.serialize(state));
                            blockerSamples.add(sample);
                        }
                    }
                }
            }
        }
        JsonObject result = new JsonObject();
        result.addProperty("ok", true);
        result.addProperty("mode", "clearance");
        addVolume(result, volume, known, unknown);
        result.addProperty("measurable", unknown == 0);
        result.addProperty("clear", clear);
        result.addProperty("blocked", blocked);
        result.add("blockerSamples", blockerSamples);
        result.addProperty("blockerSamplesTruncated", blocked > blockerSamples.size());
        return result;
    }

    private static JsonArray sectionRun(int x, int y, int z, long length, BlockState state) {
        JsonArray run = new JsonArray();
        run.add(x);
        run.add(y);
        run.add(z);
        run.add(length);
        run.add(state == null ? "?" : BlockStateParser.serialize(state));
        return run;
    }

    private static void addVolume(JsonObject object, long requested, long known, long unknown) {
        JsonObject volume = new JsonObject();
        volume.addProperty("requested", requested);
        volume.addProperty("known", known);
        volume.addProperty("unknown", unknown);
        object.add("volume", volume);
    }

    private static void addRange(JsonObject object, int min, int max, long count) {
        if (count == 0) {
            object.add("min", null);
            object.add("max", null);
        } else {
            object.addProperty("min", min);
            object.addProperty("max", max);
        }
    }

    private static JsonObject boundsJson(BlockPos min, BlockPos max) {
        JsonObject bounds = new JsonObject();
        bounds.add("min", posJson(min.getX(), min.getY(), min.getZ()));
        bounds.add("max", posJson(max.getX(), max.getY(), max.getZ()));
        return bounds;
    }

    private static JsonArray posJson(int x, int y, int z) {
        JsonArray position = new JsonArray();
        position.add(x);
        position.add(y);
        position.add(z);
        return position;
    }

    private static JsonArray posJson(int minY, int maxY) {
        JsonArray range = new JsonArray();
        range.add(minY);
        range.add(maxY);
        return range;
    }

    private static JsonArray integerArray(List<Integer> values) {
        JsonArray array = new JsonArray();
        values.forEach(array::add);
        return array;
    }

    private static void addHeightValue(JsonArray row, Integer y, boolean uncertain) {
        if (uncertain) {
            row.add("?");
        } else if (y == null) {
            row.add(JsonNull.INSTANCE);
        } else {
            row.add(y);
        }
    }

    private static List<Integer> sampleAxis(int min, int max, int step) {
        List<Integer> samples = new ArrayList<>();
        for (long value = min; value <= max; value += step) {
            samples.add((int) value);
        }
        if (samples.getLast() != max) {
            samples.add(max);
        }
        return samples;
    }

    private static JsonObject error(String code, String message) {
        JsonObject result = new JsonObject();
        result.addProperty("ok", false);
        result.addProperty("error", code);
        result.addProperty("message", message);
        return result;
    }
}
