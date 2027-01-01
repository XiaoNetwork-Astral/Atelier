package me.bluefunny.atelier.server;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import com.mojang.serialization.Codec;
import com.mojang.serialization.DataResult;
import com.mojang.serialization.Dynamic;

import net.minecraft.core.HolderLookup;
import net.minecraft.core.UUIDUtil;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntArrayTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.StringTag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.datafix.DataFixTypes;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.phys.Vec3;

import me.bluefunny.atelier.edit.NbtPatch;

/** Keeps the latest 64 inverse plans per owner and dimension, shared across conversation scopes. */
final class EntityLedger extends SavedData {
    private static final int FORMAT = 1;
    private static final int HISTORY_LIMIT = 64;
    // A plan has a 1 MiB aggregate budget and each image uses Atelier's 64 KiB binary NBT write budget.
    private static final int PLAN_BYTES = 1024 * 1024;
    private static final Set<String> ROOT_FIELDS = Set.of("version", "entries");
    private static final Set<String> ENTRY_FIELDS = Set.of("action", "conversation", "before", "after");
    private static final Set<String> IMAGE_FIELDS = Set.of("uuid", "type", "data");
    private static final Set<String> RIDER_FIELDS = Set.of("uuid", "type", "data", "vehicle");

    // Keep a failed decode in the storage cache. Returning a codec error on read would let
    // computeIfAbsent mistake a damaged history for a missing one and replace it on the next edit.
    private static final Codec<EntityLedger> CODEC = Codec.PASSTHROUGH.flatXmap(
            value -> DataResult.success(decode(value.getValue())),
            ledger -> ledger.loadFailure == null
                    ? DataResult.success(new Dynamic<>(NbtOps.INSTANCE, ledger.encode()))
                    : DataResult.error(ledger.loadFailure::getMessage));

    private final LinkedHashMap<UUID, Entry> entries = new LinkedHashMap<>();
    private final IllegalArgumentException loadFailure;

    private record Entry(UUID conversation, EntityChanges inverse) {
    }

    private EntityLedger(IllegalArgumentException loadFailure) {
        this.loadFailure = loadFailure;
    }

    static WorldData.Type<EntityLedger> type(UUID owner) {
        if (owner == null) {
            throw new IllegalArgumentException("Entity history requires an owner UUID");
        }
        return new WorldData.Type<>("atelier_entity_history_" + owner, EntityLedger::transientHistory, CODEC,
                DataFixTypes.SAVED_DATA_COMMAND_STORAGE);
    }

    static EntityLedger get(ServerLevel level, UUID owner) {
        // This is new Atelier data; there is no legacy history to migrate.
        var type = type(owner);
        var ledger = level.getDataStorage().computeIfAbsent(type.factory(), type.id());
        ledger.requireHealthy();
        return ledger;
    }

    static EntityLedger transientHistory() {
        return new EntityLedger(null);
    }

    void preflight(UUID action, EntityChanges changes) {
        requireHealthy();
        requireAction(action);
        if (entries.containsKey(action)) {
            throw new IllegalArgumentException("Entity history already contains this action");
        }
        if (changes == null) {
            throw new IllegalArgumentException("Entity history requires a plan");
        }

        var budget = new PlanBudget();
        checkImages(changes.before(), budget);
        checkImages(changes.after(), budget);
        requireChanges(changes.before(), changes.after());
    }

    void record(UUID action, EntityChanges inverse, UUID conversation) {
        requireConversation(conversation);
        preflight(action, inverse);
        entries.put(action, new Entry(conversation, inverse));
        if (entries.size() > HISTORY_LIMIT) {
            entries.pollFirstEntry();
        }
        setDirty();
    }

    EntityChanges lookup(UUID action, UUID conversation) {
        requireHealthy();
        requireAction(action);
        requireConversation(conversation);
        var entry = entries.get(action);
        if (entry == null || !entry.conversation().equals(conversation)) {
            throw missingAction();
        }
        return entry.inverse();
    }

