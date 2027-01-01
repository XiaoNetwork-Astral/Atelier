package me.bluefunny.atelier.client.ui;

import java.util.List;
import java.util.function.Consumer;
import java.util.function.Predicate;

import com.google.gson.JsonObject;
import com.mojang.blaze3d.platform.InputConstants;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.locale.Language;
import net.minecraft.network.chat.Component;

import me.bluefunny.atelier.client.Anchors;
import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.AtelierSession;
import me.bluefunny.atelier.client.SelectionPanelData;
import me.bluefunny.atelier.client.SelectionPanelData.Node;
import me.bluefunny.atelier.client.WorkResults;
import me.bluefunny.atelier.protocol.Values;

final class SelectionDetails extends Window {
    private final Anchors anchors;
    private final DifferenceBrowser differences = new DifferenceBrowser();
    private int id;
    private int x;
    private int y;
    private int w;
    private int h;
    private int fullWidth;
    private int titleEnd;
    private SelectionTree tree;
    private boolean collapsed;
    private boolean treeOnly;
    private List<Node> family = List.of();
    private String sessionTitle = "";
    private boolean editing;
    private boolean confirming;
    private boolean visiting;
    private int visitSequence;
    private Panel.Field field;
    private String error = "";
    private boolean canAcknowledge;
    private boolean locked;
    private boolean dragging;
    private boolean persistent;
    private boolean shown;
    private boolean differenceLayout;
    private Anchors.Permission permission;
    private AtelierSession source;
    private AtelierSession linked;
    private ManagedSelection managed;

    void owner(ManagementPage.Owner owner, JsonObject row, Runnable refresh, Predicate<JsonObject> ownerChanged) {
        managed = new ManagedSelection(owner, row, refresh, ownerChanged);
    }

    boolean delegated() {
        return managed != null;
    }

    boolean showing(ManagedSelection target) {
        return managed == target && present();
    }

    @Override
    protected int topMargin() {
        return delegated() ? ManagementPage.OWNER_TOP : super.topMargin();
    }

    @Override
    protected ManagementPage.OwnerFrame decoration() {
        return delegated() ? ManagementPage.OwnerFrame.of(font, x, y, fullWidth, h, managed.owner, true) : null;
    }

    private boolean locked(Anchors.Anchor a) {
        return delegated() ? managed.locked() : anchors.locked(a) || anchors.dragging(a);
    }

    private Anchors.Permission permission(Anchors.Anchor a) {
        return delegated() ? managed.permission() : anchors.permission(a);
    }

    private boolean persistent(Anchors.Anchor a) {
        return delegated() ? managed.persistent() : anchors.persistent(a);
    }

    private boolean online() {
        return !delegated() || managed.owner.online();
    }

    private boolean canSetPermission(Anchors.Anchor a, Anchors.Permission value) {
        return !editing && !visiting && anchor() == a
                && (delegated() ? managed.canSetPermission(value) : anchors.canSetPermission(a, value));
    }

    private boolean canSetPersistent(Anchors.Anchor a) {
        return !delegated() && !editing && !visiting && anchor() == a && anchors.canSetPersistent(a);
    }

    private boolean canSetShown(Anchors.Anchor a) {
        return !delegated() && !editing && !visiting && anchor() == a;
    }

    private void toggleShown(Anchors.Anchor a) {
        if (canSetShown(a)) {
            anchors.shown(a, !anchors.shown(a));
            rebuildWidgets();
        }
    }

    private void setPersistent(Anchors.Anchor a, boolean enabled) {
        if (!canSetPersistent(a)) {
            return;
        }
        if (anchors.setPersistent(a, enabled)) {
            cancel();
        } else {
            failed("atelier.region.persistence_failed");
        }
    }

    private Component problem(Anchors.Anchor a) {
        if (delegated()) {
            return managed.problem();
        }
        return linked == null ? Component.empty() : linked.results(a).problemLabel(a);
    }

    private boolean canAcknowledge(Anchors.Anchor a, AtelierSession session) {
        return !delegated() && session != null && session.results(a).canAcknowledge(a);
    }

    private String linkedTitle() {
        return delegated() ? managed.link() : linked == null ? "" : linked.title();
    }

