package me.bluefunny.atelier.client.ui;

import java.util.ArrayList;
import java.util.List;

import com.google.gson.JsonObject;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.protocol.Values;

final class ScratchScreen extends Window {
    private final ManagementSearch search = new ManagementSearch();
    private List<JsonObject> entries = List.of();
    private List<JsonObject> filtered = List.of();
    private int x, y, w, h, page, pages, rows;
    private long refresh;
    private String confirming = "";
    private boolean pending, failed;

    ScratchScreen(Screen parent) {
        super(Component.translatable("atelier.scratch.manage"), parent);
    }
    @Override
    protected void positioned(int left, int top) {
        x = left;
        y = top;
    }

    private void request(String op, String id) {
        if (pending)
            return;
        if (op.equals("destroy") && !id.equals(confirming) && !Screen.hasShiftDown()) {
            confirming = id;
            rebuildWidgets();
            return;
        }
        confirming = "";
        var args = new JsonObject();
        args.addProperty("op", op);
        if (!id.isEmpty())
            args.addProperty("lease", id);
        pending = true;
        AtelierClient.scratch(args)
                .whenComplete((response, error) -> minecraft.execute(() -> {
                    pending = false;
                    if (minecraft.screen != this)
                        return;
                    refresh = System.nanoTime() + 2_000_000_000L;
                    if ("visit".equals(op) && error == null && response != null
                            && Values.flag(response, "allowed", false)) {
                        minecraft.setScreen(null);
                        return;
                    }
                    failed = error != null || response == null || !response.has("entries");
                    if (!failed) {
                        var next = new ArrayList<JsonObject>();
                        for (var item : response.getAsJsonArray("entries"))
                            next.add(item.getAsJsonObject());
                        entries = next;
                    } else if (response != null && response.has("allowed")
                            && !Values.flag(response, "allowed", false)) {
                        entries = List.of();
                        onClose();
                        return;
                    }
                    rebuildWidgets();
                }));
    }
    @Override
    protected void update() {
        if (!pending && confirming.isEmpty() && System.nanoTime() >= refresh)
            request("list", "");
    }
    @Override
    protected void init() {
        w = Math.min(450, width - 16);
        h = Math.min(252, height - 16);
        place(w, h);
        addRenderableWidget(search.field(this, font, x + w / 2, y + 5, w / 2 - 34, () -> {
            page = 0;
            confirming = "";
            rebuildWidgets();
        }));
        addRenderableWidget(Panel.icon(x + w - 27, y + 5, "screen.atelier.close", Panel.Icon.CLOSE, this::onClose));
        filtered = search.filter(entries,
                item -> Values.required(item, "player") + " " + Values.required(item, "lease"));
        rows = Math.max(1, (h - 62) / 49);
        pages = Math.max(1, (filtered.size() + rows - 1) / rows);
        page = Math.min(page, pages - 1);
        for (int i = page * rows; i < Math.min(filtered.size(), (page + 1) * rows); i++) {
            var entry = filtered.get(i);
            int top = y + 49 + (i % rows) * 49;
            String id = Values.required(entry, "lease");
            boolean frozen = Values.required(entry, "state").equals("frozen");
            int stride = (w - 22) / 3;
            addRenderableWidget(Panel.button(x + 11, top, stride - 3, Component.translatable("atelier.scratch.visit"),
                    () -> request("visit", id))).active = Values.flag(entry, "allocated", false);
            String op = frozen ? "resume" : "freeze";
            addRenderableWidget(
                    Panel.button(x + 11 + stride, top, stride - 3, Component.translatable("atelier.scratch." + op),
                            () -> request(op, id)));
            boolean armed = id.equals(confirming);
            addRenderableWidget(Panel.button(x + 11 + 2 * stride, top, stride - 3,
                    Component.translatable(armed ? "atelier.scratch.confirm" : "atelier.scratch.destroy"),
                    () -> request("destroy", id)).danger(true).confirm(armed));
        }
        if (minecraft.level != null && minecraft.level.dimension() == me.bluefunny.atelier.server.ScratchSpace.KEY)
            addRenderableWidget(Panel.button(x + 11, y + h - 26, Math.min(96, w / 3),
                    Component.translatable("atelier.scratch.back"), () -> {
                        var back = new JsonObject();
                        back.addProperty("op", "back");
                        AtelierClient.scratch(back);
                        minecraft.setScreen(null);
                    }));
        if (pages > 1) {
            addRenderableWidget(Panel.icon(x + w - 58, y + h - 26, "atelier.previous", Panel.Icon.BACK,
                    () -> move(-1))).active = page > 0;
            addRenderableWidget(Panel.icon(x + w - 32, y + h - 26, "atelier.next", Panel.Icon.NEXT,
                    () -> move(1))).active = page + 1 < pages;
        }
    }
    private void move(int delta) {
        if (page + delta < 0 || page + delta >= pages)
            return;
        page += delta;
        confirming = "";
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
        Panel.frame(g, x, y, w, h, opacity);
        g.drawString(font, title, x + 12, y + 11, tint(Panel.AQUA), false);
        for (int i = page * rows; i < Math.min(filtered.size(), (page + 1) * rows); i++) {
            var entry = filtered.get(i);
            int top = y + 34 + (i % rows) * 49;
            var state = Values.required(entry, "state");
            String badge = Component.translatable("atelier.scratch." + state).getString() + "  "
                    + entry.get("remaining").getAsInt() + "s";
            int right = x + w - 14 - font.width(badge);
            String label = Values.required(entry, "player") + "  #" + Values.required(entry, "lease").substring(0, 6)
                    + "   " + Values.required(entry, "size");
            g.drawString(font, Panel.fit(font, label, right - x - 22), x + 13, top, tint(Panel.INK), false);
            g.drawString(font, badge, right, top, tint(state.equals("halted") ? Panel.RED : Panel.AQUA), false);
        }
        if (filtered.isEmpty() && !pending)
            g.drawCenteredString(font,
                    Component.translatable(search.empty() ? "atelier.scratch.empty" : "atelier.search.empty"),
                    x + w / 2, y + h / 2, tint(Panel.MUTED));
        if (failed)
            g.drawString(font, Component.translatable("atelier.scratch.failed"), x + w / 2 - 34, y + h - 19,
                    tint(Panel.RED),
                    false);
        else if (pages > 1)
            g.drawCenteredString(font, (page + 1) + " / " + pages, x + w / 2, y + h - 19, tint(Panel.MUTED));
        widgets(g, mx, my, delta);
    }
}
