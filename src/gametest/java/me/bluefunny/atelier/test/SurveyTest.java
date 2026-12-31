package me.bluefunny.atelier.test;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.moulberry.axiom.restrictions.AxiomPermission;

import net.fabricmc.fabric.api.util.TriState;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.state.BlockState;

import me.lucko.fabric.api.permissions.v0.PermissionCheckEvent;

import me.bluefunny.atelier.axiom.AxiomTool;
import me.bluefunny.atelier.edit.BlockImage;
import me.bluefunny.atelier.edit.NativeBatch;
import me.bluefunny.atelier.edit.ObservedBlock;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.survey.ExactSurvey;
import me.bluefunny.atelier.survey.Survey;
import me.bluefunny.atelier.survey.SurveyMap;
import me.bluefunny.atelier.survey.WorldSurvey;

public final class SurveyTest {
    private static final int RIVER_MIN_X = 10;
    private static final int RIVER_MAX_X = 21;
    private static final int RIVER_MIN_Y = 64;
    private static final int RIVER_MAX_Y = 82;
    private static final int RIVER_MIN_Z = -3;
    private static final int RIVER_MAX_Z = 19;

    private static volatile Denial denied;

    static {
        PermissionCheckEvent.EVENT.register((source, node) -> {
            var active = denied;
            return active != null && active.node().equals(node)
                    && source instanceof CommandSourceStack stack && stack.getEntity() == active.player()
                            ? TriState.FALSE
                            : TriState.DEFAULT;
        });
    }

    private record Denial(ServerPlayer player, String node) {
    }

    private SurveyTest() {
    }

    public static void run(ServerLevel level) {
        verifyTunnel(level);
        verifySummary(level);
        verifyRareMaterialPositions();
        verifyRiverHeightmap(level);
        verifyMissingCell();
        verifyHeightmapUnknownSemantics();
        verifyKnownAirHeightmap();
        verifySection(level);
        verifyClearanceUnknownAndVolume();
        verifyLargeHeightmapPayload();
        verifyHeightBands();
        verifyOverview(BlockBox.of(new BlockPos(-32, 40, -96), new BlockPos(63, 120, 32)), 8, 1_003_104, 221);
        verifyOverview(BlockBox.of(new BlockPos(-16, 56, -64), new BlockPos(47, 120, -1)), 5, 266_240, 196);
        verifyLimits(level);
        verifyColumnSurveySplits(level);
        verifySurveyAccess(level);
        verifySpatialMeasurements();
        verifyWalking();
        maps();
    }

    private static void maps() {
        var low = new BlockPos(0, 0, 0);
        var terrain = BlockBox.of(low, new BlockPos(6, 7, 6));
        Function<BlockPos, BlockState> hill = p -> p.getX() == 3
                ? null
                : (p.getY() <= p.getX() ? Blocks.STONE : Blocks.AIR).defaultBlockState();
        var map = Survey.measure(terrain, "map", 1, hill);
        require(map.get("relief").getAsInt() == 6 && map.get("unknown").getAsInt() == 7, "Terrain bands " + map);
        require(map.getAsJsonArray("rows").get(0).getAsString().equals("001?223"), "Contour directions");
        require(SurveyMap.image(map).get("data").getAsString().startsWith("iVBOR"),
                "Expected PNG");
        var plan = Survey.measure(BlockBox.of(low.above(2), new BlockPos(6, 2, 4)), "map", 1, hill);
        require(plan.getAsJsonArray("rows").get(0).getAsString().equals("..#?###"), "Floor plan " + plan);
        require(Values.box(plan.getAsJsonObject("largestAirRectangle"))
                .equals(BlockBox.of(low.above(2), new BlockPos(1, 2, 4))), "Air area");
        var section = Survey.measure(BlockBox.of(low, new BlockPos(6, 4, 0)), "map", 1, hill);
        require(section.getAsJsonArray("rows").get(0).getAsString().equals("...?###"), "Vertical slice");
        require(section.get("airHeight").getAsInt() * section.get("airWidth").getAsInt() == 6, "Slice height");
        verifyMapTiles(BlockBox.of(new BlockPos(-14, 0, -29), new BlockPos(50, 0, 35)), "east,south");
        verifyMapTiles(BlockBox.of(new BlockPos(4, 63, -160), new BlockPos(4, 79, 96)), "south,down");

        var huge = Survey.measure(BlockBox.of(low, new BlockPos(186, 73, 147)), "map", 1,
                p -> Blocks.AIR.defaultBlockState());
        require(huge.get("step").getAsInt() > 1 && huge.toString().length() < 2500, "Bounded overview");
        var axes = huge.getAsJsonObject("axes");
        int xs = axes.getAsJsonArray("x").size();
        int zs = axes.getAsJsonArray("z").size();
        require(huge.getAsJsonArray("rows").size() == zs && huge.get("sampledColumns").getAsInt() == xs * zs
                && axes.getAsJsonArray("x").get(xs - 1).getAsInt() == 186
                && axes.getAsJsonArray("z").get(zs - 1).getAsInt() == 147,
                "Overview rows cannot be placed at their sampled world coordinates: " + huge);
    }

    private static void verifyMapTiles(BlockBox bounds, String axes) {
        var visited = new HashSet<BlockPos>();
        var options = new JsonObject();
        int total = bounds.sizeX() * bounds.sizeY() * bounds.sizeZ();
        int offset = 0;
        while (visited.size() < total) {
            options.addProperty("offset", offset);
            var tile = Survey.measure(bounds, "map", 1, pos -> {
                require(bounds.contains(pos) && visited.add(pos), "Unexpected map read: " + pos);
                return pos.equals(bounds.max())
                        ? null
                        : (evenCell(pos) ? Blocks.AIR : Blocks.STONE).defaultBlockState();
            }, options);
            var origin = Values.point(tile, "origin");
            var rows = tile.getAsJsonArray("rows");
            var scope = tile.getAsJsonObject("requestedBounds");
            int width = rows.get(0).getAsString().length();
            int height = rows.size();
            require(tile.get("ok").getAsBoolean() && tile.get("offset").getAsInt() == offset
                    && tile.get("step").getAsInt() == 1 && tile.get("totalCells").getAsInt() == total
                    && tile.get("sampledCells").getAsInt() == width * height
                    && tile.get("remainingCells").getAsInt() == total - visited.size()
                    && tile.get("samplingRate").getAsDouble() == (double) (width * height) / total
                    && Values.point(scope, "min").equals(bounds.min())
                    && Values.point(scope, "max").equals(bounds.max())
                    && tile.get("right,down").getAsString().equals(axes)
                    && width <= 256 && height <= 256 && width * height <= 4096,
                    "Map tile misstated limits, requested range or progress: " + tile);
            for (int v = 0; v < height; v++) {
                String row = rows.get(v).getAsString();
                require(row.length() == width, "Nonrectangular map tile");
                for (int u = 0; u < width; u++) {
                    var pos = axes.equals("east,south") ? origin.offset(u, 0, v) : origin.offset(0, -v, u);
                    char expected = pos.equals(bounds.max()) ? '?' : evenCell(pos) ? '.' : '#';
                    require(visited.contains(pos) && row.charAt(u) == expected, "Incorrect map glyph at " + pos);
                }
            }

            if (visited.size() == total) {
                require(!tile.has("nextOffset"), "Complete map returned a continuation: " + tile);
            } else {
                offset++;
                require(tile.has("nextOffset") && tile.get("nextOffset").getAsInt() == offset,
                        "Map tile omitted its continuation: " + tile);
            }
        }
    }

