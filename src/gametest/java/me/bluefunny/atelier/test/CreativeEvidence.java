package me.bluefunny.atelier.test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;

import me.bluefunny.atelier.client.Anchors;
import me.bluefunny.atelier.edit.BuildAction;
import me.bluefunny.atelier.protocol.BuildingGuidance;
import me.bluefunny.atelier.protocol.ChatApi;
import me.bluefunny.atelier.protocol.ToolCatalog;
import me.bluefunny.atelier.protocol.Values;

/** Explicit evidence fields for the synthetic fixture. Provider messages are never retained. */
public final class CreativeEvidence implements AutoCloseable {
    private static final Map<ChatApi, CreativeEvidence> ACTIVE = new ConcurrentHashMap<>();
    private static final Set<String> ROLES = Set.of("assistant", "system", "tool", "user");
    private static final Set<String> TOOL_NAMES = Set.copyOf(ToolCatalog.tools().asList().stream()
            .map(tool -> tool.getAsJsonObject().get("name").getAsString()).toList());
    private static final Set<String> OPERATIONS = Set.of("compare", "details", "export", "get", "import", "list",
            "parameters",
            "projects", "put", "redo", "release", "remove", "replace_remaining", "resume", "select", "start", "status",
            "stop", "undo", "wait");
    private static final Set<String> SELECTION_FIELDS = Set.of("ok", "dimension", "position", "yaw", "pitch", "points");
    private static final Set<String> SELECTION_WITH_SPAN = Set.of("ok", "dimension", "position", "yaw", "pitch",
            "points", "pointSpan");
    private static final Set<String> SURVEY_MODES = Set.of("summary", "heightmap", "section", "clearance", "match",
            "corridor", "terrain", "connectivity", "cavities", "walk");
    private static final Set<String> PROJECT_OPS = Set.of("select", "projects", "resume", "list", "get", "remove",
            "put", "ack");
    private static final Set<String> SURVEY_ERRORS = Set.of("sample_limit", "volume_limit", "section_limit",
            "chunk_limit", "response_limit");

    private final Path trace;
    private final ChatApi provider;
    private final int requestLimit;
    private final Effort effort;
    private final TokenBudget tokenBudget;
    private final Set<String> prompts;
    private final long deadline;
    private final long start = System.nanoTime();
    private final Set<String> seenResults = new HashSet<>();
    private final Set<FunctionCall> successful = new HashSet<>();
    private final Map<String, PromptDelivery> deliveries = new HashMap<>();
    private Map<String, Integer> messages = Map.of();
    private FixtureInput firstInput;
    private int requests;
    private int proposedCalls;
    private int recognizedCalls;
    private int observedResults;
    private int usageResponses;
    private int missingInputUsage;
    private int missingOutputUsage;
    private long inputTokenTotal;
    private long outputTokenTotal;
    private long maxInputTokens;
    private String budgetFailure;
    private IOException evidenceWriteFailure;

    CreativeEvidence(Path trace, ChatApi provider, int requestLimit, int seconds, Effort effort,
            TokenBudget tokenBudget, Set<String> prompts) {
        this.trace = trace;
        this.provider = provider;
        this.requestLimit = requestLimit;
        this.effort = effort;
        this.tokenBudget = tokenBudget;
        this.prompts = prompts;
        deadline = start + TimeUnit.SECONDS.toNanos(seconds);
        var budget = new JsonObject();
        budget.addProperty("requests", requestLimit);
        budget.addProperty("seconds", seconds);
        budget.addProperty("provider", provider.provider());
        budget.addProperty("reasoningEffort", effort.label());
        if (tokenBudget.limit > 0) {
            budget.addProperty("trialReportedTokenBudget", tokenBudget.limit);
        }

        budget.addProperty("trialPreviouslyReportedTokens", tokenBudget.previous);
        event("session", budget);
        ACTIVE.put(provider, this);
    }

    public static String request(ChatApi provider, String body) {
        var evidence = ACTIVE.get(provider);
        if (evidence == null) {
            return body;
        }

        return evidence.recordRequest(body);
    }

