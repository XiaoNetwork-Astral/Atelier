package me.bluefunny.atelier.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.IntStream;

import com.google.gson.JsonObject;

import org.junit.jupiter.api.Test;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;

import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.server.SelectionOutlineMessage.Change;
import me.bluefunny.atelier.server.SelectionOutlineMessage.Id;
import me.bluefunny.atelier.server.SelectionOutlineMessage.Receiver;
import me.bluefunny.atelier.server.SelectionOutlineMessage.Row;

class SelectionOutlineMessageTest {
    private static final String WORLD = "minecraft:overworld";
    private static final UUID OWNER = new UUID(0, 1);
    private static final UUID VIEWER = new UUID(0, 2);
    private static final UUID ORIGINAL = new UUID(1, 0);
    private static final BlockBox POINT = BlockBox.of(new BlockPos(32, 64, 32));

    @Test
    void deltaAppliesOnlyWhenEveryPartArrivesAndCanRemoveTheLastOutline() {
        var receiver = new Receiver<Row>(Function.identity());
        var original = Change.put(OWNER, ORIGINAL, "Alice", POINT);
        assertTrue(receive(receiver, event(1, true, 0, 1, List.of(original))));

        int pageSize = SelectionOutlineMessage.ROWS_PER_PART;
        var additions = additions(pageSize, "Alice");
        var first = event(2, false, 0, 2, additions);
        var remove = new Change(new Id(OWNER, ORIGINAL), null);
        var last = event(2, false, 1, 2, List.of(remove));
        assertFalse(receive(receiver, last));
        assertFalse(receive(receiver, first));
        assertFalse(receive(receiver, first));
        assertFalse(receive(receiver, event(2, false, 1, 2, List.of(additions.getFirst()))));
        assertEquals(List.of(original.row()), receiver.entries());
        assertTrue(receive(receiver, last));
        assertEquals(additions.stream().map(Change::row).toList(), receiver.entries());

        var removals = additions.stream().map(change -> new Change(change.id(), null)).toList();
        assertTrue(receive(receiver, event(3, false, 0, 1, removals)));
        assertEquals(List.of(), receiver.entries());
        assertFalse(receive(receiver, last));
    }

    @Test
    void foreignAndInvalidMessagesCannotPoisonTheCurrentSnapshot() {
        var receiver = new Receiver<Row>(Function.identity());
        var original = Change.put(OWNER, ORIGINAL, "Alice", POINT);
        var moved = Change.put(OWNER, ORIGINAL, "Alice", BlockBox.of(new BlockPos(36, 66, 35)));
        assertTrue(receive(receiver, event(1, true, 0, 1, List.of(original))));

        var otherEpoch = SelectionOutlineMessage.encode(WORLD, 4, 2, true, 0, 1, List.of(moved));
        var otherWorld = SelectionOutlineMessage.encode("minecraft:the_nether", 5, 2, true, 0, 1, List.of(moved));
        var self = Change.put(VIEWER, ORIGINAL, "Bob", POINT);
        assertFalse(receive(receiver, otherEpoch));
        assertFalse(receive(receiver, otherWorld));
        assertFalse(receive(receiver, event(20, true, 0, 1, List.of(moved, self))));
        assertFalse(receive(receiver, event(21, true, 0, 1, List.of(moved, moved))));
        assertEquals(List.of(original.row()), receiver.entries());
        assertTrue(receive(receiver, event(2, false, 0, 1, List.of(moved))));

        receiver.clear();
        assertFalse(receive(receiver, event(2, true, 0, 1, List.of(original))));
        assertFalse(receive(receiver, event(3, false, 0, 1, List.of(moved))));
        assertEquals(List.of(), receiver.entries());
        assertTrue(receive(receiver, event(4, true, 0, 1, List.of(moved))));
        assertEquals(List.of(moved.row()), receiver.entries());
    }

    @Test
    void maximumPageFitsTheDisplayTransportAndOnlyEncodesDisplayData() {
        int pageSize = SelectionOutlineMessage.ROWS_PER_PART;
        var full = additions(pageSize, "\u2028".repeat(63) + "A");
        var dimension = "atelier:" + "a".repeat(SelectionOutlineMessage.MAX_DIMENSION_LENGTH - 8);
        var encoded = SelectionOutlineMessage.encode(dimension, Long.MAX_VALUE, Long.MAX_VALUE, true,
                SelectionOutlineMessage.MAX_PARTS - 1, SelectionOutlineMessage.MAX_PARTS, full);
        assertTrue(encoded.toString().getBytes(StandardCharsets.UTF_8).length <= 96 * 1024);
        var row = encoded.getAsJsonArray("rows").get(0).getAsJsonArray();
        assertEquals(4, row.size());
        assertEquals(OWNER.toString(), row.get(0).getAsString());
        assertEquals(full.getFirst().row().key().toString(), row.get(1).getAsString());
        assertEquals(full.getFirst().row().creator(), row.get(2).getAsString());
        assertEquals(Values.box(POINT), row.get(3));
    }

    @Test
    void temporaryGeometryCannotClaimAnotherCreatorOrUseInvalidBounds() {
        var declarations = new JsonObject();
        var valid = Values.box(POINT);
        declarations.add(ORIGINAL.toString(), valid);
        var first = SelectionOutlineStream.parseTemporary(OWNER, "Real player", declarations,
                point -> point.getY() > 0);
        assertEquals("Real player", first.creator());
        assertEquals(POINT, first.boxes().get(ORIGINAL));

        var outOfWorld = Values.box(BlockBox.of(new BlockPos(32, -1, 32), POINT.max()));
        declarations.add(new UUID(1, 1).toString(), outOfWorld);
        assertThrows(IllegalArgumentException.class,
                () -> SelectionOutlineStream.parseTemporary(OWNER, "Real player", declarations,
                        point -> point.getY() > 0));
        declarations.remove(new UUID(1, 1).toString());
        valid.addProperty("creator", "Imposter");
        assertThrows(IllegalArgumentException.class,
                () -> SelectionOutlineStream.parseTemporary(OWNER, "Real player", declarations, point -> true));
    }

    private static List<Change> additions(int size, String creator) {
        return IntStream.rangeClosed(1, size)
                .mapToObj(i -> Change.put(OWNER, new UUID(1, i), creator, POINT)).toList();
    }

    private static JsonObject event(long sequence, boolean replace, int part, int parts, List<Change> changes) {
        return SelectionOutlineMessage.encode(WORLD, 5, sequence, replace, part, parts, changes);
    }

    private static boolean receive(Receiver<Row> receiver, JsonObject event) {
        return receiver.receive(event, 5, WORLD, VIEWER, point -> point.getY() >= 0);
    }
}
