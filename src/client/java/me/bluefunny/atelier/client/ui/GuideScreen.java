package me.bluefunny.atelier.client.ui;

import java.util.Locale;

import com.mojang.blaze3d.platform.InputConstants;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;

import me.bluefunny.atelier.client.AtelierSession;

public final class GuideScreen extends Window {
    private enum Page {
        AREA,
        CONNECT,
        SEND,
        REVIEW
    }

    private static final Page[] PAGES = Page.values();
    private final AtelierSession session;
    private int index;
    private int left;
    private int top;
    private int w;
    private int h;
    private long entered;
    private int direction = 1;
    private boolean ready;

    GuideScreen(AtelierSession session) {
        super(Component.translatable("atelier.guide.setup"), null);
        this.session = session;
    }

    @Override
    protected void positioned(int x, int y) {
        left = x;
        top = y;
    }

    private Page page() {
        return PAGES[index];
    }

    @Override
    protected void init() {
        w = Math.min(292, Panel.windowWidth(width));
        h = Math.min(164, Panel.windowHeight(height));
        place(w, h, (width - w) / 2, (height - h) / 2);
        if (entered == 0) {
            entered = System.nanoTime();
        }

        int end = left + w - Panel.INSET;
        int y = top + h - Panel.FOOTER_Y;
        int size = Math.min(82, (w - 2 * Panel.INSET - 2 * Panel.GAP) / 3);
        ready = session.ready();
        var back = index == 0 ? Component.translatable("atelier.tips.skip") : CommonComponents.GUI_BACK;
        var next = index == PAGES.length - 1
                ? CommonComponents.GUI_DONE
                : page() == Page.CONNECT && !ready
                        ? Component.translatable("atelier.guide.later")
                        : CommonComponents.GUI_CONTINUE;
        addRenderableWidget(Panel.button(left + Panel.INSET, y, size, back, () -> turn(-1)).quiet());
        if (page() == Page.CONNECT) {
            addRenderableWidget(Panel.button(end - 2 * size - Panel.GAP, y, size,
                    Component.translatable(session.connected() ? "atelier.tab.ai" : "atelier.setup"),
                    () -> open(new ConnectionScreen(this, session))).primary(!ready));
        }

        addRenderableWidget(
                Panel.button(end - size, y, size, next, () -> turn(1)).primary(page() != Page.CONNECT || ready));
    }

    @Override
    protected void update() {
        if (page() == Page.CONNECT && ready != session.ready()) {
            rebuildWidgets();
        }
    }

    @Override
    public boolean keyPressed(KeyEvent event) {
        int key = event.key();
        switch (key) {
            case InputConstants.KEY_PAGEUP, InputConstants.KEY_LEFT -> {
                if (index > 0) {
                    turn(-1);
                }
            }

            case InputConstants.KEY_PAGEDOWN, InputConstants.KEY_RIGHT -> turn(1);
            default -> {
                return super.keyPressed(event);
            }
        }

        return true;
    }

    @Override
    protected boolean scroll(double x, double y, double dx, double dy) {
        if (dy > 0 && index > 0) {
            turn(-1);
        }

        if (dy < 0 && index + 1 < PAGES.length) {
            turn(1);
        }
        return true;
    }

    private void turn(int step) {
        if (index + step < 0 || index + step == PAGES.length) {
            if (step > 0 && session.ready()) {
                session.workspace().set("intro", true);
                session.workspace().openChat(session, false);
                dismiss(false);
            } else {
                onClose();
            }
            return;
        }
        direction = step;
        index += step;
        entered = System.nanoTime();
        rebuildWidgets();
    }

    @Override
    public void onClose() {
        session.workspace().set("intro", true);
        super.onClose();
    }

    private static MutableComponent key(String id) {
        return Component.keybind(id).withColor(Panel.AQUA & 0xffffff);
    }

    private Component body() {
        return switch (page()) {
            case AREA -> Component.translatable("atelier.guide.area.body",
                    key("axiom.keybind.builder_tool_slot"), key("axiom.keybind.context"));
            case CONNECT -> Component.translatable(ready ? "atelier.guide.connected" : "atelier.guide.connect.body");
            case SEND -> Component.translatable("atelier.guide.send.body", key("key.axiom_atelier.open"));
            case REVIEW -> Component.translatable("atelier.guide.review.body");
        };
    }

    @Override
    protected void backdrop(GuiGraphicsExtractor g, float alpha) {
        g.fill(0, 0, width, height, Panel.alpha(0x82030d16, alpha));
    }

