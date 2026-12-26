package me.bluefunny.atelier.client.ui;

import java.util.ArrayList;
import java.util.List;

import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;

import me.bluefunny.atelier.protocol.TaskPlan;

/** The task tab stays inside the conversation sidebar; the composer and chat stay live. */
final class TaskScreen {
    private record Row(List<FormattedCharSequence> lines, int offset, boolean selected, boolean done) {
    }

    private final List<Row> rows = new ArrayList<>();
    private TaskPlan plan;
    private long revision;
    private int offset;
    private int limit;
    private int width;

    private static String progress(TaskPlan tasks) {
        return tasks.completed() + " / " + tasks.steps().size();
    }

    static final class Progress extends Button {
        private final TaskPlan tasks;
        static final int HEIGHT = 16;
        private final Font font;

        Progress(Font font, TaskPlan tasks, int x, int y, int width, Runnable open) {
            super(x, y, width, HEIGHT, Component.translatable("atelier.task.title"), b -> open.run(),
                    DEFAULT_NARRATION);
            this.tasks = tasks;
            this.font = font;
        }

        @Override
        protected void extractContents(GuiGraphicsExtractor g, int mx, int my, float delta) {
            if (tasks.steps().isEmpty()) {
                return;
            }

            int x = getX();
            int y = getY();
            int right = x + getWidth();
            int color = Panel.alpha(isHoveredOrFocused() ? Panel.INK : Panel.MUTED, alpha);
            int accent = Panel.alpha(tasks.paused() ? Panel.WARN : Panel.AQUA, alpha);
            String count = progress(tasks);
            String stage = tasks.paused()
                    ? Component.translatable("atelier.task.paused").getString()
                    : tasks.steps().stream().filter(step -> step.id().equals(tasks.active()))
                            .findFirst().map(TaskPlan.Step::title).orElse(getMessage().getString());
            if (isHoveredOrFocused()) {
                Panel.surface(g, x, y, getWidth(), HEIGHT, Panel.alpha(Panel.FLOATING, alpha));
            }

            g.fill(x, y + 15, right, y + 16, Panel.alpha(Panel.DIVIDER, alpha));
            g.fill(x, y + 15, x + getWidth() * tasks.completed() / tasks.steps().size(), y + 16, accent);
            g.text(font, count, x + 3, y + 3, accent, false);
            int start = x + font.width(count) + 12;
            g.text(font, Panel.fit(font, stage, right - start - 19), start, y + 3, color, false);
            Panel.Icon.NEXT.draw(g, right - 8, y + 7, color);
        }
    }

    void scroll(double amount) {
        offset = Math.clamp(offset - (int) Math.signum(amount) * 22, 0, limit);
    }

    void layout(Font font, TaskPlan tasks, int w, int height) {
        boolean changed = plan != tasks || revision != tasks.revision();
        if (changed || width != w) {
            plan = tasks;
            revision = tasks.revision();
            width = w;
            rows.clear();
            int top = 0;

            for (var step : tasks.steps()) {
                var lines = font.split(Component.literal(step.title()), Math.max(24, w - 26));
                boolean selected = step.id().equals(tasks.active());
                rows.add(new Row(lines, top, selected, step.done()));
                top += Panel.STEP + Math.max(0, lines.size() - 1) * 11;
            }
        }

        int end = rows.isEmpty() ? 0 : rows.getLast().offset() + rows.getLast().lines().size() * 11 + 7;
        limit = Math.max(0, end - height);
        if (changed) {
            offset = rows.stream().filter(Row::selected).findFirst().map(row -> row.offset() - height / 3).orElse(0);
        }

        offset = Math.clamp(offset, 0, limit);
    }

    void draw(GuiGraphicsExtractor g, Font font, int x, int y, int h, float opacity) {
        int muted = Panel.alpha(Panel.MUTED, opacity);
        int aqua = Panel.alpha(Panel.ON_SELECTED, opacity);
        g.enableScissor(x, y, x + width + 3, y + h);
        if (rows.isEmpty()) {
            g.textWithWordWrap(font, Component.translatable("atelier.task.empty"), x + 5, y + 5, width - 10, muted);
        }

        for (int index = 0; index < rows.size(); index++) {
            var row = rows.get(index);
            int top = y + row.offset() - offset;
            int bottom = top + row.lines().size() * 11 + 7;
            if (top >= y + h) {
                break;
            }
            if (bottom <= y) {
                continue;
            }
            if (row.selected()) {
                Panel.surface(g, x, top, width, bottom - top, Panel.alpha(Panel.SELECTED, opacity));
            }

            if (row.done()) {
                Panel.Icon.CHECK.draw(g, x + 10, top + 9, Panel.alpha(Panel.GREEN, opacity));
            } else if (row.selected()) {
                Panel.Icon.NEXT.draw(g, x + 10, top + 9, aqua);
            } else {
                g.centeredText(font, Integer.toString(index + 1), x + 10, top + 5, muted);
            }

            int lineY = top + 5;
            for (var line : row.lines()) {
                g.text(font, line, x + 20, lineY, row.selected()
                        ? aqua
                        : row.done()
                                ? muted
                                : Panel.alpha(Panel.INK, opacity),
                        false);
                lineY += 11;
            }
        }

        if (limit > 0) {
            int track = Math.max(10, h * h / (h + limit));
            int thumb = y + (h - track) * offset / limit;
            g.fill(x + width + 1, thumb, x + width + 3, thumb + track, muted);
        }

        g.disableScissor();
    }
}
