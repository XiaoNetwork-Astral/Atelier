package me.bluefunny.atelier.client;

import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.minecraft.client.resources.language.I18n;

import me.bluefunny.atelier.client.preview.DistantView;
import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.protocol.Values;

/** Publishing a stage, showing the review and granting construction are separate transitions. */
public final class Design {
    private final AtelierSession session;
    private Draft draft = new Draft();
    private Draft prepared;
    private BooleanSupplier preparedReadable;

    private static final class Draft {
        final Map<String, Integer> actions = new LinkedHashMap<>();
        final Map<String, ProjectionPage> pages = new HashMap<>();
        final Map<String, JsonObject> loaded = new LinkedHashMap<>();
        final Set<String> received = new HashSet<>();
        String version;
        String repair;
        String confirmation;
        String resumeWhenIdle;
        String automaticApproval;
        BooleanSupplier reviewed;
        ProjectionView sentView;
        int pending;
        long retryVisibility;
        boolean streamed;
        boolean presenting;
        boolean ready;
        boolean approving;
        boolean failed;
        boolean announced;
        boolean delivered;
        boolean reminded;
        boolean reviewingChanges;
        boolean revisingReview;
        boolean restoring;
        boolean cancellingApproval;
        boolean receiptPending;
    }

    private record ProjectionView(boolean visible, int overview, boolean focused) {
    }

    private static final class ProjectionPage {
        final JsonArray cells = new JsonArray();
        int cursor;
    }

    private BiConsumer<JsonObject, Design> show;

    void renderer(BiConsumer<JsonObject, Design> display) {
        show = display;
    }

    private boolean overrideStarted;

    public boolean canOverride() {
        return canApprove() && draft.confirmation != null;
    }

    public boolean canApprove() {
        return ready() && session.designConsentReady() && currentReview() && !awaitingEarlierStage();
    }

    private boolean currentReview() {
        return session.design() == this && draft.reviewed != null && draft.reviewed.getAsBoolean();
    }

    void playerInput() {
        overrideStarted = false;
    }

    boolean superseded() {
        return overrideStarted;
    }

    private boolean submitted() {
        return draft.ready && draft.pending == 0;
    }

    boolean unfinished() {
        return !submitted() && (draft.presenting || draft.pending > 0 || draft.failed || size() > 0);
    }

    private void conflict(JsonObject answer, boolean forward) {
        session.cancelRecheck();
        draft.confirmation = Values.text(answer, "confirm", "");
        if (draft.confirmation.isEmpty()) {
            draft.confirmation = null;
        }

        draft.announced = true;
        draft.reviewingChanges = true;
        draft.failed = true;
        if (draft.confirmation == null) {
            draft.ready = false;
            draft.delivered = false;
        }

        boolean sent = false;
        if (forward) {
            var feedback = answer.deepCopy();
            feedback.remove("confirm");
            sent = session.recheck(feedback);
        }
        if (draft.confirmation != null && !automatic && !sent) {
            session.results().notify("blocked", I18n.get("atelier.design.override_offline"));
        } else if (forward && !sent) {
            session.results().notify("blocked", I18n.get("atelier.design.stale"));
        }
    }

    private boolean automatic;

    Design(AtelierSession session) {
        this.session = session;
    }

    public boolean automatic() {
        return automatic;
    }

    public boolean ready() {
        return submitted() && !automatic && !draft.approving && !draft.presenting && !draft.restoring
                && (draft.confirmation != null || !session.team().blocksDelivery());
    }

    boolean approving() {
        return draft.approving;
    }

    boolean reviewing() {
        return draft.ready || draft.presenting;
    }

    boolean failed() {
        return draft.failed && draft.pending == 0;
    }

    public boolean locked() {
        return draft.restoring || draft.approving || draft.presenting || draft.pending > 0 || session.busy();
    }

    public int size() {
        return draft.actions.values().stream().mapToInt(Integer::intValue).sum();
    }

    public boolean hasDraft() {
        return draft.version != null;
    }

    public void automatic(boolean enabled) {
        if (enabled == automatic) {
            return;
        }
        automatic = enabled;
        if (automatic) {
            session.results().clearReview();
            draft.announced = false;
            if (draft.ready && !draft.approving) {
                session.results().phase("inspect");
                startAutomatic();
            }
        } else if (draft.automaticApproval != null && !draft.cancellingApproval) {
            draft.cancellingApproval = true;

            var cancel = new JsonObject();
            cancel.addProperty("version", draft.version);
            cancel.addProperty("conversation", session.scope);
            cancel.addProperty("automaticApproval", draft.automaticApproval);
            // The original approval receipt decides whether the server had already committed.
            session.link().call("design_cancel_approval", cancel);
        } else {
            announce();
        }
    }

