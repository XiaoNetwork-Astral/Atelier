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
        var input = current = new Panel.Field(font, x + 20, y, width - 25, 20, label) {
            @Override
            public boolean isMouseOver(double mx, double my) {
                return visible && active && mx >= getX() - 20 && mx < getX() + getWidth() + 5
                        && my >= getY() && my < getY() + getHeight();
            }
            @Override
            public boolean mouseClicked(double mx, double my, int button) {
                return isMouseOver(mx, my)
                        && super.mouseClicked(Math.clamp(mx, getX(), getX() + getWidth() - 1), my, button);
            }
            @Override
            public void renderWidget(net.minecraft.client.gui.GuiGraphics g, int mx, int my, float delta) {
                super.renderWidget(g, mx, my, delta);
                if (alpha <= .01f)
                    return;
                int x0 = getX() - 20, y0 = getY();
                int ink = Panel.alpha(isFocused() ? Panel.AQUA : Panel.MUTED, alpha);
                g.fill(x0, y0, x0 + 15, y0 + 20, Panel.alpha(0xe407151e, alpha));
                g.fill(x0, y0 + 19, x0 + 15, y0 + 20, Panel.alpha(isFocused() ? Panel.AQUA : 0xff3f6576, alpha));
                Panel.Icon.SEARCH.draw(g, x0 + 10, y0 + 10, ink);
            }
        };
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
