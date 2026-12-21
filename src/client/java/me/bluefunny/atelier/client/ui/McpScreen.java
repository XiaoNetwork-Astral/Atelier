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
    private record Label(int x, int y, Component text) {
    }
    private final List<Label> labels = new ArrayList<>();
    private final AtelierSession session;
    private final Path path;
    private Profile saved;
    private boolean http, authenticate, blocked;
    private String address, port, token;
    private int left, top, row, scroll, limit, warning, noticeY;
    private Component notice = Component.empty();
    private int color = Panel.MUTED;
    private Panel.Action copy;
    private SecretEditBox tokenField;
    private Panel.Field portField;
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
            host.saveFailure();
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
                if (http)
                    session.startHttp(saved.settings());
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
        left = x + Panel.INSET - 1;
        top = y;
    }

    private int span() {
        return width - 2 * Panel.INSET + 1;
    }

    private <T extends net.minecraft.client.gui.components.AbstractWidget> T add(T item) {
        addRenderableWidget(item);
        item.visible = item.active = row >= 0 && row + Panel.CONTROL <= height - 2;
        return item;
    }
    private Panel.Action button(String key, Runnable callback) {
        var result = add(Panel.button(left, top + row, span(), Component.translatable(key), callback).aligned());
        row += Panel.STEP;
        return result;
    }

    private void listener() {
        var hostLabel = Component.translatable("atelier.mcp.address");
        var portLabel = Component.translatable("atelier.mcp.port");
        int hostInset = font.width(hostLabel) + 16;
        int portInset = font.width(portLabel) + 16;
        int split = span() - portInset - 46;
        if (split - hostInset >= 76) {
            field(hostLabel, address, 253, v -> address = v, false, 0, hostInset, split);
            portField = field(portLabel, port, 5, v -> port = v, false, split, portInset, span());
        } else {
            int inset = Math.max(hostInset, portInset);
            field(hostLabel, address, 253, v -> address = v, false, 0, inset, span());
            row += Panel.STEP;
            portField = field(portLabel, port, 5, v -> port = v, false, 0, inset, span());
        }
        row += Panel.STEP;
    }

    private Panel.Field field(Component label, String value, int size, Consumer<String> change, boolean secret,
            int start, int inset, int end) {
        int dx = start + inset;
        var input = secret
                ? new SecretEditBox(font, left + dx, top + row, end - dx, Panel.CONTROL, label)
                : new Panel.Field(font, left + dx, top + row, end - dx, Panel.CONTROL, label);
        input.setMaxLength(size);
        input.setValue(value);
        input.setResponder(change);
        if (secret) {
            tokenField = (SecretEditBox) input;
            input.setHint(Component.translatable("atelier.mcp.token_hint"));
        }
        add(input);
        if (input.visible)
            labels.add(new Label(start + 9, row + (Panel.CONTROL - 8) / 2, label));
        return input;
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
        row = 5 - scroll;
        warning = -1;
        labels.clear();
        portField = null;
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
                .bounds(left, top + row, span() - Panel.STEP, Panel.CONTROL).aligned().dropdown()
                .value(http ? "HTTP" : "STDIO"));
        add(Panel.icon(left + span() - Panel.CONTROL, top + row, "atelier.advanced", Panel.Icon.SLIDERS,
                host::advanced));
        row += Panel.STEP;
        serviceControls();
        noticeY = row;
        if (!notice.getString().isBlank())
            row += font.split(notice, span() - 18).size() * 11 + Panel.GAP;
        if (http) {
            listener();
            button("atelier.mcp.auth", () -> {
                authenticate = !authenticate;
                rebuildWidgets();
            }).toggle(authenticate);
            if (authenticate) {
                var label = Component.translatable("atelier.mcp.token");
                int inset = font.width(Component.translatable("atelier.mcp.address")) + 16;
                field(label, token, 4096, v -> token = v, true, 0, Math.max(inset, font.width(label) + 16), span());
                row += Panel.STEP;
            } else {
                warning = row + (Panel.CONTROL - 8) / 2;
                row += Panel.STEP;
            }
        }
        limit = Math.max(0, row + scroll + Panel.GAP - height);
        if (scroll > limit) {
            scroll = limit;
            rebuildWidgets();
        }
    }

    private void serviceControls() {
        int side = (span() - 8) / 4;
        int main = span() - 2 * side - 8;
        copy = add(ConnectionScreen.copyConfig(session, http, host::jar).bounds(left, top + row, main, Panel.CONTROL));
        copy.active &= runningMatches();
        if (http && session.http() != null)
            copy.help(Component.translatable("atelier.mcp.running", session.http().url()));
        String label = running() ? confirmStop ? "atelier.mcp.confirm_stop" : "atelier.mcp.stop" : "atelier.mcp.start";
        add(Panel.button(left + main + 4, top + row, side, Component.translatable(label), () -> operate(false))
                .danger(running()).confirm(confirmStop));
        var restart = add(Panel.button(left + span() - side, top + row, side,
                Component.translatable(confirmRestart ? "atelier.mcp.confirm_restart" : "atelier.mcp.restart"),
                () -> operate(true)).confirm(confirmRestart));
        restart.active &= running();
        row += Panel.STEP;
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
        if (copy != null && !host.saving() && !host.menuOpen())
            copy.active = copy.visible && runningMatches();
        g.enableScissor(left, top, left + span(), top + height - 2);
        for (var label : labels)
            g.drawString(font, label.text(), left + label.x(), top + label.y(), host.tint(Panel.INK), false);
        if (portField != null && portField.isMouseOver(mx, my) && !host.menuOpen())
            Panel.tooltip(g, font, Component.translatable("atelier.mcp.port_auto"), mx, my);
        if (http && !authenticate && !address.strip().equals("127.0.0.1"))
            g.drawString(font, Panel.fit(font, Component.translatable("atelier.mcp.insecure").getString(), span() - 18),
                    left + 9, top + warning, host.tint(0xffffca68), false);
        g.drawWordWrap(font, notice, left + 9, top + noticeY, span() - 18, host.tint(color));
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