    public boolean projectionVisible() {
        return !automatic && session.workspace().showProjection();
    }

    public void projectionVisible(boolean visible) {
        if (!automatic) {
            session.workspace().projectionVisible(visible);
        }
    }

    private void announce() {
        if (draft.announced || !canApprove()) {
            return;
        }
        draft.announced = true;
        session.event(I18n.get("atelier.design.ready"), 0, 0);
        session.results().phase("planning");
        session.results().notify("planning", I18n.get("atelier.design.ready"));
    }

    public boolean controls(int id) {
        return session.results().controls(id);
    }

    String interruptReview() {
        if ((!draft.revisingReview && !draft.ready) || draft.version == null || draft.approving || automatic
                || size() == 0) {
            return null;
        }
        requirePresentation();
        draft.revisingReview = true;
        return draft.version;
    }

    void resumeReview(String retained) {
        if (!retained.equals(draft.version)) {
            return;
        }
        draft.resumeWhenIdle = retained;
        resumeIfIdle();
    }

    void resumeIfIdle() {
        if (draft.ready && !draft.approving && !currentReview()) {
            requirePresentation();
        }

        updateProjection(false);

        announce();
        if (draft.resumeWhenIdle == null || !draft.resumeWhenIdle.equals(draft.version) || locked()
                || session.team().blocksDelivery()) {
            return;
        }
        draft.resumeWhenIdle = null;
        if (!draft.ready) {
            present(false);
        }
    }

    private void revise() {
        requirePresentation();
        draft.revisingReview = true;
        session.link().call("design_revise", request());
    }

    public boolean projected() {
        return draft.loaded.values().stream().anyMatch(Design::hasProjection);
    }

    private long rewindRevision;

    long rewindRevision() {
        return rewindRevision;
    }

    String rewindVersion() {
        return draft.version;
    }

    void beginRestore() {
        draft.restoring = draft.version != null;
    }

    void endRestore() {
        draft.restoring = false;
    }

    void resumeProjection() {
        updateProjection(true);
    }

    private void updateProjection(boolean refresh) {
        if (prepared != null) {
            updateProjection(prepared, false, refresh);
        }
        updateProjection(draft, true, refresh);
    }

    private void updateProjection(Draft target, boolean current, boolean refresh) {
        if (!target.streamed || target.version == null || target.approving && target.sentView == null) {
            return;
        }

        boolean visible = current && projectionVisible();
        int overview = visible ? DistantView.overview() : 0;
        boolean focused = visible && session.conversations().active() == session;
        var previous = target.sentView;
        if (!refresh && previous != null && previous.visible() == visible && previous.overview() == overview
                && previous.focused() == focused
                && (target.retryVisibility == 0 || System.nanoTime() < target.retryVisibility)) {
            return;
        }

        var view = new ProjectionView(visible, overview, focused);
        target.sentView = view;
        target.retryVisibility = 0;
        var request = new JsonObject();
        request.addProperty("version", target.version);
        request.addProperty("conversation", session.scope);
        request.addProperty("visible", visible);
        request.addProperty("focused", focused);
        if (overview > 0) {
            request.addProperty("overviewRadius", overview);
        }

        session.link().call("projection_view", request).whenComplete((reply, failure) -> {
            if (target.sentView == view && (failure != null || reply.has("error"))) {
                target.retryVisibility = System.nanoTime() + 1_000_000_000L;
            }
        });
    }

    void restored() {
        rewindRevision++;
        session.cancelRecheck();
        session.results().clearReview();
        draft.confirmation = null;
        draft.reviewed = null;
        draft.ready = draft.failed = draft.reviewingChanges = draft.revisingReview = draft.announced = draft.delivered = draft.reminded = false;
        if (size() > 0) {
            present();
        }
    }

    boolean canAbandonRepair(String original) {
        return original.equals(draft.repair) && !reviewing() && draft.pending == 0 && !draft.approving
                && !draft.restoring;
    }

    public void discard() {
        if (draft.version == null || draft.approving) {
            return;
        }
        var args = request();
        if (!awaitingEarlierStage()) {
            session.tasks().pause("discarded");
        }
        if (draft.repair != null) {
            session.results().discardRepair(draft.repair);
        }

        session.results().cancelDraft();
        resetActive();
        session.link().call("design_discard", args);
    }

    void reset() {
        prepared = null;
        resetActive();
    }

