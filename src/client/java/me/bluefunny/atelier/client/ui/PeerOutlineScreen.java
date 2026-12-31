package me.bluefunny.atelier.client.ui;

import java.util.ArrayList;
import java.util.List;

import com.mojang.blaze3d.platform.InputConstants;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.network.chat.Component;

import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.PeerOutlines;

final class PeerOutlineScreen extends Window {
    static final String TITLE = "atelier.peer_outlines";
    static final String SHOW = "atelier.peer_outlines.show";
    static final String HIDE = "atelier.peer_outlines.hide";
    private static final int STRIDE = 36;
    private static final int ORANGE = 0xfff38249;

    private final PeerOutlines peers = AtelierClient.outlines();
    private final List<Row> rows = new ArrayList<>();
    private List<PeerOutlines.Outline> snapshot = List.of();
    private Panel.Action close;
    private Panel.Action previous;
    private Panel.Action next;
    private int x;
    private int y;
    private int w;
    private int h;
    private int page;
    private int pages;

    private record Row(PeerOutlines.Outline outline, String name, String first, String last, Component overflow,
            Panel.Action toggle) {
    }

    PeerOutlineScreen(Screen parent) {
        super(Component.translatable(TITLE), parent);
    }

    @Override
    protected void positioned(int left, int top) {
        x = left;
        y = top;
    }

    @Override
    protected void init() {
        snapshot = peers.entries();
        rows.clear();
        w = ManagementPage.listWidth(width);
        h = Panel.listHeight(Panel.windowHeight(height), snapshot.size(), STRIDE);
        int capacity = Math.max(1, (h - 68) / STRIDE);
        pages = Math.max(1, (snapshot.size() + capacity - 1) / capacity);
        page = Math.min(page, pages - 1);
        place(w, h);

        close = addRenderableWidget(Panel.icon(x + w - Panel.ICON_END, y + Panel.HEADER_Y, "screen.atelier.close",
                Panel.Icon.CLOSE, this::onClose));
        var show = Component.translatable(SHOW);
        var hide = Component.translatable(HIDE);
        int toggleWidth = Math.min(w / 3, Math.max(42, Math.max(font.width(show), font.width(hide)) + 16));
        int offset = page * capacity;
        for (int i = offset; i < Math.min(offset + capacity, snapshot.size()); i++) {
            var outline = snapshot.get(i);
            int top = y + Panel.HEADER + Panel.GAP + (i - offset) * STRIDE;
            var action = Panel.action(peers.shown(outline) ? hide : show, button -> {
                if (!snapshot.equals(peers.entries())) {
                    return;
                }
                boolean visible = !peers.shown(outline);
                peers.shown(outline, visible);
                button.setMessage(peers.shown(outline) ? hide : show);
            }).bounds(x + w - Panel.INSET - toggleWidth, top + 8, toggleWidth, Panel.CONTROL).tonal();
            var row = row(outline, action, w - 2 * Panel.INSET - 7 - toggleWidth - Panel.GAP);
            var help = Component.translatable("atelier.region.visibility_help");
            action.help(row.overflow() == null ? help : row.overflow().copy().append("\n").append(help));
            addRenderableWidget(action);
            rows.add(row);
        }

        int footer = y + h - Panel.FOOTER_Y;
        previous = addRenderableWidget(Panel.icon(x + w - Panel.ICON_END - Panel.STEP, footer,
                "atelier.previous", Panel.Icon.BACK, () -> move(-1)));
        next = addRenderableWidget(Panel.icon(x + w - Panel.ICON_END, footer,
                "atelier.next", Panel.Icon.NEXT, () -> move(1)));
        previous.active = page > 0;
        next.active = page + 1 < pages;
    }

    private Row row(PeerOutlines.Outline outline, Panel.Action toggle, int span) {
        var bounds = outline.bounds();
        String start = RegionCoordinates.point(bounds.min()).getString();
        String end = bounds.min().equals(bounds.max()) ? "" : RegionCoordinates.point(bounds.max()).getString();
        String range = end.isEmpty() ? start : start + "  →  " + end;
        boolean split = !end.isEmpty() && font.width(range) > span;
        String line = split ? start + "  →" : range;
        String name = Panel.fit(font, outline.creator(), span);
        String first = Panel.fit(font, line, span);
        String last = split ? Panel.fit(font, end, span) : "";
        boolean clipped = !name.equals(outline.creator()) || !first.equals(line) || split && !last.equals(end);
        var overflow = clipped ? Component.literal(outline.creator() + "\n" + range) : null;
        return new Row(outline, name, first, last, overflow, toggle);
    }

