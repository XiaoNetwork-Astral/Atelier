package me.bluefunny.atelier.client.ui;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import com.google.gson.JsonObject;

import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import me.bluefunny.atelier.client.Anchors.Permission;
import me.bluefunny.atelier.client.AtelierSession;
import me.bluefunny.atelier.client.AtelierSession.Mode;
import me.bluefunny.atelier.protocol.CodexThreads;

public final class ConnectionScreen extends Window {
    private final AtelierSession session;
    private final Path registrationDirectory;
    private final Path packagedJar;
    private Component notice = Component.empty();
    private boolean signingOut;
    ConnectionForm form;
    private boolean includeHeading;
    void modes() {
        show(View.MODES);
    }
    void apiChanged() {
        show(View.HOME);
        if (session.chatApi() != null) {
            var editor = (ApiScreen) form;
            editor.applied();
        }
    }
    void transition(boolean heading) {
        includeHeading = heading;
        refreshContent();
    }
    <T extends net.minecraft.client.gui.components.AbstractWidget> T control(T widget) {
        return addRenderableWidget(widget);
    }
    void focusField(net.minecraft.client.gui.components.AbstractWidget widget) {
        setInitialFocus(widget);
    }
    void refreshForm() {
        rebuildWidgets();
    }
    void edit(ConnectionForm next) {
        dispose();
        form = next;
        scroll = limit = 0;
        transition(true);
        rebuildWidgets();
    }
    @Override
    protected void dispose() {
        if (form != null) {
            form.dispose();
            form = null;
        }
    }
    private int x, y, w, h, rail, page, scroll, limit;
    private Mode active, pending;
    private boolean resetRules;
    private final String[] sections = {"atelier.tab.ai", "atelier.selections", "atelier.tab.chat", "atelier.rules.tab",
            "atelier.scratch.tab"};
    private JsonObject scratch;
    private int scratchRevision;
    private boolean checked, saving;
    private long nextPermission;
    private int selectionLimit = -1;
    private int selectionRevision;

    private void selectionSetting() {
        var labels = java.util.stream.IntStream.rangeClosed(0, 256)
                .mapToObj(n -> (Component) Component.literal(Integer.toString(n))).toList();
        addRow(Panel.action(Component.translatable("atelier.management.limit"),
                source -> choices(source, labels, selectionLimit, next -> {
                    if (selectionLimit != next && selectionLimit >= 0 && !saving)
                        selections(next);
                })).value(Integer.toString(selectionLimit)).aligned().dropdown()).active &= !saving;
    }

    private void selections(int value) {
        var args = new JsonObject();
        boolean write = value >= 0;
        args.addProperty("op", write ? "save" : "get");
        if (write) {
            args.addProperty("selectionLimit", value);
            args.addProperty("revision", selectionRevision);
            saving = true;
        }
        me.bluefunny.atelier.client.AtelierClient.management(args)
                .whenComplete((result, error) -> minecraft.execute(() -> {
                    if (write)
                        saving = false;
                    if (!present() || saving)
                        return;
                    int prior = selectionLimit;
                    if (error != null || result == null || !result.has("selectionLimit")) {
                        selectionLimit = -1;
                        if (write) {
                            checked = false;
                            if (page == 1) {
                                notice = Component.translatable("atelier.management.failed");
                                messageColor = Panel.RED;
                            }
                        }
                    } else if (result.get("revision").getAsInt() >= selectionRevision) {
                        selectionLimit = result.get("selectionLimit").getAsInt();
                        selectionRevision = result.get("revision").getAsInt();
                        if (write && page == 1)
                            notice = Component.empty();
                    }
                    if (page == 1 && (write || selectionLimit != prior))
                        rebuildWidgets();
                }));
    }

    private void permission() {
        if (minecraft.level == null || minecraft.player == null)
            return;
        if (saving || checked && System.nanoTime() < nextPermission)
            return;
        checked = true;
        nextPermission = System.nanoTime() + 5_000_000_000L;
        selections(-1);
        me.bluefunny.atelier.client.AtelierClient.scratch(new JsonObject())
                .whenComplete((result, error) -> minecraft.execute(() -> {
                    if (minecraft.screen != this)
                        return;
                    if (error == null && result != null && result.has("limits")) {
                        if (!saving && (scratch == null || result.get("revision").getAsInt() > scratchRevision)) {
                            scratch = result.getAsJsonObject("limits");
                            scratchRevision = result.get("revision").getAsInt();
                            rebuildWidgets();
                        }
                    } else if (scratch != null) {
                        scratch = null;
                        rebuildWidgets();
                    }
                }));
    }

