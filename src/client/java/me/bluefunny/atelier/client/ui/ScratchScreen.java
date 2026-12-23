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

final class ScratchScreen extends ManagementPage {
    private List<JsonObject> entries = List.of();
    private List<JsonObject> filtered = List.of();
    private int generation;
    private long refresh;
    private String confirming = "";
    private boolean pending, failed;

    ScratchScreen(Screen parent) {
        super("atelier.scratch.manage", parent, "scratch");
    }
    @Override
    protected void resetPage(boolean switched) {
        confirming = "";
        if (switched) {
            generation++;
            entries = List.of();
            pending = failed = false;
            refresh = 0;
        }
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
        target(args);
        int version = generation;
        pending = true;
        AtelierClient.scratch(args)
                .whenComplete((response, error) -> minecraft.execute(() -> {
                    if (generation != version)
                        return;
                    pending = false;
                    if (!present())
                        return;
                    refresh = System.nanoTime() + 2_000_000_000L;
                    if ("visit".equals(op) && error == null && response != null
                            && Values.flag(response, "allowed", false)) {
                        minecraft.setScreen(null);
                        return;
                    }
                    failed = error != null || response == null || !response.has("entries");
                    if (!failed) {
                        admin = Values.flag(response, "admin", false);
                        var next = new ArrayList<JsonObject>();
                        for (var item : response.getAsJsonArray("entries"))
                            next.add(item.getAsJsonObject());
                        entries = next;
                    } else if (response != null && response.has("allowed")
                            && !Values.flag(response, "allowed", false)) {
                        entries = List.of();
                        admin = false;
                        if (delegated())
                            changeOwner(null);
                        else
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
        if (minecraft.screen == this && !pending && System.nanoTime() >= refresh)
            request("list", "");
    }
    @Override
    protected void init() {
        filtered = search.filter(entries, item -> name(item) + " " + Values.text(item, "agent", "") + " "
                + Values.text(item, "title", "") + " " + Values.required(item, "size"));
        var actions = actions(3, "atelier.scratch.confirm");
        int stride = actions.stride();
        header(entries.size(), stride);
        rows = Math.max(1, (h - 68) / stride);
        pages = Math.max(1, (filtered.size() + rows - 1) / rows);
        page = Math.min(page, pages - 1);
        coordinates = new RegionCoordinates();
        for (int i = page * rows; i < Math.min(filtered.size(), (page + 1) * rows); i++) {
            var entry = filtered.get(i);
            int top = y + 35 + (i % rows) * stride;
            String id = Values.required(entry, "lease");
            String state = Values.required(entry, "state");
            boolean allocated = Values.flag(entry, "allocated", false);
            if (allocated) {
                var box = Values.box(entry);
                coordinates.measure(font, box.min(), box.max());
            }
            int right = x + w - 10;
            int step = actions.step(), removeWidth = actions.remove();
            int buttons = right - removeWidth - 2 * step;
            int actionY = actions.top(top);
            addRenderableWidget(
                    new Row(entry, x + 10, top, actions.stacked() ? w - 20 : buttons - x - 14)).active = allocated;
            addRenderableWidget(Panel.button(buttons, actionY, step - Panel.GAP, Component.translatable("atelier.jump"),
                    () -> request("visit", id))).active = allocated;
            String op = state.equals("frozen") ? "resume" : "freeze";
            addRenderableWidget(Panel.button(buttons + step, actionY, step - Panel.GAP,
                    Component.translatable("atelier.scratch." + op), () -> request(op, id))).active = admin
                            || !Values.flag(entry, "adminFrozen", false);
            boolean armed = id.equals(confirming);
            addRenderableWidget(Panel.button(right - removeWidth, actionY, removeWidth,
                    Component.translatable(armed ? "atelier.scratch.confirm" : "atelier.scratch.destroy"),
                    () -> request("destroy", id)).danger(armed).confirm(armed));
        }
        if (minecraft.level != null && me.bluefunny.atelier.server.ScratchSpace.isScratch(minecraft.level.dimension()))
            addRenderableWidget(Panel.button(x + Panel.INSET, y + h - Panel.FOOTER_Y, Math.min(96, w / 3),
                    Component.translatable("atelier.scratch.back"), () -> {
                        var back = new JsonObject();
                        back.addProperty("op", "back");
                        AtelierClient.scratch(back);
                        minecraft.setScreen(null);
                    }));
        footer();
    }
    @Override
    protected void paint(GuiGraphics g, int mx, int my, float delta) {
        frame(g);
        if (filtered.isEmpty() && !pending && !failed)
            g.drawCenteredString(font,
                    Component.translatable(search.empty() ? "atelier.scratch.empty" : "atelier.search.empty"),
                    x + w / 2, y + h / 2, tint(Panel.MUTED));
        if (!filtered.isEmpty() && !failed) {
            String count = (page + 1) + " / " + pages;
            g.drawString(font, count, x + (w - font.width(count)) / 2, y + h - 20, tint(Panel.MUTED), false);
        }
        boolean visiting = minecraft.level != null
                && me.bluefunny.atelier.server.ScratchSpace.isScratch(minecraft.level.dimension());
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
        paintRefresh(g, x + 5, y + Panel.HEADER, w - 10, h - Panel.HEADER - Panel.FOOTER);
    }
    private static String name(JsonObject item) {
        return Component.translatable("atelier.scratch.name", item.get("number").getAsInt()).getString()
                + "  " + Values.required(item, "player");
    }
    private final class Row extends Button {
        private final JsonObject entry;
        private final String label, remaining, link;
        Row(JsonObject entry, int left, int top, int width) {
            super(left, top, width, Panel.ITEM, Component.literal(name(entry)),
                    btn -> request("visit", Values.required(entry, "lease")), DEFAULT_NARRATION);
            this.entry = entry;
            label = Component.translatable("atelier.scratch." + Values.required(entry, "state")).getString();
            remaining = "~" + entry.get("remaining").getAsInt() + "s";
            link = me.bluefunny.atelier.client.DraftLabel.fit(entry, font, Integer.MAX_VALUE);
            measureStatus(label, remaining);
        }

        @Override
        protected void renderWidget(GuiGraphics g, int mx, int my, float delta) {
            int left = getX(), top = getY(), right = left + getWidth();
            String state = Values.required(entry, "state");
            int accent = tint(switch (state) {
                case "running" -> Panel.GREEN;
                case "halted" -> Panel.RED;
                case "frozen", "waiting_space" -> Panel.WARN;
                default -> Panel.AQUA;
            });
            Panel.listItem(g, left, top, right - left, isHoveredOrFocused(), state.equals("ready") ? 0 : accent,
                    opacity);
            int end = metadata(g, this, mx, my, accent, label, remaining, link, entry);
            int space = Math.max(1, end - left - 14);
            g.drawString(font, Panel.fit(font, name(entry), space), left + 7, top + 3, tint(Panel.INK), false);
            if (active) {
                var box = Values.box(entry);
                coordinates.draw(g, font, box.min(), box.max(), left + 7, top + 15, space, opacity);
            } else
                g.drawString(font, Panel.fit(font, Values.required(entry, "size"), space), left + 7, top + 15,
                        tint(Panel.MUTED), false);
        }
    }
}
