package dev.axiomatelier.client.ui;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import org.lwjgl.glfw.GLFW;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.network.chat.Component;

import dev.axiomatelier.client.AxiomAtelierClient;

public final class ConnectionScreenTest {
    private ConnectionScreenTest() {
    }

    public static void connectOrdinary(Minecraft client) {
        resize(client);
        press(client, "screen.axiom_atelier.connections");
        require(client.screen instanceof ConnectionScreen, "Chat did not open connections");
        resize(client);
        press(client, "atelier.mcp.other");
        var session = AxiomAtelierClient.session();
        require(session.connected() && session.localMcp(), "Ordinary MCP connection did not open");
        require(((ConnectionScreen) client.screen).connectionHelp()
                .equals(Component.translatable("atelier.connection.mcp_help")),
                "Ordinary MCP connection help was not shown");
    }

    public static void run(ClientGameTestContext context) {
        context.runOnClient(client -> {
            var session = AxiomAtelierClient.session();
            require(!session.connected() && session.lines().isEmpty(), "Connection test requires an empty session");
            client.setScreen(new AtelierScreen(session, session.anchors()));
            resize(client);
            press(client, "screen.axiom_atelier.connections");
            require(client.screen instanceof ConnectionScreen, "Chat did not open connections");
            require(((ConnectionScreen) client.screen).connectionHelp()
                    .equals(Component.translatable("atelier.connection.first_help")),
                    "Offline connection help was not shown");
            Path registration = client.gameDirectory.toPath().toAbsolutePath()
                    .resolve("ui-test-" + UUID.randomUUID()).resolve("chatgpt");
            String jar = System.getProperty("atelier.test.jar");
            require(jar != null, "Packaged test JAR is required");
            client.setScreen(new ConnectionScreen(client.screen, session, registration, Path.of(jar)));
            resize(client);
            press(client, "atelier.api");
            require(client.screen.getClass().getSimpleName().equals("ApiScreen"), "API screen did not open");
            resize(client);
            EditBox secret = secretField(client);
            secret.setValue("synthetic-test-value");
            reveal(client, "atelier.api.connect");
            require(secretField(client).getValue().equals("synthetic-test-value"),
                    "Scrolling discarded the temporary API key");
            press(client, "atelier.api.connect");
            require(secretField(client).getValue().equals("synthetic-test-value"),
                    "Invalid endpoint discarded the temporary API key");
            field(client, "atelier.api.endpoint").setValue("http://localhost:1234/v1/chat/completions");
            press(client, "atelier.api.connect");
            require(secretField(client).getValue().equals("synthetic-test-value"),
                    "Invalid model discarded the temporary API key");
            field(client, "atelier.api.model").setValue("synthetic-model");
            Button submit = reveal(client, "atelier.api.connect");
            EditBox submittedSecret = secretField(client);
            require(submit.active, "Connect button was not active");
            require(client.font.width(submit.getMessage()) <= submit.getWidth() - 4, "API connection label clipped");
            submit.onPress();
            require(session.connected(), "Corrected API settings did not connect");
            require(submittedSecret.getValue().isEmpty(), "Submitted API key was not cleared");
            session.disconnect();
            resize(client);
            press(client, "atelier.api");
            resize(client);
            EditBox leavingSecret = secretField(client);
            leavingSecret.setValue("synthetic-test-value");
            client.screen.onClose();
            require(leavingSecret.getValue().isEmpty(), "Leaving API screen did not clear the key");
            remoteHttp(client, registration.resolveSibling("http-consents.txt"));
            resize(client);
            press(client, Component.literal("Codex").getString());
            require(client.screen.getClass().getSimpleName().equals("CodexScreen"), "Codex screen did not open");
            resize(client);
            reveal(client, "atelier.codex.attach");
            client.screen.onClose();
            resize(client);
            press(client, "atelier.subscription");
            require(client.screen instanceof SubscriptionScreen, "Subscription screen did not open");
            resize(client);
        });
        context.waitFor(client -> visible(client, "atelier.subscription.sign_in"), 100);
        context.runOnClient(client -> {
            reveal(client, "atelier.subscription.sign_in");
            client.setScreen(null);
        });
    }

