package me.bluefunny.atelier.client.ui;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.IntConsumer;

import com.mojang.blaze3d.platform.InputConstants;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.CharacterEvent;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;

import me.bluefunny.atelier.client.AtelierClient;

/** The front window is Minecraft's screen. Other windows keep their widgets and drafts. */
abstract class Window extends Screen {
    private List<Window> windows = new ArrayList<>();
    private Window dragParent;
    private long opened;
    private long refreshed;
    private long raised;
    private float raisedFrom;
    private Motion.Origin origin = Motion.Origin.CENTER;
    private Motion.Origin trigger;
    private boolean framed;
    private WindowTips tips;

    final void replacePage(Window next) {
        var chat = find(AtelierScreen.class);
        dismiss(false);
        chat.open(next);
    }

    protected float opacity = 1;

    final int tint(int color) {
        return Panel.alpha(color, opacity);
    }

    protected long blurred;

    final void suspend() {
        var workspace = AtelierClient.session().workspace();
        if (!workspace.flag("closeOnEscape") && minecraft.level != null) {
            hideForHud();
        }
    }

    final void hideForHud() {
        var workspace = AtelierClient.session().workspace();
        for (var window : windows) {
            window.blurred = System.nanoTime();
            window.dragging = false;
            window.dragParent = null;
            window.closeMenu();
            if (window instanceof AtelierScreen chat) {
                chat.cancelQueueEdit();
            }
        }

        workspace.suspend(this);
        switchTo(null);
    }

    final void discard() {
        for (var window : windows) {
            window.dispose();
        }
        windows.clear();
    }

    final void hud(GuiGraphicsExtractor g) {
        var page = activePage();
        boolean covered = !minecraft.gui.hud.isHidden() && page != null;
        var stack = new ArrayList<Window>();
        for (var window : windows) {
            if (minecraft.gui.hud.isHidden() && !(window instanceof AtelierScreen)
                    || window.embedded() && window != page) {
                continue;
            }

            window.syncSize(g.guiWidth(), g.guiHeight());
            stack.add(window);
        }
        for (int i = 0; i < stack.size(); i++) {
            var window = stack.get(i);
            var area = new ScreenRectangle(window.frameX, window.frameY, window.frameWidth,
                    window.frameHeight + Panel.SHADOW_OFFSET);
            var clips = visibleParts(area, stack, i + 1);
            if (clips == null) {
                window.drawHud(g, covered);
            } else {
                for (var clip : clips) {
                    g.enableScissor(clip.left(), clip.top(), clip.left() + clip.width(), clip.top() + clip.height());

                    try {
                        window.drawHud(g, covered);
                    } finally {
                        g.disableScissor();
                    }
                }
            }

            g.nextStratum();
        }
    }

    private void drawHud(GuiGraphicsExtractor g, boolean covered) {
        if (this instanceof AtelierScreen chat) {
            chat.hudChat(g, covered);
        } else {
            dim(g, 0f);
        }
    }

    // Cut holes in the lower layer. An opaque fill over the overlap would also hide the world.
    static List<ScreenRectangle> visibleParts(ScreenRectangle frame, List<Window> stack, int next) {
        List<ScreenRectangle> parts = null;
        for (int i = next; i < stack.size(); i++) {
            var upper = stack.get(i);
            if (upper.embedded()) {
                continue;
            }

            var cover = upper.frameBounds();
            if (frame.intersection(cover) == null) {
                continue;
            }
            var retained = new ArrayList<ScreenRectangle>();
            for (var part : parts == null ? List.of(frame) : parts) {
                var cut = part.intersection(cover);
                if (cut == null) {
                    retained.add(part);
                    continue;
                }

                int left = part.left();
                int top = part.top();
                int right = left + part.width();
                int bottom = top + part.height();
                int x = cut.left() + cut.width();
                int y = cut.top() + cut.height();
                if (top < cut.top()) {
                    retained.add(new ScreenRectangle(left, top, part.width(), cut.top() - top));
                }

                if (y < bottom) {
                    retained.add(new ScreenRectangle(left, y, part.width(), bottom - y));
                }
                if (left < cut.left()) {
                    retained.add(new ScreenRectangle(left, cut.top(), cut.left() - left, cut.height()));
                }

                if (x < right) {
                    retained.add(new ScreenRectangle(x, cut.top(), right - x, cut.height()));
                }

                Panel.Shape.WINDOW.retainCorners(cover, cut, retained);
            }
            parts = retained;
        }

        return parts;
    }

