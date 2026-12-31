package me.bluefunny.atelier.client;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Predicate;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.blaze3d.platform.NativeImage;

import org.lwjgl.sdl.SDLKeyboard;

import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.input.MouseButtonInfo;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;

import me.bluefunny.atelier.client.ui.AtelierScreen;
import me.bluefunny.atelier.client.ui.FeedbackWindows;
import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.protocol.ModelConnection;
import me.bluefunny.atelier.protocol.Values;

/** Exercise the focused chat and its passive HUD in a disposable client world. */
public final class ConversationProbe {
    private static final String HERE = "这里用暖色玻璃？";
    private static final String ELSEWHERE = "另一边用冷色玻璃？";
    private static final String WARM = "确认暖色玻璃";
    private static final String COOL = "确认冷色玻璃";
    private static final String BLOCKER = "核对模型当前请求";
    private static final String FIRST = "记录左侧刻度";
    private static final String SECOND = "记录右侧刻度";
    private static final String LONG = "x".repeat(8192);
    private static final String DRAFT = "保留这段普通草稿";
    private static final String STOP = "核对停止回执";
    private static final List<String> QUEUED = List.of(FIRST + "\n" + SECOND, LONG);
    private final Fixture model = new Fixture();
    private AtelierSession root;
    private AtelierSession other;
    private AtelierScreen chat;
    private CompletableFuture<JsonObject> current;
    private CompletableFuture<JsonObject> remote;
    private CompletableFuture<Void> frameCheck;
    private AtelierSession stopChat;
    private StopActivity stopActivity;
    private CompletableFuture<Runnable> stopReceiver;
    private CompletableFuture<Void> stopRestore;
    private int step;
    private int delay;
    private int waited;
    private boolean openedRail;
    private float pitchBeforeF1;

