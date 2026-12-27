package me.bluefunny.atelier.client;

import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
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
    private final Map<String, Integer> actions = new LinkedHashMap<>();
    private final Map<String, JsonArray> pages = new HashMap<>();
    private final Map<String, JsonObject> loaded = new LinkedHashMap<>();
    private BiConsumer<JsonObject, Design> show;

    void renderer(BiConsumer<JsonObject, Design> display) {
        show = display;
    }

    private String version;
    private String repair;
    private boolean presenting;
    private boolean ready;
    private boolean approving;
    private boolean failed;
    private boolean reviseAfterPresent;
    private int pending;
    private String confirmation;
    private boolean announced;
    private boolean delivered;
    private boolean reminded;
    private boolean reviewingChanges;
    private boolean overrideStarted;

    public boolean canOverride() {
        return ready() && confirmation != null && !session.constructionPaused();
    }

    public boolean canApprove() {
        return !session.constructionPaused() && ready() && (canOverride() || !locked());
    }

    void playerInput() {
        resumeWhenIdle = null;
        overrideStarted = false;
    }

    boolean superseded() {
        return overrideStarted;
    }

    boolean canReview() {
        return reviewingChanges && ready && !approving;
    }

    private void conflict(JsonObject answer, boolean forward) {
        session.cancelRecheck();
        confirmation = Values.text(answer, "confirm", "");
        if (confirmation.isEmpty()) {
            confirmation = null;
        }

        announced = true;
        reviewingChanges = true;
        failed = true;
        var feedback = answer.deepCopy();
        feedback.remove("confirm");
        if (confirmation == null) {
            ready = false;
            delivered = false;
        }

        boolean sent = forward && session.recheck(feedback);
        if (confirmation != null && !automatic && !sent) {
            session.results().notify("blocked", I18n.get("atelier.design.override_offline"));
        } else if (forward && !sent) {
            session.results().notify("blocked", I18n.get("atelier.design.stale"));
        }
    }

    private boolean automatic;
    private String automaticApproval;
    private boolean cancellingApproval;

    Design(AtelierSession session) {
        this.session = session;
    }

    public boolean automatic() {
        return automatic;
    }

    public boolean ready() {
        return ready && !automatic && !approving && !presenting && pending == 0 && !restoring
                && (confirmation != null || !session.busy() && !session.team().working() && session.queued().isEmpty());
    }

    boolean reviewing() {
        return ready || presenting;
    }

    boolean failed() {
        return failed && pending == 0;
    }

    public boolean locked() {
        return restoring || approving || presenting || pending > 0 || session.busy();
    }

    public int size() {
        return actions.values().stream().mapToInt(Integer::intValue).sum();
    }

    public boolean hasDraft() {
        return version != null;
    }

    public void automatic(boolean enabled) {
        if (enabled == automatic) {
            return;
        }
        automatic = enabled;
        if (automatic) {
            session.results().clearReview();
            announced = false;
            if (ready && !approving) {
                session.results().phase("inspect");
                if (delivered && !reviewingChanges && !session.constructionPaused()) {
                    start();
                }
            }
        } else if (automaticApproval != null && !cancellingApproval) {
            cancellingApproval = true;

            var cancel = new JsonObject();
            cancel.addProperty("version", version);
            cancel.addProperty("conversation", session.scope);
            cancel.addProperty("automaticApproval", automaticApproval);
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
        if (announced || !ready() || session.constructionPaused()) {
            return;
        }
        announced = true;
        session.event(I18n.get("atelier.design.ready"), 0, 0);
        session.results().phase("planning");
        session.results().notify("planning", I18n.get("atelier.design.ready"));
    }

    private boolean revisingReview;
    private String resumeWhenIdle;

    public boolean controls(int id) {
        return session.results().controls(id);
    }

    String interruptReview() {
        if ((!revisingReview && !ready) || version == null || approving || automatic || size() == 0) {
            return null;
        }
        confirmation = null;
        session.cancelRecheck();
        reviewingChanges = false;
        delivered = false;
        reviseAfterPresent = false;
        return version;
    }

    void resumeReview(String retained) {
        if (!retained.equals(version)) {
            return;
        }
        resumeWhenIdle = retained;
        resumeIfIdle();
    }

    private Boolean sentVisibility;
    private int sentOverview;
    private boolean streamed;
    private final Set<String> received = new HashSet<>();
    private long retryVisibility;

    void resumeIfIdle() {
        boolean show = streamed && projectionVisible();
        int overview = show ? DistantView.overview() : 0;
        if (streamed && version != null && !approving
                && (!Objects.equals(sentVisibility, show) || sentOverview != overview)
                && System.nanoTime() >= retryVisibility) {
            sentOverview = overview;
            sentVisibility = show;
            String current = version;
            var request = new JsonObject();
            request.addProperty("version", current);
            request.addProperty("conversation", session.scope);
            request.addProperty("visible", show);
            if (overview > 0) {
                request.addProperty("overviewRadius", overview);
            }

            session.link().call("projection_view", request).whenComplete((reply, failure) -> {
                if (current.equals(version) && (failure != null || reply.has("error"))) {
                    sentVisibility = null;
                    retryVisibility = System.nanoTime() + 1_000_000_000L;
                }
            });
        }

        announce();
        if (resumeWhenIdle == null || !resumeWhenIdle.equals(version) || locked() || session.team().working()) {
            return;
        }
        resumeWhenIdle = null;
        if (!ready) {
            present(false);
        }
    }

    void revise() {
        session.cancelRecheck();
        session.results().clearReview();
        announced = delivered = reminded = false;
        confirmation = null;
        reviewingChanges = false;
        if (presenting) {
            reviseAfterPresent = true;
            return;
        }
        if (approving) {
            return;
        }
        if (ready) {
            ready = false;
            revisingReview = true;
            session.link().call("design_revise", request());
            session.results().phase("inspect");
        }

        failed = false;
    }

    public boolean projected() {
        return loaded.values().stream()
                .anyMatch(event -> event.has("stream") || !event.getAsJsonArray("cells").isEmpty());
    }

    private boolean restoring;

    void beginRestore(JsonObject args) {
        if (version != null) {
            args.addProperty("version", version);
            restoring = true;
        }
    }

    void endRestore() {
        restoring = false;
    }

    void restored() {
        ready = false;
        failed = false;
        if (size() > 0) {
            present();
        } else {
            discard();
        }
    }

    boolean canAbandonRepair(String original) {
        return original.equals(repair) && !reviewing() && pending == 0 && !approving && !restoring;
    }

    public void discard() {
        if (version == null || approving) {
            return;
        }
        var args = request();
        session.tasks().pause("discarded");
        if (repair != null) {
            session.results().discardRepair(repair);
        }

        session.results().cancelDraft();
        reset();
        session.link().call("design_discard", args);
    }

    void reset() {
        session.cancelRecheck();
        session.results().clearReview();
        confirmation = null;
        reviewingChanges = false;
        overrideStarted = false;
        version = repair = automaticApproval = null;
        cancellingApproval = false;
        resumeWhenIdle = null;
        revisingReview = announced = delivered = reminded = false;
        ready = presenting = approving = failed = restoring = reviseAfterPresent = false;
        pending = 0;
        sentVisibility = null;
        streamed = false;
        retryVisibility = 0;
        received.clear();

        for (var entry : loaded.entrySet()) {
            if (show != null && entry.getValue().has("stream")) {
                var dismiss = new JsonObject();
                dismiss.addProperty("dismissWindow", entry.getKey());
                show.accept(dismiss, this);
            }
        }

        actions.clear();
        pages.clear();
        loaded.clear();
    }

    String readVersion(JsonObject args) {
        return switch (Values.text(args, "source", "design")) {
            case "world" -> null;
            case "design" -> version;
            default -> throw new IllegalArgumentException("Expected source=world or design");
        };
    }

    void describe(JsonObject context) {
        if (!session.tasks().steps().isEmpty()) {
            context.add("schedule", session.tasks().describe(false));
        }
        context.addProperty("permissionMode", automatic ? "automatic" : "manual");
        context.addProperty("review", reviewingChanges
                ? "recheck_world"
                : approving
                        ? "starting"
                        : failed
                                ? "revise"
                                : ready && !automatic
                                        ? "awaiting_player"
                                        : automatic ? "auto_on_present" : "player_on_present");
    }

    CompletableFuture<JsonObject> replan(String original, JsonObject request) {
        if (version != null) {
            throw new IllegalStateException("A design is already pending");
        }
        String current = UUID.randomUUID().toString();
        request.addProperty("review", current);
        repair = original;
        version = current;
        pending++;
        return session.link().call("repair_replan", request).whenComplete((result, error) -> {
            if (!current.equals(version)) {
                return;
            }

            pending--;
            if (error != null || !Values.flag(result, "replan", false)) {
                reset();
            }
        });
    }

    CompletableFuture<JsonObject> repair(String original, JsonObject request) {
        if (version != null) {
            throw new IllegalStateException("A design is already pending");
        }
        repair = original;
        try {
            return submit(request, () -> session.link().call("repair_apply", request)).whenComplete((result, error) -> {
                if (original.equals(repair) && actions.isEmpty() && (error != null || result.has("error"))) {
                    reset();
                }
            });
        } catch (RuntimeException ex) {
            reset();
            throw ex;
        }
    }

    CompletableFuture<JsonObject> submit(JsonObject args, Supplier<CompletableFuture<JsonObject>> submit) {
        if (session.tasks().awaitingVerification() && !session.tasks().owns(repair == null ? version : repair)) {
            throw new IllegalStateException("Wait for the current stage readback. Do not submit a second design.");
        }
        boolean repairing = canReview() && !presenting && !approving;
        if (ready && !repairing || presenting || approving) {
            throw new IllegalStateException("Wait for the player's review. Do not start or change this design.");
        }
        if (version == null) {
            version = UUID.randomUUID().toString();
        }

        String current = version;
        args.addProperty("review", current);
        args.addProperty("preview", true);
        pending++;
        CompletableFuture<JsonObject> result;
        try {
            result = submit.get();
        } catch (RuntimeException e) {
            pending--;
            failed = true;
            throw e;
        }

        return result.whenComplete((receipt, error) -> {
            if (!current.equals(version)) {
                return;
            }
            pending--;
            // A retry can return a live or archived receipt without staging a new action.
            if (error == null && receipt.has("action") && receipt.get("action").equals(args.get("request"))
                    && !receipt.has("design") && receipt.has("phase") && !receipt.has("error")) {
                if (pending == 0 && actions.isEmpty() && repair == null && !failed) {
                    reset();
                }

                return;
            }
            if (error != null || !current.equals(Values.text(receipt, "design", ""))
                    || !"preview".equals(Values.text(receipt, "phase", ""))) {
                failed = true;
                return;
            }
            if (reviewingChanges) {
                session.cancelRecheck();
                confirmation = null;
                reviewingChanges = false;
                ready = false;
                failed = false;
                session.results().phase("inspect");
            }

            failed = false;
            delivered = announced = false;
            actions.put(Values.required(receipt, "action"), receipt.get("planned").getAsInt());
            session.designProgress(size());
            receipt.remove("design");
            receipt.addProperty("next",
                    "Design only. Call action present after the complete proposal. No start or wait.");

        });
    }

    private JsonObject request() {
        var args = new JsonObject();
        args.addProperty("version", version);
        args.addProperty("conversation", session.scope);
        args.add("actions", AtelierPackets.designActions(actions.keySet()));
        return args;
    }

    public CompletableFuture<JsonObject> present() {
        return present(false);
    }

    CompletableFuture<JsonObject> submitComplete() {
        return present(true);
    }

    private CompletableFuture<JsonObject> present(boolean explicit) {
        if (canReview()) {
            return CompletableFuture.completedFuture(
                    Values.error("Read changed world positions and resubmit affected parts before presenting."));
        }

        if (ready) {
            if (approving) {
                return CompletableFuture.completedFuture(Values.error("Already starting this stage."));
            }
            if (automatic && explicit && !session.constructionPaused()) {
                return start();
            }

            var answer = new JsonObject();
            answer.addProperty("presented", true);
            return CompletableFuture.completedFuture(answer);
        }
        if (version == null || size() == 0 || pending > 0 || presenting || approving || session.team().working()) {
            return CompletableFuture.completedFuture(
                    Values.error("No complete design to present. Check edits and retry, or discard and replan."));
        }

        var current = version;
        pages.clear();
        received.clear();
        presenting = true;
        reviseAfterPresent = false;
        return session.link().call("design_present", request()).handle((answer, error) -> {
            if (!current.equals(version)) {
                return Values.error("Design superseded");
            }

            presenting = false;
            if (error == null && "world_changed".equals(Values.text(answer, "code", ""))) {
                conflict(answer, !explicit);
                answer.remove("confirm");
                return answer;
            }

            if (error == null && "selection_required".equals(Values.text(answer, "code", ""))) {
                return answer;
            }
            if (error != null || !Values.flag(answer, "presented", false) || !actions.entrySet().stream()
                    .allMatch(e -> e.getValue() == 0 || received.contains(e.getKey()))) {
                failed = true;
                if (!explicit && !automatic) {
                    session.results().notify("blocked", I18n.get("atelier.design.incomplete"));
                }

                return error == null && answer.has("error") ? answer : Values.error("Incomplete projection");
            }
            loaded.values().forEach(this::display);
            revisingReview = failed = false;
            delivered = explicit;
            ready = true;
            if (reviseAfterPresent || explicit && !session.queued().isEmpty()) {
                revise();
                return Values.error("New player input. Review it and update this design before presenting again.");
            }

            return answer;
        }).thenCompose(answer -> {
            if (!current.equals(version) || !ready) {
                return CompletableFuture.completedFuture(answer);
            }

            if (explicit && repair == null) {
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
        if (session.team().working()) {
            return;
        }
        if (version == null) {
            session.results().seal();
            session.continueUnfinished();
            return;
        }

        announce();
        if (ready || presenting || pending > 0 || approving || restoring || session.constructionPaused()) {
            return;
        }
        if (size() == 0 && !failed) {
            discard();
        } else if (size() > 0 && !reminded && !revisingReview && !reviewingChanges) {
            reminded = true;
            session.continueQuestion("[Atelier] 本阶段仍有未交稿的设计，请核对失败或遗漏的步骤。仅在符合玩家要求且设计完整时调用 atelier_action op=present。");
        }
    }

    public void approve() {
        if (canApprove()) {
            start();
        }
    }

    private CompletableFuture<JsonObject> start() {
        if (session.constructionPaused() || !ready || approving || restoring || pending > 0
                || automatic && (confirmation != null || !delivered || reviewingChanges)) {
            return CompletableFuture
                    .completedFuture(Values.error("Stage cannot start until it is current and authorized."));
        }

        String current = version;
        var args = request();
        boolean force = confirmation != null;
        if (force) {
            args.addProperty("confirm", confirmation);
        }

        confirmation = null;
        approving = true;
        automaticApproval = automatic ? UUID.randomUUID().toString() : null;
        if (automaticApproval != null) {
            args.addProperty("automaticApproval", automaticApproval);
        }

        session.results().clearReview();
        session.results().phase("building");
        return session.link().call("design_approve", args).handle((answer, error) -> {
            if (!current.equals(version)) {
                return Values.error("Design superseded");
            }

            approving = false;
            automaticApproval = null;
            boolean switched = cancellingApproval;
            cancellingApproval = false;
            if (error == null && Values.flag(answer, "cancelled", false)) {
                session.results().phase(automatic ? "inspect" : "planning");
                announced = false;
                announce();
                return answer;
            }

            if (error == null && Values.flag(answer, "started", false)) {
                session.event(I18n.get(switched ? "atelier.design.already_started" : "atelier.design.started"), 0, 0);
                session.results().approved(current, repair, answer);
                reset();
                overrideStarted = force;
                return answer;
            }

            session.results().phase(automatic ? "inspect" : "planning");
            if (error == null && "world_changed".equals(Values.text(answer, "code", ""))) {
                conflict(answer, true);
                answer.remove("confirm");
                return answer;
            }

            failed = true;
            if (automatic) {
                if (error == null && !answer.has("uncertain")) {
                    revise();
                    failed = true;
                }
            } else {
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
            if (current.equals(version) && automatic && Values.flag(result, "cancelled", false)) {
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
            var manifest = loaded.get(id);
            if (show != null && manifest != null && event.get("stream").equals(manifest.get("stream"))
                    && Values.required(event, "design").equals(version)) {
                show.accept(event, this);
            }

            return false;
        }
        if (!event.has("projection") && !event.has("stream")) {
            if (actions.containsKey(id) && "stopped".equals(Values.text(event, "phase", ""))) {
                if (!approving) {
                    actions.remove(id);
                    pages.remove(id);
                    loaded.remove(id);
                    confirmation = null;
                    reviewingChanges = false;
                    session.cancelRecheck();
                    if (actions.isEmpty() && pending == 0) {
                        session.results().cancelDraft();
                        reset();
                    } else if (ready) {
                        ready = delivered = announced = false;
                        session.results().clearReview();
                        session.results().phase("inspect");
                    }
                }
            }

            return true;
        }
        if ((!restoring && !presenting && pending == 0) || !Values.required(event, "design").equals(version)
                || (presenting && !actions.containsKey(id))) {
            return false;
        }

        int planned = event.get("planned").getAsInt();
        if (event.has("stream")) {
            if (planned <= 0 || presenting && planned != actions.get(id)) {
                return false;
            }

            var last = loaded.put(id, event);
            if (last == null || !event.get("stream").equals(last.get("stream"))) {
                sentVisibility = null;
            }
            streamed = true;
            pages.remove(id);
            received.add(id);
            if (!presenting) {
                actions.put(id, planned);
                display(event);
            }

            return false;
        }
        if (event.get("offset").getAsInt() == 0) {
            pages.remove(id);
        }

        var cells = pages.computeIfAbsent(id, k -> new JsonArray());
        if (cells.size() != event.get("offset").getAsInt()) {
            return false;
        }
        cells.addAll(event.remove("projection").getAsJsonArray());
        if (cells.size() != planned || presenting && planned != actions.get(id)) {
            return false;
        }

        pages.remove(id);
        loaded.put(id, event);
        received.add(id);
        event.add("cells", cells);
        event.addProperty("offset", 0);
        if (!presenting) {
            actions.put(id, planned);
            display(event);
        }

        return false;
    }

    private void display(JsonObject event) {
        if (show == null) {
            return;
        }
        if (!event.has("stream") && event.getAsJsonArray("cells").isEmpty()) {
            var removal = new JsonObject();
            removal.add("dismiss", event.get("action"));
            show.accept(removal, this);
        } else {
            show.accept(event, this);
        }
    }
}
