package me.bluefunny.atelier.server;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Predicate;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;

import me.bluefunny.atelier.protocol.Values;

/** Wire format only: an outline cannot carry selection policy, metadata or work state. */
public final class SelectionOutlineMessage {
    public static final String SYNC = "outlineSync";
    public static final String EVENT = "selectionOutlines";
    static final int ROWS_PER_PART = 64;
    static final int MAX_PARTS = 16_384;
    static final int MAX_OUTLINES = MAX_PARTS * ROWS_PER_PART;
    static final int MAX_DIMENSION_LENGTH = 32_767;
    private static final int MAX_CREATOR_LENGTH = 64;

    private SelectionOutlineMessage() {
    }

    record Id(UUID owner, UUID key) {
    }

    public record Row(UUID owner, UUID key, String creator, BlockBox bounds) {
    }

    record Change(Id id, Row row) {
        static Change put(UUID owner, UUID key, String creator, BlockBox bounds) {
            return new Change(new Id(owner, key), new Row(owner, key, creator, bounds));
        }

        JsonArray encode() {
            var value = new JsonArray(row == null ? 2 : 4);
            value.add(id.owner().toString());
            value.add(id.key().toString());
            if (row != null) {
                value.add(row.creator());
                value.add(Values.box(row.bounds()));
            }
            return value;
        }
    }

    static JsonObject encode(String dimension, long epoch, long sequence, boolean replace, int part, int count,
            List<Change> changes) {
        var event = new JsonObject();
        event.addProperty(EVENT, true);
        event.addProperty("dimension", dimension);
        event.addProperty("epoch", epoch);
        event.addProperty("sequence", sequence);
        event.addProperty("replace", replace);
        event.addProperty("part", part);
        event.addProperty("parts", count);
        var rows = new JsonArray(changes.size());
        for (var change : changes) {
            rows.add(change.encode());
        }
        event.add("rows", rows);
        return event;
    }

    static UUID uuid(String text) {
        var uuid = UUID.fromString(text);
        if (!uuid.toString().equals(text)) {
            throw new IllegalArgumentException("Expected canonical outline UUID");
        }
        return uuid;
    }

    static boolean validCreator(String name) {
        if (name.length() > MAX_CREATOR_LENGTH || name.isBlank()) {
            return false;
        }
        for (int i = 0; i < name.length(); i++) {
            if (Character.isISOControl(name.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    static BlockBox bounds(JsonObject box) {
        if (box.size() != 2 || !box.has("from") || !box.has("to")) {
            throw new IllegalArgumentException("Expected two outline corners");
        }
        return Values.box(box);
    }

    /** A malformed, incomplete or obsolete transaction never modifies committed geometry. */
    public static final class Receiver<T> {
        private final Function<Row, T> convert;
        private Map<Id, T> rows = new LinkedHashMap<>();
        private long seen;
        private long committed;
        private Pending<T> pending;

        private static final class Pending<T> {
            final boolean replace;
            final int parts;
            final Map<Id, T> changes;
            int next;

            Pending(boolean replace, int parts, Map<Id, T> changes) {
                this.replace = replace;
                this.parts = parts;
                this.changes = changes;
            }
        }

        public Receiver(Function<Row, T> convert) {
            this.convert = convert;
        }

        public void reset() {
            clear();
            seen = 0;
        }

        public void clear() {
            rows.clear();
            pending = null;
            committed = 0;
        }

        public List<T> entries() {
            return List.copyOf(rows.values());
        }

        public boolean receive(JsonObject event, long epoch, String dimension, UUID viewer,
                Predicate<BlockPos> inBounds) {
            try {
                if (!Values.flag(event, EVENT, false) || Values.whole(event, "epoch", 0) != epoch
                        || !dimension.equals(Values.text(event, "dimension", ""))) {
                    return false;
                }
                long sequence = Values.whole(event, "sequence", 0);
                if (sequence <= committed || sequence < seen || sequence == 0) {
                    return false;
                }
                boolean fresh = sequence > seen;
                boolean replace = flag(event, "replace");
                int count = Values.integer(event, "parts", 0, 1, MAX_PARTS);
                int part = Values.integer(event, "part", -1, 0, count - 1);
                var assembly = fresh ? null : pending;
                if (fresh
                        ? part != 0 || (!replace && (committed == 0 || sequence != committed + 1))
                        : assembly == null || assembly.replace != replace || assembly.parts != count
                                || part != assembly.next) {
                    return false;
                }
                if (!(event.get("rows") instanceof JsonArray data) || data.size() > ROWS_PER_PART
                        || (data.isEmpty() && !(replace && count == 1))
                        || (part < count - 1 && data.size() != ROWS_PER_PART)) {
                    return false;
                }
                var changes = new LinkedHashMap<Id, T>();
                for (var value : data) {
                    if (!(value instanceof JsonArray row) || (row.size() != 2 && row.size() != 4)) {
                        throw new IllegalArgumentException("Invalid outline row");
                    }
                    var id = new Id(uuid(text(row, 0)), uuid(text(row, 1)));
                    if (id.owner().equals(viewer) || changes.containsKey(id)
                            || (assembly != null && assembly.changes.containsKey(id))) {
                        throw new IllegalArgumentException("Unexpected outline identity");
                    }
                    if (row.size() == 2) {
                        if (replace) {
                            throw new IllegalArgumentException("Unexpected outline removal");
                        }
                        changes.put(id, null);
                    } else {
                        var creator = text(row, 2);
                        if (!validCreator(creator) || !(row.get(3) instanceof JsonObject geometry)) {
                            throw new IllegalArgumentException("Invalid outline metadata");
                        }
                        var box = bounds(geometry);
                        if (!inBounds.test(box.min()) || !inBounds.test(box.max())) {
                            throw new IllegalArgumentException("Outline outside this world");
                        }
                        changes.put(id, convert.apply(new Row(id.owner(), id.key(), creator, box)));
                    }
                }
                if (fresh) {
                    seen = sequence;
                    assembly = new Pending<>(replace, count, changes);
                    pending = assembly;
                } else {
                    assembly.changes.putAll(changes);
                }
                if (++assembly.next < assembly.parts) {
                    return false;
                }
                pending = null;
                return commit(sequence, assembly);
            } catch (IllegalArgumentException invalid) {
                return false;
            }
        }

        private boolean commit(long sequence, Pending<T> completed) {
            if (!completed.replace && rows.size() + completed.changes.size() > MAX_OUTLINES) {
                int size = rows.size();
                for (var change : completed.changes.entrySet()) {
                    boolean exists = rows.containsKey(change.getKey());
                    size += change.getValue() == null ? (exists ? -1 : 0) : (exists ? 0 : 1);
                }
                if (size > MAX_OUTLINES) {
                    return false;
                }
            }
            committed = sequence;
            if (completed.replace) {
                if (rows.equals(completed.changes)) {
                    return false;
                }
                rows = completed.changes;
                return true;
            }
            boolean changed = false;
            for (var change : completed.changes.entrySet()) {
                var row = change.getValue();
                if (row == null) {
                    changed |= rows.remove(change.getKey()) != null;
                } else {
                    changed |= !row.equals(rows.put(change.getKey(), row));
                }
            }
            return changed;
        }

        private static boolean flag(JsonObject event, String key) {
            var value = event.get(key);
            if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isBoolean()) {
                throw new IllegalArgumentException("Expected boolean " + key);
            }
            return value.getAsBoolean();
        }

        private static String text(JsonArray row, int index) {
            var value = row.get(index);
            if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
                throw new IllegalArgumentException("Expected an outline string");
            }
            return value.getAsString();
        }
    }
}
