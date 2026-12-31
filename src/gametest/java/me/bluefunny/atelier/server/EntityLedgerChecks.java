package me.bluefunny.atelier.server;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.IntStream;

import net.minecraft.core.BlockPos;
import net.minecraft.core.UUIDUtil;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtOps;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.phys.Vec3;

public final class EntityLedgerChecks {
    private static final UUID MOVED = new UUID(1, 1);
    private static final UUID DELETED = new UUID(1, 2);
    private static final UUID CREATED = new UUID(1, 3);
    private static final UUID SOURCE = new UUID(1, 4);
    private static final UUID CONVERSATION = new UUID(3, 1);
    private static final UUID OTHER_SCOPE = new UUID(3, 2);

    private EntityLedgerChecks() {
    }

    public static void run(ServerLevel level, BlockPos base) {
        var owner = UUID.randomUUID();
        checkSnapshotOrder(level, owner, base);
        var otherOwner = UUID.randomUUID();
        var saved = EntityLedger.get(level, owner);
        var other = EntityLedger.get(level, otherOwner);
        var session = EntityLedger.transientHistory();
        var movedFrom = image(MOVED, "minecraft:armor_stand", base, 0.5, SOURCE);
        var movedTo = image(MOVED, "minecraft:armor_stand", base, 2.25, null);
        var deleted = image(DELETED, "minecraft:text_display", base, 1.5, null);
        var created = image(CREATED, "minecraft:block_display", base, 4.5, null);
        var source = image(SOURCE, "minecraft:armor_stand", base, 3.5, null);
        var before = Map.of(MOVED, movedFrom, DELETED, deleted, SOURCE, source);
        var after = Map.of(MOVED, movedTo, CREATED, created, SOURCE, source);
        var inverse = new EntityChanges(before, after);
        try {
            saved.preflight(action(1), inverse);
            saved.preflight(action(1), inverse);
            require(saved.recent(CONVERSATION).isEmpty(), "Preflight recorded or reserved an unapproved action");
            reject(IllegalArgumentException.class, () -> saved.lookup(action(1), CONVERSATION));

            saved.record(action(1), inverse, CONVERSATION);
            var different = new EntityChanges(after, before);
            reject(IllegalArgumentException.class, () -> saved.preflight(action(1), different));
            reject(IllegalArgumentException.class, () -> saved.record(action(1), different, OTHER_SCOPE));
            reject(IllegalArgumentException.class, () -> saved.lookup(action(1), OTHER_SCOPE));
            reject(IllegalArgumentException.class, () -> saved.record(action(2), different, null));
            var oversizedText = movedFrom.data();
            oversizedText.putString("CustomName", "\u0800".repeat(22_000));
            var unwritable = new EntityChanges(Map.of(MOVED,
                    new EntityImage(MOVED, "minecraft:armor_stand", oversizedText, SOURCE)), Map.of());
            reject(IllegalArgumentException.class, () -> saved.preflight(action(2), unwritable));
            reject(IllegalArgumentException.class, () -> saved.preflight(action(2), oversizedPlan(base)));
            require(saved.recent(CONVERSATION).equals(List.of(action(1))) && saved.recent(OTHER_SCOPE).isEmpty(),
                    "Rejected history operations changed the recorded actions");
            assertImages(saved.lookup(action(1), CONVERSATION), before, after);

            other.record(action(1), different, CONVERSATION);
            session.record(action(1), different, CONVERSATION);
            assertImages(EntityLedger.get(level, owner).lookup(action(1), CONVERSATION), before, after);
            assertImages(EntityLedger.get(level, otherOwner).lookup(action(1), CONVERSATION), after, before);
            assertImages(session.lookup(action(1), CONVERSATION), after, before);
            checkOtherDimension(level, owner, different, before, after);

            for (int i = 2; i <= 63; i++) {
                saved.record(action(i), inverse, CONVERSATION);
            }
            saved.record(action(64), different, OTHER_SCOPE);
            saved.preflight(action(65), different);
            require(saved.recent(CONVERSATION).getLast().equals(action(1)),
                    "Preflight at capacity expired an undo action");
            saved.record(action(65), different, CONVERSATION);
            reject(IllegalArgumentException.class, () -> saved.lookup(action(1), CONVERSATION));
            reject(IllegalArgumentException.class, () -> saved.forget(action(1)));
            reject(IllegalArgumentException.class, () -> saved.record(action(2), different, CONVERSATION));
            var order = IntStream.iterate(65, i -> i >= 2, i -> i - 1).filter(i -> i != 64)
                    .mapToObj(EntityLedgerChecks::action).toList();
            require(saved.recent(CONVERSATION).equals(order) && saved.recent(OTHER_SCOPE).equals(List.of(action(64))),
                    "History did not expire exactly the oldest action or isolate scoped recent actions");

            var loaded = reload(level, owner, saved);
            require(loaded.recent(CONVERSATION).equals(order) && loaded.recent(OTHER_SCOPE).equals(List.of(action(64))),
                    "Binary reload changed the action order or conversation scope");
            assertImages(loaded.lookup(action(2), CONVERSATION), before, after);
            assertImages(loaded.lookup(action(64), OTHER_SCOPE), after, before);
            assertImages(loaded.lookup(action(65), CONVERSATION), after, before);
            reject(IllegalArgumentException.class, () -> loaded.lookup(action(1), CONVERSATION));
            reject(IllegalArgumentException.class, () -> loaded.lookup(action(64), CONVERSATION));
            reject(IllegalArgumentException.class, () -> loaded.record(action(2), different, CONVERSATION));
            loaded.forget(action(2));
            var shortened = reload(level, owner, loaded);
            require(shortened.recent(CONVERSATION).equals(order.subList(0, order.size() - 1)),
                    "Forgotten history returned after binary reload");
            reject(IllegalArgumentException.class, () -> shortened.lookup(action(2), CONVERSATION));

            var codec = EntityLedger.type(owner).codec().apply(new SavedData.Context(level, level.getSeed()));
            var damaged = (CompoundTag) codec.encodeStart(NbtOps.INSTANCE, saved).getOrThrow();
            var entries = (ListTag) damaged.get("entries");
            var entry = (CompoundTag) entries.get(0);
            entry.putString("conversation", CONVERSATION.toString());
            var bad = codec.parse(NbtOps.INSTANCE, damaged).getOrThrow();
            reject(IllegalStateException.class, () -> bad.preflight(action(66), inverse));
            reject(IllegalStateException.class, bad::clear);
            require(codec.encodeStart(NbtOps.INSTANCE, bad).result().isEmpty(),
                    "Malformed history was eligible to overwrite the stored data");

            saved.clear();
            var cleared = reload(level, owner, saved);
            require(cleared.recent(CONVERSATION).isEmpty() && cleared.recent(OTHER_SCOPE).isEmpty(),
                    "Explicit history cleanup was not saved");
            require(other.recent(CONVERSATION).equals(List.of(action(1)))
                    && session.recent(CONVERSATION).equals(List.of(action(1))),
                    "Clearing one owner also cleared another owner or session");
        } finally {
            other.clear();
            saved.clear();
        }
    }

