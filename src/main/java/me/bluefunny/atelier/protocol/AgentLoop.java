package me.bluefunny.atelier.protocol;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.Future.State;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;

/** A client-thread conversation. Tool results, including images, stay out of visible chat. */
public final class AgentLoop {
    private static final JsonPrimitive REDACTED_REPORT = new JsonPrimitive(
            "{\"text\":\"The automatic verification report is no longer available.\"}");
    private static final JsonPrimitive REDACTED_RECEIPT = new JsonPrimitive(
            "Verification evidence is unavailable. Use the current authorized report.");
    private static final JsonPrimitive REDACTED_ARGUMENTS = new JsonPrimitive("{}");
    private static final Set<String> VERIFICATION_OPERATIONS = Set.of(
            "repair", "repair_accept", "repair_end", "repair_page", "repair_replan");

    private final Executor main;
    private final Function<JsonArray, CompletableFuture<JsonObject>> complete;
    private final BiFunction<String, JsonObject, CompletableFuture<JsonObject>> invoke;
    private final Consumer<String> visible;
    private final Consumer<String> failed;
    private final Consumer<List<Mailbox.Message>> playerInput;
    private Runnable answered = () -> {
    };

    public void answered(Runnable listener) {
        answered = listener;
    }

    private Supplier<ModelConnection> provider = () -> null;
    private ModelConnection lastProvider;
    private String lastModel;
    private final RuntimeException superseded = new IllegalStateException("New input before retry");
    private long learnedBudget = Long.MAX_VALUE;
    private long learnedNativeBudget = Long.MAX_VALUE;
    private long learnedSummaryBudget = Long.MAX_VALUE;
    private boolean nativeUnavailable;
    private ModelRequests.Retry retry;
    private Runnable compacted = () -> {
    };

    public void context(Supplier<ModelConnection> provider, Runnable compacted) {
        this.provider = provider;
        this.compacted = compacted;
    }

    private final JsonArray history = new JsonArray();
    private final List<Mailbox.Message> waiting = new ArrayList<>();
    private Long independentInput;
    private Long batchStart;
    private CompletableFuture<JsonObject> thinking;
    private CompletableFuture<JsonObject> liveRequest;
    private boolean working;
    private ActiveTools active;
    private long generation;
    private long requestSequence;

    public AgentLoop(Executor main, Function<JsonArray, CompletableFuture<JsonObject>> complete,
            BiFunction<String, JsonObject, CompletableFuture<JsonObject>> invoke, Consumer<String> visible,
            Consumer<String> failed) {
        this(main, complete, invoke, visible, failed, messages -> {
        });
    }

    public AgentLoop(Executor main, Function<JsonArray, CompletableFuture<JsonObject>> complete,
            BiFunction<String, JsonObject, CompletableFuture<JsonObject>> invoke, Consumer<String> visible,
            Consumer<String> failed, Consumer<List<Mailbox.Message>> playerInput) {
        this.main = main;
        this.complete = complete;
        this.invoke = invoke;
        this.visible = visible;
        this.failed = failed;
        this.playerInput = playerInput;
        history.add(message("system", BuildingGuidance.INSTRUCTIONS));
    }

    public void guidance(ToolRole role) {
        if (role != ToolRole.LEAD) {
            history.get(0).getAsJsonObject().addProperty("content", BuildingGuidance.worker(role));
        }
    }

    /** Restore visible chat without replaying old tool or selection data. */
    public void restore(List<ConversationStore.Message> messages, List<TaskPlan.Step> steps) {
        if (history.size() != 1 || busy()) {
            throw new IllegalStateException("Conversation already started");
        }
        for (var entry : messages) {
            if (Set.of("compacted", "undelivered", "delivery_unknown").contains(entry.card())) {
                continue;
            }
            if (entry.card().equals("decision") || entry.card().equals("plan")) {
                var record = new JsonObject();
                record.addProperty("historical_" + entry.card(), entry.text());
                record.addProperty("result", entry.author());
                history.add(message("assistant", record.toString()));
                continue;
            }
            if (!entry.card().isEmpty()) {
                var answer = new JsonObject();
                answer.addProperty("question", entry.text());
                answer.addProperty("answer", entry.author());
                answer.addProperty("skipped", entry.card().equals("skipped"));
                history.add(message("assistant", answer.toString()));
                continue;
            }
            if (entry.player()) {
                var input = new JsonObject();
                input.addProperty("text", entry.text());
                history.add(message("user", input.toString()));
            } else {
                history.add(message("assistant", entry.text()));
            }
        }

        if (!steps.isEmpty()) {
            var progress = new JsonArray();
            for (var step : steps) {
                var item = new JsonObject();
                item.addProperty("id", step.id());
                item.addProperty("title", step.title());
                item.addProperty("done", step.done());
                progress.add(item);
            }
            history.add(message("assistant", "Historical task progress: " + progress));
        }
        if (history.size() > 1) {
            history.add(message("system", "The player has reconnected. Previous messages are history only. "
                    + "Old decisions and progress are not authorization. Never resume or repeat prior actions. "
                    + "Check the current world and selections, permissions and outstanding receipts "
                    + "before acting on a new request."));
        }
    }

