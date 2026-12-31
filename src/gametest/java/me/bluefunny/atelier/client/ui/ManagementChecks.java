package me.bluefunny.atelier.client.ui;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.blaze3d.platform.InputConstants;

import org.lwjgl.glfw.GLFW;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestServerContext;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import me.bluefunny.atelier.client.Anchors;
import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.AtelierSession;
import me.bluefunny.atelier.client.ConversationTest;
import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.server.ScratchSpace;

public final class ManagementChecks {
    private static final String TEMPORARY = "atelier.region.temporary";
    private static final String PERSISTENT = "atelier.region.persistent";
    private static final String PLOTS = "atelier.scratch.perPlayer";
    private static final String QUEUE_MINUTES = "queueMinutes";
    private static final String DONE = "gui.done";

    private ManagementChecks() {
    }

    public static final class Visit implements AutoCloseable {
        private static final int CHAT_GRIP_X = 14;
        private static final int CHAT_GRIP_Y = 3;

        private final ClientGameTestContext context;
        private final TestServerContext server;
        private final KeyMapping open;
        private final KeyMapping focus;
        private final KeyMapping manage;
        private final InputConstants.Key originalOpen;
        private final int scale;
        private final GuidePreferences guidePreferences;
        private ScratchScreen drafts;
        private AtelierScreen chat;
        private AtelierSession conversation;
        private String query = "";
        private String message = "";
        private String originalMessage;

        public Visit(ClientGameTestContext context, TestServerContext server) {
            this.context = context;
            this.server = server;
            open = ConnectionScreenTest.binding(context, "key.axiom_atelier.open");
            focus = ConnectionScreenTest.binding(context, "key.atelier.focus");
            manage = ConnectionScreenTest.binding(context, "key.atelier.manage");
            originalOpen = context.computeOnClient(c -> InputConstants.getKey(open.saveString()));
            scale = context.computeOnClient(c -> c.options.guiScale().get());
            guidePreferences = context.computeOnClient(c -> new GuidePreferences(true));
            context.runOnClient(c -> {
                open.setKey(InputConstants.Type.KEYSYM.getOrCreate(GLFW.GLFW_KEY_V));
                KeyMapping.resetMapping();
            });
            resize(1);
        }

        @Override
        public void close() {
            context.runOnClient(c -> {
                guidePreferences.restore();
                open.setKey(originalOpen);
                KeyMapping.resetMapping();
            });
            resize(scale);
        }

        private void resize(int size) {
            context.runOnClient(c -> {
                c.options.guiScale().set(size);
                c.resizeDisplay();
            });
        }

        public void openDrafts() {
            context.getInput().pressKey(open);
            var next = current(ScratchScreen.class);
            require(drafts == null || drafts == next, "Reopening from the visit duplicated the draft manager");
            drafts = next;
            context.waitFor(c -> drafts.exposed() && button(drafts, "atelier.scratch.back") != null, 60);
            checkText();
        }

        public void blur() {
            var front = context.computeOnClient(c -> (Window) c.screen);
            click(1, 1);
            context.waitFor(c -> gameInput(c) && AtelierClient.session().workspace().suspended(front), 40);
            checkText();
        }

        public void hiddenShortcuts() {
            context.getInput().pressKey(GLFW.GLFW_KEY_F1);
            context.waitFor(c -> c.options.hideGui, 40);
            for (var binding : List.of(open, focus, manage)) {
                context.getInput().pressKey(binding);
            }
            context.waitTicks(6);
            checkHiddenVisit();
            context.getInput().pressKey(GLFW.GLFW_KEY_F1);
            context.waitFor(c -> !c.options.hideGui, 40);
            context.waitTicks(6);
            checkHiddenVisit();
        }

        private void checkHiddenVisit() {
            context.runOnClient(c -> {
                require(gameInput(c) && c.level != null && ScratchSpace.isScratch(c.level.dimension()),
                        "A hidden visit shortcut ran or stole the mouse");
                require(!c.options.hideGui || SelectionTool.hintBounds() == null, "F1 hints");
            });
        }

        public void openChat() {
            context.getInput().pressKey(focus);
            var next = current(AtelierScreen.class);
            require(chat == null || chat == next, "Refocusing duplicated the chat");
            chat = next;
            context.waitFor(c -> chat.exposed(), 40);
            context.runOnClient(c -> require(chat.find(ScratchScreen.class) == drafts,
                    "Focusing chat lost the draft manager"));
            checkText();
        }

        public void activeFocus(String name) {
            context.waitFor(c -> drafts.guiding(), 80);
            context.getInput().pressKey(focus);
            context.waitTick();
            context.runOnClient(c -> require(c.screen == drafts && drafts.guiding() && search().getValue().isEmpty(),
                    "U escaped the draft guide"));
            context.getInput().pressKey(GLFW.GLFW_KEY_ESCAPE);
            context.waitFor(c -> !drafts.guiding(), 40);
            context.runOnClient(c -> {
                AtelierClient.session().workspace().set("tips.off", true);
                // Scratch management itself has no dropdown; exercise its shared window menu.
                drafts.choices(search(), List.of(Component.translatable("gui.back")), -1, choice -> {
                    throw new AssertionError("U selected a draft menu entry");
                });
            });
            context.getInput().pressKey(focus);
            context.waitTick();
            context.runOnClient(c -> require(c.screen == drafts && drafts.menuOpen() && search().getValue().isEmpty(),
                    "U escaped the draft menu"));
            context.getInput().pressKey(GLFW.GLFW_KEY_ESCAPE);
            context.waitFor(c -> drafts.exposed() && row(drafts, name) != null, 80);

            focusFromDrafts();
            click(chat, "screen.atelier.close");
            context.waitFor(c -> c.screen == drafts && drafts.find(AtelierScreen.class) == null
                    && AtelierClient.session().workspace().exit() == null, 60);
            chat = null;

            replaceSearch(name);
            focusFromDrafts();
            conversation = context.computeOnClient(c -> AtelierClient.session().conversations().active());
            originalMessage = context.computeOnClient(c -> editor().getValue());
            click(this::editor);
            context.runOnClient(c -> require(chat.getFocused() == editor(), "The chat draft was not focused"));
            replaceFocusedText("visit conversation draft");
            message = "visit conversation draft";
            checkText();
            blur();
            openDrafts();
        }

