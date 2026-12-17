package me.bluefunny.atelier.client.ui;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.lwjgl.glfw.GLFW;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;

import me.bluefunny.atelier.client.Anchors;
import me.bluefunny.atelier.client.AtelierSession;

public final class AtelierScreen extends Window {
    public record Line(String author, String text, String status) {
    }

    private final AtelierSession session;
    private final Anchors anchors;
    private final Workspace state;
    private EditBox input;
    private int left, top, panelWidth, panelHeight;
    private int scroll, maxScroll;
    private boolean ready;
    private int designControls;
    private int controls() {
        var plan = session.design();
        return (plan.ready() ? 1 : 0) | (plan.hasDraft() ? 2 : 0) | (plan.direct() ? 4 : 0) | (plan.locked() ? 8 : 0)
                | (session.stoppable() ? 16 : 0);
    }
    private long blurred, resumed;
    private float fromOpacity;

    void resume() {
        resumeWindow();
        resumed = System.nanoTime();
        fromOpacity = passiveOpacity(resumed);
    }
    private float passiveOpacity(long now) {
        float t = Math.clamp((now - blurred) / 260_000_000f, 0f, 1f);
        return 1f - .55f * t * (2 - t);
    }
    private List<Line> cachedLines;
    private int cachedWrapWidth = -1;
    private List<FormattedCharSequence> wrappedRows = List.of();
    private Map<Line, List<FormattedCharSequence>> wrappedByLine = Map.of();

    public AtelierScreen(AtelierSession session, Anchors anchors) {
        super(Component.translatable("screen.atelier.title"), null);
        this.session = session;
        this.anchors = anchors;
        this.state = session.workspace();
    }

    private void layout(int width, int height) {
        panelWidth = Math.min(352, Math.max(1, width - 16));
        panelHeight = Math.min(276, Math.max(1, height - 16));
        left = Math.clamp(state.left, 4, Math.max(4, width - panelWidth - 4));
        top = Math.clamp(state.top < 0 ? (height - panelHeight) / 2 : state.top, 4,
                Math.max(4, height - panelHeight - 4));
    }

    @Override
    protected void init() {
        layout(width, height);
        state.passive(null);
        place(panelWidth, panelHeight, left, top);
        ready = session.ready();
        designControls = controls();
        int right = left + panelWidth, bottom = top + panelHeight;
        addRenderableWidget(Panel.icon(right - 26, top + 4, "screen.atelier.close", Panel.Icon.CLOSE, super::onClose));
        addRenderableWidget(
                Panel.icon(right - 49, top + 4, "screen.atelier.connections", Panel.Icon.GEAR,
                        () -> open(new ConnectionScreen(this, session))));
        input = null;
        if (!ready) {
            addRenderableWidget(Panel.button(left + (panelWidth - 142) / 2, top + panelHeight / 2 + 12, 142,
                    Component.translatable("atelier.setup"), () -> open(new ConnectionScreen(this, session)))
                    .selected(true));
            return;
        }
        var plan = session.design();
        int line = bottom - 60;
        if (plan.hasDraft()) {
            addRenderableWidget(
                    Panel.button(left + 10, line, 78, Component.translatable("atelier.design.discard"), () -> {
                        plan.discard();
                        rebuildWidgets();
                    })).active = !plan.locked();
        }
        if (plan.ready()) {
            addRenderableWidget(Panel
                    .button(left + 94, line, panelWidth - 104,
                            Component.translatable("atelier.design.build", plan.size()), plan::approve)
                    .selected(true)).active = !plan.locked();
        }
        var modes = List.<Component>of(Component.translatable("atelier.design.mode"),
                Component.translatable("atelier.design.direct"));
        int modeWidth = Math.min(110, Math.max(font.width(modes.getFirst()), font.width(modes.getLast())) + 32);
        addRenderableWidget(Panel
                .action(modes.get(plan.direct() ? 1 : 0), source -> choices(source, modes, plan.direct() ? 1 : 0, i -> {
                    if (plan.direct() != (i == 1) && !session.stoppable())
                        plan.toggle();
                })).aligned().dropdown().bounds(left + 9, bottom - 35, modeWidth, 25)).active = !session.stoppable()
                        && !plan.hasDraft();
        input = addRenderableWidget(
                new Panel.Field(font, left + modeWidth + 14, bottom - 35, panelWidth - modeWidth - 50, 25,
                        Component.translatable("screen.atelier.input")));
        input.setMaxLength(8192);
        input.setValue(session.draft());
        input.setResponder(session::draft);
        input.setHint(Component.translatable(plan.ready() ? "atelier.design.revise" : "screen.atelier.input_hint"));
        if (session.stoppable()) {
            addRenderableWidget(Panel.icon(right - 31, bottom - 33, "atelier.stop", Panel.Icon.STOP, () -> {
                if (session.stoppable())
                    session.interrupt();
            }));
        } else {
            addRenderableWidget(Panel.icon(right - 31, bottom - 33, "screen.atelier.send", Panel.Icon.SEND,
                    this::send).selected(true));
        }
        setInitialFocus(input);
    }

