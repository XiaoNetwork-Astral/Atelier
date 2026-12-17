package dev.axiomatelier.client.ui;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import dev.axiomatelier.client.AtelierSession;

final class CodexScreen extends Screen {
    private final Screen parent;
    private final AtelierSession session;
    private final Path jar;
    private EditBox port;
    private EditBox thread;
    private Component notice = Component.empty();
    private boolean connecting;
    private int offset;
    private int contentHeight;
    private int contentWidth;
    private int contentX;

    CodexScreen(Screen parent, AtelierSession session, Path jar) {
        super(Component.translatable("atelier.codex.title"));
        this.parent = parent;
        this.session = session;
        this.jar = jar;
    }

    @Override
    protected void init() {
        String previousPort = port == null ? "4500" : port.getValue();
        String previousThread = thread == null ? session.lastThread() : thread.getValue();
        contentWidth = Math.max(1, Math.min(284, width - 20));
        contentX = (width - contentWidth) / 2;
        int y = 8 - offset;
        y += textHeight(title) + 4;
        y += textHeight(Component.translatable("atelier.codex.setup_help")) + 4;
        y += textHeight(Component.translatable("atelier.codex.port")) + 4;
        port = addRenderableWidget(new EditBox(font, contentX, y, Math.min(70, contentWidth), 20,
                Component.translatable("atelier.codex.port")));
        port.setMaxLength(5);
        port.setFilter(value -> value.matches("[0-9]*"));
        port.setValue(previousPort);
        setVisible(port, y);
        y += 24;
        Button copy = addRenderableWidget(
                Button.builder(Component.translatable("atelier.codex.copy_launch"), button -> {
                    var endpoint = endpoint();
                    if (endpoint != null) {
                        minecraft.keyboardHandler.setClipboard("codex app-server --listen " + endpoint);
                        notice = Component.translatable("atelier.codex.copied");
                    }
                }).bounds(contentX, y, contentWidth, 20).build());
        setVisible(copy, y);
        y += 24;
        y += textHeight(Component.translatable("atelier.codex.thread")) + 4;
        thread = addRenderableWidget(new EditBox(font, contentX, y, contentWidth, 20,
                Component.translatable("atelier.codex.thread")));
        thread.setMaxLength(128);
        thread.setValue(previousThread);
        thread.setHint(Component.translatable("atelier.codex.new"));
        setVisible(thread, y);
        y += 24;
        Button connect = addRenderableWidget(
                Button.builder(Component.translatable("atelier.codex.attach"), this::attach)
                        .bounds(contentX, y, contentWidth, 20).build());
        setVisible(connect, y);
        connect.active = connect.visible && !connecting;
        y += 24;
        contentHeight = y + offset + textHeight(notice) + 4;
        addRenderableWidget(Button.builder(Component.translatable("gui.back"), button -> onClose())
                .bounds(contentX, Math.max(0, height - 24), contentWidth, 20).build());
        if (thread.visible) {
            setInitialFocus(thread);
        }
    }

    private int textHeight(Component text) {
        return font.split(text, contentWidth).size() * 10;
    }

    private void setVisible(net.minecraft.client.gui.components.AbstractWidget widget, int y) {
        widget.visible = y >= 0 && y + 20 <= height - 30;
        widget.active = widget.visible;
    }

    private URI endpoint() {
        if (port.getValue().isEmpty() || Integer.parseInt(port.getValue()) < 1
                || Integer.parseInt(port.getValue()) > 65535) {
            notice = Component.translatable("atelier.codex.port_invalid");
            return null;
        }
        return URI.create("ws://127.0.0.1:" + Integer.parseInt(port.getValue()));
    }

    private void attach(Button button) {
        var endpoint = endpoint();
        if (endpoint == null) {
            return;
        }
        try {
            button.active = false;
            connecting = true;
            notice = Component.translatable("atelier.codex.connecting");
            session.connectCodex(endpoint, thread.getValue().strip(), jar).whenComplete((id, failure) -> {
                connecting = false;
                if (minecraft.screen != this) {
                    return;
                }
                if (failure == null) {
                    onClose();
                } else {
                    notice = Component.translatable("atelier.codex.failed");
                    rebuildWidgets();
                }
            });
        } catch (IOException failure) {
            notice = Component.translatable("atelier.connect_failed");
            connecting = false;
            rebuildWidgets();
        }
    }

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float delta) {
        super.render(graphics, mouseX, mouseY, delta);
        graphics.enableScissor(contentX, 0, contentX + contentWidth, Math.max(0, height - 30));
        int y = 8 - offset;
        y = drawText(graphics, title, y, 0xffffffff);
        y = drawText(graphics, Component.translatable("atelier.codex.setup_help"), y, 0xffbde7f9);
        y = drawText(graphics, Component.translatable("atelier.codex.port"), y, 0xffbed6e6);
        y += 48;
        y = drawText(graphics, Component.translatable("atelier.codex.thread"), y, 0xffbed6e6);
        y += 48;
        drawText(graphics, notice, y, 0xffbde7f9);
        graphics.disableScissor();
    }

    private int drawText(GuiGraphics graphics, Component value, int y, int color) {
        graphics.drawWordWrap(font, value, contentX, y, contentWidth, color);
        return y + textHeight(value) + 4;
    }

    @Override
    public boolean mouseScrolled(double x, double y, double horizontal, double vertical) {
        int max = Math.max(0, contentHeight + textHeight(notice) - Math.max(0, height - 30));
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
