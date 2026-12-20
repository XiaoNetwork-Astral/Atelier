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
    private static final long LIFETIME = 5_000_000_000L, SLIDE = 160_000_000L;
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
            double slide = Math.max(0, 1 - Math.min(shown, LIFETIME - shown) / (double) SLIDE);
            int x = width - w - 6 + (int) ((w + 6) * slide * slide);
            hit = new ScreenRectangle(x, top, w, height);
            g.fill(x, top, x + w, top + height, 0xf1101f2b);
            g.fill(x, top, x + 2, top + height, color);
            String label = Panel.fit(font, title, w - 32);
            g.drawString(font, label, x + 9, top + 6, color, false);
            int offset = font.width(label) + 16;
            g.drawString(font, Panel.fit(font, source.conversation().title(), w - offset - 20), x + offset, top + 6,
                    Panel.MUTED, false);
            Panel.Icon.CLOSE.draw(g, x + w - 10, top + 10, Panel.MUTED);
            for (int i = 0; i < rows.size(); i++)
                g.drawString(font, rows.get(i), x + 9, top + 18 + i * 11, Panel.INK, false);
            int remaining = (int) (w * (LIFETIME - shown) / LIFETIME);
            g.fill(x, top + height - 1, x + remaining, top + height, color);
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
        int top = 7, remaining = workspace.toastLimit(), widest = 0;
        for (var toast : queue) {
            if (remaining-- == 0)
                break;
            var rows = toast.lines(width);
            int next = top + 25 + 11 * rows.size();
            if (next > mc.getWindow().getGuiScaledHeight() && top > 7)
                break;
            if (graphics != null)
                toast.draw(graphics, top, width, rows);
            widest = Math.max(widest, toast.width(width));
            top = next;
        }
        return widest == 0 ? null : new ScreenRectangle(width - widest - 6, 7, widest, top - 7);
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
