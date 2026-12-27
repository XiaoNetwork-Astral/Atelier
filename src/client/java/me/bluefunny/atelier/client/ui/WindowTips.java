package me.bluefunny.atelier.client.ui;

import java.util.LinkedHashSet;
import java.util.List;

import com.mojang.blaze3d.platform.InputConstants;

import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.util.FormattedCharSequence;

/** Compact first-visit pages anchored to the live control, including after a resize. */
final class WindowTips {
    private record Step(String control, String body) {
        AbstractWidget target(Window window) {
            for (var child : window.children()) {
                if (child instanceof AbstractWidget widget && widget.visible && window.overlaps(widget)
                        && widget.getMessage().getContents() instanceof TranslatableContents text
                        && text.getKey().equals(control)) {
                    return widget;
                }
            }

            return null;
        }
    }

    static WindowTips forWindow(Window window, Workspace workspace) {
        return switch (window) {
            case ConnectionScreen settings -> new WindowTips(workspace, "settings",
                    new Step("atelier.tab.ai", "connect"), new Step("atelier.selections", "access"),
                    new Step("atelier.scratch.tab", "scratch"));
            case SelectionScreen selections -> new WindowTips(workspace, "regions",
                    new Step("atelier.search", "regions"), new Step("atelier.management.players", "owner"));
            case SelectionDetails details -> new WindowTips(workspace, "access",
                    new Step("atelier.permission", "permission"), new Step("atelier.region.tree_open", "tree"),
                    new Step("atelier.region.tree", "graph"));
            case ScratchScreen scratch -> new WindowTips(workspace, "drafts",
                    new Step("atelier.search", "drafts"), new Step("atelier.jump", "visit"));
            case ConversationManager manager -> manager.pending()
                    ? new WindowTips(workspace, "pending", new Step("atelier.search", "pending"))
                    : new WindowTips(workspace, "sessions", new Step("atelier.search", "sessions"),
                            new Step("atelier.conversation.pending", "inbox"));
            case ConversationSettings settings -> new WindowTips(workspace, "model",
                    new Step("atelier.conversation.name", "model"));
            case PlacementScreen placement -> new WindowTips(workspace, "rules",
                    new Step("atelier.rules.add", "rules"));
            case AtelierScreen chat -> new WindowTips(workspace, "plan", new Step("atelier.task.title", "plan"));
            default -> new WindowTips(workspace, "");
        };
    }

    private final Workspace workspace;
    private final String topic;
    private final List<Step> steps;
    private int index;
    private int x;
    private int y;
    private int w;
    private int h;
    private int previous;
    private int following;
    private final Panel.Action skip;
    private final Panel.Action back;
    private final Panel.Action next;
    private boolean showing;
    private long entered;

    private WindowTips(Workspace workspace, String topic, Step... steps) {
        this.workspace = workspace;
        this.topic = topic;
        this.steps = List.of(steps);
        index = workspace.tipStep(topic);
        skip = Panel.action(Component.translatable("atelier.tips.skip"), button -> go(steps.length)).quiet();
        back = Panel.icon(0, 0, "atelier.previous", Panel.Icon.BACK, () -> go(previous));
        next = Panel.icon(0, 0, "atelier.next", Panel.Icon.NEXT, () -> go(following));
    }

    private void go(int step) {
        if (step < 0 || step == index) {
            return;
        }
        index = Math.min(step, steps.size());
        entered = System.nanoTime();
        workspace.tipStep(topic, index);
        showing = index < steps.size();
    }

    boolean visible() {
        return showing;
    }

    boolean key(int key) {
        if (!showing) {
            return false;
        }
        switch (key) {
            case InputConstants.KEY_ESCAPE -> go(steps.size());
            case InputConstants.KEY_PAGEUP, InputConstants.KEY_LEFT, InputConstants.KEY_UP -> go(previous);
            case InputConstants.KEY_PAGEDOWN, InputConstants.KEY_RIGHT, InputConstants.KEY_DOWN,
                    InputConstants.KEY_RETURN,
                    InputConstants.KEY_NUMPADENTER, InputConstants.KEY_SPACE ->
                go(following);
            default -> {
            }
        }

        return true;
    }

    boolean scroll(double dy) {
        if (!showing) {
            return false;
        }
        if (dy > 0) {
            go(previous);
        } else if (dy < 0 && following < steps.size()) {
            go(following);
        }

        return true;
    }

    boolean click(MouseButtonEvent event) {
        double mx = event.x();
        double my = event.y();
        int button = event.button();
        if (!showing) {
            return false;
        }
        if (button == InputConstants.MOUSE_BUTTON_LEFT) {
            if (next.isMouseOver(mx, my)) {
                next.onPress(event.buttonInfo());
            } else if (skip.visible && skip.isMouseOver(mx, my)) {
                skip.onPress(event.buttonInfo());
            } else if (back.active && back.isMouseOver(mx, my)) {
                back.onPress(event.buttonInfo());
            }
        }

        return true;
    }