    public boolean tick(Minecraft client, Consumer<String> capture) {
        if (delay > 0) {
            delay--;
            return false;
        }
        if (++waited > 180) {
            throw new AssertionError("Conversation probe stalled at step " + step);
        }
        if (frameCheck != null) {
            if (!frameCheck.isDone()) {
                return false;
            }
            frameCheck.join();
            frameCheck = null;
        }
        switch (step) {
            case 0 -> {
                var session = AtelierClient.session();
                if (!session.usageAllowed() || client.player == null || AtelierClient.workLevel() != client.level) {
                    return false;
                }
                root = session;
                FeedbackWindows.dismissIntro(root);
                root.connectApi(model);
                if (!root.anchors().hasSelection()) {
                    require(root.anchors().add(new BlockPos(0, 150, 0)), "Could not create the chat fixture selection");
                }
                root.conversations().syncInitial();
                root.title("塔灯");
                root.conversations().select(root);
                root.conversations().create();
            }
            case 1 -> {
                var selected = root.conversations().active();
                if (selected == root || !selected.ready() || !selected.selectionReady()) {
                    return false;
                }
                other = selected;
                other.title("引桥");
                remote = question(other, ELSEWHERE, COOL);
                chat = new AtelierScreen(root, root.anchors());
                client.gui.setScreen(chat);
                delay = 9;
            }
            case 2 -> {
                require(!root.waitingForPlayer() && other.waitingForPlayer() && !remote.isDone(),
                        "Missing current choice in the new conversation");
                choiceSnapshot(client, capture, "choice-current", true, false);
            }
            case 3 -> {
                if (button(chat, root.title()) == null) {
                    require(!openedRail, "The other conversation did not appear in the session rail");
                    click(chat, "atelier.conversations");
                    openedRail = true;
                    delay = 9;
                    return false;
                }
                click(chat, root.title());
                require(root.conversations().active() == root && !remote.isDone(), "Switching resolved a question");
                delay = 9;
            }
            case 4 -> choiceSnapshot(client, capture, "choice-other", false, true);
            case 5 -> {
                current = question(root, HERE, WARM);
                delay = 9;
            }
            case 6 -> {
                require(root.waitingForPlayer() && other.waitingForPlayer() && !current.isDone() && !remote.isDone(),
                        "The two questions did not remain independent");
                choiceSnapshot(client, capture, "choice-both", true, true);
            }
            case 7 -> {
                require(press(chat, InputConstants.KEY_ESCAPE) && client.gui.screen() == null && !current.isDone(),
                        "Escape did not leave the current question in passive chat");
                delay = 9;
            }
            case 8 -> choiceSnapshot(client, capture, "choice-passive", true, true);
            case 9 -> {
                // Give the F1 screenshots an unobstructed sky behind the edge of the chat.
                pitchBeforeF1 = client.player.getXRot();
                client.player.setXRot(-90);
                FeedbackWindows.chatInF1(root, false);
                pressF1(client);
                delay = 5;
            }
            case 10 -> {
                require(client.gui.hud.isHidden() && !current.isDone() && !remote.isDone(),
                        "F1 did not hide the HUD or changed a pending question");
                choiceSnapshot(client, capture, "choice-f1-hidden", false, false, false);
            }
            case 11 -> {
                FeedbackWindows.chatInF1(root, true);
                delay = 5;
            }
            case 12 -> {
                require(client.gui.hud.isHidden() && root.waitingForPlayer() && other.waitingForPlayer(),
                        "Showing chat in F1 changed the HUD or the pending conversations");
                choiceSnapshot(client, capture, "choice-f1-visible", true, true, true);
            }
            case 13 -> {
                pressF1(client);
                // The key event is consumed by the game loop, not by the key callback itself.
                delay = 5;
            }
            case 14 -> {
                require(!client.gui.hud.isHidden(), "F1 did not restore the HUD");
                client.player.setXRot(pitchBeforeF1);
                client.gui.setScreen(chat);
                delay = 9;
            }
            case 15 -> {
                click(chat, WARM);
                require(current.isDone() && Values.text(current.join(), "answer", "").equals(WARM)
                        && !root.waitingForPlayer() && other.waitingForPlayer() && !remote.isDone(),
                        "Answering the current question changed the other conversation");
                delay = 9;
            }
            case 16 -> choiceSnapshot(client, capture, "choice-answered", false, true);
            case 17 -> {
                require(press(chat, InputConstants.KEY_ESCAPE) && client.gui.screen() == null,
                        "Could not return to passive chat");
                root.conversations().select(other);
                delay = 9;
            }
            case 18 -> choiceSnapshot(client, capture, "choice-passive-switched", true, false);
            case 19 -> {
                other.team().question().cancel();
                require(remote.isDone() && remote.join().has("error") && !other.waitingForPlayer(),
                        "An expired question still needed a choice");
                delay = 9;
            }
            case 20 -> choiceSnapshot(client, capture, "choice-expired-passive", false, false);
            case 21 -> {
                root.conversations().select(root);
                client.gui.setScreen(chat);
                delay = 9;
            }
            case 22 -> {
                if (!root.selectionReady() || !root.siteReadable()) {
                    return false;
                }
                submit(BLOCKER);
            }
            case 23 -> {
                if (model.requests == 0) {
                    return false;
                }
                require(model.requests == 1 && BLOCKER.equals(model.input), "Unexpected initial model request");
                submit(FIRST);
                submit(SECOND);
                submit(LONG);
                composer().setValue(DRAFT);
                requireQueue(QUEUED);
                delay = 9;
            }
            case 24 -> {
                var send = button(chat, "atelier.send_now");
                require(send != null && !send.active && !root.canSendNow(),
                        "An active API turn allowed immediate send");
                var composer = composer();
                click(chat, send);
                require(!send.keyPressed(key(InputConstants.KEY_RETURN)) && chat.getFocused() == composer
                        && composer.getValue().equals(DRAFT) && model.requests == 1,
                        "Disabled immediate send took input, changed the draft, or delivered a request");
                requireQueue(QUEUED);
                choiceSnapshot(client, capture, "queue", false, false);
            }
            case 25 -> {
                require(press(chat, InputConstants.KEY_DOWN) && composer().getValue().equals(QUEUED.getFirst()),
                        "The oldest multiline entry did not open in the queue editor");
                requireQueue(List.of(LONG));
                require(press(chat, InputConstants.KEY_ESCAPE) && composer().getValue().equals(DRAFT),
                        "Leaving the queue editor did not restore the draft");
                requireQueue(List.of(LONG));
                require(press(chat, InputConstants.KEY_ESCAPE) && client.gui.screen() == null,
                        "Could not leave the queue in passive chat");
                delay = 9;
            }
            case 26 -> {
                require(model.requests == 1, "Fading chat sent a queued message");
                requireQueue(List.of(LONG));
                choiceSnapshot(client, capture, "queue-passive", false, false);
            }
            case 27 -> {
                model.answer();
            }
            case 28 -> {
                if (model.requests == 1) {
                    return false;
                }
                require(model.requests == 2 && LONG.equals(model.input),
                        "The queue did not preserve its remaining entry");
                requireQueue(List.of());
                model.answer();
            }
            case 29 -> {
                if (root.busy()) {
                    return false;
                }
                require(root.draft().equals(DRAFT), "Queue activity overwrote the ordinary draft");
                var book = root.conversations();
                book.create();
                stopChat = book.active();
                require(stopChat != root && stopChat != other, "Could not create the stop receipt chat");
                client.gui.setScreen(chat);
                stopActivity = new StopActivity(stopChat);
                var server = client.getSingleplayerServer();
                stopReceiver = server.submit(() -> stopActivity.install(server));
            }
            case 30 -> {
                if (!stopReceiver.isDone() || !stopChat.ready() || !stopChat.siteReadable()
                        || !stopChat.selectionReady() || !(chat.getFocused() instanceof EditBox)) {
                    return false;
                }
                stopReceiver.join();
                submit(STOP);
            }
            case 31 -> {
                if (!stopChat.busy() || stopChat.lines().stream().noneMatch(AtelierScreen.Line::player)) {
                    return false;
                }
                chat.tick();
                click(chat, "atelier.stop");
            }
            case 32 -> {
                if (!stopActivity.check(key -> FeedbackWindows.showsChatActivity(chat, key))) {
                    return false;
                }
                stopRestore = client.getSingleplayerServer().submit(stopReceiver.join());
            }
            case 33 -> {
                if (!stopRestore.isDone()) {
                    return false;
                }
                stopRestore.join();
                var book = root.conversations();
                book.select(root);
                require(book.remove(stopChat), "Could not remove the stop receipt chat");
                chat.onClose();
                return true;
            }
            default -> throw new AssertionError(step);
        }
        step++;
        waited = 0;
        return false;
    }

