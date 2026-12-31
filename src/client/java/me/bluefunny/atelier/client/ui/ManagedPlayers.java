package me.bluefunny.atelier.client.ui;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import com.google.gson.JsonObject;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.PlayerFaceRenderer;
import net.minecraft.network.chat.Component;

import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.protocol.Values;

final class ManagedPlayers extends Window {
    private final ManagementPage parent;
    private final Consumer<ManagementPage.Owner> choose;
    private final String kind;
    private final ManagementSearch search = new ManagementSearch();
    private List<ManagementPage.Owner> players = List.of();
    private List<ManagementPage.Owner> visible = List.of();
    private int x;
    private int y;
    private int w;
    private int h;
    private int page;
    private int pages;
    private long refresh;
    private boolean pending;
    private boolean failed;
    private boolean paged;

    ManagedPlayers(ManagementPage parent, String kind, Consumer<ManagementPage.Owner> choose) {
        super(Component.translatable("atelier.management.players"), parent);
        this.parent = parent;
        this.kind = kind;
        this.choose = choose;
    }

    @Override
    protected Object windowTarget() {
        return parent;
    }

    @Override
    protected void update() {
        if (pending || minecraft.screen != this || System.nanoTime() < refresh) {
            return;
        }

        pending = true;
        var request = new JsonObject();
        request.addProperty("op", "players");
        request.addProperty("kind", kind);
        AtelierClient.management(request).whenComplete((reply, error) -> minecraft.execute(() -> {
            pending = false;
            if (!present()) {
                return;
            }

            refresh = System.nanoTime() + 3_000_000_000L;
            failed = error != null || reply == null || !reply.has("players");
            var next = new ArrayList<ManagementPage.Owner>();
            if (!failed) {
                for (var val : reply.getAsJsonArray("players")) {
                    var player = val.getAsJsonObject();
                    next.add(new ManagementPage.Owner(Values.id(player, "id"), Values.required(player, "name"),
                            !kind.equals("selection") || Values.flag(player, "online", true)));
                }
            }

            if (!next.equals(players)) {
                players = next;
                rebuildWidgets();
            }
        }));
    }

    @Override
    protected void positioned(int left, int top) {
        x = left;
        y = top;
    }

    private void select(ManagementPage.Owner owner) {
        dismiss(false);
        choose.accept(owner);
    }

    @Override
    protected void init() {
        w = Math.min(284, Panel.windowWidth(width));
        var others = players.stream()
                .filter(owner -> minecraft.player != null && !owner.id().equals(minecraft.player.getUUID())).toList();
        h = Panel.listHeight(Panel.windowHeight(height), others.size(), Panel.ITEM_STEP);
        int rows = Math.max(1, (h - 68) / Panel.ITEM_STEP);
        paged = others.size() > rows;
        if (!paged) {
            h -= Panel.FOOTER - Panel.GAP;
        }

        place(w, h);
        addRenderableWidget(
                search.field(this, font, x + w / 2, y + Panel.HEADER_Y, w - w / 2 - Panel.ICON_END - Panel.GAP, () -> {
                    page = 0;
                    rebuildWidgets();
                }));
        addRenderableWidget(Panel.icon(x + w - Panel.ICON_END, y + Panel.HEADER_Y, "screen.atelier.close",
                Panel.Icon.CLOSE, this::onClose));
        var filtered = search.filter(others, ManagementPage.Owner::name);
        pages = Math.max(1, (filtered.size() + rows - 1) / rows);
        page = Math.min(page, pages - 1);
        visible = filtered.subList(page * rows, Math.min((page + 1) * rows, filtered.size()));

        for (int i = 0; i < visible.size(); i++) {
            var row = visible.get(i);
            String key = row.online() ? "atelier.management.view" : "atelier.management.offline";
            addRenderableWidget(Panel.action(Component.literal(row.name()), b -> select(row))
                    .aligned().inset(28).value(Component.translatable(key).getString()).arrow()
                    .bounds(x + Panel.INSET, y + 35 + i * Panel.ITEM_STEP, w - 2 * Panel.INSET, Panel.ITEM));
        }

        if (pages > 1) {
            addRenderableWidget(Panel.icon(x + w - Panel.ICON_END - Panel.STEP, y + h - Panel.FOOTER_Y,
                    "atelier.previous", Panel.Icon.BACK,
                    () -> move(-1))).active = page > 0;
            addRenderableWidget(
                    Panel.icon(x + w - Panel.ICON_END, y + h - Panel.FOOTER_Y, "atelier.next", Panel.Icon.NEXT,
                            () -> move(1))).active = page + 1 < pages;
        }
    }

    private void move(int delta) {
        if (page + delta < 0 || page + delta >= pages) {
            return;
        }
        page += delta;
        refreshContent();
        rebuildWidgets();
    }

    @Override
    protected boolean scroll(double mx, double my, double dx, double dy) {
        move(-(int) Math.signum(dy));
        return true;
    }

    @Override
    protected void paint(GuiGraphics g, int mx, int my, float delta) {
        frame(g, x, y, w, h, opacity);
        if (paged) {
            Panel.divisions(g, x, y, w, h, opacity);
        } else {
            Panel.page(g, x, y + Panel.HEADER, w, h - Panel.HEADER, opacity);
        }

        Panel.Icon.PEOPLE.draw(g, x + 16, y + 15, tint(Panel.AQUA));
        g.drawString(font, Panel.fit(font, title.getString(), w / 2 - 34), x + 30, y + 11, tint(Panel.INK), false);
        if (pages > 1) {
            String count = (page + 1) + " / " + pages;
            g.drawString(font, count, x + (w - font.width(count)) / 2, y + h - 20, tint(Panel.MUTED), false);
        }

        widgets(g, mx, my, delta);
        int body = h - Panel.HEADER - (paged ? Panel.FOOTER : Panel.GAP);
        if (visible.isEmpty() && !pending) {
            var message = Component.translatable(failed
                    ? "atelier.management.failed"
                    : search.empty() ? "atelier.management.empty" : "atelier.search.empty");
            g.drawString(font, message, x + (w - font.width(message)) / 2, y + Panel.HEADER + body / 2 - 4,
                    tint(failed ? Panel.RED : Panel.MUTED), false);
        }

        for (int i = 0; i < visible.size(); i++) {
            var row = visible.get(i);
            int top = y + 35 + i * Panel.ITEM_STEP;
            var connection = minecraft.getConnection();
            var info = !row.online() || connection == null ? null : connection.getPlayerInfo(row.id());
            if (info != null) {
                g.setColor(1, 1, 1, (tint(0xffffffff) >>> 24) / 255f);
                try {
                    PlayerFaceRenderer.draw(g, info.getSkin(), x + 15, top + 5, 16);
                } finally {
                    g.setColor(1, 1, 1, 1);
                }
            } else {
                Panel.Icon.PEOPLE.draw(g, x + 23, top + Panel.ITEM / 2, tint(Panel.MUTED));
            }
        }

        paintRefresh(g, x + 5, y + Panel.HEADER, w - 10, body);
    }
}
