package dev.axiomatelier.client.ui;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.lwjgl.glfw.GLFW;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.locale.Language;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.FormattedText;
import net.minecraft.util.FormattedCharSequence;

import dev.axiomatelier.client.Anchors;

public final class AtelierScreen extends Screen {
    public record Line(String author, String text, String status) {
    }

    public interface Session {
        List<Line> lines();

        String status();

        String draft();

        void draft(String text);

        void send(String text);

        void interrupt();

        void history(boolean redo);

        void connections();
    }

    private final Session session;
    private final Anchors anchors;
    private EditBox input;
    private int left;
    private int top;
    private int panelWidth;
    private int panelHeight;
    private int historyTop;
    private int scroll;
    private int maxScroll;
    private boolean showingAnchors;
    private int anchorScroll;
    private List<Integer> anchorRows = List.of();
    private List<Line> cachedLines;
    private int cachedWrapWidth = -1;
    private List<FormattedCharSequence> wrappedRows = List.of();
    private Map<Line, List<FormattedCharSequence>> wrappedByLine = Map.of();

    public AtelierScreen(Session session, Anchors anchors) {
        super(Component.translatable("screen.axiom_atelier.title"));
        this.session = session;
        this.anchors = anchors;
    }

    @Override
    protected void init() {
        cachedLines = null;
        cachedWrapWidth = -1;
        wrappedByLine = Map.of();
        panelWidth = Math.min(400, Math.max(1, width - 16));
        panelHeight = Math.min(360, Math.max(1, height - 16));
        left = 8;
        top = Math.max(0, (height - panelHeight) / 2);
        historyTop = top + 41;
        int footer = top + panelHeight - 28;
        int buttonWidth = Math.max(1, Math.min(68, (panelWidth - 28) / 3));
        input = new EditBox(font, left + 10, footer - 26, Math.max(1, panelWidth - 20), 20,
                Component.translatable("screen.axiom_atelier.input"));
        input.setMaxLength(8192);
        input.setValue(session.draft() == null ? "" : session.draft());
        input.setResponder(session::draft);
        input.setHint(Component.translatable("screen.axiom_atelier.input_hint"));
        addRenderableWidget(input);
        addRenderableWidget(Button.builder(Component.translatable("screen.axiom_atelier.send"), button -> send())
                .bounds(left + 10, footer, buttonWidth, 20).build());
        addRenderableWidget(Button.builder(Component.translatable("screen.axiom_atelier.connections"), button -> {
            session.draft(input.getValue());
            session.connections();
        }).bounds(left + 14 + buttonWidth, footer, buttonWidth, 20).build());
        addRenderableWidget(Button.builder(Component.translatable("screen.axiom_atelier.close"), button -> onClose())
                .bounds(left + panelWidth - buttonWidth - 10, footer, buttonWidth, 20).build());
        setInitialFocus(input);
    }

