package me.bluefunny.atelier.client.ui;

import java.util.List;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;

import me.bluefunny.atelier.client.AtelierSession;

public final class GuideScreen extends Window {
    private enum Page {
        AREA, CONNECT, REFERENCE, SEND, FOCUS, FINISH
    }
    private static final List<Page> SETUP = List.of(Page.AREA, Page.CONNECT, Page.FINISH);
    private static final List<Page> CHAT = List.of(Page.REFERENCE, Page.SEND, Page.FOCUS);
    private final Screen parent;
    private final AtelierSession session;
    private final Runnable backToAxiom;
    private List<Page> pages;
    private int index, left, top, w, h;
    private long entered;
    private int direction = 1;
    private boolean ready;
    private int navigationY = -1;
    private float previousProgress;

    private GuideScreen(Screen parent, AtelierSession session, Runnable backToAxiom, List<Page> pages) {
        super(Component.translatable(pages == CHAT ? "atelier.guide.chat" : "atelier.guide.setup"), parent);
        this.parent = parent;
        this.session = session;
        this.backToAxiom = backToAxiom;
        this.pages = pages;
    }

    public static GuideScreen afterAxiom(AtelierSession session, int row, Runnable back) {
        var guide = new GuideScreen(null, session, back, SETUP);
        guide.navigationY = row;
        guide.previousProgress = .4f;
        return guide;
    }

    static GuideScreen setup(Screen parent, AtelierSession session) {
        return new GuideScreen(parent, session, null, SETUP);
    }

    static GuideScreen chat(Screen parent, AtelierSession session) {
        return new GuideScreen(parent, session, null, CHAT);
    }

    @Override
    protected void positioned(int x, int y) {
        left = x;
        top = y;
    }
    private Page page() {
        return pages.get(index);
    }

    @Override
    protected void init() {
        w = Math.min(348, width - 16);
        h = Math.min(backToAxiom == null ? 186 : 168, height - 12);
        place(w, h, (width - w) / 2,
                navigationY < 0 ? (height - h) / 2 : Math.clamp(navigationY + 32 - h, 6, height - h - 6));
        if (entered == 0)
            entered = System.nanoTime();
        int x = left + w / 2, y = top + h - 32;
        ready = session.ready();
        if (page() == Page.CONNECT) {
            pages = ready ? List.of(Page.values()) : SETUP;
            addRenderableWidget(Panel.button(x - 74, y - 29, 148, Component.translatable(
                    session.connected() ? "atelier.tab.ai" : "atelier.setup"),
                    () -> open(new ConnectionScreen(this, session))));
        }
        var back = index == 0 && backToAxiom == null ? CommonComponents.GUI_CANCEL : CommonComponents.GUI_BACK;
        var next = index == pages.size() - 1
                ? CommonComponents.GUI_DONE
                : page() == Page.CONNECT && !ready
                        ? Component.translatable("atelier.guide.later")
                        : CommonComponents.GUI_CONTINUE;
        addRenderableWidget(Panel.button(x - 75, y, 74, back, () -> turn(-1)));
        addRenderableWidget(Panel.button(x + 1, y, 74, next, () -> turn(1)).selected(true));
    }

    @Override
    protected void update() {
        if (ready != session.ready())
            rebuildWidgets();
    }

    private void turn(int step) {
        if (index == 0 && step < 0 && backToAxiom != null) {
            backToAxiom.run();
            return;
        }
        if (index + step < 0 || index + step == pages.size()) {
            if (step > 0 && parent == null && session.ready()) {
                markChatSeen();
                minecraft.setScreen(new AtelierScreen(session, session.anchors()));
            } else {
                onClose();
            }
            return;
        }
        previousProgress = progress();
        direction = step;
        index += step;
        entered = System.nanoTime();
        rebuildWidgets();
    }

    private float progress() {
        if (page() == Page.FINISH)
            return 1;
        // Keep the completed Axiom pages when the optional chat steps become available.
        if (backToAxiom != null)
            return (5 + index) / 10f;
        return (index + 1f) / (pages == CHAT ? CHAT.size() : Page.values().length);
    }

    private void markChatSeen() {
        if (CHAT.contains(page()) || page() == Page.FINISH && pages.contains(Page.FOCUS))
            session.workspace().set("tour", true);
    }

    @Override
    public void onClose() {
        markChatSeen();
        super.onClose();
    }

    private static MutableComponent key(String id) {
        return Component.keybind(id).withColor(Panel.AQUA & 0xffffff);
    }

