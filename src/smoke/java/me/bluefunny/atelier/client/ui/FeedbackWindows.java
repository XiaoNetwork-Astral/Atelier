package me.bluefunny.atelier.client.ui;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Predicate;

import com.google.gson.JsonObject;
import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.blaze3d.platform.NativeImage;

import org.lwjgl.sdl.SDLKeyboard;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.minecraft.client.CloudStatus;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.CharacterEvent;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.input.MouseButtonInfo;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;

import me.bluefunny.atelier.client.Anchors;
import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.AtelierSession;

public final class FeedbackWindows {
    private static final String SELECTION_KEY = "key.atelier.details";
    private static final String DRAFT_KEY = "key.axiom_atelier.open";
    private static final MouseButtonInfo LEFT = new MouseButtonInfo(InputConstants.MOUSE_BUTTON_LEFT, 0);
    private AtelierSession session;
    private AtelierScreen chat;
    private SelectionScreen list;
    private SelectionScreen selection;
    private ScratchScreen drafts;
    private int pickerStep;
    private int pickerWait;

    public static void openValidations() {
        Minecraft.getInstance().gui.setScreen(new ScratchScreen(null));
    }

    public static boolean draftControlReady(String key) {
        var client = Minecraft.getInstance();
        if (!(client.gui.screen() instanceof ScratchScreen screen)) {
            return false;
        }
        if (screen.guiding()) {
            require(screen.keyPressed(keyEvent(InputConstants.KEY_ESCAPE)) && !screen.guiding(),
                    "Could not close the scratch guide");
            return false;
        }
        return screen.exposed() && widget(screen, Component.translatable(key)) != null;
    }

    public static boolean scratchClocksVisible(int lifetime, int queue) {
        var client = Minecraft.getInstance();
        if (!(client.gui.screen() instanceof ConnectionScreen screen) || !screen.exposed()) {
            return false;
        }
        var allocated = widget(screen, Component.translatable("atelier.scratch.lifetimeMinutes"));
        var waiting = widget(screen, Component.translatable("atelier.scratch.queueMinutes"));
        return allocated instanceof Panel.Action plotted && waiting instanceof Panel.Action queued
                && Integer.toString(lifetime).equals(plotted.visibleValue(client.font))
                && Integer.toString(queue).equals(queued.visibleValue(client.font));
    }

    public static boolean cancelQueuedValidation() {
        var client = Minecraft.getInstance();
        if (!(client.gui.screen() instanceof ScratchScreen screen)) {
            return false;
        }
        var cancel = Component.translatable("atelier.scratch.cancel_validation").getString();
        var buttons = screen.children().stream().filter(AbstractWidget.class::isInstance)
                .map(AbstractWidget.class::cast)
                .filter(b -> b.visible && b.active && b.getMessage().getString().equals(cancel))
                .toList();
        if (buttons.size() != 2) {
            return false;
        }
        var queued = buttons.stream().max(java.util.Comparator.comparingInt(AbstractWidget::getY)).orElseThrow();
        click(client, queued.getX() + queued.getWidth() / 2, queued.getY() + queued.getHeight() / 2);
        return true;
    }

    public static void confirmValidation() {
        var client = Minecraft.getInstance();
        click(client, (ScratchScreen) client.gui.screen(),
                Component.translatable("atelier.scratch.confirm_validation"));
    }

    public static void dismissIntro(AtelierSession session) {
        session.workspace().set("intro", true);
        session.workspace().set("tips.off", true);
    }

    public static Runnable prepareConversationHud(Minecraft client, AtelierSession session) {
        var hud = client.gui.hud;
        boolean hidden = hud.isHidden();
        boolean preference = session.workspace().flag("chatInF1");
        // A moving cloud edge can otherwise cross the sampled blue indicator on the empty F1 sky.
        var clouds = client.options.cloudStatus();
        var originalClouds = clouds.get();
        clouds.set(CloudStatus.OFF);
        if (hidden) {
            hud.toggle();
        }
        return () -> {
            clouds.set(originalClouds);
            if (hud.isHidden() != hidden) {
                hud.toggle();
            }
            chatInF1(session, preference);
            require(session.workspace().flag("chatInF1") == preference, "Could not restore the F1 chat preference");
        };
    }