    private static boolean evenCell(BlockPos pos) {
        return ((pos.getX() + pos.getY() + pos.getZ()) & 1) == 0;
    }

    private static void verifyTunnel(ServerLevel level) {
        BlockBox tunnel = BlockBox.of(new BlockPos(13, 65, -2), new BlockPos(17, 67, 18));
        JsonObject clearance = Survey.measure(tunnel, "clearance", 1, level::getBlockState);
        require(clearance.get("ok").getAsBoolean(), "Tunnel clearance request failed: " + clearance);
        require(clearance.get("measurable").getAsBoolean(), "Tunnel clearance contains unknown cells: " + clearance);
        require(clearance.get("clear").getAsLong() == 315, "Tunnel clear-cell count was unexpected: " + clearance);
        require(clearance.get("blocked").getAsLong() == 0, "Tunnel was reported obstructed: " + clearance);
    }

    private static void verifySummary(ServerLevel level) {
        BlockBox river = BlockBox.of(
                new BlockPos(RIVER_MIN_X, RIVER_MIN_Y, RIVER_MIN_Z),
                new BlockPos(RIVER_MAX_X, RIVER_MAX_Y, RIVER_MAX_Z));
        JsonObject summary = Survey.measure(river, "summary", 1, level::getBlockState);
        require(summary.get("ok").getAsBoolean(), "River summary request failed: " + summary);
        JsonObject volume = summary.getAsJsonObject("volume");
        require(volume.get("requested").getAsLong() == 5_244, "River requested volume was unexpected: " + volume);
        require(volume.get("unknown").getAsLong() == 0, "Complete river fixture has unknown cells: " + volume);
        JsonObject histogram = summary.getAsJsonObject("materialHistogram");
        require(histogram.has("minecraft:water"), "River summary omitted water: " + histogram);
        require(histogram.has("minecraft:grass_block"), "River summary omitted bank grass: " + histogram);
        JsonObject terrain = summary.getAsJsonObject("terrain");
        require(terrain.getAsJsonObject("waterSurfaceY").get("max").getAsInt() == 72,
                "River water surface height was unexpected: " + terrain);
        require(summary.get("missingColumnCount").getAsLong() == 0, "Complete river has missing columns: " + summary);
    }

    private static void verifyRareMaterialPositions() {
        var blocks = List.of(Blocks.STONE, Blocks.STONE, Blocks.AMETHYST_BLOCK, Blocks.STONE, Blocks.AMETHYST_BLOCK,
                Blocks.STONE, Blocks.AMETHYST_BLOCK, Blocks.STONE, Blocks.LANTERN, Blocks.CAVE_AIR, Blocks.AIR,
                Blocks.AIR);
        var from = new BlockPos(-8, 71, -9);
        var bounds = BlockBox.of(from, from.offset(blocks.size() - 1, 0, 0));
        var visited = new HashSet<BlockPos>();
        var summary = Survey.measure(bounds, "summary", 1, pos -> {
            require(visited.add(pos), "Summary read the same position twice: " + pos);
            return blocks.get(pos.getX() - from.getX()).defaultBlockState();
        });

        require(visited.size() == blocks.size(), "Summary did not read the entire requested region");
        var rare = summary.getAsJsonObject("rareMaterials");
        require(rare.get("count").getAsInt() == 2 && !rare.get("truncated").getAsBoolean(),
                "Air or a common block was included in rare materials: " + summary);
        var samples = rare.getAsJsonArray("samples");
        var lantern = samples.get(0).getAsJsonObject();
        require(lantern.get("block").getAsString().equals("minecraft:lantern") && lantern.get("count").getAsInt() == 1
                && lantern.getAsJsonArray("positions").toString().equals("[[0,71,-9]]")
                && !lantern.get("truncated").getAsBoolean(), "Single rare block was not located: " + lantern);
        var amethyst = samples.get(1).getAsJsonObject();
        require(amethyst.get("block").getAsString().equals("minecraft:amethyst_block")
                && amethyst.get("count").getAsInt() == 3 && amethyst.get("truncated").getAsBoolean()
                && amethyst.getAsJsonArray("positions").toString().equals("[[-6,71,-9],[-4,71,-9]]"),
                "Rare material lost its total count, absolute positions, or truncation: " + amethyst);

        var partial = Survey.measure(bounds, "summary", 1,
                pos -> pos.equals(from) ? null : blocks.get(pos.getX() - from.getX()).defaultBlockState());
        require(!partial.has("rareMaterials") && partial.getAsJsonObject("volume").get("unknown").getAsInt() == 1,
                "Partial data was used to claim rarity across the region: " + partial);

        var palette = List.of(Blocks.STONE, Blocks.DIRT, Blocks.GRAVEL, Blocks.SAND, Blocks.COBBLESTONE,
                Blocks.GRANITE, Blocks.DIORITE, Blocks.ANDESITE, Blocks.CALCITE, Blocks.TUFF);
        var diverse = Survey.measure(BlockBox.of(BlockPos.ZERO, new BlockPos(palette.size() - 1, 0, 0)),
                "summary", 1, pos -> palette.get(pos.getX()).defaultBlockState());
        rare = diverse.getAsJsonObject("rareMaterials");
        require(rare.get("count").getAsInt() == palette.size() && rare.get("truncated").getAsBoolean()
                && rare.getAsJsonArray("samples").size() == 8,
                "Summary did not cap rare material samples while retaining the total: " + rare);
    }

    private static void verifyMissingCell() {
        BlockPos missing = new BlockPos(15, 72, 8);
        JsonObject heightmap = Survey.measure(BlockBox.of(missing), "heightmap", 1, pos -> {
            require(pos.equals(missing), "Unexpected heightmap coordinate: " + pos);
            return null;
        });
        require(heightmap.get("ok").getAsBoolean(), "Missing-cell heightmap failed: " + heightmap);
        require(heightmap.get("volume").getAsJsonObject().get("unknown").getAsInt() == 1,
                "Missing cell was counted as known: " + heightmap);
        require(heightmap.get("missingColumnCount").getAsInt() == 1,
                "Missing column was not counted: " + heightmap);
        require(heightmap.getAsJsonArray("topY").get(0).getAsJsonArray().get(0).getAsString().equals("?"),
                "Unknown surface was not marked with the unknown legend: " + heightmap);
        require(heightmap.getAsJsonArray("waterSurfaceY").get(0).getAsJsonArray().get(0)
                .getAsString().equals("?"),
                "Unknown water surface was not marked with the unknown legend: " + heightmap);
    }

