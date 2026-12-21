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
    private Actions actions;
    private boolean visiting;
    private String error = "";
    private List<SelectionPanelData.Group> groups = List.of();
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
        boolean references = !delegated() && insert != null && find(AtelierScreen.class) != null;
        int count = references ? 4 : 3;
        actions = actions(count, "atelier.remove_confirm");
        groups = delegated() ? List.of() : SelectionPanelData.groups(anchors, search.query());
        entries = delegated()
                ? remote.values().stream().map(SelectionPanelData::unpack).toList()
                : groups.stream().map(SelectionPanelData.Group::root).toList();
        locked = lockedIds();
        if (locked.contains(confirming))
            confirming = 0;
        boolean badges = entries.stream().anyMatch(Anchors.Anchor::ai);
        int stride = actions.stride() + (badges ? 20 : 0);
        int capacityStride = delegated() ? actions.stride() + 20 : stride;
        header(delegated() ? 6 : search.empty() ? entries.size() : anchors.managed().size(), capacityStride);
        rows = Math.max(1, (h - 68) / capacityStride);
        if (!delegated())
            pages = Math.max(1, (entries.size() + rows - 1) / rows);
        page = Math.clamp(page, 0, Math.max(0, pages - 1));
        coordinates = new RegionCoordinates(font, entries);
        int offset = delegated() ? 0 : page * rows;
        for (int i = offset; i < Math.min(entries.size(), offset + rows); i++) {
            var a = entries.get(i);
            int top = y + 35 + (badges ? 16 : 0) + (i - offset) * stride;
            boolean canInsert = references && anchors.here(a) && !anchors.hidden(a.bounds());
            int right = x + w - 10;
            int step = actions.step(), removeWidth = actions.remove();
            int buttons = right - removeWidth - step * (count - 1);
            int actionY = actions.top(top);
            int children = delegated()
                    ? Values.integer(remote.get(a.id()), "descendants", 0, 0, Integer.MAX_VALUE)
                    : groups.get(i).descendants();
            addRenderableWidget(new Row(a, children, x + 10, top, actions.stacked() ? w - 20 : buttons - x - 14));
            int start = references ? buttons + step : buttons;
            addRenderableWidget(Panel.button(start, actionY, step - Panel.GAP, Component.translatable("atelier.jump"),
                    () -> visit(a))).active = !visiting;
            addRenderableWidget(
                    Panel.button(start + step, actionY, step - Panel.GAP, Component.translatable("atelier.rename"),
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
                        Panel.button(buttons, actionY, step - Panel.GAP, Component.translatable("atelier.insert"),
                                () -> {
                                    if (!anchors.hidden(a.bounds()) && find(AtelierScreen.class) != null
                                            && AtelierClient.session().ready()) {
                                        onClose();
                                        insert.accept(a.title());
                                    }
                                }).selected(true));
        }
        footer();
    }

    private boolean locked(Anchors.Anchor a) {
        return delegated() ? Values.flag(remote.get(a.id()), "locked", true) : anchors.locked(a);
    }
    private List<Integer> lockedIds() {
        return entries.stream().filter(this::locked).map(Anchors.Anchor::id).toList();
    }
    @Override
    protected void update() {
        if (!delegated()
                && (!groups.equals(SelectionPanelData.groups(anchors, search.query())) || !locked.equals(lockedIds())))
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
                boolean permitted = failure == null && reply != null && Values.flag(reply, "admin", false);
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
            if (op.equals("visit") && Values.flag(result, "visited", false)) {
                onClose();
                return;
            }
            if (!Values.flag(result, "changed", false))
                error = switch (Values.text(result, "error", "")) {
                    case "permission" -> "atelier.no_permission";
                    case "unsafe", "bounds", "dimension" -> "atelier.no_landing";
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
        paintRefresh(g, x + 5, y + Panel.HEADER, w - 10, h - Panel.HEADER - Panel.FOOTER);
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
        private final String children;

        Row(Anchors.Anchor anchor, int count, int x, int y, int width) {
            super(x, y, width, Panel.ITEM, Component.literal(anchor.title()), btn -> details(anchor, false),
                    DEFAULT_NARRATION);
            a = anchor;
            children = count == 0 ? "" : Component.translatable("atelier.region.children", count).getString();
            measureStatus(Anchors.state(activity()), children);
        }

        private String activity() {
            return delegated()
                    ? Values.text(remote.get(a.id()), "activity", "idle")
                    : anchors.activity(a, System.nanoTime());
        }
        private String linkedTitle() {
            if (delegated())
                return ManagedSelection.link(remote.get(a.id()));
            var session = AtelierClient.session().conversations().linked(a.id());
            return session == null ? "" : session.title();
        }

        @Override
        protected void renderWidget(GuiGraphics g, int mx, int my, float delta) {
            int left = getX(), top = getY(), right = left + getWidth();
            if (a.ai()) {
                Panel.outline(g, left - 6, top - 5, w - 8 - (left - x - 10), actions.stride() + 6,
                        tint(Anchors.AI_COLOR));
                Panel.surface(g, left - 6, top - 15, 20, 11, tint(Anchors.AI_COLOR), true, false);
                g.drawString(font, "AI", left - 1, top - 13, tint(0xff171229), false);
            }
            String activity = activity();
            boolean working = !activity.equals("idle");
            int accent = tint(delegated() ? Anchors.tint(activity, a.ai()) : anchors.color(a, activity));
            Panel.listItem(g, left, top, right - left, isHoveredOrFocused(), working ? accent : 0, opacity);
            int end = metadata(g, this, mx, my, accent, Anchors.state(activity), children, linkedTitle(), null);
            String name = a.title();
            if (!anchors.here(a))
                name += "  [" + a.worldName() + "]";
            g.drawString(font, Panel.fit(font, name, end - left - 15), left + 7, top + 3, tint(Panel.INK), false);
            coordinates.draw(g, font, a, left + 7, top + 15, end - left - 14, opacity);

        }
    }
}