    public static void chatInF1(AtelierSession session, boolean enabled) {
        if (session.workspace().flag("chatInF1") != enabled) {
            session.workspace().set("chatInF1", enabled);
        }
    }

    public static void through(AtelierSession session, boolean enabled) {
        session.workspace().set("throughBlocks", enabled);
    }

    public void show(Consumer<Screen> show, AtelierSession session) {
        this.session = session;
        session.workspace().tipStep("regions", 2);
        session.workspace().notices().clear();
        chat = new AtelierScreen(session, session.anchors());
        show.accept(chat);
    }

    public void overlap(Anchors anchors) {
        checkConversationPages(Minecraft.getInstance());
        list = new SelectionScreen(chat, anchors, null);
        chat.open(list);
    }

    public void hideChat() {
        chat.hideForHud();
    }

    public void checkPassiveChat(Minecraft client) {
        require(session.workspace().hudWindows(client) == chat && chat.present() && chat.activePage() == null,
                "The queued chat was not visible in the passive HUD");
    }

    public static boolean showsChatActivity(AtelierScreen chat, String key) {
        var rows = (List<?>) field(AtelierScreen.class, chat, "wrappedRows");
        int first = (int) field(AtelierScreen.class, chat, "firstVisible");
        int visible = (int) field(AtelierScreen.class, chat, "visibleMessages");
        return visible > 0 && first + visible == rows.size()
                && Component.translatable(key).getString().equals(field(AtelierScreen.class, chat, "cachedActivity"));
    }

    private static Object field(Class<?> type, Object target, String name) {
        try {
            var member = type.getDeclaredField(name);
            member.setAccessible(true);
            return member.get(target);
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError(failure);
        }
    }

    public void resumeChat() {
        chat.raise();
    }