    private void resetActive() {
        clearReview();
        if (draft.version == null && prepared == null) {
            return;
        }
        dismiss(draft);
        draft = prepared == null ? new Draft() : prepared;
        if (prepared != null && !preparedReadable.getAsBoolean()) {
            draft.loaded.clear();
            draft.pages.clear();
            draft.received.clear();
            draft.streamed = false;
            draft.ready = draft.delivered = false;
            draft.reviewed = null;
            draft.confirmation = null;
        }
        prepared = null;
        preparedReadable = null;
        draft.announced = false;
        draft.sentView = null;
        draft.loaded.values().forEach(this::display);
    }

    private void clearReview() {
        session.cancelRecheck();
        session.results().clearReview();
        overrideStarted = false;
        rewindRevision++;
    }

    private void dismiss(Draft hidden) {
        if (show != null) {
            for (var entry : hidden.loaded.entrySet()) {
                if (entry.getValue().has("stream")) {
                    var dismiss = new JsonObject();
                    dismiss.addProperty("dismissWindow", entry.getKey());
                    show.accept(dismiss, this);
                }
            }
        }
    }

    private Draft beginRepair(String original) {
        if (draft.version != null) {
            if (draft.repair != null || draft.pending > 0 || draft.restoring || draft.presenting || draft.approving) {
                throw new IllegalStateException(
                        "Wait for the current design operation to settle before starting repair.");
            }
            prepared = draft;
            preparedReadable = session.siteReadLease();
            if (show != null) {
                for (String id : prepared.loaded.keySet()) {
                    var hidden = new JsonObject();
                    hidden.addProperty("dismiss", id);
                    show.accept(hidden, this);
                }
            }
            clearReview();
            draft = new Draft();
        }
        draft.version = UUID.randomUUID().toString();
        draft.repair = original;
        rewindRevision++;
        return draft;
    }

    String readVersion(JsonObject args) {
        return switch (Values.text(args, "source", "design")) {
            case "world" -> null;
            case "design" -> draft.version;
            default -> throw new IllegalArgumentException("Expected source=world or design");
        };
    }

    void describe(JsonObject context) {
        if (!session.tasks().steps().isEmpty()) {
            context.add("schedule", session.tasks().describe(false));
        }
        context.addProperty("permissionMode", automatic ? "automatic" : "manual");
        context.addProperty("review", draft.reviewingChanges
                ? "recheck_world"
                : draft.approving
                        ? "starting"
                        : draft.failed
                                ? "revise"
                                : draft.ready && !automatic
                                        ? "awaiting_player"
                                        : automatic ? "auto_on_present" : "player_on_present");
    }

    CompletableFuture<JsonObject> replan(String original, JsonObject request,
            Supplier<CompletableFuture<JsonObject>> submit) {
        var current = beginRepair(original);
        request.addProperty("review", current.version);
        current.pending++;
        return submit.get().whenComplete((result, error) -> {
            if (current != draft) {
                return;
            }
            current.pending--;
            if (unconfirmed(result, error)) {
                current.failed = true;
            } else if (error != null || !Values.flag(result, "replan", false)) {
                resetActive();
            }
        });
    }

    CompletableFuture<JsonObject> repair(String original, JsonObject request,
            Supplier<CompletableFuture<JsonObject>> submit) {
        var current = beginRepair(original);
        current.receiptPending = true;
        request.addProperty("review", current.version);
        current.pending++;
        return submit.get().handle((receipt, error) -> {
            if (current != draft) {
                return CompletableFuture.completedFuture(Values.error("Design superseded"));
            }
            if (unconfirmed(receipt, error)) {
                return readRepairManifest(current, request);
            }
            if (error != null) {
                return CompletableFuture.<JsonObject>failedFuture(error);
            }
            if (receipt.has("error") || receipt.has("unselectable")) {
                return CompletableFuture.completedFuture(receipt);
            }
            return completeManifest(current, request, receipt).thenCompose(result -> unconfirmed(result, null)
                    ? readRepairManifest(current, request)
                    : CompletableFuture.completedFuture(result));
        }).thenCompose(result -> result).whenComplete((receipt, error) -> finishRepairReceipt(current, receipt, error));
    }

    boolean awaitingRepairReceipt(String original) {
        return original.equals(draft.repair) && draft.receiptPending;
    }

    CompletableFuture<JsonObject> recoverRepair(String original, JsonObject request) {
        var current = draft;
        if (!awaitingRepairReceipt(original) || current.pending > 0) {
            throw new IllegalStateException("No repair receipt ready to check.");
        }
        current.pending++;
        return readRepairManifest(current, request)
                .whenComplete((receipt, error) -> finishRepairReceipt(current, receipt, error));
    }

    private void finishRepairReceipt(Draft current, JsonObject receipt, Throwable error) {
        if (current != draft) {
            return;
        }
        current.pending--;
        if (unconfirmed(receipt, error)) {
            current.failed = true;
        } else if (error != null || receipt.has("error") || receipt.has("unselectable")) {
            resetActive();
        }
    }

