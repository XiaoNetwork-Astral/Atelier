package me.bluefunny.atelier.edit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import org.junit.jupiter.api.Test;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;

import me.bluefunny.atelier.geometry.ShapeSteps;
import me.bluefunny.atelier.protocol.Values;

final class ShapePagesTest {
    @Test
    void resolvesOverlapsWithinOneLargeAction() {
        var pages = new ShapePages<String>();
        var bounds = BlockBox.of(new BlockPos(-65, -2, -65), new BlockPos(64, 5, 64));
        var fill = pages.box("base", bounds);
        int steps = 0;
        while (fill.getAsBoolean()) {
            steps++;
        }
        assertTrue(steps > 32);
        pages.add("last", BlockPos.ZERO);
        pages.add("last", BlockPos.ZERO);
        assertTrue(pages.contains(BlockPos.ZERO, "last"));
        assertTrue(pages.large());

        int count = 0;
        int changed = 0;
        var section = new HashMap<BlockPos, String>();
        while (pages.hasNext()) {
            section.clear();
            pages.next(section::put);
            count += section.size();
            if ("last".equals(section.get(BlockPos.ZERO))) {
                changed++;
            }
            assertTrue(section.size() <= 4096);
        }
        assertEquals(130 * 130 * 8, count);
        assertEquals(1, changed);
    }

    @Test
    void replacingAllMaterialsOnTheSameLongLineDoesNotKeepLosingMasks() {
        var pages = new ShapePages<Integer>();
        var bounds = BlockBox.of(new BlockPos(0, 64, 0), new BlockPos(8207, 64, 0));
        for (int part = 0; part < 128; part++) {
            var fill = pages.box(part, bounds);
            while (fill.getAsBoolean()) {
                // Each part covers 513 sections with exactly the same geometry.
            }
        }
        var cells = new HashMap<BlockPos, Integer>();
        while (pages.hasNext()) {
            pages.next(cells::put);
        }
        assertEquals(8208, cells.size());
        assertTrue(cells.values().stream().allMatch(value -> value == 127));
    }

    @Test
    void scheduledBrushKeepsTheWholePathAcrossSectionsPastImmediateLimits() {
        var points = new JsonArray();
        for (int i = 0; i <= 65; i++) {
            points.add(Values.point(new BlockPos(512 * i, 300, 4)));
        }
        var part = new JsonObject();
        part.addProperty("shape", "brush");
        part.addProperty("brush", "disk");
        part.addProperty("radius", 0);
        part.add("points", points);

        var pages = new ShapePages<String>();
        var raster = ShapeSteps.plan(part, pos -> pages.overlay("stroke", pos), null);
        while (raster.getAsBoolean()) {
        }

        var result = new HashMap<BlockPos, String>();
        while (pages.hasNext()) {
            pages.next((pos, material) -> assertNull(result.put(pos, material)));
        }
        assertEquals(33_281, result.size());
        for (int x = 0; x <= 33_280; x++) {
            assertEquals("stroke", result.get(new BlockPos(x, 300, 4)));
        }
    }

    @Test
    void intersectingLinesAndBoxesUseFirstVisitOrderAndLastMaterial() {
        var pages = new ShapePages<String>();
        pages.overlay("start", BlockPos.ZERO.east(3));
        pages.overlay("start", BlockPos.ZERO.east(1));
        var fill = pages.box("fill", BlockBox.of(BlockPos.ZERO, BlockPos.ZERO.east(2)));
        while (fill.getAsBoolean()) {
            // The new cells of this part follow the first two, ordered by the local section index.
        }
        pages.overlay("end", BlockPos.ZERO.east(3));
        pages.overlay("end", BlockPos.ZERO);
        var result = new LinkedHashMap<BlockPos, String>();
        pages.next(result::put);
        assertEquals(List.of(1, 3, 0, 2), result.keySet().stream().map(BlockPos::getX).toList());
        assertEquals(List.of("fill", "end", "end", "fill"), List.copyOf(result.values()));
    }
}