    public boolean busy() {
        return thinking != null || working;
    }

    public ModelRequests.Retry retry() {
        return retry;
    }

    private void retry(long turn, ModelRequests.Retry progress) {
        if (generation == turn) {
            retry = progress;
        }
    }

    public void submit(List<Mailbox.Message> messages) {
        if (messages.isEmpty()) {
            return;
        }
        waiting.addAll(messages);
        resumeQueued();
    }

    private final Map<Long, JsonObject> boundaries = new HashMap<>();
    private final Map<Long, VerificationScope> verificationInputs = new HashMap<>();
    private final Map<String, VerificationScope> verificationTickets = new HashMap<>();
    // Compaction sees only the public record; live model requests can also see current repair evidence.
    private final Map<JsonObject, VerificationBody> verificationBodies = new IdentityHashMap<>();

    private static final class VerificationScope {
        final String stage;
        boolean redacted;

        VerificationScope(String stage) {
            this.stage = stage;
        }
    }

    private record VerificationBody(VerificationScope scope, JsonObject message, String field, JsonElement value) {
    }

    private long verificationRevision;

    public void verificationInput(long id, String stage, String ticket) {
        verificationInputs.put(id, verificationTickets.computeIfAbsent(ticket, key -> new VerificationScope(stage)));
    }

    public void redactVerification(String stage) {
        for (var scope : verificationTickets.values()) {
            if (scope.stage.equals(stage)) {
                scope.redacted = true;
            }
        }
        waiting.removeIf(entry -> {
            var scope = verificationInputs.get(entry.id());
            return scope != null && scope.redacted;
        });
        verificationInputs.values().removeIf(scope -> scope.redacted);
        if (verificationBodies.isEmpty()) {
            return;
        }
        Set<JsonObject> changed = Collections.newSetFromMap(new IdentityHashMap<>());
        verificationBodies.values().removeIf(body -> {
            if (!body.scope().redacted) {
                return false;
            }
            changed.add(body.message());
            return true;
        });
        if (!changed.isEmpty()) {
            verificationRevision++;
            for (int i = 0; i < history.size(); i++) {
                if (changed.contains(history.get(i))) {
                    discardThinking(history, i);
                    break;
                }
            }
            if (active != null) {
                discardThinking(active.reply());
            }
            if (thinking != null) {
                // Abort the logical request, even if the transport cannot be cancelled.
                thinking.cancel(true);
            }
        }
    }

    private static void discardThinking(JsonArray messages, int start) {
        for (int i = start; i < messages.size(); i++) {
            discardThinking(messages.get(i).getAsJsonObject());
        }
    }

    private static void discardThinking(JsonObject reply) {
        if (reply.get("messages_blocks") instanceof JsonArray blocks) {
            blocks.asList().removeIf(block -> {
                String type = Values.text(block.getAsJsonObject(), "type", "");
                return type.equals("thinking") || type.equals("redacted_thinking");
            });
        }
        if (reply.get("responses_output") instanceof JsonArray replay) {
            replay.asList().removeIf(item -> "reasoning".equals(Values.text(item.getAsJsonObject(), "type", "")));
        }
    }

    private void protectVerification(JsonObject message, JsonObject record, VerificationScope scope,
            String field, JsonElement replacement) {
        if (!scope.redacted) {
            verificationBodies.put(record, new VerificationBody(scope, message, field, record.get(field)));
        }
        record.add(field, replacement);
    }