    private CompletableFuture<JsonObject> readRepairManifest(Draft current, JsonObject request) {
        return manifestPage(current, request, 0).handle((page, failure) -> {
            if (failure != null || current != draft) {
                return CompletableFuture.completedFuture(unknownRepairReceipt());
            }
            var code = page.get("code");
            if (code != null && code.isJsonPrimitive() && "repair_expired".equals(code.getAsString())) {
                return CompletableFuture.completedFuture(page);
            }
            return completeManifest(current, request, page);
        }).thenCompose(result -> result);
    }

    private CompletableFuture<JsonObject> manifestPage(Draft current, JsonObject request, int offset) {
        var args = new JsonObject();
        args.add("design", request.get("design"));
        args.add("ticket", request.get("ticket"));
        args.add("conversation", request.get("conversation"));
        args.addProperty("review", current.version);
        args.addProperty("offset", offset);
        return session.link().call("repair_manifest", args);
    }

    private CompletableFuture<JsonObject> completeManifest(Draft current, JsonObject request, JsonObject first) {
        var view = session.siteReadLease();
        var manifest = new LinkedHashMap<String, Integer>();
        return appendManifest(current, request, first, first, 0, view, manifest);
    }

    private CompletableFuture<JsonObject> appendManifest(Draft current, JsonObject request, JsonObject first,
            JsonObject page, int offset, BooleanSupplier view, Map<String, Integer> manifest) {
        if (current != draft || !view.getAsBoolean() || page.has("error")
                || !(page.get("parts") instanceof JsonArray parts)) {
            return CompletableFuture.completedFuture(unknownRepairReceipt());
        }
        try {
            int total = Values.integer(first, "manifestCount", 0, 1, Integer.MAX_VALUE);
            if (unconfirmed(page, null) || !current.version.equals(Values.text(page, "design", ""))
                    || Values.integer(page, "manifestCount", 0, 1, Integer.MAX_VALUE) != total) {
                return CompletableFuture.completedFuture(unknownRepairReceipt());
            }
            if (offset == 0) {
                addManifestPart(manifest, page);
            }
            for (var element : parts) {
                if (!(element instanceof JsonObject part)) {
                    return CompletableFuture.completedFuture(unknownRepairReceipt());
                }
                addManifestPart(manifest, part);
            }
            int end = manifest.size();
            int next = Values.integer(page, "nextOffset", 0, 0, Integer.MAX_VALUE);
            if (end <= offset || end > total || next != (end == total ? 0 : end)) {
                return CompletableFuture.completedFuture(unknownRepairReceipt());
            }
            if (next == 0) {
                current.actions.clear();
                current.actions.putAll(manifest);
                current.failed = current.receiptPending = false;
                session.designProgress(size());
                first.remove("design");
                if (first.remove("nextOffset") != null) {
                    first.remove("parts");
                }
                first.addProperty("manifestComplete", true);
                first.addProperty("next", "Repair preview only. Present the complete proposal for approval.");
                return CompletableFuture.completedFuture(first);
            }
            return manifestPage(current, request, next).handle((more, failure) -> failure == null
                    ? appendManifest(current, request, first, more, next, view, manifest)
                    : CompletableFuture.completedFuture(unknownRepairReceipt())).thenCompose(result -> result);
        } catch (IllegalArgumentException invalid) {
            return CompletableFuture.completedFuture(unknownRepairReceipt());
        }
    }

    private static void addManifestPart(Map<String, Integer> manifest, JsonObject part) {
        int planned = Values.integer(part, "planned", -1, 0, Integer.MAX_VALUE);
        if (planned < 0 || !"preview".equals(Values.text(part, "phase", ""))
                || manifest.putIfAbsent(Values.id(part, "action").toString(), planned) != null) {
            throw new IllegalArgumentException("Invalid repair manifest part");
        }
    }

    private static JsonObject unknownRepairReceipt() {
        var result = Values.error("Repair preview receipt unconfirmed. Check the same preview before continuing.");
        result.addProperty("submission", "unconfirmed");
        return result;
    }

