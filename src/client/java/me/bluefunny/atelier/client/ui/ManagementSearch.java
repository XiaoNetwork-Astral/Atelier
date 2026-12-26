package me.bluefunny.atelier.client.ui;

import java.util.List;
import java.util.Locale;
import java.util.function.Function;

import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.network.chat.Component;

final class ManagementSearch {
    private String query = "";
    private boolean typing;
    private Input current;

    static final class Input extends Panel.Field {
        private final Font type;

        Input(Font font, int x, int y, int width, Component label) {
            super(font, x, y, width - Panel.CONTROL, Panel.CONTROL, label, Panel.Icon.SEARCH);
            type = font;
        }

        void place(int x, int y, int width) {
            setX(x + 20);
            setY(y);
            setWidth(width - 20 - PAD - Panel.CONTROL);
        }

        @Override
        int fieldRight() {
            return super.fieldRight() + Panel.CONTROL;
        }

        private boolean clearAt(double mx, double my) {
            return !getValue().isEmpty() && isMouseOver(mx, my) && mx >= fieldRight() - Panel.CONTROL;
        }

        @Override
        public boolean mouseClicked(double mx, double my, int button) {
            if (button == 0 && clearAt(mx, my)) {
                setValue("");
                return true;
            }

            return super.mouseClicked(mx, my, button);
        }

        @Override
        public void renderWidget(GuiGraphics g, int mx, int my, float delta) {
            super.renderWidget(g, mx, my, delta);
            if (!getValue().isEmpty() && alpha > .01f) {
                boolean over = clearAt(mx, my);
                Panel.Icon.CLOSE.draw(g, fieldRight() - Panel.CONTROL / 2, getY() + getHeight() / 2,
                        Panel.alpha(over ? Panel.AQUA : Panel.MUTED, alpha));
                if (over) {
                    Panel.tooltip(g, type, Component.translatable("atelier.search.clear"), mx, my);
                }
            }
        }
    }

    Panel.Field field(Window host, Font font, int x, int y, int width, Runnable reset) {
        var label = Component.translatable("atelier.search");
        if (current != null) {
            current.place(x, y, width);
            if (typing) {
                host.setFocused(current);
            }

            return current;
        }
        var input = current = new Input(font, x, y, width, label);
        input.setMaxLength(80);
        input.setHint(label);
        input.setValue(query);
        input.setResponder(value -> {
            if (value.equals(query)) {
                return;
            }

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
