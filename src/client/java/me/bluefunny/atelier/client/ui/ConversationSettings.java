package me.bluefunny.atelier.client.ui;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;
import java.util.stream.IntStream;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.network.chat.Component;

import me.bluefunny.atelier.client.AtelierSession;
import me.bluefunny.atelier.protocol.ModelChoice;
import me.bluefunny.atelier.subscription.PlanInference;

final class ConversationSettings extends Window {
    private final AtelierSession session;
    private int x;
    private int y;
    private int w;
    private int h;
    private String name;
    private String model = "";
    private String effort = "";
    private String notice = "";
    private int catalog;
    private boolean refreshing;
    private String tier = "";
    private String effortHint = "";
    private String speedHint = "";
    private static final int SPEED_ROW = Panel.PAGE_FIRST + 3 * Panel.STEP;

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
        addRenderableWidget(Panel.icon(x + 6, y + Panel.GAP, "gui.back", Panel.Icon.BACK, this::onClose));
        edit(Panel.PAGE_FIRST, "atelier.conversation.name", name, 36, text -> name = text);
        boolean remote = session.codexModels() != null || session.planProvider() != null;
        effortHint = speedHint = "";
        if (adjustable) {
            List<String> levels;
            if (session.chatApi() != null) {
                edit(Panel.PAGE_FIRST + Panel.STEP, "atelier.model", model, 256, text -> model = text);
                levels = session.chatApi().options().levels();
            } else {
                var codex = session.codexModels();
                if (codex != null) {
                    catalog = codex.revision();
                }

                var options = codex == null ? session.planModels() : codex.catalog();
                var current = options.stream().filter(item -> item.id().equals(model)).findFirst().orElse(null);
                var labels = options.stream().map(item -> (Component) Component.literal(item.display())).toList();
                var pick = Panel.action(Component.translatable("atelier.model"),
                        b -> choices(b, labels, current == null ? -1 : options.indexOf(current), i -> {
                            var selected = options.get(i);
                            if (!model.equals(selected.id())) {
                                tier = "";
                            }

                            model = selected.id();
                            effort = selected.defaultEffort();
                        })).aligned().dropdown()
                        .value(current != null
                                ? current.display()
                                : model.isBlank()
                                        ? Component.translatable("atelier.model.auto").getString()
                                        : model.toLowerCase(Locale.ROOT));
                addRenderableWidget(pick.bounds(x + 10, y + Panel.PAGE_FIRST + Panel.STEP, w - 20 - Panel.STEP,
                        Panel.CONTROL)).active = !labels
                                .isEmpty();
                if (current != null) {
                    effortHint = current.effortHint(effort);
                    speedHint = codex == null ? "" : current.speedHint(tier);
                }

                if (codex != null) {
                    var tiers = new ArrayList<ModelChoice.Tier>();
                    if (current != null) {
                        tiers.addAll(current.tiers());
                    }

                    tiers.addFirst(new ModelChoice.Tier("",
                            Component.translatable("atelier.model.auto").getString()));
                    var names = tiers.stream().map(t -> (Component) Component.literal(t.display())).toList();
                    int selected = IntStream.range(0, tiers.size())
                            .filter(i -> tiers.get(i).id().equals(tier)).findFirst().orElse(0);
                    addRenderableWidget(Panel
                            .action(Component.translatable("atelier.service_tier"),
                                    b -> choices(b, names, selected, i -> tier = tiers.get(i).id()))
                            .aligned().dropdown().value(tiers.get(selected).display())
                            .bounds(x + 10, y + SPEED_ROW, w - 20 - Panel.STEP,
                                    Panel.CONTROL)).active = current != null;
                }

                levels = current == null ? List.of() : current.efforts();
                if (current != null && !effort.isBlank() && !levels.contains(effort)) {
                    effort = current.defaultEffort();
                }
            }

            var menu = Panel
                    .action(Component.translatable("atelier.effort"),
                            b -> choices(b, levels.stream().map(Panel::level).toList(), levels.indexOf(effort),
                                    i -> effort = levels.get(i)))
                    .aligned().dropdown().value(Panel.level(effort).getString());
            addRenderableWidget(
                    menu.bounds(x + 10, y + Panel.PAGE_FIRST + 2 * Panel.STEP, w - 20 - (remote ? Panel.STEP : 0),
                            Panel.CONTROL)).active = !levels
                                    .isEmpty();
        } else if (session.localMcp()) {
            addRenderableWidget(
                    ConnectionScreen.copyConfig(session, session.http() != null, ConnectionScreen::installedJar)
                            .bounds(x + 10, y + Panel.PAGE_FIRST + Panel.STEP, w - 20, Panel.CONTROL));
            String hook = session.activeMode() == AtelierSession.Mode.CLAUDE
                    ? "atelier.hook.claude"
                    : "atelier.hook.copy";
            addRenderableWidget(
                    Panel.copy(hook, () -> ConnectionScreen.promptHook(session)).bounds(x + 10,
                            y + Panel.PAGE_FIRST + 2 * Panel.STEP,
                            w - 20, Panel.CONTROL));
        }

