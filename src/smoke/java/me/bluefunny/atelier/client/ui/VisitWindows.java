package me.bluefunny.atelier.client.ui;

import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;

import com.google.gson.JsonObject;
import com.mojang.blaze3d.platform.InputConstants;

import org.lwjgl.glfw.GLFW;

import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;

import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.AtelierSession;
import me.bluefunny.atelier.client.FeedbackProbe;
import me.bluefunny.atelier.server.ScratchSpace;
import me.bluefunny.atelier.test.mixin.KeyboardAccess;

/** Exercise the real shortcuts and floating windows while the player is visiting a draft. */
public final class VisitWindows {
    private static final String MANAGEMENT = "key.axiom_atelier.open";
    private static final String CHAT = "key.atelier.focus";
    private static final String CLOSE = "screen.atelier.close";
    private static final String NO_DRAFT_MATCH = "No such draft zz";
    private static final int LEFT = GLFW.GLFW_MOUSE_BUTTON_LEFT;

    private record HitPoint(double x, double y, int button) {
    }

    private InputConstants.Key originalManagementKey;
    private ScratchScreen manager;
    private AtelierScreen chat;
    private ConversationManager sessions;
    private AtelierSession conversation;
    private ScreenRectangle original;
    private boolean tipsOff;
    private boolean connectedHere;
    private int draftTip;
    private String query = "";
    private String previousMessage;
    private String message;
    private long settledAt;
    private int stage;

    public static void creationIssue(JsonObject report) {
        var issue = ScratchScreen.Issue.read(report);
        var key = "atelier.scratch.reason.storage_creation_failed";
        if (issue == null || !issue.reason().equals(Component.translatable(key))
                || issue.reason().getString().equals(key)
                || issue.reason().getString().equals(
                        Component.translatable("atelier.scratch.reason.storage_unavailable").getString())) {
            throw new AssertionError("Temporary directory failure shown as an ongoing measurement failure: " + issue);
        }
    }

