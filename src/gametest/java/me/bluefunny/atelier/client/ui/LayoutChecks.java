package me.bluefunny.atelier.client.ui;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Predicate;

import com.google.gson.JsonObject;
import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.blaze3d.platform.NativeImage;

import org.lwjgl.glfw.GLFW;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.resources.language.ClientLanguage;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.locale.Language;
import net.minecraft.network.chat.Component;

import me.bluefunny.atelier.client.Anchors;
import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.AtelierSession;
import me.bluefunny.atelier.client.Team;
import me.bluefunny.atelier.protocol.ApiOptions;
import me.bluefunny.atelier.test.mixin.TestI18nInvoker;

/** Compare painted edges, including the padding outside a borderless edit box. */
public final class LayoutChecks {
    private LayoutChecks() {
    }

    static void language(Minecraft c, String locale) {
        // Axiom hooks LanguageManager reloads and rebuilds its native font atlas. Only swap translations here.
        var manager = c.getLanguageManager();
        var info = manager.getLanguage(locale);
        var codes = "en_us".equals(locale) ? List.of("en_us") : List.of("en_us", locale);
        var translations = ClientLanguage.loadFrom(c.getResourceManager(), codes, info != null && info.bidirectional());
        manager.setSelected(locale);
        TestI18nInvoker.atelier$setLanguage(translations);
        Language.inject(translations);
        String key = "atelier.run.question";
        String translated = Component.translatable(key).getString();
        if (!translated.equals(I18n.get(key)) || translated.equals(key)) {
            throw new AssertionError("Translation sources disagree for " + locale);
        }
        if (("en_us".equals(locale) && !"Apply".equals(I18n.get("atelier.apply")))
                || ("zh_cn".equals(locale) && !"应用".equals(I18n.get("atelier.apply")))) {
            throw new AssertionError("Missing " + locale + " translations");
        }

        for (var state : AtelierSession.RunState.values()) {
            var label = AtelierScreen.railStatus(state);
            if (c.font.width(label) > 59) {
                throw new AssertionError("Session status too wide for compact sidebar: " + label);
            }
        }
    }

    static void protocol(Minecraft c) {
        var label = Component.translatable("atelier.api.format");
        var control = c.screen.children().stream()
                .filter(child -> child instanceof Panel.Action a && a.visible && a.getMessage().equals(label))
                .map(Panel.Action.class::cast).findFirst().orElseThrow();
        var expected = ApiOptions.Format.CHAT.title;
        if (!control.visibleValue(c.font).equals(expected)) {
            throw new AssertionError("Clipped protocol name at width " + c.screen.width);
        }
    }

    static void quota() {
        for (var arc : CodexScreen.ARCS) {
            var thresholds = arc.stream().mapToInt(CodexScreen.Pixel::threshold).summaryStatistics();
            if (thresholds.getMin() != 0 || thresholds.getMax() != 99
                    || arc.stream().filter(p -> p.threshold() < 50).count() * 2 != arc.size()) {
                throw new AssertionError("Quota must distinguish empty, partial and full rings");
            }

            for (var pixel : arc) {
                var mirror = new CodexScreen.Pixel(-1 - pixel.dx(), pixel.dy(), 99 - pixel.threshold());
                if (!arc.contains(mirror)
                        || arc.stream().noneMatch(p -> p.dx() == pixel.dx() && p.dy() == -1 - pixel.dy())) {
                    throw new AssertionError("Off-center quota pixel " + pixel);
                }
            }
        }
    }

    static void motion() {
        if (Motion.progress(-1, Motion.OPEN) != 0 || Motion.progress(Motion.OPEN + 1, Motion.OPEN) != 1) {
            throw new AssertionError("Transition time must clamp at both ends");
        }
        var center = Motion.Origin.CENTER;
        var fromLeft = new Motion.Origin(0, 0);
        var fromRight = new Motion.Origin(800, 480);

        for (int w : new int[]{148, 304, 380}) {
            var first = center.bounds(24, 18, w, 180, Motion.spring(0));
            var peak = center.bounds(24, 18, w, 180, Motion.spring(.6f));
            var last = center.bounds(24, 18, w, 180, Motion.spring(1));
            if (first.left() <= 24 || first.top() <= 18 || first.width() >= w || first.height() >= 180
                    || peak.width() <= w || peak.height() <= 180 || last.left() != 24 || last.top() != 18
                    || last.width() != w || last.height() != 180) {
                throw new AssertionError("Window did not grow and settle at its layout bounds");
            }

            var left = fromLeft.bounds(24, 18, w, 180, 0);
            var right = fromRight.bounds(24, 18, w, 180, 0);
            if (left.left() >= first.left() || left.top() >= first.top()
                    || right.left() <= first.left() || right.top() <= first.top()) {
                throw new AssertionError("Dialog ignored the triggering control");
            }
        }

        int previous = 134;
        for (int i = 0; i <= 100; i++) {
            int open = Motion.sidebar(0, 134, i / 100f);
            int close = Motion.sidebar(134, 0, i / 100f);
            if (open < 0 || open > 138 || close < 0 || close > previous) {
                throw new AssertionError("Sidebar overshot its safe bounds");
            }

            previous = close;
        }
        int halfway = Motion.sidebar(0, 134, .2f);
        if (Motion.sidebar(halfway, 0, 0) != halfway || Motion.sidebar(0, 134, 1) != 134 || previous != 0) {
            throw new AssertionError("Sidebar jumped when reversed or settled at the wrong width");
        }
    }

    static void drag(Window window, int left, int top) {
        var before = window.frameBounds();
        int y = before.top() + 12;
        int dx = left - before.left();
        int dy = top - before.top();
        for (int x = before.left() + 6; x < before.left() + before.width() - 6; x += 8) {
            if (window.getChildAt(x, y).isPresent()) {
                continue;
            }
            if (!window.mouseClicked(x, y, 0) || !window.mouseDragged(x + dx, y + dy, 0, dx, dy)
                    || !window.mouseReleased(x + dx, y + dy, 0)) {
                throw new AssertionError("Header did not accept the drag");
            }

            var after = window.frameBounds();
            if (before.equals(after) || after.left() != left || after.top() != top) {
                throw new AssertionError("Drag did not place the window at " + left + ", " + top + ": " + after);
            }
            return;
        }
        throw new AssertionError("No exposed header to drag");
    }

    static void partialOverlap(Window front, Window back) {
        var upper = front.frameBounds();
        var lower = back.frameBounds();
        var overlap = upper.intersection(lower);
        if (overlap == null || overlap.equals(upper) || overlap.equals(lower)) {
            throw new AssertionError("Expected partially overlapping frames: " + upper + " / " + lower);
        }
    }

    /** Run after normal world and GUI rendering. The capture callback reads the completed framebuffer. */
    private static Runnable frame;

    public static Predicate<Minecraft> visual(Consumer<String> capture) {
        var sequence = new Visual();
        frame = () -> {
            if (sequence.frame(Minecraft.getInstance(), capture)) {
                var progress = new ProgressVisual();
                frame = () -> {
                    if (progress.frame(Minecraft.getInstance(), capture)) {
                        frame = null;
                    }
                };
            }
        };
        return c -> frame == null;
    }