        public void checkEmptyFooter(String name) {
            var populated = context.computeOnClient(c -> drafts.frameBounds());
            String retained = query;
            replaceSearch("No such draft zz");
            context.runOnClient(c -> require(button(drafts, "atelier.jump") == null
                    && button(drafts, "atelier.next") == null && button(drafts, "atelier.previous") == null
                    && button(drafts, "atelier.scratch.back") != null && drafts.frameBounds().equals(populated),
                    "Filtering every draft changed the window or left row and paging controls"));
            context.getInput().setCursorPos(0, 0);
            context.waitTicks(8);
            context.takeScreenshot("atelier-scratch-empty-footer");
            replaceSearch(retained);
            context.waitFor(c -> row(drafts, name) != null, 80);
        }

        public void overlap() {
            var drag = context.computeOnClient(c -> {
                var front = chat.frameBounds();
                var back = drafts.frameBounds();
                int x = front.left() + CHAT_GRIP_X;
                int y = front.top() + CHAT_GRIP_Y;
                require(chat.getChildAt(x, y).isEmpty(), "Chat drag handle is covered");
                int left = Math.max(4, back.left() + 64 - front.width());
                int top = Math.max(4, back.top() - 56);
                return new int[]{x, y, left + CHAT_GRIP_X, top + CHAT_GRIP_Y};
            });
            cursor(drag[0], drag[1]);
            context.getInput().holdMouse(GLFW.GLFW_MOUSE_BUTTON_LEFT);
            try {
                cursor(drag[2], drag[3]);
                context.waitTick();
            } finally {
                context.getInput().releaseMouse(GLFW.GLFW_MOUSE_BUTTON_LEFT);
            }
            context.waitTick();
            context.runOnClient(c -> {
                var front = chat.frameBounds();
                var back = drafts.frameBounds();
                require(front.left() == drag[2] - CHAT_GRIP_X && front.top() == drag[3] - CHAT_GRIP_Y
                        && front.overlaps(back) && front.left() < back.left() && front.right() < back.right()
                        && front.top() < back.top(),
                        "Drag to " + drag[2] + "," + drag[3] + " left windows at " + front + " / " + back);
            });
        }

        public void useDrafts(String name) {
            checkText();
            context.waitFor(c -> row(drafts, name) != null, 80);
            click(this::search);
            context.runOnClient(c -> require(c.screen == drafts && drafts.getFocused() == search(),
                    "Clicking the draft search did not focus its retained window"));
            context.getInput().pressKey(GLFW.GLFW_KEY_END);
            context.getInput().typeChars(" ");
            query += " ";
            checkText();
            context.runOnClient(c -> require(row(drafts, name) != null, "Editing the draft search broke filtering"));
            context.getInput().pressKey(focus);
            context.waitTick();
            context.runOnClient(c -> require(c.screen == drafts && drafts.getFocused() == search(),
                    "Chat shortcut captured input while editing the draft search"));
            replaceFocusedText(query);
            checkText();
        }

        public void useChat() {
            focusFromDrafts();
            click(chat, "screen.atelier.connections");
            var settings = current(ConnectionScreen.class);
            context.runOnClient(c -> require(settings.find(AtelierScreen.class) == chat
                    && settings.find(ScratchScreen.class) == drafts,
                    "Opening settings after refocusing chat lost a window"));
            context.getInput().pressKey(GLFW.GLFW_KEY_ESCAPE);
            context.waitFor(c -> c.screen == chat, 60);

            click(chat, "atelier.conversation.manage");
            var page = current(ConversationManager.class);
            blur();
            openDrafts();
            context.runOnClient(c -> require(drafts.activePage() == page,
                    "Refocusing the draft manager lost the embedded conversation list"));
            click(page, "gui.back");
            context.waitFor(c -> c.screen == drafts && drafts.activePage() == null, 60);
            context.runOnClient(c -> require(drafts.find(AtelierScreen.class) == chat,
                    "Closing the embedded list lost the chat"));
            checkText();

            focusFromDrafts();
            click(chat, "atelier.conversation.manage");
            var sessions = current(ConversationManager.class);
            var target = context.computeOnClient(c -> conversation.title());
            context.waitFor(c -> sessions.exposed() && active(sessionButton(sessions, target)), 60);
            var point = context.computeOnClient(c -> {
                var row = sessionButton(sessions, target);
                return new int[]{row.getX() + row.getWidth() / 2, row.getY() + row.getHeight() / 2};
            });
            cursor(point[0], point[1]);
            context.getInput().pressMouse(GLFW.GLFW_MOUSE_BUTTON_RIGHT);
            context.waitFor(c -> sessions.menuOpen(), 40);
            context.getInput().pressKey(focus);
            context.waitTick();
            context.runOnClient(c -> require(c.screen == sessions && sessions.menuOpen(),
                    "U escaped the conversation menu"));
            context.getInput().pressKey(GLFW.GLFW_KEY_ESCAPE);
            context.waitFor(c -> sessions.exposed(), 60);
            click(() -> sessionButton(sessions, target));
            context.waitFor(c -> c.screen == chat && chat.activePage() == null, 60);
            context.runOnClient(c -> require(AtelierClient.session().conversations().active() == conversation,
                    "Selecting the same conversation changed the chat target"));
            checkText();
            click(this::editor);
            context.runOnClient(c -> require(chat.getFocused() == editor(), "The chat draft was not editable"));
            context.getInput().pressKey(GLFW.GLFW_KEY_END);
            context.getInput().typeChars(" edited");
            message += " edited";
            checkText();
        }

        private void focusFromDrafts() {
            if (context.computeOnClient(c -> drafts.getFocused() instanceof EditBox field && field.canConsumeInput())) {
                context.getInput().pressKey(GLFW.GLFW_KEY_TAB);
            }
            context.runOnClient(c -> require(c.screen == drafts
                    && !(drafts.getFocused() instanceof EditBox field && field.canConsumeInput()),
                    "Draft management did not yield keyboard focus"));
            openChat();
        }

        private ManagementSearch.Input search() {
            return field(drafts, ManagementSearch.Input.class);
        }

        private EditBox editor() {
            return field(chat, EditBox.class);
        }

        private static <T extends EditBox> T field(Window window, Class<T> type) {
            return window.children().stream().filter(type::isInstance).map(type::cast).findFirst().orElseThrow();
        }

        private void replaceSearch(String next) {
            click(this::search);
            context.runOnClient(c -> require(drafts.getFocused() == search(), "Draft search was not focused"));
            replaceFocusedText(next);
            query = next;
            checkText();
        }

        private void replaceFocusedText(String value) {
            context.getInput().holdControl();
            try {
                context.getInput().pressKey(GLFW.GLFW_KEY_A);
            } finally {
                context.getInput().releaseControl();
            }
            if (value.isEmpty()) {
                context.getInput().pressKey(GLFW.GLFW_KEY_BACKSPACE);
            } else {
                context.getInput().typeChars(value);
            }
        }

