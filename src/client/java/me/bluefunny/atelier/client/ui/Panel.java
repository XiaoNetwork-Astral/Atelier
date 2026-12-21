package me.bluefunny.atelier.client.ui;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.network.chat.Component;

final class Panel {
    private static final int HINT = 0xff9aa7af;
    static final int GREEN = 0xff69f59e;
    static final int RED = 0xffff686e;
    static final int INK = 0xffedf7fc;
    static final int MUTED = 0xffa3bfce;
    static final int AQUA = 0xff81dce6;
    static final int WARN = 0xffffa399;

    static Component level(String level) {
        return level.isEmpty() ? Component.translatable("atelier.model.auto") : Component.literal(level);
    }

    private Panel() {
    }

    static int alpha(int color, float opacity) {
        return color & 0xffffff | (int) ((color >>> 24) * opacity) << 24;
    }

    // Each pixel is painted once, including the corners of translucent surfaces.
    static void surface(GuiGraphics g, int x, int y, int w, int h, int color) {
        surface(g, x, y, w, h, color, true, true);
    }

    static void surface(GuiGraphics g, int x, int y, int w, int h, int color, boolean first, boolean last) {
        if (w <= 0 || h <= 0 || (color >>> 24) == 0)
            return;
        int cut = Math.min(w, h) >= 14 ? 3 : Math.min(w, h) >= 9 ? 2 : Math.min(w, h) >= 4 ? 1 : 0;
        if (cut == 0) {
            g.fill(x, y, x + w, y + h, color);
            return;
        }
        int end = x + w, bottom = y + h;
        if (first) {
            g.fill(x + cut, y, end - cut, y + 1, color);
            if (cut > 1)
                g.fill(x + 1, y + 1, end - 1, y + cut, color);
        }
        if (last) {
            g.fill(x + cut, bottom - 1, end - cut, bottom, color);
            if (cut > 1)
                g.fill(x + 1, bottom - cut, end - 1, bottom - 1, color);
        }
        g.fill(x, first ? y + cut : y, end, last ? bottom - cut : bottom, color);
    }

    static void frame(GuiGraphics g, int x, int y, int w, int h, float opacity) {
        surface(g, x + 2, y + 3, w, h, alpha(0x4603070e, opacity));
        surface(g, x, y, w, h, alpha(0xf00f1e2a, opacity));
        g.fill(x + 4, y, x + w - 4, y + 1, alpha(0x603f6371, opacity));
        g.fill(x + 9, y, x + 29, y + 1, alpha(AQUA, opacity));
    }

    static final int DIVIDER = 0xff2c4757;
    static final int HEADER = 30;
    static final int FOOTER = 32;
    static final int INSET = 10;
    static final int CONTROL = 18;
    static final int GAP = 4;
    static final int STEP = CONTROL + GAP;
    static final int ITEM = 26;
    static final int ITEM_STEP = ITEM + GAP;
    static final int HEADER_Y = (HEADER - CONTROL) / 2;
    static final int FOOTER_Y = (FOOTER + CONTROL) / 2;
    static final int ICON_END = INSET + CONTROL;
    static final int PAGE_FIRST = GAP + STEP;

    static int windowWidth(int screen) {
        return Math.min(screen - 16, Math.clamp(screen * 43 / 100, 356, 380));
    }

    static int windowHeight(int screen) {
        return Math.min(screen - 14, Math.clamp(screen / 2, 208, 228));
    }

    static int listHeight(int available, int count, int stride) {
        int capacity = Math.max(1, (available - 68) / stride);
        int shown = Math.clamp(count, 1, Math.min(capacity, 6));
        return Math.min(available, Math.max(110, 68 + shown * stride));
    }

