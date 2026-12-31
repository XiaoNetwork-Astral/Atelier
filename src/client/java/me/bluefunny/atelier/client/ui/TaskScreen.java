package me.bluefunny.atelier.client.ui;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import com.mojang.blaze3d.platform.InputConstants;

import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;

import me.bluefunny.atelier.client.AtelierSession;
import me.bluefunny.atelier.client.Team;
import me.bluefunny.atelier.protocol.TaskPlan;

/** The task tab stays inside the conversation sidebar; the composer and chat stay live. */
final class TaskScreen {
    static final class Review extends Window {
        private record Choice(Team.Question item, Component label, List<FormattedCharSequence> lines,
                int offset, int height) {
        }

        private final AtelierScreen chat;
        private final AtelierSession source;
        private final Team.Question head;
        private final List<Team.Question> shown;
        private final List<Choice> choices = new ArrayList<>();
        private final Set<Team.Question> selected = new HashSet<>();
        private Panel.Action approveSelected;
        private int offset;
        private int limit;
        private int x;
        private int y;
        private int choicesWidth = -1;
        private int contentHeight;
        private int listHeight;

        Review(AtelierScreen chat, AtelierSession source, Team.Question head, List<Team.Question> shown) {
            super(head.label(), chat);
            this.chat = chat;
            this.source = source;
            this.head = head;
            this.shown = shown;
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

        private boolean current() {
            return source.conversations().active() == source && source.ready()
                    && source.team().question() == head && !head.batchSubmitting() && head.batch().equals(shown);
        }

        @Override
        protected void update() {
            if (!current()) {
                dismiss(false);
            }
        }

        @Override
        protected void init() {
            var area = chat.detailBounds(width, height);
            int w = area.width();
            int h = area.height();
            place(w, h, area.left(), area.top());
            int left = x + Panel.INSET;
            int span = w - 2 * Panel.INSET;
            int buttons = y + h - Panel.CONTROL - Panel.INSET;
            int listTop = y + Panel.HEADER;
            listHeight = Math.max(0, buttons - Panel.GAP - listTop);
            int itemWidth = span - 6;
            if (choicesWidth != itemWidth) {
                choicesWidth = itemWidth;
                choices.clear();
                int top = 0;
                for (var item : shown) {
                    var label = item.itemLabel();
                    var lines = font.split(label, Math.max(1, itemWidth - 34));
                    int height = Math.max(Panel.ITEM, lines.size() * 11 + 8);
                    choices.add(new Choice(item, label, lines, top, height));
                    top += height + Panel.GAP;
                }
                contentHeight = top - Panel.GAP;
            }
            limit = Math.max(0, contentHeight - listHeight);
            offset = Math.clamp(offset, 0, limit);

            int listBottom = listTop + listHeight;
            for (var choice : choices) {
                int top = listTop + choice.offset() - offset;
                int end = top + choice.height();
                if (top >= listBottom) {
                    break;
                }
                if (end > listTop) {
                    int start = Math.max(top, listTop);
                    addRenderableWidget(new Item(choice, left, start, Math.min(end, listBottom) - start, top,
                            itemWidth));
                }
            }

            var cancel = Component.translatable("gui.cancel");
            int cancelWidth = Math.min(span / 3, font.width(cancel) + 16);
            int selectionWidth = (span - cancelWidth - 2 * Panel.GAP) / 2;
            approveSelected = addRenderableWidget(Panel.button(left, buttons, selectionWidth,
                    Component.translatable("atelier.decision.approve_selected"), () -> approve(false)).primary());
            approveSelected.active = !selected.isEmpty();
            int all = left + selectionWidth + Panel.GAP;
            addRenderableWidget(Panel.button(all, buttons, span - selectionWidth - cancelWidth - 2 * Panel.GAP,
                    Component.translatable("atelier.decision.approve_all"), () -> approve(true)));
            addRenderableWidget(Panel.button(left + span - cancelWidth, buttons, cancelWidth, cancel, this::onClose));
        }

        private void toggle(Team.Question item) {
            if (!current() || minecraft.gui.screen() != this) {
                return;
            }
            if (!selected.add(item)) {
                selected.remove(item);
            }
            approveSelected.active = !selected.isEmpty();
        }

        private void approve(boolean all) {
            if (minecraft.gui.screen() == this && current()
                    && head.answerBatch(shown, all ? shown : selected, true)) {
                dismiss(false);
            }
        }

        private void move(int amount) {
            int next = Math.clamp(offset + amount, 0, limit);
            if (offset != next) {
                offset = next;
                rebuildWidgets();
            }
        }

        @Override
        protected boolean scroll(double mx, double my, double dx, double dy) {
            int listTop = y + Panel.HEADER;
            if (my < listTop || my >= listTop + listHeight) {
                return false;
            }
            move(-(int) Math.signum(dy) * Panel.STEP);
            return true;
        }

        @Override
        public boolean keyPressed(KeyEvent event) {
            int key = event.key();
            if (!guiding() && (key == InputConstants.KEY_PAGEUP || key == InputConstants.KEY_PAGEDOWN)) {
                move((key == InputConstants.KEY_PAGEUP ? -1 : 1) * listHeight);
                return true;
            }
            return super.keyPressed(event);
        }

        @Override
        protected void paint(GuiGraphicsExtractor g, int mx, int my, float delta) {
            var area = frameBounds();
            frame(g, x, y, area.width(), area.height(), opacity);
            var title = Panel.fit(font, getTitle().getString(), area.width() - 2 * Panel.INSET);
            g.text(font, title, x + Panel.INSET, y + 9, Panel.alpha(Panel.INK, opacity), false);
            if (limit > 0 && listHeight > 0) {
                int thumb = Math.min(listHeight, Math.max(9, listHeight * listHeight / contentHeight));
                int top = y + Panel.HEADER + (listHeight - thumb) * offset / limit;
                int right = area.right() - Panel.INSET;
                g.fill(right - 2, top, right, top + thumb, Panel.alpha(Panel.MUTED, opacity));
            }
            widgets(g, mx, my, delta);
        }

        private final class Item extends Button {
            private final Choice choice;
            private final int clip;

            Item(Choice choice, int left, int start, int height, int top, int width) {
                super(left, start, width, height, choice.label(), b -> toggle(choice.item()), DEFAULT_NARRATION);
                this.choice = choice;
                clip = start - top;
            }

            @Override
            protected void extractContents(GuiGraphicsExtractor g, int mx, int my, float delta) {
                boolean checked = selected.contains(choice.item());
                int left = getX();
                int top = getY() - clip;
                int ink = Panel.alpha(checked ? Panel.ON_SELECTED : Panel.INK, alpha);
                int surface = isHoveredOrFocused() ? Panel.FLOATING : Panel.SURFACE;
                g.enableScissor(left, getY(), left + getWidth(), getY() + getHeight());
                Panel.Shape.PANE.fill(g, left, top, getWidth(), choice.height(),
                        Panel.alpha(checked ? Panel.SELECTED : surface, alpha));
                int mark = Math.clamp(top + 8, getY() + 1, Math.max(getY() + 1, getY() + getHeight() - 11));
                g.outline(left + 9, mark, 10, 10, Panel.alpha(checked ? Panel.ON_SELECTED : Panel.MUTED, alpha));
                if (checked) {
                    Panel.Icon.CHECK.draw(g, left + 14, mark + 5, ink);
                }
                int lineY = top + 5;
                for (var line : choice.lines()) {
                    g.text(font, line, left + 25, lineY, ink, false);
                    lineY += 11;
                }
                g.disableScissor();
            }
        }
    }