    public static void rendered() {
        if (frame != null) {
            frame.run();
        }
    }

    private static final class ProgressVisual {
        private static final String ACTION = "settings-hud-probe";
        private static final int INITIAL = 700;
        private static final int LATEST = 2456;
        private static final int TOTAL = 3569;

        private Workspace workspace;
        private ConnectionScreen settings;
        private boolean savedTips;
        private Runnable restoreSize;
        private CompletableFuture<Void> pixels;
        private long ready;
        private int stage;
        private int width;

        boolean frame(Minecraft c, Consumer<String> capture) {
            long now = System.nanoTime();
            if (now < ready || pixels != null && !pixels.isDone()) {
                return false;
            }
            if (pixels != null) {
                pixels.join();
                pixels = null;
            }
            var window = c.getWindow();
            switch (stage++) {
                case 0 -> {
                    var session = AtelierClient.session();
                    workspace = session.workspace();
                    width = window.getGuiScaledWidth();
                    require(c.screen == null && workspace.notices().hudBounds(width) == null,
                            "Progress check needs a clear HUD");
                    savedTips = workspace.flag("tips.off");
                    workspace.set("tips.off", true);
                    update(INITIAL, now);
                }
                case 1 -> {
                    shot(c, capture, "world", INITIAL);
                    c.setScreen(settings = new ConnectionScreen(null, AtelierClient.session()));
                }
                case 2 -> {
                    require(settings.exposed(), "Settings did not open");
                    shot(c, capture, "settings-exposed", INITIAL);
                    cover(width);
                }
                case 3 -> {
                    shot(c, capture, "settings-covered", 0);
                    click(c, settings, Component.translatable("atelier.selections"));
                    var key = Component.translatable("atelier.through");
                    var control = widget(settings, key);
                    var box = settings.frameBounds();
                    require(control != null && settings.mouseScrolled(box.right() - 24, box.top() + 70, 0, -1),
                            "Settings did not receive scroll input");
                    var moved = widget(settings, key);
                    require(moved != null && moved.getY() < control.getY(), "Settings scroll did not move its rows");
                    update(LATEST, now);
                }
                case 4 -> {
                    shot(c, capture, "settings-scrolled", 0);
                    Visual.move(settings, 4, 4);
                }
                case 5 -> {
                    shot(c, capture, "settings-dragged", LATEST);
                    cover(width);
                    var scale = window.getGuiScale();
                    restoreSize = () -> window.setGuiScale(scale);
                    window.setGuiScale(scale + 1);
                }
                case 6 -> {
                    int compact = window.getGuiScaledWidth();
                    require(compact < width && settings.width == compact, "Settings did not relayout on resize");
                    shot(c, capture, "settings-small", 0);
                    var close = widget(settings, Component.translatable("screen.atelier.close"));
                    require(close != null, "Missing settings close button");
                    int x = close.getX() + close.getWidth() / 2;
                    int y = close.getY() + close.getHeight() / 2;
                    var notices = workspace.notices();
                    require(notices.hudBounds(compact).containsPoint(x, y) && !notices.click(compact, x, y),
                            "The covered progress took the settings close click");
                    click(c, x, y);
                    require(c.screen == null, "Settings did not close from the covered control");
                }
                case 7 -> {
                    shot(c, capture, "closed", LATEST);
                    c.options.hideGui = true;
                }
                case 8 -> {
                    shot(c, capture, "f1", 0);
                    c.options.hideGui = false;
                }
                case 9 -> shot(c, capture, "restored", LATEST);
                case 10 -> {
                    restoreSize.run();
                    workspace.notices().progress().dismiss(ACTION);
                    workspace.set("tips.off", savedTips);
                    return true;
                }
                default -> throw new AssertionError("Unexpected HUD step " + stage);
            }
            ready = now + Visual.SETTLE;
            return false;
        }

        private void cover(int width) {
            Visual.move(settings, width - settings.frameBounds().width() - 4, 4);
        }

        private void update(int count, long now) {
            var event = new JsonObject();
            event.addProperty("action", ACTION);
            event.addProperty("personal", true);
            event.addProperty("phase", "running");
            event.addProperty("label", "Second section");
            event.addProperty("planned", TOTAL);
            event.addProperty("processed", count);
            workspace.notices().progress().receive(event, now);
        }

        private void shot(Minecraft c, Consumer<String> capture, String step, int count) {
            String name = "hud-progress-" + step;
            int w = c.getWindow().getGuiScaledWidth();
            int h = c.getWindow().getGuiScaledHeight();
            int left = w - 199;
            var area = workspace.notices().hudBounds(w);
            require(c.options.hideGui ? area == null : new ScreenRectangle(left, 7, 192, 32).equals(area),
                    name + " reserved the wrong HUD area: " + area);
            int track = left + 14 + c.font.width(TOTAL + " / " + TOTAL);
            int end = w - 14;
            capture.accept(name);
            var result = new CompletableFuture<Void>();
            pixels = result;
            Screenshot.takeScreenshot(c.getMainRenderTarget(), image -> {
                try (image) {
                    checkStripe(image, w, h, track, end, count, name);
                    result.complete(null);
                } catch (RuntimeException | AssertionError failure) {
                    result.completeExceptionally(failure);
                }
            });
        }

        private static void checkStripe(NativeImage image, int w, int h, int track, int end, int count, String name) {
            int first = pixel(track + 3, w, image.getWidth());
            int mid = pixel((track + end) / 2, w, image.getWidth());
            int last = pixel(end - 4, w, image.getWidth());
            int center = pixel(26, h, image.getHeight());
            int firstRow = pixel(25, h, image.getHeight());
            int lastRow = pixel(27, h, image.getHeight());
            int expected = count == LATEST ? Panel.AQUA : Panel.TONAL;
            boolean found = false;
            // Look for the actual track anywhere on this column, including a second copy below the fixed corner.
            for (int row = 0; row < image.getHeight(); row++) {
                int middle = image.getPixel(mid, row);
                if (image.getPixel(first, row) != Panel.AQUA || image.getPixel(last, row) != Panel.TONAL
                        || middle != Panel.AQUA && middle != Panel.TONAL) {
                    continue;
                }
                require(count != 0 && row >= firstRow - 1 && row <= lastRow + 1,
                        name + " painted an unexpected progress stripe at framebuffer row " + row);
                found |= row == center && middle == expected;
            }
            require(count == 0 || found, name + " did not paint the expected progress at the HUD corner");
        }

        private static int pixel(int position, int logicalSize, int physicalSize) {
            return (int) ((position + .5) * physicalSize / logicalSize);
        }
    }

    private static final class Visual {
        private static final Logger LOG = LoggerFactory.getLogger("AtelierVisual");
        private static final String OWNER = "Delegated visual owner";
        private static final long SETTLE = 360_000_000L;
        private static final int FLOAT_LEFT = 208;
        private static final int FLOAT_TOP = 100;