    @Override
    protected void update() {
        if (ready != session.ready()) {
            refreshContent();
            rebuildWidgets();
        }
        if (ready && designControls != controls())
            rebuildWidgets();
        if (minecraft.screen == this && ready && !state.flag("tour") && find(GuideScreen.class) == null)
            open(GuideScreen.chat(this, session));
    }

    void insert(String label) {
        if (input != null) {
            input.insertText(label);
            setFocused(input);
        }
    }

    private void send() {
        if (input != null && session.send(input.getValue())) {
            input.setValue("");
            scroll = 0;
            setFocused(input);
        }
    }

    @Override
    public boolean keyPressed(int key, int scan, int mods) {
        if (menuOpen())
            return super.keyPressed(key, scan, mods);
        if (key == GLFW.GLFW_KEY_ESCAPE) {
            onClose();
            return true;
        }
        if (input != null && getFocused() == input && session.ready()) {
            if (key == GLFW.GLFW_KEY_I && Screen.hasControlDown()) {
                open(new SelectionScreen(this, anchors, this::insert));
                return true;
            }
            if (input.getValue().isEmpty() && Screen.hasControlDown() && !Screen.hasAltDown() && !Screen.hasShiftDown()
                    && (key == GLFW.GLFW_KEY_Z || key == GLFW.GLFW_KEY_Y)) {
                session.history(key == GLFW.GLFW_KEY_Y);
                return true;
            }
            if (key == GLFW.GLFW_KEY_ENTER || key == GLFW.GLFW_KEY_KP_ENTER) {
                send();
                return true;
            }
        }
        return super.keyPressed(key, scan, mods);
    }

    @Override
    protected void positioned(int x, int y) {
        state.left = left = x;
        state.top = top = y;
    }

    void reset() {
        state.left = 8;
        state.top = -1;
        resetPosition();
    }

    @Override
    protected void outside() {
        if (!state.flag("closeOnEscape"))
            onClose();
    }

    @Override
    protected boolean scroll(double x, double y, double dx, double dy) {
        if (x >= left && x < left + panelWidth && y > top + 28 && y < top + panelHeight - 40) {
            scroll = Math.clamp(scroll - (int) Math.signum(dy) * 3, 0, maxScroll);
            return true;
        }
        return false;
    }

    @Override
    public void onClose() {
        blurred = System.nanoTime();
        boolean close = state.flag("closeOnEscape");
        state.passive(close ? null : this);
        dismiss(close);
    }

    void hud(GuiGraphics g) {
        layout(g.guiWidth(), g.guiHeight());
        drawPanel(g, -1, -1, passiveOpacity(System.nanoTime()), true);
    }

    @Override
    protected void paint(GuiGraphics g, int mx, int my, float delta) {
        float t = resumed == 0 ? 1f : Math.clamp((System.nanoTime() - resumed) / 180_000_000f, 0f, 1f);
        drawPanel(g, mx, my, 1 - (1 - fromOpacity) * (1 - t) * (1 - t), false);
        for (var widget : children())
            if (widget instanceof net.minecraft.client.gui.components.AbstractWidget control)
                control.setAlpha(t);
        widgets(g, mx, my, delta);
        paintRefresh(g, left + 10, top + 30, panelWidth - 20, panelHeight - 40);
    }

