package me.bluefunny.atelier.client;

import com.google.gson.JsonObject;

import net.minecraft.client.gui.Font;

import me.bluefunny.atelier.protocol.Values;

public final class DraftLabel {
    private DraftLabel() {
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
