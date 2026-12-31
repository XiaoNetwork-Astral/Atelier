package me.bluefunny.atelier.edit;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.exceptions.CommandSyntaxException;

import net.minecraft.nbt.CollectionTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.nbt.TagParser;

import me.bluefunny.atelier.protocol.Values;

/** Typed SNBT values and literal path components, never commands or wildcard selectors. */
public final class NbtPatch {
    public static final int MAX_BYTES = 65536;
    private static final int MAX_DEPTH = 24;
    private static final int MAX_SNBT_CHARS = 32768;
    private static final int MAX_MODIFIED_UTF_BYTES = 65535;
    private static final Set<String> RESERVED = Set.of("id", "x", "y", "z", "keepPacked");
    private static final Set<String> ACTIONS = Set.of("set", "insert", "remove");
    private static final Set<String> VALUE_FIELDS = Set.of("path", "value");
    private static final Set<String> REMOVE_FIELDS = Set.of("path", "ifPresent");

    private record Budget(int bytes, int nodes, String description) {
    }

    private static final Budget WRITE = new Budget(MAX_BYTES, 8192, "64 KiB NBT write");
    private static final Budget READ = new Budget(1024 * 1024, 65536, "1 MiB NBT read");
    private static final Budget WORK = new Budget(READ.bytes() + WRITE.bytes(),
            READ.nodes() + WRITE.nodes(), "NBT intermediate");

    private enum Action {
        SET("set"),
        INSERT("insert"),
        REMOVE("remove");

        private final String key;

        Action(String key) {
            this.key = key;
        }
    }

    private record Change(Action action, List<String> path, Tag value, boolean ifPresent) {
    }

    private final List<Change> changes = new ArrayList<>();

    public NbtPatch(JsonObject patch) {
        if (patch == null || !ACTIONS.containsAll(patch.keySet())) {
            throw new IllegalArgumentException("NBT expects set, insert and/or remove");
        }
        int characters = 0;
        for (var action : Action.values()) {
            if (!patch.has(action.key)) {
                continue;
            }
            if (!patch.get(action.key).isJsonArray()) {
                throw new IllegalArgumentException("Expected an array for " + action.key);
            }

            for (var element : patch.getAsJsonArray(action.key)) {
                if (changes.size() >= 64) {
                    throw new IllegalArgumentException("At most 64 NBT operations per patch");
                }
                if (!element.isJsonObject()) {
                    throw new IllegalArgumentException("Expected an NBT operation object for " + action.key);
                }

                var item = element.getAsJsonObject();
                boolean removing = action == Action.REMOVE;
                if (removing
                        ? !item.has("path") || !REMOVE_FIELDS.containsAll(item.keySet())
                        : !VALUE_FIELDS.equals(item.keySet())) {
                    throw new IllegalArgumentException(
                            "Use path and optional ifPresent for remove, or path and SNBT value for set and insert");
                }
                if (!item.get("path").isJsonArray()) {
                    throw new IllegalArgumentException("Expected NBT path as a string array");
                }
                var path = path(item.getAsJsonArray("path"));
                Tag value = null;
                if (!removing) {
                    var snbt = Values.required(item, "value");
                    if (snbt.length() > MAX_SNBT_CHARS - characters) {
                        throw new IllegalArgumentException("NBT patch exceeds 32768 SNBT characters");
                    }
                    characters += snbt.length();

                    checkNesting(snbt);
                    try {
                        var reader = new StringReader(snbt);
                        value = new TagParser(reader).readValue();
                        reader.skipWhitespace();
                        if (reader.canRead()) {
                            throw new IllegalArgumentException("Trailing SNBT");
                        }
                    } catch (CommandSyntaxException | IllegalArgumentException ex) {
                        throw new IllegalArgumentException("Invalid SNBT value at operation " + (changes.size() + 1));
                    }

                    check(value, WORK);
                }
                changes.add(new Change(action, path, value, removing && Values.flag(item, "ifPresent", false)));
            }
        }

        if (changes.isEmpty()) {
            throw new IllegalArgumentException("Empty NBT patch");
        }
    }

