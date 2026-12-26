package me.bluefunny.atelier.client.ui;

import java.lang.ref.WeakReference;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.Style;
import net.minecraft.util.FormattedCharSequence;

import me.bluefunny.atelier.client.Anchors;
import me.bluefunny.atelier.client.AtelierSession;

/** One queue per workspace. Time is charged only to cards that were painted. */
public final class WorkNotices {
    private static final long LIFETIME = 5_000_000_000L;
    private final ArrayDeque<Toast> queue = new ArrayDeque<>();
    private final Workspace workspace;
    private long lastFrame;
    private WeakReference<Window> drawnIn = new WeakReference<>(null);

    private static final class Toast {
        final AtelierSession source;
        final String state;
        final Component message;
        final int completedRegion;
        long shown;
        ScreenRectangle hit;
        boolean visible;

        Toast(AtelierSession source, String state, Component message, int completedRegion) {
            this.source = source;
            this.state = state;
            this.message = message;
            this.completedRegion = completedRegion;
        }

        int width(int width) {
            var font = Minecraft.getInstance().font;
            return Math.min(width - 12, Math.clamp(font.width(message) + 17 + font.width("…"), 146, 222));
        }

        List<FormattedCharSequence> lines(int width) {
            var font = Minecraft.getInstance().font;
            int available = width(width) - 17 - font.width("…");
            var lines = font.split(message, available);
            if (lines.size() <= 4) {
                return lines;
            }
            // Bound only the HUD preview. The full message remains in the conversation.
            var preview = new ArrayList<>(lines.subList(0, 4));
            preview.set(3, FormattedCharSequence.composite(preview.get(3),
                    FormattedCharSequence.forward("…", Style.EMPTY)));
            return preview;
        }

        void draw(GuiGraphics g, int top, int width, List<FormattedCharSequence> rows, int mx, int my) {
            var font = Minecraft.getInstance().font;
            int color = Anchors.tint(state, false);
            String title = switch (state) {
                case "failed", "conflict", "blocked" -> "!  " + Anchors.state(state);
                default -> Anchors.state(state);
            };
            int w = width(width);
            int height = 21 + rows.size() * 11;
            float enter = Motion.progress(shown, Motion.OPEN);
            float leave = 1 - Motion.progress(LIFETIME - shown, Motion.CLOSE);
            float alpha = Motion.fade(enter * 2) * (1 - Motion.fade(leave));
            int x = width - w - 6;
            visible = true;
            if (alpha < .02f) {
                return;
            }

            int offsetY = Math.round(Panel.GAP * (1 - Motion.spring(enter) + leave * leave));
            top += Math.clamp(offsetY, 0, Panel.GAP);
            hit = new ScreenRectangle(x, top, w, height);
            boolean over = mx >= x && mx < x + w && my >= top && my < top + height;
            boolean dismiss = over && mx >= x + w - 20;
            color = Panel.alpha(color, alpha);
            Panel.Shape.PANE.fill(g, x, top + 2, w, height, Panel.alpha(0x66050c12, alpha));
            Panel.Shape.PANE.fill(g, x, top, w, height,
                    Panel.alpha(over && !dismiss ? Panel.TONAL : Panel.FLOATING, alpha));
            g.fill(x, top + 6, x + 2, top + height - 6, color);
            String label = Panel.fit(font, title, w - 32);
            g.drawString(font, label, x + 9, top + 6, color, false);
            int offset = font.width(label) + 16;
            g.drawString(font, Panel.fit(font, source.conversation().title(), w - offset - 20), x + offset, top + 6,
                    Panel.alpha(Panel.MUTED, alpha), false);
            if (dismiss) {
                Panel.Shape.ROUND.fill(g, x + w - 18, top + 2, 16, 16, Panel.alpha(Panel.SELECTED, alpha));
            }

            Panel.Icon.CLOSE.draw(g, x + w - 10, top + 10, Panel.alpha(dismiss ? Panel.AQUA : Panel.MUTED, alpha));
            for (int i = 0; i < rows.size(); i++) {
                g.drawString(font, rows.get(i), x + 9, top + 18 + i * 11, Panel.alpha(Panel.INK, alpha), false);
            }
            int remaining = (int) ((w - 12) * (LIFETIME - shown) / LIFETIME);
            g.fill(x + 6, top + height - 2, x + 6 + remaining, top + height - 1, color);
        }
    }

