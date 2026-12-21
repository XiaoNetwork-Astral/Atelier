package me.bluefunny.atelier.client.ui;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import com.google.gson.Gson;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.network.chat.Component;

import me.bluefunny.atelier.bridge.PrivateFile;
import me.bluefunny.atelier.client.AtelierSession;
import me.bluefunny.atelier.protocol.HttpMcp;

final class McpScreen extends ConnectionForm {
    private record Profile(boolean http, HttpMcp.Settings settings) {
    }
    private record Label(int y, Component text) {
    }
    private final List<Label> labels = new ArrayList<>();
    private final AtelierSession session;
    private final Path path;
    private Profile saved;
    private boolean http, authenticate, blocked;
    private String address, port, token;
    private int left, top, row, scroll, limit, warning;
    private Component notice = Component.empty();
    private int color = Panel.MUTED;
    private Panel.Action copy;
    private SecretEditBox tokenField;
    private boolean confirmStop, confirmRestart;

    McpScreen(ConnectionScreen host, AtelierSession session) {
        super(Component.translatable("atelier.tab.ai"), host);
        this.session = session;
        this.path = session.descriptor().resolveSibling("mcp-settings.json");
        saved = new Profile(false, HttpMcp.Settings.LOCAL);
        try {
            String source = PrivateFile.read(path);
            if (source != null) {
                var data = new Gson().fromJson(source, Profile.class);
                if (data.settings() == null)
                    throw new IOException();
                saved = data;
            }
        } catch (IOException | RuntimeException failed) {
            blocked = true;
        }
        reset();
    }

    void reset() {
        http = saved.http();
        address = saved.settings().address();
        port = Integer.toString(saved.settings().port());
        authenticate = saved.settings().authenticate();
        token = saved.settings().token();
        confirmStop = confirmRestart = false;
        scroll = 0;
        notice = Component.empty();
        if (blocked)
            error("atelier.settings.failed");
    }

    boolean modified() {
        var held = saved.settings();
        return http != saved.http()
                || http && (!held.address().equals(address) || !Integer.toString(held.port()).equals(port)
                        || authenticate != held.authenticate() || !held.token().equals(token));
    }

    private boolean running() {
        return session.activeMode() == AtelierSession.Mode.MCP;
    }

    private boolean runningMatches() {
        var active = session.http();
        return running() && (http
                ? active != null && !modified() && active.settings().equals(saved.settings())
                : active == null);
    }

    boolean apply() {
        if (!modified())
            return true;
        try {
            if (blocked)
                throw new IOException();
            var settings = http
                    ? new HttpMcp.Settings(address, port.isBlank() ? 0 : Integer.parseInt(port), authenticate, token)
                    : saved.settings();
            var selected = new Profile(http, settings);
            PrivateFile.write(path, new Gson().toJson(selected));
            saved = selected;
            reset();
            if (running() && !runningMatches()) {
                notice = Component.translatable("atelier.mcp.needs_restart");
                color = Panel.WARN;
            }
            return true;
        } catch (IllegalArgumentException invalid) {
            error("atelier.mcp.invalid");
        } catch (IOException | RuntimeException failure) {
            error("atelier.settings.failed");
        }
        return false;
    }

    private void error(String key) {
        notice = Component.translatable(key);
        color = Panel.RED;
    }

    private void operate(boolean restart) {
        if (running() && session.conversations().all().stream().anyMatch(s -> s.stoppable() || s.waitingForPlayer())
                && !(restart ? confirmRestart : confirmStop)) {
            confirmStop = !restart;
            confirmRestart = restart;
            color = Panel.WARN;
            notice = Component.translatable("atelier.mcp.stops_work");
            rebuildWidgets();
            return;
        }
        confirmRestart = confirmStop = false;
        boolean start = restart || !running();
        if (start && !apply()) {
            rebuildWidgets();
            return;
        }
        if (running())
            session.disconnect();
        notice = Component.empty();
        try {
            if (start) {
                session.connectMcp();
                if (http) {
                    session.startHttp(saved.settings());
                    notice = Component.translatable("atelier.mcp.running", session.http().url());
                    color = Panel.MUTED;
                }
            }
        } catch (IOException | RuntimeException failed) {
            if (session.activeMode() == AtelierSession.Mode.MCP)
                session.disconnect();
            notice = Component.translatable("atelier.connect_failed")
                    .append("  " + me.bluefunny.atelier.protocol.ServiceError.local(failed, token));
            color = Panel.RED;
        }
        rebuildWidgets();
    }

    @Override
    protected void positioned(int x, int y) {
        left = x + 11;
        top = y;
    }

    private int span() {
        return width - 22;
    }