    private static void verifyRiverHeightmap(ServerLevel level) {
        BlockBox river = BlockBox.of(
                new BlockPos(RIVER_MIN_X, RIVER_MIN_Y, RIVER_MIN_Z),
                new BlockPos(RIVER_MAX_X, RIVER_MAX_Y, RIVER_MAX_Z));
        JsonObject heightmap = Survey.measure(river, "heightmap", 5, level::getBlockState, heightmapDetail());
        require(heightmap.get("ok").getAsBoolean(), "River heightmap failed: " + heightmap);
        JsonObject axes = heightmap.getAsJsonObject("axes");
        JsonArray xs = axes.getAsJsonArray("x");
        JsonArray zs = axes.getAsJsonArray("z");
        require(xs.toString().equals("[10,15,20,21]"), "Heightmap x-axis omitted the last sample: " + axes);
        require(zs.toString().equals("[-3,2,7,12,17,19]"), "Heightmap z-axis omitted the last sample: " + axes);
        require(axes.getAsJsonArray("y").toString().equals("[64,82]"), "Heightmap y range changed: " + axes);

        JsonArray topRows = heightmap.getAsJsonArray("topY");
        JsonArray waterRows = heightmap.getAsJsonArray("waterSurfaceY");
        require(topRows.size() == zs.size() && waterRows.size() == zs.size(),
                "Heightmap rows do not match the z-axis: " + heightmap);
        for (int row = 0; row < zs.size(); row++) {
            require(topRows.get(row).getAsJsonArray().size() == xs.size()
                    && waterRows.get(row).getAsJsonArray().size() == xs.size(),
                    "Heightmap row does not match the x-axis: " + heightmap);
        }

        require(topRows.get(0).getAsJsonArray().get(0).getAsInt() == 79,
                "First sampled bank height was unexpected: " + heightmap);
        require(topRows.get(zs.size() - 1).getAsJsonArray().get(xs.size() - 1).getAsInt() == 79,
                "Last sampled bank height was unexpected: " + heightmap);
        require(topRows.get(2).getAsJsonArray().get(1).getAsInt() == 72
                && waterRows.get(2).getAsJsonArray().get(1).getAsInt() == 72,
                "River water surface was not kept separate from known absence: " + heightmap);
        require(waterRows.get(0).getAsJsonArray().get(0).isJsonNull(),
                "Known dry bank was not represented as known absence: " + heightmap);
        require(heightmap.get("missingColumnCount").getAsInt() == 0,
                "Complete river heightmap reported missing columns: " + heightmap);
        require(heightmap.getAsJsonObject("legend").has("?")
                && heightmap.getAsJsonObject("legend").has("null"),
                "Heightmap omitted the unknown/known-absence legend: " + heightmap);
    }

    private static JsonObject sectionArgs(BlockBox bounds) {
        var args = Values.box(bounds);
        args.addProperty("mode", "section");
        args.addProperty("load", false);
        return args;
    }

    private static void verifySection(ServerLevel level) {
        var player = level.players().getFirst();
        BlockPos waterPos = new BlockPos(15, 72, 8);
        var scan = ExactSurvey.begin(player, sectionArgs(BlockBox.of(waterPos)), Map.of());
        require(!scan.advance(player, () -> false, null).join(), "Single-cell section needed another window");
        JsonObject section = scan.finish();
        require(section.get("ok").getAsBoolean(), "Thin section request failed: " + section);
        JsonArray runs = section.getAsJsonArray("runs");
        require(runs.size() == 1, "Single-cell section should have one run: " + section);
        JsonArray run = runs.get(0).getAsJsonArray();
        require(run.size() == 5 && run.get(0).getAsInt() == 15 && run.get(1).getAsInt() == 72
                && run.get(2).getAsInt() == 8 && run.get(3).getAsInt() == 1,
                "Section lost its absolute start or length: " + run);
        require(run.get(4).getAsString().equals("minecraft:water[level=0]"),
                "Section lost exact water state: " + run);
        require(scan.observed().stream().anyMatch(cells -> cells.contains(waterPos)),
                "The live water cell was not observed");
    }

    private static void verifyHeightmapUnknownSemantics() {
        BlockBox column = BlockBox.of(new BlockPos(15, 71, 8), new BlockPos(15, 73, 8));
        BlockPos unknownAbove = new BlockPos(15, 73, 8);
        JsonObject result = Survey.measure(
                column,
                "heightmap",
                1,
                pos -> pos.equals(unknownAbove)
                        ? null
                        : pos.getY() == 72
                                ? Blocks.GRASS_BLOCK.defaultBlockState()
                                : Blocks.AIR.defaultBlockState());
        require(result.get("ok").getAsBoolean(), "Heightmap with a missing upper cell failed: " + result);
        JsonArray topRow = result.getAsJsonArray("topY").get(0).getAsJsonArray();
        JsonArray waterRow = result.getAsJsonArray("waterSurfaceY").get(0).getAsJsonArray();
        require(topRow.get(0).getAsString().equals("?"), "Missing upper cell was not reported as unknown: " + result);
        require(waterRow.get(0).getAsString().equals("?"),
                "Water above unknown data was treated as known absent: " + result);
        require(result.get("missingColumnCount").getAsInt() == 1, "Unknown column count was lost: " + result);
    }

    private static void verifyKnownAirHeightmap() {
        BlockBox allAir = BlockBox.of(new BlockPos(5, 10, 7), new BlockPos(5, 12, 7));
        JsonObject result = Survey.measure(allAir, "heightmap", 1, pos -> Blocks.AIR.defaultBlockState());
        require(result.get("ok").getAsBoolean(), "Known-air heightmap failed: " + result);
        require(result.getAsJsonArray("topY").get(0).getAsJsonArray().get(0).isJsonNull()
                && result.getAsJsonArray("waterSurfaceY").get(0).getAsJsonArray().get(0).isJsonNull(),
                "Known absence was confused with unknown: " + result);
        require(result.get("missingColumnCount").getAsInt() == 0,
                "Known-air column was reported missing: " + result);
    }

    private static void verifyClearanceUnknownAndVolume() {
        BlockPos first = BlockPos.ZERO;
        BlockPos last = new BlockPos(2, 0, 0);
        BlockBox cells = BlockBox.of(first, last);
        BlockState stone = Blocks.STONE.defaultBlockState();
        JsonObject result = Survey.measure(
                cells,
                "clearance",
                1,
                pos -> pos.getX() == 0 ? Blocks.AIR.defaultBlockState() : pos.getX() == 1 ? stone : null);
        require(result.get("ok").getAsBoolean(), "Clearance with unknown data failed: " + result);
        JsonObject volume = result.getAsJsonObject("volume");
        require(volume.get("requested").getAsLong() == 3, "Clearance omitted requested cells: " + result);
        require(volume.get("known").getAsLong() == 2 && volume.get("unknown").getAsLong() == 1,
                "Clearance conflated unknown with known cells: " + result);
        require(!result.get("measurable").getAsBoolean(), "Unknown clearance was called measurable: " + result);
        require(result.get("clear").getAsLong() == 1 && result.get("blocked").getAsLong() == 1,
                "Clearance did not inspect all known cells: " + result);
    }