    private static void checkSnapshotOrder(ServerLevel level, UUID owner, BlockPos base) {
        var root = new UUID(0, 1);
        // The old hash table iterated these siblings as 2, 3, opposite to the written order.
        var first = new UUID(0, 3);
        var second = new UUID(0, 2);
        var before = new LinkedHashMap<UUID, EntityImage>();
        before.put(root, image(root, "minecraft:block_display", base, 0.5, null));
        var text = image(first, "minecraft:text_display", base, 0.5, root);
        before.put(first, text);
        before.put(second, image(second, "minecraft:item_display", base, 0.5, root));
        var after = new LinkedHashMap<>(before);
        var edited = text.data();
        edited.putBoolean("Glowing", true);
        after.put(first, new EntityImage(first, text.type(), edited, root));
        var history = EntityLedger.transientHistory();
        history.record(action(1), new EntityChanges(before, after), CONVERSATION);

        var loaded = reload(level, owner, history).lookup(action(1), CONVERSATION);
        assertImages(loaded, before, after);
        var order = List.of(root, first, second);
        require(List.copyOf(loaded.before().keySet()).equals(order)
                && List.copyOf(loaded.after().keySet()).equals(order),
                "Binary reload changed the written image order on either side of the plan");
    }

    private static void checkOtherDimension(ServerLevel home, UUID owner, EntityChanges inverse,
            Map<UUID, EntityImage> before, Map<UUID, EntityImage> after) {
        for (var level : home.getServer().getAllLevels()) {
            if (level != home) {
                var remote = EntityLedger.get(level, owner);
                try {
                    remote.record(action(1), inverse, CONVERSATION);
                    assertImages(remote.lookup(action(1), CONVERSATION), after, before);
                    assertImages(EntityLedger.get(home, owner).lookup(action(1), CONVERSATION), before, after);
                } finally {
                    remote.clear();
                }
                return;
            }
        }
    }