    private static List<String> path(JsonArray raw) {
        if (raw.isEmpty() || raw.size() > MAX_DEPTH) {
            throw new IllegalArgumentException("NBT path requires 1 to 24 components");
        }
        var parts = new ArrayList<String>();
        for (var element : raw) {
            if (!element.isJsonPrimitive() || !element.getAsJsonPrimitive().isString() ||
                    element.getAsString().isEmpty() || element.getAsString().length() > 256) {
                throw new IllegalArgumentException("Use literal nonempty strings in NBT paths");
            }

            parts.add(element.getAsString());
        }
        if (RESERVED.contains(parts.getFirst())) {
            throw new IllegalArgumentException("Block entity identity, coordinates and packing are server-managed");
        }

        return List.copyOf(parts);
    }

    private static void checkNesting(String s) {
        int depth = 0;
        char quote = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (quote != 0) {
                if (c == '\\') {
                    i++;
                } else if (c == quote) {
                    quote = 0;
                }
            } else if (c == '"' || c == '\'') {
                quote = c;
            } else if (c == '{' || c == '[' || c == '(') {
                if (++depth > MAX_DEPTH) {
                    throw new IllegalArgumentException("SNBT nesting limit");
                }
            } else if (c == '}' || c == ']' || c == ')') {
                if (--depth < 0) {
                    throw new IllegalArgumentException("Unbalanced SNBT");
                }
            }
        }

