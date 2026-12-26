package me.bluefunny.atelier.client;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.minecraft.client.gui.Font;

import me.bluefunny.atelier.protocol.Values;

public final class DraftLabel {
    private DraftLabel() {
    }

    private record Label(String title, String agent) {
        Label(JsonObject row) {
            this(Values.text(row, "title", "").toLowerCase(Locale.ROOT),
                    Values.text(row, "agent", "").toLowerCase(Locale.ROOT));
        }
    }

    public static void disambiguate(JsonArray rows) {
        var groups = new HashMap<Label, Integer>();
        var ambiguous = new HashSet<Label>();
        for (var value : rows) {
            var row = value.getAsJsonObject();
            var key = new Label(row);
            int group = row.get("group").getAsInt();
            var previous = groups.putIfAbsent(key, group);
            if (previous != null && previous != group) {
                ambiguous.add(key);
            }
        }

        for (var value : rows) {
            var row = value.getAsJsonObject();
            row.addProperty("ambiguous", ambiguous.contains(new Label(row)));
        }
    }

    public static String fit(JsonObject item, Font font, int width) {
        String title = Values.text(item, "title", "");
        String agent = Values.text(item, "agent", "");
        if (!agent.isEmpty()) {
            title = title.isEmpty() ? agent : title + "  " + agent;
        }

        if (!item.has("group") || title.isEmpty()) {
            return title;
        }
        boolean shortName = font.width(title) > width;
        String suffix = shortName || Values.flag(item, "ambiguous", false)
                ? " #" + item.get("group").getAsInt()
                : "";
        if (font.width(title + suffix) > width) {
            title = font.plainSubstrByWidth(title, Math.max(0, width - font.width("…" + suffix))) + "…";
        }

        return title + suffix;
    }
}