    public boolean tick(Minecraft client, Consumer<String> capture) {
        require(client.player.isSpectator(), "The player left the draft during the window sequence");
        switch (stage) {
            case 0 -> {
                require(client.screen == null, "Expected gameplay before the management shortcut");
                var root = AtelierClient.session();
                var workspace = root.workspace();
                tipsOff = workspace.flag("tips.off");
                draftTip = workspace.tipStep("drafts");
                workspace.set("tips.off", false);
                workspace.tipStep("drafts", 0);
                connectedHere = !root.ready();
                if (connectedHere) {
                    root.connectApi(new FeedbackProbe());
                }
                ensureConversation(root);
                var mapping = Arrays.stream(client.options.keyMappings)
                        .filter(binding -> binding.getName().equals(MANAGEMENT)).findFirst().orElseThrow();
                originalManagementKey = KeyBindingHelper.getBoundKeyOf(mapping);
                mapping.setKey(InputConstants.Type.KEYSYM.getOrCreate(GLFW.GLFW_KEY_V));
                KeyMapping.resetMapping();
                press(client, MANAGEMENT);
            }
            case 1 -> {
                require(client.screen instanceof ScratchScreen,
                        "Management shortcut did not open the draft list");
                manager = (ScratchScreen) client.screen;
                if (!manager.exposed() || !manager.guiding() || button(manager, "atelier.jump") == null) {
                    return false;
                }
                original = manager.frameBounds();
                press(client, CHAT);
            }
            case 2 -> {
                require(client.screen == manager && manager.guiding(), "U escaped the draft guide");
                checkText();
                key(client, GLFW.GLFW_KEY_ESCAPE);
            }
            case 3 -> {
                if (!manager.exposed() || manager.guiding()) {
                    return false;
                }
                AtelierClient.session().workspace().set("tips.off", true);
                // Scratch management itself has no dropdown; exercise its shared window menu.
                manager.choices(search(), List.of(Component.translatable("gui.back")), -1, choice -> {
                    throw new AssertionError("U selected a draft menu entry");
                });
                press(client, CHAT);
            }
            case 4 -> {
                require(client.screen == manager && manager.menuOpen(), "U escaped the draft menu");
                checkText();
                key(client, GLFW.GLFW_KEY_ESCAPE);
            }
            case 5 -> {
                if (!manager.exposed()) {
                    return false;
                }
                focusSearch(client);
                query = "Worksho";
                type(client, query);
                checkText();
                press(client, CHAT);
            }
            case 6 -> {
                require(client.screen == manager && manager.getFocused() == search(),
                        "U stole focus from the draft search");
                require(search().getValue().equals(query + "u"), "The draft search did not receive the U character");
                key(client, GLFW.GLFW_KEY_BACKSPACE);
                checkText();
                require(button(manager, "atelier.jump") != null, "Filtering did not retain the Workshop visit");
                fade(client, manager);
            }
            case 7 -> {
                if (!captureWhenSettled(capture, "visit-windows-01-management-passive")) {
                    return false;
                }
            }
            case 8 -> press(client, MANAGEMENT);
            case 9 -> {
                require(client.screen == manager && manager.frameBounds().equals(original),
                        "Management shortcut did not resume the original window at its resting position");
                if (!manager.exposed()) {
                    return false;
                }
                checkText();
                if (original.left() == 4 && original.top() == 4) {
                    drag(manager, 10, 4);
                }
                drag(manager, 4, 4);
                focusSearch(client);
                key(client, GLFW.GLFW_KEY_END);
                type(client, "p");
                query += "p";
                checkText();
                chatFromManagement(client);
            }
            case 10 -> {
                require(client.screen instanceof AtelierScreen, "U did not open chat from management");
                chat = (AtelierScreen) client.screen;
                if (!chat.exposed()) {
                    return false;
                }
                stacked(client, chat);
                conversation = AtelierClient.session().conversations().active();
                previousMessage = editor().getValue();
                appendDraft(client, " visit conversation draft");
                message = previousMessage + " visit conversation draft";
                checkText();
                overlap();
                fade(client, chat);
            }
            case 11 -> press(client, MANAGEMENT);
            case 12 -> {
                stacked(client, manager);
                checkText();
                settle();
            }
            case 13 -> {
                if (!captureWhenSettled(capture, "visit-windows-02-management-front")) {
                    return false;
                }
            }
            case 14 -> {
                raise(client, chat, manager);
                checkText();
            }
            case 15 -> {
                raise(client, manager, chat);
                fade(client, manager);
                checkText();
            }
            case 16 -> {
                if (!captureWhenSettled(capture, "visit-windows-03-overlap-passive")) {
                    return false;
                }
                key(client, GLFW.GLFW_KEY_F1);
            }
            case 17 -> {
                require(client.options.hideGui && SelectionTool.hintBounds() == null, "F1 did not hide visit hints");
                press(client, MANAGEMENT);
                press(client, CHAT);
            }
            case 18 -> {
                require(client.screen == null && AtelierClient.session().workspace().suspended(manager),
                        "A hidden-window shortcut stole gameplay focus");
                checkText();
                key(client, GLFW.GLFW_KEY_F1);
            }
            case 19 -> {
                require(!client.options.hideGui && client.screen == null, "F1 restored a focused window");
                press(client, MANAGEMENT);
            }
            case 20 -> {
                stacked(client, manager);
                if (!manager.exposed()) {
                    return false;
                }
                checkText();
                focusSearch(client);
                key(client, GLFW.GLFW_KEY_END);
                type(client, " ");
                query += " ";
                checkText();
                chatFromManagement(client);
            }
            case 21 -> {
                stacked(client, chat);
                if (!chat.exposed()) {
                    return false;
                }
                checkText();
                push(client, chat, "atelier.conversation.manage");
            }
            case 22 -> {
                require(client.screen instanceof ConversationManager, "Conversation list did not open");
                sessions = (ConversationManager) client.screen;
                if (!sessions.exposed()) {
                    return false;
                }
                var row = sessionRow();
                click(client, new HitPoint(row.getX() + row.getWidth() / 2.0,
                        row.getY() + row.getHeight() / 2.0, GLFW.GLFW_MOUSE_BUTTON_RIGHT));
                require(sessions.menuOpen(), "The conversation row did not open its context menu");
                press(client, CHAT);
            }
            case 23 -> {
                require(client.screen == sessions && sessions.menuOpen(), "U escaped the conversation menu");
                key(client, GLFW.GLFW_KEY_ESCAPE);
            }
            case 24 -> {
                if (!sessions.exposed()) {
                    return false;
                }
                click(client, point(sessionRow()));
            }
            case 25 -> {
                stacked(client, chat);
                if (!chat.exposed()) {
                    return false;
                }
                require(AtelierClient.session().conversations().active() == conversation && chat.activePage() == null,
                        "Selecting the same conversation changed the chat target");
                checkText();
                appendDraft(client, " edited");
                message += " edited";
                checkText();
                close(client, chat);
                require(client.screen == manager && manager.find(AtelierScreen.class) == null,
                        "Closing chat did not uncover management on its own");
                require(conversation.draft().equals(message), "Closing chat lost the edited conversation draft");
                require(search().getValue().equals(query), "Closing chat lost the draft search");
                fade(client, manager);
            }
            case 26 -> {
                // Same window and position as in the overlapped passive capture, without the lower layer.
                if (!captureWhenSettled(capture, "visit-windows-04-management-reference")) {
                    return false;
                }
            }
            case 27 -> press(client, MANAGEMENT);
            case 28 -> {
                require(client.screen == manager, "Management was lost after closing chat");
                if (!manager.exposed()) {
                    return false;
                }
                require(search().getValue().equals(query) && button(manager, "atelier.jump") != null,
                        "Reopening management lost the search or the matching draft");
                search().setValue(NO_DRAFT_MATCH);
                settle();
            }
            case 29 -> {
                require(client.screen == manager && search().getValue().equals(NO_DRAFT_MATCH)
                        && button(manager, "atelier.jump") == null && button(manager, "atelier.next") == null
                        && button(manager, "atelier.previous") == null
                        && button(manager, "atelier.scratch.back") != null,
                        "Filtering every draft left row or paging controls or removed Return");
                if (!captureWhenSettled(capture, "visit-windows-05-empty-footer")) {
                    return false;
                }
                search().setValue(query);
            }
            case 30 -> {
                checkText();
                require(button(manager, "atelier.jump") != null, "Restoring the search did not restore the draft");
                close(client, manager);
                var root = AtelierClient.session();
                var workspace = root.workspace();
                require(client.screen == null && !workspace.hasPassive(),
                        "Closing both windows did not return to interactive gameplay");
                require(conversation.draft().equals(message),
                        "Returning to gameplay lost the edited conversation draft");
                workspace.set("tips.off", tipsOff);
                workspace.tipStep("drafts", draftTip);
                Arrays.stream(client.options.keyMappings)
                        .filter(binding -> binding.getName().equals(MANAGEMENT)).findFirst().orElseThrow()
                        .setKey(originalManagementKey);
                KeyMapping.resetMapping();
                settle();
            }
            case 31 -> {
                require(client.screen == null && !client.options.hideGui
                        && AtelierClient.session().workspace().showCards(),
                        "The visit screenshot needs gameplay with cards enabled");
                return captureWhenSettled(capture, "visit-windows-06-draft-callout");
            }
            default -> throw new AssertionError("Unexpected visit window step " + stage);
        }
        stage++;
        return false;
    }

