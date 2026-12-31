package me.bluefunny.atelier.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.function.Predicate;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.serialization.JsonOps;

import org.junit.jupiter.api.Test;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.NbtOps;

import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.server.PersistentSelections.Entry;
import me.bluefunny.atelier.server.PersistentSelections.Permission;

class PersistentSelectionsTest {
    private static final UUID ALICE = new UUID(0, 1);
    private static final UUID BOB = new UUID(0, 2);
    private static final UUID FIRST = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
    private static final UUID SECOND = new UUID(0, 4);
    private static final Predicate<BlockPos> IN_WORLD = point -> point.getY() >= 0 && point.getY() < 256;
    private static final BlockPos A = new BlockPos(4, 64, 9);
    private static final BlockPos B = new BlockPos(7, 67, 11);

    @Test
    void replacementsAreAtomicAndOwnerScopedAfterReload() {
        var ledger = empty();
        var alice = new JsonObject();
        alice.add(SECOND.toString(), selection(B, "Second", 200, true, false, Permission.READ));
        alice.add(FIRST.toString(), selection(A, "First", 100, false, false, Permission.DENY));
        assertTrue(ledger.replace(ALICE, "Alice", new JsonObject(), alice, IN_WORLD));

        var bob = new JsonObject();
        bob.add(FIRST.toString(), selection(B, "First", 100, true, false, Permission.DENY));
        assertTrue(ledger.replace(BOB, "Bob", new JsonObject(), bob, IN_WORLD));
        var disk = PersistentSelections.CODEC.encodeStart(NbtOps.INSTANCE, ledger).getOrThrow();
        var reloaded = PersistentSelections.CODEC.parse(NbtOps.INSTANCE, disk).getOrThrow();

        var before = reloaded.entries(ALICE);
        assertEquals(List.of(FIRST.toString(), SECOND.toString()), new ArrayList<>(before.keySet()));
        alice.getAsJsonObject(FIRST.toString()).addProperty("permission", "WRITE");
        assertEquals("DENY", before.getAsJsonObject(FIRST.toString()).get("permission").getAsString());
        assertFalse(reloaded.replace(ALICE, "Alice", before, before, IN_WORLD));
        assertTrue(reloaded.replace(ALICE, "Alice", before, alice, IN_WORLD));
        assertThrows(IllegalStateException.class,
                () -> reloaded.replace(ALICE, "Alice", before, new JsonObject(), IN_WORLD));
        assertEquals(alice, reloaded.entries(ALICE));
        assertEquals(bob, reloaded.entries(BOB));

        var copy = reloaded.entries(ALICE);
        copy.getAsJsonObject(FIRST.toString()).addProperty("permission", "DENY");
        assertEquals(alice, reloaded.entries(ALICE));
        assertTrue(reloaded.replace(ALICE, "Alice", alice, new JsonObject(), IN_WORLD));
        var owners = new ArrayList<UUID>();
        reloaded.forEachOwner((owner, name) -> owners.add(owner));
        assertEquals(List.of(BOB), owners);
    }

    @Test
    void malformedRowsAndChangesToCreationIdentityAreRejectedWithoutPartialWrites() {
        var ledger = empty();
        var before = new JsonObject();
        before.add(FIRST.toString(), selection(A, "First", 100, false, false, Permission.READ));
        ledger.replace(ALICE, "Alice", new JsonObject(), before, IN_WORLD);

        var bounds = before.deepCopy();
        bounds.add(SECOND.toString(), selection(A.atY(256), "Outside", 200, false, false, Permission.DENY));
        assertThrows(IllegalArgumentException.class, () -> ledger.replace(ALICE, "Alice", before, bounds, IN_WORLD));

        var duplicate = before.deepCopy();
        duplicate.add(FIRST.toString().toUpperCase(Locale.ROOT),
                selection(B, "Alias", 200, true, false, Permission.READ));
        assertThrows(IllegalArgumentException.class,
                () -> ledger.replace(ALICE, "Alice", before, duplicate, IN_WORLD));

        var missing = before.deepCopy();
        missing.getAsJsonObject(FIRST.toString()).remove("adopted");
        assertThrows(IllegalArgumentException.class, () -> ledger.replace(ALICE, "Alice", before, missing, IN_WORLD));

        var origin = before.deepCopy();
        origin.getAsJsonObject(FIRST.toString()).addProperty("ai", true);
        assertThrows(IllegalArgumentException.class, () -> ledger.replace(ALICE, "Alice", before, origin, IN_WORLD));

        var rank = before.deepCopy();
        rank.getAsJsonObject(FIRST.toString()).addProperty("created", "0100");
        assertThrows(IllegalArgumentException.class, () -> ledger.replace(ALICE, "Alice", before, rank, IN_WORLD));
        assertEquals(before, ledger.entries(ALICE));
    }