    private static void pressF1(Minecraft client) {
        var event = key(InputConstants.KEY_F1);
        long window = client.getWindow().handle();
        client.keyboardHandler.keyPress(window, InputConstants.PRESS, event);
        client.keyboardHandler.keyPress(window, InputConstants.RELEASE, event);
    }

    private void choiceSnapshot(Minecraft client, Consumer<String> capture, String name, boolean activeChoice,
            boolean otherChoice) {
        choiceSnapshot(client, capture, name, activeChoice, otherChoice, true);
    }

    private void choiceSnapshot(Minecraft client, Consumer<String> capture, String name, boolean activeChoice,
            boolean otherChoice, boolean panelVisible) {
        boolean f1 = client.gui.hud.isHidden();
        int width = client.getWindow().getGuiScaledWidth();
        int height = client.getWindow().getGuiScaledHeight();
        int right;
        int top;
        if (client.gui.screen() == chat) {
            var close = button(chat, "screen.atelier.close");
            require(close != null, "The focused chat was not visible");
            right = close.getX() + close.getWidth() + 10;
            top = close.getY() - 6;
        } else {
            var frame = root.workspace().chatBounds(width, height);
            require(client.gui.screen() == null && frame != null, "The passive chat was not visible");
            right = frame.right();
            top = frame.top();
        }

        capture.accept("conversation-" + name);
        var done = new CompletableFuture<Void>();
        frameCheck = done;
        Screenshot.takeScreenshot(client.gameRenderer.mainRenderTarget(), image -> {
            try (image) {
                int rim = pixel(image, width, height, right - 40, top + 2);
                int red = rim >>> 16 & 255;
                int green = rim >>> 8 & 255;
                int blue = rim & 255;
                require((red > 210 && green > 135 && red - blue > 90) == activeChoice,
                        "Unexpected current-conversation rim in " + name);
                int header = pixel(image, width, height, right - 10, top + 5);
                int diamond = pixel(image, width, height, right - 7, top + 7);
                int corner = pixel(image, width, height, right - 10, top + 2);
                require(blueMark(diamond, header) == (otherChoice && activeChoice)
                        && blueMark(corner, header) == (otherChoice && !activeChoice),
                        "Unexpected other-conversation mark in " + name);
                if (f1) {
                    int canvas = pixel(image, width, height, right - 5, top + 34);
                    int sky = pixel(image, width, height, right + 3, top + 34);
                    int contrast = brightness(sky) - brightness(canvas);
                    require(panelVisible ? contrast > 90 : Math.abs(contrast) < 40,
                            "Unexpected passive chat background in " + name + ": contrast " + contrast);
                }
                done.complete(null);
            } catch (RuntimeException | AssertionError failure) {
                done.completeExceptionally(failure);
            }
        });
    }

