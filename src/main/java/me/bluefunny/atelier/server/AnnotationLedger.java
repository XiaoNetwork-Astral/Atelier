package me.bluefunny.atelier.server;

import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Set;
import java.util.UUID;

import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.mojang.serialization.Codec;
import com.mojang.serialization.DataResult;
import com.mojang.serialization.Dynamic;

import net.minecraft.core.HolderLookup;
import net.minecraft.core.UUIDUtil;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntArrayTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.LongTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.StringTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.datafix.DataFixTypes;
import net.minecraft.world.level.saveddata.SavedData;

import me.bluefunny.atelier.axiom.AnnotationSpec;

/** One dimension's shared annotations and monotonic edit revisions. */
final class AnnotationLedger extends SavedData {
    private static final int FORMAT = 1;
    private static final int MAX_ENTRIES = 128;
    private static final int MAX_PER_OWNER = 32;
    private static final int MAX_CHARS = 120_000;
    private static final int MAX_ITEM_CHARS = 8192;
    private static final Set<String> ROOT_FIELDS = Set.of("format", "revision", "entries");
    private static final Set<String> ITEM_FIELDS = Set.of("id", "owner", "revision", "config");

    // Cache a damaged payload so it cannot be mistaken for absent data and overwritten.
    static final Codec<AnnotationLedger> CODEC = Codec.PASSTHROUGH.flatXmap(
            value -> DataResult.success(decode(value.getValue())), AnnotationLedger::encode);
    private static final WorldData.Type<AnnotationLedger> TYPE = new WorldData.Type<>(
            "atelier_annotation_ledger", AnnotationLedger::new, CODEC, DataFixTypes.SAVED_DATA_COMMAND_STORAGE);

    record Item(UUID id, UUID owner, long revision, AnnotationSpec spec) {
    }

    private record Stored(Item item, String config) {
    }

    private final LinkedHashMap<UUID, Stored> entries = new LinkedHashMap<>();
    private final IllegalArgumentException loadFailure;
    private long revision;
    private int chars;
    private Collection<Item> snapshot;

    AnnotationLedger() {
        this(null);
    }

    private AnnotationLedger(IllegalArgumentException loadFailure) {
        this.loadFailure = loadFailure;
    }

    static AnnotationLedger get(ServerLevel level) {
        var ledger = level.getDataStorage().computeIfAbsent(TYPE.factory(), TYPE.id());
        ledger.requireHealthy();
        return ledger;
    }

    synchronized long revision() {
        requireHealthy();
        return revision;
    }

    synchronized Collection<Item> entries() {
        requireHealthy();
        if (snapshot == null) {
            snapshot = entries.values().stream().map(Stored::item).toList();
        }
        return snapshot;
    }

    synchronized Item find(UUID id) {
        requireHealthy();
        var stored = entries.get(id);
        return stored == null ? null : stored.item();
    }

    synchronized Item create(UUID owner, UUID id, AnnotationSpec spec) {
        requireHealthy();
        var entry = store(owner, id, nextRevision(), spec);
        append(entry);
        revision = entry.item().revision();
        setDirty();
        return entry.item();
    }

    synchronized Item replace(UUID owner, UUID id, long expected, AnnotationSpec spec) {
        var previous = requireOwned(owner, id, expected);
        var entry = store(owner, id, nextRevision(), spec);
        put(entry, previous.config().length());
        revision = entry.item().revision();
        setDirty();
        return entry.item();
    }

    synchronized Item erase(UUID owner, UUID id, long expected) {
        var previous = requireOwned(owner, id, expected);
        long next = nextRevision();
        entries.remove(id);
        snapshot = null;
        chars -= previous.config().length();
        revision = next;
        setDirty();
        return previous.item();
    }

    private Stored requireOwned(UUID owner, UUID id, long expected) {
        requireHealthy();
        var previous = entries.get(id);
        if (previous == null) {
            throw new IllegalArgumentException("Shared annotation does not exist");
        }
        if (!previous.item().owner().equals(owner)) {
            throw new IllegalArgumentException("Only its owner can change a shared annotation");
        }
        if (previous.item().revision() != expected) {
            throw new IllegalArgumentException("Shared annotation revision changed; inspect it again");
        }
        return previous;
    }

    private void requireHealthy() {
        if (loadFailure != null) {
            throw new IllegalStateException("Shared annotation ledger is damaged", loadFailure);
        }
    }

    private long nextRevision() {
        if (revision == Long.MAX_VALUE) {
            throw new IllegalArgumentException("Shared annotation ledger has exhausted its revisions");
        }
        return revision + 1;
    }

    private static Stored store(UUID owner, UUID id, long revision, AnnotationSpec spec) {
        if (owner == null || id == null || spec == null) {
            throw new IllegalArgumentException("Shared annotation requires an owner, ID, and specification");
        }
        String config = spec.config().toString();
        if (config.length() > MAX_ITEM_CHARS) {
            throw new IllegalArgumentException("Shared annotation exceeds its configuration size limit");
        }
        return new Stored(new Item(id, owner, revision, spec), config);
    }