    private static void verifyLargeHeightmapPayload() {
        BlockBox row = BlockBox.of(new BlockPos(0, 0, 0), new BlockPos(1_023, 0, 0));
        JsonObject heightmap = Survey.measure(row, "heightmap", 1, pos -> Blocks.AIR.defaultBlockState(),
                heightmapDetail());
        require(heightmap.get("ok").getAsBoolean(), "Maximum sampled heightmap row failed: " + heightmap);
        int characters = heightmap.toString().length();
        require(characters < 48_000, "Compact heightmap exceeded its response budget: " + characters);
        require(heightmap.getAsJsonArray("topY").get(0).getAsJsonArray().size() == 1_024,
                "Maximum heightmap row was truncated: " + heightmap);
    }

    private static JsonObject heightmapDetail() {
        var options = new JsonObject();
        options.addProperty("detail", true);
        return options;
    }

    private static void verifyHeightBands() {
        var bounds = BlockBox.of(new BlockPos(-20, 0, -20), new BlockPos(21, 3, 21));
        for (int variant = 0; variant < 3; variant++) {
            int scenario = variant;
            Function<BlockPos, BlockState> read = pos -> {
                int x = pos.getX();
                if (scenario == 1 && x < -10 && pos.getY() == 3) {
                    return null;
                }

                if (pos.getY() == 0) {
                    return Blocks.STONE.defaultBlockState();
                }
                if (scenario == 2 && pos.getY() == 1 + Math.floorMod(
                        Math.floorDiv(x + 20, 3) + Math.floorDiv(pos.getZ() + 20, 3), 3)) {
                    return Blocks.STONE.defaultBlockState();
                }

                if (x >= -5 && x <= 5 && pos.getY() == 1) {
                    return Blocks.WATER.defaultBlockState();
                }
                if (x >= -5 && x <= 5 && pos.getY() == 2) {
                    return Blocks.STONE.defaultBlockState();
                }

                return Blocks.AIR.defaultBlockState();
            };
            var full = Survey.measure(bounds, "heightmap", 3, read, heightmapDetail());
            var compact = Survey.measure(bounds, "heightmap", 3, read);
            var axes = full.getAsJsonObject("axes");
            require(axes.equals(compact.getAsJsonObject("axes"))
                    && full.get("volume").equals(compact.get("volume")), "Heightmap coverage changed");
            if (scenario < 2) {
                require(compact.has("bands") && compact.toString().length() < full.toString().length(),
                        "Repetitive heightmap did not shrink: " + compact);
            } else {
                require(compact.has("topY"), "Complex heightmap should retain shorter grids: " + compact);
            }

            compareHeightmap(compact, full);
        }
    }

    static void compareHeightmap(JsonObject overview, JsonObject detail) {
        if (!overview.has("bands")) {
            require(overview.get("topY").equals(detail.get("topY"))
                    && overview.get("waterSurfaceY").equals(detail.get("waterSurfaceY")),
                    "Overview grids differ");
            return;
        }

        var axes = detail.getAsJsonObject("axes");
        var xs = axes.getAsJsonArray("x");
        var zs = axes.getAsJsonArray("z");
        for (int z = 0; z < zs.size(); z++) {
            for (int x = 0; x < xs.size(); x++) {
                int matches = 0;
                int xx = xs.get(x).getAsInt();
                int zz = zs.get(z).getAsInt();

                for (var item : overview.getAsJsonArray("bands")) {
                    var band = item.getAsJsonArray();
                    if (xx >= band.get(0).getAsInt() && xx <= band.get(2).getAsInt()
                            && zz >= band.get(1).getAsInt() && zz <= band.get(3).getAsInt()) {
                        matches++;
                        require(band.get(4).equals(detail.getAsJsonArray("topY").get(z).getAsJsonArray().get(x))
                                && band.get(5).equals(detail.getAsJsonArray("waterSurfaceY").get(z)
                                        .getAsJsonArray().get(x)),
                                "Overview band differs: " + band);
                    }
                }

                require(matches == 1, "Overview band coverage differs");
            }
        }
    }

    private static void verifyOverview(BlockBox bounds, int step, int requestedVolume, int sampledColumns) {
        var min = bounds.min();
        var max = bounds.max();
        int height = max.getY() - min.getY() + 1;
        int sampled = sampledColumns * height;
        for (String mode : List.of("summary", "heightmap")) {
            boolean heightmap = mode.equals("heightmap");
            var visited = new HashSet<BlockPos>();
            var report = Survey.measure(bounds, mode, 1, pos -> {
                require(bounds.contains(pos) && visited.add(pos), "Unexpected repeat or out-of-bounds read: " + pos);
                require((pos.getX() == max.getX() || (pos.getX() - min.getX()) % step == 0)
                        && (pos.getZ() == max.getZ() || (pos.getZ() - min.getZ()) % step == 0),
                        "Overview read an unsampled column: " + pos);
                if (heightmap && pos.equals(max)) {
                    return null;
                }

                if (pos.equals(min)) {
                    return Blocks.LANTERN.defaultBlockState();
                }
                return pos.getY() == min.getY() + 4 ? Blocks.STONE.defaultBlockState() : Blocks.AIR.defaultBlockState();
            }, heightmapDetail());
            require(report.get("ok").getAsBoolean() && report.get("step").getAsInt() == step
                    && report.get("requestedStep").getAsInt() == 1
                    && report.get("samplingRate").getAsDouble() == (double) sampled / requestedVolume
                    && report.get("sampledColumns").getAsInt() == sampledColumns
                    && report.get("requestedColumns").getAsInt() == requestedVolume / height
                    && report.get("unsampledColumns").getAsInt() == (requestedVolume - sampled) / height
                    && report.has("coverage"), "Overview coverage or step was lost: " + report);
            var volume = report.getAsJsonObject("volume");
            int unreadable = heightmap ? 1 : 0;
            require(visited.size() == sampled && visited.size() <= 32_768 && visited.contains(min)
                    && visited.contains(max) && volume.get("requested").getAsInt() == requestedVolume
                    && volume.get("known").getAsInt() == sampled - unreadable
                    && volume.get("unknown").getAsInt() == unreadable
                    && volume.get("unsampled").getAsInt() == requestedVolume - sampled,
                    "Overview did not account for all full-height samples and skipped positions: " + volume);
            if (heightmap) {
                var axes = report.getAsJsonObject("axes");
                var xs = axes.getAsJsonArray("x");
                var zs = axes.getAsJsonArray("z");
                var surface = report.getAsJsonArray("topY");
                require(xs.get(0).getAsInt() == min.getX() && xs.get(xs.size() - 1).getAsInt() == max.getX()
                        && zs.get(0).getAsInt() == min.getZ() && zs.get(zs.size() - 1).getAsInt() == max.getZ()
                        && surface.get(0).getAsJsonArray().get(0).getAsInt() == min.getY() + 4
                        && surface.get(zs.size() - 1).getAsJsonArray().get(xs.size() - 1).getAsString().equals("?"),
                        "Heightmap lost endpoint coordinates or uncertainty: " + report);
            } else {
                var materials = report.getAsJsonObject("materialHistogram");
                var rare = report.getAsJsonObject("rareMaterials").getAsJsonArray("samples").get(0).getAsJsonObject();
                require(materials.get("minecraft:stone").getAsInt() == sampledColumns
                        && materials.get("minecraft:air").getAsInt() == sampled - sampledColumns - 1
                        && rare.get("block").getAsString().equals("minecraft:lantern")
                        && rare.getAsJsonArray("positions").get(0).equals(Values.point(min)),
                        "Summary extrapolated sampled material counts or lost a rare sample: " + report);
            }
        }

        var explicit = Survey.measure(bounds, "heightmap", 16, pos -> Blocks.AIR.defaultBlockState());
        require(explicit.get("step").getAsInt() == 16 && explicit.get("sampledColumns").getAsInt() < sampledColumns,
                "A coarser requested grid was made denser: " + explicit);
    }

