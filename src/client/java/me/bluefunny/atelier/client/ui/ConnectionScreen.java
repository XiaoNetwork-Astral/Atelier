package me.bluefunny.atelier.client.ui;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import java.util.stream.IntStream;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.network.chat.Component;

import me.bluefunny.atelier.bridge.PromptHook;
import me.bluefunny.atelier.client.Anchors.Permission;
import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.AtelierSession;
import me.bluefunny.atelier.client.AtelierSession.Mode;
import me.bluefunny.atelier.protocol.CodexThreads;
import me.bluefunny.atelier.protocol.ModelChoice;
import me.bluefunny.atelier.protocol.Values;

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
        scratchConfigurationUnavailable = "configuration_unavailable".equals(Values.text(result, "reason", ""));
        scratchDiskReviewRequired = Values.flag(result, "diskReviewRequired", false);
        scratchSizeReviewRequired = Values.flag(result, "sizeReviewRequired", false);
    }

    private static void exactChunkLimit(JsonObject result) {
        var limits = result.getAsJsonObject("limits");
        if (limits != null && limits.has("maxChunks")) {
            // Gson may compare mixed Number types as doubles, losing precision above 2^53.
            limits.addProperty("maxChunks", limits.get("maxChunks").getAsLong());
        }
    }

    private Panel.Action resetButton;
    private Panel.Action applyButton;
    private Panel.Action saveButton;
    private Panel.Action closeButton;
    private Component status = Component.empty();
    private Component serverFailure;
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

    void guard(Runnable action) {
        if (!writing.isEmpty()) {
            return;
        }
        if (!changed()) {
            action.run();
            return;
        }

        switchTo(new SettingsPrompt(this, () -> save(true, () -> guard(action)), () -> {
            restoreSettings();
            action.run();
        }));
    }

    private static boolean hasWork(AtelierSession target) {
        return target.stoppable() || target.waitingForPlayer()
                || target.runState() == AtelierSession.RunState.WORKING
                || target.chatApi() != null && target.apiInFlight();
    }

    private boolean interruptsWork() {
        return hasWork(session) || session.conversations().all().stream().anyMatch(ConnectionScreen::hasWork);
    }

    private void confirmInterruption(String actionKey, Runnable action) {
        if (interruptsWork()) {
            switchTo(new SettingsPrompt(this, actionKey, Component.translatable("atelier.settings.stop_work"),
                    actionKey, action));
        } else {
            action.run();
        }
    }

    void disconnect(Runnable done) {
        guard(() -> confirmInterruption("atelier.disconnect", () -> {
            session.disconnect();
            done.run();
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
        serverFailures.clear();
        serverFailure = null;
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
        save(false, close ? () -> guard(this::exit) : this::finishSubscriptionSave);
    }

    private boolean subscriptionHomeAfterSave;

    void subscriptionConnected() {
        if (!(form instanceof SubscriptionScreen) || session.activeMode() != Mode.SUBSCRIPTION || !session.ready()) {
            return;
        }

        subscriptionHomeAfterSave = true;
        if (commitPreferences()) {
            saved();
            finishSubscriptionSave();
        } else {
            rebuildWidgets();
        }
    }

    private void finishSubscriptionSave() {
        if (subscriptionHomeAfterSave) {
            subscriptionHomeAfterSave = false;
            if (session.activeMode() == Mode.SUBSCRIPTION && session.ready()) {
                show(View.HOME);
            }
        }
    }

    private boolean commitPreferences() {
        try {
            session.workspace().apply(draft);
            return true;
        } catch (IOException | RuntimeException failed) {
            failedSave("atelier.settings.failed");
            return false;
        }
    }

    private void save(boolean all, Runnable done) {
        boolean localChanges = draft.modified();
        if (localChanges && !commitPreferences()) {
            return;
        }

        boolean apiPage = apiEditor != null && form == apiEditor && apiEditor.profilePage();
        boolean applyApi = apiEditor != null && (all || apiPage) && apiEditor.modified();
        boolean reconnectApi = apiPage && !all && !localChanges && session.activeMode() == null
                && apiEditor.reconnectable();
        boolean applyMcp = mcpEditor != null && (all || form == mcpEditor) && mcpEditor.modified();
        Access target = serverPage();
        if (applyApi || reconnectApi) {
            apiEditor.apply(applied -> {
                if (commitPreferences()) {
                    finishSave(applyMcp, all, target, localChanges || applied, done);
                }
            });
        } else {
            finishSave(applyMcp, all, target, localChanges, done);
        }
    }

    private void finishSave(boolean applyMcp, boolean all, Access target, boolean changed, Runnable done) {
        if (applyMcp && !mcpEditor.apply()) {
            saveFailure();
            page = 0;
            show(View.HOME);
            mcpEditor.manage();
            return;
        }

        boolean scratchTarget = all || target == Access.SCRATCH;
        boolean sizeReview = scratchTarget && draftScratch != null && scratchSizeReviewRequired
                && !draftScratch.has("maxChunks");
        if (sizeReview) {
            updateServerFailure(Access.SCRATCH, Component.translatable("atelier.scratch.size_review"));
        }
        boolean selections = (all || target == Access.SELECTION) && canSave(Access.SELECTION);
        boolean areas = scratchTarget && canSave(Access.SCRATCH);
        if (selections || areas) {
            var originView = view;
            var originForm = form;
            int originPage = page;
            var receipt = commitServer(selections ? Access.SELECTION : Access.SCRATCH);
            if (selections && areas) {
                receipt = receipt.thenCombine(commitServer(Access.SCRATCH), (first, second) -> first && second);
            }
            if (target != null) {
                refreshServerControls(target);
            } else {
                refreshActions();
            }
            receipt.thenAccept(confirmed -> {
                if (confirmed && writing.isEmpty() && reviews.isEmpty() && serverFailure == null) {
                    saved();
                    if (minecraft.screen == this && view == originView && form == originForm
                            && page == originPage && !menuOpen()) {
                        done.run();
                    }
                }
            });
            return;
        }

        if (changed || applyMcp) {
            saved();
            rebuildWidgets();
        }
        if (!sizeReview && (target == null || !serverBusy(target))) {
            done.run();
        }
    }

    private boolean retryDisk() {
        return scratchDiskReviewRequired && draftScratch == null && scratch != null;
    }

    private boolean canSave(Access group) {
        return !serverBusy(group) && (group == Access.SCRATCH
                ? retryDisk() || draftScratch != null && (!scratchSizeReviewRequired || draftScratch.has("maxChunks"))
                : draftLimit != null);
    }

    private CompletableFuture<Boolean> commitServer(Access group) {
        writing.add(group);
        if (reading.contains(group)) {
            staleReads.add(group);
        }

        boolean areas = group == Access.SCRATCH;
        boolean retry = areas && retryDisk();
        var limits = retry ? scratch : draftScratch;
        var args = areas ? limits.deepCopy() : new JsonObject();
        if (areas) {
            if (retry) {
                args.addProperty("retryDiskMeasurement", true);
            }
            if (nbtAccepted && limits.get("nbtEdit").getAsBoolean()) {
                args.addProperty("acceptNbtRisk", true);
            }
        } else {
            args.addProperty("selectionLimit", draftLimit);
        }
        int priorRevision = areas ? scratchRevision : selectionRevision;
        JsonElement requested = areas ? limits : args.get("selectionLimit");
        args.addProperty("revision", priorRevision);
        args.addProperty("op", "save");
        var world = AtelierClient.workLevel();
        var receipt = new CompletableFuture<Boolean>();
        group.request(args).whenCompleteAsync((result, error) -> {
            writing.remove(group);
            if (!present() || !AtelierClient.inWorkLevel(world)) {
                receipt.complete(false);
                return;
            }

            if (areas && result != null) {
                exactChunkLimit(result);
            }
            boolean confirmed = error == null && result != null && Values.flag(result, "allowed", true)
                    && matchesNewRevision(group, result, priorRevision, requested);
            if (!confirmed) {
                if (error != null || result == null || "unconfirmed".equals(Values.text(result, "submission", ""))) {
                    reviewServer(group, new Review(requested, priorRevision, receipt));
                    return;
                }

                String code = Values.text(result, "code", "");
                Component failure;
                if ("access_pending".equals(code)) {
                    failure = accessPending(areas, result);
                } else if (discardRevoked(areas, result)) {
                    failure = Component.translatable("atelier.settings.revoked");
                } else if (areas || "revision_conflict".equals(code)) {
                    reviewServer(group, new Review(null, priorRevision, receipt));
                    return;
                } else if ("rate_limited".equals(code)) {
                    failure = Component.literal(Values.required(result, "error"));
                } else {
                    failure = Component.translatable("atelier.settings.failed");
                }
                finishServerSave(group, receipt, failure);
                return;
            }

            int revision = result.get("revision").getAsInt();
            if (areas) {
                scratchPermissions(result);
                scratch = result.getAsJsonObject("limits");
                scratchRevision = revision;
                newerScratch = null;
                scratchAccessPending = false;
                draftScratch = null;
                nbtAccepted = false;
            } else {
                selectionLimit = draftLimit;
                selectionRevision = revision;
                draftLimit = null;
            }

            finishServerSave(group, receipt, null);
        }, minecraft);
        return receipt;
    }

    private static boolean matchesNewRevision(Access group, JsonObject reply, int priorRevision, JsonElement value) {
        return reply.has("revision") && reply.get("revision").getAsInt() > priorRevision
                && value.equals(reply.get(group.valueKey));
    }

    private Component accessPending(boolean areas, JsonObject result) {
        if (areas) {
            scratchAccessPending = true;
            return SCRATCH_ACCESS_PENDING;
        }
        return Component.literal(Values.required(result, "error"));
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

            boolean edited = draftScratch != null || scratchDiskReviewRequired;
            draftScratch = null;
            scratch = null;
            newerScratch = null;
            scratchAccessPending = false;
            scratchConfigurationUnavailable = false;
            scratchDiskReviewRequired = false;
            scratchSizeReviewRequired = false;
            nbtConfigure = false;
            nbtAcknowledged = false;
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

    private void reviewServer(Access group, Review review) {
        reviews.put(group, review);
        refreshServerControls(group);
        refreshSettings(group);
    }

    // Never use a poll started before our write to resolve a conflict or an unconfirmed receipt.
    private void refreshSettings(Access group) {
        if (!reading.add(group)) {
            return;
        }

        var review = reviews.get(group);
        boolean areas = group == Access.SCRATCH;
        var world = AtelierClient.workLevel();
        var query = new JsonObject();
        query.addProperty("op", "get");
        group.request(query).whenCompleteAsync((current, error) -> {
            reading.remove(group);
            boolean stale = staleReads.remove(group);
            if (!present() || !AtelierClient.inWorkLevel(world)) {
                var abandoned = reviews.remove(group);
                if (abandoned != null) {
                    abandoned.receipt().complete(false);
                }
                return;
            }

            if (review == null && reviews.containsKey(group)) {
                refreshSettings(group);
                return;
            }
            if (writing.contains(group) || stale) {
                return;
            }
            if (review == null && menuOpen()) {
                checked = false;
                return;
            }

            boolean unavailable = error != null || current == null;
            boolean accessPending = !unavailable && "access_pending".equals(Values.text(current, "code", ""));
            if (areas && !unavailable) {
                scratchAccessPending = accessPending;
            }
            if (review != null) {
                reviews.remove(group);
            }
            if (unavailable || accessPending) {
                if (review != null) {
                    var failure = review.unconfirmed() != null
                            ? Component.translatable("atelier.settings.unconfirmed")
                            : accessPending
                                    ? accessPending(areas, current)
                                    : Component.translatable("atelier.settings.failed");
                    finishServerSave(group, review.receipt(), failure);
                }
                return;
            }
            if (areas) {
                exactChunkLimit(current);
            }
            boolean hadScratch = scratch != null;
            boolean hadConfigurationFault = scratchConfigurationUnavailable;
            boolean hadDiskReview = scratchDiskReviewRequired;
            boolean hadSizeReview = scratchSizeReviewRequired;
            boolean hadNbt = nbtConfigure;
            int prior = selectionLimit;
            int revision = scratchRevision;
            int priorRevision = areas ? scratchRevision : selectionRevision;
            boolean revoked = discardRevoked(areas, current);
            boolean allowed = Values.flag(current, "allowed", true);
            boolean synced = allowed && syncSettings(areas, current, review != null);
            var failure = revoked || serverPage() == group && !allowed && (areas ? hadScratch : prior >= 0)
                    ? Component.translatable("atelier.settings.revoked")
                    : null;
            if (review != null) {
                if (failure == null) {
                    if (review.unconfirmed() != null) {
                        if (!matchesNewRevision(group, current, review.revision(), review.unconfirmed())) {
                            failure = Component.translatable("atelier.settings.unconfirmed");
                        }
                    } else {
                        boolean conflict = synced && current.get("revision").getAsInt() > priorRevision;
                        failure = Component
                                .translatable(conflict ? "atelier.settings.conflict" : "atelier.settings.failed");
                    }
                }
                finishServerSave(group, review.receipt(), failure);
                return;
            }
            if (failure != null) {
                updateServerFailure(group, failure);
            }
            if (prior != selectionLimit || hadScratch != (scratch != null)
                    || hadConfigurationFault != scratchConfigurationUnavailable
                    || hadDiskReview != scratchDiskReviewRequired || hadSizeReview != scratchSizeReviewRequired
                    || hadNbt != nbtConfigure || revision != scratchRevision || failure != null) {
                refreshServerControls(group);
            }
        }, minecraft);
    }

    private void refreshServerControls(Access group) {
        if (menuOpen()) {
            return;
        }

        if (serverPage() == group || group == Access.SCRATCH && page == SCRATCH_TAB) {
            if (serverPage() == Access.SCRATCH && scratch == null) {
                show(View.HOME);
            } else {
                rebuildWidgets();
            }
        } else {
            refreshActions();
        }
    }

    private void finishServerSave(Access group, CompletableFuture<Boolean> receipt, Component failure) {
        updateServerFailure(group, failure);
        refreshServerControls(group);
        receipt.complete(failure == null);
    }

    private void updateServerFailure(Access group, Component failure) {
        if (failure == null) {
            serverFailures.remove(group);
        } else {
            serverFailures.put(group, failure);
            checked = false;
        }
        var selectionFailure = serverFailures.get(Access.SELECTION);
        var scratchFailure = serverFailures.get(Access.SCRATCH);
        serverFailure = selectionFailure == null
                ? scratchFailure
                : scratchFailure == null || selectionFailure.equals(scratchFailure)
                        ? selectionFailure
                        : selectionFailure.copy().append("\n").append(scratchFailure);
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
                || scratch != null && revision == scratchRevision
                || newerScratch != null && revision < newerScratch.revision()) {
            return false;
        }

        var updated = current.getAsJsonObject("limits");
        if (draftScratch != null && !rejected) {
            // Keep the staged save's revision, but do not let it hide newer values from a numeric editor.
            if (newerScratch == null || revision > newerScratch.revision()) {
                newerScratch = new ScratchSnapshot(updated, revision);
            }
            return false;
        }
        mergeScratch(updated, revision);
        return true;
    }

    private void mergeScratch(JsonObject updated, int revision) {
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
        newerScratch = null;
    }

    private void failedSave(String key) {
        checked = false;
        failedSave(Component.translatable(key));
    }

    private void failedSave(Component feedback) {
        status = feedback;
        statusColor = Panel.RED;
    }

    private void saved() {
        status = Component.translatable("atelier.applied");
        statusColor = Panel.GREEN;
        savedAt = System.nanoTime();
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
        applyButton = addRenderableWidget(Panel.button(start + buttonWidth + gap, top, buttonWidth,
                Component.translatable("atelier.apply"), () -> applySettings(false)));
        var save = Component.translatable("atelier.settings.save");
        if (font.width(save) + 10 > buttonWidth) {
            save = Component.translatable("atelier.settings.save_short");
        }

        saveButton = addRenderableWidget(Panel.button(right - buttonWidth, top, buttonWidth, save,
                () -> applySettings(true)).primary());
        refreshActions();
    }

    private void refreshActions() {
        if (menuOpen()) {
            return;
        }

        boolean writingServer = !writing.isEmpty();
        Access group = serverPage();
        boolean independent = group == null || draft.modified() || canSave(group);
        resetButton.active = changed() && !writingServer;
        applyButton.active = independent || !writingServer && reviews.isEmpty();
        saveButton.active = !writingServer && (independent || reviews.isEmpty());
        closeButton.active = !writingServer;
    }

    private Component settledStatus() {
        return serverFailure == null ? status : serverFailure;
    }

    private void paintStatus(GuiGraphics g, int mx, int my) {
        boolean writingServer = !writing.isEmpty();
        boolean checkingServer = !reviews.isEmpty();
        boolean busy = writingServer || checkingServer || signingOut;
        boolean failed = !busy && (serverFailure != null || statusColor == Panel.RED);
        boolean success = !busy && !failed && statusColor == Panel.GREEN
                && System.nanoTime() - savedAt <= 5_000_000_000L;
        Component message;
        if (writingServer) {
            message = Component.translatable("atelier.settings.write_pending");
        } else if (checkingServer) {
            message = Component.translatable("atelier.settings.checking");
        } else if (signingOut) {
            message = Component.translatable("atelier.subscription.signing_out");
        } else if (success || failed) {
            message = settledStatus();
        } else {
            message = changed() ? Component.translatable("atelier.settings.dirty") : Component.empty();
        }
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

        g.drawString(font, caption, start + iconSpan, middle - 4 - rise, tint(ink), false);
        if (!action.isEmpty()) {
            g.drawString(font, action, center - font.width(action) / 2, middle - 4 + rise, tint(ink), false);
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

    <T extends AbstractWidget> T control(T widget) {
        if (widget instanceof Panel.Field field) {
            field.onCanvas();
        }
        return addRenderableWidget(widget);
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
        refreshContent();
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
            subscriptionHomeAfterSave = false;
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
    private boolean connecting;
    private String connectionFailure;
    private Switch pending;
    private boolean resetRules;

    private record Switch(Mode mode, ClientLevel world, int sessions, boolean working) {
    }

    private Mode displayedMode() {
        return active == null ? session.workspace().selectedMode() : active;
    }

    private static final int SELECTION_TAB = 2;
    private static final int PLACEMENT_TAB = 3;
    private static final int SCRATCH_TAB = 4;
    private static final Component SCRATCH_ACCESS_PENDING = Component.translatable("atelier.access_failed");
    private static final Component NUMBER_CONFLICT = Component.translatable("atelier.settings.number_conflict");
    private static final Component SETTINGS_CONFLICT = Component.translatable("atelier.settings.conflict");
    private static final Component CHECKING_SETTINGS = Component.translatable("atelier.settings.checking");
    private static final int REQUESTS_PER_MINUTE_FACTOR = 20 * 60 / 100;
    private static final Panel.Icon[] SECTION_ICONS = {Panel.Icon.LINK, Panel.Icon.CHAT, Panel.Icon.BOX,
            Panel.Icon.BUILD, Panel.Icon.LAYERS};
    private static final String[] SECTIONS = {"atelier.tab.ai", "atelier.tab.chat", "atelier.selections",
            "atelier.rules.tab",
            "atelier.scratch.tab"};
    private JsonObject scratch;
    private int scratchRevision;
    private ScratchSnapshot newerScratch;
    private boolean scratchAccessPending;
    private boolean scratchConfigurationUnavailable;
    private boolean scratchDiskReviewRequired;
    private boolean scratchSizeReviewRequired;
    private int scratchNoticeY;

    private record ScratchSnapshot(JsonObject limits, int revision) {
    }

    private enum Access {
        SELECTION("selectionLimit"),
        SCRATCH("limits");

        private final String valueKey;

        Access(String valueKey) {
            this.valueKey = valueKey;
        }

        CompletableFuture<JsonObject> request(JsonObject args) {
            return this == SCRATCH ? AtelierClient.scratch(args) : AtelierClient.management(args);
        }
    }

    private record Review(JsonElement unconfirmed, int revision, CompletableFuture<Boolean> receipt) {
    }

    private final EnumSet<Access> reading = EnumSet.noneOf(Access.class);
    private final EnumSet<Access> writing = EnumSet.noneOf(Access.class);
    private final EnumSet<Access> staleReads = EnumSet.noneOf(Access.class);
    private final EnumMap<Access, Review> reviews = new EnumMap<>(Access.class);
    private final EnumMap<Access, Component> serverFailures = new EnumMap<>(Access.class);
    private boolean checked;
    private long nextPermission;

    private boolean serverBusy(Access group) {
        return writing.contains(group) || reviews.containsKey(group);
    }

    private int selectionLimit = -1;
    private int selectionRevision;

    private Access serverPage() {
        if (view != View.ADVANCED) {
            return null;
        }
        return switch (page) {
            case SELECTION_TAB -> Access.SELECTION;
            case SCRATCH_TAB -> Access.SCRATCH;
            default -> null;
        };
    }

    private void scratchSettings() {
        notice = Component.empty();
        if (scratch != null) {
            var scope = Component.translatable("atelier.scratch.scope");
            boolean settingsReview = scratchConfigurationUnavailable || scratchDiskReviewRequired;
            if (settingsReview || scratch.get("perPlayer").getAsInt() == 0) {
                String reason = scratchConfigurationUnavailable
                        ? "configuration_unavailable"
                        : scratchDiskReviewRequired ? "storage_unavailable" : "disabled";
                notice = (scratchSizeReviewRequired
                        ? Component.translatable("atelier.scratch.size_review")
                        : Component.translatable("atelier.scratch.reason." + reason)
                                .append("\n").append(Component.translatable(settingsReview
                                        ? "atelier.scratch.recovery.settings"
                                        : "atelier.scratch.recovery.administrator")))
                        .append("\n").append(scope);
                messageColor = Panel.WARN;
            } else {
                notice = scope;
                messageColor = Panel.MUTED;
            }

            scratchNoticeY = row;
            row += noticeHeight(notice) + Panel.GAP;
            scratchSetting("perPlayer", 0, 20).help(Component.translatable("atelier.scratch.perPlayer_help"));
            scratchNumber("lifetimeMinutes", "atelier.scratch.lifetimeMinutes", 1, Integer.MAX_VALUE, 1, null);
            if (scratch.has("queueMinutes")) {
                scratchNumber("queueMinutes", "atelier.scratch.queueMinutes", 1, Integer.MAX_VALUE, 1, null);
            }
            scratchNumber("maxChunks", "atelier.scratch.maxChunks", 0, Long.MAX_VALUE, 1, null)
                    .help(Component.translatable("atelier.scratch.maxChunks_help"));
            scratchNumber("maxDiskMiB", "atelier.scratch.maxDiskMiB", 1, Integer.MAX_VALUE, 1,
                    "atelier.scratch.disk_value");
            scratchNumber("requestsPer100Ticks", "atelier.scratch.requests_per_minute", 1, Integer.MAX_VALUE,
                    REQUESTS_PER_MINUTE_FACTOR, null).help(Component.translatable("atelier.scratch.requests_window"));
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
                .value(Integer.toString(current)).aligned().dropdown()).active &= !serverBusy(Access.SELECTION);
    }

    private void permission() {
        if (minecraft.level == null || minecraft.player == null) {
            return;
        }
        if (menuOpen() || checked && System.nanoTime() < nextPermission) {
            return;
        }

        checked = true;
        nextPermission = System.nanoTime() + 5_000_000_000L;
        for (var group : Access.values()) {
            if (!serverBusy(group)) {
                refreshSettings(group);
            }
        }
    }

    private Panel.Action scratchSetting(String field, int min, int max) {
        int value = (draftScratch == null ? scratch : draftScratch).get(field).getAsInt();
        var labels = IntStream.rangeClosed(min, max)
                .mapToObj(n -> (Component) Component.literal(Integer.toString(n))).toList();
        var button = addRow(Panel.action(Component.translatable("atelier.scratch." + field),
                source -> choices(source, labels, value - min, i -> {
                    if (min + i != value) {
                        saveScratch(field, min + i);
                    }
                })).value(Integer.toString(value)).aligned().dropdown());
        button.active &= !serverBusy(Access.SCRATCH);
        return button;
    }

    private Panel.Action scratchNumber(String key, String titleKey, long min, long max, int scale, String valueKey) {
        var current = (draftScratch == null ? scratch : draftScratch).get(key);
        Long value = current == null ? null : current.getAsLong() * scale;
        var title = Component.translatable(titleKey);
        String label = value == null
                ? ""
                : valueKey == null ? value.toString() : Component.translatable(valueKey, value.toString()).getString();
        var button = addRow(Panel.action(title, source -> editScratchNumber(key, title, min, max, scale))
                .value(label).aligned().arrow());
        button.active &= !serverBusy(Access.SCRATCH);
        return button;
    }

    private JsonObject latestScratch() {
        return newerScratch == null ? scratch : newerScratch.limits();
    }

    private void editScratchNumber(String key, Component title, long min, long max, int scale) {
        if (scratch == null || serverBusy(Access.SCRATCH)) {
            return;
        }

        var baseline = latestScratch().get(key);
        var current = scratchNumberValue(key, baseline);
        Long value = current == null ? null : current.getAsLong() * scale;
        open(new ScratchNumber(this, title, value, min, max * scale, scale, () -> scratch != null,
                () -> scratchNumberBlock(key, baseline, current), next -> {
                    if (newerScratch != null) {
                        mergeScratch(newerScratch.limits(), newerScratch.revision());
                    }
                    saveScratch(key, next / scale);
                    rebuildWidgets();
                }));
    }

    private JsonElement scratchNumberValue(String key, JsonElement saved) {
        return draftScratch != null && Objects.equals(saved, scratch.get(key)) ? draftScratch.get(key) : saved;
    }

    private Component scratchNumberBlock(String key, JsonElement baseline, JsonElement opened) {
        var latest = latestScratch().get(key);
        if (!Objects.equals(baseline, latest) || !Objects.equals(opened, scratchNumberValue(key, latest))) {
            return NUMBER_CONFLICT;
        }
        if (scratchAccessPending) {
            return SCRATCH_ACCESS_PENDING;
        }
        if (serverBusy(Access.SCRATCH)) {
            return CHECKING_SETTINGS;
        }
        if (newerScratch != null && draftScratch != null) {
            for (var entry : draftScratch.entrySet()) {
                var field = entry.getKey();
                if (!key.equals(field) && !entry.getValue().equals(scratch.get(field))
                        && !Objects.equals(scratch.get(field), newerScratch.limits().get(field))
                        && !entry.getValue().equals(newerScratch.limits().get(field))) {
                    return SETTINGS_CONFLICT;
                }
            }
        }
        return null;
    }

    private void nbtSetting() {
        boolean enabled = (draftScratch == null ? scratch : draftScratch).get("nbtEdit").getAsBoolean();
        Runnable change = () -> {
            if (serverBusy(Access.SCRATCH) || scratch == null || !nbtConfigure) {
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
                    if (scratch != null && nbtConfigure && !serverBusy(Access.SCRATCH)) {
                        nbtAccepted = true;
                        change.run();
                    }
                }));
            }
        }).toggle(enabled).active &= !serverBusy(Access.SCRATCH);
    }

    private void saveScratch(String field, long value) {
        if (serverBusy(Access.SCRATCH) || scratch == null) {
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
            refreshContent();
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
        w = Math.min(width - 16, Math.clamp(width * 2 / 5, 320, 348));
        h = Math.min(height - 14, Math.clamp(height * 2 / 5, 196, 210));
        bottom = h - Panel.FOOTER;
        place(w, h);
        rail = Math.clamp(w / 4, 86, 92);
        active = session.activeMode();
        connecting = session.connecting();
        connectionFailure = session.connectionFailure();

        closeButton = addRenderableWidget(
                Panel.icon(x + w - Panel.ICON_END, y + Panel.HEADER_Y, "screen.atelier.close", Panel.Icon.CLOSE,
                        () -> guard(this::exit)));
        if (form == null && view == View.HOME && page == 0 && displayedMode() == Mode.API) {
            form = apiEditor == null ? (apiEditor = new ApiScreen(this, session)) : apiEditor;
        }

        if (form == null && view == View.HOME && page == 0 && displayedMode() == Mode.MCP) {
            form = mcpEditor == null ? (mcpEditor = new McpScreen(this, session)) : mcpEditor;
        }
        footer();
        if (view != View.HOME || !formHome()) {
            addRenderableWidget(
                    Panel.icon(x + rail + 6, y + Panel.HEADER_Y, "gui.back", Panel.Icon.BACK, this::onClose));
        }

        int step = Math.min(Panel.STEP, (bottom - 36) / SECTIONS.length);
        int tabHeight = step - Panel.GAP;
        boolean icons = Arrays.stream(SECTIONS)
                .allMatch(key -> font.width(Component.translatable(key)) <= rail - 47);
        for (int i = 0; i < SECTIONS.length; i++) {
            int tab = i;
            addRenderableWidget(
                    Panel.button(x + 7, y + 36 + i * step, rail - 12, Component.translatable(SECTIONS[i]), () -> {
                        if (page != tab) {
                            refreshContent();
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
        } else if (page == SELECTION_TAB && view == View.ADVANCED) {
            selectionReachSetting();
            if (selectionLimit >= 0) {
                selectionSetting();
            }
        } else if (page == SELECTION_TAB) {
            option("atelier.manage", () -> open(new SelectionScreen(this, session.anchors(), null))).arrow();
            toggle("hideRegions", "atelier.display", true);
            toggle("throughBlocks", "atelier.through", false);
            toggle("hideCards", "atelier.display.cards", true);
            var design = session.conversations().active().design();
            option("atelier.display.projection", () -> {
                draft.projectionVisible(!draft.showProjection());
                rebuildWidgets();
            }).toggle(!design.automatic() && draft.showProjection()).active = !design.automatic();
            defaultAccess(false);
            defaultAccess(true);
            option("atelier.advanced", () -> show(View.ADVANCED)).arrow();
        } else if (page == SCRATCH_TAB) {
            if (view == View.ADVANCED) {
                scratchSettings();
            } else {
                option("atelier.scratch.manage", () -> open(new ScratchScreen(this))).arrow();
                if (scratch != null) {
                    option("atelier.advanced", () -> show(View.ADVANCED)).arrow();
                }
            }
        } else if (page == PLACEMENT_TAB) {
            option("atelier.rules.manage", () -> {
                resetRules = false;
                open(new PlacementScreen(this, session.presets()));
            }).arrow();
            option(resetRules ? "atelier.rules.confirm" : "atelier.rules.reset", () -> {
                boolean reset = resetRules || Screen.hasShiftDown();
                if (reset) {
                    boolean saved = session.presets().save(null, null);
                    notice = saved ? Component.translatable("atelier.rules.done") : rulesFailure();
                    messageColor = saved ? Panel.GREEN : Panel.RED;
                } else {
                    notice = Component.translatable("atelier.rules.warning");
                    messageColor = Panel.RED;
                }

                resetRules = !reset;
                rebuildWidgets();
            }).danger(resetRules).confirm(resetRules);
            if (notice.getString().isEmpty() && session.presets().unreadable()) {
                notice = rulesFailure();
                messageColor = Panel.RED;
            }
        } else {
            toggle("closeOnEscape", "atelier.close_on_escape", false);
            toggle("chatInF1", "atelier.display.f1", false);

            var counts = IntStream.rangeClosed(1, 8)
                    .mapToObj(i -> (Component) Component.literal(Integer.toString(i))).toList();
            int count = draft.toastLimit();
            addRow(Panel
                    .action(Component.translatable("atelier.display.toasts"),
                            source -> choices(source, counts, count - 1, i -> draft.toastLimit(i + 1)))
                    .value(Integer.toString(count)).aligned().dropdown());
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

        int trailing = serverPage() == Access.SCRATCH ? 0 : noticeHeight(pageNotice());
        limit = Math.max(0, row + scroll + trailing + 8 - bottom);
        if (scroll > limit) {
            scroll = limit;
            rebuildWidgets();
        }
    }

    private Component rulesFailure() {
        var feedback = Component.translatable("atelier.rules.failed");
        if (session.presets().unreadable()) {
            feedback.append("\n").append(Component.translatable("atelier.rules.repair"));
        }
        return feedback;
    }

    private Component pageNotice() {
        if (codexFailureVisible()) {
            return Component.translatable(connectionFailure);
        }
        return notice;
    }

    private boolean codexFailureVisible() {
        return page == 0 && view == View.HOME && displayedMode() == Mode.CODEX && !connecting && active == null
                && connectionFailure != null && notice.getString().isEmpty();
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

    private void selectionReachSetting() {
        long reach = draft.selectionReach();
        var title = Component.translatable("atelier.selection.reach");
        addRow(Panel.action(title, source -> open(new ScratchNumber(this, title, reach, 0, Integer.MAX_VALUE,
                1, () -> true, () -> null, next -> {
                    draft.selectionReach((int) next);
                    rebuildWidgets();
                }))).value(Long.toString(reach)).aligned().arrow())
                .help(Component.translatable("atelier.selection.reach_help"));
    }

    private int noticeHeight(Component text) {
        return font.split(text, w - rail - 28).size() * Panel.LINE;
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
        Mode mode = displayedMode();
        switch (view) {
            case HOME -> {
                option("atelier.modes", () -> show(View.MODES))
                        .value(mode == null ? "" : Component.translatable(mode.label).getString()).arrow();
                if (mode == null) {
                    option("atelier.advanced", () -> show(View.ADVANCED)).arrow();
                    return;
                }
                String account = mode == Mode.SUBSCRIPTION ? session.subscriptionAccount() : null;
                if (account != null) {
                    option("atelier.subscription.account", () -> {
                    }).value(account).active = false;
                    option(active == Mode.SUBSCRIPTION ? "atelier.model.settings" : "atelier.configure",
                            () -> configure(mode)).arrow();
                } else if (active == null) {
                    if (mode == Mode.CODEX) {
                        option("atelier.codex.retry", this::codex).active &= !connecting;
                    } else {
                        var setup = option("atelier.configure", () -> configure(mode)).arrow();
                        setup.active &= mode != Mode.SUBSCRIPTION || !signingOut;
                    }
                } else {
                    if (mode == Mode.CODEX && session.codexModels() != null) {
                        option("atelier.model.settings", () -> show(View.MODELS)).arrow();
                    }

                    if (mode == Mode.CLAUDE) {
                        addRow(copyConfig(session, false, this::jar).aligned());
                        addRow(Panel.copy("atelier.hook.claude", () -> promptHook(session)).aligned());
                    }
                }

                option("atelier.advanced", () -> show(View.ADVANCED)).arrow();
                if (account != null) {
                    option("atelier.subscription.sign_out",
                            () -> guard(() -> confirmInterruption("atelier.subscription.sign_out", this::signOut)))
                            .danger(true).active &= !signingOut;
                } else if (active != null) {
                    option("atelier.disconnect", () -> disconnect(() -> show(View.HOME))).danger(true);
                }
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
            case ADVANCED -> {
                option("atelier.agent.settings", () -> show(View.AGENTS)).arrow();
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
        var requested = pending;
        boolean confirming = requested != null && requested.mode() == mode;
        var button = option(confirming ? "atelier.confirm_switch" : mode.label, () -> {
            if (currentMode(mode)) {
                show(View.HOME);
                return;
            }
            if ((mode == Mode.CODEX || mode == Mode.CLAUDE) && !externalConnectionAllowed()) {
                return;
            }

            var world = AtelierClient.workLevel();
            guard(() -> select(mode, confirming ? requested : null, world));
        }).selected(mode == displayedMode()).danger(confirming).confirm(confirming);
        button.active &= mode != Mode.SUBSCRIPTION || !signingOut;
    }

    private boolean currentMode(Mode mode) {
        return session.activeMode() == mode || mode == Mode.SUBSCRIPTION && session.subscriptionLogin() != null;
    }

    private void select(Mode mode, Switch confirmed, ClientLevel world) {
        if (world == null ? AtelierClient.workLevel() != null : !AtelierClient.inWorkLevel(world)) {
            failedSave("atelier.offline");
            return;
        }
        if (currentMode(mode)) {
            show(View.HOME);
            return;
        }
        if ((mode == Mode.CODEX || mode == Mode.CLAUDE) && !externalConnectionAllowed()) {
            return;
        }

        var live = session.activeMode();
        var sessions = session.conversations().all();
        int count = attachedSessions(session, sessions);
        boolean starting = session.connecting();
        boolean failed = session.connectionFailure() != null;
        boolean hasConnection = live != null || starting || failed || session.subscriptionLogin() != null;
        boolean switching = mode != (live == null ? session.workspace().selectedMode() : live);
        boolean working = hasWork(session) || sessions.stream().anyMatch(ConnectionScreen::hasWork);
        boolean interrupts = working || count > 1 || starting || failed || hasConnection && live != Mode.API
                && (session.ready() || !session.localMcp() || session.externalAccessProblem() != null);
        if (switching && interrupts && !Screen.hasShiftDown()
                && (confirmed == null || confirmed != pending || confirmed.sessions() != count
                        || working && !confirmed.working()
                        || (confirmed.world() == null
                                ? world != null
                                : !AtelierClient.inWorkLevel(confirmed.world())))) {
            pending = new Switch(mode, world, count, working);
            var warning = count == 0
                    ? Component.translatable("atelier.connection.switch_pending")
                    : Component.translatable("atelier.connection.switch_scope", count);
            if (working) {
                warning.append("\n").append(Component.translatable("atelier.settings.stop_work"));
            }
            notice = warning;
            messageColor = Panel.WARN;
            rebuildWidgets();
            return;
        }

        try {
            session.workspace().selectMode(mode);
        } catch (UncheckedIOException | SecurityException failure) {
            failedSave("atelier.settings.failed");
            return;
        }

        if (switching && (hasConnection || !sessions.isEmpty())) {
            session.disconnect();
        }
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
    }

    static boolean attached(AtelierSession session) {
        return session.activeMode() != null || session.connecting();
    }

    static int attachedSessions(AtelierSession root, List<AtelierSession> sessions) {
        int count = attached(root) ? 1 : 0;
        for (var session : sessions) {
            if (session != root && attached(session)) {
                count++;
            }
        }
        return count;
    }

    private void configure(Mode mode) {
        switch (mode) {
            case API, MCP -> {
            }
            case SUBSCRIPTION -> edit(registrationDirectory == null
                    ? new SubscriptionScreen(this, session)
                    : new SubscriptionScreen(this, session, registrationDirectory));
            case CODEX -> codex();
            case CLAUDE -> openClaudeChannel();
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
        button.active = button.visible;
        row += Panel.STEP;
        return button;
    }

    private void signOut() {
        if (signingOut) {
            return;
        }
        signingOut = true;
        session.signOutSubscription().whenComplete((confirmed, failure) -> minecraft.execute(() -> {
            signingOut = false;
            if (!present()) {
                return;
            }

            boolean done = failure == null && Boolean.TRUE.equals(confirmed);
            status = Component.translatable(failure != null
                    ? "atelier.subscription.sign_out_error"
                    : done ? "atelier.subscription.sign_out_done" : "atelier.subscription.sign_out_unconfirmed");
            statusColor = done ? Panel.GREEN : Panel.RED;
            savedAt = System.nanoTime();
            boolean subscriptionHome = view == View.HOME && session.workspace().mode == Mode.SUBSCRIPTION;
            if (page == 0 && form == null && minecraft.screen == this && !menuOpen()
                    && (view == View.EXPERIMENTAL || subscriptionHome)) {
                rebuildWidgets();
            }
        }));
        rebuildWidgets();
    }

    private boolean externalConnectionAllowed() {
        String problem = session.externalAccessProblem();
        if (problem == null) {
            return true;
        }

        notice = Component.literal(problem);
        messageColor = Panel.RED;
        rebuildWidgets();
        return false;
    }

    private void openClaudeChannel() {
        if (!externalConnectionAllowed()) {
            return;
        }

        try {
            session.connectMcp(true);
            notice = Component.empty();
        } catch (IOException failure) {
            notice = Component.translatable("atelier.connect_failed");
            messageColor = Panel.RED;
        }
        rebuildWidgets();
    }

    private void codex() {
        if (!externalConnectionAllowed() || session.connected() || session.connecting()) {
            return;
        }
        var world = AtelierClient.workLevel();
        var path = jar();
        if (path == null || world == null) {
            return;
        }

        notice = Component.empty();
        try {
            CodexScreen.connect(session, session.conversations().lastThread(), path)
                    .whenComplete((id, failure) -> minecraft.execute(() -> {
                        if (!present() || !AtelierClient.inWorkLevel(world) || view != View.HOME || page != 0
                                || session.workspace().selectedMode() != Mode.CODEX) {
                            return;
                        }

                        if (failure != null && !session.connecting() && session.connectionFailure() == null) {
                            notice = Component.translatable(CodexThreads.failureKey(failure));
                            messageColor = Panel.RED;
                        }
                        rebuildWidgets();
                    }));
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
            if (http) {
                var listener = session.http();
                if (listener == null || !listener.isOpen()) {
                    throw new IllegalStateException("The HTTP listener is not running");
                }
                servers.add("atelier", listener.configuration());
            } else {
                servers.add("atelier", CodexThreads.launcher(Objects.requireNonNull(path.get()), session.descriptor()));
            }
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
        refreshActions();

        if (!menuOpen() && view == View.MODELS && session.codexModels() != null
                && catalogRevision != session.codexModels().revision()) {
            rebuildWidgets();
        }
        if (active != session.activeMode() || connecting != session.connecting()
                || !Objects.equals(connectionFailure, session.connectionFailure())) {
            if (view == View.MODELS) {
                show(View.HOME);
                return;
            }

            pending = null;
            rebuildWidgets();
        } else if (writing.isEmpty() && !menuOpen() && form instanceof ApiScreen api) {
            api.updateRoute();
        }
    }

    @Override
    protected void paint(GuiGraphics g, int mx, int my, float delta) {
        frame(g, x, y, w, h, opacity);
        g.fill(x + rail, y + Panel.INSET, x + rail + 1, y + bottom - Panel.GAP, tint(Panel.DIVIDER));
        Panel.Icon.GEAR.draw(g, x + 19, y + 15, tint(Panel.MUTED));
        g.drawString(font, Component.translatable("atelier.settings"), x + 32, y + 11, tint(Panel.INK), false);
        String heading = switch (view) {
            case HOME -> SECTIONS[page];
            case MODES -> "atelier.modes";
            case HARNESS -> "atelier.harness";
            case EXPERIMENTAL -> "atelier.experimental";
            case MODELS -> "atelier.model.settings";
            case ADVANCED -> "atelier.advanced";
            case AGENTS -> "atelier.agent.settings";
        };

        int start = x + rail + (view == View.HOME && formHome() ? 19 : 30);
        var connection = displayedMode() == Mode.API ? session.conversations().active() : session;
        String badge = page == 0 ? Component.translatable(connection.connectionKey()).getString() : "";
        var label = form == null ? Component.translatable(heading) : form.title;
        int edge = x + w - 34;
        boolean compact = !badge.isEmpty() && font.width(label) + 15 + font.width(badge) > edge - start;
        int end = edge - (compact ? 0 : font.width(badge));
        if (!badge.isEmpty()) {
            Panel.Shape.DOT.fill(g, end - 9, y + 13, 4, 4, tint(Panel.connectionColor(connection)));
        }

        String text = Panel.fit(font, label.getString(), end - start - (badge.isEmpty() ? 0 : 15));
        g.drawString(font, text, start, y + 11, tint(Panel.ON_SELECTED), false);
        if (!compact) {
            g.drawString(font, badge, end, y + 11, tint(Panel.MUTED), false);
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

            int noticeY = serverPage() == Access.SCRATCH ? scratchNoticeY : row;
            Panel.paragraph(g, font, pageNotice(), x + rail + 13, y + noticeY, w - rail - 28,
                    tint(codexFailureVisible() ? Panel.RED : messageColor));
            g.disableScissor();
            if (limit > 0) {
                int bar = y + 34 + scroll * (bottom - 57) / limit;
                g.fill(x + w - 6, bar, x + w - 4, bar + 16, tint(Panel.AQUA));
            }
        }

        paintStatus(g, mx, my);
        widgets(g, mx, my, delta);
        paintRefresh(g, x + rail + 1, y + 1, w - rail - 1, bottom - 1);
    }

    @Override
    protected boolean scroll(double mx, double my, double dx, double dy) {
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
        if (closeMenu()) {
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
        if (view != View.HOME) {
            show(view == View.AGENTS
                    ? View.ADVANCED
                    : view == View.HARNESS || view == View.EXPERIMENTAL ? View.MODES : View.HOME);
        } else {
            guard(this::exit);
        }
    }
}
