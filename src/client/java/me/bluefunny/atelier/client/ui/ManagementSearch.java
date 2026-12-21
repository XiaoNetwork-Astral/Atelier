package me.bluefunny.atelier.client.ui;

import java.util.List;
import java.util.Locale;
import java.util.function.Function;

import net.minecraft.client.gui.Font;
import net.minecraft.network.chat.Component;

final class ManagementSearch {
    private String query = "";
    private boolean typing;
    private Panel.Field current;

    Panel.Field field(Window host, Font font, int x, int y, int width, Runnable reset) {
        var label = Component.translatable("atelier.search");
        if (current != null) {
            current.setX(x + 20);
            current.setY(y);
            current.setWidth(width - 25);
            if (typing)
                host.setFocused(current);
            return current;
        }
        var input = current = new Panel.Field(font, x, y, width, Panel.CONTROL, label, Panel.Icon.SEARCH);
        input.setMaxLength(80);
        input.setHint(label);
        input.setValue(query);
        input.setResponder(value -> {
            if (value.equals(query))
                return;
            query = value;
            typing = true;
            try {
                reset.run();
            } finally {
                typing = false;
            }
        });
        return input;
    }
    <T> List<T> filter(List<T> source, Function<T, String> text) {
        String key = query.strip().toLowerCase(Locale.ROOT);
        return key.isEmpty()
                ? source
                : source.stream().filter(item -> text.apply(item).toLowerCase(Locale.ROOT).contains(key)).toList();
    }
    String query() {
        return query;
    }
    boolean empty() {
        return query.isBlank();
    }
}
