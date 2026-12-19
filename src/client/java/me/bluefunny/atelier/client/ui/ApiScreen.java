package me.bluefunny.atelier.client.ui;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.UUID;

import org.slf4j.LoggerFactory;

import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.layouts.LinearLayout;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;
import net.minecraft.util.FormattedCharSequence;

import me.bluefunny.atelier.client.AtelierSession;
import me.bluefunny.atelier.client.AtelierSession.Mode;
import me.bluefunny.atelier.protocol.ApiOptions;
import me.bluefunny.atelier.protocol.ChatApi;

public final class ApiScreen extends ConnectionForm {
    private enum Page {
        HOME("atelier.tab.ai"), ENDPOINT("atelier.api.interface"), MODEL("atelier.model.settings"), IO(
                "atelier.api.io"), ADVANCED("atelier.advanced"), AGENTS("atelier.agent.settings");

        final String title;
        Page(String title) {
            this.title = title;
        }
    }

    private final AtelierSession session;
    private final Path confirmations;
    private final ChatApi connected;
    private SecretEditBox keyField;
    private URI address;
    private String httpDestination;
    private String url = "", model = "", effort = "", temperature = "", topP = "", tokens = "", timeout = "180";
    private ApiOptions.Format format = ApiOptions.Format.CHAT;
    private boolean vision, stream, autoVision, thinkingSwitch;
    private Page page = Page.HOME;
    private Component notice = Component.empty();
    private int left, top, scroll, limit, row;
    private final java.util.List<java.util.Map.Entry<Integer, Component>> labels = new java.util.ArrayList<>();

    public ApiScreen(ConnectionScreen parent, AtelierSession session) {
        this(parent, session, session.descriptor().resolveSibling("http-consents.txt"));
    }

    ApiScreen(ConnectionScreen parent, AtelierSession session, Path confirmations) {
        super(Component.translatable("atelier.tab.ai"), parent);
        this.session = session;
        this.confirmations = confirmations;
        connected = session.chatApi();
        vision = session.workspace().flag("api.vision");
        autoVision = session.workspace().autoVision();
        if (connected != null) {
            var options = connected.options();
            format = options.format();
            model = options.model();
            effort = options.effort();
            vision = options.vision();
            autoVision = options.autoVision();
            thinkingSwitch = options.thinkingSwitch();
            stream = options.stream();
            temperature = java.util.Objects.toString(options.temperature(), "");
            topP = java.util.Objects.toString(options.topP(), "");
            tokens = java.util.Objects.toString(options.maxTokens(), "");
            timeout = Integer.toString(options.timeoutSeconds());
            updateAddress(connected.endpoint().toString());
        }
        var defaults = session.conversations().defaults(Mode.API, model, effort);
        model = defaults.model();
        effort = ApiOptions.levels(format, thinkingSwitch).contains(defaults.effort()) ? defaults.effort() : "";
    }

    boolean home() {
        return page == Page.HOME;
    }
    void back() {
        show(page == Page.AGENTS ? Page.ADVANCED : Page.HOME);
    }

    private void show(Page next) {
        page = next;
        title = Component.translatable(page.title);
        notice = Component.empty();
        scroll = 0;
        host.transition(true);
        rebuildWidgets();
    }

    @Override
    protected void positioned(int x, int y) {
        left = x + 11;
        top = y;
    }

