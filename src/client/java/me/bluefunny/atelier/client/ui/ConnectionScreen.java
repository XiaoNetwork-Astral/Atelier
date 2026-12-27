package me.bluefunny.atelier.client.ui;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.function.Supplier;
import java.util.stream.IntStream;

import com.google.gson.JsonObject;

import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import me.bluefunny.atelier.bridge.PromptHook;
import me.bluefunny.atelier.client.Anchors.Permission;
import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.AtelierSession;
import me.bluefunny.atelier.client.AtelierSession.Mode;
import me.bluefunny.atelier.protocol.CodexThreads;
import me.bluefunny.atelier.protocol.ModelChoice;

public final class ConnectionScreen extends Window {
    private final AtelierSession session;
    private Workspace draft;
    private ApiScreen apiEditor;
    private McpScreen mcpEditor;

    void advanced() {
        show(View.ADVANCED);
    }

    private boolean formHome() {
        return form == null || form instanceof ApiScreen api && api.home() || form instanceof McpScreen;
    }

    private Integer draftLimit;
    private JsonObject draftScratch;
    private boolean nbtConfigure;
    private boolean nbtAcknowledged;
    private boolean nbtAccepted;

    private void scratchPermissions(JsonObject result) {
        nbtConfigure = result.has("nbtConfigure") && result.get("nbtConfigure").getAsBoolean();
        nbtAcknowledged = result.has("nbtAcknowledged") && result.get("nbtAcknowledged").getAsBoolean();
    }

    private Panel.Action resetButton;
    private Component status = Component.empty();
    private int statusColor;
    private long savedAt;

    void saveFailure() {
        status = Component.translatable("atelier.settings.failed");
        statusColor = Panel.RED;
    }

    private int bottom;
    private final Path registrationDirectory;

    Workspace preferences() {
        return draft;
    }

    private boolean changed() {
        return draft.modified() || draftLimit != null || draftScratch != null
                || apiEditor != null && apiEditor.modified() || mcpEditor != null && mcpEditor.modified();
    }

    boolean saving() {
        return saving;
    }

    void guard(Runnable action) {
        if (saving) {
            return;
        }
        if (!changed()) {
            action.run();
            return;
        }

        switchTo(new SettingsPrompt(this, () -> save(action), () -> {
            restoreSettings();
            action.run();
        }));
    }

    private void restoreSettings() {
        draft = session.workspace().edit();
        draftLimit = null;
        draftScratch = null;
        nbtAccepted = false;
        if (form instanceof SubscriptionScreen subscription) {
            subscription.reset();
        }

        if (apiEditor != null) {
            apiEditor.reset();
        }
        if (mcpEditor != null) {
            mcpEditor.reset();
        }

        checked = false;
        status = Component.empty();
        statusColor = 0;
        rebuildWidgets();
    }

    void showApiError(ApiScreen editor) {
        saveFailure();
        if (editor != form) {
            page = 0;
            view = View.HOME;
            edit(editor);
        }
    }

    void applySettings(boolean close) {
        save(close ? this::exit : () -> {
        });
    }

    private void save(Runnable done) {
        if (saving) {
            return;
        }
        // A saved profile can be reconnected from the API page without touching a field.
        if (apiEditor != null && (apiEditor.modified() || form == apiEditor && session.activeMode() == null)) {
            apiEditor.apply(() -> commitPreferences(done));
        } else {
            commitPreferences(done);
        }
    }

    private void commitPreferences(Runnable done) {
        if (mcpEditor != null && !mcpEditor.apply()) {
            saveFailure();
            page = 0;
            show(View.HOME);
            mcpEditor.manage();
            return;
        }

        try {
            session.workspace().apply(draft);
        } catch (IOException | RuntimeException failed) {
            failedSave("atelier.settings.failed");
            return;
        }
        if (draftLimit != null) {
            var args = new JsonObject();
            args.addProperty("op", "save");
            args.addProperty("selectionLimit", draftLimit);
            args.addProperty("revision", selectionRevision);
            saving = true;
            rebuildWidgets();
            AtelierClient.management(args)
                    .whenComplete((result, error) -> minecraft.execute(() -> {
                        saving = false;
                        if (!present()) {
                            return;
                        }

                        if (error != null || result == null || !result.has("selectionLimit") || !result.has("revision")
                                || result.get("selectionLimit").getAsInt() != draftLimit) {
                            refreshSettings(false, true);
                            return;
                        }

                        selectionLimit = draftLimit;
                        draftLimit = null;
                        selectionRevision = result.get("revision").getAsInt();
                        commitScratch(done);
                    }));
        } else {
            commitScratch(done);
        }
    }

