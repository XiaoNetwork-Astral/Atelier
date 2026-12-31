package me.bluefunny.atelier.client.ui;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Function;
import java.util.function.Supplier;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.moulberry.axiom.Axiom;
import com.moulberry.axiom.buildertools.BuilderToolManager;
import com.moulberry.axiom.screen.AxiomIntroductionScreen;
import com.moulberry.axiom.screen.SwitchBuilderToolScreen;
import com.sun.net.httpserver.HttpServer;

import org.lwjgl.glfw.GLFW;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.world.level.block.Blocks;

import me.bluefunny.atelier.bridge.PrivateFile;
import me.bluefunny.atelier.client.Anchors.Permission;
import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.AtelierSession;
import me.bluefunny.atelier.client.ConversationTest;
import me.bluefunny.atelier.client.HistoryProbe;
import me.bluefunny.atelier.client.PlacementPresets;
import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.protocol.AccountQuota;
import me.bluefunny.atelier.protocol.ApiOptions;
import me.bluefunny.atelier.protocol.ApiProfile;
import me.bluefunny.atelier.protocol.HttpMcp;
import me.bluefunny.atelier.protocol.ModelChoice;
import me.bluefunny.atelier.subscription.PlanInference;
import me.bluefunny.atelier.subscription.SignIn;

public final class ConnectionScreenTest {
    private static final Logger LOGGER = LoggerFactory.getLogger("Atelier");
    private static final String FIXTURE_API_KEY = "synthetic-test-value";
    private static final URI FIXTURE_API = URI.create("http://127.0.0.1:1234/v1?fixture=1");
    private static final String PREFERRED_MODEL = "fixture-preferred";
    private static final String PREFERRED_EFFORT = "high";

    private ConnectionScreenTest() {
    }

    public static void prepare() {
        var state = AtelierClient.session().workspace();
        state.set("tips.off", true);
        state.set("intro", true);
        state.set("closeOnEscape", false);
    }

    public static void introduction(ClientGameTestContext context) {
        // A fresh client's introduction can arrive after the server grants build permission.
        context.waitFor(
                c -> c.screen instanceof AxiomIntroductionScreen || Axiom.configuration.internal.shownIntroduction,
                120);
        context.runOnClient(client -> {
            if (!(client.screen instanceof AxiomIntroductionScreen)) {
                client.setScreen(new AxiomIntroductionScreen());
            }

            for (int i = 0; i < 3; i++) {
                navigate(client, CommonComponents.GUI_CONTINUE);
                require(client.screen instanceof AxiomIntroductionScreen, "Axiom settings skipped");
            }
        });
        context.waitTicks(3);
        context.takeScreenshot("atelier-axiom-keys");
        context.runOnClient(client -> {
            AtelierClient.session().workspace().set("intro", false);
            navigate(client, CommonComponents.GUI_CONTINUE);
            require(client.screen instanceof AxiomIntroductionScreen, "Atelier intercepted Axiom");
            client.screen.onClose();
        });

        context.waitForScreen(GuideScreen.class);
        for (int i = 0; i < 7; i++) {
            context.waitTick();
            context.takeScreenshot("atelier-turn-" + i);
        }

        context.runOnClient(client -> navigate(client, CommonComponents.GUI_CONTINUE));
        context.waitTicks(7);
        context.takeScreenshot("atelier-setup-choice");
        context.runOnClient(client -> {
            resize(client);
            press(client, "atelier.setup");
            require(client.screen instanceof ConnectionScreen, "No setup from introduction");
            client.screen.onClose();
            require(client.screen instanceof GuideScreen, "Leaving settings lost the guide");
            press(client, "atelier.guide.later");
        });

        context.waitTicks(7);
        context.takeScreenshot("atelier-guide-request");
        context.runOnClient(client -> {
            require(!AtelierClient.session().connected(), "Later started a connection");
            navigate(client, CommonComponents.GUI_CONTINUE);
        });
        context.waitTicks(7);
        context.takeScreenshot("atelier-guide-review");
        context.runOnClient(client -> {
            navigate(client, CommonComponents.GUI_DONE);
            require(client.screen == null && !AtelierClient.session().connected(), "Skip opened a connection");
            client.setScreen(new AxiomIntroductionScreen());
            navigate(client, CommonComponents.GUI_CANCEL);
            require(client.screen == null, "Axiom cancel opened another guide");
        });

        context.waitTicks(4);
        context.runOnClient(client -> {
            require(client.screen == null, "Unsolicited guide after cancel");
            client.player.connection.sendCommand("atelierintro");
        });
        context.waitForScreen(GuideScreen.class);
        context.runOnClient(client -> {
            client.screen.onClose();
            AtelierClient.session().workspace().set("tips.off", true);
        });

        if (Boolean.getBoolean("atelier.test.regions")) {
            TutorialChecks.run(context);
        }
    }

    private static void navigate(Minecraft client, Component action) {
        for (var child : client.screen.children()) {
            if (child instanceof Button button && button.active && button.visible
                    && button.getMessage().equals(action)) {
                button.onPress();
                return;
            }
        }

        throw new AssertionError("Missing guide action " + action);
    }

    public static void invalidThread(ClientGameTestContext context, int port) {
        var session = AtelierClient.session();
        context.runOnClient(client -> {
            client.setScreen(new AtelierScreen(session, session.anchors()));
            client.setScreen(new ConnectionScreen(client.screen, session, null,
                    Path.of(System.getProperty("atelier.test.jar"))));
            session.workspace().selectMode(AtelierSession.Mode.CODEX);

            try {
                session.connectCodex(URI.create("ws://127.0.0.1:" + port), "invalid-test-id",
                        Path.of(System.getProperty("atelier.test.jar")));
            } catch (IOException error) {
                throw new AssertionError(error);
            }
        });
        context.waitFor(client -> session.activeMode() == null, 300);
        context.waitTicks(7);
        context.takeScreenshot("atelier-codex-invalid");
        context.runOnClient(client -> {
            require(session.connectionFailure() != null && !session.connecting(), "Missing failed attachment status");
            require(!visibleButton(client, "atelier.codex.attach") && reveal(client, "atelier.codex.retry").active,
                    "Retry unavailable");
            client.setScreen(null);
        });
    }

    public static void dragSettings(Minecraft client) {
        press(client, "atelier.conversation.settings");
        var screen = (ConversationSettings) client.screen;
        var bounds = screen.find(AtelierScreen.class).bounds(client.screen.width, client.screen.height);
        int x = bounds.left() + 45;
        int y = bounds.top() + 12;
        var field = field(client, "atelier.conversation.name");
        String before = field.getValue();
        require(!reveal(client, "atelier.settings.save_short").active, "A clean form could be saved");
        field.setValue("draft");
        int oldX = field.getX();
        int distance = bounds.left() >= 8 ? -4 : 4;
        screen.mouseClicked(x, y, 0);
        screen.mouseDragged(x + distance, y, 0, distance, 0);
        screen.mouseReleased(x + distance, y, 0);
        require(client.screen == screen && field.getX() == oldX + distance && field.getValue().equals("draft")
                && reveal(client, "atelier.settings.save_short").active, "Moving chat closed settings or lost edits");
        field.setValue(before);
        require(!reveal(client, "atelier.settings.save_short").active, "Reverting a dragged form still allowed saving");
        screen.onClose();
    }

    public static void checkCodexModels(ClientGameTestContext context) {
        LayoutChecks.quota();
        var session = AtelierClient.session();
        int addedSelection = context.computeOnClient(client -> {
            var anchors = session.anchors();
            int selection = 0;
            if (!anchors.hasSelection()) {
                require(anchors.add(client.player.blockPosition()), "Could not create a selection for Codex");
                selection = anchors.lastId();
            }

            client.setScreen(new AtelierScreen(session, anchors));
            return selection;
        });
        context.waitTicks(7);
        context.takeScreenshot("atelier-codex-connected");
        var hover = context.computeOnClient(c -> {
            var chat = (AtelierScreen) c.screen;
            var bounds = chat.bounds(chat.width, chat.height);

            try {
                var field = AtelierSession.class.getDeclaredField("quota");
                field.setAccessible(true);
                var quota = (AccountQuota) field.get(session);
                quota.clear();
                var reply = JsonParser.parseString("""
                        {"rateLimits":{"primary":{"usedPercent":23,"windowDurationMins":300},
                                       "secondary":{"usedPercent":45,"windowDurationMins":10080}}}
                        """).getAsJsonObject();
                quota.tick(session.codexModels().model(), session.connectedThread(), System.currentTimeMillis() / 1000,
                        Runnable::run,
                        (method, params) -> CompletableFuture.completedFuture(reply));
                var windows = session.allowance();
                require(windows.size() == 2 && CodexScreen.remaining(windows, 0).getString().contains("77%")
                        && CodexScreen.remaining(windows, 1).getString().contains("55%"), "Missing quota period");
                require(!CodexScreen.remaining(windows.subList(1, 2), 0).getString().contains("%")
                        && CodexScreen.remaining(windows.subList(1, 2), 1).getString().contains("55%"),
                        "Missing period shifted into the other ring");
                var center = AtelierScreen.class.getDeclaredField("quotaX");
                center.setAccessible(true);
                int x = center.getInt(chat);
                require(x > bounds.left() && x < bounds.left() + bounds.width(), "Quota ring outside chat");

                double scale = c.getWindow().getGuiScale();
                return new double[]{x * scale, (bounds.top() + Panel.HEADER / 2) * scale};
            } catch (ReflectiveOperationException failure) {
                throw new AssertionError(failure);
            }
        });
        context.getInput().setCursorPos(hover[0], hover[1]);
        context.waitTicks(4);
        context.takeScreenshot("atelier-quota-both");
        context.getInput().setCursorPos(0, 0);
        context.runOnClient(ConnectionScreenTest::dragSettings);
        context.runOnClient(client -> {
            press(client, "screen.atelier.connections");
        });

        context.waitTicks(7);
        context.takeScreenshot("atelier-codex-home");
        context.runOnClient(client -> {
            press(client, "atelier.model.settings");
            LayoutChecks.models(client);
            require(visibleButton(client, "atelier.model") && visibleButton(client, "atelier.effort"),
                    "Missing model and effort selectors");
        });
        context.waitTicks(7);
        context.takeScreenshot("atelier-model-defaults");
        context.runOnClient(client -> {
            var settings = session.codexModels();
            var target = settings.catalog().stream().filter(item -> item.efforts().contains("high")).findFirst()
                    .orElseThrow();
            press(client, "atelier.model");
            client.screen.children().stream()
                    .filter(child -> child instanceof Button b && b.active
                            && b.getMessage().getString().equals(target.display()))
                    .map(Button.class::cast).findFirst().orElseThrow().onPress();
            press(client, "atelier.effort");
            press(client, "high");
            LayoutChecks.models(client);
            require(!session.workspace().defaults(AtelierSession.Mode.CODEX, "", "").effort().equals("high"),
                    "Editing a default committed it before Apply");
            press(client, "atelier.apply");

            var defaults = session.workspace().defaults(AtelierSession.Mode.CODEX, "", "");
            require(defaults.model().equals(target.id()) && defaults.effort().equals("high"), "Default not saved");
            require(!settings.effort().equals("high"), "Default leaked to attached thread");
            client.screen.onClose();
            client.screen.onClose();
            press(client, "atelier.conversation.settings");
            LayoutChecks.models(client);
            press(client, "atelier.subscription.reload_models");
        });

        context.waitFor(c -> !session.codexModels().loading() && c.screen.children().stream()
                .anyMatch(widget -> widget instanceof Button b && b.active
                        && b.getMessage().equals(Component.translatable("atelier.reload_tier"))),
                600);
        context.waitTicks(5);
        context.takeScreenshot("atelier-model-conversation");
        context.runOnClient(client -> {
            var screen = client.screen;
            int width = screen.width;
            int height = screen.height;
            screen.resize(client, 320, 180);
            LayoutChecks.models(client);
            screen.resize(client, 1024, 540);
            LayoutChecks.models(client);
            screen.resize(client, width, height);
            require(!reveal(client, "atelier.settings.save_short").active, "Refreshing made the clean form savable");
            press(client, "atelier.reload_tier");
        });
        context.waitFor(c -> !session.codexModels().loading() && c.screen.children().stream()
                .anyMatch(widget -> widget instanceof Button b && b.active
                        && b.getMessage().equals(Component.translatable("atelier.reload_tier"))),
                600);
        context.runOnClient(client -> {
            var settings = session.codexModels();
            var target = settings.catalog().stream().filter(item -> item.efforts().contains("high")).findFirst()
                    .orElseThrow();
            press(client, "atelier.model");
            client.screen.children().stream().filter(child -> child instanceof Button b && b.active
                    && b.getMessage().getString().equals(target.display())).map(Button.class::cast).findFirst()
                    .orElseThrow().onPress();
            press(client, "atelier.effort");
            press(client, "high");
            press(client, "atelier.service_tier");
            press(client, "default");
            LayoutChecks.models(client);
            press(client, "atelier.settings.save_short");
            require(settings.tier().equals("default"), "Standard speed override was not applied");
            require(settings.model().equals(target.id()) && settings.effort().equals("high"), "Selection not applied");

            press(client, "atelier.conversation.settings");
            require(!reveal(client, "atelier.settings.save_short").active, "The saved Codex form reopened dirty");
            press(client, "atelier.service_tier");
            press(client, "atelier.model.auto");
            require(reveal(client, "atelier.settings.save_short").active && settings.tier().equals("default"),
                    "A pending tier-only edit did not enable Save or was already applied");
            press(client, "atelier.service_tier");
            press(client, "default");
            require(!reveal(client, "atelier.settings.save_short").active, "Reverting the tier still allowed saving");
            client.screen.onClose();
        });

        context.waitTicks(7);
        context.takeScreenshot("atelier-codex-settings");
        context.runOnClient(client -> {
            client.setScreen(null);
            if (addedSelection != 0) {
                var anchors = session.anchors();
                anchors.remove(anchors.managed().indexOf(anchors.find(addedSelection)));
            }
        });
        LayoutChecks.opticalAlignment();
    }

    public static void schedule(ClientGameTestContext context) {
        var session = AtelierClient.session();
        var chat = context.computeOnClient(c -> {
            var messages = session.lines();
            require(messages.getLast().status().equals("plan")
                    && !messages.get(messages.size() - 2).status().equals("plan"), "Missing or repeated task card");
            session.workspace().sidebars(false, false);
            session.draft("准备补充的消息");
            var screen = new AtelierScreen(session, session.anchors());
            c.setScreen(screen);
            return screen;
        });

        context.waitTicks(6);
        context.takeScreenshot("atelier-task-card");
        context.runOnClient(c -> {
            Button progress = c.screen.children().stream().filter(TaskScreen.Progress.class::isInstance)
                    .map(Button.class::cast).findFirst().orElseThrow();
            var input = c.screen.children().stream().filter(EditBox.class::isInstance).map(EditBox.class::cast)
                    .findFirst().orElseThrow();
            require(progress.getY() + progress.getHeight() <= input.getY()
                    && progress.getY() >= input.getY() - 24, "Progress misplaced");

            for (int y = 0; y < progress.getY(); y++) {
                var hit = chat.eventAt(y);
                if (hit != null && "plan".equals(hit.status())) {
                    require(chat.mouseClicked(progress.getX() + 42, y + 2, 0), "Task card click was ignored");
                    return;
                }
            }

            throw new AssertionError("Task summary not visible");
        });
        for (int frame = 0; frame < 3; frame++) {
            context.waitTick();
            context.takeScreenshot("atelier-motion-sidebar-" + frame);
        }

        context.waitTicks(4);
        context.takeScreenshot("atelier-task-sidebar");
        context.runOnClient(c -> {
            require(c.screen == chat && !visibleButton(c, "atelier.agent.main")
                    && visibleButton(c, "atelier.agent.tab"), "Task details replaced the chat");
            clickTab(c, "atelier.agent.tab");
            require(visibleButton(c, "atelier.agent.main"), "Agent tab did not switch");
            clickTab(c, "atelier.task.tab");
            require(!visibleButton(c, "atelier.agent.main"), "Task tab did not switch");
            clickTab(c, "atelier.agent.tab");
            press(c, "atelier.task.title");
            require(!visibleButton(c, "atelier.agent.main") && c.screen == chat
                    && session.draft().equals("准备补充的消息"), "Opening task progress discarded input");
            press(c, "atelier.agents");
            press(c, "atelier.design.manual");
        });

        context.waitTicks(6);
        context.runOnClient(c -> {
            require(chat.menuOpen() && visibleButton(c, "atelier.design.automatic"),
                    "Sidebar animation closed the permission menu");
            chat.keyPressed(GLFW.GLFW_KEY_ESCAPE, 0, 0);
            require(!chat.menuOpen() && c.screen == chat && !session.design().automatic(),
                    "Dismissing a moving menu changed the selection or closed chat");
            session.draft("");
            session.workspace().sidebars(true, false);
            c.setScreen(null);
        });
    }

    public static void startTour(ClientGameTestContext context) {
        context.runOnClient(client -> {
            var session = AtelierClient.session();
            client.setScreen(new GuideScreen(session));
            navigate(client, CommonComponents.GUI_CONTINUE);
            press(client, "atelier.tab.ai");
            client.screen.onClose();
            require(client.screen instanceof GuideScreen, "Connected settings did not return to guide");
            navigate(client, CommonComponents.GUI_CONTINUE);
        });

        context.waitTicks(7);
        context.takeScreenshot("atelier-merged-chat");
        context.runOnClient(client -> {
            navigate(client, CommonComponents.GUI_CONTINUE);
            require(visibleButton(client, "gui.back") && visibleButton(client, "gui.done")
                    && client.screen.children().stream().filter(Button.class::isInstance).count() == 2,
                    "Review should only offer back and done");
        });
        context.waitTicks(7);
        context.takeScreenshot("atelier-merged-review");
        context.runOnClient(client -> {
            navigate(client, CommonComponents.GUI_DONE);
            require(client.screen instanceof AtelierScreen && AtelierClient.session().workspace().flag("intro"),
                    "Integrated guide did not finish on chat");
            client.screen.onClose();
        });

        context.getInput().pressKey(binding(context, "key.axiom_atelier.open"));
        context.waitForScreen(AtelierScreen.class);
        context.waitTicks(7);
        context.runOnClient(client -> {
            require(visibleButton(client, "screen.atelier.send") && !visibleButton(client, "atelier.stop"),
                    "Idle chat should only show send");
            press(client, "atelier.design.manual");
        });

        context.waitTicks(4);
        context.takeScreenshot("atelier-mode-menu");
        context.runOnClient(client -> {
            client.screen.keyPressed(GLFW.GLFW_KEY_ESCAPE, 0, 0);
            require(client.screen instanceof AtelierScreen && !AtelierClient.session().design().automatic(),
                    "Esc should only dismiss the mode menu");
        });
        context.getInput().holdControl();

        try {
            context.getInput().pressKey(GLFW.GLFW_KEY_I);
            context.waitForScreen(SelectionScreen.class);
        } finally {
            context.getInput().releaseControl();
        }

        context.runOnClient(client -> {
            press(client, "atelier.insert");
            require(!AtelierClient.session().draft().isEmpty(), "Selection reference not inserted");
            field(client, "screen.atelier.input").setValue("");
        });
    }