    /** The caller must first look up the action in its authorized conversation. */
    void forget(UUID action) {
        requireHealthy();
        requireAction(action);
        if (entries.remove(action) == null) {
            throw missingAction();
        }
        setDirty();
    }

    List<UUID> recent(UUID conversation) {
        requireHealthy();
        requireConversation(conversation);
        return entries.reversed().entrySet().stream()
                .filter(entry -> entry.getValue().conversation().equals(conversation))
                .map(Map.Entry::getKey)
                .toList();
    }

    void clear() {
        requireHealthy();
        if (!entries.isEmpty()) {
            entries.clear();
            setDirty();
        }
    }

    private void requireHealthy() {
        if (loadFailure != null) {
            throw new IllegalStateException("Entity history is damaged: " + loadFailure.getMessage(), loadFailure);
        }
    }

    private static void requireAction(UUID action) {
        if (action == null) {
            throw new IllegalArgumentException("Entity history requires an action UUID");
        }
    }

    private static void requireConversation(UUID conversation) {
        if (conversation == null) {
            throw new IllegalArgumentException("Entity history requires a conversation UUID");
        }
    }

    private static IllegalArgumentException missingAction() {
        return new IllegalArgumentException("Entity history action is missing or expired");
    }

    private static void requireChanges(Map<UUID, EntityImage> before, Map<UUID, EntityImage> after) {
        if (before.equals(after)) {
            throw new IllegalArgumentException("Entity history cannot record an unchanged plan");
        }
    }

    private static void checkImages(Map<UUID, EntityImage> images, PlanBudget budget) {
        for (var image : images.values()) {
            budget.check(image.id(), image.type(), image.data(), image.vehicle());
        }
    }

    private static EntityLedger decode(Object value) {
        try {
            if (!(value instanceof CompoundTag root) || !ROOT_FIELDS.equals(root.getAllKeys())
                    || !(root.get("version") instanceof IntTag format) || format.getAsInt() != FORMAT
                    || !(root.get("entries") instanceof ListTag list) || list.size() > HISTORY_LIMIT) {
                throw new IllegalArgumentException("Invalid entity history format or retention limit");
            }
            var ledger = transientHistory();
            for (var item : list) {
                if (!(item instanceof CompoundTag entry) || !ENTRY_FIELDS.equals(entry.getAllKeys())) {
                    throw new IllegalArgumentException("Invalid entity history entry");
                }
                var action = readUuid(entry, "action");
                var conversation = readUuid(entry, "conversation");
                if (ledger.entries.containsKey(action)) {
                    throw new IllegalArgumentException("Duplicate entity history action");
                }
                var budget = new PlanBudget();
                var before = readImages(entry, "before", budget);
                var after = readImages(entry, "after", budget);
                requireChanges(before, after);
                ledger.entries.put(action, new Entry(conversation, new EntityChanges(before, after)));
            }
            return ledger;
        } catch (IllegalArgumentException invalid) {
            return new EntityLedger(invalid);
        }
    }

    private static Map<UUID, EntityImage> readImages(CompoundTag entry, String field, PlanBudget budget) {
        if (!(entry.get(field) instanceof ListTag list) || list.size() > PLAN_BYTES / 256) {
            throw new IllegalArgumentException("Invalid entity history " + field + " images");
        }
        // The written image order carries the order of siblings in each passenger list.
        var images = LinkedHashMap.<UUID, EntityImage>newLinkedHashMap(list.size());
        for (var item : list) {
            if (!(item instanceof CompoundTag image) || !(image.get("type") instanceof StringTag type)
                    || !(image.get("data") instanceof CompoundTag data)) {
                throw new IllegalArgumentException("Invalid entity history image");
            }
            var fields = image.getAllKeys();
            if (!IMAGE_FIELDS.equals(fields) && !RIDER_FIELDS.equals(fields)) {
                throw new IllegalArgumentException("Invalid entity history image fields");
            }
            var id = readUuid(image, "uuid");
            if (images.containsKey(id)) {
                throw new IllegalArgumentException("Duplicate entity history image UUID");
            }
            var vehicle = image.contains("vehicle") ? readUuid(image, "vehicle") : null;
            String typeId = type.getAsString();
            budget.check(id, typeId, data, vehicle);
            images.put(id, new EntityImage(id, typeId, data, vehicle));
        }
        return images;
    }

