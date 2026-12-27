package me.bluefunny.atelier.client.ui;

import java.util.ArrayDeque;

import com.mojang.blaze3d.platform.InputConstants;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.network.chat.Component;

/** Plain player text only. Kept across widget rebuilds, never shared with secrets or world history. */
final class DraftField extends Panel.Field {
    private record Change(String value, int cursor, int selection) {
    }

    static final class History {
        private final ArrayDeque<Change> undo = new ArrayDeque<>();
        private final ArrayDeque<Change> redo = new ArrayDeque<>();
        private String current = "";

        void reset(String value) {
            current = value;
            undo.clear();
            redo.clear();
        }
    }

    private final History history;
    private int selection;

    DraftField(Font font, int x, int y, int width, History history, String value) {
        super(font, x, y, width, Panel.CONTROL, Component.translatable("screen.atelier.input"), null, true);
        this.history = history;
        setMaxLength(8192);
        super.setValue(value);
        if (!history.current.equals(getValue())) {
            history.reset(getValue());
        }
    }

    @Override
    public void setHighlightPos(int next) {
        super.setHighlightPos(next);
        selection = Math.clamp(next, 0, getValue().length());
    }

    @Override
    public void setValue(String value) {
        super.setValue(value);
        if (history != null) {
            history.reset(getValue());
        }
    }

    void restoreSelection(DraftField previous) {
        if (history == previous.history && getValue().equals(previous.getValue())) {
            setCursorPosition(previous.getCursorPosition());
            setHighlightPos(previous.selection);
        }
    }

    private Change capture() {
        return new Change(getValue(), getCursorPosition(), selection);
    }

    private void record(Change before) {
        if (before.value().equals(getValue()) || history.current.equals(getValue())) {
            return;
        }
        if (history.undo.size() == 64) {
            history.undo.removeFirst();
        }

        history.undo.addLast(before);
        history.redo.clear();
        history.current = getValue();
    }

    @Override
    public void insertText(String text) {
        var before = capture();
        super.insertText(text);
        record(before);
    }

    @Override
    public void deleteCharsToPos(int end) {
        var before = capture();
        super.deleteCharsToPos(end);
        record(before);
    }

    @Override
    public boolean keyPressed(KeyEvent event) {
        int key = event.key();
        int mods = event.modifiers();
        if ((key != InputConstants.KEY_Z && key != InputConstants.KEY_Y) ||
                ((mods & InputConstants.MOD_CONTROL) == 0 && !Minecraft.getInstance().hasControlDown())
                || !isFocused()) {
            return super.keyPressed(event);
        }

        boolean redo = key == InputConstants.KEY_Y || (mods & InputConstants.MOD_SHIFT) != 0;
        var from = redo ? history.redo : history.undo;
        if (!from.isEmpty()) {
            (redo ? history.undo : history.redo).addLast(capture());
            var next = from.removeLast();
            history.current = next.value();
            super.setValue(next.value());
            setCursorPosition(next.cursor());
            setHighlightPos(next.selection());
        }

        return true;
    }
}