        private AtelierSession session;
        private Workspace workspace;
        private int savedLeft;
        private int savedTop;
        private boolean savedTips;
        private int width;
        private int height;
        private int stage;
        private long settledAt;
        private long transition;
        private long previousFrame;
        private long frameTime;
        private AtelierScreen chat;
        private ConversationManager pane;
        private SelectionScreen floating;
        private SelectionScreen delegated;
        private ScratchScreen cover;
        private ScreenRectangle floatingBounds;
        private InputProbe lower;
        private InputProbe upper;
        private int exitX;
        private int exitY;

        public boolean frame(Minecraft c, Consumer<String> capture) {
            previousFrame = frameTime;
            frameTime = System.nanoTime();
            require(c.level != null && c.player != null, "Visual checks need a rendered world");
            require(!hidden(c), "Visual checks need the normal visible GUI");
            if (stage == 0) {
                width = c.getWindow().getGuiScaledWidth();
                height = c.getWindow().getGuiScaledHeight();
                require(width >= 800 && height >= 450, "Visual checks need at least 800x450 GUI pixels");
            }
            require(width == c.getWindow().getGuiScaledWidth() && height == c.getWindow().getGuiScaledHeight(),
                    "Visual viewport changed during the comparison");

            switch (stage) {
                case 0 -> {
                    session = AtelierClient.session();
                    workspace = session.workspace();
                    require(screen(c) == null && !workspace.hasPassive(), "Expected a clean gameplay framebuffer");
                    var exit = workspace.exit();
                    if (exit != null && exit.bounds(frameTime) != null) {
                        return false;
                    }
                    shot(c, capture, "world");
                    savedLeft = workspace.left;
                    savedTop = workspace.top;
                    savedTips = workspace.flag("tips.off");
                    workspace.set("tips.off", true);
                    workspace.left = 320;
                    workspace.top = 124;
                    chat = new AtelierScreen(session, session.anchors());
                    screen(c, chat);
                    settle();
                }
                case 1 -> {
                    if (!settled())
                        return false;
                    shot(c, capture, "chat-reference");
                    openPane();
                }
                case 2 -> {
                    if (!inMotion(Motion.OPEN / 2))
                        return false;
                    shot(c, capture, "pane-opening-reference", Motion.OPEN);
                }
                case 3 -> {
                    if (!settled())
                        return false;
                    shot(c, capture, "pane-reference");
                    pane.dismiss(false);
                    floating = selection(chat);
                    chat.open(floating);
                    settle();
                }
                case 4 -> {
                    if (!settled())
                        return false;
                    move(floating, FLOAT_LEFT, FLOAT_TOP);
                    floatingBounds = floating.frameBounds();
                    partialOverlap(floating, chat);
                }
                case 5 -> {
                    shot(c, capture, "floating-front");
                    chat.raise();
                    settle();
                }
                case 6 -> {
                    if (!settled())
                        return false;
                    shot(c, capture, "chat-front");
                    openPane();
                    require(paneSurface().intersection(floatingBounds) != null, "Floating window missed embedded pane");
                }
                case 7 -> {
                    if (!inMotion(Motion.OPEN / 2))
                        return false;
                    shot(c, capture, "pane-opening-overlap", Motion.OPEN);
                }
                case 8 -> {
                    if (!settled())
                        return false;
                    shot(c, capture, "pane-front");
                    floating.raise();
                    settle();
                }
                case 9 -> {
                    if (!settled())
                        return false;
                    require(floating.activePage() == pane, "Floating focus lost the embedded pane");
                    shot(c, capture, "pane-covered");
                    closeFloating(c, pane);
                }
                case 10 -> {
                    if (!inMotion(Motion.CLOSE))
                        return false;
                    var exit = workspace.exit();
                    var bounds = exit.bounds(frameTime);
                    require(bounds != null && bounds.intersection(paneSurface()) != null,
                            "Animated exit no longer overlaps the embedded pane");
                    shot(c, capture, "exit-overlap", Motion.CLOSE);
                }
                case 11 -> {
                    if (!settled())
                        return false;
                    shot(c, capture, "pane-restored");
                    pane.dismiss(false);
                    chat.dismiss(false);
                    floating = selection(null);
                    screen(c, floating);
                    settle();
                }
                case 12 -> {
                    if (!settled())
                        return false;
                    move(floating, FLOAT_LEFT, FLOAT_TOP);
                    require(floating.frameBounds().equals(floatingBounds), "Floating reference changed geometry");
                }
                case 13 -> {
                    shot(c, capture, "floating-reference");
                    closeFloating(c, null);
                }
                case 14 -> {
                    if (!inMotion(Motion.CLOSE))
                        return false;
                    shot(c, capture, "exit-reference", Motion.CLOSE);
                }
                case 15 -> {
                    if (!settled())
                        return false;
                    delegated = selection(null);
                    screen(c, delegated);
                    delegated.changeOwner(new ManagementPage.Owner(c.player.getUUID(), OWNER));
                    settle();
                }
                case 16 -> {
                    if (!settled())
                        return false;
                    require(delegated.delegated(), "Local management fixture did not retain its delegated identity");
                    move(delegated, 64, 200);
                    cover = new ScratchScreen(delegated);
                    delegated.open(cover);
                    settle();
                }
                case 17 -> {
                    if (!settled())
                        return false;
                    move(cover, delegated.frameBounds().right() + 12, 4);
                    require(outlineBounds().intersection(shadowed(cover)) == null,
                            "Delegated reference is not unobstructed");
                }
                case 18 -> {
                    shot(c, capture, "delegated-reference");
                    var frame = delegated.frameBounds();
                    move(cover, frame.left() + 36, frame.top() + 20);
                    partialOverlap(cover, delegated);
                    require(ownerLabel(c).intersection(shadowed(cover)) == null, "Cover overlaps the name badge");
                }
                case 19 -> {
                    shot(c, capture, "delegated-body-covered");
                    var label = ownerLabel(c);
                    var frame = cover.frameBounds();
                    move(cover, label.left() + label.width() / 2, delegated.frameBounds().top() - frame.height() - 6);
                    var footprint = shadowed(cover);
                    var overlap = label.intersection(footprint);
                    require(overlap != null && overlap.width() > 12 && overlap.width() < label.width()
                            && outlineBounds().intersection(footprint) == null,
                            "Cover must intersect only part of the name badge");
                }
                case 20 -> {
                    shot(c, capture, "delegated-label-covered");
                    delegated.raise();
                    settle();
                }
                case 21 -> {
                    if (!settled())
                        return false;
                    shot(c, capture, "delegated-label-front");
                    delegated.hideForHud();
                    settle();
                }
                case 22 -> {
                    if (!settled())
                        return false;
                    expectPassive(c, delegated);
                    shot(c, capture, "delegated-label-passive");
                    delegated.raise();
                    cover.dismiss(false);
                    settle();
                }
                case 23 -> {
                    if (!settled())
                        return false;
                    shot(c, capture, "delegated-front-reference");
                    delegated.hideForHud();
                    settle();
                }
                case 24 -> {
                    if (!settled())
                        return false;
                    expectPassive(c, delegated);
                    shot(c, capture, "delegated-passive-reference");
                    delegated.raise();
                    delegated.dismiss(false);
                    lower = new InputProbe(40, 40, 220, 170);
                    screen(c, lower);
                    settle();
                }
                case 25 -> {
                    if (!settled())
                        return false;
                    expectInput(c, lower, 132, 146);
                    upper = new InputProbe(76, 64, 112, 82) {
                    };
                    lower.open(upper);
                    settle();
                }
                case 26 -> {
                    if (!settled())
                        return false;
                    expectInput(c, upper, 132, 110);
                    var frame = upper.frameBounds();
                    for (int row = 0; row < Panel.SHADOW_OFFSET; row++) {
                        expectBlocked(c, upper, 132, frame.bottom() + row);
                    }
                    // The rounded bottom shadow leaves this corner available to the lower window.
                    expectInput(c, lower, frame.left(), frame.bottom() + Panel.SHADOW_OFFSET - 1);
                    upper.raise();
                    settle();
                }
                case 27 -> {
                    if (!settled())
                        return false;
                    upper.onClose();
                    var exit = workspace.exit();
                    var bounds = exit == null ? null : exit.bounds(System.nanoTime());
                    require(bounds != null, "Input probe did not start an exit animation");
                    exitX = bounds.left() + bounds.width() / 2;
                    exitY = bounds.bottom() + Panel.SHADOW_OFFSET / 2;
                    expectBlocked(c, lower, exitX, exitY);
                    settle();
                }
                case 28 -> {
                    if (!settled())
                        return false;
                    expectInput(c, lower, exitX, exitY);
                    lower.dismiss(false);
                    require(screen(c) == null && !workspace.hasPassive(), "Visual checks did not restore gameplay");
                    workspace.left = savedLeft;
                    workspace.top = savedTop;
                    workspace.set("tips.off", savedTips);
                    return true;
                }
                default -> throw new AssertionError("Unexpected visual step " + stage);
            }
            stage++;
            return false;
        }

