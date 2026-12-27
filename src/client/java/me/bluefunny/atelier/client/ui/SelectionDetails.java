package me.bluefunny.atelier.client.ui;

import java.util.List;
import java.util.function.Consumer;

import com.google.gson.JsonObject;
import com.mojang.blaze3d.platform.InputConstants;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.locale.Language;
import net.minecraft.network.chat.Component;

import me.bluefunny.atelier.client.Anchors;
import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.AtelierSession;
import me.bluefunny.atelier.client.SelectionPanelData;
import me.bluefunny.atelier.client.SelectionPanelData.Node;
import me.bluefunny.atelier.protocol.Values;

final class SelectionDetails extends Window {
    private final Anchors anchors;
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
    private Panel.Field field;
    private String error = "";
    private boolean problem;
    private boolean locked;
    private AtelierSession source;
    private AtelierSession linked;
    private ManagedSelection managed;

    void owner(ManagementPage.Owner owner, JsonObject row, Runnable refresh) {
        managed = new ManagedSelection(owner, row, refresh);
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

    private boolean locked(Anchors.Anchor a) {
        return delegated() ? managed.locked() : anchors.locked(a);
    }

    private Anchors.Permission permission(Anchors.Anchor a) {
        return delegated() ? managed.permission() : anchors.permission(a);
    }

    private Component problem(Anchors.Anchor a) {
        return delegated()
                ? managed.problem()
                : (linked == null ? AtelierClient.session() : linked).results().problemLabel(a);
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
        if (background && (confirming || editing)) {
            cancel();
            failed("atelier.management.failed");
        } else if (background) {
            rebuildWidgets();
        } else {
            cancel();
        }
    }

    SelectionDetails(Screen parent, Anchors anchors, int id) {
        this(parent, anchors, id, null);
    }

    SelectionDetails(Screen parent, Anchors anchors, int id, AtelierSession source) {
        super(Component.translatable("atelier.details"), parent);
        this.anchors = anchors;
        this.id = id;
        this.source = source;
    }

    void select(int id, AtelierSession source) {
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
        this.id = id;
        if (treeOnly) {
            collapsed = true;
        }

        editing = confirming = false;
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
        } else if (!family.equals(nodes())
                || !editing && (!sessionTitle.equals(linkedTitle()) || linked != association()
                        || locked != anchors.locked(current)
                        || problem == (linked == null ? AtelierClient.session() : linked).results().problem(current)
                                .isEmpty())) {
            rebuildWidgets();
        }
    }

    private AtelierSession association() {
        if (delegated()) {
            return null;
        }
        var current = AtelierClient.session().conversations().linked(id);
        return current == null ? source : current;
    }

    @Override
    protected boolean embedded() {
        return source != null;
    }

    private void openLinked() {
        var next = association();
        if (next == null) {
            return;
        }

        next.conversations().select(next);
        var chat = find(AtelierScreen.class);
        if (chat != null) {
            chat.select(next);
            open(chat);
        } else {
            var previous = next.workspace().resume();
            var screen = previous == null ? new AtelierScreen(next.rootSession(), anchors) : previous;
            open(screen);
            screen.select(next);
        }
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
        var body = embedded() ? find(AtelierScreen.class).detailBounds(width, height) : null;
        w = embedded() ? body.width() : ManagementPage.listWidth(width);
        h = embedded() ? body.height() : Math.min(height - topMargin() - 8, 184);
        int available = width - w - (embedded() ? body.left() + 4 : 16);
        boolean wide = available >= 170;
        boolean expanded = !family.isEmpty() && !collapsed && (wide || treeOnly);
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
        int bar = y + (embedded() ? Panel.GAP : Panel.HEADER_Y);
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
            addRenderableWidget(new SessionLink(x + titleEnd, bar, size)).active = !delegated() && !embedded();
        }

        if (!expanded && !family.isEmpty()) {
            titleEnd -= Panel.CONTROL + (sessionTitle.isEmpty() ? 0 : Panel.GAP);
            addRenderableWidget(Panel.icon(x + titleEnd, bar, "atelier.region.tree_open", Panel.Icon.TREE, () -> {
                treeOnly = true;
                toggleTree();
            }).selected(true));
        }

        int line = y + actionsTop();
        int half = (w - 20 - Panel.GAP) / 2;
        int second = 10 + half + Panel.GAP;
        int other = w - second - 10;
        int actions = actionsTop() + (embedded() ? 1 : 2) * Panel.STEP;
        if (!editing || !embedded()) {
            locked = locked(a);
            addRenderableWidget(new PermissionSlider(x + 10, line, w - 20, permission(a), value -> {
                if (delegated()) {
                    managed.request(this, "permission", value.name());
                } else {
                    anchors.permission(a, value);
                    cancel();
                }
            })).active = !editing && !locked && source == null
                    && (delegated() ? managed.parent() : anchors.parent(a)) == 0;
        }

