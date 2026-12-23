package me.bluefunny.atelier.client.ui;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import com.google.gson.Gson;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import me.bluefunny.atelier.bridge.PrivateFile;
import me.bluefunny.atelier.client.AtelierSession;
import me.bluefunny.atelier.protocol.HttpMcp;

final class McpScreen extends ConnectionForm {
    private record Profile(boolean http, HttpMcp.Settings settings) {
    }
    private static final int INSECURE = 0xffffca68;
    private record Label(int x, int y, Component text) {
    }
    private final AtelierSession session;
    private final Path path;
    private Profile saved;
    private boolean http, authenticate, blocked;
    private String address, port, token;
    private int left, top;
    private Component notice = Component.empty();
    private int color = Panel.MUTED;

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

    @Override
    protected void positioned(int x, int y) {
        left = x + Panel.INSET - 1;
        top = y;
    }

    @Override
    protected void init() {
        int span = width - 2 * Panel.INSET + 1;
        int y = top + 5;
        addRenderableWidget(Panel.button(left, y, span, Component.translatable("atelier.modes"), host::modes)
                .aligned().value("MCP").arrow());
        y += Panel.STEP;
        var transports = List.<Component>of(Component.literal("STDIO"), Component.literal("HTTP"));
        addRenderableWidget(Panel.action(Component.translatable("atelier.mcp.transport"),
                button -> host.choices(button, transports, http ? 1 : 0, i -> {
                    http = i == 1;
                    notice = Component.empty();
                })).bounds(left, y, span - Panel.STEP, Panel.CONTROL).aligned().dropdown()
                .value(http ? "HTTP" : "STDIO"));
        addRenderableWidget(Panel.icon(left + span - Panel.CONTROL, y, "atelier.mcp.manage", Panel.Icon.SLIDERS,
                this::manage));
        addRenderableWidget(Panel.button(left, y + Panel.STEP, span, Component.translatable("atelier.advanced"),
                host::advanced).aligned().arrow());
    }

    void manage() {
        host.switchTo(new ServiceDialog());
    }

    @Override
    protected boolean scroll(double x, double y, double dx, double dy) {
        return true;
    }

    @Override
    protected void paint(GuiGraphics g, int mx, int my, float delta) {
        int max = width - 2 * Panel.INSET - 17;
        int y = top + 5 + 3 * Panel.STEP;
        g.enableScissor(left, top, left + width - 2 * Panel.INSET + 1, top + height - 2);
        if (insecure()) {
            warning(g, left + 9, y, max, host.tint(INSECURE));
            y += Panel.STEP;
        }
        g.drawWordWrap(font, notice, left + 9, y, max, host.tint(color));
        g.disableScissor();
    }

    private boolean insecure() {
        return http && !authenticate && !address.strip().equals("127.0.0.1");
    }

    private void warning(GuiGraphics g, int x, int y, int width, int tint) {
        g.drawString(font, Panel.fit(font, Component.translatable("atelier.mcp.insecure").getString(), width),
                x, y + (Panel.CONTROL - 8) / 2, tint, false);
    }

    @Override
    void dispose() {
        token = "";
        saved = null;
    }

    /** Fields edit the same draft as the settings footer. Only explicit service actions control the listener. */
    private final class ServiceDialog extends Screen {
        private final long opened = System.nanoTime();
        private final Motion.Origin origin = host.trigger();
        private final List<Label> labels = new ArrayList<>();
        private int x, y, w, h, left, top, row;
        private Panel.Action copy;
        private SecretEditBox tokenField;
        private Panel.Field portField;
        private boolean confirmStop, confirmRestart;
        private boolean returning;

        ServiceDialog() {
            super(Component.translatable("atelier.mcp.manage"));
        }

        private int span() {
            return w - 2 * Panel.INSET;
        }

        private boolean inline() {
            return span() - font.width(Component.translatable("atelier.mcp.address"))
                    - font.width(Component.translatable("atelier.mcp.port")) - 32 - 46 >= 76;
        }

