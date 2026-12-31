package me.bluefunny.atelier.client.ui;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntConsumer;

import com.mojang.blaze3d.platform.InputConstants;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;

import me.bluefunny.atelier.client.Anchors;
import me.bluefunny.atelier.client.SelectionPanelData.Node;

/** A pannable graph, laid out once per family change. Each leaf owns one column. */
final class SelectionTree extends Button {
    private static final int CARD_HEIGHT = 28;
    private static final int LEVEL = 46;
    private static final int PAN_SLOP = 2;

    private static final class Branch {
        final Node node;
        final Branch parent;
        final List<Branch> children = new ArrayList<>();
        final int depth;
        int cx;
        int cy;

        Branch(Node node, Branch parent) {
            this.node = node;
            this.parent = parent;
            this.depth = parent == null ? 0 : parent.depth + 1;
            if (parent != null) {
                parent.children.add(this);
            }
        }
    }

    private final Map<Integer, Branch> branches = new LinkedHashMap<>();
    private final int selected;
    private final int cardWidth;
    private final int overflowX;
    private final int overflowY;
    private final IntConsumer select;
    private int panX;
    private int panY;
    private double pressX;
    private double pressY;
    private int startX;
    private int startY;
    private boolean panning;
    private Branch pressed;
    private Branch cursor;

    SelectionTree(int x, int y, int width, int height, List<Node> nodes, int selected, IntConsumer select,
            SelectionTree previous) {
        super(x, y, width, height, Component.translatable("atelier.region.tree"), b -> {
        }, DEFAULT_NARRATION);
        this.selected = selected;
        this.select = select;
        int depth = 0;
        int leaves = 0;

        for (var node : nodes) {
            var item = new Branch(node, branches.get(node.parent()));
            branches.put(node.id(), item);
            depth = Math.max(depth, item.depth);
        }

        cursor = branches.get(selected);
        for (var b : branches.values()) {
            if (b.children.isEmpty()) {
                leaves++;
            }
        }

        int column = Math.clamp((width - 4) / leaves, 86, 128);
        cardWidth = column - 10;
        int total = leaves * column;
        int tall = depth * LEVEL + CARD_HEIGHT + 12;
        overflowX = Math.max(0, total - width);
        overflowY = Math.max(0, tall - height);
        int left = Math.max(0, (width - total) / 2);
        int top = Math.max(0, (height - tall) / 2);
        int leaf = 0;

        for (var b : branches.values()) {
            if (b.children.isEmpty()) {
                b.cx = left + column / 2 + column * leaf++;
            }
            b.cy = top + 6 + CARD_HEIGHT / 2 + b.depth * LEVEL;
        }

        for (var b : new ArrayList<>(branches.values()).reversed()) {
            if (!b.children.isEmpty()) {
                b.cx = (b.children.getFirst().cx + b.children.getLast().cx) / 2;
            }
        }

        if (previous != null && branches.keySet().equals(previous.branches.keySet())) {
            pan(previous.panX, previous.panY);
            if (previous.selected != selected) {
                reveal(cursor);
            } else if (previous.cursor != null) {
                cursor = branches.get(previous.cursor.node.id());
            }
        } else {
            pan(cursor.cx - width / 2, cursor.cy - height / 2);
        }
    }

    private void pan(int x, int y) {
        panX = Math.clamp(x, 0, overflowX);
        panY = Math.clamp(y, 0, overflowY);
    }

    private void reveal(Branch b) {
        int side = cardWidth / 2 + 4;
        int vertical = CARD_HEIGHT / 2 + 4;
        pan(revealAxis(panX, b.cx, side, getWidth()), revealAxis(panY, b.cy, vertical, getHeight()));
    }

    private static int revealAxis(int pan, int center, int halfSize, int viewport) {
        return viewport < halfSize * 2
                ? center - viewport / 2
                : Math.clamp(pan, center + halfSize - viewport, center - halfSize);
    }

    private Branch hit(double x, double y) {
        if (!isMouseOver(x, y)) {
            return null;
        }
        for (var b : branches.values()) {
            int left = getX() + b.cx - panX - cardWidth / 2;
            int top = getY() + b.cy - panY - CARD_HEIGHT / 2;
            if (x >= left && x < left + cardWidth && y >= top && y < top + CARD_HEIGHT) {
                return b;
            }
        }

        return null;
    }

    boolean scroll(double x, double y, double dx, double dy) {
        if (!isMouseOver(x, y)) {
            return false;
        }
        boolean across = Minecraft.getInstance().hasShiftDown() || overflowY == 0;
        pan(panX - (int) Math.round((across ? dy + dx : dx) * LEVEL),
                panY - (across ? 0 : (int) Math.round(dy * LEVEL)));
        return true;
    }

    @Override
    public void onClick(MouseButtonEvent event, boolean doubleClick) {
        double x = event.x();
        double y = event.y();
        pressed = hit(x, y);
        pressX = x;
        pressY = y;
        startX = panX;
        startY = panY;
        panning = false;
    }