    private void append(Stored entry) {
        if (entries.containsKey(entry.item().id())) {
            throw new IllegalArgumentException("Shared annotation ID is already in use");
        }
        if (entries.size() >= MAX_ENTRIES) {
            throw new IllegalArgumentException("This dimension has reached its shared annotation limit");
        }
        int owned = 0;
        for (var existing : entries.values()) {
            if (existing.item().owner().equals(entry.item().owner()) && ++owned == MAX_PER_OWNER) {
                throw new IllegalArgumentException("You have reached your shared annotation limit in this dimension");
            }
        }
        put(entry, 0);
    }

    private void put(Stored entry, int previousChars) {
        int after = chars - previousChars + entry.config().length();
        if (after > MAX_CHARS) {
            throw new IllegalArgumentException("This dimension has reached its shared annotation storage limit");
        }
        entries.put(entry.item().id(), entry);
        snapshot = null;
        chars = after;
    }

    private static AnnotationLedger decode(Object value) {
        try {
            if (!(value instanceof CompoundTag root) || !ROOT_FIELDS.equals(root.getAllKeys())
                    || !(root.get("format") instanceof IntTag format) || format.getAsInt() != FORMAT
                    || !(root.get("revision") instanceof LongTag revision) || revision.getAsLong() < 0
                    || !(root.get("entries") instanceof ListTag list) || list.size() > MAX_ENTRIES) {
                throw new IllegalArgumentException("Invalid shared annotation ledger format or limits");
            }
            var ledger = new AnnotationLedger();
            var revisions = new HashSet<Long>();
            int remaining = MAX_CHARS;
            for (var item : list) {
                if (!(item instanceof CompoundTag tag) || !ITEM_FIELDS.equals(tag.getAllKeys())
                        || !(tag.get("revision") instanceof LongTag version)
                        || version.getAsLong() <= 0 || version.getAsLong() > revision.getAsLong()
                        || !revisions.add(version.getAsLong()) || !(tag.get("config") instanceof StringTag config)) {
                    throw new IllegalArgumentException("Invalid saved shared annotation entry");
                }
                String raw = config.getAsString();
                if (raw.length() > MAX_ITEM_CHARS || raw.length() > remaining) {
                    throw new IllegalArgumentException("Saved shared annotations exceed their storage limits");
                }
                remaining -= raw.length();
                var id = readUuid(tag, "id");
                var owner = readUuid(tag, "owner");
                ledger.append(store(owner, id, version.getAsLong(), readConfig(raw)));
            }
            ledger.revision = revision.getAsLong();
            return ledger;
        } catch (IllegalArgumentException | JsonParseException invalid) {
            return new AnnotationLedger(
                    new IllegalArgumentException("Invalid shared annotation ledger payload", invalid));
        }
    }

    private static AnnotationSpec readConfig(String raw) {
        var config = JsonParser.parseString(raw);
        if (!config.isJsonObject()) {
            throw new IllegalArgumentException("Invalid saved shared annotation configuration");
        }
        var spec = AnnotationSpec.parse(config.getAsJsonObject());
        // Compare the compact encoding only after validating the shape of the parsed data.
        if (!raw.equals(config.toString())) {
            throw new IllegalArgumentException("Noncanonical saved shared annotation configuration");
        }
        return spec;
    }

    private static UUID readUuid(CompoundTag tag, String field) {
        if (tag.get(field) instanceof IntArrayTag value) {
            return UUIDUtil.CODEC.parse(NbtOps.INSTANCE, value).result().orElseThrow(
                    () -> new IllegalArgumentException("Invalid saved shared annotation " + field));
        }
        throw new IllegalArgumentException("Missing saved shared annotation " + field);
    }

    private synchronized DataResult<Dynamic<?>> encode() {
        if (loadFailure != null) {
            return DataResult.error(loadFailure::getMessage);
        }
        var root = new CompoundTag();
        root.putInt("format", FORMAT);
        root.putLong("revision", revision);
        var list = new ListTag();
        for (var stored : entries.values()) {
            var item = stored.item();
            var tag = new CompoundTag();
            tag.put("id", UUIDUtil.CODEC.encodeStart(NbtOps.INSTANCE, item.id()).getOrThrow());
            tag.put("owner", UUIDUtil.CODEC.encodeStart(NbtOps.INSTANCE, item.owner()).getOrThrow());
            tag.putLong("revision", item.revision());
            tag.putString("config", stored.config());
            list.add(tag);
        }
        root.put("entries", list);
        return DataResult.success(new Dynamic<>(NbtOps.INSTANCE, root));
    }

    @Override
    public CompoundTag save(CompoundTag tag, HolderLookup.Provider registries) {
        return WorldData.save(CODEC, this, tag, registries);
    }
}