        private void openPane() {
            transition = System.nanoTime();
            pane = new ConversationManager(chat, session.rootSession().conversations(), false);
            chat.open(pane);
            require(chat.activePage() == pane, "Embedded pane did not open");
            settle();
        }

        private SelectionScreen selection(Window parent) {
            return new SelectionScreen(parent, session.anchors(), null);
        }

        private void closeFloating(Minecraft c, Window exposed) {
            floating.onClose();
            var exit = workspace.exit();
            require(screen(c) == exposed && exit != null, "Floating close failed to start its natural exit");
            transition = exit.start();
            settle();
        }

        private void settle() {
            settledAt = System.nanoTime() + SETTLE;
        }

        private boolean settled() {
            return frameTime >= settledAt;
        }

        private boolean inMotion(long duration) {
            long elapsed = frameTime - transition;
            require(elapsed < duration - 12_000_000L, "No rendered animation frame at visual step " + stage);
            return elapsed >= 42_000_000L;
        }

        private void expectPassive(Minecraft c, Window window) {
            require(screen(c) == null && workspace.hudWindows(c) == window, "Expected the real passive HUD window");
        }

        private void shot(Minecraft c, Consumer<String> capture, String suffix) {
            shot(c, capture, suffix, 0);
        }

        private void shot(Minecraft c, Consumer<String> capture, String suffix, long duration) {
            String name = "window-visual-" + suffix;
            var exit = workspace.exit();
            long since = duration > 0 ? Math.max(transition, previousFrame) : frameTime;
            LOG.info("{} GUI={}x{} chat={} pane={} floating={} delegated={} outline={} label={} cover={} "
                    + "exitStartBounds={} exitEndBounds={} ageNs={}..{} durationNs={}",
                    name, width, height, visible(chat), paneSurface(), visible(floating), visible(delegated),
                    outlineBounds(), ownerLabel(c), visible(cover), exit == null ? null : exit.bounds(since),
                    exit == null ? null : exit.bounds(frameTime), duration > 0 ? since - transition : 0,
                    duration > 0 ? frameTime - transition : 0, duration);
            capture.accept(name);
        }

        private static ScreenRectangle visible(Window window) {
            return window != null && window.present() ? window.frameBounds() : null;
        }

        private ScreenRectangle paneSurface() {
            var frame = visible(pane);
            return frame == null
                    ? null
                    : new ScreenRectangle(frame.left() + Panel.GAP, frame.top(),
                            frame.width() - 2 * Panel.GAP, frame.height() - Panel.GAP);
        }

        private ScreenRectangle outlineBounds() {
            var frame = visible(delegated);
            return frame == null
                    ? null
                    : new ScreenRectangle(frame.left() - 3, frame.top() - 3,
                            frame.width() + 6, frame.height() + 6);
        }

        private ScreenRectangle ownerLabel(Minecraft c) {
            var frame = visible(delegated);
            return frame == null
                    ? null
                    : new ScreenRectangle(frame.left() - 3, frame.top() - 13,
                            c.font.width(Panel.fit(c.font, OWNER, frame.width() - 8)) + 10, 11);
        }

        private static ScreenRectangle shadowed(Window window) {
            var frame = window.frameBounds();
            return new ScreenRectangle(frame.left(), frame.top(), frame.width(), frame.height() + Panel.SHADOW_OFFSET);
        }

        private void expectInput(Minecraft c, InputProbe target, int x, int y) {
            int clicks = target.clicks;
            int scrolls = target.scrolls;
            var front = (Window) screen(c);
            front.mouseScrolled(x + .5, y + .5, 0, -1);
            click(front, x + .5, y + .5);
            require(screen(c) == target && target.clicks == clicks + 1 && target.scrolls == scrolls + 1,
                    "Visible point did not receive click and wheel: " + x + "," + y);
        }

        private void expectBlocked(Minecraft c, Window front, int x, int y) {
            int lowerClicks = lower.clicks;
            int upperClicks = upper.clicks;
            int lowerScrolls = lower.scrolls;
            int upperScrolls = upper.scrolls;
            front.mouseScrolled(x + .5, y + .5, 0, -1);
            require(screen(c) == front && lower.scrolls == lowerScrolls && upper.scrolls == upperScrolls,
                    "Wheel reached window content through shadow at " + x + "," + y);
            click(front, x + .5, y + .5);
            require(screen(c) == front && lower.clicks == lowerClicks && upper.clicks == upperClicks,
                    "Click reached window content or changed focus through shadow at " + x + "," + y);
        }

        private static void move(Window window, int left, int top) {
            var frame = window.frameBounds();
            if (frame.left() != left || frame.top() != top) {
                drag(window, left, top);
            }
        }

        private static Screen screen(Minecraft c) {
            return c.screen;
        }

        private static void screen(Minecraft c, Screen next) {
            c.setScreen(next);
        }

        private static boolean hidden(Minecraft c) {
            return c.options.hideGui;
        }

        private static void click(Window front, double x, double y) {
            front.mouseClicked(x, y, 0);
            front.mouseReleased(x, y, 0);
        }

        private static void require(boolean condition, String message) {
            if (!condition) {
                throw new AssertionError(message);
            }
        }

        private static class InputProbe extends Window {
            private final int left;
            private final int top;
            private final int span;
            private final int rows;
            private int clicks;
            private int scrolls;

            InputProbe(int left, int top, int span, int rows) {
                super(Component.literal("Shadow input probe"), null);
                this.left = left;
                this.top = top;
                this.span = span;
                this.rows = rows;
            }