    void failed(String why) {
        error = why;
        visiting = confirming = false;
        rebuildWidgets();
    }

    void refreshed(boolean background) {
        if (!background) {
            cancel();
        } else if (confirming || editing) {
            clearEdit();
            failed("atelier.management.failed");
        } else {
            rebuildWidgets();
        }
    }

    static SelectionDetails openLocal(Window parent, Anchors anchors, int id, AtelierSession source) {
        if (parent == null) {
            var client = Minecraft.getInstance();
            var workspace = AtelierClient.session().workspace();
            return workspace.open(client, SelectionDetails.class,
                    () -> new SelectionDetails(null, anchors, id, source));
        }

        var details = parent.find(SelectionDetails.class);
        if (details != null && details.anchors != anchors) {
            details.dismiss(false);
            details = null;
        }
        if (details == null) {
            details = new SelectionDetails(parent, anchors, id, source);
        } else {
            details.select(id, source);
        }

        parent.open(details);
        return details;
    }

    SelectionDetails(Screen parent, Anchors anchors, int id) {
        this(parent, anchors, id, null);
    }

    private SelectionDetails(Screen parent, Anchors anchors, int id, AtelierSession source) {
        super(Component.translatable("atelier.details"), parent);
        this.anchors = anchors;
        this.id = id;
        this.source = source;
    }

    private void select(int id, AtelierSession source) {
        if (!delegated() && this.id == id && this.source == source) {
            return;
        }
        managed = null;
        this.source = source;
        collapsed = false;
        tree = null;
        switched(id);
    }

    void switched(int id) {
        differences.open = false;
        this.id = id;
        if (treeOnly) {
            collapsed = true;
        }

        visitSequence++;
        editing = confirming = visiting = false;
        error = "";
        field = null;
        rebuildWidgets();
    }

    private Anchors.Anchor anchor() {
        if (delegated()) {
            return managed.anchor;
        }
        return anchors.find(id);
    }

    private List<Node> nodes() {
        return delegated() ? managed.family() : SelectionPanelData.family(anchors, id);
    }

    private void choose(int selected) {
        if (visiting || editing) {
            return;
        }
        if (delegated() && managed.navigating()) {
            managed.select(this, selected);
            return;
        }
        if (selected == id) {
            if (treeOnly) {
                toggleTree();
            }
        } else if (delegated()) {
            managed.select(this, selected);
        } else if (anchors.find(selected) != null) {
            switched(selected);
        }
    }

    void diagramChanged() {
        rebuildWidgets();
    }

    private void toggleTree() {
        collapsed = tree != null;
        confirming = false;
        rebuildWidgets();
    }

    @Override
    protected boolean scroll(double mx, double my, double dx, double dy) {
        return tree != null && tree.scroll(mx, my, dx, dy);
    }

    @Override
    protected void update() {
        if (delegated()) {
            managed.check(this);
            return;
        }

        var current = anchor();
        if (current == null || source != null && !source.conversations().all().contains(source)) {
            onClose();
        } else if (!family.equals(nodes()) || !editing && (!sessionTitle.equals(linkedTitle())
                || linked != association() || locked != locked(current) || dragging != anchors.dragging(current)
                || persistent != persistent(current) || shown != anchors.shown(current)
                || permission != permission(current) || differenceLayout != hasDifferences(current)
                || canAcknowledge != canAcknowledge(current, linked))) {
            rebuildWidgets();
        } else if (differenceLayout || differences.open) {
            differences.sync(current);
        }
    }

    private boolean hasDifferences(Anchors.Anchor a) {
        return !delegated() && linked != null && linked.results(a).hasDifferences(a);
    }

    private AtelierSession association() {
        if (delegated()) {
            return null;
        }
        return SelectionPanelData.associatedSession(anchors, id);
    }

    @Override
    protected boolean embedded() {
        return source != null;
    }

    private void openLinked() {
        var next = association();
        if (next == null || next != linked || next == source || !next.conversations().all().contains(next)) {
            return;
        }

        var chat = find(AtelierScreen.class);
        if (embedded()) {
            onClose();
        }
        if (chat == null) {
            next.conversations().select(next);
        } else {
            chat.select(next);
        }
        next.workspace().openChat(next, false);
    }