    // Preserve the world through faded panels, but never show text from two stacked windows at once.
    private void coverBelow(GuiGraphicsExtractor g) {
        if (embedded() || minecraft.gui.hud.isHidden()) {
            return;
        }
        var background = AtelierClient.session().workspace().hudWindows(minecraft);
        if (background != null && background.windows != windows) {
            coverBelow(g, background.windows);
        }

        coverBelow(g, windows);
    }

    private void coverBelow(GuiGraphicsExtractor g, List<Window> stack) {
        for (var lower : stack) {
            if (lower == this) {
                break;
            }
            if (lower.embedded() && lower != lower.activePage()) {
                continue;
            }

            int left = Math.max(frameX, lower.frameX);
            int top = Math.max(frameY, lower.frameY);
            int right = Math.min(frameX + frameWidth, lower.frameX + lower.frameWidth);
            int bottom = Math.min(frameY + frameHeight, lower.frameY + lower.frameHeight);
            if (left < right && top < bottom) {
                g.enableScissor(left, top, right, bottom);
                Panel.Shape.WINDOW.fill(g, frameX, frameY, frameWidth, frameHeight, Panel.CANVAS);
                g.disableScissor();
            }
        }
    }

    private void dim(GuiGraphicsExtractor g, float delta) {
        float progress = Math.clamp((System.nanoTime() - blurred) / 260_000_000f, 0f, 1f);
        opacity = 1 - .55f * progress * (2 - progress);
        try {
            paint(g, -1, -1, delta);
        } finally {
            opacity = 1;
        }
    }

    protected final void refreshContent() {
        refreshed = System.nanoTime();
    }

    protected final void paintRefresh(GuiGraphicsExtractor g, int left, int top, int w, int h) {
        if (refreshed == 0) {
            return;
        }
        float t = Motion.progress(System.nanoTime() - refreshed, Motion.CHANGE);
        Motion.veil(g, left, top, w, h, opacity * (1 - Motion.fade(t)));
    }

    // Keep outgoing content visual only. Never keep credential forms for the exit transition.
    record Exit(int x, int y, int w, int h, long start, Motion.Origin origin, float extent, float alpha,
            BiConsumer<GuiGraphicsExtractor, Float> outgoing) {
        boolean render(GuiGraphicsExtractor g) {
            float t = Motion.progress(System.nanoTime() - start, Motion.CLOSE);
            if (t >= 1) {
                return false;
            }

            float opacity = alpha * (1 - Motion.fade(t));
            g.nextStratum();
            origin.panel(g, x, y, w, h, extent * (1 - t * t), opacity,
                    outgoing == null ? null : () -> outgoing.accept(g, opacity));
            return true;
        }
    }

    private boolean switching;
    private boolean dragging;
    private int frameX;
    private int frameY;
    private int frameWidth;
    private int frameHeight;
    // Fitting a window to a smaller viewport must not overwrite its resting position.
    private int preferredX = -1;
    private int preferredY;
    private double grabX;
    private double grabY;
    private Component tooltip;
    private int tooltipX;
    private int tooltipY;

    final void hover(Component text, int x, int y) {
        tooltip = text;
        tooltipX = x;
        tooltipY = y;
    }

    final int noticeTop(int left, int stackHeight) {
        return noticeTop(left, stackHeight, 7);
    }

    final int noticeTop(int left, int stackHeight, int top) {
        if (guiding() || menuOpen() || !closingMenu.isEmpty()) {
            return -1;
        }
        var page = activePage();
        while (top + stackHeight <= height) {
            int next = top;

            for (var window : windows) {
                if (!window.embedded() || window == page) {
                    next = Math.max(next, window.afterObstacles(left, top, stackHeight));
                }
            }

            if (next == top) {
                return top;
            }
            top = next;
        }

        return -1;
    }

