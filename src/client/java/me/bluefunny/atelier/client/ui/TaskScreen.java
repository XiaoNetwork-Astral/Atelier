package me.bluefunny.atelier.client.ui;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.network.chat.Component;

import me.bluefunny.atelier.protocol.TaskPlan;

final class TaskScreen extends Window {
    private final AtelierScreen chat;
    private final TaskPlan tasks;
    private int x, y, w, h, rows, page, pages;
    private long revision = -1;

    TaskScreen(AtelierScreen chat, TaskPlan tasks) {
        super(Component.translatable("atelier.task.title"), chat);
        this.chat = chat;
        this.tasks = tasks;
    }

    static String progress(TaskPlan tasks) {
        return tasks.completed() + " / " + tasks.steps().size();
    }

    @Override
    protected boolean embedded() {
        return true;
    }
    @Override
    protected void positioned(int left, int top) {
        x = left;
        y = top;
    }
    @Override
    protected void init() {
        var bounds = chat.managementBounds(width, height);
        w = bounds.width();
        h = bounds.height();
        place(w, h, bounds.left(), bounds.top());
        addRenderableWidget(Panel.icon(x + 5, y + 3, "gui.back", Panel.Icon.BACK, this::onClose));
        rows = Math.max(1, (h - 59) / 26);
        pages = Math.max(1, Math.ceilDiv(tasks.steps().size(), rows));
        if (revision < 0) {
            for (int i = 0; i < tasks.steps().size(); i++)
                if (tasks.steps().get(i).id().equals(tasks.active()))
                    page = i / rows;
        }
        revision = tasks.revision();
        page = Math.clamp(page, 0, pages - 1);
        if (pages > 1) {
            addRenderableWidget(Panel.icon(x + w - 53, y + h - 26, "atelier.previous", Panel.Icon.BACK,
                    () -> move(-1))).active = page > 0;
            addRenderableWidget(Panel.icon(x + w - 30, y + h - 26, "atelier.next", Panel.Icon.NEXT,
                    () -> move(1))).active = page + 1 < pages;
        }
    }
    private void move(int by) {
        if (page + by < 0 || page + by >= pages)
            return;
        page += by;
        rebuildWidgets();
    }
    @Override
    protected boolean scroll(double mx, double my, double dx, double dy) {
        move(-(int) Math.signum(dy));
        return true;
    }
    @Override
    protected void update() {
        if (tasks.revision() != revision) {
            if (tasks.steps().isEmpty())
                onClose();
            else
                rebuildWidgets();
        }
    }
    @Override
    protected void paint(GuiGraphics g, int mx, int my, float delta) {
        g.fill(x, y, x + w, y + h, Panel.alpha(0xff101f2b, opacity));
        int aqua = Panel.alpha(Panel.AQUA, opacity), muted = Panel.alpha(Panel.MUTED, opacity);
        g.drawString(font, title, x + 30, y + 10, aqua, false);
        String count = progress(tasks);
        if (tasks.paused())
            count = Component.translatable("atelier.task.paused").getString() + "  " + count;
        g.drawString(font, count, x + w - 12 - font.width(count), y + 10, muted, false);
        String active = tasks.active();
        for (int i = page * rows; i < Math.min(tasks.steps().size(), (page + 1) * rows); i++) {
            var step = tasks.steps().get(i);
            boolean selected = step.id().equals(active);
            int top = y + 30 + (i % rows) * 26;
            g.fill(x + 9, top, x + w - 9, top + 20, Panel.alpha(selected ? 0xff224553 : 0xff1c3240, opacity));
            if (step.done())
                Panel.Icon.CHECK.draw(g, x + 22, top + 10, Panel.alpha(Panel.GREEN, opacity));
            else if (selected)
                Panel.Icon.NEXT.draw(g, x + 22, top + 10, aqua);
            String text = (i + 1) + "   " + step.title();
            g.drawString(font, Panel.fit(font, text, w - 54), x + 34, top + 6,
                    selected ? aqua : step.done() ? muted : Panel.alpha(Panel.INK, opacity), false);
            if (mx >= x + 9 && mx < x + w - 9 && my >= top && my < top + 20 && font.width(text) > w - 54)
                g.setTooltipForNextFrame(font, Component.literal(step.title()), mx, my);
        }
        if (pages > 1) {
            String index = (page + 1) + " / " + pages;
            g.drawString(font, index, x + w - 62 - font.width(index), y + h - 19, muted, false);
        }
        widgets(g, mx, my, delta);
    }
}