            @Override
            protected void init() {
                place(span, rows, left, top);
            }

            @Override
            protected void positioned(int left, int top) {
            }

            @Override
            protected int grip() {
                return 0;
            }

            @Override
            protected void paint(GuiGraphics g, int mx, int my, float delta) {
                frame(g, left, top, span, rows, opacity);
            }

            @Override
            protected boolean contentClick(double x, double y) {
                clicks++;
                return true;
            }

            @Override
            protected boolean scroll(double x, double y, double dx, double dy) {
                scrolls++;
                return true;
            }
        }
    }

    private record Box(int x, int y, int right, int bottom) {
        void beside(Box next) {
            if (next.x - right != 4 || y != next.y || bottom != next.bottom) {
                throw new AssertionError("Uneven horizontal alignment " + this + " " + next);
            }
        }

        void above(Box next) {
            if (next.y - bottom != 4 || bottom - y != next.bottom - next.y) {
                throw new AssertionError("Uneven vertical alignment " + this + " " + next);
            }
        }
    }

    private static Box box(Minecraft c, String key) {
        String text = Component.translatable(key).getString();
        var widget = c.screen.children().stream().filter(AbstractWidget.class::isInstance)
                .map(AbstractWidget.class::cast).filter(w -> w.visible && w.getMessage().getString().equals(text))
                .findFirst().orElseThrow(() -> new AssertionError("Missing widget " + key));
        int x = widget instanceof Panel.Field f ? f.fieldLeft() : widget.getX();
        int end = widget instanceof Panel.Field f ? f.fieldRight() : x + widget.getWidth();
        int y = widget.getY();
        int bottom = y + widget.getHeight();
        if (end <= x || x < 0 || end > c.screen.width || y < 0 || bottom > c.screen.height || bottom - y != 18) {
            throw new AssertionError("Invalid widget dimensions " + key + " " + new Box(x, y, end, bottom));
        }
        if (widget instanceof Panel.Field field && (!field.isMouseOver(x, y + 5)
                || !field.isMouseOver(end - 1, y + 5) || field.isMouseOver(end, y + 5))) {
            throw new AssertionError("Input hit area differs from painted width " + key);
        }

        return new Box(x, y, end, bottom);
    }

    public static void switchPage(Minecraft c, String action, String... fixed) {
        var before = Arrays.stream(fixed).map(key -> box(c, key)).toList();
        ConnectionScreenTest.press(c, action);
        for (int i = 0; i < fixed.length; i++) {
            stable(before.get(i), box(c, fixed[i]), fixed[i]);
        }
    }

    public static void replace(Minecraft c, String action, String replacement) {
        var before = box(c, action);
        ConnectionScreenTest.press(c, action);
        stable(before, box(c, replacement), action);
    }

    private static void stable(Box before, Box after, String key) {
        if (!before.equals(after)) {
            throw new AssertionError("Moved control " + key + " " + before + " " + after);
        }
    }

    public static void rename(Minecraft c, String secondary, boolean cancel) {
        var left = box(c, "atelier.rename");
        var right = box(c, secondary);
        ConnectionScreenTest.press(c, "atelier.rename");
        stable(left, box(c, "gui.cancel"), "gui.cancel");
        stable(right, box(c, "gui.done"), "gui.done");
        if (cancel) {
            ConnectionScreenTest.press(c, "gui.cancel");
            stable(left, box(c, "atelier.rename"), "atelier.rename");
            stable(right, box(c, secondary), secondary);
        }
    }

    public static void question(Minecraft c) {
        var label = box(c, "屋顶用哪种做法？");
        var first = box(c, "氧化铜尖顶");
        var second = box(c, "石砖平顶");
        var field = box(c, "screen.atelier.input");
        var skip = box(c, "atelier.question.skip");
        var reply = box(c, "atelier.team.reply");
        label.above(first);
        first.above(second);
        second.above(field);
        field.beside(skip);
        skip.beside(reply);

        for (var row : List.of(label, first, second)) {
            if (row.x != field.x || row.right != reply.right || skip.right - skip.x != reply.right - reply.x) {
                throw new AssertionError("Question edges " + row + " " + field + " " + skip + " " + reply);
            }
        }

        var sessions = box(c, "atelier.conversations");
        var settings = box(c, "atelier.conversation.settings");
        var agents = box(c, "atelier.agents");
        var global = box(c, "screen.atelier.connections");
        var close = box(c, "screen.atelier.close");
        agents.beside(global);
        global.beside(close);
        if (sessions.y != settings.y || sessions.right >= settings.x || settings.y != agents.y
                || agents.x - settings.right != 8 || sessions.x >= field.x) {
            throw new AssertionError("Chat toolbar groups " + List.of(sessions, settings, agents, global, close));
        }
    }

    public static void showPersistenceReceipt(ClientGameTestContext context) {
        context.waitTicks(6);
        context.runOnClient(client -> {
            var chat = (AtelierScreen) client.screen;
            var bounds = chat.frameBounds();
            int x = bounds.left() + bounds.width() / 2;
            for (int y = bounds.top() + bounds.height() - 1; y >= bounds.top(); y--) {
                var line = chat.historyAction(x, y);
                if (line != null && line.persistence() != null && line.status().equals("decision")) {
                    require(chat.mouseClicked(x, y, 0), "Could not expand the persistence receipt");
                    return;
                }
            }
            throw new AssertionError("Missing persistence receipt in chat");
        });
        context.waitTicks(6);
        context.takeScreenshot("atelier-persistence-receipt");
    }

    public static void openSelectionDecisions(Minecraft c, Team.Question head) {
        pressDecision(c, head.label());
        if (!(c.screen instanceof TaskScreen.Review review)) {
            throw new AssertionError("Combined selection changes did not open their review");
        }
        review.resize(c, 320, 150);

        var selected = box(c, "atelier.decision.approve_selected");
        var all = box(c, "atelier.decision.approve_all");
        var cancel = box(c, "gui.cancel");
        selected.beside(all);
        all.beside(cancel);
        if (decisionButton(c, Component.translatable("atelier.decision.approve_selected")).active) {
            throw new AssertionError("A new review preselected changes");
        }
    }

    public static void selectDecision(Minecraft c, Team.Question item) {
        var target = item.itemLabel();
        if (decisionButton(c, target) != null) {
            throw new AssertionError("Last item should need scrolling in the compact review fixture");
        }
        for (int i = 0; i < item.batch().size() && decisionButton(c, target) == null; i++) {
            if (!c.screen.keyPressed(GLFW.GLFW_KEY_PAGE_DOWN, 0, 0)) {
                throw new AssertionError("Selection review did not receive Page Down");
            }
        }

        var approve = Component.translatable("atelier.decision.approve_selected");
        pressDecision(c, target);
        if (!decisionButton(c, approve).active) {
            throw new AssertionError("Checking the item did not enable selected approval");
        }
        pressDecision(c, target);
        if (decisionButton(c, approve).active) {
            throw new AssertionError("Unchecking the only item left approval enabled");
        }
        pressDecision(c, target);
    }

