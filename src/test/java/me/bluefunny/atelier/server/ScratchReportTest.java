package me.bluefunny.atelier.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Blocks;

final class ScratchReportTest {
    @BeforeAll
    static void initializeBlocks() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void pulsesSurviveAndTheTailResumesAtTheRightCellInAFilteredPage() {
        var box = BlockBox.of(BlockPos.ZERO, new BlockPos(320, 0, 0));
        var report = new ScratchReport(box);
        for (int frame = 0; frame < 64; frame++) {
            var block = frame % 2 == 0 ? Blocks.STONE : Blocks.AIR;
            report.changed(BlockPos.ZERO, frame, block.defaultBlockState());
        }
        for (int x = 0; x <= 320; x++) {
            report.changed(new BlockPos(x, 0, 0), 64, Blocks.STONE.defaultBlockState());
        }
        report.changed(BlockPos.ZERO, 65, Blocks.GLASS.defaultBlockState());

        var first = new JsonObject();
        report.updates(first, box, 0);
        var trace = first.getAsJsonArray("updates");
        assertEquals(256, trace.size());
        assertEquals("0 0, 0, 0 minecraft:stone", trace.get(0).getAsString());
        assertEquals("1 0, 0, 0 minecraft:air", trace.get(1).getAsString());
        assertEquals("65 0, 0, 0 minecraft:glass", trace.get(64).getAsString());
        var history = first.getAsJsonObject("updateHistory");
        assertEquals("snapshot_refresh", history.get("scope").getAsString());
        assertEquals("first_64_then_latest_per_cell", history.get("retention").getAsString());
        assertEquals(1, history.get("coalesced").getAsLong());
        var last = new JsonObject();
        report.updates(last, box, first.get("nextUpdateOffset").getAsLong());
        assertEquals(129, last.getAsJsonArray("updates").size());
        assertFalse(last.has("nextUpdateOffset"));
        assertEquals(history, last.getAsJsonObject("updateHistory"));

        var filtered = new JsonObject();
        report.updates(filtered, BlockBox.of(new BlockPos(1, 0, 0), box.max()), 319);
        assertEquals("64 320, 0, 0 minecraft:stone", filtered.getAsJsonArray("updates").get(0).getAsString());
        assertEquals(history, filtered.getAsJsonObject("updateHistory"));

        report.clear();
        report.updates(first, box, 0);
        assertTrue(first.getAsJsonArray("updates").isEmpty());
        assertFalse(first.has("nextUpdateOffset"));
        assertEquals(0, first.getAsJsonObject("updateHistory").get("coalesced").getAsLong());
    }
}
