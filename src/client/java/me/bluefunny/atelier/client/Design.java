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

/** One player-owned revision. Only the local approval control can commit it. */
public final class Design {
    private final AtelierSession session;
    private final Map<String, Integer> actions = new LinkedHashMap<>();
    private final Map<String, JsonArray> pages = new HashMap<>();
    private final Map<String, JsonObject> loaded = new LinkedHashMap<>();
    private java.util.function.Consumer<JsonObject> show;
    void renderer(java.util.function.Consumer<JsonObject> display) {
        show = display;
    }
    private String version;
    private boolean presenting, ready, approving, failed;
    private int pending;
    private boolean direct;

    Design(AtelierSession session) {
        this.session = session;
    }
    public boolean direct() {
        return direct;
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
    public void toggle() {
        direct = !direct;
    }
    boolean revise() {
        if (approving || presenting)
            return false;
        if (ready) {
            ready = false;
            session.link().call("design_revise", request());
            session.results().phase("inspect");
        }
        failed = false;
        return true;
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
        session.results().clearReview();
        version = null;
        ready = presenting = approving = failed = restoring = false;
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
        context.addProperty("constructionMode", direct && !hasDraft() ? "direct" : "design");
        if (!direct || hasDraft())
            context.addProperty("review",
                    ready
                            ? "awaiting_player"
                            : "incremental projection; submit only changes, then action present; never start");
    }
    CompletableFuture<JsonObject> submit(JsonObject args, Supplier<CompletableFuture<JsonObject>> submit) {
        args.remove("review");
        if (direct && !hasDraft())
            return submit.get();
        if (ready || presenting || approving)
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
            actions.put(Values.required(receipt, "action"), receipt.get("planned").getAsInt());
            session.results().proposal(receipt);
            receipt.remove("design");
            receipt.addProperty("next",
                    "Design only. Call action present after the complete proposal. No start or wait.");

        });
    }

    private JsonObject request() {
        var args = new JsonObject();
        args.addProperty("version", version);
        args.add("actions", me.bluefunny.atelier.network.AtelierPackets.designActions(actions.keySet()));
        return args;
    }
    public CompletableFuture<JsonObject> present() {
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
        return session.link().call("design_present", request()).handle((answer, error) -> {
            if (!current.equals(version))
                return Values.error("Design superseded");
            presenting = false;
            if (error != null || !Values.flag(answer, "presented", false) || !actions.entrySet().stream()
                    .allMatch(e -> e.getValue() == 0 || loaded.containsKey(e.getKey()))) {
                session.results().notify("blocked", I18n.get("atelier.design.incomplete"));
                return error == null && answer.has("error") ? answer : Values.error("Incomplete projection");
            }
            loaded.values().forEach(this::display);
            ready = true;
            session.event(I18n.get("atelier.design.ready"), 0, 0);
            session.results().phase("planning");
            session.results().notify("planning", I18n.get("atelier.design.ready"));
            return answer;
        });
    }
    void finishTurn() {
        if (session.team().working())
            return;
        if (version == null)
            session.results().seal();
        if (version != null && !ready && !presenting && pending == 0 && !approving && !failed)
            present();
    }
    public void approve() {
        if (!ready || locked())
            return;
        String current = version;
        approving = true;
        session.results().phase("building");
        session.link().call("design_approve", request()).whenComplete((answer, error) -> {
            if (!current.equals(version))
                return;
            approving = false;
            if (error == null && Values.flag(answer, "started", false)) {
                session.event(I18n.get("atelier.design.started"), 0, 0);
                session.results().seal();
                reset();
            } else {
                session.results().phase("planning");
                session.results().notify("blocked",
                        I18n.get(error == null && Values.text(answer, "error", "").contains("read-only")
                                ? "atelier.design.read_only"
                                : "atelier.design.stale"));
            }
        });
    }
    // Only fully assembled projections reach the renderer. A missing page blocks approval.
    boolean receive(JsonObject event) {
        var id = Values.text(event, "action", "");
        if (!event.has("projection")) {
            if (actions.containsKey(id) && "stopped".equals(Values.text(event, "phase", ""))) {
                if (!approving)
                    discard();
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
            show.accept(removal);
        } else
            show.accept(event);
    }
}
