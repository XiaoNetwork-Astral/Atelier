package me.bluefunny.atelier.client.ui;

import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.tooltip.DefaultTooltipPositioner;
import net.minecraft.network.chat.Component;

import me.bluefunny.atelier.client.AtelierSession;

public final class Panel {
    static final int SHADOW_OFFSET = 3;
    static final int CANVAS = 0xff0e1b28;
    static final int SURFACE = 0xff182c3b;
    static final int FLOATING = 0xff223948;
    static final int TONAL = 0xff294657;
    static final int SELECTED = 0xff175767;
    static final int ON_SELECTED = 0xffb9f6fb;
    static final int ON_ACCENT = 0xff002f37;
    static final int FOCUS = 0xff9ee8f4;
    private static final int HINT = 0xffa6bac4;
    static final int GREEN = 0xff78e7b0;
    static final int RED = 0xffff9097;
    static final int INK = 0xffeaf3fa;
    public static final int MUTED = 0xffaec4d2;
    public static final int AQUA = 0xff7cdde8;
    static final int WARN = 0xffffb3a4;

    static Component level(String level) {
        return level.isEmpty() ? Component.translatable("atelier.model.auto") : Component.literal(level);
    }

    private Panel() {
    }

    public static void callout(GuiGraphics g, int x, int y, int w, int h, int accent, boolean right, float opacity) {
        Shape.PANE.fill(g, x, y, w, h, alpha(CANVAS, opacity * .91f));
        int strip = right ? x + w - 2 : x;
        g.fill(strip, y + 6, strip + 2, y + h - 6, accent);
    }

    public static int alpha(int color, float opacity) {
        return color & 0xffffff | (int) ((color >>> 24) * opacity) << 24;
    }

    @FunctionalInterface
    interface Rects {
        void add(int left, int top, int right, int bottom);
    }

    /** Row insets for pixel-snapped corners. Adjacent bands never double-blend. */
    enum Shape {
        RECT,
        DOT(1),
        SMALL(2),
        MEDIUM(3, 1, 1),
        PANE(4, 2, 1, 1),
        ROUND(6, 4, 2, 2, 1, 1),
        WINDOW(7, 5, 3, 2, 2, 1, 1);

        private final int[] edge;

        Shape(int... edge) {
            this.edge = edge;
        }

        private int bandEnd(int row, int depth) {
            int next = row + 1;
            while (next < depth && edge[next] == edge[row]) {
                next++;
            }

            return next;
        }

        private int depth(int height) {
            return Math.min(edge.length, height / 2);
        }

        private int inset(int width, int row) {
            return Math.min(edge[row], (width - 1) / 2);
        }

        boolean contains(ScreenRectangle frame, int x, int y) {
            int row = y - frame.top();
            if (row < 0 || row >= frame.height() || frame.width() <= 0) {
                return false;
            }
            int fromEdge = Math.min(row, frame.height() - 1 - row);
            int inset = fromEdge < depth(frame.height()) ? inset(frame.width(), fromEdge) : 0;
            return x >= frame.left() + inset && x < frame.right() - inset;
        }

        void bands(int x, int y, int w, int h, boolean first, boolean last, Rects rects) {
            if (w <= 0 || h <= 0) {
                return;
            }
            int depth = depth(h);
            for (int row = 0; row < depth;) {
                int next = bandEnd(row, depth);
                int inset = inset(w, row);
                if (first) {
                    rects.add(x + inset, y + row, x + w - inset, y + next);
                }
                if (last) {
                    rects.add(x + inset, y + h - next, x + w - inset, y + h - row);
                }
                row = next;
            }
            int top = y + (first ? depth : 0);
            int bottom = y + h - (last ? depth : 0);
            if (bottom > top) {
                rects.add(x, top, x + w, bottom);
            }
        }

        void fill(GuiGraphics g, int x, int y, int w, int h, int color) {
            fill(g, x, y, w, h, color, true, true);
        }