    private void scratchSetting(String field, int min, int max) {
        int value = scratch.get(field).getAsInt();
        var labels = java.util.stream.IntStream.rangeClosed(min, max)
                .mapToObj(n -> (Component) Component.literal(Integer.toString(n))).toList();
        addRow(Panel.action(Component.translatable("atelier.scratch." + field),
                source -> choices(source, labels, value - min, i -> {
                    if (min + i != value)
                        saveScratch(field, min + i);
                })).value(Integer.toString(value)).aligned().dropdown()).active &= !saving;
    }

    private void saveScratch(String field, int value) {
        if (saving || scratch == null)
            return;
        var args = scratch.deepCopy();
        args.addProperty(field, value);
        args.addProperty("revision", scratchRevision);
        args.addProperty("op", "save");
        saving = true;
        me.bluefunny.atelier.client.AtelierClient.scratch(args)
                .whenComplete((result, error) -> minecraft.execute(() -> {
                    saving = false;
                    if (error != null || result == null || !result.has("limits")) {
                        checked = false;
                        if (page == 4) {
                            notice = Component.translatable("atelier.scratch.failed");
                            messageColor = Panel.RED;
                        }
                    } else {
                        scratch = result.getAsJsonObject("limits");
                        scratchRevision = result.get("revision").getAsInt();
                        if (page == 4) {
                            notice = Component.empty();
                            messageColor = Panel.MUTED;
                        }
                    }
                    if (minecraft.screen == this)
                        rebuildWidgets();
                }));
    }

    public ConnectionScreen(Screen parent, AtelierSession session) {
        this(parent, session, null, null);
    }

    ConnectionScreen(Screen parent, AtelierSession session, Path registrationDirectory, Path packagedJar) {
        super(Component.translatable("screen.atelier.connections"), parent);
        this.session = session.rootSession();
        this.registrationDirectory = registrationDirectory;
        this.packagedJar = packagedJar;
    }

    private enum View {
        HOME, MODES, HARNESS, EXPERIMENTAL, SERVER, ADVANCED, AGENTS, MODELS
    }
    private View view = View.HOME;
    private int row, catalogRevision;
    private String effortHint = "", speedHint = "";
    private int effortY, speedY;
    private int messageColor = Panel.MUTED;

    @Override
    protected void positioned(int left, int top) {
        x = left;
        y = top;
        if (form != null)
            form.positioned(x + rail + 1, y + 31);
    }

    private void show(View target) {
        if (view != target || form != null)
            transition(true);
        dispose();
        view = target;
        pending = null;
        scroll = 0;
        notice = Component.empty();
        messageColor = Panel.MUTED;
        rebuildWidgets();
    }

