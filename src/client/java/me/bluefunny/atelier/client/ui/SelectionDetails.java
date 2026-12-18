package me.bluefunny.atelier.client.ui;

import org.lwjgl.glfw.GLFW;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import me.bluefunny.atelier.client.Anchors;
import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.protocol.Values;

final class SelectionDetails extends Window {
    private final Anchors anchors;
    private int id, x, y, w, h;
    private boolean editing, confirming, visiting;
    private Panel.Field field;
    private String error = "";
    private boolean problem, locked;

    SelectionDetails(Screen parent, Anchors anchors, int id) {
        super(Component.translatable("atelier.details"), parent);
        this.anchors = anchors;
        this.id = id;
    }

    void select(int id) {
        if (this.id == id)
            return;
        this.id = id;
        editing = confirming = false;
        error = "";
        field = null;
        rebuildWidgets();
    }
    private Anchors.Anchor anchor() {
        for (var a : anchors.managed())
            if (a.id() == id)
                return a;
        return null;
    }
    @Override
    protected void update() {
        var current = anchor();
        if (current == null)
            onClose();
        else if (!editing && (locked != anchors.locked(current)
                || problem == AtelierClient.session().results().problem(current).isEmpty()))
            rebuildWidgets();
    }
    @Override
    protected void positioned(int left, int top) {
        x = left;
        y = top;
    }
    @Override
    protected void init() {
        w = Math.min(width - 16, 340);
        h = Math.min(height - 12, 196);
        place(w, h);
        addRenderableWidget(Panel.icon(x + w - 27, y + 4, "screen.atelier.close", Panel.Icon.CLOSE, this::onClose));
        var a = anchor();
        if (a == null)
            return;
        int line = y + h - 91, half = (w - 26) / 2;
        if (editing) {
            String value = field == null ? a.name() : field.getValue();
            field = addRenderableWidget(
                    new Panel.Field(font, x + 10, line, w - 20, 20, Component.translatable("atelier.rename")));
            field.setMaxLength(36);
            field.setValue(value);
            setInitialFocus(field);
            button("gui.done", 10, line - y + 25, half, this::save);
            button("gui.cancel", 16 + half, line - y + 25, half, this::cancel);
        } else {
            locked = anchors.locked(a);
            if (locked)
                confirming = false;
            var results = AtelierClient.session().results();
            problem = !results.problem(a).isEmpty();
            if (problem)
                button("atelier.ack", w - 55, h - 20, 45, () -> {
                    results.acknowledge(a);
                    rebuildWidgets();
                }).bounds(x + w - 55, y + h - 20, 45, 16);
            addRenderableWidget(new PermissionSlider(x + 10, line, w - 20, anchors.permission(a), value -> {
                anchors.permission(a, value);
                cancel();
            })).active = !locked;
            button("atelier.visit", 10, line - y + 24, w - 20, () -> visit(a)).active = !visiting;
            button("atelier.rename", 10, line - y + 48, half, this::rename);
            button(locked ? "atelier.locked" : confirming ? "atelier.remove_confirm" : "atelier.remove", 16 + half,
                    line - y + 48, half, () -> {
                        if (!confirming && !Screen.hasShiftDown()) {
                            confirming = true;
                            rebuildWidgets();
                            return;
                        }
                        int i = anchors.managed().indexOf(a);
                        if (i >= 0)
                            anchors.remove(i);
                        onClose();
                    }).danger(confirming).active = !locked;
        }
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
        int i = anchors.managed().indexOf(anchor());
        if (i >= 0 && anchors.rename(i, field.getValue()))
            cancel();
        else
            error = "atelier.name_error";
    }
    private void cancel() {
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
        Panel.frame(g, x, y, w, h, 1);
        g.drawString(font, Panel.fit(font, a.title(), w - 44), x + 11, y + 10, Panel.AQUA, false);
        int first = y + Math.min(28, h - 148);
        int step = Math.min(13, (h - 102 - (first - y)) / 4);
        g.drawString(font, Component.translatable("atelier.owner", minecraft.player.getName().getString()), x + 11,
                first, Panel.INK, false);
        String dim = a.worldName().equals(a.dimension()) ? a.dimension() : a.worldName() + " (" + a.dimension() + ")";
        g.drawString(font, Panel.fit(font, Component.translatable("atelier.dimension", dim).getString(), w - 22),
                x + 11, first + step, Panel.MUTED, false);
        int begin = x + 11;
        String range = Component.translatable("atelier.range").getString();
        g.drawString(font, range, begin, first + step * 2, Panel.MUTED, false);
        new RegionCoordinates(font, java.util.List.of(a)).draw(g, font, a, begin + font.width(range), first + step * 2,
                w - 22 - font.width(range));
        g.drawString(font,
                Component.translatable("atelier.permission", Component.translatable(anchors.permission(a).key)), begin,
                first + step * 3, Panel.MUTED, false);
        String state = Component.translatable("atelier.state").getString();
        String activity = anchors.activity(a, System.nanoTime());
        g.drawString(font, state, begin, first + step * 4, Panel.MUTED, false);
        g.drawString(font, Anchors.state(activity), begin + font.width(state), first + step * 4,
                anchors.color(a, activity), false);
        String problem = AtelierClient.session().results().problem(a);
        if (error.isEmpty() && !problem.isEmpty()) {
            g.drawString(font, Panel.fit(font, "! " + problem, w - 74), begin, y + h - 16, 0xffffed58, false);
            if (mx >= begin && mx < x + w - 58 && my >= y + h - 22 && my < y + h - 2 && font.width(problem) > w - 74)
                g.setTooltipForNextFrame(font, Component.literal(problem), mx, my);
        }
        if (!error.isEmpty())
            g.drawString(font, Component.translatable(error), x + 11, y + h - 16, Panel.RED, false);
        widgets(g, mx, my, delta);
        paintRefresh(g, x + 10, y + h - 91, w - 20, 69);
    }
}
