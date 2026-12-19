package me.bluefunny.atelier.client.ui;

import java.util.List;
import java.util.function.Consumer;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import me.bluefunny.atelier.client.Anchors;
import me.bluefunny.atelier.client.AtelierClient;

public final class SelectionScreen extends Window {
    private final Anchors anchors;
    private final Consumer<String> insert;
    private int x, y, w, h, page, rows, pages;
    private final ManagementSearch search = new ManagementSearch();
    private RegionCoordinates coordinates;
    private java.util.List<Integer> locked = List.of();
    private int confirming;
    private boolean visiting;
    private String error = "";
    private List<Anchors.Anchor> entries = List.of();

    public SelectionScreen(Screen parent, Anchors anchors, Consumer<String> insert) {
        super(Component.translatable("atelier.selections"), parent);
        this.anchors = anchors;
        this.insert = insert;
    }

    @Override
    protected void positioned(int left, int top) {
        x = left;
        y = top;
    }

    @Override
    protected void init() {
        w = Math.min(width - 16, 450);
        h = Math.min(height - 16, 252);
        place(w, h);
        boolean stacked = w < 385;
        addRenderableWidget(search.field(this, font, x + w / 2, y + 5, w / 2 - 34, () -> {
            page = confirming = 0;
            error = "";
            rebuildWidgets();
        }));
        entries = filtered();
        locked = lockedIds();
        if (locked.contains(confirming))
            confirming = 0;
        boolean badges = entries.stream().anyMatch(Anchors.Anchor::ai);
        int stride = (stacked ? 54 : 31) + (badges ? 21 : 0);
        rows = Math.max(1, (h - 61) / stride);

        pages = (entries.size() + rows - 1) / rows;
        page = Math.clamp(page, 0, Math.max(0, pages - 1));
        addRenderableWidget(Panel.icon(x + w - 27, y + 5, "screen.atelier.close", Panel.Icon.CLOSE, this::onClose));
        coordinates = new RegionCoordinates(font, entries);
        boolean references = insert != null && find(AtelierScreen.class) != null;
        int offset = page * rows;
        for (int i = offset; i < Math.min(entries.size(), offset + rows); i++) {
            var a = entries.get(i);
            int top = y + 31 + (badges ? 16 : 0) + (i - offset) * stride;
            boolean canInsert = references && anchors.here(a) && !anchors.hidden(a.bounds());
            int right = x + w - 10;
            int count = references ? 4 : 3;
            int step = stacked
                    ? Math.min((w - 20) / count,
                            (w - 34 - font.width(Component.translatable("atelier.remove_confirm"))) / (count - 1))
                    : 51;
            int removeWidth = Math.max(step, font.width(Component.translatable("atelier.remove_confirm")) + 14);
            int buttons = right - removeWidth - step * (count - 1);
            int actionY = top + (stacked ? 28 : 4);
            int inset = 0;
            for (var p = anchors.find(anchors.parent(a)); p != null; p = anchors.find(anchors.parent(p)))
                inset = Math.min(45, inset + 15);
            addRenderableWidget(new Row(a, x + 10 + inset, top, (stacked ? w - 20 : buttons - x - 14) - inset));
            int start = references ? buttons + step : buttons;
            addRenderableWidget(Panel.button(start, actionY, step - 3, Component.translatable("atelier.jump"),
                    () -> visit(a))).active = !visiting;
            addRenderableWidget(Panel.button(start + step, actionY, step - 3, Component.translatable("atelier.rename"),
                    () -> details(a, true)));
            boolean pending = confirming == a.id();
            addRenderableWidget(Panel.button(right - removeWidth, actionY, removeWidth,
                    Component.translatable(anchors.locked(a)
                            ? "atelier.locked"
                            : pending ? "atelier.remove_confirm" : "atelier.remove"),
                    () -> remove(a)))
                    .danger(pending).confirm(pending).active = !anchors.locked(a);
            if (canInsert)
                addRenderableWidget(
                        Panel.button(buttons, actionY, step - 3, Component.translatable("atelier.insert"), () -> {
                            if (!anchors.hidden(a.bounds()) && find(AtelierScreen.class) != null
                                    && AtelierClient.session().ready()) {
                                onClose();
                                insert.accept(a.title());
                            }
                        }).selected(true));
        }
        if (pages > 1) {
            addRenderableWidget(Panel.icon(x + w - 58, y + h - 26, "atelier.previous", Panel.Icon.BACK,
                    () -> move(-1))).active = page > 0;
            addRenderableWidget(Panel.icon(x + w - 32, y + h - 26, "atelier.next", Panel.Icon.NEXT,
                    () -> move(1))).active = page + 1 < pages;
        }
    }
    private void move(int delta) {
        if (page + delta >= 0 && page + delta < pages) {
            page += delta;
            confirming = 0;
            refreshContent();
            rebuildWidgets();
        }
    }
    @Override
    protected boolean scroll(double mx, double my, double dx, double dy) {
        move(-(int) Math.signum(dy));
        return true;
    }
    private List<Anchors.Anchor> filtered() {
        return search.filter(anchors.managed(),
                a -> a.title() + " " + a.worldName() + " " + a.from().toShortString() + " " + a.to().toShortString());
    }
    private List<Integer> lockedIds() {
        return entries.stream().filter(anchors::locked).map(Anchors.Anchor::id).toList();
    }
    @Override
    protected void update() {
        if (!entries.equals(filtered()) || !locked.equals(lockedIds()))
            rebuildWidgets();
    }
    @Override
    protected void paint(GuiGraphics g, int mx, int my, float delta) {
        Panel.frame(g, x, y, w, h, opacity);
        g.drawString(font, title, x + 12, y + 11, tint(Panel.AQUA), false);
        if (entries.isEmpty()) {
            String msg = Component.translatable(search.empty() ? "atelier.regions_empty" : "atelier.search.empty")
                    .getString();
            g.drawString(font, msg, x + (w - font.width(msg)) / 2, y + (h - 8) / 2, tint(Panel.MUTED), false);
        } else {
            String count = (page + 1) + " / " + pages;
            g.drawString(font, count, x + (w - font.width(count)) / 2, y + h - 20, tint(Panel.MUTED), false);
        }
        if (!error.isEmpty())
            g.drawString(font, Panel.fit(font, Component.translatable(error).getString(), w / 2 - 34), x + 11,
                    y + h - 20, tint(Panel.RED), false);
        if (error.isEmpty() && !entries.isEmpty()) {
            String tip = Component.translatable("atelier.fast").getString();
            float scale = Math.min(1f, (w / 2f - 35) / font.width(tip));
            g.pose().pushMatrix();
            g.pose().translate(x + 11, y + h - 20).scale(scale);
            g.drawString(font, tip, 0, 0, tint(Panel.MUTED), false);
            g.pose().popMatrix();
        }
        widgets(g, mx, my, delta);
        paintRefresh(g, x + 5, y + 31, w - 10, h - 61);
    }