    public static void cancelSelectionDecisions(Minecraft c) {
        pressDecision(c, Component.translatable("gui.cancel"));
        if (!(c.screen instanceof AtelierScreen)) {
            throw new AssertionError("Closing review did not return to its chat");
        }
    }

    public static void approveSelectionDecisions(Minecraft c, boolean all) {
        String action = all ? "atelier.decision.approve_all" : "atelier.decision.approve_selected";
        pressDecision(c, Component.translatable(action));
    }

    private static Button decisionButton(Minecraft c, Component label) {
        return c.screen.children().stream().filter(Button.class::isInstance).map(Button.class::cast)
                .filter(w -> w.visible && w.getMessage().getString().equals(label.getString()))
                .findFirst().orElse(null);
    }

    private static void pressDecision(Minecraft c, Component label) {
        var button = decisionButton(c, label);
        if (button == null || !button.active) {
            throw new AssertionError("Unavailable decision control " + label.getString());
        }
        button.onPress();
    }

    public static void selectionReference(Minecraft c, AtelierSession source, AtelierSession inactive,
            Anchors.Anchor target) {
        var chat = new AtelierScreen(source, source.anchors());
        c.setScreen(chat);
        var selection = new SelectionScreen(chat, source.anchors(), source);
        chat.open(selection);
        var search = c.screen.children().stream().filter(ManagementSearch.Input.class::isInstance)
                .map(ManagementSearch.Input.class::cast).findFirst().orElseThrow();
        search.setValue(target.title());
        var before = source.draft();
        var otherDraft = inactive.draft();
        source.conversations().select(inactive);
        ConnectionScreenTest.press(c, "atelier.insert");
        if (c.screen != selection || !source.draft().equals(before) || !inactive.draft().equals(otherDraft)
                || !"atelier.insert.unavailable".equals(source.selectionReferenceProblem(target))) {
            throw new AssertionError("Selection reference followed a switched conversation");
        }

        source.conversations().select(source);
        ConnectionScreenTest.press(c, "atelier.insert");
        if (c.screen != chat || source.draft().equals(before) || !source.draft().contains(target.title())
                || !inactive.draft().equals(otherDraft)) {
            throw new AssertionError("Selection reference did not reach its initiating chat");
        }
        source.draft(before);
        c.setScreen(null);
    }

    public static void session(Minecraft c) {
        var back = box(c, "gui.back");
        var save = box(c, "atelier.settings.save_short");
        var name = box(c, "atelier.conversation.name");
        var model = box(c, "atelier.model");
        var effort = box(c, "atelier.effort");
        back.above(name);
        name.above(model);
        model.above(effort);
        conversationFooter((ConversationSettings) c.screen, save, effort);
        if (save.right != name.right || name.right != model.right
                || model.right != effort.right || name.x != model.x) {
            throw new AssertionError("Session form edges " + List.of(back, save, name, model, effort));
        }

        if (c.screen.width == c.getWindow().getGuiScaledWidth()
                && c.screen.height == c.getWindow().getGuiScaledHeight()) {
            conversationPages(c, (ConversationSettings) c.screen);
        }
    }

    private static void conversationFooter(ConversationSettings screen, Box save, Box last) {
        var frame = screen.frameBounds();
        require(save.right == frame.right() - Panel.INSET && save.bottom == frame.bottom() - Panel.GAP
                && save.y >= last.bottom, "Conversation save is not below the form in the bottom right");
    }

    private static void disabledSave(Minecraft c, ConversationSettings screen) {
        var save = box(c, "atelier.settings.save_short");
        require(widget(screen, Component.translatable("atelier.settings.save_short")) == null,
                "Save accepted a clean or invalid conversation draft");
        int x = (save.x + save.right) / 2;
        int y = (save.y + save.bottom) / 2;
        screen.mouseClicked(x, y, 0);
        require(c.screen == screen, "Clicking disabled Save closed the form");
        screen.mouseReleased(x, y, 0);
    }

    private static void conversationPages(Minecraft c, ConversationSettings initial) {
        var chat = initial.find(AtelierScreen.class);
        var book = AtelierClient.session().conversations();
        var a = book.active();
        var b = book.all().stream()
                .filter(s -> s != a && s.ready() && widget(chat, Component.literal(s.title())) != null)
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing a second ready session on the exposed rail"));
        String aTitle = a.title();
        String bTitle = b.title();
        String draft = "First settings draft";
        String saved = "Second settings saved";
        var settings = Component.translatable("atelier.conversation.settings");
        var name = Component.translatable("atelier.conversation.name");
        var back = Component.translatable("gui.back");
        var save = Component.translatable("atelier.settings.save_short");

        disabledSave(c, initial);
        click(c, initial, back);
        click(c, chat, settings);
        var first = (ConversationSettings) c.screen;
        var firstName = (Panel.Field) widget(first, name);
        var firstModel = (Panel.Field) widget(first, Component.translatable("atelier.model"));
        String modelId = firstModel.getValue();
        type(c, firstModel, modelId + " ");
        disabledSave(c, first);
        type(c, firstName, draft);
        require(widget(first, save) != null, "A valid title change did not enable Save");
        type(c, firstModel, " ");
        disabledSave(c, first);
        require(a.title().equals(aTitle) && a.chatApi().options().model().equals(modelId),
                "An invalid model saved part of the draft");
        type(c, firstModel, modelId);
        require(widget(first, save) != null, "Correcting an invalid model did not re-enable Save");
        int fieldY = firstName.getY();

        click(c, chat, Component.literal(bTitle));
        require(c.screen == chat && book.active() == b, "Exposed session B did not cover session A's settings");
        click(c, chat, settings);
        var second = (ConversationSettings) c.screen;
        var secondName = (Panel.Field) widget(second, name);
        require(second != first && secondName.getValue().equals(bTitle), "Session B opened session A's settings");
        disabledSave(c, second);
        type(c, secondName, saved);
        require(widget(second, save) != null, "Session B's edit did not enable Save");
        type(c, secondName, bTitle);
        disabledSave(c, second);
        type(c, secondName, saved);
        click(c, second, save);
        require(c.screen == chat && book.active() == b && b.title().equals(saved) && a.title().equals(aTitle),
                "Saving session B changed session A or switched the active session");
        b.title(bTitle);

        click(c, chat, Component.literal(aTitle));
        require(c.screen == chat && book.active() == a && chat.activePage() == null,
                "Session A's settings were not covered by chat before the drag");
        var original = chat.frameBounds();
        int maxTop = chat.height - original.height() - 4;
        int top = original.top() == maxTop ? 4 : Math.min(maxTop, original.top() + 20);
        drag(chat, original.left(), top);
        click(c, chat, settings);
        require(c.screen == first, "Switching sessions replaced session A's settings");
        var reopened = (Panel.Field) widget(first, name);
        require(reopened.getValue().equals(draft) && widget(first, save) != null,
                "Session A lost its unsaved settings or could not save them");
        require(first.frameBounds().equals(chat.detailBounds(chat.width, chat.height))
                && reopened.getY() == fieldY + top - original.top(), "Reopened settings did not follow the moved chat");
        click(c, first, back);
        require(c.screen == chat && a.title().equals(aTitle), "Back saved the draft");
        drag(chat, original.left(), original.top());
        click(c, chat, settings);
        var fresh = (ConversationSettings) c.screen;
        var freshName = (Panel.Field) widget(fresh, name);
        require(fresh != first && freshName.getValue().equals(aTitle), "Back retained a discarded draft");
        disabledSave(c, fresh);
        type(c, freshName, draft);
        c.screen.keyPressed(GLFW.GLFW_KEY_ESCAPE, 0, 0);
        require(c.screen == chat && a.title().equals(aTitle), "Escape saved the draft or failed to close");

        var row = Component.literal(aTitle);
        manager(c, chat, row, true);
        click(c, chat, row);
        manager(c, chat, row, false);
        click(c, chat, row);
        var pending = manager(c, chat, row, true);
        var search = Component.translatable("atelier.search");
        String query = "Keep pending search";
        type(c, (Panel.Field) widget(pending, search), query);
        click(c, chat, row);
        var resumed = manager(c, chat, row, true);
        require(((Panel.Field) widget(resumed, search)).getValue().equals(query),
                "Covering and restoring the pending list cleared its search");
        click(c, resumed, back);
        click(c, chat, settings);
    }