    private void checkConversationPages(Minecraft client) {
        var book = session.conversations();
        var a = book.active();
        String aTitle = a.title();
        String draft = "First settings draft";
        String saved = "Second settings saved";
        var settings = Component.translatable("atelier.conversation.settings");
        var name = Component.translatable("atelier.conversation.name");
        var back = Component.translatable("gui.back");
        var save = Component.translatable("atelier.settings.save_short");
        require(client.gui.screen() == chat && chat.hasSessionRail(), "Expected the chat's exposed session rail");
        click(client, chat, Component.translatable("atelier.conversation.new"));
        var b = book.active();
        require(b != a && b.ready(), "The local model fixture did not open a second session");
        String bTitle = b.title();
        click(client, chat, Component.literal(aTitle));

        click(client, chat, settings);
        var first = (ConversationSettings) client.gui.screen();
        disabledConversationSave(client, first, save);
        type(client, (Panel.Field) widget(first, name), draft);
        int width = first.width;
        int height = first.height;
        first.resize(320, 180);
        checkConversationFooter(first, visibleConversationSave(first, save));
        require(widget(first, save) != null && ((Panel.Field) widget(first, name)).getValue().equals(draft),
                "Short layout lost the draft or disabled Save");
        first.resize(1024, 540);
        checkConversationFooter(first, visibleConversationSave(first, save));
        first.resize(width, height);
        int fieldY = widget(first, name).getY();

        click(client, chat, Component.literal(bTitle));
        require(client.gui.screen() == chat && book.active() == b,
                "Exposed session B did not cover session A's settings");
        click(client, chat, settings);
        var second = (ConversationSettings) client.gui.screen();
        var secondName = (Panel.Field) widget(second, name);
        require(second != first && secondName.getValue().equals(bTitle), "Session B opened session A's settings");
        disabledConversationSave(client, second, save);
        require(b.usesDefaultTitle(), "Session B did not start with its default title");
        type(client, secondName, " ");
        disabledConversationSave(client, second, save);
        type(client, secondName, saved);
        require(widget(second, save) != null, "Session B's edit did not enable Save");
        type(client, secondName, bTitle);
        disabledConversationSave(client, second, save);
        type(client, secondName, saved);
        click(client, second, save);
        require(client.gui.screen() == chat && book.active() == b && b.title().equals(saved)
                && a.title().equals(aTitle),
                "Saving session B changed session A or switched the active session");

        click(client, chat, Component.literal(aTitle));
        require(client.gui.screen() == chat && book.active() == a && chat.activePage() == null,
                "Session A's settings were not covered by chat before the drag");
        var original = chat.frameBounds();
        int maxTop = chat.height - original.height() - 4;
        int top = original.top() == maxTop ? 4 : Math.min(maxTop, original.top() + 20);
        drag(chat, top);
        click(client, chat, settings);
        require(client.gui.screen() == first, "Switching sessions replaced session A's settings");
        var reopened = (Panel.Field) widget(first, name);
        require(reopened.getValue().equals(draft) && widget(first, save) != null,
                "Session A lost its unsaved settings or could not save them");
        require(first.frameBounds().equals(chat.detailBounds(chat.width, chat.height))
                && reopened.getY() == fieldY + top - original.top(), "Reopened settings did not follow the moved chat");
        click(client, first, back);
        require(client.gui.screen() == chat && a.title().equals(aTitle), "Back saved the draft");
        drag(chat, original.top());
        click(client, chat, settings);
        var fresh = (ConversationSettings) client.gui.screen();
        var freshName = (Panel.Field) widget(fresh, name);
        require(fresh != first && freshName.getValue().equals(aTitle), "Back retained a discarded draft");
        disabledConversationSave(client, fresh, save);
        type(client, freshName, draft);
        fresh.keyPressed(keyEvent(InputConstants.KEY_ESCAPE));
        require(client.gui.screen() == chat && a.title().equals(aTitle), "Escape saved the draft or failed to close");

        var row = Component.literal(aTitle);
        manager(client, row, true);
        click(client, chat, row);
        manager(client, row, false);
        click(client, chat, row);
        var pending = manager(client, row, true);
        var search = Component.translatable("atelier.search");
        String query = "Keep pending search";
        type(client, (Panel.Field) widget(pending, search), query);
        click(client, chat, row);
        var resumed = manager(client, row, true);
        require(((Panel.Field) widget(resumed, search)).getValue().equals(query),
                "Covering and restoring the pending list cleared its search");
        click(client, resumed, back);
        require(book.active() == a && book.remove(b), "Could not remove the temporary second session");
        chat.tick();
    }

    private static AbstractWidget visibleConversationSave(Window screen, Component save) {
        return screen.children().stream().filter(AbstractWidget.class::isInstance)
                .map(AbstractWidget.class::cast)
                .filter(w -> w.visible && w.getMessage().getString().equals(save.getString()))
                .findFirst().orElseThrow(() -> new AssertionError("Missing conversation save"));
    }

    private static void checkConversationFooter(ConversationSettings screen, AbstractWidget save) {
        var frame = screen.frameBounds();
        int last = screen.children().stream().filter(AbstractWidget.class::isInstance).map(AbstractWidget.class::cast)
                .filter(w -> w.visible && w != save).mapToInt(w -> w.getY() + w.getHeight()).max().orElseThrow();
        require(save.getX() + save.getWidth() == frame.right() - Panel.INSET
                && save.getY() + save.getHeight() == frame.bottom() - Panel.GAP && save.getY() >= last,
                "Conversation save is not below the form in the bottom right");
    }

    private static void disabledConversationSave(Minecraft client, ConversationSettings screen, Component label) {
        var save = visibleConversationSave(screen, label);
        checkConversationFooter(screen, save);
        require(!save.active, "Save accepted a clean conversation draft");
        var event = new MouseButtonEvent(save.getX() + save.getWidth() / 2, save.getY() + save.getHeight() / 2, LEFT);
        screen.mouseClicked(event, false);
        require(client.gui.screen() == screen, "Clicking disabled Save closed the form");
        screen.mouseReleased(event);
    }

