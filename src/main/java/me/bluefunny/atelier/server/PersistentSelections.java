package me.bluefunny.atelier.server;

import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.mojang.serialization.Codec;
import com.mojang.serialization.DataResult;
import com.mojang.serialization.codecs.RecordCodecBuilder;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.datafix.DataFixTypes;
import net.minecraft.world.level.saveddata.SavedData;

import me.bluefunny.atelier.protocol.Values;

/** Permanent selection metadata and policy, independent of connections, projects and transient work. */
final class PersistentSelections extends SavedData {
    private static final Pattern NUMBERED_NAME = Pattern.compile("(?i)(?:选区|region|selection)\\s*[0-9]+");
    private static final Codec<UUID> KEY = Codec.STRING.comapFlatMap(
            value -> decode(() -> key(value)), UUID::toString);
    private static final Codec<Entry> ENTRY = Codec.STRING.comapFlatMap(
            value -> decode(() -> Entry.parse(JsonParser.parseString(value).getAsJsonObject())),
            entry -> entry.encode().toString());
    static final Codec<PersistentSelections> CODEC = Codec.unboundedMap(KEY, Owner.CODEC)
            .comapFlatMap(owners -> decode(() -> new PersistentSelections(owners)), selections -> selections.owners)
            .fieldOf("owners").codec();
    private static final WorldData.Type<PersistentSelections> TYPE = new WorldData.Type<>("atelier_selections",
            () -> new PersistentSelections(Map.of()), CODEC, DataFixTypes.SAVED_DATA_COMMAND_STORAGE);

    private final Map<UUID, Owner> owners = new HashMap<>();
    private Predicate<BlockPos> inBounds;

    private PersistentSelections(Map<UUID, Owner> owners) {
        owners.forEach((id, owner) -> {
            if (!owner.entries.isEmpty()) {
                this.owners.put(id, validated(owner.name, owner.entries));
            }
        });
    }

    static PersistentSelections get(ServerLevel level) {
        if (ScratchSpace.isScratch(level.dimension())) {
            throw new IllegalArgumentException("Draft worlds do not store persistent selections");
        }

        var selections = level.getDataStorage().computeIfAbsent(TYPE.factory(), TYPE.id());
        return selections.inBounds == null ? selections.inWorld(level::isInWorldBounds) : selections;
    }

    PersistentSelections inWorld(Predicate<BlockPos> bounds) {
        inBounds = bounds;
        return this;
    }

    JsonObject entries(UUID owner) {
        var result = new JsonObject();
        rows(owner).forEach((key, entry) -> result.add(key.toString(), entry.encode()));
        return result;
    }

    Map<UUID, Entry> rows(UUID owner) {
        var saved = owners.get(owner);
        return saved == null ? Map.of() : saved.entries;
    }

    String ownerName(UUID owner) {
        return owners.get(owner).name;
    }

    void forEachOwner(BiConsumer<UUID, String> consumer) {
        owners.forEach((id, owner) -> consumer.accept(id, owner.name));
    }

    boolean replace(UUID owner, String ownerName, JsonObject expected, JsonObject entries) {
        return replace(owner, ownerName, expected, entries, inBounds);
    }

    boolean replace(UUID owner, String ownerName, JsonObject expected, JsonObject entries, Predicate<BlockPos> bounds) {
        var previous = rows(owner);
        if (!previous.equals(parse(expected))) {
            throw new IllegalStateException("Persistent selections changed. Refresh before saving.");
        }

        return commit(owner, ownerName, previous, parse(entries), bounds);
    }

    void putProtection(UUID owner, String ownerName, UUID key, String label, BlockBox area) {
        var previous = rows(owner);
        var old = previous.get(key);
        var entry = old == null ? Entry.protection(label, area, previous.values()) : old.moveProtection(area);
        var next = new HashMap<>(previous);
        // Apply the same row validation to the generated protection as to a decoded row.
        next.put(key, Entry.parse(entry.encode()));
        commit(owner, ownerName, previous, next, inBounds);
    }

    boolean remove(UUID owner, String ownerName, UUID key) {
        var previous = rows(owner);
        if (!previous.containsKey(key)) {
            return false;
        }
        var next = new HashMap<>(previous);
        next.remove(key);
        return commit(owner, ownerName, previous, next, inBounds);
    }

    private boolean commit(UUID owner, String ownerName, Map<UUID, Entry> previous, Map<UUID, Entry> entries,
            Predicate<BlockPos> bounds) {
        var next = validated(ownerName, entries);
        next.entries.forEach((key, entry) -> {
            if (!bounds.test(entry.from) || !bounds.test(entry.to)) {
                throw new IllegalArgumentException("Selection outside this world");
            }
            var old = previous.get(key);
            if (old != null && (entry.ai != old.ai || old.adopted && !entry.adopted || entry.created != old.created)) {
                throw new IllegalArgumentException("Persistent selection creation data changed");
            }
        });
        if (next.entries.isEmpty() ? previous.isEmpty() : next.equals(owners.get(owner))) {
            return false;
        }

        if (next.entries.isEmpty()) {
            owners.remove(owner);
        } else {
            owners.put(owner, next);
        }
        setDirty();
        return true;
    }