    @Override
    protected void init() {
        row = 9 - scroll;
        labels.clear();
        switch (page) {
            case HOME -> {
                action("atelier.modes", host::modes).value("API").arrow();
                if (connected == null)
                    group(Page.ENDPOINT, format.title);
                group(Page.MODEL, "");
                group(Page.IO,
                        Component.translatable(stream ? "atelier.api.stream" : "atelier.api.buffer").getString()
                                + (autoVision
                                        ? " · " + Component.translatable("atelier.api.vision_auto").getString()
                                        : vision
                                                ? " · " + Component.translatable("atelier.api.images").getString()
                                                : ""));
                group(Page.ADVANCED, "");
                if (connected == null)
                    action("atelier.api.connect", this::connect).selected(true);
                else {
                    action("atelier.apply", this::connect).selected(true);
                    action("atelier.disconnect", () -> {
                        session.disconnect();
                        host.apiChanged();
                    }).danger(true);
                }
            }
            case ENDPOINT -> {
                var formats = java.util.List.of(ApiOptions.Format.values());
                choice("atelier.api.format", formats.stream().map(f -> (Component) Component.literal(f.title)).toList(),
                        formats.indexOf(format), index -> {
                            format = formats.get(index);
                            thinkingSwitch = false;
                            String saved = session.conversations().defaults(Mode.API, model, "").effort();
                            effort = ApiOptions.levels(format, thinkingSwitch).contains(saved) ? saved : "";
                        });
                if (format == ApiOptions.Format.CHAT)
                    action("atelier.api.thinking_switch", () -> {
                        thinkingSwitch = !thinkingSwitch;
                        if (!ApiOptions.levels(format, thinkingSwitch).contains(effort))
                            effort = "";
                        rebuildWidgets();
                    }).toggle(thinkingSwitch);
                field("atelier.api.endpoint", url, 2048, Component.literal("https://…/" + format.path),
                        this::updateAddress);
                row += 12;
                String secret = keyField == null ? "" : keyField.getValue();
                if (keyField != null)
                    keyField.setValue("");
                label("atelier.api.key");
                keyField = new SecretEditBox(font, left, top + row, width - 22, 20,
                        Component.translatable("atelier.api.key"));
                keyField.setMaxLength(4096);
                keyField.setValue(secret);
                keyField.setHint(Component.translatable("atelier.api.key_hint"));
                keyField.setFormatter(
                        (text, index) -> FormattedCharSequence.forward("•".repeat(text.length()), Style.EMPTY));
                add(keyField);
            }
            case MODEL -> {
                field("atelier.api.model", model, 256, Component.translatable("atelier.api.model_hint"),
                        value -> model = value);
                choice("atelier.effort", ApiOptions.levels(format, thinkingSwitch).stream().map(Panel::level).toList(),
                        ApiOptions.levels(format, thinkingSwitch).indexOf(effort),
                        index -> effort = ApiOptions.levels(format, thinkingSwitch).get(index));
            }
            case IO -> {
                action("atelier.api.stream", () -> {
                    stream = !stream;
                    rebuildWidgets();
                }).toggle(stream);
                choice("atelier.api.send", visionChoices(), autoVision ? 0 : vision ? 1 : 2, index -> {
                    autoVision = index == 0;
                    vision = index == 1;
                });
            }
            case AGENTS -> {
                for (boolean depth : new boolean[]{false, true}) {
                    var levels = java.util.stream.IntStream.rangeClosed(0, depth ? 8 : 16)
                            .mapToObj(i -> (Component) Component.literal(Integer.toString(i))).toList();
                    choice(depth ? "atelier.agent.depth" : "atelier.agent.count", levels,
                            session.workspace().limit(depth), i -> session.workspace().limit(depth, i));
                }
            }
            case ADVANCED -> {
                group(Page.AGENTS, "");
                var auto = Component.translatable("atelier.model.auto");
                field("atelier.api.temperature", temperature, 12, auto, value -> temperature = value);
                field("atelier.api.top_p", topP, 12, auto, value -> topP = value);
                field("atelier.api.max_tokens", tokens, 9,
                        format == ApiOptions.Format.MESSAGES ? Component.literal("4096") : auto,
                        value -> tokens = value);
                field("atelier.api.timeout", timeout, 4, Component.literal("180"), value -> timeout = value);
                boolean defaultImages = session.workspace().flag("api.vision");
                choice("atelier.api.default_images", visionChoices(),
                        session.workspace().autoVision() ? 0 : defaultImages ? 1 : 2, index -> {
                            session.workspace().set("api.autoVision", index == 0);
                            session.workspace().set("api.vision", index == 1);
                        });
            }
        }
        limit = Math.max(0, row + scroll + 5 + font.split(notice, width - 22).size() * 11
                + (home() && httpDestination != null ? 12 : 0) - height);
        if (scroll > limit) {
            scroll = limit;
            rebuildWidgets();
        }
    }

    private void group(Page target, String value) {
        action(target.title, () -> show(target)).value(value).arrow();
    }

    private Panel.Action action(String key, Runnable callback) {
        return add(Panel.button(left, top + row, width - 22, Component.translatable(key), callback).aligned());
    }