    static void outline(GuiGraphics g, int x, int y, int w, int h, int color) {
        g.fill(x + 3, y, x + w - 3, y + 1, color);
        g.fill(x + 3, y + h - 1, x + w - 3, y + h, color);
        g.fill(x, y + 3, x + 1, y + h - 3, color);
        g.fill(x + w - 1, y + 3, x + w, y + h - 3, color);
        for (int i = 0; i < 2; i++) {
            int l = x + 2 - i, r = x + w - 3 + i;
            g.fill(l, y + 1 + i, l + 1, y + 2 + i, color);
            g.fill(r, y + 1 + i, r + 1, y + 2 + i, color);
            g.fill(l, y + h - 2 - i, l + 1, y + h - 1 - i, color);
            g.fill(r, y + h - 2 - i, r + 1, y + h - 1 - i, color);
        }
    }

    static void divisions(GuiGraphics g, int x, int y, int width, int height, float opacity) {
        surface(g, x + 4, y + HEADER, width - 8, height - HEADER - FOOTER, alpha(0xd9142836, opacity));
    }

    static void listItem(GuiGraphics g, int x, int y, int width, boolean hover, int accent, float opacity) {
        surface(g, x, y, width, ITEM, alpha(hover ? 0xff294554 : accent != 0 ? 0xff203e4e : 0xff1a3040, opacity));
        if (accent != 0)
            g.fill(x, y + 5, x + 2, y + ITEM - 5, accent);
    }

    static void tooltip(GuiGraphics g, Font font, Component text, int x, int y) {
        if (x < 0 || y < 0)
            return;
        if (Minecraft.getInstance().screen instanceof Window window)
            window.hover(text, x, y);
        else
            g.setTooltipForNextFrame(font, text, x, y);
    }

    static void drawTooltip(GuiGraphics g, Font font, Component label, int mx, int my) {
        var lines = font.split(label, Math.clamp(g.guiWidth() - 26, 1, 228));
        if (lines.isEmpty())
            return;
        int count = Math.min(lines.size(), Math.max(1, (g.guiHeight() - 16) / 11));
        int width = lines.stream().limit(count).mapToInt(font::width).max().orElse(0) + 16;
        int height = count * 11 + 9;
        int x = Math.clamp(mx - width / 2, 4, Math.max(4, g.guiWidth() - width - 4));
        int y = my - height - 10;
        if (y < 4)
            y = Math.max(4, Math.min(my + 14, g.guiHeight() - height - 4));
        g.nextStratum();
        surface(g, x + 1, y + 2, width, height, 0x72040d14);
        surface(g, x, y, width, height, 0xff203949);
        outline(g, x, y, width, height, 0xff3d6172);
        for (int i = 0; i < count; i++)
            g.drawString(font, lines.get(i), x + 8, y + 6 + i * 11, INK, false);
    }

    static String fit(Font font, String text, int width) {
        if (font.width(text) <= width)
            return text;
        return font.plainSubstrByWidth(text, Math.max(0, width - font.width("…"))) + "…";
    }

    enum Icon {
        CHAT(0x3fe, 0x401, 0x401, 0x4a9, 0x401, 0x401, 0x33e, 0x140, 0x180, 0x100, 0),

        LAYERS(0x20, 0xd8, 0x306, 0x401, 0x306, 0xd8, 0x421, 0x306, 0xd8, 0x20, 0),

        LIST(0, 0x600, 0x67f, 0, 0x600, 0x67f, 0, 0x600, 0x67f, 0, 0),

        TREE(0x70, 0x70, 0x70, 0x20, 0x3fe, 0x222, 0x222, 0x777, 0x777, 0x777, 0),

        PEOPLE(0, 0x1c0, 0x1ce, 0x1ce, 0xe, 0x1c0, 0x3e0, 0x7df, 0x7df, 0, 0),

        FOLD(0, 0, 0, 32, 112, 248, 508, 1022, 0, 0, 0),

        UNFOLD(0, 0, 0, 1022, 508, 248, 112, 32, 0, 0, 0),

        BUILD(0x70, 0xf8, 0x1fc, 0x38e, 0x707, 0x6e2, 0x1c0, 0x380, 0x700, 0x600, 0),

