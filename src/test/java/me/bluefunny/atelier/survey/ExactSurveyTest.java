package me.bluefunny.atelier.survey;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import com.google.gson.JsonObject;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import net.minecraft.SharedConstants;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.Half;

import me.bluefunny.atelier.protocol.Values;

final class ExactSurveyTest {
    @BeforeAll
    static void initializeBlocks() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static JsonObject scan(ExactSurvey scan, Function<BlockPos, BlockState> read) {
        while (scan.accept(scan.next(), read)) {
            // The test source has no asynchronous chunk loading.
        }
        return scan.finish();
    }

    private static ExactSurvey section(BlockBox bounds, JsonObject options) {
        return new ExactSurvey(bounds, "section", options, Map.of(), null, null);
    }

    private static BlockPos sectionCell(BlockBox bounds, int index) {
        return bounds.min().offset(index % bounds.sizeX(), index / bounds.sizeX() / bounds.sizeZ(),
                index / bounds.sizeX() % bounds.sizeZ());
    }

    private static JsonObject assertSectionRoundTrip(BlockBox bounds, Function<BlockPos, BlockState> read) {
        var request = section(bounds, new JsonObject());
        var reply = scan(request, read);
        assertTrue(reply.get("ok").getAsBoolean(), reply::toString);
        assertFalse(reply.has("nextOffset"));
        assertEquals(Values.point(bounds.min()), reply.getAsJsonObject("bounds").get("min"));
        assertEquals(Values.point(bounds.max()), reply.getAsJsonObject("bounds").get("max"));
        int size = bounds.sizeX() * bounds.sizeY() * bounds.sizeZ();
        int index = 0;
        int unknown = 0;
        var observed = request.observed();
        for (var item : reply.getAsJsonArray("runs")) {
            var run = item.getAsJsonArray();
            assertEquals(5, run.size());
            var start = sectionCell(bounds, index);
            assertEquals(start.getX(), run.get(0).getAsInt());
            assertEquals(start.getY(), run.get(1).getAsInt());
            assertEquals(start.getZ(), run.get(2).getAsInt());
            int length = run.get(3).getAsInt();
            assertTrue(length > 0 && length <= size - index, run::toString);
            String encoded = run.get(4).getAsString();
            for (int i = 0; i < length; i++, index++) {
                var pos = sectionCell(bounds, index);
                var state = read.apply(pos);
                assertEquals(state == null ? "?" : BlockStateParser.serialize(state), encoded, pos::toString);
                assertEquals(state != null, observed.stream().anyMatch(cells -> cells.contains(pos)), pos::toString);
                if (state == null) {
                    unknown++;
                }
            }
        }
        assertEquals(size, index);
        var volume = reply.getAsJsonObject("volume");
        assertEquals(size, volume.get("requested").getAsInt());
        assertEquals(unknown, volume.get("unknown").getAsInt());
        assertEquals(size - unknown, volume.get("known").getAsInt());
        assertEquals(size - unknown, observed.stream().mapToInt(Set::size).sum());
        return reply;
    }

    @Test
    void sectionDistinguishesUnknownFromKnownAir() {
        var bounds = BlockBox.of(BlockPos.ZERO, BlockPos.ZERO.east());
        var reply = assertSectionRoundTrip(bounds, pos -> pos.equals(BlockPos.ZERO)
                ? null
                : Blocks.AIR.defaultBlockState());
        var runs = reply.getAsJsonArray("runs");
        assertEquals(2, runs.size());
        assertEquals("?", runs.get(0).getAsJsonArray().get(4).getAsString());
        assertEquals("minecraft:air", runs.get(1).getAsJsonArray().get(4).getAsString());
    }

