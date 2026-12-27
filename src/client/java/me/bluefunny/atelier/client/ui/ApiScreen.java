package me.bluefunny.atelier.client.ui;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.stream.IntStream;

import org.slf4j.LoggerFactory;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.network.chat.Component;

import me.bluefunny.atelier.client.AtelierSession;
import me.bluefunny.atelier.client.AtelierSession.Mode;
import me.bluefunny.atelier.protocol.ApiOptions;
import me.bluefunny.atelier.protocol.ApiProfile;
import me.bluefunny.atelier.protocol.ChatApi;

public final class ApiScreen extends ConnectionForm {
    private enum Page {
        HOME("atelier.tab.ai"),
        ENDPOINT("atelier.api.interface"),
        MODEL("atelier.api.model_settings"),
        ADVANCED(
                "atelier.advanced"),
        AGENTS("atelier.agent.settings");

        final String title;

        Page(String title) {
            this.title = title;
        }
    }

    private final AtelierSession session;
    private final Path confirmations;
    private final ApiProfile.Store profiles;
    private String credential = "";
    private List<Object> baseline;
    private int warningRow;
    private boolean storageError;
    private SecretEditBox keyField;
    private URI address;
    private String httpDestination;
    private String url = "";
    private String model = "";
    private String effort = "";
    private String temperature = "";
    private String topP = "";
    private String tokens = "";
    private String timeout = "180";
    private ApiOptions.Format format = ApiOptions.Format.CHAT;
    private boolean vision;
    private boolean stream;
    private boolean thinkingSwitch;
    private Page page = Page.HOME;
    private Component notice = Component.empty();
    private int left;
    private int top;
    private int scroll;
    private int limit;
    private int row;
    private final List<Map.Entry<Integer, Component>> labels = new ArrayList<>();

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

    private List<Object> values() {
        return List.of(url, credential, format, model, effort, temperature, topP, tokens, timeout, vision,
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
            temperature = Objects.toString(options.temperature(), "");
            topP = Objects.toString(options.topP(), "");
            tokens = Objects.toString(options.maxTokens(), "");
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

    boolean advanced() {
        return page == Page.ADVANCED;
    }

    void showAdvanced() {
        show(Page.ADVANCED);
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
        left = x + Panel.INSET - 1;
        top = y;
    }

    @Override
    protected void init() {
        releaseField();
        row = 5 - scroll;
        labels.clear();
        warningRow = Integer.MIN_VALUE;
        switch (page) {
            case HOME -> {
                action("atelier.modes", host::modes).value("API").arrow();
                group(Page.MODEL, model);
                group(Page.ADVANCED, "");
                if (session.chatApi() != null) {
                    action("atelier.disconnect", () -> host.guard(() -> {
                        session.disconnect();
                        host.apiChanged();
                    })).danger(true);
                }
            }

            case ENDPOINT -> {
                var formats = List.of(ApiOptions.Format.values());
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
                        if (!ApiOptions.levels(format, thinkingSwitch).contains(effort)) {
                            effort = "";
                        }

                        rebuildWidgets();
                    }).toggle(thinkingSwitch);
                }
                // Field groups share a fixed gap. Keep guidance in tooltips and reserve inline text for errors.
                row += 4;
                warningRow = row;
                field("atelier.api.endpoint", url, 2048, Component.literal("https://…/" + format.path),
                        this::updateAddress);
                row += 4;
                label("atelier.api.key");
                int span = width - 2 * Panel.INSET + 1;
                var clear = Panel.icon(left + span - Panel.CONTROL, top + row, "atelier.api.clear_key", Panel.Icon.BIN,
                        () -> keyField.setValue(""))
                        .danger(true);
                keyField = new SecretEditBox(font, left + Panel.GAP, top + row, span - Panel.STEP - Panel.GAP,
                        Panel.CONTROL,
                        Component.translatable("atelier.api.key"));
                keyField.setMaxLength(4096);
                keyField.setValue(credential);
                keyField.setResponder(value -> {
                    credential = value;
                    clear.active = clear.visible && !value.isEmpty();
                });

                add(keyField);
                addRenderableWidget(clear);
                clear.visible = keyField.visible;
                clear.active = clear.visible && !credential.isEmpty();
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
                    var levels = IntStream.rangeClosed(0, depth ? 8 : 16)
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
                if (host.canConfigureServer()) {
                    action("atelier.settings.admin", host::openAdmin).arrow();
                }
                var auto = Component.translatable("atelier.model.auto");
                field("atelier.api.temperature", temperature, 12, auto, value -> temperature = value);
                field("atelier.api.top_p", topP, 12, auto, value -> topP = value);
                field("atelier.api.max_tokens", tokens, 9,
                        format == ApiOptions.Format.MESSAGES ? Component.literal("4096") : auto,
                        value -> tokens = value);
                field("atelier.api.timeout", timeout, 4, Component.literal("180"), value -> timeout = value);
            }
        }

