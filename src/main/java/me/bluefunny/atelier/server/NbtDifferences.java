package me.bluefunny.atelier.server;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;
import java.util.TreeSet;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.minecraft.nbt.CollectionTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;

/** Traverse in a stable order so a ticket can resume inside a single block entity. */
final class NbtDifferences {
    static final int PAGE_FIELDS = 128;
    static final int PAGE_BYTES = 16 * 1024;

    record Cursor(int field, int character) {
        static final Cursor START = new Cursor(0, 0);
    }

    record Page(JsonArray fields, Cursor next, int omitted) {
    }

    static Tag select(Tag tag, List<String> path) {
        for (var key : path) {
            if (tag instanceof CompoundTag compound) {
                tag = compound.get(key);
            } else if (tag instanceof CollectionTag<?> list) {
                try {
                    int index = Integer.parseInt(key);
                    tag = index >= 0 && index < list.size() ? list.get(index) : null;
                } catch (NumberFormatException outside) {
                    return null;
                }
            } else {
                return null;
            }
        }

        return tag;
    }

    private final int limit;
    private final Cursor start;
    private final JsonArray fields = new JsonArray();
    private int index;
    private int bytes;
    private Cursor next;
    private int omitted;

    private NbtDifferences(Cursor start, int limit) {
        this.start = start;
        this.limit = limit;
    }

    static boolean paths(CompoundTag expected, CompoundTag actual, JsonObject result) {
        var page = paths(expected, actual, List.of(), Cursor.START, PAGE_FIELDS);
        result.add("changedPaths", page.fields());
        result.addProperty("pathLimitReached", page.fields().size() + page.omitted() >= PAGE_FIELDS);
        if (page.next() != null || page.omitted() > 0) {
            result.addProperty("partial", true);
        }
        if (page.omitted() > 0) {
            result.addProperty("omittedPaths", page.omitted());
        }
        return page.fields().isEmpty() && page.omitted() == 0;
    }

    static Page paths(Tag expected, Tag actual, List<String> prefix, Cursor start, int limit) {
        var result = new NbtDifferences(start, limit);
        walk(expected, actual, jsonPath(prefix), (path, left, right) -> result.appendPath(path));
        return new Page(result.fields, result.next, result.omitted);
    }

    static Page read(Tag tag, List<String> prefix, Cursor start, int limit) {
        var result = new NbtDifferences(start, limit);
        var path = jsonPath(prefix);
        if (tag instanceof CompoundTag compound) {
            for (var name : new TreeSet<>(compound.getAllKeys())) {
                if (!result.append(nested(path, name), compound.get(name), null, true)) {
                    break;
                }
            }
        } else if (tag instanceof CollectionTag<?> list) {
            for (int i = 0; i < list.size(); i++) {
                if (!result.append(nested(path, Integer.toString(i)), list.get(i), null, true)) {
                    break;
                }
            }
        } else if (tag != null) {
            result.append(path, tag, null, true);
        }

        return new Page(result.fields, result.next, 0);
    }

    private static JsonArray jsonPath(List<String> parts) {
        var path = new JsonArray(parts.size());
        parts.forEach(path::add);
        return path;
    }

    private static JsonArray nested(JsonArray path, String key) {
        var child = path.deepCopy();
        child.add(key);
        return child;
    }

    private boolean appendPath(JsonArray path) {
        int current = index++;
        if (current < start.field()) {
            return true;
        }
        if (fields.size() + omitted == limit) {
            next = new Cursor(current, 0);
            return false;
        }

        int size = encodedSize(path.toString());
        if (size > PAGE_BYTES) {
            omitted++;
        } else if (bytes + size > PAGE_BYTES) {
            next = new Cursor(current, 0);
            return false;
        } else {
            bytes += size;
            fields.add(path);
        }
        return true;
    }

    static Cursor page(CompoundTag expected, CompoundTag actual, JsonObject item, Cursor start) {
        var result = new NbtDifferences(start, PAGE_FIELDS);
        walk(expected, actual, new JsonArray(), (path, left, right) -> result.append(path, left, right, false));
        item.add("nbtChanges", result.fields);
        if (result.next != null) {
            item.addProperty("nbtIncomplete", true);
        }

        return result.next;
    }

    private boolean append(JsonArray path, Tag expected, Tag actual, boolean read) {
        int current = index++;
        if (current < start.field()) {
            return true;
        }
        if (fields.size() == limit) {
            next = new Cursor(current, 0);
            return false;
        }

        var field = new JsonObject();
        field.add("path", path);
        field.addProperty(read ? "value" : "target", expected == null ? null : expected.toString());
        if (!read) {
            field.addProperty("actual", actual == null ? null : actual.toString());
        }
        String json = field.toString();
        int size = encodedSize(json);
        if (bytes + size <= PAGE_BYTES) {
            bytes += size;
            fields.add(field);
            return true;
        }
        if (!fields.isEmpty()) {
            next = new Cursor(current, 0);
            return false;
        }

        // A single large array, path or string can exceed a page by itself. Split only at code point boundaries.
        int from = current == start.field() ? start.character() : 0;
        if (from >= json.length()) {
            throw new IllegalArgumentException("Invalid NBT page cursor");
        }
        int end = Math.min(json.length(), from + 2048);
        if (end < json.length() && Character.isHighSurrogate(json.charAt(end - 1))) {
            end--;
        }

        var part = new JsonObject();
        part.addProperty("fragment", json.substring(from, end));
        part.addProperty("last", end == json.length());
        fields.add(part);
        if (end < json.length()) {
            next = new Cursor(current, end);
            return false;
        }

        bytes = PAGE_BYTES;
        return true;
    }

    private static int encodedSize(String json) {
        return json.getBytes(StandardCharsets.UTF_8).length + 1;
    }

    @FunctionalInterface
    private interface Visitor {
        boolean accept(JsonArray path, Tag expected, Tag actual);
    }

    private static boolean walk(Tag first, Tag second, JsonArray path, Visitor visitor) {
        return Objects.equals(first, second) || walkDifferent(first, second, path, visitor);
    }

    private static boolean walkDifferent(Tag first, Tag second, JsonArray path, Visitor visitor) {
        if (first instanceof CompoundTag a && second instanceof CompoundTag b) {
            var names = new TreeSet<>(a.getAllKeys());
            names.addAll(b.getAllKeys());

            for (var name : names) {
                if (!walk(a.get(name), b.get(name), nested(path, name), visitor)) {
                    return false;
                }
            }

            return true;
        }
        if (first instanceof ListTag a && second instanceof ListTag b) {
            for (int i = 0; i < Math.max(a.size(), b.size()); i++) {
                if (!walk(i < a.size() ? a.get(i) : null, i < b.size() ? b.get(i) : null,
                        nested(path, Integer.toString(i)), visitor)) {
                    return false;
                }
            }

            return true;
        }
        return visitor.accept(path, first, second);
    }
}