    private static Map<UUID, Entry> parse(JsonObject entries) {
        var result = new HashMap<UUID, Entry>();
        entries.entrySet().forEach(item -> {
            if (!item.getValue().isJsonObject()) {
                throw new IllegalArgumentException("Expected a persistent selection object");
            }
            result.put(key(item.getKey()), Entry.parse(item.getValue().getAsJsonObject()));
        });
        return result;
    }

    private static Owner validated(String name, Map<UUID, Entry> entries) {
        if (name.isBlank() || name.codePoints().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Invalid persistent selection owner name");
        }
        if (entries.isEmpty()) {
            return new Owner(name, Map.of());
        }

        var ordered = new LinkedHashMap<UUID, Entry>();
        var names = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        var numbers = new HashSet<Integer>();
        entries.entrySet().stream().sorted(Comparator.<Map.Entry<UUID, Entry>>comparingLong(e -> e.getValue().created)
                .thenComparing(Map.Entry::getKey)).forEach(item -> {
                    var entry = item.getValue();
                    if (!(entry.name.isEmpty() ? numbers.add(entry.number) : names.add(entry.name))) {
                        throw new IllegalArgumentException("Duplicate persistent selection name or number");
                    }
                    ordered.put(item.getKey(), entry);
                });
        return new Owner(name, Collections.unmodifiableMap(ordered));
    }

    private static UUID key(String text) {
        var id = UUID.fromString(text);
        if (!id.toString().equals(text)) {
            throw new IllegalArgumentException("Expected a canonical selection UUID");
        }
        return id;
    }

    private static <T> DataResult<T> decode(Supplier<T> parser) {
        try {
            return DataResult.success(parser.get());
        } catch (IllegalArgumentException | IllegalStateException | JsonParseException invalid) {
            return DataResult.error(invalid::getMessage);
        }
    }

    private record Owner(String name, Map<UUID, Entry> entries) {
        private static final Codec<Owner> CODEC = RecordCodecBuilder.create(instance -> instance.group(
                Codec.STRING.fieldOf("name").forGetter(Owner::name),
                Codec.unboundedMap(KEY, ENTRY).fieldOf("entries").forGetter(Owner::entries))
                .apply(instance, Owner::new));
    }

    enum Permission {
        READ,
        WRITE,
        DENY
    }

    record Entry(BlockPos from, BlockPos to, boolean box, int number, String name, long created,
            boolean ai, boolean adopted, Permission permission) {
        static Entry protection(String title, BlockBox area, Collection<Entry> existing) {
            var names = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
            var numbers = new HashSet<Integer>();
            for (var entry : existing) {
                names.add(entry.name);
                numbers.add(entry.number);
            }
            String label = validName(title) && !names.contains(title) ? title : "";
            int number = 0;
            if (label.isEmpty()) {
                number = 1;
                while (numbers.contains(number)) {
                    number++;
                }
            }
            return new Entry(area.min(), area.max(), !area.min().equals(area.max()), number, label,
                    System.currentTimeMillis() << 20, true, false, Permission.READ);
        }

        Entry moveProtection(BlockBox area) {
            if (!ai || adopted || permission != Permission.READ) {
                throw new IllegalStateException("Protection is no longer an AI read-only selection");
            }
            return new Entry(area.min(), area.max(), !area.min().equals(area.max()), number, name, created,
                    true, false, Permission.READ);
        }

        private static Entry parse(JsonObject data) {
            if (data.size() != 9 || !data.has("box") || !data.has("name") || !data.has("ai") || !data.has("adopted")) {
                throw new IllegalArgumentException("Incomplete persistent selection");
            }

            var from = Values.point(data, "from");
            var to = Values.point(data, "to");
            boolean box = Values.flag(data, "box", false);
            int number = Values.integer(data, "number", -1, 0, 1_000_000);
            String name = Values.text(data, "name", "");
            String order = Values.text(data, "created", "");
            long created = Long.parseLong(order);
            boolean ai = Values.flag(data, "ai", false);
            boolean adopted = Values.flag(data, "adopted", false);
            var permission = Permission.valueOf(Values.text(data, "permission", ""));
            if (!box && !from.equals(to) || adopted && !ai || created < 0 || !Long.toString(created).equals(order)
                    || (name.isEmpty() ? number == 0 : number != 0 || !validName(name))) {
                throw new IllegalArgumentException("Invalid persistent selection");
            }
            return new Entry(from, to, box, number, name, created, ai, adopted, permission);
        }

        private static boolean validName(String name) {
            return name.equals(name.strip()) && name.length() <= 36
                    && !NUMBERED_NAME.matcher(name).matches() && name.codePoints().noneMatch(c -> {
                        int type = Character.getType(c);
                        return Character.isISOControl(c) || c == 167 || type == Character.FORMAT
                                || type == Character.SURROGATE;
                    });
        }

        BlockBox bounds() {
            return BlockBox.of(from, to);
        }

        JsonObject encode() {
            var data = new JsonObject();
            data.add("from", Values.point(from));
            data.add("to", Values.point(to));
            data.addProperty("box", box);
            data.addProperty("number", number);
            data.addProperty("name", name);
            data.addProperty("created", Long.toString(created));
            data.addProperty("ai", ai);
            data.addProperty("adopted", adopted);
            data.addProperty("permission", permission.name());
            return data;
        }
    }

    @Override
    public CompoundTag save(CompoundTag tag, HolderLookup.Provider registries) {
        return WorldData.save(CODEC, this, tag, registries);
    }
}
