package me.bluefunny.atelier.client.ui;

import java.io.IOException;
import java.nio.file.Path;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.network.chat.Component;

import me.bluefunny.atelier.client.AtelierSession;

final class CodexScreen extends ConnectionForm {
    private final AtelierSession session;
    private final Path jar;
    private Component notice = Component.empty();
    private boolean connecting;
    private int contentX, panelTop;
    CodexScreen(ConnectionScreen parent, AtelierSession session, Path jar) {
        super(Component.translatable("atelier.codex.title"), parent);
        this.session = session;
        this.jar = jar;
    }
    @Override
    protected void positioned(int x, int y) {
        contentX = x + 11;
        panelTop = y + 10;
    }
    @Override
    protected void init() {
        int y = panelTop + font.split(Component.translatable("atelier.codex.auto"), width - 22).size() * 11 + 9;
        var button = addRenderableWidget(Panel.action(Component.translatable("atelier.codex.attach"), this::attach)
                .bounds(contentX, y, width - 22, 20));
        button.active = !connecting;
    }
    @Override
    boolean scroll(double x, double y, double horizontal, double vertical) {
        return false;
    }
    private void attach(Button button) {
        notice = Component.empty();
        var endpoint = me.bluefunny.atelier.protocol.CodexSocket.LOCAL;
        try {
            button.active = false;
            connecting = true;
            notice = Component.translatable("atelier.codex.connecting");
            session.connectCodex(endpoint, session.conversations().lastThread(), jar).whenComplete((id, failure) -> {
                connecting = false;
                if (!present()) {
                    return;
                }
                if (failure == null) {
                    onClose();
                } else {
                    notice = Component.translatable(me.bluefunny.atelier.protocol.CodexThreads.failureKey(failure));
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
    protected void paint(GuiGraphics graphics, int mouseX, int mouseY, float delta) {
        int y = panelTop;
        for (var line : font.split(Component.translatable("atelier.codex.auto"), width - 22)) {
            graphics.drawString(font, line, contentX, y, Panel.INK, false);
            y += 11;
        }
        graphics.drawString(font, notice, contentX, y + 34, Panel.MUTED, false);
    }
}
