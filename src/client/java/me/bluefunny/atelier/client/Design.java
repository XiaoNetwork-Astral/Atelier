package me.bluefunny.atelier.client;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.minecraft.client.resources.language.I18n;

import me.bluefunny.atelier.protocol.Values;

/** Both modes stage edits. Only an explicit presentation may start construction in build mode. */
public final class Design {
    private final AtelierSession session;
    private final Map<String, Integer> actions = new LinkedHashMap<>();
    private final Map<String, JsonArray> pages = new HashMap<>();
    private final Map<String, JsonObject> loaded = new LinkedHashMap<>();
    private java.util.function.BiConsumer<JsonObject, Design> show;
    void renderer(java.util.function.BiConsumer<JsonObject, Design> display) {
        show = display;
    }
    private String version;
    private boolean presenting, ready, approving, failed, reviseAfterPresent;
    private int pending;
    private String confirmation;
    private long armed;
    private boolean reviewingChanges, overrideStarted;
    public boolean canOverride() {
        return ready() && pending == 0 && confirmation != null;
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
        return reviewingChanges && ready();
    }
    private void conflict(JsonObject answer, boolean forward) {
        session.cancelRecheck();
        confirmation = Values.text(answer, "confirm", "");
        if (confirmation.isEmpty())
            confirmation = null;
        armed = System.nanoTime();
        reviewingChanges = true;
        needsReview = true;
        failed = true;
        var feedback = answer.deepCopy();
        feedback.remove("confirm");
        if (confirmation == null)
            ready = false;
        boolean sent = forward && session.recheck(feedback);
        if (confirmation != null && !sent)
            session.results().notify("blocked", I18n.get("atelier.design.override_offline"));
        else if (forward && !sent)
            session.results().notify("blocked", I18n.get("atelier.design.stale"));
    }
    private boolean automatic, revealed, needsReview;

    Design(AtelierSession session) {
        this.session = session;
    }
    public boolean automatic() {
        return automatic;
    }
    public boolean ready() {
        return ready && !approving;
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
        if (enabled == automatic || enabled && (hasDraft() || locked()))
            return;
        automatic = enabled;
        revealed = false;
    }
    public boolean projectionVisible() {
        return automatic ? revealed : session.workspace().showProjection();
    }
    public void projectionVisible(boolean visible) {
        if (automatic)
            revealed = visible;
        else
            session.workspace().projectionVisible(visible);
    }
    private boolean revisingReview;
    private String resumeWhenIdle;
    public boolean controls(int id) {
        return session.results().controls(id);
    }
    String interruptReview() {
        if ((!revisingReview && !ready) || version == null || approving || automatic || size() == 0)
            return null;
        confirmation = null;
        session.cancelRecheck();
        reviewingChanges = false;
        needsReview = true;
        reviseAfterPresent = false;
        return version;
    }
    void resumeReview(String retained) {
        if (!retained.equals(version))
            return;
        resumeWhenIdle = retained;
        resumeIfIdle();
    }
    void resumeIfIdle() {
        if (resumeWhenIdle == null || !resumeWhenIdle.equals(version) || locked() || session.team().working())
            return;
        resumeWhenIdle = null;
        if (!ready)
            present(false);
    }
    void revise() {
        session.cancelRecheck();
        confirmation = null;
        reviewingChanges = false;
        if (presenting) {
            reviseAfterPresent = true;
            return;
        }
        if (approving)
            return;
        if (ready) {
            ready = false;
            revisingReview = true;
            session.link().call("design_revise", request());
            session.results().phase("inspect");
        }
        failed = false;
    }
    public boolean projected() {
        return loaded.values().stream().anyMatch(event -> !event.getAsJsonArray("cells").isEmpty());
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
        if (size() > 0)
            present();
        else
            discard();
    }
    public void discard() {
        if (version == null || approving)
            return;
        var args = request();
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
        version = null;
        resumeWhenIdle = null;
        revisingReview = revealed = needsReview = false;
        ready = presenting = approving = failed = restoring = reviseAfterPresent = false;
        pending = 0;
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
        context.addProperty("constructionMode", automatic ? "build" : "design");
        context.addProperty("review",
                reviewingChanges
                        ? "recheck_world"
                        : ready
                                ? "awaiting_player"
                                : automatic && !needsReview ? "auto_on_present" : "player_on_present");
    }