        void fill(GuiGraphics g, int x, int y, int w, int h, int color, boolean first, boolean last) {
            if (w <= 0 || h <= 0 || (color >>> 24) == 0) {
                return;
            }
            int depth = depth(h);
            for (int i = 0; i < depth;) {
                int inset = inset(w, i);
                int next = bandEnd(i, depth);
                if (first) {
                    g.fill(x + inset, y + i, x + w - inset, y + next, color);
                }

                if (last) {
                    g.fill(x + inset, y + h - next, x + w - inset, y + h - i, color);
                }
                i = next;
            }

            int top = y + (first ? depth : 0);
            int bottom = y + h - (last ? depth : 0);
            if (bottom > top) {
                g.fill(x, top, x + w, bottom, color);
            }
        }
    }

    static void surface(GuiGraphics g, int x, int y, int w, int h, int color) {
        surface(g, x, y, w, h, color, true, true);
    }

    static Shape surfaceShape(int w, int h) {
        int size = Math.min(w, h);
        return size < 4 ? Shape.RECT : size < 14 ? Shape.SMALL : Shape.MEDIUM;
    }

    static void surface(GuiGraphics g, int x, int y, int w, int h, int color, boolean first, boolean last) {
        surfaceShape(w, h).fill(g, x, y, w, h, color, first, last);
    }

    static void frame(GuiGraphics g, int x, int y, int w, int h, float opacity) {
        frame(g, x, y, w, h, opacity, CANVAS);
    }

    static void frame(GuiGraphics g, int x, int y, int w, int h, float opacity, int tone) {
        Shape.WINDOW.fill(g, x, y + SHADOW_OFFSET, w, h, alpha(0x50010810, opacity));
        Shape.WINDOW.fill(g, x, y, w, h, alpha(tone, opacity));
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
        outline(x, y, w, h, (left, top, right, bottom) -> g.fill(left, top, right, bottom, color));
    }

    static void outline(int x, int y, int w, int h, Rects rects) {
        rects.add(x + 3, y, x + w - 3, y + 1);
        rects.add(x + 3, y + h - 1, x + w - 3, y + h);
        rects.add(x, y + 3, x + 1, y + h - 3);
        rects.add(x + w - 1, y + 3, x + w, y + h - 3);
        for (int i = 0; i < 2; i++) {
            int l = x + 2 - i;
            int r = x + w - 3 + i;
            rects.add(l, y + 1 + i, l + 1, y + 2 + i);
            rects.add(r, y + 1 + i, r + 1, y + 2 + i);
            rects.add(l, y + h - 2 - i, l + 1, y + h - 1 - i);
            rects.add(r, y + h - 2 - i, r + 1, y + h - 1 - i);
        }
    }

    static void page(GuiGraphics g, int x, int y, int w, int h, float opacity) {
        Shape.PANE.fill(g, x + GAP, y, w - 2 * GAP, h - GAP, alpha(SURFACE, opacity));
    }

    static void divisions(GuiGraphics g, int x, int y, int width, int height, float opacity) {
        Shape.PANE.fill(g, x + GAP, y + HEADER, width - 2 * GAP, height - HEADER - FOOTER, alpha(SURFACE, opacity));
    }

    static final int LINE = 12;

    static void paragraph(GuiGraphics graphics, Font font, Component text, int x, int y, int width, int color) {
        for (var line : font.split(text, width)) {
            graphics.drawString(font, line, x, y, color, false);
            y += LINE;
        }
    }

    static void tooltip(GuiGraphics g, Font font, Component text, int x, int y) {
        if (x < 0 || y < 0) {
            return;
        }
        var screen = Minecraft.getInstance().screen;
        if (screen instanceof Window window) {
            window.hover(text, x, y);
        } else if (screen != null) {
            // Modal contents may be scissored; paint the tooltip after the screen has finished rendering.
            screen.setTooltipForNextRenderPass(font.split(text, Math.clamp(g.guiWidth() - 26, 1, 228)),
                    (width, height, mx, my, tooltipWidth, tooltipHeight) -> DefaultTooltipPositioner.INSTANCE
                            .positionTooltip(width, height, x, y, tooltipWidth, tooltipHeight),
                    false);
        }
    }