    private void remove(Anchors.Anchor a) {
        int index = anchors.managed().indexOf(a);
        if (index < 0)
            return;
        if (confirming == a.id() || Screen.hasShiftDown()) {
            anchors.remove(index);
            confirming = 0;
        } else
            confirming = a.id();
        error = "";
        rebuildWidgets();
    }

    private void visit(Anchors.Anchor a) {
        if (visiting)
            return;
        confirming = 0;
        visiting = true;
        error = "";
        rebuildWidgets();
        SelectionDetails.visitNearby(a, result -> {
            visiting = false;
            if (!present())
                return;
            if (result.isEmpty())
                onClose();
            else {
                error = result;
                rebuildWidgets();
            }
        });
    }

    private void details(Anchors.Anchor a, boolean rename) {
        confirming = 0;
        var previous = find(SelectionDetails.class);
        if (previous != null)
            previous.select(a.id(), null);
        open(new SelectionDetails(this, anchors, a.id()));
        if (rename)
            find(SelectionDetails.class).rename();
    }

    private final class Row extends Button {
        private final Anchors.Anchor a;
        Row(Anchors.Anchor anchor, int x, int y, int width) {
            super(x, y, width, 28, Component.literal(anchor.title()), btn -> details(anchor, false), DEFAULT_NARRATION);
            a = anchor;
        }

        @Override
        protected void renderWidget(GuiGraphics g, int mx, int my, float delta) {
            int left = getX(), top = getY(), right = left + getWidth();
            if (anchors.parent(a) != 0) {
                g.fill(left - 11, top - 15, left - 10, top + 14, tint(Panel.MUTED));
                g.fill(left - 11, top + 14, left - 3, top + 15, tint(Panel.MUTED));
            }
            if (a.ai()) {
                g.renderOutline(left - 6, top - 5, w - 8 - (left - x - 10), w < 385 ? 59 : 38, tint(Anchors.AI_COLOR));
                g.fill(left - 6, top - 15, left + 14, top - 4, tint(Anchors.AI_COLOR));
                g.drawString(font, "AI", left - 1, top - 13, tint(0xff171229), false);
            }
            String activity = anchors.activity(a, System.nanoTime());
            boolean working = !activity.equals("idle");
            int accent = tint(anchors.color(a, activity));
            if (working || isHoveredOrFocused()) {
                g.fill(left, top, right, top + 28, isHoveredOrFocused() ? tint(0xbb274655) : tint(0x70254656));
                g.fill(left, top, left + 2, top + 28, accent);
            }
            int end = right - 20;
            Panel.Icon.NEXT.draw(g, right - 10, top + 14, isHoveredOrFocused() ? tint(Panel.AQUA) : tint(Panel.MUTED));
            String tag = Anchors.state(activity);
            var linked = AtelierClient.session().conversations().linked(a.id());
            int limit = Math.max(0, (end - left) / 3);
            var title = linked == null ? "" : Panel.fit(font, linked.title(), Math.max(0, limit - 14));
            g.drawString(font, tag, end - font.width(tag), top + (linked == null ? 10 : 4), accent, false);
            if (!title.isEmpty()) {
                int pos = end - font.width(title);
                Panel.Icon.LINK.draw(g, pos - 9, top + 20, tint(Panel.MUTED));
                g.drawString(font, title, pos, top + 16, tint(Panel.MUTED), false);
            }
            end -= Math.max(font.width(tag), title.isEmpty() ? 0 : font.width(title) + 16);
            String name = a.title();
            if (!anchors.here(a))
                name += "  [" + a.worldName() + "]";
            g.drawString(font, Panel.fit(font, name, end - left - 15), left + 7, top + 4, tint(Panel.INK), false);
            coordinates.draw(g, font, a, left + 7, top + 16, end - left - 14, opacity);

        }
    }
}