    private int afterObstacles(int left, int top, int stackHeight) {
        if (frameX + frameWidth + Panel.GAP <= left || top + stackHeight <= frameY
                || top >= frameY + frameHeight + Panel.GAP) {
            return top;
        }

        int next = Math.max(top, frameY + Panel.HEADER + Panel.GAP);
        for (var child : children()) {
            if (!(child instanceof AbstractWidget widget) || !widget.visible) {
                continue;
            }

            int right = widget instanceof Panel.Field field ? field.fieldRight() : widget.getX() + widget.getWidth();
            int bottom = widget.getY() + widget.getHeight();
            if (right + Panel.GAP > left && top < bottom + Panel.GAP && top + stackHeight > widget.getY()) {
                next = Math.max(next, bottom + Panel.GAP);
            }
        }

        return Math.max(next, afterContent(left, top, stackHeight));
    }

    // Custom painted actions are not part of Screen.children().
    protected int afterContent(int left, int top, int height) {
        return top;
    }

    private Screen fallback;

    Window(Component title, Screen parent) {
        super(title);
        windows.add(this);
        fallback = parent;
    }

    final <T extends Window> T find(Class<T> type) {
        for (var window : windows) {
            if (type.isInstance(window)) {
                return type.cast(window);
            }
        }

        return null;
    }

    protected final void resumeWindow() {
        if (windows.isEmpty()) {
            windows.add(this);
        }
        opened = System.nanoTime() - Motion.OPEN;
        refreshed = 0;
    }

    final void open(Window next) {
        var existing = find(next.getClass());
        if (existing != null) {
            existing.raise();
            return;
        }

        AtelierClient.session().workspace().exit(null);
        next.origin = trigger();
        next.windows = windows;
        next.fallback = null;
        next.raise();
    }

    // A page replaces the chat body even while a separate floating window has focus.
    final Window activePage() {
        for (var candidate : windows.reversed()) {
            if (candidate.embedded()) {
                return candidate;
            }

            if (candidate instanceof AtelierScreen) {
                break;
            }
        }
        return null;
    }

    final boolean overlaps(AbstractWidget widget) {
        return widget.getX() < frameX + frameWidth && widget.getX() + widget.getWidth() > frameX
                && widget.getY() < frameY + frameHeight && widget.getY() + widget.getHeight() > frameY;
    }

    private void raise() {
        if (this instanceof AtelierScreen) {
            for (var window : List.copyOf(windows)) {
                if (window.embedded()) {
                    window.dismiss(false);
                }
            }
        }

        if (this == Minecraft.getInstance().gui.screen()) {
            return;
        }
        var current = windows.getLast();
        current.blurred = System.nanoTime();
        windows.remove(this);
        windows.add(this);
        current.switchTo(this);
    }

    final void switchTo(Screen next) {
        switching = true;
        try {
            minecraft.gui.setScreen(next);
        } finally {
            switching = false;
        }
    }

    protected final boolean exposed() {
        return minecraft.gui.screen() == this && !minecraft.gui.hud.isHidden() && menu == null && closingMenu.isEmpty()
                && System.nanoTime() - opened >= Motion.OPEN;
    }

    protected final boolean present() {
        return !windows.isEmpty() && (minecraft.gui.screen() == windows.getLast()
                || AtelierClient.session().workspace().suspended(windows.getLast())) && windows.contains(this);
    }

    @Override
    public void onClose() {
        dismiss(true);
    }

    final void closeDialog(int x, int y, int w, int h, Motion.Origin pivot, long start) {
        long now = System.nanoTime();
        float t = Motion.progress(now - start, Motion.OPEN);
        AtelierClient.session().workspace()
                .exit(new Exit(x, y, w, h, now, pivot, Motion.spring(t), Motion.fade(t * 2), null));
    }

    protected final void dismiss(boolean animate) {
        if (!windows.remove(this)) {
            return;
        }
        if (animate && !embedded() && minecraft.gui.screen() == this && frameWidth > 0) {
            refreshed = 0;
            long now = System.nanoTime();
            float t = Motion.progress(now - opened, Motion.OPEN);
            AtelierClient.session().workspace().exit(new Exit(frameX, frameY, frameWidth, frameHeight, now,
                    origin, Motion.spring(t), Motion.fade(t * 2),
                    this instanceof ConnectionScreen settings && settings.form != null
                            ? null
                            : (g, alpha) -> paintContents(g, -1, -1, 0f, alpha)));
        }

        dispose();
        if (minecraft.gui.screen() == this) {
            switchTo(windows.isEmpty() ? fallback : windows.getLast());
        }
    }