    private VerificationScope archiveVerificationCall(JsonObject reply, JsonObject call) {
        if (verificationTickets.isEmpty()) {
            return null;
        }
        if (!(call.get("function") instanceof JsonObject function)
                || !"atelier_action".equals(Values.text(function, "name", ""))) {
            return null;
        }
        try {
            var parsed = JsonParser.parseString(Values.text(function, "arguments", ""));
            if (parsed.isJsonObject()) {
                var args = parsed.getAsJsonObject();
                var scope = verificationTickets.get(Values.text(args, "ticket", ""));
                if (scope != null && VERIFICATION_OPERATIONS.contains(Values.text(args, "op", ""))) {
                    protectVerification(reply, function, scope, "arguments", REDACTED_ARGUMENTS);
                    var id = call.get("id");
                    if (reply.get("messages_blocks") instanceof JsonArray blocks) {
                        for (var item : blocks) {
                            var block = item.getAsJsonObject();
                            if ("tool_use".equals(Values.text(block, "type", "")) && id.equals(block.get("id"))) {
                                protectVerification(reply, block, scope, "input", new JsonObject());
                                break;
                            }
                        }
                    }
                    if (reply.get("responses_output") instanceof JsonArray replay) {
                        for (var item : replay) {
                            var output = item.getAsJsonObject();
                            if ("function_call".equals(Values.text(output, "type", ""))
                                    && id.equals(output.get("call_id"))) {
                                protectVerification(reply, output, scope, "arguments", REDACTED_ARGUMENTS);
                                break;
                            }
                        }
                    }
                    return scope;
                }
            }
        } catch (JsonParseException malformed) {
            // The normal invocation path already reports invalid arguments.
        }
        return null;
    }

    private JsonElement restoreVerification(JsonElement entry) {
        if (entry instanceof JsonObject original) {
            var copy = new JsonObject();
            var body = verificationBodies.get(original);
            for (var field : original.entrySet()) {
                String key = field.getKey();
                copy.add(key, body != null && body.field().equals(key)
                        ? body.value().deepCopy()
                        : restoreVerification(field.getValue()));
            }
            return copy;
        }
        if (entry instanceof JsonArray original) {
            var copy = new JsonArray(original.size());
            for (var element : original) {
                copy.add(restoreVerification(element));
            }
            return copy;
        }
        return entry;
    }

    private void pruneVerificationBodies() {
        if (!verificationBodies.isEmpty()) {
            Set<JsonObject> retained = Collections.newSetFromMap(new IdentityHashMap<>());
            history.forEach(entry -> retained.add(entry.getAsJsonObject()));
            verificationBodies.values().removeIf(body -> !retained.contains(body.message()));
        }
    }

    public boolean canRewind(long id) {
        return !busy() && boundaries.containsKey(id);
    }

    public void rewind(long id) {
        if (!canRewind(id)) {
            throw new IllegalStateException("Message is unavailable");
        }
        var first = boundaries.get(id);
        while (history.size() > 1 && history.remove(history.size() - 1) != first) {
        }

        boundaries.keySet().removeIf(key -> key >= id);
        pruneVerificationBodies();
    }

    public String appendQueued(long id, String text, JsonObject context) {
        if (waiting.isEmpty()) {
            return null;
        }
        var tail = waiting.getLast();
        if (tail.id() != id || verificationInputs.containsKey(id)) {
            return null;
        }
        var merged = tail.append(text, context);
        if (merged == null) {
            return null;
        }
        waiting.set(waiting.size() - 1, merged);
        return merged.text();
    }

    public void redact(Consumer<JsonObject> filter) {
        waiting.forEach(message -> message.redact(filter));
    }

    public boolean withdraw(long id) {
        for (int i = 0; i < waiting.size(); i++) {
            if (waiting.get(i).id() == id) {
                waiting.remove(i);
                verificationInputs.remove(id);
                return true;
            }
        }
        return false;
    }

    public void resumeQueued() {
        if (!busy() && !waiting.isEmpty()) {
            next();
        }
    }

    public void interrupt() {
        generation++;
        waiting.clear();
        verificationInputs.clear();
        independentInput = null;
        batchStart = null;
        retry = null;
        if (active != null) {
            record(active, true);
            active = null;
        }

        working = false;
        liveRequest = null;
        if (thinking != null) {
            history.add(message("system", "The previous model request was interrupted; do not assume it completed."));
            thinking.cancel(true);
            thinking = null;
        }
    }