        if (depth != 0 || quote != 0) {
            throw new IllegalArgumentException("Incomplete SNBT value");
        }
    }

    public static void check(Tag value) {
        check(value, WRITE);
    }

    public static void checkReadable(Tag value) {
        check(value, READ);
    }

    private static void check(Tag value, Budget budget) {
        // Bound depth and the aggregate before vanilla's recursive int size calculation.
        bound(value, 0, new int[]{budget.nodes()}, budget.bytes(), budget);
        if (value.sizeInBytes() > budget.bytes()) {
            throw overBudget(budget);
        }
    }

    private static long bound(Tag tag, int depth, int[] nodes, long remaining, Budget budget) {
        if (depth > MAX_DEPTH || --nodes[0] < 0) {
            throw new IllegalArgumentException("Block entity nesting or " + budget.description() + " entry limit");
        }
        if (remaining < 0) {
            throw overBudget(budget);
        }
        if (tag instanceof CompoundTag compound) {
            for (var key : compound.getAllKeys()) {
                if (budget == WRITE) {
                    checkPersistentString(key);
                }
                remaining = bound(compound.get(key), depth + 1, nodes, remaining - 2L * key.length(), budget);
            }
        } else if (tag instanceof ListTag list) {
            for (var item : list) {
                remaining = bound(item, depth + 1, nodes, remaining, budget);
            }
        } else {
            if ((tag instanceof CollectionTag<?> array && array.size() > remaining)
                    || (tag instanceof StringTag text && 2L * text.getAsString().length() > remaining)) {
                throw overBudget(budget);
            }
            if (budget == WRITE && tag instanceof StringTag text) {
                checkPersistentString(text.getAsString());
            }
            remaining -= tag.sizeInBytes();
            if (remaining < 0) {
                throw overBudget(budget);
            }
        }
        return remaining;
    }

    // Binary NBT uses DataOutput.writeUTF: NUL is two bytes, and each surrogate is three.
    private static void checkPersistentString(String value) {
        if (value.length() <= MAX_MODIFIED_UTF_BYTES / 3) {
            return;
        }

        int remaining = MAX_MODIFIED_UTF_BYTES;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            remaining -= c > 0 && c <= 0x7f ? 1 : c <= 0x7ff ? 2 : 3;
            if (remaining < 0) {
                throw new IllegalArgumentException(
                        "Block entity key or string exceeds the 65535-byte binary NBT limit");
            }
        }
    }

    private static IllegalArgumentException overBudget(Budget budget) {
        return new IllegalArgumentException("Block entity exceeds " + budget.description() + " budget");
    }

    public CompoundTag apply(CompoundTag original) {
        checkReadable(original);
        var result = applyToCheckedBase(original);
        if (!result.equals(original)) {
            check(result);
        }
        return result;
    }

    // Overlays can replace this candidate before the final write set is known.
    CompoundTag applyToCheckedBase(CompoundTag original) {
        var result = original.copy();
        for (var change : changes) {
            apply(result, change);
            if (change.action() != Action.REMOVE) {
                check(result, WORK);
            }
        }
        return result;
    }

    private static void apply(CompoundTag result, Change change) {
        Tag parent = result;
        var path = change.path();
        for (int i = 0; i < path.size() - 1; i++) {
            var key = path.get(i);
            Tag child;
            if (parent instanceof CompoundTag compound) {
                child = compound.get(key);
                if (child == null && change.action() == Action.SET) {
                    child = new CompoundTag();
                    compound.put(key, child);
                }
            } else if (parent instanceof CollectionTag<?> list) {
                int index = index(key);
                child = index < list.size() ? list.get(index) : null;
            } else {
                throw new IllegalArgumentException("NBT path crosses a scalar");
            }
            if (child == null) {
                if (change.ifPresent()) {
                    return;
                }
                throw new IllegalArgumentException("Unknown NBT path");
            }
            parent = child;
        }

        var last = path.getLast();
        if (parent instanceof CollectionTag<?> list) {
            editList(list, last, change);
        } else if (parent instanceof CompoundTag compound) {
            switch (change.action()) {
                case SET -> compound.put(last, change.value().copy());
                case INSERT -> throw new IllegalArgumentException("NBT insert requires an existing list or array");
                case REMOVE -> {
                    if (compound.contains(last)) {
                        compound.remove(last);
                    } else if (!change.ifPresent()) {
                        throw new IllegalArgumentException("Cannot remove absent NBT field");
                    }
                }
            }
        } else {
            throw new IllegalArgumentException("NBT path crosses a scalar");
        }
    }

    private static void editList(CollectionTag<?> list, String key, Change change) {
        var action = change.action();
        if (action == Action.INSERT) {
            int index = key.equals("append") ? list.size() : index(key);
            if (index > list.size()) {
                throw new IllegalArgumentException("NBT insert index exceeds list size");
            }
            if (!accepts(list, change.value()) || !list.addTag(index, change.value().copy())) {
                throw new IllegalArgumentException("Wrong NBT list or array type");
            }
            return;
        }

        int index = index(key);
        if (index >= list.size()) {
            if (change.ifPresent()) {
                return;
            }
            throw new IllegalArgumentException("Expected existing zero-based NBT list index");
        }
        if (action == Action.REMOVE) {
            list.remove(index);
        } else if (!accepts(list, change.value()) || !list.setTag(index, change.value().copy())) {
            throw new IllegalArgumentException("Wrong NBT list or array type");
        }
    }

    private static boolean accepts(CollectionTag<?> list, Tag value) {
        return switch (list.getId()) {
            case Tag.TAG_BYTE_ARRAY -> value.getId() == Tag.TAG_BYTE;
            case Tag.TAG_INT_ARRAY -> value.getId() == Tag.TAG_INT;
            case Tag.TAG_LONG_ARRAY -> value.getId() == Tag.TAG_LONG;
            default -> true;
        };
    }

    /** A fresh instance can reintroduce a startup flag that its running counterpart consumed. */
    public static boolean preservesRunningData(CompoundTag initial, CompoundTag running, CompoundTag reloaded) {
        for (var key : running.getAllKeys()) {
            if (!running.get(key).equals(reloaded.get(key))) {
                return false;
            }
        }

        for (var key : reloaded.getAllKeys()) {
            if (!running.contains(key) && !reloaded.get(key).equals(initial.get(key))) {
                return false;
            }
        }

        return true;
    }

    /** Native placement compares the whole tag. A stable decoder can still discard an untouched field. */
    public static boolean retained(CompoundTag intended, CompoundTag decoded) {
        return intended.equals(decoded);
    }

    private static int index(String key) {
        try {
            int i = Integer.parseInt(key);
            if (i >= 0) {
                return i;
            }
        } catch (NumberFormatException ignored) {
        }

        throw new IllegalArgumentException("Expected nonnegative zero-based NBT list index");
    }
}