    @Test
    void ownerOnlyMasksStayLocalAndPersistentMasksSurviveDeparture() {
        var ledger = empty();
        var saved = new JsonObject();
        saved.add(FIRST.toString(), selection(A, "Protected", 100, false, false, Permission.READ));
        saved.add(SECOND.toString(), selection(B, "Personal", 200, true, false, Permission.DENY));
        ledger.replace(ALICE, "Alice", new JsonObject(), saved, IN_WORLD);
        var masks = new SelectionAccess.Masks();
        masks.refresh(ledger);

        var live = new JsonObject();
        var temporaryPrivate = A.north();
        var aiPrivate = B.south();
        var deny = new JsonArray();
        deny.add(Values.box(BlockBox.of(temporaryPrivate)));
        var aiDeny = new JsonArray();
        aiDeny.add(Values.box(BlockBox.of(aiPrivate)));
        live.add("private", deny);
        live.add("ai_private", aiDeny);
        assertTrue(masks.install(ALICE, live));
        assertTrue(masks.current(ALICE).hiddenCell(B));
        assertTrue(masks.current(ALICE).hiddenCell(aiPrivate));
        assertFalse(masks.current(BOB).hiddenCell(B));
        assertFalse(masks.current(BOB).hiddenCell(aiPrivate));
        assertEquals(List.of(BlockBox.of(A)), masks.current(BOB).readOnly());
        assertTrue(masks.current(BOB).hiddenCell(temporaryPrivate));
        var clientMask = new ArrayList<BlockBox>();
        masks.forOtherHidden(BOB, clientMask::add);
        assertEquals(List.of(BlockBox.of(temporaryPrivate)), clientMask);

        assertTrue(masks.leave(ALICE));
        assertFalse(masks.current(BOB).hiddenCell(temporaryPrivate));
        assertFalse(masks.current(ALICE).hiddenCell(aiPrivate));
        assertTrue(masks.current(ALICE).hiddenCell(B));
        assertEquals(List.of(BlockBox.of(A)), masks.current(BOB).readOnly());
        var adopted = saved.deepCopy();
        adopted.getAsJsonObject(SECOND.toString()).addProperty("adopted", true);
        ledger.replace(ALICE, "Alice", saved, adopted, IN_WORLD);
        assertTrue(masks.refresh(ledger));
        assertTrue(masks.current(BOB).hiddenCell(B));
        assertThrows(IllegalArgumentException.class, () -> ledger.replace(ALICE, "Alice", adopted, saved, IN_WORLD));
    }

    @Test
    void equalGlobalGeometryStillUpdatesWhatEachOwnerMaySee() {
        var ledger = empty();
        var saved = new JsonObject();
        saved.add(FIRST.toString(), selection(A, "Protected", 100, false, false, Permission.DENY));
        ledger.replace(ALICE, "Alice", new JsonObject(), saved, IN_WORLD);
        var masks = new SelectionAccess.Masks();
        masks.refresh(ledger);
        var global = masks.current(BOB);
        var clientMask = new ArrayList<BlockBox>();
        masks.forOtherHidden(ALICE, clientMask::add);
        assertTrue(clientMask.isEmpty());

        ledger.replace(ALICE, "Alice", saved, new JsonObject(), IN_WORLD);
        ledger.replace(BOB, "Bob", new JsonObject(), saved, IN_WORLD);
        assertTrue(masks.refresh(ledger));
        assertSame(global, masks.current(BOB));
        masks.forOtherHidden(BOB, clientMask::add);
        assertTrue(clientMask.isEmpty());
        masks.forOtherHidden(ALICE, clientMask::add);
        assertEquals(List.of(BlockBox.of(A)), clientMask);
    }

