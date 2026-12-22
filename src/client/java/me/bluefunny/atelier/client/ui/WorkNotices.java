package me.bluefunny.atelier.client.ui;

import java.util.ArrayDeque;
import java.util.List;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;

import me.bluefunny.atelier.client.Anchors;
import me.bluefunny.atelier.client.AtelierSession;

/** One queue per workspace. Time is charged only to cards that were painted. */
public final class WorkNotices {
    private static final long LIFETIME = 5_000_000_000L;
    private final ArrayDeque<Toast> queue = new ArrayDeque<>();
    private final Workspace workspace;
    private long lastFrame;
    private static final class Toast {
        final AtelierSession source;
        final String state;
        final Component message;
        final int completedRegion;
        long shown;
        ScreenRectangle hit;
        Toast(AtelierSession source, String state, Component message, int completedRegion) {
            this.source = source;
            this.state = state;
            this.message = message;
            this.completedRegion = completedRegion;
        }
        int width(int width) {
            return Math.min(width - 12, Math.clamp(Minecraft.getInstance().font.width(message) + 20, 146, 222));
        }
        List<FormattedCharSequence> lines(int width) {
            return Minecraft.getInstance().font.split(message, width(width) - 17);
        }
        void draw(GuiGraphics g, int top, int width, List<FormattedCharSequence> rows) {
            var font = Minecraft.getInstance().font;
            int color = Anchors.tint(state, false);
            String title = switch (state) {
                case "failed", "conflict", "blocked" -> "!  " + Anchors.state(state);
                default -> Anchors.state(state);
            };
            int w = width(width), height = 21 + rows.size() * 11;
            float enter = Motion.progress(shown, Motion.OPEN);
            float leave = 1 - Motion.progress(LIFETIME - shown, Motion.CLOSE);
            float alpha = Motion.fade(enter * 2) * (1 - Motion.fade(leave));
            int x = width - w - 6 + Math.round(16 * (1 - Motion.spring(enter) + leave * leave));
            hit = new ScreenRectangle(x, top, w, height);
            if (alpha < .02f)
                return;
            color = Panel.alpha(color, alpha);
            Panel.surface(g, x + 2, top + 2, w, height, Panel.alpha(0x55050c12, alpha));
            Panel.surface(g, x, top, w, height, Panel.alpha(0xf6162d3b, alpha));
            g.fill(x, top + 6, x + 2, top + height - 6, color);
            String label = Panel.fit(font, title, w - 32);
            g.drawString(font, label, x + 9, top + 6, color, false);
            int offset = font.width(label) + 16;
            g.drawString(font, Panel.fit(font, source.conversation().title(), w - offset - 20), x + offset, top + 6,
                    Panel.alpha(Panel.MUTED, alpha), false);
            Panel.Icon.CLOSE.draw(g, x + w - 10, top + 10, Panel.alpha(Panel.MUTED, alpha));
            for (int i = 0; i < rows.size(); i++)
                g.drawString(font, rows.get(i), x + 9, top + 18 + i * 11, Panel.alpha(Panel.INK, alpha), false);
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
    }
    public void add(AtelierSession source, String state, Component message, int completedRegion) {
        // Pending requests live in the conversation even if the HUD queue fills.
        if (queue.size() >= 128)
            queue.removeFirst();
        queue.addLast(new Toast(source, state, message, completedRegion));
    }

    public void clearCompletion(int region) {
        if (region > 0)
            queue.removeIf(t -> t.completedRegion == region);
    }
    public void remove(AtelierSession source, boolean reviewsOnly) {
        queue.removeIf(
                t -> t.source == source && (!reviewsOnly || t.state.equals("planning") || t.state.equals("blocked")));
    }
    public ScreenRectangle bounds(int width) {
        return layout(null, width);
    }
    void draw(GuiGraphics g) {
        layout(g, g.guiWidth());
    }
    private ScreenRectangle layout(GuiGraphics graphics, int width) {
        var mc = Minecraft.getInstance();
        if (queue.isEmpty() || mc.options.hideGui || mc.screen != null && !(mc.screen instanceof Window))
            return null;
        if (graphics != null) {
            long now = System.nanoTime();
            long elapsed = Math.clamp(now - lastFrame, 0L, 100_000_000L);
            lastFrame = now;
            queue.removeIf(t -> {
                if (t.hit != null)
                    t.shown += elapsed;
                t.hit = null;
                return t.shown >= LIFETIME;
            });
        }
        int count = Math.min(queue.size(), workspace.toastLimit());
        if (count == 0)
            return null;
        var visible = new java.util.ArrayList<List<FormattedCharSequence>>(count);
        int widest = 0, total = 0;
        for (var toast : queue) {
            var rows = toast.lines(width);
            visible.add(rows);
            widest = Math.max(widest, toast.width(width));
            total += 25 + 11 * rows.size();
            if (visible.size() == count)
                break;
        }
        int start = mc.screen instanceof Window window ? window.noticeTop(width - widest - 6, total) : 7;
        int top = start, index = 0;
        widest = 0;
        for (var toast : queue) {
            var rows = visible.get(index++);
            int next = top + 25 + 11 * rows.size();
            if (next > mc.getWindow().getGuiScaledHeight() && top > start)
                break;
            if (graphics != null)
                toast.draw(graphics, top, width, rows);
            widest = Math.max(widest, toast.width(width));
            top = next;
            if (index == count)
                break;
        }
        return new ScreenRectangle(width - widest - 6, start, widest, top - start);
    }

    public boolean click(int width, double x, double y) {
        var mc = Minecraft.getInstance();
        if (mc.options.hideGui || !(mc.screen instanceof Window) || width != mc.getWindow().getGuiScaledWidth())
            return false;
        for (var toast : queue) {
            var hit = toast.hit;
            if (hit == null || x < hit.left() || x >= hit.right() || y < hit.top() || y >= hit.bottom())
                continue;
            var target = toast.source.conversation();
            queue.remove(toast);
            if (x < hit.right() - 20 && target.conversations().all().contains(target))
                workspace.openChat(target, true);
            return true;
        }
        return false;
    }
}
