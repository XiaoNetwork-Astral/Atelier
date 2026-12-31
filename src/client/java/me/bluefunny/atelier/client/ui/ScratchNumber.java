package me.bluefunny.atelier.client.ui;

import java.util.function.BooleanSupplier;
import java.util.function.LongConsumer;
import java.util.function.Supplier;

import com.mojang.blaze3d.platform.InputConstants;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.network.chat.Component;

final class ScratchNumber extends Window {
    private static final int HEIGHT = 99;

    private final Window owner;
    private final long min;
    private final long max;
    private final int step;
    private final BooleanSupplier allowed;
    private final Supplier<Component> blocked;
    private final LongConsumer save;
    private Panel.Action done;
    private int x;
    private int y;
    private int w;
    private String text;
    private long value;
    private Component hint = Component.empty();

    ScratchNumber(Window owner, Component title, Long value, long min, long max, int step, BooleanSupplier allowed,
            Supplier<Component> blocked, LongConsumer save) {
        super(title, owner);
        this.owner = owner;
        this.min = min;
        this.max = max;
        this.step = step;
        this.allowed = allowed;
        this.blocked = blocked;
        this.save = save;
        input(value == null ? "" : value.toString());
    }

    @Override
    protected void positioned(int left, int top) {
        x = left;
        y = top;
    }

    @Override
    protected void init() {
        w = Math.min(248, width - 16);
        var anchor = owner.dialogBounds(this, w, HEIGHT);
        place(w, HEIGHT, anchor.left(), anchor.top());
        addRenderableWidget(Panel.icon(x + w - Panel.ICON_END, y + Panel.HEADER_Y, "gui.close", Panel.Icon.CLOSE,
                this::onClose));
        var field = addRenderableWidget(new Panel.Field(font, x + 10, y + 30, w - 20, Panel.CONTROL, title));
        field.setMaxLength(64);
        field.setValue(text);
        field.setHighlightPos(0);
        setInitialFocus(field);
        int end = x + w - Panel.INSET;
        int gap = Panel.GAP;
        int size = Math.min(56, (w - Panel.INSET - 10 - gap) / 2);
        addRenderableWidget(Panel.button(end - 2 * size - gap, y + 72, size, Component.translatable("gui.cancel"),
                this::onClose).quiet());
        done = addRenderableWidget(Panel.button(end - size, y + 72, size, Component.translatable("gui.done"),
                this::apply).primary());
        field.setResponder(next -> {
            input(next);
            refreshDone();
        });
        refreshDone();
    }

    private void input(String next) {
        text = next;
        long entered;
        try {
            entered = Long.parseLong(next);
        } catch (NumberFormatException invalid) {
            entered = -1;
        }

        if (entered < min || entered > max) {
            value = -1;
            hint = Component.translatable("atelier.settings.number_range", Long.toString(min), Long.toString(max));
            return;
        }

        // Round halfway up and keep a positive request limit even below half of the first step.
        value = step == 1
                ? entered
                : Math.max(1, entered / step + (entered % step * 2 >= step ? 1 : 0)) * step;
        hint = value == entered
                ? Component.empty()
                : Component.translatable("atelier.scratch.requests_actual", Long.toString(value));
    }

    private void refreshDone() {
        done.active = allowed.getAsBoolean() && value >= min && blocked.get() == null;
    }

    private void apply() {
        refreshDone();
        if (done.active) {
            save.accept(value);
            onClose();
        }
    }

    @Override
    public boolean keyPressed(KeyEvent event) {
        int key = event.key();
        if (getFocused() instanceof Panel.Field
                && (key == InputConstants.KEY_RETURN || key == InputConstants.KEY_NUMPADENTER)) {
            apply();
            return true;
        }

        return super.keyPressed(event);
    }

    @Override
    protected void update() {
        if (!allowed.getAsBoolean()) {
            dismiss(false);
        } else {
            refreshDone();
        }
    }

    Component feedback() {
        var blocker = allowed.getAsBoolean() ? blocked.get() : null;
        return blocker == null ? hint : blocker;
    }

    @Override
    protected void paint(GuiGraphicsExtractor g, int mx, int my, float delta) {
        if (!allowed.getAsBoolean()) {
            return;
        }
        frame(g, x, y, w, HEIGHT, opacity);
        String caption = Panel.fit(font, title.getString(), w - 42);
        g.text(font, caption, x + 10, y + 11, tint(Panel.AQUA), false);
        var feedback = feedback();
        String fullHint = feedback.getString();
        int ink = tint(feedback == hint ? Panel.MUTED : Panel.WARN);
        boolean clipped = false;
        if (fullHint.indexOf('\n') < 0 && font.width(fullHint) <= w - 20) {
            g.text(font, fullHint, x + 10, y + 54, ink, false);
        } else {
            var lines = font.split(feedback, w - 20);
            for (int i = 0; i < Math.min(lines.size(), 2); i++) {
                g.text(font, lines.get(i), x + 10, y + 54 + i * 9, ink, false);
            }
            clipped = lines.size() > 2;
        }
        widgets(g, mx, my, delta);
        if (clipped && mx >= x + 10 && mx <= x + w - 10 && my >= y + 54 && my < y + 72) {
            Panel.tooltip(g, font, feedback, mx, my);
        }
    }
}