    @Override
    protected void init() {
        w = Math.min(416, width - 16);
        h = Math.min(250, height - 14);
        place(w, h);
        rail = Math.min(110, Math.max(82, w / 4));
        active = session.activeMode();
        if (active != null)
            session.workspace().mode = active;
        addRenderableWidget(Panel.icon(x + w - 26, y + 5, "screen.atelier.close", Panel.Icon.CLOSE, super::onClose));
        if (form == null && view == View.HOME && page == 0 && session.workspace().mode == Mode.API)
            form = new ApiScreen(this, session);
        if (view != View.HOME || form != null && !(form instanceof ApiScreen api && api.home()))
            addRenderableWidget(Panel.icon(x + rail + 5, y + 5, "gui.back", Panel.Icon.BACK, this::onClose));
        for (int i = 0; i < sections.length; i++) {
            int tab = i;
            addRenderableWidget(
                    Panel.button(x + 7, y + 35 + i * 26, rail - 13, Component.translatable(sections[i]), () -> {
                        if (page != tab)
                            transition(true);
                        resetRules = false;
                        page = tab;
                        show(View.HOME);
                    }).selected(i == page));
        }
        if (form != null) {
            form.width = w - rail - 1;
            form.height = h - 32;
            form.positioned(x + rail + 1, y + 31);
            form.init();
            return;
        }
        row = 40 - scroll;
        if (page == 0) {
            ai();
        } else if (page == 1) {
            option("atelier.manage", () -> open(new SelectionScreen(this, session.anchors(), null))).arrow();
            toggle("hideRegions", "atelier.display", true);
            toggle("hideCards", "atelier.display.cards", true);
            toggle("throughBlocks", "atelier.through", false);
            var design = session.conversations().active().design();
            option("atelier.display.projection", () -> {
                design.projectionVisible(!design.projectionVisible());
                rebuildWidgets();
            }).toggle(design.projectionVisible()).active = !design.automatic();
            defaultAccess(false);
            defaultAccess(true);
            toggle("chatInF1", "atelier.display.f1", false);
            var counts = java.util.stream.IntStream.rangeClosed(1, 8)
                    .mapToObj(i -> (Component) Component.literal(Integer.toString(i))).toList();
            int count = session.workspace().toastLimit();
            addRow(Panel
                    .action(Component.translatable("atelier.display.toasts"),
                            source -> choices(source, counts, count - 1, i -> session.workspace().toastLimit(i + 1)))
                    .value(Integer.toString(count)).aligned().dropdown());
            if (selectionLimit >= 0)
                selectionSetting();
        } else if (page == 4) {
            option("atelier.scratch.manage", () -> open(new ScratchScreen(this))).arrow();
            if (scratch != null) {
                scratchSetting("perPlayer", 1, 8);
                scratchSetting("maxAreas", 0, 256);
            }
        } else if (page == 3) {
            option("atelier.rules.manage", () -> {
                resetRules = false;
                open(new PlacementScreen(this, session.presets()));
            }).arrow();
            option(resetRules ? "atelier.rules.confirm" : "atelier.rules.reset", () -> {
                boolean reset = resetRules || net.minecraft.client.gui.screens.Screen.hasShiftDown();
                if (reset) {
                    boolean saved = session.presets().save(null, null);
                    notice = Component.translatable(saved ? "atelier.rules.done" : "atelier.rules.failed");
                    messageColor = saved ? Panel.GREEN : Panel.RED;
                } else {
                    notice = Component.translatable("atelier.rules.warning");
                    messageColor = Panel.RED;
                }
                resetRules = !reset;
                rebuildWidgets();
            }).danger(resetRules).confirm(resetRules);
        } else {
            toggle("closeOnEscape", "atelier.close_on_escape", false);
            option("atelier.reset_panel", () -> {
                session.workspace().left = 8;
                session.workspace().top = -1;
                var chat = find(AtelierScreen.class);
                if (chat != null)
                    chat.reset();
                notice = Component.translatable("atelier.restored");
                messageColor = Panel.GREEN;
                rebuildWidgets();
            });
        }
        limit = Math.max(0, row + scroll + font.split(notice, w - rail - 28).size() * 11 + 8 - h);
        if (scroll > limit) {
            scroll = limit;
            rebuildWidgets();
        }
    }

    private void agentLimit(boolean depth) {
        var levels = java.util.stream.IntStream.rangeClosed(0, depth ? 8 : 16)
                .mapToObj(i -> (Component) Component.literal(Integer.toString(i))).toList();
        int current = session.workspace().limit(depth);
        addRow(Panel
                .action(Component.translatable(depth ? "atelier.agent.depth" : "atelier.agent.count"),
                        source -> choices(source, levels, current, value -> session.workspace().limit(depth, value)))
                .value(Integer.toString(current)).aligned().dropdown());
    }
    private void defaultAccess(boolean ai) {
        var current = session.workspace().defaultPermission(ai);
        var values = ai ? java.util.List.of(Permission.READ, Permission.WRITE) : java.util.List.of(Permission.values());
        addRow(Panel.action(Component.translatable(ai ? "atelier.default.ai" : "atelier.default.player"),
                source -> choices(source, values.stream().map(p -> (Component) Component.translatable(p.key)).toList(),
                        values.indexOf(current), i -> session.workspace().defaultPermission(ai, values.get(i))))
                .value(Component.translatable(current.key).getString()).aligned().dropdown());
    }

