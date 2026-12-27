package me.bluefunny.atelier.server;

import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.TreeSet;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;

/** Traverse in a stable order so a ticket can resume inside a single block entity. */
final class NbtDifferences {
    private static final int PAGE_FIELDS = 128;
    private static final int PAGE_BYTES = 16 * 1024;

    record Cursor(int field, int character) {
        static final Cursor START = new Cursor(0, 0);

        String token() {
            return field + "/" + character;
        }
    }

    private final Cursor start;
    private final JsonArray fields = new JsonArray();
    private int index;
    private int bytes;
    private Cursor next;

    private NbtDifferences(Cursor start) {
        this.start = start;
    }

    static void paths(CompoundTag expected, CompoundTag actual, JsonObject result) {
        var paths = new JsonArray();
        walk(expected, actual, new JsonArray(), (path, left, right) -> {
            paths.add(path);
            return paths.size() < PAGE_FIELDS;
        });

        // A diff reports reaching the display limit. Only a repair page promises another field.
        result.add("changedPaths", paths);
        result.addProperty("pathLimitReached", paths.size() >= PAGE_FIELDS);
    }

    static Cursor page(CompoundTag expected, CompoundTag actual, JsonObject item, Cursor start) {
        var result = new NbtDifferences(start);
        walk(expected, actual, new JsonArray(), result::append);
        item.add("nbtChanges", result.fields);
        if (result.next != null) {
            item.addProperty("nbtIncomplete", true);
        }

        return result.next;
    }

    private boolean append(JsonArray path, Tag expected, Tag actual) {
        int current = index++;
        if (current < start.field()) {
            return true;
        }
        if (fields.size() == PAGE_FIELDS) {
            next = new Cursor(current, 0);
            return false;
        }

        var field = new JsonObject();
        field.add("path", path);
        field.addProperty("target", expected == null ? null : expected.toString());
        field.addProperty("actual", actual == null ? null : actual.toString());
        String json = field.toString();
        int size = json.getBytes(StandardCharsets.UTF_8).length;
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
        int from = start.character();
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

    @FunctionalInterface
    private interface Visitor {
        boolean accept(JsonArray path, Tag expected, Tag actual);
    }

    private static boolean walk(Tag first, Tag second, JsonArray path, Visitor visitor) {
        if (Objects.equals(first, second)) {
            return true;
        }
        if (first instanceof CompoundTag a && second instanceof CompoundTag b) {
            var names = new TreeSet<>(a.getAllKeys());
            names.addAll(b.getAllKeys());

            for (var name : names) {
                var nested = path.deepCopy();
                nested.add(name);
                if (!walk(a.get(name), b.get(name), nested, visitor)) {
                    return false;
                }
            }

            return true;
        }
        if (first instanceof ListTag a && second instanceof ListTag b) {
            for (int i = 0; i < Math.max(a.size(), b.size()); i++) {
                var nested = path.deepCopy();
                nested.add(Integer.toString(i));
                if (!walk(i < a.size() ? a.get(i) : null, i < b.size() ? b.get(i) : null, nested, visitor)) {
                    return false;
                }
            }

            return true;
        }
        return visitor.accept(path, first, second);
    }
}
