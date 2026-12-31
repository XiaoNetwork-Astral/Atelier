package me.bluefunny.atelier.client.ui;

import java.util.List;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import me.bluefunny.atelier.client.AtelierSession;
import me.bluefunny.atelier.client.Conversations;

final class ConversationManager extends Window {
    private record Row(AtelierSession session, String title, String detail, boolean removable) {
    }

    private static final Component PENDING_TITLE = Component.translatable("atelier.conversation.pending");
    private static final Component MANAGE_TITLE = Component.translatable("atelier.conversation.manage");

    private final AtelierScreen chat;
    private final Conversations book;
    private final ManagementSearch search = new ManagementSearch();
    private boolean pending;
    private int x;
    private int y;
    private int w;
    private int h;
    private int page;
    private int otherPage;
    private int pages;
    private int rows;
    private List<Row> entries = List.of();
    private AtelierSession confirming;
    private boolean canCreate;

    ConversationManager(AtelierScreen chat, Conversations book, boolean pending) {
        super(MANAGE_TITLE, chat);
        this.chat = chat;
        this.book = book;
        this.pending = pending;
    }

    @Override
    public Component getTitle() {
        return pending ? PENDING_TITLE : MANAGE_TITLE;
    }

    @Override
    protected void reuse(Window request) {
        switchPage(((ConversationManager) request).pending);
    }

    @Override
    protected boolean embedded() {
        return true;
    }

    @Override
    protected void positioned(int left, int top) {
        x = left;
        y = top;
    }

    boolean pending() {
        return pending;
    }

    void switchPage(boolean next) {
        if (pending == next) {
            return;
        }

        pending = next;
        int old = page;
        page = otherPage;
        otherPage = old;
        confirming = null;
        var focused = getFocused();
        rebuildWidgets();
        if (focused instanceof ManagementSearch.Input && children().contains(focused)) {
            setFocused(focused);
        }
    }

    private List<Row> filtered() {
        var rows = book.all().stream().filter(s -> !pending || s.team().question() != null || s.design().ready())
                .map(s -> {
                    var question = s.team().question();
                    String detail = question != null
                            ? question.text()
                            : s.design().ready()
                                    ? Component.translatable("atelier.design.ready").getString()
                                    : s.runState().label();
                    return new Row(s, s.title(), detail, !pending && book.removable(s));
                }).toList();
        return search.filter(rows, row -> pending ? row.title() + " " + row.detail() : row.title());
    }

    @Override
    protected void init() {
        var area = chat.managementBounds(width, height);
        w = area.width();
        h = area.height();
        place(w, h, area.left(), area.top());
        addRenderableWidget(Panel.icon(x + 6, y + Panel.GAP, "gui.back", Panel.Icon.BACK, this::onClose));
        addRenderableWidget(search.field(this, font, x + w / 2, y + Panel.GAP, w - w / 2 - Panel.INSET, () -> {
            page = otherPage = 0;
            confirming = null;
            rebuildWidgets();
        }));

        entries = filtered();
        if (confirming != null && entries.stream().noneMatch(r -> r.session() == confirming && r.removable())) {
            confirming = null;
        }
        int stride = pending ? Panel.ITEM_STEP : Panel.STEP;
        rows = Math.max(1, (h - Panel.PAGE_FIRST - Panel.FOOTER + Panel.GAP) / stride);
        pages = (entries.size() + rows - 1) / rows;
        page = Math.clamp(page, 0, Math.max(0, pages - 1));
        int first = page * rows;
        int end = x + w - Panel.INSET;

        for (int i = first; i < Math.min(first + rows, entries.size()); i++) {
            var row = entries.get(i);
            var session = row.session();
            int top = y + Panel.PAGE_FIRST + (i - first) * stride;
            int edge = end;
            boolean confirm = confirming == session;
            if (!pending) {
                String label = !row.removable()
                        ? "atelier.locked"
                        : confirm ? "atelier.conversation.confirm_delete" : "atelier.conversation.delete";
                addRenderableWidget(Panel.removal(label, confirm, !row.removable(), () -> remove(session))
                        .bounds(end - Panel.CONTROL, top, Panel.CONTROL, Panel.CONTROL));
                edge -= Panel.STEP;
            }

            var button = Panel.button(x + Panel.INSET, top, edge - x - Panel.INSET, Component.literal(row.title()),
                    () -> {
                        if (book.all().contains(session)) {
                            chat.select(session);
                        }

                        onClose();
                    });
            if (pending) {
                button.supporting(row.detail());
            } else if (confirm) {
                button.aligned().tonal().danger(true)
                        .value(Component.translatable("atelier.conversation.confirm_delete").getString());
            } else {
                button.aligned().value(row.detail()).arrow();
            }

            addRenderableWidget(button.selected(session == book.active()));
        }
        if (!chat.hasSessionRail()) {
            if (!pending) {
                canCreate = book.canCreate();
                addRenderableWidget(Panel.icon(x + w / 2 - Panel.STEP, y + Panel.GAP,
                        "atelier.conversation.new", Panel.Icon.ADD, () -> {
                            book.create();
                            onClose();
                        })).active = canCreate;
            }

            addRenderableWidget(Panel.button(x + Panel.INSET, y + h - Panel.FOOTER_Y, Math.min(w / 2 - 20, 110),
                    pending ? MANAGE_TITLE : PENDING_TITLE, () -> switchPage(!pending)).aligned());
        }
        if (pages > 1) {
            addRenderableWidget(Panel.icon(end - Panel.STEP - Panel.CONTROL, y + h - Panel.FOOTER_Y, "atelier.previous",
                    Panel.Icon.BACK,
                    () -> move(-1))).active = page > 0;
            addRenderableWidget(Panel.icon(end - Panel.CONTROL, y + h - Panel.FOOTER_Y, "atelier.next", Panel.Icon.NEXT,
                    () -> move(1))).active = page + 1 < pages;
        }
    }