    @Override
    protected void positioned(int left, int top) {
        x = left;
        y = top;
    }

    @Override
    protected void init() {
        linked = association();
        sessionTitle = linkedTitle();
        family = nodes();
        var chat = embedded() ? find(AtelierScreen.class) : null;
        var body = chat == null ? null : chat.detailBounds(width, height);
        w = body == null ? ManagementPage.listWidth(width) : body.width();
        h = body == null ? Math.min(height - topMargin() - 8, 184) : body.height();
        int available = width - w - (body == null ? 16 : body.left() + 4);
        boolean wide = available >= 170 && (chat == null || chat.managementBounds(width, height).width() == w);
        boolean expanded = !differences.open && !family.isEmpty() && !collapsed && (wide || treeOnly);
        treeOnly = expanded && !wide;
        fullWidth = w + (expanded && wide ? Math.min(w, available) : 0);
        var list = find(SelectionScreen.class);
        if (embedded()) {
            place(fullWidth, h, body.left(), body.top());
        } else if (list != null && fullWidth == w
                && list.x + list.w + 8 + w > width - 4 && list.x - w - 8 < 4) {
            h = Math.min(h, Math.max(170, height - list.y - 4));
            place(fullWidth, h, list.x, list.y);
        } else {
            place(fullWidth, h);
        }

        var a = anchor();
        if (a == null) {
            return;
        }
        locked = locked(a);
        dragging = !delegated() && anchors.dragging(a);
        persistent = persistent(a);
        shown = !delegated() && anchors.shown(a);
        permission = permission(a);
        differenceLayout = hasDifferences(a);
        canAcknowledge = canAcknowledge(a, linked);
        differences.clearControls();
        if (!differenceLayout && !differences.open) {
            differences.clearSnapshot();
        }
        int bar = y + (embedded() ? Panel.GAP : Panel.HEADER_Y);
        if (differences.open) {
            tree = null;
            differences.init(a, bar);
            return;
        }
        if (expanded) {
            int edge = treeOnly ? x : x + w;
            int span = x + fullWidth - edge;
            tree = addRenderableWidget(
                    new SelectionTree(edge + 6, y + 29, span - 12, h - 35, family, id, this::choose, tree));
            tree.active = !editing && !visiting;
            addRenderableWidget(
                    Panel.icon(x + fullWidth - Panel.ICON_END, bar, "atelier.region.tree_close", Panel.Icon.BACK,
                            this::toggleTree));
            if (treeOnly) {
                return;
            }
        } else {
            tree = null;
        }

        addRenderableWidget(source == null
                ? Panel.icon(x + w - Panel.ICON_END, bar, "screen.atelier.close", Panel.Icon.CLOSE, this::onClose)
                : Panel.icon(x + 6, bar, "gui.back", Panel.Icon.BACK, this::onClose));
        titleEnd = w - Panel.INSET - (embedded() ? 0 : Panel.STEP);
        if (!sessionTitle.isEmpty()) {
            int size = Math.min(w / 2, 24 + font.width(sessionTitle));
            titleEnd -= size;
            addRenderableWidget(new SessionLink(x + titleEnd, bar, size)).active = !delegated() && linked != source;
        }

        if (!expanded && !family.isEmpty()) {
            titleEnd -= Panel.CONTROL + (sessionTitle.isEmpty() ? 0 : Panel.GAP);
            addRenderableWidget(Panel.icon(x + titleEnd, bar, "atelier.region.tree_open", Panel.Icon.TREE, () -> {
                treeOnly = true;
                toggleTree();
            }).selected(true));
        }

        int line = actionsTop();
        int half = (w - 20 - Panel.GAP) / 2;
        int second = 10 + half + Panel.GAP;
        int other = w - second - 10;
        int actions = line + 2 * Panel.STEP;
        if (!editing || !embedded()) {
            addRenderableWidget(new PermissionSlider(x + 10, y + line, w - 20, permission,
                    value -> canSetPermission(a, value), value -> {
                        if (!canSetPermission(a, value)) {
                            return;
                        }
                        if (delegated()) {
                            managed.request(this, "permission", value.name());
                        } else {
                            anchors.permission(a, value);
                            cancel();
                        }
                    }));
        }

        int visitWidth = !delegated() && !embedded() ? (w - 20 - 2 * Panel.GAP) / 3 : half;
        if (!editing || embedded()) {
            String key = persistent ? "atelier.region.persistent" : "atelier.region.temporary";
            int left = embedded() ? 10 : 10 + visitWidth + Panel.GAP;
            int span = delegated() ? other : embedded() ? half : visitWidth;
            var persistence = button(key, left, actions - Panel.STEP, span,
                    () -> setPersistent(a, !persistent)).tonal().toggle(persistent);
            persistence.active = canSetPersistent(a);
            persistence.help(Component.translatable("atelier.region.persistence_help"));
            if (!delegated()) {
                int display = left + span + Panel.GAP;
                var visibility = button(shown ? "atelier.region.shown" : "atelier.region.hidden", display,
                        actions - Panel.STEP, w - display - 10, () -> toggleShown(a)).tonal().toggle(shown);
                visibility.active = canSetShown(a);
                visibility.help(Component.translatable("atelier.region.visibility_help"));
            }
        }

        if (editing) {
            String value = field == null ? a.name() : field.getValue();
            int fieldY = y + (embedded() ? line : actions - Panel.STEP);
            field = addRenderableWidget(
                    new Panel.Field(font, x + 10, fieldY, w - 20, Panel.CONTROL,
                            Component.translatable("atelier.rename")));
            field.setMaxLength(36);
            field.setValue(value);
            field.setHighlightPos(0);
            setInitialFocus(field);
            button("gui.cancel", 10, actions, half, this::cancel).quiet();
            button("gui.done", second, actions, other, this::save).primary();
        } else {
            if (locked) {
                confirming = false;
            }

            var displayed = linked;
            if (differenceLayout) {
                differences.review = button("atelier.differences.title", 10, h - Panel.STEP, w - 20,
                        () -> differences.show(a)).tonal();
                differences.review.help(Component.translatable("atelier.differences.review_help"));
                differences.sync(a);
            } else if (canAcknowledge) {
                button("atelier.ack", w - 55, h - 20, 45, () -> {
                    if (anchor() == a && association() == displayed && canAcknowledge(a, displayed)) {
                        displayed.results(a).acknowledge(a);
                    }
                    rebuildWidgets();
                }).bounds(x + w - 55, y + h - 20, 45, 16);
            }
            if (source != null) {
                button("atelier.rename", 10, actions, half, this::rename).quiet().active = !locked && !visiting;
                button("atelier.visit", second, actions, other, () -> visit(a)).active = !visiting;
                return;
            }

            button("atelier.visit", 10, actions - Panel.STEP, visitWidth, () -> visit(a)).active = online()
                    && !visiting;
            button("atelier.rename", 10, actions, half, this::rename).quiet().active = online() && !locked && !visiting;
            var remove = button(locked ? "atelier.locked" : confirming ? "atelier.remove_confirm" : "atelier.remove",
                    second,
                    actions, other, () -> {
                        if (anchor() != a || locked(a) || visiting) {
                            return;
                        }
                        if (!confirming && !Minecraft.getInstance().hasShiftDown()) {
                            confirming = true;
                            rebuildWidgets();
                            return;
                        }
                        if (delegated()) {
                            managed.request(this, "remove", "");
                            return;
                        }

                        int i = anchors.managed().indexOf(a);
                        if (i >= 0) {
                            anchors.remove(i);
                        }
                        onClose();
                    }).danger(true).confirm(confirming);
            if (!confirming) {
                remove.quiet();
            }

            remove.active = !locked && !visiting;
        }
    }