    @Test
    void sectionRoundTripsExactStatesAcrossRowsAndLayers() {
        var bounds = BlockBox.of(new BlockPos(-4, 60, 7), new BlockPos(3, 67, 14));
        var air = Blocks.AIR.defaultBlockState();
        var stairs = Blocks.OAK_STAIRS.defaultBlockState();
        var full = assertSectionRoundTrip(bounds, pos -> air);
        var runs = full.getAsJsonArray("runs");
        assertEquals(1, runs.size());
        assertEquals(512, runs.get(0).getAsJsonArray().get(3).getAsInt());
        assertTrue(full.has("runFields"));
        assertTrue(full.get("traversal").getAsString().contains("x fastest"));

        assertTrue(BlockStateParser.serialize(stairs).contains("["));
        assertSectionRoundTrip(bounds, pos -> {
            int index = (pos.getY() - 60) * 64 + (pos.getZ() - 7) * 8 + pos.getX() + 4;
            return index % 7 == 0 ? null : index % 3 == 0 ? stairs : air;
        });

        for (var layered : List.of(
                BlockBox.of(new BlockPos(12, 72, -3), new BlockPos(18, 80, 19)),
                BlockBox.of(new BlockPos(5, 78, -10), new BlockPos(26, 91, -4)))) {
            var reply = assertSectionRoundTrip(layered, pos -> {
                if (pos.getY() == layered.min().getY() + 1 && pos.getZ() == layered.min().getZ()) {
                    return null;
                }
                return pos.getY() < layered.min().getY() + 3 ? Blocks.STONE.defaultBlockState() : air;
            });
            assertEquals(4, reply.getAsJsonArray("runs").size());
            assertEquals(layered.sizeX(), reply.getAsJsonObject("volume").get("unknown").getAsInt());
        }
    }

    @Test
    void sectionCrossesReadWindowWithRoomForMoreRuns() {
        var min = new BlockPos(-256, 0, 0);
        Function<BlockPos, BlockState> alternating = pos -> (pos.getX() % 2 == 0 ? Blocks.STONE : Blocks.AIR)
                .defaultBlockState();
        var withinWindow = assertSectionRoundTrip(BlockBox.of(min, min.east(511)), alternating);
        assertEquals(512, withinWindow.getAsJsonArray("runs").size());
        var bounds = BlockBox.of(min, min.east(512));
        var acrossWindows = assertSectionRoundTrip(bounds, alternating);
        assertEquals(513, acrossWindows.getAsJsonArray("runs").size());

        var options = new JsonObject();
        options.addProperty("offset", 512);
        var request = section(bounds, options);
        var last = scan(request, alternating);
        assertEquals(512, last.get("offset").getAsInt());
        assertFalse(last.has("nextOffset"));
        var runs = last.getAsJsonArray("runs");
        assertEquals(1, runs.size());
        assertEquals(256, runs.get(0).getAsJsonArray().get(0).getAsInt());
        assertEquals(Set.of(bounds.max()), request.observed().getFirst());

        for (int invalid : List.of(-1, 513)) {
            options.addProperty("offset", invalid);
            assertThrows(IllegalArgumentException.class, () -> section(bounds, options));
        }
    }

    @Test
    void aLongRunCrossesEveryWindowButGrantsNoReadForAProjectedCell() {
        var box = BlockBox.of(new BlockPos(-8, 0, -16), new BlockPos(1016, 3, 17));
        var projection = Map.of(BlockPos.ZERO, Blocks.STONE.defaultBlockState());
        var request = new ExactSurvey(box, "section", new JsonObject(), projection, null, null);
        var reply = scan(request, pos -> Blocks.STONE.defaultBlockState());
        int size = 1025 * 4 * 34;
        assertFalse(reply.has("nextOffset"));
        assertEquals(1, reply.getAsJsonArray("runs").size());
        assertEquals(size, reply.getAsJsonArray("runs").get(0).getAsJsonArray().get(3).getAsInt());
        assertFalse(request.observed().stream().anyMatch(cells -> cells.contains(BlockPos.ZERO)));
        assertEquals(size - 1, request.observed().stream().mapToInt(Set::size).sum());
    }