    @Override
    public final void added() {
        if (this instanceof AtelierScreen) {
            AtelierClient.session().workspace().suspend(null);
        }

        if (windows.isEmpty()) {
            windows.add(this);
        }
        if (opened == 0) {
            opened = System.nanoTime();
        } else if (blurred != 0 && !(this instanceof AtelierScreen)) {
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
            for (var window : windows) {
                window.dispose();
            }

            windows.clear();
        }
    }

    protected void dispose() {
    }

    protected final void place(int w, int h) {
        int left = (width - w) / 2;
        int top = (height - h) / 2;
        if (windows.size() > 1) {
            var previous = windows.get(Math.max(0, windows.indexOf(this) - 1));
            int after = previous.frameX + previous.frameWidth + 8;
            int before = previous.frameX - w - 8;
            if (after + w <= width - 4) {
                left = after;
            } else if (before >= 4) {
                left = before;
            } else {
                left = previous.frameX < (width - w) / 2 ? width - w - 8 : 8;
                top = previous.frameY + 24;
                if (top + h > height - 4) {
                    top = Math.max(6, previous.frameY - 28);
                }
            }
        }

        place(w, h, left, top);
    }

    protected final void place(int w, int h, int x, int y) {
        menu = null;
        frameWidth = w;
        frameHeight = h;
        if (preferredX < 0 || embedded()) {
            preferredX = x;
            preferredY = y;
        }

        move(preferredX, preferredY);
    }

    private void move(int x, int y) {
        frameX = Math.clamp(x, 4, Math.max(4, width - frameWidth - 4));
        int margin = topMargin();
        frameY = Math.clamp(y, margin, Math.max(margin, height - frameHeight - 4));
        positioned(frameX, frameY);
    }

    protected abstract void positioned(int left, int top);