    public boolean verifyReturn(Minecraft client) {
        if (client.screen != null || client.player.isSpectator()) {
            return false;
        }
        var root = AtelierClient.session();
        require(!ScratchSpace.isScratch(client.level.dimension()) && !root.workspace().hasPassive(),
                "Returning home left draft view or passive windows active");
        require(root.conversations().active() == conversation && conversation.draft().equals(message),
                "Returning home lost the edited draft of the selected conversation");
        conversation.draft(previousMessage);
        if (connectedHere) {
            root.disconnect();
        }
        return true;
    }

    private void ensureConversation(AtelierSession root) {
        var conversations = root.conversations();
        conversations.syncInitial();
        if (!conversations.all().contains(conversations.active())) {
            var anchors = root.anchors();
            require(anchors.add(new BlockPos(0, 150, 0)), "Cannot create the fixture selection");
            var temporary = anchors.find(anchors.lastId());
            try {
                conversations.syncInitial();
                require(conversations.all().contains(conversations.active()), "No live conversation in the list");
            } finally {
                anchors.remove(anchors.managed().indexOf(temporary));
            }
        }
    }

    private void checkText() {
        require(search().getValue().equals(query), "Switching windows lost draft search: " + search().getValue());
        if (message != null) {
            require(editor().getValue().equals(message) && conversation.draft().equals(message),
                    "Switching windows lost chat draft: " + editor().getValue());
        }
    }