    private void commitScratch(Runnable done) {
        if (draftScratch == null) {
            saved(done);
            return;
        }

        var args = draftScratch.deepCopy();
        if (nbtAccepted && draftScratch.has("nbtEdit") && draftScratch.get("nbtEdit").getAsBoolean()) {
            args.addProperty("acceptNbtRisk", true);
        }
        args.addProperty("revision", scratchRevision);
        args.addProperty("op", "save");
        saving = true;
        rebuildWidgets();
        AtelierClient.scratch(args)
                .whenComplete((result, error) -> minecraft.execute(() -> {
                    saving = false;
                    if (!present()) {
                        return;
                    }
                    if (error != null || result == null || !result.has("limits") || !result.has("revision") ||
                            !result.getAsJsonObject("limits").equals(draftScratch)) {
                        refreshSettings(true, true);
                        return;
                    }

                    scratchPermissions(result);
                    scratch = result.getAsJsonObject("limits");
                    scratchRevision = result.get("revision").getAsInt();
                    draftScratch = null;
                    nbtAccepted = false;
                    saved(done);
                }));
    }

    // A permission change does not advance the settings revision. Keep edits to unrelated fields.
    private boolean discardRevoked(boolean areas, JsonObject current) {
        if (current.has("allowed") && !current.get("allowed").getAsBoolean()) {
            if (!areas) {
                boolean edited = draftLimit != null;
                draftLimit = null;
                selectionLimit = -1;
                return edited;
            }

            boolean edited = draftScratch != null;
            draftScratch = null;
            scratch = null;
            nbtConfigure = false;
            nbtAccepted = false;
            return edited;
        }
        if (!areas || !current.has("limits") || !current.has("revision")
                || current.get("revision").getAsInt() < scratchRevision) {
            return false;
        }

        scratchPermissions(current);
        if (nbtConfigure) {
            return false;
        }

        nbtAccepted = false;
        if (draftScratch == null || draftScratch.get("nbtEdit").equals(scratch.get("nbtEdit"))) {
            return false;
        }

        draftScratch.add("nbtEdit", scratch.get("nbtEdit"));
        if (draftScratch.equals(scratch)) {
            draftScratch = null;
        }

        return true;
    }

    // On a rejected save, rebase only edited fields. The player must review and retry the write.
    private void refreshSettings(boolean areas, boolean rejected) {
        if (rejected) {
            saving = true;
        }

        var query = new JsonObject();
        query.addProperty("op", "get");
        var request = areas ? AtelierClient.scratch(query) : AtelierClient.management(query);
        request.whenComplete((current, error) -> minecraft.execute(() -> {
            if (rejected) {
                saving = false;
            }
            if (!present() || saving) {
                return;
            }
            if (!rejected && (minecraft.gui.screen() != this || menuOpen())) {
                checked = false;
                return;
            }
            if (error != null || current == null) {
                if (rejected) {
                    failedSave("atelier.settings.failed");
                }
                return;
            }

            boolean hadScratch = scratch != null;
            boolean hadNbt = nbtConfigure;
            int prior = selectionLimit;
            int revision = scratchRevision;
            boolean revoked = discardRevoked(areas, current);
            boolean conflict = syncSettings(areas, current, rejected);
            if (view == View.ADMIN && !canConfigureServer()) {
                onClose();
            }
            if (revoked) {
                failedSave("atelier.settings.revoked");
            } else if (rejected) {
                failedSave(conflict ? "atelier.settings.conflict" : "atelier.settings.failed");
            } else if (adminPage() && (prior != selectionLimit || hadScratch != (scratch != null)
                    || hadNbt != nbtConfigure || revision != scratchRevision)) {
                rebuildWidgets();
            }
        }));
    }

    private boolean syncSettings(boolean areas, JsonObject current, boolean rejected) {
        if (!current.has("revision")) {
            return false;
        }

        int revision = current.get("revision").getAsInt();
        if (!areas && current.has("selectionLimit") && revision >= selectionRevision
                && (draftLimit == null || rejected && revision > selectionRevision)) {
            selectionLimit = current.get("selectionLimit").getAsInt();
            selectionRevision = revision;
            if (draftLimit != null && draftLimit == selectionLimit) {
                draftLimit = null;
            }
            return true;
        }
        if (!areas || !current.has("limits") || revision < scratchRevision
                || scratch != null && revision == scratchRevision || draftScratch != null && !rejected) {
            return false;
        }

        var updated = current.getAsJsonObject("limits");
        if (draftScratch != null) {
            var merged = updated.deepCopy();
            draftScratch.entrySet().forEach(entry -> {
                if (!entry.getValue().equals(scratch.get(entry.getKey()))) {
                    merged.add(entry.getKey(), entry.getValue());
                }
            });
            draftScratch = merged.equals(updated) ? null : merged;
        }

        scratch = updated;
        scratchRevision = revision;
        return true;
    }

    private void failedSave(String key) {
        status = Component.translatable(key);
        statusColor = Panel.RED;
        checked = false;
        rebuildWidgets();
    }

    private void saved(Runnable done) {
        status = Component.translatable("atelier.applied");
        statusColor = Panel.GREEN;
        savedAt = System.nanoTime();
        active = session.activeMode();
        rebuildWidgets();
        done.run();
    }

    private void exit() {
        super.onClose();
    }