    private static EntityChanges oversizedPlan(BlockPos base) {
        // The strings alone account for 24 * 22,000 * 2 bytes, before the other NBT fields.
        var snapshots = new HashMap<UUID, EntityImage>();
        var name = "a".repeat(22_000);
        for (int i = 0; i < 24; i++) {
            var id = new UUID(4, i);
            var data = image(id, "minecraft:armor_stand", base, 0.5, null).data();
            data.putString("CustomName", name);
            snapshots.put(id, new EntityImage(id, "minecraft:armor_stand", data, null));
        }
        return new EntityChanges(snapshots, Map.of());
    }

    private static UUID action(int index) {
        return new UUID(2, index);
    }

    private static EntityImage image(UUID id, String type, BlockPos base, double x, UUID vehicle) {
        var point = new Vec3(base.getX() + x, base.getY() + 0.25, base.getZ() + 0.75);
        var data = new CompoundTag();
        data.put("UUID", UUIDUtil.CODEC.encodeStart(NbtOps.INSTANCE, id).getOrThrow());
        data.put("Pos", Vec3.CODEC.encodeStart(NbtOps.INSTANCE, point).getOrThrow());
        data.putBoolean("Glowing", id.equals(MOVED));
        data.putString("CustomName", "Fixture " + id.getLeastSignificantBits());
        return new EntityImage(id, type, data, vehicle);
    }

    static EntityLedger reload(ServerLevel level, UUID owner, EntityLedger history) {
        var codec = EntityLedger.type(owner).codec().apply(new SavedData.Context(level, level.getSeed()));
        var tag = (CompoundTag) codec.encodeStart(NbtOps.INSTANCE, history).getOrThrow();
        try (var bytes = new ByteArrayOutputStream()) {
            NbtIo.writeCompressed(tag, bytes);
            var saved = NbtIo.readCompressed(new ByteArrayInputStream(bytes.toByteArray()),
                    NbtAccounter.create(8 * 1024 * 1024));
            return codec.parse(NbtOps.INSTANCE, saved).getOrThrow();
        } catch (IOException failure) {
            throw new AssertionError("Could not round-trip entity history through binary NBT", failure);
        }
    }

    private static void assertImages(EntityChanges loaded, Map<UUID, EntityImage> before,
            Map<UUID, EntityImage> after) {
        require(loaded.before().equals(before) && loaded.after().equals(after),
                "Binary reload changed entity identities, data, vehicle relationships, or dependency images");
    }

    private static void reject(Class<? extends RuntimeException> type, Runnable operation) {
        try {
            operation.run();
        } catch (RuntimeException failure) {
            if (type.isInstance(failure)) {
                return;
            }
            throw failure;
        }
        throw new AssertionError("Expected " + type.getSimpleName());
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
