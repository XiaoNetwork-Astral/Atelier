package me.bluefunny.atelier.protocol;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Predicate;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

/** Routes one App Server thread on the client executor. The socket never owns world state. */
public final class CodexChat {
    private static final int RECENT_TERMINAL_TURNS = 256;

    public enum Delivery {
        ACCEPTED,
        REJECTED,
        UNKNOWN
    }

    private final Executor main;
    private final Mailbox mailbox;
    private final CodexTranscript transcript;
    private final Consumer<CodexTranscript.Entry> display;
    private final Runnable externalInput;
    private final BiConsumer<Long, Delivery> receipt;
    private final BiFunction<String, JsonObject, CompletableFuture<JsonObject>> request;
    private final Map<String, Long> tools = new HashMap<>();
    private final String thread;
    private final CodexModels models = new CodexModels();

    public CodexModels models() {
        return models;
    }

    private String turn;
    private CodexRequests inbox;

    public void prompts(CodexRequests requests) {
        this.inbox = requests;
    }

    private String completion;
    private String failureKey;
    private String throughTurn = "";
    private final LinkedHashMap<String, Boolean> terminalTurns = new LinkedHashMap<>();

    public String throughTurn() {
        return busy() ? "" : checkpoint();
    }

    public String checkpoint() {
        return throughTurn;
    }

    private void terminal(String id) {
        if (!id.isBlank()) {
            throughTurn = id;
            terminalTurns.putIfAbsent(id, false);
            if (terminalTurns.size() > RECENT_TERMINAL_TURNS) {
                terminalTurns.pollFirstEntry();
            }
        }
    }

    public String failureKey() {
        return failureKey;
    }

    // Only expose structured error categories. Upstream messages may contain private data.
    private static String failedTurn(JsonObject turn) {
        var error = turn.get("error");
        var info = error != null && error.isJsonObject() ? error.getAsJsonObject().get("codexErrorInfo") : null;
        String category = "unknown";
        if (info != null && info.isJsonPrimitive()) {
            category = switch (info.getAsString()) {
                case "unauthorized" -> "auth";
                case "modelNotFound" -> "model";
                case "badRequest" -> "request";
                case "usageLimitExceeded", "rateLimitExceeded" -> "limit";
                default -> "unknown";
            };
        } else if (info != null && info.isJsonObject()) {
            var data = info.getAsJsonObject();

            for (String key : List.of("httpConnectionFailed", "responseStreamConnectionFailed",
                    "responseStreamDisconnected", "responseTooManyFailedAttempts")) {
                if (data.has(key) && data.get(key).isJsonObject()) {
                    category = switch (text(data.getAsJsonObject(key), "httpStatusCode")) {
                        case "401", "403" -> "auth";
                        case "429" -> "limit";
                        default -> "upstream";
                    };
                    break;
                }
            }
        }

        return "atelier.codex.turn." + category;
    }

    private String turnModel = "";

    // A turn can finish before the server acknowledges its last start or steer request.
    public String pollCompletion(boolean waitingForAgents) {
        if (busy() || waitingForAgents && "completed".equals(completion)) {
            return null;
        }
        String status = completion;
        completion = null;
        return status;
    }

    public String speaker() {
        return turnModel.isBlank() ? models.model() : turnModel;
    }

    private String interruptedTurn;
    private String interruptingTurn;
    private long turnEvents;
    private Mailbox.Message sending;
    private String sendingId;
    private boolean observedReceipt;
    private boolean interruptOnStart;
    private boolean closed;

    public CodexChat(Executor main, Mailbox mailbox, String thread, CodexTranscript transcript,
            Consumer<CodexTranscript.Entry> display, BiConsumer<Long, Delivery> receipt,
            BiFunction<String, JsonObject, CompletableFuture<JsonObject>> request) {
        this(main, mailbox, thread, transcript, display, receipt, request, () -> {
        });
    }

    public CodexChat(Executor main, Mailbox mailbox, String thread, CodexTranscript transcript,
            Consumer<CodexTranscript.Entry> display, BiConsumer<Long, Delivery> receipt,
            BiFunction<String, JsonObject, CompletableFuture<JsonObject>> request, Runnable externalInput) {
        this.main = main;
        this.mailbox = mailbox;
        this.thread = thread;
        this.transcript = transcript;
        this.display = display;
        this.receipt = receipt;
        this.request = request;
        this.externalInput = externalInput;
    }

    private String pendingName;
    private boolean naming;
    private int nameAttempts;

    /** New threads have no persistent record until the first turn. Forks already have one. */
    public void nameNewThread(UUID scope, boolean fork) {
        pendingName = "atelier_" + scope;
        if (fork) {
            publishName();
        }
    }

