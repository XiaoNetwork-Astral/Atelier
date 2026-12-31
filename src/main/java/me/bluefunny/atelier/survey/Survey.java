package me.bluefunny.atelier.survey;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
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
import net.minecraft.world.level.block.state.BlockState;

import me.bluefunny.atelier.protocol.Values;

public final class Survey {
    static final int MAX_VOLUME = 32_768;
    static final int MAX_STEP = 256;
    private static final int MAX_HEIGHTMAP_COLUMNS = 1_024;
    private static final int MAX_OVERVIEW_COLUMNS = 256;
    private static final int MAX_MAP_AXIS = 256;
    private static final int MAX_MAP_CELLS = 4096;
    private static final int MAX_EXAMPLES = 32;
    private static final int RARE_MATERIAL_MAX_COUNT = 4;
    private static final int MAX_RARE_MATERIALS = 8;
    private static final int MAX_RARE_POSITIONS = 2;
    static final int MAX_RESPONSE_CHARS = 48_000;

    record Sampling(int step, int requestedStep, List<Integer> xs, List<Integer> zs, List<Integer> chunkXs,
            List<Integer> chunkZs) {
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

        var page = mapPage(bounds, mode, step, options);
        var area = page == null ? bounds : page.bounds();
        var size = new WorldSurvey.Dimensions(area);
        var sampling = sampling(area, size, mode, step);
        var sizeError = checkSize(area, size, mode, step, sampling);
        if (sizeError != null) {
            return sizeError;
        }

        var result = measure(area, size, mode, sampling, read, options, null);
        return page == null ? result : page.finish(result);
    }

    static JsonObject measure(BlockBox bounds, WorldSurvey.Dimensions size, String mode, Sampling sampling,
            Function<BlockPos, BlockState> read, JsonObject options, Consumer<BlockPos> observed) {
        long volume = size.x() * size.y() * size.z();

        var known = observing(read, observed);
        JsonObject result = switch (mode) {
            case "map" -> {
                if (SurveyMap.flat(size)) {
                    yield SurveyMap.slice(bounds, known);
                }

                var height = heightmap(bounds, read, sampling, volume, observed, true);
                var map = SurveyMap.terrain(bounds, height, Values.integer(options, "interval", 2, 1, 1024));
                map.add("axes", height.get("axes"));
                yield map;
            }
            case "summary" -> summarize(bounds, known, sampling, volume);
            case "heightmap" -> heightmap(bounds, read, sampling, volume, observed,
                    Values.flag(options, "detail", false));
            case "clearance" -> clearance(bounds, known, volume);
            case "corridor", "connectivity", "cavities" -> SpatialMeasure.measure(bounds, mode, known, options, null);
            case "terrain" -> SpatialMeasure.measure(bounds, mode, read, options, observed);
            case "walk" -> Walkability.measure(bounds, known, options);
            default -> error("invalid_mode",
                    "Mode must be summary, map, heightmap, clearance, corridor, terrain, connectivity, cavities, or walk.");
        };

        return finish(result, bounds, size, sampling, volume);
    }

    static JsonObject finish(JsonObject result, BlockBox bounds, WorldSurvey.Dimensions size, Sampling sampling,
            long volume) {
        result.add("bounds", boundsJson(bounds.min(), bounds.max()));
        if (sampling != null) {
            addCoverage(result, size, sampling);
        }
        if (result.has("unknownCells") && (result.get("mode").getAsString().equals("cavities")
                || result.get("mode").getAsString().equals("connectivity"))) {
            long unknown = result.get("unknownCells").getAsLong();
            addVolume(result, volume, volume - unknown, unknown);
        }
        int chars = result.toString().length();
        if (chars <= MAX_RESPONSE_CHARS) {
            return result;
        }
        if (result.remove("rareMaterials") != null) {
            result.addProperty("rareMaterialsOmitted", true);
            chars = result.toString().length();
        }
        chars = trimExamples(result, chars, "columns", "columnsTruncated");
        chars = trimExamples(result, chars, "samples", "samplesTruncated");
        chars = trimExamples(result, chars, "path", "pathTruncated");
        chars = trimExamples(result, chars, "blockerSamples", "blockerSamplesTruncated");
        chars = trimExamples(result, chars, "differences", "differencesTruncated");
        if (chars <= MAX_RESPONSE_CHARS) {
            return result;
        }

        JsonObject tooLarge = error("response_limit",
                "The combined result exceeds " + MAX_RESPONSE_CHARS + " characters.");
        tooLarge.addProperty("requestedVolume", volume);
        tooLarge.addProperty("maximumResponseCharacters", MAX_RESPONSE_CHARS);
        tooLarge.add("bounds", boundsJson(bounds.min(), bounds.max()));
        return tooLarge;
    }