    private void footer() {
        int gap = Panel.GAP;
        int buttonWidth = Math.min(62, (w - rail - 2 * Panel.INSET - 2 * gap) / 3);
        int top = y + bottom + (Panel.FOOTER - Panel.CONTROL) / 2;
        int right = x + w - Panel.INSET;
        int start = right - 3 * buttonWidth - 2 * gap;
        resetButton = addRenderableWidget(Panel.button(start, top, buttonWidth,
                Component.translatable("atelier.settings.restore"), this::restoreSettings).quiet());
        resetButton.active = changed() && !saving;
        addRenderableWidget(Panel.button(start + buttonWidth + gap, top, buttonWidth,
                Component.translatable("atelier.apply"), () -> applySettings(false))).active = !saving;
        var save = Component.translatable("atelier.settings.save");
        if (font.width(save) + 10 > buttonWidth) {
            save = Component.translatable("atelier.settings.save_short");
        }

        addRenderableWidget(Panel.button(right - buttonWidth, top, buttonWidth, save,
                () -> applySettings(true)).primary()).active = !saving;
    }

    private void paintStatus(GuiGraphicsExtractor g, int mx, int my) {
        boolean failed = !saving && statusColor == Panel.RED;
        boolean dirty = !saving && !failed && changed();
        boolean success = !saving && !dirty && !failed && statusColor == Panel.GREEN;
        if (success && System.nanoTime() - savedAt > 5_000_000_000L) {
            return;
        }

        Component message = saving
                ? Component.translatable("atelier.settings.saving")
                : dirty ? Component.translatable("atelier.settings.dirty") : status;
        if (message.getString().isBlank()) {
            return;
        }

        int bg = success ? 0xff183a38 : failed ? 0xff402832 : 0xff223d4b;
        int ink = success ? 0xff93eac0 : failed ? 0xffffa4a8 : Panel.MUTED;
        var icon = success ? Panel.Icon.CHECK : failed ? Panel.Icon.CLOSE : null;
        int iconSpan = icon == null ? 0 : 14;
        var text = message.getString();
        int split = text.indexOf('\n');
        String title = split < 0 ? text : text.substring(0, split);
        String detail = split < 0 ? "" : text.substring(split + 1);
        int available = rail - 16;
        String caption = Panel.fit(font, title, available - iconSpan);
        String action = Panel.fit(font, detail, available);
        int content = font.width(caption) + iconSpan;
        int center = x + (rail + 2) / 2;
        int middle = y + bottom + Panel.FOOTER / 2;
        int start = center - content / 2;
        int half = (Math.max(content, font.width(action)) + 13) / 2;
        int rise = action.isEmpty() ? 0 : 5;
        Panel.Shape.ROUND.fill(g, center - half, middle - 8 - rise, half * 2, 16 + 2 * rise, tint(bg));
        if (icon != null) {
            icon.draw(g, start + 5, middle - rise, tint(ink));
        }

        g.text(font, caption, start + iconSpan, middle - 4 - rise, tint(ink), false);
        if (!action.isEmpty()) {
            g.text(font, action, center - font.width(action) / 2, middle - 4 + rise, tint(ink), false);
        }
        if (Math.abs(mx - center) <= half && Math.abs(my - middle) <= 8 + rise
                && (!caption.equals(title) || !action.equals(detail))) {
            Panel.tooltip(g, font, message, mx, my);
        }
    }

    private final Path packagedJar;
    private Component notice = Component.empty();
    private boolean signingOut;
    ConnectionForm form;
    private boolean includeHeading;

    void modes() {
        show(View.MODES);
    }

    void apiChanged() {
        if (apiEditor != null) {
            apiEditor.dispose();
        }
        apiEditor = null;
        form = null;
        show(View.HOME);
    }

    void transition(boolean heading) {
        includeHeading = heading;
        refreshContent();
    }

    <T extends AbstractWidget> T control(T widget) {
        if (widget instanceof Panel.Field field) {
            field.onCanvas();
        }
        return addRenderableWidget(widget);
    }

    void focusField(AbstractWidget widget) {
        setInitialFocus(widget);
    }

    void refreshForm() {
        rebuildWidgets();
    }

    void edit(ConnectionForm next) {
        leaveForm();
        if (next instanceof ApiScreen api) {
            if (apiEditor != null && apiEditor != api) {
                apiEditor.dispose();
            }

            apiEditor = api;
        }
        form = next;
        scroll = limit = 0;
        transition(true);
        rebuildWidgets();
    }

    @Override
    protected void dispose() {
        leaveForm();
        if (apiEditor != null) {
            apiEditor.dispose();
        }

        apiEditor = null;
        if (mcpEditor != null) {
            mcpEditor.dispose();
        }
        mcpEditor = null;
    }

    private void leaveForm() {
        if (form != null && form != apiEditor && form != mcpEditor) {
            form.dispose();
        }
        if (form != null && form == apiEditor) {
            apiEditor.homePage();
        }

        form = null;
    }

    private int x;
    private int y;
    private int w;
    private int h;
    private int rail;
    private int page;
    private int scroll;
    private int limit;
    private Mode active;
    private Mode pending;
    private boolean resetRules;
    private static final Panel.Icon[] SECTION_ICONS = {Panel.Icon.LINK, Panel.Icon.BOX, Panel.Icon.CHAT,
            Panel.Icon.BUILD, Panel.Icon.LAYERS};
    private final String[] sections = {"atelier.tab.ai", "atelier.selections", "atelier.tab.chat", "atelier.rules.tab",
            "atelier.scratch.tab"};
    private JsonObject scratch;
    private int scratchRevision;
    private boolean checked;
    private boolean saving;
    private long nextPermission;
    private int selectionLimit = -1;
    private int selectionRevision;