    private static ConversationManager manager(Minecraft c, AtelierScreen chat, Component ordinary, boolean pending) {
        var label = Component.translatable(pending ? "atelier.conversation.pending" : "atelier.conversation.manage");
        require(c.screen == chat, "The conversation row did not cover the manager");
        click(c, chat, label);
        require(c.screen instanceof ConversationManager && c.screen.getTitle().getString().equals(label.getString()),
                "Reopened the manager in the wrong mode: " + label.getString());
        var page = (ConversationManager) c.screen;
        require((widget(page, ordinary) == null) == pending, "Reopened the wrong conversation list");
        return page;
    }

    private static AbstractWidget widget(Window window, Component label) {
        String text = label.getString();
        return window.children().stream().filter(AbstractWidget.class::isInstance).map(AbstractWidget.class::cast)
                .filter(w -> w.visible && w.active && w.getMessage().getString().equals(text))
                .findFirst().orElse(null);
    }

    private static void click(Minecraft c, Window window, Component label) {
        var button = widget(window, label);
        require(button != null, "Missing active control " + label.getString());
        click(c, button.getX() + button.getWidth() / 2, button.getY() + button.getHeight() / 2);
    }

    private static void click(Minecraft c, int x, int y) {
        require(c.screen.mouseClicked(x, y, 0), "Click was ignored at " + x + ", " + y);
        if (c.screen != null) {
            c.screen.mouseReleased(x, y, 0);
        }
    }

    private static void type(Minecraft c, Panel.Field field, String value) {
        require(field != null, "Missing text field");
        click(c, field.getX() + field.getWidth() / 2, field.getY() + field.getHeight() / 2);
        require(c.screen.getFocused() == field, "The text field did not take focus");
        c.screen.keyPressed(GLFW.GLFW_KEY_END, 0, 0);
        for (int i = field.getValue().length(); i > 0; i--) {
            c.screen.keyPressed(GLFW.GLFW_KEY_BACKSPACE, 0, 0);
        }
        for (char ch : value.toCharArray()) {
            c.screen.charTyped(ch, 0);
        }
        require(field.getValue().equals(value), "Typing did not reach the focused field");
    }

    public static void checkPlayerPicker(ClientGameTestContext context, String player) {
        var selectionKey = ConnectionScreenTest.binding(context, "key.atelier.details");
        var draftKey = ConnectionScreenTest.binding(context, "key.axiom_atelier.open");
        var playerLabel = Component.literal(player);
        var players = Component.translatable("atelier.management.players");
        context.runOnClient(c -> require(c.player.isSpectator() && c.screen == null,
                "Player picker check requires gameplay while visiting a draft"));
        context.getInput().pressKey(selectionKey);
        context.waitFor(c -> c.screen instanceof SelectionScreen selection && selection.exposed()
                && widget(selection, players) != null, 160);
        var selection = context.computeOnClient(c -> (SelectionScreen) c.screen);
        context.runOnClient(c -> click(c, selection, players));
        waitForPlayer(context, playerLabel);
        context.runOnClient(c -> {
            var picker = (ManagedPlayers) c.screen;
            click(c, 0, 0);
            require(c.screen == null && AtelierClient.session().workspace().suspended(picker) && picker.present(),
                    "The selection player picker was not retained while passive");
        });

        var original = context.computeOnClient(c -> {
            var key = InputConstants.getKey(draftKey.saveString());
            draftKey.setKey(InputConstants.Type.KEYSYM.getOrCreate(GLFW.GLFW_KEY_V));
            KeyMapping.resetMapping();
            return key;
        });
        try {
            context.getInput().pressKey(draftKey);
        } finally {
            context.runOnClient(c -> {
                draftKey.setKey(original);
                KeyMapping.resetMapping();
            });
        }
        context.waitFor(c -> c.screen instanceof ScratchScreen draft && draft.exposed()
                && widget(draft, players) != null, 160);
        var draft = context.computeOnClient(c -> (ScratchScreen) c.screen);
        context.runOnClient(c -> click(c, draft, players));
        waitForPlayer(context, playerLabel);
        context.runOnClient(c -> {
            click(c, (ManagedPlayers) c.screen, playerLabel);
            require(c.screen == draft && draft.owner() != null && draft.owner().name().equals(player)
                    && selection.owner() == null, "The draft player picker changed the selection owner");
            click(c, draft, Component.translatable("atelier.management.my_drafts"));
            click(c, 0, 0);
            require(c.screen == null, "Draft management did not yield gameplay");
        });

        context.getInput().pressKey(selectionKey);
        context.waitFor(c -> c.screen == selection && selection.exposed() && widget(selection, players) != null, 160);
        context.runOnClient(c -> click(c, selection, players));
        waitForPlayer(context, playerLabel);
        context.runOnClient(c -> {
            click(c, (ManagedPlayers) c.screen, playerLabel);
            require(c.screen == selection && selection.owner() != null && selection.owner().name().equals(player)
                    && draft.owner() == null, "The selection player picker changed the draft owner");
            click(c, selection, Component.translatable("atelier.management.my_selections"));
            draft.dismiss(false);
            click(c, selection, Component.translatable("screen.atelier.close"));
            require(c.screen == null, "Player picker check left a window focused");
        });
    }

