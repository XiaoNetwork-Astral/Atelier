package me.bluefunny.atelier.server;

import static me.bluefunny.atelier.server.SelectionOutlineMessage.ROWS_PER_PART;
import static me.bluefunny.atelier.server.SelectionOutlineStream.PARTS_PER_TICK;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

import com.google.gson.JsonObject;
import com.mojang.serialization.JsonOps;

import org.junit.jupiter.api.Test;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;

import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.server.PersistentSelections.Entry;
import me.bluefunny.atelier.server.PersistentSelections.Permission;
import me.bluefunny.atelier.server.SelectionOutlineMessage.Receiver;
import me.bluefunny.atelier.server.SelectionOutlineMessage.Row;
import me.bluefunny.atelier.server.SelectionOutlineStream.Owner;
import me.bluefunny.atelier.server.SelectionOutlineStream.View;
import me.bluefunny.atelier.server.SelectionOutlineStream.World;

class SelectionOutlineStreamTest {
    private static final String DIMENSION = "minecraft:overworld";
    private static final long EPOCH = 5;
    private static final UUID OWNER = new UUID(0, 1);
    private static final UUID VIEWER = new UUID(0, 2);
    private static final UUID SAVED = new UUID(1, 0);
    private static final UUID TEMPORARY = new UUID(1, 1);
    private static final UUID COLLISION = new UUID(1, 2);
    private static final BlockBox POINT = BlockBox.of(new BlockPos(32, 64, 32));
    private static final BlockBox MOVED = BlockBox.of(new BlockPos(35, 64, 32));

    @Test
    void revokeAndRestoreBetweenTicksReplacesUnchangedGeometryThenResumesDeltas() {
        var stream = new Stream();
        stream.publish(Map.of(SAVED, POINT));
        long initial = stream.singlePage(true);
        var original = List.of(new Row(OWNER, SAVED, "Alice", POINT));
        assertEquals(original, stream.receiver.entries());

        stream.access(false);
        assertEquals(List.of(), stream.receiver.entries());
        stream.access(true);
        long restored = stream.singlePage(true);
        assertTrue(restored > initial);
        assertEquals(original, stream.receiver.entries());
        assertEquals(List.of(), stream.tick());

        stream.publish(Map.of(SAVED, MOVED));
        assertEquals(restored + 1, stream.singlePage(false));
        assertEquals(List.of(new Row(OWNER, SAVED, "Alice", MOVED)), stream.receiver.entries());
    }

    @Test
    void revokeWhilePagingDiscardsUnsentPagesAndRestartsTheSnapshot() {
        var stream = new Stream();
        stream.publish(Map.of(SAVED, POINT));
        long initial = stream.singlePage(true);
        var boxes = new HashMap<UUID, BlockBox>();
        boxes.put(SAVED, POINT);
        for (int i = 1; i <= ROWS_PER_PART * PARTS_PER_TICK + 1; i++) {
            boxes.put(new UUID(2, i), MOVED);
        }
        stream.publish(boxes);
        var partial = stream.tick();
        long interrupted = initial + 1;
        assertEquals(PARTS_PER_TICK, partial.size());
        for (int i = 0; i < partial.size(); i++) {
            assertPage(partial.get(i), interrupted, false, i, PARTS_PER_TICK + 1);
            assertFalse(stream.receive(partial.get(i)));
        }
        assertEquals(List.of(new Row(OWNER, SAVED, "Alice", POINT)), stream.receiver.entries());

        stream.access(false);
        assertEquals(List.of(), stream.receiver.entries());
        stream.access(true);
        var restart = stream.tick();
        assertEquals(PARTS_PER_TICK, restart.size());
        long restored = restart.getFirst().get("sequence").getAsLong();
        assertTrue(restored > interrupted);
        for (int i = 0; i < restart.size(); i++) {
            assertPage(restart.get(i), restored, true, i, PARTS_PER_TICK + 1);
            assertFalse(stream.receive(restart.get(i)));
        }
        assertEquals(List.of(), stream.receiver.entries());
        var last = stream.tick();
        assertEquals(1, last.size());
        assertPage(last.getFirst(), restored, true, PARTS_PER_TICK, PARTS_PER_TICK + 1);
        assertTrue(stream.receive(last.getFirst()));
        var expected = new HashSet<Row>();
        boxes.forEach((key, bounds) -> expected.add(new Row(OWNER, key, "Alice", bounds)));
        assertEquals(expected, new HashSet<>(stream.receiver.entries()));

        boxes.remove(SAVED);
        stream.publish(boxes);
        assertEquals(restored + 1, stream.singlePage(false));
        expected.remove(new Row(OWNER, SAVED, "Alice", POINT));
        assertEquals(expected, new HashSet<>(stream.receiver.entries()));
        assertEquals(List.of(), stream.tick());
    }