    boolean canConfigureServer() {
        return selectionLimit >= 0 || scratch != null;
    }

    void openAdmin() {
        show(View.ADMIN);
    }

    private boolean adminPage() {
        return view == View.ADVANCED || view == View.ADMIN || form instanceof ApiScreen api && api.advanced();
    }

    private void adminSettings() {
        if (selectionLimit >= 0) {
            selectionSetting();
        }
        if (scratch != null) {
            scratchSetting("perPlayer", 0, 20);
            scratchNumber("lifetimeMinutes", false);
            scratchNumber("requestsPer100Ticks", false);
            scratchNumber("maxEdge", true);
            scratchNumber("maxVolume", true);
            scratchNumber("maxDiskMiB", false);
            scratchNumber("maxUpdates", false);
            scratchSetting("cpuMillis", 1, 50);
            if (nbtConfigure) {
                nbtSetting();
            }
        }
    }

    private void selectionSetting() {
        var labels = IntStream.rangeClosed(0, 256)
                .mapToObj(n -> (Component) Component.literal(Integer.toString(n))).toList();
        int current = draftLimit == null ? selectionLimit : draftLimit;
        addRow(Panel.action(Component.translatable("atelier.management.limit"),
                source -> choices(source, labels, current, next -> draftLimit = next == selectionLimit ? null : next))
                .value(Integer.toString(current)).aligned().dropdown()).active &= !saving;
    }

    private void permission() {
        if (minecraft.level == null || minecraft.player == null) {
            return;
        }
        if (saving || menuOpen() || checked && System.nanoTime() < nextPermission) {
            return;
        }

        checked = true;
        nextPermission = System.nanoTime() + 5_000_000_000L;
        refreshSettings(false, false);
        refreshSettings(true, false);
    }

    private void scratchSetting(String field, int min, int max) {
        int value = (draftScratch == null ? scratch : draftScratch).get(field).getAsInt();
        var labels = IntStream.rangeClosed(min, max)
                .mapToObj(n -> (Component) Component.literal(Integer.toString(n))).toList();
        addRow(Panel.action(Component.translatable("atelier.scratch." + field),
                source -> choices(source, labels, value - min, i -> {
                    if (min + i != value) {
                        saveScratch(field, min + i);
                    }
                })).value(Integer.toString(value)).aligned().dropdown()).active &= !saving;
    }

    private void scratchNumber(String key, boolean optional) {
        if (!scratch.has(key)) {
            return;
        }
        long value = (draftScratch == null ? scratch : draftScratch).get(key).getAsLong();
        var title = Component.translatable("atelier.scratch." + key);
        var label = optional && value == 0
                ? Component.translatable("atelier.scratch.unlimited").getString()
                : Long.toString(value);
        long max = key.equals("maxVolume") ? Long.MAX_VALUE : Integer.MAX_VALUE;
        addRow(Panel.action(title, source -> open(new ScratchNumber(this, title, value, optional, max, next -> {
            saveScratch(key, next);
            rebuildWidgets();
        }))).value(label).aligned().arrow()).active &= !saving;
    }

    private void nbtSetting() {
        boolean enabled = (draftScratch == null ? scratch : draftScratch).get("nbtEdit").getAsBoolean();
        Runnable change = () -> {
            if (saving || scratch == null || !nbtConfigure) {
                return;
            }
            if (draftScratch == null) {
                draftScratch = scratch.deepCopy();
            }

            draftScratch.addProperty("nbtEdit", !enabled);
            if (draftScratch.equals(scratch)) {
                draftScratch = null;
            }
            rebuildWidgets();
        };
        option("atelier.scratch.nbtEdit", () -> {
            if (enabled || nbtAcknowledged || nbtAccepted) {
                change.run();
            } else {
                switchTo(new SettingsPrompt(this, () -> {
                    nbtAccepted = true;
                    change.run();
                }));
            }
        }).toggle(enabled).active &= !saving;
    }

    private void saveScratch(String field, long value) {
        if (saving || scratch == null) {
            return;
        }
        if (draftScratch == null) {
            draftScratch = scratch.deepCopy();
        }

        draftScratch.addProperty(field, value);
        if (draftScratch.equals(scratch)) {
            draftScratch = null;
        }
    }

    public ConnectionScreen(Screen parent, AtelierSession session) {
        this(parent, session, null, null);
    }

    ConnectionScreen(Screen parent, AtelierSession session, Path registrationDirectory, Path packagedJar) {
        super(Component.translatable("screen.atelier.connections"), parent);
        this.session = session.rootSession();
        this.draft = this.session.workspace().edit();
        this.registrationDirectory = registrationDirectory;
        this.packagedJar = packagedJar;
    }

    private enum View {
        HOME,
        MODES,
        HARNESS,
        EXPERIMENTAL,
        ADVANCED,
        ADMIN,
        AGENTS,
        MODELS
    }