    private static void verifyLimits(ServerLevel level) {
        var player = level.players().getFirst();
        BlockBox oneCell = BlockBox.of(BlockPos.ZERO, BlockPos.ZERO);
        JsonObject invalidStep = Survey.measure(oneCell, "heightmap", 0, level::getBlockState);
        require(!invalidStep.get("ok").getAsBoolean(), "Zero step should be rejected: " + invalidStep);

        BlockBox tooLarge = BlockBox.of(BlockPos.ZERO, new BlockPos(32_768, 0, 0));
        JsonObject overLimit = Survey.measure(tooLarge, "clearance", 1, pos -> {
            throw new AssertionError("Over-limit request must not read any blocks.");
        });
        require("volume_limit".equals(overLimit.get("error").getAsString()),
                "Over-limit request did not ask to split: " + overLimit);
        require(overLimit.getAsJsonArray("requestedSize").toString().equals("[32769,1,1]")
                && overLimit.get("maximumVolume").getAsInt() == 32_768,
                "Volume limit did not report the inclusive size and capacity: " + overLimit);
        var slice = Values.box(overLimit.getAsJsonObject("suggestedFirstPart"));
        require(slice.min().equals(tooLarge.min()) && tooLarge.contains(slice.max()),
                "Single-window split hint was outside the original bounds: " + overLimit);

        try {
            WorldSurvey.validateVolume(tooLarge, 512);
            throw new AssertionError("Shared volume gate accepted an oversized request");
        } catch (IllegalArgumentException rejected) {
            require(rejected.getMessage().contains("32769 x 1 x 1") && rejected.getMessage().contains("512")
                    && !rejected.getMessage().contains("survey"),
                    "Shared volume error did not describe the input and supplied capacity: " + rejected.getMessage());
        }

        BlockBox wideHeightmap = BlockBox.of(new BlockPos(10, 64, -3), new BlockPos(16_410, 92, 27));
        var wide = Survey.measure(wideHeightmap, "heightmap", 1, pos -> {
            throw new AssertionError("Oversized heightmap read a block");
        });
        require(wide.get("error").getAsString().equals("sample_limit")
                && wide.getAsJsonArray("requestedSize").toString().equals("[16401,29,31]")
                && wide.get("requestedVolume").getAsInt() == 14_744_499
                && wide.get("maximumChunks").getAsInt() == 64,
                "Oversized heightmap lost its exact dimensions or volume: " + wide);
        var request = Values.box(wideHeightmap);
        request.addProperty("mode", "heightmap");
        var serverReply = WorldSurvey.measure(player, request, (view, cells) -> {
            throw new AssertionError("Oversized survey registered new observations");
        }).join();
        require(wide.equals(serverReply), "Server preflight lost the detailed size error: " + serverReply);

        var first = Values.box(wide.getAsJsonObject("suggestedFirstPart"));
        require(first.min().equals(wideHeightmap.min()) && wideHeightmap.contains(first.max())
                && first.max().getY() == wideHeightmap.max().getY()
                && Survey.measure(first, "heightmap", 1, pos -> Blocks.AIR.defaultBlockState())
                        .get("ok").getAsBoolean(),
                "The first suggested slice could not be read at the original sampling step: " + wide);

        BlockBox extreme = BlockBox.of(new BlockPos(Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE),
                new BlockPos(Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE));
        var huge = Survey.measure(extreme, "summary", 1, pos -> {
            throw new AssertionError("Overflow-range survey read a block");
        });
        require(huge.getAsJsonArray("requestedSize").toString().equals("[4294967296,4294967296,4294967296]")
                && huge.get("requestedVolume").getAsBigInteger().toString().equals("79228162514264337593543950336"),
                "Volume diagnostics overflowed on extreme coordinates: " + huge);

        var exactArgs = sectionArgs(tooLarge);
        exactArgs.addProperty("offset", 32_768);
        var scan = ExactSurvey.begin(player, exactArgs, Map.of());
        require(!scan.advance(player, () -> false, null).join(), "Final section cell needed another window");
        var last = scan.finish();
        require(last.get("ok").getAsBoolean() && last.get("totalCells").getAsLong() == 32_769
                && last.get("offset").getAsLong() == 32_768 && !last.has("nextOffset"),
                "Section did not retain the entire range beyond a single window: " + last);
        var runs = last.getAsJsonArray("runs");
        require(runs.size() == 1 && runs.get(0).getAsJsonArray().get(0).getAsInt() == tooLarge.max().getX()
                && runs.get(0).getAsJsonArray().get(3).getAsInt() == 1,
                "Section cursor missed the final cell: " + last);

        BlockBox longRow = BlockBox.of(BlockPos.ZERO, new BlockPos(1_024, 0, 0));
        var chunkLimit = Survey.measure(longRow, "clearance", 1, pos -> {
            throw new AssertionError("Exact survey over the chunk budget must ask to split before reading blocks.");
        });
        require("chunk_limit".equals(chunkLimit.get("error").getAsString())
                && Values.box(chunkLimit.getAsJsonObject("suggestedFirstPart")).max().getX() == 1_023,
                "Exact survey did not suggest a box within the chunk limit: " + chunkLimit);
        var chunks = new HashSet<Integer>();
        var sampled = Survey.measure(longRow, "heightmap", 1, pos -> {
            chunks.add(pos.getX() >> 4);
            return Blocks.AIR.defaultBlockState();
        });

        require(sampled.get("ok").getAsBoolean() && sampled.get("step").getAsInt() > 1
                && sampled.get("sampledColumns").getAsInt() <= 256 && chunks.size() <= 64
                && chunks.contains(0) && chunks.contains(64), "Adaptive heightmap lost the chunk budget: " + sampled);
    }