    /** Prefer unoccupied space near the target. Never put the card on top of the highlight. */
    private boolean place(Window window, int l, int t, int r, int b) {
        int maxX = window.width - w - 6;
        int maxY = window.height - h - 6;
        if (maxX < 6 || maxY < 6) {
            return false;
        }

        long best = Long.MAX_VALUE;
        int midX = (l + r) / 2;
        int midY = (t + b) / 2;
        int[] xs = {midX - w / 2, r + 14, l - w - 14, 9, maxX - 3};
        var ys = new LinkedHashSet<>(List.of(midY - h / 2, b + 8, t - h - 8, 9, maxY - 3));
        for (var child : window.children()) {
            if (child instanceof AbstractWidget other && other.visible && window.overlaps(other)) {
                ys.add(other.getY() + other.getHeight() + 7);
                ys.add(other.getY() - h - 7);
            }
        }

        for (int xx : xs) {
            for (int yy : ys) {
                int px = Math.clamp(xx, 6, maxX);
                int py = Math.clamp(yy, 6, maxY);
                if (px < r + 5 && px + w > l - 5 && py < b + 5 && py + h > t - 5) {
                    continue;
                }

                long score = Math.max(0, Math.abs(midX - px - w / 2) - w / 2) + Math.abs(midY - py - h / 2);
                for (var child : window.children()) {
                    if (child instanceof AbstractWidget other && other.visible && window.overlaps(other)) {
                        int dx = Math.min(px + w + 3, other.getX() + other.getWidth()) - Math.max(px - 3, other.getX());
                        int dy = Math.min(py + h + 3, other.getY() + other.getHeight())
                                - Math.max(py - 3, other.getY());
                        if (dx > 0 && dy > 0) {
                            score += dx * dy;
                        }
                    }
                }

                if (score < best) {
                    best = score;
                    x = px;
                    y = py;
                }
            }
        }

        return best != Long.MAX_VALUE;
    }

    void render(Window window, GuiGraphicsExtractor g, Font font, int mx, int my, float delta) {
        showing = false;
        if (index >= steps.size()) {
            return;
        }

        var step = steps.get(index);
        var target = step.target(window);
        if (target == null) {
            return;
        }

        previous = -1;
        following = steps.size();
        int number = 1;
        int total = 1;
        for (int i = 0; i < steps.size(); i++) {
            if (i == index || steps.get(i).target(window) == null) {
                continue;
            }

            total++;
            if (i < index) {
                previous = i;
                number++;
            } else if (following == steps.size()) {
                following = i;
            }
        }

        int left = target instanceof Panel.Field field ? field.fieldLeft() : target.getX();
        int rightEdge = target instanceof Panel.Field field ? field.fieldRight() : target.getX() + target.getWidth();
        int l = Math.max(1, left - 2);
        int t = Math.max(1, target.getY() - 2);
        int r = Math.min(window.width - 1, rightEdge + 2);
        int b = Math.min(window.height - 1, target.getY() + target.getHeight() + 2);
        if (l >= r || t >= b) {
            return;
        }

        var body = Component.translatable("atelier.tips." + step.body());
        int limit = Math.min(window.width - 12, 162);
        var lines = font.split(body, limit - 16);
        int widest = 0;
        for (var line : lines) {
            widest = Math.max(widest, font.width(line));
        }

        w = Math.min(limit, Math.max(136, widest + 16));
        h = lines.size() * 11 + 30;
        if (!place(window, l, t, r, b)) {
            return;
        }

        showing = true;
        if (entered == 0) {
            entered = System.nanoTime();
        }
        float progress = Motion.progress(System.nanoTime() - entered, Motion.MENU);
        float alpha = Motion.fade(progress * 2);
        g.nextStratum();
        int shade = Panel.alpha(0x99020d16, alpha);
        g.fill(0, 0, window.width, t, shade);
        g.fill(0, b, window.width, window.height, shade);
        g.fill(0, t, l, b, shade);
        g.fill(r, t, window.width, b, shade);
        Panel.outline(g, l - 1, t - 1, r - l + 2, b - t + 2, 0x7075dbe8);
        Panel.outline(g, l, t, r - l, b - t, Panel.AQUA);
        int page = number;
        int pages = total;
        var origin = new Motion.Origin((l + r) / 2, (t + b) / 2);
        origin.panel(g, x, y, w, h, Motion.spring(progress), alpha, () -> {
            drawCard(g, font, mx, my, delta, lines, page, pages);
            Motion.veil(g, x + 3, y + 3, w - 6, h - 6, 1 - alpha);
        });
    }

    private void drawCard(GuiGraphicsExtractor g, Font font, int mx, int my, float delta,
            List<FormattedCharSequence> lines, int number, int total) {
        int lineY = y + 6;
        for (var line : lines) {
            g.text(font, line, x + 8, lineY, Panel.INK, false);
            lineY += 11;
        }

        int row = y + h - 22;
        int right = x + w - 6;
        boolean last = following >= steps.size();
        skip.visible = !last;
        if (!last) {
            skip.bounds(x + 6, row, Math.max(35, font.width(skip.getMessage()) + 12), Panel.CONTROL).extractRenderState(
                    g, mx, my,
                    delta);
        }

        next.icon(last ? "gui.done" : "atelier.next", last ? Panel.Icon.CHECK : Panel.Icon.NEXT);
        if (total > 1) {
            String pages = number + " / " + total;
            int start = right - 22 - font.width(pages);
            g.text(font, pages, start, row + 5, Panel.MUTED, false);
            back.active = previous >= 0;
            back.bounds(start - Panel.STEP, row, Panel.CONTROL, Panel.CONTROL).extractRenderState(g, mx, my, delta);
        } else {
            back.active = false;
        }

        next.bounds(right - Panel.CONTROL, row, Panel.CONTROL, Panel.CONTROL).primary().extractRenderState(g, mx, my,
                delta);
    }
}