    @Test
    void duplicateBoxesDoNotHideChangesToGeometryOrScope() {
        var masks = new SelectionAccess.Masks();
        var live = new JsonObject();
        live.add("private", boxes(A.north(), B.north()));
        live.add("read_only", boxes(A, A));
        live.add("ai_private", boxes(B));
        masks.install(ALICE, live);
        var global = masks.current(BOB);
        var personal = masks.current(ALICE);

        live.add("private", boxes(B.north(), A.north(), A.north()));
        live.add("read_only", boxes(A));
        live.add("ai_private", boxes(B, B));
        assertFalse(masks.install(ALICE, live), "Reordered and repeated boxes do not change the redaction stream");
        assertSame(global, masks.current(BOB));
        assertSame(personal, masks.current(ALICE));

        live.add("read_only", boxes(A, B));
        masks.install(ALICE, live);
        assertNotSame(global, masks.current(BOB));
        assertNotSame(personal, masks.current(ALICE));
        assertTrue(masks.current(BOB).readOnly().stream().anyMatch(box -> box.contains(B)));
        assertFalse(masks.current(BOB).hiddenCell(B));
        assertTrue(masks.current(ALICE).hiddenCell(B));

        var beforePromotion = masks.current(BOB);
        live.add("private", boxes(A.north(), B.north(), B));
        live.remove("ai_private");
        assertTrue(masks.install(ALICE, live));
        assertNotSame(beforePromotion, masks.current(BOB));
        assertTrue(masks.current(BOB).hiddenCell(B));
    }

    private static JsonArray boxes(BlockPos... points) {
        var boxes = new JsonArray(points.length);
        for (var point : points) {
            boxes.add(Values.box(BlockBox.of(point)));
        }
        return boxes;
    }

    @Test
    void offlineRowsRejectOtherDimensionsChangedStateAndEarlierViews() {
        var first = new ManagementServer.Location("minecraft:overworld", FIRST);
        var second = new ManagementServer.Location("minecraft:the_nether", FIRST);
        var selection = new Entry(A, A, false, 1, "", 100, true, false, Permission.READ);
        var entry = new ManagementServer.OfflineEntry(first, selection);
        var otherDimension = new ManagementServer.OfflineEntry(second, selection);
        var view = new ManagementServer.OfflineView();
        var expected = view.row(entry);
        assertNotEquals(expected.get("id"), view.row(otherDimension).get("id"));
        assertNull(view.checkedRow(otherDimension, expected));
        assertEquals(expected, view.checkedRow(entry, expected));

        var replacement = new ManagementServer.OfflineEntry(first,
                new Entry(A, A, false, 1, "", 100, true, false, Permission.DENY));
        assertNull(view.checkedRow(replacement, expected));
        var afterReconnect = new ManagementServer.OfflineView();
        assertEquals(expected.get("id"), afterReconnect.row(entry).get("id"));
        assertNull(afterReconnect.checkedRow(entry, expected));
    }

    private static PersistentSelections empty() {
        var data = new JsonObject();
        data.add("owners", new JsonObject());
        return PersistentSelections.CODEC.parse(JsonOps.INSTANCE, data).getOrThrow();
    }

    private static JsonObject selection(BlockPos point, String name, long rank, boolean ai, boolean adopted,
            Permission permission) {
        return new Entry(point, point, false, 0, name, rank, ai, adopted, permission).encode();
    }
}