    private void ai() {
        Mode mode = session.workspace().mode;
        switch (view) {
            case HOME -> {
                option("atelier.modes", () -> show(View.MODES))
                        .value(mode == null ? "" : Component.translatable(mode.label).getString()).arrow();
                if (mode == null) {
                    option("atelier.advanced", () -> show(View.ADVANCED)).arrow();
                    return;
                }
                if (mode == Mode.MCP) {
                    if (active == Mode.MCP)
                        option("atelier.copy", this::copy);
                    option("atelier.mcp.manage", () -> show(View.SERVER)).arrow();
                    option("atelier.advanced", () -> show(View.ADVANCED)).arrow();
                    return;
                }
                if (mode == Mode.SUBSCRIPTION && session.subscriptionAccount() != null) {
                    option("atelier.subscription.account", () -> {
                    }).value(session.subscriptionAccount()).active = false;
                    option("atelier.subscription.sign_out", this::signOut);
                    option("atelier.model.settings", () -> configure(mode)).arrow();
                } else if (active == null) {
                    if (mode == Mode.CODEX) {
                        if (session.connectionFailure() != null) {
                            notice = Component.translatable(session.connectionFailure());
                            messageColor = Panel.RED;
                        }
                        option("atelier.codex.retry", this::codex);
                        if (session.missingThread())
                            option("atelier.conversation.new", () -> {
                                session.conversations().newAfterMissing();
                                startCodex("");
                            });
                    } else
                        option("atelier.configure", () -> configure(mode)).arrow();
                } else {
                    if (mode == Mode.CODEX && session.codexModels() != null)
                        option("atelier.model.settings", () -> show(View.MODELS)).arrow();
                    if (mode == Mode.CLAUDE) {
                        option("atelier.copy", this::copy);
                        option("atelier.hook.claude", this::copyPromptHook);
                    }
                    option("atelier.disconnect", () -> {
                        session.disconnect();
                        show(View.HOME);
                    });
                }
                option("atelier.advanced", () -> show(View.ADVANCED)).arrow();
            }
            case MODES -> {
                option("atelier.harness", () -> show(View.HARNESS)).arrow();
                choice(Mode.API);
                choice(Mode.MCP);
                option("atelier.experimental", () -> show(View.EXPERIMENTAL)).arrow();
            }
            case EXPERIMENTAL -> choice(Mode.SUBSCRIPTION);
            case SERVER -> serverSettings();
            case MODELS -> codexSettings();
            case HARNESS -> {
                choice(Mode.CODEX);
                choice(Mode.CLAUDE);
            }
            case AGENTS -> {
                agentLimit(false);
                agentLimit(true);
            }
            case ADVANCED -> {
                option("atelier.agent.settings", () -> show(View.AGENTS)).arrow();
                if (mode == null)
                    return;
                switch (mode) {
                    case SUBSCRIPTION, CODEX -> {
                        int selected = session.workspace().imagePolicy(mode);
                        var options = CodexScreen.images();
                        addRow(Panel.action(Component.translatable("atelier.api.send"),
                                b -> choices(b, options, selected, i -> session.workspace().imagePolicy(mode, i)))
                                .aligned().dropdown().value(options.get(selected).getString()));
                    }
                }
            }
        }
    }