    private View view = View.HOME;
    private int row;
    private int catalogRevision;
    private String effortHint = "";
    private String speedHint = "";
    private int usageY;
    private int messageColor = Panel.MUTED;

    @Override
    protected void positioned(int left, int top) {
        x = left;
        y = top;
        if (form != null) {
            form.positioned(x + rail + 1, y + 31);
        }
    }

    private void show(View target) {
        if (view != target || form != null) {
            transition(true);
        }
        leaveForm();
        view = target;
        pending = null;
        scroll = 0;
        notice = Component.empty();
        messageColor = Panel.MUTED;
        rebuildWidgets();
    }

    @Override
    protected void init() {
        layoutControls();
        if (saving) {
            setFocused(null);
            for (var child : children()) {
                if (child instanceof AbstractWidget widget) {
                    widget.active = false;
                }
            }
        }
    }

    private void layoutControls() {
        w = Math.min(width - 16, Math.clamp(width * 2 / 5, 320, 348));
        h = Math.min(height - 14, Math.clamp(height * 2 / 5, 196, 210));
        bottom = h - Panel.FOOTER;
        place(w, h);
        rail = Math.clamp(w / 4, 86, 92);
        active = session.activeMode();
        if (active != null) {
            session.workspace().mode = active;
        }

        addRenderableWidget(
                Panel.icon(x + w - Panel.ICON_END, y + Panel.HEADER_Y, "screen.atelier.close", Panel.Icon.CLOSE,
                        () -> guard(this::exit)));
        if (form == null && view == View.HOME && page == 0 && session.workspace().mode == Mode.API) {
            form = apiEditor == null ? (apiEditor = new ApiScreen(this, session)) : apiEditor;
        }

        if (form == null && view == View.HOME && page == 0 && session.workspace().mode == Mode.MCP) {
            form = mcpEditor == null ? (mcpEditor = new McpScreen(this, session)) : mcpEditor;
        }
        footer();
        if (view != View.HOME || !formHome()) {
            addRenderableWidget(
                    Panel.icon(x + rail + 6, y + Panel.HEADER_Y, "gui.back", Panel.Icon.BACK, this::onClose));
        }

        int step = Math.min(Panel.STEP, (bottom - 36) / sections.length);
        int tabHeight = step - Panel.GAP;
        boolean icons = Arrays.stream(sections)
                .allMatch(key -> font.width(Component.translatable(key)) <= rail - 47);
        for (int i = 0; i < sections.length; i++) {
            int tab = i;
            addRenderableWidget(
                    Panel.button(x + 7, y + 36 + i * step, rail - 12, Component.translatable(sections[i]), () -> {
                        if (page != tab) {
                            transition(true);
                        }

                        resetRules = false;
                        page = tab;
                        show(View.HOME);
                    }).bounds(x + 7, y + 36 + i * step, rail - 12, tabHeight)
                            .navigation(icons ? SECTION_ICONS[i] : null).selected(i == page));
        }

        if (form != null) {
            form.width = w - rail - 1;
            form.height = bottom - 32;
            form.positioned(x + rail + 1, y + 31);
            form.init();
            return;
        }

        row = 36 - scroll;
        if (page == 0) {
            ai();
        } else if (page == 1) {
            option("atelier.manage", () -> open(new SelectionScreen(this, session.anchors(), null))).arrow();
            toggle("hideRegions", "atelier.display", true);
            toggle("hideCards", "atelier.display.cards", true);
            toggle("throughBlocks", "atelier.through", false);
            var design = session.conversations().active().design();
            option("atelier.display.projection", () -> {
                draft.projectionVisible(!draft.showProjection());
                rebuildWidgets();
            }).toggle(!design.automatic() && draft.showProjection()).active = !design.automatic();
            defaultAccess(false);
            defaultAccess(true);
            toggle("chatInF1", "atelier.display.f1", false);

            var counts = IntStream.rangeClosed(1, 8)
                    .mapToObj(i -> (Component) Component.literal(Integer.toString(i))).toList();
            int count = draft.toastLimit();
            addRow(Panel
                    .action(Component.translatable("atelier.display.toasts"),
                            source -> choices(source, counts, count - 1, i -> draft.toastLimit(i + 1)))
                    .value(Integer.toString(count)).aligned().dropdown());
        } else if (page == 4) {
            option("atelier.scratch.manage", () -> open(new ScratchScreen(this))).arrow();
        } else if (page == 3) {
            option("atelier.rules.manage", () -> {
                resetRules = false;
                open(new PlacementScreen(this, session.presets()));
            }).arrow();
            option(resetRules ? "atelier.rules.confirm" : "atelier.rules.reset", () -> {
                boolean reset = resetRules || Minecraft.getInstance().hasShiftDown();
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
                if (chat != null) {
                    chat.reset();
                }

                notice = Component.translatable("atelier.restored");
                messageColor = Panel.GREEN;
                rebuildWidgets();
            });
        }

        limit = Math.max(0, row + scroll + font.split(notice, w - rail - 28).size() * Panel.LINE + 8 - bottom);
        if (scroll > limit) {
            scroll = limit;
            rebuildWidgets();
        }
    }