    private ConversationManager manager(Minecraft client, Component ordinary, boolean pending) {
        var label = Component.translatable(pending ? "atelier.conversation.pending" : "atelier.conversation.manage");
        var screen = client.gui.screen();
        require(screen == chat, "The conversation row did not cover the manager");
        click(client, chat, label);
        screen = client.gui.screen();
        require(screen instanceof ConversationManager && screen.getTitle().getString().equals(label.getString()),
                "Reopened the manager in the wrong mode: " + label.getString());
        var page = (ConversationManager) screen;
        require((widget(page, ordinary) == null) == pending, "Reopened the wrong conversation list");
        return page;
    }

    private static void drag(Window window, int top) {
        var frame = window.frameBounds();
        int y = frame.top() + 12;
        int dy = top - frame.top();
        for (int x = frame.left() + 6; x < frame.right() - 6; x += 8) {
            if (window.getChildAt(x, y).isPresent()) {
                continue;
            }

            var start = new MouseButtonEvent(x, y, LEFT);
            var end = new MouseButtonEvent(x, y + dy, LEFT);
            require(window.mouseClicked(start, false) && window.mouseDragged(end, 0, dy)
                    && window.mouseReleased(end), "Header did not accept the drag");
            require(dy != 0 && window.frameBounds().top() == top, "Drag did not move the chat to " + top);
            return;
        }
        throw new AssertionError("No exposed chat header to drag");
    }

    private static AbstractWidget widget(Window window, Component label) {
        String text = label.getString();
        return window.children().stream().filter(AbstractWidget.class::isInstance).map(AbstractWidget.class::cast)
                .filter(w -> w.visible && w.active && w.getMessage().getString().equals(text))
                .findFirst().orElse(null);
    }

    private static void click(Minecraft client, Window window, Component label) {
        var target = widget(window, label);
        require(target != null, "Missing active control " + label.getString());
        click(client, target.getX() + target.getWidth() / 2, target.getY() + target.getHeight() / 2);
    }

    private static void click(Minecraft client, int x, int y) {
        var event = new MouseButtonEvent(x, y, LEFT);
        require(client.gui.screen().mouseClicked(event, false), "Click was ignored at " + x + ", " + y);
        if (client.gui.screen() != null) {
            client.gui.screen().mouseReleased(event);
        }
    }

    private static void type(Minecraft client, Panel.Field field, String value) {
        require(field != null, "Missing text field");
        click(client, field.getX() + field.getWidth() / 2, field.getY() + field.getHeight() / 2);
        var screen = client.gui.screen();
        require(screen.getFocused() == field, "The text field did not take focus");
        screen.keyPressed(keyEvent(InputConstants.KEY_END));
        for (int i = field.getValue().length(); i > 0; i--) {
            screen.keyPressed(keyEvent(InputConstants.KEY_BACKSPACE));
        }
        for (char ch : value.toCharArray()) {
            screen.charTyped(new CharacterEvent(ch));
        }
        require(field.getValue().equals(value), "Typing did not reach the focused field");
    }

