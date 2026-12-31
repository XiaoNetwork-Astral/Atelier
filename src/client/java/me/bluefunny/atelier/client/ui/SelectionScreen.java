package me.bluefunny.atelier.client.ui;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import com.google.gson.JsonObject;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.network.chat.Component;

import me.bluefunny.atelier.client.Anchors;
import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.AtelierSession;
import me.bluefunny.atelier.client.SelectionPanelData;
import me.bluefunny.atelier.protocol.Values;

public final class SelectionScreen extends ManagementPage {
    private static final List<String> REMOVAL_FIELDS = List.of(
            "id", "revision", "dimension", "from", "to", "box", "name", "number", "ai", "parent", "descendants",
            "permission", "persistent", "adopted", "offline", "key", "created");
    private final Anchors anchors;
    private final AtelierSession source;
    private final Map<Integer, JsonObject> remote = new LinkedHashMap<>();
    private final Set<UUID> submitting = new HashSet<>();
    private long refresh;
    private int listVersion;
    private boolean loading;
    private Scope remoteScope;
    private List<Integer> locked = List.of();
    private Confirmation<Removal> confirming;
    private Scope visiting;
    private String error = "";
    private List<SelectionPanelData.Group> groups = List.of();
    private List<Anchors.Anchor> entries = List.of();

    private record Removal(Anchors.Anchor anchor, List<Anchors.Anchor> family, JsonObject row) {
    }

    public SelectionScreen(Screen parent, Anchors anchors, AtelierSession source) {
        super("atelier.selections", parent, "selection");
        this.anchors = anchors;
        this.source = source;
    }

    @Override
    protected void resetPage(boolean switched) {
        error = "";
        confirming = null;
        if (switched) {
            visiting = null;
            var details = find(SelectionDetails.class);
            if (details != null && details.delegated()) {
                details.dismiss(false);
            }
        }

        if (switched || delegated()) {
            invalidateList();
            remoteScope = null;
            remote.clear();
        }
    }

    @Override
    protected void init() {
        boolean references = !delegated() && source != null;
        int count = references ? 4 : 3;
        layoutActions(count);
        groups = delegated() ? List.of() : SelectionPanelData.groups(anchors, search.query());
        entries = delegated()
                ? remote.values().stream().map(SelectionPanelData::unpack).toList()
                : groups.stream().map(SelectionPanelData.Group::root).toList();
        locked = lockedIds();
        if (confirming != null && !confirmationCurrent()) {
            confirming = null;
        }

        boolean badges = entries.stream().anyMatch(Anchors.Anchor::ai);
        int stride = actions.stride() + (badges ? 20 : 0);
        int capacityStride = delegated() ? actions.stride() + 20 : stride;
        header(delegated() ? 6 : search.empty() ? entries.size() : anchors.managed().size(), capacityStride);
        rows = Math.max(1, (h - 68) / capacityStride);
        if (!delegated()) {
            pages = Math.max(1, (entries.size() + rows - 1) / rows);
        }

        page = Math.clamp(page, 0, Math.max(0, pages - 1));
        coordinates = new RegionCoordinates(font, entries);
        int offset = delegated() ? 0 : page * rows;
        boolean available = contentAvailable();
        boolean editable = available && (!delegated() || owner().online());
        boolean commandPending = submitting();
        for (int i = offset; i < Math.min(entries.size(), offset + rows); i++) {
            var a = entries.get(i);
            int top = y + 35 + (badges ? 16 : 0) + (i - offset) * stride;
            var group = delegated() ? null : groups.get(i);
            int children = delegated()
                    ? Values.integer(remote.get(a.id()), "descendants", 0, 0, Integer.MAX_VALUE)
                    : group.descendants();
            addRenderableWidget(new Row(a, children, x + Panel.INSET, top,
                    actions.rowWidth(w - 2 * Panel.INSET))).active = available;
            var jump = Panel.action(Component.translatable("atelier.jump"), b -> visit(a));
            jump.active = editable && visiting == null && !commandPending;
            var edit = Panel.icon(0, 0, "atelier.rename", Panel.Icon.EDIT, () -> details(a, true));
            edit.active = editable;
            boolean pending = armed(a);
            boolean busy = group == null ? locked(a) : locked(group);
            String label = busy ? "atelier.locked" : pending ? "atelier.remove_confirm" : "atelier.remove";
            var remove = removal(label, pending ? confirming : null, busy, () -> remove(a));
            remove.active = available && !busy && !commandPending;
            var add = references
                    ? Panel.icon(0, 0, "atelier.insert", Panel.Icon.ADD, () -> insert(a)).selected(true)
                    : null;
            actionBar(top, jump, edit, remove, add);
        }

        if (!delegated()) {
            var other = Component.translatable(PeerOutlineScreen.TITLE);
            int preferred = font.width(other) + 30;
            int span = Math.min(w / 2 - 13, preferred);
            var entry = Panel.button(x + 11, y + h - 29, span, other, () -> open(new PeerOutlineScreen(this))).tonal();
            if (span == preferred) {
                entry.leading(Panel.Icon.PEOPLE);
            }
            addRenderableWidget(entry);
        }
        footer();
    }

