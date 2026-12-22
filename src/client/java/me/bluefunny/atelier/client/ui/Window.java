package me.bluefunny.atelier.client.ui;

import java.util.ArrayList;
import java.util.List;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import me.bluefunny.atelier.client.AtelierClient;

/** The front window is Minecraft's screen. Other windows keep their widgets and drafts. */
abstract class Window extends Screen {
    private List<Window> windows = new ArrayList<>();
    private Window dragParent;
    private long opened, refreshed, raised;
    private float raisedFrom;
    private Window previousPage;
    private WindowTips tips;

    final void replacePage(Window next) {
        var chat = find(AtelierScreen.class);
        previousPage = null;
        dismiss(false);
        next.previousPage = this;
        chat.open(next);
    }

    protected float opacity = 1;
    final int tint(int color) {
        return Panel.alpha(color, opacity);
    }
    protected long blurred;

    final void suspend() {
        var workspace = AtelierClient.session().workspace();
        if (!workspace.flag("closeOnEscape") && minecraft.level != null)
            hideForHud();
    }

    final void hideForHud() {
        var workspace = AtelierClient.session().workspace();
        for (var window : windows) {
            window.blurred = System.nanoTime();
            window.dragging = false;
            window.dragParent = null;
            window.closeMenu();
            if (window instanceof AtelierScreen chat)
                chat.cancelQueueEdit();
        }
        workspace.suspend(this);
        switchTo(null);
    }

    final void discard() {
        for (var window : windows)
            window.dispose();
        windows.clear();
    }

    final void hud(GuiGraphics g) {
        var page = activePage();
        boolean covered = !minecraft.options.hideGui && page != null;
        for (var window : List.copyOf(windows)) {
            if (minecraft.options.hideGui && !(window instanceof AtelierScreen) || window.embedded() && window != page)
                continue;
            if (window.width != g.guiWidth() || window.height != g.guiHeight())
                window.resize(minecraft, g.guiWidth(), g.guiHeight());
            window.coverBelow(g);
            if (window instanceof AtelierScreen chat)
                chat.hudChat(g, covered);
            else
                window.dim(g, 0f);
            g.nextStratum();
        }
    }

    // Preserve the world through faded panels, but never show text from two stacked windows at once.
    private void coverBelow(GuiGraphics g) {
        if (embedded() || minecraft.options.hideGui)
            return;
        var background = AtelierClient.session().workspace().hudWindows(minecraft);
        if (background != null && background.windows != windows)
            coverBelow(g, background.windows);
        coverBelow(g, windows);
    }

    private void coverBelow(GuiGraphics g, List<Window> stack) {
        for (var lower : stack) {
            if (lower == this)
                break;
            if (lower.embedded() && lower != lower.activePage())
                continue;
            int left = Math.max(frameX, lower.frameX), top = Math.max(frameY, lower.frameY);
            int right = Math.min(frameX + frameWidth, lower.frameX + lower.frameWidth);
            int bottom = Math.min(frameY + frameHeight, lower.frameY + lower.frameHeight);
            if (left < right && top < bottom)
                g.fill(left, top, right, bottom, 0xff101f2b);
        }
    }

    private void dim(GuiGraphics g, float delta) {
        float progress = Math.clamp((System.nanoTime() - blurred) / 260_000_000f, 0f, 1f);
        opacity = 1 - .55f * progress * (2 - progress);
        try {
            paint(g, -1, -1, delta);
        } finally {
            opacity = 1;
        }
    }

    private static final float OPEN_NS = 185_000_000f;

    protected final void refreshContent() {
        refreshed = System.nanoTime();
    }
    protected final void paintRefresh(GuiGraphics g, int left, int top, int w, int h) {
        if (refreshed == 0)
            return;
        float t = (System.nanoTime() - refreshed) / 215_000_000f;
        if (t >= 1)
            return;
        // The new page is revealed only behind the trailing edge of the opaque wipe.
        float progress = t * t * (3 - 2 * t);
        int leading = Math.round(w * Math.min(1, progress * 2));
        int trailing = Math.round(w * Math.max(0, progress * 2 - 1));
        g.nextStratum();
        if (leading < w)
            g.fill(left + leading, top, left + w, top + h, 0xff101f2b);
        g.fill(left + trailing, top, left + leading, top + h, 0xff304b5b);
    }