    private void next() {
        if (!waiting.isEmpty()) {
            batchStart = waiting.getFirst().id();
            for (var entry : waiting) {
                var input = new JsonObject();
                input.addProperty("text", entry.text());
                input.add("selection", entry.context());
                var message = message("user", input.toString());
                Long id = entry.id();
                var verification = verificationInputs.remove(id);
                if (verification != null) {
                    protectVerification(message, message, verification, "content", REDACTED_REPORT);
                } else {
                    independentInput = id;
                }
                history.add(message);
                boundaries.put(id, message);
            }

            var inputs = List.copyOf(waiting);
            waiting.clear();
            playerInput.accept(inputs);
        }
        var current = provider.get();
        String model = current == null ? "" : current.provider();
        if (current != lastProvider || !Objects.equals(model, lastModel)) {
            lastProvider = current;
            lastModel = model;
            learnedBudget = Long.MAX_VALUE;
            learnedNativeBudget = Long.MAX_VALUE;
            learnedSummaryBudget = Long.MAX_VALUE;
            nativeUnavailable = false;
        }
        request(generation, current);
    }

    private JsonArray liveHistory() {
        return verificationBodies.isEmpty() ? history : restoreVerification(history).getAsJsonArray();
    }

    private CompletableFuture<JsonObject> send(long turn, long revision,
            Supplier<CompletableFuture<JsonObject>> request) {
        return ModelRequests.send(main, () -> {
            if (revision != verificationRevision || !waiting.isEmpty()) {
                return CompletableFuture.failedFuture(superseded);
            }
            liveRequest = request.get();
            return liveRequest;
        }, progress -> retry(turn, progress));
    }

    private boolean hasRemainingInput() {
        if (independentInput != null && boundaries.containsKey(independentInput)) {
            return true;
        }
        return batchStart != null && !verificationBodies.isEmpty() && boundaries.entrySet().stream()
                .anyMatch(entry -> entry.getKey() >= batchStart && verificationBodies.containsKey(entry.getValue()));
    }

    private void resumeAfterRevocation() {
        if (!waiting.isEmpty()) {
            resumeQueued();
        } else if (hasRemainingInput()) {
            // Use retained current work as context without delivering its original instruction again.
            history.add(message("system", "The verification report was withdrawn. Continue only authorized "
                    + "unfinished work. Do not repeat completed actions or act on the withdrawn report."));
            next();
        }
    }

    private void resumeAfterRevocation(long turn, long sequence, CompletableFuture<JsonObject> retired) {
        if (retired == null || retired.isDone() || !waiting.isEmpty()) {
            resumeAfterRevocation();
        } else if (hasRemainingInput()) {
            // Let a fresh submission take over while the old transport finishes closing.
            retired.whenCompleteAsync((ignored, failure) -> {
                if (generation == turn && requestSequence == sequence && !busy()) {
                    try {
                        resumeAfterRevocation();
                    } catch (RuntimeException invalid) {
                        reportFailure(invalid, false);
                    }
                }
            }, main);
        }
    }

    private void request(long turn, ModelConnection current) {
        long revision = verificationRevision;
        long sequence = ++requestSequence;
        try {
            var live = liveHistory();
            if (current != null && compactIfNeeded(turn, current, live, turnBudget(current))) {
                return;
            }

            var sent = new JsonArray[1];
            thinking = send(turn, revision, () -> {
                var input = sent[0] == null ? live : liveHistory();
                sent[0] = input == history ? history.deepCopy() : input;
                return complete.apply(sent[0]);
            });
            thinking.whenCompleteAsync((reply, failure) -> {
                if (generation != turn) {
                    return;
                }
                var transport = liveRequest;
                thinking = null;
                liveRequest = null;
                retry = null;
                try {
                    if (revision != verificationRevision) {
                        resumeAfterRevocation(turn, sequence, transport);
                    } else if (failure == null) {
                        handle(turn, reply);
                    } else if (ModelRequests.cause(failure) == superseded) {
                        next();
                    } else if (!recoverWindow(turn, current, sent[0], ModelConnection.Purpose.TURN, failure)) {
                        reportFailure(failure, false);
                    }
                } catch (RuntimeException invalid) {
                    reportFailure(invalid, false);
                }
            }, main);
        } catch (RuntimeException failure) {
            reportFailure(failure, false);
        }
    }

    private long turnBudget(ModelConnection current) {
        return Math.min(learnedBudget, ContextWindow.budget(current));
    }

    private long compactionBudget(long turnBudget, ModelConnection.Purpose purpose) {
        return Math.min(turnBudget, purpose == ModelConnection.Purpose.COMPACT
                ? learnedNativeBudget
                : learnedSummaryBudget);
    }

