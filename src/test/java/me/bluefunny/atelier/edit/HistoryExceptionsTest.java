package me.bluefunny.atelier.edit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.google.gson.JsonArray;

import org.junit.jupiter.api.Test;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;

import me.bluefunny.atelier.protocol.Values;

final class HistoryExceptionsTest {
    @Test
    void samplesSkipFiltersEvenWhenTheyFillTheFirstPages() {
        var builder = new HistoryExceptions.Builder();
        for (int page = 0; page < 6; page++) {
            var cells = new LinkedHashMap<BlockPos, String>();
            for (int i = 0; i < 400; i++) {
                int x = page * 400 + i;
                cells.put(BlockPos.ZERO.east(x), x < 2100 ? "filtered by only" : "protected");
            }
            builder.append(cells);
        }

        var result = (HistoryExceptions) builder.finish();
        assertEquals(2400, result.size());
        assertEquals(3, result.encodedPages().size());
        var visible = HistoryExceptions.retained(result);
        assertEquals(128, visible.size());
        assertEquals(BlockPos.ZERO.east(2100), visible.getFirst());
        assertEquals(BlockPos.ZERO.east(2227), visible.getLast());
        var tail = result.from(2047);
        assertEquals(Map.entry(BlockPos.ZERO.east(2047), "filtered by only"), tail.next());
        assertEquals(Map.entry(BlockPos.ZERO.east(2048), "filtered by only"), tail.next());

        var archived = new JsonArray();
        HistoryExceptions.appendDetails(archived, result.encodedPages().getLast(), 52, 2);
        assertEquals(2, archived.size());
        assertEquals(Values.point(BlockPos.ZERO.east(2100)), archived.get(0).getAsJsonObject().get("at"));
        assertTrue(result.overlaps(List.of(BlockBox.of(BlockPos.ZERO.east(2200)))));
        assertFalse(result.overlaps(List.of(BlockBox.of(BlockPos.ZERO.north()))));
    }

    @Test
    void duplicateExclusionsCannotChangeAnExistingReceipt() {
        var builder = new HistoryExceptions.Builder();
        builder.append(Map.of(BlockPos.ZERO, "protected"));
        assertThrows(IllegalStateException.class, () -> builder.append(Map.of(BlockPos.ZERO, "protected")));
    }
}
