package me.bluefunny.atelier.client.ui;

import java.util.ArrayList;
import java.util.List;

import com.google.gson.JsonObject;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.protocol.Values;

final class ScratchScreen extends Window {
    private final ManagementSearch search = new ManagementSearch();
    private List<JsonObject> entries = List.of();
    private List<JsonObject> filtered = List.of();
    private int x, y, w, h, page, pages, rows;
    private RegionCoordinates coordinates;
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
                    boolean searching = getFocused() instanceof Panel.Field;
                    rebuildWidgets();
                    if (searching)
                        setFocused(children().stream().filter(Panel.Field.class::isInstance).findFirst().orElse(null));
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
        filtered = search.filter(entries, item -> name(item) + " " + Values.required(item, "lease") + " "
                + Values.text(item, "title", "") + " " + Values.required(item, "size"));
        boolean stacked = w < 385;
        int stride = stacked ? 54 : 31;
        rows = Math.max(1, (h - 61) / stride);
        pages = Math.max(1, (filtered.size() + rows - 1) / rows);
        page = Math.min(page, pages - 1);
        coordinates = new RegionCoordinates();
        for (int i = page * rows; i < Math.min(filtered.size(), (page + 1) * rows); i++) {
            var entry = filtered.get(i);
            int top = y + 31 + (i % rows) * stride;
            String id = Values.required(entry, "lease");
            String state = Values.required(entry, "state");
            boolean disabled = state.equals("disabled");
            boolean allocated = Values.flag(entry, "allocated", false);
            if (allocated) {
                var box = Values.box(entry);
                coordinates.measure(font, box.min(), box.max());
            }
            int right = x + w - 10;
            int confirmWidth = font.width(Component.translatable("atelier.scratch.confirm")) + 14;
            int step = stacked ? Math.min((w - 20) / 3, (w - 20 - confirmWidth) / 2) : 51;
            int removeWidth = Math.max(step, confirmWidth);
            int buttons = right - removeWidth - 2 * step;
            int actionY = top + (stacked ? 28 : 4);
            addRenderableWidget(new Row(entry, x + 10, top, stacked ? w - 20 : buttons - x - 14)).active = allocated;
            addRenderableWidget(Panel.button(buttons, actionY, step - 3, Component.translatable("atelier.jump"),
                    () -> request("visit", id))).active = allocated;
            String op = disabled || state.equals("frozen") ? "resume" : "freeze";
            addRenderableWidget(Panel.button(buttons + step, actionY, step - 3,
                    Component.translatable("atelier.scratch." + op), () -> request(op, id))).active = !disabled;
            boolean armed = id.equals(confirming);
            addRenderableWidget(Panel.button(right - removeWidth, actionY, removeWidth,
                    Component.translatable(armed ? "atelier.scratch.confirm" : "atelier.scratch.destroy"),
                    () -> request("destroy", id)).danger(armed).confirm(armed));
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
        if (filtered.isEmpty() && !pending)
            g.drawCenteredString(font,
                    Component.translatable(search.empty() ? "atelier.scratch.empty" : "atelier.search.empty"),
                    x + w / 2, y + h / 2, tint(Panel.MUTED));
        if (!filtered.isEmpty() && !failed) {
            String count = (page + 1) + " / " + pages;
            g.drawString(font, count, x + (w - font.width(count)) / 2, y + h - 20, tint(Panel.MUTED), false);
        }
        boolean visiting = minecraft.level != null
                && minecraft.level.dimension() == me.bluefunny.atelier.server.ScratchSpace.KEY;
        if (failed || !visiting && !filtered.isEmpty()) {
            String tip = Component.translatable(failed ? "atelier.scratch.failed" : "atelier.fast").getString();
            int left = visiting ? x + 115 : x + 11;
            int available = failed ? x + w - left - 65 : w / 2 - 35;
            float scale = Math.min(1f, available / (float) font.width(tip));
            g.pose().pushMatrix();
            g.pose().translate(left, y + h - 20).scale(scale);
            g.drawString(font, tip, 0, 0, tint(failed ? Panel.RED : Panel.MUTED), false);
            g.pose().popMatrix();
        }
        widgets(g, mx, my, delta);
        paintRefresh(g, x + 5, y + 31, w - 10, h - 61);
    }
    private static String name(JsonObject item) {
        return Component.translatable("atelier.scratch.name", item.get("number").getAsInt()).getString()
                + "  " + Values.required(item, "player");
    }
    private final class Row extends Button {
        private final JsonObject entry;
        Row(JsonObject entry, int left, int top, int width) {
            super(left, top, width, 28, Component.literal(name(entry)),
                    btn -> request("visit", Values.required(entry, "lease")), DEFAULT_NARRATION);
            this.entry = entry;
        }

        @Override
        protected void renderWidget(GuiGraphics g, int mx, int my, float delta) {
            int left = getX(), top = getY(), right = left + getWidth();
            String state = Values.required(entry, "state");
            int accent = tint(switch (state) {
                case "running" -> Panel.GREEN;
                case "halted" -> Panel.RED;
                case "disabled", "frozen", "waiting_space" -> Panel.WARN;
                default -> Panel.AQUA;
            });
            if (!state.equals("ready") || isHoveredOrFocused()) {
                g.fill(left, top, right, top + 28, tint(isHoveredOrFocused() ? 0xbb274655 : 0x70254656));
                g.fill(left, top, left + 2, top + 28, accent);
            }
            int end = right - 20;
            if (active)
                Panel.Icon.NEXT.draw(g, right - 10, top + 14, tint(isHoveredOrFocused() ? Panel.AQUA : Panel.MUTED));
            String badge = Component.translatable("atelier.scratch." + state).getString() + "  ~"
                    + entry.get("remaining").getAsInt() + "s";
            String linked = Panel.fit(font, Values.text(entry, "title", ""), Math.max(0, (end - left) / 3 - 14));
            g.drawString(font, badge, end - font.width(badge), top + (linked.isEmpty() ? 10 : 4), accent, false);
            if (!linked.isEmpty()) {
                int pos = end - font.width(linked);
                Panel.Icon.LINK.draw(g, pos - 9, top + 20, tint(Panel.MUTED));
                g.drawString(font, linked, pos, top + 16, tint(Panel.MUTED), false);
            }
            end -= Math.max(font.width(badge), linked.isEmpty() ? 0 : font.width(linked) + 16);
            int space = Math.max(1, end - left - 14);
            g.drawString(font, Panel.fit(font, name(entry), space), left + 7, top + 4, tint(Panel.INK), false);
            if (active) {
                var box = Values.box(entry);
                coordinates.draw(g, font, box.min(), box.max(), left + 7, top + 16, space, opacity);
            } else
                g.drawString(font, Values.required(entry, "size"), left + 7, top + 16, tint(Panel.MUTED), false);
        }
    }
}