    static void drawTooltip(GuiGraphics g, Font font, Component label, int mx, int my) {
        var lines = font.split(label, Math.clamp(g.guiWidth() - 26, 1, 228));
        if (lines.isEmpty()) {
            return;
        }

        int count = Math.min(lines.size(), Math.max(1, (g.guiHeight() - 16) / 11));
        int width = lines.stream().limit(count).mapToInt(font::width).max().orElse(0) + 16;
        int height = count * 11 + 9;
        int x = Math.clamp(mx - width / 2, 4, Math.max(4, g.guiWidth() - width - 4));
        int y = my - height - 10;
        if (y < 4) {
            y = Math.max(4, Math.min(my + 14, g.guiHeight() - height - 4));
        }

        g.flush();
        surface(g, x + 1, y + 2, width, height, 0x72040d14);
        surface(g, x, y, width, height, 0xff203949);
        outline(g, x, y, width, height, 0xff3d6172);
        for (int i = 0; i < count; i++) {
            g.drawString(font, lines.get(i), x + 8, y + 6 + i * 11, INK, false);
        }
    }

    public static String fit(Font font, String text, int width) {
        if (font.width(text) <= width) {
            return text;
        }
        int remaining = width - font.width("…");
        return remaining < 0 ? "" : font.plainSubstrByWidth(text, remaining) + "…";
    }

    enum Icon {
        CHAT(0x3fe, 0x401, 0x401, 0x4a9, 0x401, 0x401, 0x33e, 0x140, 0x180, 0x100, 0),

        LAYERS(0x20, 0xd8, 0x306, 0x401, 0x306, 0xd8, 0x421, 0x306, 0xd8, 0x20, 0),

        LIST(0, 0x600, 0x67f, 0, 0x600, 0x67f, 0, 0x600, 0x67f, 0, 0),

        TREE(0x70, 0x70, 0x70, 0x20, 0x3fe, 0x222, 0x222, 0x777, 0x777, 0x777, 0),

        PEOPLE(0, 0x1c0, 0x1ce, 0x1ce, 0xe, 0x1c0, 0x3e0, 0x7df, 0x7df, 0, 0),

        FOLD(0, 0, 0, 0x60, 0xf0, 0x1f8, 0x3fc, 0, 0, 0, 0),

        UNFOLD(0, 0, 0, 0x3fc, 0x1f8, 0xf0, 0x60, 0, 0, 0, 0),

        BUILD(0x70, 0xf8, 0x1fc, 0x38e, 0x707, 0x6e2, 0x1c0, 0x380, 0x700, 0x600, 0),

        BIN(0x70, 0x7ff, 0, 0x202, 0x252, 0x252, 0x252, 0x252, 0x202, 0x1fc, 0),

        EDIT(0x0c, 0x12, 0x29, 0x45, 0x82, 0x104, 0x208, 0x210, 0x220, 0x3c0, 0),

        PAUSE(0, 0x198, 0x198, 0x198, 0x198, 0x198, 0x198, 0x198, 0x198, 0, 0),

        PLAY(0x100, 0x1c0, 0x1f0, 0x1fc, 0x1fe, 0x1fc, 0x1f0, 0x1c0, 0x100, 0, 0),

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

        SUBMIT(0, 0x20, 0x70, 0xa8, 0x124, 0x222, 0x20, 0x20, 0x20, 0x20, 0),

        SEND(0, 0x002, 0x002, 0x002, 0x082, 0x102, 0x3fe, 0x100, 0x80, 0, 0),

        WARNING(0x020, 0x050, 0x050, 0x088, 0x0a8, 0x124, 0x124, 0x202, 0x222, 0x401, 0x7ff),

        STOP(0, 0, 0x1f8, 0x1f8, 0x1f8, 0x1f8, 0x1f8, 0x1f8, 0, 0, 0),

        BOX(0x70e, 0x402, 0x402, 0, 0x60, 0x60, 0, 0x402, 0x402, 0x70e, 0),

        LINK(0x3c, 0x42, 0x82, 0x94, 0x28, 0x140, 0x290, 0x410, 0x420, 0x3c0, 0),

        NEXT(0, 0x80, 0x40, 0x20, 0x10, 0x10, 0x20, 0x40, 0x80, 0, 0),