    private static void verifySurveyAccess(ServerLevel level) {
        var player = level.players().getFirst();
        var at = new BlockPos(13, 65, -2);
        var chunk = level.getChunkSource().getChunkNow(at.getX() >> 4, at.getZ() >> 4);
        require(chunk != null && chunk.getBlockState(at).isAir(), "Missing loaded clearance fixture");
        var local = BlockBox.of(at);
        var analysis = new JsonObject();
        analysis.addProperty("op", "analyze");

        try {
            TestAccess.deny(player, AxiomPermission.CHUNK_REQUEST);
            var access = AxiomTool.catalog(player, analysis);
            require(access.get("allowed").getAsBoolean() && !access.get("canRequestChunks").getAsBoolean(),
                    "Catalog conflated loaded analysis with loading chunks: " + access);
            var clearance = WorldSurvey.measure(player, local, "clearance", 1, false).getNow(null);
            require(clearance != null && clearance.get("measurable").getAsBoolean()
                    && clearance.get("clear").getAsLong() == 1, "Loaded read required chunk permission: " + clearance);
            var page = WorldSurvey.readPage(player, local, () -> false).getNow(null);
            require(page != null && page.state(at) == chunk.getBlockState(at),
                    "Loaded scene page tried to request chunks");
        } finally {
            TestAccess.restore();
        }

        var bounds = BlockBox.of(new BlockPos(-32, 40, -96), new BlockPos(63, 120, 32));
        var request = Values.box(bounds);
        request.addProperty("load", false);
        var map = Values.box(BlockBox.of(bounds.min(), bounds.min().offset(64, 0, 64)));
        map.addProperty("mode", "map");
        map.addProperty("load", false);
        map.addProperty("offset", 1);
        var section = ExactSurvey.begin(player, sectionArgs(bounds), Map.of());
        require(section.advance(player, () -> false, null).join(), "Section fixture must cross read windows");
        try {
            denied = new Denial(player, "atelier.read");
            rejectRead(() -> WorldSurvey.measure(player, request, (view, cells) -> {
                throw new AssertionError("An unauthorized overview registered observations");
            }).getNow(null));
            rejectRead(() -> WorldSurvey.measure(player, map, (view, cells) -> {
                throw new AssertionError("An unauthorized map continuation registered observations");
            }).getNow(null));
            rejectRead(() -> section.advance(player, () -> false, (observed, pos) -> {
                throw new AssertionError("An unauthorized section observed " + pos);
            }).getNow(null));

            denied = new Denial(player, "atelier.build");
            require(AxiomTool.catalog(player, analysis).get("allowed").getAsBoolean(),
                    "Axiom analysis required Atelier build permission");
            var fill = new JsonObject();
            fill.addProperty("op", "fill");
            var access = AxiomTool.catalog(player, fill);
            require(!access.get("allowed").getAsBoolean()
                    && access.get("reason").getAsString().contains("atelier.build"),
                    "Catalog lost the actual missing write permission: " + access);
            var clearance = WorldSurvey.measure(player, local, "clearance", 1, false).getNow(null);
            require(clearance != null && clearance.get("clear").getAsLong() == 1,
                    "Build denial blocked a loaded read: " + clearance);
            var edit = new NativeBatch.Edit(at, ObservedBlock.read(chunk, at),
                    BlockImage.of(Blocks.GOLD_BLOCK.defaultBlockState()));
            var result = NativeBatch.submit(player, List.of(edit), () -> true).getNow(null);
            require(result != null && result.failure() == NativeBatch.Failure.ACCESS_CHANGED
                    && result.changes().isEmpty() && result.skipped().containsKey(at)
                    && chunk.getBlockState(at).isAir(),
                    "Build denial dispatched a real edit: " + result);
        } finally {
            denied = null;
        }
    }

    private static void rejectRead(Runnable operation) {
        try {
            operation.run();
        } catch (IllegalArgumentException rejected) {
            require(rejected.getMessage().contains("atelier.read"), "Unexpected read denial: " + rejected.getMessage());
            return;
        }
        throw new AssertionError("A read advanced after Atelier permission was revoked");
    }

    private static void verifyColumnSurveySplits(ServerLevel level) {
        var town = BlockBox.of(new BlockPos(-120, 63, -120), new BlockPos(180, 63, 120));
        var request = Values.box(town);
        request.addProperty("mode", "terrain");
        request.addProperty("load", false);
        var serverError = WorldSurvey.measure(level.players().getFirst(), request, (view, cells) -> {
            throw new AssertionError("An oversized terrain survey registered observations");
        }).join();
        var townPart = firstColumnPart(town, "terrain", "volume_limit", serverError);
        var retry = serverError.getAsJsonObject("suggestedFirstPart").deepCopy();
        retry.addProperty("mode", "terrain");
        retry.addProperty("load", false);
        var retryReply = WorldSurvey.measure(level.players().getFirst(), retry).join();
        require(retryReply.get("ok").getAsBoolean()
                && retryReply.get("columnsMeasured").getAsLong() == columnCount(townPart),
                "The server rejected the town's suggested terrain range: " + retryReply);

        for (int maxZ : List.of(128, 127, 120)) {
            var bounds = BlockBox.of(new BlockPos(-64, 59, -128), new BlockPos(64, 59, maxZ));
            var report = Survey.measure(bounds, "terrain", 1, pos -> {
                throw new AssertionError("An oversized terrain survey read a block");
            });
            var part = firstColumnPart(bounds, "terrain", maxZ == 120 ? "chunk_limit" : "volume_limit", report);
            var terrain = Survey.measure(part, "terrain", 1, pos -> Blocks.STONE.defaultBlockState());
            require(terrain.get("ok").getAsBoolean() && terrain.get("unknownColumns").getAsInt() == 0
                    && terrain.get("groundColumnsMeasured").getAsLong() == columnCount(part),
                    "The suggested terrain range did not measure every column: " + terrain);
        }

        var corridor = BlockBox.of(new BlockPos(-19, 58, -33), new BlockPos(47, 66, 32));
        var options = new JsonObject();
        options.addProperty("requiredHeight", 9);
        var error = Survey.measure(corridor, "corridor", 1, pos -> {
            throw new AssertionError("An oversized corridor survey read a block");
        }, options);
        var part = firstColumnPart(corridor, "corridor", "volume_limit", error);
        var passage = Survey.measure(part, "corridor", 1, pos -> pos.equals(part.max())
                ? Blocks.STONE.defaultBlockState()
                : Blocks.AIR.defaultBlockState(), options);
        require(passage.get("ok").getAsBoolean() && passage.get("columnsMeasured").getAsLong() == columnCount(part)
                && passage.get("requiredHeight").getAsInt() == 9 && passage.get("failedColumns").getAsInt() == 1
                && !passage.get("allPass").getAsBoolean(),
                "The suggested corridor lost its top obstruction: " + passage);

        var connectivity = Survey.measure(corridor, "connectivity", 1, pos -> {
            throw new AssertionError("An oversized connectivity survey read a block");
        });
        require(!connectivity.has("suggestedFirstPart"), "Connectivity suggested a partial search: " + connectivity);
        var tooTall = Survey.measure(BlockBox.of(BlockPos.ZERO, new BlockPos(0, 32_768, 0)), "corridor", 1, pos -> {
            throw new AssertionError("An oversized column survey read a block");
        });
        require(!tooTall.has("suggestedFirstPart"), "Corridor suggested an incomplete column: " + tooTall);
    }