    private static int trimExamples(JsonObject result, int chars, String field, String truncated) {
        if (chars <= MAX_RESPONSE_CHARS || !result.has(field)) {
            return chars;
        }

        var examples = result.getAsJsonArray(field);
        boolean columns = field.equals("columns") && result.has("columnOffset");
        while (chars > MAX_RESPONSE_CHARS && !examples.isEmpty()) {
            int count = examples.size();
            do {
                if (columns && examples.size() == 1) {
                    var example = examples.get(0).getAsJsonObject();
                    if (example.remove("state") != null) {
                        example.addProperty("stateOmitted", true);
                        chars = result.toString().length();
                        continue;
                    }
                }
                chars -= examples.remove(examples.size() - 1).toString().length() + (examples.isEmpty() ? 0 : 1);
            } while (chars > MAX_RESPONSE_CHARS && !examples.isEmpty());
            if (examples.size() < count) {
                result.addProperty(truncated, true);
                if (columns) {
                    columnPage(result);
                }
                chars = result.toString().length();
            }
        }
        return chars;
    }

    static void columnPage(JsonObject result) {
        long offset = result.get("columnOffset").getAsLong();
        long end = offset + result.getAsJsonArray("columns").size();
        if (end < result.get("columnsMeasured").getAsLong()) {
            result.addProperty("nextOffset", end);
            result.addProperty("next", "Call atelier_survey with the same range and options, setting options.offset="
                    + "nextOffset.");
        }
    }

    record MapPage(BlockBox bounds, BlockBox requested, String axes, long offset, long pages, BigInteger total,
            BigInteger before) {
        JsonObject finish(JsonObject result) {
            if (result.has("error")) {
                return result;
            }

            if (axes.equals("south,down") && bounds.sizeY() == 1 && bounds.sizeZ() > 1) {
                // The tile is horizontal, but it represents one row in a larger vertical slice.
                var row = new StringBuilder(bounds.sizeZ());
                for (var cell : result.getAsJsonArray("rows")) {
                    row.append(cell.getAsString());
                }
                var rows = new JsonArray(1);
                rows.add(row.toString());
                result.add("rows", rows);
                if (result.has("airDepth")) {
                    result.add("airWidth", result.remove("airDepth"));
                    result.addProperty("airHeight", 1);
                }
            } else if (!axes.equals("east,south") && bounds.sizeY() == 1 && result.has("airDepth")) {
                result.remove("airDepth");
                result.addProperty("airHeight", 1);
            }

            result.addProperty("right,down", axes);
            result.add("requestedBounds", boundsJson(requested.min(), requested.max()));
            long cells = (long) bounds.sizeX() * bounds.sizeY() * bounds.sizeZ();
            long unknown = result.get("unknown").getAsLong();
            addVolume(result, cells, cells - unknown, unknown);
            result.addProperty("totalCells", total);
            result.addProperty("sampledCells", cells);
            result.addProperty("remainingCells", total.subtract(before).subtract(BigInteger.valueOf(cells)));
            result.addProperty("step", 1);
            result.addProperty("samplingRate", cells / total.doubleValue());
            result.addProperty("offset", offset);
            if (pages > 1) {
                result.addProperty("coverage", "Counts and largestAirRectangle apply only to this tile.");
            }
            if (offset + 1 < pages) {
                result.addProperty("nextOffset", offset + 1);
                result.addProperty("next", "Call atelier_survey with the original requestedBounds and options,"
                        + " setting options.offset=nextOffset.");
            }
            return result;
        }
    }

    static MapPage mapPage(BlockBox bounds, String mode, int step, JsonObject options) {
        if (!mode.equals("map") || step < 1 || step > MAX_STEP) {
            return null;
        }

        var size = new WorldSurvey.Dimensions(bounds);
        if (!SurveyMap.flat(size)) {
            if (options.has("offset")) {
                throw new IllegalArgumentException("Map offset is only available for a flat slice");
            }
            return null;
        }

        boolean plan = size.y() == 1;
        boolean acrossZ = !plan && size.x() == 1;
        long width = acrossZ ? size.z() : size.x();
        long height = plan ? size.z() : size.y();
        long tileWidth = Math.min(width, MAX_MAP_AXIS);
        long tileHeight = Math.min(height, Math.min(MAX_MAP_AXIS, MAX_MAP_CELLS / tileWidth));
        long across = Math.ceilDiv(width, tileWidth);
        long pages = across * Math.ceilDiv(height, tileHeight);
        long offset = Values.whole(options, "offset", 0);
        if (offset >= pages) {
            throw new IllegalArgumentException("Map offset must identify a tile within the requested slice");
        }

        long u = offset % across * tileWidth;
        long v = offset / across * tileHeight;
        long w = Math.min(width - u, tileWidth);
        long h = Math.min(height - v, tileHeight);
        var min = bounds.min();
        var max = bounds.max();
        int x = (int) (min.getX() + (acrossZ ? 0 : u));
        int z = (int) (min.getZ() + (plan ? v : acrossZ ? u : 0));
        int top = (int) (max.getY() - (plan ? 0 : v));
        var area = BlockBox.of(new BlockPos(x, top - (int) (plan ? 0 : h - 1), z),
                new BlockPos(x + (int) (acrossZ ? 0 : w - 1), top,
                        z + (int) (plan ? h - 1 : acrossZ ? w - 1 : 0)));
        String axes = plan ? "east,south" : acrossZ ? "south,down" : "east,down";
        var total = BigInteger.valueOf(width).multiply(BigInteger.valueOf(height));
        var before = BigInteger.valueOf(width).multiply(BigInteger.valueOf(v)).add(BigInteger.valueOf(u * h));
        return new MapPage(area, bounds, axes, offset, pages, total, before);
    }