    public static void visitFirst(Minecraft client) {
        client.setScreen(new SelectionScreen(null, AtelierClient.session().anchors(), null));
        press(client, "atelier.jump");
    }

    public static KeyMapping binding(ClientGameTestContext context, String name) {
        return context.computeOnClient(c -> Arrays.stream(c.options.keyMappings)
                .filter(key -> key.getName().equals(name)).findFirst().orElseThrow());
    }

    private static void slide(Minecraft c, int from, int to) {
        var slider = c.screen.children().stream().filter(PermissionSlider.class::isInstance)
                .map(PermissionSlider.class::cast).findFirst().orElseThrow();
        int left = slider.getX() + slider.getWidth() / 6;
        int y = slider.getY() + 10;
        int x = left + slider.getWidth() * from / 3;
        int end = left + slider.getWidth() * to / 3;
        require(c.screen.mouseClicked(x, y, 0), "Permission control not clickable");
        c.screen.mouseDragged(end, y, 0, end - x, 0);
        c.screen.mouseReleased(end, y, 0);
    }

    public static void stackedPages(ClientGameTestContext context) {
        var page = context.computeOnClient(c -> (ConversationManager) c.screen);
        var chat = context.computeOnClient(c -> page.find(AtelierScreen.class));
        context.runOnClient(c -> {
            c.options.guiScale().set(1);
            c.resizeDisplay();
            page.mouseClicked(0, 0, 0);
        });
        context.waitFor(c -> c.screen == null, 40);
        context.getInput().pressKey(binding(context, "key.atelier.manage"));
        context.waitFor(c -> c.screen instanceof SelectionScreen, 40);
        var front = context.computeOnClient(c -> (Window) c.screen);
        context.waitTicks(9);
        context.runOnClient(c -> {
            require(front.activePage() == page && chat.activePage() == page, "Lost embedded manager");
            var body = page.frameBounds();
            LayoutChecks.drag(front, body.left() + body.width() / 2, body.top() + 24);
            LayoutChecks.partialOverlap(front, page);
        });
        context.takeScreenshot("atelier-session-floating");
        context.runOnClient(c -> {
            c.options.guiScale().set(2);
            c.resizeDisplay();
            front.hideForHud();
        });

        for (int frame = 0; frame < 4; frame++) {
            context.waitTick();
            context.takeScreenshot("atelier-session-fade-" + frame);
        }
        context.waitTicks(5);
        var workspace = AtelierClient.session().workspace();
        context.runOnClient(c -> require(c.screen == null && front.activePage() == page && chat.activePage() == page
                && workspace.hudWindows(c) == front, "Fading a stacked selection panel lost its manager or HUD"));
        context.takeScreenshot("atelier-session-overlap");
        context.getInput().pressKey(binding(context, "key.atelier.focus"));
        context.waitFor(c -> c.screen == front, 40);
        context.runOnClient(c -> c.options.hideGui = true);
        context.waitFor(c -> c.screen == null, 40);
        context.runOnClient(c -> require(workspace.hudWindows(c) == null, "F1 left the ordinary window HUD visible"));

        for (var key : List.of("key.atelier.focus", "key.axiom_atelier.open", "key.atelier.manage")) {
            context.getInput().pressKey(binding(context, key));
        }
        context.waitTicks(4);
        context.runOnClient(c -> c.options.hideGui = false);
        context.waitTicks(4);
        context.runOnClient(c -> require(c.screen == null && workspace.hudWindows(c) == front,
                "Executed a deferred F1 shortcut or lost the passive workspace"));
        context.getInput().pressKey(binding(context, "key.atelier.focus"));
        context.waitFor(c -> c.screen == front, 40);
        context.runOnClient(c -> {
            require(front.activePage() == page, "Focus lost the active page");
            front.keyPressed(GLFW.GLFW_KEY_ESCAPE, 0, 0);
            require(c.screen == page, "Lost manager when closing selection list");
            page.mouseClicked(0, 0, 0);
        });

        context.getInput().pressKey(binding(context, "key.axiom_atelier.open"));
        context.waitFor(c -> c.screen == chat && chat.activePage() == null, 40);
        context.runOnClient(c -> {
            c.options.guiScale().set(2);
            c.resizeDisplay();
        });
        context.waitTicks(8);
        context.runOnClient(c -> press(c, "atelier.conversation.manage"));
    }

    public static void inspectNearby(ClientGameTestContext context) {
        context.getInput().pressKey(GLFW.GLFW_KEY_K);
        context.waitForScreen(SelectionDetails.class);
        context.waitTicks(8);
        context.takeScreenshot("atelier-nearby");
        context.runOnClient(client -> {
            var anchors = AtelierClient.session().anchors();
            require(!anchors.hasHidden(), "Opening details changed access");
            slide(client, 1, 2);
            require(anchors.hasHidden(), "Private toggle failed");
            slide(client, 2, 1);
            require(!anchors.hasHidden(), "Private toggle could not be undone");
            client.screen.onClose();
        });
    }

    public static void through(ClientGameTestContext context, boolean value) {
        context.runOnClient(c -> AtelierClient.session().workspace().set("throughBlocks", value));
    }

    public static void approve(ClientGameTestContext context, String name) {
        context.runOnClient(c -> {
            AtelierControls.manage(c, AtelierClient.session().anchors());
            press(c, name);
            require(c.screen instanceof SelectionDetails, "No approval details");
        });
        context.waitTicks(7);
        context.takeScreenshot("atelier-approve-" + name);
        context.runOnClient(c -> {
            slide(c, 0, 1);
            c.screen.onClose();
            c.screen.onClose();
        });
    }

    public static void stop(Minecraft client) {
        require(!visibleButton(client, "screen.atelier.send"), "Send and stop visible at the same time");
        press(client, "atelier.stop");
    }

    public static void connectOrdinary(Minecraft client) {
        resize(client);
        press(client, "screen.atelier.connections");
        require(client.screen instanceof ConnectionScreen, "Chat did not open connections");
        resize(client);
        press(client, "atelier.modes");
        press(client, "atelier.mcp.other");
        press(client, "atelier.mcp.manage");
        press(client, "atelier.mcp.start");
        client.screen.onClose();
        var session = AtelierClient.session();
        require(session.connected() && session.localMcp(), "Ordinary MCP connection did not open");
        require(!session.ready(), "MCP bridge reported ready before peer handshake");
    }

    public static void openScratchAdvanced(ClientGameTestContext context, boolean review) {
        context.runOnClient(client -> {
            if (client.screen instanceof ScratchScreen) {
                press(client, "screen.atelier.close");
                require(client.screen instanceof ConnectionScreen, "Closing drafts did not return to settings");
            } else {
                client.setScreen(new ConnectionScreen(null, AtelierClient.session()));
                resize(client);
            }
            press(client, "atelier.scratch.tab");
        });
        context.waitFor(client -> client.screen instanceof ConnectionScreen
                && visibleButton(client, "atelier.advanced"), 160);
        context.runOnClient(client -> press(client, "atelier.advanced"));
        context.waitFor(client -> client.screen instanceof ConnectionScreen
                && visibleButton(client, "atelier.scratch.perPlayer"), 160);
        context.runOnClient(client -> {
            var notice = settingsFeedback(client, "notice");
            String reason = Component.translatable("atelier.scratch.reason.storage_unavailable").getString();
            String hint = Component.translatable("atelier.scratch.recovery.settings").getString();
            require(notice.contains(reason) == review && notice.contains(hint) == review,
                    "Wrong measurement review prompt: " + notice);
        });
    }

    public static void cancelQueuedValidation(ClientGameTestContext context) {
        context.runOnClient(client -> {
            client.setScreen(new ConnectionScreen(null, AtelierClient.session()));
            resize(client);
            press(client, "atelier.scratch.tab");
            press(client, "atelier.scratch.manage");
        });
        var cancel = Component.translatable("atelier.scratch.cancel_validation").getString();
        context.waitFor(client -> client.screen instanceof ScratchScreen && client.screen.children().stream()
                .filter(child -> child instanceof Button button && button.active && button.visible
                        && button.getMessage().getString().equals(cancel))
                .count() == 2, 120);
        context.takeScreenshot("atelier-validation-queue");
        context.runOnClient(client -> {
            var queued = client.screen.children().stream().filter(Button.class::isInstance).map(Button.class::cast)
                    .filter(button -> button.active && button.getMessage().getString().equals(cancel))
                    .max(java.util.Comparator.comparingInt(Button::getY)).orElseThrow();
            queued.onPress();
        });
        long ready = System.nanoTime() + 350_000_000L;
        context.waitFor(client -> System.nanoTime() >= ready
                && visibleButton(client, "atelier.scratch.confirm_validation"), 120);
        context.runOnClient(client -> press(client, "atelier.scratch.confirm_validation"));
        context.waitFor(client -> client.screen instanceof ScratchScreen && client.screen.children().stream()
                .filter(child -> child instanceof Button button && button.active && button.visible
                        && button.getMessage().getString().equals(cancel))
                .count() == 1, 120);
        context.runOnClient(client -> client.setScreen(null));
    }

    public static void inspectPausedScratch(ClientGameTestContext context, String player, int number) {
        context.runOnClient(client -> {
            client.setScreen(new ConnectionScreen(null, AtelierClient.session()));
            resize(client);
            press(client, "atelier.scratch.tab");
            press(client, "atelier.scratch.manage");
        });
        context.waitFor(client -> client.screen instanceof ScratchScreen
                && visibleButton(client, "atelier.management.players"), 160);
        context.runOnClient(client -> press(client, "atelier.management.players"));
        context.waitFor(client -> client.screen instanceof ManagedPlayers && client.screen.children().stream()
                .anyMatch(child -> child instanceof Button button && button.active
                        && button.getMessage().getString().equals(player)),
                160);
        context.runOnClient(client -> press(client, player));
        context.waitFor(client -> client.screen instanceof ScratchScreen panel && panel.delegated()
                && client.screen.children().stream().anyMatch(child -> child instanceof Button row
                        && row.getMessage().getString().equals(Component.translatable("atelier.scratch.name", number)
                                .getString() + "  " + player)
                        && !row.active),
                160);
        context.takeScreenshot("atelier-peer-scratch-measurement-paused");
    }

    public static void applyScratchSettings(Minecraft client, boolean submits) {
        clickTab(client, "atelier.apply");
        require(client.screen instanceof ConnectionScreen, "Apply unexpectedly closed the settings");
        boolean available = reveal(client, "atelier.apply").active;
        require(available != submits, submits
                ? "Apply did not submit the measurement review"
                : "An empty Apply submitted server settings");
    }

    public static boolean settingsStatus(Minecraft client, String key) {
        if (!(client.screen instanceof ConnectionScreen settings)) {
            return false;
        }
        return settledStatus(settings).equals(Component.translatable(key).getString());
    }

    private static String settledStatus(ConnectionScreen settings) {
        try {
            var getter = ConnectionScreen.class.getDeclaredMethod("settledStatus");
            getter.setAccessible(true);
            return ((Component) getter.invoke(settings)).getString();
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError(failure);
        }
    }

    private static String settingsFeedback(Minecraft client, String field) {
        try {
            var access = client.screen.getClass().getDeclaredField(field);
            access.setAccessible(true);
            return ((Component) access.get(client.screen)).getString();
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError(failure);
        }
    }

    private static void settingHelp(ClientGameTestContext context, String key, String name) {
        context.getInput().setCursorPos(0, 0);
        var position = context.computeOnClient(client -> {
            var button = reveal(client, key);
            require(button.active, "Inactive settings row: " + key);
            int bottom = button.getY() + button.getHeight();
            int next = client.screen.children().stream().filter(Button.class::isInstance).map(Button.class::cast)
                    .filter(row -> row.getX() == button.getX() && row.getY() >= bottom)
                    .mapToInt(Button::getY).min().orElseThrow();
            require(next - bottom == Panel.GAP, "Inline note left extra space below " + key);
            double scale = client.getWindow().getGuiScale();
            return new double[]{(button.getX() + button.getWidth() / 2.0) * scale,
                    (button.getY() + button.getHeight() / 2.0) * scale};
        });
        context.waitTicks(7);
        context.takeScreenshot("atelier-" + name);
        context.getInput().setCursorPos(position[0], position[1]);
        context.waitTicks(4);
        context.takeScreenshot("atelier-" + name + "-tooltip");
        context.getInput().setCursorPos(0, 0);
    }

    public static void categorySettings(ClientGameTestContext context) {
        context.runOnClient(client -> {
            client.setScreen(new ConnectionScreen(null, AtelierClient.session()));
            press(client, "atelier.modes");
            press(client, "atelier.api");
            press(client, "atelier.advanced");
        });
        var oldTimeout = context.computeOnClient(client -> {
            var timeout = field(client, "atelier.api.timeout");
            String original = timeout.getValue();
            timeout.setValue("231");
            require(!visibleButton(client, "atelier.settings.admin")
                    && !visibleButton(client, "atelier.management.limit")
                    && !visibleButton(client, "atelier.scratch.perPlayer"),
                    "AI advanced still contains server controls");
            press(client, "atelier.tab.chat");
            require(visibleButton(client, "atelier.close_on_escape") && visibleButton(client, "atelier.display.f1")
                    && visibleButton(client, "atelier.display.toasts") && visibleButton(client, "atelier.reset_panel"),
                    "Chat display controls are not grouped with chat behavior");
            press(client, "atelier.selections");
            require(!visibleButton(client, "atelier.display.f1") && !visibleButton(client, "atelier.display.toasts"),
                    "Chat settings leaked into selection controls");
            press(client, "atelier.advanced");
            return original;
        });
        context.waitFor(client -> visibleButton(client, "atelier.management.limit"), 160);
        context.runOnClient(client -> {
            require(visibleButton(client, "atelier.selection.reach")
                    && !visibleButton(client, "atelier.scratch.perPlayer"),
                    "Selection advanced lost reach or contains draft controls");
        });
        settingHelp(context, "atelier.selection.reach", "selection-reach");
        context.runOnClient(client -> {
            press(client, "atelier.scratch.tab");
        });
        context.waitFor(client -> visibleButton(client, "atelier.advanced"), 160);
        context.runOnClient(client -> {
            require(visibleButton(client, "atelier.scratch.manage"), "Scratch management moved out of its category");
            press(client, "atelier.advanced");
            var scratchSettings = client.screen.children().stream().filter(Button.class::isInstance)
                    .map(Button.class::cast).map(Button::getMessage).map(Component::getContents)
                    .filter(TranslatableContents.class::isInstance).map(TranslatableContents.class::cast)
                    .map(TranslatableContents::getKey).filter(key -> key.startsWith("atelier.scratch."))
                    .filter(key -> !key.equals("atelier.scratch.tab") && !key.equals("atelier.scratch.nbtEdit"))
                    .toList();
            var expected = List.of("atelier.scratch.perPlayer", "atelier.scratch.lifetimeMinutes",
                    "atelier.scratch.queueMinutes", "atelier.scratch.maxChunks", "atelier.scratch.maxDiskMiB",
                    "atelier.scratch.requests_per_minute", "atelier.scratch.cpuMillis");
            require(!visibleButton(client, "atelier.management.limit") && scratchSettings.equals(expected),
                    "Wrong draft advanced controls: " + scratchSettings);
        });
        settingHelp(context, "atelier.scratch.perPlayer", "draft-quota");
        settingHelp(context, "atelier.scratch.maxChunks", "draft-chunks");
        settingHelp(context, "atelier.scratch.requests_per_minute", "draft-rate");
        context.runOnClient(client -> {
            press(client, "atelier.scratch.perPlayer");
            press(client, "20");
            var disk = (Panel.Action) reveal(client, "atelier.scratch.maxDiskMiB");
            require(disk.visibleValue(client.font).equals("256 MiB"), "Disk row lost its value unit");
            var chunks = (Panel.Action) reveal(client, "atelier.scratch.maxChunks");
            require(chunks.visibleValue(client.font).equals("0"), "Unlimited chunks was not shown as zero");
            press(client, "atelier.scratch.maxChunks");
            var chunkInput = field(client, "atelier.scratch.maxChunks");
            chunkInput.setValue("-1");
            require(!reveal(client, "gui.done").active, "Negative chunk cap accepted");
            chunkInput.setValue("9223372036854775808");
            require(!reveal(client, "gui.done").active, "Chunk cap overflow accepted");
            chunkInput.setValue(Long.toString(Long.MAX_VALUE));
            require(reveal(client, "gui.done").active, "Maximum long chunk cap rejected");
            press(client, "gui.cancel");
            press(client, "atelier.scratch.requests_per_minute");
            var rate = field(client, "atelier.scratch.requests_per_minute");
            require(rate.getValue().equals("240"), "Default request cap was not converted to per minute");
            rate.setValue("0");
            require(!reveal(client, "gui.done").active, "Zero request frequency accepted");
            rate.setValue("25769803765");
            require(!reveal(client, "gui.done").active, "Out-of-range request frequency accepted");
            rate.setValue("1");
            require(reveal(client, "gui.done").active
                    && settingsFeedback(client, "hint")
                            .equals(Component.translatable("atelier.scratch.requests_actual", "12").getString()),
                    "Sub-step request frequency did not show the legal minimum");
            rate.setValue("246");
            require(settingsFeedback(client, "hint")
                    .equals(Component.translatable("atelier.scratch.requests_actual", "252").getString()),
                    "Half-step request frequency did not show the rounded value");
            press(client, "gui.done");
            require(((Panel.Action) reveal(client, "atelier.scratch.requests_per_minute")).visibleValue(client.font)
                    .equals("252"), "Staged request frequency did not show the actual value");
            client.screen.onClose();
            require(visibleButton(client, "atelier.scratch.manage"), "Draft advanced returned to the wrong category");
            press(client, "atelier.tab.ai");
            press(client, "atelier.advanced");
            require(field(client, "atelier.api.timeout").getValue().equals("231"),
                    "Leaving API advanced lost an unapplied profile field");
            field(client, "atelier.api.timeout").setValue(oldTimeout);
            press(client, "atelier.scratch.tab");
            press(client, "atelier.advanced");
            press(client, "atelier.scratch.requests_per_minute");
            field(client, "atelier.scratch.requests_per_minute").setValue("240");
            press(client, "gui.done");
            press(client, "atelier.scratch.perPlayer");
            press(client, "4");
            press(client, "screen.atelier.close");
            require(client.screen == null, "Opening the categories left an unexpected draft");
        });
        serverSaveOutcomes(context);
    }

