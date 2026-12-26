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
import net.minecraft.nbt.Tag;
import net.minecraft.nbt.TagParser;

import me.bluefunny.atelier.protocol.Values;

/** Typed SNBT values and literal path components, never commands or wildcard selectors. */
public final class NbtPatch {
    public static final int MAX_BYTES = 65536;
    private static final int MAX_DEPTH = 24;
    private static final Set<String> RESERVED = Set.of("id", "x", "y", "z", "keepPacked");

    private record Change(List<String> path, Tag value) {
    }

    private final List<Change> changes = new ArrayList<>();

    public NbtPatch(JsonObject patch) {
        if (patch == null || !Set.of("set", "remove").containsAll(patch.keySet())) {
            throw new IllegalArgumentException("NBT expects set and/or remove");
        }
        int bytes = 0;
        for (String action : List.of("set", "remove")) {
            if (!patch.has(action)) {
                continue;
            }
            if (!patch.get(action).isJsonArray()) {
                throw new IllegalArgumentException("Expected an array for " + action);
            }

            for (var element : patch.getAsJsonArray(action)) {
                if (changes.size() >= 64) {
                    throw new IllegalArgumentException("At most 64 NBT operations per patch");
                }
                boolean setting = action.equals("set");
                if (!element.isJsonObject() || !element.getAsJsonObject().keySet()
                        .equals(setting ? Set.of("path", "value") : Set.of("path"))) {
                    throw new IllegalArgumentException("Use path for remove and path plus SNBT value for set");
                }

                var item = element.getAsJsonObject();
                if (!item.get("path").isJsonArray()) {
                    throw new IllegalArgumentException("Expected NBT path as a string array");
                }
                var path = path(item.getAsJsonArray("path"));
                Tag value = null;
                if (setting) {
                    var snbt = Values.required(item, "value");
                    bytes += snbt.length();
                    if (bytes > 32768) {
                        throw new IllegalArgumentException("NBT patch exceeds 32768 characters");
                    }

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

                    check(value);
                }
                changes.add(new Change(path, value));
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
        depth(value, 0, new int[]{8192});
        if (value.sizeInBytes() > MAX_BYTES) {
            throw new IllegalArgumentException("Block entity exceeds 64 KiB NBT budget");
        }
    }

    private static void depth(Tag tag, int depth, int[] budget) {
        if (depth > MAX_DEPTH || --budget[0] < 0) {
            throw new IllegalArgumentException("Block entity nesting or entry limit");
        }
        if (tag instanceof CompoundTag compound) {
            for (var key : compound.getAllKeys()) {
                depth(compound.get(key), depth + 1, budget);
            }
        } else if (tag instanceof ListTag list) {
            for (var item : list) {
                depth(item, depth + 1, budget);
            }
        }
    }

    public CompoundTag apply(CompoundTag original) {
        check(original);
        var result = original.copy();
        for (var change : changes) {
            Tag parent = result;
            var path = change.path();
            for (int i = 0; i < path.size() - 1; i++) {
                var key = path.get(i);
                Tag child = get(parent, key);
                if (child == null && change.value() != null && parent instanceof CompoundTag compound) {
                    child = new CompoundTag();
                    compound.put(key, child);
                }

                if (child == null) {
                    throw new IllegalArgumentException("Unknown NBT path");
                }
                parent = child;
            }

            var last = path.getLast();
            Tag value = change.value();
            if (parent instanceof CompoundTag compound) {
                if (value == null) {
                    if (!compound.contains(last)) {
                        throw new IllegalArgumentException("Cannot remove absent NBT field");
                    }

                    compound.remove(last);
                } else {
                    compound.put(last, value.copy());
                }
            } else if (parent instanceof CollectionTag<?> list) {
                int index = index(list, last);
                if (value == null) {
                    list.remove(index);
                } else if (!(list instanceof ListTag) && list.get(index).getId() != value.getId()
                        || !list.setTag(index, value.copy())) {
                    throw new IllegalArgumentException("Wrong NBT array type");
                }
            } else {
                throw new IllegalArgumentException("NBT path crosses a scalar");
            }

            check(result);
        }
        return result;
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

    private static Tag get(Tag parent, String key) {
        if (parent instanceof CompoundTag compound) {
            return compound.get(key);
        }
        if (parent instanceof CollectionTag<?> list) {
            return list.get(index(list, key));
        }

        return null;
    }

    private static int index(CollectionTag<?> list, String key) {
        try {
            int i = Integer.parseInt(key);
            if (i >= 0 && i < list.size()) {
                return i;
            }
        } catch (NumberFormatException ignored) {
        }

        throw new IllegalArgumentException("Expected existing zero-based NBT list index");
    }
}