    @Override
    protected void update() {
        var entries = peers.entries();
        if (snapshot != entries) {
            if (snapshot.equals(entries)) {
                snapshot = entries;
            } else {
                rebuild();
            }
        }
    }

    private void rebuild() {
        var focused = getFocused();
        int navigation = focused == previous ? -1 : focused == next ? 1 : 0;
        PeerOutlines.Outline target = null;
        for (var row : rows) {
            if (focused == row.toggle()) {
                target = row.outline();
                break;
            }
        }
        rebuildWidgets();
        if (target != null) {
            for (var row : rows) {
                if (row.outline().owner().equals(target.owner()) && row.outline().key().equals(target.key())) {
                    setFocused(row.toggle());
                    return;
                }
            }
        }
        if (focused != null) {
            if (navigation < 0 && previous.active) {
                setFocused(previous);
            } else if (navigation > 0 && next.active) {
                setFocused(next);
            } else if (navigation != 0 && !rows.isEmpty()) {
                setFocused(rows.getFirst().toggle());
            } else {
                setFocused(close);
            }
        }
    }

    private boolean move(int delta) {
        update();
        int target = Math.clamp(page + delta, 0, pages - 1);
        if (target == page) {
            return false;
        }
        page = target;
        rebuild();
        return true;
    }

    @Override
    protected boolean scroll(double mx, double my, double dx, double dy) {
        return move(-(int) Math.signum(dy));
    }

    @Override
    public boolean keyPressed(KeyEvent event) {
        int key = event.key();
        if (!guiding() && (key == InputConstants.KEY_PAGEUP || key == InputConstants.KEY_PAGEDOWN)) {
            return move(key == InputConstants.KEY_PAGEUP ? -1 : 1);
        }
        update();
        return super.keyPressed(event);
    }

    @Override
    protected void paint(GuiGraphicsExtractor g, int mx, int my, float delta) {
        // A permission or world change can invalidate the roster between a tick and this frame.
        update();
        frame(g, x, y, w, h, opacity);
        Panel.Icon.PEOPLE.draw(g, x + 16, y + Panel.HEADER / 2, tint(ORANGE));
        g.text(font, Panel.fit(font, title.getString(), w - 64), x + 28, y + 11, tint(Panel.INK), false);
        if (rows.isEmpty()) {
            String empty = Panel.fit(font, Component.translatable("atelier.peer_outlines.empty").getString(),
                    w - 2 * Panel.INSET);
            g.text(font, empty, x + (w - font.width(empty)) / 2, y + h / 2 - 4, tint(Panel.MUTED), false);
        }

        for (var row : rows) {
            paintRow(g, mx, my, row);
        }

        String count = (page + 1) + " / " + pages;
        g.text(font, count, x + (w - font.width(count)) / 2, y + h - 20, tint(Panel.MUTED), false);
        widgets(g, mx, my, delta);
    }

    private void paintRow(GuiGraphicsExtractor g, int mx, int my, Row row) {
        int left = x + Panel.INSET;
        int top = row.toggle().getY() - 8;
        int text = left + 7;
        boolean visible = peers.shown(row.outline());
        Panel.surface(g, left, top, w - 2 * Panel.INSET, STRIDE - 2, tint(Panel.SURFACE));
        g.fill(left + 1, top + 5, left + 3, top + STRIDE - 7, tint(visible ? ORANGE : Panel.MUTED));
        boolean split = !row.last().isEmpty();
        g.text(font, row.name(), text, top + (split ? 3 : 7), tint(Panel.INK), false);
        g.text(font, row.first(), text, top + (split ? 13 : 18), tint(Panel.MUTED), false);
        if (split) {
            g.text(font, row.last(), text, top + 23, tint(Panel.MUTED), false);
        }
        if (row.overflow() != null && mx >= text && mx < row.toggle().getX() - Panel.GAP
                && my >= top && my < top + STRIDE - 2) {
            Panel.tooltip(g, font, row.overflow(), mx, my);
        }
    }
}
