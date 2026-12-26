package me.bluefunny.atelier.client.ui;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Consumer;

import com.google.gson.Gson;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import me.bluefunny.atelier.bridge.PrivateFile;
import me.bluefunny.atelier.client.AtelierSession;
import me.bluefunny.atelier.protocol.HttpMcp;
import me.bluefunny.atelier.protocol.ServiceError;

final class McpScreen extends ConnectionForm {
    private record Profile(boolean http, HttpMcp.Settings settings) {
    }

    private static final int INSECURE = 0xffffca68;
    private final AtelierSession session;
    private final Path path;
    private Profile saved;
    private boolean http;
    private boolean authenticate;
    private boolean blocked;
    private String address;
    private String port;
    private String token;
    private int left;
    private int top;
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
                if (data.settings() == null) {
                    throw new IOException();
                }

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
        if (blocked) {
            error("atelier.settings.failed");
        }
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
        if (!modified()) {
            return true;
        }
        try {
            if (blocked) {
                throw new IOException();
            }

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
    protected void paint(GuiGraphicsExtractor g, int mx, int my, float delta) {
        int max = width - 2 * Panel.INSET - 17;
        int y = top + 5 + 3 * Panel.STEP;
        g.enableScissor(left, top, left + width - 2 * Panel.INSET + 1, top + height - 2);
        if (insecure()) {
            warning(g, left + 9, y, max, host.tint(INSECURE));
            y += Panel.STEP;
        }

        g.textWithWordWrap(font, notice, left + 9, y, max, host.tint(color));
        g.disableScissor();
    }

    private boolean insecure() {
        return http && !authenticate && !address.strip().equals("127.0.0.1");
    }

    private void warning(GuiGraphicsExtractor g, int x, int y, int width, int tint) {
        g.text(font, Panel.fit(font, Component.translatable("atelier.mcp.insecure").getString(), width),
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
        private static final int LABEL = 12;
        private static final int ACTION_GAP = 10;
        private static final int LISTENER_HEIGHT = LABEL + 2 * Panel.STEP + Panel.CONTROL;
        private int x;
        private int y;
        private int w;
        private int h;
        private int left;
        private int top;
        private int actionsY;
        private int noticeY;
        private int side;
        private Panel.Field addressField;
        private Panel.Action copy;
        private SecretEditBox tokenField;
        private Panel.Field portField;
        private boolean confirmStop;
        private boolean confirmRestart;
        private boolean returning;

        ServiceDialog() {
            super(Component.translatable("atelier.mcp.manage"));
        }

        private int span() {
            return w - 2 * Panel.INSET;
        }

        @Override
        protected void init() {
            releaseField();
            int confirm = Math.max(font.width(Component.translatable("atelier.mcp.confirm_stop")),
                    font.width(Component.translatable("atelier.mcp.confirm_restart")));
            side = Math.max(50, confirm + 12);
            int copyWidth = font.width(Component.translatable(http ? "atelier.http.copy" : "atelier.copy")) + 12;
            w = Math.min(width - 16, Math.max(236, copyWidth + 2 * (side + Panel.GAP + Panel.INSET)));
            int actionOffset = Panel.HEADER + (http ? LISTENER_HEIGHT + ACTION_GAP : 0);
            int compact = actionOffset + Panel.CONTROL + Panel.INSET;
            int lines = notice.getString().isBlank() ? 0 : font.split(notice, span()).size();
            h = Math.min(height - 12, compact + (lines == 0 ? 0 : Panel.GAP + 11 * lines));
            var bounds = host.dialogBounds(this, w, compact);
            x = bounds.left();
            // Keep confirmation actions under the pointer when the warning appears.
            y = Math.min(bounds.top(), height - h - 6);
            left = x + Panel.INSET;
            top = y + Panel.HEADER;
            actionsY = y + actionOffset;
            noticeY = actionsY + Panel.STEP;
            addRenderableWidget(Panel.icon(x + w - Panel.ICON_END, y + Panel.HEADER_Y, "screen.atelier.close",
                    Panel.Icon.CLOSE, this::onClose));
            if (http) {
                listener();
            }

            serviceControls();
        }

        @Override
        public boolean isPauseScreen() {
            return false;
        }

        @Override
        public void onClose() {
            returning = true;
            host.closeDialog(x, y, w, h, origin, opened);
            minecraft.gui.setScreen(host);
        }

        @Override
        public void removed() {
            releaseField();
            if (!returning) {
                host.discard();
            } else if (confirmRestart || confirmStop) {
                notice = Component.empty();
            }

            super.removed();
        }

        @Override
        public void extractBackground(GuiGraphicsExtractor g, int mx, int my, float delta) {
        }

        @Override
        public void extractRenderState(GuiGraphicsExtractor g, int mx, int my, float delta) {
            host.extractRenderState(g, -1, -1, delta);
            copy.active = runningMatches();
            origin.dialog(g, width, height, x, y, w, h, opened, () -> {
                String transport = http ? "HTTP" : "STDIO";
                int badge = x + w - Panel.ICON_END - Panel.GAP - font.width(transport) - 12;
                Panel.Shape.PANE.fill(g, badge, y + 8, font.width(transport) + 12, 14, Panel.SELECTED);
                g.text(font, title, left + 5, y + 11, Panel.INK, false);
                g.text(font, transport, badge + 6, y + 11, Panel.ON_SELECTED, false);
                if (http) {
                    g.text(font, addressField.getMessage(), addressField.getX(), top, Panel.MUTED, false);
                    g.text(font, portField.getMessage(), portField.getX(), top, Panel.MUTED, false);
                    if (insecure()) {
                        warning(g, left + 5, top + LABEL + 2 * Panel.STEP, span() - 10, INSECURE);
                    }
                }

                if (!notice.getString().isBlank()) {
                    g.enableScissor(left, noticeY, left + span(), y + h - 3);
                    g.textWithWordWrap(font, notice, left, noticeY, span(), color);
                    g.disableScissor();
                    if (my >= noticeY && my < y + h && mx >= left && mx < left + span()) {
                        Panel.tooltip(g, font, notice, mx, my);
                    }
                }

                if (portField != null && portField.isMouseOver(mx, my)) {
                    Panel.tooltip(g, font, Component.translatable("atelier.mcp.port_auto"), mx, my);
                }
                super.extractRenderState(g, mx, my, delta);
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
            if (running()) {
                session.disconnect();
            }

            notice = Component.empty();
            try {
                if (start) {
                    session.connectMcp();
                    if (http) {
                        session.startHttp(saved.settings());
                    }
                }
            } catch (IOException | RuntimeException failed) {
                if (session.activeMode() == AtelierSession.Mode.MCP) {
                    session.disconnect();
                }

                notice = Component.translatable("atelier.connect_failed")
                        .append("  " + ServiceError.local(failed, token));
                color = Panel.RED;
            }
            rebuildWidgets();
        }

        private void listener() {
            int inputY = top + LABEL;
            int portWidth = Math.max(50, font.width(Component.translatable("atelier.mcp.port")) + 10);
            int addressWidth = span() - portWidth - 2 * Panel.GAP;
            addressField = field(new Panel.Field(font, left, inputY, addressWidth, Panel.CONTROL,
                    Component.translatable("atelier.mcp.address")), address, 253, v -> address = v);
            portField = field(new Panel.Field(font, left + span() - portWidth, inputY, portWidth, Panel.CONTROL,
                    Component.translatable("atelier.mcp.port")), port, 5, v -> port = v);
            addRenderableWidget(
                    Panel.button(left, inputY + Panel.STEP, span(), Component.translatable("atelier.mcp.auth"),
                            () -> {
                                authenticate = !authenticate;
                                rebuildWidgets();
                            }).toggle(authenticate).inset(Panel.Field.PAD));
            if (authenticate) {
                tokenField = field(new SecretEditBox(font, left, inputY + 2 * Panel.STEP, span(), Panel.CONTROL,
                        Component.translatable("atelier.mcp.token")), token, 4096, v -> token = v);
                tokenField.setHint(Component.translatable("atelier.mcp.token_hint"));
            }
        }

        private <T extends Panel.Field> T field(T input, String value, int size, Consumer<String> change) {
            input.setMaxLength(size);
            input.setValue(value);
            input.setResponder(change);
            return addRenderableWidget(input);
        }

        private void releaseField() {
            if (tokenField != null) {
                tokenField.setResponder(null);
                tokenField.setValue("");
                tokenField = null;
            }
        }

        private void serviceControls() {
            int main = span() - 2 * (side + Panel.GAP);
            copy = addRenderableWidget(
                    ConnectionScreen.copyConfig(session, http, host::jar).bounds(left, actionsY, main, Panel.CONTROL)
                            .quiet());
            copy.active = runningMatches();
            if (http && session.http() != null) {
                copy.help(Component.translatable("atelier.mcp.running", session.http().url()));
            }

            String label = running()
                    ? confirmStop ? "atelier.mcp.confirm_stop" : "atelier.mcp.stop"
                    : "atelier.mcp.start";
            var power = addRenderableWidget(Panel
                    .button(left + main + Panel.GAP, actionsY, side, Component.translatable(label),
                            () -> operate(false))
                    .danger(running()).confirm(confirmStop));
            if (!running()) {
                power.primary();
            }

            var restart = addRenderableWidget(Panel.button(left + span() - side, actionsY, side,
                    Component.translatable(confirmRestart ? "atelier.mcp.confirm_restart" : "atelier.mcp.restart"),
                    () -> operate(true)).confirm(confirmRestart));
            restart.active &= running();
        }
    }
}
