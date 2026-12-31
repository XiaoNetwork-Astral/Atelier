package me.bluefunny.atelier.client.ui;

import java.lang.ref.WeakReference;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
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
    private static final int BACKLOG = 32;
    private static final int PROGRESS_MARGIN = 7;
    private static final int PROGRESS_ROW = 32;
    private final ArrayDeque<Toast> queue = new ArrayDeque<>();
    private final ArrayDeque<Toast> departing = new ArrayDeque<>();
    private final Workspace workspace;
    private final BuildProgress progress = new BuildProgress();
    private long lastFrame;
    private WeakReference<Window> drawnIn = new WeakReference<>(null);
    private int drawnWidth;
    private int drawnHeight;

    private record VisibleToast(Toast toast, int width, List<FormattedCharSequence> rows) {
    }

    private static final class Stack {
        final Window window;
        final int width;
        final int height;
        final int first;
        final int limit;
        int count;
        int widest;
        int total;
        int top;
        boolean full;

        Stack(Window window, int width, int height, int first, int limit) {
            this.window = window;
            this.width = width;
            this.height = height;
            this.first = first;
            this.limit = limit;
        }

        boolean fit(int toastWidth, int rows) {
            int span = Math.max(widest, toastWidth);
            int size = total + 25 + 11 * rows;
            int candidate = window == null ? first : window.noticeTop(width - span - 6, size, first);
            if (candidate < 0 || candidate + size > height) {
                full = true;
                return false;
            }

            count++;
            widest = span;
            total = size;
            top = candidate;
            full = count == limit;
            return true;
        }
    }

    private static final class Toast {
        final AtelierSession source;
        final String state;
        Component message;
        final int completedRegion;
        long shown;
        ScreenRectangle hit;
        boolean visible;
        boolean introduced;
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

        int width(Font font, int screenWidth, int ellipsis) {
            return Math.min(screenWidth - 12, Math.clamp(font.width(message) + 17 + ellipsis, 146, 222));
        }

        List<FormattedCharSequence> lines(Font font, int width, int ellipsis) {
            var lines = font.split(message, width - 17 - ellipsis);
            if (lines.size() <= 4) {
                return lines;
            }
            // Bound only the HUD preview. The full message remains in the conversation.
            var preview = new ArrayList<>(lines.subList(0, 4));
            preview.set(3, FormattedCharSequence.composite(preview.get(3),
                    FormattedCharSequence.forward("…", Style.EMPTY)));
            return preview;
        }

        void draw(GuiGraphics g, int top, int screenWidth, int w, List<FormattedCharSequence> rows,
                int mx, int my, long now, boolean leaving) {
            var font = Minecraft.getInstance().font;
            int color = Anchors.tint(state, false);
            String title = state.startsWith("scratch:")
                    ? Component.translatable("atelier.scratch.tab").getString()
                    : switch (state) {
                        case "failed", "conflict", "blocked" -> "!  " + Anchors.state(state);
                        default -> Anchors.state(state);
                    };
            int height = 21 + rows.size() * 11;
            float enter = Motion.progress(shown, Motion.OPEN);
            float leave = 1 - Motion.progress(LIFETIME - shown, Motion.CLOSE);
            float alpha = Motion.fade(enter * 2) * (1 - Motion.fade(leave));
            visible = !leaving;
            float exit = leaving ? Motion.fade(Motion.progress(now - dismissed, Motion.CLOSE)) : 0;
            int x = screenWidth - w - 6 + Math.round((w + 6) * exit);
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
        if (queue.size() > BACKLOG) {
            int unseen = 0;
            for (var it = queue.iterator(); it.hasNext();) {
                if (it.next().painted < 0 && ++unseen > BACKLOG) {
                    it.remove();
                    break;
                }
            }
        }
    }

    public void scratch(AtelierSession source, String key, Component message, boolean announce) {
        if (message == null || announce) {
            removeIf(t -> t.source == source && t.state.equals(key));
            if (announce) {
                add(source, key, message, 0);
            }
            return;
        }

        // Refresh an existing draft without restarting its timer or stealing the top spot.
        for (var toast : queue) {
            if (toast.source == source && toast.state.equals(key)) {
                toast.message = message;
                break;
            }
        }
    }

    private void retire(Stack fitted, boolean entering, Font font, int ellipsis, long now) {
        // A resize or obstruction alone pauses a card. Retire it only if it loses a slot to
        // a newcomer: without it the already painted cards would still fit.
        var prior = entering ? new Stack(fitted.window, fitted.width, fitted.height, fitted.first, fitted.limit) : null;
        int index = 0;
        int retained = 0;
        for (var it = queue.iterator(); it.hasNext();) {
            var toast = it.next();
            boolean inside = index++ < fitted.count;
            if (toast.painted < 0) {
                toast.introduced = inside;
                if (inside) {
                    retained++;
                }
                continue;
            }

            boolean wouldFit = false;
            if (prior != null && !prior.full) {
                int w = toast.width(font, fitted.width, ellipsis);
                wouldFit = prior.fit(w, toast.lines(font, w, ellipsis).size());
            }

            if (!inside && (wouldFit || retained == fitted.limit)) {
                it.remove();
                toast.dismissed = now;
                departing.addLast(toast);
            } else {
                retained++;
            }
        }
    }

    private void removeIf(Predicate<Toast> predicate) {
        queue.removeIf(predicate);
        departing.removeIf(predicate);
    }

    public void clearCompletion(AtelierSession source, int region) {
        if (region > 0) {
            removeIf(t -> t.source == source && t.completedRegion == region);
        }
    }

    public void remove(AtelierSession source, boolean reviewsOnly) {
        removeIf(t -> t.source == source && (!reviewsOnly || t.state.equals("planning") || t.state.equals("blocked")));
    }

    public ScreenRectangle bounds(int width) {
        return layout(null, width, -1, -1, false);
    }

    /** Area excluded from hover cards, including progress that has no clickable notification. */
    public ScreenRectangle hudBounds(int width) {
        return layout(null, width, -1, -1, true);
    }

    void draw(GuiGraphics g, int mx, int my) {
        var screen = Minecraft.getInstance().screen;
        // Vanilla renders shadowed field hints slightly above the rest of the window.
        ScreenRectangle shown;
        g.pose().pushPose();
        try {
            g.pose().translate(0, 0, 1);
            shown = layout(g, g.guiWidth(), mx, my, false);
        } finally {
            g.pose().popPose();
        }
        if (shown == null || !(screen instanceof Window window)) {
            drawnIn.clear();
        } else {
            if (drawnIn.get() != window) {
                drawnIn = new WeakReference<>(window);
            }
            drawnWidth = g.guiWidth();
            drawnHeight = Minecraft.getInstance().getWindow().getGuiScaledHeight();
        }
    }

    private long elapsed(long now) {
        // Render hooks are skipped with F1 or on other screens.
        return Math.clamp(now - lastFrame, 0L, 100_000_000L);
    }

    private ScreenRectangle layout(GuiGraphics graphics, int width, int mx, int my,
            boolean includeProgress) {
        var mc = Minecraft.getInstance();
        if (mc.options.hideGui || mc.screen != null && !(mc.screen instanceof Window)) {
            return null;
        }

        boolean empty = queue.isEmpty() && departing.isEmpty();
        if (empty && !includeProgress) {
            return null;
        }
        int height = mc.getWindow().getGuiScaledHeight();
        long now = System.nanoTime();
        var progress = progressView(height, now);
        int first = progressBottom(progress);
        int tasksLeft = includeProgress && progress != null ? progressLeft(width) : width;
        if (empty) {
            return progress == null
                    ? null
                    : new ScreenRectangle(tasksLeft, PROGRESS_MARGIN, width - PROGRESS_MARGIN - tasksLeft,
                            first - PROGRESS_MARGIN);
        }

        var window = mc.screen instanceof Window current ? current : workspace.hudWindows(mc);
        if (graphics != null) {
            departing.removeIf(t -> now - t.dismissed >= Motion.CLOSE);
            long elapsed = elapsed(now);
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

        var font = mc.font;
        int ellipsis = font.width("…");
        int limit = workspace.toastLimit();
        var stack = new Stack(window, width, height, first, limit);
        var visible = graphics == null ? null : new ArrayList<VisibleToast>(Math.min(queue.size(), limit));
        boolean entering = false;
        for (var toast : queue) {
            int w = toast.width(font, width, ellipsis);
            var rows = toast.lines(font, w, ellipsis);
            if (!stack.fit(w, rows.size())) {
                break;
            }
            if (visible != null) {
                visible.add(new VisibleToast(toast, w, rows));
                entering |= !toast.introduced;
            }
            if (stack.full) {
                break;
            }
        }

        if (visible != null) {
            retire(stack, entering, font, ellipsis, now);
            for (var toast : departing) {
                int w = toast.width(font, width, ellipsis);
                var rows = toast.lines(font, w, ellipsis);
                int h = 21 + 11 * rows.size();
                if (toast.painted >= first && toast.painted + h <= height && (window == null
                        || window.noticeTop(width - w - 6, h, toast.painted) == toast.painted)) {
                    toast.draw(graphics, toast.painted, width, w, rows, -1, -1, now, true);
                }
            }

            int top = stack.top + stack.total;
            for (int i = visible.size() - 1; i >= 0; i--) {
                var item = visible.get(i);
                top -= 25 + 11 * item.rows().size();
                item.toast().draw(graphics, top, width, item.width(), item.rows(), mx, my, now, false);
            }
        }

        if (stack.count == 0) {
            return tasksLeft == width
                    ? null
                    : new ScreenRectangle(tasksLeft, PROGRESS_MARGIN, width - PROGRESS_MARGIN - tasksLeft,
                            first - PROGRESS_MARGIN);
        }

        int right = width - 6;
        int left = Math.min(right - stack.widest, tasksLeft);
        int top = tasksLeft == width ? stack.top : PROGRESS_MARGIN;
        return new ScreenRectangle(left, top, right - left, stack.top + stack.total - top);
    }

    private BuildProgress.View progressView(int height, long now) {
        int capacity = Math.clamp((height - 52) / PROGRESS_ROW, 1, workspace.toastLimit());
        return progress.view(capacity, now);
    }

    private static int progressBottom(BuildProgress.View view) {
        return PROGRESS_MARGIN + (view == null ? 0 : PROGRESS_ROW * view.tasks().size() + (view.more() > 0 ? 16 : 0));
    }

    private static int progressLeft(int width) {
        return Math.max(PROGRESS_MARGIN, width - PROGRESS_MARGIN - 192);
    }

    void drawProgress(GuiGraphics g) {
        long now = System.nanoTime();
        var view = progressView(g.guiHeight(), now);
        if (view == null) {
            return;
        }

        int x = progressLeft(g.guiWidth());
        int span = g.guiWidth() - PROGRESS_MARGIN - x;
        int y = PROGRESS_MARGIN;
        var font = Minecraft.getInstance().font;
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

            y += PROGRESS_ROW;
        }
        if (view.more() > 0) {
            var extra = Component.translatable("atelier.construction.more", view.more());
            int w = Math.min(span, font.width(extra) + 12);
            Panel.Shape.PANE.fill(g, x + span - w, y, w, 15, 0xeb0d1c29);
            g.drawString(font, extra, x + span - w + 6, y + 3, 0xffacb7bf, false);
        }
    }

    public boolean click(int width, double x, double y) {
        var mc = Minecraft.getInstance();
        if (mc.options.hideGui || !(mc.screen instanceof Window window) || window != drawnIn.get()
                || window.menuOpen() || window.guiding() || width != drawnWidth
                || width != mc.getWindow().getGuiScaledWidth() || drawnHeight != mc.getWindow().getGuiScaledHeight()
                || queue.isEmpty()) {
            return false;
        }

        long now = System.nanoTime();
        int first = progressBottom(progressView(drawnHeight, now));
        var stack = new Stack(window, width, drawnHeight, first, workspace.toastLimit());
        var font = mc.font;
        int ellipsis = font.width("…");
        long elapsed = elapsed(now);
        for (var it = queue.iterator(); it.hasNext() && !stack.full;) {
            var toast = it.next();
            if (toast.visible && toast.shown + elapsed >= LIFETIME) {
                continue;
            }
            int w = toast.width(font, width, ellipsis);
            if (!stack.fit(w, toast.lines(font, w, ellipsis).size())) {
                break;
            }

            var hit = toast.hit;
            if (hit == null || x < hit.left() || x >= hit.right() || y < hit.top() || y >= hit.bottom()
                    || hit.top() < stack.first || hit.bottom() > stack.height
                    || window.noticeTop(hit.left(), hit.height(), hit.top()) != hit.top()) {
                continue;
            }

            var target = toast.source.conversation();
            it.remove();
            if (x < hit.right() - 20 && target.conversations().all().contains(target)) {
                workspace.openChat(target, true);
            }

            return true;
        }
        return false;
    }
}