    public static void observeCompletion(ChatApi provider, CompletableFuture<?> request) {
        var evidence = ACTIVE.get(provider);
        if (evidence == null) {
            return;
        }

        request.whenComplete((ignored, failure) -> {
            if (failure == null) {
                return;
            }
            // Response bodies and exception messages can include credentials or private endpoint details.
            while (failure instanceof CompletionException && failure.getCause() != null) {
                failure = failure.getCause();
            }
            var data = new JsonObject();
            data.addProperty("type", failure.getClass().getSimpleName());
            if (failure.getCause() != null) {
                data.addProperty("cause", failure.getCause().getClass().getSimpleName());
            }

            evidence.event("request_failed", data);
        });
    }

    public static void responseStatus(ChatApi provider, int status) {
        var evidence = ACTIVE.get(provider);
        if (evidence != null) {
            var data = new JsonObject();
            data.addProperty("status", status);
            evidence.event("http_response", data);
        }
    }

    public static void responseUsage(ChatApi provider, JsonObject body) {
        var evidence = ACTIVE.get(provider);
        if (evidence != null) {
            evidence.recordUsage(body);
        }
    }

    private synchronized void recordUsage(JsonObject body) {
        usageResponses++;
        var usage = body.has("usage") && body.get("usage").isJsonObject() ? body.getAsJsonObject("usage") : null;
        Long input = nonnegativeCount(usage, "prompt_tokens");
        Long output = nonnegativeCount(usage, "completion_tokens");
        if (input == null) {
            missingInputUsage++;
        } else {
            inputTokenTotal += input;
            maxInputTokens = Math.max(maxInputTokens, input);
        }

        if (output == null) {
            missingOutputUsage++;
        } else {
            outputTokenTotal += output;
        }
    }

    private static Long nonnegativeCount(JsonObject usage, String field) {
        if (usage == null || !usage.has(field) || !usage.get(field).isJsonPrimitive()
                || !usage.get(field).getAsJsonPrimitive().isNumber()) {
            return null;
        }

        try {
            long value = usage.get(field).getAsBigDecimal().longValueExact();
            return value >= 0 ? value : null;
        } catch (ArithmeticException | NumberFormatException invalid) {
            return null;
        }
    }

    public static void reply(ChatApi provider, JsonObject message) {
        var evidence = ACTIVE.get(provider);
        if (evidence != null) {
            evidence.recordReply(message);
        }
    }

    private synchronized String recordRequest(String body) {
        checkBudget();
        var request = JsonParser.parseString(body).getAsJsonObject();
        switch (effort) {
            case UNSET -> {
            }

            case LOW -> request.addProperty("reasoning_effort", "low");
            case NONE -> {
                var thinking = new JsonObject();
                thinking.addProperty("type", "disabled");
                request.add("thinking", thinking);
                request.remove("reasoning_effort");
            }
        }

        JsonObject summary;
        try {
            summary = summarizeRequest(request);
        } catch (RuntimeException rejected) {
            event("fixture_context_rejected", new JsonObject());
            throw new IllegalStateException("The request did not match the synthetic fixture");
        }

        summary.addProperty("number", ++requests);
        long recordedAt = System.nanoTime();
        messages.forEach((prompt, copies) -> deliveries.compute(prompt, (key, previous) -> previous == null
                ? new PromptDelivery(requests, recordedAt, null, copies)
                : previous.withCopies(copies)));
        summary.addProperty("reasoningEffort", effort.label());
        event("model_request_summary", summary);
        return effort == Effort.UNSET ? body : request.toString();
    }

    private void checkBudget() {
        long tokens = tokenBudget.reported(provider);
        if (requests >= requestLimit) {
            budgetFailure = "request_limit";
        } else if (expired()) {
            budgetFailure = "wall_clock_limit";
        } else if (tokenBudget.limit > 0 && tokens >= tokenBudget.limit) {
            budgetFailure = "reported_token_limit";
        } else {
            return;
        }

        var data = new JsonObject();
        data.addProperty("reason", budgetFailure);
        data.addProperty("requests", requests);
        data.addProperty("trialReportedTokens", tokens);
        if (tokenBudget.limit > 0) {
            data.addProperty("trialReportedTokenBudget", tokenBudget.limit);
        }

        event("budget_exhausted", data);
        throw new IllegalStateException("Creative model budget exhausted: " + budgetFailure);
    }