    public boolean checkPlayerPicker(Minecraft client, String player) {
        var playerLabel = Component.literal(player);
        var players = Component.translatable("atelier.management.players");
        var screen = client.gui.screen();
        if (++pickerWait >= 240) {
            throw new AssertionError("Player picker stalled at " + pickerStep + " on "
                    + (screen == null ? "gameplay" : screen.getClass().getSimpleName())
                    + ", spectator=" + client.player.isSpectator());
        }
        if (screen instanceof Window page && page.guiding()) {
            require(page.keyPressed(keyEvent(InputConstants.KEY_ESCAPE)) && !page.guiding()
                    && client.gui.screen() == page, "Esc did not return from the guide to its management page");
            return false;
        }
        switch (pickerStep) {
            case 0 -> {
                require(client.player.isSpectator() && screen == null,
                        "Player picker check requires gameplay while visiting a draft");
                press(client, SELECTION_KEY);
            }
            case 1 -> {
                if (!(screen instanceof SelectionScreen page) || !page.exposed() || widget(page, players) == null) {
                    return false;
                }
                selection = page;
                openPlayerPicker(client, selection, players);
            }
            case 2 -> {
                if (!hasPlayer(screen, playerLabel)) {
                    return false;
                }
                var picker = (ManagedPlayers) screen;
                click(client, 0, 0);
                require(client.gui.screen() == null && AtelierClient.session().workspace().suspended(picker)
                        && picker.present(), "The selection player picker was not retained while passive");
                var mapping = KeyMapping.get(DRAFT_KEY);
                var original = InputConstants.getKey(mapping.saveString());
                mapping.setKey(InputConstants.Type.KEYBOARD.getOrCreate(InputConstants.KEY_V));
                KeyMapping.resetMapping();
                try {
                    press(client, DRAFT_KEY);
                } finally {
                    mapping.setKey(original);
                    KeyMapping.resetMapping();
                }
            }
            case 3 -> {
                if (!(screen instanceof ScratchScreen page) || !page.exposed() || widget(page, players) == null) {
                    return false;
                }
                drafts = page;
                openPlayerPicker(client, drafts, players);
            }
            case 4 -> {
                if (!hasPlayer(screen, playerLabel)) {
                    return false;
                }
                click(client, (ManagedPlayers) screen, playerLabel);
                require(client.gui.screen() == drafts && drafts.owner() != null && drafts.owner().name().equals(player)
                        && selection.owner() == null, "The draft player picker changed the selection owner");
                click(client, drafts, Component.translatable("atelier.management.my_drafts"));
                click(client, 0, 0);
                require(client.gui.screen() == null, "Draft management did not yield gameplay");
                press(client, SELECTION_KEY);
            }
            case 5 -> {
                if (screen != selection || !selection.exposed() || widget(selection, players) == null) {
                    return false;
                }
                openPlayerPicker(client, selection, players);
            }
            case 6 -> {
                if (!hasPlayer(screen, playerLabel)) {
                    return false;
                }
                click(client, (ManagedPlayers) screen, playerLabel);
                require(client.gui.screen() == selection && selection.owner() != null
                        && selection.owner().name().equals(player) && drafts.owner() == null,
                        "The selection player picker changed the draft owner");
                click(client, selection, Component.translatable("atelier.management.my_selections"));
                drafts.dismiss(false);
                click(client, selection, Component.translatable("screen.atelier.close"));
                require(client.gui.screen() == null, "Player picker check left a window focused");
                pickerStep++;
                return true;
            }
            default -> {
                return true;
            }
        }
        pickerStep++;
        pickerWait = 0;
        return false;
    }

    private static void openPlayerPicker(Minecraft client, ManagementPage page, Component players) {
        click(client, page, players);
        require(client.gui.screen() instanceof ManagedPlayers picker && picker.windowTarget() == page,
                "Player picker did not open for " + page.getClass().getSimpleName());
    }

    private static boolean hasPlayer(Screen screen, Component player) {
        return screen instanceof ManagedPlayers picker && picker.exposed() && widget(picker, player) != null;
    }

    private static void press(Minecraft client, String name) {
        var mapping = KeyMapping.get(name);
        var key = InputConstants.getKey(mapping.saveString());
        require(key.getType() == InputConstants.Type.KEYBOARD, "Expected a keyboard shortcut for " + name);
        var event = keyEvent(key.getValue());
        long handle = client.getWindow().handle();
        client.keyboardHandler.keyPress(handle, InputConstants.PRESS, event);
        client.keyboardHandler.keyPress(handle, InputConstants.RELEASE, event);
    }

