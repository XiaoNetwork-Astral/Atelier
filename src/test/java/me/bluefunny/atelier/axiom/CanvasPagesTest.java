package me.bluefunny.atelier.axiom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;

import me.bluefunny.atelier.edit.BiomePatch;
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
                    var previous = quartPages.putIfAbsent(BiomePatch.origin(pos), i);
                    assertTrue(previous == null || previous == i);
                }
            }
            assertEquals(box.sizeX() * box.sizeY() * box.sizeZ(), distinct.size());
        }
    }

    @Test
    void biomeEncodingLimitAppliesToEachWindowNotTheWholeWorkspace() {
        var area = BlockBox.of(new BlockPos(-32, 0, -32), new BlockPos(31, 15, 31));
        var allOrigins = new LinkedHashSet<BlockPos>();
        int total = 0;
        for (var page : CanvasPages.split(area)) {
            var origins = new LinkedHashSet<BlockPos>();
            for (int z = page.min().getZ(); z <= page.max().getZ(); z += 4) {
                for (int y = page.min().getY(); y <= page.max().getY(); y += 4) {
                    for (int x = page.min().getX(); x <= page.max().getX(); x += 4) {
                        origins.add(new BlockPos(x, y, z));
                    }
                }
            }
            total += BiomePatch.encode(origins).split(",").length;
            allOrigins.addAll(origins);
        }
        assertEquals(1024, total);
        assertThrows(IllegalArgumentException.class, () -> BiomePatch.encode(allOrigins));
    }

    @Test
    void pagingTheSnapshotDoesNotRaiseItsCellBudget() {
        var low = new BlockPos(-1, 0, 0);
        var atLimit = BlockBox.of(low, new BlockPos(1998, 374, 3));
        assertEquals(3_000_000, CanvasPages.split(atLimit).stream().mapToInt(CanvasPages::workspaceCells).sum());
        var overLimit = BlockBox.of(low, atLimit.max().east());
        assertThrows(IllegalArgumentException.class, () -> CanvasPages.split(overLimit));
    }

    @Test
    void anUnrepresentableWorkspaceIsRejectedBeforeAllocatingItsWindows() {
        var area = BlockBox.of(new BlockPos(-29000000, -64, -29000000), new BlockPos(29000000, 319, 29000000));
        assertThrows(IllegalArgumentException.class, () -> CanvasPages.split(area));
    }
}