    @Override
    protected void onDrag(MouseButtonEvent event, double dx, double dy) {
        double x = event.x();
        double y = event.y();
        if (panning || Math.abs(x - pressX) > PAN_SLOP || Math.abs(y - pressY) > PAN_SLOP) {
            panning = true;
            pressed = null;
            pan(startX + (int) Math.round(pressX - x), startY + (int) Math.round(pressY - y));
        }
    }

    @Override
    public void onRelease(MouseButtonEvent event) {
        double x = event.x();
        double y = event.y();
        var item = pressed;
        pressed = null;
        if (item != null && Math.abs(x - pressX) <= PAN_SLOP && Math.abs(y - pressY) <= PAN_SLOP
                && hit(x, y) == item) {
            cursor = item;
            select.accept(item.node.id());
        }
    }

    @Override
    public boolean keyPressed(KeyEvent event) {
        int key = event.key();
        if (!active) {
            return false;
        }

        switch (key) {
            case InputConstants.KEY_UP -> {
                if (cursor.parent != null) {
                    cursor = cursor.parent;
                }
            }

            case InputConstants.KEY_DOWN -> {
                if (!cursor.children.isEmpty()) {
                    cursor = cursor.children.getFirst();
                }
            }

            case InputConstants.KEY_LEFT, InputConstants.KEY_RIGHT -> {
                if (cursor.parent != null) {
                    var siblings = cursor.parent.children;
                    int delta = key == InputConstants.KEY_LEFT ? -1 : 1;
                    cursor = siblings.get(Math.clamp(siblings.indexOf(cursor) + delta, 0, siblings.size() - 1));
                }
            }

            case InputConstants.KEY_RETURN, InputConstants.KEY_NUMPADENTER, InputConstants.KEY_SPACE -> {
                select.accept(cursor.node.id());
                return true;
            }
            default -> {
                return false;
            }
        }

        reveal(cursor);
        return true;
    }

    private int color(int rgb) {
        return Panel.alpha(rgb, alpha);
    }

    @Override
    protected void extractContents(GuiGraphicsExtractor g, int mx, int my, float delta) {
        int x = getX();
        int y = getY();
        int w = getWidth();
        int h = getHeight();
        var font = Minecraft.getInstance().font;
        var hover = hit(mx, my);
        g.enableScissor(x, y, x + w, y + h);
        int line = color(0xff577d91);

        for (var b : branches.values()) {
            if (b.children.isEmpty()) {
                continue;
            }
            int cx = x + b.cx - panX;
            int cy = y + b.cy - panY;
            int mid = cy + LEVEL / 2;
            g.fill(cx, cy + CARD_HEIGHT / 2, cx + 1, mid + 1, line);
            g.fill(x + b.children.getFirst().cx - panX, mid, x + b.children.getLast().cx - panX + 1, mid + 1, line);

            for (var child : b.children) {
                int column = x + child.cx - panX;
                g.fill(column, mid, column + 1, y + child.cy - panY - CARD_HEIGHT / 2, line);
            }
        }

        for (var b : branches.values()) {
            int left = x + b.cx - panX - cardWidth / 2;
            int top = y + b.cy - panY - CARD_HEIGHT / 2;
            if (left + cardWidth <= x || left >= x + w || top + CARD_HEIGHT <= y || top >= y + h) {
                continue;
            }

            boolean current = b.node.id() == selected;
            boolean focus = b == hover || isFocused() && cursor == b;
            int accent = color(Anchors.tint(b.node.activity(), b.node.ai()));
            Panel.surface(g, left, top, cardWidth, CARD_HEIGHT,
                    color(current ? Panel.SELECTED : focus ? Panel.TONAL : Panel.SURFACE));
            if (current || focus) {
                Panel.outline(g, left, top, cardWidth, CARD_HEIGHT, color(current ? Panel.AQUA : Panel.MUTED));
            }

            String title = Panel.fit(font, b.node.title(), cardWidth - 10);
            g.text(font, title, left + (cardWidth - font.width(title)) / 2, top + 4,
                    color(current ? Panel.ON_SELECTED : Panel.INK), false);
            String status = Panel.fit(font, Anchors.state(b.node.activity()), cardWidth - 15);
            int start = left + (cardWidth - font.width(status) - 7) / 2;
            g.fill(start, top + 18, start + 4, top + 22, accent);
            g.text(font, status, start + 7, top + 16, accent, false);
            if (b == hover && !title.equals(b.node.title())) {
                Panel.tooltip(g, font, Component.literal(b.node.title()), mx, my);
            }
        }

        if (overflowX > 0) {
            int begin = x + w * panX / (w + overflowX);
            g.fill(begin, y + h - 2, begin + w * w / (w + overflowX), y + h, color(Panel.MUTED));
        }
        if (overflowY > 0) {
            int begin = y + h * panY / (h + overflowY);
            g.fill(x + w - 2, begin, x + w, begin + h * h / (h + overflowY), color(Panel.MUTED));
        }

        g.disableScissor();
    }
}