    private JsonObject summarizeRequest(JsonObject request) {
        var conversation = request.getAsJsonArray("messages");
        if (requests == 0 && (conversation.size() != 2
                || !"system".equals(string(conversation.get(0).getAsJsonObject(), "role"))
                || !BuildingGuidance.INSTRUCTIONS.equals(string(conversation.get(0).getAsJsonObject(), "content"))
                || !"user".equals(string(conversation.get(1).getAsJsonObject(), "role")))) {
            throw new IllegalArgumentException();
        }

        var counts = new JsonObject();
        var inputs = new JsonArray();
        var toolResults = new JsonArray();
        var proposed = new HashMap<String, FunctionCall>();
        var sent = new HashMap<String, Integer>();
        var roleCounts = new HashMap<String, Integer>();
        var roleChars = new HashMap<String, Long>();
        var toolHistoryChars = new HashMap<String, Long>();
        int withReasoning = 0;

        for (var value : conversation) {
            var message = value.getAsJsonObject();
            String role = string(message, "role");
            if (!ROLES.contains(role)) {
                throw new IllegalArgumentException();
            }

            roleCounts.merge(role, 1, Integer::sum);
            var measured = new JsonObject();
            for (String field : List.of("role", "content", "tool_calls", "tool_call_id")) {
                if (message.has(field)) {
                    measured.add(field, message.get(field));
                }
            }

            roleChars.merge(role, (long) measured.toString().length(), Long::sum);
            if (message.has("reasoning_content") && !message.get("reasoning_content").isJsonNull()) {
                withReasoning++;
            }
            switch (role) {
                case "assistant" -> rememberCalls(message, proposed);
                case "user" -> {
                    var input = fixtureInput(message);
                    if (requests == 0) {
                        firstInput = input;
                    }

                    sent.merge(input.text(), 1, Integer::sum);
                    var previous = messages.getOrDefault(input.text(), 0);
                    if (sent.get(input.text()) > previous) {
                        inputs.add(input.evidence());
                    }
                }

                case "tool" -> {
                    String id = string(message, "tool_call_id");
                    var call = proposed.get(id);
                    String content = string(message, "content");
                    int contentChars = content.length();
                    if (call != null) {
                        toolHistoryChars.merge(call.name(), (long) contentChars, Long::sum);
                    }

                    if (call != null && seenResults.add(id)) {
                        var result = call.evidence();
                        boolean ok = successfulResult(content, call.name(), result);
                        if (content.equals("Not executed: a newer player message arrived during reasoning.")) {
                            result.addProperty("notExecuted", "player_update");
                        } else {
                            result.addProperty("ok", ok);
                            if (!ok && call.name().equals("atelier_survey")) {
                                result.addProperty("errorClass", surveyError(content));
                            }
                        }

                        result.addProperty("contentCharsUtf16", contentChars);
                        toolResults.add(result);
                        observedResults++;
                        if (ok) {
                            successful.add(call);
                        }
                    }
                }

                default -> {
                }
            }
        }
        roleCounts.forEach(counts::addProperty);
        messages = Map.copyOf(sent);
        var data = new JsonObject();
        data.add("messageCounts", counts);
        var lengths = new JsonObject();
        roleChars.forEach(lengths::addProperty);
        data.add("roleSelectedJsonCharsUtf16", lengths);
        var toolLengths = new JsonObject();
        toolHistoryChars.forEach(toolLengths::addProperty);
        data.add("toolHistoryContentCharsUtf16", toolLengths);
        data.addProperty("toolsJsonCharsUtf16", request.getAsJsonArray("tools").toString().length());
        data.addProperty("toolsOffered", request.getAsJsonArray("tools").size());
        data.addProperty("thinkingOptionPresent", request.has("thinking"));
        data.addProperty("reasoningEffortOptionPresent", request.has("reasoning_effort"));
        data.addProperty("messagesWithReasoning", withReasoning);
        data.add("newPlayerInputs", inputs);
        data.add("newToolResults", toolResults);
        return data;
    }

