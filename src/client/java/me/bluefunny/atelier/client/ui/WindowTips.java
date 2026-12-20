package me.bluefunny.atelier.client.ui;

import java.util.List;

import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;

/** First-visit hints use live widget bounds and leave normal window focus and shortcuts intact. */
final class WindowTips {
    private record Step(String control, String body) {
        AbstractWidget target(Window window) {
            for (var child : window.children())
                if (child instanceof AbstractWidget widget && widget.visible && window.overlaps(widget)
                        && widget.getMessage().getContents() instanceof TranslatableContents text
                        && text.getKey().equals(control))
                    return widget;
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
                    new Step("atelier.permission", "permission"));
            case ScratchScreen scratch -> new WindowTips(workspace, "drafts",
                    new Step("atelier.search", "drafts"), new Step("atelier.jump", "visit"));
            case ManagedPlayers players -> new WindowTips(workspace, "owners",
                    new Step("atelier.management.self", "mine"));
            case ConversationManager manager -> manager.pending()
                    ? new WindowTips(workspace, "pending", new Step("atelier.search", "pending"))
                    : new WindowTips(workspace, "sessions", new Step("atelier.search", "sessions"),
                            new Step("atelier.conversation.pending", "inbox"));
            case ConversationSettings settings -> new WindowTips(workspace, "model",
                    new Step("atelier.conversation.name", "model"));
            case PlacementScreen placement -> new WindowTips(workspace, "rules",
                    new Step("atelier.rules.add", "rules"));
            case TaskScreen tasks -> new WindowTips(workspace, "plan", new Step("gui.back", "plan"));
            default -> new WindowTips(workspace, "");
        };
    }

    private final Workspace workspace;
    private final String topic;
    private final List<Step> steps;
    private int index, x, y, w, h;
    private final Panel.Action skip, back, next;
    private boolean showing;

    private WindowTips(Workspace workspace, String topic, Step... steps) {
        this.workspace = workspace;
        this.topic = topic;
        this.steps = List.of(steps);
        index = workspace.tipStep(topic);
        skip = Panel.action(Component.translatable("atelier.tips.skip"), button -> go(steps.length));
        back = Panel.action(CommonComponents.GUI_BACK, button -> go(index - 1));
        next = Panel.action(CommonComponents.GUI_CONTINUE, button -> go(index + 1));
    }

    private void go(int step) {
        showing = false;
        index = Math.clamp(step, 0, steps.size());
        workspace.tipStep(topic, index);
    }

    boolean click(double mouseX, double mouseY, int button) {
        if (!showing)
            return false;
        if (mouseX < x || mouseY < y || mouseX >= x + w || mouseY >= y + h) {
            // Keep the current step for the next visit when the player starts working.
            showing = false;
            index = steps.size();
            return false;
        }
        if (button == 0) {
            if (next.isMouseOver(mouseX, mouseY))
                next.onPress();
            else if (skip.isMouseOver(mouseX, mouseY))
                skip.onPress();
            else if (index > 0 && back.isMouseOver(mouseX, mouseY))
                back.onPress();
        }
        return true;
    }

    void render(Window window, GuiGraphics graphics, Font font, int mx, int my, float delta) {
        showing = false;
        if (index >= steps.size())
            return;
        var step = steps.get(index);
        var anchor = step.target(window);
        if (anchor == null)
            return;
        int ax = anchor.getX(), ay = anchor.getY(), aw = anchor.getWidth(), ah = anchor.getHeight();
        w = Math.min(226, window.width - 12);
        var lines = font.split(Component.translatable("atelier.tips." + step.body), w - 18);
        h = lines.size() * 11 + 40;
        int mid = ax + aw / 2;
        x = Math.clamp(mid - w / 2, 6, window.width - w - 6);
        if (window.height < h + 10 || w < 206)
            return;
        if (ax + aw + w + 16 <= window.width || ax >= w + 16) {
            x = ax + aw + w + 16 <= window.width ? ax + aw + 10 : ax - w - 10;
            y = Math.clamp(ay + ah / 2 - h / 2, 5, window.height - h - 5);
        } else if (ay + ah + h + 14 <= window.height) {
            y = ay + ah + 8;
        } else if (ay >= h + 14) {
            y = ay - h - 8;
        } else {
            return;
        }
        showing = true;
        graphics.nextStratum();
        graphics.renderOutline(ax - 2, ay - 2, aw + 4, ah + 4, Panel.AQUA);
        graphics.fill(x, y, x + w, y + h, 0xfc10212d);
        graphics.fill(x, y, x + 2, y + h, Panel.AQUA);
        int lineY = y + 8;
        for (var line : lines) {
            graphics.drawString(font, line, x + 9, lineY, Panel.INK, false);
            lineY += 11;
        }
        int row = y + h - 24;
        skip.bounds(x + 8, row, 58, 18).render(graphics, mx, my, delta);
        if (index > 0)
            back.bounds(x + w - 136, row, 60, 18).render(graphics, mx, my, delta);
        boolean last = index + 1 == steps.size() || steps.get(index + 1).target(window) == null;
        next.setMessage(last ? CommonComponents.GUI_DONE : CommonComponents.GUI_CONTINUE);
        next.bounds(x + w - 72, row, 64, 18).selected(true).render(graphics, mx, my, delta);
    }
}