    @Test
    void exactStatePagesUseTheActualReplyBudgetAndNeverAcknowledgeLookahead() {
        var min = new BlockPos(1000, 0, 0);
        Function<BlockPos, BlockState> blocks = pos -> (pos.getX() % 2 == 0 ? Blocks.AIR : Blocks.STONE)
                .defaultBlockState();
        var small = section(BlockBox.of(min, min.east(1549)), new JsonObject());
        var full = scan(small, blocks);
        assertFalse(full.has("nextOffset"));
        assertEquals(1550, full.getAsJsonArray("runs").size());
        assertTrue(full.toString().length() <= Survey.MAX_RESPONSE_CHARS);

        var line = BlockBox.of(min, min.east(5999));
        var options = new JsonObject();
        int cursor = 0;
        while (cursor < 6000) {
            options.addProperty("offset", cursor);
            var request = section(line, options);
            var reply = scan(request, blocks);
            assertTrue(reply.toString().length() <= Survey.MAX_RESPONSE_CHARS);
            assertEquals(cursor, reply.get("offset").getAsInt());
            var runs = reply.getAsJsonArray("runs");
            assertTrue(runs.size() > 0);
            int end = cursor + runs.size();
            assertEquals(min.getX() + cursor, runs.get(0).getAsJsonArray().get(0).getAsInt());
            assertEquals(runs.size(), request.observed().stream().mapToInt(Set::size).sum());
            assertTrue(request.observed().stream().anyMatch(cells -> cells.contains(min.east(end - 1))));
            assertFalse(request.observed().stream().anyMatch(cells -> cells.contains(min.east(end))));
            if (end < 6000) {
                assertEquals(end, reply.get("nextOffset").getAsInt());
                assertTrue(reply.get("next").getAsString().contains("offset=nextOffset"));
            } else {
                assertFalse(reply.has("nextOffset"));
            }
            cursor = end;
        }
        assertEquals(6000, cursor);
    }

    @Test
    void matchReportsOnlyDifferencesAndUnknownCellsAcrossWindows() {
        var min = new BlockPos(1022, 0, 0);
        var east = Blocks.OAK_STAIRS.defaultBlockState().setValue(StairBlock.FACING, Direction.EAST);
        var west = east.setValue(StairBlock.FACING, Direction.WEST);
        var wet = east.setValue(BlockStateProperties.WATERLOGGED, true);
        var spruce = Blocks.SPRUCE_STAIRS.defaultBlockState().setValue(StairBlock.FACING, Direction.EAST);
        var states = Map.of(min, east, min.east(), east.setValue(StairBlock.HALF, Half.TOP),
                min.east(2), west, min.east(3), wet, min.east(4), spruce);
        var bounds = BlockBox.of(BlockPos.ZERO, min.east(5));
        String spec = "oak_stairs[facing=east,waterlogged=false]";
        var request = new ExactSurvey(bounds, "match", new JsonObject(), Map.of(), spec,
                state -> state.is(Blocks.OAK_STAIRS) && state.getValue(StairBlock.FACING) == Direction.EAST
                        && !state.getValue(BlockStateProperties.WATERLOGGED));
        var reply = scan(request, states::get);
        assertEquals(spec, reply.get("block").getAsString());
        assertEquals(2, reply.get("matched").getAsInt());
        assertEquals(3, reply.get("different").getAsInt());
        assertEquals(1023, reply.get("unknown").getAsInt());
        var differences = reply.getAsJsonArray("differences");
        assertEquals(3, differences.size());
        assertFalse(reply.get("differencesTruncated").getAsBoolean());
        for (int i = 0; i < differences.size(); i++) {
            var pos = min.east(i + 2);
            var cell = differences.get(i).getAsJsonObject();
            assertEquals(Values.point(pos), cell.get("at"));
            assertEquals(BlockStateParser.serialize(states.get(pos)), cell.get("block").getAsString());
        }
        assertEquals(5, request.observed().stream().mapToInt(Set::size).sum());
        assertFalse(request.observed().stream().anyMatch(cells -> cells.contains(bounds.max())));
    }

    @Test
    void matchCapsExamplesWithoutCappingCounts() {
        var bounds = BlockBox.of(new BlockPos(-25, 0, -1), new BlockPos(998, 2, 0));
        var request = new ExactSurvey(bounds, "match", new JsonObject(), Map.of(), "stone",
                state -> state.is(Blocks.STONE));
        var reply = scan(request, pos -> switch (pos.getY()) {
            case 0 -> Blocks.AIR.defaultBlockState();
            case 1 -> Blocks.STONE.defaultBlockState();
            default -> null;
        });
        assertEquals(2048, reply.get("different").getAsInt());
        assertEquals(2048, reply.get("matched").getAsInt());
        assertEquals(2048, reply.get("unknown").getAsInt());
        assertEquals(32, reply.getAsJsonArray("differences").size());
        assertTrue(reply.get("differencesTruncated").getAsBoolean());
    }