        private void checkText() {
            context.runOnClient(c -> {
                require(query.equals(search().getValue()),
                        "Switching windows lost draft search: " + search().getValue());
                if (originalMessage != null) {
                    checkDraft();
                }
            });
        }

        private void checkDraft() {
            require(message.equals(editor().getValue()) && message.equals(conversation.draft()),
                    "Switching windows lost chat draft: " + editor().getValue());
        }

        public void checkRemoval(String first, String other, Runnable freezeOther, Runnable resumeOther) {
            String retained = query;
            replaceSearch("");
            String remove = "atelier.scratch.destroy";
            String confirm = "atelier.scratch.confirm";
            context.waitFor(c -> row(drafts, first) != null && row(drafts, other) != null, 80);
            click(() -> rowAction(first, remove));
            click(() -> rowAction(other, remove));
            context.runOnClient(c -> require(rowAction(first, remove) != null && rowAction(other, confirm) != null,
                    "One draft's confirmation armed a destructive action on another draft"));
            click(() -> rowAction(first, remove));

            freezeOther.run();
            context.waitFor(c -> rowAction(other, "atelier.scratch.resume") != null, 100);
            context.waitTicks(7);
            click(() -> rowAction(first, confirm));
            context.waitFor(c -> row(drafts, first) == null && row(drafts, other) != null, 80);

            click(() -> rowAction(other, remove));
            context.runOnClient(c -> require(rowAction(other, confirm) != null, "Second draft did not arm"));
            resumeOther.run();
            context.waitFor(c -> rowAction(other, "atelier.scratch.freeze") != null, 100);
            context.runOnClient(c -> require(rowAction(other, remove) != null,
                    "A confirmation survived a change to the armed draft"));
            context.getInput().holdShift();
            try {
                click(() -> rowAction(other, remove));
            } finally {
                context.getInput().releaseShift();
            }
            context.waitFor(c -> row(drafts, other) == null, 80);
            replaceSearch(retained);
        }

        public void jump(String name) {
            context.waitFor(c -> c.screen == drafts && active(row(drafts, name)), 80);
            click(() -> row(drafts, name));
        }

        public void back(String raceName) {
            String retained = query;
            replaceSearch(raceName);
            String destroy = "atelier.scratch.destroy";
            context.waitFor(c -> active(rowAction(raceName, destroy)), 100);

            var oldList = new AtomicLong();
            var newList = new AtomicLong();
            var delayedOld = new AtomicReference<Runnable>();
            var delayedNew = new AtomicReference<Runnable>();
            var delayedBack = new AtomicReference<Runnable>();
            var untapClient = tapReplies(context, (packet, forward) -> {
                if (AtelierPackets.WORKING.equals(packet.json())) {
                    return false;
                }
                if (packet.id() == oldList.get()) {
                    delayedOld.set(forward);
                    return true;
                }
                if (packet.id() == newList.get()) {
                    delayedNew.set(forward);
                    return true;
                }
                return false;
            });
            Runnable untapServer = null;
            try {
                untapServer = tapRequests(server, (packet, handler, forward) -> {
                    String op = operation(packet);
                    if (op.equals("list")) {
                        (delayedBack.get() == null ? oldList : newList).compareAndSet(0, packet.id());
                    } else if (op.equals("back")) {
                        delayedBack.set(forward);
                        return true;
                    }
                    return false;
                });
                context.waitFor(c -> delayedOld.get() != null, 100);
                click(drafts, "atelier.scratch.back");
                context.waitFor(c -> gameInput(c) && delayedBack.get() != null, 60);
                openDrafts();
                context.runOnClient(c -> require(c.player.isSpectator() && active(rowAction(raceName, destroy)),
                        "The visit no longer accepts actions while the return request is in flight"));
                context.getInput().holdShift();
                try {
                    click(() -> rowAction(raceName, destroy));
                } finally {
                    context.getInput().releaseShift();
                }
                context.runOnClient(c -> {
                    require(!active(rowAction(raceName, destroy)) && row(drafts, raceName) != null,
                            "Shift did not queue the new destroy while waiting for its list");
                    delayedOld.getAndSet(null).run();
                });
                context.waitFor(c -> delayedNew.get() != null, 100);
                context.runOnClient(c -> {
                    require(!active(rowAction(raceName, destroy)) && row(drafts, raceName) != null,
                            "The old list reply consumed the new Shift confirmation");
                    delayedNew.getAndSet(null).run();
                });
                context.waitFor(c -> row(drafts, raceName) == null, 100);

                replaceSearch(retained);
                context.waitFor(c -> drafts.children().stream().anyMatch(child -> child instanceof Button item
                        && item.active && item.getMessage().getString().startsWith(retained.strip() + " ")), 80);
                blur();
            } finally {
                context.runOnClient(c -> {
                    untapClient.run();
                    forwardHeld(delayedOld);
                    forwardHeld(delayedNew);
                });
                if (untapServer != null) {
                    var restore = untapServer;
                    server.runOnServer(s -> {
                        restore.run();
                        forwardHeld(delayedBack);
                    });
                }
            }
        }

        public void verifyReturn() {
            context.waitFor(Visit::gameInput, 60);
            context.getInput().pressKey(focus);
            context.waitFor(c -> c.screen == drafts && button(drafts, "atelier.scratch.back") == null, 80);
            checkText();
            click(drafts, "screen.atelier.close");
            context.waitFor(c -> c.screen == chat && chat.find(ScratchScreen.class) == null
                    && AtelierClient.session().workspace().exit() == null, 60);
            context.runOnClient(c -> checkDraft());
            click(this::editor);
            replaceFocusedText(originalMessage);
            context.runOnClient(c -> require(originalMessage.equals(editor().getValue()),
                    "Chat draft stopped accepting input"));
            click(chat, "screen.atelier.close");
            context.waitFor(c -> gameInput(c) && !AtelierClient.session().workspace().hasPassive()
                    && AtelierClient.session().workspace().exit() == null, 60);
        }

        private static boolean gameInput(Minecraft client) {
            return client.screen == null && (!client.isWindowActive() || client.mouseHandler.isMouseGrabbed());
        }

        private <T extends Window> T current(Class<T> type) {
            context.waitForScreen(type);
            return context.computeOnClient(c -> type.cast(c.screen));
        }

        private static Button row(Screen window, String name) {
            return window.children().stream().filter(Button.class::isInstance).map(Button.class::cast)
                    .filter(b -> b.visible && b.getMessage().getString().startsWith(name + " "))
                    .findFirst().orElse(null);
        }