    private static void serverSaveOutcomes(ClientGameTestContext context) {
        var originalSelection = settingsRequest(context, false, settingArgs("get"));
        var originalScratch = settingsRequest(context, true, settingArgs("get"));
        int initialLimit = originalSelection.get("selectionLimit").getAsInt();
        var initialScratch = originalScratch.getAsJsonObject("limits");
        try {
            crossedSettingsSaves(context, true);
            crossedSettingsSaves(context, false);
        } finally {
            var selection = settingsRequest(context, false, settingArgs("get"));
            if (selection.get("selectionLimit").getAsInt() != initialLimit) {
                context.waitTicks(4);
                saveSelectionLimit(context, selection, initialLimit);
            }
            var scratch = settingsRequest(context, true, settingArgs("get"));
            if (!scratch.getAsJsonObject("limits").equals(initialScratch)) {
                var restore = initialScratch.deepCopy();
                restore.addProperty("op", "save");
                restore.add("revision", scratch.get("revision"));
                require(settingsRequest(context, true, restore).getAsJsonObject("limits").equals(initialScratch),
                        "Could not restore the scratch settings");
            }
        }
    }

    private static void crossedSettingsSaves(ClientGameTestContext context, boolean conflictFirst) {
        var selection = settingsRequest(context, false, settingArgs("get"));
        var scratch = settingsRequest(context, true, settingArgs("get"));
        int priorLimit = selection.get("selectionLimit").getAsInt();
        int editedLimit = priorLimit == 1 ? 2 : 1;
        int concurrentLimit = priorLimit == 3 ? 4 : 3;
        var scratchLimits = scratch.getAsJsonObject("limits");
        int editedScratch = scratchLimits.get("perPlayer").getAsInt() == 2 ? 3 : 2;
        int rate = scratchLimits.get("requestsPer100Ticks").getAsInt() == 20 ? 21 : 20;
        long chunkLimit = conflictFirst ? Long.MAX_VALUE : Long.MAX_VALUE - 1;
        var chat = context.computeOnClient(client -> {
            var session = AtelierClient.session();
            var window = new AtelierScreen(session, session.anchors());
            client.setScreen(window);
            press(client, "screen.atelier.connections");
            press(client, "atelier.selections");
            press(client, "atelier.advanced");
            return window;
        });
        var settings = context.computeOnClient(c -> (ConnectionScreen) c.screen);
        try {
            context.waitFor(c -> activeSetting(settings, "atelier.management.limit"), 160);
            context.runOnClient(c -> {
                press(c, "atelier.management.limit");
                press(c, Integer.toString(editedLimit));
            });
            saveSelectionLimit(context, selection, concurrentLimit);
            context.runOnClient(c -> press(c, "atelier.scratch.tab"));
            context.waitFor(c -> visibleButton(c, "atelier.advanced"), 160);
            context.runOnClient(c -> {
                press(c, "atelier.advanced");
                press(c, "atelier.scratch.perPlayer");
                press(c, Integer.toString(editedScratch));
                press(c, "atelier.scratch.requests_per_minute");
                field(c, "atelier.scratch.requests_per_minute").setValue(Integer.toString(rate * 12 - 6));
                press(c, "gui.done");
                press(c, "atelier.scratch.maxChunks");
                field(c, "atelier.scratch.maxChunks").setValue(Long.toString(chunkLimit));
                press(c, "gui.done");
            });

            var selectionReceipt = new HeldSettingsReply();
            var scratchReceipt = new HeldSettingsReply();
            try (var replies = holdSettingsReplies(context, selectionReceipt, scratchReceipt)) {
                if (conflictFirst) {
                    context.runOnClient(c -> {
                        press(c, "atelier.tab.chat");
                        press(c, "atelier.close_on_escape");
                        press(c, "atelier.apply");
                        press(c, "atelier.close_on_escape");
                        press(c, "atelier.apply");
                    });
                    context.waitTicks(2);
                    require(selectionReceipt.write.get() == 0 && scratchReceipt.write.get() == 0,
                            "Saving local chat settings submitted a pending server draft");
                    context.runOnClient(c -> {
                        press(c, "screen.atelier.close");
                        require(c.screen instanceof SettingsPrompt, "Closing did not offer a global save");
                        press(c, "atelier.settings.save");
                    });
                } else {
                    context.runOnClient(c -> {
                        press(c, "atelier.selections");
                        press(c, "atelier.advanced");
                        press(c, "atelier.apply");
                        require(!activeSetting(settings, "atelier.management.limit"),
                                "Submitted selection settings remained editable");
                    });
                    context.waitFor(c -> selectionReceipt.deliver != null, 160);
                    require(scratchReceipt.write.get() == 0, "Selection Apply also submitted the draft quota");
                    context.runOnClient(c -> {
                        press(c, "atelier.scratch.tab");
                        press(c, "atelier.advanced");
                        require(activeSetting(settings, "atelier.scratch.perPlayer"),
                                "Selection write blocked independent scratch edits");
                        press(c, "atelier.scratch.perPlayer");
                        press(c, Integer.toString(editedScratch));
                        press(c, "atelier.apply");
                        require(!activeSetting(settings, "atelier.scratch.perPlayer"),
                                "Submitted scratch settings remained editable");
                    });
                }
                context.runOnClient(c -> {
                    press(c, "atelier.scratch.tab");
                    press(c, "atelier.advanced");
                    require(!activeSetting(settings, "atelier.scratch.perPlayer"),
                            "Draft write unlocked on navigation");
                    if (conflictFirst) {
                        chat.raise();
                    } else {
                        settings.hideForHud();
                    }
                    require(c.screen == (conflictFirst ? chat : null), "Settings did not leave the foreground");
                });
                context.waitFor(c -> selectionReceipt.deliver != null && scratchReceipt.deliver != null, 160);
                var first = conflictFirst ? selectionReceipt : scratchReceipt;
                var second = conflictFirst ? scratchReceipt : selectionReceipt;
                context.runOnClient(c -> first.deliver.run());
                context.waitFor(c -> first.reviewed, 160);
                context.runOnClient(c -> second.deliver.run());
                // Receipt interception happens before the settings screen applies its asynchronous review.
                context.waitFor(c -> second.reviewed && !pendingServerSave(settings), 160);
                context.runOnClient(c -> {
                    require(c.screen == (conflictFirst ? chat : null), "A background receipt changed focus");
                    int width = settings.width;
                    int height = settings.height;
                    settings.raise();
                    require(c.screen == settings && settings.width == width && settings.height == height,
                            "Refocusing did not resume the same settings window at the same size");
                    require(activeSetting(settings, "atelier.scratch.perPlayer"),
                            "Draft controls did not recover after background completion");
                    require(settingsStatus(c, "atelier.settings.conflict"),
                            "Scratch confirmation replaced a selection conflict: " + settledStatus(settings)
                                    + ", conflict first=" + conflictFirst);
                    press(c, "atelier.apply");
                    require(settingsStatus(c, "atelier.settings.conflict"), "Draft Apply cleared a selection conflict");
                    press(c, "atelier.selections");
                    press(c, "atelier.advanced");
                    require(activeSetting(settings, "atelier.management.limit"),
                            "Selection controls did not recover after background completion");
                });
            }

            var actualSelection = settingsRequest(context, false, settingArgs("get"));
            var actualScratch = settingsRequest(context, true, settingArgs("get"));
            var confirmedScratch = actualScratch.getAsJsonObject("limits");
            require(actualSelection.get("selectionLimit").getAsInt() == concurrentLimit
                    && confirmedScratch.get("perPlayer").getAsInt() == editedScratch
                    && confirmedScratch.get("maxChunks").getAsLong() == chunkLimit
                    && confirmedScratch.get("requestsPer100Ticks").getAsInt() == rate,
                    "The conflicting or confirmed group did not converge to its authoritative value");
            context.waitTicks(4);
            context.runOnClient(c -> press(c, "atelier.apply"));
            context.waitFor(c -> settingsStatus(c, "atelier.applied"), 160);
            var retriedSelection = settingsRequest(context, false, settingArgs("get"));
            var retriedScratch = settingsRequest(context, true, settingArgs("get"));
            require(retriedSelection.get("selectionLimit").getAsInt() == editedLimit
                    && retriedScratch.get("revision").equals(actualScratch.get("revision")),
                    "Retry lost the selection draft or rewrote already confirmed scratch settings");
        } finally {
            context.runOnClient(c -> {
                if (c.screen == null) {
                    settings.discard();
                } else {
                    c.setScreen(null);
                }
            });
        }
    }

    private static boolean pendingServerSave(ConnectionScreen settings) {
        try {
            var writing = ConnectionScreen.class.getDeclaredField("writing");
            var reviews = ConnectionScreen.class.getDeclaredField("reviews");
            writing.setAccessible(true);
            reviews.setAccessible(true);
            return !((Set<?>) writing.get(settings)).isEmpty() || !((Map<?, ?>) reviews.get(settings)).isEmpty();
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError(failure);
        }
    }

    private static boolean activeSetting(ConnectionScreen settings, String key) {
        var label = Component.translatable(key);
        return settings.children().stream().anyMatch(child -> child instanceof Button button && button.visible
                && button.getMessage().equals(label) && button.active);
    }

    private static JsonObject settingArgs(String op) {
        var args = new JsonObject();
        args.addProperty("op", op);
        return args;
    }

    private static JsonObject settingsRequest(ClientGameTestContext context, boolean areas, JsonObject args) {
        var receipt = context
                .computeOnClient(c -> areas ? AtelierClient.scratch(args) : AtelierClient.management(args));
        return awaitSettings(context, receipt);
    }

    private static <T> T awaitSettings(ClientGameTestContext context, CompletableFuture<T> receipt) {
        context.waitFor(c -> receipt.isDone(), 160);
        return receipt.join();
    }

    private static void saveSelectionLimit(ClientGameTestContext context, JsonObject base, int limit) {
        var args = settingArgs("save");
        args.add("revision", base.get("revision"));
        args.addProperty("selectionLimit", limit);
        require(settingsRequest(context, false, args).get("selectionLimit").getAsInt() == limit,
                "Could not save the concurrent selection limit");
    }

    private interface SettingsReplyTap extends AutoCloseable {
        @Override
        void close();
    }

    private static final class HeldSettingsReply {
        final AtomicLong write = new AtomicLong();
        final AtomicLong review = new AtomicLong();
        Runnable deliver;
        boolean reviewed;
    }

    @SuppressWarnings("unchecked")
    private static SettingsReplyTap holdSettingsReplies(ClientGameTestContext context, HeldSettingsReply selection,
            HeldSettingsReply scratch) {
        var server = Objects.requireNonNull(context.computeOnClient(Minecraft::getSingleplayerServer));
        var groups = Map.of("management", selection, "scratch_settings", scratch);
        var untapServer = awaitSettings(context, server.submit(() -> {
            var connection = server.getPlayerList().getPlayers().getFirst().connection;
            var type = AtelierPackets.REQUEST_TYPE;
            var original = (ServerPlayNetworking.PlayPayloadHandler<AtelierPackets.Request>) ServerPlayNetworking
                    .unregisterReceiver(connection, type.id());
            require(original != null, "Missing settings request receiver");
            ServerPlayNetworking.registerReceiver(connection, type, (packet, handler) -> {
                var group = groups.get(packet.tool());
                if (group != null) {
                    var op = JsonParser.parseString(packet.arguments()).getAsJsonObject().get("op");
                    if (op != null && "save".equals(op.getAsString())) {
                        require(group.write.compareAndSet(0, packet.id()), "Duplicate settings save");
                    } else if (op != null && "get".equals(op.getAsString())
                            && group.write.get() != 0 && packet.id() > group.write.get()) {
                        group.review.compareAndSet(0, packet.id());
                    }
                }
                original.receive(packet, handler);
            });
            return (Runnable) () -> {
                ServerPlayNetworking.unregisterReceiver(connection, type.id());
                ServerPlayNetworking.registerReceiver(connection, type, original);
            };
        }));
        try {
            var untapClient = context.computeOnClient(c -> {
                var type = AtelierPackets.REPLY_TYPE;
                var original = (ClientPlayNetworking.PlayPayloadHandler<AtelierPackets.Reply>) ClientPlayNetworking
                        .unregisterReceiver(type.id());
                require(original != null, "Missing settings reply receiver");
                ClientPlayNetworking.registerReceiver(type, (packet, handler) -> {
                    if (!AtelierPackets.WORKING.equals(packet.json())) {
                        if (packet.id() == selection.write.get()) {
                            selection.deliver = () -> original.receive(packet, handler);
                            return;
                        }
                        if (packet.id() == scratch.write.get()) {
                            require(JsonParser.parseString(packet.json()).getAsJsonObject().has("limits"),
                                    "The scratch save did not return an authoritative receipt");
                            scratch.deliver = () -> original.receive(
                                    new AtelierPackets.Reply(packet.id(), "{\"submission\":\"unconfirmed\"}"), handler);
                            return;
                        }
                        if (packet.id() == selection.review.get()) {
                            selection.reviewed = true;
                        }
                        if (packet.id() == scratch.review.get()) {
                            scratch.reviewed = true;
                        }
                    }
                    original.receive(packet, handler);
                });
                return (Runnable) () -> {
                    ClientPlayNetworking.unregisterReceiver(type.id());
                    ClientPlayNetworking.registerReceiver(type, original);
                };
            });
            return () -> {
                try {
                    context.runOnClient(c -> untapClient.run());
                } finally {
                    awaitSettings(context, server.submit(untapServer));
                }
            };
        } catch (RuntimeException | Error failure) {
            awaitSettings(context, server.submit(untapServer));
            throw failure;
        }
    }

    public static void run(ClientGameTestContext context) {
        interfaceChecks(context);
        context.runOnClient(client -> {
            var session = AtelierClient.session();
            require(!session.connected() && session.lines().isEmpty(), "Connection test requires an empty session");
            client.setScreen(new AtelierScreen(session, session.anchors()));
            resize(client);
            press(client, "screen.atelier.connections");
            require(client.screen instanceof ConnectionScreen, "Chat did not open connections");
            require(((Window) client.screen).find(AtelierScreen.class) != null, "Settings replaced chat");
            press(client, "atelier.modes");
            press(client, "atelier.api");
            press(client, "atelier.advanced");
            require(visibleButton(client, "atelier.api.send_images") && visibleButton(client, "atelier.api.interface")
                    && field(client, "atelier.api.timeout") != null,
                    "Advanced options are grouped incorrectly");
            client.screen.onClose();
            client.screen.onClose();
            Path registration = client.gameDirectory.toPath().toAbsolutePath()
                    .resolve("ui-test-" + UUID.randomUUID()).resolve("chatgpt");

            String jar = System.getProperty("atelier.test.jar");
            require(jar != null, "Packaged test JAR is required");
            client.setScreen(new ConnectionScreen(client.screen, session, registration, Path.of(jar)));
            resize(client);
            press(client, "atelier.modes");
            press(client, "atelier.api");
            require(client.screen instanceof ConnectionScreen settings && settings.form instanceof ApiScreen,
                    "API screen did not open");
            resize(client);
            press(client, "atelier.api.model_settings");
            field(client, "atelier.api.model").setValue("");
            client.screen.onClose();
            endpointPage(client);
            field(client, "atelier.api.endpoint").setValue("ftp://example.invalid/chat");
            EditBox secret = secretField(client);
            secret.setValue("synthetic-private-value");
            press(client, "atelier.apply");
            require(!session.connected() && secretField(client).getValue().equals("synthetic-private-value"),
                    "Invalid endpoint did not keep the draft");
            field(client, "atelier.api.endpoint").setValue(FIXTURE_API.toString());
            require(secretField(client).getValue().isEmpty(), "Key carried over to a new endpoint");
            secretField(client).setValue(FIXTURE_API_KEY);
            fromEndpoint(client);
            press(client, "atelier.apply");
            require(!session.connected(), "Empty model connected");
            press(client, "atelier.api.model_settings");
            field(client, "atelier.api.model").setValue("synthetic-model");
            press(client, "atelier.effort");
            press(client, "high");
            client.screen.onClose();
            press(client, "atelier.advanced");
            press(client, "atelier.api.stream");
            press(client, "atelier.api.interface");
            EditBox submittedSecret = secretField(client);
            require(submittedSecret.getValue().equals(FIXTURE_API_KEY), "Subpage erased temporary key");
            fromEndpoint(client);
            press(client, "atelier.apply");
            require(session.connected() && session.chatApi().options().stream()
                    && "high".equals(session.chatApi().options().effort())
                    && FIXTURE_API.toString().equals(session.chatApi().profile().endpoint().toString()),
                    "Versioned API base URL and query did not connect with the chosen settings");
            require(submittedSecret.getValue().isEmpty(), "Submitted API key was not cleared");
            require(session.badge().endsWith(" / API"), "API badge did not follow the selected provider");

            var current = session.chatApi();
            press(client, "atelier.apply");
            require(current == session.chatApi(), "Reapplying unchanged settings replaced a live connection");
            press(client, "atelier.disconnect");
            press(client, "atelier.tab.chat");
            press(client, "atelier.apply");
            require(!session.connected(), "An unrelated settings page reconnected the API");
            press(client, "atelier.tab.ai");
            press(client, "atelier.apply");
            require(session.connected() && session.chatApi().options().model().equals("synthetic-model"),
                    "Apply did not reconnect the saved profile");
            press(client, "atelier.disconnect");
            press(client, visibleButton(client, "atelier.settings.save")
                    ? "atelier.settings.save"
                    : "atelier.settings.save_short");
            require(!(client.screen instanceof ConnectionScreen) && session.connected()
                    && session.chatApi().options().model().equals("synthetic-model"),
                    "Save and close did not reconnect the saved profile");
            client.setScreen(new ConnectionScreen(client.screen, session, registration, Path.of(jar)));
            resize(client);

            var api = session.chatApi();
            press(client, "atelier.api.model_settings");
            field(client, "atelier.api.model").setValue("next");
            client.screen.onClose();
            press(client, "atelier.apply");
            require(session.chatApi() != api && session.chatApi().options().model().equals("next")
                    && "next".equals(savedApi(session).options().model()),
                    "Idle API conversation or its saved profile did not adopt the new model");
            require(session.connectionKey().equals("atelier.api.configured"), "Unverified endpoint reported success");
            endpointPage(client);
            require(masked(secretField(client), FIXTURE_API_KEY), "Connected API did not refill its masked key");
            press(client, "atelier.api.clear_key");
            require(secretField(client).getValue().isEmpty(), "The API key could not be cleared");
            fromEndpoint(client);
            client.screen.onClose();
            require(client.screen instanceof SettingsPrompt, "Esc discarded a changed API key");
            press(client, "atelier.settings.continue");
            press(client, "atelier.settings.restore");
            endpointPage(client);
            require(secretField(client).getValue().equals(FIXTURE_API_KEY), "Restore lost the saved key");
            unrelatedApiDraft(client);
            client.setScreen(new ConnectionScreen(client.screen, session, registration, Path.of(jar)));
            resize(client);
            endpointPage(client);
            require(secretField(client).getValue().equals(FIXTURE_API_KEY), "Discard changed the saved API key");
            fromEndpoint(client);
            press(client, "atelier.modes");
            require(session.connected() && !session.localMcp(), "Browsing interrupted API connection");
            press(client, "atelier.mcp.other");
            require(!session.connected() && !visibleButton(client, "atelier.confirm_switch"),
                    "An idle API switch requested a stop or started the listener");
            press(client, "atelier.mcp.manage");
            press(client, "atelier.mcp.start");
            client.screen.onClose();
            require(session.localMcp(), "Confirmed switch did not open MCP");
            session.disconnect();
            resize(client);
            press(client, "atelier.modes");
            press(client, "atelier.api");
            resize(client);
            endpointPage(client);
            var leavingSecret = secretField(client);
            require(masked(leavingSecret, FIXTURE_API_KEY), "Reopened form lost the persisted masked key");
            client.screen.onClose();
            press(client, "atelier.tab.ai");
            require(leavingSecret.getValue().isEmpty(), "Leaving API screen did not clear the key");
            remoteHttp(client);
            resize(client);
            press(client, "atelier.modes");
            press(client, "atelier.harness");
            // Never launch a user's local Codex profile in the fixture.
            session.workspace().selectMode(AtelierSession.Mode.CODEX);
            require(!visibleButton(client, "atelier.codex.terminal")
                    && !visibleButton(client, "atelier.codex.copy_launch"), "Harness offers a manual Codex launch");
            client.screen.onClose();
            client.screen.onClose();
            press(client, "atelier.advanced");
            require(!visibleButton(client, "atelier.codex.manual") && !visibleButton(client, "atelier.codex.prefill")
                    && !visibleButton(client, "atelier.codex.copy_id"), "Advanced settings offer manual Codex setup");
            client.screen.onClose();
            resize(client);
            press(client, "atelier.modes");
            require(!visibleButton(client, "atelier.subscription"), "Experimental section should be collapsed");
            press(client, "atelier.experimental");
            require(!visibleButton(client, "atelier.api") && visibleButton(client, "atelier.subscription"),
                    "Experimental mode must use a separate page");
            client.screen.onClose();
            press(client, "atelier.experimental");
            press(client, "atelier.subscription");
            require(client.screen instanceof ConnectionScreen settings && settings.form instanceof SubscriptionScreen,
                    "Subscription screen did not open");
            resize(client);
        });

        context.waitFor(client -> visible(client, "atelier.subscription.sign_in"), 100);
        context.waitTicks(8);
        context.takeScreenshot("atelier-subscription");
        context.runOnClient(client -> {
            reveal(client, "atelier.subscription.sign_in");
            require(client.screen.children().stream().filter(child -> child instanceof Panel.Action action
                    && action.getWidth() > 120).count() == 1, "Unexpected account selector");
            failedSignIn(client);
        });

        context.waitTicks(8);
        context.takeScreenshot("atelier-subscription-error");
        subscriptionReplay(context);
        LOGGER.info("Atelier G API profile, independent HTTP confirmation, and MCP token controls passed");
    }

