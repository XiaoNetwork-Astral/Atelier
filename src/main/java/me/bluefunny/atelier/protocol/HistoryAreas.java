package me.bluefunny.atelier.protocol;

import java.util.Set;
import java.util.function.Predicate;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import net.minecraft.core.BlockBox;

/** Historical coordinates are checked against the current mask, not the one in force when the data was saved. */
public final class HistoryAreas {
    private static final Set<String> VECTORS = Set.of("delta", "axisDirection", "radii", "step", "size", "scale");
    private static final Set<String> POINTS = Set.of("at", "position", "target", "cursor", "center", "start",
            "end", "lastChanged", "referencePoint", "anchorSupport", "outerAt", "innerAt", "requested", "actual",
            "base", "observedAt");
    private static final Set<String> POINT_LISTS = Set.of("path", "changes", "depends", "centers", "vertices",
            "positions", "overlaps");
    private static final Set<String> BOXES = Set.of("bounds", "area", "tile", "inside", "assignment", "pointSpan",
            "survey", "focus");

    private HistoryAreas() {
    }

    public static boolean snapshot(JsonObject selection, String dimension, Predicate<BlockBox> hidden) {
        try {
            if (!dimension.equals(Values.required(selection, "dimension")) || !selection.has("points")
                    || selection.has("position") && !selection.get("position").isJsonArray()) {
                return false;
            }
            for (var point : selection.getAsJsonArray("points")) {
                if (hidden.test(Values.box(point.getAsJsonObject()))) {
                    return false;
                }
            }
            return readable(selection, hidden);
        } catch (RuntimeException unknown) {
            return false;
        }
    }

    public static boolean readable(JsonObject fields, Predicate<BlockBox> hidden) {
        try {
            return clear(fields, hidden, 0);
        } catch (RuntimeException unknown) {
            return false;
        }
    }

    private static boolean clear(JsonElement value, Predicate<BlockBox> hidden, int depth) {
        if (depth > 64 || value == null || value.isJsonNull()) {
            return false;
        }
        if (value.isJsonArray()) {
            var array = value.getAsJsonArray();
            // An unfamiliar coordinate-shaped field is not evidence that a record is unrelated.
            if (array.size() == 3 && array.asList().stream()
                    .allMatch(item -> item.isJsonPrimitive() && item.getAsJsonPrimitive().isNumber())) {
                return false;
            }
            for (var item : array) {
                if (!clear(item, hidden, depth + 1)) {
                    return false;
                }
            }
            return true;
        }
        if (!value.isJsonObject()) {
            return true;
        }
        var object = value.getAsJsonObject();
        boolean region = object.has("from") && object.get("from").isJsonArray();
        if (region && hidden.test(Values.box(object))) {
            return false;
        }
        for (var field : object.entrySet()) {
            String key = field.getKey();
            var item = field.getValue();
            if (region && ("from".equals(key) || "to".equals(key))) {
                continue;
            }
            if (VECTORS.contains(key) && item.isJsonArray()
                    && item.getAsJsonArray().asList().stream().allMatch(v -> v.isJsonPrimitive()
                            && v.getAsJsonPrimitive().isNumber())) {
                continue;
            }
            if (POINTS.contains(key) && item.isJsonArray()) {
                if (hidden.test(BlockBox.of(Values.point(item, key)))) {
                    return false;
                }
            } else if (POINT_LISTS.contains(key) && item.isJsonArray()) {
                for (var point : item.getAsJsonArray()) {
                    if (point.isJsonObject()
                            ? !clear(point, hidden, depth + 1)
                            : hidden.test(BlockBox.of(Values.point(point, key)))) {
                        return false;
                    }
                }
            } else if (BOXES.contains(key) || "source".equals(key) && item.isJsonObject()) {
                if (!item.isJsonObject() || !item.getAsJsonObject().has("from")
                        || !item.getAsJsonObject().get("from").isJsonArray() || !clear(item, hidden, depth + 1)) {
                    return false;
                }
            } else if (!clear(item, hidden, depth + 1)) {
                return false;
            }
        }
        return true;
    }
}