    private java.util.List<Component> visionChoices() {
        return java.util.List.of(Component.translatable("atelier.api.vision_auto"),
                Component.translatable("atelier.api.vision_on"), Component.translatable("atelier.api.vision_off"));
    }
    private void choice(String key, java.util.List<Component> entries, int selected,
            java.util.function.IntConsumer select) {
        add(Panel.action(Component.translatable(key), button -> host.choices(button, entries, selected, select))
                .bounds(left, top + row, width - 22, 20).aligned().dropdown().value(entries.get(selected).getString()));
    }

    private void label(String key) {
        labels.add(java.util.Map.entry(row, Component.translatable(key)));
        row += 12;
    }

    private void field(String key, String value, int max, Component hint, java.util.function.Consumer<String> change) {
        label(key);
        var field = new Panel.Field(font, left, top + row, width - 22, 20, Component.translatable(key));
        field.setMaxLength(max);
        field.setValue(value);
        field.setHint(hint);
        field.setResponder(change);
        add(field);
    }

    private <T extends net.minecraft.client.gui.components.AbstractWidget> T add(T control) {
        addRenderableWidget(control);
        control.visible = control.active = row >= 1 && row + 20 <= height - 3;
        row += 26;
        return control;
    }

    @Override
    protected boolean scroll(double x, double y, double dx, double dy) {
        int next = Math.clamp(scroll - (int) Math.signum(dy) * 10, 0, limit);
        if (next != scroll) {
            scroll = next;
            rebuildWidgets();
        }
        return true;
    }

    private void updateAddress(String value) {
        url = value;
        try {
            address = URI.create(value.strip());
        } catch (IllegalArgumentException invalid) {
            address = null;
        }
        httpDestination = ChatApi.remoteHttpDestination(address);
    }

    Component httpWarning() {
        return httpDestination == null ? Component.empty() : Component.translatable("atelier.api.http_warning");
    }

    private void connect() {
        URI selectedAddress = address;
        try {
            ChatApi.validate(selectedAddress, model);
        } catch (IllegalArgumentException failure) {
            error("atelier.api.connect_failed");
            return;
        }
        ApiOptions options;
        try {
            options = new ApiOptions(format, model, vision, stream, effort,
                    temperature.isBlank() ? null : Double.valueOf(temperature),
                    topP.isBlank() ? null : Double.valueOf(topP),
                    tokens.isBlank() ? null : Integer.valueOf(tokens),
                    timeout.isBlank() ? 180 : Integer.parseInt(timeout), autoVision, thinkingSwitch);
        } catch (IllegalArgumentException failure) {
            error("atelier.api.invalid_options");
            return;
        }
        if (connected != null) {
            if (connected != session.chatApi() || session.stoppable()) {
                error("atelier.model.busy");
                return;
            }
            var current = connected.options();
            connected.configure(options.withModel(current.model(), current.effort()));
            session.workspace().remember(Mode.API, options.model(), options.effort());
            host.apiChanged();
            return;
        }
        notice = Component.empty();
        if (httpDestination != null) {
            String id = UUID.nameUUIDFromBytes(httpDestination.getBytes(StandardCharsets.UTF_8)).toString();
            if (!remembered(id)) {
                // The modal confirmation must never expose the credential.
                String key = secret();
                if (keyField != null)
                    keyField.setValue("");
                host.switchTo(new ConfirmScreen(approved -> {
                    minecraft.setScreen(host);
                    if (keyField != null)
                        keyField.setValue(key);
                    if (approved) {
                        remember(id);
                        submit(selectedAddress, options);
                    }
                }, Component.translatable("atelier.api.http_title"),
                        Component.translatable("atelier.api.http_confirm", httpDestination),
                        Component.translatable("atelier.api.http_accept"), Component.translatable("gui.cancel")) {
                    @Override
                    protected void addButtons(LinearLayout row) {
                        yesButton = row
                                .addChild(Panel.button(0, 0, 144, yesButtonComponent, () -> callback.accept(true)));
                        noButton = row
                                .addChild(Panel.button(0, 0, 144, noButtonComponent, () -> callback.accept(false)));
                    }

                    private final long opened = System.nanoTime();

                    @Override
                    public void renderBackground(GuiGraphics g, int mx, int my, float delta) {
                    }

                    @Override
                    public void render(GuiGraphics g, int mx, int my, float delta) {
                        host.render(g, -1, -1, delta);
                        g.nextStratum();
                        float t = Math.clamp((System.nanoTime() - opened) / 175000000f, 0f, 1f);
                        g.fill(0, 0, width, height, Panel.alpha(0x8706101a, t));
                        int x = layout.getX() - 10, y = layout.getY() - 10, w = layout.getWidth() + 20,
                                h = layout.getHeight() + 20;
                        Window.revealPanel(g, x, y, w, h, opened, () -> {
                            Panel.frame(g, x, y, w, h, 1);
                            super.render(g, mx, my, delta);
                        });
                    }

                    @Override
                    public void removed() {
                        session.workspace().exit(new Window.Exit(layout.getX() - 10, layout.getY() - 10,
                                layout.getWidth() + 20, layout.getHeight() + 20, System.nanoTime(), g -> {
                                    Panel.frame(g, layout.getX() - 10, layout.getY() - 10, layout.getWidth() + 20,
                                            layout.getHeight() + 20, 1f);
                                    super.render(g, -1, -1, 0f);
                                }));
                        super.removed();
                    }
                });
                return;
            }
        }
        submit(selectedAddress, options);
    }

