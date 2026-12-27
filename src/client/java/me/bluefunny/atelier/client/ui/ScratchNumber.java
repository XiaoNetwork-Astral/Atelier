package me.bluefunny.atelier.client.ui;

import java.util.function.LongConsumer;

import com.mojang.blaze3d.platform.InputConstants;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.network.chat.Component;

/** Edit the local draft. Only the settings window's Apply action submits the new limits. */
final class ScratchNumber extends Window {
    private final Window owner;
    private final boolean optional;
    private final long max;
    private final LongConsumer save;
    private int x;
    private int y;
    private int w;
    private String text;

    ScratchNumber(Window owner, Component title, long value, boolean optional, long max, LongConsumer save) {
        super(title, owner);
        this.owner = owner;
        this.optional = optional;
        this.max = max;
        this.save = save;
        text = Long.toString(value);
    }

    @Override
    protected void positioned(int left, int top) {
        x = left;
        y = top;
    }

    @Override
    protected void init() {
        w = Math.min(248, width - 16);
        var anchor = owner.dialogBounds(this, w, 86);
        place(w, 86, anchor.left(), anchor.top());
        addRenderableWidget(Panel.icon(x + w - Panel.ICON_END, y + Panel.HEADER_Y, "gui.close", Panel.Icon.CLOSE,
                this::onClose));
        var field = addRenderableWidget(new Panel.Field(font, x + 10, y + 30, w - 20, Panel.CONTROL, title));
        field.setMaxLength(64);
        field.setValue(text);
        field.setHighlightPos(0);
        setInitialFocus(field);
        int end = x + w - Panel.INSET;
        if (optional) {
            addRenderableWidget(Panel.button(x + 10, y + 58, 68, Component.translatable("atelier.scratch.unlimited"),
                    () -> apply(0)).quiet());
        }

        addRenderableWidget(
                Panel.button(end - 116, y + 58, 56, Component.translatable("gui.cancel"), this::onClose).quiet());
        var done = addRenderableWidget(Panel.button(end - 56, y + 58, 56, Component.translatable("gui.done"),
                () -> apply(parse(text))).primary());
        field.setResponder(value -> {
            text = value;
            done.active = parse(value) >= (optional ? 0 : 1);
        });
        done.active = parse(text) >= (optional ? 0 : 1);
    }

    private long parse(String value) {
        try {
            long number = Long.parseLong(value);
            return number <= max ? number : -1;
        } catch (NumberFormatException invalid) {
            return -1;
        }
    }

    private void apply(long value) {
        if (value >= (optional ? 0 : 1)) {
            save.accept(value);
            onClose();
        }
    }

    @Override
    public boolean keyPressed(KeyEvent event) {
        int key = event.key();
        if (getFocused() instanceof Panel.Field
                && (key == InputConstants.KEY_RETURN || key == InputConstants.KEY_NUMPADENTER)) {
            apply(parse(text));
            return true;
        }

        return super.keyPressed(event);
    }

    @Override
    protected void paint(GuiGraphicsExtractor g, int mx, int my, float delta) {
        frame(g, x, y, w, 86, opacity);
        g.text(font, title, x + 10, y + 11, tint(Panel.AQUA), false);
        widgets(g, mx, my, delta);
    }
}
