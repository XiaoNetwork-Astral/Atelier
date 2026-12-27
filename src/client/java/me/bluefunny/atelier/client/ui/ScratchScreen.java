package me.bluefunny.atelier.client.ui;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import com.google.gson.JsonObject;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.DraftLabel;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.server.ScratchSpace;

final class ScratchScreen extends ManagementPage {
    private List<JsonObject> entries = List.of();
    private List<JsonObject> filtered = List.of();
    private int generation;
    private long refresh;
    private String confirming = "";
    private boolean pending;
    private boolean mayVisit;
    private boolean failed;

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
        if (pending) {
            return;
        }
        if (op.equals("destroy") && !id.equals(confirming)
                && !Minecraft.getInstance().hasShiftDown()) {
            confirming = id;
            rebuildWidgets();
            return;
        }

        confirming = "";
        var args = new JsonObject();
        args.addProperty("op", op);
        if (!id.isEmpty()) {
            args.addProperty("lease", id);
        }

        target(args);
        int version = generation;
        pending = true;
        AtelierClient.scratch(args)
                .whenComplete((response, error) -> minecraft.execute(() -> {
                    if (generation != version) {
                        return;
                    }

                    pending = false;
                    if (!present()) {
                        return;
                    }
                    refresh = System.nanoTime() + 2_000_000_000L;
                    if ("visit".equals(op) && error == null && response != null
                            && Values.flag(response, "allowed", false)) {
                        minecraft.gui.setScreen(null);
                        return;
                    }

                    failed = error != null || response == null || !response.has("entries");
                    if (!failed) {
                        admin = Values.flag(response, "admin", false);
                        mayVisit = Values.flag(response, "mayVisit", true);
                        var next = new ArrayList<JsonObject>();
                        for (var item : response.getAsJsonArray("entries")) {
                            next.add(item.getAsJsonObject());
                        }

                        next.sort(Comparator.comparingInt(row -> row.get("group").getAsInt()));
                        entries = next;
                    } else if (response != null && response.has("allowed")
                            && !Values.flag(response, "allowed", false)) {
                        entries = List.of();
                        admin = false;
                        if (delegated()) {
                            changeOwner(null);
                        } else {
                            onClose();
                        }

                        return;
                    }
                    boolean searching = getFocused() instanceof Panel.Field;
                    rebuildWidgets();
                    if (searching) {
                        setFocused(children().stream().filter(Panel.Field.class::isInstance).findFirst().orElse(null));
                    }
                }));
    }

    @Override
    protected void update() {
        if (minecraft.gui.screen() == this && !pending && System.nanoTime() >= refresh) {
            request("list", "");
        }
    }

    @Override
    protected void init() {
        filtered = search.filter(entries, item -> name(item) + " " + Values.text(item, "agent", "") + " "
                + Values.text(item, "title", "") + " " + Values.required(item, "size"));
        layoutActions(3);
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

            var row = new Row(entry, x + Panel.INSET, top, actions.rowWidth(w - 2 * Panel.INSET));
            addRenderableWidget(row).active = allocated && mayVisit;
            var jump = Panel.action(Component.translatable("atelier.jump"), b -> request("visit", id));
            jump.active = row.active;
            boolean frozen = state.equals("frozen");
            String op = frozen ? "resume" : "freeze";
            var edit = Panel.icon(0, 0, "atelier.scratch." + op, frozen ? Panel.Icon.PLAY : Panel.Icon.PAUSE,
                    () -> request(op, id));
            edit.active = admin || !Values.flag(entry, "adminFrozen", false);
            boolean armed = id.equals(confirming);
            var remove = Panel.removal(armed ? "atelier.scratch.confirm" : "atelier.scratch.destroy", armed, false,
                    () -> request("destroy", id));
            actionBar(top, jump, edit, remove, null);
        }

        if (minecraft.level != null
                && ScratchSpace.isScratch(minecraft.level.dimension())) {
            addRenderableWidget(Panel.button(x + Panel.INSET, y + h - Panel.FOOTER_Y, Math.min(96, w / 3),
                    Component.translatable("atelier.scratch.back"), () -> {
                        var back = new JsonObject();
                        back.addProperty("op", "back");
                        AtelierClient.scratch(back);
                        minecraft.gui.setScreen(null);
                    }));
        }

        footer();
    }

    @Override
    protected void paint(GuiGraphicsExtractor g, int mx, int my, float delta) {
        frame(g);
        if (filtered.isEmpty() && !pending && !failed) {
            g.centeredText(font,
                    Component.translatable(search.empty() ? "atelier.scratch.empty" : "atelier.search.empty"),
                    x + w / 2, y + h / 2, tint(Panel.MUTED));
        }

        if (!filtered.isEmpty() && !failed) {
            String count = (page + 1) + " / " + pages;
            g.text(font, count, x + (w - font.width(count)) / 2, y + h - 20, tint(Panel.MUTED), false);
        }
        boolean visiting = minecraft.level != null
                && ScratchSpace.isScratch(minecraft.level.dimension());
        if (failed || !visiting && !filtered.isEmpty()) {
            String tip = Component.translatable(failed ? "atelier.scratch.failed" : "atelier.fast").getString();
            int left = visiting ? x + 115 : x + 11;
            int available = failed ? x + w - left - 65 : w / 2 - 35;
            float scale = Math.min(1f, available / (float) font.width(tip));
            g.pose().pushMatrix();
            g.pose().translate(left, y + h - 20).scale(scale);
            g.text(font, tip, 0, 0, tint(failed ? Panel.RED : Panel.MUTED), false);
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
        private final String label;
        private final String link;
        private final String queue;

        Row(JsonObject entry, int left, int top, int width) {
            super(left, top, width, Panel.ITEM, Component.literal(name(entry)),
                    btn -> request("visit", Values.required(entry, "lease")), DEFAULT_NARRATION);
            this.entry = entry;
            label = Component.translatable("atelier.scratch." + Values.required(entry, "state")).getString();
            link = DraftLabel.fit(entry, font, Integer.MAX_VALUE);
            boolean waiting = !Values.flag(entry, "allocated", false);
            queue = waiting && "frozen".equals(Values.required(entry, "state"))
                    ? Component.translatable("atelier.scratch.waiting_space").getString()
                    : "";
            measureStatus(label, queue);
        }

        @Override
        protected void extractContents(GuiGraphicsExtractor g, int mx, int my, float delta) {
            int left = getX();
            int top = getY();
            String state = Values.required(entry, "state");
            int accent = tint(switch (state) {
                case "running" -> Panel.GREEN;
                case "halted" -> Panel.RED;
                case "frozen", "waiting_space" -> Panel.WARN;
                default -> Panel.AQUA;
            });

            boolean armed = confirming.equals(Values.required(entry, "lease"));
            listItem(g, this, armed, state.equals("ready") ? 0 : accent);
            int end = armed
                    ? prompt(g, this, "atelier.scratch.confirm")
                    : metadata(g, this, mx, my, accent, label, queue, link, entry);
            int space = Math.max(1, end - left - 14);
            rowName(g, this, name(entry), end, mx, my);
            if (Values.flag(entry, "allocated", false)) {
                var box = Values.box(entry);
                coordinates.draw(g, font, box.min(), box.max(), left + 7, top + 15, space, opacity);
            } else {
                g.text(font, Panel.fit(font, Values.required(entry, "size"), space), left + 7, top + 15,
                        tint(Panel.MUTED), false);
            }
        }
    }
}