    private static void remoteHttp(Minecraft client, Path confirmations) {
        var parent = client.screen;
        var session = AxiomAtelierClient.session();
        var form = new ApiScreen(parent, session, confirmations);
        client.setScreen(form);
        resize(client);
        EditBox endpoint = field(client, "atelier.api.endpoint");
        endpoint.setValue("https://example.invalid/chat");
        require(form.httpWarning().getString().isEmpty(), "HTTPS showed a warning");
        endpoint.setValue("http://localhost:1234/chat");
        require(form.httpWarning().getString().isEmpty(), "Loopback HTTP showed a warning");
        endpoint.setValue("http://EXAMPLE.invalid/synthetic-private-path");
        field(client, "atelier.api.model").setValue("synthetic-model");
        secretField(client).setValue("synthetic-test-value");
        require(form.httpWarning().equals(Component.translatable("atelier.api.http_warning")),
                "Remote HTTP did not show its persistent warning");
        require(client.font.width(form.httpWarning()) <= endpoint.getWidth(), "HTTP warning exceeds the URL field");
        for (boolean escape : List.of(false, true)) {
            resize(client);
            press(client, "atelier.api.connect");
            require(client.screen instanceof ConfirmScreen && !session.connected(),
                    "Unconfirmed HTTP reached the connection");
            resize(client);
            if (escape) {
                client.screen.keyPressed(GLFW.GLFW_KEY_ESCAPE, 0, 0);
            } else {
                press(client, "gui.cancel");
            }
            require(client.screen == form && secretField(client).getValue().equals("synthetic-test-value"),
                    "Cancelling HTTP lost the form or masked key");
            require(!session.connected() && !Files.exists(confirmations), "Cancelled HTTP was sent or saved");
        }
        resize(client);
        press(client, "atelier.api.connect");
        resize(client);
        press(client, "atelier.api.http_accept");
        require(client.screen == parent && session.connected() && !session.busy(), "HTTP approval did not connect");
        session.disconnect();

        var reopened = new ApiScreen(parent, session, confirmations);
        client.setScreen(reopened);
        resize(client);
        field(client, "atelier.api.endpoint").setValue("http://example.invalid:80/different-path");
        field(client, "atelier.api.model").setValue("different-model");
        require(reopened.httpWarning().equals(Component.translatable("atelier.api.http_warning")),
                "Remembered HTTP lost its persistent warning");
        press(client, "atelier.api.connect");
        require(client.screen == parent && session.connected() && !session.busy(),
                "The same destination prompted twice");
        session.disconnect();

        client.setScreen(new ApiScreen(parent, session, confirmations));
        field(client, "atelier.api.model").setValue("synthetic-model");
        for (String destination : List.of("example.invalid:8080", "other.invalid:80")) {
            resize(client);
            field(client, "atelier.api.endpoint").setValue("http://" + destination + "/chat");
            press(client, "atelier.api.connect");
            require(client.screen instanceof ConfirmScreen, "A different HTTP destination skipped confirmation");
            client.screen.keyPressed(GLFW.GLFW_KEY_ESCAPE, 0, 0);
        }
        client.screen.onClose();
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
    }

    private static void press(Minecraft client, String label) {
        Button button = reveal(client, label);
        require(button.active, "Button was not active: " + label);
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
                        && button.visible && button.getY() >= 0 && button.getY() + button.getHeight() <= 180) {
                    return button;
                }
            }
            client.screen.mouseScrolled(160, 90, 0, -1);
        }
        throw new AssertionError("Button could not be reached by scrolling: " + key);
    }

    private static boolean visible(Minecraft client, String key) {
        if (!(client.screen instanceof SubscriptionScreen)) {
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
