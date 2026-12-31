package me.bluefunny.atelier.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Set;
import java.util.UUID;

import com.google.gson.JsonArray;

import org.junit.jupiter.api.Test;

import net.minecraft.core.BlockPos;

import me.bluefunny.atelier.protocol.Values;

final class RepairSelectionTest {
    private static final String ACCEPT = "repair_accept";

    @Test
    void interruptedAndReplayedPagesCannotCommitAnIncompleteOrDifferentDecision() {
        var a = new BlockPos(1012, 70, -3020);
        var b = a.east();
        var c = b.east();
        var selection = new RepairSelection(UUID.randomUUID(), ACCEPT);
        assertEquals(1, selection.append(ACCEPT, 0, points(a), 3));
        assertThrows(IllegalArgumentException.class, () -> selection.append(ACCEPT, 2, points(c), 3));
        assertThrows(IllegalArgumentException.class, () -> selection.complete(ACCEPT, 3));
        assertThrows(IllegalArgumentException.class, () -> selection.append(ACCEPT, 1, points(b, a), 3));
        assertEquals(Set.of(a), selection.complete(ACCEPT, 1));
        assertEquals(3, selection.append(ACCEPT, 1, points(b, c), 3));
        assertEquals(1, selection.append(ACCEPT, 0, points(a), 3));
        assertEquals(3, selection.append(ACCEPT, 1, points(b, c), 3));
        assertThrows(IllegalArgumentException.class, () -> selection.append(ACCEPT, 1, points(c, b), 3));
        assertThrows(IllegalArgumentException.class, () -> selection.complete("repair_replan", 3));
        assertEquals(Set.of(a, b, c), selection.complete(ACCEPT, 3));
    }

    private static JsonArray points(BlockPos... positions) {
        var result = new JsonArray();
        for (var pos : positions) {
            result.add(Values.point(pos));
        }
        return result;
    }
}