    private boolean tryCompaction(long turn, ModelConnection current, JsonArray live,
            long turnBudget, ModelConnection.Purpose purpose) {
        var plan = ContextWindow.plan(history, live, turnBudget, compactionBudget(turnBudget, purpose), current,
                purpose);
        if (plan == null) {
            return false;
        }
        condense(turn, current, plan, purpose);
        return true;
    }

    private boolean compactIfNeeded(long turn, ModelConnection current, JsonArray live, long turnBudget) {
        return (current.nativeCompaction() && !nativeUnavailable
                && tryCompaction(turn, current, live, turnBudget, ModelConnection.Purpose.COMPACT))
                || tryCompaction(turn, current, live, turnBudget, ModelConnection.Purpose.SUMMARY);
    }

    private boolean recoverWindow(long turn, ModelConnection current, JsonArray rejected,
            ModelConnection.Purpose purpose, Throwable failure) {
        if (current == null || !ContextWindow.overflow(failure)) {
            return false;
        }
        // Learn from the rejected payload and do not shrink ordinary turns after a summary-only overflow.
        long budget = turnBudget(current);
        long limit = purpose == ModelConnection.Purpose.TURN ? budget : compactionBudget(budget, purpose);
        long smaller = Math.min(limit, ContextWindow.size(rejected, current, purpose)) * 2 / 3;
        if (smaller <= 0 && purpose != ModelConnection.Purpose.COMPACT) {
            return false;
        }
        var live = liveHistory();
        if (purpose == ModelConnection.Purpose.TURN) {
            long previous = learnedBudget;
            learnedBudget = smaller;
            if (compactIfNeeded(turn, current, live, smaller)) {
                return true;
            }
            learnedBudget = previous;
            return false;
        }
        var plan = ContextWindow.plan(history, live, budget, smaller, current, purpose);
        if (purpose == ModelConnection.Purpose.COMPACT) {
            learnedNativeBudget = smaller;
            if (plan == null) {
                return tryCompaction(turn, current, live, budget, ModelConnection.Purpose.SUMMARY);
            }
        } else {
            if (plan == null) {
                return false;
            }
            learnedSummaryBudget = smaller;
        }
        condense(turn, current, plan, purpose);
        return true;
    }

    private void useSummary(long turn, ModelConnection current) {
        nativeUnavailable = true;
        if (!waiting.isEmpty()) {
            next();
        } else if (!tryCompaction(turn, current, liveHistory(), turnBudget(current), ModelConnection.Purpose.SUMMARY)) {
            reportFailure("context_compaction_failed");
        }
    }

    private void condense(long turn, ModelConnection current, ContextWindow.Plan plan,
            ModelConnection.Purpose purpose) {
        boolean nativeRequest = purpose == ModelConnection.Purpose.COMPACT;
        var input = plan.request(nativeRequest);
        if (!verificationBodies.isEmpty()) {
            discardThinking(input, 0);
        }
        long revision = verificationRevision;
        thinking = send(turn, revision, () -> current.condense(input, nativeRequest));
        thinking.whenCompleteAsync((reply, failure) -> {
            if (generation != turn) {
                return;
            }
            thinking = null;
            liveRequest = null;
            retry = null;
            try {
                if (revision != verificationRevision) {
                    resumeAfterRevocation();
                } else if (failure == null) {
                    try {
                        plan.apply(history, reply, nativeRequest);
                    } catch (ServiceError invalidSummary) {
                        if (nativeRequest) {
                            useSummary(turn, current);
                        } else {
                            reportFailure("context_compaction_failed");
                        }
                        return;
                    }
                    Set<JsonObject> retained = Collections.newSetFromMap(new IdentityHashMap<>());
                    history.forEach(entry -> retained.add(entry.getAsJsonObject()));
                    boundaries.values().removeIf(entry -> !retained.contains(entry));
                    pruneVerificationBodies();
                    compacted.run();
                    if (waiting.isEmpty()) {
                        request(turn, current);
                    } else {
                        next();
                    }
                } else if (ModelRequests.cause(failure) == superseded) {
                    next();
                } else if (nativeRequest && ContextWindow.unsupported(failure)) {
                    useSummary(turn, current);
                } else if (!recoverWindow(turn, current, input, purpose, failure)) {
                    reportFailure(failure, true);
                }
            } catch (RuntimeException invalid) {
                reportFailure(invalid, true);
            }
        }, main);
    }

