package me.bluefunny.atelier.client.ui;

import java.util.List;
import java.util.function.Consumer;

import com.google.gson.JsonObject;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.network.chat.Component;

import me.bluefunny.atelier.client.AtelierSession;
import me.bluefunny.atelier.protocol.CodexThreads;

final class ConversationSettings extends Window {
    private final AtelierSession session;
    private int x, y, w, h;
    private String name, model = "", effort = "", notice = "";
    private int catalog;
    private boolean refreshing;
    private String tier = "", effortHint = "", speedHint = "";
    private int speedRow;
    private int doneRow;

    ConversationSettings(AtelierScreen parent, AtelierSession session) {
        super(Component.translatable("atelier.conversation.settings"), parent);
        this.session = session;
        name = session.title();
        if (session.chatApi() != null) {
            var options = session.chatApi().options();
            model = options.model();
            effort = options.effort();
        } else if (session.codexModels() != null) {
            tier = session.codexModels().tier();
            model = session.codexModels().model();
            effort = session.codexModels().effort();
        } else if (session.planProvider() != null) {
            model = session.planProvider().model();
            effort = session.planProvider().effort();
        }
    }
    @Override
    protected void positioned(int left, int top) {
        x = left;
        y = top;
    }
    @Override
    protected boolean embedded() {
        return true;
    }
    @Override
    protected void init() {
        boolean adjustable = session.chatApi() != null || session.codexModels() != null
                || session.planProvider() != null;
        var body = find(AtelierScreen.class).detailBounds(width, height);
        w = body.width();
        h = body.height();
        place(w, h, body.left(), body.top());
        addRenderableWidget(Panel.icon(x + 5, y + 3, "gui.back", Panel.Icon.BACK, this::onClose));
        edit(28, "atelier.conversation.name", name, 36, text -> name = text);
        boolean remote = session.codexModels() != null || session.planProvider() != null;
        doneRow = speedRow = adjustable ? 106 : 80;
        effortHint = speedHint = "";
        if (adjustable) {
            List<String> levels;
            if (session.chatApi() != null) {
                edit(54, "atelier.model", model, 256, text -> model = text);
                levels = session.chatApi().options().levels();
            } else {
                var codex = session.codexModels();
                if (codex != null)
                    catalog = codex.revision();
                var options = codex == null ? session.planModels() : codex.catalog();
                var current = options.stream().filter(item -> item.id().equals(model)).findFirst().orElse(null);
                var labels = options.stream().map(item -> (Component) Component.literal(item.display())).toList();
                var pick = Panel.action(Component.translatable("atelier.model"),
                        b -> choices(b, labels, current == null ? -1 : options.indexOf(current), i -> {
                            var selected = options.get(i);
                            if (!model.equals(selected.id()))
                                tier = "";
                            model = selected.id();
                            effort = selected.defaultEffort();
                        })).aligned().dropdown()
                        .value(current != null
                                ? current.display()
                                : model.isBlank()
                                        ? Component.translatable("atelier.model.auto").getString()
                                        : model.toLowerCase(java.util.Locale.ROOT));
                addRenderableWidget(pick.bounds(x + 10, y + 54, w - 46, 20)).active = !labels.isEmpty();
                if (current != null) {
                    effortHint = current.effortHint(effort);
                    speedHint = codex == null ? "" : current.speedHint(tier);
                    if (!effortHint.isEmpty()) {
                        doneRow += 11;
                        speedRow += 11;
                    }
                    if (!speedHint.isEmpty())
                        doneRow += 11;
                }
                if (codex != null) {
                    var tiers = new java.util.ArrayList<me.bluefunny.atelier.protocol.ModelChoice.Tier>();
                    if (current != null)
                        tiers.addAll(current.tiers());
                    tiers.addFirst(new me.bluefunny.atelier.protocol.ModelChoice.Tier("",
                            Component.translatable("atelier.model.auto").getString()));
                    var names = tiers.stream().map(t -> (Component) Component.literal(t.display())).toList();
                    int selected = java.util.stream.IntStream.range(0, tiers.size())
                            .filter(i -> tiers.get(i).id().equals(tier)).findFirst().orElse(0);
                    addRenderableWidget(Panel
                            .action(Component.translatable("atelier.service_tier"),
                                    b -> choices(b, names, selected, i -> tier = tiers.get(i).id()))
                            .aligned().dropdown().value(tiers.get(selected).display())
                            .bounds(x + 10, y + speedRow, w - 46, 20)).active = current != null;
                    doneRow += 26;
                }
                levels = current == null ? List.of() : current.efforts();
                if (current != null && !effort.isBlank() && !levels.contains(effort))
                    effort = current.defaultEffort();
            }
            var menu = Panel
                    .action(Component.translatable("atelier.effort"),
                            b -> choices(b, levels.stream().map(Panel::level).toList(), levels.indexOf(effort),
                                    i -> effort = levels.get(i)))
                    .aligned().dropdown().value(Panel.level(effort).getString());
            addRenderableWidget(menu.bounds(x + 10, y + 80, w - (remote ? 46 : 20), 20)).active = !levels.isEmpty();
        } else if (session.localMcp()) {
            addRenderableWidget(
                    Panel.button(x + 10, y + 54, w - 20, Component.translatable("atelier.copy"), this::copy));
            String hook = session.activeMode() == AtelierSession.Mode.CLAUDE
                    ? "atelier.hook.claude"
                    : "atelier.hook.copy";
            addRenderableWidget(Panel.button(x + 10, y + 80, w - 20, Component.translatable(hook), this::copyHook));
            doneRow += 26;
        }
        if (remote) {
            boolean enabled = !refreshing && (session.codexModels() == null || !session.codexModels().loading());
            if (session.codexModels() != null)
                addRenderableWidget(Panel.icon(x + w - 31, y + speedRow, "atelier.reload_tier", Panel.Icon.REFRESH,
                        this::refresh)).active = enabled;
            addRenderableWidget(Panel.icon(x + w - 31, y + 54, "atelier.subscription.reload_models", Panel.Icon.REFRESH,
                    this::refresh)).active = enabled;
            addRenderableWidget(Panel.icon(x + w - 31, y + 80, "atelier.reload_effort", Panel.Icon.REFRESH,
                    this::refresh)).active = enabled;
        }
        addRenderableWidget(Panel.button(x + 10, y + doneRow, w - 20, Component.translatable("gui.done"), this::save));
    }
    private void refresh() {
        notice = "";
        if (session.codexModels() != null) {
            session.refreshModels();
            rebuildWidgets();
            return;
        }
        var login = session.subscriptionLogin();
        if (login == null)
            return;
        refreshing = true;
        rebuildWidgets();
        me.bluefunny.atelier.subscription.PlanInference.models(login.tokenSupplier())
                .whenCompleteAsync((models, error) -> {
                    if (!present() || login != session.subscriptionLogin())
                        return;
                    refreshing = false;
                    if (error == null && !models.isEmpty())
                        session.planModels(models);
                    else
                        notice = "atelier.subscription.models_failed";
                    rebuildWidgets();
                }, minecraft);
    }
    private void copyHook() {
        try {
            minecraft.keyboardHandler.setClipboard(ConnectionScreen.promptHook(session));
            notice = "atelier.copied";
        } catch (RuntimeException unavailable) {
            notice = "atelier.no_jar";
        }
    }
    private void copy() {
        var jar = ConnectionScreen.installedJar();
        var http = session.http();
        if (http == null && jar == null) {
            notice = "atelier.no_jar";
            return;
        }
        var servers = new JsonObject();
        servers.add("atelier", http == null ? CodexThreads.launcher(jar, session.descriptor()) : http.configuration());
        var config = new JsonObject();
        config.add("mcpServers", servers);
        minecraft.keyboardHandler.setClipboard(config.toString());
        notice = http == null ? "atelier.copied" : "atelier.http.copied";
    }
    private void edit(int row, String key, String value, int max, Consumer<String> changed) {
        var field = addRenderableWidget(
                new Panel.Field(font, x + 104, y + row, w - 114, 20, Component.translatable(key)));
        field.setMaxLength(max);
        field.setValue(value);
        field.setResponder(changed);
    }
    private void save() {
        var chat = session.chatApi();
        var plan = session.planProvider();
        if (chat != null) {
            var old = chat.options();
            if (model.isBlank()) {
                notice = "atelier.api.model_hint";
                return;
            }
            if (!old.model().equals(model) || !old.effort().equals(effort)) {
                if (session.busy()) {
                    notice = "atelier.model.busy";
                    return;
                }
                chat.configure(old.withModel(model, effort));
            }
        } else if (plan != null && (!plan.model().equals(model) || !plan.effort().equals(effort))) {
            if (session.busy()) {
                notice = "atelier.model.busy";
                return;
            }
            plan.configure(model, effort, session.planImages(model));
        } else if (session.codexModels() != null) {
            var settings = session.codexModels();
            var choice = settings.catalog().stream().filter(item -> item.id().equals(model)).findFirst().orElse(null);
            if (choice != null && settings.catalog().contains(choice) && choice.id().equals(model)
                    && (effort.isEmpty() || choice.efforts().contains(effort))
                    && (!model.equals(settings.model()) || !effort.equals(settings.effort())))
                settings.select(choice, effort);
            if (choice != null && (tier.isEmpty() || choice.tiers().stream().anyMatch(t -> t.id().equals(tier))))
                settings.tier(tier);
        }
        session.title(name);
        session.conversations().select(session);
        onClose();
    }
    @Override
    protected void update() {
        if (!session.conversations().all().contains(session) || !session.connected())
            onClose();
        else if (session.codexModels() != null && catalog != session.codexModels().revision())
            rebuildWidgets();
    }
    @Override
    protected void paint(GuiGraphics g, int mx, int my, float delta) {
        g.fill(x, y, x + w, y + h, Panel.alpha(0xff101f2b, opacity));
        g.drawString(font, getTitle(), x + 31, y + 10, tint(Panel.AQUA), false);
        g.drawString(font, Component.translatable("atelier.conversation.name"), x + 12, y + 34, tint(Panel.INK), false);
        if (session.chatApi() != null)
            g.drawString(font, Component.translatable("atelier.model"), x + 12, y + 60, tint(Panel.INK), false);
        CodexScreen.warning(g, font, effortHint, x + 12, y + 102, w - 24, opacity);
        CodexScreen.warning(g, font, speedHint, x + 12, y + speedRow + 22, w - 24, opacity);
        if (!notice.isEmpty())
            g.drawString(font, Panel.fit(font, Component.translatable(notice).getString(), w - 24), x + 12,
                    y + Math.min(h - 10, doneRow + 25),
                    notice.equals("atelier.copied") || notice.equals("atelier.http.copied")
                            ? tint(Panel.GREEN)
                            : tint(Panel.RED),
                    false);
        widgets(g, mx, my, delta);
    }
}