    private static KeyEvent keyEvent(int scan) {
        return new KeyEvent(scan, SDLKeyboard.SDL_GetKeyFromScancode(scan, (short) 0, true), 0);
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    public void hide() {
        list.hideForHud();
    }

    /** Run after normal world and GUI rendering. The capture callback reads the completed framebuffer. */
    private static Runnable frame;

    public static Predicate<Minecraft> visual(Consumer<String> capture) {
        dismissIntro(AtelierClient.session());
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
                    require(c.gui.screen() == null && workspace.notices().hudBounds(width) == null,
                            "Progress check needs a clear HUD");
                    savedTips = workspace.flag("tips.off");
                    workspace.set("tips.off", true);
                    update(INITIAL, now);
                }
                case 1 -> {
                    shot(c, capture, "world", INITIAL);
                    c.gui.setScreen(settings = new ConnectionScreen(null, AtelierClient.session()));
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
                    require(c.gui.screen() == null, "Settings did not close from the covered control");
                }
                case 7 -> {
                    shot(c, capture, "closed", LATEST);
                    toggleHud(c);
                }
                case 8 -> {
                    require(c.gui.hud.isHidden(), "F1 did not hide the HUD");
                    shot(c, capture, "f1", 0);
                    toggleHud(c);
                }
                case 9 -> {
                    require(!c.gui.hud.isHidden(), "F1 did not restore the HUD");
                    shot(c, capture, "restored", LATEST);
                }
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

        private static void toggleHud(Minecraft c) {
            var key = keyEvent(InputConstants.KEY_F1);
            long handle = c.getWindow().handle();
            c.keyboardHandler.keyPress(handle, InputConstants.PRESS, key);
            c.keyboardHandler.keyPress(handle, InputConstants.RELEASE, key);
        }

        private void shot(Minecraft c, Consumer<String> capture, String step, int count) {
            String name = "hud-progress-" + step;
            int w = c.getWindow().getGuiScaledWidth();
            int h = c.getWindow().getGuiScaledHeight();
            int left = w - 199;
            var area = workspace.notices().hudBounds(w);
            require(c.gui.hud.isHidden() ? area == null : new ScreenRectangle(left, 7, 192, 32).equals(area),
                    name + " reserved the wrong HUD area: " + area);
            int track = left + 14 + c.font.width(TOTAL + " / " + TOTAL);
            int end = w - 14;
            capture.accept(name);
            var result = new CompletableFuture<Void>();
            pixels = result;
            Screenshot.takeScreenshot(c.gameRenderer.mainRenderTarget(), image -> {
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
        private Anchors footerAnchors;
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
                    footerAnchors = new Anchors();
                    require(footerAnchors.add(new BlockPos(1, 80, 1)),
                            "Could not prepare the selection footer fixture");
                    floating = new SelectionScreen(null, footerAnchors, null);
                    screen(c, floating);
                    settle();
                }
                case 29 -> {
                    if (!settled())
                        return false;
                    require(widget(floating, Component.translatable("atelier.jump")) != null,
                            "The selection footer fixture needs a populated list");
                    footerAnchors.remove(0);
                    settle();
                }
                case 30 -> {
                    if (!settled())
                        return false;
                    require(widget(floating, Component.translatable("atelier.jump")) == null
                            && widget(floating, Component.translatable("atelier.previous")) == null
                            && widget(floating, Component.translatable("atelier.next")) == null,
                            "Removing the last selection left row or paging controls");
                    shot(c, capture, "selection-empty-footer");
                    require(footerAnchors.add(new BlockPos(1, 80, 1)), "Could not repopulate the selection list");
                    settle();
                }
                case 31 -> {
                    if (!settled())
                        return false;
                    require(widget(floating, Component.translatable("atelier.jump")) != null,
                            "Adding a selection did not repopulate the open list");
                    floating.dismiss(false);
                    require(screen(c) == null && !workspace.hasPassive(), "The selection check left a window open");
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
            int dx = left - frame.left();
            int dy = top - frame.top();
            if (dx == 0 && dy == 0) {
                return;
            }
            int y = frame.top() + 12;
            for (int x = frame.left() + 6; x < frame.right() - 6; x++) {
                if (window.getChildAt(x, y).isEmpty()) {
                    var to = event(x + dx, y + dy);
                    require(window.mouseClicked(event(x, y), false) && window.mouseDragged(to, dx, dy)
                            && window.mouseReleased(to), "Window did not accept the title bar drag");
                    var moved = window.frameBounds();
                    require(moved.left() == left && moved.top() == top, "Title bar drag did not place " + moved);
                    return;
                }
            }
            throw new AssertionError("No exposed header to drag");
        }

        private static void partialOverlap(Window front, Window back) {
            var upper = front.frameBounds();
            var lower = back.frameBounds();
            var overlap = upper.intersection(lower);
            require(overlap != null && !overlap.equals(upper) && !overlap.equals(lower),
                    "Expected partially overlapping frames: " + upper + " / " + lower);
        }

        private static Screen screen(Minecraft c) {
            return c.gui.screen();
        }

        private static void screen(Minecraft c, Screen next) {
            c.gui.setScreen(next);
        }

        private static boolean hidden(Minecraft c) {
            return c.gui.hud.isHidden();
        }

        private static MouseButtonEvent event(double x, double y) {
            return new MouseButtonEvent(x, y, new MouseButtonInfo(InputConstants.MOUSE_BUTTON_LEFT, 0));
        }

        private static void click(Window front, double x, double y) {
            var event = event(x, y);
            front.mouseClicked(event, false);
            front.mouseReleased(event);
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
            protected void paint(GuiGraphicsExtractor g, int mx, int my, float delta) {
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

    // Compare every retained pixel with an independent mask, including partial and stacked overlaps.
    private static void checkClips(ScreenRectangle area, List<Window> upper) {
        List<ScreenRectangle> clips = null;
        var frames = new ArrayList<ScreenRectangle>();
        for (var window : upper) {
            var frame = window.frameBounds();
            clips = Window.cutLayer(area, clips, frame, Panel.Shape.WINDOW);
            frames.add(frame);
            frames.add(new ScreenRectangle(frame.left(), frame.top() + Panel.SHADOW_OFFSET,
                    frame.width(), frame.height()));
        }
        if (clips == null) {
            throw new AssertionError("Missing overlap in test layout");
        }

        var visible = new boolean[area.height()][area.width()];
        for (var clip : clips) {
            int top = clip.top() - area.top();
            int left = clip.left() - area.left();
            for (int y = top; y < top + clip.height(); y++) {
                for (int x = left; x < left + clip.width(); x++) {
                    if (visible[y][x]) {
                        throw new AssertionError("Overlapping fade clips at " + x + ", " + y);
                    }
                    visible[y][x] = true;
                }
            }
        }

        int[] corners = {7, 5, 3, 2, 2, 1, 1};
        for (int y = 0; y < area.height(); y++) {
            for (int x = 0; x < area.width(); x++) {
                boolean covered = false;
                for (var frame : frames) {
                    int row = y + area.top() - frame.top();
                    int column = x + area.left() - frame.left();
                    int edge = Math.min(row, frame.height() - 1 - row);
                    if (edge >= 0) {
                        int inset = edge < corners.length ? corners[edge] : 0;
                        if (column >= inset && column < frame.width() - inset) {
                            covered = true;
                            break;
                        }
                    }
                }
                if (covered == visible[y][x]) {
                    throw new AssertionError("Wrong fade mask at " + x + ", " + y);
                }
            }
        }
    }

    public void check(int id) {
        checkClips(list.frameBounds(), List.of(list));
        var frame = list.frameBounds();
        checkClips(new ScreenRectangle(frame.left() - 2, frame.top() - 2, 10, 10), List.of(list));
        checkClips(new ScreenRectangle(frame.left() - 2, frame.bottom(), frame.width() + 4,
                Panel.SHADOW_OFFSET + 1), List.of(list));
        checkClips(new ScreenRectangle(0, 0, chat.width, chat.height), List.of(chat, list));
        try {
            var entries = SelectionScreen.class.getDeclaredField("entries");
            entries.setAccessible(true);
            var roots = (List<?>) entries.get(list);
            if (roots.stream().noneMatch(a -> a instanceof Anchors.Anchor anchor && anchor.id() == id)) {
                throw new AssertionError("Selection list did not refresh while passive");
            }
        } catch (ReflectiveOperationException ex) {
            throw new AssertionError(ex);
        }
    }
}