    private void drawPanel(GuiGraphics g, int mx, int my, float opacity, boolean passive) {
        int right = left + panelWidth, bottom = top + panelHeight;
        int ink = Panel.alpha(Panel.INK, opacity), muted = Panel.alpha(Panel.MUTED, opacity);
        Panel.frame(g, left, top, panelWidth, panelHeight, opacity);
        g.fill(left + 10, top + 27, right - 10, top + 28, Panel.alpha(0x606fa7be, opacity));
        String badge = Panel.fit(font, session.badge(), panelWidth - 150);
        int end = right - (passive ? 12 : 58), start = end - font.width(badge);
        g.fill(start - 10, top + 12, start - 6, top + 16,
                Panel.alpha(session.ready() ? Panel.GREEN : Panel.RED, opacity));
        g.drawString(font, badge, start, top + 10, muted, false);
        g.drawString(font, "Atelier", left + 11, top + 10, ink, false);
        if (!session.ready()) {
            int cx = left + panelWidth / 2, cy = top + panelHeight / 2;
            Panel.Icon.LINK.draw(g, cx, cy - 26, Panel.alpha(Panel.AQUA, opacity));
            String hint = Component.translatable(session.connected() ? "atelier.wait_peer" : "atelier.setup_hint")
                    .getString();
            g.drawString(font, hint, cx - font.width(hint) / 2, cy - 8, ink, false);
        } else {
            var current = session.lines();
            if (!passive && !session.design().hasDraft()) {
                String info = session.activityLabel();
                String model = session.modelLabel();
                String label = info.isBlank() ? model : model.isBlank() ? info : info + "  ·  " + model;
                g.drawString(font, Panel.fit(font, label, panelWidth - 22), left + 11, bottom - 51, muted, false);
            }
            int wrapWidth = panelWidth - 26;
            if (current != cachedLines || wrapWidth != cachedWrapWidth)
                rebuildRows(current, wrapWidth);
            int visibleRows = Math.max(1, (panelHeight - 101) / 11);
            maxScroll = Math.max(0, wrappedRows.size() - visibleRows);
            scroll = Math.min(scroll, maxScroll);
            int first = maxScroll - scroll;
            String partial = session.liveText();
            var partialRows = partial.isBlank() || scroll != 0
                    ? List.<FormattedCharSequence>of()
                    : font.split(Component.literal(partial), wrapWidth);
            int previewRows = Math.min(3, Math.min(visibleRows, partialRows.size()));
            if (current.isEmpty() && previewRows == 0) {
                String prompt = Component.translatable("atelier.empty_chat").getString();
                g.drawString(font, prompt, left + (panelWidth - font.width(prompt)) / 2, top + panelHeight / 2 - 4,
                        muted, false);
            }
            g.enableScissor(left + 9, top + 31, right - 9, bottom - 64);
            if (previewRows > 0)
                first = Math.max(0, wrappedRows.size() - visibleRows + previewRows);
            for (int i = first; i < Math.min(wrappedRows.size(), first + visibleRows - previewRows); i++)
                g.drawString(font, wrappedRows.get(i), left + 12, top + 36 + (i - first) * 11, ink, false);
            for (int i = 0; i < previewRows; i++)
                g.drawString(font, partialRows.get(partialRows.size() - previewRows + i), left + 12,
                        top + 36 + (visibleRows - previewRows + i) * 11, muted, false);
            g.disableScissor();
            if (maxScroll > 0) {
                int track = panelHeight - 104;
                int y = top + 35 + (track - 12) * (maxScroll - scroll) / maxScroll;
                g.fill(right - 6, y, right - 4, y + 12, muted);
            }
        }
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
        String state = line.status() == null || line.status().isBlank() ? "" : "  " + line.status();
        rows.addAll(font.split(Component.literal(name + state), wrapWidth));
        rows.addAll(font.split(Component.literal(line.text() == null ? "" : line.text()), wrapWidth));
        return List.copyOf(rows);
    }

}
