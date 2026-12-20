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
    private final Consumer<ManagementPage.Owner> choose;
    private final String kind;
    private final ManagementSearch search = new ManagementSearch();
    private List<ManagementPage.Owner> online = List.of();
    private List<ManagementPage.Owner> visible = List.of();
    private int x, y, w, h, page, pages;
    private long refresh;
    private boolean pending, failed;

    ManagedPlayers(ManagementPage parent, String kind, Consumer<ManagementPage.Owner> choose) {
        super(Component.translatable("atelier.management.players"), parent);
        this.kind = kind;
        this.choose = choose;
    }

    @Override
    protected void update() {
        if (pending || minecraft.screen != this || System.nanoTime() < refresh)
            return;
        pending = true;
        var request = new JsonObject();
        request.addProperty("op", "players");
        request.addProperty("kind", kind);
        AtelierClient.management(request).whenComplete((reply, error) -> minecraft.execute(() -> {
            pending = false;
            if (!present())
                return;
            refresh = System.nanoTime() + 3_000_000_000L;
            failed = error != null || reply == null || !reply.has("players");
            var next = new ArrayList<ManagementPage.Owner>();
            if (!failed)
                for (var val : reply.getAsJsonArray("players")) {
                    var player = val.getAsJsonObject();
                    next.add(new ManagementPage.Owner(Values.id(player, "id"), Values.required(player, "name")));
                }
            if (!next.equals(online)) {
                online = next;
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
        w = Math.min(width - 16, 330);
        h = Math.min(height - 16, 238);
        place(w, h);
        addRenderableWidget(search.field(this, font, x + w / 2, y + 5, w / 2 - 34, () -> {
            page = 0;
            rebuildWidgets();
        }));
        addRenderableWidget(Panel.icon(x + w - 27, y + 5, "screen.atelier.close", Panel.Icon.CLOSE, this::onClose));
        var filtered = search.filter(online, ManagementPage.Owner::name).stream()
                .filter(owner -> minecraft.player != null && !owner.id().equals(minecraft.player.getUUID())).toList();
        int rows = Math.max(1, (h - 61) / 28);
        pages = Math.max(1, (filtered.size() + rows - 1) / rows);
        page = Math.min(page, pages - 1);
        visible = filtered.subList(page * rows, Math.min((page + 1) * rows, filtered.size()));
        for (int i = 0; i < visible.size(); i++) {
            var row = visible.get(i);
            addRenderableWidget(
                    Panel.button(x + w - 82, y + 34 + i * 28, 72, Component.translatable("atelier.management.view"),
                            () -> select(row)));
        }
        addRenderableWidget(Panel.button(x + 10, y + h - 26, 112, Component.translatable("atelier.management.self"),
                () -> select(null)));
        if (pages > 1) {
            addRenderableWidget(Panel.icon(x + w - 58, y + h - 26, "atelier.previous", Panel.Icon.BACK,
                    () -> move(-1))).active = page > 0;
            addRenderableWidget(Panel.icon(x + w - 32, y + h - 26, "atelier.next", Panel.Icon.NEXT,
                    () -> move(1))).active = page + 1 < pages;
        }
    }
    private void move(int delta) {
        page = Math.clamp(page + delta, 0, pages - 1);
        rebuildWidgets();
    }
    @Override
    protected boolean scroll(double mx, double my, double dx, double dy) {
        move(-(int) Math.signum(dy));
        return true;
    }
    @Override
    protected void paint(GuiGraphics g, int mx, int my, float delta) {
        Panel.frame(g, x, y, w, h, opacity);
        g.drawString(font, title, x + 12, y + 11, tint(Panel.AQUA), false);
        if (visible.isEmpty() && !pending)
            g.drawCenteredString(font, Component.translatable(failed
                    ? "atelier.management.failed"
                    : search.empty() ? "atelier.management.empty" : "atelier.search.empty"), x + w / 2, y + h / 2 - 4,
                    tint(Panel.MUTED));
        for (int i = 0; i < visible.size(); i++) {
            var row = visible.get(i);
            int top = y + 31 + i * 28;
            var connection = minecraft.getConnection();
            var info = connection == null ? null : connection.getPlayerInfo(row.id());
            g.fill(x + 10, top, x + w - 85, top + 26, tint(0x70254656));
            if (info != null)
                PlayerFaceRenderer.draw(g, info.getSkin(), x + 15, top + 5, 16, tint(0xffffffff));
            g.drawString(font, Panel.fit(font, row.name(), w - 130), x + 37, top + 9, tint(Panel.INK), false);
        }
        widgets(g, mx, my, delta);
    }
}