    private static BlockBox firstColumnPart(BlockBox bounds, String mode, String error, JsonObject result) {
        require(!result.get("ok").getAsBoolean() && result.get("error").getAsString().equals(error)
                && result.has("suggestedFirstPart"),
                "Expected a reusable " + mode + " range after " + error + ": " + result);
        var part = Values.box(result.getAsJsonObject("suggestedFirstPart"));
        long chunkColumns = (part.max().getX() >> 4) - (part.min().getX() >> 4) + 1L;
        long chunkRows = (part.max().getZ() >> 4) - (part.min().getZ() >> 4) + 1L;
        long height = part.max().getY() - part.min().getY() + 1L;
        require(part.min().equals(bounds.min()) && bounds.contains(part.max())
                && part.max().getY() == bounds.max().getY() && columnCount(part) * height <= 32_768
                && chunkColumns * chunkRows <= 64,
                "Suggested " + mode + " range failed the origin, full-height, or size check: " + result);
        return part;
    }

    private static long columnCount(BlockBox box) {
        return ((long) box.max().getX() - box.min().getX() + 1) * ((long) box.max().getZ() - box.min().getZ() + 1);
    }

    private static void verifySpatialMeasurements() {
        BlockBox corridor = BlockBox.of(BlockPos.ZERO, new BlockPos(8, 5, 1));
        JsonObject options = new JsonObject();
        options.addProperty("detail", true);
        options.addProperty("requiredHeight", 6);
        JsonObject passage = Survey.measure(corridor, "corridor", 1, pos -> {
            if ((pos.getX() == 0 || pos.getX() == 8) && pos.getY() == 4) {
                return Blocks.STONE.defaultBlockState();
            }

            return Blocks.AIR.defaultBlockState();
        }, options);
        require(!passage.get("allPass").getAsBoolean() && passage.get("failedColumns").getAsInt() == 4,
                "Two side decorations in both rows must fail the full-width passage: " + passage);
        JsonObject first = passage.getAsJsonArray("columns").get(0).getAsJsonObject();
        require(first.get("clearHeight").getAsInt() == 4
                && first.getAsJsonArray("blocker").toString().equals("[0,4,0]"),
                "Passage omitted the actual obstruction and height: " + passage);
        JsonObject uncertain = Survey.measure(BlockBox.of(BlockPos.ZERO, new BlockPos(0, 2, 0)),
                "corridor", 1, pos -> pos.getY() == 1 ? null : Blocks.AIR.defaultBlockState(), new JsonObject());
        require(uncertain.get("unknownColumns").getAsInt() == 1 && !uncertain.get("allPass").getAsBoolean(),
                "Unknown passage must not pass: " + uncertain);

        BlockBox line = BlockBox.of(BlockPos.ZERO, new BlockPos(2, 0, 0));
        JsonObject route = new JsonObject();
        JsonArray start = new JsonArray();
        start.add(0);
        start.add(0);
        start.add(0);
        JsonArray end = new JsonArray();
        end.add(2);
        end.add(0);
        end.add(0);
        route.add("start", start);
        route.add("end", end);
        route.addProperty("detail", true);
        JsonObject blocked = Survey.measure(line, "connectivity", 1,
                pos -> pos.getX() == 1 ? Blocks.STONE.defaultBlockState() : Blocks.AIR.defaultBlockState(), route);
        require(blocked.get("status").getAsString().equals("disconnected"), "Wall joined paths: " + blocked);
        JsonObject missing = Survey.measure(line, "connectivity", 1,
                pos -> pos.getX() == 1 ? null : Blocks.AIR.defaultBlockState(), route);
        require(missing.get("status").getAsString().equals("unknown"), "Unknown path was decided: " + missing);
        JsonObject connected = Survey.measure(line, "connectivity", 1, pos -> Blocks.AIR.defaultBlockState(), route);
        require(connected.get("pathLength").getAsInt() == 2 && connected.getAsJsonArray("path").size() == 3,
                "Connected route did not give its complete path: " + connected);

        BlockBox cube = BlockBox.of(BlockPos.ZERO, new BlockPos(2, 2, 2));
        JsonObject cavity = Survey.measure(cube, "cavities", 1,
                pos -> pos.equals(new BlockPos(1, 1, 1))
                        ? Blocks.AIR.defaultBlockState()
                        : Blocks.STONE.defaultBlockState());
        require(cavity.get("enclosed").getAsInt() == 1, "Sealed underground cell was missed: " + cavity);
        JsonObject uncertainCavity = Survey.measure(cube, "cavities", 1,
                pos -> pos.equals(new BlockPos(1, 1, 1))
                        ? Blocks.AIR.defaultBlockState()
                        : pos.equals(new BlockPos(1, 1, 0)) ? null : Blocks.STONE.defaultBlockState());
        require(uncertainCavity.get("unknownComponents").getAsInt() == 1,
                "Unknown neighbor must prevent an enclosure claim: " + uncertainCavity);

        JsonObject terrainOptions = new JsonObject();
        terrainOptions.addProperty("detail", true);
        terrainOptions.addProperty("referenceY", 1);
        BlockBox ground = BlockBox.of(BlockPos.ZERO, new BlockPos(1, 4, 0));
        Function<BlockPos, BlockState> trees = pos -> {
            if (pos.getY() == 0 || (pos.getX() == 1 && pos.getY() == 1)) {
                return Blocks.DIRT.defaultBlockState();
            }

            if (pos.getX() == 0 && pos.getY() == 1) {
                return Blocks.WATER.defaultBlockState();
            }
            if (pos.getX() == 0 && pos.getY() == 3) {
                return Blocks.OAK_LEAVES.defaultBlockState();
            }

            return Blocks.AIR.defaultBlockState();
        };
        JsonObject terrain = Survey.measure(ground, "terrain", 1, trees, terrainOptions);
        JsonObject overview = Survey.measure(ground, "summary", 1, trees).getAsJsonObject("terrain");
        require(overview.getAsJsonObject("groundY").get("min").getAsInt() == 0
                && overview.getAsJsonObject("groundY").get("max").getAsInt() == 1
                && overview.getAsJsonObject("waterSurfaceY").get("max").getAsInt() == 1
                && overview.getAsJsonObject("canopyY").get("max").getAsInt() == 3
                && overview.getAsJsonObject("topY").get("max").getAsInt() == 3,
                "Summary misclassified a tree " + overview);
        var partial = Survey.measure(ground, "summary", 1, pos -> pos.getY() == 2 ? null : trees.apply(pos))
                .getAsJsonObject("terrain");
        require(partial.getAsJsonObject("groundY").get("unknownColumns").getAsInt() == 2
                && partial.getAsJsonObject("groundY").get("min").isJsonNull()
                && partial.getAsJsonObject("canopyY").get("unknownColumns").getAsInt() == 1
                && partial.getAsJsonObject("canopyY").get("max").getAsInt() == 3,
                "Unread ground leaked past a gap " + partial);
        JsonObject column = terrain.getAsJsonArray("columns").get(0).getAsJsonObject();
        require(column.get("groundY").getAsInt() == 0 && column.get("waterY").getAsInt() == 1
                && column.get("canopyY").getAsInt() == 3,
                "Water, canopy and ground were conflated: " + terrain);
        require(terrain.get("maxAbsoluteRise").getAsInt() == 1 && terrain.get("fillCells").getAsLong() == 1,
                "Terrain rise or reference difference was lost: " + terrain);
    }