        if (remote) {
            boolean enabled = !refreshing && (session.codexModels() == null || !session.codexModels().loading());
            if (session.codexModels() != null) {
                addRenderableWidget(
                        Panel.icon(x + w - Panel.ICON_END, y + SPEED_ROW, "atelier.reload_tier", Panel.Icon.REFRESH,
                                this::refresh)).active = enabled;
            }

            addRenderableWidget(
                    Panel.icon(x + w - Panel.ICON_END, y + Panel.PAGE_FIRST + Panel.STEP,
                            "atelier.subscription.reload_models", Panel.Icon.REFRESH,
                            this::refresh)).active = enabled;
            addRenderableWidget(
                    Panel.icon(x + w - Panel.ICON_END, y + Panel.PAGE_FIRST + 2 * Panel.STEP, "atelier.reload_effort",
                            Panel.Icon.REFRESH,
                            this::refresh)).active = enabled;
        }

        addRenderableWidget(
                Panel.button(x + w - Panel.INSET - 52, y + Panel.GAP, 52, Component.translatable("gui.done"),
                        this::save).primary());
    }

    private void refresh() {
        notice = "";
        if (session.codexModels() != null) {
            session.refreshModels();
            rebuildWidgets();
            return;
        }

        var login = session.subscriptionLogin();
        if (login == null) {
            return;
        }
        refreshing = true;
        rebuildWidgets();
        PlanInference.models(login.tokenSupplier())
                .whenCompleteAsync((models, error) -> {
                    if (!present() || login != session.subscriptionLogin()) {
                        return;
                    }

                    refreshing = false;
                    if (error == null && !models.isEmpty()) {
                        session.planModels(models);
                    } else {
                        notice = "atelier.subscription.models_failed";
                    }

                    rebuildWidgets();
                }, minecraft);
    }

    private void edit(int row, String key, String value, int max, Consumer<String> changed) {
        var field = addRenderableWidget(
                new Panel.Field(font, x + 104, y + row, w - 114, Panel.CONTROL, Component.translatable(key)));
        field.setMaxLength(max);
        field.setValue(value);
        field.setResponder(text -> {
            changed.accept(text);
            notice = "";
        });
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
                    && (!model.equals(settings.model()) || !effort.equals(settings.effort()))) {
                settings.select(choice, effort);
            }

            if (choice != null && (tier.isEmpty() || choice.tiers().stream().anyMatch(t -> t.id().equals(tier)))) {
                settings.tier(tier);
            }
        }
        session.title(name);
        session.conversations().select(session);
        onClose();
    }

    @Override
    protected void update() {
        if (!session.conversations().all().contains(session) || !session.connected()) {
            onClose();
        } else if (session.codexModels() != null && catalog != session.codexModels().revision()) {
            rebuildWidgets();
        }
    }

    @Override
    protected void paint(GuiGraphics g, int mx, int my, float delta) {
        Panel.page(g, x, y, w, h, opacity);
        String heading = getTitle().getString();
        String clipped = Panel.fit(font, heading, w - 96);
        g.drawString(font, clipped, x + 30, y + 9, tint(Panel.AQUA), false);
        if (!heading.equals(clipped) && mx >= x + 30 && mx < x + w - 66 && my >= y && my < y + 25) {
            Panel.tooltip(g, font, getTitle(), mx, my);
        }

        g.drawString(font, Component.translatable("atelier.conversation.name"), x + 19, y + Panel.PAGE_FIRST + 5,
                tint(Panel.INK), false);
        if (session.chatApi() != null) {
            g.drawString(font, Component.translatable("atelier.model"), x + 19, y + Panel.PAGE_FIRST + 5 + Panel.STEP,
                    tint(Panel.INK),
                    false);
        }

        int hints = session.codexModels() != null ? SPEED_ROW : SPEED_ROW - Panel.STEP;
        int top = y + hints + Panel.STEP;
        if (notice.isEmpty()) {
            CodexScreen.warnings(g, font, effortHint, speedHint, x + 19, top, w - 38, opacity);
        } else {
            var error = Component.translatable(notice);
            String text = Panel.fit(font, error.getString(), w - 38);
            g.drawString(font, text, x + 19, top, tint(Panel.RED), false);
            if (!text.equals(error.getString()) && my >= top && my < top + 12 && mx >= x + 19 && mx < x + w - 19) {
                Panel.tooltip(g, font, error, mx, my);
            }
        }

        widgets(g, mx, my, delta);
    }
}