    // Keep outgoing content visual only. Never keep credential forms for the exit transition.
    record Exit(int x, int y, int w, int h, long start, java.util.function.Consumer<GuiGraphics> outgoing) {
        boolean render(GuiGraphics g) {
            float t = (System.nanoTime() - start) / 155_000_000f;
            if (t >= 1)
                return false;
            int width = Math.max(2, Math.round(w * (1 - t) * (1 - t)));
            g.nextStratum();
            if (outgoing == null)
                Panel.frame(g, x, y, width, h, 1 - t);
            else {
                g.enableScissor(x, y, x + width, y + h + 3);
                outgoing.accept(g);
                g.fill(x, y, x + width, y + h, Panel.alpha(0xff101f2b, t));
                g.disableScissor();
            }
            g.fill(x + width - 2, y, x + width, y + h, Panel.alpha(Panel.AQUA, 1 - t));
            return true;
        }
    }
    private boolean switching, dragging;
    private int frameX = -1, frameY, frameWidth, frameHeight;
    private double grabX, grabY;
    private Component tooltip;
    private int tooltipX, tooltipY;

    final void hover(Component text, int x, int y) {
        tooltip = text;
        tooltipX = x;
        tooltipY = y;
    }

    final int noticeTop(int left, int stackHeight) {
        int top = 7;
        if (frameX + frameWidth <= left || top + stackHeight <= frameY)
            return top;
        int below = frameY + frameHeight + 5;
        if (below + stackHeight <= height)
            return below;
        int afterTitle = frameY + Panel.HEADER + 3;
        // Reserve the header and look for a free stretch beside the visible controls.
        int painted = stackHeight - Panel.GAP;
        for (int gap = Panel.GAP; gap >= 0; gap -= Panel.GAP) {
            int candidate = afterTitle;
            while (candidate + painted <= height - Panel.GAP) {
                int next = candidate;
                for (var child : children()) {
                    if (!(child instanceof AbstractWidget widget) || !widget.visible)
                        continue;
                    int right = widget instanceof Panel.Field field
                            ? field.fieldRight()
                            : widget.getX() + widget.getWidth();
                    int bottom = widget.getY() + widget.getHeight();
                    if (right + gap > left && candidate < bottom + gap && candidate + painted + gap > widget.getY())
                        next = Math.max(next, bottom + gap);
                }
                if (next == candidate)
                    return candidate;
                candidate = next;
            }
        }
        return afterTitle + 36 <= height ? afterTitle : top;
    }
    private Screen fallback;

    Window(Component title, Screen parent) {
        super(title);
        windows.add(this);
        fallback = parent;
    }

    final <T extends Window> T find(Class<T> type) {
        for (var window : windows)
            if (type.isInstance(window))
                return type.cast(window);
        return null;
    }

    protected final void resumeWindow() {
        if (windows.isEmpty())
            windows.add(this);
        opened = System.nanoTime() - (long) OPEN_NS;
        refreshed = 0;
    }

    final void open(Window next) {
        var existing = find(next.getClass());
        if (existing != null) {
            existing.raise();
            return;
        }
        AtelierClient.session().workspace().exit(null);
        next.windows = windows;
        next.fallback = null;
        next.raise();
    }

    // A page replaces the chat body even while a separate floating window has focus.
    final Window activePage() {
        for (var candidate : windows.reversed()) {
            if (candidate.embedded())
                return candidate;
            if (candidate instanceof AtelierScreen)
                break;
        }
        return null;
    }

    final boolean overlaps(AbstractWidget widget) {
        return widget.getX() < frameX + frameWidth && widget.getX() + widget.getWidth() > frameX
                && widget.getY() < frameY + frameHeight && widget.getY() + widget.getHeight() > frameY;
    }