        private Button rowAction(String name, String key) {
            var row = row(drafts, name);
            if (row == null) {
                return null;
            }
            int y = drafts.actions.top(row.getY());
            return drafts.children().stream().filter(Button.class::isInstance).map(Button.class::cast)
                    .filter(b -> b.visible && b.getY() == y && b.getMessage().equals(Component.translatable(key)))
                    .findFirst().orElse(null);
        }

        private static Button sessionButton(Screen window, String title) {
            return window.children().stream().filter(Button.class::isInstance).map(Button.class::cast)
                    .filter(b -> b.visible && b.getMessage().equals(Component.literal(title))).findFirst().orElse(null);
        }

        private static Button button(Screen window, String key) {
            var label = Component.translatable(key);
            return window.children().stream().filter(Button.class::isInstance).map(Button.class::cast)
                    .filter(b -> b.visible && b.getMessage().equals(label)).findFirst().orElse(null);
        }

        private static boolean active(AbstractWidget widget) {
            return widget != null && widget.active;
        }

        private void click(Screen window, String key) {
            context.waitFor(c -> active(button(window, key)), 60);
            click(() -> button(window, key));
        }

        private void click(Supplier<? extends AbstractWidget> target) {
            clickWidget(context, target);
        }

        private void click(int x, int y) {
            cursor(x, y);
            context.getInput().pressMouse(GLFW.GLFW_MOUSE_BUTTON_LEFT);
        }

        private void cursor(int x, int y) {
            int scale = context.computeOnClient(c -> c.getWindow().getGuiScale());
            context.getInput().setCursorPos(x * scale, y * scale);
        }

        private static void require(boolean condition, String message) {
            if (!condition) {
                throw new AssertionError(message);
            }
        }
    }

    private static final class GuidePreferences {
        private final Workspace workspace = AtelierClient.session().workspace();
        private final boolean intro = workspace.flag("intro");
        private final boolean tipsOff = workspace.flag("tips.off");
        private final int draftTip = workspace.tipStep("drafts");

        GuidePreferences(boolean showDraftGuide) {
            workspace.set("intro", true);
            workspace.set("tips.off", !showDraftGuide);
            if (showDraftGuide) {
                workspace.tipStep("drafts", 0);
            }
        }

        void restore() {
            workspace.set("intro", intro);
            workspace.set("tips.off", tipsOff);
            workspace.tipStep("drafts", draftTip);
        }
    }

    private static void clickWidget(ClientGameTestContext context, Supplier<? extends AbstractWidget> target) {
        var point = context.computeOnClient(c -> {
            var widget = target.get();
            Visit.require(Visit.active(widget), "The requested window control is unavailable");
            int scale = c.getWindow().getGuiScale();
            return new int[]{(widget.getX() + widget.getWidth() / 2) * scale,
                    (widget.getY() + widget.getHeight() / 2) * scale};
        });
        context.getInput().setCursorPos(point[0], point[1]);
        context.getInput().pressMouse(GLFW.GLFW_MOUSE_BUTTON_LEFT);
    }

    @FunctionalInterface
    private interface RequestTap {
        boolean intercept(AtelierPackets.Request packet, ServerPlayNetworking.Context context, Runnable forward);
    }

    @FunctionalInterface
    private interface ReplyTap {
        boolean intercept(AtelierPackets.Reply packet, Runnable forward);
    }

    private static void forwardHeld(AtomicReference<Runnable> held) {
        var forward = held.getAndSet(null);
        if (forward != null) {
            forward.run();
        }
    }

    private static String operation(AtelierPackets.Request packet) {
        return packet.tool().equals("scratch_settings")
                ? Values.text(JsonParser.parseString(packet.arguments()).getAsJsonObject(), "op", "")
                : "";
    }

    @SuppressWarnings("unchecked")
    private static Runnable tapRequests(TestServerContext server, RequestTap tap) {
        return server.computeOnServer(game -> {
            var connection = game.getPlayerList().getPlayers().getFirst().connection;
            var type = AtelierPackets.REQUEST_TYPE;
            var original = (ServerPlayNetworking.PlayPayloadHandler<AtelierPackets.Request>) ServerPlayNetworking
                    .unregisterReceiver(connection, type.id());
            Visit.require(original != null, "Missing scratch request receiver");
            ServerPlayNetworking.registerReceiver(connection, type, (packet, context) -> {
                Runnable forward = () -> original.receive(packet, context);
                if (!tap.intercept(packet, context, forward)) {
                    forward.run();
                }
            });
            return (Runnable) () -> {
                ServerPlayNetworking.unregisterReceiver(connection, type.id());
                ServerPlayNetworking.registerReceiver(connection, type, original);
            };
        });
    }

    @SuppressWarnings("unchecked")
    private static Runnable tapReplies(ClientGameTestContext context, ReplyTap tap) {
        return context.computeOnClient(client -> {
            var type = AtelierPackets.REPLY_TYPE;
            var original = (ClientPlayNetworking.PlayPayloadHandler<AtelierPackets.Reply>) ClientPlayNetworking
                    .unregisterReceiver(type.id());
            Visit.require(original != null, "Missing scratch reply receiver");
            ClientPlayNetworking.registerReceiver(type, (packet, handler) -> {
                Runnable forward = () -> original.receive(packet, handler);
                if (!tap.intercept(packet, forward)) {
                    forward.run();
                }
            });
            return (Runnable) () -> {
                ClientPlayNetworking.unregisterReceiver(type.id());
                ClientPlayNetworking.registerReceiver(type, original);
            };
        });
    }