    private Component body() {
        var open = key("key.axiom_atelier.open");
        return switch (page()) {
            case AREA -> Component.translatable("atelier.guide.area.body",
                    key("axiom.keybind.builder_tool_slot"), key("axiom.keybind.context"), key("key.atelier.details"));
            case CONNECT ->
                Component.translatable(ready ? "atelier.guide.connected" : "atelier.guide.connect.body", open);
            case REFERENCE -> Component.translatable("atelier.guide.reference.body", key("key.axiom_atelier.select"));
            case SEND -> Component.translatable("atelier.guide.send.body");
            case FOCUS -> Component.translatable("atelier.guide.focus.body", open);
            case FINISH -> Component.translatable(backToAxiom != null
                    ? "atelier.guide.finish.body"
                    : "atelier.guide.replay", open);
        };
    }

    @Override
    protected void paint(GuiGraphics g, int mx, int my, float delta) {
        int x = left + w / 2;
        float t = Math.clamp((System.nanoTime() - entered) / 290_000_000f, 0f, 1f);
        float eased = 1 - (1 - t) * (1 - t) * (1 - t);
        Panel.frame(g, left, top, w, h, opacity * (page() == Page.AREA && direction > 0 ? .25f + .75f * eased : 1));
        int track = w - 28;
        g.fill(left + 14, top + 31, left + w - 14, top + 32, tint(0x55568396));
        int progress = Math.round(track * (previousProgress + (progress() - previousProgress) * eased));
        g.fill(left + 14, top + 31, left + 14 + progress, top + 32, tint(Panel.AQUA));
        int offset = Math.round(direction * 13 * (1 - eased));
        var heading = Component.translatable("atelier.guide." + page().name().toLowerCase(java.util.Locale.ROOT));
        int ink = Panel.alpha(tint(Panel.INK), .15f + .85f * eased);
        g.drawString(font, heading, x - font.width(heading) / 2 + offset, top + 12, ink, false);
        boolean choice = page() == Page.CONNECT;
        int end = top + h - (choice ? 65 : 38);
        var lines = font.split(body(), track - 6);
        int start = Math.min(top + (choice ? 70 : 86), end - lines.size() * 11);
        int y = Math.max(top + 35, start + (end - start - lines.size() * 11) / 2);
        if (y - top >= 59)
            illustrate(g, x + offset, (top + 32 + y) / 2, eased);
        for (var line : lines) {
            g.drawString(font, line, x - font.width(line) / 2 + offset, y, ink, false);
            y += 11;
        }
        widgets(g, mx, my, delta);
    }

    private void illustrate(GuiGraphics g, int x, int y, float t) {
        int aqua = Panel.alpha(tint(Panel.AQUA), t);
        int span = Math.round(42 * t);
        switch (page()) {
            case AREA, REFERENCE -> {
                int w = Math.max(1, span);
                int h = Math.max(1, Math.round(16 * t));
                g.fill(x - 21, y - 8, x - 21 + w, y - 8 + h, tint(0x3037b0cf));
                g.renderOutline(x - 21, y - 8, w, h, aqua);
                g.fill(x - 23, y - 10, x - 18, y - 5, tint(Panel.INK));
                g.fill(x - 23 + w, y - 10 + h, x - 18 + w, y - 5 + h, aqua);
                if (page() == Page.REFERENCE)
                    Panel.Icon.BOX.draw(g, x, y, aqua);
            }
            case CONNECT -> {
                SelectionTool.drawIcon(g, x - 36, y - 8);
                g.fill(x - 17, y, x - 17 + Math.round(34 * t), y + 1, aqua);
                Panel.Icon.LINK.draw(g, x + 28, y, aqua);
            }
            case SEND, FOCUS -> {
                g.fill(x - 38, y - 10, x + 38, y + 10, tint(0xff0c1924));
                g.fill(x - 34, y, x - 34 + span, y + 1, aqua);
                if (page() == Page.SEND) {
                    if (t < .5f)
                        Panel.Icon.SEND.draw(g, x + 29, y, aqua);
                    else
                        Panel.Icon.STOP.draw(g, x + 29, y, tint(Panel.WARN));
                } else {
                    Panel.Icon.CLOSE.draw(g, x + 27, y, aqua);
                }
            }
            case FINISH -> {
                g.renderOutline(x - 10, y - 2, 20, 12, aqua);
                g.fill(x - 2, y + 3, x + 2, y + 10, aqua);
                for (int i = 0; i < Math.round(5 * t); i++)
                    g.fill(x - 14 + 3 * i, y - 3 - 2 * i, x + 14 - 3 * i, y - 1 - 2 * i, aqua);
            }
        }
    }
}
