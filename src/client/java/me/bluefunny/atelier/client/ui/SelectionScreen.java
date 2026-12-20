package me.bluefunny.atelier.client.ui;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import com.google.gson.JsonObject;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import me.bluefunny.atelier.client.Anchors;
import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.SelectionPanelData;
import me.bluefunny.atelier.protocol.Values;

public final class SelectionScreen extends ManagementPage {
    private final Anchors anchors;
    private final Consumer<String> insert;
    private final Map<Integer, JsonObject> remote = new LinkedHashMap<>();
    private long refresh;
    private int generation;
    private boolean loading, submitting;
    private java.util.List<Integer> locked = List.of();
    private int confirming;
    private boolean visiting;
    private String error = "";
    private List<Anchors.Anchor> entries = List.of();

    public SelectionScreen(Screen parent, Anchors anchors, Consumer<String> insert) {
        super("atelier.selections", parent, "selection");
        this.anchors = anchors;
        this.insert = insert;
    }

    @Override
    protected void resetPage(boolean switched) {
        generation++;
        error = "";
        confirming = 0;
        if (switched) {
            var details = find(SelectionDetails.class);
            if (details != null && details.delegated())
                details.dismiss(false);
        }
        if (switched || delegated()) {
            remote.clear();
            refresh = 0;
        }
    }