    CompletableFuture<JsonObject> submit(JsonObject args, Supplier<CompletableFuture<JsonObject>> submit) {
        if (draft.presenting || draft.approving || draft.restoring || draft.receiptPending) {
            throw new IllegalStateException("Wait for the current review operation to settle before editing.");
        }
        if (draft.version == null) {
            draft.version = UUID.randomUUID().toString();
        }

        String current = draft.version;
        boolean presented = draft.ready || draft.revisingReview;
        var request = args.get("request");
        boolean staged = request != null && draft.actions.containsKey(request.getAsString());
        args.addProperty("review", current);
        args.addProperty("preview", true);
        if (presented) {
            args.addProperty("revisePresented", true);
        }
        draft.pending++;
        CompletableFuture<JsonObject> result;
        try {
            result = submit.get();
        } catch (RuntimeException e) {
            draft.pending--;
            if (!presented) {
                draft.failed = true;
            }
            throw e;
        }

        return result.whenComplete((receipt, error) -> {
            if (!current.equals(draft.version)) {
                return;
            }
            draft.pending--;
            boolean confirmedReceipt = error == null && !unconfirmed(receipt, null) && !receipt.has("truncated");
            boolean success = confirmedReceipt && !receipt.has("error");
            String submittedDesign = success ? Values.text(receipt, "design", "") : "";
            boolean sameRequest = success && request != null && request.equals(receipt.get("action"));
            boolean repeated = sameRequest && staged && current.equals(submittedDesign)
                    && "preview".equals(Values.text(receipt, "phase", ""));
            if (success && (sameRequest && !Values.flag(receipt, "designChanged", true)
                    && !receipt.has("design") || repeated)) {
                receipt.remove("design");
                receipt.addProperty("next", "No design changes. Use the current review state.");
                startAutomatic();
                return;
            }
            boolean rejected = confirmedReceipt && receipt.has("error") && !receipt.has("action")
                    && !receipt.has("design") && "rejected".equals(Values.text(receipt, "submission", "rejected"));
            // A retry can return a live or archived receipt without staging a new action.
            boolean replay = sameRequest && !receipt.has("design") && receipt.has("phase")
                    && !"preview".equals(Values.text(receipt, "phase", ""));
            if (rejected || replay || unwrap(error) instanceof ServerLink.UnsentRequest) {
                if (draft.pending == 0 && !draft.failed && draft.repair == null && draft.actions.isEmpty()) {
                    resetActive();
                } else {
                    startAutomatic();
                }
                return;
            }
            if (!success || request != null && !sameRequest || !current.equals(submittedDesign)
                    || !"preview".equals(Values.text(receipt, "phase", ""))) {
                if (presented) {
                    requirePresentation();
                    draft.revisingReview = true;
                }
                draft.failed = true;
                return;
            }

            if (draft.ready || draft.reviewingChanges || draft.revisingReview) {
                requirePresentation();
                draft.revisingReview = presented;
            } else {
                rewindRevision++;
            }
            draft.failed = false;
            recordReceipt(receipt);
            session.designProgress(size());
            receipt.addProperty("next",
                    "Design only. Call action present after the complete proposal. No start or wait.");
        });
    }

    CompletableFuture<JsonObject> stop(JsonObject args) {
        String current = draft.version;
        if (current == null || args.has("action") && !draft.actions.containsKey(Values.text(args, "action", ""))) {
            return session.link().call("atelier_action", args);
        }

        draft.pending++;
        return session.link().call("atelier_action", args).whenComplete((reply, error) -> {
            if (!current.equals(draft.version)) {
                return;
            }
            draft.pending--;
            if (unconfirmed(reply, error)) {
                requirePresentation();
                draft.failed = true;
            } else if (error == null && !reply.has("error")) {
                if (draft.pending == 0 && draft.actions.isEmpty()) {
                    resetStoppedDraft(true);
                } else if (draft.ready) {
                    requirePresentation();
                }
            } else {
                startAutomatic();
            }
        });
    }

    private static Throwable unwrap(Throwable error) {
        while (error instanceof CompletionException && error.getCause() != null) {
            error = error.getCause();
        }
        return error;
    }

    private static boolean unconfirmed(JsonObject receipt, Throwable error) {
        return unwrap(error) instanceof ServerLink.UnconfirmedReply || receipt != null && (receipt.has("uncertain")
                || "unconfirmed".equals(Values.text(receipt, "submission", "")));
    }

    private void recordReceipt(JsonObject receipt) {
        draft.actions.put(Values.required(receipt, "action"), receipt.get("planned").getAsInt());
        receipt.remove("design");
    }

    private JsonObject request() {
        var args = new JsonObject();
        args.addProperty("version", draft.version);
        args.addProperty("conversation", session.scope);
        args.add("actions", AtelierPackets.designActions(draft.actions.keySet()));
        return args;
    }

    public CompletableFuture<JsonObject> present() {
        return present(false);
    }

    CompletableFuture<JsonObject> submitComplete() {
        return present(true);
    }

    private boolean awaitingEarlierStage() {
        return session.tasks().awaitingVerification()
                && !session.tasks().owns(draft.repair == null ? draft.version : draft.repair);
    }

