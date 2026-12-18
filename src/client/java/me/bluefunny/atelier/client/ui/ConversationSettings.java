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

    ConversationSettings(AtelierScreen parent, AtelierSession session) {
        super(Component.translatable("atelier.conversation.settings"), parent);
        this.session = session;
        name = session.title();
        if (session.chatApi() != null) {
            var options = session.chatApi().options();
            model = options.model();
            effort = options.effort();
        } else if (session.codexModels() != null) {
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
        if (adjustable) {
            List<String> levels;
            if (session.chatApi() != null) {
                edit(54, "atelier.model", model, 256, text -> model = text);
                levels = session.chatApi().options().format().efforts;
            } else {
                var codex = session.codexModels();
                if (codex != null)
                    catalog = codex.revision();
                var options = codex == null ? session.planModels() : codex.catalog();
                var current = options.stream().filter(item -> item.id().equals(model)).findFirst().orElse(null);
                var labels = options.stream().map(item -> (Component) Component.literal(item.name())).toList();
                var pick = Panel.action(Component.translatable("atelier.model"),
                        b -> choices(b, labels, current == null ? -1 : options.indexOf(current), i -> {
                            var selected = options.get(i);
                            model = selected.id();
                            effort = selected.defaultEffort();
                        })).aligned().dropdown()
                        .value(current != null
                                ? current.name()
                                : model.isBlank() ? Component.translatable("atelier.model.auto").getString() : model);
                addRenderableWidget(pick.bounds(x + 10, y + 54, w - 20, 20)).active = !labels.isEmpty();
                levels = current == null ? List.of() : current.efforts();
            }
            var menu = Panel
                    .action(Component.translatable("atelier.effort"),
                            b -> choices(b, levels.stream().map(Panel::level).toList(), levels.indexOf(effort),
                                    i -> effort = levels.get(i)))
                    .aligned().dropdown().value(Panel.level(effort).getString());
            addRenderableWidget(menu.bounds(x + 10, y + 80, w - 20, 20)).active = !levels.isEmpty();
        } else if (session.localMcp()) {
            addRenderableWidget(
                    Panel.button(x + 10, y + 54, w - 20, Component.translatable("atelier.copy"), this::copy));
        }
        boolean catalogAvailable = session.codexModels() != null || session.planProvider() != null;
        int row = adjustable ? 106 : 80;
        int size = catalogAvailable ? (w - 24) / 2 : w - 20;
        if (catalogAvailable) {
            addRenderableWidget(
                    Panel.button(x + 10, y + row, size, Component.translatable("atelier.subscription.reload_models"),
                            this::refresh)).active = !refreshing
                                    && (session.codexModels() == null || !session.codexModels().loading());
        }
        addRenderableWidget(Panel
                .button(x + w - 10 - size, y + row, size, Component.translatable("gui.done"), this::save)
                .selected(true));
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
    private void copy() {
        var jar = ConnectionScreen.installedJar();
        if (jar == null) {
            notice = "atelier.no_jar";
            return;
        }
        var servers = new JsonObject();
        servers.add("atelier", CodexThreads.launcher(jar, session.descriptor()));
        var config = new JsonObject();
        config.add("mcpServers", servers);
        minecraft.keyboardHandler.setClipboard(config.toString());
        notice = "atelier.copied";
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
            plan.configure(model, effort, plan.vision());
        } else if (session.codexModels() != null) {
            var settings = session.codexModels();
            var choice = settings.catalog().stream().filter(item -> item.id().equals(model)).findFirst().orElse(null);
            if (choice != null && settings.catalog().contains(choice) && choice.id().equals(model)
                    && (effort.isEmpty() || choice.efforts().contains(effort))
                    && (!model.equals(settings.model()) || !effort.equals(settings.effort())))
                settings.select(choice, effort);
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
        if (!notice.isEmpty())
            g.drawString(font, Panel.fit(font, Component.translatable(notice).getString(), w - 24), x + 12,
                    y + Math.min(h - 10, session.localMcp() ? 106 : 132),
                    notice.equals("atelier.copied") ? tint(Panel.GREEN) : tint(Panel.RED), false);
        widgets(g, mx, my, delta);
    }
}