    private void agentLimit(boolean depth) {
        var levels = IntStream.rangeClosed(0, depth ? 8 : 16)
                .mapToObj(i -> (Component) Component.literal(Integer.toString(i))).toList();
        int current = draft.limit(depth);
        addRow(Panel
                .action(Component.translatable(depth ? "atelier.agent.depth" : "atelier.agent.count"),
                        source -> choices(source, levels, current, value -> draft.limit(depth, value)))
                .value(Integer.toString(current)).aligned().dropdown());
    }

    private void defaultAccess(boolean ai) {
        var current = draft.defaultPermission(ai);
        var values = ai ? List.of(Permission.READ, Permission.WRITE) : List.of(Permission.values());
        addRow(Panel.action(Component.translatable(ai ? "atelier.default.ai" : "atelier.default.player"),
                source -> choices(source, values.stream().map(p -> (Component) Component.translatable(p.key)).toList(),
                        values.indexOf(current), i -> draft.defaultPermission(ai, values.get(i))))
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
                if (mode == Mode.SUBSCRIPTION && session.subscriptionAccount() != null) {
                    option("atelier.subscription.account", () -> {
                    }).value(session.subscriptionAccount()).active = false;
                    option("atelier.subscription.sign_out", () -> guard(this::signOut)).danger(true);
                    option("atelier.model.settings", () -> configure(mode)).arrow();
                } else if (active == null) {
                    if (mode == Mode.CODEX) {
                        if (session.connectionFailure() != null) {
                            notice = Component.translatable(session.connectionFailure());
                            messageColor = Panel.RED;
                        }

                        option("atelier.codex.retry", this::codex);
                        if (session.missingThread()) {
                            option("atelier.conversation.new", () -> {
                                session.conversations().newAfterMissing();
                                startCodex("");
                            });
                        }
                    } else {
                        option("atelier.configure", () -> configure(mode)).arrow();
                    }
                } else {
                    if (mode == Mode.CODEX && session.codexModels() != null) {
                        option("atelier.model.settings", () -> show(View.MODELS)).arrow();
                    }

                    if (mode == Mode.CLAUDE) {
                        addRow(copyConfig(session, false, this::jar).aligned());
                        addRow(Panel.copy("atelier.hook.claude", () -> promptHook(session)).aligned());
                    }
                    option("atelier.disconnect", () -> guard(() -> {
                        session.disconnect();
                        show(View.HOME);
                    })).danger(true);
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
            case MODELS -> codexSettings();
            case HARNESS -> {
                choice(Mode.CODEX);
                choice(Mode.CLAUDE);
            }

            case AGENTS -> {
                agentLimit(false);
                agentLimit(true);
            }
            case ADMIN -> adminSettings();
            case ADVANCED -> {
                option("atelier.agent.settings", () -> show(View.AGENTS)).arrow();
                if (canConfigureServer()) {
                    option("atelier.settings.admin", this::openAdmin).arrow();
                }
                if (mode == null) {
                    return;
                }

                switch (mode) {
                    case MCP -> {
                        var hook = addRow(Panel.copy("atelier.hook.copy", () -> promptHook(session)).aligned());
                        hook.active &= active == Mode.MCP;
                    }

                    case SUBSCRIPTION, CODEX -> {
                        int selected = draft.imagePolicy(mode);
                        var options = CodexScreen.images();
                        addRow(Panel.action(Component.translatable("atelier.api.send"),
                                b -> choices(b, options, selected, i -> draft.imagePolicy(mode, i)))
                                .aligned().dropdown().value(options.get(selected).getString()));
                    }
                }
            }
        }
    }

    private void codexSettings() {
        var settings = session.codexModels();
        if (settings == null) {
            return;
        }

        catalogRevision = settings.revision();
        var items = settings.catalog();
        var defaults = draft.defaults(Mode.CODEX, settings.model(), settings.effort());
        var current = items.stream().filter(item -> item.id().equals(defaults.model())).findFirst().orElse(null);
        String auto = Component.translatable("atelier.model.auto").getString();
        var model = addRow(Panel.action(Component.translatable("atelier.model"),
                source -> choices(source,
                        items.stream().map(choice -> (Component) Component.literal(choice.display())).toList(),
                        current == null ? -1 : items.indexOf(current), i -> {
                            var target = items.get(i);
                            if (target != current) {
                                draft.remember(Mode.CODEX, target.id(), target.defaultEffort());
                                draft.codexTier("");
                            }
                        }))
                .aligned().dropdown()
                .value(current != null
                        ? current.display()
                        : defaults.model().isEmpty() ? auto : defaults.model().toLowerCase(Locale.ROOT)));
        model.active &= !items.isEmpty() && !settings.loading();

        var efforts = current == null ? List.<String>of() : current.efforts();
        var level = addRow(Panel
                .action(Component.translatable("atelier.effort"),
                        source -> choices(source, efforts.stream().map(Panel::level).toList(),
                                efforts.indexOf(defaults.effort()),
                                i -> draft.remember(Mode.CODEX, current.id(), efforts.get(i))))
                .aligned().dropdown()
                .value(Panel.level(defaults.effort()).getString()));
        level.active &= !efforts.isEmpty() && !settings.loading();
        effortHint = current == null ? "" : current.effortHint(defaults.effort());
        var tiers = new ArrayList<ModelChoice.Tier>();
        tiers.add(new ModelChoice.Tier("", auto));
        if (current != null) {
            tiers.addAll(current.tiers());
        }

        int selected = IntStream.range(0, tiers.size())
                .filter(i -> tiers.get(i).id().equals(draft.codexTier())).findFirst().orElse(0);
        var service = addRow(Panel.action(Component.translatable("atelier.service_tier"),
                b -> choices(b, tiers.stream().map(t -> (Component) Component.literal(t.display())).toList(), selected,
                        i -> draft.codexTier(tiers.get(i).id())))
                .aligned().dropdown().value(tiers.get(selected).display()));
        service.active &= current != null && !settings.loading();
        speedHint = current == null ? "" : current.speedHint(draft.codexTier());
        usageY = row - 2;
        if (!effortHint.isEmpty()) {
            row += 11;
        }

        if (!speedHint.isEmpty()) {
            row += 11;
        }
        reload(model, "atelier.subscription.reload_models", settings.loading());
        reload(level, "atelier.reload_effort", settings.loading());
        reload(service, "atelier.reload_tier", settings.loading());
        notice = settings.loading()
                ? Component.translatable("atelier.subscription.loading_models")
                : items.isEmpty() ? Component.translatable("atelier.subscription.models_failed") : Component.empty();
        messageColor = items.isEmpty() && !settings.loading() ? Panel.RED : Panel.MUTED;
    }

    private void reload(Panel.Action row, String label, boolean loading) {
        row.setWidth(row.getWidth() - Panel.STEP);
        var icon = addRenderableWidget(Panel.icon(row.getX() + row.getWidth() + Panel.GAP, row.getY(), label,
                Panel.Icon.REFRESH, session::refreshModels));
        icon.visible = row.visible;
        icon.active = row.visible && !loading;
    }

    private void choice(Mode mode) {
        boolean confirming = pending == mode;
        option(confirming ? "atelier.confirm_switch" : mode.label, () -> guard(() -> {
            if (session.activeMode() == mode || mode == Mode.SUBSCRIPTION && session.subscriptionLogin() != null) {
                show(View.HOME);
                return;
            }
            if (session.connected() || session.connecting() || session.connectionFailure() != null
                    || session.subscriptionLogin() != null) {
                if (!confirming && !Minecraft.getInstance().hasShiftDown()
                        && (session.ready() || session.busy() || !session.localMcp())) {
                    pending = mode;
                    rebuildWidgets();
                    return;
                }

                session.disconnect();
            }
            session.workspace().selectMode(mode);
            if (apiEditor != null) {
                apiEditor.dispose();
            }

            apiEditor = null;
            if (mcpEditor != null) {
                mcpEditor.dispose();
            }
            mcpEditor = null;
            draft = session.workspace().edit();
            show(View.HOME);
            configure(mode);
        })).selected(mode == session.workspace().mode).danger(confirming).confirm(confirming);
    }

    private void configure(Mode mode) {
        switch (mode) {
            case API, MCP -> {
            }
            case SUBSCRIPTION -> edit(registrationDirectory == null
                    ? new SubscriptionScreen(this, session)
                    : new SubscriptionScreen(this, session, registrationDirectory));
            case CODEX -> codex();
            case CLAUDE -> openChannel(true);
        }
    }

    private void toggle(String key, String label, boolean inverted) {
        boolean value = draft.flag(key);
        option(label, () -> {
            draft.set(key, !value);
            notice = Component.empty();
            rebuildWidgets();
        }).toggle(value != inverted);
    }

    private Panel.Action option(String key, Runnable run) {
        return addRow(Panel.button(0, 0, 0, Component.translatable(key), run).aligned());
    }

    private Panel.Action addRow(Panel.Action button) {
        addRenderableWidget(button.bounds(x + rail + Panel.INSET, y + row, w - rail - 2 * Panel.INSET, Panel.CONTROL));
        button.visible = row >= 33 && row + Panel.CONTROL <= bottom - 5;
        button.active = button.visible && !signingOut;
        row += Panel.STEP;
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
        if (path == null || session.connected()) {
            return;
        }

        notice = Component.translatable("atelier.codex.connecting");
        messageColor = Panel.MUTED;
        try {
            CodexScreen.connect(session, thread, path)
                    .whenComplete((id, failure) -> {
                        if (!present()) {
                            return;
                        }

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

    Path jar() {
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

    static Panel.Action copyConfig(AtelierSession session, boolean http, Supplier<Path> path) {
        return Panel.copy(http ? "atelier.http.copy" : "atelier.copy", () -> {
            var servers = new JsonObject();
            servers.add("atelier", http
                    ? session.http().configuration()
                    : CodexThreads.launcher(Objects.requireNonNull(path.get()), session.descriptor()));
            var config = new JsonObject();
            config.add("mcpServers", servers);
            return config.toString();
        });
    }

    static String promptHook(AtelierSession session) {
        return PromptHook.configuration(
                Objects.requireNonNull(installedJar()), session.hookDescriptor()).toString();
    }

    @Override
    protected void update() {
        permission();
        if (resetButton != null && !menuOpen()) {
            resetButton.active = changed() && !saving;
        }

        if (!menuOpen() && view == View.MODELS && session.codexModels() != null
                && catalogRevision != session.codexModels().revision()) {
            rebuildWidgets();
        }
        if (active != session.activeMode()) {
            if (form instanceof ApiScreen || view == View.MODELS) {
                show(View.HOME);
                return;
            }
            if (view == View.ADVANCED) {
                view = View.HOME;
            }

            pending = null;
            scroll = 0;
            rebuildWidgets();
        }
    }

    @Override
    protected void paint(GuiGraphicsExtractor g, int mx, int my, float delta) {
        frame(g, x, y, w, h, opacity);
        g.fill(x + rail, y + Panel.INSET, x + rail + 1, y + bottom - Panel.GAP, tint(Panel.DIVIDER));
        Panel.Icon.GEAR.draw(g, x + 19, y + 15, tint(Panel.MUTED));
        g.text(font, Component.translatable("atelier.settings"), x + 32, y + 11, tint(Panel.INK), false);
        String heading = switch (view) {
            case HOME -> sections[page];
            case MODES -> "atelier.modes";
            case HARNESS -> "atelier.harness";
            case EXPERIMENTAL -> "atelier.experimental";
            case MODELS -> "atelier.model.settings";
            case ADVANCED -> "atelier.advanced";
            case ADMIN -> "atelier.settings.admin";
            case AGENTS -> "atelier.agent.settings";
        };

        int start = x + rail + (view == View.HOME && formHome() ? 19 : 30);
        String badge = page == 0 ? Component.translatable(session.connectionKey()).getString() : "";
        var label = form == null ? Component.translatable(heading) : form.title;
        int edge = x + w - 34;
        boolean compact = !badge.isEmpty() && font.width(label) + 15 + font.width(badge) > edge - start;
        int end = edge - (compact ? 0 : font.width(badge));
        if (!badge.isEmpty()) {
            Panel.Shape.DOT.fill(g, end - 9, y + 13, 4, 4, tint(Panel.connectionColor(session)));
        }

        String text = Panel.fit(font, label.getString(), end - start - (badge.isEmpty() ? 0 : 15));
        g.text(font, text, start, y + 11, tint(Panel.ON_SELECTED), false);
        if (!compact) {
            g.text(font, badge, end, y + 11, tint(Panel.MUTED), false);
        }

        if (!menuOpen() && my >= y && my < y + Panel.HEADER) {
            if (compact && mx >= end - 14 && mx < end + 3) {
                hover(Component.literal(badge), mx, my);
            } else if (mx >= start && mx < start + font.width(text) && !text.equals(label.getString())) {
                hover(label, mx, my);
            }
        }

        if (form != null) {
            form.paint(g, mx, my, delta);
        } else {
            g.enableScissor(x + rail, y + 32, x + w, y + bottom - 4);
            if (view == View.MODELS) {
                CodexScreen.warnings(g, font, effortHint, speedHint, x + rail + 19, y + usageY, w - rail - 38, opacity);
            }

            Panel.paragraph(g, font, notice, x + rail + 13, y + row, w - rail - 28, tint(messageColor));
            g.disableScissor();
            if (limit > 0) {
                int bar = y + 34 + scroll * (bottom - 57) / limit;
                g.fill(x + w - 6, bar, x + w - 4, bar + 16, tint(Panel.AQUA));
            }
        }

        paintStatus(g, mx, my);
        widgets(g, mx, my, delta);
        int begin = includeHeading ? 1 : 30;
        paintRefresh(g, x + rail + 1, y + begin, w - rail - 1, bottom - begin);
    }

    @Override
    protected boolean scroll(double mx, double my, double dx, double dy) {
        if (saving) {
            return true;
        }
        if (form != null) {
            return form.scroll(mx, my, dx, dy);
        }

        int next = Math.clamp(scroll - 12 * (int) Math.signum(dy), 0, limit);
        if (next != scroll) {
            scroll = next;
            rebuildWidgets();
        }

        return true;
    }

    @Override
    public void onClose() {
        if (saving || closeMenu()) {
            return;
        }
        if (form instanceof McpScreen) {
            guard(this::exit);
            return;
        }
        if (form instanceof ApiScreen api) {
            if (api.home()) {
                guard(this::exit);
            } else {
                api.back();
            }

            return;
        }
        if (form != null) {
            show(view);
            return;
        }
        if (view == View.ADMIN && apiEditor != null && session.workspace().mode == Mode.API) {
            // The API editor owns its advanced page and any unapplied profile fields.
            view = View.HOME;
            form = apiEditor;
            apiEditor.showAdvanced();
            return;
        }
        if (view != View.HOME) {
            show(view == View.AGENTS || view == View.ADMIN
                    ? View.ADVANCED
                    : view == View.HARNESS || view == View.EXPERIMENTAL ? View.MODES : View.HOME);
        } else {
            guard(this::exit);
        }
    }
}