    public static void savedLogin(ClientGameTestContext context) {
        var session = AtelierClient.session();
        var directory = replayDirectory(context);
        var apiFile = session.configDirectory().resolve("api.toml");
        var legacyApiFile = session.legacyDirectory().resolve("api-profiles.json");
        require(Files.notExists(apiFile, LinkOption.NOFOLLOW_LINKS)
                && Files.notExists(apiFile.resolveSibling("api-profiles.json"), LinkOption.NOFOLLOW_LINKS)
                && Files.notExists(legacyApiFile, LinkOption.NOFOLLOW_LINKS),
                "Saved-login test requires an isolated game without existing API profiles");
        context.runOnClient(client -> {
            require(client.getSingleplayerServer() != null && session.usageAllowed() && !session.connected()
                    && !session.connecting() && session.conversations().all().isEmpty() && session.lines().isEmpty()
                    && session.draft().isEmpty() && session.workspace().selectedMode() == null,
                    "Saved-login test requires an empty, disposable singleplayer world");
            session.workspace().selectMode(AtelierSession.Mode.API);
            client.setScreen(new ConnectionScreen(null, session));
            resize(client);
            endpointPage(client);
            require("https://api.deepseek.com".equals(field(client, "atelier.api.endpoint").getValue())
                    && secretField(client).getValue().isEmpty(),
                    "Fresh API settings did not show unsigned-in DeepSeek");
            fromEndpoint(client);
            press(client, "atelier.api.model_settings");
            require("deepseek-flash".equals(field(client, "atelier.api.model").getValue()),
                    "Fresh API settings did not show the default DeepSeek model");
            client.setScreen(null);
        });
        try (var fixture = new SubscriptionReplay(directory, false)) {
            var profile = new ApiProfile(fixture.apiEndpoint(), "fixture-direct-key",
                    ApiOptions.defaults("fixture-direct", false));
            new ApiProfile.Store(apiFile, legacyApiFile).save(profile);
            try {
                var unusedRegistration = directory.resolve("unused");
                var parent = context.computeOnClient(client -> {
                    session.workspace().selectMode(AtelierSession.Mode.SUBSCRIPTION);
                    var settings = new ConnectionScreen(null, session, unusedRegistration, null);
                    client.setScreen(settings);
                    resize(client);
                    startSubscription(client, settings, fixture);
                    return settings;
                });
                context.waitFor(client -> client.screen == parent && !(parent.form instanceof SubscriptionScreen)
                        && session.ready(), 200);
                var account = context.computeOnClient(client -> {
                    checkSubscriptionHome(client, session, fixture.login);
                    return fixture.login.activeAccount();
                });
                int oauthBeforeRestore = fixture.oauthCalls.get();
                var restore = context.computeOnClient(client -> new ConnectionRestoreProbe(
                        session, profile, fixture::openLogin, fixture::models, fixture.apiCalls::get, fixture.server));
                var restored = restore.run(context);
                context.runOnClient(client -> {
                    require(restored != fixture.login && account.equals(restored.activeAccount())
                            && restored.hasPlanAccess() && fixture.directoryCalls.get() == 6
                            && fixture.browseCalls.get() == 1 && fixture.tokenExchanges.get() == 1
                            && fixture.oauthCalls.get() == oauthBeforeRestore && fixture.apiCalls.get() == 0,
                            "World replay lost the saved account, rebuilt the wrong catalogs, or repeated sign-in");
                    client.setScreen(new ConnectionScreen(null, session, unusedRegistration, null));
                    resize(client);
                    checkSubscriptionHome(client, session, restored);
                });
                LOGGER.info("Atelier G saved login and isolated history passed; late catalogs ignored after "
                        + "mode switch, world leave, and usage revocation");
            } finally {
                context.runOnClient(client -> {
                    session.disconnect();
                    client.setScreen(null);
                });
                Files.deleteIfExists(apiFile);
            }
        } catch (IOException | ReflectiveOperationException | GeneralSecurityException failure) {
            throw new AssertionError("Could not start isolated saved-login replay", failure);
        }
        savedMcpControls(context, session);
    }

    private static void savedMcpControls(ClientGameTestContext context, AtelierSession session) {
        var file = session.configDirectory().resolve("mcp.toml");
        require(Files.notExists(file, LinkOption.NOFOLLOW_LINKS)
                && Files.notExists(session.legacyDirectory().resolve("mcp-settings.json"), LinkOption.NOFOLLOW_LINKS),
                "MCP controls require isolated settings");
        try {
            PrivateFile.write(file, """
                    http = true

                    [settings]
                    address = "127.0.0.1"
                    port = 0
                    authenticate = true
                    token = ""
                    """);
            try {
                var owner = context.computeOnClient(client -> {
                    session.workspace().selectMode(AtelierSession.Mode.MCP);
                    return openMcpSettings(client, session);
                });
                context.waitTicks(8);
                String token = context.computeOnClient(client -> {
                    require(mcpProfile(session).missingToken() && secretField(client).getValue().isEmpty(),
                            "Reading a saved blank MCP token generated a replacement");
                    press(client, "atelier.mcp.start");
                    require(mcpNotice(owner).equals(Component.translatable("atelier.mcp.token_required").getString())
                            && mcpProfile(session).missingToken() && secretField(client).getValue().isEmpty()
                            && !session.connected() && session.http() == null,
                            "Starting authenticated HTTP MCP with a blank token was not rejected");
                    String generated = generateMcpToken(client);
                    require(mcpProfile(session).missingToken(), "The generate icon saved before Apply");
                    press(client, "screen.atelier.close");
                    require(client.screen == owner, "Closing the token editor did not return to settings");
                    return generated;
                });
                context.waitTicks(8);
                context.runOnClient(client -> {
                    press(client, "atelier.apply");
                    var saved = mcpProfile(session);
                    require(saved.http() && saved.settings().authenticate() && token.equals(saved.settings().token())
                            && !session.connected() && session.http() == null,
                            "Applying token settings did not save without starting a listener");
                    press(client, "screen.atelier.close");
                    require(client.screen == null, "Closing the applied settings did not return to the world");
                    openMcpSettings(client, session);
                });
                context.waitTicks(8);
                context.runOnClient(client -> {
                    require(masked(secretField(client), token) && visibleButton(client, "atelier.mcp.generate"),
                            "Reopened MCP did not show the masked token");
                    var workspace = new Workspace(session.configDirectory(), session.legacyDirectory());
                    require(workspace.selectedMode() == AtelierSession.Mode.MCP && !session.connected()
                            && !session.connecting() && session.http() == null && !session.stoppable(),
                            "The saved MCP mode did not reopen idle and disconnected");
                });
                context.takeScreenshot("atelier-mcp-token");
                LOGGER.info("Atelier G saved MCP token controls passed without starting a listener");
            } finally {
                context.runOnClient(client -> client.setScreen(null));
                Files.deleteIfExists(file);
            }
        } catch (IOException failure) {
            throw new AssertionError("Could not check the isolated MCP profile", failure);
        }
    }

    private static ConnectionScreen openMcpSettings(Minecraft client, AtelierSession session) {
        var settings = new ConnectionScreen(null, session);
        client.setScreen(settings);
        resize(client);
        press(client, "atelier.mcp.manage");
        require(client.screen != settings && client.screen != null, "MCP settings did not open their service dialog");
        return settings;
    }

    private static Path replayDirectory(ClientGameTestContext context) {
        return context.computeOnClient(client -> client.gameDirectory.toPath().toAbsolutePath()
                .resolve("atelier-login-test-" + UUID.randomUUID()));
    }

    private static void startSubscription(Minecraft client, ConnectionScreen parent, SubscriptionReplay fixture) {
        parent.preferences().remember(AtelierSession.Mode.SUBSCRIPTION, PREFERRED_MODEL, PREFERRED_EFFORT);
        parent.edit(new SubscriptionScreen(parent, AtelierClient.session(), () -> fixture.login, fixture::models,
                fixture::callback));
        press(client, "atelier.subscription.sign_in");
    }

    private static void checkSubscriptionHome(Minecraft client, AtelierSession session, SignIn login) {
        var active = login.activeAccount();
        require(active != null && session.subscriptionLogin() == login
                && session.activeMode() == AtelierSession.Mode.SUBSCRIPTION
                && "atelier.online".equals(session.connectionKey())
                && "Fixture Subscriber".equals(session.subscriptionAccount())
                && login.accounts().stream().anyMatch(account -> account.id().equals(active.id()))
                && visibleButton(client, "atelier.subscription.account")
                && visibleButton(client, "atelier.model.settings"),
                "Subscription home did not identify the connected account or offer model defaults");
        var provider = session.planProvider();
        var workspace = new Workspace(session.configDirectory(), session.legacyDirectory());
        var saved = workspace.defaults(AtelierSession.Mode.SUBSCRIPTION, "", "");
        require(provider != null && PREFERRED_MODEL.equals(provider.model())
                && PREFERRED_EFFORT.equals(provider.effort())
                && session.planModels().stream().map(ModelChoice::id).toList()
                        .equals(List.of("fixture-default", PREFERRED_MODEL))
                && workspace.selectedMode() == AtelierSession.Mode.SUBSCRIPTION
                && PREFERRED_MODEL.equals(saved.model()) && PREFERRED_EFFORT.equals(saved.effort()),
                "Subscription home lost its catalog or saved model and thinking preferences");
    }

    private static boolean catalogFailed(SubscriptionScreen form) {
        try {
            var notice = SubscriptionScreen.class.getDeclaredField("notice");
            notice.setAccessible(true);
            String text = ((Component) notice.get(form)).getString();
            return text.contains("503") && text.contains("catalog_busy") && text.contains("Try again");
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError(failure);
        }
    }

    private static void subscriptionReplay(ClientGameTestContext context) {
        var session = AtelierClient.session();
        var parent = context.computeOnClient(client -> (ConnectionScreen) client.screen);
        try (var fixture = new SubscriptionReplay(replayDirectory(context), true)) {
            try {
                context.runOnClient(client -> startSubscription(client, parent, fixture));
                context.waitFor(client -> fixture.directoryCalls.get() == 1
                        && parent.form instanceof SubscriptionScreen form && catalogFailed(form), 200);
                context.waitTicks(8);
                context.takeScreenshot("atelier-subscription-catalog-error");
                context.runOnClient(client -> {
                    require(fixture.login.hasPlanAccess() && !session.connected()
                            && session.subscriptionLogin() == null && client.screen == parent
                            && parent.form instanceof SubscriptionScreen,
                            "Catalog failure lost the authorized account or returned to an unconnected home");
                    press(client, "atelier.subscription.reload_models");
                });
                context.waitFor(client -> client.screen == parent && !(parent.form instanceof SubscriptionScreen)
                        && session.ready(), 200);
                context.runOnClient(client -> {
                    checkSubscriptionHome(client, session, fixture.login);
                    require(fixture.directoryCalls.get() == 2 && fixture.tokenExchanges.get() == 1
                            && fixture.browseCalls.get() == 1,
                            "Catalog recovery did not retry exactly once or repeated authorization");
                });
            } finally {
                context.runOnClient(client -> {
                    session.disconnect();
                    client.setScreen(null);
                });
            }
        } catch (IOException | ReflectiveOperationException | GeneralSecurityException failure) {
            throw new AssertionError("Could not start isolated subscription replay", failure);
        }
    }

    private static final class SubscriptionReplay implements AutoCloseable {
        private static final String CLIENT = "oaiapp_synthetic_ui";
        private static final String TOKEN = "synthetic-ui-access";
        private static final String ISSUER = "https://auth.openai.com";
        private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();

        private final AtomicReference<String> nonce = new AtomicReference<>();
        private final AtomicInteger tokenExchanges = new AtomicInteger();
        private final AtomicInteger directoryCalls = new AtomicInteger();
        private final AtomicInteger browseCalls = new AtomicInteger();
        private final AtomicInteger oauthCalls = new AtomicInteger();
        private final AtomicInteger apiCalls = new AtomicInteger();
        private final Clock clock = Clock.fixed(Instant.now(), ZoneOffset.UTC);
        private final Path directory;
        private final KeyPair key;
        private final Constructor<?> reply;
        private final Constructor<?> oauthConstructor;
        private final Constructor<SignIn> signInConstructor;
        private final Method catalog;
        private final HttpServer server;
        private final HttpClient http;
        private final SignIn login;