    CompletableFuture<JsonObject> submit(JsonObject args, Supplier<CompletableFuture<JsonObject>> submit) {
        boolean repairing = canReview() && !presenting && !approving;
        if (ready && !repairing || presenting || approving)
            throw new IllegalStateException("Wait for the player's review. Do not start or change this design.");
        if (version == null)
            version = UUID.randomUUID().toString();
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
            if (!current.equals(version))
                return;
            pending--;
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
            if (receipt.has("excludedTotal"))
                needsReview = true;
            actions.put(Values.required(receipt, "action"), receipt.get("planned").getAsInt());
            receipt.remove("design");
            receipt.addProperty("next",
                    "Design only. Call action present after the complete proposal. No start or wait.");

        });
    }

    private JsonObject request() {
        var args = new JsonObject();
        args.addProperty("version", version);
        args.addProperty("conversation", session.scope);
        args.add("actions", me.bluefunny.atelier.network.AtelierPackets.designActions(actions.keySet()));
        return args;
    }
    public CompletableFuture<JsonObject> present() {
        return present(false);
    }

    CompletableFuture<JsonObject> submitComplete() {
        return present(true);
    }

    private CompletableFuture<JsonObject> present(boolean explicit) {
        if (canReview())
            return CompletableFuture.completedFuture(
                    Values.error("Read changed world positions and resubmit affected parts before presenting."));
        if (ready) {
            var answer = new JsonObject();
            answer.addProperty("presented", true);
            return CompletableFuture.completedFuture(answer);
        }
        if (version == null || size() == 0 || pending > 0 || presenting || approving || session.team().working())
            return CompletableFuture.completedFuture(
                    Values.error("No complete design to present. Check edits and retry, or discard and replan."));
        var current = version;
        pages.clear();
        loaded.clear();
        presenting = true;
        reviseAfterPresent = false;
        return session.link().call("design_present", request()).handle((answer, error) -> {
            if (!current.equals(version))
                return Values.error("Design superseded");
            presenting = false;
            if (error == null && "world_changed".equals(Values.text(answer, "code", ""))) {
                conflict(answer, !explicit);
                return answer;
            }
            if (error == null && "selection_required".equals(Values.text(answer, "code", "")))
                return answer;
            if (error != null || !Values.flag(answer, "presented", false) || !actions.entrySet().stream()
                    .allMatch(e -> e.getValue() == 0 || loaded.containsKey(e.getKey()))) {
                needsReview = true;
                session.results().notify("blocked", I18n.get("atelier.design.incomplete"));
                return error == null && answer.has("error") ? answer : Values.error("Incomplete projection");
            }
            loaded.values().forEach(this::display);
            revisingReview = false;
            ready = true;
            if (reviseAfterPresent || explicit && !session.queued().isEmpty()) {
                revise();
                return Values.error("New player input. Review it and update this design before presenting again.");
            }
            return answer;
        }).thenCompose(answer -> {
            if (!current.equals(version) || !ready)
                return CompletableFuture.completedFuture(answer);
            boolean allowed = automatic && explicit && !needsReview && !failed;
            if (allowed)
                return start().thenApply(started -> {
                    if (started)
                        answer.addProperty("started", true);
                    else
                        answer.addProperty("awaitingPlayer", true);
                    return answer;
                });
            session.event(I18n.get("atelier.design.ready"), 0, 0);
            session.results().phase("planning");
            session.results().notify("planning", I18n.get("atelier.design.ready"));
            answer.addProperty("awaitingPlayer", true);
            return CompletableFuture.completedFuture(answer);
        });
    }
    void finishTurn() {
        if (session.team().working())
            return;
        if (version == null)
            session.results().seal();
        if (version != null && !ready && !presenting && pending == 0 && !approving && !failed) {
            if (size() == 0)
                discard();
            else
                present();
        }
    }
    public void approve() {
        if (canApprove() && (!canOverride() || System.nanoTime() - armed >= 300_000_000L))
            start();
    }

    private CompletableFuture<Boolean> start() {
        if (session.constructionPaused())
            return CompletableFuture.completedFuture(false);
        String current = version;
        var args = request();
        boolean force = confirmation != null;
        if (force)
            args.addProperty("confirm", confirmation);
        confirmation = null;
        approving = true;
        session.results().phase("building");
        return session.link().call("design_approve", args).handle((answer, error) -> {
            if (!current.equals(version))
                return false;
            approving = false;
            if (error == null && Values.flag(answer, "started", false)) {
                session.event(I18n.get("atelier.design.started"), 0, 0);
                session.results().seal();
                reset();
                overrideStarted = force;
                return true;
            } else {
                session.results().phase("planning");
                if (error == null && "world_changed".equals(Values.text(answer, "code", ""))) {
                    conflict(answer, true);
                    return false;
                }
                session.results().notify("blocked",
                        I18n.get(error == null && Values.text(answer, "error", "").contains("read-only")
                                ? "atelier.design.read_only"
                                : "atelier.design.stale"));
                return false;
            }
        });
    }
    // Only fully assembled projections reach the renderer. A missing page blocks approval.
    boolean receive(JsonObject event) {
        var id = Values.text(event, "action", "");
        if (!event.has("projection")) {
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
                        ready = false;
                        needsReview = true;
                        present(false);
                    }
                }
            }
            return true;
        }
        if ((!restoring && !presenting && pending == 0) || !Values.required(event, "design").equals(version)
                || (presenting && !actions.containsKey(id)))
            return false;
        int planned = event.get("planned").getAsInt();
        if (event.get("offset").getAsInt() == 0)
            pages.remove(id);
        var cells = pages.computeIfAbsent(id, k -> new JsonArray());
        if (cells.size() != event.get("offset").getAsInt())
            return false;
        cells.addAll(event.remove("projection").getAsJsonArray());
        if (cells.size() != planned || presenting && planned != actions.get(id))
            return false;
        pages.remove(id);
        loaded.put(id, event);
        event.add("cells", cells);
        event.addProperty("offset", 0);
        if (!presenting) {
            actions.put(id, planned);
            display(event);
        }
        return false;
    }
    private void display(JsonObject event) {
        if (show == null)
            return;
        if (event.getAsJsonArray("cells").isEmpty()) {
            var removal = new JsonObject();
            removal.add("dismiss", event.get("action"));
            show.accept(removal, this);
        } else
            show.accept(event, this);
    }
}