    private record Row(List<FormattedCharSequence> lines, int offset, boolean selected, boolean done) {
    }

    private final List<Row> rows = new ArrayList<>();
    private TaskPlan plan;
    private long revision;
    private int offset;
    private int limit;
    private int width;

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
            var steps = tasks.steps();
            if (steps.isEmpty()) {
                return;
            }

            int x = getX();
            int y = getY();
            int right = x + getWidth();
            int color = Panel.alpha(isHoveredOrFocused() ? Panel.INK : Panel.MUTED, alpha);
            boolean paused = tasks.paused();
            int accent = Panel.alpha(paused ? Panel.WARN : Panel.AQUA, alpha);
            int completed = tasks.completed();
            String count = completed + " / " + steps.size();
            String stage;
            if (paused) {
                stage = Component.translatable("atelier.task.paused").getString();
            } else {
                String active = tasks.active();
                stage = steps.stream().filter(step -> step.id().equals(active))
                        .findFirst().map(TaskPlan.Step::title).orElseGet(() -> getMessage().getString());
            }
            if (isHoveredOrFocused()) {
                Panel.surface(g, x, y, getWidth(), HEIGHT, Panel.alpha(Panel.FLOATING, alpha));
            }

            g.fill(x, y + 15, right, y + 16, Panel.alpha(Panel.DIVIDER, alpha));
            g.fill(x, y + 15, x + getWidth() * completed / steps.size(), y + 16, accent);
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
        long currentRevision = tasks.revision();
        boolean changed = plan != tasks || revision != currentRevision;
        if (changed || width != w) {
            plan = tasks;
            revision = currentRevision;
            width = w;
            rows.clear();
            int top = 0;
            String active = tasks.active();

            for (var step : tasks.steps()) {
                var lines = font.split(Component.literal(step.title()), Math.max(24, w - 26));
                boolean selected = step.id().equals(active);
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