        BIN(0x70, 0x7ff, 0, 0x202, 0x252, 0x252, 0x252, 0x252, 0x202, 0x1fc, 0),

        REWIND(0, 0x80, 0x100, 0x3fc, 0x102, 0x81, 1, 2, 0xfc, 0, 0),

        ROBOT(0x20, 0x20, 0x1fc, 0x104, 0x555, 0x505, 0x104, 0x174, 0x104, 0x1fc, 0),

        CHECK(0, 1, 2, 4, 8, 0x410, 0x220, 0x140, 0x80, 0, 0),

        SEARCH(0xf0, 0x108, 0x204, 0x204, 0x204, 0x108, 0xf8, 0x04, 0x02, 0x01, 0),

        REFRESH(0x70, 0x18c, 0x202, 0x401, 0x407, 0x701, 0x401, 0x202, 0x18c, 0x70, 0),

        QUESTION(0x0f8, 0x104, 0x104, 0x008, 0x010, 0x020, 0x020, 0, 0x020, 0x020, 0),

        SLIDERS(0x180, 0x7fe, 0x180, 0, 0x18, 0x7fe, 0, 0xc0, 0x7fe, 0xc0, 0),

        LOCK(0x70, 0x88, 0x88, 0x88, 0x1fc, 0x104, 0x124, 0x124, 0x104, 0x1fc, 0),

        LEFT(0, 0x7ff, 0x481, 0x481, 0x481, 0x481, 0x481, 0x481, 0x7ff, 0, 0),

        RIGHT(0, 0x7ff, 0x409, 0x409, 0x409, 0x409, 0x409, 0x409, 0x7ff, 0, 0),

        ADD(0, 0x60, 0x60, 0x60, 0x3fc, 0x3fc, 0x60, 0x60, 0x60, 0, 0),

        CLOSE(0, 0x204, 0x108, 0x90, 0x60, 0x60, 0x90, 0x108, 0x204, 0, 0),

        GEAR(0x60, 0x2f4, 0x30c, 0x264, 0x696, 0x696, 0x264, 0x30c, 0x2f4, 0x60, 0),

        SEND(0, 0x002, 0x002, 0x002, 0x082, 0x102, 0x3fe, 0x100, 0x80, 0, 0),

        STOP(0, 0, 0x1f8, 0x1f8, 0x1f8, 0x1f8, 0x1f8, 0x1f8, 0, 0, 0),

        BOX(0x70e, 0x402, 0x402, 0, 0x60, 0x60, 0, 0x402, 0x402, 0x70e, 0),

        LINK(0x3c, 0x42, 0x82, 0x94, 0x28, 0x140, 0x290, 0x410, 0x420, 0x3c0, 0),

        NEXT(0, 0x80, 0x40, 0x20, 0x10, 0x10, 0x20, 0x40, 0x80, 0, 0),

        BACK(0, 0x8, 0x10, 0x20, 0x40, 0x40, 0x20, 0x10, 0x8, 0, 0);

        private final int[] rows;
        private final int originX;

        Icon(int... rows) {
            this.rows = rows;
            // Center the ink, including glyphs with asymmetric blank columns.
            int columns = 0;
            for (int row : rows)
                columns |= row;
            int first = Integer.numberOfTrailingZeros(columns);
            int end = Integer.SIZE - Integer.numberOfLeadingZeros(columns);
            originX = (first + end + 1) / 2;
        }

        void draw(GuiGraphics g, int cx, int cy, int color) {
            for (int row = 0; row < rows.length; row++) {
                int bits = rows[row];
                while (bits != 0) {
                    int start = Integer.numberOfTrailingZeros(bits);
                    int run = Integer.numberOfTrailingZeros(~(bits >>> start));
                    int x = cx + originX - start;
                    g.fill(x - run, cy - 5 + row, x, cy - 4 + row, color);
                    bits &= ~(((1 << run) - 1) << start);
                }
            }
        }
    }

