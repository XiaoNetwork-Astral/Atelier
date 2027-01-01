package me.bluefunny.atelier.client.ui;

import java.io.IOException;
import java.security.SecureRandom;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.network.chat.Component;

import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.AtelierSession;
import me.bluefunny.atelier.protocol.HttpMcp;
import me.bluefunny.atelier.protocol.HttpMcp.Profile;
import me.bluefunny.atelier.protocol.ServiceError;

final class McpScreen extends ConnectionForm {
    private static final SecureRandom TOKEN_RANDOM = new SecureRandom();
    private static final int INSECURE = 0xffffca68;
    private static final Component INSECURE_WARNING = Component.translatable("atelier.mcp.insecure");
    private static final Component STORAGE_FAILED = Component.translatable("atelier.mcp.storage_failed");
    private static final Component TOKEN_REQUIRED = Component.translatable("atelier.mcp.token_required");
    private final AtelierSession session;
    private Profile saved = Profile.DEFAULT;
    private boolean http;
    private boolean authenticate;
    private boolean storageError;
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
        reset();
    }

    void reset() {
        try {
            saved = read();
            storageError = false;
        } catch (IOException | SecurityException failure) {
            storageError = true;
        }
        resetDraft();
    }

    private Profile read() throws IOException {
        return Profile.read(session.configDirectory(), session.legacyDirectory());
    }

    private void resetDraft() {
        http = saved.http();
        address = saved.settings().address();
        port = Integer.toString(saved.settings().port());
        authenticate = saved.settings().authenticate();
        token = saved.settings().token();
        notice = Component.empty();
    }

    boolean modified() {
        return http != saved.http() || settingsModified();
    }

    private boolean settingsModified() {
        var held = saved.settings();
        return !held.address().equals(address) || !Integer.toString(held.port()).equals(port)
                || authenticate != held.authenticate() || !held.token().equals(token);
    }

    private boolean running() {
        return session.activeMode() == AtelierSession.Mode.MCP;
    }

    private boolean runningMatches() {
        var active = session.http();
        return running() && (saved.http()
                ? active != null && active.isOpen()
                        && active.settings().equals(saved.settings())
                : active == null);
    }

    boolean apply() {
        if (!modified()) {
            return true;
        }
        try {
            var current = read();
            var next = candidate(current);
            if (!validToken(next)) {
                return false;
            }
            save(current, next);
            return true;
        } catch (IllegalArgumentException invalid) {
            error("atelier.mcp.invalid");
        } catch (IOException | SecurityException failure) {
            notice = Component.empty();
            storageError = true;
        }

        return false;
    }

    private Profile candidate(Profile current) {
        boolean transport = http == saved.http() ? current.http() : http;
        if (settingsModified()) {
            var settings = new HttpMcp.Settings(address, port.isBlank() ? 0 : Integer.parseInt(port),
                    authenticate, token);
            return new Profile(transport, settings);
        }
        return transport == current.http() ? current : new Profile(transport, current.settings());
    }

    private boolean validToken(Profile next) {
        if (!next.missingToken()) {
            return true;
        }

        notice = TOKEN_REQUIRED;
        color = Panel.RED;
        return false;
    }

    private void save(Profile current, Profile next) throws IOException {
        if (!next.equals(current)) {
            next.write(session.configDirectory());
        }
        saved = next;
        storageError = false;
        resetDraft();
    }

    private Component feedback() {
        if (!notice.getString().isEmpty()) {
            return notice;
        }
        if (storageError) {
            return STORAGE_FAILED;
        }
        if (running() && modified()) {
            return Component.translatable("atelier.mcp.pending_draft");
        }
        if (running() && !runningMatches()) {
            return Component.translatable("atelier.mcp.needs_restart");
        }
        return Component.empty();
    }

    private int feedbackColor() {
        return !notice.getString().isEmpty() ? color : storageError ? Panel.RED : Panel.WARN;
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
            warning(g, left + 9, y, max, host.tint(INSECURE), mx, my);
            y += Panel.STEP;
        }

        if (running()) {
            var listener = session.http();
            var live = listener == null
                    ? Component.translatable("atelier.mcp.running_stdio")
                    : Component.translatable("atelier.mcp.running_http", listener.url());
            g.text(font, Panel.fit(font, live.getString(), max), left + 9, y, host.tint(Panel.MUTED), false);
            y += Panel.LINE;
        }
        g.textWithWordWrap(font, feedback(), left + 9, y, max, host.tint(feedbackColor()));
        g.disableScissor();
    }

    private boolean insecure() {
        return http && HttpMcp.Settings.warnUnprotected(address, authenticate);
    }

    private void warning(GuiGraphicsExtractor g, int x, int y, int width, int tint, int mx, int my) {
        String full = INSECURE_WARNING.getString();
        String text = Panel.fit(font, full, width);
        int textY = y + (Panel.CONTROL - 8) / 2;
        g.text(font, text, x, textY, tint, false);
        if (!text.equals(full) && mx >= x && mx < x + width && my >= textY && my < textY + font.lineHeight) {
            Panel.tooltip(g, font, INSECURE_WARNING, mx, my);
        }
    }

    @Override
    void dispose() {
        token = "";
        saved = null;
    }

    /** Fields edit the same draft as the settings footer. Only explicit service actions control the listener. */
    private final class ServiceDialog extends Screen {
        private record AffectedSession(AtelierSession session, boolean stoppable, boolean waitingForPlayer) {
            AffectedSession(AtelierSession session) {
                this(session, session.stoppable(), session.waitingForPlayer());
            }

            boolean hasWork() {
                return stoppable || waitingForPlayer;
            }
        }

        private record Confirmation(boolean restart, boolean running, Profile profile, Set<AffectedSession> sessions) {
        }

        private final long opened = System.nanoTime();
        private final ClientLevel world = AtelierClient.workLevel();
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
        private int noticeEnd;
        private int side;
        private Panel.Field addressField;
        private Panel.Action copy;
        private boolean copyHttp;
        private SecretEditBox tokenField;
        private Panel.Action generate;
        private Panel.Field portField;
        private Confirmation confirmation;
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
            copyHttp = running() ? session.http() != null : http;
            int copyWidth = font.width(Component.translatable(copyHttp ? "atelier.http.copy" : "atelier.copy")) + 12;
            w = Math.min(width - 16, Math.max(236, copyWidth + 2 * (side + Panel.GAP + Panel.INSET)));
            int actionOffset = Panel.HEADER + (http ? LISTENER_HEIGHT + ACTION_GAP : 0);
            int compact = actionOffset + Panel.CONTROL + Panel.INSET;
            var feedback = feedback();
            int lines = feedback.getString().isBlank() ? 0 : font.split(feedback, span()).size();
            h = Math.min(height - 12, compact + (lines == 0 ? 0 : Panel.GAP + 11 * lines));
            var bounds = host.dialogBounds(this, w, compact);
            x = bounds.left();
            // Keep confirmation actions under the pointer when the warning appears.
            y = Math.min(bounds.top(), height - h - 6);
            left = x + Panel.INSET;
            top = y + Panel.HEADER;
            actionsY = y + actionOffset;
            noticeY = actionsY + Panel.STEP;
            noticeEnd = noticeY + lines * font.lineHeight;
            addRenderableWidget(Panel.icon(x + w - Panel.ICON_END, y + Panel.HEADER_Y, "screen.atelier.close",
                    Panel.Icon.CLOSE, this::onClose));
            if (http) {
                listener();
            }

            serviceControls();
        }

        @Override
        public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
            boolean handled = super.mouseClicked(event, doubleClick);
            if (handled && generate != null && getFocused() == generate) {
                setFocused(tokenField);
            }
            return handled;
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
            } else if (confirmation != null) {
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
            copy.active = canCopy();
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
                        warning(g, left + 5, top + LABEL + 2 * Panel.STEP, span() - 10, INSECURE, mx, my);
                    }
                }

                if (noticeEnd > noticeY) {
                    int clipBottom = y + h - 3;
                    g.enableScissor(left, noticeY, left + span(), clipBottom);
                    var feedback = feedback();
                    g.textWithWordWrap(font, feedback, left, noticeY, span(), feedbackColor());
                    g.disableScissor();
                    if (noticeEnd > clipBottom && my >= noticeY && my < clipBottom && mx >= left
                            && mx < left + span()) {
                        Panel.tooltip(g, font, feedback, mx, my);
                    }
                }

                if (portField != null && portField.isMouseOver(mx, my)) {
                    Panel.tooltip(g, font, Component.translatable("atelier.mcp.port_auto"), mx, my);
                }
                super.extractRenderState(g, mx, my, delta);
            });
        }

        private Set<AffectedSession> affectedSessions() {
            var affected = new HashSet<AffectedSession>();
            if (ConnectionScreen.attached(session)) {
                affected.add(new AffectedSession(session));
            }
            for (var other : session.conversations().all()) {
                if (other != session && ConnectionScreen.attached(other)) {
                    affected.add(new AffectedSession(other));
                }
            }
            return affected;
        }

        private void operate(boolean restart) {
            if (world == null || !AtelierClient.inWorkLevel(world)) {
                error("atelier.offline");
                rebuildWidgets();
                return;
            }

            boolean running = running();
            boolean start = restart || !running;
            Profile current = null;
            Profile next = null;
            if (start) {
                try {
                    current = read();
                    next = candidate(current);
                } catch (IllegalArgumentException invalid) {
                    error("atelier.mcp.invalid");
                    rebuildWidgets();
                    return;
                } catch (IOException | SecurityException failure) {
                    storageError = true;
                    notice = Component.empty();
                    rebuildWidgets();
                    return;
                }
                if (!validToken(next)) {
                    confirmation = null;
                    rebuildWidgets();
                    return;
                }
            }

            boolean risk = start && next.http()
                    && HttpMcp.Settings.warnUnprotected(next.settings().address(), next.settings().authenticate());
            Set<AffectedSession> affected = running || risk ? affectedSessions() : Set.of();
            boolean jobs = running && affected.stream().anyMatch(AffectedSession::hasWork);
            boolean shared = running && affected.size() > 1;
            var consent = jobs || shared || risk ? new Confirmation(restart, running, next, affected) : null;
            if (consent != null && !consent.equals(confirmation)) {
                confirmation = consent;
                var warning = Component.empty();
                if (jobs) {
                    warning.append(Component.translatable("atelier.mcp.stops_work"));
                }
                if (shared) {
                    if (jobs) {
                        warning.append("\n");
                    }
                    warning.append(Component.translatable("atelier.mcp.shared_scope", affected.size()));
                }
                if (risk) {
                    if (jobs || shared) {
                        warning.append("\n");
                    }
                    warning.append(INSECURE_WARNING).append("\n")
                            .append(Component.translatable("atelier.mcp.insecure_confirm"));
                }
                notice = warning;
                color = Panel.WARN;
                rebuildWidgets();
                return;
            }

            confirmation = null;
            notice = Component.empty();
            if (start) {
                try {
                    save(current, next);
                } catch (IOException | SecurityException failure) {
                    storageError = true;
                    rebuildWidgets();
                    return;
                }
            }
            if (running) {
                session.disconnect();
            }

            try {
                if (start) {
                    session.connectMcp();
                    if (next.http()) {
                        session.startHttp(next.settings());
                    }
                }
            } catch (IOException | RuntimeException failed) {
                if (running()) {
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
                                if (!authenticate && notice == TOKEN_REQUIRED) {
                                    notice = Component.empty();
                                }
                                rebuildWidgets();
                            }).toggle(authenticate).inset(Panel.Field.PAD));
            if (authenticate) {
                int tokenY = inputY + 2 * Panel.STEP;
                int tokenWidth = span() - Panel.GAP - Panel.CONTROL;
                tokenField = field(new SecretEditBox(font, left, tokenY, tokenWidth, Panel.CONTROL,
                        Component.translatable("atelier.mcp.token")), token, 4096, value -> {
                            token = value;
                            if (!value.isBlank() && notice == TOKEN_REQUIRED) {
                                notice = Component.empty();
                            }
                        });
                tokenField.setHint(Component.translatable("atelier.mcp.token_hint"));
                generate = addRenderableWidget(Panel.icon(left + span() - Panel.CONTROL, tokenY, "atelier.mcp.generate",
                        Panel.Icon.REFRESH, this::generateToken));
            }
        }

        private void generateToken() {
            byte[] bytes = new byte[32];
            TOKEN_RANDOM.nextBytes(bytes);
            tokenField.setValue(HexFormat.of().formatHex(bytes));
            setFocused(tokenField);
            tokenField.moveCursorToEnd(false);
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
                generate = null;
            }
        }

        private boolean canCopy() {
            var listener = session.http();
            return running() && (copyHttp ? listener != null && listener.isOpen() : listener == null);
        }

        private void serviceControls() {
            int main = span() - 2 * (side + Panel.GAP);
            copy = addRenderableWidget(ConnectionScreen.copyConfig(session, copyHttp,
                    () -> canCopy() ? host.jar() : null).bounds(left, actionsY, main, Panel.CONTROL).quiet());
            copy.active = canCopy();
            var listener = session.http();
            if (copyHttp && listener != null && listener.isOpen()) {
                copy.help(Component.translatable("atelier.mcp.running", listener.url()));
            }

            boolean confirmPower = confirmation != null && !confirmation.restart();
            boolean confirmRestart = confirmation != null && confirmation.restart();
            String label = running()
                    ? confirmPower ? "atelier.mcp.confirm_stop" : "atelier.mcp.stop"
                    : "atelier.mcp.start";
            var power = addRenderableWidget(Panel
                    .button(left + main + Panel.GAP, actionsY, side, Component.translatable(label),
                            () -> operate(false))
                    .danger(running() || confirmPower).confirm(confirmPower));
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