    public static void checkRetryConfirmation(ClientGameTestContext context, TestServerContext server,
            JsonObject initial, JsonObject refreshed) {
        var first = initial.getAsJsonArray("entries").get(0).getAsJsonObject();
        var next = refreshed.getAsJsonArray("entries").get(0).getAsJsonObject();
        Visit.require(first.get("lease").equals(next.get("lease"))
                && first.get("destroyVersion").equals(next.get("destroyVersion"))
                && first.get("retryTicks").getAsInt() > next.get("retryTicks").getAsInt(),
                "Expected two real counts for the same retrying draft");
        var received = new AtomicReference<JsonObject>(initial);
        var awaited = new AtomicLong();
        var delivered = new AtomicLong();
        var guidePreferences = context.computeOnClient(c -> new GuidePreferences(false));
        var untapClient = tapReplies(context, (packet, forward) -> {
            if (packet.id() == awaited.get() && !AtelierPackets.WORKING.equals(packet.json())) {
                forward.run();
                delivered.set(packet.id());
                return true;
            }
            return false;
        });
        Runnable untapServer = null;
        try {
            untapServer = tapRequests(server, (packet, handler, forward) -> {
                if (!operation(packet).equals("list")) {
                    return false;
                }
                var reply = received.get();
                if (reply == refreshed) {
                    awaited.compareAndSet(0, packet.id());
                }
                ServerPlayNetworking.send(handler.player(), new AtelierPackets.Reply(packet.id(), reply.toString()));
                return true;
            });
            context.getInput().pressKey(ConnectionScreenTest.binding(context, "key.axiom_atelier.open"));
            clickButton(context, AtelierScreen.class, "screen.atelier.connections");
            clickButton(context, ConnectionScreen.class, "atelier.scratch.tab");
            clickButton(context, ConnectionScreen.class, "atelier.scratch.manage");
            clickButton(context, ScratchScreen.class, "atelier.scratch.destroy");
            context.waitFor(c -> c.screen instanceof ScratchScreen
                    && Visit.active(Visit.button(c.screen, "atelier.scratch.confirm")), 40);
            received.set(refreshed);
            context.waitFor(c -> delivered.get() != 0, 100);
            context.waitTicks(2);
            context.runOnClient(c -> Visit.require(c.screen instanceof ScratchScreen
                    && Visit.active(Visit.button(c.screen, "atelier.scratch.confirm"))
                    && Visit.button(c.screen, "atelier.scratch.destroy") == null,
                    "The real retry countdown refresh discarded the armed confirmation"));
            clickButton(context, ScratchScreen.class, "screen.atelier.close");
            clickButton(context, ConnectionScreen.class, "screen.atelier.close");
            clickButton(context, AtelierScreen.class, "screen.atelier.close");
            context.waitFor(Visit::gameInput, 60);
        } finally {
            if (untapServer != null) {
                var restore = untapServer;
                server.runOnServer(s -> restore.run());
            }
            context.runOnClient(c -> {
                untapClient.run();
                guidePreferences.restore();
            });
        }
    }

    private static void clickButton(ClientGameTestContext context, Class<? extends Window> type, String key) {
        context.waitFor(c -> type.isInstance(c.screen) && ((Window) c.screen).exposed()
                && AtelierClient.session().workspace().exit() == null && Visit.active(Visit.button(c.screen, key)),
                100);
        clickWidget(context, () -> Visit.button(Minecraft.getInstance().screen, key));
    }

    public static boolean answerScratchRenewal(Minecraft client, int number, boolean allocated, boolean accept) {
        var question = AtelierClient.session().conversations().active().team().question();
        if (question == null) {
            return false;
        }
        var expected = Component.translatable(allocated ? "atelier.scratch.renew_plot" : "atelier.scratch.renew_queue",
                number).getString();
        Visit.require(question.approval() && expected.equals(question.text()), "Wrong draft renewal prompt");
        if (!(client.screen instanceof AtelierScreen chat) || !chat.exposed()) {
            return false;
        }
        var label = Component.translatable(accept ? "atelier.scratch.renew" : "atelier.prompt.deny").getString();
        var button = Visit.sessionButton(chat, label);
        if (!Visit.active(button)) {
            return false;
        }
        double x = button.getX() + button.getWidth() / 2.0;
        double y = button.getY() + button.getHeight() / 2.0;
        if (!chat.mouseClicked(x, y, GLFW.GLFW_MOUSE_BUTTON_LEFT)) {
            return false;
        }
        chat.mouseReleased(x, y, GLFW.GLFW_MOUSE_BUTTON_LEFT);
        return true;
    }

    public static void renewDraft(ClientGameTestContext context, String draft, Runnable verifyNotRenewed) {
        var guidePreferences = context.computeOnClient(c -> new GuidePreferences(false));
        try {
            context.runOnClient(c -> {
                c.setScreen(new ConnectionScreen(null, AtelierClient.session()));
                ConnectionScreenTest.press(c, "atelier.scratch.tab");
            });
            clickButton(context, ConnectionScreen.class, "atelier.scratch.manage");
            context.waitFor(c -> c.screen instanceof ScratchScreen panel && panel.exposed()
                    && Visit.row(panel, draft) != null, 120);
            context.runOnClient(
                    c -> Visit.field((ScratchScreen) c.screen, ManagementSearch.Input.class).setValue(draft));
            context.getInput().holdShift();
            try {
                clickButton(context, ScratchScreen.class, "atelier.scratch.renew");
            } finally {
                context.getInput().releaseShift();
            }
            context.waitFor(c -> c.screen instanceof ScratchScreen
                    && Visit.active(Visit.button(c.screen, "atelier.scratch.confirm_renew")), 100);
            verifyNotRenewed.run();
            context.waitTicks(8);
            clickButton(context, ScratchScreen.class, "atelier.scratch.confirm_renew");
            context.waitFor(c -> c.screen instanceof ScratchScreen && Visit.row(c.screen, draft) != null
                    && Visit.button(c.screen, "atelier.scratch.renew") == null
                    && Visit.button(c.screen, "atelier.scratch.confirm_renew") == null, 100);
        } finally {
            context.runOnClient(c -> {
                guidePreferences.restore();
                c.setScreen(null);
            });
        }
    }

    public static void deleteLinkedConversation(ClientGameTestContext context, String title, boolean shift,
            String outcome, Runnable verifyNoDecision) {
        var guidePreferences = context.computeOnClient(c -> new GuidePreferences(false));
        try {
            context.runOnClient(c -> {
                var session = AtelierClient.session();
                c.setScreen(new AtelierScreen(session, session.anchors()));
            });
            clickButton(context, AtelierScreen.class, "atelier.conversation.manage");
            context.waitFor(c -> c.screen instanceof ConversationManager manager && manager.exposed()
                    && !manager.pending(), 100);
            context.runOnClient(c -> Visit.field((ConversationManager) c.screen, ManagementSearch.Input.class)
                    .setValue(title));
            context.waitFor(
                    c -> c.screen instanceof ConversationManager && Visit.sessionButton(c.screen, title) != null,
                    100);
            if (shift) {
                context.getInput().holdShift();
            }
            try {
                clickButton(context, ConversationManager.class, "atelier.conversation.delete");
            } finally {
                if (shift) {
                    context.getInput().releaseShift();
                }
            }
            if (!shift) {
                context.waitTicks(8);
                clickButton(context, ConversationManager.class, "atelier.conversation.confirm_delete");
            }
            var titleLabel = Component.translatable("atelier.conversation.drafts_delete_title");
            context.waitFor(c -> c.screen != null && c.screen.getTitle().equals(titleLabel)
                    && Visit.active(Visit.button(c.screen, "atelier.conversation.drafts_release_all"))
                    && Visit.active(Visit.button(c.screen, "atelier.conversation.drafts_keep"))
                    && Visit.active(Visit.button(c.screen, outcome)), 120);
            verifyNoDecision.run();
            clickWidget(context, () -> Visit.button(Minecraft.getInstance().screen, outcome));
            context.waitFor(c -> c.screen == null || !c.screen.getTitle().equals(titleLabel), 120);
        } finally {
            context.runOnClient(c -> {
                guidePreferences.restore();
                c.setScreen(null);
            });
        }
    }

