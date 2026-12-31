package me.bluefunny.atelier.client.ui;

import java.util.ArrayDeque;
import java.util.function.Consumer;

import com.mojang.blaze3d.platform.InputConstants;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.util.StringUtil;

import me.bluefunny.atelier.protocol.Mailbox;

/** Plain player text only. Kept across widget rebuilds, never shared with secrets or world history. */
final class DraftField extends Panel.Field {
    private record Change(String value, int cursor, int selection) {
    }

    static final class History {
        private final ArrayDeque<Change> undo = new ArrayDeque<>();
        private final ArrayDeque<Change> redo = new ArrayDeque<>();
        private String current = "";
        private int cursor;
        private int selection;
        private long limitNoticeUntil;

        void reset(String value) {
            current = value;
            cursor = selection = value.length();
            limitNoticeUntil = 0;
            undo.clear();
            redo.clear();
        }
    }

    private final Font font;
    private final History history;
    private String value = "";
    private Consumer<String> responder;
    private int selection;

    DraftField(Font font, int x, int y, int width, History history, String value) {
        super(font, x, y, width, Panel.CONTROL, Component.translatable("screen.atelier.input"), null, true);
        this.font = font;
        this.history = history;
        load(value);
        if (!history.current.equals(value)) {
            history.reset(value);
        }
        setCursorPosition(history.cursor);
        setHighlightPos(history.selection);
    }

    static String inline(String text) {
        return text.replace('\n', '↵');
    }

    private void load(String text) {
        // Keep model and display indices identical, even when the text contains literal return arrows.
        value = text;
        setMaxLength(Math.max(Mailbox.INPUT_LIMIT, text.length()));
        super.setValue(inline(text));
    }

    @Override
    public String getValue() {
        return value;
    }

    @Override
    public void setHighlightPos(int next) {
        super.setHighlightPos(next);
        selection = Math.clamp(next, 0, super.getValue().length());
    }

    @Override
    public void setValue(String text) {
        load(text);
        history.reset(text);
        changed();
    }

    @Override
    public void setResponder(Consumer<String> change) {
        responder = change;
    }

    boolean hasTextSelection() {
        return getCursorPosition() != selection;
    }

    void rememberSelection() {
        history.cursor = getCursorPosition();
        history.selection = selection;
    }

    private void changed() {
        if (responder != null) {
            responder.accept(value);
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
        String incoming = StringUtil.filterText(text.replace("\r\n", "\n").replace('\r', '\n'), true);
        int cursor = getCursorPosition();
        replace(Math.min(cursor, selection), Math.max(cursor, selection), incoming);
    }

    @Override
    public void deleteCharsToPos(int end) {
        int cursor = getCursorPosition();
        int other = hasTextSelection() ? selection : Math.clamp(end, 0, value.length());
        replace(Math.min(cursor, other), Math.max(cursor, other), "");
    }

    private void replace(int start, int end, String text) {
        if (!text.isEmpty() && text.length() > Mailbox.INPUT_LIMIT - (value.length() - (end - start))) {
            history.limitNoticeUntil = System.nanoTime() + 2_500_000_000L;
            return;
        }
        if (start == end && text.isEmpty()) {
            return;
        }

        var before = capture();
        String beforeDisplay = super.getValue();
        String display = inline(text);
        if (start != end && !hasTextSelection()) {
            setHighlightPos(before.cursor() == start ? end : start);
        }
        super.insertText(display);
        value = before.value() == beforeDisplay && text == display
                ? super.getValue()
                : before.value().substring(0, start) + text + before.value().substring(end);
        history.limitNoticeUntil = 0;
        record(before);
        changed();
    }

    @Override
    public void extractWidgetRenderState(GuiGraphicsExtractor g, int mouseX, int mouseY, float delta) {
        super.extractWidgetRenderState(g, mouseX, mouseY, delta);
        if (history.limitNoticeUntil != 0 && System.nanoTime() < history.limitNoticeUntil) {
            Panel.tooltip(g, font, Component.translatable("atelier.input.limit", Mailbox.INPUT_LIMIT),
                    fieldLeft(), Math.max(0, getY() - 26));
        }
    }

    @Override
    public boolean keyPressed(KeyEvent event) {
        int key = event.key();
        int mods = event.modifiers();
        boolean control = (mods & InputConstants.MOD_CONTROL) != 0 || Minecraft.getInstance().hasControlDown();
        if (!isFocused() || !control) {
            return super.keyPressed(event);
        }
        if ((key == InputConstants.KEY_C || key == InputConstants.KEY_X)
                && (mods & (InputConstants.MOD_ALT | InputConstants.MOD_SHIFT)) == 0 && value.indexOf('\n') >= 0) {
            int cursor = getCursorPosition();
            Minecraft.getInstance().keyboardHandler.setClipboard(
                    value.substring(Math.min(cursor, selection), Math.max(cursor, selection)));
            if (key == InputConstants.KEY_X && hasTextSelection()) {
                insertText("");
            }
            return true;
        }
        if (key != InputConstants.KEY_Z && key != InputConstants.KEY_Y) {
            return super.keyPressed(event);
        }

        boolean redo = key == InputConstants.KEY_Y || (mods & InputConstants.MOD_SHIFT) != 0;
        var from = redo ? history.redo : history.undo;
        if (!from.isEmpty()) {
            (redo ? history.undo : history.redo).addLast(capture());
            var next = from.removeLast();
            history.current = next.value();
            history.limitNoticeUntil = 0;
            load(next.value());
            setCursorPosition(next.cursor());
            setHighlightPos(next.selection());
            changed();
        }

        return true;
    }
}