    private ManagementSearch.Input search() {
        return field(manager, ManagementSearch.Input.class);
    }

    private EditBox editor() {
        return field(chat, EditBox.class);
    }

    private static <T extends EditBox> T field(Window window, Class<T> type) {
        return window.children().stream().filter(type::isInstance).map(type::cast).findFirst().orElseThrow();
    }

    private void focusSearch(Minecraft client) {
        click(client, point(search()));
        require(client.screen == manager && manager.getFocused() == search(),
                "Draft search did not accept keyboard focus");
    }

    private void chatFromManagement(Minecraft client) {
        key(client, GLFW.GLFW_KEY_TAB);
        require(!(manager.getFocused() instanceof EditBox input && input.canConsumeInput()),
                "Draft management did not yield keyboard focus");
        press(client, CHAT);
    }

    private void appendDraft(Minecraft client, String text) {
        click(client, point(editor()));
        require(client.screen == chat && chat.getFocused() == editor(), "The chat draft was not editable");
        key(client, GLFW.GLFW_KEY_END);
        type(client, text);
    }

    private Button sessionRow() {
        return sessions.children().stream().filter(Button.class::isInstance).map(Button.class::cast)
                .filter(row -> row.visible && row.active
                        && row.getMessage().equals(Component.literal(conversation.title())))
                .findFirst().orElseThrow();
    }

    private static void type(Minecraft client, String text) {
        for (int i = 0; i < text.length(); i++) {
            client.screen.charTyped(text.charAt(i), 0);
        }
    }

    private void overlap() {
        var fixed = manager.frameBounds();
        var moving = chat.frameBounds();
        int left = Math.min(chat.width - moving.width() - 4, fixed.right() - 32);
        int top = Math.min(chat.height - moving.height() - 4, fixed.top() + 24);
        drag(chat, left, top);
        var placed = chat.frameBounds();
        require(placed.left() > fixed.left() && placed.right() > fixed.right()
                && placed.top() > fixed.top() && fixed.right() - placed.left() >= 24
                && Math.min(fixed.bottom(), placed.bottom()) - placed.top() >= 24,
                "The viewport did not allow a visible partial overlap: " + fixed + " and " + placed);
    }

    private void drag(Window window, int left, int top) {
        var frame = window.frameBounds();
        int dx = left - frame.left();
        int dy = top - frame.top();
        if (dx == 0 && dy == 0) {
            return;
        }
        var start = grip(window, null);
        var end = event(start.x() + dx, start.y() + dy);
        require(window.mouseClicked(start.x(), start.y(), start.button()), "Window did not accept the title bar press");
        require(window.mouseDragged(end.x(), end.y(), end.button(), dx, dy),
                "Window did not accept the title bar drag");
        window.mouseReleased(end.x(), end.y(), end.button());
        var moved = window.frameBounds();
        require(moved.left() == left && moved.top() == top, "Title bar drag did not move " + window.getTitle());
    }

