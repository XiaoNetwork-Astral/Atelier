package me.bluefunny.atelier.client.ui;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.Tooltip;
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

    static void frame(GuiGraphics g, int x, int y, int w, int h, float opacity) {
        g.fill(x + 2, y + 3, x + w + 2, y + h + 3, alpha(0x3803070e, opacity));
        g.fill(x, y, x + w, y + h, alpha(0xed101f2b, opacity));
        g.fill(x, y, x + 2, y + h, alpha(AQUA, opacity));
        g.fill(x + 2, y, x + w, y + 1, alpha(0x8077bdd2, opacity));
    }

    static String fit(Font font, String text, int width) {
        if (font.width(text) <= width)
            return text;
        return font.plainSubstrByWidth(text, Math.max(0, width - font.width("…"))) + "…";
    }

    enum Icon {
        TREE(0x70, 0x70, 0x70, 0x20, 0x20, 0x3fe, 0x222, 0x222, 0x777, 0x777, 0x777), PEOPLE(0, 0x1c0, 0x1ce, 0x1ce,
                0xe, 0x1c0, 0x3e0, 0x7df, 0x7df, 0, 0), FOLD(0, 0, 0, 32, 112, 248, 508, 1022, 0,
                        0, 0), UNFOLD(0, 0, 0, 1022, 508, 248, 112, 32, 0, 0, 0), BUILD(0x70,
                                0xf8, 0x1fc, 0x38e, 0x707, 0x6e2, 0x1c0, 0x380, 0x700, 0x600, 0), BIN(0x70, 0x7ff, 0,
                                        0x202,
                                        0x252,
                                        0x252, 0x252, 0x252, 0x202, 0x1fc,
                                        0), REWIND(0, 0x80, 0x100, 0x3fc, 0x102, 0x81, 1, 1, 2, 0xfc, 0), ROBOT(0x20,
                                                0x20,
                                                0x1fc,
                                                0x104, 0x555,
                                                0x505,
                                                0x104, 0x174, 0x104, 0x1fc, 0), CHECK(0, 0, 1, 2, 4, 0x408, 0x210,
                                                        0x120, 0xc0, 0,
                                                        0), SEARCH(0xf0, 0x108, 0x204, 0x204, 0x204, 0x108, 0xf8, 0x04,
                                                                0x02,
                                                                0x01,
                                                                0), REFRESH(
                                                                        0x70, 0x18c, 0x202, 0x401,
                                                                        0x407, 0, 0x701, 0x401, 0x202, 0x18c,
                                                                        0x70), QUESTION(0x0f8, 0x104, 0x104, 0x008,
                                                                                0x010,
                                                                                0x020, 0x020,
                                                                                0, 0x020,
                                                                                0x020,
                                                                                0), SLIDERS(0x180, 0x7ff, 0x180, 0,
                                                                                        0x0c, 0x7ff,
                                                                                        0x0c,
                                                                                        0, 0x60, 0x7ff,
                                                                                        0x60), LOCK(
                                                                                                0x70,
                                                                                                0x88, 0x88,
                                                                                                0x88, 0x1fc,
                                                                                                0x104, 0x124, 0x124,
                                                                                                0x104,
                                                                                                0x1fc,
                                                                                                0), LEFT(0, 0x7ff,
                                                                                                        0x481,
                                                                                                        0x481, 0x481,
                                                                                                        0x481, 0x481,
                                                                                                        0x481,
                                                                                                        0x481,
                                                                                                        0x7ff,
                                                                                                        0), RIGHT(0,
                                                                                                                0x7ff,
                                                                                                                0x409,
                                                                                                                0x409,
                                                                                                                0x409,
                                                                                                                0x409,
                                                                                                                0x409,
                                                                                                                0x409,
                                                                                                                0x409,
                                                                                                                0x7ff,
                                                                                                                0), ADD(0,
                                                                                                                        0x20,
                                                                                                                        0x20,
                                                                                                                        0x20,
                                                                                                                        0x20,
                                                                                                                        0x3fe,
                                                                                                                        0x20,
                                                                                                                        0x20,
                                                                                                                        0x20,
                                                                                                                        0x20,
                                                                                                                        0), CLOSE(
                                                                                                                                0,
                                                                                                                                0x101,
                                                                                                                                0x82,
                                                                                                                                0x44,
                                                                                                                                0x28,
                                                                                                                                0x10,
                                                                                                                                0x28,
                                                                                                                                0x44,
                                                                                                                                0x82,
                                                                                                                                0x101,
                                                                                                                                0), GEAR(
                                                                                                                                        0x70,
                                                                                                                                        0x272,
                                                                                                                                        0x78f,
                                                                                                                                        0x104,
                                                                                                                                        0x272,
                                                                                                                                        0x252,
                                                                                                                                        0x272,
                                                                                                                                        0x104,
                                                                                                                                        0x78f,
                                                                                                                                        0x272,
                                                                                                                                        0x70), SEND(
                                                                                                                                                0,
                                                                                                                                                0x002,
                                                                                                                                                0x002,
                                                                                                                                                0x082,
                                                                                                                                                0x102,
                                                                                                                                                0x3fe,
                                                                                                                                                0x100,
                                                                                                                                                0x80,
                                                                                                                                                0,
                                                                                                                                                0,
                                                                                                                                                0), STOP(
                                                                                                                                                        0,
                                                                                                                                                        0,
                                                                                                                                                        0x1fc,
                                                                                                                                                        0x1fc,
                                                                                                                                                        0x1fc,
                                                                                                                                                        0x1fc,
                                                                                                                                                        0x1fc,
                                                                                                                                                        0x1fc,
                                                                                                                                                        0x1fc,
                                                                                                                                                        0,
                                                                                                                                                        0), BOX(0x71c,
                                                                                                                                                                0x404,
                                                                                                                                                                0x404,
                                                                                                                                                                0x0,
                                                                                                                                                                0x0,
                                                                                                                                                                0x20,
                                                                                                                                                                0x0,
                                                                                                                                                                0x0,
                                                                                                                                                                0x404,
                                                                                                                                                                0x404,
                                                                                                                                                                0x71c), LINK(
                                                                                                                                                                        0x3e,
                                                                                                                                                                        0x41,
                                                                                                                                                                        0x81,
                                                                                                                                                                        0x92,
                                                                                                                                                                        0x24,
                                                                                                                                                                        0x48,
                                                                                                                                                                        0x120,
                                                                                                                                                                        0x248,
                                                                                                                                                                        0x408,
                                                                                                                                                                        0x410,
                                                                                                                                                                        0x3e0), NEXT(
                                                                                                                                                                                0,
                                                                                                                                                                                0x80,
                                                                                                                                                                                0x40,
                                                                                                                                                                                0x20,
                                                                                                                                                                                0x10,
                                                                                                                                                                                0x08,
                                                                                                                                                                                0x10,
                                                                                                                                                                                0x20,
                                                                                                                                                                                0x40,
                                                                                                                                                                                0x80,
                                                                                                                                                                                0), BACK(
                                                                                                                                                                                        0,
                                                                                                                                                                                        0x8,
                                                                                                                                                                                        0x10,
                                                                                                                                                                                        0x20,
                                                                                                                                                                                        0x40,
                                                                                                                                                                                        0x80,
                                                                                                                                                                                        0x40,
                                                                                                                                                                                        0x20,
                                                                                                                                                                                        0x10,
                                                                                                                                                                                        0x8,
                                                                                                                                                                                        0);

        private final int[] rows;
        Icon(int... rows) {
            this.rows = rows;
        }

        void draw(GuiGraphics g, int cx, int cy, int color) {
            for (int row = 0; row < rows.length; row++) {
                int bits = rows[row];
                while (bits != 0) {
                    int start = Integer.numberOfTrailingZeros(bits);
                    int run = Integer.numberOfTrailingZeros(~(bits >>> start));
                    int x = cx + 6 - start;
                    g.fill(x - run, cy - 5 + row, x, cy - 4 + row, color);
                    bits &= ~(((1 << run) - 1) << start);
                }
            }
        }
    }

    static Action icon(int x, int y, String key, Icon icon, Runnable run) {
        return new Action(x, y, 21, 21, Component.translatable(key), b -> run.run(), icon);
    }

    static Action button(int x, int y, int w, Component text, Runnable run) {
        return new Action(x, y, w, 20, text, b -> run.run(), null);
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
            if (icon != null && icon != Icon.CLOSE && icon != Icon.GEAR)
                setTooltip(Tooltip.create(text));
        }

        Action selected(boolean value) {
            selected = value;
            return this;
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
            if (alpha <= .01f)
                return;
            ink = Panel.alpha(ink, alpha);
            if (popup)
                g.nextStratum();
            if (icon == null || over || selected) {
                g.fill(x, y, x + w, y + h, Panel
                        .alpha(over ? 0xff294757 : selected ? 0xff214656 : popup ? 0xff1c3342 : 0xe41c3342, alpha));
                if (icon == null && (over || selected))
                    g.fill(x, y, x + 2, y + h, Panel.alpha(danger ? RED : AQUA, alpha));
            }
            if (feedback != null && System.nanoTime() < until) {
                var font = Minecraft.getInstance().font;
                var message = fit(font, feedback.getString(), w - 12);
                g.drawString(font, message, x + (w - font.width(message)) / 2, y + (h - 8) / 2,
                        Panel.alpha(feedbackColor, alpha), false);
                return;
            }
            if (icon != null) {
                icon.draw(g, x + w / 2 - (icon == Icon.CLOSE ? 1 : 0), y + h / 2, ink);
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
                        w - font.width(suffix) - (value.isEmpty() ? 0 : 8)
                                - (toggle != null
                                        ? 46
                                        : state != null ? question ? 34 : 26 : arrow ? 28 : aligned ? 18 : 10));
                if (wrap) {
                    var rows = font.split(getMessage(), w - 30);
                    float scale = Math.min(1f, (h - 6f) / (11 * rows.size()));
                    g.pose().pushMatrix();
                    g.pose().translate(x + 9, y + (h - rows.size() * 11 * scale) / 2 + 1).scale(scale);
                    for (int i = 0; i < rows.size(); i++)
                        g.drawString(font, rows.get(i), 0, i * 11, ink, false);
                    g.pose().popMatrix();
                } else
                    g.drawString(font, text, x + (arrow || aligned ? 9 : (w - font.width(text)) / 2), y + (h - 8) / 2,
                            ink,
                            false);
                if (toggle != null) {
                    int tx = x + w - 31, ty = y + (h - 10) / 2;
                    g.fill(tx, ty, tx + 22, ty + 10, Panel.alpha(toggle ? 0xff389baa : 0xff48606d, alpha));
                    int k = tx + (toggle ? 13 : 2);
                    g.fill(k, ty + 2, k + 7, ty + 8, Panel.alpha(toggle ? INK : MUTED, alpha));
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
                    g.setTooltipForNextFrame(font, Component.literal(value), mouseX, mouseY);
                else if (!wrap && isHovered() && !text.equals(getMessage().getString()))
                    g.setTooltipForNextFrame(font, getMessage(), mouseX, mouseY);
            }
        }
    }

    static class Field extends EditBox {

        Field(Font font, int x, int y, int w, int h, Component label) {
            super(font, x + 5, y, w - 10, h, label);
            setBordered(false);
            setTextColor(INK);
        }
        @Override
        public void setHint(Component hint) {
            super.setHint(hint == null ? null : hint.copy().withColor(HINT & 0xffffff));
        }

        @Override
        public void renderWidget(GuiGraphics g, int mouseX, int mouseY, float delta) {
            int x = getX() - 5, y = getY(), r = getX() + getWidth() + 5, b = y + getHeight();
            if (alpha <= .01f)
                return;
            g.fill(x, y, r, b, Panel.alpha(0xe407151e, alpha));
            g.fill(x, b - 1, r, b, Panel.alpha(isFocused() ? AQUA : 0xff3f6576, alpha));
            g.pose().pushMatrix();
            g.pose().translate(0, (getHeight() - 8) / 2f);
            super.renderWidget(g, mouseX, mouseY, delta);
            g.pose().popMatrix();
        }
    }
}
