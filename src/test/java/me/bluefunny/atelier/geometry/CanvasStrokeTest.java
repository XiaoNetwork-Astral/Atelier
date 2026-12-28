package me.bluefunny.atelier.geometry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

import com.google.gson.JsonParser;

import org.junit.jupiter.api.Test;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;

import me.bluefunny.atelier.axiom.CanvasPages;

final class CanvasStrokeTest {
    @Test
    void clippingAndRepeatedCentersPreserveNativePaintOrder() {
        var area = BlockBox.of(new BlockPos(-2, 0, -1), new BlockPos(4, 5, 3));
        var points = List.of(BlockPos.ZERO, new BlockPos(2, 2, 1), BlockPos.ZERO);
        var part = JsonParser.parseString("""
                {"radius":2,"brush":"sphere","points":[[0,0,0],[2,2,1],[0,0,0]]}
                """).getAsJsonObject();
        var nativeOrder = new ArrayList<BlockPos>();
        NativeBrush.emit(part, pos -> {
            if (area.contains(pos)) {
                nativeOrder.add(pos);
            }
        });
        var visited = new CanvasStroke(area, points, "sphere", 2, 2, CanvasPages.OPERATIONS);
        assertEquals(nativeOrder, new ArrayList<>(visited));
        assertTrue(visited.contains(BlockPos.ZERO));
        assertFalse(visited.contains(area.max().east()));
        visited.removeIf(pos -> pos.getX() == 0);
        nativeOrder.removeIf(pos -> pos.getX() == 0);
        assertEquals(nativeOrder, new ArrayList<>(visited));
    }

    @Test
    void aSingleLargeBrushMaySpanManyTransportPages() {
        var center = new BlockPos(0, 100, 0);
        var area = BlockBox.of(center.offset(-17, -17, -17), center.offset(17, 17, 17));
        var visited = new CanvasStroke(area, List.of(center), "cube", 18, 18, CanvasPages.OPERATIONS);
        assertEquals(35 * 35 * 35, visited.size());
        assertThrows(IllegalArgumentException.class,
                () -> new CanvasStroke(area, List.of(center), "cube", 18, 18, 1024));
    }
}