    protected final void resetPosition() {
        preferredX = -1;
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
    private boolean menuUp;
    private List<Panel.Action> closingMenu = List.of();
    private float closingProgress;

    private float menuProgress() {
        return Motion.progress(System.nanoTime() - menuChanged, menu == null ? Motion.CLOSE : Motion.MENU);
    }

    private void retireMenu() {
        if (menu == null) {
            return;
        }
        closingMenu = menu.stream().filter(item -> item.visible).toList();
        closingProgress = menuProgress();
        menuChanged = System.nanoTime();
        menu = null;
    }

    private List<Panel.Action> menu;
    private int menuStart;
    private int menuRows;
    private int menuY;
    private int menuWidth;
    private int menuHeight;

    @Override
    protected void repositionElements() {
        // LoadingOverlay reinitializes the screen after a resource reload, even at the same size.
        if (menu == null || width != menuWidth || height != menuHeight) {
            super.repositionElements();
        }
    }

    final boolean menuOpen() {
        return menu != null;
    }

    final boolean closeMenu() {
        if (menu == null) {
            return false;
        }
        retireMenu();
        rebuildWidgets();
        return true;
    }

    final void choices(AbstractWidget anchor, List<Component> labels, int selected,
            IntConsumer select) {
        choices(anchor.getX() + anchor.getWidth(), anchor.getY(), anchor.getY() + anchor.getHeight(), labels, selected,
                select);
    }

    final void popup(double x, double y, List<Component> labels, IntConsumer select) {
        choices((int) x + 94, (int) y, (int) y, labels, -1, select);
    }

    private void choices(int right, int top, int bottom, List<Component> labels, int selected,
            IntConsumer select) {
        if (labels.isEmpty()) {
            return;
        }

        int above = top - frameY - 5;
        int below = frameY + frameHeight - bottom - 5;
        boolean up = below < labels.size() * Panel.CONTROL && above > below;
        menuRows = Math.min(labels.size(), Math.max(1, (up ? above : below) / Panel.CONTROL));
        menuUp = up;
        menuY = up ? top - Panel.GAP - menuRows * Panel.CONTROL : bottom + Panel.GAP;
        int widest = labels.stream().mapToInt(font::width).max().orElse(0) + 38;
        int width = Math.min(frameWidth - 14, Math.max(108, widest));
        int left = Math.clamp(right - width, frameX + 7, frameX + frameWidth - width - 7);

        for (var child : children()) {
            if (child instanceof AbstractWidget widget) {
                widget.active = false;
            }
        }

        closingMenu = List.of();
        menuChanged = System.nanoTime();
        refreshed = 0;
        menu = new ArrayList<>();
        menuWidth = this.width;
        menuHeight = this.height;
        for (int i = 0; i < labels.size(); i++) {
            int index = i;
            menu.add(addWidget(Panel.button(left, menuY, width, labels.get(i), () -> {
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
    public boolean charTyped(CharacterEvent event) {
        return guiding() || super.charTyped(event);
    }

    protected final boolean guiding() {
        return menu == null && tips != null && tips.visible() && !minecraft.gui.hud.isHidden();
    }

    @Override
    public boolean keyPressed(KeyEvent event) {
        int key = event.key();
        int mods = event.modifiers();
        if (guiding() && tips.key(key)) {
            return true;
        }
        if (menu == null && key == InputConstants.KEY_F
                && (mods & (InputConstants.MOD_ALT | InputConstants.MOD_SHIFT)) == 0
                && ((mods & InputConstants.MOD_CONTROL) != 0
                        || Minecraft.getInstance().hasControlDown())) {
            for (var child : children()) {
                if (child instanceof ManagementSearch.Input search && search.visible && search.active) {
                    setFocused(search);
                    search.setCursorPosition(search.getValue().length());
                    search.setHighlightPos(0);
                    return true;
                }
            }
        }

        if (menu != null) {
            if (key == InputConstants.KEY_ESCAPE) {
                return closeMenu();
            }
            if (key == InputConstants.KEY_UP || key == InputConstants.KEY_DOWN) {
                int next = Math.clamp(menu.indexOf(getFocused()) + (key == InputConstants.KEY_UP ? -1 : 1),
                        0, menu.size() - 1);
                moveMenu(Math.clamp(menuStart, next - menuRows + 1, next));
                setFocused(menu.get(next));
                return true;
            }
        }

        return super.keyPressed(event);
    }

    final Motion.Origin trigger() {
        if (trigger != null) {
            return trigger;
        }
        if (getFocused() instanceof AbstractWidget widget) {
            return new Motion.Origin(widget.getX() + widget.getWidth() / 2, widget.getY() + widget.getHeight() / 2);
        }

        return Motion.Origin.CENTER;
    }

    @Override
    public final boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
        double x = event.x();
        double y = event.y();
        trigger = new Motion.Origin((int) x, (int) y);
        try {
            return clickWindow(event, doubleClick);
        } finally {
            trigger = null;
        }
    }

    private boolean clickWindow(MouseButtonEvent event, boolean doubleClick) {
        double x = event.x();
        double y = event.y();
        int button = event.button();
        if (guiding() && tips.click(event)) {
            return true;
        }
        if (menu != null) {
            for (var entry : menu) {
                if (entry.isMouseOver(x, y)) {
                    return entry.mouseClicked(event, doubleClick);
                }
            }

            return closeMenu();
        }
        if (!contains(x, y)) {
            var page = activePage();
            for (int i = windows.size() - 2; i >= 0; i--) {
                var target = windows.get(i);
                if ((!target.embedded() || target == page) && target.contains(x, y)) {
                    if (embedded() && target instanceof AtelierScreen && button == InputConstants.MOUSE_BUTTON_LEFT
                            && y < target.frameY + target.grip() && target.getChildAt(x, y).isEmpty()) {
                        dragParent = target;
                        return target.mouseClicked(event, doubleClick);
                    }

                    if (button == InputConstants.MOUSE_BUTTON_LEFT && this instanceof ConversationManager manager
                            && target instanceof AtelierScreen chat
                            && chat.clickManager(manager, x, y)) {
                        return true;
                    }
                    if (embedded()) {
                        dismiss(true);
                    }

                    target.raise();
                    return target.mouseClicked(event, doubleClick);
                }
            }
            if (button == InputConstants.MOUSE_BUTTON_LEFT) {
                outside();
            }

            return true;
        }
        if (button == InputConstants.MOUSE_BUTTON_LEFT && !embedded() && y < frameY + grip()
                && getChildAt(x, y).isEmpty()) {
            dragging = true;
            grabX = x - frameX;
            grabY = y - frameY;
            return true;
        }

        return button == InputConstants.MOUSE_BUTTON_LEFT && contentClick(x, y)
                || button == InputConstants.MOUSE_BUTTON_RIGHT && contextClick(x, y)
                || super.mouseClicked(event, doubleClick);
    }

    protected boolean contextClick(double x, double y) {
        return false;
    }

    protected boolean contentClick(double x, double y) {
        return false;
    }

    @Override
    public final boolean mouseDragged(MouseButtonEvent event, double dx, double dy) {
        double x = event.x();
        double y = event.y();
        if (dragParent != null) {
            int oldX = dragParent.frameX;
            int oldY = dragParent.frameY;
            dragParent.mouseDragged(event, dx, dy);
            dragTo(frameX + dragParent.frameX - oldX, frameY + dragParent.frameY - oldY);
            return true;
        }
        if (!dragging) {
            return super.mouseDragged(event, dx, dy);
        }

        dragTo((int) (x - grabX), (int) (y - grabY));
        return true;
    }

    private void dragTo(int x, int y) {
        int oldX = frameX;
        int oldY = frameY;
        move(x, y);
        preferredX = frameX;
        preferredY = frameY;
        for (var child : children()) {
            if (child instanceof AbstractWidget widget) {
                widget.setPosition(widget.getX() + frameX - oldX, widget.getY() + frameY - oldY);
            }
        }
    }

    @Override
    public final boolean mouseReleased(MouseButtonEvent event) {
        if (dragParent != null) {
            var parent = dragParent;
            dragParent = null;
            return parent.mouseReleased(event);
        }

        if (!dragging) {
            return super.mouseReleased(event);
        }
        dragging = false;
        return true;
    }

    @Override
    public final boolean mouseScrolled(double x, double y, double dx, double dy) {
        if (guiding() && tips.scroll(dy)) {
            return true;
        }
        if (menu != null) {
            moveMenu(menuStart - (int) Math.signum(dy));
            return true;
        }

        for (int i = windows.size() - 1; i >= 0; i--) {
            var window = windows.get(i);
            if ((!window.embedded() || window == activePage()) && window.contains(x, y)) {
                return window.scroll(x, y, dx, dy);
            }
        }

        return false;
    }

    protected boolean scroll(double x, double y, double dx, double dy) {
        return false;
    }

    @Override
    public final void tick() {
        for (var window : List.copyOf(windows)) {
            if (minecraft.gui.screen() != this) {
                break;
            }

            window.update();
        }
    }

    protected void update() {
    }

    final ScreenRectangle frameBounds() {
        return new ScreenRectangle(frameX, frameY, frameWidth, frameHeight);
    }

    final ScreenRectangle dialogBounds(Screen dialog, int span, int rows) {
        // A modal receives resize events before its owner. Keep both in the same coordinates.
        syncSize(dialog.width, dialog.height);
        var frame = frameBounds();
        int left = Math.clamp(frame.left() + (frame.width() - span) / 2, 4, Math.max(4, width - span - 4));
        int top = Math.clamp(frame.top() + (frame.height() - rows) / 2, 4, Math.max(4, height - rows - 4));
        return new ScreenRectangle(left, top, span, rows);
    }

    private void syncSize(int width, int height) {
        if (this.width != width || this.height != height) {
            resize(width, height);
        }
    }

    @Override
    public final void extractRenderState(GuiGraphicsExtractor g, int mx, int my, float delta) {
        // Minecraft resizes only the current screen, which may be a dialog above this window.
        if (minecraft.gui.screen() != this) {
            syncSize(g.guiWidth(), g.guiHeight());
        }
        var page = activePage();
        for (var window : windows) {
            if (window != this && (!window.embedded() || window == page)) {
                window.syncSize(width, height);
                window.coverBelow(g);
                if (embedded() && window instanceof AtelierScreen) {
                    window.paint(g, -1, -1, delta);
                } else {
                    window.dim(g, delta);
                }

                g.nextStratum();
            }
        }
        float fade = Motion.progress(System.nanoTime() - raised, Motion.OPEN);
        opacity = 1 - raisedFrom * (1 - fade) * (1 - fade);
        tooltip = null;
        if (guiding()) {
            reveal(g, -1, -1, delta);
        } else {
            reveal(g, mx, my, delta);
        }

        opacity = 1;
        var workspace = AtelierClient.session().workspace();
        workspace.renderExit(g);
        if (menu == null && !dragging && !minecraft.gui.hud.isHidden() && System.nanoTime() - opened >= Motion.OPEN
                && workspace.flag("intro") && !workspace.flag("tips.off") && find(GuideScreen.class) == null) {
            if (tips == null) {
                tips = WindowTips.forWindow(this, workspace);
            }

            tips.render(this, g, font, mx, my, delta);
        }
        if (tooltip != null && !guiding() && !dragging && !minecraft.gui.hud.isHidden()) {
            Panel.drawTooltip(g, font, tooltip, tooltipX, tooltipY);
        }

        tooltip = null;
    }

    private void reveal(GuiGraphicsExtractor g, int mx, int my, float delta) {
        float t = Motion.progress(System.nanoTime() - opened, Motion.OPEN);
        backdrop(g, opacity * Motion.fade(t * 2));
        if (dragging || t >= 1) {
            coverBelow(g);
            paint(g, mx, my, delta);
        } else if (embedded()) {
            paint(g, mx, my, delta);
            Motion.veil(g, frameX, frameY, frameWidth, frameHeight, 1 - Motion.fade(t * 1.6f));
        } else {
            float alpha = opacity * Motion.fade(t * 2);
            origin.panel(g, frameX, frameY, frameWidth, frameHeight, Motion.spring(t), alpha,
                    () -> paintContents(g, mx, my, delta, alpha));
        }
    }

    private void paintContents(GuiGraphicsExtractor g, int mx, int my, float delta, float alpha) {
        float previous = opacity;
        framed = true;
        opacity = alpha;
        try {
            // Hide the text of overlapped windows inside the moving clip from the first frame.
            coverBelow(g);
            paint(g, mx, my, delta);
        } finally {
            framed = false;
            opacity = previous;
        }
    }

    protected final void frame(GuiGraphicsExtractor g, int x, int y, int w, int h, float alpha) {
        if (!framed) {
            Panel.frame(g, x, y, w, h, alpha);
        }
    }

    protected void backdrop(GuiGraphicsExtractor g, float alpha) {
    }

    protected abstract void paint(GuiGraphicsExtractor g, int mx, int my, float delta);

    protected final void widgets(GuiGraphicsExtractor g, int mx, int my, float delta) {
        if (!(this instanceof AtelierScreen)) {
            for (var child : children()) {
                if (child instanceof AbstractWidget widget) {
                    widget.setAlpha(opacity);
                }
            }
        }

        super.extractRenderState(g, mx, my, delta);
        if (menu == null && closingMenu.isEmpty()) {
            return;
        }
        float t = menuProgress();
        if (menu == null && t >= 1) {
            closingMenu = List.of();
            return;
        }

        var items = menu == null ? closingMenu : menu.subList(menuStart, menuStart + menuRows);
        var item = items.getFirst();
        float extent = menu != null ? Motion.spring(t) : Motion.spring(closingProgress) * (1 - t * t);
        float alpha = opacity
                * (menu != null ? Motion.fade(t * 2) : Motion.fade(closingProgress * 2) * (1 - Motion.fade(t)));
        int height = items.size() * Panel.CONTROL;
        int visible = Math.round(height * Math.min(1, extent));
        if (visible < 1 || alpha < .02f) {
            return;
        }

        int x = item.getX();
        int y = item.getY() + (menuUp ? height - visible : 0);
        int lift = Math.min(3, Math.max(0, Math.round(height * (extent - 1))));
        g.nextStratum();
        Panel.surface(g, x + 1, y + 2 - (menuUp ? lift : 0), item.getWidth(), visible + lift,
                Panel.alpha(0x6203070e, alpha));
        if (alpha < 1) {
            Panel.surface(g, x, y, item.getWidth(), visible, Panel.alpha(Panel.FLOATING, Math.min(1, alpha * 4)));
        }

        g.enableScissor(x, y, x + item.getWidth(), y + visible);
        try {
            for (var entry : items) {
                entry.setAlpha(alpha);
                entry.extractRenderState(g, menu == null ? -1 : mx, menu == null ? -1 : my, delta);
            }

            if (menu != null && menu.size() > menuRows) {
                int right = x + item.getWidth();
                int top = menuY + menuStart * height / menu.size();
                g.fill(right - 2, top, right, top + Math.max(2, menuRows * height / menu.size()),
                        Panel.alpha(Panel.AQUA, alpha));
            }
        } finally {
            g.disableScissor();
        }
    }

    @Override
    public void extractBackground(GuiGraphicsExtractor graphics, int mx, int my, float delta) {
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }
}
