package me.bluefunny.atelier.client.ui;

import java.util.ArrayList;
import java.util.Comparator;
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
    private static final class Group {
        final List<Window> windows = new ArrayList<>();
        Screen fallback;
        Screen modal;
    }

    private Group group = new Group();
    private Window dragParent;
    private long opened;
    private long refreshed;
    private long raised;
    private float raisedFrom;
    private Motion.Origin origin = Motion.Origin.CENTER;
    private Motion.Origin trigger;
    private boolean framed;
    private boolean presented;
    private ScreenRectangle openingSurface;
    private WindowTips tips;

    private List<Window> windows() {
        return group.windows;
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
        if (minecraft.gui.screen() != this) {
            return;
        }

        var workspace = AtelierClient.session().workspace();
        long now = System.nanoTime();
        for (var window : windows()) {
            window.blurred = now;
            window.dragging = false;
            window.dragParent = null;
            window.closeMenu();
            if (window instanceof AtelierScreen chat) {
                chat.cancelQueueEdit();
                window.refreshOnRaise = true;
            }
        }

        workspace.suspend(this);
        switchTo(null);
    }

    final void discard() {
        for (var window : windows()) {
            window.dispose();
        }
        windows().clear();
        group.modal = null;
        AtelierClient.session().workspace().dismissed(this, null);
    }

    final void hud(GuiGraphicsExtractor g) {
        long now = System.nanoTime();
        boolean hidden = minecraft.gui.hud.isHidden();
        var exit = hidden ? null : AtelierClient.session().workspace().exit();
        var exitBounds = exit == null ? null : exit.bounds(now);
        drawStack(g, null, hidden ? null : activePage(), hidden, null, exitBounds, 0f, now);
        if (exitBounds != null) {
            exit.render(g, exitBounds, now);
        }
    }

    private boolean visible(Window page, boolean hidden) {
        return hidden ? this instanceof AtelierScreen : !embedded() || this == page;
    }

    protected interface Decoration {
        ScreenRectangle bounds();

        void rectangles(Panel.Rects rects);
    }

    protected Decoration decoration() {
        return null;
    }

    private Geometry geometry(ScreenRectangle opening) {
        if (opening != null) {
            return Geometry.of(opening, Panel.Shape.WINDOW, opening, null);
        }
        var frame = frameBounds();
        boolean pane = embedded();
        var body = pane
                ? new ScreenRectangle(frameX + Panel.GAP, frameY, frameWidth - 2 * Panel.GAP,
                        frameHeight - Panel.GAP)
                : frame;
        return Geometry.of(body, pane ? Panel.Shape.PANE : Panel.Shape.WINDOW, frame, decoration());
    }

    private record Geometry(ScreenRectangle body, Panel.Shape shape, ScreenRectangle bounds, Decoration decoration) {
        static Geometry of(ScreenRectangle body, Panel.Shape shape, ScreenRectangle frame, Decoration decoration) {
            int left = frame.left();
            int top = frame.top();
            int right = frame.right();
            int bottom = frame.bottom() + shadowOffset(shape);
            if (decoration != null) {
                var extra = decoration.bounds();
                left = Math.min(left, extra.left());
                top = Math.min(top, extra.top());
                right = Math.max(right, extra.right());
                bottom = Math.max(bottom, extra.bottom());
            }
            return new Geometry(body, shape, new ScreenRectangle(left, top, right - left, bottom - top), decoration);
        }

        private static int shadowOffset(Panel.Shape shape) {
            return shape == Panel.Shape.WINDOW ? Panel.SHADOW_OFFSET : 0;
        }

        void cover(Mask mask) {
            if (!mask.intersects(bounds)) {
                return;
            }
            int shadow = shadowOffset(shape);
            shape.bands(body.left(), body.top(), body.width(), body.height(), true, true, mask);
            if (shadow != 0) {
                shape.bands(body.left(), body.top() + shadow, body.width(), body.height(), true, true, mask);
            }
            if (decoration != null) {
                decoration.rectangles(mask);
            }
        }

        boolean interactiveAt(int x, int y) {
            return shape.contains(body, x, y);
        }

        boolean blocksAt(int x, int y) {
            if (!Panel.Shape.RECT.contains(bounds, x, y)) {
                return false;
            }
            int shadow = shadowOffset(shape);
            if (shadow != 0 && shape.contains(body, x, y - shadow)) {
                return true;
            }
            if (decoration == null) {
                return false;
            }
            var point = new Point(x, y);
            decoration.rectangles(point);
            return point.covered;
        }

        static boolean surfaceAt(ScreenRectangle body, Panel.Shape shape, int x, int y) {
            int shadow = shadowOffset(shape);
            return shape.contains(body, x, y) || shadow != 0 && shape.contains(body, x, y - shadow);
        }
    }

    private static final class Point implements Panel.Rects {
        final int x;
        final int y;
        boolean covered;

        Point(int x, int y) {
            this.x = x;
            this.y = y;
        }

        @Override
        public void add(int left, int top, int right, int bottom) {
            covered |= x >= left && x < right && y >= top && y < bottom;
        }
    }

    private void syncStack(int width, int height, Window page, boolean hidden) {
        for (var window : windows()) {
            if (window.visible(page, hidden)) {
                window.syncSize(width, height);
            }
        }

        if (!hidden && page != null) {
            page.syncEmbeddedLayout();
        }
    }

    private void drawStack(GuiGraphicsExtractor g, Window front, Window page, boolean hidden, ScreenRectangle opening,
            ScreenRectangle exit, float delta, long now) {
        syncStack(g.guiWidth(), g.guiHeight(), page, hidden);
        var stack = windows();
        var layers = new Geometry[stack.size()];
        for (int i = 0; i < layers.length; i++) {
            var window = stack.get(i);
            if (window.visible(page, hidden)) {
                layers[i] = window.geometry(window == front ? opening : null);
            }
        }
        var outgoing = exit == null ? null : Geometry.of(exit, Panel.Shape.WINDOW, exit, null);
        for (int i = 0; i < layers.length; i++) {
            var lower = stack.get(i);
            if (lower == front || layers[i] == null) {
                continue;
            }

            var mask = new Mask(layers[i].bounds());
            for (int j = i + 1; j < layers.length; j++) {
                if (layers[j] != null) {
                    layers[j].cover(mask);
                }
            }
            if (outgoing != null) {
                outgoing.cover(mask);
            }
            var clips = mask.retain(null);
            if (clips == null) {
                lower.paintBelow(g, front, page, delta, now);
            } else {
                for (var clip : clips) {
                    g.enableScissor(clip.left(), clip.top(), clip.right(), clip.bottom());
                    try {
                        lower.paintBelow(g, front, page, delta, now);
                    } finally {
                        g.disableScissor();
                    }
                }
            }

            g.nextStratum();
        }
    }

    static List<ScreenRectangle> cutLayer(ScreenRectangle area, List<ScreenRectangle> clips,
            ScreenRectangle cover, Panel.Shape shape) {
        var mask = new Mask(area);
        Geometry.of(cover, shape, cover, null).cover(mask);
        return mask.retain(clips);
    }

    // Sweep the union by rectangle edges; identical gaps in successive bands share one scissor.
    private static final class Mask implements Panel.Rects {
        private static final Comparator<ScreenRectangle> FROM_LEFT = Comparator.comparingInt(ScreenRectangle::left);

        private final ScreenRectangle area;
        private final List<ScreenRectangle> covered = new ArrayList<>();

        Mask(ScreenRectangle area) {
            this.area = area;
        }

        boolean intersects(ScreenRectangle bounds) {
            return area.left() < bounds.right() && bounds.left() < area.right()
                    && area.top() < bounds.bottom() && bounds.top() < area.bottom();
        }

        @Override
        public void add(int left, int top, int right, int bottom) {
            left = Math.max(left, area.left());
            top = Math.max(top, area.top());
            right = Math.min(right, area.right());
            bottom = Math.min(bottom, area.bottom());
            if (left < right && top < bottom) {
                covered.add(new ScreenRectangle(left, top, right - left, bottom - top));
            }
        }

        List<ScreenRectangle> retain(List<ScreenRectangle> clips) {
            if (covered.isEmpty() || clips != null && clips.isEmpty()) {
                return clips;
            }
            covered.sort(FROM_LEFT);
            var spans = new ArrayList<Span>();
            var previous = new Span[covered.size() + 1];
            var current = new Span[previous.length];
            if (clips == null) {
                retain(area, spans, previous, current);
            } else {
                for (var clip : clips) {
                    retain(clip, spans, previous, current);
                }
            }
            var retained = new ArrayList<ScreenRectangle>(spans.size());
            for (var span : spans) {
                retained.add(new ScreenRectangle(span.left, span.top, span.right - span.left,
                        span.bottom - span.top));
            }
            return retained;
        }

        private void retain(ScreenRectangle part, List<Span> spans, Span[] previous, Span[] current) {
            int count = 0;
            int size = covered.size();
            for (int y = part.top(); y < part.bottom();) {
                int next = part.bottom();
                for (int i = 0; i < size; i++) {
                    var box = covered.get(i);
                    if (box.right() > part.left() && box.left() < part.right() && box.bottom() > y) {
                        next = Math.min(next, box.top() > y ? box.top() : box.bottom());
                    }
                }
                int left = part.left();
                int matched = 0;
                int updated = 0;
                for (int i = 0; i <= size; i++) {
                    var box = i < size ? covered.get(i) : null;
                    if (box != null && (box.top() > y || box.bottom() <= y || box.right() <= left)) {
                        continue;
                    }
                    int right = box == null ? part.right() : Math.min(part.right(), box.left());
                    if (left < right) {
                        while (matched < count && previous[matched].left < left) {
                            matched++;
                        }
                        Span span;
                        if (matched < count && previous[matched].left == left && previous[matched].right == right) {
                            span = previous[matched];
                            span.bottom = next;
                        } else {
                            span = new Span(left, y, right, next);
                            spans.add(span);
                        }
                        current[updated++] = span;
                    }
                    if (box == null) {
                        break;
                    }
                    left = box.right();
                    if (left >= part.right()) {
                        break;
                    }
                }
                var swap = previous;
                previous = current;
                current = swap;
                count = updated;
                y = next;
            }
        }

        private static final class Span {
            final int left;
            final int top;
            final int right;
            int bottom;

            Span(int left, int top, int right, int bottom) {
                this.left = left;
                this.top = top;
                this.right = right;
                this.bottom = bottom;
            }
        }
    }

    private void paintBelow(GuiGraphicsExtractor g, Window front, Window page, float delta, long now) {
        if (front == null && this instanceof AtelierScreen chat) {
            chat.hudChat(g, page != null);
            return;
        }

        opacity = front != null && front == page && this instanceof AtelierScreen ? 1 : 1 - dimAmount(now);
        try {
            paint(g, -1, -1, delta);
        } finally {
            opacity = 1;
        }
    }

    private float dimAmount(long now) {
        float progress = Math.clamp((now - blurred) / 260_000_000f, 0f, 1f);
        return .55f * progress * (2 - progress);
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
        ScreenRectangle bounds(long now) {
            float t = Motion.progress(now - start, Motion.CLOSE);
            return alpha <= 0 || t >= 1 ? null : origin.bounds(x, y, w, h, extent * (1 - t * t));
        }

        void render(GuiGraphicsExtractor g, ScreenRectangle box, long now) {
            float opacity = alpha * (1 - Motion.fade(Motion.progress(now - start, Motion.CLOSE)));
            g.nextStratum();
            paintSurface(g, box, opacity);
            if (outgoing != null && opacity >= .02f) {
                clipSurface(g, box, () -> outgoing.accept(g, opacity));
            }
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

    final int noticeTop(int left, int stackHeight, int top) {
        if (guiding() || menuOpen() || !closingMenu.isEmpty()) {
            return -1;
        }
        var page = activePage();
        while (top + stackHeight <= height) {
            int next = top;

            for (var window : windows()) {
                if (window.visible(page, false)) {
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

    Window(Component title, Screen parent) {
        super(title);
        windows().add(this);
        group.fallback = parent;
    }

    final <T extends Window> T find(Class<T> type) {
        for (var window : windows()) {
            if (type.isInstance(window)) {
                return type.cast(window);
            }
        }

        return null;
    }

    protected final void resumeWindow() {
        opened = System.nanoTime() - Motion.OPEN;
        refreshed = 0;
    }

    private Window matchingWindow(Window requested) {
        var type = requested.getClass();
        var target = requested.windowTarget();
        for (var window : windows()) {
            if (window.getClass() == type && window.windowTarget() == target) {
                return window;
            }
        }
        return null;
    }

    protected Object windowTarget() {
        return null;
    }

    protected void reuse(Window request) {
    }

    final void open(Window next) {
        var existing = matchingWindow(next);
        if (existing != null) {
            if (existing != next) {
                existing.reuse(next);
            }
            existing.raise();
            return;
        }

        next.origin = trigger();
        next.join(this);
        next.raise();
    }

    final void join(Window previous) {
        if (previous.group == group) {
            return;
        }

        var replaced = previous.matchingWindow(this);
        if (replaced != null) {
            replaced.dismiss(false);
        }
        var incoming = group;
        var earlier = previous.group;
        for (var window : incoming.windows) {
            earlier.windows.add(window);
            window.group = earlier;
        }
        var fallback = incoming.fallback;
        if (fallback != null && !(fallback instanceof Window owner && owner.group == earlier)) {
            earlier.fallback = fallback;
        }
    }

    // A page replaces the chat body even while a separate floating window has focus.
    final Window activePage() {
        var stack = windows();
        for (int i = stack.size() - 1; i >= 0; i--) {
            var candidate = stack.get(i);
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

    final void raise() {
        var client = Minecraft.getInstance();
        var current = client.gui.screen();
        if (current == this) {
            return;
        }

        // Keep widget focus, selections and scroll positions on a focus-only change.
        var size = client.getWindow();
        reusing = !refreshOnRaise && width == size.getGuiScaledWidth() && height == size.getGuiScaledHeight();
        try {
            if (current instanceof Window window && window.group == group) {
                window.blurred = System.nanoTime();
                window.switchTo(this);
            } else {
                client.gui.setScreen(this);
            }
        } finally {
            reusing = false;
        }

        if (embedded()) {
            syncEmbeddedLayout();
        }
    }

    final void switchTo(Screen next) {
        group.modal = next instanceof Window || next == group.fallback ? null : next;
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
        var stack = windows();
        var current = minecraft.gui.screen();
        return !stack.isEmpty() && (current == stack.getLast() || group.modal != null && current == group.modal
                || AtelierClient.session().workspace().suspended(stack.getLast())) && stack.contains(this);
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
        var stack = windows();
        if (!stack.remove(this)) {
            return;
        }
        if (animate && presented && !embedded() && minecraft.gui.screen() == this && frameWidth > 0) {
            refreshed = 0;
            long now = System.nanoTime();
            float t = openingProgress(now);
            AtelierClient.session().workspace().exit(new Exit(frameX, frameY, frameWidth, frameHeight, now,
                    origin, Motion.spring(t), focusOpacity(now) * Motion.fade(t * 2),
                    this instanceof ConnectionScreen settings && settings.form != null
                            ? null
                            : (g, alpha) -> paintContents(g, -1, -1, 0f, alpha)));
        }

        if (this instanceof AtelierScreen) {
            for (int i = stack.size() - 1; i >= 0; i--) {
                if (stack.get(i).embedded()) {
                    stack.remove(i).dispose();
                }
            }
        }

        dispose();
        var remaining = stack.isEmpty() ? null : stack.getLast();
        AtelierClient.session().workspace().dismissed(this, remaining);
        if (minecraft.gui.screen() == this) {
            if (remaining == null) {
                switchTo(group.fallback);
            } else {
                // A closed child may have changed the data behind its parent's controls.
                remaining.refreshOnRaise = true;
                remaining.raise();
            }
        }
    }

    @Override
    public final void added() {
        tips = null;
        AtelierClient.session().workspace().activate(this);
        var stack = windows();
        stack.remove(this);
        stack.add(this);
        group.modal = null;
        openingSurface = null;
        refreshOnRaise = false;
        if (opened == 0) {
            AtelierClient.session().workspace().exit(null);
            opened = System.nanoTime();
        } else if (blurred != 0) {
            if (this instanceof AtelierScreen chat) {
                chat.resume();
            } else {
                raised = System.nanoTime();
                raisedFrom = dimAmount(raised);
            }
            blurred = 0;
        }
    }

    @Override
    public final void removed() {
        dragging = false;
        dragParent = null;
        if (!switching) {
            discard();
        }
    }

    protected void dispose() {
    }

    protected final void place(int w, int h) {
        int left = (width - w) / 2;
        int top = (height - h) / 2;
        var stack = windows();
        if (stack.size() > 1) {
            var previous = stack.get(Math.max(0, stack.indexOf(this) - 1));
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
        releaseMenu();
        frameWidth = w;
        frameHeight = h;
        if (preferredX < 0 || embedded()) {
            preferredX = x;
            preferredY = y;
        }

        move(preferredX, preferredY);
        if (embedded()) {
            var chat = find(AtelierScreen.class);
            var body = chat.detailBounds();
            embeddedBody = body;
            embeddedSpan = embeddedSpan(chat, body);
        }
    }

    private ScreenRectangle embeddedBody;
    private int embeddedSpan;

    private int embeddedSpan(Window chat, ScreenRectangle body) {
        return chat.frameX + chat.frameWidth - body.left();
    }

    private void syncEmbeddedLayout() {
        var chat = find(AtelierScreen.class);
        var body = chat.detailBounds(width, height);
        int span = embeddedSpan(chat, body);
        if (body == embeddedBody && span == embeddedSpan) {
            return;
        }

        // Keep the live widgets when only the container's position changed.
        var previous = embeddedBody;
        int x = body.left();
        int y = body.top();
        if (previous != null && body.width() == previous.width() && body.height() == previous.height()
                && span == embeddedSpan && x + frameWidth <= width - 4 && y + frameHeight <= height - 4) {
            dragTo(x, y);
            embeddedBody = body;
            embeddedSpan = span;
        } else {
            rebuildWidgets();
        }
    }

    private void move(int x, int y) {
        openingSurface = null;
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

    private record Hit(Window target) {
        private static final Hit BLOCKED = new Hit(null);
    }

    private Hit hit(double x, double y) {
        int px = (int) Math.floor(x);
        int py = (int) Math.floor(y);
        var exit = AtelierClient.session().workspace().exit();
        var bounds = exit == null ? null : exit.bounds(System.nanoTime());
        if (bounds != null && Geometry.surfaceAt(bounds, Panel.Shape.WINDOW, px, py)) {
            return Hit.BLOCKED;
        }

        var page = activePage();
        syncStack(width, height, page, false);
        var stack = windows();
        for (int i = stack.size() - 1; i >= 0; i--) {
            var window = stack.get(i);
            if (window.visible(page, false)) {
                var geometry = window.geometry(window == this ? openingSurface : null);
                if (geometry.interactiveAt(px, py)) {
                    return new Hit(window);
                }
                if (geometry.blocksAt(px, py)) {
                    return Hit.BLOCKED;
                }
            }
        }
        return null;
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
        releaseMenu();
    }

    private void releaseMenu() {
        if (menu == null) {
            return;
        }
        // A rebuild may reuse fields instead of creating fresh controls.
        for (var widget : disabledByMenu) {
            widget.active = true;
        }
        disabledByMenu = null;
        menu = null;
    }

    private List<AbstractWidget> disabledByMenu;
    private List<Panel.Action> menu;
    private int menuStart;
    private int menuRows;
    private int menuY;
    private int menuWidth;
    private int menuHeight;

    private boolean reusing;
    private boolean refreshOnRaise;

    @Override
    protected void repositionElements() {
        // A resource reload still reinitializes the screen when the size does not change.
        if (!reusing && (menu == null || width != menuWidth || height != menuHeight)) {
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

        releaseMenu();
        disabledByMenu = new ArrayList<>();
        for (var child : children()) {
            if (child instanceof AbstractWidget widget && widget.active) {
                disabledByMenu.add(widget);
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
        if (guiding()) {
            tips.key(key);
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
        if (minecraft.gui.hud.isHidden()) {
            return true;
        }

        trigger = new Motion.Origin((int) event.x(), (int) event.y());
        try {
            return clickWindow(event, doubleClick);
        } finally {
            trigger = null;
        }
    }

    private boolean clickWindow(MouseButtonEvent event, boolean doubleClick) {
        if (guiding()) {
            return clickFrame(event, doubleClick);
        }

        double x = event.x();
        double y = event.y();
        int button = event.button();

        var hit = hit(x, y);
        if (hit == Hit.BLOCKED) {
            return true;
        }
        if (menu != null) {
            return clickFrame(event, doubleClick);
        }
        if (hit == null) {
            if (button == InputConstants.MOUSE_BUTTON_LEFT) {
                outside();
            }
            return true;
        }
        var target = hit.target();
        if (target != this) {
            if (embedded() && target instanceof AtelierScreen && target.startDrag(x, y, button)) {
                dragParent = target;
                return true;
            }
            if (button == InputConstants.MOUSE_BUTTON_LEFT && this instanceof ConversationManager manager
                    && target instanceof AtelierScreen chat && chat.clickManager(manager, x, y)) {
                return true;
            }

            target.raise();
            target.trigger = trigger;
            try {
                return target.clickFrame(event, doubleClick);
            } finally {
                target.trigger = null;
            }
        }
        return clickFrame(event, doubleClick);
    }

    private boolean startDrag(double x, double y, int button) {
        if (button != InputConstants.MOUSE_BUTTON_LEFT || embedded()
                || y >= frameY + grip() || getChildAt(x, y).isPresent()) {
            return false;
        }

        dragging = true;
        grabX = x - frameX;
        grabY = y - frameY;
        return true;
    }

    private boolean clickFrame(MouseButtonEvent event, boolean doubleClick) {
        if (guiding()) {
            tips.click(event);
            return true;
        }

        double x = event.x();
        double y = event.y();
        int button = event.button();
        if (menu != null) {
            for (var entry : menu) {
                if (entry.isMouseOver(x, y)) {
                    return entry.mouseClicked(event, doubleClick);
                }
            }

            return closeMenu();
        }
        if (startDrag(x, y, button)) {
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
            dragParent.mouseDragged(event, dx, dy);
            syncEmbeddedLayout();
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
        int dx = frameX - oldX;
        int dy = frameY - oldY;
        if (dx == 0 && dy == 0) {
            return;
        }

        menuY += dy;
        for (var child : children()) {
            if (child instanceof AbstractWidget widget) {
                widget.setPosition(widget.getX() + dx, widget.getY() + dy);
            }
        }
        for (var item : closingMenu) {
            item.setPosition(item.getX() + dx, item.getY() + dy);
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
        if (minecraft.gui.hud.isHidden()) {
            return true;
        }
        if (guiding()) {
            tips.scroll(dy);
            return true;
        }
        var hit = hit(x, y);
        if (hit == Hit.BLOCKED) {
            return true;
        }
        if (menu != null) {
            moveMenu(menuStart - (int) Math.signum(dy));
            return true;
        }
        return hit != null && hit.target().scroll(x, y, dx, dy);
    }

    protected boolean scroll(double x, double y, double dx, double dy) {
        return false;
    }

    @Override
    public final void tick() {
        for (var window : List.copyOf(windows())) {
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
        if (minecraft.gui.hud.isHidden()) {
            return;
        }

        // Minecraft resizes only the current screen, which may be a dialog above this window.
        syncSize(g.guiWidth(), g.guiHeight());
        var workspace = AtelierClient.session().workspace();
        long now = System.nanoTime();
        float progress = openingProgress(now);
        var opening = openingBounds(progress);
        openingSurface = opening;
        var exit = workspace.exit();
        var exitBounds = exit == null ? null : exit.bounds(now);
        opacity = focusOpacity(now);
        backdrop(g, opacity * Motion.fade(progress * 2));
        drawStack(g, this, activePage(), false, opening, exitBounds, delta, now);

        tooltip = null;
        boolean noHover = guiding() || exitBounds != null && Geometry.surfaceAt(exitBounds, Panel.Shape.WINDOW, mx, my);
        int paintX = noHover ? -1 : mx;
        int paintY = noHover ? -1 : my;
        if (exitBounds == null) {
            reveal(g, paintX, paintY, delta, progress, opening);
        } else {
            var clips = cutLayer(geometry(opening).bounds(), null, exitBounds, Panel.Shape.WINDOW);
            if (clips == null) {
                reveal(g, paintX, paintY, delta, progress, opening);
            } else {
                for (var clip : clips) {
                    g.enableScissor(clip.left(), clip.top(), clip.right(), clip.bottom());
                    try {
                        reveal(g, paintX, paintY, delta, progress, opening);
                    } finally {
                        g.disableScissor();
                    }
                }
            }
            exit.render(g, exitBounds, now);
        }

        opacity = 1;
        if (menu == null && !dragging && now - opened >= Motion.OPEN
                && workspace.flag("intro") && !workspace.flag("tips.off") && find(GuideScreen.class) == null) {
            if (tips == null) {
                tips = WindowTips.forWindow(this, workspace);
            }

            tips.render(this, g, font, mx, my, delta);
        }
        if (tooltip != null && !guiding() && !dragging) {
            Panel.drawTooltip(g, font, tooltip, tooltipX, tooltipY);
        }

        tooltip = null;
    }

    private float openingProgress(long now) {
        return dragging ? 1 : Motion.progress(now - opened, Motion.OPEN);
    }

    private ScreenRectangle openingBounds(float progress) {
        return progress < 1 && !embedded()
                ? origin.bounds(frameX, frameY, frameWidth, frameHeight, Motion.spring(progress))
                : null;
    }

    private float focusOpacity(long now) {
        float fade = Motion.progress(now - raised, Motion.OPEN);
        return 1 - raisedFrom * (1 - fade) * (1 - fade);
    }

    private void reveal(GuiGraphicsExtractor g, int mx, int my, float delta, float progress, ScreenRectangle opening) {
        presented = true;
        if (opening == null) {
            float previous = opacity;
            opacity *= Motion.fade(progress * 2);
            try {
                paint(g, mx, my, delta);
            } finally {
                opacity = previous;
            }
            return;
        }

        float alpha = opacity * Motion.fade(progress * 2);
        paintSurface(g, opening, alpha);
        if (alpha >= .02f) {
            clipSurface(g, opening, () -> paintContents(g, mx, my, delta, alpha));
        }
    }

    private static void paintSurface(GuiGraphicsExtractor g, ScreenRectangle box, float alpha) {
        Panel.frame(g, box.left(), box.top(), box.width(), box.height(), alpha);
    }

    private static void clipSurface(GuiGraphicsExtractor g, ScreenRectangle box, Runnable content) {
        g.enableScissor(box.left() + 2, box.top() + 2, box.right() - 2, box.bottom() - 2);
        try {
            content.run();
        } finally {
            g.disableScissor();
        }
    }

    private void paintContents(GuiGraphicsExtractor g, int mx, int my, float delta, float alpha) {
        float previous = opacity;
        framed = true;
        opacity = alpha;
        try {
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
