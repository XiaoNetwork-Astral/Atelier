package me.bluefunny.atelier.axiom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;

import me.bluefunny.atelier.edit.SectionCells;
import me.bluefunny.atelier.survey.WorldSurvey;

final class CanvasPagesTest {
    @Test
    void negativeCoordinatesAndLongThinScenesKeepEveryBiomeCellTogether() {
        for (var box : List.of(BlockBox.of(new BlockPos(-43, -3, -31), new BlockPos(42, 23, 37)),
                BlockBox.of(new BlockPos(-4097, 0, -16), new BlockPos(5151, 0, -15)))) {
            var pages = CanvasPages.split(box);
            assertTrue(pages.size() > 1);
            var distinct = new SectionCells();
            var quartPages = new HashMap<BlockPos, Integer>();
            for (int i = 0; i < pages.size(); i++) {
                var page = pages.get(i);
                assertTrue(WorldSurvey.fitsWindow(page, CanvasPages.CELLS));
                for (var pos : page) {
                    assertTrue(box.contains(pos));
                    assertTrue(distinct.add(pos));
                    var quart = new BlockPos(pos.getX() >> 2, pos.getY() >> 2, pos.getZ() >> 2);
                    var previous = quartPages.putIfAbsent(quart, i);
                    assertTrue(previous == null || previous == i);
                }
            }
            assertEquals(box.sizeX() * box.sizeY() * box.sizeZ(), distinct.size());
        }
    }

    @Test
    void anUnrepresentableWorkspaceIsRejectedBeforeAllocatingItsWindows() {
        var area = BlockBox.of(new BlockPos(-29000000, -64, -29000000), new BlockPos(29000000, 319, 29000000));
        assertThrows(IllegalArgumentException.class, () -> CanvasPages.split(area));
    }
}