    @Test
    void windowedColumnsMatchTheSingleWindowIncludingSeamsAndUnknownCells() {
        var box = BlockBox.of(new BlockPos(-23, 0, -19), new BlockPos(22, 8, 16));
        var options = new JsonObject();
        options.addProperty("referenceY", 2);
        Function<BlockPos, BlockState> source = pos -> {
            if (pos.getX() == 7 && pos.getZ() == -1) {
                return null;
            }
            return (pos.getY() <= Math.floorMod(pos.getX() - pos.getZ(), 6) ? Blocks.STONE : Blocks.AIR)
                    .defaultBlockState();
        };
        for (var mode : List.of("terrain", "corridor", "clearance")) {
            var request = new ExactSurvey(box, mode, options, Map.of(), null, null);
            assertEquals(Survey.measure(box, mode, 1, source, options), scan(request, source), mode);
        }
    }

    @Test
    void terrainDetailContinuationReturnsEveryColumnWithoutLosingTotals() {
        var min = new BlockPos(-23, 0, -21);
        var box = BlockBox.of(min, min.offset(44, 3, 32));
        var options = new JsonObject();
        options.addProperty("detail", true);
        options.addProperty("referenceY", 1);
        var air = Blocks.AIR.defaultBlockState();
        var stone = Blocks.STONE.defaultBlockState();
        Function<BlockPos, BlockState> read = pos -> {
            if (pos.getZ() == min.getZ()) {
                if (pos.getX() == min.getX()) {
                    return null;
                }
                if (pos.getX() == min.getX() + 1) {
                    return air;
                }
            }
            return pos.getY() <= ((pos.getX() + pos.getZ()) & 1) ? stone : air;
        };

        int total = box.sizeX() * box.sizeZ();
        int cursor = 0;
        while (cursor < total) {
            options.addProperty("offset", cursor);
            var request = new ExactSurvey(box, "terrain", options, Map.of(), null, null);
            var result = scan(request, read);
            assertTrue(result.get("ok").getAsBoolean(), result::toString);
            assertTrue(result.toString().length() <= Survey.MAX_RESPONSE_CHARS);
            assertEquals(total, result.get("columnsMeasured").getAsInt());
            assertEquals(total - 2, result.get("groundColumnsMeasured").getAsInt());
            assertEquals(1, result.get("unknownGroundColumns").getAsInt());
            assertEquals(1, result.get("noGroundColumns").getAsInt());
            assertEquals(result.get("measuredAdjacentPairs"), result.get("nonflatAdjacentPairs"));
            assertTrue(result.get("slopeSamplesTruncated").getAsBoolean());
            assertEquals(cursor, result.get("columnOffset").getAsInt());
            var columns = result.getAsJsonArray("columns");
            assertFalse(columns.isEmpty());
            if (cursor == 0) {
                assertTrue(result.has("nextOffset"));
            }
            for (var column : columns) {
                var data = column.getAsJsonObject();
                assertEquals(min.getX() + cursor % box.sizeX(), data.get("x").getAsInt());
                assertEquals(min.getZ() + cursor / box.sizeX(), data.get("z").getAsInt());
                if (cursor == 0) {
                    assertEquals("?", data.get("groundY").getAsString());
                } else if (cursor == 1) {
                    assertTrue(data.get("groundY").isJsonNull());
                }
                cursor++;
            }
            if (cursor < total) {
                assertEquals(cursor, result.get("nextOffset").getAsInt());
            } else {
                assertFalse(result.has("nextOffset"));
            }
        }
        assertEquals(total, cursor);
    }