    static Action icon(int x, int y, String key, Icon icon, Runnable run) {
        return new Action(x, y, CONTROL, CONTROL, Component.translatable(key), b -> run.run(), icon);
    }

    static Action button(int x, int y, int w, Component text, Runnable run) {
        return new Action(x, y, w, CONTROL, text, b -> run.run(), null);
    }

    static Action action(Component label, Button.OnPress handler) {
        return new Action(0, 0, 0, 0, label, handler, null);
    }

    static Action copy(String key, java.util.function.Supplier<String> text) {
        return action(Component.translatable(key), button -> {
            var control = (Action) button;
            try {
                Minecraft.getInstance().keyboardHandler.setClipboard(text.get());
                control.feedback = Component
                        .translatable(key.equals("atelier.http.copy") ? "atelier.copy.http_done" : "atelier.copy.done");
                control.feedbackColor = GREEN;
            } catch (RuntimeException failure) {
                control.feedback = Component.translatable("atelier.copy.failed");
                control.feedbackColor = RED;
            }
            control.until = System.nanoTime() + 2_000_000_000L;
        });
    }
    static int connectionColor(me.bluefunny.atelier.client.AtelierSession session) {
        return switch (session.connectionKey()) {
            case "atelier.online" -> GREEN;
            case "atelier.wait_peer", "atelier.codex.connecting", "atelier.api.configured" -> AQUA;
            default -> RED;
        };
    }

    static final class Action extends Button {
        private Component feedback;
        private int feedbackColor;
        private long until;
        Action bounds(int x, int y, int w, int h) {
            setWidth(w);
            setHeight(h);
            setPosition(x, y);
            return this;
        }
        private Icon icon;
        private Icon leading;
        private boolean warning;
        private long guard;
        Action leading(Icon image) {
            leading = image;
            return this;
        }
        Action warning(boolean value) {
            warning = value;
            return this;
        }
        Action confirm(boolean value) {
            if (value)
                guard = System.nanoTime() + 300_000_000L;
            return this;
        }
        @Override
        public void onPress() {
            if (guard == 0 || net.minecraft.client.gui.screens.Screen.hasShiftDown() || System.nanoTime() >= guard)
                super.onPress();
        }
        void icon(String key, Icon image) {
            icon = image;
            setMessage(Component.translatable(key));
        }
        private java.util.function.Supplier<me.bluefunny.atelier.client.AtelierSession.RunState> state;
        private java.util.function.BooleanSupplier waiting;
        Action status(java.util.function.Supplier<me.bluefunny.atelier.client.AtelierSession.RunState> state,
                java.util.function.BooleanSupplier waiting) {
            this.state = state;
            this.waiting = waiting;
            return this;
        }
        private boolean selected;
        private boolean primary;
        private boolean navigation;
        Action primary() {
            primary = true;
            return this;
        }
        Action navigation(Icon image) {
            navigation = true;
            return leading(image).aligned();
        }
        private boolean arrow, aligned, danger, dropdown, popup, wrap;
        Action wrapped() {
            wrap = true;
            return this;
        }
        private String value = "";
        Action danger(boolean danger) {
            this.danger = danger;
            return this;
        }
        Action value(String value) {
            this.value = value;
            return this;
        }
        private Boolean toggle;
        Action toggle(boolean state) {
            toggle = state;
            return aligned();
        }
        Action aligned() {
            aligned = true;
            return this;
        }

        Action(int x, int y, int width, int height, Component text, OnPress press, Icon icon) {
            super(x, y, width, height, text, press, DEFAULT_NARRATION);
            this.icon = icon;
        }
        private Component help;

        void help(Component message) {
            this.help = message;
        }

        Action selected(boolean value) {
            selected = value;
            return this;
        }
        private boolean first, last;

        void menuEdges(boolean first, boolean last) {
            this.first = first;
            this.last = last;
        }

        Action popup() {
            popup = true;
            return aligned();
        }