    private static boolean blueMark(int mark, int backdrop) {
        int blue = mark & 255;
        return blue > 125 && blue - (mark >>> 16 & 255) > 40 && blue - (backdrop & 255) > 20;
    }

    private static int brightness(int color) {
        return (color >>> 16 & 255) + (color >>> 8 & 255) + (color & 255);
    }

    private static int pixel(NativeImage image, int width, int height, int x, int y) {
        return image.getPixel((int) ((x + .5) * image.getWidth() / width),
                (int) ((y + .5) * image.getHeight() / height));
    }

    private static CompletableFuture<JsonObject> question(AtelierSession session, String title, String choice) {
        var args = new JsonObject();
        args.addProperty("op", "ask");
        args.addProperty("question", title);
        var choices = new JsonArray();
        choices.add(choice);
        choices.add("暂不修改");
        args.add("choices", choices);
        return session.team().call(null, args);
    }

    private void requireQueue(List<String> expected) {
        var actual = root.queued().stream().map(AtelierScreen.Line::text).toList();
        require(actual.equals(expected), "Pending message count changed: expected " + expected.size() + ", got "
                + actual.size());
    }

    private EditBox composer() {
        require(chat.getFocused() instanceof EditBox, "The chat composer was not focused");
        return (EditBox) chat.getFocused();
    }

    private void submit(String text) {
        composer().setValue(text);
        require(press(chat, InputConstants.KEY_RETURN) && composer().getValue().isEmpty(),
                "Chat input was not accepted");
    }

    private static Button button(Screen screen, String key) {
        String label = Component.translatable(key).getString();
        return screen.children().stream().filter(Button.class::isInstance).map(Button.class::cast)
                .filter(button -> button.visible && button.getMessage().getString().equals(label)).findFirst()
                .orElse(null);
    }

    private static void click(Screen screen, String key) {
        var target = button(screen, key);
        require(target != null && target.active && click(screen, target), "Could not click " + key);
    }

    private static boolean click(Screen screen, Button target) {
        var event = new MouseButtonEvent(target.getX() + target.getWidth() / 2.0,
                target.getY() + target.getHeight() / 2.0, new MouseButtonInfo(InputConstants.MOUSE_BUTTON_LEFT, 0));
        boolean handled = screen.mouseClicked(event, false);
        screen.mouseReleased(event);
        return handled;
    }