    private void codexSettings() {
        var settings = session.codexModels();
        if (settings == null)
            return;
        catalogRevision = settings.revision();
        var items = settings.catalog();
        var defaults = session.workspace().defaults(Mode.CODEX, settings.model(), settings.effort());
        var current = items.stream().filter(item -> item.id().equals(defaults.model())).findFirst().orElse(null);
        String auto = Component.translatable("atelier.model.auto").getString();
        var model = addRow(Panel.action(Component.translatable("atelier.model"),
                source -> choices(source,
                        items.stream().map(choice -> (Component) Component.literal(choice.display())).toList(),
                        current == null ? -1 : items.indexOf(current), i -> {
                            var target = items.get(i);
                            if (target != current) {
                                session.workspace().remember(Mode.CODEX, target.id(), target.defaultEffort());
                                session.workspace().codexTier("");
                            }
                        }))
                .aligned().dropdown()
                .value(current != null
                        ? current.display()
                        : defaults.model().isEmpty() ? auto : defaults.model().toLowerCase(java.util.Locale.ROOT)));
        model.active &= !items.isEmpty() && !settings.loading();
        var efforts = current == null ? java.util.List.<String>of() : current.efforts();
        var level = addRow(Panel
                .action(Component.translatable("atelier.effort"),
                        source -> choices(source, efforts.stream().map(Panel::level).toList(),
                                efforts.indexOf(defaults.effort()),
                                i -> session.workspace().remember(Mode.CODEX, current.id(), efforts.get(i))))
                .aligned().dropdown()
                .value(Panel.level(defaults.effort()).getString()));
        level.active &= !efforts.isEmpty() && !settings.loading();
        effortHint = current == null ? "" : current.effortHint(defaults.effort());
        effortY = row - 4;
        if (!effortHint.isEmpty())
            row += 11;
        var tiers = new java.util.ArrayList<me.bluefunny.atelier.protocol.ModelChoice.Tier>();
        tiers.add(new me.bluefunny.atelier.protocol.ModelChoice.Tier("", auto));
        if (current != null)
            tiers.addAll(current.tiers());
        int selected = java.util.stream.IntStream.range(0, tiers.size())
                .filter(i -> tiers.get(i).id().equals(session.workspace().codexTier())).findFirst().orElse(0);
        var service = addRow(Panel.action(Component.translatable("atelier.service_tier"),
                b -> choices(b, tiers.stream().map(t -> (Component) Component.literal(t.display())).toList(), selected,
                        i -> session.workspace().codexTier(tiers.get(i).id())))
                .aligned().dropdown().value(tiers.get(selected).display()));
        service.active &= current != null && !settings.loading();
        speedHint = current == null ? "" : current.speedHint(session.workspace().codexTier());
        speedY = row - 4;
        if (!speedHint.isEmpty())
            row += 11;
        reload(model, "atelier.subscription.reload_models", settings.loading());
        reload(level, "atelier.reload_effort", settings.loading());
        reload(service, "atelier.reload_tier", settings.loading());
        notice = settings.loading()
                ? Component.translatable("atelier.subscription.loading_models")
                : items.isEmpty() ? Component.translatable("atelier.subscription.models_failed") : Component.empty();
        messageColor = items.isEmpty() && !settings.loading() ? Panel.RED : Panel.MUTED;
    }

    private void reload(Panel.Action row, String label, boolean loading) {
        row.setWidth(row.getWidth() - 26);
        var icon = addRenderableWidget(Panel.icon(row.getX() + row.getWidth() + 5, row.getY(), label,
                Panel.Icon.REFRESH, session::refreshModels));
        icon.visible = row.visible;
        icon.active = row.visible && !loading;
    }
    private void serverSettings() {
        if (active != Mode.MCP) {
            option("atelier.mcp.start", () -> openChannel(false));
            return;
        }
        option("atelier.mcp.stop", () -> {
            session.disconnect();
            show(View.SERVER);
        }).danger(true);
        option("atelier.copy", this::copy).value("stdio");
        option("atelier.hook.copy", this::copyPromptHook);
        var http = session.http();
        option(http == null ? "atelier.http.start" : "atelier.http.stop", () -> {
            try {
                if (http == null)
                    session.startHttp();
                else
                    session.stopHttp();
                notice = Component.empty();
            } catch (IOException failure) {
                notice = Component.translatable("atelier.connect_failed");
                messageColor = Panel.RED;
            }
            rebuildWidgets();
        }).value(http == null ? "" : http.url());
        if (http != null) {
            option("atelier.http.copy", () -> copy(http.configuration()));
        }
    }

    private void choice(Mode mode) {
        boolean confirming = pending == mode;
        option(confirming ? "atelier.confirm_switch" : mode.label, () -> {
            if (session.activeMode() == mode || mode == Mode.SUBSCRIPTION && session.subscriptionLogin() != null) {
                show(View.HOME);
                return;
            }
            if (session.connected() || session.connecting() || session.connectionFailure() != null
                    || session.subscriptionLogin() != null) {
                if (!confirming && !net.minecraft.client.gui.screens.Screen.hasShiftDown()
                        && (session.ready() || session.busy() || !session.localMcp())) {
                    pending = mode;
                    rebuildWidgets();
                    return;
                }
                session.disconnect();
            }
            session.workspace().selectMode(mode);
            show(View.HOME);
            configure(mode);
        }).selected(mode == session.workspace().mode).danger(confirming).confirm(confirming);
    }