    private final class SessionLink extends Button {
        SessionLink(int x, int y, int width) {
            super(x, y, width, Panel.CONTROL,
                    source == null
                            ? Component.translatable("atelier.conversation.open")
                            : Component.translatable("atelier.conversation.linked", sessionTitle),
                    b -> openLinked(), DEFAULT_NARRATION);
        }

        @Override
        protected void extractContents(GuiGraphicsExtractor g, int mx, int my, float delta) {
            String name = Panel.fit(font, sessionTitle, getWidth() - 22);
            boolean hover = isHoveredOrFocused() && active;
            int ink = tint(hover ? Panel.AQUA : Panel.MUTED);
            int sx = getX() + getWidth() - 5 - font.width(name);
            if (hover) {
                Panel.surface(g, getX(), getY(), getWidth(), getHeight(), tint(Panel.TONAL));
            }

            Panel.Icon.LINK.draw(g, sx - 9, getY() + getHeight() / 2, ink);
            g.text(font, name, sx, getY() + (getHeight() - 8) / 2, ink, false);
            if (isHovered() && (active || !sessionTitle.equals(name))) {
                Panel.tooltip(g, font,
                        !sessionTitle.equals(name) ? Component.literal(sessionTitle) : getMessage(), mx, my);
            }
        }
    }