    private static boolean press(Screen screen, int scan) {
        return screen.keyPressed(key(scan));
    }

    private static KeyEvent key(int scan) {
        return new KeyEvent(scan, SDLKeyboard.SDL_GetKeyFromScancode(scan, (short) 0, true), 0);
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private enum StopReport {
        STOPPING("stopping"),
        UNRESOLVED("unresolved"),
        TIMEOUT("stopping"),
        PARTIAL("stopped"),
        CONFIRMED("stopped");

        final String phase;

        StopReport(String phase) {
            this.phase = phase;
        }
    }

    // Answer only this conversation's stop and status requests through the real Fabric connection.
    private static final class StopActivity {
        private static final List<StopReport> CASES = List.of(StopReport.STOPPING, StopReport.UNRESOLVED,
                StopReport.TIMEOUT, StopReport.PARTIAL);
        private final AtelierSession session;
        private final String scope;
        private final String action = UUID.randomUUID().toString();
        private final CompletableFuture<Void> showRequested = new CompletableFuture<>();
        private volatile StopReport reply = StopReport.STOPPING;
        private volatile boolean pageRequested;
        private long pageSequence;
        private int index;
        private boolean expired;

        StopActivity(AtelierSession session) {
            this.session = session;
            scope = session.scope;
        }

        @SuppressWarnings("unchecked")
        Runnable install(MinecraftServer server) {
            var connection = server.getPlayerList().getPlayers().getFirst().connection;
            var type = AtelierPackets.REQUEST_TYPE;
            var original = (ServerPlayNetworking.PlayPayloadHandler<AtelierPackets.Request>) ServerPlayNetworking
                    .unregisterReceiver(connection, type.id());
            require(original != null, "Missing Atelier request receiver");
            ServerPlayNetworking.registerReceiver(connection, type, (packet, handler) -> {
                var args = JsonParser.parseString(packet.arguments()).getAsJsonObject();
                var response = response(packet, args);
                if (response == null) {
                    original.receive(packet, handler);
                } else {
                    var payload = new AtelierPackets.Reply(packet.id(), response.toString());
                    if (showRequested.isDone()) {
                        ServerPlayNetworking.send(handler.player(), payload);
                    } else {
                        showRequested.thenRun(() -> server.execute(() -> ServerPlayNetworking.send(handler.player(),
                                payload)));
                    }
                }
            });
            return () -> {
                ServerPlayNetworking.unregisterReceiver(connection, type.id());
                ServerPlayNetworking.registerReceiver(connection, type, original);
            };
        }

        private JsonObject response(AtelierPackets.Request packet, JsonObject args) {
            if (!scope.equals(Values.text(args, "conversation", ""))) {
                return null;
            }
            if (packet.tool().equals("receipt_lookup") && args.get("sequence").getAsLong() == pageSequence) {
                require(Values.integer(args, "offset", 0, 0, Integer.MAX_VALUE) == 1,
                        "The stop receipt did not request its missing page");
                pageRequested = true;
                var unavailable = new JsonObject();
                unavailable.addProperty("receiptUnavailable", true);
                return unavailable;
            }
            if (!packet.tool().equals("atelier_action")) {
                return null;
            }
            var current = reply;
            var row = new JsonObject();
            row.addProperty("action", action);
            row.addProperty("phase", current.phase);
            row.addProperty("changed", 7);
            row.addProperty("unconfirmed", current.phase.equals("stopped") ? 0 : 1);
            return switch (Values.text(args, "op", "")) {
                case "status" -> action.equals(Values.text(args, "action", "")) ? row : null;
                case "stop" -> {
                    if (!"player".equals(Values.text(args, "stopSource", ""))) {
                        yield null;
                    }
                    var actions = new JsonArray();
                    actions.add(row);
                    var receipt = new JsonObject();
                    receipt.add("actions", actions);
                    if (current == StopReport.PARTIAL) {
                        pageSequence = packet.id();
                        receipt.addProperty("receiptSequence", pageSequence);
                        receipt.addProperty("actionNextOffset", 1);
                        receipt.addProperty("actionTotal", 2);
                    }
                    yield receipt;
                }
                default -> null;
            };
        }

        boolean check(Predicate<String> shown) {
            if (!showRequested.isDone()) {
                if (shown.test("atelier.stopping")) {
                    showRequested.complete(null);
                }
                return false;
            }
            var receipt = (JsonObject) field(AtelierSession.class, session, "lastStop");
            var actions = receipt == null ? null : receipt.getAsJsonArray("actions");
            if (actions == null || actions.size() != 1) {
                return false;
            }
            var row = actions.get(0).getAsJsonObject();
            if (!action.equals(Values.text(row, "action", "")) || !reply.phase.equals(Values.text(row, "phase", ""))) {
                return false;
            }
            if (reply == StopReport.CONFIRMED) {
                if (!"confirmed".equals(Values.text(receipt, "state", "")) || !shown.test("atelier.paused")) {
                    return false;
                }
                assertNoBubble();
                if (++index == CASES.size()) {
                    return true;
                }
                reply = CASES.get(index);
                session.interrupt();
                return false;
            }
            if ((reply == StopReport.PARTIAL && (!pageRequested || !Values.flag(receipt, "receiptIncomplete", false)))
                    || (expired && !Values.flag(row, "observationEnded", false)) || !shown.test("atelier.unknown")) {
                return false;
            }
            assertNoBubble();
            if (reply == StopReport.TIMEOUT && !expired) {
                expired = true;
                endObservation();
                return false;
            }
            boolean observeAgain = reply == StopReport.PARTIAL || reply == StopReport.TIMEOUT;
            expired = false;
            reply = StopReport.CONFIRMED;
            if (observeAgain) {
                // These observations cannot confirm themselves. A complete stop receipt replaces them.
                session.interrupt();
            }
            return false;
        }

        private void assertNoBubble() {
            String stopped = Component.translatable("atelier.stopped", 7, 0).getString();
            String outstanding = Component.translatable("atelier.stopped", 7, 1).getString();
            require(session.lines().stream().anyMatch(AtelierScreen.Line::player)
                    && session.lines().stream().noneMatch(line -> line.author().equals("Atelier")
                            && (line.text().contains(stopped) || line.text().contains(outstanding))),
                    "The stop changed the non-empty history or inserted an Atelier statistics bubble");
        }

        private void endObservation() {
            try {
                var check = ServerLink.class.getDeclaredMethod("checkStopped", long.class);
                check.setAccessible(true);
                check.invoke(session.link(), Long.MAX_VALUE);
            } catch (ReflectiveOperationException failure) {
                throw new AssertionError("Could not advance the stop observation clock", failure);
            }
        }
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

    private static final class Fixture implements ModelConnection {
        private int requests;
        private String input;
        private CompletableFuture<JsonObject> reply;

        @Override
        public String provider() {
            return "Chat probe";
        }

        @Override
        public ModelConnection fork() {
            return new Fixture();
        }

        @Override
        public CompletableFuture<JsonObject> complete(JsonArray history) {
            var last = history.asList().getLast().getAsJsonObject();
            input = Values.text(JsonParser.parseString(last.get("content").getAsString()).getAsJsonObject(), "text",
                    "");
            requests++;
            return reply = new CompletableFuture<>();
        }

        void answer() {
            var message = new JsonObject();
            message.addProperty("role", "assistant");
            message.addProperty("content", "已收到");
            require(reply.complete(message), "The fixture had no pending model request");
        }

        @Override
        public void close() {
            if (reply != null) {
                reply.cancel(false);
            }
        }
    }
}