    private void publishName() {
        if (pendingName == null || naming || closed || nameAttempts >= 3) {
            return;
        }
        var params = new JsonObject();
        params.addProperty("threadId", thread);
        params.addProperty("name", pendingName);
        nameAttempts++;
        naming = true;
        request.apply("thread/name/set", params).whenCompleteAsync((reply, failure) -> {
            naming = false;
            if (failure == null) {
                pendingName = null;
            }
        }, main);
    }

    public String thread() {
        return thread;
    }

    private BiConsumer<Long, String> submitted = (id, clientId) -> {
    };
    private Predicate<CodexTranscript.Entry> merge = entry -> false;

    /** Tracks display identities separately from the mailbox and the submitted selection. */
    public void trackMessages(BiConsumer<Long, String> submitted, Predicate<CodexTranscript.Entry> merge) {
        this.submitted = submitted;
        this.merge = merge;
    }

    public boolean busy() {
        return turn != null || sending != null;
    }

    public void addSelection(JsonObject context) {
        addSelection(context, null);
    }

    public void addSelection(JsonObject context, String messageId) {
        transcript.addSelections(context, messageId);
    }

    public void addSelection(JsonObject context, String messageId, Predicate<JsonObject> visible) {
        transcript.addSelections(context, messageId, visible);
    }

    private BiConsumer<String, String> answered = (turnId, itemId) -> {
    };
    private CodexTranscript.Reply reply;

    public void answered(BiConsumer<String, String> listener) {
        answered = listener;
    }

    private String compacting;
    private Runnable compacted = () -> {
    };

    public boolean compacting() {
        return compacting != null;
    }

    public void onCompacted(Runnable listener) {
        compacted = listener;
    }

    public void history(JsonObject history) {
        String id = text(history, "id");
        if (!id.isBlank() && !thread.equals(id)) {
            throw new IllegalArgumentException("History belongs to a different Codex thread");
        }
        models.attached(history);
        turnModel = models.model();
        var turns = history.getAsJsonArray("turns");
        if (turns != null) {
            for (var item : turns) {
                var previous = item.getAsJsonObject();
                if ("inProgress".equals(text(previous, "status"))) {
                    turn = text(previous, "id");
                    String model = text(previous, "model");
                    if (!model.isBlank()) {
                        turnModel = model;
                    }
                } else {
                    terminal(text(previous, "id"));
                }
            }
        }

        transcript.clearSelection();
        var replied = transcript.history(history, entry -> show(entry, false), answered, compacted);
        reply = replied != null && Objects.equals(replied.turn(), turn) ? replied : null;
    }

    public void event(JsonObject event) {
        var params = event.getAsJsonObject("params");
        if (closed || params == null || !thread.equals(text(params, "threadId"))) {
            return;
        }
        if (inbox != null && (event.has("id") || "serverRequest/resolved".equals(text(event, "method")))) {
            inbox.event(event, thread, Objects.equals(turn, interruptedTurn) ? null : turn);
            return;
        }

        switch (text(event, "method")) {
            case "thread/settings/updated" -> models.updated(params.getAsJsonObject("threadSettings"));
            case "turn/started" -> {
                String nextTurn = text(params.getAsJsonObject("turn"), "id");
                if (nextTurn.isBlank() || terminalTurns.containsKey(nextTurn)) {
                    return;
                }
                if (turn != null && !turn.equals(nextTurn)) {
                    endTurn();
                }

                String actual = text(params.getAsJsonObject("turn"), "model");
                if (!actual.isBlank() || !nextTurn.equals(turn)) {
                    turnModel = actual.isBlank() ? models.model() : actual;
                }
                completion = null;
                turn = nextTurn;
                turnEvents++;
                publishName();
                if (interruptOnStart) {
                    interrupt();
                }

                deliver();
            }
            case "turn/completed" -> {
                if (text(params.getAsJsonObject("turn"), "id").equals(turn)) {
                    publishName();
                    var completed = params.getAsJsonObject("turn");
                    terminal(turn);
                    completion = text(completed, "status");
                    if ("completed".equals(completion) && reply != null && turn.equals(reply.turn())) {
                        answered.accept(turn, reply.item());
                    }

                    failureKey = "failed".equals(completion) ? failedTurn(completed) : null;
                    endTurn();
                    deliver();
                }
            }

            case "item/started" -> {
                var item = params.getAsJsonObject("item");
                if ("contextCompaction".equals(text(item, "type"))) {
                    String id = text(item, "id");
                    if (text(params, "turnId").equals(turn) && !turn.equals(interruptedTurn)
                            && transcript.pendingCompaction(id)) {
                        compacting = id;
                    }

                    return;
                }
                if (isTool(text(item, "type")) && text(params, "turnId").equals(turn)) {
                    if (inbox != null) {
                        inbox.item(item, true);
                    }

                    tools.computeIfAbsent(text(item, "id"), key -> mailbox.beginTool());
                }
            }
            case "item/completed" -> {
                String eventTurn = text(params, "turnId");
                if (Boolean.TRUE.equals(terminalTurns.get(eventTurn))) {
                    return;
                }
                var item = params.getAsJsonObject("item");
                if ("contextCompaction".equals(text(item, "type"))) {
                    if (eventTurn.equals(turn) && !turn.equals(interruptedTurn)) {
                        if (text(item, "id").equals(compacting)) {
                            compacting = null;
                        }

                        if (transcript.completeCompaction(item)) {
                            compacted.run();
                        }
                    }
                    return;
                }
                if (inbox != null && eventTurn.equals(turn)) {
                    inbox.item(item, false);
                }

                var tool = tools.remove(text(item, "id"));
                if (tool != null) {
                    mailbox.finishTool(tool);
                }
                transcript.accept(item).ifPresent(entry -> {
                    if (eventTurn.equals(turn)) {
                        reply = entry.user() ? null : new CodexTranscript.Reply(turn, entry.id());
                    }

                    boolean current = !terminalTurns.containsKey(eventTurn) && (turn == null || eventTurn.equals(turn));
                    if (show(entry, current) && eventTurn.equals(turn) && !eventTurn.equals(interruptedTurn)) {
                        externalInput.run();
                    }
                });
                deliver();
            }
        }
    }