    private void reportFailure(String reason) {
        interrupt();
        failed.accept(reason);
    }

    private void handle(long turn, JsonObject reply) {
        if (!"assistant".equals(reply.get("role").getAsString())) {
            throw new IllegalArgumentException("Invalid reply role");
        }
        String content = reply.has("content") && !reply.get("content").isJsonNull()
                ? reply.get("content").getAsString()
                : "";
        if (!reply.has("tool_calls") || !reply.get("tool_calls").isJsonArray()
                || reply.getAsJsonArray("tool_calls").isEmpty()) {
            if (content.isBlank()) {
                throw new IllegalArgumentException("Empty response");
            }

            // A queued follow-up must not erase an already completed answer. Only tool calls can have effects.
            visible.accept(content);
            answered.run();
            history.add(reply.deepCopy());
            resumeQueued();
            return;
        }

        var calls = reply.getAsJsonArray("tool_calls");
        if (!waiting.isEmpty()) {
            var skipped = reply.deepCopy();
            history.add(skipped);
            for (var item : skipped.getAsJsonArray("tool_calls")) {
                archiveVerificationCall(skipped, item.getAsJsonObject());
                var answer = message("tool", "Not executed: a newer player message arrived during reasoning.");
                answer.addProperty("tool_call_id", item.getAsJsonObject().get("id").getAsString());
                history.add(answer);
            }

            next();
            return;
        }
        if (!content.isBlank()) {
            visible.accept(content);
        }

        var outputs = new ArrayList<CompletableFuture<JsonObject>>(calls.size());
        long evidence = verificationRevision;
        working = true;
        for (var item : calls) {
            var call = item.getAsJsonObject();
            var function = call.getAsJsonObject("function");
            try {
                var args = JsonParser.parseString(function.get("arguments").getAsString()).getAsJsonObject();
                outputs.add(Objects.requireNonNull(invoke.apply(function.get("name").getAsString(), args)));
            } catch (RuntimeException invalid) {
                outputs.add(CompletableFuture.completedFuture(new JsonObject()));
            }
        }

        var batch = new ActiveTools(reply.deepCopy(), outputs, evidence);
        active = batch;
        CompletableFuture.allOf(outputs.toArray(CompletableFuture[]::new)).whenCompleteAsync((ignored, failure) -> {
            if (turn != generation || active != batch) {
                return;
            }

            active = null;
            working = false;
            record(batch, false);
            if (batch.verificationRevision() == verificationRevision) {
                next();
            } else {
                resumeAfterRevocation();
            }
        }, main);
    }

    private record ActiveTools(JsonObject reply, List<CompletableFuture<JsonObject>> outputs,
            long verificationRevision) {
    }

    private void record(ActiveTools batch, boolean interrupted) {
        var images = new JsonArray();
        history.add(batch.reply());
        var calls = batch.reply().getAsJsonArray("tool_calls");
        for (int i = 0; i < batch.outputs().size(); i++) {
            var call = calls.get(i).getAsJsonObject();
            var verification = archiveVerificationCall(batch.reply(), call);
            var output = batch.outputs().get(i);
            var state = output.state();
            var result = state == State.SUCCESS ? output.resultNow() : null;
            String text = "The tool was interrupted or its outcome is unknown. Check existing actions before retrying.";
            if (result != null && (verification == null || !verification.redacted)) {
                text = toolContent(result, verification == null ? images : null);
            } else if (!interrupted && (state == State.FAILED || state == State.CANCELLED)) {
                text = "The tool failed or its outcome is unknown. Check existing actions before retrying.";
            }

            var answer = message("tool", text);
            answer.addProperty("tool_call_id", call.get("id").getAsString());
            if (verification != null) {
                protectVerification(answer, answer, verification, "content", REDACTED_RECEIPT);
            }
            history.add(answer);
            if (interrupted && state == State.RUNNING) {
                // Completion can race registration; update this receipt without appending a late image or a new turn.
                output.thenAcceptAsync(late -> {
                    if (late != null && verification == null) {
                        answer.addProperty("content", toolContent(late, null));
                    } else if (late != null && verificationBodies.containsKey(answer)) {
                        answer.addProperty("content", toolContent(late, null));
                        protectVerification(answer, answer, verification, "content", REDACTED_RECEIPT);
                    }
                }, main);
            }
        }

        if (!images.isEmpty()) {
            var frame = new JsonObject();
            frame.addProperty("role", "user");
            frame.add("content", images);
            history.add(frame);
        }
    }