    private static void waitForPlayer(ClientGameTestContext context, Component player) {
        context.waitFor(c -> c.screen instanceof ManagedPlayers picker && picker.exposed()
                && widget(picker, player) != null, 160);
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    static void models(Minecraft c) {
        var model = box(c, "atelier.model");
        var effort = box(c, "atelier.effort");
        model.above(effort);
        model.beside(box(c, "atelier.subscription.reload_models"));
        effort.beside(box(c, "atelier.reload_effort"));
        var service = box(c, "atelier.service_tier");
        effort.above(service);
        service.beside(box(c, "atelier.reload_tier"));
        if (model.x != effort.x || effort.x != service.x || model.right != effort.right
                || effort.right != service.right) {
            throw new AssertionError("Misaligned model controls");
        }
        if (c.screen instanceof ConversationSettings settings) {
            conversationFooter(settings, box(c, "atelier.settings.save_short"), service);
        }
    }

    static void controls(Minecraft c, String first, String second, String third) {
        var middle = box(c, second);
        box(c, first).beside(middle);
        middle.beside(box(c, third));
    }

    static void switchTransport(Minecraft c) {
        var fixed = List.of("atelier.mcp.transport", "atelier.mcp.manage", "atelier.advanced");
        var before = fixed.stream().map(key -> box(c, key)).toList();
        before.get(0).beside(before.get(1));
        before.get(0).above(before.get(2));
        ConnectionScreenTest.press(c, "atelier.mcp.transport");
        ConnectionScreenTest.press(c, "HTTP");

        for (int i = 0; i < fixed.size(); i++) {
            stable(before.get(i), box(c, fixed.get(i)), fixed.get(i));
        }
        ConnectionScreenTest.press(c, "atelier.mcp.manage");
        String copyKey = runningCopy();
        controls(c, copyKey, "atelier.mcp.stop", "atelier.mcp.restart");
        var address = box(c, "atelier.mcp.address");
        var port = box(c, "atelier.mcp.port");
        var auth = box(c, "atelier.mcp.auth");
        String tokenKey = "atelier.mcp.token";
        String generateKey = "atelier.mcp.generate";
        var token = box(c, tokenKey);
        var generate = box(c, generateKey);
        var copy = box(c, copyKey);
        var restart = box(c, "atelier.mcp.restart");
        address.above(auth);
        auth.above(token);
        token.beside(generate);
        if (address.y != port.y || port.x - address.right != 8 || address.x != auth.x || port.right != auth.right
                || auth.x != token.x || auth.right != generate.right || generate.right - generate.x != Panel.CONTROL
                || copy.x != token.x || restart.right != generate.right || copy.y - token.bottom != 10) {
            throw new AssertionError("Misaligned listener form "
                    + List.of(address, port, auth, token, generate, copy, restart));
        }

        String[] fixedListener = {copyKey, "atelier.mcp.stop", "atelier.mcp.restart",
                "atelier.mcp.address", "atelier.mcp.port", "atelier.mcp.auth"};
        switchPage(c, "atelier.mcp.auth", fixedListener);
        var generateLabel = Component.translatable(generateKey);
        require(c.screen.children().stream().noneMatch(child -> child instanceof AbstractWidget w && w.visible
                && (w instanceof SecretEditBox || w.getMessage().equals(generateLabel))),
                "Disabling authentication left token controls visible");
        switchPage(c, "atelier.mcp.auth", fixedListener);
        stable(token, box(c, tokenKey), tokenKey);
        stable(generate, box(c, generateKey), generateKey);
    }

    private static String runningCopy() {
        return AtelierClient.session().rootSession().http() == null ? "atelier.copy" : "atelier.http.copy";
    }

    static void centeredService(Minecraft c, ConnectionScreen owner) {
        var frame = owner.frameBounds();
        var copy = box(c, runningCopy());
        var restart = box(c, "atelier.mcp.restart");
        int top = box(c, "screen.atelier.close").y - Panel.HEADER_Y;
        if (Math.abs(copy.x + restart.right - (2 * frame.left() + frame.width())) > 1
                || Math.abs(top + copy.bottom + Panel.INSET - (2 * frame.top() + frame.height())) > 1) {
            throw new AssertionError("Service dialog detached from settings on resize");
        }
    }

    public static void chatNotification(Minecraft c) {
        var chat = (AtelierScreen) c.screen;
        int top = chat.noticeTop(c.screen.width - 152, 36, 7);
        if (top >= 0) {
            for (int y = top; y < top + 36; y++) {
                if (chat.eventAt(y) != null) {
                    throw new AssertionError("Notification covers an interactive message");
                }
            }
        }
    }

    static void notification(Minecraft c) {
        int left = c.screen.width - 152;
        var window = (Window) c.screen;
        if (window.noticeTop(0, c.screen.height, 0) >= 0) {
            throw new AssertionError("Full-height notification obscured the editor");
        }

        int top = window.noticeTop(left, 36, 7);
        if (top < 0) {
            return;
        }
        for (var child : c.screen.children()) {
            if (child instanceof AbstractWidget w && w.visible && w.getX() + w.getWidth() > left
                    && w.getY() < top + 32 && w.getY() + w.getHeight() > top) {
                throw new AssertionError("Notification overlaps " + w.getMessage().getString());
            }
        }
    }

    static void search(Minecraft c) {
        var bounds = box(c, "atelier.search");
        bounds.beside(box(c, "screen.atelier.close"));
        var search = c.screen.children().stream().filter(ManagementSearch.Input.class::isInstance)
                .map(ManagementSearch.Input.class::cast).findFirst().orElseThrow();
        search.setValue("missing:atelier-test");
        c.screen.setFocused(null);
        if (!c.screen.keyPressed(GLFW.GLFW_KEY_F, 0, GLFW.GLFW_MOD_CONTROL)
                || !search.getHighlighted().equals(search.getValue())) {
            throw new AssertionError("Search shortcut did not select the current query");
        }
        if (!search.isFocused()
                || !c.screen.mouseClicked(bounds.right - Panel.CONTROL / 2, bounds.y + Panel.CONTROL / 2, 0)
                || !search.getValue().isEmpty() || !search.isFocused()) {
            throw new AssertionError("Clear search or focus restoration failed");
        }

        stable(bounds, box(c, "atelier.search"), "atelier.search");
    }

    static void opticalAlignment() {
        for (int scale = 1; scale <= 6; scale++) {
            // Odd ink spans start half a cell to the right or below the button center.
            for (var icon : List.of(Panel.Icon.SUBMIT, Panel.Icon.LEFT, Panel.Icon.RIGHT, Panel.Icon.TREE,
                    Panel.Icon.CHECK)) {
                if (Math.abs(scale + 2 * icon.offsetX(scale)) > 1) {
                    throw new AssertionError("Off-center " + icon + " at GUI " + scale);
                }
            }

            if (Panel.Icon.LEFT.offsetX(scale) + Panel.Icon.RIGHT.offsetX(scale) != -scale) {
                throw new AssertionError("Sidebar buttons do not mirror at GUI " + scale);
            }
            for (var icon : List.of(Panel.Icon.SUBMIT, Panel.Icon.PLAY, Panel.Icon.WARNING)) {
                if (Math.abs(scale + 2 * icon.offsetY(scale)) > 1) {
                    throw new AssertionError("Vertical drift of " + icon + " at GUI " + scale);
                }
            }

            if (Math.abs(scale - 2 * Panel.Icon.PLAY.offsetX(scale)) > 1) {
                throw new AssertionError("Play triangle lost its optical inset at GUI " + scale);
            }
            for (var icon : List.of(Panel.Icon.PAUSE, Panel.Icon.STOP, Panel.Icon.CLOSE)) {
                if (icon.offsetX(scale) != 0 || icon.offsetY(scale) != 0) {
                    throw new AssertionError("Unexpected movement of " + icon + " at GUI " + scale);
                }
            }
        }
    }
}
