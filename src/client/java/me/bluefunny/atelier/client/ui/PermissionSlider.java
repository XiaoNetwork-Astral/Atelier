package me.bluefunny.atelier.client.ui;

import java.util.function.Consumer;

import org.lwjgl.glfw.GLFW;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.network.chat.Component;

import me.bluefunny.atelier.client.Anchors.Permission;

/** Only commit on release. Dragging across Write must not briefly grant permission. */
final class PermissionSlider extends Button {
    private static final Permission[] STOPS = Permission.values();
    private final Consumer<Permission> commit;
    private final int selected;
    private int candidate = -1;

    PermissionSlider(int x, int y, int width, Permission value, Consumer<Permission> commit) {
        super(x, y, width, 20, Component.translatable("atelier.permission", Component.translatable(value.key)),
                button -> commit.accept(STOPS[(value.ordinal() + 1) % STOPS.length]), DEFAULT_NARRATION);
        this.commit = commit;
        selected = value.ordinal();
    }
    private int index(double x) {
        return Math.clamp((int) ((x - getX()) * STOPS.length / getWidth()), 0, STOPS.length - 1);
    }
    @Override
    public void onClick(double x, double y) {
        candidate = index(x);
    }
    @Override
    protected void onDrag(double x, double y, double dx, double dy) {
        if (candidate >= 0)
            candidate = index(x);
    }
    @Override
    public void onRelease(double x, double y) {
        if (candidate < 0)
            return;
        candidate = -1;
        if (isMouseOver(x, y) && index(x) != selected)
            commit.accept(STOPS[index(x)]);
    }
    @Override
    public boolean keyPressed(int key, int scan, int mods) {
        if (!active)
            return false;
        if (key == GLFW.GLFW_KEY_LEFT || key == GLFW.GLFW_KEY_RIGHT) {
            int next = selected + (key == GLFW.GLFW_KEY_LEFT ? -1 : 1);
            if (next >= 0 && next < STOPS.length)
                commit.accept(STOPS[next]);
            return true;
        }
        return super.keyPressed(key, scan, mods);
    }
    @Override
    protected void renderWidget(GuiGraphics g, int mx, int my, float delta) {
        int x = getX(), y = getY(), width = getWidth();
        var font = Minecraft.getInstance().font;
        int target = candidate < 0 ? selected : candidate;
        for (int i = 0; i < STOPS.length; i++) {
            int l = x + i * width / 3, r = x + (i + 1) * width / 3;
            boolean on = target == i;
            boolean hover = active && isHovered() && index(mx) == i;
            int color = i == 2 ? Panel.RED : Panel.AQUA;
            g.fill(l, y, r, y + 20, on ? (i == 2 ? 0xff552732 : 0xff225062) : hover ? 0xff294757 : 0xff1c3342);
            if (on)
                g.fill(l, y + 18, r, y + 20, color);
            if (i > 0 && !on && target != i - 1)
                g.fill(l, y + 4, l + 1, y + 16, 0xff3f6576);
            var label = Component.translatable(STOPS[i].key);
            g.drawString(font, label, (l + r - font.width(label)) / 2, y + 6,
                    !active ? Panel.MUTED : on ? color : Panel.INK, false);
        }
        if (isFocused())
            g.renderOutline(x, y, width, 20, Panel.MUTED);
    }
}