    private CompletableFuture<JsonObject> present(boolean explicit) {
        if (explicit && awaitingEarlierStage()) {
            return CompletableFuture
                    .completedFuture(Values.error("Wait for the current stage readback before presenting."));
        }
        if (draft.pending > 0 || draft.receiptPending || draft.restoring && explicit) {
            return CompletableFuture.completedFuture(Values.error("Wait for the current design operation to settle."));
        }
        if (draft.approving) {
            return CompletableFuture.completedFuture(Values.error("Already starting this stage."));
        }
        if (draft.ready && !currentReview()) {
            requirePresentation();
        }
        if (draft.reviewingChanges && draft.ready) {
            return CompletableFuture.completedFuture(
                    Values.error("Read changed world positions and resubmit affected parts before presenting."));
        }

        if (draft.ready) {
            if (explicit) {
                if (session.team().blocksDelivery()) {
                    return CompletableFuture
                            .completedFuture(Values.error("Wait for delegated work before presenting."));
                }
                draft.delivered = true;
                if (draft.repair == null) {
                    session.tasks().begin(draft.version);
                }
                if (automatic && !session.constructionPaused()) {
                    return start();
                }
            }

            var answer = new JsonObject();
            answer.addProperty("presented", true);
            if (!automatic) {
                answer.addProperty("awaitingPlayer", true);
            }
            return CompletableFuture.completedFuture(answer);
        }
        if (draft.version == null || size() == 0 || draft.presenting || draft.approving
                || session.team().blocksDelivery()) {
            return CompletableFuture.completedFuture(
                    Values.error("No complete design to present. Check edits and retry, or discard and replan."));
        }

        var current = draft.version;
        long revision = rewindRevision;
        var grant = session.consentLease();
        if (!grant.getAsBoolean()) {
            return CompletableFuture.completedFuture(Values.error("Design review access expired."));
        }

        draft.pages.clear();
        draft.received.clear();
        draft.presenting = true;
        return session.link().call("design_present", request()).handle((answer, error) -> {
            if (!current.equals(draft.version)) {
                return Values.error("Design superseded");
            }

            draft.presenting = false;
            if (revision != rewindRevision || !grant.getAsBoolean()) {
                return Values.error("Design changed. Review the remaining work and present it again.");
            }
            if (error == null && "world_changed".equals(Values.text(answer, "code", ""))) {
                conflict(answer, !explicit);
                answer.remove("confirm");
                return answer;
            }

            if (error == null && "selection_required".equals(Values.text(answer, "code", ""))) {
                return answer;
            }
            boolean presented = error == null && Values.flag(answer, "presented", false);
            if (!presented || !draft.actions.entrySet().stream()
                    .allMatch(e -> e.getValue() == 0 || draft.received.contains(e.getKey()))) {
                draft.failed = true;
                if (!explicit && !automatic) {
                    session.results().notify("blocked", I18n.get("atelier.design.incomplete"));
                }

                if (error != null) {
                    throw new CompletionException(unwrap(error));
                }
                if (answer.has("error")) {
                    return answer;
                }
                if (!presented) {
                    return Values.error("Design presentation was not confirmed. Check the current proposal.");
                }
                int expected = 0;
                int received = 0;
                for (var action : draft.actions.entrySet()) {
                    if (action.getValue() > 0) {
                        expected++;
                        if (draft.received.contains(action.getKey())) {
                            received++;
                        }
                    }
                }
                return Values.error("Incomplete projection: received " + received + " of " + expected
                        + " action previews. Present the complete design again.");
            }
            draft.loaded.values().forEach(this::display);
            draft.revisingReview = draft.failed = false;
            draft.delivered = explicit;
            draft.reviewed = grant;
            draft.ready = true;
            return answer;
        }).thenCompose(answer -> {
            if (!current.equals(draft.version) || !draft.ready || !currentReview()) {
                return CompletableFuture.completedFuture(answer);
            }

            if (explicit && draft.repair == null) {
                session.tasks().begin(current);
            }
            if (automatic) {
                if (!explicit || session.constructionPaused()) {
                    revise();
                    return CompletableFuture
                            .completedFuture(Values.error("Design restored. Check and present explicitly."));
                }

                return start();
            }
            announce();
            answer.addProperty("awaitingPlayer", true);
            return CompletableFuture.completedFuture(answer);
        });
    }

    void finishTurn() {
        if (session.team().blocksDelivery()) {
            return;
        }
        if (draft.version == null) {
            session.results().seal();
            session.continueUnfinished();
            return;
        }

        announce();
        if (draft.ready || draft.presenting || draft.pending > 0 || draft.approving || draft.restoring
                || draft.receiptPending || awaitingEarlierStage() || session.constructionPaused()) {
            return;
        }
        if (size() == 0 && !draft.failed) {
            discard();
        } else if (size() > 0 && !draft.reminded && !draft.reviewingChanges) {
            draft.reminded = true;
            session.continueQuestion("[Atelier] 本阶段仍有未交稿的设计，请核对失败或遗漏的步骤。仅在符合玩家要求且设计完整时调用 atelier_action op=present。");
        }
    }