    WorkNotices(Workspace workspace) {
        this.workspace = workspace;
    }

    void clear() {
        queue.clear();
        lastFrame = 0;
        drawnIn.clear();
    }

    public void add(AtelierSession source, String state, Component message, int completedRegion) {
        // Pending requests live in the conversation even if the HUD queue fills.
        if (queue.size() >= 128) {
            queue.removeFirst();
        }
        queue.addLast(new Toast(source, state, message, completedRegion));
    }

    public void clearCompletion(int region) {
        if (region > 0) {
            queue.removeIf(t -> t.completedRegion == region);
        }
    }

    public void remove(AtelierSession source, boolean reviewsOnly) {
        queue.removeIf(
                t -> t.source == source && (!reviewsOnly || t.state.equals("planning") || t.state.equals("blocked")));
    }

    public ScreenRectangle bounds(int width) {
        return layout(null, width, -1, -1);
    }

    void draw(GuiGraphics g, int mx, int my) {
        var screen = Minecraft.getInstance().screen;
        var shown = layout(g, g.guiWidth(), mx, my);
        if (shown == null || !(screen instanceof Window window)) {
            drawnIn.clear();
        } else if (drawnIn.get() != window) {
            drawnIn = new WeakReference<>(window);
        }
    }

    private ScreenRectangle layout(GuiGraphics graphics, int width, int mx, int my) {
        var mc = Minecraft.getInstance();
        if (queue.isEmpty() || mc.options.hideGui || mc.screen != null && !(mc.screen instanceof Window)) {
            return null;
        }

        if (graphics != null) {
            long now = System.nanoTime();
            long elapsed = Math.clamp(now - lastFrame, 0L, 100_000_000L);
            lastFrame = now;
            queue.removeIf(t -> {
                if (t.visible) {
                    t.shown += elapsed;
                }

                t.visible = false;
                t.hit = null;
                return t.shown >= LIFETIME;
            });
        }

        int count = Math.min(queue.size(), workspace.toastLimit());
        if (count == 0) {
            return null;
        }
        var visible = new ArrayList<List<FormattedCharSequence>>(count);
        int widest = 0;
        int total = 0;
        int start = 7;
        // Only reserve the prefix that can fit without covering controls. Keep the rest uncharged.
        for (var toast : queue) {
            var rows = toast.lines(width);
            int span = Math.max(widest, toast.width(width));
            int size = total + 25 + 11 * rows.size();
            int candidate = mc.screen instanceof Window window ? window.noticeTop(width - span - 6, size) : 7;
            if (candidate < 0 || candidate + size > mc.getWindow().getGuiScaledHeight()) {
                break;
            }

            visible.add(rows);
            widest = span;
            total = size;
            start = candidate;
            if (visible.size() == count) {
                break;
            }
        }

        if (visible.isEmpty()) {
            return null;
        }
        if (graphics != null) {
            int top = start;
            int index = 0;
            for (var toast : queue) {
                var rows = visible.get(index++);
                toast.draw(graphics, top, width, rows, mx, my);
                top += 25 + 11 * rows.size();
                if (index == visible.size()) {
                    break;
                }
            }
        }

        return new ScreenRectangle(width - widest - 6, start, widest, total);
    }

    public boolean click(int width, double x, double y) {
        var mc = Minecraft.getInstance();
        if (mc.options.hideGui || !(mc.screen instanceof Window window) || window != drawnIn.get()
                || window.menuOpen() || window.guiding()
                || width != mc.getWindow().getGuiScaledWidth()) {
            return false;
        }

        for (var toast : queue) {
            var hit = toast.hit;
            if (hit == null || x < hit.left() || x >= hit.right() || y < hit.top() || y >= hit.bottom()) {
                continue;
            }

            var target = toast.source.conversation();
            queue.remove(toast);
            if (x < hit.right() - 20 && target.conversations().all().contains(target)) {
                workspace.openChat(target, true);
            }

            return true;
        }
        return false;
    }
}