    private int actionsTop() {
        return Math.min(embedded() ? 98 : 102, h - (differenceLayout && !editing ? 100 : 84));
    }

    private Panel.Action button(String key, int dx, int dy, int width, Runnable run) {
        return addRenderableWidget(Panel.button(x + dx, y + dy, width, Component.translatable(key), run));
    }

    void rename() {
        var a = anchor();
        if (a == null || !online() || visiting || locked(a) || delegated() && managed.navigating()) {
            return;
        }
        editing = true;
        confirming = false;
        error = "";
        refreshContent();
        rebuildWidgets();
    }

    private void visit(Anchors.Anchor a) {
        visit(a, null);
    }

    private void visit(Anchors.Anchor a, BlockPos point) {
        if (!online() || visiting || anchor() != a || point != null && !differences.current(a)) {
            return;
        }
        visiting = true;
        error = "";
        if (delegated()) {
            if (!managed.request(this, "visit", "")) {
                visiting = false;
            }
            if (present()) {
                rebuildWidgets();
            }
            return;
        }
        rebuildWidgets();
        int attempt = ++visitSequence;
        visitNearby(a, point == null ? a.bounds() : BlockBox.of(point), result -> {
            if (attempt != visitSequence) {
                return;
            }
            visiting = false;
            if (!present()) {
                return;
            }
            if (a.id() == id) {
                if (result.isEmpty()) {
                    onClose();
                    return;
                }

                error = result;
            }
            rebuildWidgets();
        });
    }

    static void visitNearby(Anchors.Anchor a, Consumer<String> callback) {
        visitNearby(a, a.bounds(), callback);
    }

    private static void visitNearby(Anchors.Anchor a, BlockBox target, Consumer<String> callback) {
        var args = Values.box(target);
        args.addProperty("dimension", a.dimension());
        AtelierClient.session().link().call("selection_visit", args).whenComplete((reply, failure) -> Minecraft
                .getInstance().execute(() -> callback.accept(visitProblem(failure == null ? reply : null))));
    }

    static String visitProblem(JsonObject reply) {
        if (reply == null) {
            return "atelier.connection.failed";
        }
        if (Values.flag(reply, "visited", false)) {
            return "";
        }
        if ("access_pending".equals(Values.text(reply, "code", ""))) {
            return "atelier.access_failed";
        }
        return switch (Values.text(reply, "error", "")) {
            case "permission" -> "atelier.no_permission";
            case "dead" -> "atelier.visit_dead";
            case "riding" -> "atelier.visit_riding";
            case "sleeping" -> "atelier.visit_sleeping";
            case "visit_pending" -> "atelier.visit_pending";
            case "bounds" -> "atelier.visit_bounds";
            case "dimension" -> "atelier.visit_dimension";
            case "unsafe" -> "atelier.no_landing";
            default -> "atelier.management.failed";
        };
    }

    private void save() {
        if (delegated()) {
            managed.request(this, "rename", field.getValue());
            return;
        }

        int i = anchors.managed().indexOf(anchor());
        if (i >= 0 && anchors.rename(i, field.getValue())) {
            cancel();
        } else {
            error = "atelier.name_error";
        }
    }

    private void clearEdit() {
        if (editing || confirming) {
            refreshContent();
        }
        editing = confirming = false;
        field = null;
    }