    private void raise() {
        if (this instanceof AtelierScreen)
            for (var window : List.copyOf(windows))
                if (window.embedded())
                    window.dismiss(false);
        if (this == net.minecraft.client.Minecraft.getInstance().screen)
            return;
        var current = windows.getLast();
        current.blurred = System.nanoTime();
        windows.remove(this);
        windows.add(this);
        current.switchTo(this);
    }

    final void switchTo(Screen next) {
        switching = true;
        try {
            minecraft.setScreen(next);
        } finally {
            switching = false;
        }
    }

    protected final boolean exposed() {
        return minecraft.screen == this && !minecraft.options.hideGui && menu == null && closingMenu.isEmpty()
                && System.nanoTime() - opened >= OPEN_NS;
    }

    protected final boolean present() {
        return !windows.isEmpty() && (minecraft.screen == windows.getLast()
                || AtelierClient.session().workspace().suspended(windows.getLast())) && windows.contains(this);
    }

    @Override
    public void onClose() {
        dismiss(true);
    }
    protected final void dismiss(boolean animate) {
        if (!windows.remove(this))
            return;
        if (animate && !embedded() && minecraft.screen == this && frameWidth > 0) {
            refreshed = 0;
            long now = System.nanoTime();
            float t = Math.clamp((now - opened) / OPEN_NS, 0f, 1f);
            AtelierClient.session().workspace().exit(new Exit(frameX, frameY,
                    Math.round(frameWidth * (1 - (1 - t) * (1 - t) * (1 - t))), frameHeight, now,
                    this instanceof ConnectionScreen settings && settings.form != null
                            ? null
                            : g -> paint(g, -1, -1, 0f)));
        }
        dispose();
        if (minecraft.screen == this)
            switchTo(windows.isEmpty() ? fallback : windows.getLast());
    }

    @Override
    public final void added() {
        if (this instanceof AtelierScreen)
            AtelierClient.session().workspace().suspend(null);
        if (windows.isEmpty())
            windows.add(this);
        if (opened == 0)
            opened = System.nanoTime();
        else if (blurred != 0 && !(this instanceof AtelierScreen)) {
            raised = System.nanoTime();
            float t = Math.clamp((raised - blurred) / 260_000_000f, 0f, 1f);
            raisedFrom = .55f * t * (2 - t);
            blurred = 0;
        }
    }

    @Override
    public final void removed() {
        dragging = false;
        dragParent = null;
        if (!switching) {
            for (var window : windows)
                window.dispose();
            windows.clear();
        }
    }

    protected void dispose() {
    }

    protected final void place(int w, int h) {
        int left = (width - w) / 2, top = (height - h) / 2;
        if (windows.size() > 1) {
            var previous = windows.get(Math.max(0, windows.indexOf(this) - 1));
            int after = previous.frameX + previous.frameWidth + 8;
            int before = previous.frameX - w - 8;
            if (after + w <= width - 4)
                left = after;
            else if (before >= 4)
                left = before;
            else {
                left = previous.frameX < (width - w) / 2 ? width - w - 8 : 8;
                top = previous.frameY + 24;
                if (top + h > height - 4)
                    top = Math.max(6, previous.frameY - 28);
            }
        }
        place(w, h, left, top);
    }

    protected final void place(int w, int h, int x, int y) {
        menu = null;
        frameWidth = w;
        frameHeight = h;
        if (frameX < 0 || embedded()) {
            frameX = x;
            frameY = y;
        }
        move(frameX, frameY);
    }

    private void move(int x, int y) {
        frameX = Math.clamp(x, 4, Math.max(4, width - frameWidth - 4));
        int margin = topMargin();
        frameY = Math.clamp(y, margin, Math.max(margin, height - frameHeight - 4));
        positioned(frameX, frameY);
    }

    protected abstract void positioned(int left, int top);

    protected final void resetPosition() {
        frameX = -1;
        rebuildWidgets();
    }

    protected int topMargin() {
        return 4;
    }

    protected int grip() {
        return 28;
    }
    protected boolean embedded() {
        return false;
    }

    private boolean contains(double x, double y) {
        return x >= frameX && x < frameX + frameWidth && y >= frameY && y < frameY + frameHeight;
    }

    protected void outside() {
        suspend();
    }