    private void configure(Mode mode) {
        switch (mode) {
            case API -> {
            }
            case SUBSCRIPTION -> edit(registrationDirectory == null
                    ? new SubscriptionScreen(this, session)
                    : new SubscriptionScreen(this, session, registrationDirectory));
            case CODEX -> codex();
            case MCP, CLAUDE -> openChannel(mode == Mode.CLAUDE);
        }
    }

    private void toggle(String key, String label, boolean inverted) {
        boolean value = session.workspace().flag(key);
        option(label, () -> {
            session.workspace().set(key, !value);
            notice = Component.empty();
            rebuildWidgets();
        }).toggle(value != inverted);
    }

    private Panel.Action option(String key, Runnable run) {
        return addRow(Panel.button(0, 0, 0, Component.translatable(key), run).aligned());
    }

    private Panel.Action addRow(Panel.Action button) {
        addRenderableWidget(button.bounds(x + rail + 12, y + row, w - rail - 26, 20));
        button.visible = row >= 33 && row + 20 <= h - 5;
        button.active = button.visible && !signingOut;
        row += 26;
        return button;
    }

    private void signOut() {
        if (signingOut) {
            return;
        }
        signingOut = true;
        scroll = 0;
        notice = Component.translatable("atelier.subscription.signing_out");
        try {
            session.signOutSubscription().whenComplete((confirmed, failure) -> minecraft.execute(() -> {
                signingOut = false;
                scroll = 0;
                notice = Component.translatable(failure != null
                        ? "atelier.subscription.sign_out_error"
                        : Boolean.TRUE.equals(confirmed)
                                ? "atelier.subscription.sign_out_done"
                                : "atelier.subscription.sign_out_unconfirmed");
                if (present()) {
                    rebuildWidgets();
                }
            }));
        } catch (RuntimeException failure) {
            signingOut = false;
            notice = Component.translatable("atelier.subscription.sign_out_error");
        }
        rebuildWidgets();
    }

    private void openChannel(boolean channel) {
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
        startCodex(session.conversations().lastThread());
    }

    private void startCodex(String thread) {
        var path = jar();
        if (path == null || session.connected())
            return;
        notice = Component.translatable("atelier.codex.connecting");
        messageColor = Panel.MUTED;
        try {
            CodexScreen.connect(session, thread, path)
                    .whenComplete((id, failure) -> {
                        if (!present())
                            return;
                        notice = failure == null
                                ? Component.empty()
                                : Component.translatable(CodexThreads.failureKey(failure));
                        messageColor = failure == null ? Panel.MUTED : Panel.RED;
                        rebuildWidgets();
                    });
        } catch (IOException failure) {
            notice = Component.translatable("atelier.codex.failure.launch");
            messageColor = Panel.RED;
        }
        rebuildWidgets();
    }

    private Path jar() {
        if (packagedJar != null && Files.isRegularFile(packagedJar)) {
            return packagedJar;
        }
        var jar = installedJar();
        if (jar == null) {
            notice = Component.translatable("atelier.no_jar");
            rebuildWidgets();
        }
        return jar;
    }
    public static Path installedJar() {
        var paths = FabricLoader.getInstance().getModContainer("atelier").orElseThrow().getOrigin().getPaths();
        var jar = paths.stream().filter(Files::isRegularFile).findFirst();
        return jar.orElse(null);
    }

    private void copy() {
        var path = jar();
        if (path == null) {
            return;
        }
        copy(CodexThreads.launcher(path, session.descriptor()));
    }

    static String promptHook(AtelierSession session) {
        return me.bluefunny.atelier.bridge.PromptHook.configuration(
                java.util.Objects.requireNonNull(installedJar()), session.hookDescriptor()).toString();
    }
    private void copyPromptHook() {
        try {
            minecraft.keyboardHandler.setClipboard(promptHook(session));
            notice = Component.translatable("atelier.copied");
            messageColor = Panel.GREEN;
        } catch (RuntimeException unavailable) {
            notice = Component.translatable("atelier.no_jar");
            messageColor = Panel.RED;
        }
        rebuildWidgets();
    }
    private void copy(JsonObject server) {
        var servers = new JsonObject();
        servers.add("atelier", server);
        var config = new JsonObject();
        config.add("mcpServers", servers);
        minecraft.keyboardHandler.setClipboard(config.toString());
        notice = Component.translatable(server.has("headers") ? "atelier.http.copied" : "atelier.copied");
        messageColor = Panel.GREEN;
        rebuildWidgets();
    }