        BACK(0, 0x8, 0x10, 0x20, 0x40, 0x40, 0x20, 0x10, 0x8, 0, 0);

        private final int[] rows;
        private final int originX;
        private final int originY;

        Icon(int... rows) {
            this.rows = rows;
            // Center the ink, including glyphs with asymmetric blank columns.
            int columns = 0;
            for (int row : rows) {
                columns |= row;
            }
            int first = Integer.numberOfTrailingZeros(columns);
            int end = Integer.SIZE - Integer.numberOfLeadingZeros(columns);
            originX = (first + end + 1) / 2;
            int top = 0;
            int bottom = rows.length;

            while (top < bottom && rows[top] == 0) {
                top++;
            }
            while (bottom > top && rows[bottom - 1] == 0) {
                bottom--;
            }

            originY = (top + bottom) / 2;
        }

        // Snap half-cell corrections to physical pixels. Round paired icons in opposite directions.
        int offsetX(int scale) {
            return switch (this) {
                case SUBMIT, LEFT, TREE, CHECK -> -(scale / 2);
                case RIGHT -> -((scale + 1) / 2);
                case PLAY -> (scale + 1) / 2;
                default -> 0;
            };
        }

        int offsetY(int scale) {
            return switch (this) {
                case SUBMIT, PLAY -> -(scale / 2);
                case WARNING -> -((scale + 1) / 2);
                default -> 0;
            };
        }

        void drawAligned(GuiGraphics g, int cx, int cy, int color) {
            int scale = (int) Minecraft.getInstance().getWindow().getGuiScale();
            int dx = offsetX(scale);
            int dy = offsetY(scale);
            if (dx == 0 && dy == 0) {
                draw(g, cx, cy, color);
                return;
            }

            g.pose().pushPose();
            try {
                g.pose().translate((float) dx / scale, (float) dy / scale, 0);
                draw(g, cx, cy, color);
            } finally {
                g.pose().popPose();
            }
        }

        void draw(GuiGraphics g, int cx, int cy, int color) {
            for (int row = 0; row < rows.length; row++) {
                int bits = rows[row];
                while (bits != 0) {
                    int start = Integer.numberOfTrailingZeros(bits);
                    int run = Integer.numberOfTrailingZeros(~(bits >>> start));
                    int x = cx + originX - start;
                    g.fill(x - run, cy - originY + row, x, cy - originY + row + 1, color);
                    bits &= ~(((1 << run) - 1) << start);
                }
            }
        }
    }

