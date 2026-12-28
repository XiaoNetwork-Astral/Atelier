package me.bluefunny.atelier.survey;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.function.Function;

import com.google.gson.JsonObject;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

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
        assertEquals(size - 1, request.observed().stream().mapToInt(java.util.Set::size).sum());
    }

    @Test
    void exactStatePagesUseTheActualReplyBudgetAndNeverAcknowledgeLookahead() {
        var min = new BlockPos(1000, 0, 0);
        Function<BlockPos, BlockState> blocks = pos -> (pos.getX() % 2 == 0 ? Blocks.AIR : Blocks.STONE)
                .defaultBlockState();
        var small = new ExactSurvey(BlockBox.of(min, min.east(1549)), "section", new JsonObject(), Map.of(),
                null, null);
        var full = scan(small, blocks);
        assertFalse(full.has("nextOffset"));
        assertEquals(1550, full.getAsJsonArray("runs").size());
        assertTrue(full.toString().length() <= Survey.MAX_RESPONSE_CHARS);

        var line = BlockBox.of(min, min.east(5999));
        var options = new JsonObject();
        int cursor = 0;
        while (cursor < 6000) {
            options.addProperty("offset", cursor);
            var request = new ExactSurvey(line, "section", options, Map.of(), null, null);
            var reply = scan(request, blocks);
            assertTrue(reply.toString().length() <= Survey.MAX_RESPONSE_CHARS);
            var runs = reply.getAsJsonArray("runs");
            assertTrue(runs.size() > 0);
            int end = cursor + runs.size();
            assertEquals(min.getX() + cursor, runs.get(0).getAsJsonArray().get(0).getAsInt());
            assertEquals(runs.size(), request.observed().stream().mapToInt(java.util.Set::size).sum());
            assertTrue(request.observed().stream().anyMatch(cells -> cells.contains(min.east(end - 1))));
            assertFalse(request.observed().stream().anyMatch(cells -> cells.contains(min.east(end))));
            assertEquals(end, reply.has("nextOffset") ? reply.get("nextOffset").getAsInt() : 6000);
            cursor = end;
        }
        assertEquals(6000, cursor);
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
