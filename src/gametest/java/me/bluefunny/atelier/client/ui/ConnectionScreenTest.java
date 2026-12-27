package me.bluefunny.atelier.client.ui;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Function;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.moulberry.axiom.Axiom;
import com.moulberry.axiom.buildertools.BuilderToolManager;
import com.moulberry.axiom.screen.AxiomIntroductionScreen;
import com.moulberry.axiom.screen.SwitchBuilderToolScreen;

import org.lwjgl.glfw.GLFW;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.block.Blocks;

import me.bluefunny.atelier.client.Anchors.Permission;
import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.AtelierSession;
import me.bluefunny.atelier.client.ConversationTest;
import me.bluefunny.atelier.protocol.AccountQuota;
import me.bluefunny.atelier.subscription.SignIn;

public final class ConnectionScreenTest {
    private ConnectionScreenTest() {
    }

    public static void prepare() {
        var state = AtelierClient.session().workspace();
        state.set("tips.off", true);
        state.set("intro", true);
        state.set("tour", true);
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
        context.takeScreenshot("atelier-guide-finish");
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
        field.setValue("draft");
        int oldX = field.getX();
        int distance = bounds.left() >= 8 ? -4 : 4;
        screen.mouseClicked(x, y, 0);
        screen.mouseDragged(x + distance, y, 0, distance, 0);
        screen.mouseReleased(x + distance, y, 0);
        require(client.screen == screen && field.getX() == oldX + distance && field.getValue().equals("draft"),
                "Moving chat closed settings or lost edits");
        field.setValue(before);
        screen.onClose();
    }

