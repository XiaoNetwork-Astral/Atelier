package me.bluefunny.atelier.client.ui;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.network.chat.Component;

import me.bluefunny.atelier.client.AtelierSession;

final class CodexScreen extends ConnectionForm {
    private static final java.util.List<String> TERMINALS = java.util.List.of("cmd", "PowerShell", "Bash");
    private final AtelierSession session;
    private final Path jar;
    private EditBox port;
    private EditBox thread;
    private Component notice = Component.empty();
    private boolean connecting;
    private Button copy;
    private long copiedUntil;
    private boolean invalidPort;
    private int offset;
    private int panelTop;
    private int panelHeight;
    private int contentHeight;
    private int contentWidth;
    private int contentX;
    private final boolean manual;
    CodexScreen(ConnectionScreen parent, AtelierSession session, Path jar) {
        super(Component.translatable("atelier.codex.title"), parent);
        this.session = session;
        this.jar = jar;
        manual = session.workspace().flag("codex.manual");
    }

    @Override
    protected void positioned(int x, int y) {
        contentX = x + 11;
        panelTop = y;
    }

    @Override
    protected void init() {
        String previousPort = port == null ? "4500" : port.getValue();
        String previousThread = thread == null
                ? session.workspace().flag("codex.fresh") ? "" : session.conversations().lastThread()
                : thread.getValue();
        contentWidth = width - 22;
        panelHeight = height;
        int y = panelTop + 10 - offset;
        if (manual) {
            String terminal = session.workspace().terminal();
            var picker = addRenderableWidget(Panel.action(Component.translatable("atelier.codex.terminal"),
                    button -> host.choices(button,
                            TERMINALS.stream().map(name -> (Component) Component.literal(name)).toList(),
                            TERMINALS.indexOf(terminal), i -> {
                                session.workspace().terminal(TERMINALS.get(i));
                                copiedUntil = 0;
                            }))
                    .aligned().dropdown().value(terminal).bounds(contentX, y, contentWidth, 20));
            setVisible(picker, y);
            y += 26 + textHeight(Component.translatable("atelier.codex.port")) + 4;
            var copyLabel = Component.translatable("atelier.codex.copy_launch");
            boolean stacked = contentWidth < 70 + 6 + 16 + font.width(copyLabel);
            int copyX = stacked ? contentX : contentX + 76;
            port = addRenderableWidget(new Panel.Field(font, contentX, y, stacked ? contentWidth : 70, 20,
                    Component.translatable("atelier.codex.port")));
            port.setMaxLength(5);
            port.setFilter(value -> value.matches("[0-9]*"));
            port.setValue(previousPort);
            port.setResponder(value -> {
                copiedUntil = 0;
                invalidPort = false;
                if (!connecting)
                    notice = Component.empty();
            });
            setVisible(port, y);
            if (stacked)
                y += 24;
            copy = addRenderableWidget(
                    Panel.action(copyLabel, button -> copyLaunch(minecraft.keyboardHandler::setClipboard))
                            .bounds(copyX, y, contentWidth - (copyX - contentX), 20));
            setVisible(copy, y);
            y += 40;
        } else
            y += textHeight(Component.translatable("atelier.codex.auto")) + 10;
        y += textHeight(Component.translatable("atelier.codex.thread")) + 4;
        thread = addRenderableWidget(new Panel.Field(font, contentX, y, contentWidth, 20,
                Component.translatable("atelier.codex.thread")));
        thread.setMaxLength(128);
        thread.setValue(previousThread);
        thread.setResponder(value -> {
            if (!connecting)
                notice = Component.empty();
        });
        thread.setHint(Component.translatable("atelier.codex.new"));
        setVisible(thread, y);
        y += 24;
        Button connect = addRenderableWidget(
                Panel.action(Component.translatable("atelier.codex.attach"), this::attach)
                        .bounds(contentX, y, contentWidth, 20));
        setVisible(connect, y);
        connect.active = connect.visible && !connecting;
        y += 24;
        contentHeight = y + offset - panelTop + 4;

        if (thread.visible) {
            setInitialFocus(thread);
        }
    }

    private int textHeight(Component text) {
        return font.split(text, contentWidth).size() * 10;
    }

    private void setVisible(net.minecraft.client.gui.components.AbstractWidget widget, int y) {
        widget.visible = y >= panelTop && y + 20 <= panelTop + panelHeight - 4;
        widget.active = widget.visible;
    }

    void copyLaunch(java.util.function.Consumer<String> clipboard) {
        var endpoint = endpoint();
        if (endpoint != null) {
            String target = switch (session.workspace().terminal()) {
                case "cmd" -> "\"" + endpoint + "\"";
                case "PowerShell" -> "'" + endpoint + "'";
                default -> endpoint.toString();
            };
            clipboard.accept("codex app-server --listen " + target);
            copiedUntil = System.nanoTime() + 2_000_000_000L;
        }
    }

    private URI endpoint() {
        if (!manual)
            return me.bluefunny.atelier.protocol.CodexSocket.LOCAL;
        invalidPort = false;
        copiedUntil = 0;
        if (port.getValue().isEmpty() || Integer.parseInt(port.getValue()) < 1
                || Integer.parseInt(port.getValue()) > 65535) {
            invalidPort = true;
            return null;
        }
        return URI.create("ws://127.0.0.1:" + Integer.parseInt(port.getValue()));
    }

    private void attach(Button button) {
        notice = Component.empty();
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
        graphics.enableScissor(contentX, panelTop, contentX + contentWidth, panelTop + panelHeight - 4);
        int y = panelTop + 10 - offset;
        if (manual) {
            drawText(graphics, Component.translatable("atelier.codex.port"), y + 26, 0xffbed6e6);
            if (invalidPort || System.nanoTime() < copiedUntil) {
                var text = Component.translatable(invalidPort ? "atelier.codex.port_invalid" : "atelier.codex.copied");
                int center = invalidPort ? contentX + contentWidth / 2 : copy.getX() + copy.getWidth() / 2;
                graphics.drawString(font, text, center - font.width(text) / 2, copy.getY() + 24,
                        invalidPort ? host.tint(Panel.RED) : host.tint(Panel.GREEN), false);
            }
            y = copy.getY() + 40;
        } else
            y = drawText(graphics, Component.translatable("atelier.codex.auto"), y, Panel.MUTED) + 6;
        y = drawText(graphics, Component.translatable("atelier.codex.thread"), y, 0xffbed6e6);
        y += 48;
        drawText(graphics, notice, y, connecting ? Panel.MUTED : Panel.RED);
        graphics.disableScissor();
    }

    private int drawText(GuiGraphics graphics, Component value, int y, int color) {
        graphics.drawWordWrap(font, value, contentX, y, contentWidth, host.tint(color));
        return y + textHeight(value) + 4;
    }

    @Override
    protected boolean scroll(double x, double y, double horizontal, double vertical) {
        int max = Math.max(0, contentHeight + textHeight(notice) - Math.max(0, panelHeight - 4));
        offset = Math.max(0, Math.min(max, offset - (int) Math.signum(vertical) * 10));
        rebuildWidgets();
        return true;
    }

}