    private <T extends net.minecraft.client.gui.components.AbstractWidget> T add(T item) {
        addRenderableWidget(item);
        item.visible = item.active = row >= 0 && row + 20 <= height - 2;
        return item;
    }
    private Panel.Action button(String key, Runnable callback) {
        var result = add(Panel.button(left, top + row, span(), Component.translatable(key), callback).aligned());
        row += 24;
        return result;
    }

    private void field(String key, String value, int size, Consumer<String> change, boolean secret) {
        var label = Component.translatable(key);
        labels.add(new Label(row + 6, label));
        int dx = Math.min(span() / 2, Math.max(67, font.width(label) + 12));
        var input = secret
                ? new SecretEditBox(font, left + dx, top + row, span() - dx, 20, label)
                : new Panel.Field(font, left + dx, top + row, span() - dx, 20, label);
        input.setMaxLength(size);
        input.setValue(value);
        input.setResponder(change);
        if (secret) {
            tokenField = (SecretEditBox) input;
            input.setHint(Component.translatable("atelier.mcp.token_hint"));
        }
        add(input);
        row += 24;
    }

    private void releaseField() {
        if (tokenField != null) {
            tokenField.setResponder(null);
            tokenField.setValue("");
            tokenField = null;
        }
    }

    @Override
    protected void init() {
        releaseField();
        row = 6 - scroll;
        warning = -1;
        labels.clear();
        button("atelier.modes", host::modes).value("MCP").arrow();
        var transports = List.<Component>of(Component.literal("STDIO"), Component.literal("HTTP"));
        add(Panel.action(Component.translatable("atelier.mcp.transport"),
                button -> host.choices(button, transports, http ? 1 : 0,
                        i -> {
                            http = i == 1;
                            scroll = 0;
                            notice = Component.empty();
                            confirmStop = confirmRestart = false;
                        }))
                .bounds(left, top + row, span(), 20).aligned().dropdown().value(http ? "HTTP" : "STDIO"));
        row += 24;
        if (http) {
            field("atelier.mcp.address", address, 253, v -> address = v, false);
            field("atelier.mcp.port", port, 5, v -> port = v, false);
            button("atelier.mcp.auth", () -> {
                authenticate = !authenticate;
                rebuildWidgets();
            }).toggle(authenticate);
            if (authenticate)
                field("atelier.mcp.token", token, 4096, v -> token = v, true);
            else {
                warning = row + 1;
                row += 14;
            }
        }
        int side = (span() - 8) / 4;
        int main = span() - 2 * side - 8;
        copy = add(ConnectionScreen.copyConfig(session, http, host::jar).bounds(left, top + row, main, 20));
        copy.active &= runningMatches();
        String label = running() ? confirmStop ? "atelier.mcp.confirm_stop" : "atelier.mcp.stop" : "atelier.mcp.start";
        add(Panel.button(left + main + 4, top + row, side, Component.translatable(label), () -> operate(false))
                .danger(running()).confirm(confirmStop));
        var restart = add(Panel.button(left + span() - side, top + row, side,
                Component.translatable(confirmRestart ? "atelier.mcp.confirm_restart" : "atelier.mcp.restart"),
                () -> operate(true)).confirm(confirmRestart));
        restart.active &= running();
        row += 24;
        button("atelier.advanced", host::advanced).arrow();
        limit = Math.max(0, row + scroll + font.split(notice, span()).size() * 11 + 4 - height);
        if (scroll > limit) {
            scroll = limit;
            rebuildWidgets();
        }
    }

    @Override
    protected boolean scroll(double x, double y, double dx, double dy) {
        int next = Math.clamp(scroll - 12 * (int) Math.signum(dy), 0, limit);
        if (next != scroll) {
            scroll = next;
            rebuildWidgets();
        }
        return true;
    }

    @Override
    protected void paint(GuiGraphics g, int mx, int my, float delta) {
        if (copy != null && !host.menuOpen())
            copy.active = copy.visible && runningMatches();
        g.enableScissor(left, top, left + span(), top + height - 2);
        for (var label : labels)
            g.drawString(font, label.text(), left, top + label.y(), host.tint(Panel.INK), false);
        if (http && !authenticate && !address.strip().equals("127.0.0.1"))
            g.drawString(font, Panel.fit(font, Component.translatable("atelier.mcp.insecure").getString(), span()),
                    left, top + warning, host.tint(Panel.WARN), false);
        g.drawWordWrap(font, notice, left, top + row, span(), host.tint(color));
        g.disableScissor();
        if (limit > 0) {
            int y = top + 2 + scroll * (height - 20) / limit;
            g.fill(left + span() + 5, y, left + span() + 7, y + 16, host.tint(Panel.AQUA));
        }
    }

    @Override
    void dispose() {
        releaseField();
        token = "";
        saved = null;
    }
}