    @Override
    protected boolean contextClick(double mx, double my) {
        if (pending || mx < x + Panel.INSET || mx >= x + w - Panel.INSET || my < y + Panel.PAGE_FIRST
                || my >= y + Panel.PAGE_FIRST + rows * Panel.STEP) {
            return false;
        }

        int row = (int) my - y - Panel.PAGE_FIRST;
        int index = page * rows + row / Panel.STEP;
        if (index >= entries.size() || row % Panel.STEP >= Panel.CONTROL) {
            return false;
        }

        ConversationMenu.show(this, chat, entries.get(index).session(), mx, my);
        return true;
    }

    void requestRemoval(AtelierSession target) {
        for (int i = 0; i < entries.size(); i++) {
            if (entries.get(i).session() == target) {
                page = i / rows;
                remove(target);
                return;
            }
        }
    }

    private void remove(AtelierSession target) {
        if (confirming == target || Screen.hasShiftDown()) {
            confirming = null;
            ConversationMenu.remove(this, target);
        } else if (book.removable(target)) {
            confirming = target;
        }

        rebuildWidgets();
    }

    private void move(int delta) {
        if (page + delta < 0 || page + delta >= pages) {
            return;
        }
        page += delta;
        confirming = null;
        refreshContent();
        rebuildWidgets();
    }

    @Override
    protected boolean scroll(double mx, double my, double dx, double dy) {
        move(-(int) Math.signum(dy));
        return true;
    }

    @Override
    protected void update() {
        if (!entries.equals(filtered()) || !pending && !chat.hasSessionRail() && canCreate != book.canCreate()) {
            rebuildWidgets();
        }
    }

    @Override
    protected void paint(GuiGraphics g, int mx, int my, float delta) {
        Panel.page(g, x, y, w, h, opacity);
        g.drawString(font,
                Panel.fit(font, getTitle().getString(), w / 2 - (chat.hasSessionRail() || pending ? 35 : 58)),
                x + 30,
                y + 9,
                Panel.alpha(Panel.AQUA, opacity), false);
        if (entries.isEmpty()) {
            String message = Component.translatable(!search.empty()
                    ? "atelier.search.empty"
                    : pending ? "atelier.conversation.no_pending" : "atelier.conversation.empty").getString();
            g.drawString(font, message, x + (w - font.width(message)) / 2, y + (h - 8) / 2,
                    Panel.alpha(Panel.MUTED, opacity), false);
        } else if (pages > 1) {
            String count = (page + 1) + " / " + pages;
            g.drawString(font, count, x + w - 62 - font.width(count), y + h - 20, Panel.alpha(Panel.MUTED, opacity),
                    false);
        }

        widgets(g, mx, my, delta);
        paintRefresh(g, x + 8, y + Panel.PAGE_FIRST, w - 16, h - Panel.PAGE_FIRST - Panel.FOOTER);
    }
}