        Action dropdown() {
            dropdown = true;
            return arrow();
        }
        Action arrow() {
            arrow = true;
            return this;
        }

        @Override
        protected void renderWidget(GuiGraphics g, int mouseX, int mouseY, float delta) {
            int x = getX(), y = getY(), w = getWidth(), h = getHeight();
            boolean over = active && isHoveredOrFocused();
            int ink = !active
                    ? 0xff73909e
                    : warning ? 0xffffda56 : danger ? RED : icon == Icon.STOP ? WARN : over || selected ? AQUA : INK;
            if (alpha <= .01f || w <= 0)
                return;
            if (active && (isHovered() || isFocused() && Minecraft.getInstance().getLastInputType().isKeyboard())
                    && (help != null || icon != null && icon != Icon.CLOSE && icon != Icon.GEAR)) {
                boolean focus = !isHovered();
                Panel.tooltip(g, Minecraft.getInstance().font, help == null ? getMessage() : help,
                        focus ? x + w / 2 : mouseX, focus ? y : mouseY);
            }
            if (primary && active)
                ink = 0xff082b34;
            if (navigation && active && !over && !selected)
                ink = MUTED;
            ink = Panel.alpha(ink, alpha);
            if (popup)
                g.nextStratum();
            if (primary || icon == null && !navigation || over || selected) {
                int tone = !active
                        ? 0xff1b2e3b
                        : primary
                                ? over ? 0xffa0e6eb : AQUA
                                : danger
                                        ? over ? 0xff50323e : 0xff362532
                                        : selected
                                                ? over ? 0xff29566a : 0xff214758
                                                : over
                                                        ? 0xff294554
                                                        : popup
                                                                ? 0xff1e3646
                                                                : aligned ? 0xf51a3040 : 0xff233e4f;
                surface(g, x, y, w, h, Panel.alpha(tone, alpha), !popup || first, !popup || last);
            }
            if (feedback != null && System.nanoTime() < until) {
                var font = Minecraft.getInstance().font;
                var message = fit(font, feedback.getString(), w - 12);
                g.drawString(font, message, x + (w - font.width(message)) / 2, y + (h - 8) / 2,
                        Panel.alpha(feedbackColor, alpha), false);
                return;
            }
            if (icon != null) {
                icon.draw(g, x + w / 2, y + h / 2, ink);
            } else {
                Font font = Minecraft.getInstance().font;
                if (leading != null) {
                    leading.draw(g, x + 12, y + h / 2, ink);
                    x += 17;
                    w -= 17;
                }
                boolean question = waiting != null && waiting.getAsBoolean();
                int right = arrow ? 23 : 9;
                String suffix = fit(font, value,
                        Math.max(0, w - Math.min(font.width(getMessage()), w / 2) - right - 16));
                if (!value.isEmpty())
                    g.drawString(font, suffix, x + w - right - font.width(suffix), y + (h - 8) / 2,
                            Panel.alpha(MUTED, alpha), false);
                String text = fit(font, getMessage().getString(),
                        w - font.width(suffix) - (value.isEmpty() ? 0 : 8) - (popup && selected ? 18 : 0)
                                - (toggle != null
                                        ? 46
                                        : state != null ? question ? 34 : 26 : arrow ? 28 : aligned ? 18 : 10));
                if (wrap) {
                    var rows = font.split(getMessage(), w - 30);
                    int blockHeight = Math.max(8, rows.size() * 11 - 3);
                    float scale = Math.min(1f, (h - 4f) / blockHeight);
                    g.pose().pushMatrix();
                    g.pose().translate(x + 9, y + Math.round((h - blockHeight * scale) / 2)).scale(scale);
                    for (int i = 0; i < rows.size(); i++)
                        g.drawString(font, rows.get(i), 0, i * 11, ink, false);
                    g.pose().popMatrix();
                } else
                    g.drawString(font, text, x + (arrow || aligned ? 9 : (w - font.width(text)) / 2), y + (h - 8) / 2,
                            ink,
                            false);
                if (popup && selected)
                    Icon.CHECK.draw(g, x + w - 14, y + h / 2, ink);
                if (toggle != null) {
                    int tx = x + w - 31, ty = y + (h - 12) / 2;
                    int track = !active ? 0xff3b5360 : toggle ? AQUA : 0xff65808e;
                    surface(g, tx, ty, 22, 12, Panel.alpha(track, alpha));
                    if (!toggle)
                        surface(g, tx + 1, ty + 1, 20, 10, Panel.alpha(0xff1b3240, alpha));
                    if (toggle)
                        surface(g, tx + 12, ty + 2, 8, 8, Panel.alpha(0xff0b3641, alpha));
                    else
                        surface(g, tx + 3, ty + 3, 6, 6, Panel.alpha(MUTED, alpha));
                }
                if (state != null) {
                    int color = Panel.alpha(state.get().color, alpha);
                    int sx = x + w - 13, sy = y + h / 2 - 2;
                    g.fill(sx, sy, sx + 5, sy + 5, color);
                    if (question)
                        g.drawString(font, "?", sx - font.width("?") - 2, sy - 2, color, false);
                } else if (dropdown) {
                    for (int i = 0; i < 4; i++)
                        g.fill(x + w - 15 + i, y + h / 2 - 2 + i, x + w - 8 - i, y + h / 2 - 1 + i,
                                Panel.alpha(over ? AQUA : MUTED, alpha));
                } else if (arrow)
                    Icon.NEXT.draw(g, x + w - 11, y + h / 2, Panel.alpha(over ? AQUA : MUTED, alpha));
                if (isHovered() && !suffix.equals(value))
                    Panel.tooltip(g, font, Component.literal(value), mouseX, mouseY);
                else if (!wrap && isHovered() && !text.equals(getMessage().getString()))
                    Panel.tooltip(g, font, getMessage(), mouseX, mouseY);
            }
        }
    }