    private FixtureInput fixtureInput(JsonObject message) {
        var input = JsonParser.parseString(string(message, "content")).getAsJsonObject();
        String text = string(input, "text");
        var selected = input.getAsJsonObject("selection");
        boolean hasSpan = selected.has("pointSpan");
        if (!prompts.contains(text) || !input.keySet().equals(Set.of("text", "selection"))
                || !selected.keySet().equals(hasSpan ? SELECTION_WITH_SPAN : SELECTION_FIELDS)
                || !"minecraft:overworld".equals(string(selected, "dimension"))
                || !CreativeScene.AREA.contains(Values.point(selected, "position"))) {
            throw new IllegalArgumentException();
        }

        var points = selected.getAsJsonArray("points").asList().stream().map(value -> {
            var point = value.getAsJsonObject();
            var box = Values.box(point);
            if (!point.keySet().equals(Set.of("id", "from", "to")) || !CreativeScene.AREA.contains(box.min())
                    || !CreativeScene.AREA.contains(box.max())) {
                throw new IllegalArgumentException();
            }

            return box;
        }).toList();
        var span = hasSpan ? expectedSpan(points) : null;
        if (hasSpan && (span == null || !span.equals(selected.get("pointSpan")))) {
            throw new IllegalArgumentException();
        }

        return new FixtureInput(text, points, span);
    }

    private static JsonObject expectedSpan(List<BlockBox> points) {
        if (points.size() != 2 || points.stream().anyMatch(point -> !point.min().equals(point.max()))) {
            return null;
        }
        return Anchors.pointSpan(points.getFirst().min(), points.getLast().min());
    }

    private synchronized void recordReply(JsonObject message) {
        var calls = new HashMap<String, FunctionCall>();
        boolean usesLocalStructures = rememberCalls(message, calls);
        if (message.has("tool_calls") && message.get("tool_calls").isJsonArray()) {
            proposedCalls += message.getAsJsonArray("tool_calls").size();
        }

        recognizedCalls += calls.size();
        var data = new JsonObject();
        var operations = new JsonArray();
        calls.values().forEach(call -> operations.add(call.evidence()));
        data.add("tools", operations);
        if (usageResponses == requests && missingInputUsage == 0 && missingOutputUsage == 0) {
            data.addProperty("cumulativeInputTokens", inputTokenTotal);
            data.addProperty("cumulativeOutputTokens", outputTokenTotal);
        }

        data.addProperty("visibleTextPresent", !string(message, "content").isBlank());
        data.addProperty("reasoningPresent",
                message.has("reasoning_content") && !message.get("reasoning_content").isJsonNull());
        event("model_reply_summary", data);
        if (usesLocalStructures) {
            event("local_structure_access_rejected", new JsonObject());
            throw new IllegalStateException("The synthetic fixture cannot access the local structure library");
        }

        long recordedAt = System.nanoTime();
        deliveries.replaceAll((prompt, delivery) -> delivery.request() == requests && delivery.replyNanos() == null
                ? new PromptDelivery(requests, delivery.requestNanos(), recordedAt, delivery.copies())
                : delivery);
    }

    private static boolean rememberCalls(JsonObject message, Map<String, FunctionCall> calls) {
        if (!message.has("tool_calls") || !message.get("tool_calls").isJsonArray()) {
            return false;
        }
        boolean usesLocalStructures = false;
        for (var value : message.getAsJsonArray("tool_calls")) {
            if (!value.isJsonObject()) {
                continue;
            }

            var call = value.getAsJsonObject();
            if (!call.has("function") || !call.get("function").isJsonObject()) {
                continue;
            }
            var function = call.getAsJsonObject("function");
            String name = string(function, "name");
            usesLocalStructures |= name.equals("atelier_structure");
            String id = string(call, "id");
            if (!id.isBlank() && TOOL_NAMES.contains(name)) {
                calls.put(id, describeCall(name, string(function, "arguments")));
            }
        }

        return usesLocalStructures;
    }

    private static FunctionCall describeCall(String name, String arguments) {
        try {
            var args = JsonParser.parseString(arguments).getAsJsonObject();
            String op = string(args, "op");
            var survey = name.equals("atelier_survey") ? survey(args) : null;
            JsonObject project = name.equals("atelier_project") ? projectFields(args) : null;
            return new FunctionCall(name, OPERATIONS.contains(op) ? op : "", survey, project);
        } catch (RuntimeException invalid) {
            return new FunctionCall(name, "", null, null);
        }
    }

