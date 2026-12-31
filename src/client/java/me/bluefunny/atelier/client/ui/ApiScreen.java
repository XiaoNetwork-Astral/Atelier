package me.bluefunny.atelier.client.ui;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.stream.IntStream;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.network.chat.Component;

import me.bluefunny.atelier.bridge.PrivateFile;
import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.AtelierSession;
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

    private record ImageTarget(String endpoint, ApiOptions.Format format, String model) {
    }

    private record Consents(Set<String> ids, boolean legacy) {
    }

    private static final Component STORAGE_FAILED = Component.translatable("atelier.api.storage_failed");
    private static final Component CONSENT_FAILED = Component.translatable("atelier.api.consent_failed");
    private static final String CONSENTS_FILE = "http-consents.txt";
    private static final int CONSENTS_LIMIT = 1024 * 1024;

    private final AtelierSession session;
    private final Path confirmations;
    private final ApiProfile.Store profiles;
    private String credential = "";
    private List<Object> baseline;
    private ApiProfile savedProfile;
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
    private ImageTarget imageTarget;
    private boolean vision;
    private boolean autoVision;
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
    private ChatApi liveApi;
    private ApiOptions liveOptions;
    private ApiProfile pendingProfile;
    private boolean pendingBusy;
    private boolean startsFresh;
    private List<Component> route = List.of();

    public ApiScreen(ConnectionScreen parent, AtelierSession session) {
        super(Component.translatable("atelier.tab.ai"), parent);
        this.session = session;
        confirmations = session.descriptor().resolveSibling(CONSENTS_FILE);
        profiles = new ApiProfile.Store(session.configDirectory().resolve("api.toml"),
                session.legacyDirectory().resolve("api-profiles.json"));
        reset();
    }

    private List<Object> values() {
        boolean images = sendsImages();
        return List.of(url, credential, format, model, effort, temperature, topP, tokens, timeout,
                images && vision, images && autoVision, stream, thinkingSwitch);
    }

    boolean modified() {
        return !values().equals(baseline);
    }

    void reset() {
        dispose();
        notice = Component.empty();
        storageError = false;
        try {
            savedProfile = profiles.selected();
        } catch (IOException | RuntimeException failure) {
            storageError = true;
        }

        var profile = savedProfile == null ? ApiProfile.defaults() : savedProfile;
        var options = profile.options();
        setAddress(profile.endpoint());
        url = address.toString();
        credential = profile.key();
        format = options.format();
        model = options.model();
        effort = options.effort();
        thinkingSwitch = options.thinkingSwitch();
        stream = options.stream();
        temperature = Objects.toString(options.temperature(), "");
        topP = Objects.toString(options.topP(), "");
        tokens = Objects.toString(options.maxTokens(), "");
        timeout = Integer.toString(options.timeoutSeconds());
        setImageOptions(options.vision(), options.autoVision());
        baseline = values();
        scroll = 0;
    }

    boolean home() {
        return page == Page.HOME;
    }

    private ImageTarget imageTarget() {
        return new ImageTarget(url.strip(), format, model.strip());
    }

    private boolean sendsImages() {
        return imageTarget != null && imageTarget.format() == format
                && imageTarget.endpoint().equals(url.strip()) && imageTarget.model().equals(model.strip());
    }

    void updateRoute() {
        if (home() && refreshRoute()) {
            rebuildWidgets();
        }
    }

    private boolean refreshRoute() {
        var current = session.conversations().active();
        var live = current.chatApi();
        var options = live == null ? null : live.options();
        var next = live == null ? null : current.pendingApiProfile();
        boolean busy = next != null && current.apiInFlight();
        boolean fresh = next != null && !busy && current.nextApiStartsFresh();
        if (live == liveApi && options == liveOptions && next == pendingProfile
                && busy == pendingBusy && fresh == startsFresh) {
            return false;
        }

        liveApi = live;
        liveOptions = options;
        pendingProfile = next;
        pendingBusy = busy;
        startsFresh = fresh;
        var lines = new ArrayList<Component>(3);
        var profile = live == null ? null : current.liveApiProfile();
        if (profile != null) {
            lines.add(Component.translatable("atelier.api.running", destination(profile), options.label()));
        }
        if (next != null) {
            var target = destination(next);
            String model = next.options().label();
            lines.add(busy
                    ? Component.translatable("atelier.api.pending_route", target, model)
                    : Component.translatable("atelier.api.next_route", target, model));
            if (fresh) {
                lines.add(Component.translatable("atelier.api.fresh"));
            }
        }
        route = List.copyOf(lines);
        return true;
    }

    private static String destination(ApiProfile profile) {
        var endpoint = profile.endpoint();
        int port = endpoint.getPort();
        return endpoint.getScheme() + "://" + endpoint.getHost() + (port < 0 ? "" : ":" + port)
                + " [" + profile.options().format().title + "]";
    }

    boolean profilePage() {
        return page != Page.AGENTS;
    }

    boolean reconnectable() {
        return savedProfile != null;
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
        host.refreshContent();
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
                refreshRoute();
                action("atelier.modes", host::modes).value("API").arrow();
                group(Page.MODEL, model);
                group(Page.ADVANCED, "");
                if (session.chatApi() != null) {
                    action("atelier.disconnect", () -> host.disconnect(host::apiChanged)).danger(true);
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

                row += 4;
                warningRow = row;
                field("atelier.api.endpoint", url, 2048, Component.literal("https://…/v1/" + format.path),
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
                if (format == ApiOptions.Format.CHAT) {
                    action("atelier.api.thinking_switch", () -> {
                        thinkingSwitch = !thinkingSwitch;
                        if (!ApiOptions.levels(format, thinkingSwitch).contains(effort)) {
                            effort = "";
                        }

                        rebuildWidgets();
                    }).toggle(thinkingSwitch);
                }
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
                    setImageOptions(!sendsImages(), false);
                    rebuildWidgets();
                }).toggle(sendsImages());
                group(Page.AGENTS, "");
                var auto = Component.translatable("atelier.model.auto");
                field("atelier.api.temperature", temperature, 12, auto, value -> temperature = value);
                field("atelier.api.top_p", topP, 12, auto, value -> topP = value);
                field("atelier.api.max_tokens", tokens, 9,
                        format == ApiOptions.Format.MESSAGES
                                ? Component.literal(Integer.toString(ApiOptions.DEFAULT_MESSAGES_MAX_TOKENS))
                                : auto,
                        value -> tokens = value);
                field("atelier.api.timeout", timeout, 4, Component.literal("180"), value -> timeout = value);
            }
        }

        int available = width - 2 * Panel.INSET + 1;
        int extra = font.split(feedback(), available).size() * Panel.LINE;
        if (home()) {
            extra += route.size() * Panel.LINE + (httpDestination == null ? 0 : 12);
        }
        limit = Math.max(0, row + scroll + 5 + extra - height);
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

    private void setAddress(URI endpoint) {
        address = endpoint;
        httpDestination = ChatApi.remoteHttpDestination(endpoint);
    }

    private void updateAddress(String value) {
        String prior = url.strip();
        url = value;
        String destination = value.strip();
        if (!destination.equals(prior)) {
            URI endpoint;
            try {
                endpoint = URI.create(destination);
            } catch (IllegalArgumentException invalid) {
                endpoint = null;
            }

            setAddress(endpoint);
            credential = savedProfile != null && savedProfile.endpoint().toString().equals(destination)
                    ? savedProfile.key()
                    : "";

            if (keyField != null) {
                keyField.setValue(credential);
            }
        }
    }

    Component httpWarning() {
        return httpDestination == null ? Component.empty() : Component.translatable("atelier.api.http_warning");
    }

    void apply(Consumer<Boolean> done) {
        try {
            ChatApi.validate(address, model);
        } catch (IllegalArgumentException failure) {
            error(Component.translatable("atelier.api.connect_failed"));
            return;
        }

        ApiOptions options;
        try {
            boolean images = sendsImages();
            options = new ApiOptions(format, model, images && vision, stream, effort,
                    temperature.isBlank() ? null : Double.valueOf(temperature),
                    topP.isBlank() ? null : Double.valueOf(topP),
                    tokens.isBlank() ? null : Integer.valueOf(tokens),
                    timeout.isBlank() ? 180 : Integer.parseInt(timeout), images && autoVision, thinkingSwitch);
        } catch (IllegalArgumentException failure) {
            error(Component.translatable("atelier.api.invalid_options"));
            return;
        }

        ApiProfile profile;
        try {
            profile = new ApiProfile(address, credential, options);
        } catch (IllegalArgumentException failure) {
            error(Component.translatable("atelier.api.invalid_key"));
            return;
        }

        boolean changed = savedProfile == null || !profile.equals(savedProfile)
                || !profile.endpoint().toString().equals(savedProfile.endpoint().toString());
        var live = session.apiProfile();
        if (!changed && session.chatApi() != null && profile.equals(live)
                && profile.endpoint().toString().equals(live.endpoint().toString())) {
            accepted(profile);
            rebuildWidgets();
            done.accept(false);
            return;
        }

        var world = AtelierClient.workLevel();
        if (world == null) {
            error(Component.translatable("atelier.offline"));
            return;
        }

        notice = Component.empty();
        if (httpDestination != null) {
            String id = consentId(httpDestination);
            boolean remembered;
            try {
                remembered = consents().contains(id);
            } catch (IOException | SecurityException failure) {
                error(CONSENT_FAILED);
                return;
            }
            if (!remembered) {
                // The modal confirmation must never expose the credential.
                releaseField();
                host.switchTo(new SettingsPrompt(host, "atelier.api.http_title",
                        Component.translatable("atelier.api.http_confirm", httpDestination),
                        "atelier.api.http_accept", () -> {
                            if (!AtelierClient.inWorkLevel(world)) {
                                error(Component.translatable("atelier.offline"));
                                return;
                            }
                            try {
                                remember(id);
                            } catch (IOException | SecurityException failure) {
                                error(CONSENT_FAILED);
                                return;
                            }
                            submit(profile, changed, done);
                        }));
                return;
            }
        }

        submit(profile, changed, done);
    }

    public static boolean confirmedForRestore(AtelierSession session, ApiProfile profile) throws IOException {
        String destination = ChatApi.remoteHttpDestination(profile.endpoint());
        if (destination == null) {
            return true;
        }
        try {
            return readConsents(session, session.descriptor().resolveSibling(CONSENTS_FILE)).ids()
                    .contains(consentId(destination));
        } catch (SecurityException invalid) {
            throw new IOException("Cannot read HTTP consent file");
        }
    }

    private static String consentId(String destination) {
        return UUID.nameUUIDFromBytes(destination.getBytes(StandardCharsets.UTF_8)).toString();
    }

    private Set<String> consents() throws IOException {
        var saved = readConsents(session, confirmations);
        if (saved.legacy() && !saved.ids().isEmpty()) {
            writeConsents(saved.ids());
        }
        return saved.ids();
    }

    private static Consents readConsents(AtelierSession session, Path confirmations) throws IOException {
        String text = PrivateFile.read(confirmations);
        boolean legacy = text == null;
        if (legacy) {
            text = readLegacyConsents(session.configDirectory().resolve(CONSENTS_FILE));
            if (text == null) {
                text = readLegacyConsents(session.legacyDirectory().resolve(CONSENTS_FILE));
            }
        }
        var ids = new LinkedHashSet<String>();
        if (text != null) {
            parseConsents(text, ids);
        }
        return new Consents(ids, legacy);
    }

    private static String readLegacyConsents(Path path) throws IOException {
        if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        if (!Files.isDirectory(path.getParent(), LinkOption.NOFOLLOW_LINKS)
                || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Invalid HTTP consent file");
        }
        try (var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            var data = input.readNBytes(CONSENTS_LIMIT + 1);
            if (data.length > CONSENTS_LIMIT) {
                throw new IOException("HTTP consent file is too large");
            }
            return new String(data, StandardCharsets.UTF_8);
        }
    }

    private static void parseConsents(String text, Set<String> ids) throws IOException {
        for (var id : text.split("\\R")) {
            if (id.isEmpty()) {
                continue;
            }
            try {
                if (!UUID.fromString(id).toString().equals(id)) {
                    throw new IllegalArgumentException();
                }
            } catch (IllegalArgumentException invalid) {
                throw new IOException("Invalid HTTP consent file");
            }
            ids.add(id);
        }
    }

    private void writeConsents(Set<String> ids) throws IOException {
        PrivateFile.write(confirmations, String.join("\n", ids) + "\n");
    }

    private void remember(String id) throws IOException {
        var ids = consents();
        if (ids.add(id)) {
            writeConsents(ids);
        }
    }

    private void submit(ApiProfile profile, boolean changed, Consumer<Boolean> done) {
        try {
            if (changed) {
                profiles.save(profile);
            }
            session.applyApi(profile);
            accepted(profile);
        } catch (IOException | InvalidPathException | SecurityException failure) {
            error(STORAGE_FAILED);
            return;
        } catch (RuntimeException failure) {
            error(Component.translatable("atelier.api.connect_failed"));
            return;
        }

        done.accept(true);
    }

    private void accepted(ApiProfile profile) {
        savedProfile = profile;
        var options = profile.options();
        setImageOptions(options.vision(), options.autoVision());
        baseline = values();
        storageError = false;
        notice = Component.empty();
    }

    private void setImageOptions(boolean vision, boolean autoVision) {
        this.vision = vision;
        this.autoVision = autoVision;
        imageTarget = vision || autoVision ? imageTarget() : null;
    }

    private void error(Component feedback) {
        host.showApiError(this);
        notice = feedback;
        rebuildWidgets();
        if (scroll < limit) {
            scroll = limit;
            rebuildWidgets();
        }
    }

    @Override
    protected void paint(GuiGraphics g, int mouseX, int mouseY, float delta) {
        if (keyField != null && keyField.isMouseOver(mouseX, mouseY) && !host.menuOpen()) {
            Panel.tooltip(g, font, Component.translatable("atelier.api.plaintext"), mouseX, mouseY);
        }

        g.enableScissor(left, top, left + width - 2 * Panel.INSET + 1, top + height - 2);
        for (var label : labels) {
            g.drawString(font, label.getValue(), left + 9, top + label.getKey(), host.tint(Panel.MUTED), false);
        }
        int y = top + row;
        Component routeHint = null;
        if (home()) {
            int available = width - 2 * Panel.INSET + 1;
            for (var line : route) {
                String full = line.getString();
                String text = Panel.fit(font, full.replace('\n', ' '), available);
                g.drawString(font, text, left, y, host.tint(Panel.MUTED), false);
                if (!text.equals(full) && y >= top && y + Panel.LINE <= top + height && mouseY >= y
                        && mouseY < y + Panel.LINE && mouseX >= left && mouseX < left + available) {
                    routeHint = line;
                }
                y += Panel.LINE;
            }
        }
        if (home() && httpDestination != null) {
            g.drawString(font, Panel.fit(font, httpWarning().getString(), width - 2 * Panel.INSET + 1), left, y,
                    host.tint(Panel.WARN),
                    false);
            y += 12;
        }

        if (page == Page.ENDPOINT && warningRow >= 1 && warningRow + 12 + Panel.CONTROL <= height - 3
                && httpDestination != null) {
            var warning = httpWarning();
            int end = left + width - 2 * Panel.INSET - 4;
            int start = left + font.width(Component.translatable("atelier.api.endpoint")) + 15;
            String full = warning.getString();
            String text = Panel.fit(font, full, end - start);
            g.drawString(font, text, end - font.width(text), top + warningRow, host.tint(Panel.WARN), false);
            if (!text.equals(full) && mouseX >= start && mouseX <= end
                    && mouseY >= top + warningRow && mouseY < top + warningRow + 12) {
                Panel.tooltip(g, font, warning, mouseX, mouseY);
            }
        }

        Panel.paragraph(g, font, feedback(), left, y, width - 2 * Panel.INSET + 1, host.tint(Panel.RED));
        g.disableScissor();
        if (routeHint != null && !host.menuOpen()) {
            Panel.tooltip(g, font, routeHint, mouseX, mouseY);
        }
        if (limit > 0) {
            int yBar = top + 2 + scroll * (height - 20) / limit;
            g.fill(left + width - 15, yBar, left + width - 13, yBar + 16, host.tint(Panel.AQUA));
        }
    }

    private Component feedback() {
        return storageError && notice.getString().isEmpty() ? STORAGE_FAILED : notice;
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
        savedProfile = pendingProfile = null;
        baseline = List.of();
        liveApi = null;
        liveOptions = null;
        pendingBusy = startsFresh = false;
        route = List.of();
    }

}