    private static void numericSettingsRace(ClientGameTestContext context) {
        var original = scratchSettings(context, null);
        try {
            interleaveScratchNumber(context, "lifetimeMinutes", true);
            interleaveScratchNumber(context, "lifetimeMinutes", false);
            interleaveScratchNumber(context, QUEUE_MINUTES, true);
            interleaveScratchNumber(context, QUEUE_MINUTES, false);
        } finally {
            context.runOnClient(c -> c.setScreen(null));
            var current = scratchSettings(context, null);
            var limits = original.getAsJsonObject("limits");
            if (!limits.equals(current.get("limits"))) {
                checkScratchSettings(scratchSettings(context, saveScratchSettings(current, limits)), limits,
                        current.get("revision").getAsInt() + 1);
            }
        }
    }

    private static void interleaveScratchNumber(ClientGameTestContext context, String field, boolean sameField) {
        var baseline = scratchSettings(context, null);
        var initial = baseline.getAsJsonObject("limits");
        String label = "atelier.scratch." + field;
        int revision = baseline.get("revision").getAsInt();
        int minutes = initial.get(field).getAsInt();
        int plots = initial.get("perPlayer").getAsInt();
        int editedPlots = plots == 20 ? 19 : plots + 1;
        int editedMinutes = minutes == Integer.MAX_VALUE ? minutes - 1 : minutes + 1;
        var remote = initial.deepCopy();
        remote.addProperty(sameField ? field : "perPlayer", sameField ? editedMinutes : editedPlots);

        var settings = context.computeOnClient(c -> {
            var window = new ConnectionScreen(null, AtelierClient.session());
            c.setScreen(window);
            ConnectionScreenTest.press(c, "atelier.scratch.tab");
            return window;
        });
        context.waitFor(c -> Visit.active(Visit.button(settings, "atelier.advanced")), 160);
        var editor = context.computeOnClient(c -> {
            ConnectionScreenTest.press(c, "atelier.advanced");
            if (sameField) {
                ConnectionScreenTest.press(c, PLOTS);
                ConnectionScreenTest.press(c, Integer.toString(editedPlots));
            }
            ConnectionScreenTest.press(c, label);
            var popup = (ScratchNumber) c.screen;
            var input = Visit.field(popup, Panel.Field.class);
            Visit.require(input.getValue().equals(Integer.toString(minutes)), "Wrong numeric edit baseline");
            input.setValue(Integer.toString(sameField ? minutes : editedMinutes));
            Visit.require(Visit.active(Visit.button(popup, DONE)), "Valid numeric value was not confirmable");
            return popup;
        });

        // Submit the second write independently of the editor through the real settings receiver.
        checkScratchSettings(scratchSettings(context, saveScratchSettings(baseline, remote)), remote, revision + 1);
        if (sameField) {
            var conflict = Component.translatable("atelier.settings.number_conflict");
            context.waitFor(c -> c.screen == editor && editor.exposed()
                    && editor.feedback().equals(conflict) && !Visit.active(Visit.button(editor, DONE)), 300);
            context.runOnClient(c -> {
                var done = Visit.button(editor, DONE);
                double x = done.getX() + done.getWidth() / 2.0;
                double y = done.getY() + done.getHeight() / 2.0;
                editor.mouseClicked(x, y, 0);
                editor.mouseReleased(x, y, 0);
                editor.setFocused(Visit.field(editor, Panel.Field.class));
                Visit.require(editor.keyPressed(GLFW.GLFW_KEY_ENTER, 0, 0)
                        && c.screen == editor && editor.feedback().equals(conflict),
                        "Click or Enter confirmed a stale numeric edit");
            });
            checkScratchSettings(scratchSettings(context, null), remote, revision + 1);
            clickButton(context, ScratchNumber.class, "gui.cancel");
            context.waitFor(c -> c.screen == settings && settings.exposed(), 100);
            context.runOnClient(c -> {
                Visit.require(scratchRowValue(c, settings, PLOTS).equals(Integer.toString(editedPlots)),
                        "Discarding the stale popup lost another staged scratch field");
                ConnectionScreenTest.press(c, label);
                var popup = (ScratchNumber) c.screen;
                var input = Visit.field(popup, Panel.Field.class);
                Visit.require(input.getValue().equals(Integer.toString(editedMinutes)),
                        "Reopened numeric editor did not use the authoritative value");
                input.setValue(Integer.toString(minutes));
            });
        } else {
            context.waitFor(c -> c.screen == editor && editor.exposed()
                    && Integer.toString(editedPlots).equals(scratchRowValue(c, settings, PLOTS)), 300);
            context.runOnClient(c -> Visit.require(Visit.active(Visit.button(editor, DONE)),
                    "An unrelated field update blocked the numeric edit"));
        }

        clickButton(context, ScratchNumber.class, DONE);
        var expected = remote.deepCopy();
        expected.addProperty("perPlayer", editedPlots);
        expected.addProperty(field, sameField ? minutes : editedMinutes);
        clickButton(context, ConnectionScreen.class, "atelier.apply");
        context.waitFor(c -> c.screen == settings && Visit.active(Visit.button(settings, PLOTS))
                && !Visit.active(Visit.button(settings, "atelier.settings.restore")), 160);
        checkScratchSettings(scratchSettings(context, null), expected, revision + 2);
        context.runOnClient(c -> c.setScreen(null));
    }

    private static String scratchRowValue(Minecraft client, ConnectionScreen settings, String key) {
        return Visit.button(settings, key) instanceof Panel.Action action ? action.visibleValue(client.font) : "";
    }

    private static JsonObject saveScratchSettings(JsonObject base, JsonObject limits) {
        var args = limits.deepCopy();
        args.add("revision", base.get("revision"));
        args.addProperty("op", "save");
        return args;
    }