    private static JsonObject projectFields(JsonObject args) {
        var result = new JsonObject();
        String op = string(args, "op");
        String kind = string(args, "kind");
        result.addProperty("opClass", op.isBlank() ? "missing" : PROJECT_OPS.contains(op) ? "valid" : "unknown");
        result.addProperty("kindClass",
                kind.isBlank() ? "missing" : ToolCatalog.PROJECT_KINDS.contains(kind) ? "valid" : "unknown");
        result.addProperty("nameMissing", string(args, "name").isBlank());
        return result;
    }

    private static String surveyError(String content) {
        try {
            String error = string(JsonParser.parseString(content).getAsJsonObject(), "error");
            return SURVEY_ERRORS.contains(error) ? error : "other";
        } catch (RuntimeException invalid) {
            return "other";
        }
    }

    private static SurveyRange survey(JsonObject args) {
        ToolCatalog.expandOptions("atelier_survey", args);
        String mode = Values.text(args, "mode", "summary");
        var from = Values.point(args, "from");
        var to = args.has("to") ? Values.point(args, "to") : from;
        return SURVEY_MODES.contains(mode) ? new SurveyRange(mode, from, to) : null;
    }

    private static boolean successfulResult(String content, String tool, JsonObject evidence) {
        if (!content.stripLeading().startsWith("{")) {
            return false;
        }
        JsonObject result;
        boolean ok;
        try {
            result = JsonParser.parseString(content).getAsJsonObject();
            ok = !result.has("error") && (!result.has("ok") || result.get("ok").getAsBoolean());
        } catch (RuntimeException invalid) {
            return false;
        }
        if (!ok && tool.equals("atelier_build") && string(result, "error").contains("only 需要实际数组")) {
            evidence.addProperty("errorClass", "encoded_filter_array");
        }

        if (ok && Set.of("atelier_build", "atelier_shape", "atelier_terrain", "atelier_stamp",
                "atelier_action").contains(tool)) {
            addActionEvidence(evidence, result);
        }
        if (ok && tool.equals("atelier_survey") && string(result, "mode").equals("walk")) {
            String status = string(result, "status");
            if (Set.of("connected", "disconnected", "unknown").contains(status)) {
                evidence.addProperty("walkStatus", status);
            }
        }

        return ok;
    }

    private static void addActionEvidence(JsonObject target, JsonObject source) {
        String phase = string(source, "phase");
        boolean known = false;
        for (var value : BuildAction.Phase.values()) {
            known |= value.name().toLowerCase(Locale.ROOT).equals(phase);
        }

        if (!known) {
            return;
        }
        var safe = new JsonObject();
        safe.addProperty("phase", phase);
        if (source.get("feedback") instanceof JsonObject feedback && feedback.has("alreadyMatched")) {
            safe.addProperty("alreadyMatched", true);
        }

        for (String field : List.of("planned", "processed", "changed", "unconfirmed", "skipped", "excludedTotal")) {
            Long count = nonnegativeCount(source, field);
            if (count != null) {
                safe.addProperty(field, count);
            }
        }

        if (source.has("supportCheck") && source.get("supportCheck").isJsonObject()) {
            for (String field : List.of("unsupported", "unknown", "unsampled")) {
                Long count = nonnegativeCount(source.getAsJsonObject("supportCheck"), field);
                if (count != null) {
                    safe.addProperty(field, count);
                }
            }
        }

        target.add("actionSummary", safe);
    }

    private static String string(JsonObject object, String field) {
        var value = object.get(field);
        return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()
                ? value.getAsString()
                : "";
    }

    synchronized boolean firstInputMatches(String prompt, List<BlockBox> selected) {
        return firstInput != null && prompt.equals(firstInput.text()) && selected.equals(firstInput.selected())
                && Objects.equals(expectedSpan(selected), firstInput.pointSpan());
    }

    synchronized boolean successfulTool(String name, String operation) {
        return successful.stream().anyMatch(
                call -> name.equals(call.name()) && (operation == null || operation.equals(call.operation())));
    }

    synchronized PromptDelivery playerDelivery(String prompt) {
        return deliveries.get(prompt);
    }

    record PromptDelivery(int request, long requestNanos, Long replyNanos, int copies) {
        PromptDelivery withCopies(int observed) {
            return new PromptDelivery(request, requestNanos, replyNanos, Math.max(copies, observed));
        }
    }

