package me.bluefunny.atelier.client.ui;

import java.util.List;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.network.chat.Component;

/** Compare painted edges, including the padding outside a borderless edit box. */
public final class LayoutChecks {
    private LayoutChecks() {
    }

    private record Box(int x, int y, int right, int bottom) {
        void beside(Box next) {
            if (next.x - right != 4 || y != next.y || bottom != next.bottom)
                throw new AssertionError("Uneven horizontal alignment " + this + " " + next);
        }
        void above(Box next) {
            if (next.y - bottom != 4 || bottom - y != next.bottom - next.y)
                throw new AssertionError("Uneven vertical alignment " + this + " " + next);
        }
    }

    private static Box box(Minecraft c, String key) {
        String text = Component.translatable(key).getString();
        var widget = c.screen.children().stream().filter(AbstractWidget.class::isInstance)
                .map(AbstractWidget.class::cast).filter(w -> w.visible && w.getMessage().getString().equals(text))
                .findFirst().orElseThrow(() -> new AssertionError("Missing widget " + key));
        int x = widget instanceof Panel.Field f ? f.fieldLeft() : widget.getX();
        int end = widget instanceof Panel.Field f ? f.fieldRight() : x + widget.getWidth();
        int y = widget.getY(), bottom = y + widget.getHeight();
        if (end <= x || x < 0 || end > c.screen.width || y < 0 || bottom > c.screen.height || bottom - y != 18)
            throw new AssertionError("Invalid widget dimensions " + key + " " + new Box(x, y, end, bottom));
        if (widget instanceof Panel.Field field && (!field.isMouseOver(x, y + 5)
                || !field.isMouseOver(end - 1, y + 5) || field.isMouseOver(end, y + 5)))
            throw new AssertionError("Input hit area differs from painted width " + key);
        return new Box(x, y, end, bottom);
    }

    public static void switchPage(Minecraft c, String action, String... fixed) {
        var before = java.util.Arrays.stream(fixed).map(key -> box(c, key)).toList();
        ConnectionScreenTest.press(c, action);
        for (int i = 0; i < fixed.length; i++)
            stable(before.get(i), box(c, fixed[i]), fixed[i]);
    }

    public static void replace(Minecraft c, String action, String replacement) {
        var before = box(c, action);
        ConnectionScreenTest.press(c, action);
        stable(before, box(c, replacement), action);
    }

    private static void stable(Box before, Box after, String key) {
        if (!before.equals(after))
            throw new AssertionError("Moved control " + key + " " + before + " " + after);
    }

    public static void question(Minecraft c) {
        var label = box(c, "屋顶用哪种做法？");
        var first = box(c, "氧化铜尖顶");
        var second = box(c, "石砖平顶");
        var field = box(c, "screen.atelier.input");
        var skip = box(c, "atelier.question.skip");
        var reply = box(c, "atelier.team.reply");
        label.above(first);
        first.above(second);
        second.above(field);
        field.beside(skip);
        skip.beside(reply);
        for (var row : List.of(label, first, second))
            if (row.x != field.x || row.right != reply.right || skip.right - skip.x != reply.right - reply.x)
                throw new AssertionError("Question edges " + row + " " + field + " " + skip + " " + reply);
        var tools = List.of("atelier.conversation.settings", "atelier.conversations", "atelier.agents",
                "screen.atelier.connections", "screen.atelier.close");
        for (int i = 1; i < tools.size(); i++)
            box(c, tools.get(i - 1)).beside(box(c, tools.get(i)));
    }

    public static void session(Minecraft c) {
        var back = box(c, "gui.back");
        var done = box(c, "gui.done");
        var name = box(c, "atelier.conversation.name");
        var model = box(c, "atelier.model");
        var effort = box(c, "atelier.effort");
        done.above(name);
        name.above(model);
        model.above(effort);
        if (back.y != done.y || done.right != name.right || name.right != model.right
                || model.right != effort.right || name.x != model.x)
            throw new AssertionError("Session form edges " + List.of(back, done, name, model, effort));
    }

    static void models(Minecraft c) {
        var model = box(c, "atelier.model");
        var effort = box(c, "atelier.effort");
        model.above(effort);
        model.beside(box(c, "atelier.subscription.reload_models"));
        effort.beside(box(c, "atelier.reload_effort"));
        var service = box(c, "atelier.service_tier");
        effort.above(service);
        service.beside(box(c, "atelier.reload_tier"));
        if (model.x != effort.x || effort.x != service.x || model.right != effort.right
                || effort.right != service.right)
            throw new AssertionError("Misaligned model controls");
    }

    static void controls(Minecraft c, String first, String second, String third) {
        var middle = box(c, second);
        box(c, first).beside(middle);
        middle.beside(box(c, third));
    }

    static void switchTransport(Minecraft c) {
        var fixed = List.of("atelier.mcp.transport", "atelier.advanced", "atelier.copy", "atelier.mcp.stop",
                "atelier.mcp.restart");
        var before = fixed.stream().map(key -> box(c, key)).toList();
        before.get(0).beside(before.get(1));
        before.get(0).above(before.get(2));
        before.get(2).beside(before.get(3));
        before.get(3).beside(before.get(4));
        ConnectionScreenTest.press(c, "atelier.mcp.transport");
        ConnectionScreenTest.press(c, "HTTP");
        for (int i = 0; i < fixed.size(); i++)
            stable(before.get(i), box(c, fixed.get(i)), fixed.get(i));
        box(c, "atelier.mcp.restart").above(box(c, "atelier.mcp.address"));
        box(c, "atelier.mcp.address").above(box(c, "atelier.mcp.auth"));
        box(c, "atelier.mcp.auth").above(box(c, "atelier.mcp.token"));
        for (int i = 0; i < 2; i++)
            switchPage(c, "atelier.mcp.auth", fixed.toArray(String[]::new));
    }

    static void notification(Minecraft c) {
        int left = c.screen.width - 152;
        int top = ((Window) c.screen).noticeTop(left, 36);
        for (var child : c.screen.children())
            if (child instanceof AbstractWidget w && w.visible && w.getX() + w.getWidth() > left
                    && w.getY() < top + 32 && w.getY() + w.getHeight() > top)
                throw new AssertionError("Notification overlaps " + w.getMessage().getString());
    }

    static void search(Minecraft c) {
        box(c, "atelier.search").beside(box(c, "screen.atelier.close"));
    }
}