    @Test
    void verticalMapContinuationKeepsTheLastRowInTheOriginalAxes() {
        var min = new BlockPos(-3, 0, -5);
        var box = BlockBox.of(min, min.offset(0, 16, 255));
        var options = new JsonObject();
        var air = Blocks.AIR.defaultBlockState();
        var stone = Blocks.STONE.defaultBlockState();
        Function<BlockPos, BlockState> read = pos -> {
            if (pos.equals(min)) {
                return null;
            }
            return pos.getY() == min.getY() ? air : stone;
        };

        var first = Survey.measure(box, "map", 1, read, options);
        assertEquals(4352, first.get("totalCells").getAsInt());
        assertEquals(4096, first.get("sampledCells").getAsInt());
        assertEquals(256, first.get("remainingCells").getAsInt());
        assertEquals(1, first.get("nextOffset").getAsInt());
        assertEquals(Values.point(min.above()), first.getAsJsonObject("bounds").get("min"));

        options.add("offset", first.get("nextOffset"));
        var last = Survey.measure(box, "map", 1, read, options);
        assertEquals(first.get("requestedBounds"), last.get("requestedBounds"));
        assertEquals(Values.point(box.max()), last.getAsJsonObject("requestedBounds").get("max"));
        assertEquals(Values.point(min), last.get("origin"));
        assertEquals("south,down", last.get("right,down").getAsString());
        var rows = last.getAsJsonArray("rows");
        assertEquals(1, rows.size());
        assertEquals("?" + ".".repeat(255), rows.get(0).getAsString());
        assertEquals(255, last.get("airWidth").getAsInt());
        assertEquals(1, last.get("airHeight").getAsInt());
        assertEquals(255, last.getAsJsonObject("volume").get("known").getAsInt());
        assertEquals(1, last.getAsJsonObject("volume").get("unknown").getAsInt());
        assertEquals(0, last.get("remainingCells").getAsInt());
        assertFalse(last.has("nextOffset"));
    }

    @Test
    void cavityExamplesCannotCrowdOutExactCounts() {
        var box = BlockBox.of(new BlockPos(-30, 0, -30), new BlockPos(19, 0, 19));
        var options = new JsonObject();
        options.addProperty("detail", true);
        var reply = Survey.measure(box, "cavities", 1, p -> ((p.getX() + p.getZ()) & 1) == 0
                ? Blocks.AIR.defaultBlockState()
                : Blocks.STONE.defaultBlockState(), options);
        assertEquals(1250, reply.get("components").getAsInt());
        assertEquals(1250, reply.get("touchingBoundary").getAsInt());
        assertEquals(0, reply.get("unknownCells").getAsInt());
        assertTrue(reply.get("samplesTruncated").getAsBoolean());
        assertTrue(reply.getAsJsonArray("samples").size() < 1024);
        assertTrue(reply.toString().length() <= Survey.MAX_RESPONSE_CHARS);
    }

    @Test
    void connectivityAndCavitiesCrossWindowSeamsWithoutInventingExits() {
        var box = BlockBox.of(BlockPos.ZERO, new BlockPos(4700, 2, 2));
        var options = new JsonObject();
        options.add("start", Values.point(new BlockPos(1, 1, 1)));
        options.add("end", Values.point(new BlockPos(4699, 1, 1)));
        for (var mode : List.of("cavities", "connectivity")) {
            var search = new AirSearch(box, mode, options, true);
            var windows = new BlockWindows(box, 1024);
            while (windows.hasNext()) {
                search.add(windows.next(), p -> p.getY() == 1 && p.getZ() == 1 && p.getX() > 0 && p.getX() < 4700
                        ? Blocks.AIR.defaultBlockState()
                        : Blocks.STONE.defaultBlockState());
            }
            while (search.advance()) {
                // The frontier and the backtrace can each span many work slices.
            }
            if (mode.equals("cavities")) {
                assertEquals(1, search.result().get("enclosed").getAsInt());
                assertEquals(0, search.result().get("touchingBoundary").getAsInt());
            } else {
                assertEquals("connected", search.result().get("status").getAsString());
                assertEquals(4698, search.result().get("pathLength").getAsInt());
                assertTrue(search.result().get("pathTruncated").getAsBoolean());
            }
        }
    }

    @Test
    void walkBacktracksAcrossQueuePagesAndChangingElevationsInBothDirections() {
        var box = BlockBox.of(new BlockPos(-2304, 0, 0), new BlockPos(2304, 3, 0));
        var west = new BlockPos(-2304, 0, 0);
        var east = new BlockPos(2304, 0, 0);
        for (boolean reverse : new boolean[]{true, false}) {
            var args = new JsonObject();
            args.add("from", Values.point(reverse ? east : west));
            args.add("to", Values.point(reverse ? west : east));
            var result = Walkability.measure(box, pos -> pos.getY() == (pos.getX() & 1)
                    ? Blocks.STONE.defaultBlockState()
                    : Blocks.AIR.defaultBlockState(), args);
            assertEquals("connected", result.get("status").getAsString());
            assertEquals(4608, result.get("steps").getAsInt());
        }
    }
}
