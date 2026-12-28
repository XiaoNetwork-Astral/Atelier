package me.bluefunny.atelier.protocol;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/** A client-thread conversation. Tool results, including images, stay out of visible chat. */
public final class AgentLoop {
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
    private boolean nativeUnavailable;
    private Runnable compacted = () -> {
    };

    public void context(Supplier<ModelConnection> provider, Runnable compacted) {
        this.provider = provider;
        this.compacted = compacted;
    }

    private final JsonArray history = new JsonArray();
    private final List<Mailbox.Message> waiting = new ArrayList<>();
    private Set<Long> held = Set.of();
    private CompletableFuture<JsonObject> thinking;
    private boolean working;
    private ActiveTools active;
    private long generation;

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

    /** Restore visible chat without replaying old tool or selection data. */
    public void restore(List<ConversationStore.Message> messages) {
        restore(messages, List.of());
    }

    public void restore(List<ConversationStore.Message> messages, List<TaskPlan.Step> steps) {
        if (history.size() != 1 || busy()) {
            throw new IllegalStateException("Conversation already started");
        }
        for (var entry : messages) {
            if (entry.card().equals("compacted")) {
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
        if (!messages.isEmpty() || !steps.isEmpty()) {
            history.add(message("system", "The player has reconnected. Previous messages are history only. "
                    + "Old decisions and progress are not authorization. Never resume or repeat prior actions. "
                    + "Check the current world and selections, permissions and outstanding receipts "
                    + "before acting on a new request."));
        }
    }

    public boolean busy() {
        return thinking != null || working;
    }

    public void submit(List<Mailbox.Message> messages) {
        if (messages.isEmpty()) {
            return;
        }
        waiting.addAll(messages);
        resumeQueued();
    }

    private final Map<Long, JsonObject> boundaries = new HashMap<>();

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
    }

    public Set<Long> hold(Set<Long> ids) {
        var selected = new HashSet<Long>();
        for (var message : waiting) {
            if (ids.contains(message.id())) {
                selected.add(message.id());
            }
        }

        held = Set.copyOf(selected);
        return held;
    }

    public void release(Map<Long, String> edits) {
        waiting.replaceAll(message -> held.contains(message.id()) ? message.revised(edits) : message);
        held = Set.of();
    }

    public void redact(Consumer<JsonObject> filter) {
        waiting.forEach(message -> message.redact(filter));
    }

    public boolean withdraw(long id) {
        return waiting.removeIf(message -> message.id() == id);
    }

    public void resumeQueued() {
        if (!busy() && !waiting.isEmpty()) {
            next();
        }
    }

    public void interrupt() {
        generation++;
        if (active != null) {
            recordInterrupted(active);
            active = null;
        }

        working = false;
        if (thinking != null) {
            history.add(message("system", "The previous model request was interrupted; do not assume it completed."));
            thinking.cancel(true);
            thinking = null;
        }
    }

    private void next() {
        if (!waiting.isEmpty()) {
            // The API consumes a whole batch, including when tool completion calls next directly.
            if (!held.isEmpty() && waiting.stream().anyMatch(message -> held.contains(message.id()))) {
                return;
            }
            for (var entry : waiting) {
                var input = new JsonObject();
                input.addProperty("text", entry.text());
                input.add("selection", entry.context());
                var message = message("user", input.toString());
                history.add(message);
                boundaries.put(entry.id(), message);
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
            nativeUnavailable = false;
        }
        request(generation, current);
    }

    private void request(long turn, ModelConnection current) {
        try {
            if (current != null) {
                long budget = Math.min(learnedBudget, ContextWindow.budget(current));
                var plan = ContextWindow.plan(history, budget);
                if (plan != null) {
                    boolean nativeRequest = current.nativeCompaction() && !nativeUnavailable
                            && (plan.start() == 1 || !(current instanceof ChatApi api)
                                    || api.options().format() != ApiOptions.Format.MESSAGES);
                    condense(turn, current, plan, nativeRequest);
                    return;
                }
            }

            var input = history.deepCopy();
            // A correction during backoff takes the next request slot without bypassing Retry-After.
            thinking = ModelRequests.send(main, () -> waiting.isEmpty()
                    ? complete.apply(input)
                    : CompletableFuture.failedFuture(superseded));
            thinking.whenCompleteAsync((reply, failure) -> {
                if (generation != turn) {
                    return;
                }
                thinking = null;
                try {
                    if (failure == null) {
                        handle(turn, reply);
                    } else if (ModelRequests.cause(failure) == superseded) {
                        next();
                    } else if (current != null && ContextWindow.overflow(failure)
                            && reduceWindow(current, history)) {
                        request(turn, current);
                    } else {
                        reportFailure(failure);
                    }
                } catch (RuntimeException invalid) {
                    reportFailure(invalid);
                }
            }, main);
        } catch (RuntimeException failure) {
            reportFailure(failure);
        }
    }

    private boolean reduceWindow(ModelConnection current, JsonArray rejected) {
        // Infer a smaller working set only after an explicit capacity error. Never retry identical oversized input.
        long previous = Math.min(learnedBudget, ContextWindow.budget(current));
        long smaller = Math.min(previous, ContextWindow.size(rejected)) * 2 / 3;
        if (smaller <= 0 || ContextWindow.plan(history, smaller) == null) {
            return false;
        }
        learnedBudget = smaller;
        return true;
    }

    private void condense(long turn, ModelConnection current, ContextWindow.Plan plan, boolean nativeRequest) {
        var input = plan.request(nativeRequest);
        thinking = ModelRequests.send(main, () -> waiting.isEmpty()
                ? current.condense(input, nativeRequest)
                : CompletableFuture.failedFuture(superseded));
        thinking.whenCompleteAsync((reply, failure) -> {
            if (generation != turn) {
                return;
            }
            thinking = null;
            try {
                if (failure == null) {
                    try {
                        plan.apply(history, reply, nativeRequest);
                    } catch (ServiceError invalidSummary) {
                        if (!nativeRequest) {
                            throw invalidSummary;
                        }
                        nativeUnavailable = true;
                        condense(turn, current, plan, false);
                        return;
                    }
                    Set<JsonObject> retained = Collections.newSetFromMap(new IdentityHashMap<>());
                    history.forEach(entry -> retained.add(entry.getAsJsonObject()));
                    boundaries.values().removeIf(entry -> !retained.contains(entry));
                    compacted.run();
                    if (waiting.isEmpty()) {
                        request(turn, current);
                    } else {
                        next();
                    }
                } else if (ModelRequests.cause(failure) == superseded) {
                    next();
                } else if (nativeRequest && ContextWindow.unsupported(failure)) {
                    nativeUnavailable = true;
                    condense(turn, current, plan, false);
                } else if (ContextWindow.overflow(failure) && reduceWindow(current, input)) {
                    request(turn, current);
                } else {
                    reportFailure(failure);
                }
            } catch (RuntimeException invalid) {
                reportFailure(invalid);
            }
        }, main);
    }

    private void reportFailure(Throwable failure) {
        fail(failure);
        resumeQueued();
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
            history.add(reply.deepCopy());
            for (var item : calls) {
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

        var outputs = new ArrayList<CompletableFuture<JsonObject>>();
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

        var batch = new ActiveTools(reply.deepCopy(), outputs);
        active = batch;
        CompletableFuture.allOf(outputs.toArray(CompletableFuture[]::new)).whenCompleteAsync((ignored, failure) -> {
            if (turn != generation || active != batch) {
                return;
            }

            active = null;
            working = false;
            record(batch, false);
            next();
        }, main);
    }

    private record ActiveTools(JsonObject reply, List<CompletableFuture<JsonObject>> outputs) {
    }

    private void recordInterrupted(ActiveTools batch) {
        var answers = record(batch, true);
        for (int i = 0; i < batch.outputs().size(); i++) {
            var answer = answers.get(i);
            var output = batch.outputs().get(i);
            output.whenCompleteAsync((result, failure) -> {
                if (failure == null && result != null) {
                    answer.addProperty("content", toolContent(result, new JsonArray()));
                }
            }, main);
        }
    }

    private List<JsonObject> record(ActiveTools batch, boolean interrupted) {
        var answers = new ArrayList<JsonObject>();
        var images = new JsonArray();
        history.add(batch.reply());
        var calls = batch.reply().getAsJsonArray("tool_calls");
        for (int i = 0; i < batch.outputs().size(); i++) {
            var output = batch.outputs().get(i);
            String text = "The tool was interrupted or its outcome is unknown. Check existing actions before retrying.";
            if (output.isDone() && !output.isCompletedExceptionally() && !output.isCancelled()) {
                var result = output.getNow(null);
                if (result != null) {
                    text = toolContent(result, images);
                }
            } else if (!interrupted && output.isCompletedExceptionally()) {
                text = "The tool failed or its outcome is unknown. Check existing actions before retrying.";
            }

            var answer = message("tool", text);
            answer.addProperty("tool_call_id", calls.get(i).getAsJsonObject().get("id").getAsString());
            history.add(answer);
            answers.add(answer);
        }

        if (!images.isEmpty()) {
            var frame = new JsonObject();
            frame.addProperty("role", "user");
            frame.add("content", images);
            history.add(frame);
        }

        return answers;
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

            var actions = receipt.get("actions");
            if (actions != null && actions.isJsonArray()) {
                for (var item : actions.getAsJsonArray()) {
                    if (item.isJsonObject() && important(item.getAsJsonObject())) {
                        return true;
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
                || receipt.has("awaitingPlayer") && receipt.get("awaitingPlayer").getAsBoolean()
                || receipt.has("outcome") && "unknown".equals(receipt.get("outcome").getAsString())) {
            return true;
        }

        for (String key : List.of("unconfirmedActions", "unconfirmed", "conflicts", "nextOffset",
                "unresolved", "conflict", "skipped", "excluded", "excludedTotal")) {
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
            } else if (data.has("data") && data.has("mimeType")) {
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

    private void fail(Throwable failure) {
        interrupt();
        while (failure instanceof CompletionException && failure.getCause() != null) {
            failure = failure.getCause();
        }

        String reason = failure.getMessage();
        if (failure instanceof ModelConnection.Problem problem && problem.detail() != null) {
            failed.accept(problem.detail());
        } else if (reason != null && reason.matches("HTTP [0-9]{3}")) {
            failed.accept(reason);
        } else {
            failed.accept(failure.getClass().getSimpleName());
        }
    }

    static JsonObject message(String role, String content) {
        var message = new JsonObject();
        message.addProperty("role", role);
        message.addProperty("content", content);
        return message;
    }
}
