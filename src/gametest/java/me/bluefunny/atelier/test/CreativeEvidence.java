package me.bluefunny.atelier.test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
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
import java.util.regex.Pattern;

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
    private static final Map<String, Set<String>> TOOL_OPERATIONS = toolOperations();
    private static final Set<String> SELECTION_FIELDS = Set.of("ok", "dimension", "position", "yaw", "pitch",
            "points", "aiParentLimit", "permissionMode", "review");
    private static final Set<String> SELECTION_EXTRAS = Set.of("pointSpan", "nameConversation", "schedule");
    private static final Set<String> POINT_FIELDS = Set.of("id", "label", "from", "to", "projectRegion");
    private static final Set<String> POINT_EXTRAS = Set.of("creator", "readOnly", "name", "parent");
    private static final Set<String> REVIEW_STATES = Set.of("player_on_present", "awaiting_player", "starting",
            "revise", "recheck_world");
    private static final Set<String> SURVEY_MODES = Set.of("summary", "heightmap", "clearance", "match",
            "corridor", "terrain", "connectivity", "cavities", "walk", "map", "distance");
    private static final Pattern PLAYER_LABEL = Pattern.compile("(?:Region |选区 )[1-9][0-9]{0,6}");
    private static final Pattern VERIFIED_STAGE = Pattern.compile("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}");
    private static final String NAME_CONVERSATION = "请根据首条委托调用 atelier_team op=title name=简短会话名，无需征求确认。";
    private static final String PRESENT_REMINDER = "[Atelier] 本阶段仍有未交稿的设计，请核对失败或遗漏的步骤。"
            + "仅在符合玩家要求且设计完整时调用 atelier_action op=present。";
    private static final String TASK_REMINDER = "[Atelier] 清单中还有未完成的阶段，请继续当前任务。若任务已调整，更新清单。"
            + "确实需要玩家决定时向玩家提问。";
    private static final String VERIFIED_PREFIX = "[Atelier 阶段验收] 已回读世界，阶段 ";
    private static final Set<String> SURVEY_ERRORS = Set.of("sample_limit", "volume_limit",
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
    private final Map<String, Set<String>> successful = new HashMap<>();
    private final String measuredPrompt;
    private PromptDelivery delivery;
    private Map<String, Integer> messages = Map.of();
    private FixtureInput firstInput;
    private int requests;
    private int proposedCalls;
    private int recognizedCalls;
    private int observedResults;
    private int presentations;
    private int usageResponses;
    private int missingInputUsage;
    private int missingOutputUsage;
    private long inputTokenTotal;
    private long outputTokenTotal;
    private long maxInputTokens;
    private String budgetFailure;
    private IOException evidenceWriteFailure;

    CreativeEvidence(Path trace, ChatApi provider, int requestLimit, int seconds, Effort effort,
            TokenBudget tokenBudget, Set<String> prompts, String measuredPrompt) {
        this.trace = trace;
        this.provider = provider;
        this.requestLimit = requestLimit;
        this.effort = effort;
        this.tokenBudget = tokenBudget;
        this.prompts = prompts;
        this.measuredPrompt = measuredPrompt;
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

    ChatApi provider() {
        return provider;
    }

    private static Map<String, Set<String>> toolOperations() {
        var operations = new HashMap<String, Set<String>>();
        for (var value : ToolCatalog.tools()) {
            var tool = value.getAsJsonObject();
            var properties = tool.getAsJsonObject("inputSchema").getAsJsonObject("properties");
            var names = new HashSet<String>();
            if (properties.get("op") instanceof JsonObject op && op.get("enum") instanceof JsonArray options) {
                options.forEach(item -> names.add(item.getAsString()));
            }

            operations.put(string(tool, "name"), Set.copyOf(names));
        }
        return Map.copyOf(operations);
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
        if (measuredPrompt != null) {
            int copies = messages.getOrDefault(measuredPrompt, 0);
            if (copies > 0) {
                delivery = delivery == null
                        ? new PromptDelivery(requests, System.nanoTime(), null, copies)
                        : delivery.withCopies(copies);
            }
        }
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
                    if (input == null) {
                        if (requests == 0) {
                            throw new IllegalArgumentException();
                        }

                        continue;
                    }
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
                            successful.computeIfAbsent(call.name(), ignored -> new HashSet<>()).add(call.operation());
                            if (call.name().equals("atelier_action") && call.operation().equals("present")
                                    && result.has("awaitingPlayer") && result.get("awaitingPlayer").getAsBoolean()) {
                                presentations++;
                            }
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
        if (!input.keySet().equals(Set.of("text", "selection"))
                || !fields(selected, SELECTION_FIELDS, SELECTION_EXTRAS)
                || !bool(selected, "ok") || !selected.get("ok").getAsBoolean()
                || !"minecraft:overworld".equals(string(selected, "dimension"))
                || !CreativeScene.AREA.contains(Values.point(selected, "position"))
                || !number(selected, "yaw") || !number(selected, "pitch")
                || !count(selected, "aiParentLimit", 0, 256)
                || !"manual".equals(string(selected, "permissionMode"))
                || !REVIEW_STATES.contains(string(selected, "review"))
                || selected.has("nameConversation")
                        && !NAME_CONVERSATION.equals(string(selected, "nameConversation"))) {
            throw new IllegalArgumentException();
        }

        var points = new ArrayList<BlockBox>();
        var playerPoints = new ArrayList<BlockBox>();
        var ids = new HashSet<Integer>();
        var references = new HashSet<Integer>();
        for (var value : selected.getAsJsonArray("points")) {
            var point = value.getAsJsonObject();
            var box = Values.box(point);
            boolean ai = "AI".equals(string(point, "creator"));
            String label = string(point, "label");
            if (!fields(point, POINT_FIELDS, POINT_EXTRAS)
                    || !count(point, "id", 1, Integer.MAX_VALUE)
                    || !count(point, "projectRegion", 1, Integer.MAX_VALUE)
                    || !ids.add(point.get("id").getAsInt())
                    || !CreativeScene.AREA.contains(box.min()) || !CreativeScene.AREA.contains(box.max())
                    || point.has("readOnly") && !bool(point, "readOnly")
                    || (ai
                            ? !point.has("readOnly") || !shortText(label, 36) || !label.equals(string(point, "name"))
                            : point.has("creator") || point.has("name") || point.has("parent")
                                    || !PLAYER_LABEL.matcher(label).matches())) {
                throw new IllegalArgumentException();
            }

            references.add(point.get("projectRegion").getAsInt());
            if (point.has("parent")) {
                if (!count(point, "parent", 1, Integer.MAX_VALUE) || point.get("parent").equals(point.get("id"))) {
                    throw new IllegalArgumentException();
                }

                references.add(point.get("parent").getAsInt());
            }
            if (!ai) {
                playerPoints.add(box);
            }
            points.add(box);
        }
        var span = expectedSpan(playerPoints);
        if (!ids.containsAll(references) || hasSpan != (span != null)
                || hasSpan && !span.equals(selected.get("pointSpan"))) {
            throw new IllegalArgumentException();
        }

        var schedule = selected.has("schedule") ? selected.getAsJsonObject("schedule") : null;
        if (schedule != null && !fixtureSchedule(schedule)) {
            throw new IllegalArgumentException();
        }
        if (prompts.contains(text)) {
            return new FixtureInput(text, points, span);
        }
        if (fixtureContinuation(text, schedule)) {
            return null;
        }

        throw new IllegalArgumentException();
    }

    private static boolean fields(JsonObject object, Set<String> required, Set<String> extras) {
        return object.keySet().containsAll(required)
                && object.keySet().stream().allMatch(key -> required.contains(key) || extras.contains(key));
    }

    private static boolean number(JsonObject object, String field) {
        var value = object.get(field);
        return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber()
                && Double.isFinite(value.getAsDouble());
    }

    private static boolean bool(JsonObject object, String field) {
        var value = object.get(field);
        return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isBoolean();
    }

    private static boolean count(JsonObject object, String field, int min, int max) {
        Long checked = nonnegativeCount(object, field);
        return checked != null && checked >= min && checked <= max;
    }

    private static boolean shortText(String value, int max) {
        return !value.isBlank() && value.length() <= max && value.codePoints().noneMatch(Character::isISOControl);
    }

    private static boolean fixtureSchedule(JsonObject schedule) {
        if (!fields(schedule, Set.of("total", "completed", "steps"), Set.of("current", "paused", "verifying"))
                || !count(schedule, "total", 1, 128)
                || !count(schedule, "completed", 0, schedule.get("total").getAsInt())
                || schedule.has("paused") && !Set.of("restored", "stalled", "discarded", "interrupted", "verification",
                        "replan", "delivery").contains(string(schedule, "paused"))
                || schedule.has("verifying") && !VERIFIED_STAGE.matcher(string(schedule, "verifying")).matches()) {
            return false;
        }

        var steps = schedule.getAsJsonArray("steps");
        if (!schedule.has("current")) {
            return steps.isEmpty() && schedule.get("completed").equals(schedule.get("total"));
        }
        if (steps.size() != 1 || schedule.get("completed").equals(schedule.get("total"))) {
            return false;
        }

        var step = steps.get(0).getAsJsonObject();
        return fields(step, Set.of("id", "title", "done"), Set.of())
                && shortText(string(step, "id"), 48) && shortText(string(step, "title"), 160)
                && schedule.get("current").equals(step.get("id"))
                && bool(step, "done") && !step.get("done").getAsBoolean();
    }

    private static boolean fixtureContinuation(String text, JsonObject schedule) {
        if (text.equals(PRESENT_REMINDER)) {
            return true;
        }
        if (schedule == null) {
            return false;
        }
        if (text.equals(TASK_REMINDER + schedule)) {
            return true;
        }

        String suffix = " 与方案一致。" + schedule + (schedule.has("current")
                ? " 继续当前未完成项，核对现场后执行。"
                : " 全部阶段已验收，简短告知玩家结果。");
        if (text.startsWith(VERIFIED_PREFIX) && text.endsWith(suffix)
                && text.length() == VERIFIED_PREFIX.length() + 36 + suffix.length()) {
            return VERIFIED_STAGE.matcher(text.substring(VERIFIED_PREFIX.length(), VERIFIED_PREFIX.length() + 36))
                    .matches();
        }

        return false;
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

        if (delivery != null && delivery.request() == requests && delivery.replyNanos() == null) {
            delivery = new PromptDelivery(requests, delivery.requestNanos(), System.nanoTime(), delivery.copies());
        }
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
            if (!id.isBlank() && TOOL_OPERATIONS.containsKey(name)) {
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
            return new FunctionCall(name, TOOL_OPERATIONS.get(name).contains(op) ? op : "", survey, project);
        } catch (RuntimeException invalid) {
            return new FunctionCall(name, "", null, null);
        }
    }

    private static JsonObject projectFields(JsonObject args) {
        var result = new JsonObject();
        String op = string(args, "op");
        String kind = string(args, "kind");
        result.addProperty("opClass",
                op.isBlank() ? "missing" : TOOL_OPERATIONS.get("atelier_project").contains(op) ? "valid" : "unknown");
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
        return SURVEY_MODES.contains(mode) && CreativeScene.AREA.contains(from) && CreativeScene.AREA.contains(to)
                ? new SurveyRange(mode, from, to)
                : null;
    }

    private static boolean successfulResult(String content, String tool, JsonObject evidence) {
        if (!content.stripLeading().startsWith("{")) {
            return false;
        }
        JsonObject result;
        boolean ok;
        try {
            result = JsonParser.parseString(content).getAsJsonObject();
            ok = !result.isEmpty() && !result.has("error") && (!result.has("ok") || result.get("ok").getAsBoolean());
        } catch (RuntimeException invalid) {
            return false;
        }
        if (!ok && tool.equals("atelier_build") && string(result, "error").contains("only 需要实际数组")) {
            evidence.addProperty("errorClass", "encoded_filter_array");
        }

        if (ok && Set.of("atelier_build", "atelier_shape", "atelier_terrain", "atelier_stamp",
                "atelier_action").contains(tool)) {
            addActionEvidence(evidence, result);
            if (tool.equals("atelier_action") && bool(result, "awaitingPlayer")) {
                evidence.addProperty("awaitingPlayer", result.get("awaitingPlayer").getAsBoolean());
            }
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

    synchronized boolean firstInputMatches(String prompt, List<BlockBox> selected, List<BlockBox> playerSelected) {
        return firstInput != null && prompt.equals(firstInput.text()) && selected.equals(firstInput.selected())
                && Objects.equals(expectedSpan(playerSelected), firstInput.pointSpan());
    }

    synchronized boolean successfulTool(String name, String operation) {
        var operations = successful.get(name);
        return operations != null && (operation == null || operations.contains(operation));
    }

    synchronized PromptDelivery playerDelivery() {
        return delivery;
    }

    record PromptDelivery(int request, long requestNanos, Long replyNanos, int copies) {
        PromptDelivery withCopies(int observed) {
            return new PromptDelivery(request, requestNanos, replyNanos, Math.max(copies, observed));
        }
    }

    synchronized int presentations() {
        return presentations;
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