    private void cancel() {
        clearEdit();
        error = "";
        rebuildWidgets();
    }

    @Override
    public boolean keyPressed(KeyEvent event) {
        int key = event.key();
        if (guiding()) {
            return super.keyPressed(event);
        }

        if (differences.open && key == InputConstants.KEY_ESCAPE) {
            differences.back();
            return true;
        }
        if (treeOnly && key == InputConstants.KEY_ESCAPE) {
            toggleTree();
            return true;
        }
        if (editing && field != null && getFocused() == field
                && (key == InputConstants.KEY_RETURN || key == InputConstants.KEY_NUMPADENTER)) {
            save();
            return true;
        }
        if ((editing || confirming) && key == InputConstants.KEY_ESCAPE) {
            cancel();
            return true;
        }

        return super.keyPressed(event);
    }

    @Override
    protected void paint(GuiGraphicsExtractor g, int mx, int my, float delta) {
        var a = anchor();
        if (a == null) {
            return;
        }
        if (embedded()) {
            Panel.page(g, x, y, fullWidth, h, opacity);
        } else {
            frame(g, x, y, fullWidth, h, opacity);
        }

        var decoration = decoration();
        if (decoration != null) {
            decoration.render(g, opacity);
        }
        int titleY = y + (embedded() ? 9 : 11);
        if (differences.open) {
            differences.paint(a, g, mx, my, delta, titleY);
            return;
        }
        if (tree != null) {
            int edge = treeOnly ? x : x + w;
            Panel.surface(g, edge + 5, y + 29, x + fullWidth - edge - 10, h - 34, tint(0xa2081720));
            g.text(font, Component.translatable("atelier.region.tree"), edge + 10, titleY, tint(Panel.AQUA),
                    false);
            if (treeOnly) {
                widgets(g, mx, my, delta);
                return;
            }
        }

        int start = embedded() ? 30 : 28;
        if (!embedded()) {
            Panel.Icon.BOX.draw(g, x + 16, titleY + 4, tint(Panel.AQUA));
        }
        String title = Panel.fit(font, a.title(), titleEnd - start - (a.ai() ? 24 : 5));
        g.text(font, title, x + start, titleY, tint(Panel.INK), false);
        if (a.ai()) {
            g.text(font, "AI", x + start + font.width(title) + 7, titleY, tint(Anchors.AI_COLOR), false);
        }

        if (!title.equals(a.title()) && mx >= x + start && mx < x + titleEnd && my >= y + 4 && my < y + 25) {
            Panel.tooltip(g, font, Component.literal(a.title()), mx, my);
        }
        int area = actionsTop();
        int first = y + Math.clamp(area - 43, 26, embedded() ? 30 : 34);
        int step = Math.clamp((y + area - first - 16) / 3, 9, 13);
        int begin = x + 17;
        int infoWidth = w - 34;
        Panel.Shape.PANE.fill(g, x + Panel.INSET, first - 4, w - 2 * Panel.INSET, step * 3 + 16,
                tint(embedded() ? Panel.FLOATING : Panel.SURFACE));
        String name = delegated() ? managed.owner.name() : minecraft.player.getName().getString();
        int color = delegated() ? managed.owner.color() : Panel.GREEN;
        var owner = Component.translatable(a.ai() ? "atelier.ai.creator" : "atelier.owner",
                Component.literal(name).withColor(color & 0xffffff));
        var clippedOwner = font.substrByWidth(owner, infoWidth);
        g.text(font, Language.getInstance().getVisualOrder(clippedOwner), begin, first, tint(Panel.INK), false);
        if (mx >= begin && mx < begin + infoWidth && my >= first && my < first + 9 && font.width(owner) > infoWidth) {
            Panel.tooltip(g, font, owner, mx, my);
        }

        String dim = a.worldName().equals(a.dimension()) ? a.dimension() : a.worldName() + " (" + a.dimension() + ")";
        g.text(font, Panel.fit(font, Component.translatable("atelier.dimension", dim).getString(), infoWidth),
                begin, first + step, tint(Panel.MUTED), false);
        String range = Component.translatable("atelier.range").getString();
        g.text(font, range, begin, first + step * 2, tint(Panel.MUTED), false);
        new RegionCoordinates(font, List.of(a)).draw(g, font, a, begin + font.width(range), first + step * 2,
                infoWidth - font.width(range), opacity);

        String state = Component.translatable("atelier.state").getString();
        String activity = delegated() ? managed.activity() : anchors.activity(a);
        int statusY = first + step * 3;
        g.text(font, state, begin, statusY, tint(Panel.MUTED), false);
        g.text(font, Anchors.state(activity), begin + font.width(state), statusY,
                tint(delegated() ? Anchors.tint(activity, a.ai()) : anchors.color(a, activity)), false);
        var problem = problem(a);
        if (differenceLayout && !editing) {
            differences.sync(a);
            var notice = error.isEmpty() ? history(problem) : Component.translatable(error);
            line(g, notice, begin, y + h - 35, infoWidth, mx, my, error.isEmpty() ? 0xffffed58 : Panel.RED, 2, 10);
        } else {
            Component notice = !error.isEmpty()
                    ? Component.translatable(error)
                    : problem.getString().isEmpty() ? problem : Component.literal("! ").append(problem);
            line(g, notice, begin, y + h - 16, w - (!editing && canAcknowledge ? 78 : 34), mx, my,
                    error.isEmpty() ? 0xffffed58 : Panel.RED, 6, 14);
        }
        widgets(g, mx, my, delta);
        paintRefresh(g, x + 10, y + area, w - 20, 3 * Panel.STEP);
    }

