package me.bluefunny.atelier.client.ui;

import java.util.List;

import com.moulberry.axiom.Axiom;
import com.moulberry.axiom.AxiomClient;

import org.lwjgl.glfw.GLFW;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.minecraft.client.GuiMessage;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.ChatComponent;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.contents.TranslatableContents;

import me.bluefunny.atelier.client.AtelierClient;

final class TutorialChecks {
    private TutorialChecks() {
    }

    static void run(ClientGameTestContext ctx) {
        ctx.runOnClient(client -> {
            var config = Axiom.configuration.internal;
            boolean shown = config.shownIntroduction;
            boolean tip = config.showOpenConfigTip;
            var chat = client.gui.getChat();
            var saved = chat.storeState();

            try {
                chat.clearMessages(false);
                config.shownIntroduction = false;
                config.showOpenConfigTip = true;
                AxiomClient.onAxiomEnabled(client);
                checkTips(chat, 0);
                config.shownIntroduction = true;
                config.showOpenConfigTip = false;
                AxiomClient.onAxiomEnabled(client);
                checkTips(chat, 0);
                config.showOpenConfigTip = true;
                AxiomClient.onAxiomEnabled(client);
                checkTips(chat, 1);
            } finally {
                config.shownIntroduction = shown;
                config.showOpenConfigTip = tip;
                chat.restoreState(saved);
            }

            var state = AtelierClient.session().workspace();
            state.resetTips();
            client.options.hideGui = true;
            client.player.connection.sendCommand("atelierconfig");
        });
        ctx.waitTicks(3);
        ctx.runOnClient(client -> {
            require(client.screen == null, "Config opened while HUD was hidden");
            client.options.hideGui = false;
            client.player.connection.sendCommand("atelierconfig");
        });

        ctx.waitForScreen(ConnectionScreen.class);
        ctx.waitFor(c -> c.screen instanceof Window window && window.guiding(), 100);
        ctx.waitTicks(9);
        ctx.takeScreenshot("atelier-help-settings");
        ctx.runOnClient(client -> {
            checkMask(client, "atelier.tab.ai");
            require(client.screen.mouseScrolled(9, 9, 0, -1), "Guide wheel fell through");
            require(AtelierClient.session().workspace().tipStep("settings") == 1, "Wheel did not advance");
        });

        ctx.waitTicks(4);
        ctx.runOnClient(client -> {
            checkMask(client, "atelier.selections");
            require(client.screen.keyPressed(GLFW.GLFW_KEY_LEFT, 0, 0), "Arrow key was ignored");
            require(AtelierClient.session().workspace().tipStep("settings") == 0, "Arrow did not return");
        });
        ctx.waitTicks(4);
        ctx.runOnClient(client -> {
            click(client, "next");
            require(AtelierClient.session().workspace().tipStep("settings") == 1, "Step not saved");
            client.screen.onClose();
            client.player.connection.sendCommand("atelierconfig");
        });

        ctx.waitForScreen(ConnectionScreen.class);
        ctx.waitFor(c -> c.screen instanceof Window window && window.guiding(), 100);
        ctx.waitTicks(9);
        ctx.takeScreenshot("atelier-help-access");
        ctx.runOnClient(client -> {
            click(client, "back");
            require(AtelierClient.session().workspace().tipStep("settings") == 0, "Guide did not resume");
            client.screen.resize(client, 320, 180);
        });

        ctx.waitTicks(4);
        ctx.takeScreenshot("atelier-help-compact");
        ctx.runOnClient(client -> {
            checkMask(client, "atelier.tab.ai");
            click(client, "skip");
            require(AtelierClient.session().workspace().tipStep("settings") == 3, "Guide did not skip");
            client.screen.onClose();
            client.setScreen(new SelectionScreen(null, AtelierClient.session().anchors(), null));
        });

        ctx.waitFor(c -> c.screen instanceof Window window && window.guiding(), 100);
        ctx.waitTicks(9);
        ctx.takeScreenshot("atelier-help-selections");
        ctx.runOnClient(client -> {
            click(client, "next");
            if (((Window) client.screen).guiding()) {
                client.screen.keyPressed(GLFW.GLFW_KEY_ESCAPE, 0, 0);
            }

            require(!((Window) client.screen).guiding(), "Guide failed to finish");
            client.screen.onClose();
            client.player.connection.sendCommand("atelierintro");
        });
        ctx.waitForScreen(GuideScreen.class);
        ctx.runOnClient(client -> {
            var state = AtelierClient.session().workspace();
            require(state.tipStep("settings") == 0 && state.tipStep("regions") == 0, "Replay did not reset hints");
            state.set("tips.off", true);
            client.screen.onClose();
        });

        System.out.println("Atelier tutorial: Axiom config hint, command, F1, step resume, skip, replay passed");
    }