    private long menuChanged;
    private List<Panel.Action> closingMenu = List.of();
    private float closingAlpha;
    private float menuOpacity() {
        return Math.clamp((System.nanoTime() - menuChanged) / 125_000_000f, 0, 1);
    }
    private void retireMenu() {
        if (menu == null)
            return;
        closingMenu = menu.stream().filter(item -> item.visible).toList();
        closingAlpha = menuOpacity();
        menuChanged = System.nanoTime();
        menu = null;
    }
    private List<Panel.Action> menu;
    private int menuStart, menuRows, menuY;
    private int menuWidth, menuHeight;

    @Override
    protected void repositionElements() {
        // LoadingOverlay reinitializes the screen after a resource reload, even at the same size.
        if (menu == null || width != menuWidth || height != menuHeight)
            super.repositionElements();
    }

    final boolean menuOpen() {
        return menu != null;
    }

    final boolean closeMenu() {
        if (menu == null)
            return false;
        retireMenu();
        rebuildWidgets();
        return true;
    }

    final void choices(AbstractWidget anchor, List<Component> labels, int selected,
            java.util.function.IntConsumer select) {
        choices(anchor.getX() + anchor.getWidth(), anchor.getY(), anchor.getY() + anchor.getHeight(), labels, selected,
                select);
    }
    final void popup(double x, double y, List<Component> labels, java.util.function.IntConsumer select) {
        choices((int) x + 94, (int) y, (int) y, labels, -1, select);
    }
    private void choices(int right, int top, int bottom, List<Component> labels, int selected,
            java.util.function.IntConsumer select) {
        if (labels.isEmpty())
            return;
        int above = top - frameY - 5;
        int below = frameY + frameHeight - bottom - 5;
        boolean up = below < labels.size() * Panel.CONTROL && above > below;
        menuRows = Math.min(labels.size(), Math.max(1, (up ? above : below) / Panel.CONTROL));
        menuY = up ? top - Panel.GAP - menuRows * Panel.CONTROL : bottom + Panel.GAP;
        int widest = labels.stream().mapToInt(font::width).max().orElse(0) + 38;
        int width = Math.min(frameWidth - 14, Math.max(108, widest));
        int left = Math.clamp(right - width, frameX + 7, frameX + frameWidth - width - 7);
        for (var child : children())
            if (child instanceof AbstractWidget widget)
                widget.active = false;
        closingMenu = List.of();
        menuChanged = System.nanoTime();
        menu = new ArrayList<>();
        menuWidth = this.width;
        menuHeight = this.height;
        for (int i = 0; i < labels.size(); i++) {
            int index = i;
            menu.add(addRenderableWidget(Panel.button(left, menuY, width, labels.get(i), () -> {
                retireMenu();
                select.accept(index);
                rebuildWidgets();
            }).popup().selected(i == selected)));
        }
        moveMenu(selected - menuRows / 2);
        setInitialFocus(menu.get(Math.max(0, selected)));
    }

    private void moveMenu(int first) {
        menuStart = Math.clamp(first, 0, menu.size() - menuRows);
        for (int i = 0; i < menu.size(); i++) {
            var item = menu.get(i);
            item.visible = item.active = i >= menuStart && i < menuStart + menuRows;
            item.menuEdges(i == menuStart, i + 1 == menuStart + menuRows);
            item.setPosition(item.getX(), menuY + (i - menuStart) * Panel.CONTROL);
        }
    }

    @Override
    public boolean charTyped(char ch, int mods) {
        return guiding() || super.charTyped(ch, mods);
    }

    protected final boolean guiding() {
        return menu == null && tips != null && tips.visible() && !minecraft.options.hideGui;
    }

    @Override
    public boolean keyPressed(int key, int scan, int mods) {
        if (guiding() && tips.key(key))
            return true;
        if (menu != null) {
            if (key == org.lwjgl.glfw.GLFW.GLFW_KEY_ESCAPE)
                return closeMenu();
            if (key == org.lwjgl.glfw.GLFW.GLFW_KEY_UP || key == org.lwjgl.glfw.GLFW.GLFW_KEY_DOWN) {
                int next = Math.clamp(menu.indexOf(getFocused()) + (key == org.lwjgl.glfw.GLFW.GLFW_KEY_UP ? -1 : 1),
                        0, menu.size() - 1);
                moveMenu(Math.clamp(menuStart, next - menuRows + 1, next));
                setFocused(menu.get(next));
                return true;
            }
        }
        return super.keyPressed(key, scan, mods);
    }