    private static Component history(Component reason) {
        return reason.getString().isEmpty() ? reason : Component.translatable("atelier.differences.history", reason);
    }

    private void line(GuiGraphicsExtractor g, Component text, int left, int top, int span, int mx, int my, int color) {
        line(g, text, left, top, span, mx, my, color, 2, 10);
    }

    private void line(GuiGraphicsExtractor g, Component text, int left, int top, int span, int mx, int my, int color,
            int before, int after) {
        if (text.getString().isEmpty()) {
            return;
        }
        var clipped = font.substrByWidth(text, span);
        g.text(font, Language.getInstance().getVisualOrder(clipped), left, top, tint(color), false);
        if (mx >= left && mx < left + span && my >= top - before && my < top + after && font.width(text) > span) {
            Panel.tooltip(g, font, text, mx, my);
        }
    }

    private final class DifferenceBrowser {
        private boolean open;
        private Anchors.Anchor target;
        private WorkResults results;
        private long revision = -1;
        private List<BlockPos> points = List.of();
        private int unlocated;
        private int index;
        private boolean controlsDirty;
        private Panel.Action review, previous, point, next, teleport;

        private void clearControls() {
            review = previous = point = next = teleport = null;
            controlsDirty = true;
        }

        private void clearSnapshot() {
            target = null;
            results = null;
            revision = -1;
            points = List.of();
            unlocated = index = 0;
        }

        private WorkResults source(Anchors.Anchor a) {
            return !delegated() && linked != null ? linked.results(a) : null;
        }

        private void sync(Anchors.Anchor a) {
            var src = source(a);
            long version = src == null ? -1 : src.differencesRevision(a);
            if (target != a || results != src || revision != version) {
                var selected = open && target == a && results == src ? selected() : null;
                target = a;
                results = src;
                revision = version;
                var snapshot = version < 0 ? null : src.differences(a);
                points = snapshot == null ? List.of() : snapshot.positions();
                unlocated = snapshot == null ? 0 : snapshot.unlocated();
                int retained = selected == null ? -1 : points.indexOf(selected);
                index = Math.max(0, retained);
                controlsDirty = true;
            }
            if (controlsDirty) {
                controlsDirty = false;
                widgetsState();
            }
        }

        private boolean current(Anchors.Anchor a) {
            var src = source(a);
            if (open && !visiting && target == a && src != null && results == src && revision >= 0
                    && src.differencesRevision(a) == revision && selected() != null
                    && present() && anchor() == a && association() == linked) {
                return true;
            }
            if (open && anchor() == a) {
                sync(a);
            }
            return false;
        }

        private int count() {
            return points.size() + unlocated;
        }

        private BlockPos selected() {
            return points.isEmpty() ? null : points.get(index);
        }

