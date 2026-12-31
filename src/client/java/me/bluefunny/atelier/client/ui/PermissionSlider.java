package me.bluefunny.atelier.client.ui;

import java.util.function.Consumer;
import java.util.function.Predicate;

import com.mojang.blaze3d.platform.InputConstants;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;

import me.bluefunny.atelier.client.Anchors.Permission;

/** Only commit on release. Dragging across Write must not briefly grant permission. */
final class PermissionSlider extends Button {
    private static final Permission[] STOPS = Permission.values();
    private final Consumer<Permission> commit;
    private final int selected;
    private final int allowed;
    private int candidate = -1;

    PermissionSlider(int x, int y, int width, Permission value, Predicate<Permission> canChange,
            Consumer<Permission> commit) {
        super(x, y, width, Panel.CONTROL,
                Component.translatable("atelier.permission", Component.translatable(value.key)),
                button -> ((PermissionSlider) button).cycle(), DEFAULT_NARRATION);
        this.commit = commit;
        selected = value.ordinal();
        int mask = 0;
        for (int i = 0; i < STOPS.length; i++) {
            if (i != selected && canChange.test(STOPS[i])) {
                mask |= 1 << i;
            }
        }

        allowed = mask;
        active = allowed != 0;
    }

    private boolean enabled(int stop) {
        return active && (allowed & (1 << stop)) != 0;
    }

    private void cycle() {
        for (int i = 1; i < STOPS.length; i++) {
            int next = (selected + i) % STOPS.length;
            if (enabled(next)) {
                commit.accept(STOPS[next]);
                return;
            }
        }
    }

    private int index(double x) {
        return Math.clamp((int) ((x - getX() + Panel.GAP / 2) * STOPS.length / (getWidth() + Panel.GAP)), 0,
                STOPS.length - 1);
    }

    @Override
    public void onClick(MouseButtonEvent event, boolean doubleClick) {
        candidate = index(event.x());
    }

    @Override
    protected void onDrag(MouseButtonEvent event, double dx, double dy) {
        if (candidate >= 0) {
            candidate = index(event.x());
        }
    }

    @Override
    public void onRelease(MouseButtonEvent event) {
        double x = event.x();
        double y = event.y();
        if (candidate < 0) {
            return;
        }

        candidate = -1;
        int next = index(x);
        if (isMouseOver(x, y) && enabled(next)) {
            commit.accept(STOPS[next]);
        }
    }

    @Override
    public boolean keyPressed(KeyEvent event) {
        int key = event.key();
        if (!active) {
            return false;
        }
        if (key == InputConstants.KEY_LEFT || key == InputConstants.KEY_RIGHT) {
            int direction = key == InputConstants.KEY_LEFT ? -1 : 1;
            for (int next = selected + direction; next >= 0 && next < STOPS.length; next += direction) {
                if (enabled(next)) {
                    commit.accept(STOPS[next]);
                    break;
                }
            }

            return true;
        }
        return super.keyPressed(event);
    }

    @Override
    protected void extractContents(GuiGraphicsExtractor g, int mx, int my, float delta) {
        int x = getX();
        int y = getY();
        int width = getWidth();
        var font = Minecraft.getInstance().font;
        int target = candidate >= 0 && enabled(candidate) ? candidate : selected;

        for (int i = 0; i < STOPS.length; i++) {
            int l = x + i * (width + Panel.GAP) / STOPS.length;
            int r = x + (i + 1) * (width + Panel.GAP) / STOPS.length - Panel.GAP;
            boolean on = target == i;
            boolean editable = enabled(i);
            boolean hover = editable && isHovered() && index(mx) == i;
            boolean deny = STOPS[i] == Permission.DENY;
            int color = deny ? Panel.RED : Panel.AQUA;
            int tone = on ? (deny ? 0xff552732 : Panel.SELECTED) : hover ? Panel.TONAL : Panel.FLOATING;
            (on ? Panel.Shape.ROUND : Panel.Shape.MEDIUM).fill(g, l, y, r - l, getHeight(), Panel.alpha(tone, alpha));
            var name = Component.translatable(STOPS[i].key);
            String label = Panel.fit(font, name.getString(), r - l - 8);
            int textWidth = font.width(label);
            boolean check = on && r - l >= textWidth + 23;
            int start = (l + r - textWidth - (check ? 15 : 0)) / 2;
            if (check) {
                Panel.Icon.CHECK.draw(g, start + 5, y + getHeight() / 2,
                        Panel.alpha(color, alpha));
            } else if (on) {
                g.fill(l + 6, y + getHeight() - 2, r - 6, y + getHeight(), Panel.alpha(color, alpha));
            }

            g.text(font, label, start + (check ? 15 : 0), y + (getHeight() - 8) / 2,
                    Panel.alpha(on ? color : editable ? Panel.INK : Panel.MUTED, alpha), false);
            if (!label.equals(name.getString()) && isHovered() && index(mx) == i) {
                Panel.tooltip(g, font, name, mx, my);
            }
        }
        if (isFocused() && Minecraft.getInstance().getLastInputType().isKeyboard()) {
            Panel.outline(g, x - 1, y - 1, width + 2, getHeight() + 2, Panel.alpha(Panel.FOCUS, alpha));
        }
    }
}