    @Override
    public final boolean mouseClicked(double x, double y, int button) {
        if (guiding() && tips.click(x, y, button))
            return true;
        if (menu != null) {
            for (var entry : menu)
                if (entry.isMouseOver(x, y))
                    return entry.mouseClicked(x, y, button);
            return closeMenu();
        }
        if (!contains(x, y)) {
            var page = activePage();
            for (int i = windows.size() - 2; i >= 0; i--) {
                var target = windows.get(i);
                if ((!target.embedded() || target == page) && target.contains(x, y)) {
                    if (embedded() && target instanceof AtelierScreen && button == 0
                            && y < target.frameY + target.grip() && target.getChildAt(x, y).isEmpty()) {
                        dragParent = target;
                        return target.mouseClicked(x, y, button);
                    }
                    if (button == 0 && this instanceof ConversationManager manager
                            && target instanceof AtelierScreen chat
                            && chat.clickManager(manager, x, y))
                        return true;
                    if (embedded())
                        dismiss(true);
                    target.raise();
                    return target.mouseClicked(x, y, button);
                }
            }
            if (button == 0)
                outside();
            return true;
        }
        if (button == 0 && !embedded() && y < frameY + grip() && getChildAt(x, y).isEmpty()) {
            dragging = true;
            grabX = x - frameX;
            grabY = y - frameY;
            return true;
        }
        return button == 0 && contentClick(x, y) || button == 1 && contextClick(x, y)
                || super.mouseClicked(x, y, button);
    }
    protected boolean contextClick(double x, double y) {
        return false;
    }
    protected boolean contentClick(double x, double y) {
        return false;
    }

    @Override
    public final boolean mouseDragged(double x, double y, int button, double dx, double dy) {
        if (dragParent != null) {
            int oldX = dragParent.frameX, oldY = dragParent.frameY;
            dragParent.mouseDragged(x, y, button, dx, dy);
            dragTo(frameX + dragParent.frameX - oldX, frameY + dragParent.frameY - oldY);
            return true;
        }
        if (!dragging)
            return super.mouseDragged(x, y, button, dx, dy);
        dragTo((int) (x - grabX), (int) (y - grabY));
        return true;
    }
    private void dragTo(int x, int y) {
        int oldX = frameX, oldY = frameY;
        move(x, y);
        for (var child : children())
            if (child instanceof AbstractWidget widget)
                widget.setPosition(widget.getX() + frameX - oldX, widget.getY() + frameY - oldY);
    }

    @Override
    public final boolean mouseReleased(double x, double y, int button) {
        if (dragParent != null) {
            var parent = dragParent;
            dragParent = null;
            return parent.mouseReleased(x, y, button);
        }
        if (!dragging)
            return super.mouseReleased(x, y, button);
        dragging = false;
        return true;
    }

    @Override
    public final boolean mouseScrolled(double x, double y, double dx, double dy) {
        if (guiding() && tips.scroll(dy))
            return true;
        if (menu != null) {
            moveMenu(menuStart - (int) Math.signum(dy));
            return true;
        }
        for (int i = windows.size() - 1; i >= 0; i--) {
            var window = windows.get(i);
            if ((!window.embedded() || window == activePage()) && window.contains(x, y))
                return window.scroll(x, y, dx, dy);
        }
        return false;
    }

    protected boolean scroll(double x, double y, double dx, double dy) {
        return false;
    }

    @Override
    public final void tick() {
        for (var window : List.copyOf(windows)) {
            if (minecraft.screen != this)
                break;
            window.update();
        }
    }

    protected void update() {
    }