    @Override
    public void renderBackground(GuiGraphics graphics, int mouseX, int mouseY, float delta) {
    }

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float delta) {
        int right = left + panelWidth;
        int bottom = top + panelHeight;
        graphics.fill(left, top, right, bottom, 0xdd101d27);
        graphics.fill(left, top, left + 2, bottom, 0xff83cbe2);
        graphics.fill(left + 2, top, right, top + 1, 0xff84c2d3);
        graphics.drawString(font, title, left + 12, top + 9, 0xffeef8fb, false);
        int statusWidth = Math.max(1, panelWidth - 24);
        var status = font.splitIgnoringLanguage(Component.literal(session.status()), statusWidth);
        int statusRows = Math.min(2, status.size());
        boolean statusOverflow = status.size() > statusRows;
        var language = Language.getInstance();
        historyTop = top + 41 + (statusRows > 1 ? 11 : 0);
        graphics.enableScissor(left + 10, top + 20, right - 10, historyTop - 7);
        for (int row = 0; row < statusRows; row++) {
            var line = status.get(row);
            if (statusOverflow && row == statusRows - 1) {
                var ellipsis = CommonComponents.ELLIPSIS;
                line = FormattedText.composite(
                        font.substrByWidth(line, Math.max(0, statusWidth - font.width(ellipsis))), ellipsis);
            }
            graphics.drawString(font, language.getVisualOrder(line), left + 12, top + 22 + row * 11, 0xff9dc4d0, false);
        }
        graphics.disableScissor();
        if (statusOverflow && mouseX >= left + 10 && mouseX < right - 10
                && mouseY >= top + 20 && mouseY < historyTop - 7) {
            graphics.setTooltipForNextFrame(font, language.getVisualOrder(status), mouseX, mouseY);
        }
        graphics.fill(left + 10, historyTop - 6, right - 10, historyTop - 5, 0x668ac3d3);
        int historyBottom = bottom - 79;
        List<Line> currentLines = session.lines();
        int wrapWidth = Math.max(1, panelWidth - 26);
        if (currentLines != cachedLines || wrapWidth != cachedWrapWidth) {
            rebuildRows(currentLines, wrapWidth);
        }
        int visibleRows = Math.max(0, (historyBottom - historyTop) / 11);
        maxScroll = Math.max(0, wrappedRows.size() - visibleRows);
        scroll = Math.min(scroll, maxScroll);
        int start = Math.max(0, wrappedRows.size() - visibleRows - scroll);
        graphics.enableScissor(left + 8, historyTop, right - 8, Math.max(historyTop, historyBottom));
        if (showingAnchors) {
            var points = anchors.all();
            List<FormattedCharSequence> labels = new ArrayList<>();
            List<Integer> rowIndices = new ArrayList<>();
            for (int index = 0; index < points.size(); index++) {
                var box = points.get(index);
                String label = (index + 1) + ": " + position(box.min());
                if (!box.min().equals(box.max())) {
                    label += " - " + position(box.max());
                }
                var rows = font.split(Component.literal(label), wrapWidth);
                labels.addAll(rows);
                for (int row = 0; row < rows.size(); row++) {
                    rowIndices.add(index);
                }
            }
            anchorRows = List.copyOf(rowIndices);
            anchorScroll = Math.max(0, Math.min(anchorScroll, Math.max(0, labels.size() - visibleRows)));
            for (int row = anchorScroll; row < Math.min(labels.size(), anchorScroll + visibleRows); row++) {
                graphics.drawString(font, labels.get(row), left + 13, historyTop + (row - anchorScroll) * 11,
                        0xffe4edf0, false);
            }
        } else {
            for (int index = start; index < Math.min(wrappedRows.size(), start + visibleRows); index++) {
                graphics.drawString(font, wrappedRows.get(index), left + 13, historyTop + (index - start) * 11,
                        0xffe4edf0, false);
            }
        }
        graphics.disableScissor();
        graphics.fill(left + 2, historyBottom, right, bottom - 55, 0xff101d27);
        String help = Component.translatable(showingAnchors
                ? "screen.axiom_atelier.anchor_back"
                : "screen.axiom_atelier.anchor_list", anchors.all().size(),
                Component.keybind("key.axiom_atelier.select")).getString();
        graphics.drawString(font, trim(help, panelWidth - 20), left + 10, bottom - 75, 0xffa7c0c9, false);
        graphics.drawString(font, trim(Component.translatable("screen.axiom_atelier.actions_help").getString(),
                panelWidth - 20), left + 10, bottom - 64, 0xffa7c0c9, false);
        super.render(graphics, mouseX, mouseY, delta);
    }

    private static String position(net.minecraft.core.BlockPos pos) {
        return pos.getX() + ", " + pos.getY() + ", " + pos.getZ();
    }

    private void rebuildRows(List<Line> lines, int wrapWidth) {
        List<Line> previousLines = cachedLines;
        int previousRowCount = wrappedRows.size();
        boolean sameWidth = wrapWidth == cachedWrapWidth;
        List<FormattedCharSequence> rows = new ArrayList<>();
        Map<Line, List<FormattedCharSequence>> previous = sameWidth ? wrappedByLine : Map.of();
        Map<Line, List<FormattedCharSequence>> current = new HashMap<>();
        for (Line line : lines) {
            List<FormattedCharSequence> lineRows = previous.get(line);
            if (lineRows == null) {
                lineRows = wrapLine(line, wrapWidth);
            }
            current.put(line, lineRows);
            rows.addAll(lineRows);
            rows.add(FormattedCharSequence.EMPTY);
        }
        cachedLines = lines;
        cachedWrapWidth = wrapWidth;
        wrappedRows = List.copyOf(rows);
        wrappedByLine = Map.copyOf(current);
        if (sameWidth && scroll > 0 && isPrefix(previousLines, lines)) {
            scroll += wrappedRows.size() - previousRowCount;
        }
    }

    private static boolean isPrefix(List<Line> prefix, List<Line> values) {
        if (prefix == null || prefix.size() > values.size()) {
            return false;
        }
        for (int index = 0; index < prefix.size(); index++) {
            if (!prefix.get(index).equals(values.get(index))) {
                return false;
            }
        }
        return true;
    }

    private List<FormattedCharSequence> wrapLine(Line line, int wrapWidth) {
        List<FormattedCharSequence> rows = new ArrayList<>();
        String name = line.author() == null ? "" : line.author();
        String state = line.status() == null || line.status().isBlank() ? "" : " · " + line.status();
        rows.addAll(font.split(Component.literal(name + state), wrapWidth));
        rows.addAll(font.split(Component.literal(line.text() == null ? "" : line.text()), wrapWidth));
        return List.copyOf(rows);
    }

    private String trim(String text, int width) {
        return font.plainSubstrByWidth(text == null ? "" : text, Math.max(0, width));
    }

    private void send() {
        String text = input.getValue();
        if (!text.isBlank()) {
            session.send(text);
            input.setValue("");
            scroll = 0;
        }
        setFocused(input);
    }

    @Override
    public boolean keyPressed(int key, int scanCode, int modifiers) {
        if (key == GLFW.GLFW_KEY_ESCAPE) {
            session.draft(input.getValue());
            session.interrupt();
            return true;
        }
        if (getFocused() == input && input.getValue().isEmpty()
                && Screen.hasControlDown() && !Screen.hasAltDown() && !Screen.hasShiftDown()
                && (key == GLFW.GLFW_KEY_Z || key == GLFW.GLFW_KEY_Y)) {
            session.history(key == GLFW.GLFW_KEY_Y);
            return true;
        }
        if (key == GLFW.GLFW_KEY_ENTER || key == GLFW.GLFW_KEY_KP_ENTER) {
            send();
            return true;
        }
        return super.keyPressed(key, scanCode, modifiers);
    }

    @Override
    public boolean mouseClicked(double x, double y, int button) {
        int bottom = top + panelHeight;
        if (button == 0 && x >= left + 10 && x < left + panelWidth - 10
                && y >= bottom - 76 && y < bottom - 64) {
            showingAnchors = !showingAnchors;
            return true;
        }
        if (button == 0 && showingAnchors && x >= left + 8 && x < left + panelWidth - 8
                && y >= historyTop && y < bottom - 79) {
            int row = anchorScroll + (int) ((y - historyTop) / 11);
            if (row < anchorRows.size()) {
                int index = anchorRows.get(row);
                input.insertText(
                        Component.translatable("screen.axiom_atelier.anchor_reference", index + 1).getString());
                showingAnchors = false;
                setFocused(input);
            }
            return true;
        }
        return super.mouseClicked(x, y, button);
    }

    @Override
    public boolean mouseScrolled(double x, double y, double horizontal, double vertical) {
        if (x >= left && x < left + panelWidth && y >= historyTop - 1 && y < top + panelHeight - 79) {
            if (showingAnchors) {
                anchorScroll = Math.max(0, anchorScroll - (int) Math.signum(vertical) * 3);
            } else {
                scroll = Math.max(0, Math.min(maxScroll, scroll + (int) Math.signum(vertical) * 3));
            }
            return true;
        }
        return super.mouseScrolled(x, y, horizontal, vertical);
    }

    @Override
    public void removed() {
        if (input != null) {
            session.draft(input.getValue());
        }
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }
}