    public static void checkCodexModels(ClientGameTestContext context) {
        LayoutChecks.quota();
        var session = AtelierClient.session();
        boolean add = context.computeOnClient(client -> !session.anchors().hasSelection());
        context.runOnClient(client -> {
            if (add) {
                session.anchors().add(client.player.blockPosition());
            }

            client.setScreen(new AtelierScreen(session, session.anchors()));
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
        context.runOnClient(client -> press(client, "atelier.reload_tier"));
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
            press(client, "gui.done");
            require(settings.tier().equals("default"), "Standard speed override was not applied");
            require(settings.model().equals(target.id()) && settings.effort().equals("high"), "Selection not applied");
        });

        context.waitTicks(7);
        context.takeScreenshot("atelier-codex-settings");
        context.runOnClient(client -> {
            client.setScreen(null);
            if (add) {
                session.anchors().undo();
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
            session.workspace().set("tour", false);
            client.setScreen(GuideScreen.setup(null, session));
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
            navigate(client, CommonComponents.GUI_CONTINUE);
            navigate(client, CommonComponents.GUI_CONTINUE);
            navigate(client, CommonComponents.GUI_DONE);
            require(client.screen instanceof AtelierScreen && AtelierClient.session().workspace().flag("tour"),
                    "Integrated guide did not finish on chat");
            client.screen.onClose();
            AtelierClient.session().workspace().set("tour", false);
        });

        context.getInput().pressKey(binding(context, "key.axiom_atelier.open"));
        context.waitForScreen(GuideScreen.class);
        context.waitTicks(7);
        context.takeScreenshot("atelier-onboard-chat");
        context.runOnClient(client -> navigate(client, CommonComponents.GUI_CONTINUE));
        context.waitTicks(7);
        context.takeScreenshot("atelier-onboard-send");
        context.runOnClient(client -> {
            navigate(client, CommonComponents.GUI_CONTINUE);
            require(!visibleButton(client, "atelier.pin"), "Obsolete pin control in guide");
        });

        context.waitTicks(7);
        context.takeScreenshot("atelier-onboard-focus");
        context.runOnClient(client -> navigate(client, CommonComponents.GUI_DONE));
        context.waitForScreen(AtelierScreen.class);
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
        context.runOnClient(
                c -> require(front.activePage() == page && chat.activePage() == page, "Lost embedded manager"));
        context.takeScreenshot("atelier-session-floating");
        context.runOnClient(c -> {
            c.options.guiScale().set(2);
            c.resizeDisplay();
            front.hideForHud();
        });

        context.waitTicks(9);
        context.runOnClient(c -> require(c.screen == null && front.activePage() == page && chat.activePage() == page,
                "Fading a stacked selection panel lost its manager"));
        context.takeScreenshot("atelier-session-overlap");
        context.getInput().pressKey(binding(context, "key.atelier.focus"));
        context.waitFor(c -> c.screen == front, 40);
        context.runOnClient(c -> c.options.hideGui = true);
        context.waitFor(c -> c.screen == null, 40);

        for (var key : List.of("key.atelier.focus", "key.axiom_atelier.open", "key.atelier.manage")) {
            context.getInput().pressKey(binding(context, key));
        }
        context.waitTicks(4);
        context.runOnClient(c -> c.options.hideGui = false);
        context.waitTicks(4);
        context.runOnClient(c -> require(c.screen == null, "Executed a deferred F1 shortcut"));
        context.getInput().pressKey(binding(context, "key.atelier.focus"));
        context.waitFor(c -> c.screen == front, 40);
        context.runOnClient(c -> {
            require(front.activePage() == page, "Focus lost the active page");
            front.onClose();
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
            if (c.screen == null) {
                c.setScreen(new SelectionScreen(null, AtelierClient.session().anchors(), null));
            }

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

    public static void apiAdministration(ClientGameTestContext context) {
        context.runOnClient(client -> {
            client.setScreen(new ConnectionScreen(null, AtelierClient.session()));
            press(client, "atelier.modes");
            press(client, "atelier.api");
            press(client, "atelier.advanced");
        });
        context.waitFor(client -> visibleButton(client, "atelier.settings.admin"), 160);
        context.runOnClient(client -> {
            var timeout = field(client, "atelier.api.timeout");
            var original = timeout.getValue();
            timeout.setValue("231");
            press(client, "atelier.settings.admin");
            require(visibleButton(client, "atelier.management.limit")
                    && visibleButton(client, "atelier.scratch.lifetimeMinutes")
                    && visibleButton(client, "atelier.scratch.requestsPer100Ticks"), "Incomplete admin settings");
            press(client, "atelier.scratch.perPlayer");
            press(client, "20");
            client.screen.onClose();
            require(field(client, "atelier.api.timeout").getValue().equals("231"),
                    "The admin page lost an unapplied API field");
            field(client, "atelier.api.timeout").setValue(original);
            press(client, "atelier.settings.admin");
            press(client, "atelier.scratch.perPlayer");
            press(client, "4");
            client.screen.onClose();
            client.screen.onClose();
            client.setScreen(null);
        });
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
            endpointPage(client);
            field(client, "atelier.api.endpoint").setValue("https://api.deepseek.com/v1");
            EditBox secret = secretField(client);
            secret.setValue("synthetic-private-value");
            press(client, "atelier.apply");
            require(!session.connected() && secretField(client).getValue().equals("synthetic-private-value"),
                    "Missing endpoint path did not keep the draft");
            field(client, "atelier.api.endpoint").setValue("http://localhost:1234/v1/chat/completions");
            require(secretField(client).getValue().isEmpty(), "Key carried over to a new endpoint");
            secretField(client).setValue("synthetic-test-value");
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
            require(submittedSecret.getValue().equals("synthetic-test-value"), "Subpage erased temporary key");
            fromEndpoint(client);
            press(client, "atelier.apply");
            require(session.connected() && session.chatApi().options().stream()
                    && "high".equals(session.chatApi().options().effort()), "Corrected API settings did not connect");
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
                    && session.workspace().defaults(
                            AtelierSession.Mode.API, "", "").model().equals("next"),
                    "Idle API conversation did not adopt the new model");
            require(session.connectionKey().equals("atelier.api.configured"), "Unverified endpoint reported success");
            endpointPage(client);
            require(secretField(client).getValue().equals("synthetic-test-value"), "Connected API was not editable");
            press(client, "atelier.api.clear_key");
            require(secretField(client).getValue().isEmpty(), "The API key could not be cleared");
            fromEndpoint(client);
            client.screen.onClose();
            require(client.screen instanceof SettingsPrompt, "Esc discarded a changed API key");
            press(client, "atelier.settings.continue");
            press(client, "atelier.settings.restore");
            endpointPage(client);
            require(secretField(client).getValue().equals("synthetic-test-value"), "Restore lost the saved key");
            fromEndpoint(client);
            press(client, "atelier.modes");
            press(client, "atelier.mcp.other");
            require(session.connected() && !session.localMcp(), "Browsing interrupted API connection");
            press(client, "atelier.confirm_switch");
            require(!session.connected(), "Transport selection started a listener");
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
            EditBox leavingSecret = secretField(client);
            require(leavingSecret.getValue().equals("synthetic-test-value"), "Reopened form lost the persisted key");
            client.screen.onClose();
            press(client, "atelier.tab.ai");
            require(leavingSecret.getValue().isEmpty(), "Leaving API screen did not clear the key");
            remoteHttp(client, registration.resolveSibling("http-consents.txt"));
            resize(client);
            press(client, "atelier.modes");
            press(client, "atelier.harness");
            // Never launch a user's local Codex profile in the fixture.
            session.workspace().selectMode(AtelierSession.Mode.CODEX);
            require(!visibleButton(client, "atelier.codex.terminal")
                    && !visibleButton(client, "atelier.codex.copy_launch"), "Manual server controls remained");
            client.screen.onClose();
            client.screen.onClose();
            press(client, "atelier.advanced");
            require(!visibleButton(client, "atelier.codex.manual") && !visibleButton(client, "atelier.codex.prefill")
                    && !visibleButton(client, "atelier.codex.copy_id"), "Manual session controls remained");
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
        context.runOnClient(client -> client.setScreen(null));
    }

    private static void failedSignIn(Minecraft client) {
        var form = (SubscriptionScreen) ((ConnectionScreen) client.screen).form;
        String message = "SSLHandshakeException: PKIX path building failed";
        try {
            // Reproduce a failed callback without opening a browser or accessing a real account.
            var login = SubscriptionScreen.class.getDeclaredField("signIn");
            login.setAccessible(true);
            login.set(form, new SignIn(client.gameDirectory.toPath().resolve("ui-test-login")));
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
            anchors.begin(new BlockPos(10, 70, 1));
            anchors.extend(new BlockPos(14, 79, 6));
            anchors.rename(0, "Garden");
            anchors.begin(new BlockPos(18, 70, 1));
            anchors.extend(new BlockPos(23, 79, 8));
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
            client.setScreen(GuideScreen.setup(null, session));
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
            anchors.add(start);
            require(anchors.extend(end) && anchors.hidden(BlockBox.of(end))
                    && anchors.snapshot(client).getAsJsonArray("points").isEmpty(), "Private second corner leaked");
            require(anchors.undo() && !anchors.hidden(BlockBox.of(end)) && anchors.undo(),
                    "Undo left private bounds");
            anchors.begin(start);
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
            var toggle = reveal(c, "atelier.api.thinking_switch");
            var endpoint = field(c, "atelier.api.endpoint");
            var secret = secretField(c);
            var clear = reveal(c, "atelier.api.clear_key");
            int afterToggle = endpoint.getY() - toggle.getY() - toggle.getHeight();
            int afterAddress = secret.getY() - endpoint.getY() - endpoint.getHeight();
            require(afterToggle == 20 && afterAddress == afterToggle && clear.getY() == secret.getY()
                    && clear.getX() > secret.getX() + secret.getWidth(), "Uneven endpoint spacing or inline help");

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
                    "Obsolete MCP controls");
            require(!visibleButton(c, "atelier.agent.count"), "Agent limits on home page");
            press(c, "atelier.advanced");
            press(c, "atelier.agent.settings");
            require(visibleButton(c, "atelier.agent.count") && visibleButton(c, "atelier.agent.depth"), "Agent limits");
            c.screen.onClose();
            c.screen.onClose();
            require(visibleButton(c, "atelier.mcp.manage") && !visibleButton(c, "atelier.mcp.stop"),
                    "MCP service actions returned to the main page");
            LayoutChecks.switchTransport(c);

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
        context.runOnClient(c -> {
            field(c, "atelier.mcp.address").setValue("127.0.0.1");
            press(c, "atelier.mcp.auth");
            require("127.0.0.1".equals(field(c, "atelier.mcp.address").getValue()) && secretField(c).visible,
                    "Restore local authenticated listener before startup");
            press(c, "atelier.mcp.restart");
            require(session.http() != null && !session.ready(), "HTTP startup reported an active client");
        });

        context.waitTicks(4);
        context.takeScreenshot("atelier-mcp-http");
        context.runOnClient(c -> {
            require(session.http() != null && !session.ready(), "Starting HTTP needs a peer handshake");
            c.screen.onClose();
        });
        context.waitTicks(7);
        context.takeScreenshot("atelier-mcp-home");
        httpContext(context);
        context.runOnClient(c -> press(c, "atelier.mcp.manage"));
        context.runOnClient(c -> {
            var listener = session.http();
            press(c, "atelier.mcp.stop");
            if (visibleButton(c, "atelier.mcp.confirm_stop")) {
                press(c, "atelier.mcp.confirm_stop");
            }

            require(!listener.isOpen() && !session.connected() && !session.ready(),
                    "Stopping HTTP did not release ownership");
            press(c, "atelier.mcp.start");
            var checkStop = ConversationTest.stopBeforeMcpRestart(session);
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
                    && !visibleButton(c, "atelier.mcp.manage")
                    && !visibleButton(c, "atelier.vision_default"), "Claude controls");
            press(c, "atelier.disconnect");
        });

        context.runOnClient(client -> {
            var front = (Window) client.screen;
            var chat = front.find(AtelierScreen.class);
            require(chat != null && chat != front, "Missing background chat");
            var close = reveal(client, "screen.atelier.close");
            int x = close.getX() - 50;
            int y = close.getY() + 3;
            front.mouseClicked(x, y, 0);
            front.mouseDragged(x - 25, y + 16, 0, -25, 16);
            front.mouseReleased(x - 25, y + 16, 0);
            require(close.getX() != x + 50 || close.getY() != y - 3, "Independent window drag");
            front.mouseClicked(0, 0, 0);
            require(client.screen == null && session.workspace().hasPassive(), "No passive stack");
            AtelierControls.manage(client, session.anchors());
            var list = (Window) client.screen;
            require(list instanceof SelectionScreen && list.find(AtelierScreen.class) == chat,
                    "Opening management lost the passive chat");
            list.mouseClicked(0, 0, 0);
            AtelierControls.manage(client, session.anchors());
            require(client.screen == list && list.find(ConnectionScreen.class) == front,
                    "Duplicated the selection list or dropped the settings window");
            list.onClose();
            require(client.screen == front && front.find(AtelierScreen.class) == chat, "Window stack lost on focus");
            front.onClose();
            require(client.screen == chat, "Chat instance lost on settings close");
        });

        for (int i = 0; i < 4; i++) {
            context.waitTick();
            context.takeScreenshot("atelier-close-" + i);
        }
        context.runOnClient(client -> {
            var chat = client.screen;
            require(chat.children().stream().noneMatch(EditBox.class::isInstance), "Editable offline message field");
            chat.keyPressed(GLFW.GLFW_KEY_ENTER, 0, 0);
            chat.keyPressed(GLFW.GLFW_KEY_ESCAPE, 0, 0);
            require(client.screen == null && session.lines().isEmpty() && session.draft().isEmpty(),
                    "Offline Esc submitted or stayed open");
            client.setScreen(new AtelierScreen(session, session.anchors()));
            var state = session.workspace();
            var panel = client.screen;
            int y = (panel.height - Math.min(276, panel.height - 16)) / 2 + 12;
            require(panel.mouseClicked(60, y, 0), "Drag handle unavailable");
            panel.mouseDragged(76, y + 4, 0, 16, 4);
            panel.mouseReleased(76, y + 4, 0);
            require(state.top >= 0, "Window did not move");
            require(!visibleButton(client, "atelier.pin"), "Obsolete pin control");
            client.screen.keyPressed(GLFW.GLFW_KEY_ESCAPE, 0, 0);
            require(state.hasPassive() && client.screen == null, "Esc did not leave passive chat");
        });

        context.waitTicks(8);
        context.takeScreenshot("atelier-pinned");
        context.getInput().pressKey(GLFW.GLFW_KEY_F1);
        context.waitFor(client -> client.options.hideGui, 40);
        context.waitTicks(5);
        context.takeScreenshot("atelier-pinned-f1");
        context.runOnClient(client -> session.workspace().set("chatInF1", true));
        context.waitTicks(5);
        context.takeScreenshot("atelier-pinned-f1-chat");
        context.runOnClient(client -> session.workspace().set("chatInF1", false));
        context.getInput().pressKey(GLFW.GLFW_KEY_F1);
        context.waitFor(client -> !client.options.hideGui, 40);
        context.runOnClient(client -> {
            var resumed = session.workspace().resume();
            require(resumed != null, "Chat not retained");
            client.setScreen(resumed);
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

    private static void httpContext(ClientGameTestContext context) {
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

        try (var client = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY)
                .build()) {
            var request = HttpRequest.newBuilder(URI.create(endpoint.get("url").getAsString()))
                    .header("Authorization", endpoint.getAsJsonObject("headers").get("Authorization").getAsString())
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json, text/event-stream")
                    .header("MCP-Protocol-Version", "2025-11-25");
            var handler = HttpResponse.BodyHandlers.ofString();
            var init = request.POST(HttpRequest.BodyPublishers.ofString("""
                    {"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25"}}
                    """)).build();
            var body = HttpRequest.BodyPublishers.ofString("""
                    {"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"atelier_context","arguments":{}}}
                    """);
            var route = "Mcp-Session-Id";
            var primary = client.sendAsync(init, handler).join().headers().firstValue(route).orElseThrow();
            var secondary = client.sendAsync(init, handler).join().headers().firstValue(route).orElseThrow();
            var a = request.copy().setHeader(route, primary).POST(body).build();
            var b = request.copy().setHeader(route, secondary).POST(body).build();
            var reply = client.sendAsync(a, handler);
            context.waitFor(c -> reply.isDone(), 200);
            var data = reply.join().body();
            require(reply.join().statusCode() == 200 && data.contains("HttpVisible") && !data.contains("HttpHidden"),
                    "HTTP did not return the filtered world context");
            var peer = client.sendAsync(b, handler);
            context.waitFor(c -> peer.isDone(), 200);
            var book = session.conversations();
            var other = context.computeOnClient(c -> book.all().getLast());
            context.runOnClient(c -> {
                require(other != session && other.ready() && session.ready() && other.http() == session.http(),
                        "Two HTTP clients did not get separate conversations");
                book.select(other);
                require(other.send("Secondary HTTP") && session.send("Primary HTTP"), "HTTP queue rejected");
            });

            var one = client.sendAsync(a, handler);
            var two = client.sendAsync(b, handler);
            context.waitFor(c -> one.isDone() && two.isDone(), 200);
            require(one.join().body().contains("Primary HTTP") && !one.join().body().contains("Secondary HTTP")
                    && two.join().body().contains("Secondary HTTP") && !two.join().body().contains("Primary HTTP"),
                    "HTTP switched with the foreground conversation");
            var end = client.sendAsync(request.copy().setHeader(route, secondary).DELETE().build(), handler);
            context.waitFor(c -> end.isDone() && !other.ready(), 200);
            require(end.join().statusCode() == 204 && client.sendAsync(b, handler).join().statusCode() == 404,
                    "Deleted HTTP binding accepted a tool call");
            context.runOnClient(c -> book.select(session));
        }

        context.runOnClient(c -> {
            require(session.ready(), "HTTP tool did not claim the session");
            session.anchors().clear();
        });
    }

    private static void remoteHttp(Minecraft client, Path confirmations) {
        var parent = (ConnectionScreen) client.screen;
        var session = AtelierClient.session();
        var form = new ApiScreen(parent, session, confirmations);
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
        secretField(client).setValue("synthetic-test-value");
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
                    && !warning.contains("synthetic-test-value"), "Insecure destination is hidden or leaked a secret");
            resize(client);
            if (escape) {
                client.screen.keyPressed(GLFW.GLFW_KEY_ESCAPE, 0, 0);
            } else {
                press(client, "gui.cancel");
            }

            endpointPage(client);
            require(client.screen == parent && parent.form == form
                    && secretField(client).getValue().equals("synthetic-test-value"),
                    "Cancelling HTTP lost the form or masked key");
            require(!session.connected() && !Files.exists(confirmations), "Cancelled HTTP was sent or saved");
        }

        fromEndpoint(client);
        resize(client);
        press(client, "atelier.apply");
        resize(client);
        press(client, "atelier.api.http_accept");
        require(client.screen == parent && session.connected() && !session.busy(), "HTTP approval did not connect");
        session.disconnect();

        var reopened = new ApiScreen(parent, session, confirmations);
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

        parent.edit(new ApiScreen(parent, session, confirmations));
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
        try {
            var saved = Files.readAllLines(confirmations);
            require(saved.size() == 1 && saved.getFirst().matches("[0-9a-f-]{36}"),
                    "HTTP configuration should contain only one opaque destination ID");
            Files.delete(confirmations);
        } catch (IOException failure) {
            throw new AssertionError("Could not check the HTTP confirmation file", failure);
        }
    }

    private static void endpointPage(Minecraft client) {
        press(client, "atelier.advanced");
        press(client, "atelier.api.interface");
    }

    private static void fromEndpoint(Minecraft client) {
        client.screen.onClose();
        client.screen.onClose();
    }

    private static EditBox secretField(Minecraft client) {
        for (var child : client.screen.children()) {
            if (child instanceof EditBox field && field.getClass().getSimpleName().equals("SecretEditBox")) {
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

    public static void rewindConflict(ClientGameTestContext context) {
        var session = AtelierClient.session();
        context.runOnClient(c -> c.setScreen(new AtelierScreen(session, session.anchors())));
        for (String choice : List.of("cancel", "chat_only")) {
            context.waitTicks(7);
            var position = context.computeOnClient(c -> {
                var chat = (AtelierScreen) c.screen;
                var area = chat.detailBounds(chat.width, chat.height);
                int x = area.right() - 20;

                for (int y = area.bottom() - 1; y >= area.top(); y--) {
                    var prompt = chat.rewindAt(x, y);
                    if (prompt != null && prompt.text().equals("Rewind test") && chat.contentClick(x, y)) {
                        break;
                    }
                }

                require(!rewindButton(c, "both").active && !rewindButton(c, "work").active,
                        "Work rollback was enabled before the server replied");
                var button = rewindButton(c, "chat");
                require(button.active && rewindButton(c, "cancel").active, "Chat rewind blocked by work check");
                return button.getRectangle();
            });
            context.waitFor(c -> rewindButton(c, "both").active, 100);
            context.runOnClient(c -> {
                require(position.equals(rewindButton(c, "chat").getRectangle())
                        && rewindButton(c, "work").active, "Work check moved the chat rewind button");
                chooseRewind(c, "both");
            });

            context.waitFor(c -> visibleButton(c, "atelier.rewind.chat_only"), 100);
            context.waitTicks(6);
            if (choice.equals("cancel")) {
                context.takeScreenshot("atelier-rewind-conflict");
            }

            context.runOnClient(c -> {
                require(visibleButton(c, "atelier.rewind.cancel") && !visibleButton(c, "atelier.rewind.chat")
                        && !visibleButton(c, "atelier.rewind.work") && !visibleButton(c, "atelier.rewind.both"),
                        "Conflict allowed a world rollback");
                int before = session.lines().size();
                chooseRewind(c, choice);
                if (choice.equals("cancel")) {
                    require(before == session.lines().size(), "Cancellation trimmed the chat");
                }
            });
        }

        context.runOnClient(c -> c.setScreen(null));
    }

    public static void placement(ClientGameTestContext context) {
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

    public static void clickLinkedRegion(Minecraft client) {
        var chat = (AtelierScreen) client.screen;
        int x = requireTab(client, "atelier.agent.tab").getX() - 60;
        for (int y = 0; y < chat.height; y++) {
            var line = chat.eventAt(y);
            if (line != null && line.region() != 0 && line.worker() == 0) {
                require(chat.mouseClicked(x, y + 2, 0), "Could not click the linked selection");
                return;
            }
        }

        throw new AssertionError("No linked selection on screen");
    }

    private static Button requireTab(Minecraft client, String key) {
        return client.screen.children().stream().filter(Button.class::isInstance).map(Button.class::cast)
                .filter(b -> b.visible && b.active && b.getMessage().equals(Component.translatable(key))).findFirst()
                .orElseThrow(() -> new AssertionError("Missing tab: " + key));
    }

    private static void clickTab(Minecraft client, String key) {
        var tab = requireTab(client, key);
        require(client.screen.mouseClicked(tab.getX() + tab.getWidth() / 2, tab.getY() + 10, 0), "Ignored tab: " + key);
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
