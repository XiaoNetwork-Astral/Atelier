package me.bluefunny.atelier.camera;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;

class ScenePlanTest {
    @Test
    void retainsDenseSmallCapturesAndRetilesAnOversizedReply() {
        var area = BlockBox.of(new BlockPos(-17, 64, -17), new BlockPos(16, 114, 16));
        assertEquals(List.of(area), ScenePlan.tiles(List.of(area), area, List.of(), true));
        var smaller = ScenePlan.tiles(List.of(area), area, List.of(), false);
        assertTrue(smaller.size() > 1);
        assertTrue(smaller.stream().allMatch(tile -> ScenePlan.volume(tile) <= 16384));
        assertTrue(ScenePlan.uncovered(area, smaller).isEmpty());
    }

    @Test
    void stitchesSeparatedRegionsWithoutFillingTheGap() {
        var first = BlockBox.of(new BlockPos(-16, 64, -5), new BlockPos(-5, 77, 5));
        var second = BlockBox.of(new BlockPos(160, 65, -5), new BlockPos(170, 75, 5));
        var regions = List.of(first, second);
        var area = ScenePlan.enclosing(regions);
        var sampled = ScenePlan.tiles(regions, area, List.of(), true);
        assertEquals(regions, sampled);
        var missing = ScenePlan.uncovered(area, sampled);
        assertTrue(missing.stream().anyMatch(tile -> tile.contains(new BlockPos(0, 68, 0))));
        assertEquals(ScenePlan.volume(area), ScenePlan.volume(first) + ScenePlan.volume(second)
                + missing.stream().mapToLong(ScenePlan::volume).sum());
    }

    @Test
    void samplesDistantActionCoordinatesWithinABoundedBudget() {
        var start = new BlockPos(-29999900, 64, -29999900);
        var end = new BlockPos(29999900, 319, 29999900);
        var area = BlockBox.of(start, end);
        assertFalse(ScenePlan.fits(area));
        var tiles = ScenePlan.tiles(List.of(area), area, List.of(start, end), true);
        assertTrue(tiles.stream().anyMatch(tile -> tile.contains(start)));
        assertTrue(tiles.stream().anyMatch(tile -> tile.contains(end)));
        assertTrue(tiles.size() <= 12);
        assertTrue(tiles.stream().mapToLong(ScenePlan::volume).sum() <= ScenePlan.MAX_VOLUME);

        var omitted = ScenePlan.uncovered(area, tiles);
        assertEquals(ScenePlan.volume(area), tiles.stream().mapToLong(ScenePlan::volume).sum()
                + omitted.stream().mapToLong(ScenePlan::volume).sum());
    }
}