    static boolean retainedReceipt(String text) {
        if (text.contains("outcome is unknown") || text.startsWith("Invalid tool arguments")) {
            return true;
        }
        if (!text.stripLeading().startsWith("{")) {
            return false;
        }

        try {
            var receipt = JsonParser.parseString(text).getAsJsonObject();
            if (important(receipt)) {
                return true;
            }

            for (String key : List.of("actions", "agents")) {
                if (receipt.get(key) instanceof JsonArray entries) {
                    for (var item : entries) {
                        if (item.isJsonObject() && important(item.getAsJsonObject())) {
                            return true;
                        }
                    }
                }
            }

            return false;
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private static boolean important(JsonObject receipt) {
        if (receipt.has("phase")
                && Set.of("conflict", "failed", "stopped").contains(receipt.get("phase").getAsString())) {
            return true;
        }
        if (receipt.has("ok") && !receipt.get("ok").getAsBoolean() || receipt.has("error")
                || receipt.has("constructionPaused") && receipt.get("constructionPaused").getAsBoolean()
                || receipt.has("awaitingPlayer") && receipt.get("awaitingPlayer").getAsBoolean()
                || receipt.has("waitingForPlayer") && receipt.get("waitingForPlayer").getAsBoolean()
                || receipt.has("outcome") && "unknown".equals(receipt.get("outcome").getAsString())) {
            return true;
        }

        if (receipt.has("worker")
                && Set.of("active", "waiting", "queued").contains(Values.text(receipt, "status", ""))) {
            return true;
        }
        if (Set.of("pending", "unknown").contains(Values.text(receipt, "delivery", ""))) {
            return true;
        }

        for (String key : List.of("unconfirmedActions", "unconfirmed", "conflicts", "nextOffset",
                "unresolved", "conflict", "skipped", "excluded", "excludedTotal", "queued", "nativePending")) {
            var value = receipt.get(key);
            if (value == null || value.isJsonNull()) {
                continue;
            }
            if (value.isJsonArray()
                    ? !value.getAsJsonArray().isEmpty()
                    : value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber()
                            ? value.getAsLong() > 0
                            : !"false".equals(value.toString())) {
                return true;
            }
        }

        return false;
    }

    private static String toolContent(JsonObject result, JsonArray images) {
        if (!result.has("content")) {
            return "Invalid tool arguments. Check the schema.";
        }
        var text = new StringBuilder();
        for (var block : result.getAsJsonArray("content")) {
            var data = block.getAsJsonObject();
            if (data.has("text")) {
                text.append(data.get("text").getAsString()).append('\n');
            } else if (images != null && data.has("data") && data.has("mimeType")) {
                var image = new JsonObject();
                image.addProperty("type", "image_url");
                var url = new JsonObject();
                url.addProperty("url",
                        "data:" + data.get("mimeType").getAsString() + ";base64," + data.get("data").getAsString());
                image.add("image_url", url);
                images.add(image);
            }
        }

        if (Values.flag(result, "isError", false) && !text.toString().contains("\"ok\":false")) {
            var status = new JsonObject();
            status.addProperty("ok", false);
            status.addProperty("error", text.toString().strip());
            return status.toString();
        }

        return text.toString();
    }

    private void reportFailure(Throwable error, boolean compacting) {
        var failure = ModelRequests.cause(error);
        if (ContextWindow.overflow(failure)) {
            reportFailure("context_length_exceeded");
            return;
        }
        if (compacting && ContextWindow.unsupported(failure)) {
            reportFailure("context_compaction_failed");
            return;
        }

        int status = ModelRequests.status(failure);
        if (failure instanceof ModelConnection.Problem problem) {
            String code = problem.code();
            if (code != null && code.matches("[a-z][a-z0-9_]*")) {
                reportFailure(code);
                return;
            }
            if (status != 401 && status != 402 && status != 403 && status != 429 && problem.detail() != null) {
                reportFailure(problem.detail());
                return;
            }
        }
        reportFailure(status > 0 ? "HTTP " + status : failure.getClass().getSimpleName());
    }

    static JsonObject message(String role, String content) {
        var message = new JsonObject();
        message.addProperty("role", role);
        message.addProperty("content", content);
        return message;
    }
}