    public Runnable approvalAction() {
        var shown = draft.reviewed;
        String override = draft.confirmation;
        long revision = rewindRevision;
        return () -> {
            if (shown == draft.reviewed && revision == rewindRevision && Objects.equals(override, draft.confirmation)) {
                approve();
            }
        };
    }

    public void approve() {
        if (canApprove()) {
            start();
        }
    }

    private void startAutomatic() {
        if (automatic && submitted() && draft.delivered && !draft.failed && !draft.reviewingChanges
                && !awaitingEarlierStage()
                && !session.constructionPaused()) {
            start();
        }
    }

    private CompletableFuture<JsonObject> start() {
        if (!session.designConsentReady() || !currentReview() || !submitted() || draft.approving || draft.presenting
                || draft.restoring
                || awaitingEarlierStage()
                || automatic && (draft.confirmation != null || !draft.delivered || draft.reviewingChanges)) {
            return CompletableFuture
                    .completedFuture(Values.error("Stage cannot start until it is current and authorized."));
        }

        String current = draft.version;
        String origin = session.scope;
        long revision = rewindRevision;
        var args = request();
        boolean force = draft.confirmation != null;
        if (force) {
            args.addProperty("confirm", draft.confirmation);
        }

        draft.confirmation = null;
        draft.approving = true;
        draft.automaticApproval = automatic ? UUID.randomUUID().toString() : null;
        if (draft.automaticApproval != null) {
            args.addProperty("automaticApproval", draft.automaticApproval);
        }

        session.results().clearReview();
        session.results().phase("building");
        return session.link().call("design_approve", args).handle((answer, error) -> {
            if (!current.equals(draft.version)) {
                return Values.error("Design superseded");
            }

            draft.approving = false;
            draft.automaticApproval = null;
            boolean switched = draft.cancellingApproval;
            draft.cancellingApproval = false;
            if (session.design() != this || !origin.equals(session.scope)) {
                return Values.error("Stage approval belongs to an earlier conversation or world.");
            }
            if (error == null && Values.flag(answer, "started", false)) {
                // Construction may have started before the server stopped part of this approval.
                if (revision == rewindRevision) {
                    String key = switched ? "atelier.design.already_started" : "atelier.design.started";
                    session.event(I18n.get(key), 0, 0);
                }
                session.results().approved(current, draft.repair, answer);
                resetActive();
                overrideStarted = force;
                return answer;
            }
            if (revision != rewindRevision) {
                return Values.error("Design changed. Review the remaining work and present it again.");
            }
            if (!currentReview()) {
                requirePresentation();
                return Values.error("Stage approval expired. Check action status before retrying.");
            }
            if (error == null && Values.flag(answer, "cancelled", false)) {
                if (Values.flag(answer, "awaitingPlayer", false)) {
                    session.results().phase(automatic ? "inspect" : "planning");
                    draft.announced = false;
                    announce();
                } else {
                    requirePresentation();
                }
                return answer;
            }

            session.results().phase(automatic ? "inspect" : "planning");
            if (error == null && "world_changed".equals(Values.text(answer, "code", ""))) {
                conflict(answer, true);
                answer.remove("confirm");
                return answer;
            }

            boolean uncertain = error != null || unconfirmed(answer, null);
            if (uncertain) {
                requirePresentation();
            } else if (automatic) {
                revise();
            }
            draft.failed = true;
            if (!automatic) {
                session.results().notify("blocked",
                        I18n.get(error == null && Values.text(answer, "error", "").contains("read-only")
                                ? "atelier.design.read_only"
                                : "atelier.design.stale"));
            }

            return error == null
                    ? answer
                    : Values.error("Construction receipt missing. Check action status before retrying.");
        }).thenCompose(result -> {
            // A second, explicit switch back to automatic requires a fresh authorization.
            if (current.equals(draft.version) && revision == rewindRevision && automatic && draft.ready
                    && Values.flag(result, "cancelled", false) && Values.flag(result, "awaitingPlayer", false)) {
                return start();
            }
            return CompletableFuture.completedFuture(result);
        });
    }