    static Action removal(String key, boolean armed, boolean locked, Runnable action) {
        var icon = locked ? Icon.LOCK : armed ? Icon.CHECK : Icon.BIN;
        var remove = icon(0, 0, key, icon, action);
        if (armed) {
            remove.tonal().danger(true).confirm(true);
        }

        remove.active = !locked;
        return remove;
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

    static Action copy(String key, Supplier<String> text) {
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

    static int connectionColor(AtelierSession session) {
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
            if (value) {
                guard = System.nanoTime() + 300_000_000L;
            }
            return this;
        }

        @Override
        public void onPress() {
            if (guard == 0 || Screen.hasShiftDown() || System.nanoTime() >= guard) {
                super.onPress();
            }
        }

        void icon(String key, Icon image) {
            icon = image;
            setMessage(Component.translatable(key));
        }

        private Supplier<AtelierSession.RunState> state;
        private BooleanSupplier waiting;

        Action status(Supplier<AtelierSession.RunState> state,
                BooleanSupplier waiting) {
            this.state = state;
            this.waiting = waiting;
            return this;
        }

        private boolean selected;

        private enum Style {
            AUTO,
            PRIMARY,
            TONAL,
            QUIET,
            NAVIGATION
        }

        private Style style = Style.AUTO;

        Action primary() {
            style = Style.PRIMARY;
            return this;
        }

        Action primary(boolean value) {
            style = value ? Style.PRIMARY : Style.AUTO;
            return this;
        }

        Action tonal() {
            style = Style.TONAL;
            return this;
        }

        Action quiet() {
            style = Style.QUIET;
            return this;
        }

        Action navigation(Icon image) {
            style = Style.NAVIGATION;
            return leading(image).aligned();
        }

        private boolean arrow;
        private boolean aligned;
        private boolean danger;
        private boolean dropdown;
        private boolean popup;
        private boolean wrap;

        Action wrapped() {
            wrap = true;
            return this;
        }

        private String value = "";

        Action danger(boolean danger) {
            this.danger = danger;
            return this;
        }

        private boolean supporting;

        Action supporting(String detail) {
            supporting = true;
            setHeight(ITEM);
            return value(detail).aligned().arrow();
        }

        Action value(String value) {
            this.value = value;
            return this;
        }

        String visibleValue(Font font) {
            int width = getWidth() - (leading == null ? 0 : 17);
            if (supporting) {
                return fit(font, value, width - inset - 21);
            }

            int label = Math.min(font.width(getMessage()), width / 2);
            return fit(font, value, width - label - inset - 2 * GAP - (arrow ? 21 : 9));
        }

        private int inset = 9;

        Action inset(int padding) {
            inset = padding;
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

        private boolean first;
        private boolean last;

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

        private boolean hovering;
        private long hoverStart;
        private float hoverFrom;

        private float hover(boolean over) {
            if (!active) {
                hovering = false;
                hoverStart = 0;
                hoverFrom = 0;
                return 0;
            }
            long now = System.nanoTime();
            float level = hoverStart == 0 ? 0 : Motion.fade(Motion.progress(now - hoverStart, Motion.STATE));
            float amount = hovering ? hoverFrom + (1 - hoverFrom) * level : hoverFrom * (1 - level);
            if (over != hovering) {
                hovering = over;
                hoverStart = now;
                hoverFrom = amount;
            }

            return amount;
        }

        private int backdrop() {
            boolean quiet = style == Style.QUIET || style == Style.NAVIGATION
                    || style == Style.AUTO && (icon != null || aligned && !popup);
            if (!active) {
                return quiet ? 0 : 0xff203442;
            }

            if (style == Style.PRIMARY) {
                return AQUA;
            }
            if (danger && !quiet) {
                return 0xff4a2733;
            }

            if (selected) {
                return SELECTED;
            }
            if (popup) {
                return FLOATING;
            }

            return quiet ? 0 : TONAL;
        }

        private int ink() {
            if (!active) {
                return 0xff829cab;
            }
            if (style == Style.PRIMARY) {
                return ON_ACCENT;
            }

            if (warning) {
                return 0xffffda78;
            }
            if (danger || icon == Icon.STOP) {
                return RED;
            }

            if (selected) {
                return ON_SELECTED;
            }
            if (style == Style.NAVIGATION || icon != null) {
                return MUTED;
            }

            if (style == Style.QUIET) {
                return AQUA;
            }
            return INK;
        }

        private void paintState(GuiGraphics g, int x, int y, int w, int h, boolean keyboard) {
            Shape shape = popup || aligned && style != Style.NAVIGATION ? Shape.MEDIUM : Shape.ROUND;
            int base = backdrop();
            if (keyboard) {
                if (popup) {
                    base = TONAL;
                } else {
                    shape.fill(g, x - 1, y - 1, w + 2, h + 2, Panel.alpha(FOCUS, alpha));
                    if (base == 0) {
                        base = CANVAS;
                    }
                }
            }

            boolean top = !popup || first;
            boolean bottom = !popup || last;
            shape.fill(g, x, y, w, h, Panel.alpha(base, alpha), top, bottom);
            float level = hover(isHovered());
            if (level > 0 || keyboard) {
                int overlay = style == Style.PRIMARY ? 0x32ffffff : danger ? 0x24ff9eaa : 0x1bc3e9fe;
                shape.fill(g, x, y, w, h, Panel.alpha(overlay, alpha * (keyboard ? 1 : level)), top, bottom);
            }

            if (keyboard && popup) {
                g.fill(x, y + 3, x + 2, y + h - 3, Panel.alpha(FOCUS, alpha));
            }
        }

        @Override
        protected void renderWidget(GuiGraphics g, int mouseX, int mouseY, float delta) {
            int x = getX();
            int y = getY();
            int w = getWidth();
            int h = getHeight();
            if (alpha <= .01f || w <= 0) {
                return;
            }

            boolean keyboard = active && isFocused() && Minecraft.getInstance().getLastInputType().isKeyboard();
            boolean over = active && (isHovered() || keyboard);
            int ink = Panel.alpha(ink(), alpha);
            if (icon != null && (over || isHovered() && icon == Icon.LOCK)
                    && (help != null || icon != Icon.CLOSE && icon != Icon.GEAR)) {
                boolean focus = !isHovered();
                Panel.tooltip(g, Minecraft.getInstance().font, help == null ? getMessage() : help,
                        focus ? x + w / 2 : mouseX, focus ? y : mouseY);
            }

            if (popup) {
                g.flush();
            }
            paintState(g, x, y, w, h, keyboard);
            if (feedback != null && System.nanoTime() < until) {
                var font = Minecraft.getInstance().font;
                var message = fit(font, feedback.getString(), w - 12);
                g.drawString(font, message, x + (w - font.width(message)) / 2, y + (h - 8) / 2,
                        Panel.alpha(feedbackColor, alpha), false);
                return;
            }
            if (icon != null) {
                icon.drawAligned(g, x + w / 2, y + h / 2, ink);
            } else {
                Font font = Minecraft.getInstance().font;
                if (leading != null) {
                    leading.draw(g, x + 12, y + h / 2, ink);
                    x += 17;
                    w -= 17;
                }

                boolean question = waiting != null && waiting.getAsBoolean();
                int right = arrow ? 21 : 9;
                String suffix = value.isEmpty() ? "" : visibleValue(font);
                if (!value.isEmpty()) {
                    g.drawString(font, suffix, supporting ? x + inset : x + w - right - font.width(suffix),
                            y + (h - 8) / 2 + (supporting ? 6 : 0),
                            Panel.alpha(MUTED, alpha), false);
                }

                if (wrap) {
                    var rows = font.split(getMessage(), w - 30);
                    int blockHeight = Math.max(8, rows.size() * 11 - 3);
                    float scale = Math.min(1f, (h - 4f) / blockHeight);
                    g.pose().pushPose();
                    g.pose().translate(x + 9, y + Math.round((h - blockHeight * scale) / 2), 0);
                    g.pose().scale(scale, scale, 1);

                    for (int i = 0; i < rows.size(); i++) {
                        g.drawString(font, rows.get(i), 0, i * 11, ink, false);
                    }
                    g.pose().popPose();
                }

                boolean textClipped = false;
                if (!wrap || supporting && over) {
                    String message = getMessage().getString();
                    String text = fit(font, message,
                            supporting
                                    ? w - inset - right
                                    : w - font.width(suffix) - (value.isEmpty() ? 0 : 8) - (popup && selected ? 18 : 0)
                                            - (toggle != null
                                                    ? 46
                                                    : state != null
                                                            ? question ? 34 : 26
                                                            : arrow ? inset + 21 : aligned ? inset + 9 : 10));
                    textClipped = !text.equals(message);
                    if (!wrap) {
                        g.drawString(font, text, x + (arrow || aligned ? inset : (w - font.width(text)) / 2),
                                y + (h - 8) / 2 - (supporting ? 6 : 0), ink, false);
                    }
                }

                if (popup && selected) {
                    Icon.CHECK.draw(g, x + w - 14, y + h / 2, ink);
                }
                if (toggle != null) {
                    int tx = x + w - 20 - inset;
                    int ty = y + (h - 10) / 2;
                    int track = !active ? 0xff3b5360 : toggle ? AQUA : 0xff849dab;
                    Shape.PANE.fill(g, tx, ty, 20, 10, Panel.alpha(track, alpha));
                    if (!toggle) {
                        Shape.MEDIUM.fill(g, tx + 1, ty + 1, 18, 8, Panel.alpha(SURFACE, alpha));
                    }

                    Shape.SMALL.fill(g, tx + (toggle ? 12 : 2), ty + 2, 6, 6,
                            Panel.alpha(toggle ? ON_ACCENT : MUTED, alpha));
                }
                if (state != null) {
                    int color = Panel.alpha(state.get().color, alpha);
                    int sx = x + w - 13;
                    int sy = y + h / 2 - 2;
                    g.fill(sx, sy, sx + 4, sy + 4, color);
                    if (question) {
                        g.drawString(font, "?", sx - font.width("?") - 2, sy - 2, color, false);
                    }
                } else if (dropdown) {
                    Icon.UNFOLD.draw(g, x + w - 11, y + h / 2, Panel.alpha(over ? AQUA : MUTED, alpha));
                } else if (arrow) {
                    Icon.NEXT.draw(g, x + w - 11, y + h / 2, Panel.alpha(over ? AQUA : MUTED, alpha));
                }

                if (help != null && (isHovered() || keyboard)) {
                    var detail = help;
                    if (textClipped || !suffix.equals(value)) {
                        var title = getMessage().copy();
                        if (!value.isEmpty()) {
                            title.append(": ").append(value);
                        }
                        detail = title.append("\n").append(help);
                    }
                    Panel.tooltip(g, font, detail, isHovered() ? mouseX : x + w / 2, isHovered() ? mouseY : y);
                } else if (supporting && over && (!suffix.equals(value) || textClipped)) {
                    Panel.tooltip(g, font, getMessage().copy().append("\n").append(value),
                            isHovered() ? mouseX : x + w / 2, isHovered() ? mouseY : y);
                } else if (isHovered() && !suffix.equals(value)) {
                    Panel.tooltip(g, font, Component.literal(value), mouseX, mouseY);
                } else if (!wrap && isHovered() && textClipped) {
                    Panel.tooltip(g, font, getMessage(), mouseX, mouseY);
                }
            }
        }
    }

    static class Field extends EditBox {

        static final int PAD = 5;
        private final Icon leading;
        private final boolean rounded;
        private int fill;

        Field(Font font, int x, int y, int w, int h, Component label) {
            this(font, x, y, w, h, label, null);
        }

        Field(Font font, int x, int y, int w, int h, Component label, Icon leading) {
            this(font, x, y, w, h, label, leading, leading == Icon.SEARCH);
        }

        Field(Font font, int x, int y, int w, int h, Component label, Icon leading, boolean rounded) {
            super(font, x + (leading == null ? PAD : 20), y, w - (leading == null ? PAD : 20) - PAD, h, label);
            this.leading = leading;
            this.rounded = rounded;
            fill = leading == Icon.SEARCH ? FLOATING : 0xff0b1c29;
            setBordered(false);
            setTextColor(INK);
        }

        @Override
        public void setHint(Component hint) {
            super.setHint(hint == null ? null : hint.copy().withColor(HINT & 0xffffff));
        }

        void onCanvas() {
            fill = SURFACE;
        }

        int fieldLeft() {
            return getX() - (leading == null ? PAD : 20);
        }

        int fieldRight() {
            return getX() + getWidth() + PAD;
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
            int x = fieldLeft();
            int y = getY();
            int r = fieldRight();
            int b = y + getHeight();
            if (alpha <= .01f) {
                return;
            }

            Shape shape = rounded ? Shape.ROUND : Shape.MEDIUM;
            int edge = isFocused() ? AQUA : isMouseOver(mouseX, mouseY) ? MUTED : 0xff506a79;
            if (rounded && isFocused()) {
                shape.fill(g, x - 1, y - 1, r - x + 2, b - y + 2, Panel.alpha(0xff6199a7, alpha));
            }

            shape.fill(g, x, y, r - x, b - y, Panel.alpha(fill, alpha), true, rounded);
            if (leading != null) {
                leading.draw(g, x + 10, y + getHeight() / 2, Panel.alpha(isFocused() ? AQUA : MUTED, alpha));
            }
            if (!rounded) {
                g.fill(x, b - 1, r, b, Panel.alpha(edge, alpha));
            }

            g.pose().pushPose();
            g.pose().translate(0, (getHeight() - 8) / 2, 0);
            super.renderWidget(g, mouseX, mouseY, delta);
            g.pose().popPose();
        }
    }
}
