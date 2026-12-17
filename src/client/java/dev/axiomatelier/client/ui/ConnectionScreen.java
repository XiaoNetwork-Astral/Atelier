package dev.axiomatelier.client.ui;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import com.google.gson.JsonObject;

import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import dev.axiomatelier.client.AtelierSession;
import dev.axiomatelier.protocol.CodexThreads;

public final class ConnectionScreen extends Screen {
    private final Screen parent;
    private final AtelierSession session;
    private final Path registrationDirectory;
    private final Path packagedJar;
    private Component notice = Component.empty();
    private boolean signingOut;
    private int offset;
    private int contentHeight;
    private int contentWidth;
    private int contentX;

    public ConnectionScreen(Screen parent, AtelierSession session) {
        this(parent, session, null, null);
    }

    ConnectionScreen(Screen parent, AtelierSession session, Path registrationDirectory, Path packagedJar) {
        super(Component.translatable("screen.axiom_atelier.connections"));
        this.parent = parent;
        this.session = session;
        this.registrationDirectory = registrationDirectory;
        this.packagedJar = packagedJar;
    }

    @Override
    protected void init() {
        contentWidth = Math.max(1, Math.min(284, width - 20));
        contentX = (width - contentWidth) / 2;
        int y = 8 - offset;
        y += textHeight(title) + 4;
        y += textHeight(Component.literal(session.status())) + 4;
        if (minecraft.level != null) {
            y += textHeight(Component.translatable("atelier.connection.world",
                    minecraft.level.dimension().location().toString())) + 4;
        }
        y += textHeight(connectionHelp()) + 8;
        if (session.subscriptionAccount() != null) {
            y += textHeight(Component.translatable("atelier.subscription.signed_in_as", session.subscriptionAccount()))
                    + 4;
        }
        y += textHeight(notice) + 4;
        if (session.connected()) {
            String thread = session.connectedThread();
            if (thread != null) {
                addAction(Component.translatable("atelier.codex.copy_id"), y, () -> {
                    minecraft.keyboardHandler.setClipboard(thread);
                    notice = Component.translatable("atelier.codex.id_copied");
                    rebuildWidgets();
                });
                y += 24;
            } else if (session.localMcp()) {
                addAction(Component.translatable("atelier.copy"), y, this::copy);
                y += 24;
                if (session.canAttach()) {
                    addAction(Component.translatable("atelier.codex.sync"), y, this::codex);
                    y += 24;
                }
            }
            addAction(Component.translatable("atelier.disconnect"), y, () -> {
                session.disconnect();
                notice = Component.empty();
                offset = 0;
                rebuildWidgets();
            });
            y += 24;
            if (session.subscriptionAccount() != null) {
                addAction(Component.translatable("atelier.subscription.sign_out"), y, this::signOut);
                y += 24;
            }
        } else {
            addAction(Component.literal("Codex"), y, this::codex);
            y += 24;
            addAction(Component.translatable("atelier.claude_open"), y, () -> open(true));
            y += 24;
            addAction(Component.translatable("atelier.mcp.other"), y, () -> open(false));
            y += 24;
            addAction(Component.translatable("atelier.api"), y,
                    () -> minecraft.setScreen(new ApiScreen(this, session)));
            y += 24;
            addAction(Component.translatable("atelier.subscription"), y,
                    () -> minecraft.setScreen(registrationDirectory == null
                            ? new SubscriptionScreen(this, session)
                            : new SubscriptionScreen(this, session, registrationDirectory)));
            y += 24;
        }
        contentHeight = y + offset;
        addRenderableWidget(Button.builder(Component.translatable("gui.back"), button -> onClose())
                .bounds(contentX, Math.max(0, height - 24), contentWidth, 20).build());
    }

    Component connectionHelp() {
        if (session.subscriptionAccount() != null) {
            return Component.translatable("atelier.subscription.connected_help");
        }
        if (!session.connected()) {
            return Component.translatable("atelier.connection.first_help");
        }
        if (session.connectedThread() != null) {
            return Component.translatable("atelier.connection.synced_help");
        }
        if (session.canAttach()) {
            return Component.translatable("atelier.connection.mcp_help");
        }
        if (!session.localMcp()) {
            return Component.translatable("atelier.connection.direct_help");
        }
        return Component.translatable("atelier.connection.connected_help");
    }