    private static JsonObject scratchSettings(ClientGameTestContext context, JsonObject args) {
        var receipt = context.computeOnClient(c -> AtelierClient.scratch(args == null ? new JsonObject() : args));
        context.waitFor(c -> receipt.isDone(), 160);
        return receipt.join();
    }

    private static void checkScratchSettings(JsonObject result, JsonObject limits, int revision) {
        Visit.require(Values.flag(result, "allowed", false) && result.has("revision")
                && result.get("revision").getAsInt() == revision && limits.equals(result.get("limits")),
                "Unexpected authoritative scratch settings: " + result);
    }

    private record DetailLayout(List<String> shared, int visitWidth, int persistenceWidth) {
    }

    private static DetailLayout layout(ClientGameTestContext ctx) {
        return ctx.computeOnClient(c -> {
            var details = (SelectionDetails) c.screen;
            var widgets = details.children().stream().filter(AbstractWidget.class::isInstance)
                    .map(AbstractWidget.class::cast).toList();
            var origin = widgets.getFirst();
            var visit = Visit.button(details, "atelier.visit");
            var persistence = Visit.button(details, TEMPORARY);
            var shown = Visit.button(details, "atelier.region.shown");
            Visit.require(visit != null && persistence != null && Visit.button(details, "atelier.region.hidden") == null
                    && (details.delegated() ? shown == null : Visit.active(shown)),
                    "Only a local owner should have the visibility control");
            var row = shown == null ? List.of(visit, persistence) : List.of(visit, persistence, shown);
            var rename = Visit.button(details, "atelier.rename");
            var remove = Visit.button(details, "atelier.remove");
            Visit.require(rename != null && remove != null && visit.getX() == rename.getX()
                    && visit.getY() + Panel.STEP == rename.getY(), "Selection actions are out of alignment");
            int next = visit.getX();
            for (var button : row) {
                Visit.require(button.getX() == next && button.getY() == visit.getY()
                        && button.getHeight() == visit.getHeight() && button.getWidth() > 0,
                        "Missing or overlapping selection control: " + button.getMessage());
                next += button.getWidth() + Panel.GAP;
            }
            Visit.require(next - Panel.GAP == remove.getX() + remove.getWidth(), "Incomplete selection action row");
            // Compare the shared controls; the independently checked action row has a local-only toggle.
            var shared = widgets.stream().filter(b -> !row.contains(b)).map(b -> b.getMessage().getString() + "@"
                    + (b.getX() - origin.getX()) + "," + (b.getY() - origin.getY()) + "/"
                    + b.getWidth() + "x" + b.getHeight()).toList();
            return new DetailLayout(shared, visit.getWidth(), persistence.getWidth());
        });
    }

    private static void checkPersistenceControl(Screen screen, boolean saved, boolean editable) {
        var action = Visit.button(screen, saved ? PERSISTENT : TEMPORARY);
        Visit.require(action instanceof Panel.Action && action.active == editable
                && Visit.button(screen, saved ? TEMPORARY : PERSISTENT) == null,
                "Wrong persistence control: expected " + (saved ? "persistent" : "temporary")
                        + (editable ? " and editable" : " and read-only"));
    }

    private static JsonObject awaitPersistentRows(ClientGameTestContext ctx, Predicate<JsonObject> ready) {
        var args = new JsonObject();
        args.addProperty("persistent", true);
        var pending = new AtomicReference<CompletableFuture<JsonObject>>();
        var result = new AtomicReference<JsonObject>();
        ctx.waitFor(c -> {
            var read = pending.get();
            if (read != null) {
                if (!read.isDone()) {
                    return false;
                }
                var reply = read.join();
                Visit.require(!reply.has("error") && reply.get("persistent") instanceof JsonObject,
                        "Invalid server persistence reply: " + reply);
                var rows = reply.getAsJsonObject("persistent");
                if (ready.test(rows)) {
                    result.set(rows);
                    return true;
                }
            }
            pending.set(AtelierClient.session().link().call("selection_masks", args));
            return false;
        }, 100);
        return result.get();
    }

    private static void checkPersistence(ClientGameTestContext ctx) {
        var before = awaitPersistentRows(ctx, rows -> true);
        var anchors = AtelierClient.session().anchors();
        // Bridge B's revision must still match the caller's removal snapshot after this visit.
        int id = ctx.computeOnClient(c -> {
            var bridge = anchors.managed().stream().filter(a -> "Bridge B".equals(a.name())).findFirst().orElseThrow();
            Visit.require(anchors.add(bridge.bounds().min().west()), "Could not create the persistence test selection");
            return anchors.lastId();
        });
        try {
            var probe = ctx.computeOnClient(c -> {
                Visit.require(anchors.rename(anchors.managed().indexOf(anchors.find(id)), "Persistence probe"),
                        "Could not name the persistence test selection");
                SelectionDetails.openLocal((SelectionScreen) c.screen, anchors, id, null);
                return anchors.find(id);
            });
            var permission = ctx.computeOnClient(c -> anchors.permission(probe));
            clickButton(ctx, SelectionDetails.class, TEMPORARY);
            ctx.waitFor(c -> c.screen instanceof SelectionDetails && Visit.active(Visit.button(c.screen, PERSISTENT)),
                    80);
            ctx.runOnClient(c -> checkPersistenceControl(c.screen, true, true));
            var after = awaitPersistentRows(ctx, rows -> !before.equals(rows));
            var key = after.keySet().stream().filter(k -> !before.has(k)).findFirst()
                    .orElseThrow(() -> new AssertionError("No selection added to server persistence: " + after));
            var saved = after.remove(key).getAsJsonObject();
            Visit.require(before.equals(after) && probe.name().equals(Values.text(saved, "name", ""))
                    && Values.point(probe.from()).equals(saved.get("from"))
                    && Values.point(probe.to()).equals(saved.get("to"))
                    && permission.name().equals(Values.text(saved, "permission", "")),
                    "Wrong selection saved by the persistence control: " + saved);
            ctx.getInput().setCursorPos(0, 0);
            ctx.takeScreenshot("atelier-selection-persistent");

            clickButton(ctx, SelectionDetails.class, PERSISTENT);
            ctx.waitFor(c -> c.screen instanceof SelectionDetails && Visit.active(Visit.button(c.screen, TEMPORARY)),
                    80);
            ctx.runOnClient(c -> checkPersistenceControl(c.screen, false, true));
            awaitPersistentRows(ctx, before::equals);
        } finally {
            ctx.runOnClient(c -> {
                if (c.screen instanceof SelectionDetails details && !details.delegated()) {
                    details.dismiss(false);
                }
                var probe = anchors.find(id);
                if (probe != null) {
                    anchors.remove(anchors.managed().indexOf(probe));
                }
            });
        }
        ctx.waitFor(c -> c.screen instanceof SelectionScreen panel && !panel.delegated(), 80);
    }