    private void raise(Minecraft client, Window next, Window front) {
        stacked(client, front);
        var point = grip(next, front.frameBounds());
        click(client, point);
        stacked(client, next);
    }

    private void stacked(Minecraft client, Window front) {
        require(client.screen == front && front.find(ScratchScreen.class) == manager
                && front.find(AtelierScreen.class) == chat && manager.present() && chat.present(),
                "Focus or original window lost while expecting " + front.getTitle());
    }

    private HitPoint grip(Window window, ScreenRectangle covering) {
        var frame = window.frameBounds();
        int y = frame.top() + window.grip() / 2;
        for (int x = frame.left() + 3; x < frame.right() - 3; x++) {
            boolean covered = covering != null && x >= covering.left() && x < covering.right()
                    && y >= covering.top() && y < covering.bottom();
            if (!covered && window.getChildAt(x, y).isEmpty()) {
                return event(x, y);
            }
        }
        throw new AssertionError("No exposed title bar on " + window.getTitle());
    }

    private void fade(Minecraft client, Window front) {
        click(client, event(0, 0));
        require(client.screen == null && AtelierClient.session().workspace().suspended(front)
                && front.present(), "Clicking outside closed the window instead of fading it");
        settle();
    }

    private void settle() {
        settledAt = System.nanoTime() + 400_000_000L;
    }

    private boolean captureWhenSettled(Consumer<String> capture, String name) {
        if (System.nanoTime() < settledAt) {
            return false;
        }
        capture.accept(name);
        return true;
    }

    private void close(Minecraft client, Window window) {
        push(client, window, CLOSE);
    }

    private void push(Minecraft client, Window window, String control) {
        var button = button(window, control);
        require(button != null, "Missing " + control + " on " + window.getTitle());
        click(client, point(button));
    }

    private static HitPoint point(AbstractWidget widget) {
        return event(widget.getX() + widget.getWidth() / 2, widget.getY() + widget.getHeight() / 2);
    }

    private static Button button(Window window, String key) {
        var label = Component.translatable(key).getContents();
        for (var child : window.children()) {
            if (child instanceof Button button && button.active && button.visible
                    && button.getMessage().getContents().equals(label)) {
                return button;
            }
        }
        return null;
    }

    private static void click(Minecraft client, HitPoint event) {
        client.screen.mouseClicked(event.x(), event.y(), event.button());
        var current = client.screen;
        if (current != null) {
            current.mouseReleased(event.x(), event.y(), event.button());
        }
    }

    private static HitPoint event(double x, double y) {
        return new HitPoint(x, y, LEFT);
    }

    private void press(Minecraft client, String name) {
        var mapping = Arrays.stream(client.options.keyMappings)
                .filter(binding -> binding.getName().equals(name)).findFirst().orElse(null);
        require(mapping != null && !mapping.isUnbound(), "Missing shortcut " + name);
        var key = KeyBindingHelper.getBoundKeyOf(mapping);
        require(key.getType() == InputConstants.Type.KEYSYM, "Expected a keyboard shortcut for " + name);
        int scancode = key.getValue();
        require(scancode == (name.equals(MANAGEMENT) ? GLFW.GLFW_KEY_V : GLFW.GLFW_KEY_U),
                "Unexpected management or chat shortcut: " + key);
        key(client, scancode);
    }

    private static void key(Minecraft client, int scancode) {
        long handle = client.getWindow().getWindow();
        ((KeyboardAccess) client.keyboardHandler).atelier$keyPress(handle, scancode, 0, GLFW.GLFW_PRESS, 0);
        if (scancode == GLFW.GLFW_KEY_U && client.screen != null) {
            client.screen.charTyped('u', 0);
        }
        ((KeyboardAccess) client.keyboardHandler).atelier$keyPress(handle, scancode, 0, GLFW.GLFW_RELEASE, 0);
    }

    private void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError("Visit windows step " + stage + ": " + message);
        }
    }
}