    private boolean remembered(String id) {
        try {
            return Files.isRegularFile(confirmations) && Files.readAllLines(confirmations).contains(id);
        } catch (IOException failure) {
            return false;
        }
    }

    private void remember(String id) {
        try {
            Files.createDirectories(confirmations.getParent());
            Files.writeString(confirmations, id + System.lineSeparator(), StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException failure) {
            LoggerFactory.getLogger("Atelier").warn("Could not save the HTTP confirmation");
        }
    }

    private void submit(URI selectedAddress, ApiOptions options) {
        ChatApi api = null;
        String key = secret();
        try {
            api = new ChatApi(selectedAddress, key, options);
            session.connectApi(api);
            session.workspace().remember(Mode.API, options.model(), options.effort());
            host.apiChanged();
        } catch (RuntimeException failure) {
            if (api != null)
                api.close();
            error("atelier.api.connect_failed");
        }
    }

    private String secret() {
        return keyField == null ? "" : keyField.getValue();
    }

    private boolean applied;
    void applied() {
        applied = true;
        notice = Component.translatable("atelier.applied");
        rebuildWidgets();
    }

    private void error(String key) {
        applied = false;
        notice = Component.translatable(key);
        rebuildWidgets();
        if (scroll < limit) {
            scroll = limit;
            rebuildWidgets();
        }
    }

    @Override
    protected void paint(GuiGraphics g, int mouseX, int mouseY, float delta) {
        g.enableScissor(left, top, left + width - 22, top + height - 2);
        for (var label : labels)
            g.drawString(font, label.getValue(), left, top + label.getKey(), host.tint(Panel.MUTED), false);
        int y = top + row;
        if (httpDestination != null && (home() || page == Page.ENDPOINT)) {
            int warning = home() ? y : top + labels.getFirst().getKey() + 35;
            g.drawString(font, Panel.fit(font, httpWarning().getString(), width - 22), left, warning,
                    host.tint(Panel.WARN),
                    false);
            if (home())
                y += 12;
        }
        g.drawWordWrap(font, notice, left, y, width - 22, applied ? host.tint(Panel.GREEN) : host.tint(Panel.RED));
        g.disableScissor();
        if (limit > 0) {
            int yBar = top + 2 + scroll * (height - 20) / limit;
            g.fill(left + width - 16, yBar, left + width - 14, yBar + 16, host.tint(Panel.AQUA));
        }
    }

    @Override
    protected void dispose() {
        if (keyField != null)
            keyField.setValue("");
        keyField = null;
    }

    private static final class SecretEditBox extends Panel.Field {
        private SecretEditBox(
                Font font,
                int x,
                int y,
                int width,
                int height,
                Component message) {
            super(font, x, y, width, height, message);
        }

        @Override
        protected MutableComponent createNarrationMessage() {
            return Component.translatable("atelier.api.key");
        }

        @Override
        public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
            if (isFocused() && isActive() && (Screen.isCopy(keyCode) || Screen.isCut(keyCode))) {
                return true;
            }
            return super.keyPressed(keyCode, scanCode, modifiers);
        }
    }
}