    static Sampling sampling(BlockBox bounds, WorldSurvey.Dimensions size, String mode, int step) {
        if (mode.equals("map") && SurveyMap.flat(size) || !overviewMode(mode) || step < 1 || step > MAX_STEP
                || size.x() < 1 || size.y() < 1 || size.z() < 1) {
            return null;
        }

        long openColumns = MAX_VOLUME / size.y();
        long requestedLimit = !mode.equals("summary") ? Math.min(openColumns, MAX_HEIGHTMAP_COLUMNS) : openColumns;
        var requested = fitSampling(bounds, size, step, step, requestedLimit);
        if (requested != null && (!mode.equals("map")
                || Math.max(requested.xs().size(), requested.zs().size()) <= MAX_MAP_AXIS)) {
            return requested;
        }

        long overviewLimit = Math.min(openColumns, MAX_OVERVIEW_COLUMNS);
        for (int coarser = step + 1; coarser <= MAX_STEP; coarser++) {
            var sampling = fitSampling(bounds, size, coarser, step, overviewLimit);
            if (sampling != null) {
                return sampling;
            }
        }

        return null;
    }

    private static Sampling fitSampling(BlockBox bounds, WorldSurvey.Dimensions size, int step, int requestedStep,
            long columnLimit) {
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

        return new Sampling(step, requestedStep, xs, zs, chunkXs, chunkZs);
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
        if (slice && (size.exceeds(MAX_MAP_CELLS) || size.x() > MAX_MAP_AXIS || size.y() > MAX_MAP_AXIS
                || size.z() > MAX_MAP_AXIS)) {
            return error("map_limit", "A slice page can cover at most 4096 cells and 256 per axis.");
        }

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
            case "summary", "clearance", "match", "heightmap" -> true;
            case "terrain", "corridor" -> size.y() <= MAX_VOLUME;
            default -> false;
        };

        if (suggestFirstPart) {
            result.add("suggestedFirstPart",
                    Values.box(firstPart(bounds.min(), size, MAX_VOLUME, mode, step)));
        }
        return result;
    }

    /** Plans a summary range without reading cells or checking permissions. */
    public static BlockBox summaryWindow(BlockBox requested) {
        var size = new WorldSurvey.Dimensions(requested);
        return sampling(requested, size, "summary", 1) != null
                ? requested
                : firstPart(requested.min(), size, MAX_VOLUME, "summary", 1);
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
        var terrain = new ColumnProfile.Summary();

        for (int z : sampling.zs()) {
            for (int x : sampling.xs()) {
                var column = new ColumnProfile();
                for (long y = max.getY(); y >= min.getY(); y--) {
                    var pos = new BlockPos(x, (int) y, z);
                    BlockState state = read.apply(pos);
                    column.visit((int) y, state);
                    if (state == null) {
                        unknown++;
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
                }

                terrain.add(column);
                if (column.missing) {
                    missingColumns++;
                    if (missingSamples.size() < MAX_EXAMPLES) {
                        JsonObject sample = new JsonObject();
                        sample.addProperty("x", x);
                        sample.addProperty("z", z);
                        missingSamples.add(sample);
                    }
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
        result.add("terrain", terrain.json());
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
                var column = new ColumnProfile();
                for (long y = bounds.max().getY(); y >= bounds.min().getY(); y--) {
                    var pos = new BlockPos(x, (int) y, z);
                    BlockState state = read.apply(pos);
                    // Surface measurements never refresh concealed block states.
                    if (state == null) {
                        unknown++;
                    } else {
                        known++;
                        if (observed != null && column.visible()) {
                            observed.accept(pos);
                        }
                    }

                    column.visit((int) y, state);
                }
                if (column.missing) {
                    missingColumns++;
                }

                addHeightValue(topRow, column.top, column.unknown(column.top));
                addHeightValue(waterRow, column.water, column.unknown(column.water));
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
        result.addProperty("requestedStep", sampling.requestedStep());
        result.addProperty("requestedColumns", columns);
        result.addProperty("sampledColumns", sampling.columns());
        result.addProperty("unsampledColumns", skipped);
        result.addProperty("samplingRate", (double) sampling.columns() / columns);
        result.getAsJsonObject("volume").addProperty("unsampled", skipped * size.y());
        if (skipped > 0) {
            result.addProperty("coverage", "Only sampled columns contribute to counts and samples.");
        }
    }

    static JsonObject clearance(BlockBox bounds, Function<BlockPos, BlockState> read, long volume) {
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

    static void addVolume(JsonObject object, long requested, long known, long unknown) {
        JsonObject volume = new JsonObject();
        volume.addProperty("requested", requested);
        volume.addProperty("known", known);
        volume.addProperty("unknown", unknown);
        object.add("volume", volume);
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
