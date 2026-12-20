package me.bluefunny.atelier.client.ui;

import org.lwjgl.glfw.GLFW;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import me.bluefunny.atelier.client.Anchors;
import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.AtelierSession;
import me.bluefunny.atelier.protocol.Values;

final class SelectionDetails extends Window {
    private final Anchors anchors;
    private int id, x, y, w, h;
    private boolean editing, confirming, visiting;
    private Panel.Field field;
    private String error = "";
    private boolean problem, locked;
    private AtelierSession source;
    private AtelierSession linked;
    private ManagedSelection managed;

    void owner(ManagementPage.Owner owner, com.google.gson.JsonObject row, Runnable refresh) {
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
        } else if (background)
            rebuildWidgets();
        else
            cancel();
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
        if (!delegated() && this.id == id && this.source == source)
            return;
        managed = null;
        this.id = id;
        this.source = source;
        editing = confirming = false;
        error = "";
        field = null;
        rebuildWidgets();
    }
    private Anchors.Anchor anchor() {
        if (delegated())
            return managed.anchor;
        for (var a : anchors.managed())
            if (a.id() == id)
                return a;
        return null;
    }
    @Override
    protected void update() {
        if (delegated()) {
            managed.check(this);
            return;
        }
        var current = anchor();
        if (current == null || source != null && !source.conversations().all().contains(source))
            onClose();
        else if (!editing && (linked != association() || locked != anchors.locked(current)
                || problem == (linked == null ? AtelierClient.session() : linked).results().problem(current).isEmpty()))
            rebuildWidgets();
    }
    private AtelierSession association() {
        if (delegated())
            return null;
        var current = AtelierClient.session().conversations().linked(id);
        return current == null ? source : current;
    }
    @Override
    protected boolean embedded() {
        return source != null;
    }
    private void openLinked() {
        var next = association();
        if (next == null)
            return;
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
        if (embedded()) {
            var body = find(AtelierScreen.class).detailBounds(width, height);
            w = body.width();
            h = body.height();
            place(w, h, body.left(), body.top());
        } else {
            w = Math.min(width - 16, 340);
            h = Math.min(height - topMargin() - 8, linkedTitle().isEmpty() ? 196 : 208);
            place(w, h);
        }
        addRenderableWidget(source == null
                ? Panel.icon(x + w - 27, y + 4, "screen.atelier.close", Panel.Icon.CLOSE, this::onClose)
                : Panel.icon(x + 5, y + 3, "gui.back", Panel.Icon.BACK, this::onClose));
        var a = anchor();
        if (a == null)
            return;
        int line = y + actionsTop(), half = (w - 26) / 2;
        int actions = line - y + (embedded() ? 26 : 24);
        if (editing) {
            String value = field == null ? a.name() : field.getValue();
            field = addRenderableWidget(
                    new Panel.Field(font, x + 10, line, w - 20, 20, Component.translatable("atelier.rename")));
            field.setMaxLength(36);
            field.setValue(value);
            field.setHighlightPos(0);
            setInitialFocus(field);
            button("gui.done", 10, actions, half, this::save);
            button("gui.cancel", 16 + half, actions, half, this::cancel);
        } else {
            locked = locked(a);
            if (locked)
                confirming = false;
            problem = !problem(a).getString().isEmpty();
            if (problem)
                button("atelier.ack", w - 55, h - 20, 45, () -> {
                    if (delegated())
                        managed.acknowledge();
                    else
                        (linked == null ? AtelierClient.session() : linked).results().acknowledge(a);
                    rebuildWidgets();
                }).bounds(x + w - 55, y + h - 20, 45, 16);
            addRenderableWidget(new PermissionSlider(x + 10, line, w - 20, permission(a), value -> {
                if (delegated())
                    managed.request(this, "permission", value.name());
                else {
                    anchors.permission(a, value);
                    cancel();
                }
            })).active = !locked && source == null && (delegated() ? managed.parent() : anchors.parent(a)) == 0;
            if (source != null) {
                button("atelier.rename", 10, actions, half, this::rename);
                button("atelier.visit", 16 + half, actions, half, () -> visit(a)).active = !visiting;
                return;
            }
            button("atelier.visit", 10, line - y + 24, linkedTitle().isEmpty() ? w - 20 : half,
                    () -> visit(a)).active = !visiting;
            if (!linkedTitle().isEmpty())
                button("atelier.conversation.open", 16 + half, actions, half, this::openLinked).active = !delegated();
            button("atelier.rename", 10, line - y + 48, half, this::rename);
            button(locked ? "atelier.locked" : confirming ? "atelier.remove_confirm" : "atelier.remove", 16 + half,
                    line - y + 48, half, () -> {
                        if (!confirming && !Screen.hasShiftDown()) {
                            confirming = true;
                            rebuildWidgets();
                            return;
                        }
                        if (delegated()) {
                            managed.request(this, "remove", "");
                            return;
                        }
                        int i = anchors.managed().indexOf(a);
                        if (i >= 0)
                            anchors.remove(i);
                        onClose();
                    }).danger(confirming).confirm(confirming).active = !locked;
        }
    }
    private int actionsTop() {
        return embedded() ? Math.min(122, h - 66) : h - 91;
    }
    private Panel.Action button(String key, int dx, int dy, int width, Runnable run) {
        return addRenderableWidget(Panel.button(x + dx, y + dy, width, Component.translatable(key), run));
    }
    void rename() {
        editing = true;
        confirming = false;
        error = "";
        refreshContent();
        rebuildWidgets();
    }

    private void visit(Anchors.Anchor a) {
        if (delegated())
            managed.request(this, "visit", "");
        else
            travel(a);
    }
    void travel(Anchors.Anchor a) {
        visiting = true;
        error = "";
        rebuildWidgets();
        visitNearby(a, result -> {
            visiting = false;
            if (!present())
                return;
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

    static void visitNearby(Anchors.Anchor a, java.util.function.Consumer<String> callback) {
        var args = Values.box(a.bounds());
        args.addProperty("dimension", a.dimension());
        AtelierClient.session().link().call("selection_visit", args).whenComplete((reply, failure) -> {
            if (failure == null && Values.flag(reply, "visited", false))
                callback.accept("");
            else
                callback.accept(failure == null && "permission".equals(Values.text(reply, "error", ""))
                        ? "atelier.no_permission"
                        : "atelier.no_landing");
        });
    }

    private void save() {
        if (delegated()) {
            managed.request(this, "rename", field.getValue());
            return;
        }
        int i = anchors.managed().indexOf(anchor());
        if (i >= 0 && anchors.rename(i, field.getValue()))
            cancel();
        else
            error = "atelier.name_error";
    }
    private void cancel() {
        if (editing || confirming)
            refreshContent();
        editing = confirming = false;
        field = null;
        error = "";
        rebuildWidgets();
    }
    @Override
    public boolean keyPressed(int key, int scan, int mods) {
        if (editing && (key == GLFW.GLFW_KEY_ENTER || key == GLFW.GLFW_KEY_KP_ENTER)) {
            save();
            return true;
        }
        if ((editing || confirming) && key == GLFW.GLFW_KEY_ESCAPE) {
            cancel();
            return true;
        }
        return super.keyPressed(key, scan, mods);
    }
    @Override
    protected void paint(GuiGraphics g, int mx, int my, float delta) {
        var a = anchor();
        if (a == null)
            return;
        if (embedded())
            g.fill(x, y, x + w, y + h, Panel.alpha(0xff101f2b, opacity));
        else
            Panel.frame(g, x, y, w, h, opacity);
        g.drawString(font, Panel.fit(font, a.title(), w - 88), x + (source == null ? 11 : 30), y + 10, tint(Panel.AQUA),
                false);
        if (delegated())
            ManagementPage.ownerFrame(g, font, x, y, w, h, managed.owner.name(), opacity);
        if (locked(a))
            Panel.Icon.LOCK.draw(g, x + w - (source == null ? 38 : 16), y + 14, tint(Panel.MUTED));
        if (a.ai())
            g.drawString(font, "AI", x + w - (source == null ? 62 : 40), y + 10, tint(Anchors.AI_COLOR), false);
        int rows = linkedTitle().isEmpty() ? 5 : 6;
        int area = actionsTop();
        int first = y + Math.min(28, Math.max(20, area - rows * 10));
        int step = Math.min(13, (area - (first - y) - 10) / (rows - 1));
        if (step < 10) {
            first = y + 22;
            step = 11;
        }
        g.drawString(font,
                Component.translatable(a.ai() ? "atelier.ai.creator" : "atelier.owner",
                        delegated() ? managed.owner.name() : minecraft.player.getName().getString()),
                x + 11,
                first, tint(Panel.INK), false);
        String dim = a.worldName().equals(a.dimension()) ? a.dimension() : a.worldName() + " (" + a.dimension() + ")";
        g.drawString(font, Panel.fit(font, Component.translatable("atelier.dimension", dim).getString(), w - 22),
                x + 11, first + step, tint(Panel.MUTED), false);
        int begin = x + 11;
        String range = Component.translatable("atelier.range").getString();
        g.drawString(font, range, begin, first + step * 2, tint(Panel.MUTED), false);
        new RegionCoordinates(font, java.util.List.of(a)).draw(g, font, a, begin + font.width(range), first + step * 2,
                w - 22 - font.width(range), opacity);
        boolean compact = first - y + step * (rows - 1) + 10 > area;
        if (!compact)
            g.drawString(font,
                    Component.translatable("atelier.permission", Component.translatable(permission(a).key)),
                    begin,
                    first + step * 3, tint(Panel.MUTED), false);
        String state = Component.translatable("atelier.state").getString();
        String activity = delegated() ? managed.activity() : anchors.activity(a, System.nanoTime());
        int statusY = first + step * (compact ? 3 : 4);
        g.drawString(font, state, begin, statusY, tint(Panel.MUTED), false);
        g.drawString(font, Anchors.state(activity), begin + font.width(state), statusY,
                tint(delegated() ? Anchors.tint(activity, a.ai()) : anchors.color(a, activity)), false);
        if (!linkedTitle().isEmpty()) {
            int sx = compact ? begin + w / 3 : begin;
            g.drawString(font, Panel.fit(font,
                    Component.translatable("atelier.conversation.linked", linkedTitle()).getString(), x + w - 10 - sx),
                    sx, compact ? statusY : statusY + step, tint(Panel.MUTED), false);
        }
        var problem = problem(a);
        if (error.isEmpty() && !problem.getString().isEmpty()) {
            var text = Component.literal("! ").append(problem);
            var clipped = font.substrByWidth(text, w - 74);
            g.drawString(font, net.minecraft.locale.Language.getInstance().getVisualOrder(clipped), begin, y + h - 16,
                    tint(0xffffed58), false);
            if (mx >= begin && mx < x + w - 58 && my >= y + h - 22 && my < y + h - 2 && font.width(text) > w - 74)
                g.setTooltipForNextFrame(font, problem, mx, my);
        }
        if (!error.isEmpty())
            g.drawString(font, Component.translatable(error), x + 11, y + h - 16, tint(Panel.RED), false);
        widgets(g, mx, my, delta);
        paintRefresh(g, x + 10, y + area, w - 20, source == null ? 69 : 44);
    }
}
