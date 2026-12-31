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
    private final String initialName;
    private final String initialModel;
    private final String initialEffort;
    private final String initialTier;
    private int x;
    private int y;
    private int w;
    private int h;
    private String name;
    private String title;
    private String model = "";
    private String modelText;
    private String effort = "";
    private String notice = "";
    private String saveProblem = "";
    private Panel.Action saveButton;
    private int catalog;
    private boolean refreshing;
    private String tier = "";
    private String effortHint = "";
    private String speedHint = "";
    private static final int SPEED_ROW = Panel.PAGE_FIRST + 3 * Panel.STEP;

    ConversationSettings(AtelierScreen parent, AtelierSession session) {
        super(Component.translatable("atelier.conversation.settings"), parent);
        this.session = session;
        initialName = name = title = session.title();
        if (session.chatApi() != null) {
            var options = session.chatApi().options();
            modelText = model = options.model();
            effort = options.effort();
        } else if (session.codexModels() != null) {
            tier = session.codexModels().tier();
            model = session.codexModels().model();
            effort = session.codexModels().effort();
        } else if (session.planProvider() != null) {
            model = session.planProvider().model();
            effort = session.planProvider().effort();
        }
        initialModel = model;
        initialEffort = effort;
        initialTier = tier;
    }

    @Override
    protected void positioned(int left, int top) {
        x = left;
        y = top;
    }

    @Override
    protected Object windowTarget() {
        return session;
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
        edit(Panel.PAGE_FIRST, "atelier.conversation.name", name, 36, text -> {
            name = text;
            title = text.strip();
        });
        boolean remote = session.codexModels() != null || session.planProvider() != null;
        effortHint = speedHint = "";
        if (adjustable) {
            List<String> levels;
            if (session.chatApi() != null) {
                edit(Panel.PAGE_FIRST + Panel.STEP, "atelier.model", modelText, 256, text -> {
                    modelText = text;
                    model = text.strip();
                });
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
                                model = selected.id();
                                boolean original = model.equals(initialModel);
                                tier = original ? initialTier : "";
                                effort = original ? initialEffort : selected.defaultEffort();
                            }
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

                if (current == null) {
                    levels = List.of();
                } else if (model.equals(initialModel) && initialEffort.isEmpty() && !current.efforts().isEmpty()) {
                    var available = new ArrayList<>(current.efforts());
                    available.addFirst("");
                    levels = available;
                } else {
                    levels = current.efforts();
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

        saveButton = addRenderableWidget(Panel.button(x + w - Panel.INSET - 52, y + h - Panel.STEP, 52,
                Component.translatable("atelier.settings.save_short"), this::save).primary());
        refreshSave();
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
            refreshSave();
        });
    }

    private void refreshSave() {
        if (!menuOpen()) {
            saveButton.active = changes(false);
        }
    }

    private void save() {
        if (saveButton.active && session.connected() && session.conversations().all().contains(session)
                && changes(true)) {
            session.conversations().select(session);
            onClose();
        } else {
            refreshSave();
        }
    }

    // Validate the whole draft before applying any of it.
    private boolean changes(boolean apply) {
        saveProblem = "";
        boolean rename = !title.equals(initialName)
                && (title.isEmpty() ? !session.usesDefaultTitle() : !title.equals(session.title()));
        boolean modelEdited = !model.equals(initialModel) || !effort.equals(initialEffort);
        boolean tierEdited = !tier.equals(initialTier);
        boolean configured = false;
        if (modelEdited || tierEdited) {
            var chat = session.chatApi();
            var codex = session.codexModels();
            var plan = session.planProvider();
            if (chat != null) {
                var old = chat.options();
                configured = !model.equals(old.model()) || !effort.equals(old.effort());
                if (model.isEmpty()) {
                    return blocked("atelier.api.model_hint");
                }
                if (!old.levels().contains(effort)) {
                    return blocked("atelier.conversation.options_unavailable");
                }
                if (configured && session.busy()) {
                    return blocked("atelier.model.busy");
                }
                if (apply && configured) {
                    chat.configure(old.withModel(model, effort));
                }
            } else if (codex != null) {
                boolean select = modelEdited && (!model.equals(codex.model()) || !effort.equals(codex.effort()));
                boolean setTier = (select || tierEdited) && !tier.equals(codex.tier());
                configured = select || setTier;
                if (configured) {
                    var choice = choice(codex.catalog());
                    if (choice == null || select && !supportsEffort(choice)
                            || !select && !model.equals(codex.model()) || !supportsTier(choice)) {
                        return blocked("atelier.conversation.options_unavailable");
                    }
                    if (apply) {
                        if (select) {
                            codex.select(choice, effort);
                        }
                        if (setTier) {
                            codex.tier(tier);
                        }
                    }
                }
            } else if (plan != null) {
                configured = !model.equals(plan.model()) || !effort.equals(plan.effort());
                if (configured) {
                    var choice = choice(session.planModels());
                    if (choice == null || !supportsEffort(choice)) {
                        return blocked("atelier.conversation.options_unavailable");
                    }
                    if (session.busy()) {
                        return blocked("atelier.model.busy");
                    }
                    if (apply) {
                        plan.configure(model, effort, session.planImages(model));
                    }
                }
            }
        }
        if (apply && rename) {
            session.title(title);
        }
        return rename || configured;
    }

    private boolean blocked(String key) {
        saveProblem = key;
        return false;
    }

    private ModelChoice choice(List<ModelChoice> choices) {
        for (var item : choices) {
            if (item.id().equals(model)) {
                return item;
            }
        }
        return null;
    }

    private boolean supportsEffort(ModelChoice choice) {
        return effort.isEmpty() || choice.efforts().contains(effort);
    }

    private boolean supportsTier(ModelChoice choice) {
        if (tier.isEmpty()) {
            return true;
        }
        for (var item : choice.tiers()) {
            if (item.id().equals(tier)) {
                return true;
            }
        }
        return false;
    }

    @Override
    protected void update() {
        if (!session.conversations().all().contains(session) || !session.connected()) {
            onClose();
        } else if (session.codexModels() != null && catalog != session.codexModels().revision()) {
            rebuildWidgets();
        } else {
            refreshSave();
        }
    }

    @Override
    protected void paint(GuiGraphics g, int mx, int my, float delta) {
        Panel.page(g, x, y, w, h, opacity);
        String heading = getTitle().getString();
        String clipped = Panel.fit(font, heading, w - 30 - Panel.INSET);
        g.drawString(font, clipped, x + 30, y + 9, tint(Panel.AQUA), false);
        if (!heading.equals(clipped) && mx >= x + 30 && mx < x + w - Panel.INSET && my >= y && my < y + 25) {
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
        int textX = x + 19;
        int textRight = top + 20 <= saveButton.getY() ? x + w - 19 : saveButton.getX() - Panel.GAP;
        String problem = saveProblem.isEmpty() ? notice : saveProblem;
        if (problem.isEmpty()) {
            CodexScreen.warnings(g, font, effortHint, speedHint, textX, top, textRight - textX, opacity);
        } else {
            var error = Component.translatable(problem);
            String text = Panel.fit(font, error.getString(), textRight - textX);
            g.drawString(font, text, textX, top, tint(Panel.RED), false);
            if (!text.equals(error.getString()) && my >= top && my < top + 12 && mx >= textX && mx < textRight) {
                Panel.tooltip(g, font, error, mx, my);
            }
        }

        widgets(g, mx, my, delta);
    }
}