        limit = Math.max(0, row + scroll + 5 + font.split(feedback(), width - 2 * Panel.INSET + 1).size() * Panel.LINE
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
        return add(Panel.button(left, top + row, width - 2 * Panel.INSET + 1, Component.translatable(key), callback)
                .aligned());
    }

    private void choice(String key, List<Component> entries, int selected,
            IntConsumer select) {
        add(Panel.action(Component.translatable(key), button -> host.choices(button, entries, selected, select))
                .bounds(left, top + row, width - 2 * Panel.INSET + 1, Panel.CONTROL).aligned().dropdown()
                .value(entries.get(selected).getString()));
    }

    private void label(String key) {
        if (row + 12 >= 1 && row + 12 + Panel.CONTROL <= height - 3) {
            labels.add(Map.entry(row, Component.translatable(key)));
        }
        row += 12;
    }

    private void field(String key, String value, int max, Component hint, Consumer<String> change) {
        int available = width - 2 * Panel.INSET + 1;
        int inset = Math.min(130, available * 2 / 5);
        boolean inline = !key.equals("atelier.api.endpoint") && font.width(Component.translatable(key)) + 14 <= inset;
        if (!inline) {
            inset = Panel.GAP;
        }

        if (inline) {
            if (row >= 1 && row + Panel.CONTROL <= height - 3) {
                labels.add(Map.entry(row + (Panel.CONTROL - 8) / 2, Component.translatable(key)));
            }
        } else {
            label(key);
        }

        var field = new Panel.Field(font, left + inset, top + row, available - inset - Panel.GAP, Panel.CONTROL,
                Component.translatable(key));
        field.setMaxLength(max);
        field.setValue(value);
        field.setHint(hint);
        field.setResponder(change);
        add(field);
    }

    private <T extends AbstractWidget> T add(T control) {
        addRenderableWidget(control);
        control.visible = control.active = row >= 1 && row + Panel.CONTROL <= height - 3;
        row += Panel.STEP;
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

            if (keyField != null) {
                keyField.setValue(credential);
            }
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
                releaseField();
                host.switchTo(new SettingsPrompt(host, "atelier.api.http_title",
                        Component.translatable("atelier.api.http_confirm", httpDestination),
                        "atelier.api.http_accept", () -> {
                            remember(id);
                            submit(selectedAddress, options, done);
                        }));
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
        } catch (IOException | InvalidPathException | SecurityException failure) {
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
    protected void paint(GuiGraphicsExtractor g, int mouseX, int mouseY, float delta) {
        if (keyField != null && keyField.isMouseOver(mouseX, mouseY) && !host.menuOpen()) {
            Panel.tooltip(g, font, Component.translatable("atelier.api.plaintext"), mouseX, mouseY);
        }

        g.enableScissor(left, top, left + width - 2 * Panel.INSET + 1, top + height - 2);
        for (var label : labels) {
            g.text(font, label.getValue(), left + 9, top + label.getKey(), host.tint(Panel.MUTED), false);
        }
        int y = top + row;
        if (home() && httpDestination != null) {
            g.text(font, Panel.fit(font, httpWarning().getString(), width - 2 * Panel.INSET + 1), left, y,
                    host.tint(Panel.WARN),
                    false);
            y += 12;
        }

        if (page == Page.ENDPOINT && warningRow >= 1 && warningRow + 12 + Panel.CONTROL <= height - 3
                && (httpDestination != null || ApiProfile.missingPath(address))) {
            var warning = ApiProfile.missingPath(address)
                    ? Component.translatable("atelier.api.incomplete")
                    : httpWarning();
            int end = left + width - 2 * Panel.INSET - 4;
            int space = end - left - font.width(Component.translatable("atelier.api.endpoint")) - 15;
            String text = Panel.fit(font, warning.getString(), space);
            g.text(font, text, end - font.width(text), top + warningRow, host.tint(Panel.WARN), false);
            if (mouseX >= end - font.width(text) && mouseX <= end
                    && mouseY >= top + warningRow && mouseY < top + warningRow + 12) {
                Panel.tooltip(g, font, warning, mouseX, mouseY);
            }
        }

        Panel.paragraph(g, font, feedback(), left, y,
                width - 2 * Panel.INSET + 1, host.tint(Panel.RED));
        g.disableScissor();
        if (limit > 0) {
            int yBar = top + 2 + scroll * (height - 20) / limit;
            g.fill(left + width - 15, yBar, left + width - 13, yBar + 16, host.tint(Panel.AQUA));
        }
    }

    private Component feedback() {
        return storageError ? Component.translatable("atelier.api.storage_failed") : notice;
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
        baseline = List.of();
    }

}