    private static void verifyWalking() {
        var start = new BlockPos(-2, 0, 0);
        var end = new BlockPos(2, 0, 0);
        var bounds = BlockBox.of(new BlockPos(-2, 0, -1), new BlockPos(2, 4, 1));
        var options = Values.box(BlockBox.of(start, end));
        options.addProperty("detail", true);
        var stone = Blocks.STONE.defaultBlockState();
        var air = Blocks.AIR.defaultBlockState();
        var level = Survey.measure(bounds, "walk", 1, pos -> pos.getY() == 0 ? stone : air, options);
        require(level.get("connected").getAsBoolean() && level.get("steps").getAsInt() == 4
                && level.getAsJsonArray("from").toString().equals("[-2,0,0]")
                && level.getAsJsonArray("to").toString().equals("[2,0,0]")
                && level.getAsJsonObject("bounds").getAsJsonArray("max").toString().equals("[2,4,1]"),
                "Standing positions on the open floor did not connect: " + level);

        record Endpoint(BlockPos to, BlockPos at, BlockState state, String reason) {
        }
        for (var issue : List.of(new Endpoint(end.above(), end.above(), air, "no_full_floor"),
                new Endpoint(end, end.above(), stone, "foot_obstruction"),
                new Endpoint(end, end.above(2), stone, "head_obstruction"),
                new Endpoint(end, end, null, "unread"))) {
            var result = Survey.measure(bounds, "walk", 1,
                    pos -> pos.equals(issue.at()) ? issue.state() : pos.getY() == 0 ? stone : air,
                    Values.box(BlockBox.of(start, issue.to())));
            var obstacle = result.getAsJsonArray("obstacles").get(0).getAsJsonObject();
            boolean unread = issue.state() == null;
            require(result.get("status").getAsString().equals(unread ? "unknown" : "disconnected")
                    && (unread ? result.get("connected").isJsonNull() : !result.get("connected").getAsBoolean())
                    && Values.point(obstacle, "at").equals(issue.at())
                    && issue.reason().equals(obstacle.get("reason").getAsString()),
                    "Wrong walk endpoint diagnosis for " + issue + ": " + result);
        }

        var blocked = Survey.measure(bounds, "walk", 1, pos -> pos.getY() == 0
                || (pos.getX() == 0 && pos.getY() <= 2) ? stone : air, options);
        require(blocked.get("status").getAsString().equals("disconnected") && !blocked.get("connected").getAsBoolean()
                && blocked.getAsJsonArray("nearest").toString().equals("[-1,0,0]")
                && blocked.getAsJsonArray("obstacles").toString().contains("[0,1,0]"),
                "Walking crossed a two-block barrier or lost the nearest obstruction: " + blocked);
        var detour = Survey.measure(bounds, "walk", 1, pos -> pos.getY() == 0
                || (pos.getX() == 0 && pos.getZ() == 0 && pos.getY() <= 2) ? stone : air, options);
        require(detour.get("connected").getAsBoolean() && detour.get("steps").getAsInt() == 6
                && detour.get("extraSteps").getAsInt() == 2,
                "Walking failed to find a short detour around the barrier: " + detour);

        var missing = Survey.measure(bounds, "walk", 1, pos -> pos.getY() != 0
                ? air
                : pos.getX() == 0 ? null : stone, options);
        require(missing.get("status").getAsString().equals("unknown") && missing.get("connected").isJsonNull()
                && missing.get("unknownCells").getAsInt() > 0,
                "Missing floor was treated as passable or a proven barrier: " + missing);
        var proven = Survey.measure(bounds, "walk", 1, pos -> pos.getY() != 0
                ? air
                : pos.getX() == 0 && pos.getZ() == 0 ? null : stone, options);
        require(proven.get("connected").getAsBoolean() && proven.get("steps").getAsInt() == 6,
                "Missing floor obscured a fully known detour: " + proven);

        var narrow = BlockBox.of(start, end.above(4));
        for (var partial : List.of(Blocks.OAK_FENCE, Blocks.COBBLESTONE_WALL, Blocks.STONE_SLAB)) {
            var raised = Survey.measure(narrow, "walk", 1, pos -> pos.getY() == 0
                    ? stone
                    : pos.getX() == 0 && pos.getY() == 1 ? partial.defaultBlockState() : air, options);
            require(!raised.get("connected").getAsBoolean(), "A partial collision shape became a full step: " + raised);
        }

        options.add("to", Values.point(end.above()));
        for (var facing : List.of(Direction.EAST, Direction.WEST)) {
            var stair = Blocks.OAK_STAIRS.defaultBlockState()
                    .setValue(StairBlock.FACING, facing);
            for (boolean reverse : List.of(true, false)) {
                var route = options.deepCopy();
                if (reverse) {
                    route.add("from", Values.point(end.above()));
                    route.add("to", Values.point(start));
                }

                var crossing = Survey.measure(narrow, "walk", 1, pos -> pos.getY() == 0
                        ? stone
                        : pos.getY() != 1 || pos.getX() < 0 ? air : pos.getX() == 0 ? stair : stone, route);
                require(crossing.get("connected").getAsBoolean() == (facing == Direction.EAST),
                        "Stair facing ignored " + crossing);
            }
        }

        var up = Survey.measure(narrow, "walk", 1,
                pos -> (pos.getX() >= 0 ? pos.getY() <= 1 : pos.getY() == 0) ? stone : air, options);
        var ceiling = Survey.measure(narrow, "walk", 1, pos -> (pos.getX() >= 0
                ? pos.getY() <= 1
                : pos.getY() == 0 || (pos.getX() == -1 && pos.getY() == 3)) ? stone : air, options);
        require(up.get("connected").getAsBoolean() && !ceiling.get("connected").getAsBoolean()
                && ceiling.getAsJsonArray("obstacles").toString().contains("step_headroom"),
                "One-level step was not checked for takeoff headroom: " + up + " " + ceiling);

        var tooLarge = Survey.measure(BlockBox.of(start, new BlockPos(32_768, 2, 0)), "walk", 1, pos -> {
            throw new AssertionError("Over-limit walk read a block");
        }, options);
        require(tooLarge.get("error").getAsString().equals("volume_limit"), "Unbounded walk was accepted: " + tooLarge);
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