    // Every action must be acknowledged by the server. Streamed display sections never grant
    // authority and can arrive or be evicted independently of a pending confirmation.
    boolean receive(JsonObject event) {
        var id = Values.text(event, "action", "");
        if (event.has("section") && event.has("stream")) {
            var manifest = draft.loaded.get(id);
            if (show != null && manifest != null && event.get("stream").equals(manifest.get("stream"))
                    && hasProjection(manifest) && Values.required(event, "design").equals(draft.version)) {
                show.accept(event, this);
            }

            return false;
        }
        if (!event.has("projection") && !event.has("stream")) {
            // The current action IDs are scoped to this version, even when a stop has no design metadata.
            if (Values.flag(event, "personal", false) && "stopped".equals(Values.text(event, "phase", ""))) {
                if (draft.version != null && draft.actions.containsKey(id)) {
                    stopped(id);
                } else if (prepared != null && prepared.actions.remove(id) != null) {
                    prepared.loaded.remove(id);
                    prepared.pages.remove(id);
                    prepared.received.remove(id);
                    prepared.ready = prepared.delivered = false;
                    prepared.reviewed = null;
                    prepared.confirmation = null;
                    if (prepared.actions.isEmpty()) {
                        prepared = null;
                        preparedReadable = null;
                    }
                }
            }

            return true;
        }
        if (!Values.required(event, "design").equals(draft.version)
                || (draft.presenting && !draft.actions.containsKey(id))) {
            return false;
        }
        if (!draft.restoring && !draft.presenting && draft.pending == 0 && !draft.receiptPending) {
            var manifest = draft.loaded.get(id);
            if (manifest != null && event.has("stream") && event.get("stream").equals(manifest.get("stream"))) {
                // Reinstall only a known stream after the renderer discarded its geometry.
                display(event);
            }
            return false;
        }

        int planned = event.get("planned").getAsInt();
        if (event.has("stream")) {
            if (planned < 0 || draft.presenting && planned != draft.actions.get(id)) {
                return false;
            }

            var last = draft.loaded.put(id, event);
            if (last == null || !event.get("stream").equals(last.get("stream"))) {
                draft.sentView = null;
            }
            draft.streamed = true;
            draft.pages.remove(id);
            draft.received.add(id);
            if (!draft.presenting) {
                if (!draft.receiptPending) {
                    draft.actions.put(id, planned);
                }
                display(event);
            }

            return false;
        }
        if (event.get("offset").getAsInt() == 0) {
            draft.pages.remove(id);
        }

        var page = draft.pages.computeIfAbsent(id, k -> new ProjectionPage());
        if (page.cursor != event.get("offset").getAsInt()) {
            return false;
        }
        page.cells.addAll(event.remove("projection").getAsJsonArray());
        page.cursor = event.remove("nextOffset").getAsInt();
        if (page.cursor != event.remove("slots").getAsInt() || page.cells.size() != planned
                || draft.presenting && planned != draft.actions.get(id)) {
            return false;
        }

        draft.pages.remove(id);
        draft.loaded.put(id, event);
        draft.received.add(id);
        event.add("cells", page.cells);
        event.addProperty("offset", 0);
        if (!draft.presenting) {
            if (!draft.receiptPending) {
                draft.actions.put(id, planned);
            }
            display(event);
        }

        return false;
    }

    void cancelReview(String cancelledReview) {
        if (cancelledReview.equals(draft.version)) {
            resetStoppedDraft(false);
        } else if (prepared != null && cancelledReview.equals(prepared.version)) {
            prepared = null;
            preparedReadable = null;
        }
    }

    private void stopped(String id) {
        draft.actions.remove(id);
        draft.pages.remove(id);
        draft.loaded.remove(id);
        draft.received.remove(id);
        if (draft.actions.isEmpty() && draft.pending == 0) {
            resetStoppedDraft(true);
        } else {
            requirePresentation();
        }
    }

    private void resetStoppedDraft(boolean retryRepair) {
        if (session.tasks().owns(draft.version)) {
            session.tasks().pause("stopped");
        }
        if (retryRepair && draft.repair != null) {
            session.results().repairStopped(draft.repair);
        }
        session.results().cancelDraft();
        resetActive();
    }

    private void requirePresentation() {
        rewindRevision++;
        draft.ready = draft.delivered = draft.announced = draft.reminded = false;
        draft.reviewingChanges = draft.revisingReview = false;
        draft.confirmation = null;
        draft.reviewed = null;
        draft.resumeWhenIdle = null;
        session.cancelRecheck();
        session.results().clearReview();
        session.results().phase("inspect");
    }

    private static boolean hasProjection(JsonObject event) {
        return event.get("planned").getAsInt() > 0;
    }

    private void display(JsonObject event) {
        if (show == null) {
            return;
        }
        if (hasProjection(event)) {
            show.accept(event, this);
        } else {
            var removal = new JsonObject();
            removal.add("dismiss", event.get("action"));
            show.accept(removal, this);
        }
    }
}