    @Test
    void renamedOwnerSuppliesMixedCreatorWhileOnlineButOfflineRowsKeepTheLedgerName() {
        var empty = new JsonObject();
        var disk = new JsonObject();
        disk.add("owners", empty);
        var ledger = PersistentSelections.CODEC.parse(JsonOps.INSTANCE, disk).getOrThrow().inWorld(point -> true);
        var saved = new JsonObject();
        saved.add(SAVED.toString(), savedEntry("Saved", 1));
        saved.add(COLLISION.toString(), savedEntry("Conflict", 2));
        assertTrue(ledger.replace(OWNER, "OldName", empty, saved));

        var stream = new Stream();
        stream.world.refresh(ledger);
        long initial = stream.singlePage(true);
        var offline = Set.of(new Row(OWNER, SAVED, "OldName", POINT), new Row(OWNER, COLLISION, "OldName", POINT));
        assertEquals(offline, Set.copyOf(stream.receiver.entries()));

        var declarations = new JsonObject();
        declarations.add(TEMPORARY.toString(), Values.box(MOVED));
        declarations.add(COLLISION.toString(), Values.box(MOVED));
        var live = SelectionOutlineStream.parseTemporary(OWNER, "NewName", declarations, point -> true);
        stream.world.apply(OWNER, live, true, null);
        assertEquals(initial + 1, stream.singlePage(false));
        assertEquals(Set.of(new Row(OWNER, SAVED, "NewName", POINT), new Row(OWNER, COLLISION, "NewName", POINT),
                new Row(OWNER, TEMPORARY, "NewName", MOVED)), Set.copyOf(stream.receiver.entries()));

        stream.world.leave(OWNER);
        assertEquals(initial + 2, stream.singlePage(false));
        assertEquals(offline, Set.copyOf(stream.receiver.entries()));

        assertTrue(ledger.replace(OWNER, "OldName", saved, empty));
        stream.world.refresh(ledger);
        assertEquals(initial + 3, stream.singlePage(false));
        assertEquals(List.of(), stream.receiver.entries());
    }

    private static JsonObject savedEntry(String name, long created) {
        return new Entry(POINT.min(), POINT.max(), false, 0, name, created, false, false, Permission.DENY).encode();
    }

    private static void assertPage(JsonObject page, long sequence, boolean replace, int part, int total) {
        assertEquals(sequence, page.get("sequence").getAsLong());
        assertEquals(replace, page.get("replace").getAsBoolean());
        assertEquals(part, page.get("part").getAsInt());
        assertEquals(total, page.get("parts").getAsInt());
    }

    private static final class Stream {
        private final World world = new World();
        private final View view = new View(DIMENSION, EPOCH);
        private final Receiver<Row> receiver = new Receiver<>(Function.identity());

        void publish(Map<UUID, BlockBox> boxes) {
            world.apply(OWNER, Owner.of(OWNER, "Alice", boxes), true, null);
        }

        void access(boolean readable) {
            var event = new JsonObject();
            View.writeAccess(view, event, readable);
            boolean allowed = event.get("viewOutlines").getAsBoolean();
            assertEquals(readable, allowed);
            if (!allowed) {
                receiver.clear();
            }
        }

        List<JsonObject> tick() {
            var pages = new ArrayList<JsonObject>();
            if (!view.hasTransfer()) {
                view.update(world, VIEWER);
            }
            if (view.hasTransfer()) {
                view.send(pages::add);
            }
            return pages;
        }

        boolean receive(JsonObject page) {
            return receiver.receive(page, EPOCH, DIMENSION, VIEWER, point -> true);
        }

        long singlePage(boolean replace) {
            var pages = tick();
            assertEquals(1, pages.size());
            var page = pages.getFirst();
            assertEquals(replace, page.get("replace").getAsBoolean());
            assertTrue(receive(page));
            return page.get("sequence").getAsLong();
        }
    }
}