    private static UUID readUuid(CompoundTag tag, String field) {
        if (tag.get(field) instanceof IntArrayTag uuid) {
            return UUIDUtil.CODEC.parse(NbtOps.INSTANCE, uuid).result().orElseThrow(
                    () -> new IllegalArgumentException("Invalid entity history UUID field " + field));
        }
        throw new IllegalArgumentException("Missing or invalid entity history UUID field " + field);
    }

    private CompoundTag encode() {
        var saved = new CompoundTag();
        var list = new ListTag();
        for (var entry : entries.entrySet()) {
            var action = new CompoundTag();
            action.put("action", UUIDUtil.CODEC.encodeStart(NbtOps.INSTANCE, entry.getKey()).getOrThrow());
            action.put("conversation", UUIDUtil.CODEC.encodeStart(NbtOps.INSTANCE,
                    entry.getValue().conversation()).getOrThrow());
            action.put("before", writeImages(entry.getValue().inverse().before()));
            action.put("after", writeImages(entry.getValue().inverse().after()));
            list.add(action);
        }
        saved.putInt("version", FORMAT);
        saved.put("entries", list);
        return saved;
    }

    private static ListTag writeImages(Map<UUID, EntityImage> images) {
        var list = new ListTag();
        for (var image : images.values()) {
            var saved = new CompoundTag();
            saved.put("uuid", UUIDUtil.CODEC.encodeStart(NbtOps.INSTANCE, image.id()).getOrThrow());
            saved.putString("type", image.type());
            saved.put("data", image.data());
            if (image.vehicle() != null) {
                saved.put("vehicle", UUIDUtil.CODEC.encodeStart(NbtOps.INSTANCE, image.vehicle()).getOrThrow());
            }
            list.add(saved);
        }
        return list;
    }

    private static final class PlanBudget {
        private long remaining = PLAN_BYTES;

        void check(UUID id, String type, CompoundTag data, UUID vehicle) {
            var identifier = type == null || type.length() > 65535 ? null : ResourceLocation.tryParse(type);
            if (identifier == null || !identifier.toString().equals(type) || type.equals("minecraft:player")) {
                throw new IllegalArgumentException("Invalid entity history snapshot type");
            }
            if (data == null || !readUuid(data, "UUID").equals(id) || id.equals(vehicle)
                    || data.contains("Passengers") || data.contains("id")) {
                throw new IllegalArgumentException("Invalid entity history snapshot identity or passenger data");
            }
            if (!(data.get("Pos") instanceof ListTag pos) || pos.size() != 3) {
                throw new IllegalArgumentException("Entity history snapshot requires three position coordinates");
            }
            var point = Vec3.CODEC.parse(NbtOps.INSTANCE, pos).result().orElseThrow(
                    () -> new IllegalArgumentException("Invalid entity history snapshot position"));
            if (!Double.isFinite(point.x) || !Double.isFinite(point.y) || !Double.isFinite(point.z)) {
                throw new IllegalArgumentException("Non-finite entity history snapshot position");
            }
            try {
                NbtPatch.check(data);
            } catch (IllegalArgumentException invalid) {
                throw new IllegalArgumentException("Entity history snapshot exceeds the binary NBT write limits",
                        invalid);
            }
            remaining -= 256 + 2L * type.length() + data.sizeInBytes();
            if (remaining < 0) {
                throw new IllegalArgumentException("Entity history plan exceeds its 1 MiB storage budget");
            }
        }
    }

    @Override
    public CompoundTag save(CompoundTag tag, HolderLookup.Provider registries) {
        return WorldData.save(CODEC, this, tag, registries);
    }
}