    private static void checkEmptySelectionFooter(ClientGameTestContext ctx) {
        var panel = ctx.computeOnClient(c -> (SelectionScreen) c.screen);
        var populated = ctx.computeOnClient(c -> panel.frameBounds());
        var input = ctx.computeOnClient(c -> Visit.field(panel, ManagementSearch.Input.class));
        ctx.runOnClient(c -> input.setValue("No such selection zz"));
        ctx.waitFor(c -> c.screen == panel && panel.delegated() && panel.contentAvailable(), 100);
        ctx.runOnClient(c -> Visit.require(Visit.button(panel, "atelier.jump") == null
                && Visit.button(panel, "atelier.next") == null && Visit.button(panel, "atelier.previous") == null
                && panel.frameBounds().equals(populated), "Empty delegated reply left row or paging controls"));
        ctx.getInput().setCursorPos(0, 0);
        ctx.waitTicks(8);
        ctx.takeScreenshot("atelier-selection-empty-footer");
        ctx.runOnClient(c -> input.setValue(""));
        ctx.waitFor(c -> c.screen == panel && panel.delegated() && panel.contentAvailable()
                && Visit.sessionButton(panel, "Bridge B") != null, 100);
    }

    public static void inspect(ClientGameTestContext ctx, UUID owner) {
        ctx.runOnClient(c -> ConnectionScreenTest.press(c, "atelier.manage"));
        ctx.waitFor(c -> c.screen instanceof SelectionScreen panel && panel.admin, 80);
        ctx.waitTicks(6);
        ctx.runOnClient(c -> {
            var panel = (SelectionScreen) c.screen;
            String key = "atelier.management.my_selections";
            var home = Component.translatable(key);
            BooleanSupplier visible = () -> panel.children().stream()
                    .anyMatch(w -> w instanceof Panel.Action a && a.visible && a.getMessage().equals(home));
            if (visible.getAsBoolean()) {
                throw new AssertionError("Redundant return action on own list");
            }

            panel.changeOwner(new ManagementPage.Owner(owner, "BlueFunny"));
            if (!visible.getAsBoolean()) {
                throw new AssertionError("Missing way back from another owner's list");
            }
            ConnectionScreenTest.press(c, key);
            if (c.screen != panel || panel.delegated() || visible.getAsBoolean()) {
                throw new AssertionError("Switching back failed to restore the local list");
            }
        });

        checkPersistence(ctx);
        ctx.runOnClient(c -> ConnectionScreenTest.press(c, "Bridge B"));
        ctx.waitFor(c -> c.screen instanceof SelectionDetails details && !details.delegated(), 80);
        ctx.waitTicks(8);
        ctx.runOnClient(c -> checkPersistenceControl(c.screen, false, true));
        var local = layout(ctx);
        ctx.takeScreenshot("atelier-selection-local");
        ctx.runOnClient(c -> ((SelectionDetails) c.screen).dismiss(false));
        ctx.waitFor(c -> c.screen instanceof SelectionScreen, 80);
        ctx.runOnClient(c -> ((SelectionScreen) c.screen).changeOwner(new ManagementPage.Owner(owner, "BlueFunny")));
        ctx.waitFor(c -> c.screen.children().stream()
                .anyMatch(b -> b instanceof Button bt
                        && bt.getMessage().getString().equals("Bridge B")),
                100);
        ctx.waitTicks(8);
        ctx.takeScreenshot("atelier-selection-managed");
        checkEmptySelectionFooter(ctx);
        ctx.runOnClient(c -> ConnectionScreenTest.press(c, "Bridge B"));
        ctx.waitTicks(8);
        ctx.waitFor(c -> c.screen instanceof SelectionDetails details && details.delegated(), 80);
        ctx.runOnClient(c -> checkPersistenceControl(c.screen, false, false));
        ctx.takeScreenshot("atelier-selection-delegated");

        var remote = layout(ctx);
        if (!local.shared().equals(remote.shared())) {
            throw new AssertionError("Different selection controls " + local + " / " + remote);
        }
        ctx.runOnClient(c -> ConnectionScreenTest.press(c, "atelier.rename"));
        ctx.waitTicks(6);
        ctx.runOnClient(c -> ConnectionScreenTest.press(c, "gui.done"));
        ctx.waitFor(c -> c.screen instanceof SelectionDetails d
                && d.children().stream().noneMatch(Panel.Field.class::isInstance), 80);
        if (!remote.equals(layout(ctx))) {
            throw new AssertionError("Saving a name changed the panel layout");
        }

        var release = ctx.computeOnClient(c -> {
            c.options.guiScale().set(1);
            c.resizeDisplay();
            return ConversationTest.managedTree(
                    AtelierClient.session().anchors());
        });
        ctx.waitFor(c -> c.screen instanceof SelectionDetails
                && c.screen.children().stream().anyMatch(SelectionTree.class::isInstance), 140);
        ctx.runOnClient(c -> {
            var tree = (SelectionTree) c.screen.children().stream().filter(SelectionTree.class::isInstance).findFirst()
                    .orElseThrow();
            int x = tree.getX() + tree.getWidth() / 2;
            int y = tree.getY() + tree.getHeight() / 2 + 23;
            c.screen.mouseClicked(x, y, 0);
            c.screen.mouseReleased(x, y, 0);
        });

        ctx.waitFor(c -> c.screen instanceof SelectionDetails details && details.delegated() &&
                c.screen.children().stream().anyMatch(b -> b instanceof PermissionSlider slider &&
                        slider.getMessage().getString().equals(Component
                                .translatable("atelier.permission",
                                        Component
                                                .translatable(Anchors.Permission.READ.key))
                                .getString())),
                100);
        ctx.waitTicks(5);
        ctx.takeScreenshot("atelier-selection-delegated-tree");
        ctx.runOnClient(c -> {
            var rename = Visit.button(c.screen, "atelier.rename");
            var child = AtelierClient.session().anchors().managed().stream()
                    .filter(a -> "外廊".equals(a.name())).findFirst().orElseThrow();
            if (rename == null || rename.active || Visit.button(c.screen, "atelier.locked") == null
                    || !AtelierClient.session().anchors().locked(child)) {
                throw new AssertionError("Managed diagram did not select the locked read-only child");
            }

            c.setScreen(null);
            release.run();
            c.options.guiScale().set(2);
            c.resizeDisplay();
        });
        numericSettingsRace(ctx);
    }
}