    @Override
    protected void init() {
        header();
        boolean stacked = w < 385;
        entries = filtered();
        locked = lockedIds();
        if (locked.contains(confirming))
            confirming = 0;
        boolean badges = entries.stream().anyMatch(Anchors.Anchor::ai);
        int stride = (stacked ? 54 : 31) + (badges ? 21 : 0);
        rows = Math.max(1, (h - 61) / stride);

        if (delegated())
            rows = Math.min(16, Math.max(1, (h - 61) / (stacked ? 75 : 52)));
        else
            pages = (entries.size() + rows - 1) / rows;
        page = Math.clamp(page, 0, Math.max(0, pages - 1));
        coordinates = new RegionCoordinates(font, entries);
        boolean references = !delegated() && insert != null && find(AtelierScreen.class) != null;
        int offset = delegated() ? 0 : page * rows;
        var visible = new LinkedHashMap<Integer, Row>();
        for (int i = offset; i < Math.min(entries.size(), offset + rows); i++) {
            var a = entries.get(i);
            int top = y + 31 + (badges ? 16 : 0) + (i - offset) * stride;
            boolean canInsert = references && anchors.here(a) && !anchors.hidden(a.bounds());
            Row parent = visible.get(parent(a));
            int inset = parent == null ? 0 : parent.getX() + 15 - (x + 10);
            // A page may begin halfway down a tree. Never sacrifice the row to off-page indentation.
            if (inset > 30 || w - inset < 260) {
                parent = null;
                inset = 0;
            }
            int right = x + w - 10;
            int count = references ? 4 : 3;
            int step = stacked
                    ? Math.min((w - 20 - inset) / count,
                            (w - 34 - inset - font.width(Component.translatable("atelier.remove_confirm")))
                                    / (count - 1))
                    : 51;
            int removeWidth = Math.max(step, font.width(Component.translatable("atelier.remove_confirm")) + 14);
            int buttons = right - removeWidth - step * (count - 1);
            int actionY = top + (stacked ? 28 : 4);
            var row = new Row(a, parent, x + 10 + inset, top, (stacked ? w - 20 : buttons - x - 14) - inset);
            visible.put(a.id(), addRenderableWidget(row));
            int start = references ? buttons + step : buttons;
            addRenderableWidget(Panel.button(start, actionY, step - 3, Component.translatable("atelier.jump"),
                    () -> visit(a))).active = !visiting;
            addRenderableWidget(Panel.button(start + step, actionY, step - 3, Component.translatable("atelier.rename"),
                    () -> details(a, true)));
            boolean pending = confirming == a.id();
            addRenderableWidget(Panel.button(right - removeWidth, actionY, removeWidth,
                    Component.translatable(locked(a)
                            ? "atelier.locked"
                            : pending ? "atelier.remove_confirm" : "atelier.remove"),
                    () -> remove(a)))
                    .danger(pending).confirm(pending).active = !locked(a);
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
        footer();
    }

    private int parent(Anchors.Anchor a) {
        return delegated() ? Values.integer(remote.get(a.id()), "parent", 0, 0, Integer.MAX_VALUE) : anchors.parent(a);
    }
    private String parentCaption(Anchors.Anchor a) {
        int id = parent(a);
        if (id == 0)
            return "";
        var data = remote.get(a.id());
        var ancestor = delegated() ? null : anchors.find(id);
        String name = delegated() ? Values.text(data, "parentTitle", "") : ancestor == null ? "" : ancestor.title();
        int depth = delegated() ? Values.integer(data, "depth", 0, 0, 8) : anchors.depth(a);
        return name.isEmpty() ? "" : Component.translatable("atelier.region.upstream", depth, name).getString();
    }

    private boolean locked(Anchors.Anchor a) {
        return delegated() ? Values.flag(remote.get(a.id()), "locked", true) : anchors.locked(a);
    }
    private List<Anchors.Anchor> filtered() {
        if (delegated())
            return remote.values().stream().map(SelectionPanelData::unpack).toList();
        return search.filter(anchors.managed(), SelectionPanelData::search);
    }
    private List<Integer> lockedIds() {
        return entries.stream().filter(this::locked).map(Anchors.Anchor::id).toList();
    }
    @Override
    protected void update() {
        if (!delegated() && (!entries.equals(filtered()) || !locked.equals(lockedIds())))
            rebuildWidgets();
        if (minecraft.screen != this || loading || submitting || System.nanoTime() < refresh)
            return;
        int version = generation;
        var args = new JsonObject();
        args.addProperty("op", delegated() ? "list" : "get");
        if (delegated()) {
            target(args);
            args.addProperty("page", page);
            args.addProperty("size", rows);
            args.addProperty("search", search.query());
        }
        loading = true;
        AtelierClient.management(args).whenComplete((reply, failure) -> minecraft.execute(() -> {
            loading = false;
            if (version != generation || !present())
                return;
            refresh = System.nanoTime() + (delegated() ? 2_000_000_000L : 5_000_000_000L);
            if (!delegated()) {
                boolean permitted = failure == null && reply != null && Values.flag(reply, "allowed", false);
                if (admin != permitted) {
                    admin = permitted;
                    rebuildWidgets();
                }
                return;
            }
            try {
                if (failure != null || reply == null || !reply.has("entries"))
                    throw new IllegalArgumentException("Player unavailable");
                var next = new LinkedHashMap<Integer, JsonObject>();
                for (var value : reply.getAsJsonArray("entries")) {
                    var row = value.getAsJsonObject();
                    var a = SelectionPanelData.unpack(row);
                    next.put(a.id(), row);
                }
                pages = Values.integer(reply, "pages", 1, 1, Integer.MAX_VALUE);
                page = Values.integer(reply, "page", 0, 0, pages - 1);
                if (!java.util.Objects.equals(next.get(confirming), remote.get(confirming)))
                    confirming = 0;
                remote.clear();
                remote.putAll(next);
                rebuildWidgets();
            } catch (RuntimeException invalid) {
                unavailable();
            }
        }));
    }

    private void unavailable() {
        admin = false;
        changeOwner(null);
        error = "atelier.management.failed";
    }

    private void modify(JsonObject before, String op, String value) {
        if (!present() || submitting || before == null || !delegated())
            return;
        error = "";
        confirming = 0;
        int version = ++generation;
        var args = new JsonObject();
        args.addProperty("op", op);
        args.addProperty("value", value);
        args.add("expected", before);
        target(args);
        submitting = true;
        AtelierClient.management(args).whenComplete((result, failure) -> minecraft.execute(() -> {
            submitting = false;
            if (version != generation || !present())
                return;
            if (failure != null || result == null || result.has("allowed")) {
                unavailable();
                return;
            }
            if (Values.flag(result, "valid", false) && op.equals("visit"))
                travel(SelectionPanelData.unpack(before));
            else if (!Values.flag(result, "changed", false))
                error = switch (Values.text(result, "error", "")) {
                    case "children" -> "atelier.management.children";
                    case "name" -> "atelier.name_error";
                    default -> "atelier.management.failed";
                };
            refresh = 0;
            rebuildWidgets();
        }));
    }

    @Override
    protected void paint(GuiGraphics g, int mx, int my, float delta) {
        frame(g);
        if (entries.isEmpty() && !loading && error.isEmpty()) {
            String msg = Component.translatable(search.empty() ? "atelier.regions_empty" : "atelier.search.empty")
                    .getString();
            g.drawString(font, msg, x + (w - font.width(msg)) / 2, y + (h - 8) / 2, tint(Panel.MUTED), false);
        } else if (!entries.isEmpty()) {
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
        if (delegated()) {
            if (confirming == a.id() || Screen.hasShiftDown())
                modify(remote.get(a.id()), "remove", "");
            else {
                confirming = a.id();
                rebuildWidgets();
            }
            return;
        }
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
        if (delegated()) {
            modify(remote.get(a.id()), "visit", "");
            return;
        }
        travel(a);
    }
    private void travel(Anchors.Anchor a) {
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
        if (delegated()) {
            var details = find(SelectionDetails.class);
            if (details != null)
                details.dismiss(false);
            var next = new SelectionDetails(this, anchors, a.id());
            next.owner(owner(), remote.get(a.id()), () -> refresh = 0);
            open(next);
            if (rename)
                next.rename();
            return;
        }
        var previous = find(SelectionDetails.class);
        if (previous != null)
            previous.select(a.id(), null);
        open(new SelectionDetails(this, anchors, a.id()));
        if (rename)
            find(SelectionDetails.class).rename();
    }

    private final class Row extends Button {
        private final Anchors.Anchor a;
        private final Row parent;
        private final String upstream;
        private final int stemHeight;
        private int branchEnd;

        Row(Anchors.Anchor anchor, Row parent, int x, int y, int width) {
            super(x, y, width, 28, Component.literal(anchor.title()), btn -> details(anchor, false), DEFAULT_NARRATION);
            a = anchor;
            this.parent = parent;
            upstream = parent == null ? Panel.fit(font, parentCaption(a), w - 36) : "";
            branchEnd = y + getHeight() + (w < 385 ? 21 : 0) + (a.ai() ? 5 : 0);
            stemHeight = parent == null ? 0 : y - parent.branchEnd;
            if (parent != null)
                parent.branchEnd = y + getHeight() / 2 + 1;
        }

        @Override
        protected void renderWidget(GuiGraphics g, int mx, int my, float delta) {
            int left = getX(), top = getY(), right = left + getWidth();
            if (parent != null) {
                int stem = parent.getX() + 1, join = top + getHeight() / 2;
                g.fill(stem, top - stemHeight, stem + 1, join, tint(Panel.MUTED));
                g.fill(stem, join, left - (a.ai() ? 6 : 0), join + 1, tint(Panel.MUTED));
            }
            if (a.ai()) {
                g.renderOutline(left - 6, top - 5, w - 8 - (left - x - 10), w < 385 ? 59 : 38, tint(Anchors.AI_COLOR));
                g.fill(left - 6, top - 15, left + 14, top - 4, tint(Anchors.AI_COLOR));
                g.drawString(font, "AI", left - 1, top - 13, tint(0xff171229), false);
                if (!upstream.isEmpty())
                    g.drawString(font, upstream, left + 19, top - 15, tint(Panel.MUTED), false);
            }
            String activity = delegated()
                    ? Values.text(remote.get(a.id()), "activity", "idle")
                    : anchors.activity(a, System.nanoTime());
            boolean working = !activity.equals("idle");
            int accent = tint(delegated() ? Anchors.tint(activity, a.ai()) : anchors.color(a, activity));
            if (working || isHoveredOrFocused()) {
                g.fill(left, top, right, top + 28, isHoveredOrFocused() ? tint(0xbb274655) : tint(0x70254656));
                g.fill(left, top, left + 2, top + 28, accent);
            }
            int end = right - 20;
            Panel.Icon.NEXT.draw(g, right - 10, top + 14, isHoveredOrFocused() ? tint(Panel.AQUA) : tint(Panel.MUTED));
            String tag = Anchors.state(activity);
            var linked = delegated() ? null : AtelierClient.session().conversations().linked(a.id());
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