    private static boolean isTool(String type) {
        return switch (type) {
            case "commandExecution", "fileChange", "mcpToolCall", "dynamicToolCall", "collabAgentToolCall",
                    "webSearch", "imageView", "imageGeneration" ->
                true;
            default -> false;
        };
    }

    private boolean show(CodexTranscript.Entry entry, boolean current) {
        boolean local = false;
        if (entry.user()) {
            var submission = transcript.associate(entry, current);
            if (submission != null) {
                // A user item may arrive before the RPC response, even before the next assistant item.
                if (sending != null && sendingId.equals(entry.clientId()) && !observedReceipt) {
                    observedReceipt = true;
                    receipt.accept(sending.id(), Delivery.ACCEPTED);
                }
                Long restored = submission.confirm();
                if (restored != null) {
                    receipt.accept(restored, Delivery.ACCEPTED);
                }
                local = true;
            }
        }
        if (merge.test(entry) || local) {
            return false;
        }
        display.accept(entry);
        return entry.user();
    }

    public void refreshModels() {
        var done = models.refresh(request, main);
        if (models.resolvingDefault()) {
            done.thenRun(this::deliver);
        }
    }

    private record Boundary(String turn, String checkpoint) {
    }

    private final Map<Long, Boundary> boundaries = new HashMap<>();

    public boolean canRewind(long id) {
        return !busy() && !closed && boundaries.containsKey(id);
    }

    public CompletableFuture<Void> rewind(long id) {
        if (!canRewind(id)) {
            return CompletableFuture.failedFuture(new IllegalStateException("No complete turn"));
        }
        var boundary = boundaries.get(id);
        var params = threadParams();
        params.addProperty("beforeTurnId", boundary.turn());
        return request.apply("thread/revert", params).thenAcceptAsync(result -> {
            boundaries.keySet().removeIf(key -> key >= id);
            transcript.rewind(id);
            throughTurn = boundary.checkpoint();
            for (var terminal : terminalTurns.reversed().entrySet()) {
                if (throughTurn.equals(terminal.getKey())) {
                    break;
                }
                terminal.setValue(true);
            }
            completion = null;
        }, main);
    }

    public boolean canDeliver() {
        return !closed && sending == null && interruptingTurn == null && !models.resolvingDefault();
    }

    public void deliver() {
        if (!canDeliver()) {
            return;
        }
        sending = mailbox.pollReady();
        if (sending == null) {
            return;
        }

        sendingId = UUID.randomUUID().toString();
        transcript.submit(sendingId, sending);
        submitted.accept(sending.id(), sendingId);
        send(sendingId, true);
    }

