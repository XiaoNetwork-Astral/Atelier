package me.bluefunny.atelier.client;

import java.util.HexFormat;
import java.util.Set;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import net.minecraft.client.resources.language.I18n;
import net.minecraft.core.BlockBox;

import me.bluefunny.atelier.client.ui.RegionCoordinates;
import me.bluefunny.atelier.protocol.Values;

record EntityQuestion(BlockBox bounds, String text) {
    private static final Set<String> OPERATIONS = Set.of("copy", "move", "create", "edit", "delete", "group",
            "ungroup", "undo");

    static EntityQuestion format(JsonObject preview) {
        String op = Values.required(preview, "op");
        if (!OPERATIONS.contains(op)) {
            throw new IllegalArgumentException("Unknown entity approval operation: " + op);
        }

        var area = preview.getAsJsonObject("bounds");
        var from = Values.point(area, "from");
        var to = Values.point(area, "to");
        int affected = count(preview, "affected");
        var text = new StringBuilder(I18n.get("atelier.entity.confirm", I18n.get("atelier.entity.op." + op)));
        text.append('\n').append(I18n.get("atelier.entity.counts", affected, count(preview, "created"),
                count(preview, "removed"), count(preview, "changed")));
        text.append('\n').append(I18n.get("atelier.entity.bounds", RegionCoordinates.point(from).getString(),
                RegionCoordinates.point(to).getString()));

        var kinds = preview.getAsJsonObject("kinds");
        text.append('\n').append(I18n.get("atelier.entity.kinds"));
        for (var kind : kinds.keySet().stream().sorted().toList()) {
            text.append('\n').append(kind).append(" × ").append(count(kinds, kind));
        }

        if (preview.has("root")) {
            text.append('\n').append(I18n.get("atelier.entity.root", Values.id(preview, "root")));
        }
        var patch = preview.getAsJsonObject("display");
        if (patch != null) {
            for (var key : patch.keySet()) {
                if (key.equals("kind")) {
                    continue;
                }
                if (key.equals("text")) {
                    text.append('\n').append(I18n.get("atelier.entity.text", quoted(Values.text(patch, key, ""))));
                } else {
                    var value = patch.get(key);
                    String shown = value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()
                            ? quoted(value.getAsString())
                            : value.toString();
                    text.append('\n').append(I18n.get("atelier.entity.display." + key, shown));
                }
            }
        }
        var sample = preview.getAsJsonArray("sample");
        if (!sample.isEmpty()) {
            text.append('\n').append(I18n.get("atelier.entity.sample"));
        }
        boolean shortened = false;
        for (var value : sample) {
            var item = value.getAsJsonObject();
            text.append('\n').append(Values.required(item, "type")).append(' ').append(Values.id(item, "id"));
            if (item.has("beforeMarker") || item.has("afterMarker")) {
                if (item.has("beforeMarker")) {
                    text.append('\n').append(marker("before", item.getAsJsonObject("beforeMarker")));
                }
                if (item.has("afterMarker")) {
                    text.append('\n').append(marker("after", item.getAsJsonObject("afterMarker")));
                }
                continue;
            }
            if (item.has("from") && item.has("to")) {
                text.append('\n').append(point(item, "from")).append(" → ").append(point(item, "to"));
            } else if (item.has("from")) {
                text.append('\n').append(I18n.get("atelier.entity.from", point(item, "from")));
            } else if (item.has("to")) {
                text.append('\n').append(I18n.get("atelier.entity.to", point(item, "to")));
            }
            if (item.has("yaw")) {
                text.append('\n').append(I18n.get("atelier.entity.yaw", number(item.get("yaw"), "yaw")));
            }
            if (item.has("pitch")) {
                text.append(item.has("yaw") ? "  " : "\n")
                        .append(I18n.get("atelier.entity.pitch", number(item.get("pitch"), "pitch")));
            }
            if (item.has("text") && (patch == null || !patch.has("text"))) {
                String content = Values.text(item, "text", "");
                text.append('\n').append(I18n.get("atelier.entity.text", quoted(content)));
                shortened |= content.endsWith("…");
            }
        }
        if (affected > sample.size()) {
            text.append('\n').append(I18n.get("atelier.entity.more", affected - sample.size()));
        }
        if (shortened) {
            text.append('\n').append(I18n.get("atelier.entity.text_shortened"));
        }
        return new EntityQuestion(BlockBox.of(from, to), text.toString());
    }

    private static String marker(String side, JsonObject area) {
        var name = Values.text(area, "name", "");
        return I18n.get("atelier.entity.marker." + side,
                RegionCoordinates.point(Values.point(area, "from")).getString(),
                RegionCoordinates.point(Values.point(area, "to")).getString(),
                name.isEmpty() ? I18n.get("atelier.entity.marker.unnamed") : quoted(name));
    }

    private static int count(JsonObject object, String field) {
        return Values.integer(object, field, -1, 0, Integer.MAX_VALUE);
    }

    private static String point(JsonObject object, String field) {
        var position = object.getAsJsonArray(field);
        if (position.size() != 3) {
            throw new IllegalArgumentException("Expected " + field + " as [x,y,z]");
        }
        return "[" + number(position.get(0), field) + ", " + number(position.get(1), field) + ", "
                + number(position.get(2), field) + "]";
    }

    private static double number(JsonElement value, String field) {
        if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber()) {
            double number = value.getAsDouble();
            if (Double.isFinite(number)) {
                return number;
            }
        }
        throw new IllegalArgumentException("Expected a finite number for " + field);
    }

    private static String quoted(String content) {
        // Render display text as a quoted value, not as approval UI lines or formatting.
        var value = new StringBuilder(content.length() + 2).append('"');
        for (int i = 0; i < content.length(); i++) {
            char c = content.charAt(i);
            switch (c) {
                case '\n' -> value.append("\\n");
                case '\r' -> value.append("\\r");
                case '\t' -> value.append("\\t");
                case '\\', '"' -> value.append('\\').append(c);
                default -> {
                    if (Character.isISOControl(c) || c == '§' || c == 0x061C || c == 0x200E || c == 0x200F
                            || c >= 0x2028 && c <= 0x202E || c >= 0x2066 && c <= 0x206F) {
                        value.append("\\u").append(HexFormat.of().toHexDigits(c));
                    } else {
                        value.append(c);
                    }
                }
            }
        }
        return value.append('"').toString();
    }
}