    @Override
    protected void paint(GuiGraphicsExtractor g, int mx, int my, float delta) {
        int x = left + w / 2;
        float t = Math.clamp((System.nanoTime() - entered) / 290_000_000f, 0f, 1f);
        float eased = Motion.fade(t * 1.75f);
        frame(g, left, top, w, h, opacity * (page() == Page.AREA && direction > 0 ? .25f + .75f * eased : 1));
        Panel.divisions(g, left, top, w, h, opacity);
        int ink = Panel.alpha(tint(Panel.INK), .15f + .85f * eased);
        var icon = switch (page()) {
            case AREA -> Panel.Icon.BOX;
            case CONNECT -> Panel.Icon.LINK;
            case SEND -> Panel.Icon.SUBMIT;
            case REVIEW -> Panel.Icon.CHECK;
        };

        icon.drawAligned(g, left + 16, top + Panel.HEADER / 2, tint(Panel.AQUA));
        var heading = Component.translatable("atelier.guide." + page().name().toLowerCase(Locale.ROOT));
        String counter = (index + 1) + " / " + PAGES.length;
        int countX = left + w - Panel.INSET - font.width(counter);
        int segment = 8;
        int track = countX - 6 - (segment + 2) * PAGES.length;
        String label = Panel.fit(font, heading.getString(), track - left - 36);
        g.text(font, label, left + 30, top + 11, ink, false);
        if (!label.equals(heading.getString()) && mx >= left + 30 && mx < track && my >= top
                && my < top + Panel.HEADER) {
            hover(heading, mx, my);
        }

        for (int i = 0; i < PAGES.length; i++) {
            int start = track + i * (segment + 2);
            Panel.Shape.DOT.fill(g, start, top + 13, segment, 4, tint(i <= index ? Panel.AQUA : Panel.TONAL));
        }
        g.text(font, counter, countX, top + 11, tint(Panel.MUTED), false);
        var lines = font.split(body(), w - 32);
        int available = h - Panel.HEADER - Panel.FOOTER - 12;
        int spacing = Math.clamp((available + 2) / Math.max(1, lines.size()), 10, 12);
        int textHeight = (lines.size() - 1) * spacing + 8;
        int picture = available - textHeight >= 30 ? 32 : 0;
        int y = top + Panel.HEADER + 6 + Math.max(0, (available - textHeight - picture) / 2);
        if (picture > 0) {
            int offset = Math.round(direction * 4 * (1 - Motion.spring(t)));
            illustrate(g, x + offset, y + 11, eased);
            y += picture;
        }

        float scale = Math.min(1f, available / (float) Math.max(1, textHeight));
        g.pose().pushMatrix();
        g.pose().translate(x, y).scale(scale);
        int lineY = 0;
        for (var line : lines) {
            g.text(font, line, -font.width(line) / 2, lineY, ink, false);
            lineY += spacing;
        }

        g.pose().popMatrix();
        widgets(g, mx, my, delta);
    }

    private void illustrate(GuiGraphicsExtractor g, int x, int y, float t) {
        int aqua = Panel.alpha(tint(Panel.AQUA), t);
        int span = Math.round(42 * t);
        switch (page()) {
            case AREA -> {
                int w = Math.max(1, span);
                int h = Math.max(1, Math.round(16 * t));
                g.fill(x - 21, y - 8, x - 21 + w, y - 8 + h, tint(0x3037b0cf));
                g.outline(x - 21, y - 8, w, h, aqua);
                g.fill(x - 23, y - 10, x - 18, y - 5, tint(Panel.INK));
                g.fill(x - 23 + w, y - 10 + h, x - 18 + w, y - 5 + h, aqua);
            }

            case CONNECT -> {
                SelectionTool.drawIcon(g, x - 36, y - 8);
                g.fill(x - 17, y, x - 17 + Math.round(34 * t), y + 1, aqua);
                Panel.Icon.LINK.draw(g, x + 28, y, aqua);
            }

            case SEND -> {
                Panel.Shape.ROUND.fill(g, x - 38, y - 10, 76, 20, tint(Panel.CANVAS));
                Panel.Icon.BOX.draw(g, x - 29, y, aqua);
                g.fill(x - 19, y, x - 19 + span, y + 1, aqua);
                Panel.Icon.SUBMIT.drawAligned(g, x + 30, y, aqua);
            }

            case REVIEW -> {
                Panel.Icon.CHECK.drawAligned(g, x - 30, y, aqua);
                Panel.Icon.STOP.drawAligned(g, x + 30, y, tint(Panel.WARN));
                g.outline(x - 10, y - 2, 20, 12, aqua);
                g.fill(x - 2, y + 3, x + 2, y + 10, aqua);
                for (int i = 0; i < Math.round(5 * t); i++) {
                    g.fill(x - 14 + 3 * i, y - 3 - 2 * i, x + 14 - 3 * i, y - 1 - 2 * i, aqua);
                }
            }
        }
    }
}