    private void send(String clientId, boolean allowRetry) {
        var input = new JsonArray();
        var part = new JsonObject();
        part.addProperty("type", "text");
        part.addProperty("text", sending.text());
        input.add(part);
        var params = threadParams();
        params.addProperty("clientUserMessageId", clientId);
        params.add("input", input);
        String expected = turn;
        String checkpoint = throughTurn;
        long version = turnEvents;
        if (expected != null) {
            params.addProperty("expectedTurnId", expected);
        } else {
            models.apply(params);
            turnModel = models.model();
        }

        request.apply(expected == null ? "turn/start" : "turn/steer", params).whenCompleteAsync((result, failure) -> {
            if (closed) {
                return;
            }
            if (failure != null) {
                boolean rejected = failure instanceof CodexSocket.RpcException;
                if (rejected && expected != null && allowRetry) {
                    if (transcript.observed(clientId)) {
                        complete(Delivery.ACCEPTED);
                    } else {
                        reconcile(clientId, expected);
                    }
                } else {
                    complete(rejected ? Delivery.REJECTED : Delivery.UNKNOWN);
                }

                return;
            }
            if (expected == null) {
                String started = text(result.getAsJsonObject("turn"), "id");
                if (!started.isBlank()) {
                    boundaries.put(sending.id(), new Boundary(started, checkpoint));
                }
                // A fast response may have completed its entire turn before the start acknowledgement.
                if (version == turnEvents) {
                    completion = null;
                    turn = started;
                }
            }
            complete(Delivery.ACCEPTED);
        }, main);
    }

    private void reconcile(String clientId, String previous) {
        // Retry only a rejected steer, after confirming that the original turn actually ended.
        var params = threadParams();
        params.addProperty("limit", 1);
        params.addProperty("itemsView", "notLoaded");
        long version = turnEvents;
        request.apply("thread/turns/list", params).whenCompleteAsync((result, failure) -> {
            if (closed) {
                return;
            }
            if (failure != null || result.getAsJsonArray("data").isEmpty()) {
                complete(Delivery.REJECTED);
                return;
            }

            var latest = result.getAsJsonArray("data").get(0).getAsJsonObject();
            if (version == turnEvents) {
                String latestId = text(latest, "id");
                String active = "inProgress".equals(text(latest, "status")) ? latestId : null;
                if (!previous.equals(active)) {
                    if (active == null) {
                        terminal(latestId);
                    }
                    endTurn();
                    turn = active;
                    if (turn != null) {
                        completion = null;
                    }
                }
            }

            if (!previous.equals(turn)) {
                send(clientId, false);
            } else {
                complete(Delivery.REJECTED);
            }
        }, main);
    }

    private void complete(Delivery status) {
        if (status != Delivery.ACCEPTED && transcript.observed(sendingId)) {
            status = Delivery.ACCEPTED;
        }
        if (status == Delivery.ACCEPTED) {
            transcript.acceptSubmission(sendingId);
        } else if (status == Delivery.REJECTED) {
            transcript.reject(sendingId);
        } else if (status == Delivery.UNKNOWN) {
            transcript.uncertain(sendingId);
        }

        if (!observedReceipt) {
            receipt.accept(sending.id(), status);
        }
        observedReceipt = false;
        sending = null;
        sendingId = null;
        if (interruptOnStart) {
            interrupt();
        }

        deliver();
    }

    public void interrupt() {
        if (closed || interruptingTurn != null) {
            return;
        }
        interruptOnStart = turn == null && sending != null;
        if (turn == null) {
            return;
        }

        String interrupted = turn;
        if (inbox != null) {
            inbox.expireAll();
        }
        compacting = null;
        interruptedTurn = interrupted;
        interruptingTurn = interrupted;
        var params = threadParams();
        params.addProperty("turnId", interrupted);
        request.apply("turn/interrupt", params).whenCompleteAsync((result, failure) -> {
            if (closed || !interrupted.equals(interruptingTurn)) {
                return;
            }

            interruptingTurn = null;
            if (failure == null && interrupted.equals(turn)) {
                terminal(interrupted);
                endTurn();
            }
            deliver();
        }, main);
    }

    private void endTurn() {
        compacting = null;
        reply = null;
        if (inbox != null) {
            inbox.expireAll();
        }

        turnEvents++;
        turn = null;
        interruptingTurn = null;
        tools.values().forEach(mailbox::finishTool);
        tools.clear();
    }

    public void close() {
        closed = true;
        endTurn();
        if (sending != null) {
            complete(Delivery.UNKNOWN);
        }
    }

    private JsonObject threadParams() {
        var params = new JsonObject();
        params.addProperty("threadId", thread);
        return params;
    }

    private static String text(JsonObject object, String key) {
        return object != null && object.has(key) && object.get(key).isJsonPrimitive()
                ? object.get(key).getAsString()
                : "";
    }
}