        if (editing) {
            String value = field == null ? a.name() : field.getValue();
            field = addRenderableWidget(
                    new Panel.Field(font, x + 10, y + actions - Panel.STEP, w - 20, Panel.CONTROL,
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

            problem = !problem(a).getString().isEmpty();
            if (problem) {
                button("atelier.ack", w - 55, h - 20, 45, () -> {
                    if (delegated()) {
                        managed.acknowledge();
                    } else {
                        (linked == null ? AtelierClient.session() : linked).results().acknowledge(a);
                    }

                    rebuildWidgets();
                }).bounds(x + w - 55, y + h - 20, 45, 16);
            }
            if (source != null) {
                button("atelier.rename", 10, actions, half, this::rename).quiet();
                button("atelier.visit", second, actions, other, () -> visit(a)).active = !visiting;
                return;
            }

            button("atelier.visit", 10, actions - Panel.STEP, w - 20,
                    () -> visit(a)).active = !visiting;
            button("atelier.rename", 10, actions, half, this::rename).quiet();
            var remove = button(locked ? "atelier.locked" : confirming ? "atelier.remove_confirm" : "atelier.remove",
                    second,
                    actions, other, () -> {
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

            remove.active = !locked;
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
        return embedded() ? Math.min(98, h - 62) : Math.min(102, h - 84);
    }

    private Panel.Action button(String key, int dx, int dy, int width, Runnable run) {
        return addRenderableWidget(Panel.button(x + dx, y + dy, width, Component.translatable(key), run));
    }

    void rename() {
        if (delegated() && managed.navigating()) {
            return;
        }
        editing = true;
        confirming = false;
        error = "";
        refreshContent();
        rebuildWidgets();
    }

    private void visit(Anchors.Anchor a) {
        if (delegated()) {
            managed.request(this, "visit", "");
        } else {
            travel(a);
        }
    }

    private void travel(Anchors.Anchor a) {
        visiting = true;
        error = "";
        rebuildWidgets();
        visitNearby(a, result -> {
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
        var args = Values.box(a.bounds());
        args.addProperty("dimension", a.dimension());
        AtelierClient.session().link().call("selection_visit", args).whenComplete((reply, failure) -> {
            if (failure == null && Values.flag(reply, "visited", false)) {
                callback.accept("");
            } else {
                callback.accept(failure == null && "permission".equals(Values.text(reply, "error", ""))
                        ? "atelier.no_permission"
                        : "atelier.no_landing");
            }
        });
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

    private void cancel() {
        if (editing || confirming) {
            refreshContent();
        }
        editing = confirming = false;
        field = null;
        error = "";
        rebuildWidgets();
    }

    @Override
    public boolean keyPressed(KeyEvent event) {
        int key = event.key();
        if (guiding()) {
            return super.keyPressed(event);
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
            Panel.Shape.PANE.fill(g, x + 3, y, fullWidth - 6, h - 4, tint(Panel.SURFACE));
        } else {
            frame(g, x, y, fullWidth, h, opacity);
        }

        if (delegated()) {
            ManagementPage.ownerFrame(g, font, x, y, fullWidth, h, managed.owner.name(), opacity);
        }
        int titleY = y + (embedded() ? 9 : 11);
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
        int rows = 5;
        int area = actionsTop();
        int first = y + (embedded() ? 30 : 34);
        int step = Math.clamp((area - (first - y) - 16) / (rows - 1), 10, 13);
        boolean compact = first - y + step * (rows - 1) + 16 > area;
        if (compact) {
            first = y + Math.clamp(area - 43, 26, embedded() ? 30 : 34);
            step = Math.clamp((area - (first - y) - 16) / (rows - 2), 9, 12);
        }

        Panel.Shape.PANE.fill(g, x + Panel.INSET, first - 4, w - 2 * Panel.INSET, step * (compact ? 3 : 4) + 16,
                tint(embedded() ? Panel.FLOATING : Panel.SURFACE));
        g.text(font,
                Component.translatable(a.ai() ? "atelier.ai.creator" : "atelier.owner",
                        delegated() ? managed.owner.name() : minecraft.player.getName().getString()),
                x + 17,
                first, tint(Panel.INK), false);
        String dim = a.worldName().equals(a.dimension()) ? a.dimension() : a.worldName() + " (" + a.dimension() + ")";
        g.text(font, Panel.fit(font, Component.translatable("atelier.dimension", dim).getString(), w - 34),
                x + 17, first + step, tint(Panel.MUTED), false);
        int begin = x + 17;
        String range = Component.translatable("atelier.range").getString();
        g.text(font, range, begin, first + step * 2, tint(Panel.MUTED), false);
        new RegionCoordinates(font, List.of(a)).draw(g, font, a, begin + font.width(range), first + step * 2,
                w - 34 - font.width(range), opacity);
        if (!compact) {
            g.text(font,
                    Component.translatable("atelier.permission", Component.translatable(permission(a).key)),
                    begin,
                    first + step * 3, tint(Panel.MUTED), false);
        }

        String state = Component.translatable("atelier.state").getString();
        String activity = delegated() ? managed.activity() : anchors.activity(a, System.nanoTime());
        int statusY = first + step * (compact ? 3 : 4);
        g.text(font, state, begin, statusY, tint(Panel.MUTED), false);
        g.text(font, Anchors.state(activity), begin + font.width(state), statusY,
                tint(delegated() ? Anchors.tint(activity, a.ai()) : anchors.color(a, activity)), false);
        var problem = problem(a);
        if (error.isEmpty() && !problem.getString().isEmpty()) {
            var text = Component.literal("! ").append(problem);
            var clipped = font.substrByWidth(text, w - 78);
            g.text(font, Language.getInstance().getVisualOrder(clipped), begin, y + h - 16,
                    tint(0xffffed58), false);
            if (mx >= begin && mx < x + w - 58 && my >= y + h - 22 && my < y + h - 2 && font.width(text) > w - 78) {
                Panel.tooltip(g, font, problem, mx, my);
            }
        }

        if (!error.isEmpty()) {
            g.text(font, Component.translatable(error), x + 11, y + h - 16, tint(Panel.RED), false);
        }
        widgets(g, mx, my, delta);
        paintRefresh(g, x + 10, y + area, w - 20, source == null ? 69 : 44);
    }
}
