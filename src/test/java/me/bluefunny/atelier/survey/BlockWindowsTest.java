package me.bluefunny.atelier.survey;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;

final class BlockWindowsTest {
    @Test
    void offsetAndChunkBoundariesPreserveBothTraversalOrders() {
        for (boolean vertical : new boolean[]{false, true}) {
            check(BlockBox.of(new BlockPos(-1031, -4, -11), new BlockPos(51, 0, 6)), vertical, 1085);
            check(BlockBox.of(new BlockPos(13, 8, -394), new BlockPos(17, 13, 91)), vertical, 73);
            check(BlockBox.of(new BlockPos(-16, -5, 3), new BlockPos(0, 28, 9)), vertical, 0);
        }
    }

    private static void check(BlockBox area, boolean vertical, int offset) {
        var windows = new BlockWindows(area, 4096, vertical, offset);
        int cursor = offset;
        while (windows.hasNext()) {
            var box = windows.next();
            assertTrue(WorldSurvey.fitsWindow(box, 4096));
            int rows = vertical ? box.sizeY() : box.sizeZ();
            for (int i = 0; i < box.sizeX() * box.sizeY() * box.sizeZ(); i++, cursor++) {
                int row = i / box.sizeX();
                var pos = box.min().offset(i % box.sizeX(), vertical ? row % rows : row / rows,
                        vertical ? row / rows : row % rows);
                int x = pos.getX() - area.min().getX();
                int y = pos.getY() - area.min().getY();
                int z = pos.getZ() - area.min().getZ();
                int expected = x + area.sizeX() * (vertical ? y + area.sizeY() * z : z + area.sizeZ() * y);
                assertEquals(expected, cursor);
            }
        }
        assertEquals(area.sizeX() * area.sizeY() * area.sizeZ(), cursor);
    }
}