        SubscriptionReplay(Path directory, boolean failFirstCatalog)
                throws ReflectiveOperationException, GeneralSecurityException, IOException {
            this.directory = directory;
            var generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            key = generator.generateKeyPair();
            catalog = PlanInference.class.getDeclaredMethod("readCatalog", HttpResponse.class, String.class);
            catalog.setAccessible(true);
            var oauthType = Class.forName(SignIn.class.getPackageName() + ".OpenAiOAuth");
            var replyType = Class.forName(oauthType.getName() + "$Reply");
            reply = replyType.getDeclaredConstructor(int.class, String.class);
            reply.setAccessible(true);
            oauthConstructor = oauthType.getDeclaredConstructor(Function.class);
            oauthConstructor.setAccessible(true);
            signInConstructor = SignIn.class.getDeclaredConstructor(Path.class, oauthType, Clock.class, Duration.class);
            signInConstructor.setAccessible(true);
            login = openLogin();
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/models", exchange -> {
                try (exchange) {
                    if (!"GET".equals(exchange.getRequestMethod())
                            || !("Bearer " + TOKEN).equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                        exchange.sendResponseHeaders(401, -1);
                        return;
                    }
                    if (directoryCalls.incrementAndGet() == 1 && failFirstCatalog) {
                        byte[] error = """
                                {"error":{"code":"catalog_busy","message":"Try again"}}
                                """.getBytes(StandardCharsets.UTF_8);
                        exchange.sendResponseHeaders(503, error.length);
                        exchange.getResponseBody().write(error);
                        return;
                    }
                    byte[] data = """
                            {"models":[
                              {"slug":"fixture-hidden","visibility":"hidden"},
                              {"slug":"fixture-default","visibility":"list","supported_reasoning_levels":["low"],
                               "default_reasoning_level":"low"},
                              {"slug":"fixture-default","visibility":"list"},
                              {"slug":"fixture-preferred","visibility":"list",
                               "supported_reasoning_levels":["medium","high"],"default_reasoning_level":"medium"}
                            ]}
                            """.getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, data.length);
                    exchange.getResponseBody().write(data);
                }
            });
            server.createContext("/api", exchange -> {
                try (exchange) {
                    apiCalls.incrementAndGet();
                    exchange.sendResponseHeaders(500, -1);
                }
            });
            http = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build();
            server.start();
        }

        private URI apiEndpoint() {
            return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/api/v1");
        }

        private SignIn openLogin() {
            try {
                Function<HttpRequest, CompletableFuture<?>> provider = this::oauth;
                return signInConstructor.newInstance(directory, oauthConstructor.newInstance(provider),
                        clock, Duration.ofSeconds(15));
            } catch (ReflectiveOperationException failure) {
                throw new AssertionError("Could not open the isolated sign-in fixture", failure);
            }
        }

        private CompletableFuture<?> oauth(HttpRequest request) {
            oauthCalls.incrementAndGet();
            try {
                require(ISSUER.equals(request.uri().getScheme() + "://" + request.uri().getAuthority()),
                        "Unexpected OAuth issuer in the offline replay");
                JsonObject body;
                switch (request.uri().getPath()) {
                    case "/api/accounts/oauth/token" -> {
                        require("POST".equals(request.method()) && tokenExchanges.incrementAndGet() == 1,
                                "Unexpected repeat OAuth exchange");
                        body = new JsonObject();
                        body.addProperty("access_token", TOKEN);
                        body.addProperty("expires_in", 3600);
                        body.addProperty("scope", "openid profile resource.invoke chatgpt.tokens.use.direct");
                        body.addProperty("token_type", "Bearer");
                        body.addProperty("id_token", identityToken());
                    }
                    case "/.well-known/jwks.json" -> body = signingKeys();
                    default -> throw new AssertionError("Unexpected OAuth route in the offline replay");
                }
                return CompletableFuture.completedFuture(reply.newInstance(200, body.toString()));
            } catch (ReflectiveOperationException | GeneralSecurityException failure) {
                return CompletableFuture.failedFuture(failure);
            }
        }

        private String identityToken() throws GeneralSecurityException {
            var claims = new JsonObject();
            claims.addProperty("iss", ISSUER);
            claims.addProperty("aud", CLIENT);
            claims.addProperty("nonce", Objects.requireNonNull(nonce.get()));
            claims.addProperty("sub", "fixture-subscriber");
            claims.addProperty("name", "Fixture Subscriber");
            claims.addProperty("iat", clock.instant().getEpochSecond());
            claims.addProperty("exp", clock.instant().getEpochSecond() + 60);
            String signed = encode("{\"alg\":\"RS256\",\"kid\":\"fixture-key\"}") + '.' + encode(claims.toString());
            var signature = Signature.getInstance("SHA256withRSA");
            signature.initSign(key.getPrivate());
            signature.update(signed.getBytes(StandardCharsets.US_ASCII));
            return signed + '.' + ENCODER.encodeToString(signature.sign());
        }

        private static String encode(String value) {
            return ENCODER.encodeToString(value.getBytes(StandardCharsets.UTF_8));
        }

        private JsonObject signingKeys() {
            var publicKey = (RSAPublicKey) key.getPublic();
            byte[] modulus = publicKey.getModulus().toByteArray();
            var jwk = new JsonObject();
            jwk.addProperty("kid", "fixture-key");
            jwk.addProperty("kty", "RSA");
            jwk.addProperty("use", "sig");
            jwk.addProperty("alg", "RS256");
            jwk.addProperty("n", ENCODER.encodeToString(Arrays.copyOfRange(modulus, 1, modulus.length)));
            jwk.addProperty("e", ENCODER.encodeToString(publicKey.getPublicExponent().toByteArray()));
            var keys = new JsonArray();
            keys.add(jwk);
            var body = new JsonObject();
            body.add("keys", keys);
            return body;
        }

        private void callback(URI authorize) {
            require(browseCalls.incrementAndGet() == 1
                    && ISSUER.equals(authorize.getScheme() + "://" + authorize.getAuthority())
                    && "/api/accounts/authorize".equals(authorize.getPath()),
                    "Unexpected authorization route in the offline replay");
            var query = new HashMap<String, String>();
            for (String part : authorize.getRawQuery().split("&")) {
                int equals = part.indexOf('=');
                query.put(part.substring(0, equals), URLDecoder.decode(part.substring(equals + 1),
                        StandardCharsets.UTF_8));
            }
            nonce.set(query.get("nonce"));
            String state = query.get("state");
            var redirect = URI.create(query.get("redirect_uri"));
            require("http".equals(redirect.getScheme()) && "127.0.0.1".equals(redirect.getHost())
                    && "/auth/callback".equals(redirect.getPath()) && state.matches("[A-Za-z0-9_-]+"),
                    "OAuth fixture refused a non-local or malformed callback");
            var callback = URI.create(redirect + "?state=" + state + "&code=fixture-code&client_id=" + CLIENT);
            var response = http.sendAsync(request(callback).build(), HttpResponse.BodyHandlers.discarding()).join();
            require(response.statusCode() == 200, "Local authorization callback rejected the fixture");
        }

        private CompletableFuture<List<ModelChoice>> models(Supplier<CompletableFuture<String>> tokens) {
            var uri = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/models");
            return tokens.get().thenCompose(token -> http.sendAsync(
                    request(uri).header("Authorization", "Bearer " + token).build(),
                    HttpResponse.BodyHandlers.ofInputStream())).thenApply(response -> {
                        try {
                            var items = (List<?>) catalog.invoke(null, response, TOKEN);
                            return items.stream().map(ModelChoice.class::cast).toList();
                        } catch (InvocationTargetException failure) {
                            throw new CompletionException(failure.getCause());
                        } catch (ReflectiveOperationException failure) {
                            throw new AssertionError(failure);
                        }
                    });
        }

        private static HttpRequest.Builder request(URI uri) {
            return HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(5)).GET();
        }

        @Override
        public void close() throws IOException {
            login.close();
            server.stop(0);
            http.close();
            if (Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
                try (var paths = Files.walk(directory)) {
                    for (var path : paths.sorted(Comparator.reverseOrder()).toList()) {
                        Files.delete(path);
                    }
                }
            }
        }
    }

    private static void unrelatedApiDraft(Minecraft client) {
        var settings = client.screen;
        var session = AtelierClient.session();
        var workspace = session.workspace();
        var connected = session.chatApi();
        boolean priorEscape = workspace.flag("closeOnEscape");
        String endpoint = "https://example.invalid/v1";
        String key = "unapplied-test-key";
        field(client, "atelier.api.endpoint").setValue(endpoint);
        secretField(client).setValue(key);
        press(client, "atelier.tab.chat");
        press(client, "atelier.close_on_escape");
        press(client, "atelier.apply");
        require(client.screen == settings && workspace.flag("closeOnEscape") != priorEscape
                && session.chatApi() == connected, "An unrelated API draft blocked Apply or changed the connection");
        press(client, "atelier.close_on_escape");
        press(client, "atelier.apply");
        require(workspace.flag("closeOnEscape") == priorEscape, "Could not restore the chat preference");

        press(client, visibleButton(client, "atelier.settings.save")
                ? "atelier.settings.save"
                : "atelier.settings.save_short");
        require(client.screen instanceof SettingsPrompt, "Save and close silently discarded the API draft");
        press(client, "atelier.settings.continue");
        press(client, "atelier.tab.ai");
        endpointPage(client);
        require(client.screen == settings && field(client, "atelier.api.endpoint").getValue().equals(endpoint)
                && secretField(client).getValue().equals(key), "Unrelated Apply or Continue lost the API draft");
        press(client, "atelier.tab.chat");
        client.screen.keyPressed(GLFW.GLFW_KEY_ESCAPE, 0, 0);
        require(client.screen instanceof SettingsPrompt, "Esc bypassed the API discard confirmation");
        press(client, "atelier.settings.discard");
        require(client.screen != settings && session.chatApi() == connected, "Discard changed the live API");
    }

    private static void failedSignIn(Minecraft client) {
        var form = (SubscriptionScreen) ((ConnectionScreen) client.screen).form;
        String message = "SSLHandshakeException: PKIX path building failed";
        try {
            // Reproduce a failed callback without opening a browser or accessing a real account.
            var failure = SignIn.Failure.class.getDeclaredConstructor(SignIn.Reason.class, String.class);
            failure.setAccessible(true);
            var failed = SubscriptionScreen.class.getDeclaredMethod("loginFailed", Throwable.class);
            failed.setAccessible(true);
            failed.invoke(form, failure.newInstance(SignIn.Reason.UNAVAILABLE, message));
            var color = SubscriptionScreen.class.getDeclaredField("noticeColor");
            color.setAccessible(true);
            var notice = SubscriptionScreen.class.getDeclaredField("notice");
            notice.setAccessible(true);
            require(color.getInt(form) == Panel.RED && message.equals(((Component) notice.get(form)).getString()),
                    "Login failure must retain the red service error");
            require(visibleButton(client, "atelier.subscription.sign_in")
                    && !visibleButton(client, "atelier.subscription.other_account"),
                    "A failed login offered to switch an unsigned account");
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError(failure);
        }
    }

    private static void interfaceChecks(ClientGameTestContext context) {
        var session = AtelierClient.session();
        context.runOnClient(client -> {
            BuilderToolManager
                    .setToolSlotSelected(BuilderToolManager.getToolCount() - 1);
            client.setScreen(new SwitchBuilderToolScreen());
        });
        context.waitTicks(2);
        context.takeScreenshot("atelier-builder");
        context.runOnClient(client -> {
            client.setScreen(null);
            BuilderToolManager.setToolSlotSelected(0);
            var anchors = session.anchors();
            require(anchors.add(new BlockPos(10, 70, 1)) && anchors.extend(new BlockPos(14, 79, 6))
                    && anchors.rename(0, "Garden"), "Could not create the named selection");
            require(anchors.add(new BlockPos(18, 70, 1)) && anchors.extend(new BlockPos(23, 79, 8)),
                    "Could not create the second selection");
            client.setScreen(new SelectionScreen(null, anchors, null));
        });

        context.waitTicks(9);
        context.takeScreenshot("atelier-selections");
        int savedId = context.computeOnClient(client -> session.anchors().lastId());
        context.runOnClient(client -> {
            LayoutChecks.search(client);
            LayoutChecks.controls(client, "atelier.jump", "atelier.rename", "atelier.remove");
            LayoutChecks.switchPage(client, "Garden", "screen.atelier.close");
            require(client.screen instanceof SelectionDetails, "No details on row click");
            LayoutChecks.rename(client, "atelier.remove", true);
            LayoutChecks.rename(client, "atelier.remove", false);
            client.screen.keyPressed(GLFW.GLFW_KEY_ESCAPE, 0, 0);
            LayoutChecks.replace(client, "atelier.remove", "atelier.remove_confirm");
            reveal(client, "atelier.remove_confirm").onPress();
            require(session.anchors().size() == 2, "Rapid second click removed selection");
            press(client, "atelier.remove_confirm");
            require(session.anchors().size() == 1 && session.anchors().lastId() == savedId,
                    "Manage selection renumbered a saved reference");
            session.anchors().clear();
            client.setScreen(new SelectionScreen(null, session.anchors(), null));
        });

        context.waitTicks(8);
        context.takeScreenshot("atelier-empty");
        context.runOnClient(client -> {
            for (int i = 0; i < 8; i++) {
                session.anchors().add(new BlockPos(i * 53 - 101, 70 - i, -30 - i * 310));
                session.anchors().extend(new BlockPos(i - 5, 71 + i * 7, -20 + i));
            }

            client.setScreen(new SelectionScreen(null, session.anchors(), null));
        });
        context.waitTicks(8);
        context.takeScreenshot("atelier-pages");
        context.runOnClient(c -> {
            press(c, "atelier.rename");
            require(c.screen instanceof SelectionDetails, "List rename did not focus the form");
            var original = session.anchors().managed().getFirst().title();
            field(c, "atelier.rename").setValue("Do not save");
            c.screen.setFocused(reveal(c, "gui.cancel"));
            require(c.screen.keyPressed(GLFW.GLFW_KEY_ENTER, 0, 0)
                    && session.anchors().managed().getFirst().title().equals(original)
                    && visibleButton(c, "atelier.rename"), "Enter ignored the focused Cancel action");
            press(c, "atelier.rename");
            field(c, "atelier.rename").setValue("Meadow");
            require(c.screen.keyPressed(GLFW.GLFW_KEY_KP_ENTER, 0, 0), "Keypad Enter ignored the active rename field");
            c.screen.onClose();
            require(session.anchors().managed().getFirst().title().equals("Meadow"), "List rename failed");
            LayoutChecks.replace(c, "atelier.remove", "atelier.remove_confirm");
            require(session.anchors().size() == 8, "Missing removal confirmation");
        });

        context.waitTicks(6);
        context.takeScreenshot("atelier-confirm");
        context.runOnClient(c -> {
            press(c, "atelier.remove_confirm");
            require(session.anchors().size() == 7, "Failed list removal");
        });
        context.runOnClient(client -> {
            require(!Component.translatable("atelier.next").getString().equals("atelier.next"),
                    "Missing next translation");
            reveal(client, "atelier.next").onPress();
            var back = client.screen.children().stream()
                    .filter(child -> child instanceof Button b
                            && b.getMessage().equals(Component.translatable("atelier.previous")))
                    .findFirst().orElseThrow();
            require(((Button) back).active, "No previous page");
            ((Button) back).onPress();
        });

        context.getInput().holdShift();
        try {
            context.runOnClient(c -> {
                press(c, "atelier.remove");
                require(session.anchors().size() == 6, "Shift did not bypass confirmation");
            });
        } finally {
            context.getInput().releaseShift();
        }

        context.runOnClient(client -> {
            session.anchors().clear();
            LayoutChecks.motion();
            client.setScreen(new GuideScreen(session));
            require(session.lines().isEmpty() && !session.send("Offline draft"), "Offline submission accepted");
        });
        context.waitTicks(7);
        context.takeScreenshot("atelier-guide");
        context.runOnClient(client -> {
            navigate(client, CommonComponents.GUI_CONTINUE);
            press(client, "atelier.setup");
        });

        for (int frame = 0; frame < 4; frame++) {
            context.waitTick();
            context.takeScreenshot("atelier-motion-open-" + frame);
        }
        context.waitTicks(5);
        context.waitFor(c -> c.getOverlay() == null, 200);
        context.takeScreenshot("atelier-settings");
        context.runOnClient(client -> {
            press(client, "atelier.selections");
            press(client, "atelier.default.player");
            require(visibleButton(client, "atelier.forbidden"), "Missing initial permission menu");
            // Resource packs can trigger a same-size refresh while the menu is open.
            client.screen.init(client, client.screen.width, client.screen.height);
            require(visibleButton(client, "atelier.forbidden"), "Same-size refresh closed the permission menu");
        });
        for (int frame = 0; frame < 3; frame++) {
            context.waitTick();
            context.takeScreenshot("atelier-motion-menu-" + frame);
        }

        context.waitTicks(5);
        context.waitFor(c -> c.getOverlay() == null, 200);
        context.takeScreenshot("atelier-default-player");
        context.runOnClient(client -> {
            require(visibleButton(client, "atelier.forbidden"), "Player cannot default to private");
            client.screen.onClose();
            require(session.workspace().defaultPermission(false) == Permission.WRITE, "Esc changed defaults");
            press(client, "atelier.default.player");
            var deny = reveal(client, "atelier.forbidden");
            client.screen.mouseClicked(deny.getX() + 6, deny.getY() + 6, 0);
            require(session.workspace().defaultPermission(false) == Permission.WRITE, "Unapplied changes went live");
            press(client, "atelier.apply");
            require(session.workspace().defaultPermission(false) == Permission.DENY, "Click did not select private");

            var anchors = session.anchors();
            var start = new BlockPos(6, 74, 4);
            var end = start.east(3);
            require(anchors.add(start) && anchors.extend(end) && anchors.hidden(BlockBox.of(end))
                    && anchors.snapshot(client).getAsJsonArray("points").isEmpty(), "Private second corner leaked");
            anchors.remove(anchors.managed().indexOf(anchors.find(anchors.lastId())));
            require(anchors.add(start) && anchors.hidden(BlockBox.of(start)) && !anchors.hidden(BlockBox.of(end)),
                    "Recreated private point inherited the previous bounds");
            anchors.remove(anchors.managed().indexOf(anchors.find(anchors.lastId())));
            require(anchors.begin(start) && !anchors.hidden(BlockBox.of(start))
                    && anchors.snapshot(client).getAsJsonArray("points").isEmpty(),
                    "Uncommitted drag published a new selection");
            anchors.cancelDrag();
            require(!anchors.hidden(BlockBox.of(start)), "Canceling the private point left it hidden");
            require(anchors.begin(start), "Could not start the replacement drag");
            anchors.drag(end);
            anchors.finishDrag();
            require(anchors.hidden(BlockBox.of(end)), "Private drag leaked");
            anchors.clear();
            press(client, "atelier.default.player");
            press(client, "atelier.read_only");
            press(client, "atelier.default.ai");
            require(!visibleButton(client, "atelier.forbidden"), "AI default may not lock itself out");
            press(client, "atelier.approved");
            press(client, "atelier.apply");
            require(session.workspace().defaultPermission(false) == Permission.READ
                    && session.workspace().defaultPermission(true) == Permission.WRITE, "Permission defaults crossed");
            anchors.add(start);
            press(client, "atelier.default.player");
            press(client, "atelier.approved");
            press(client, "atelier.default.ai");
            press(client, "atelier.read_only");
            press(client, "atelier.apply");
            require(anchors.readOnly(anchors.entries().getLast()), "New defaults affected existing region");
            anchors.clear();
            press(client, "atelier.through");

            var display = session.workspace();
            press(client, "atelier.display.cards");
            press(client, "atelier.apply");
            require(!display.showCards() && display.showProjection(), "Card setting changed projection");
            press(client, "atelier.display.projection");
            press(client, "atelier.apply");
            require(!display.showCards() && !display.showProjection(), "Projection setting not applied");
            press(client, "atelier.display.cards");
            press(client, "atelier.display.projection");
            press(client, "atelier.apply");
            require(display.showCards() && display.showProjection(), "Display settings were not restored");
            require(session.workspace().throughBlocks(), "Through blocks toggle");
            press(client, "atelier.through");
            press(client, "atelier.apply");
        });

        context.waitTicks(6);
        context.takeScreenshot("atelier-switches");
        settingsInEnglish(context);
        context.runOnClient(client -> {
            verifyFooter(client);
            ((ConnectionScreen) client.screen).saveFailure();
        });
        context.waitTicks(3);
        context.takeScreenshot("atelier-footer-failure");
        context.runOnClient(client -> press(client, "atelier.apply"));
        context.runOnClient(client -> {
            LayoutChecks.switchPage(client, "atelier.tab.chat", "atelier.tab.ai", "atelier.selections",
                    "atelier.tab.chat", "atelier.settings.restore", "atelier.apply", "screen.atelier.close");
            press(client, "atelier.reset_panel");
        });

        context.waitTicks(6);
        context.takeScreenshot("atelier-restored");
        context.runOnClient(client -> {
            press(client, "atelier.tab.ai");
            press(client, "atelier.modes");
        });
        for (int frame = 0; frame < 5; frame++) {
            context.waitTick();
            context.takeScreenshot("atelier-motion-page-" + frame);
        }

        context.waitTicks(4);
        context.takeScreenshot("atelier-modes");
        context.runOnClient(
                client -> require(client.screen instanceof ConnectionScreen, "Settings closed unexpectedly"));
        context.runOnClient(client -> press(client, "atelier.api"));
        context.waitTicks(9);
        context.takeScreenshot("atelier-api");
        context.runOnClient(c -> {
            var actions = c.screen.children().stream().filter(child -> child instanceof Panel.Action a
                    && a.getWidth() >= 160).count();
            require(actions == 3, "Unexpected standalone control on API home");
            endpointPage(c);
        });

        context.waitTicks(7);
        context.runOnClient(c -> {
            LayoutChecks.protocol(c);
            var settings = (ConnectionScreen) c.screen;
            var initial = settings.frameBounds();
            settings.resize(c, 320, 240);
            LayoutChecks.protocol(c);
            settings.resize(c, c.getWindow().getGuiScaledWidth(), c.getWindow().getGuiScaledHeight());
            require(initial.equals(settings.frameBounds()), "Shrinking the viewport permanently moved settings");
        });
        var keyHover = context.computeOnClient(c -> {
            var format = reveal(c, "atelier.api.format");
            var endpoint = field(c, "atelier.api.endpoint");
            var secret = secretField(c);
            var clear = reveal(c, "atelier.api.clear_key");
            int afterFormat = endpoint.getY() - format.getY() - format.getHeight();
            int afterAddress = secret.getY() - endpoint.getY() - endpoint.getHeight();
            require(afterFormat == 20 && afterAddress == afterFormat && clear.getY() == secret.getY()
                    && clear.getX() > secret.getX() + secret.getWidth(), "Uneven endpoint spacing or inline help");
            var toggle = reveal(c, "atelier.api.thinking_switch");
            require(toggle.getY() == secretField(c).getY() + Panel.STEP,
                    "The optional thinking switch did not follow the key");

            double scale = c.getWindow().getGuiScale();
            return new double[]{(secret.getX() + 10) * scale, (secret.getY() + 10) * scale};
        });
        context.takeScreenshot("atelier-endpoint");
        context.getInput().setCursorPos(keyHover[0], keyHover[1]);
        context.waitTicks(5);
        context.takeScreenshot("atelier-key-tooltip");
        context.getInput().setCursorPos(0, 0);
        context.runOnClient(c -> {
            fromEndpoint(c);
            press(c, "atelier.api.model_settings");
        });

        context.waitTicks(7);
        context.takeScreenshot("atelier-model");
        context.runOnClient(c -> {
            c.screen.onClose();
            press(c, "atelier.advanced");
            press(c, "atelier.api.send_images");
        });
        context.waitTicks(7);
        context.takeScreenshot("atelier-api-image");
        context.runOnClient(c -> {
            press(c, "screen.atelier.close");
            require(c.screen instanceof SettingsPrompt, "Closing lost the pending image setting");
            press(c, "atelier.settings.continue");
            press(c, "atelier.api.send_images");
        });

        context.runOnClient(
                c -> require(c.screen instanceof ConnectionScreen settings && settings.form instanceof ApiScreen,
                        "Editor escaped settings"));
        context.runOnClient(client -> {
            client.screen.onClose();
            client.screen.onClose();
            client.setScreen(new AtelierScreen(session, session.anchors()));
        });

        for (int i = 0; i < 7; i++) {
            context.waitTick();
            context.takeScreenshot("atelier-open-" + i);
        }
        context.takeScreenshot("atelier-offline");
        context.runOnClient(client -> press(client, "screen.atelier.connections"));
        context.waitTicks(9);
        context.takeScreenshot("atelier-windows");
        var dialogOwner = context.computeOnClient(c -> (ConnectionScreen) c.screen);
        context.runOnClient(c -> {
            press(c, "atelier.modes");
            press(c, "atelier.mcp.other");
            require(!session.connected() && visibleButton(c, "atelier.mcp.manage")
                    && !visibleButton(c, "atelier.mcp.start") && !visibleButton(c, "atelier.copy"),
                    "MCP home exposed service controls or started a listener");
            press(c, "atelier.mcp.manage");
            require(!(c.screen instanceof ConnectionScreen) && !visibleButton(c, "atelier.mcp.auth")
                    && !visibleButton(c, "atelier.advanced"), "STDIO dialog leaked unrelated settings");
            LayoutChecks.controls(c, "atelier.copy", "atelier.mcp.start", "atelier.mcp.restart");
            press(c, "atelier.mcp.start");
        });

        context.waitTicks(7);
        context.takeScreenshot("atelier-mcp-stdio");
        context.runOnClient(c -> press(c, "screen.atelier.close"));
        context.waitTicks(7);
        context.takeScreenshot("atelier-waiting");
        context.runOnClient(c -> {
            require(session.localMcp() && !session.ready(), "Waiting for peer");
            require(visibleButton(c, "atelier.advanced") && !visibleButton(c, "atelier.disconnect"),
                    "MCP home should offer advanced settings and leave shutdown to the service dialog");
            require(!visibleButton(c, "atelier.agent.count"), "Agent limits on home page");
            press(c, "atelier.advanced");
            press(c, "atelier.agent.settings");
            require(visibleButton(c, "atelier.agent.count") && visibleButton(c, "atelier.agent.depth"), "Agent limits");
            c.screen.onClose();
            c.screen.onClose();
            require(visibleButton(c, "atelier.mcp.manage") && !visibleButton(c, "atelier.mcp.stop"),
                    "MCP service actions returned to the main page");
            LayoutChecks.switchTransport(c);
            require(reveal(c, "atelier.copy").active && !visibleButton(c, "atelier.http.copy"),
                    "An HTTP draft hid the copy action for the running stdio connection");

            var address = field(c, "atelier.mcp.address");
            var portField = field(c, "atelier.mcp.port");
            require(address.getY() == portField.getY() && address.getX() + address.getWidth() < portField.getX(),
                    "HTTP address and port must share a row at the default scale");
            var restart = c.screen.children().stream().filter(Button.class::isInstance).map(Button.class::cast)
                    .filter(b -> b.getMessage().equals(Component.translatable("atelier.mcp.restart")))
                    .findFirst().orElseThrow();
            require(restart.visible && restart.getY() >= secretField(c).getY() + secretField(c).getHeight()
                    && restart.getY() + restart.getHeight() <= c.screen.height && secretField(c).visible,
                    "HTTP actions should be visible without scrolling");
            require(address.getValue().equals("127.0.0.1")
                    && field(c, "atelier.mcp.port") != null && secretField(c).getValue().isEmpty(),
                    "HTTP defaults were not local and authenticated");
        });

        for (int i = 0; i < 5; i++) {
            context.waitTick();
            context.takeScreenshot("atelier-refresh-" + i);
        }
        context.waitTicks(2);
        context.runOnClient(c -> {
            var stored = mcpProfile(session);
            press(c, "atelier.mcp.restart");
            require(mcpNotice(dialogOwner).equals(Component.translatable("atelier.mcp.token_required").getString())
                    && session.localMcp() && session.http() == null && secretField(c).getValue().isEmpty()
                    && stored.equals(mcpProfile(session)),
                    "An authenticated HTTP restart with no token generated a login or changed the running service");
            String first = generateMcpToken(c);
            String second = generateMcpToken(c);
            require(!second.equals(first) && masked(secretField(c), second) && stored.equals(mcpProfile(session))
                    && session.localMcp() && session.http() == null,
                    "Generating a new MCP token did not stay isolated to the masked draft");
        });
        context.waitTick();
        context.takeScreenshot("atelier-mcp-server");
        context.runOnClient(c -> {
            var secret = secretField(c);
            secret.setValue("temporary-dialog-token");
            field(c, "atelier.mcp.port").setValue("99999");
            c.screen.onClose();
            require(secret.getValue().isEmpty() && c.screen instanceof ConnectionScreen
                    && !visibleButton(c, "atelier.mcp.auth"), "Closing did not clear the token widget");
            press(c, "atelier.apply");
            require(!(c.screen instanceof ConnectionScreen) && session.http() == null
                    && field(c, "atelier.mcp.port").getValue().equals("99999")
                    && secretField(c).getValue().equals("temporary-dialog-token"),
                    "Invalid port did not reopen the service draft");
            c.screen.onClose();
            press(c, "atelier.settings.restore");
            LayoutChecks.switchTransport(c);
            require(field(c, "atelier.mcp.port").getValue().equals("0") && secretField(c).getValue().isEmpty(),
                    "Restore kept unsaved listener settings");
            press(c, "atelier.mcp.auth");
            field(c, "atelier.mcp.address").setValue("192.0.2.1");
            require(session.http() == null, "Editing an insecure draft started a listener");
        });

        context.waitTicks(5);
        context.takeScreenshot("atelier-mcp-warning");
        resizeServiceDialog(context, dialogOwner);
        String mcpToken = context.computeOnClient(c -> {
            field(c, "atelier.mcp.address").setValue("127.0.0.1");
            press(c, "atelier.mcp.auth");
            require("127.0.0.1".equals(field(c, "atelier.mcp.address").getValue()) && secretField(c).visible,
                    "Restore local authenticated listener before startup");
            String generated = generateMcpToken(c);
            press(c, "atelier.mcp.restart");
            var saved = mcpProfile(session);
            require(session.http() != null && !session.ready(), "HTTP startup reported an active client");
            require(saved.http() && saved.settings().authenticate() && generated.equals(saved.settings().token())
                    && masked(secretField(c), generated), "Restart did not persist and mask the generated token");
            return generated;
        });

        context.waitTicks(4);
        context.takeScreenshot("atelier-mcp-http");
        context.runOnClient(c -> {
            require(session.http() != null && !session.ready(), "Starting HTTP needs a peer handshake");
            c.screen.onClose();
        });
        context.waitTicks(7);
        context.takeScreenshot("atelier-mcp-home");
        var checkStop = httpContext(context);
        context.runOnClient(c -> press(c, "atelier.mcp.manage"));
        context.runOnClient(c -> {
            require(masked(secretField(c), mcpToken), "Reopened MCP controls did not refill the masked token");
            var listener = session.http();
            press(c, "atelier.mcp.stop");
            require(listener.isOpen() && visibleButton(c, "atelier.mcp.confirm_stop"),
                    "Stopping a shared listener did not wait for confirmation");
            press(c, "atelier.mcp.confirm_stop");

            require(!listener.isOpen() && !session.connected() && !session.ready(),
                    "Stopping HTTP did not release ownership");
            press(c, "atelier.mcp.start");
            press(c, "atelier.mcp.stop");
            if (visibleButton(c, "atelier.mcp.confirm_stop")) {
                press(c, "atelier.mcp.confirm_stop");
            }

            require(!session.connected() && session.http() == null, "MCP shutdown left a listener");
            c.screen.onClose();
            press(c, "atelier.mcp.transport");
            press(c, "STDIO");
            press(c, "atelier.mcp.manage");
            press(c, "atelier.mcp.start");
            c.screen.onClose();
            require(session.localMcp() && session.http() == null, "Unexpected HTTP restart");
            checkStop.run();
        });

        context.runOnClient(c -> {
            press(c, "atelier.modes");
            press(c, "atelier.harness");
            press(c, "atelier.claude_open");
            require(session.localMcp() && !session.canAttach(), "Switch to Claude while waiting");
            require(visibleButton(c, "atelier.advanced") && visibleButton(c, "atelier.copy")
                    && !visibleButton(c, "atelier.mcp.manage"), "Claude home controls");
            press(c, "atelier.advanced");
            require(visibleButton(c, "atelier.agent.settings") && !visibleButton(c, "atelier.api.send"),
                    "Claude advanced settings should offer agent limits, not image policy");
            c.screen.onClose();
            press(c, "atelier.disconnect");
        });

        workspaceWindows(context, session);

        for (int i = 0; i < 4; i++) {
            context.waitTick();
            context.takeScreenshot("atelier-close-" + i);
        }
        var offline = context.computeOnClient(client -> {
            var chat = (AtelierScreen) client.screen;
            require(chat.children().stream().noneMatch(EditBox.class::isInstance), "Editable offline message field");
            chat.keyPressed(GLFW.GLFW_KEY_ENTER, 0, 0);
            chat.keyPressed(GLFW.GLFW_KEY_ESCAPE, 0, 0);
            require(client.screen == null && session.lines().isEmpty() && session.draft().isEmpty(),
                    "Offline Esc submitted or stayed open");
            return chat;
        });
        context.getInput().pressKey(binding(context, "key.axiom_atelier.open"));
        context.waitFor(client -> client.screen == offline, 40);
        context.runOnClient(client -> {
            var state = session.workspace();
            var frame = offline.frameBounds();
            int top = frame.top() > 4 ? frame.top() - 4 : frame.top() + 4;
            LayoutChecks.drag(offline, frame.left(), top);
            require(state.top == top, "Dragging the reopened chat did not retain its position");
            require(visibleButton(client, "screen.atelier.close"), "Moving chat hid the close control");
            client.screen.keyPressed(GLFW.GLFW_KEY_ESCAPE, 0, 0);
            require(state.hasPassive() && client.screen == null, "Esc did not leave passive chat");
        });

        context.waitTicks(8);
        context.runOnClient(client -> require(session.workspace().hudWindows(client) instanceof AtelierScreen,
                "The chat did not stay on the HUD after its fade settled"));
        context.takeScreenshot("atelier-passive");
        context.getInput().pressKey(GLFW.GLFW_KEY_F1);
        context.waitFor(client -> client.options.hideGui, 40);
        context.waitTicks(5);
        context.takeScreenshot("atelier-passive-f1");
        context.runOnClient(client -> session.workspace().set("chatInF1", true));
        context.waitTicks(5);
        context.takeScreenshot("atelier-passive-f1-chat");
        context.runOnClient(client -> session.workspace().set("chatInF1", false));
        context.getInput().pressKey(GLFW.GLFW_KEY_F1);
        context.waitFor(client -> !client.options.hideGui, 40);
        context.getInput().pressKey(binding(context, "key.atelier.focus"));
        context.waitFor(client -> client.screen == offline, 40);
        context.runOnClient(client -> {
            press(client, "screen.atelier.close");
            require(!session.workspace().hasPassive() && client.screen == null, "Close left a passive window");
            client.setScreen(new AtelierScreen(session, session.anchors()));
            press(client, "screen.atelier.connections");
            press(client, "atelier.tab.chat");
            press(client, "atelier.close_on_escape");
            client.screen.onClose();
            require(client.screen instanceof SettingsPrompt, "Esc lost an outstanding preference change");
            press(client, "atelier.settings.discard");
            require(!session.workspace().flag("closeOnEscape"), "Discard applied an unsaved preference");
            press(client, "screen.atelier.connections");
            press(client, "atelier.tab.chat");
            press(client, "atelier.close_on_escape");
            press(client,
                    visibleButton(client, "atelier.settings.save")
                            ? "atelier.settings.save"
                            : "atelier.settings.save_short");
            client.screen.keyPressed(GLFW.GLFW_KEY_ESCAPE, 0, 0);
            require(!session.workspace().hasPassive() && client.screen == null, "Esc preference ignored");
            session.workspace().set("closeOnEscape", false);
            session.workspace().top = -1;
            session.workspace().left = 8;
        });
    }

    private static void workspaceWindows(ClientGameTestContext context, AtelierSession session) {
        var workspace = session.workspace();
        var settings = context.computeOnClient(c -> (ConnectionScreen) c.screen);
        var chat = context.computeOnClient(c -> settings.find(AtelierScreen.class));
        int scale = context.computeOnClient(c -> c.options.guiScale().get());
        context.runOnClient(c -> {
            require(chat != null, "Missing background chat");
            c.options.guiScale().set(1);
            c.resizeDisplay();
            var before = settings.frameBounds();
            var tab = requireTab(settings, "atelier.tab.chat");
            int x = tab.getX();
            int y = tab.getY();
            LayoutChecks.drag(settings, 40, 32);
            var after = settings.frameBounds();
            require(tab.getX() - x == after.left() - before.left() && tab.getY() - y == after.top() - before.top(),
                    "Dragging settings did not move its controls with the frame");
            settings.mouseClicked(0, 0, 0);
            require(c.screen == null && workspace.hudWindows(c) == settings, "No passive settings and chat");
        });
        context.waitTicks(8);
        var list = context.computeOnClient(c -> {
            var opened = new SelectionScreen(null, session.anchors(), null);
            c.setScreen(opened);
            require(opened.find(AtelierScreen.class) == chat && opened.find(ConnectionScreen.class) == settings,
                    "Opening an independent selection screen split the workspace");
            return opened;
        });
        context.waitTicks(8);
        context.runOnClient(c -> {
            var tab = requireTab(settings, "atelier.tab.chat");
            int x = tab.getX() + tab.getWidth() / 2;
            int y = tab.getY() + tab.getHeight() / 2;
            LayoutChecks.drag(list, x - 4, y - 34);
            LayoutChecks.partialOverlap(list, settings);
            list.mouseClicked(x, y, 0);
            require(c.screen == list, "The overlapped settings tab received a click through the selection screen");
        });
        context.takeScreenshot("atelier-selection-settings-overlap");
        context.runOnClient(c -> {
            var tab = requireTab(settings, "atelier.tab.chat");
            list.mouseClicked(tab.getX() + 3, tab.getY() + tab.getHeight() / 2, 0);
            require(c.screen == settings && visibleButton(c, "atelier.close_on_escape")
                    && settings.find(SelectionScreen.class) == list,
                    "The exposed settings tab did not take focus and handle the click");
        });
        for (int frame = 0; frame < 4; frame++) {
            context.waitTick();
            context.takeScreenshot("atelier-selection-settings-focus-" + frame);
        }
        context.runOnClient(c -> {
            settings.mouseClicked(0, 0, 0);
            require(c.screen == null && workspace.hasPassive(), "The refocused workspace did not fade to the HUD");
        });
        context.getInput().pressKey(binding(context, "key.atelier.manage"));
        context.waitFor(c -> c.screen == list, 40);
        context.runOnClient(c -> {
            require(list.find(ConnectionScreen.class) == settings && list.find(AtelierScreen.class) == chat,
                    "Reopening selections dropped a window");
            list.keyPressed(GLFW.GLFW_KEY_ESCAPE, 0, 0);
            require(c.screen == settings, "Esc did not return to the last focused settings");
            settings.keyPressed(GLFW.GLFW_KEY_ESCAPE, 0, 0);
            require(c.screen == chat, "Esc did not return to the original chat");
            c.options.guiScale().set(scale);
            c.resizeDisplay();
        });
    }

    private static Runnable httpContext(ClientGameTestContext context) {
        var session = AtelierClient.session();
        var endpoint = context.computeOnClient(c -> {
            var anchors = session.anchors();
            anchors.add(BlockPos.ZERO);
            anchors.rename(0, "HttpVisible");
            anchors.add(BlockPos.ZERO.east());
            anchors.rename(1, "HttpHidden");
            anchors.permission(anchors.entries().getLast(), Permission.DENY);
            return session.http().configuration();
        });
        HistoryProbe.awaitSite(context, true);

        try (var client = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY)
                .build()) {
            var request = HttpRequest.newBuilder(URI.create(endpoint.get("url").getAsString()))
                    .timeout(Duration.ofSeconds(5))
                    .header("Authorization", endpoint.getAsJsonObject("headers").get("Authorization").getAsString())
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json, text/event-stream")
                    .header("MCP-Protocol-Version", "2025-11-25");
            var handler = HttpResponse.BodyHandlers.ofString();
            var init = request.POST(HttpRequest.BodyPublishers.ofString("""
                    {"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25"}}
                    """)).build();
            var route = "Mcp-Session-Id";
            var primary = client.sendAsync(init, handler).join().headers().firstValue(route).orElseThrow();
            var secondary = client.sendAsync(init, handler).join().headers().firstValue(route).orElseThrow();
            var book = session.conversations();
            var discovery = client.sendAsync(request.copy().setHeader(route, primary)
                    .POST(HttpRequest.BodyPublishers.ofString("""
                            {"jsonrpc":"2.0","id":2,"method":"tools/list"}
                            """)).build(), handler);
            context.waitFor(c -> discovery.isDone(), 200);
            context.runOnClient(c -> {
                require(discovery.join().statusCode() == 200 && discovery.join().body().contains("atelier_context")
                        && !session.ready() && session.http().pending().isEmpty(),
                        "Tool discovery incorrectly admitted a caller");
                book.create();
                require(!session.ready(), "Creating before a caller requested binding opened a conversation");
            });

            var waiting = client.sendAsync(httpTool(request, primary, 3), handler);
            context.waitFor(c -> waiting.isDone(), 200);
            expectHttpBinding(waiting.join());
            context.runOnClient(c -> {
                require(!session.ready(), "A real but unbound tool call made the session ready");
                book.create();
                require(session.ready(), "Explicitly binding the first caller did not activate the existing slot");
            });
            var reply = client.sendAsync(httpTool(request, primary, 4), handler);
            context.waitFor(c -> reply.isDone(), 200);
            var data = reply.join().body();
            require(reply.join().statusCode() == 200 && data.contains("HttpVisible") && !data.contains("HttpHidden"),
                    "HTTP did not return the filtered world context");
            var peer = client.sendAsync(httpTool(request, secondary, 5), handler);
            context.waitFor(c -> peer.isDone(), 200);
            expectHttpBinding(peer.join());
            var other = context.computeOnClient(c -> {
                book.create();
                return book.active();
            });
            context.runOnClient(c -> require(other != session && other.ready() && session.ready()
                    && other.http() == session.http(), "Two HTTP clients did not get separate conversations"));
            mcpConfirmation(context, client, request, primary, secondary, session, other);
            context.runOnClient(c -> {
                book.select(other);
                require(other.send("Secondary HTTP") && session.send("Primary HTTP"), "HTTP queue rejected");
            });

            var one = client.sendAsync(httpTool(request, primary, 6), handler);
            var two = client.sendAsync(httpTool(request, secondary, 7), handler);
            context.waitFor(c -> one.isDone() && two.isDone(), 200);
            require(one.join().body().contains("Primary HTTP") && !one.join().body().contains("Secondary HTTP")
                    && two.join().body().contains("Secondary HTTP") && !two.join().body().contains("Primary HTTP"),
                    "HTTP switched with the foreground conversation");
            context.runOnClient(c -> {
                other.draft("Unsubmitted on secondary HTTP");
                require(other.send("Old HTTP peer did not collect this"), "Could not queue the disconnect fixture");
            });
            var end = client.sendAsync(request.copy().setHeader(route, secondary).DELETE().build(), handler);
            context.waitFor(c -> end.isDone() && !other.connected(), 200);
            require(end.join().statusCode() == 204
                    && client.sendAsync(httpTool(request, secondary, 8), handler).join().statusCode() == 404,
                    "Deleted HTTP binding accepted a tool call");
            var replacement = client.sendAsync(init, handler).join().headers().firstValue(route).orElseThrow();
            var waitingReplacement = client.sendAsync(httpTool(request, replacement, 9), handler);
            context.waitFor(c -> waitingReplacement.isDone(), 200);
            expectHttpBinding(waitingReplacement.join());
            context.runOnClient(c -> {
                book.resumeSelected();
                require(!other.ready() && book.canResume(other) && session.http().pending().size() == 1,
                        "Opening archived HTTP history claimed its pending peer or hid the manual action");
                book.resume(other);
                require(other.ready() && book.active() == other
                        && other.draft().equals("Unsubmitted on secondary HTTP")
                        && other.lines().stream().anyMatch(line -> line.text().equals("Secondary HTTP")),
                        "Resuming the selected HTTP chat lost its history or unsent draft");
            });
            var afterResume = client.sendAsync(httpTool(request, replacement, 10), handler);
            context.waitFor(c -> afterResume.isDone(), 200);
            require(afterResume.join().statusCode() == 200
                    && !afterResume.join().body().contains("Old HTTP peer did not collect this"),
                    "Resuming the HTTP binding replayed the former recipient's uncollected message");
            context.runOnClient(c -> require(other.send("Fresh HTTP after resume"), "Resumed HTTP queue rejected"));
            var fresh = client.sendAsync(httpTool(request, replacement, 11), handler);
            context.waitFor(c -> fresh.isDone(), 200);
            require(fresh.join().body().contains("Fresh HTTP after resume"),
                    "A fresh call did not collect the new instruction from the resumed chat");
            var answer = client.sendAsync(request.copy().setHeader(route, replacement)
                    .POST(HttpRequest.BodyPublishers.ofString("""
                            {"jsonrpc":"2.0","id":12,"method":"tools/call","params":{
                              "name":"atelier_message","arguments":{"text":"Secondary HTTP complete"}}}
                            """)).build(), handler);
            context.waitFor(c -> answer.isDone(), 200);
            require(answer.join().statusCode() == 200 && answer.join().body().contains("displayed"),
                    "The resumed HTTP task did not complete");
            return context.computeOnClient(c -> {
                other.draft("");
                book.select(session);
                require(session.ready(), "HTTP tool did not claim the session");
                session.anchors().clear();
                return ConversationTest.stopBeforeMcpRestart(session, other);
            });
        }
    }

    private static void mcpConfirmation(ClientGameTestContext context, HttpClient client, HttpRequest.Builder request,
            String primary, String secondary, AtelierSession root, AtelierSession other) {
        var owner = context.computeOnClient(c -> (ConnectionScreen) c.screen);
        String jobs = Component.translatable("atelier.mcp.stops_work").getString();
        String shared = Component.translatable("atelier.mcp.shared_scope", 2).getString();
        var listener = context.computeOnClient(c -> {
            require(!root.stoppable() && !root.waitingForPlayer() && !other.stoppable() && !other.waitingForPlayer(),
                    "Expected two idle attached sessions before testing stop confirmation");
            var http = root.http();
            press(c, "atelier.mcp.manage");
            press(c, "atelier.mcp.stop");
            String warning = mcpNotice(owner);
            require(http.isOpen() && visibleButton(c, "atelier.mcp.confirm_stop")
                    && warning.contains(shared) && !warning.contains(jobs),
                    "Idle stop did not warn about shared scope");
            return http;
        });

        var secondaryQuestion = client.sendAsync(httpQuestion(request, secondary, 13),
                HttpResponse.BodyHandlers.ofString());
        context.waitFor(c -> other.waitingForPlayer() || secondaryQuestion.isDone(), 100);
        context.runOnClient(c -> {
            require(other.waitingForPlayer() && !secondaryQuestion.isDone(), "Secondary question did not wait");
            press(c, "atelier.mcp.confirm_stop");
            String warning = mcpNotice(owner);
            require(root.http() == listener && listener.isOpen() && root.ready() && other.ready()
                    && other.waitingForPlayer() && !secondaryQuestion.isDone(),
                    "Stale stop confirmation interrupted a newly pending question");
            require(visibleButton(c, "atelier.mcp.confirm_stop") && warning.contains(jobs) && warning.contains(shared),
                    "Stop did not request new consent with both warnings");
            press(c, "screen.atelier.close");
            press(c, "atelier.mcp.manage");
            press(c, "atelier.mcp.restart");
            require(visibleButton(c, "atelier.mcp.confirm_restart") && mcpNotice(owner).contains(jobs)
                    && !root.stoppable() && !root.waitingForPlayer() && other.waitingForPlayer(),
                    "Restart did not ask before interrupting the secondary question");
            other.team().question().answer(0);
        });
        context.waitFor(c -> secondaryQuestion.isDone(), 100);
        var secondaryReply = secondaryQuestion.join();
        require(secondaryReply.statusCode() == 200 && secondaryReply.body().contains("Continue"),
                "Secondary answer did not reach its client");

        // Keep both the attached count and the number of at-risk sessions unchanged.
        var primaryQuestion = client.sendAsync(httpQuestion(request, primary, 14),
                HttpResponse.BodyHandlers.ofString());
        context.waitFor(c -> root.waitingForPlayer() || primaryQuestion.isDone(), 100);
        context.runOnClient(c -> {
            require(root.waitingForPlayer() && !other.stoppable() && !other.waitingForPlayer()
                    && !primaryQuestion.isDone(), "Work did not move to the primary session");
            press(c, "atelier.mcp.confirm_restart");
            String warning = mcpNotice(owner);
            require(root.http() == listener && listener.isOpen() && root.ready() && other.ready()
                    && root.waitingForPlayer() && !primaryQuestion.isDone(),
                    "Stale restart confirmation interrupted work that moved to another session");
            require(visibleButton(c, "atelier.mcp.confirm_restart") && warning.contains(jobs)
                    && warning.contains(shared), "Restart did not request new consent for the changed scope");
            press(c, "screen.atelier.close");
            root.team().question().answer(0);
        });
        context.waitFor(c -> primaryQuestion.isDone(), 100);
        var primaryReply = primaryQuestion.join();
        require(primaryReply.statusCode() == 200 && primaryReply.body().contains("Continue"),
                "Primary answer did not reach its client");
    }

    private static String mcpNotice(ConnectionScreen owner) {
        try {
            var notice = McpScreen.class.getDeclaredField("notice");
            notice.setAccessible(true);
            return ((Component) notice.get(owner.form)).getString();
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError(failure);
        }
    }

    private static HttpRequest httpQuestion(HttpRequest.Builder request, String route, int id) {
        return request.copy().setHeader("Mcp-Session-Id", route).POST(HttpRequest.BodyPublishers.ofString("""
                {"jsonrpc":"2.0","id":%d,"method":"tools/call","params":{"name":"atelier_team","arguments":{
                  "op":"ask","question":"Continue this conversation?","choices":["Continue","Pause"]}}}
                """.formatted(id))).build();
    }

    private static HttpRequest httpTool(HttpRequest.Builder request, String route, int id) {
        return request.copy().setHeader("Mcp-Session-Id", route).POST(HttpRequest.BodyPublishers.ofString("""
                {"jsonrpc":"2.0","id":%d,"method":"tools/call","params":{"name":"atelier_context","arguments":{}}}
                """.formatted(id))).build();
    }

    private static void expectHttpBinding(HttpResponse<String> response) {
        require(response.statusCode() == 200, "HTTP did not accept the authenticated transport");
        var result = JsonParser.parseString(response.body()).getAsJsonObject().getAsJsonObject("result");
        require(result != null && "waiting_for_binding".equals(result.get("state").getAsString())
                && !result.get("retryable").getAsBoolean() && !response.body().contains("HttpVisible"),
                "HTTP executed or queued a tool call before binding");
    }

    private static void remoteHttp(Minecraft client) {
        var session = AtelierClient.session();
        var confirmations = session.descriptor().resolveSibling("http-consents.txt");
        require(Files.notExists(confirmations, LinkOption.NOFOLLOW_LINKS),
                "HTTP confirmation test requires no previous destination approvals");
        var previous = savedApi(session);
        try {
            remoteHttp(client, session, previous, confirmations);
        } catch (IOException failure) {
            throw new AssertionError("Could not check isolated HTTP confirmation", failure);
        } finally {
            session.disconnect();
            try {
                Files.deleteIfExists(confirmations);
                apiProfiles(session).save(previous);
                session.workspace().rememberProvider(previous.providerKey());
            } catch (IOException failure) {
                throw new AssertionError("Could not restore the original fixture API profile", failure);
            }
        }
    }

    private static void remoteHttp(Minecraft client, AtelierSession session, ApiProfile previous, Path confirmations)
            throws IOException {
        var parent = (ConnectionScreen) client.screen;
        var form = new ApiScreen(parent, session);
        parent.edit(form);
        resize(client);
        press(client, "atelier.api.model_settings");
        field(client, "atelier.api.model").setValue("synthetic-model");
        client.screen.onClose();
        endpointPage(client);
        EditBox endpoint = field(client, "atelier.api.endpoint");
        endpoint.setValue("https://example.invalid/chat");
        require(form.httpWarning().getString().isEmpty(), "HTTPS showed a warning");
        endpoint.setValue("http://localhost:1234/chat");
        require(form.httpWarning().getString().isEmpty(), "Loopback HTTP showed a warning");
        endpoint.setValue("http://EXAMPLE.invalid/synthetic-private-path");
        secretField(client).setValue(FIXTURE_API_KEY);
        require(form.httpWarning().equals(Component.translatable("atelier.api.http_warning")),
                "Remote HTTP did not show its persistent warning");
        require(client.font.width(form.httpWarning()) <= endpoint.getWidth(), "HTTP warning exceeds the URL field");

        for (boolean escape : List.of(false, true)) {
            fromEndpoint(client);
            resize(client);
            press(client, "atelier.apply");
            require(client.screen instanceof SettingsPrompt && !session.connected(),
                    "Unconfirmed HTTP reached the connection");
            require(reveal(client, "gui.cancel") instanceof Panel.Action
                    && reveal(client, "atelier.api.http_accept") instanceof Panel.Action,
                    "HTTP confirmation lost panel controls");
            String warning = ((SettingsPrompt) client.screen).getNarrationMessage().getString();
            require(warning.contains("example.invalid") && !warning.contains("synthetic-private-path")
                    && !warning.contains(FIXTURE_API_KEY), "Insecure destination is hidden or leaked a secret");
            resize(client);
            if (escape) {
                client.screen.keyPressed(GLFW.GLFW_KEY_ESCAPE, 0, 0);
            } else {
                press(client, "gui.cancel");
            }

            endpointPage(client);
            require(client.screen == parent && parent.form == form
                    && secretField(client).getValue().equals(FIXTURE_API_KEY),
                    "Cancelling HTTP lost the form or masked key");
            require(!session.connected() && !Files.exists(confirmations), "Cancelled HTTP was sent or saved");
        }

        fromEndpoint(client);
        resize(client);
        press(client, "atelier.apply");
        resize(client);
        press(client, "atelier.api.http_accept");
        require(client.screen == parent && session.connected() && !session.busy(), "HTTP approval did not connect");
        var approved = savedApi(session);
        require(FIXTURE_API_KEY.equals(approved.key()) && ApiScreen.confirmedForRestore(session, approved),
                "HTTP approval did not independently persist the destination and API login");
        session.disconnect();

        var reopened = new ApiScreen(parent, session);
        parent.edit(reopened);
        resize(client);
        endpointPage(client);
        field(client, "atelier.api.endpoint").setValue("http://example.invalid:80/different-path");
        require(secretField(client).getValue().isEmpty(), "Unexpected key inheritance");
        fromEndpoint(client);
        press(client, "atelier.api.model_settings");
        field(client, "atelier.api.model").setValue("different-model");
        client.screen.onClose();
        require(reopened.httpWarning().equals(Component.translatable("atelier.api.http_warning")),
                "Remembered HTTP lost its persistent warning");
        press(client, "atelier.apply");
        require(client.screen == parent && session.connected() && !session.busy(),
                "The same destination prompted twice");
        session.disconnect();

        var replacement = savedApi(session);
        var profiles = apiProfiles(session);
        require(replacement.endpoint().equals(URI.create("http://example.invalid:80/different-path"))
                && replacement.key().isEmpty() && profiles.credential(previous.endpoint()).isEmpty()
                && profiles.credential(approved.endpoint()).isEmpty(),
                "The single saved profile retained keys for destinations that were replaced");

        parent.edit(new ApiScreen(parent, session));
        press(client, "atelier.api.model_settings");
        field(client, "atelier.api.model").setValue("synthetic-model");
        client.screen.onClose();
        for (String destination : List.of("example.invalid:8080", "other.invalid:80")) {
            resize(client);
            endpointPage(client);
            field(client, "atelier.api.endpoint").setValue("http://" + destination + "/chat");
            fromEndpoint(client);
            press(client, "atelier.apply");
            require(client.screen instanceof SettingsPrompt, "A different HTTP destination skipped confirmation");
            client.screen.keyPressed(GLFW.GLFW_KEY_ESCAPE, 0, 0);
        }

        press(client, "atelier.settings.restore");
        press(client, "atelier.tab.ai");
        require(client.screen == parent && !session.connected(), "Changing the HTTP destination connected");
        var saved = Files.readAllLines(confirmations);
        require(saved.size() == 1 && saved.getFirst().matches("[0-9a-f-]{36}"),
                "HTTP configuration should contain only one opaque destination ID");
        require(ApiScreen.confirmedForRestore(session, replacement)
                && !ApiScreen.confirmedForRestore(session, new ApiProfile(
                        URI.create("http://example.invalid:8080/chat"), "", replacement.options()))
                && !ApiScreen.confirmedForRestore(session, new ApiProfile(
                        URI.create("http://other.invalid:80/chat"), "", replacement.options())),
                "The independent saved approval allowed another HTTP destination");
        Files.delete(confirmations);
        require(!ApiScreen.confirmedForRestore(session, replacement),
                "A saved API profile itself granted remote HTTP consent");
    }

    private static ApiProfile.Store apiProfiles(AtelierSession session) {
        return new ApiProfile.Store(session.configDirectory().resolve("api.toml"),
                session.legacyDirectory().resolve("api-profiles.json"));
    }

    private static ApiProfile savedApi(AtelierSession session) {
        try {
            var profile = apiProfiles(session).saved();
            require(profile != null, "Expected the saved fixture API profile");
            return profile;
        } catch (IOException failure) {
            throw new AssertionError("Could not read the saved fixture API profile", failure);
        }
    }

    private static HttpMcp.Profile mcpProfile(AtelierSession session) {
        try {
            return HttpMcp.Profile.read(session.configDirectory(), session.legacyDirectory());
        } catch (IOException failure) {
            throw new AssertionError("Could not read the saved fixture MCP settings", failure);
        }
    }

    private static String generateMcpToken(Minecraft client) {
        var control = reveal(client, "atelier.mcp.generate");
        var token = secretField(client);
        try {
            var icon = Panel.Action.class.getDeclaredField("icon");
            icon.setAccessible(true);
            require(control instanceof Panel.Action && icon.get(control) == Panel.Icon.REFRESH
                    && control.getWidth() == control.getHeight() && control.getHeight() == token.getHeight()
                    && control.getX() - token.fieldRight() == Panel.GAP && control.getY() == token.getY(),
                    "The MCP token generator was not a compact icon beside the masked field");
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError("Could not inspect the MCP generator icon", failure);
        }
        var screen = client.screen;
        double x = control.getX() + control.getWidth() / 2.0;
        double y = control.getY() + control.getHeight() / 2.0;
        require(screen.mouseClicked(x, y, GLFW.GLFW_MOUSE_BUTTON_LEFT), "The MCP generator icon ignored a click");
        screen.mouseReleased(x, y, GLFW.GLFW_MOUSE_BUTTON_LEFT);
        var field = secretField(client);
        String value = field.getValue();
        require(value.matches("[0-9a-f]{64}") && screen.getFocused() == field,
                "The MCP generator did not fill and focus the masked token field");
        return value;
    }

    private static boolean masked(SecretEditBox field, String value) {
        return value.equals(field.getValue()) && field.createNarrationMessage().equals(field.getMessage());
    }

    private static void endpointPage(Minecraft client) {
        press(client, "atelier.advanced");
        press(client, "atelier.api.interface");
    }

    private static void fromEndpoint(Minecraft client) {
        client.screen.onClose();
        client.screen.onClose();
    }

    private static SecretEditBox secretField(Minecraft client) {
        for (var child : client.screen.children()) {
            if (child instanceof SecretEditBox field) {
                return field;
            }
        }

        throw new AssertionError("API key input was not found");
    }

    private static EditBox field(Minecraft client, String key) {
        Component label = Component.translatable(key);
        for (var child : client.screen.children()) {
            if (child instanceof EditBox field && field.getMessage().equals(label)) {
                return field;
            }
        }

        throw new AssertionError("API input was not found: " + key);
    }

    private static void resize(Minecraft client) {
        client.screen.resize(client, 320, 180);
        if (client.screen instanceof ConnectionScreen) {
            verifyFooter(client);
        }
    }

    private static void resizeServiceDialog(ClientGameTestContext context, ConnectionScreen owner) {
        var dialog = context.computeOnClient(c -> c.screen);
        int scale = context.computeOnClient(c -> c.options.guiScale().get());
        int width = context.computeOnClient(c -> dialog.width);
        try {
            context.runOnClient(c -> {
                c.options.guiScale().set(c.getWindow().getGuiScale() == 1 ? 2 : 1);
                c.resizeDisplay();
            });

            context.waitTicks(5);
            context.runOnClient(c -> {
                require(c.screen == dialog && dialog.width != width && owner.width == dialog.width
                        && owner.height == dialog.height, "Settings did not resize behind the service dialog");
                require(field(c, "atelier.mcp.address").getValue().equals("192.0.2.1")
                        && field(c, "atelier.mcp.port").getValue().equals("0"),
                        "Resizing lost the HTTP listener draft");
                LayoutChecks.centeredService(c, owner);
            });
        } finally {
            context.runOnClient(c -> {
                c.options.guiScale().set(scale);
                c.resizeDisplay();
            });

            context.waitTicks(5);
        }
        context.runOnClient(c -> require(c.screen == dialog && dialog.width == width
                && owner.width == width && owner.height == dialog.height, "Service dialog did not restore its layout"));
    }

    private static void settingsInEnglish(ClientGameTestContext context) {
        var before = context.computeOnClient(c -> c.getLanguageManager().getSelected());
        int scale = context.computeOnClient(c -> c.options.guiScale().get());
        try {
            context.runOnClient(c -> {
                LayoutChecks.language(c, "en_us");
                require(Component.translatable("atelier.apply").getString().equals("Apply"),
                        "English settings missing");
                resize(c);
                c.screen.resize(c, c.getWindow().getGuiScaledWidth(), c.getWindow().getGuiScaledHeight());
                verifyFooter(c);
            });

            context.waitTicks(5);
            context.takeScreenshot("atelier-settings-en");
            context.runOnClient(c -> {
                c.options.guiScale().set(1);
                c.resizeDisplay();
                verifyFooter(c);
            });
            context.waitTicks(6);
            context.takeScreenshot("atelier-settings-wide-en");
        } finally {
            context.runOnClient(c -> {
                LayoutChecks.language(c, before);
                c.options.guiScale().set(scale);
                c.resizeDisplay();
                verifyFooter(c);
            });
        }
    }

    private static void verifyFooter(Minecraft client) {
        Function<String, Button> control = key -> client.screen.children().stream()
                .filter(Button.class::isInstance).map(Button.class::cast)
                .filter(b -> b.visible && b.getMessage().equals(Component.translatable(key)))
                .findFirst().orElseThrow(() -> new AssertionError("Missing settings control " + key));
        Button restore = control.apply("atelier.settings.restore");
        Button apply = control.apply("atelier.apply");
        Button save = control.apply(visibleButton(client, "atelier.settings.save")
                ? "atelier.settings.save"
                : "atelier.settings.save_short");
        int rail = Math.clamp(((ConnectionScreen) client.screen).frameBounds().width() / 4, 86, 92);

        for (String key : List.of("atelier.settings.failed", "atelier.settings.conflict",
                "atelier.settings.saving", "atelier.settings.dirty", "atelier.applied")) {
            var lines = Component.translatable(key).getString().split("\n");
            boolean marked = !key.equals("atelier.settings.saving") && !key.equals("atelier.settings.dirty");
            require(lines.length <= 2 && client.font.width(lines[0]) + (marked ? 14 : 0) <= rail - 16
                    && (lines.length == 1 || client.font.width(lines[1]) <= rail - 16),
                    "Settings feedback would be clipped: " + key);
        }

        int w = restore.getWidth();
        require(restore.getY() == apply.getY() && apply.getY() == save.getY()
                && w == save.getWidth() && w == apply.getWidth()
                && restore.getHeight() == apply.getHeight() && apply.getHeight() == save.getHeight()
                && apply.getX() - restore.getX() == w + Panel.GAP && save.getX() - apply.getX() == w + Panel.GAP
                && save.getX() + w == control.apply("screen.atelier.close").getX()
                        + control.apply("screen.atelier.close").getWidth(),
                "Footer must be evenly spaced and right aligned");

        for (Button button : List.of(restore, apply, save)) {
            require(client.font.width(button.getMessage()) <= w - 6, "Footer label clipped");
        }
    }

    public static boolean visibleButton(Minecraft client, String key) {
        return client.screen.children().stream()
                .anyMatch(child -> child instanceof Button b && b.getMessage().equals(Component.translatable(key)));
    }

    public static void build(Minecraft c) {
        var button = c.screen.children().stream()
                .filter(child -> child instanceof Button b && b.getMessage().equals(
                        Component.translatable("atelier.design.build")))
                .map(Button.class::cast).findFirst().orElseThrow();
        require(button.active, "Approval button inactive");
        button.onPress();
        c.screen.tick();
        require(visibleButton(c, "atelier.stop") && !visibleButton(c, "screen.atelier.send"),
                "Approval did not replace send with stop");
    }

    private static Button rewindButton(Minecraft client, String key) {
        return client.screen.children().stream().filter(Button.class::isInstance).map(Button.class::cast)
                .filter(b -> b.visible && b.getMessage().equals(Component.translatable("atelier.rewind." + key)))
                .findFirst().orElseThrow();
    }

    private static void chooseRewind(Minecraft client, String key) {
        var button = rewindButton(client, key);
        require(button.active, "Disabled rewind option " + key);
        button.onPress();
    }

    private static void openRewind(Minecraft c, String message) {
        var chat = (AtelierScreen) c.screen;
        var area = chat.detailBounds(chat.width, chat.height);
        int x = area.right() - 20;

        for (int y = area.bottom() - 1; y >= area.top(); y--) {
            var prompt = chat.historyAction(x, y);
            if (prompt != null && prompt.player() && prompt.text().equals(message)
                    && chat.contentClick(x, y)) {
                return;
            }
        }
        throw new AssertionError("Missing rewind target: " + message);
    }

    public static void draftRewind(ClientGameTestContext context) {
        var session = AtelierClient.session();
        context.runOnClient(c -> c.setScreen(new AtelierScreen(session, session.anchors())));
        context.waitTicks(7);
        context.runOnClient(c -> openRewind(c, "调整设计方案"));
        context.waitFor(c -> visibleButton(c, "atelier.rewind.draft_work"), 100);
        context.runOnClient(c -> require(rewindButton(c, "draft_work").active && rewindButton(c, "draft_both").active
                && !visibleButton(c, "atelier.rewind.work") && !visibleButton(c, "atelier.rewind.both"),
                "An editable design was presented as a world rollback"));
        context.takeScreenshot("atelier-rewind-draft");
        context.runOnClient(c -> {
            chooseRewind(c, "cancel");
            c.setScreen(null);
        });
    }

    public static void changeDuringRewind(ClientGameTestContext context, Runnable change) {
        var session = AtelierClient.session();
        context.runOnClient(c -> c.setScreen(new AtelierScreen(session, session.anchors())));
        context.waitTicks(7);
        var position = context.computeOnClient(c -> {
            openRewind(c, "Rewind test");
            require(!rewindButton(c, "both").active && !rewindButton(c, "work").active,
                    "Work rollback was enabled before the server replied");
            var button = rewindButton(c, "chat");
            require(button.active && rewindButton(c, "cancel").active, "Chat rewind blocked by work check");
            return button.getRectangle();
        });
        context.waitFor(c -> rewindButton(c, "both").active, 100);
        change.run();
        context.runOnClient(c -> {
            require(position.equals(rewindButton(c, "chat").getRectangle())
                    && rewindButton(c, "work").active, "Work check moved the chat rewind button");
            chooseRewind(c, "both");
        });
        expectConflict(context);
        context.runOnClient(c -> {
            int before = session.lines().size();
            chooseRewind(c, "cancel");
            require(before == session.lines().size(), "Cancellation trimmed the chat");
            c.setScreen(null);
        });
    }

    public static void rewindConflict(ClientGameTestContext context) {
        var session = AtelierClient.session();
        context.runOnClient(c -> c.setScreen(new AtelierScreen(session, session.anchors())));
        context.waitTicks(7);
        context.runOnClient(c -> openRewind(c, "Rewind test"));
        expectConflict(context);
        context.takeScreenshot("atelier-rewind-conflict");
        context.runOnClient(c -> {
            chooseRewind(c, "chat_only");
            c.setScreen(null);
        });
    }

    private static void expectConflict(ClientGameTestContext context) {
        context.waitFor(c -> visibleButton(c, "atelier.rewind.chat_only"), 100);
        context.waitTicks(6);
        context.runOnClient(c -> {
            require(visibleButton(c, "atelier.rewind.cancel") && !visibleButton(c, "atelier.rewind.chat")
                    && !visibleButton(c, "atelier.rewind.work") && !visibleButton(c, "atelier.rewind.both"),
                    "Conflict allowed a world rollback");
            require(c.screen.children().stream().anyMatch(child -> child instanceof Button b && b.visible
                    && b.getMessage().equals(Component.translatable("atelier.rewind.conflict", 1))),
                    "Expected exactly one world conflict");
        });
    }

    public static void placement(ClientGameTestContext context) {
        damagedPlacement(context);
        var session = AtelierClient.session();
        context.runOnClient(c -> {
            c.setScreen(new ConnectionScreen(null, session));
            session.presets().save(Blocks.OAK_SIGN, new JsonObject());
            session.presets().save(Blocks.BARREL, new JsonObject());
            press(c, "atelier.rules.tab");
            press(c, "atelier.rules.manage");
            require(c.screen instanceof PlacementScreen, "Missing rule manager");
        });

        context.waitTicks(7);
        context.takeScreenshot("atelier-placement-rules");
        context.runOnClient(c -> {
            LayoutChecks.search(c);
            LayoutChecks.notification(c);
            LayoutChecks.switchPage(c, "atelier.rules.add", "atelier.search", "screen.atelier.close");
            var search = (Panel.Field) c.screen.children().stream().filter(Panel.Field.class::isInstance).findFirst()
                    .orElseThrow();
            search.setValue("minecraft:oak_sign");
            LayoutChecks.switchPage(c, "block.minecraft.oak_sign", "gui.back", "atelier.search",
                    "screen.atelier.close");
            require(c.screen.children().stream().filter(Panel.Field.class::isInstance).count() == 1,
                    "Rule editor should only expose block states");
            LayoutChecks.controls(c, "gui.cancel", "atelier.rules.default", "atelier.rules.save");
            require(!reveal(c, "atelier.rules.save").active, "Blank rule allowed an empty save");
            press(c, "rotation");
            press(c, "3");
            press(c, "gui.back");
            require(c.screen instanceof SettingsPrompt, "Rule edits lost on back");
            press(c, "atelier.settings.continue");
            require(c.screen instanceof PlacementScreen && reveal(c, "atelier.rules.save").active,
                    "Continue discarded the draft");
            press(c, "screen.atelier.close");
            require(c.screen instanceof SettingsPrompt, "Closing bypassed dirty rule");
            press(c, "atelier.settings.continue");
            press(c, "gui.cancel");
            press(c, "atelier.settings.discard");
            require(c.screen.children().contains(search) && search.getValue().equals("minecraft:oak_sign")
                    && session.presets().get(Blocks.OAK_SIGN).isEmpty(),
                    "Discard changed rules or lost search");
            press(c, "block.minecraft.oak_sign");
            press(c, "rotation");
            press(c, "2");
            press(c, "waterlogged");
            press(c, "false");
        });

        context.waitTicks(7);
        context.takeScreenshot("atelier-placement-properties");
        context.runOnClient(c -> {
            LayoutChecks.notification(c);
            press(c, "gui.back");
            press(c, "atelier.settings.save");
            require(c.screen instanceof PlacementScreen, "Saving while going back skipped the manager");
            var rule = session.presets().get(Blocks.OAK_SIGN);
            require(rule.size() == 2 && rule.get("rotation").getAsString().equals("2")
                    && rule.get("waterlogged").getAsString().equals("false"), "Raw states not saved");
            c.screen.onClose();
            c.setScreen(null);
        });
    }

    private static void damagedPlacement(ClientGameTestContext context) {
        var file = context.computeOnClient(c -> c.gameDirectory.toPath().toAbsolutePath()
                .resolve("ui-test-" + UUID.randomUUID()).resolve("placement.toml"));
        try {
            Files.createDirectories(file.getParent());
            String damaged = "[\"minecraft:oak_sign\"\nrotation = \"3\"";
            Files.writeString(file, damaged);
            var presets = new PlacementPresets(file);
            require(presets.unreadable() && !presets.save(null, null), "Reset accepted unreadable placement rules");
            context.runOnClient(c -> {
                c.setScreen(new PlacementScreen(null, presets));
                press(c, "atelier.rules.add");
                var search = c.screen.children().stream().filter(Panel.Field.class::isInstance)
                        .map(Panel.Field.class::cast).findFirst().orElseThrow();
                search.setValue("minecraft:oak_sign");
                press(c, "block.minecraft.oak_sign");
                press(c, "rotation");
                press(c, "3");
                press(c, "atelier.rules.save");
                require(reveal(c, "atelier.rules.save").active && presets.get(Blocks.OAK_SIGN).isEmpty(),
                        "A failed save discarded the edit or changed the active placement rule");
            });
            require(damaged.equals(Files.readString(file)), "Saving a rule overwrote the damaged file");
            Files.writeString(file, "");
            context.runOnClient(c -> {
                press(c, "atelier.rules.save");
                require(!presets.unreadable() && "3".equals(presets.get(Blocks.OAK_SIGN).get("rotation").getAsString()),
                        "The previous edit could not be retried after repair");
                c.setScreen(null);
            });
        } catch (IOException failure) {
            throw new AssertionError("Could not create isolated placement rules", failure);
        } finally {
            context.runOnClient(c -> c.setScreen(null));
            try {
                Files.deleteIfExists(file);
                Files.deleteIfExists(file.getParent());
            } catch (IOException failure) {
                throw new AssertionError("Could not remove isolated placement rules", failure);
            }
        }
    }

    public static void clickLinkedRegion(Minecraft client) {
        var chat = (AtelierScreen) client.screen;
        int x = requireTab(client.screen, "atelier.agent.tab").getX() - 60;
        for (int y = 0; y < chat.height; y++) {
            var line = chat.eventAt(y);
            if (line != null && line.region() != 0 && line.worker() == 0) {
                require(chat.mouseClicked(x, y + 2, 0), "Could not click the linked selection");
                return;
            }
        }

        throw new AssertionError("No linked selection on screen");
    }

    private static Button requireTab(Screen screen, String key) {
        return screen.children().stream().filter(Button.class::isInstance).map(Button.class::cast)
                .filter(b -> b.visible && b.active && b.getMessage().equals(Component.translatable(key))).findFirst()
                .orElseThrow(() -> new AssertionError("Missing tab: " + key));
    }

    private static void clickTab(Minecraft client, String key) {
        var tab = requireTab(client.screen, key);
        require(client.screen.mouseClicked(tab.getX() + tab.getWidth() / 2, tab.getY() + 10, 0), "Ignored tab: " + key);
    }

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

    public static void press(Minecraft client, String label) {
        Button button = reveal(client, label);
        require(button.active, "Button was not active: " + label);
        if (label.contains("confirm")) {
            LockSupport.parkNanos(340_000_000L);
        }

        button.onPress();
    }

    private static Button reveal(Minecraft client, String key) {
        String label = key.indexOf('.') >= 0 ? Component.translatable(key).getString() : key;
        for (int step = 0; step < 100; step++) {
            client.screen.mouseScrolled(160, 90, 0, 1);
        }

        for (int step = 0; step < 200; step++) {
            for (var child : client.screen.children()) {
                if (child instanceof Button button && button.getMessage().getString().equals(label)
                        && button.visible && button.getY() >= 0
                        && button.getY() + button.getHeight() <= client.screen.height) {
                    return button;
                }
            }

            client.screen.mouseScrolled(160, 90, 0, -1);
        }
        throw new AssertionError("Button could not be reached by scrolling: " + key);
    }

    private static boolean visible(Minecraft client, String key) {
        if (!(client.screen instanceof ConnectionScreen settings && settings.form instanceof SubscriptionScreen)) {
            return false;
        }
        String label = Component.translatable(key).getString();
        for (var child : client.screen.children()) {
            if (child instanceof AbstractWidget widget && widget.getMessage().getString().equals(label)
                    && widget.active) {
                return true;
            }
        }

        client.screen.mouseScrolled(160, 90, 0, -1);
        return false;
    }

    private static void require(boolean value, String message) {
        if (!value) {
            throw new AssertionError(message);
        }
    }
}