        private void show(Anchors.Anchor a) {
            if (anchor() != a || delegated() || editing || visiting || !present() || association() != linked) {
                return;
            }
            sync(a);
            if (count() == 0) {
                return;
            }

            open = true;
            index = 0;
            confirming = false;
            error = "";
            rebuildWidgets();
        }

        private void back() {
            open = false;
            error = "";
            rebuildWidgets();
            if (review != null && review.active) {
                setFocused(review);
            }
        }

        private void init(Anchors.Anchor a, int bar) {
            var back = addRenderableWidget(Panel.icon(x + 6, bar, "gui.back", Panel.Icon.BACK, this::back));
            int row = browserRow();
            previous = addRenderableWidget(Panel.icon(x + 10, y + row, "atelier.previous", Panel.Icon.BACK,
                    () -> move(a, -1)));
            point = button("atelier.differences.no_coordinates", 10 + Panel.STEP, row, w - 20 - 2 * Panel.STEP,
                    () -> {
                        if (current(a)) {
                            minecraft.keyboardHandler.setClipboard(RegionCoordinates.point(selected()).getString());
                        }
                    }).tonal();
            next = addRenderableWidget(Panel.icon(x + w - 10 - Panel.CONTROL, y + row, "atelier.next",
                    Panel.Icon.NEXT, () -> move(a, 1)));
            teleport = button("atelier.visit", 10, row + Panel.STEP, w - 20, () -> {
                var selected = selected();
                if (selected != null) {
                    visit(a, selected);
                }
            }).tonal();
            sync(a);
            setInitialFocus(back);
        }

        private int browserRow() {
            return Math.min(100, h - 60);
        }

        private void move(Anchors.Anchor a, int step) {
            if (current(a)) {
                index = Math.clamp(index + step, 0, points.size() - 1);
                widgetsState();
            }
        }

        private void widgetsState() {
            if (review != null) {
                int total = count();
                review.visible = total > 0;
                review.active = review.visible && !visiting;
                review.setMessage(review.visible
                        ? Component.translatable("atelier.differences.review", total)
                        : Component.translatable("atelier.differences.title"));
            }
            if (point != null) {
                var selected = selected();
                point.setMessage(selected == null
                        ? Component.translatable("atelier.differences.no_coordinates")
                        : RegionCoordinates.point(selected));
                point.help(selected == null ? null : Component.translatable("atelier.differences.copy"));
                teleport.help(selected == null ? null : Component.translatable("atelier.differences.visit_help"));
                point.active = teleport.active = selected != null && !visiting;
                previous.active = point.active && index > 0;
                next.active = point.active && index + 1 < points.size();
            }
        }

        private void paint(Anchors.Anchor a, GuiGraphicsExtractor g, int mx, int my, float delta, int titleY) {
            sync(a);
            int left = x + 17;
            int span = w - 34;
            int row = y + browserRow();
            int first = y + (embedded() ? 27 : 31);
            int step = Math.clamp((row - first - 12) / 3, 9, 13);
            line(g, Component.translatable("atelier.differences.title"), x + 30, titleY, w - 40, mx, my, Panel.INK);
            line(g, Component.translatable("atelier.permission", Component.translatable(permission(a).key)),
                    left, first, span, mx, my, Panel.INK);
            line(g, history(problem(a)), left, first + step, span, mx, my, 0xffffed58);
            int total = count();
            var pending = total == 0
                    ? Component.translatable("atelier.differences.empty")
                    : Component.translatable("atelier.conflicts", total);
            line(g, pending, left, first + 2 * step, span, mx, my, Panel.INK);
            boolean located = selected() != null;
            var position = located
                    ? Component.translatable("atelier.differences.index", index + 1, points.size())
                    : Component.empty();
            if (unlocated > 0) {
                position.append(located ? "    " : "")
                        .append(Component.translatable("atelier.differences.unlocated", unlocated));
            }
            line(g, position, left, first + 3 * step, span, mx, my, Panel.MUTED);
            if (!error.isEmpty()) {
                line(g, Component.translatable(error), left, y + h - 16, span, mx, my, Panel.RED);
            }
            widgets(g, mx, my, delta);
        }
    }
}