    private int textHeight(Component text) {
        return font.split(text, contentWidth).size() * 10;
    }

    private void addAction(Component label, int y, Runnable action) {
        Button button = addRenderableWidget(Button.builder(label, ignored -> action.run())
                .bounds(contentX, y, contentWidth, 20).build());
        button.visible = y >= 0 && y + 20 <= height - 30;
        button.active = button.visible && !signingOut;
    }

    private void signOut() {
        if (signingOut) {
            return;
        }
        signingOut = true;
        offset = 0;
        notice = Component.translatable("atelier.subscription.signing_out");
        try {
            session.signOutSubscription().whenComplete((confirmed, failure) -> minecraft.execute(() -> {
                signingOut = false;
                offset = 0;
                notice = Component.translatable(failure != null
                        ? "atelier.subscription.sign_out_error"
                        : Boolean.TRUE.equals(confirmed)
                                ? "atelier.subscription.sign_out_done"
                                : "atelier.subscription.sign_out_unconfirmed");
                if (minecraft.screen == this) {
                    rebuildWidgets();
                }
            }));
        } catch (RuntimeException failure) {
            signingOut = false;
            notice = Component.translatable("atelier.subscription.sign_out_error");
        }
        rebuildWidgets();
    }

    private void open(boolean channel) {
        try {
            session.connectMcp(channel);
            notice = Component.empty();
            rebuildWidgets();
        } catch (IOException failure) {
            notice = Component.translatable("atelier.connect_failed");
            rebuildWidgets();
        }
    }

    private void codex() {
        var path = jar();
        if (path != null) {
            minecraft.setScreen(new CodexScreen(this, session, path));
        }
    }

    private Path jar() {
        if (packagedJar != null && Files.isRegularFile(packagedJar)) {
            return packagedJar;
        }
        var paths = FabricLoader.getInstance().getModContainer("axiom_atelier").orElseThrow().getOrigin().getPaths();
        var jar = paths.stream().filter(Files::isRegularFile).findFirst();
        if (jar.isEmpty()) {
            notice = Component.translatable("atelier.no_jar");
            rebuildWidgets();
        }
        return jar.orElse(null);
    }

    private void copy() {
        var path = jar();
        if (path == null) {
            return;
        }
        var server = CodexThreads.launcher(path, session.descriptor());
        var servers = new JsonObject();
        servers.add("atelier", server);
        var config = new JsonObject();
        config.add("mcpServers", servers);
        minecraft.keyboardHandler.setClipboard(config.toString());
        notice = Component.translatable("atelier.copied");
        rebuildWidgets();
    }

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float delta) {
        super.render(graphics, mouseX, mouseY, delta);
        graphics.enableScissor(contentX, 0, contentX + contentWidth, Math.max(0, height - 30));
        int y = 8 - offset;
        y = drawText(graphics, title, y, 0xffffffff);
        y = drawText(graphics, Component.literal(session.status()), y, 0xffb7deed);
        if (minecraft.level != null) {
            y = drawText(graphics, Component.translatable("atelier.connection.world",
                    minecraft.level.dimension().location().toString()), y, 0xffb3c3cb);
        }
        y = drawText(graphics, connectionHelp(), y, 0xffbde7f9);
        y += 4;
        if (session.subscriptionAccount() != null) {
            y = drawText(graphics, Component.translatable("atelier.subscription.signed_in_as",
                    session.subscriptionAccount()), y, 0xffb7deed);
        }
        drawText(graphics, notice, y, 0xffbde7f9);
        graphics.disableScissor();
    }

    private int drawText(GuiGraphics graphics, Component value, int y, int color) {
        graphics.drawWordWrap(font, value, contentX, y, contentWidth, color);
        return y + textHeight(value) + 4;
    }

    @Override
    public boolean mouseScrolled(double x, double y, double horizontal, double vertical) {
        int max = Math.max(0, contentHeight - Math.max(0, height - 30));
        offset = Math.max(0, Math.min(max, offset - (int) Math.signum(vertical) * 10));
        rebuildWidgets();
        return true;
    }

    @Override
    public void onClose() {
        minecraft.setScreen(parent);
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }
}