    @Override
    public final void render(GuiGraphics g, int mx, int my, float delta) {
        var page = activePage();
        for (var window : windows) {
            if (window != this && (!window.embedded() || window == page)) {
                if (window.width != width || window.height != height)
                    window.resize(minecraft, width, height);
                window.coverBelow(g);
                if (embedded() && window instanceof AtelierScreen)
                    window.paint(g, -1, -1, delta);
                else
                    window.dim(g, delta);
                g.nextStratum();
            }
        }
        if (previousPage != null) {
            if (System.nanoTime() - opened < OPEN_NS && previousPage.frameX == frameX
                    && previousPage.frameWidth == frameWidth) {
                previousPage.paint(g, -1, -1, delta);
                g.nextStratum();
            } else
                previousPage = null;
        }
        float fade = Math.clamp((System.nanoTime() - raised) / OPEN_NS, 0f, 1f);
        opacity = 1 - raisedFrom * (1 - fade) * (1 - fade);
        tooltip = null;
        if (guiding())
            reveal(g, -1, -1, delta);
        else
            reveal(g, mx, my, delta);
        opacity = 1;
        var workspace = AtelierClient.session().workspace();
        workspace.renderExit(g);
        if (menu == null && !dragging && !minecraft.options.hideGui && System.nanoTime() - opened >= OPEN_NS
                && workspace.flag("intro") && !workspace.flag("tips.off") && find(GuideScreen.class) == null) {
            if (tips == null)
                tips = WindowTips.forWindow(this, workspace);
            tips.render(this, g, font, mx, my, delta);
        }
        if (tooltip != null && !guiding() && !dragging && !minecraft.options.hideGui)
            Panel.drawTooltip(g, font, tooltip, tooltipX, tooltipY);
        tooltip = null;
    }

    private void reveal(GuiGraphics g, int mx, int my, float delta) {
        if (dragging || System.nanoTime() - opened >= OPEN_NS)
            paintFront(g, mx, my, delta);
        else
            revealPanel(g, frameX, frameY, frameWidth, frameHeight, opened, () -> paintFront(g, mx, my, delta));
    }

    private void paintFront(GuiGraphics g, int mx, int my, float delta) {
        coverBelow(g);
        paint(g, mx, my, delta);
    }

    static void revealPanel(GuiGraphics g, int x, int y, int w, int h, long opened, Runnable paint) {
        float t = Math.clamp((System.nanoTime() - opened) / OPEN_NS, 0f, 1f);
        if (t >= 1) {
            paint.run();
            return;
        }
        float eased = 1 - (1 - t) * (1 - t) * (1 - t);
        int edge = x + Math.max(2, Math.round(w * eased));
        g.enableScissor(x, y, edge, y + h + 3);
        paint.run();
        g.fill(Math.max(x, edge - 10), y, edge, y + h, Panel.alpha(Panel.AQUA, (1 - t) * .7f));
        g.fill(edge - 2, y, edge, y + h, Panel.alpha(Panel.AQUA, 1 - t));
        g.disableScissor();
    }

    protected abstract void paint(GuiGraphics g, int mx, int my, float delta);

    protected final void widgets(GuiGraphics g, int mx, int my, float delta) {
        if (!(this instanceof AtelierScreen))
            for (var child : children())
                if (child instanceof AbstractWidget widget)
                    widget.setAlpha(opacity);
        float t = menuOpacity();
        if (menu != null)
            for (var entry : menu)
                entry.setAlpha(opacity * t);
        if (!closingMenu.isEmpty() && t >= 1)
            closingMenu = List.of();
        super.render(g, mx, my, delta);
        for (var entry : closingMenu) {
            entry.setAlpha(opacity * closingAlpha * (1 - t));
            entry.render(g, -1, -1, delta);
        }
        if (menu != null && menu.size() > menuRows) {
            var item = menu.get(menuStart);
            int x = item.getX() + item.getWidth() - 2;
            int top = menuY + menuStart * menuRows * Panel.CONTROL / menu.size();
            g.fill(x, top, x + 2, top + Math.max(2, menuRows * menuRows * Panel.CONTROL / menu.size()),
                    Panel.alpha(Panel.AQUA, t * opacity));
        }
    }

    @Override
    public void renderBackground(GuiGraphics graphics, int mx, int my, float delta) {
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }
}
