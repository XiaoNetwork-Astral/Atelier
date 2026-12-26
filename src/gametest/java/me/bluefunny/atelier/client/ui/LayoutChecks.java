package me.bluefunny.atelier.client.ui;

import java.util.Arrays;
import java.util.List;

import org.lwjgl.glfw.GLFW;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.resources.language.ClientLanguage;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.locale.Language;
import net.minecraft.network.chat.Component;

import me.bluefunny.atelier.client.AtelierSession;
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

    public static void session(Minecraft c) {
        var back = box(c, "gui.back");
        var done = box(c, "gui.done");
        var name = box(c, "atelier.conversation.name");
        var model = box(c, "atelier.model");
        var effort = box(c, "atelier.effort");
        done.above(name);
        name.above(model);
        model.above(effort);
        if (back.y != done.y || done.right != name.right || name.right != model.right
                || model.right != effort.right || name.x != model.x) {
            throw new AssertionError("Session form edges " + List.of(back, done, name, model, effort));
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
        controls(c, "atelier.http.copy", "atelier.mcp.stop", "atelier.mcp.restart");
        var address = box(c, "atelier.mcp.address");
        var port = box(c, "atelier.mcp.port");
        var auth = box(c, "atelier.mcp.auth");
        var token = box(c, "atelier.mcp.token");
        var copy = box(c, "atelier.http.copy");
        var restart = box(c, "atelier.mcp.restart");
        address.above(auth);
        auth.above(token);
        if (address.y != port.y || port.x - address.right != 8 || address.x != auth.x || port.right != auth.right
                || auth.x != token.x || auth.right != token.right || copy.x != token.x || restart.right != token.right
                || copy.y - token.bottom != 10) {
            throw new AssertionError("Misaligned listener form " + List.of(address, port, auth, token, copy, restart));
        }

        for (int i = 0; i < 2; i++) {
            switchPage(c, "atelier.mcp.auth", "atelier.http.copy", "atelier.mcp.stop", "atelier.mcp.restart",
                    "atelier.mcp.address", "atelier.mcp.port", "atelier.mcp.auth");
        }
    }

    static void centeredService(Minecraft c, ConnectionScreen owner) {
        var frame = owner.frameBounds();
        var copy = box(c, "atelier.http.copy");
        var restart = box(c, "atelier.mcp.restart");
        int top = box(c, "screen.atelier.close").y - Panel.HEADER_Y;
        if (Math.abs(copy.x + restart.right - (2 * frame.left() + frame.width())) > 1
                || Math.abs(top + copy.bottom + Panel.INSET - (2 * frame.top() + frame.height())) > 1) {
            throw new AssertionError("Service dialog detached from settings on resize");
        }
    }

    public static void chatNotification(Minecraft c) {
        var chat = (AtelierScreen) c.screen;
        int top = chat.noticeTop(c.screen.width - 152, 36);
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
        if (window.noticeTop(0, c.screen.height) >= 0) {
            throw new AssertionError("Full-height notification obscured the editor");
        }

        int top = window.noticeTop(left, 36);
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