    boolean contentAvailable() {
        return !delegated() || current(remoteScope);
    }

    private boolean locked(Anchors.Anchor a) {
        if (!delegated()) {
            return anchors.locked(a) || anchors.dragging(a);
        }
        var row = remote.get(a.id());
        return row == null || Values.flag(row, "locked", true) || Values.flag(row, "dragging", false);
    }

    private boolean locked(SelectionPanelData.Group group) {
        return group.members().stream().anyMatch(this::locked);
    }

    private List<Integer> lockedIds() {
        return delegated()
                ? entries.stream().filter(this::locked).map(Anchors.Anchor::id).toList()
                : groups.stream().filter(this::locked).map(group -> group.root().id()).toList();
    }

    private void insert(Anchors.Anchor displayed) {
        var chat = find(AtelierScreen.class);
        var current = anchors.find(displayed.id());
        String reason = chat != null && chat.canInsertSelection(source)
                ? source.selectionReferenceProblem(current)
                : "atelier.insert.unavailable";
        if (reason != null) {
            error = reason;
            return;
        }
        onClose();
        chat.insert(current.title());
    }

    private boolean armed(Anchors.Anchor a) {
        return confirming != null && confirming.target().anchor().id() == a.id();
    }

    private static boolean sameRemovalVersion(JsonObject before, JsonObject now) {
        // The server still receives the complete current snapshot; only confirmation ignores display metadata.
        return now != null && !Values.flag(now, "locked", true) && !Values.flag(now, "dragging", false)
                && REMOVAL_FIELDS.stream().allMatch(key -> Objects.equals(before.get(key), now.get(key)));
    }

    private boolean confirmationCurrent() {
        if (!valid(confirming)) {
            return false;
        }
        var removal = confirming.target();
        var a = removal.anchor();
        if (delegated()) {
            return sameRemovalVersion(removal.row(), remote.get(a.id()));
        }
        return groups.stream().anyMatch(group -> group.root().equals(a) && group.members().equals(removal.family())
                && !locked(group));
    }

    private boolean submitting() {
        return delegated() && submitting.contains(owner().id());
    }

    private void invalidateList() {
        listVersion++;
        refresh = 0;
    }

    private boolean sameRows(Map<Integer, JsonObject> next) {
        if (remote.size() != next.size()) {
            return false;
        }
        var previous = remote.entrySet().iterator();
        for (var row : next.entrySet()) {
            if (!row.equals(previous.next())) {
                return false;
            }
        }
        return true;
    }

