package me.bluefunny.atelier.client.ui;

import java.lang.ref.WeakReference;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.Style;
import net.minecraft.util.FormattedCharSequence;

import me.bluefunny.atelier.client.Anchors;
import me.bluefunny.atelier.client.AtelierSession;
import me.bluefunny.atelier.protocol.BuildProgress;

/** The newest notice owns the first slot. A departing notice can finish sliding out but cannot receive input. */
public final class WorkNotices {
    private static final long LIFETIME = 5_000_000_000L;
    private final ArrayDeque<Toast> queue = new ArrayDeque<>();
    private final ArrayDeque<Toast> departing = new ArrayDeque<>();
    private final Workspace workspace;
    private final BuildProgress progress = new BuildProgress();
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
        int target = -1;
        int previous;
        int painted = -1;
        long moved;
        long dismissed;

        int slide(int top, long now) {
            if (top != target) {
                previous = painted < 0 ? top : painted;
                target = top;
                moved = now;
            }
            float t = Motion.fade(Motion.progress(now - moved, Motion.CHANGE));
            return previous + Math.round((target - previous) * t);
        }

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

        void draw(GuiGraphics g, int top, int width, List<FormattedCharSequence> rows,
                int mx, int my, long now) {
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
            visible = dismissed == 0;
            float exit = visible ? 0 : Motion.fade(Motion.progress(now - dismissed, Motion.CLOSE));
            int x = width - w - 6 + Math.round((w + 6) * exit);
            alpha *= 1 - exit;
            if (alpha < .02f) {
                return;
            }

            if (visible) {
                int offsetY = Math.round(Panel.GAP * (1 - Motion.spring(enter) + leave * leave));
                top = slide(top, now) + Math.clamp(offsetY, 0, Panel.GAP);
                painted = top;
                hit = new ScreenRectangle(x, top, w, height);
            }
            boolean over = visible && mx >= x && mx < x + w && my >= top && my < top + height;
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

    public BuildProgress progress() {
        return progress;
    }

    void clear() {
        progress.clear();
        queue.clear();
        departing.clear();
        lastFrame = 0;
        drawnIn.clear();
    }

    public void add(AtelierSession source, String state, Component message, int completedRegion) {
        queue.addFirst(new Toast(source, state, message, completedRegion));
        trim(workspace.toastLimit(), System.nanoTime());
    }

    private void trim(int slots, long now) {
        // A burst between frames may contain notices that never occupied a screen slot.
        while (queue.size() > slots) {
            var oldest = queue.removeLast();
            if (oldest.painted >= 0) {
                oldest.hit = null;
                oldest.dismissed = now;
                departing.addLast(oldest);
            }
        }
    }

    private void removeIf(Predicate<Toast> predicate) {
        queue.removeIf(predicate);
        departing.removeIf(predicate);
    }

    public void clearCompletion(int region) {
        if (region > 0) {
            removeIf(t -> t.completedRegion == region);
        }
    }

    public void remove(AtelierSession source, boolean reviewsOnly) {
        removeIf(t -> t.source == source && (!reviewsOnly || t.state.equals("planning") || t.state.equals("blocked")));
    }

    public ScreenRectangle bounds(int width) {
        return layout(null, width, -1, -1);
    }

    void draw(GuiGraphics g, int mx, int my) {
        var screen = Minecraft.getInstance().screen;
        // Vanilla renders shadowed field hints slightly above the rest of the window.
        ScreenRectangle shown;
        g.pose().pushPose();
        try {
            g.pose().translate(0, 0, 1);
            shown = layout(g, g.guiWidth(), mx, my);
        } finally {
            g.pose().popPose();
        }

        if (shown == null || !(screen instanceof Window window)) {
            drawnIn.clear();
        } else if (drawnIn.get() != window) {
            drawnIn = new WeakReference<>(window);
        }
    }

    private ScreenRectangle layout(GuiGraphics graphics, int width, int mx, int my) {
        var mc = Minecraft.getInstance();
        if (mc.options.hideGui || mc.screen != null && !(mc.screen instanceof Window)) {
            return null;
        }

        var window = mc.screen instanceof Window current ? current : workspace.hudWindows(mc);
        int first = construction(graphics, width, window);
        if (queue.isEmpty() && departing.isEmpty()) {
            return null;
        }

        long now = System.nanoTime();
        if (graphics != null) {
            departing.removeIf(t -> now - t.dismissed >= Motion.CLOSE);
            trim(workspace.toastLimit(), now);
            for (var toast : departing) {
                toast.draw(graphics, toast.painted, width, toast.lines(width), -1, -1, now);
            }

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
        // An obstructed HUD keeps the newest notices until at least one slot fits.
        for (var toast : queue) {
            var rows = toast.lines(width);
            int span = Math.max(widest, toast.width(width));
            int size = total + 25 + 11 * rows.size();
            int candidate = window == null ? first : window.noticeTop(width - span - 6, size, first);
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
            trim(visible.size(), now);
            int top = start;
            int index = 0;
            for (var toast : queue) {
                var rows = visible.get(index++);
                toast.draw(graphics, top, width, rows, mx, my, now);
                top += 25 + 11 * rows.size();
                if (index == visible.size()) {
                    break;
                }
            }
        }

        return new ScreenRectangle(width - widest - 6, start, widest, total);
    }

    private int construction(GuiGraphics g, int width, Window window) {
        long now = System.nanoTime();
        var mc = Minecraft.getInstance();
        int capacity = Math.clamp((mc.getWindow().getGuiScaledHeight() - 52) / 32, 1, workspace.toastLimit());
        var view = progress.view(capacity, now);
        if (view == null) {
            return 7;
        }

        int span = Math.min(192, width - 12);
        int x = width - span - 6;
        int size = 32 * view.tasks().size() + (view.more() > 0 ? 16 : 0);
        int y = window == null ? 7 : window.noticeTop(x, size, 7);
        if (y < 0) {
            y = 7;
        }

        if (g == null) {
            return y + size;
        }
        var font = mc.font;
        for (var task : view.tasks()) {
            int ink = switch (task.phase()) {
                case "complete" -> Anchors.tint("complete", false);
                case "running" -> Panel.AQUA;
                default -> Panel.WARN;
            };
            String label = switch (task.phase()) {
                case "running" -> "atelier.region.building";
                case "stopping" -> "atelier.stopping";
                default -> "atelier.preview." + task.phase();
            };

            Panel.Shape.PANE.fill(g, x, y, span, 29, 0xeb0d1c29);
            String state = Component.translatable(label).getString();
            int title = x + 7 + font.width(state) + 6;
            g.drawString(font, state, x + 7, y + 4, ink, false);
            g.drawString(font, Panel.fit(font, task.label(), x + span - title - 6), title, y + 4, Panel.INK, false);
            var count = task.count() + " / " + task.total();
            g.drawString(font, count, x + 7, y + 15, Panel.MUTED, false);
            int track = x + 14 + font.width(task.total() + " / " + task.total());
            int end = x + span - 7;
            if (end > track) {
                g.fill(track, y + 18, end, y + 21, Panel.TONAL);
                double fraction = task.fraction(now);
                int filled = fraction >= 1 ? end : track + (int) ((end - track) * fraction);
                if (filled > track) {
                    g.fill(track, y + 18, filled, y + 21, ink);
                }
            }

            y += 32;
        }
        if (view.more() > 0) {
            var extra = Component.translatable("atelier.construction.more", view.more());
            int w = Math.min(span, font.width(extra) + 12);
            Panel.Shape.PANE.fill(g, x + span - w, y, w, 15, 0xeb0d1c29);
            g.drawString(font, extra, x + span - w + 6, y + 3, 0xffacb7bf, false);
            y += 16;
        }

        return y;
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