    synchronized boolean hasRequests() {
        return requests > 0;
    }

    synchronized String budgetFailure() {
        return budgetFailure;
    }

    boolean expired() {
        return deadline - System.nanoTime() <= 0;
    }

    synchronized void event(String kind, JsonObject data) {
        var row = new JsonObject();
        row.addProperty("kind", kind);
        row.addProperty("elapsedMs", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
        row.add("data", data);
        try {
            Files.writeString(trace, row + System.lineSeparator(), StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException failure) {
            if (evidenceWriteFailure == null) {
                evidenceWriteFailure = failure;
            }
        }
    }

    @Override
    public synchronized void close() {
        ACTIVE.remove(provider, this);
        var usage = new JsonObject();
        usage.addProperty("requests", provider.calls());
        usage.addProperty("toolCallsProposed", proposedCalls);
        usage.addProperty("toolCallsRecognizedWithId", recognizedCalls);
        usage.addProperty("toolResultsObservedInLaterRequests", observedResults);
        usage.addProperty("usageResponsesObserved", usageResponses);
        usage.addProperty("usageResponsesMissingOrInvalidInput", missingInputUsage);
        usage.addProperty("usageResponsesMissingOrInvalidOutput", missingOutputUsage);
        usage.addProperty("responsesNotObserved", Math.max(0, provider.calls() - usageResponses));
        boolean inputComplete = provider.calls() > 0 && usageResponses == provider.calls() && missingInputUsage == 0;
        boolean outputComplete = provider.calls() > 0 && usageResponses == provider.calls() && missingOutputUsage == 0;
        usage.addProperty("inputUsageComplete", inputComplete);
        usage.addProperty("outputUsageComplete", outputComplete);
        usage.addProperty("observedInputTokens", inputTokenTotal);
        usage.addProperty("observedOutputTokens", outputTokenTotal);
        if (inputComplete) {
            usage.addProperty("maxInputTokensPerRequest", maxInputTokens);
        } else {
            usage.addProperty("maxInputTokensPerRequest", "unavailable");
        }

        usage.addProperty("inputTokens", provider.inputTokens());
        usage.addProperty("outputTokens", provider.outputTokens());
        tokenBudget.previous = tokenBudget.reported(provider);
        usage.addProperty("trialReportedTokens", tokenBudget.previous);
        if (tokenBudget.limit > 0) {
            usage.addProperty("trialReportedTokenBudget", tokenBudget.limit);
            usage.addProperty("trialReportedTokenOverage", Math.max(0, tokenBudget.previous - tokenBudget.limit));
        }

        event("usage", usage);
        if (evidenceWriteFailure != null) {
            throw new UncheckedIOException("Creative evidence write failed", evidenceWriteFailure);
        }
    }

    static final class TokenBudget {
        private final long limit;
        private long previous;

        TokenBudget(long limit) {
            this.limit = limit;
        }

        private long reported(ChatApi provider) {
            return previous + provider.inputTokens() + provider.outputTokens();
        }
    }

    enum Effort {
        UNSET,
        LOW,
        NONE;

        private String label() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    private record FixtureInput(String text, List<BlockBox> selected, JsonObject pointSpan) {
        private JsonObject evidence() {
            var entry = new JsonObject();
            entry.addProperty("text", text);
            var ranges = new JsonArray();
            selected.forEach(box -> ranges.add(Values.box(box)));
            entry.add("selection", ranges);
            if (pointSpan != null) {
                entry.add("pointSpan", pointSpan);
            }

            return entry;
        }
    }

    private record FunctionCall(String name, String operation, SurveyRange survey, JsonObject project) {
        private JsonObject evidence() {
            var data = new JsonObject();
            data.addProperty("tool", name);
            if (!operation.isEmpty()) {
                data.addProperty("operation", operation);
            }

            if (project != null) {
                data.add("projectFields", project.deepCopy());
            }
            if (survey != null) {
                data.addProperty("mode", survey.mode());
                data.add("from", Values.point(survey.from()));
                data.add("to", Values.point(survey.to()));
            }

            return data;
        }
    }

    private record SurveyRange(String mode, BlockPos from, BlockPos to) {
    }
}