    @Override
    protected void update() {
        if ((confirming != null && !valid(confirming)) || (!delegated()
                && (!groups.equals(SelectionPanelData.groups(anchors, search.query()))
                        || !locked.equals(lockedIds())))) {
            rebuildList();
        }

        if ((!delegated() && minecraft.gui.screen() != this) || loading || submitting()
                || System.nanoTime() < refresh) {
            return;
        }
        var scope = scope();
        if (!current(scope)) {
            return;
        }
        int version = listVersion;
        int size = rows;
        var args = new JsonObject();
        args.addProperty("op", delegated() ? "list" : "get");
        if (delegated()) {
            target(args);
            args.addProperty("page", page);
            args.addProperty("size", size);
            args.addProperty("search", search.query());
            if (!owner().online() && !search.empty()) {
                var labels = new JsonObject();
                labels.addProperty("region", I18n.get("atelier.region", "{number}"));
                labels.addProperty("minecraft:overworld", I18n.get("atelier.overworld"));
                labels.addProperty("minecraft:the_nether", I18n.get("atelier.nether"));
                labels.addProperty("minecraft:the_end", I18n.get("atelier.end"));
                args.add("searchLabels", labels);
            }
        }

        loading = true;
        AtelierClient.management(args).whenComplete((reply, failure) -> minecraft.execute(() -> {
            loading = false;
            if (version != listVersion || !current(scope) || delegated() && rows != size) {
                return;
            }

            refresh = System.nanoTime() + (delegated() ? 2_000_000_000L : 5_000_000_000L);
            if (!delegated()) {
                boolean permitted = failure == null && reply != null && Values.flag(reply, "admin", false);
                if (admin != permitted) {
                    admin = permitted;
                    rebuildList();
                }
                return;
            }

            if (updateOwnerPresence(reply)) {
                return;
            }
            if (failure != null || reply == null || !Values.flag(reply, "allowed", true)
                    || reply.has("error") || !reply.has("entries")) {
                unavailable();
                return;
            }
            try {
                var next = new LinkedHashMap<Integer, JsonObject>();
                for (var value : reply.getAsJsonArray("entries")) {
                    var row = value.getAsJsonObject();
                    var a = SelectionPanelData.unpack(row);
                    next.put(a.id(), row);
                }

                int nextPages = Values.integer(reply, "pages", 1, 1, Integer.MAX_VALUE);
                int nextPage = Values.integer(reply, "page", 0, 0, nextPages - 1);
                boolean changed = !current(remoteScope) || nextPages != pages || nextPage != page || !sameRows(next);
                remoteScope = scope;
                if (changed) {
                    pages = nextPages;
                    page = nextPage;
                    remote.clear();
                    remote.putAll(next);
                    rebuildList();
                }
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

    private void modify(JsonObject before, String op) {
        var scope = remoteScope;
        if (!delegated() || before == null || !current(scope) || !owner().online() && !op.equals("remove")
                || !submitting.add(owner().id())) {
            return;
        }
        UUID player = owner().id();
        error = "";
        confirming = null;
        invalidateList();
        var args = new JsonObject();
        args.addProperty("op", op);
        args.add("expected", before);
        target(args);
        rebuildList();
        AtelierClient.management(args).whenComplete((result, failure) -> minecraft.execute(() -> {
            submitting.remove(player);
            if (!current(scope) || updateOwnerPresence(result)) {
                return;
            }

            if (op.equals("visit")) {
                error = SelectionDetails.visitProblem(failure == null ? result : null);
                if (error.isEmpty()) {
                    onClose();
                    return;
                }
            } else if (failure != null || result == null || result.has("allowed")) {
                unavailable();
                return;
            } else if (!Values.flag(result, "changed", false)) {
                error = Values.text(result, "error", "").equals("children")
                        ? "atelier.management.children"
                        : "atelier.management.failed";
            }

            rebuildList();
        }));
    }

    @Override
    protected void paint(GuiGraphicsExtractor g, int mx, int my, float delta) {
        frame(g);
        boolean showContent = contentAvailable() && error.isEmpty();
        if (entries.isEmpty() && showContent) {
            String msg = Component.translatable(search.empty() ? "atelier.regions_empty" : "atelier.search.empty")
                    .getString();
            g.text(font, msg, x + (w - font.width(msg)) / 2, y + (h - 8) / 2, tint(Panel.MUTED), false);
        }

        if (showContent) {
            String count = (page + 1) + " / " + pages;
            g.text(font, count, x + (w - font.width(count)) / 2, y + h - 20, tint(Panel.MUTED), false);
        }
        if (delegated() && !error.isEmpty()) {
            g.text(font, Panel.fit(font, Component.translatable(error).getString(), w / 2 - 34), x + 11,
                    y + h - 20, tint(Panel.RED), false);
        } else if (showContent || !error.isEmpty()) {
            String tip = Component.translatable(error.isEmpty() ? "atelier.fast" : error).getString();
            float scale = Math.min(delegated() ? 1f : .75f, (w / 2f - 25) / font.width(tip));
            g.pose().pushMatrix();
            g.pose().translate(x + 11, y + h - (delegated() ? 20 : 9)).scale(scale);
            g.text(font, tip, 0, 0, tint(error.isEmpty() ? Panel.MUTED : Panel.RED), false);
            g.pose().popMatrix();
        }

        widgets(g, mx, my, delta);
        paintRefresh(g, x + 5, y + Panel.HEADER, w - 10, h - Panel.HEADER - Panel.FOOTER);
    }

    private void remove(Anchors.Anchor a) {
        if (!present() || locked(a) || submitting()) {
            return;
        }

        boolean confirmed = armed(a) && valid(confirming);
        boolean fast = Minecraft.getInstance().hasShiftDown();
        if (delegated()) {
            var row = remote.get(a.id());
            if (!current(remoteScope) || row == null || !entries.contains(a)) {
                return;
            }
            if (fast || confirmed && sameRemovalVersion(confirming.target().row(), row)) {
                modify(row, "remove");
            } else {
                confirming = confirm(new Removal(a, List.of(), row));
                rebuildList();
            }
            return;
        }

        var group = SelectionPanelData.groups(anchors, search.query()).stream()
                .filter(entry -> entry.root() == a).findFirst().orElse(null);
        if (group == null || locked(group)) {
            return;
        }
        var family = group.members();
        if (fast || (confirmed && family.equals(confirming.target().family()))) {
            anchors.remove(anchors.managed().indexOf(a));
            confirming = null;
        } else {
            confirming = confirm(new Removal(a, family, null));
        }

        error = "";
        rebuildList();
    }

    private void visit(Anchors.Anchor a) {
        if (visiting != null || submitting()) {
            return;
        }
        if (delegated()) {
            if (owner().online() && entries.contains(a)) {
                modify(remote.get(a.id()), "visit");
            }
        } else if (anchors.find(a.id()) == a) {
            travel(a);
        } else {
            error = "atelier.management.failed";
        }
    }

    private void travel(Anchors.Anchor a) {
        var scope = scope();
        if (!current(scope)) {
            return;
        }
        visiting = scope;
        confirming = null;
        error = "";
        rebuildList();
        SelectionDetails.visitNearby(a, result -> {
            if (visiting != scope) {
                return;
            }
            visiting = null;
            if (!current(scope)) {
                return;
            }
            if (result.isEmpty()) {
                onClose();
            } else {
                error = result;
                rebuildList();
            }
        });
    }

    private void details(Anchors.Anchor a, boolean rename) {
        if (confirming != null) {
            confirming = null;
            rebuildList();
        }
        if (delegated()) {
            var scope = remoteScope;
            var row = remote.get(a.id());
            if (!current(scope) || row == null) {
                return;
            }
            var details = find(SelectionDetails.class);
            if (details != null) {
                details.dismiss(false);
            }

            var next = new SelectionDetails(this, anchors, a.id());
            next.owner(owner(), row, () -> {
                if (current(scope)) {
                    invalidateList();
                }
            }, reply -> current(scope) && updateOwnerPresence(reply));
            open(next);
            if (rename && owner().online()) {
                next.rename();
            }

            return;
        }
        var details = SelectionDetails.openLocal(this, anchors, a.id(), null);
        if (rename) {
            details.rename();
        }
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
                    : anchors.activity(a);
        }

        private String linkedTitle() {
            if (delegated()) {
                return ManagedSelection.link(remote.get(a.id()));
            }
            var session = SelectionPanelData.associatedSession(anchors, a.id());
            return session == null ? "" : session.title();
        }

        @Override
        protected void extractContents(GuiGraphicsExtractor g, int mx, int my, float delta) {
            int left = getX();
            int top = getY();
            if (a.ai()) {
                Panel.outline(g, left - 6, top - 5, w - 8 - (left - x - 10), actions.stride() + 6,
                        tint(Anchors.AI_COLOR));
                Panel.surface(g, left - 6, top - 15, 20, 11, tint(Anchors.AI_COLOR), true, false);
                g.text(font, "AI", left - 1, top - 13, tint(0xff171229), false);
            }

            String activity = activity();
            boolean working = !activity.equals("idle");
            int accent = tint(delegated() ? Anchors.tint(activity, a.ai()) : anchors.color(a, activity));
            boolean pending = armed(a);
            listItem(g, this, pending, working ? accent : 0);
            int end = pending
                    ? prompt(g, this, "atelier.remove_confirm")
                    : metadata(g, this, mx, my, accent, Anchors.state(activity), children, linkedTitle(), null);
            String name = a.title();
            if (!anchors.here(a)) {
                name += "  [" + a.worldName() + "]";
            }

            rowName(g, this, name, end, mx, my);
            coordinates.draw(g, font, a, left + 7, top + 15, end - left - 14, opacity);

        }
    }
}