    private static void checkTips(ChatComponent chat, int expected) {
        List<?> lines = (List<?>) field(ChatComponent.State.class, chat.storeState(), "messages");
        int axiom = 0;
        int atelier = 0;
        for (Object item : lines) {
            var message = ((GuiMessage) item).content();
            if (message.getString().contains("/axiomconfig")) {
                axiom++;
            }

            if (message.getString().contains("/atelierconfig")) {
                atelier++;
                require(message.toFlatList().stream().allMatch(part -> {
                    var color = part.getStyle().getColor();
                    return color != null && color.getValue() == (Panel.AQUA & 0xffffff);
                }), "Atelier hint and command should use the same aqua as the UI");
                require(message.toFlatList().stream()
                        .anyMatch(part -> part.getStyle().getClickEvent() instanceof ClickEvent.RunCommand run
                                && run.command().equals("/atelierconfig")),
                        "Missing clickable config command");
            }
        }

        require(axiom == expected && atelier == axiom, "Unexpected config hints " + axiom + "/" + atelier);
    }

    private static void checkMask(Minecraft client, String key) {
        var tips = field(Window.class, client.screen, "tips");
        int x = (int) field(WindowTips.class, tips, "x");
        int y = (int) field(WindowTips.class, tips, "y");
        int w = (int) field(WindowTips.class, tips, "w");
        int h = (int) field(WindowTips.class, tips, "h");
        var anchor = client.screen.children().stream().filter(AbstractWidget.class::isInstance)
                .map(AbstractWidget.class::cast)
                .filter(item -> item.getMessage()
                        .getContents() instanceof TranslatableContents label
                        && label.getKey().equals(key))
                .findFirst().orElseThrow();
        require((boolean) field(WindowTips.class, tips, "showing") && w <= 162 && h <= 74 && x >= 0 && y >= 0
                && x + w <= client.screen.width && y + h <= client.screen.height, "Hint clipped or too large");
        require(x + w < anchor.getX() || x > anchor.getX() + anchor.getWidth() || y + h < anchor.getY()
                || y > anchor.getY() + anchor.getHeight(), "Tutorial obscured the highlighted control");
        require(client.screen.mouseClicked(1, 1, 0), "Outside click escaped tutorial");
        client.screen.mouseReleased(1, 1, 0);
    }

    private static void click(Minecraft client, String name) {
        var tips = field(Window.class, client.screen, "tips");
        require(tips != null && (boolean) field(WindowTips.class, tips, "showing"), "No tip on " + client.screen);
        var widget = (AbstractWidget) field(WindowTips.class, tips, name);
        require(widget.visible && widget.active, "Hidden guide control " + name);
        var x = widget.getX() + widget.getWidth() / 2;
        var y = widget.getY() + widget.getHeight() / 2;
        require(client.screen.mouseClicked(x, y, 0), "Guide click fell through");
        client.screen.mouseReleased(x, y, 0);
    }

    private static Object field(Class<?> type, Object target, String name) {
        try {
            var field = type.getDeclaredField(name);
            field.setAccessible(true);
            return field.get(target);
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError(failure);
        }
    }

    private static void require(boolean ok, String problem) {
        if (!ok) {
            throw new AssertionError(problem);
        }
    }
}