    @Override
    protected void update() {
        permission();
        if (view == View.MODELS && session.codexModels() != null
                && catalogRevision != session.codexModels().revision())
            rebuildWidgets();
        if (active != session.activeMode()) {
            if (form instanceof ApiScreen || view == View.MODELS) {
                show(View.HOME);
                return;
            }
            if (view == View.ADVANCED)
                view = View.HOME;
            pending = null;
            scroll = 0;
            rebuildWidgets();
        }
    }

    @Override
    protected void paint(GuiGraphics g, int mx, int my, float delta) {
        Panel.frame(g, x, y, w, h, opacity);
        g.fill(x + 2, y + 1, x + rail, y + h, tint(0x8010212d));
        g.fill(x + rail, y + 1, x + rail + 1, y + h, tint(0x55568396));
        g.drawString(font, Component.translatable("atelier.settings"), x + 12, y + 12, tint(Panel.MUTED), false);
        String heading = switch (view) {
            case HOME -> sections[page];
            case MODES -> "atelier.modes";
            case HARNESS -> "atelier.harness";
            case EXPERIMENTAL -> "atelier.experimental";
            case SERVER -> "atelier.mcp.manage";
            case MODELS -> "atelier.model.settings";
            case ADVANCED -> "atelier.advanced";
            case AGENTS -> "atelier.agent.settings";
        };
        int start = x + rail
                + (view == View.HOME && (form == null || form instanceof ApiScreen api && api.home()) ? 12 : 28);
        boolean ready = session.ready();
        String badge = page == 0
                ? Component.translatable(
                        ready
                                ? "atelier.online"
                                : active == Mode.MCP || active == Mode.CLAUDE
                                        ? "atelier.mcp.listening"
                                        : "atelier.offline")
                        .getString()
                : "";
        int end = x + w - 34 - font.width(badge);
        g.drawString(font,
                Panel.fit(font, (form == null ? Component.translatable(heading) : form.title).getString(),
                        end - start - 6),
                start, y + 12,
                tint(Panel.INK), false);
        g.drawString(font, badge, end, y + 12,
                ready
                        ? tint(Panel.GREEN)
                        : active == Mode.MCP || active == Mode.CLAUDE ? tint(Panel.AQUA) : tint(Panel.RED),
                false);
        g.fill(x + rail + 12, y + 29, x + w - 14, y + 30, tint(0x55568396));
        if (form != null)
            form.paint(g, mx, my, delta);
        else {
            g.enableScissor(x + rail, y + 32, x + w, y + h - 4);
            if (view == View.MODELS) {
                CodexScreen.warning(g, font, effortHint, x + rail + 14, y + effortY, w - rail - 30, opacity);
                CodexScreen.warning(g, font, speedHint, x + rail + 14, y + speedY, w - rail - 30, opacity);
            }
            g.drawWordWrap(font, notice, x + rail + 13, y + row, w - rail - 28, tint(messageColor));
            g.disableScissor();
            if (limit > 0) {
                int bar = y + 34 + scroll * (h - 57) / limit;
                g.fill(x + w - 6, bar, x + w - 4, bar + 16, tint(Panel.AQUA));
            }
        }
        widgets(g, mx, my, delta);
        int begin = includeHeading ? 1 : 30;
        paintRefresh(g, x + rail + 1, y + begin, w - rail - 1, h - begin);
    }

    @Override
    protected boolean scroll(double mx, double my, double dx, double dy) {
        if (form != null)
            return form.scroll(mx, my, dx, dy);
        int next = Math.clamp(scroll - 12 * (int) Math.signum(dy), 0, limit);
        if (next != scroll) {
            scroll = next;
            rebuildWidgets();
        }
        return true;
    }

    @Override
    public void onClose() {
        if (closeMenu())
            return;
        if (form instanceof ApiScreen api) {
            if (api.home())
                super.onClose();
            else
                api.back();
            return;
        }
        if (form != null) {
            show(view);
            return;
        }
        if (view != View.HOME)
            show(view == View.AGENTS
                    ? View.ADVANCED
                    : view == View.HARNESS || view == View.EXPERIMENTAL ? View.MODES : View.HOME);
        else
            super.onClose();
    }
}