    static class Field extends EditBox {

        private final Icon leading;

        Field(Font font, int x, int y, int w, int h, Component label) {
            this(font, x, y, w, h, label, null);
        }

        Field(Font font, int x, int y, int w, int h, Component label, Icon leading) {
            super(font, x + (leading == null ? 5 : 20), y, w - (leading == null ? 10 : 25), h, label);
            this.leading = leading;
            setBordered(false);
            setTextColor(INK);
        }
        @Override
        public void setHint(Component hint) {
            super.setHint(hint == null ? null : hint.copy().withColor(HINT & 0xffffff));
        }

        int fieldLeft() {
            return getX() - (leading == null ? 5 : 20);
        }
        int fieldRight() {
            return getX() + getWidth() + 5;
        }
        @Override
        public boolean isMouseOver(double mx, double my) {
            return visible && active && mx >= fieldLeft() && mx < fieldRight()
                    && my >= getY() && my < getY() + getHeight();
        }
        @Override
        public boolean mouseClicked(double mx, double my, int button) {
            return isMouseOver(mx, my)
                    && super.mouseClicked(Math.clamp(mx, getX(), getX() + getWidth() - 1), my, button);
        }
        @Override
        public void renderWidget(GuiGraphics g, int mouseX, int mouseY, float delta) {
            int x = fieldLeft(), y = getY(), r = fieldRight(), b = y + getHeight();
            if (alpha <= .01f)
                return;
            surface(g, x, y, r - x, b - y, Panel.alpha(0xee091923, alpha));
            if (leading != null)
                leading.draw(g, x + 10, y + getHeight() / 2, Panel.alpha(isFocused() ? AQUA : MUTED, alpha));
            g.fill(x + 3, b - 1, r - 3, b, Panel.alpha(isFocused() ? AQUA : 0xff3f6576, alpha));
            g.pose().pushMatrix();
            g.pose().translate(0, (getHeight() - 8) / 2);
            super.renderWidget(g, mouseX, mouseY, delta);
            g.pose().popMatrix();
        }
    }
}
