package me.bluefunny.atelier.client.ui;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.UUID;

import org.slf4j.LoggerFactory;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.layouts.LinearLayout;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;

import me.bluefunny.atelier.client.AtelierSession;
import me.bluefunny.atelier.client.AtelierSession.Mode;
import me.bluefunny.atelier.protocol.ApiOptions;
import me.bluefunny.atelier.protocol.ApiProfile;
import me.bluefunny.atelier.protocol.ChatApi;

public final class ApiScreen extends ConnectionForm {
    private enum Page {
        HOME("atelier.tab.ai"), ENDPOINT("atelier.api.interface"), MODEL("atelier.api.model_settings"), ADVANCED(
                "atelier.advanced"), AGENTS("atelier.agent.settings");

        final String title;
        Page(String title) {
            this.title = title;
        }
    }

    private final AtelierSession session;
    private final Path confirmations;
    private final ApiProfile.Store profiles;
    private String credential = "";
    private java.util.List<Object> baseline;
    private int warningRow;
    private boolean storageError;
    private SecretEditBox keyField;
    private URI address;
    private String httpDestination;
    private String url = "", model = "", effort = "", temperature = "", topP = "", tokens = "", timeout = "180";
    private ApiOptions.Format format = ApiOptions.Format.CHAT;
    private boolean vision, stream, thinkingSwitch;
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
        profiles = new ApiProfile.Store(confirmations.resolveSibling("api-profiles.json"));
        reset();
    }

    private java.util.List<Object> values() {
        return java.util.List.of(url, credential, format, model, effort, temperature, topP, tokens, timeout, vision,
                stream, thinkingSwitch);
    }

    boolean modified() {
        return !values().equals(baseline);
    }

    void reset() {
        dispose();
        notice = Component.empty();
        storageError = false;
        var profile = session.apiProfile();
        if (profile == null) {
            try {
                profile = profiles.selected();
            } catch (IOException | RuntimeException failure) {
                storageError = true;
                notice = Component.translatable("atelier.api.storage_failed");
            }
        }
        format = ApiOptions.Format.CHAT;
        model = effort = temperature = topP = tokens = credential = url = "";
        address = null;
        httpDestination = null;
        timeout = "180";
        thinkingSwitch = stream = false;
        vision = host.preferences().flag("api.vision");
        if (profile != null) {
            var options = profile.options();
            format = options.format();
            model = options.model();
            effort = options.effort();
            vision = options.vision();
            thinkingSwitch = options.thinkingSwitch();
            stream = options.stream();
            temperature = java.util.Objects.toString(options.temperature(), "");
            topP = java.util.Objects.toString(options.topP(), "");
            tokens = java.util.Objects.toString(options.maxTokens(), "");
            timeout = Integer.toString(options.timeoutSeconds());
            address = profile.endpoint();
            url = address.toString();
            httpDestination = ChatApi.remoteHttpDestination(address);
            credential = profile.key();
        } else {
            var defaults = host.preferences().defaults(Mode.API, model, effort);
            model = defaults.model();
            effort = ApiOptions.levels(format, thinkingSwitch).contains(defaults.effort()) ? defaults.effort() : "";
        }
        baseline = values();
        scroll = 0;
    }

    boolean home() {
        return page == Page.HOME;
    }
    void back() {
        show(page == Page.AGENTS || page == Page.ENDPOINT ? Page.ADVANCED : Page.HOME);
    }

    void homePage() {
        releaseField();
        page = Page.HOME;
        title = Component.translatable(page.title);
        scroll = 0;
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
        releaseField();
        row = 9 - scroll;
        labels.clear();
        notes.clear();
        warningRow = Integer.MIN_VALUE;
        switch (page) {
            case HOME -> {
                action("atelier.modes", host::modes).value("API").arrow();
                group(Page.MODEL, model);
                group(Page.ADVANCED, format.title);
                if (session.chatApi() == null)
                    action("atelier.api.connect", () -> host.applySettings(false, true)).selected(true);
                else
                    action("atelier.disconnect", () -> host.guard(() -> {
                        session.disconnect();
                        host.apiChanged();
                    })).danger(true);
            }
            case ENDPOINT -> {
                var formats = java.util.List.of(ApiOptions.Format.values());
                choice("atelier.api.format", formats.stream().map(f -> (Component) Component.literal(f.title)).toList(),
                        formats.indexOf(format), index -> {
                            format = formats.get(index);
                            thinkingSwitch = false;
                            String saved = effort;
                            effort = ApiOptions.levels(format, thinkingSwitch).contains(saved) ? saved : "";
                        });
                if (format == ApiOptions.Format.CHAT) {
                    action("atelier.api.thinking_switch", () -> {
                        thinkingSwitch = !thinkingSwitch;
                        if (!ApiOptions.levels(format, thinkingSwitch).contains(effort))
                            effort = "";
                        rebuildWidgets();
                    }).toggle(thinkingSwitch);
                    note("atelier.api.thinking_help");
                }
                field("atelier.api.endpoint", url, 2048, Component.literal("https://…/" + format.path),
                        this::updateAddress);
                warningRow = row - 3;
                row += 12;
                label("atelier.api.key");
                keyField = new SecretEditBox(font, left, top + row, width - 22, 20,
                        Component.translatable("atelier.api.key"));
                keyField.setMaxLength(4096);
                keyField.setValue(credential);
                keyField.setResponder(value -> credential = value);
                keyField.setHint(Component.translatable("atelier.api.key_hint"));
                add(keyField);
                note("atelier.api.plaintext");
                action("atelier.api.clear_key", () -> {
                    keyField.setValue("");
                    credential = "";
                    rebuildWidgets();
                }).danger(true);
            }
            case MODEL -> {
                field("atelier.api.model", model, 256, Component.translatable("atelier.api.model_hint"),
                        value -> model = value);
                choice("atelier.effort", ApiOptions.levels(format, thinkingSwitch).stream().map(Panel::level).toList(),
                        ApiOptions.levels(format, thinkingSwitch).indexOf(effort),
                        index -> effort = ApiOptions.levels(format, thinkingSwitch).get(index));
            }
            case AGENTS -> {
                for (boolean depth : new boolean[]{false, true}) {
                    var levels = java.util.stream.IntStream.rangeClosed(0, depth ? 8 : 16)
                            .mapToObj(i -> (Component) Component.literal(Integer.toString(i))).toList();
                    choice(depth ? "atelier.agent.depth" : "atelier.agent.count", levels,
                            host.preferences().limit(depth), i -> host.preferences().limit(depth, i));
                }
            }
            case ADVANCED -> {
                group(Page.ENDPOINT, format.title);
                action("atelier.api.stream", () -> {
                    stream = !stream;
                    rebuildWidgets();
                }).toggle(stream);
                action("atelier.api.send_images", () -> {
                    vision = !vision;
                    rebuildWidgets();
                }).toggle(vision);
                group(Page.AGENTS, "");
                var auto = Component.translatable("atelier.model.auto");
                field("atelier.api.temperature", temperature, 12, auto, value -> temperature = value);
                field("atelier.api.top_p", topP, 12, auto, value -> topP = value);
                field("atelier.api.max_tokens", tokens, 9,
                        format == ApiOptions.Format.MESSAGES ? Component.literal("4096") : auto,
                        value -> tokens = value);
                field("atelier.api.timeout", timeout, 4, Component.literal("180"), value -> timeout = value);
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

    private void note(String key) {
        for (var part : font.split(Component.translatable(key), width - 25)) {
            notes.add(java.util.Map.entry(row, part));
            row += 11;
        }
        row += 5;
    }

    private final java.util.List<java.util.Map.Entry<Integer, FormattedCharSequence>> notes = new java.util.ArrayList<>();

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
        boolean inline = !key.equals("atelier.api.endpoint") && width >= 225;
        int inset = inline
                ? Math.min(width / 2 - 6, Math.max(font.width(Component.translatable(key)) + 15, (width - 22) * 2 / 5))
                : 0;
        if (inline)
            labels.add(java.util.Map.entry(row + 6, Component.translatable(key)));
        else
            label(key);
        var field = new Panel.Field(font, left + inset, top + row, width - 22 - inset, 20, Component.translatable(key));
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
        String prior = url;
        url = value;
        try {
            address = URI.create(value.strip());
        } catch (IllegalArgumentException invalid) {
            address = null;
        }
        httpDestination = ChatApi.remoteHttpDestination(address);
        if (!value.strip().equals(prior.strip())) {
            credential = "";
            if (address != null && address.getHost() != null) {
                try {
                    var current = session.apiProfile();
                    credential = current != null && current.endpoint().toString().equals(address.toString())
                            ? current.key()
                            : profiles.credential(address);
                } catch (IOException | RuntimeException failure) {
                    storageError = true;
                }
            }
            if (keyField != null)
                keyField.setValue(credential);
        }
    }

    Component httpWarning() {
        return httpDestination == null ? Component.empty() : Component.translatable("atelier.api.http_warning");
    }

    void apply(Runnable done) {
        URI selectedAddress = address;
        if (ApiProfile.missingPath(address)) {
            page = Page.ENDPOINT;
            title = Component.translatable(page.title);
            error("atelier.api.incomplete");
            return;
        }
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
                    timeout.isBlank() ? 180 : Integer.parseInt(timeout), false, thinkingSwitch);
        } catch (IllegalArgumentException failure) {
            error("atelier.api.invalid_options");
            return;
        }
        notice = Component.empty();
        if (httpDestination != null) {
            String id = UUID.nameUUIDFromBytes(httpDestination.getBytes(StandardCharsets.UTF_8)).toString();
            if (!remembered(id)) {
                // The modal confirmation must never expose the credential.
                if (keyField != null) {
                    keyField.setResponder(null);
                    keyField.setValue("");
                }
                host.switchTo(new ConfirmScreen(approved -> {
                    minecraft.setScreen(host);
                    if (keyField != null) {
                        keyField.setValue(credential);
                        keyField.setResponder(value -> credential = value);
                    }
                    if (approved) {
                        remember(id);
                        submit(selectedAddress, options, done);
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
        submit(selectedAddress, options, done);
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

    private void submit(URI selectedAddress, ApiOptions options, Runnable done) {
        try {
            var profile = new ApiProfile(selectedAddress, credential, options);
            profiles.save(profile);
            session.applyApi(profile);
            host.preferences().remember(Mode.API, options.model(), options.effort());
            baseline = values();
            storageError = false;
            notice = Component.empty();
        } catch (IOException | java.nio.file.InvalidPathException | SecurityException failure) {
            error("atelier.api.storage_failed");
            return;
        } catch (RuntimeException failure) {
            error("atelier.api.connect_failed");
            return;
        }
        done.run();
    }

    private void error(String key) {
        host.showApiError(this);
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
        for (var note : notes)
            g.drawString(font, note.getValue(), left, top + note.getKey(), host.tint(Panel.MUTED), false);
        int y = top + row;
        if (home() && httpDestination != null) {
            g.drawString(font, Panel.fit(font, httpWarning().getString(), width - 22), left, y, host.tint(Panel.WARN),
                    false);
            y += 12;
        }
        if (page == Page.ENDPOINT && (httpDestination != null || ApiProfile.missingPath(address))) {
            var warning = ApiProfile.missingPath(address)
                    ? Component.translatable("atelier.api.incomplete")
                    : httpWarning();
            g.drawString(font, Panel.fit(font, warning.getString(), width - 22), left, top + warningRow,
                    host.tint(Panel.WARN), false);
        }
        g.drawWordWrap(font, storageError ? Component.translatable("atelier.api.storage_failed") : notice, left, y,
                width - 22, host.tint(Panel.RED));
        g.disableScissor();
        if (limit > 0) {
            int yBar = top + 2 + scroll * (height - 20) / limit;
            g.fill(left + width - 16, yBar, left + width - 14, yBar + 16, host.tint(Panel.AQUA));
        }
    }

    private void releaseField() {
        if (keyField != null) {
            keyField.setResponder(null);
            keyField.setValue("");
        }
        keyField = null;
    }

    @Override
    protected void dispose() {
        releaseField();
        credential = "";
        baseline = java.util.List.of();
    }

}