        @Override
        protected void init() {
            releaseField();
            labels.clear();
            w = Math.min(272, width - 16);
            int rows = http ? inline() ? 4 : 5 : 1;
            int compact = Panel.HEADER + rows * Panel.STEP - Panel.GAP + Panel.INSET;
            int lines = notice.getString().isBlank() ? 0 : font.split(notice, span()).size();
            h = Math.min(height - 12, compact + (lines == 0 ? 0 : Panel.GAP + 11 * lines));
            x = (width - w) / 2;
            y = Math.min((height - compact) / 2, height - h - 6);
            left = x + Panel.INSET;
            top = y + Panel.HEADER;
            row = 0;
            addRenderableWidget(Panel.icon(x + w - Panel.ICON_END, y + Panel.HEADER_Y, "screen.atelier.close",
                    Panel.Icon.CLOSE, this::onClose));
            serviceControls();
            if (http) {
                listener();
                addRenderableWidget(Panel.button(left, top + row, span(), Component.translatable("atelier.mcp.auth"),
                        () -> {
                            authenticate = !authenticate;
                            rebuildWidgets();
                        }).aligned().toggle(authenticate));
                row += Panel.STEP;
                if (authenticate) {
                    var label = Component.translatable("atelier.mcp.token");
                    int inset = font.width(Component.translatable("atelier.mcp.address")) + 16;
                    field(label, token, 4096, v -> token = v, true, 0, Math.max(inset, font.width(label) + 16), span());
                }
                row += Panel.STEP;
            }
        }

        @Override
        public boolean isPauseScreen() {
            return false;
        }

        @Override
        public void onClose() {
            returning = true;
            host.closeDialog(x, y, w, h, origin, opened);
            minecraft.setScreen(host);
        }

        @Override
        public void removed() {
            releaseField();
            if (!returning)
                host.discard();
            else if (confirmRestart || confirmStop)
                notice = Component.empty();
            super.removed();
        }

        @Override
        public void renderBackground(GuiGraphics g, int mx, int my, float delta) {
        }

        @Override
        public void render(GuiGraphics g, int mx, int my, float delta) {
            host.render(g, -1, -1, delta);
            copy.active = runningMatches();
            origin.dialog(g, width, height, x, y, w, h, opened, () -> {
                String transport = http ? "HTTP" : "STDIO";
                g.drawString(font, title, left, y + 11, Panel.INK, false);
                g.drawString(font, transport, x + w - Panel.ICON_END - 8 - font.width(transport), y + 11,
                        Panel.AQUA, false);
                for (var label : labels)
                    g.drawString(font, label.text(), left + label.x(), top + label.y(), Panel.INK, false);
                if (insecure())
                    warning(g, left + 9, top + row - Panel.STEP, span() - 18, INSECURE);
                if (!notice.getString().isBlank()) {
                    g.enableScissor(left, top + row, left + span(), y + h - 3);
                    g.drawWordWrap(font, notice, left, top + row, span(), color);
                    g.disableScissor();
                    if (my >= top + row && my < y + h && mx >= left && mx < left + span())
                        Panel.tooltip(g, font, notice, mx, my);
                }
                if (portField != null && portField.isMouseOver(mx, my))
                    Panel.tooltip(g, font, Component.translatable("atelier.mcp.port_auto"), mx, my);
                super.render(g, mx, my, delta);
            });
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
            if (start && !McpScreen.this.apply()) {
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

        private void listener() {
            var hostLabel = Component.translatable("atelier.mcp.address");
            var portLabel = Component.translatable("atelier.mcp.port");
            int hostInset = font.width(hostLabel) + 16;
            int portInset = font.width(portLabel) + 16;
            int split = span() - portInset - 46;
            if (inline()) {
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
            addRenderableWidget(input);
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

        private void serviceControls() {
            int side = (span() - 2 * Panel.GAP) / 4;
            int main = span() - 2 * (side + Panel.GAP);
            copy = addRenderableWidget(
                    ConnectionScreen.copyConfig(session, http, host::jar).bounds(left, top + row, main, Panel.CONTROL));
            copy.active = runningMatches();
            if (http && session.http() != null)
                copy.help(Component.translatable("atelier.mcp.running", session.http().url()));
            String label = running()
                    ? confirmStop ? "atelier.mcp.confirm_stop" : "atelier.mcp.stop"
                    : "atelier.mcp.start";
            addRenderableWidget(Panel
                    .button(left + main + Panel.GAP, top + row, side, Component.translatable(label),
                            () -> operate(false))
                    .danger(running()).confirm(confirmStop));
            var restart = addRenderableWidget(Panel.button(left + span() - side, top + row, side,
                    Component.translatable(confirmRestart ? "atelier.mcp.confirm_restart" : "atelier.mcp.restart"),
                    () -> operate(true)).confirm(confirmRestart));
            restart.active &= running();
            row += Panel.STEP;
        }
    }
}
