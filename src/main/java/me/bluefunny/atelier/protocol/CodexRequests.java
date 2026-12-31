package me.bluefunny.atelier.protocol;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

/** One client-thread inbox per verified Codex connection. Never persist prompts or grants. */
public final class CodexRequests {
    public static final int MAX_PENDING = 16;
    private static final int MAX_QUESTIONS = 3;
    private static final int MAX_OPTIONS = 6;
    private static final int MAX_DETAIL = 2400;

    public record Prompt(String type, String detail, List<String> choices, boolean free) {
    }

    public record Answer(int index, String text) {
        public static Answer skipped() {
            return new Answer(-2, "Skipped by the player. Continue without an answer.");
        }
    }

    private final Map<String, CompletableFuture<Answer>> pending = new HashMap<>();
    private final Set<String> received = new HashSet<>();
    private Map<String, JsonObject> awaitingTurn;
    private final Function<Prompt, CompletableFuture<Answer>> display;
    private final BiConsumer<JsonElement, JsonObject> respond;
    private final Consumer<String> rejected;

    public CodexRequests(Function<Prompt, CompletableFuture<Answer>> display,
            BiConsumer<JsonElement, JsonObject> respond) {
        this(display, respond, reason -> {
        });
    }

    public CodexRequests(Function<Prompt, CompletableFuture<Answer>> display,
            BiConsumer<JsonElement, JsonObject> respond, Consumer<String> rejected) {
        this.display = display;
        this.respond = respond;
        this.rejected = rejected;
    }

    private final Map<String, String> files = new HashMap<>();

    // Approval packets can omit the file paths. Only retain paths for live items on this turn.
    void item(JsonObject item, boolean started) {
        if (!"fileChange".equals(Values.text(item, "type", ""))) {
            return;
        }
        String id = Values.text(item, "id", "");
        files.remove(id);
        if (!started || id.isBlank() || files.size() >= MAX_PENDING || !item.has("changes")
                || !item.get("changes").isJsonArray()) {
            return;
        }

        var paths = new StringBuilder();
        for (var change : item.getAsJsonArray("changes")) {
            if (!change.isJsonObject()) {
                return;
            }

            var path = change.getAsJsonObject().get("path");
            if (path == null || !path.isJsonPrimitive() || !path.getAsJsonPrimitive().isString()
                    || path.getAsString().isBlank()) {
                return;
            }

            paths.append(path.getAsString()).append('\n');
            if (paths.length() > MAX_DETAIL) {
                break;
            }
        }

        if (!paths.isEmpty()) {
            files.put(id, paths.toString());
        }
    }

    static boolean supports(String method) {
        return switch (method) {
            case "item/commandExecution/requestApproval", "item/fileChange/requestApproval",
                    "item/permissions/requestApproval", "item/tool/requestUserInput", "tool/requestUserInput",
                    "mcpServer/elicitation/request" ->
                true;
            default -> false;
        };
    }

    private static JsonObject refused(String method) {
        var result = new JsonObject();
        switch (method) {
            case "item/permissions/requestApproval" -> result.add("permissions", new JsonObject());
            case "item/tool/requestUserInput", "tool/requestUserInput" -> result.add("answers", new JsonObject());
            case "mcpServer/elicitation/request" -> {
                result.addProperty("action", "decline");
                result.add("content", JsonNull.INSTANCE);
            }

            default -> result.addProperty("decision", "decline");
        }
        return result;
    }

    private static boolean requestId(JsonElement id) {
        return id != null && id.isJsonPrimitive()
                && (id.getAsJsonPrimitive().isString() || id.getAsJsonPrimitive().isNumber());
    }

    public void decline(JsonObject event) {
        var id = event.get("id");
        String method = Values.text(event, "method", "");
        if (requestId(id) && supports(method) && received.add(id.toString())) {
            respond.accept(id, refused(method));
        }
    }

    public void event(JsonObject event, String thread, String turn) {
        event(event, thread, turn, false);
    }

    public void awaitTurn(JsonObject event, String thread) {
        event(event, thread, null, true);
    }

    public void verifiedTurn(String turn) {
        if (awaitingTurn == null) {
            return;
        }
        var waiting = awaitingTurn;
        awaitingTurn = null;
        for (var event : waiting.values()) {
            present(event.get("id"), Values.text(event, "method", ""), event.getAsJsonObject("params"), turn);
        }
    }

    private void event(JsonObject event, String thread, String turn, boolean verifying) {
        String method = Values.text(event, "method", "");
        var params = event.get("params");
        if (params == null || !params.isJsonObject()) {
            return;
        }
        var p = params.getAsJsonObject();
        if (!thread.equals(Values.text(p, "threadId", ""))) {
            return;
        }
        if (method.equals("serverRequest/resolved")) {
            String key = String.valueOf(p.get("requestId"));
            if (awaitingTurn != null) {
                awaitingTurn.remove(key);
            }
            var request = pending.remove(key);
            if (request != null) {
                request.cancel(false);
            }

            return;
        }
        JsonElement id = event.get("id");
        if (!requestId(id) || !supports(method) || !received.add(id.toString())) {
            return;
        }
        var requestedTurn = p.get("turnId");
        if (verifying && method.endsWith("requestUserInput") && requestedTurn instanceof JsonPrimitive value
                && value.isString() && !value.getAsString().isBlank()) {
            if (awaitingTurn == null) {
                awaitingTurn = new LinkedHashMap<>();
            }
            if (awaitingTurn.size() < MAX_PENDING) {
                awaitingTurn.put(id.toString(), event);
            } else {
                refuse(id, refused(method), "The native question queue is full (" + MAX_PENDING + " pending).");
            }
            return;
        }
        present(id, method, p, turn);
    }

    private void present(JsonElement id, String method, JsonObject p, String turn) {
        var deny = refused(method);
        if (turn == null || p.has("turnId") && !p.get("turnId").isJsonNull()
                && !new JsonPrimitive(turn).equals(p.get("turnId"))) {
            refuse(id, deny, "The native request is not for the active turn.");
            return;
        }
        if (pending.size() >= MAX_PENDING) {
            refuse(id, deny, "The native question queue is full (" + MAX_PENDING + " pending).");
            return;
        }

        try {
            if (method.endsWith("requestUserInput")) {
                var questions = p.getAsJsonArray("questions");
                if (questions.isEmpty() || questions.size() > MAX_QUESTIONS) {
                    throw new InvalidPrompt("Native forms require one to three questions.");
                }

                var answers = new JsonObject();
                var tasks = new ArrayList<Prompt>();
                var ids = new ArrayList<String>();
                for (var element : questions) {
                    var question = element.getAsJsonObject();
                    if (Values.flag(question, "isSecret", false)) {
                        throw new InvalidPrompt("Secret questions are not supported in Atelier.");
                    }

                    var options = new ArrayList<String>();
                    var detail = new StringBuilder(Values.required(question, "question"));
                    if (question.has("options") && !question.get("options").isJsonNull()) {
                        var offered = question.getAsJsonArray("options");
                        if (offered.size() > MAX_OPTIONS) {
                            throw new InvalidPrompt("A native question can have at most six options.");
                        }
                        for (var option : offered) {
                            var o = option.getAsJsonObject();
                            String label = Values.required(o, "label");
                            options.add(label);
                            detail.append("\n").append(label).append(" ")
                                    .append(o.has("description") && o.get("description").isJsonPrimitive()
                                            ? o.get("description").getAsString()
                                            : "");
                        }
                    }

                    var key = Values.required(question, "id");
                    if (ids.contains(key)) {
                        throw new IllegalArgumentException();
                    }
                    ids.add(key);
                    tasks.add(validated(new Prompt("input", detail.toString(), List.copyOf(options),
                            options.isEmpty() || Values.flag(question, "isOther", false))));
                }

                next(id, tasks, deny, (i, a) -> {
                    var answer = new JsonObject();
                    var texts = new JsonArray();
                    texts.add(a.index >= 0 ? tasks.get(i).choices.get(a.index) : a.text);
                    answer.add("answers", texts);
                    answers.add(ids.get(i), answer);
                }, () -> {
                    var result = new JsonObject();
                    result.add("answers", answers);
                    return result;
                }, 0);
                return;
            }

            var allow = new JsonObject();
            String type;
            String detail;
            var choices = List.<String>of();
            boolean free = false;
            if (method.equals("mcpServer/elicitation/request")) {
                type = "mcp";
                detail = Values.required(p, "serverName") + "\n" + Values.required(p, "message");
                if (!"form".equals(Values.text(p, "mode", "form"))) {
                    throw new InvalidPrompt("Only native form-mode MCP requests are supported.");
                }

                var schema = p.getAsJsonObject("requestedSchema");
                var content = new JsonObject();
                if (schema.has("properties")) {
                    for (var field : schema.getAsJsonObject("properties").entrySet()) {
                        var property = field.getValue().getAsJsonObject();
                        if (!"string".equals(Values.text(property, "type", "")) || !property.has("enum")) {
                            throw new IllegalArgumentException();
                        }

                        var values = property.getAsJsonArray("enum").asList().stream().map(JsonElement::getAsString)
                                .toList();
                        if (!values.contains("accept")) {
                            throw new IllegalArgumentException();
                        }

                        content.addProperty(field.getKey(), "accept");
                        detail += "\n" + field.getKey() + " = accept";
                    }
                }
                allow.addProperty("action", "accept");
                allow.add("content", content);
            } else if (method.equals("item/permissions/requestApproval")) {
                type = "permissions";
                var permissions = p.getAsJsonObject("permissions");
                detail = permissions.toString();
                allow.add("permissions", permissions.deepCopy());
                allow.addProperty("scope", "turn");
            } else {
                if (method.startsWith("item/file")) {
                    type = "file";
                    detail = files.getOrDefault(Values.text(p, "itemId", ""), "");
                } else {
                    type = "command";
                    var command = p.get("command");
                    detail = command != null && command.isJsonPrimitive() ? command.getAsString() : "";
                }

                for (String key : List.of("cwd", "grantRoot", "networkApprovalContext", "additionalPermissions")) {
                    if (p.has(key) && !p.get(key).isJsonNull()) {
                        detail += "\n" + key + " " + p.get(key);
                    }
                }

                if (p.has("availableDecisions") && p.get("availableDecisions").isJsonArray()
                        && p.getAsJsonArray("availableDecisions").asList().stream()
                                .noneMatch(v -> v.isJsonPrimitive() && "accept".equals(v.getAsString()))) {
                    throw new IllegalArgumentException();
                }

                allow.addProperty("decision", "accept");
            }
            if (detail.isBlank()) {
                throw new IllegalArgumentException();
            }
            if (p.has("reason") && p.get("reason").isJsonPrimitive()) {
                detail += "\n" + p.get("reason").getAsString();
            }

            var prompt = validated(new Prompt(type, detail.strip(), choices, free));
            next(id, List.of(prompt), deny, (i, a) -> {
                if (a.index != 0) {
                    throw new IllegalArgumentException();
                }
            }, () -> allow, 0);
        } catch (InvalidPrompt invalid) {
            refuse(id, deny, invalid.getMessage());
        } catch (RuntimeException invalid) {
            refuse(id, deny, "The native request format is invalid or not supported.");
        }
    }

    private void refuse(JsonElement id, JsonObject deny, String reason) {
        rejected.accept(reason);
        respond.accept(id, deny);
    }

    private static final class InvalidPrompt extends IllegalArgumentException {
        InvalidPrompt(String reason) {
            super(reason);
        }
    }

    private static Prompt validated(Prompt prompt) {
        if (prompt.detail.length() > MAX_DETAIL) {
            throw new InvalidPrompt("A native prompt is too long to show in full (2400 characters).");
        }
        if (prompt.detail.codePoints().anyMatch(c -> c == 167 || Character.getType(c) == Character.FORMAT
                || Character.isISOControl(c) && c != '\n' && c != '\r' && c != '\t')) {
            throw new InvalidPrompt("The native prompt contains characters that cannot be shown safely.");
        }
        return prompt;
    }

    private void next(JsonElement id, List<Prompt> steps, JsonObject deny, BiConsumer<Integer, Answer> collect,
            Supplier<JsonObject> result, int step) {
        var prompt = steps.get(step);
        var reply = display.apply(prompt);
        String key = id.toString();
        pending.put(key, reply);
        reply.whenComplete((answer, error) -> {
            if (pending.get(key) != reply) {
                return;
            }
            pending.remove(key);

            if (error != null || answer == null || (answer.index == -2
                    ? !prompt.type.equals("input")
                    : answer.index < 0 && (!prompt.free || answer.text.isBlank()))) {
                respond.accept(id, deny);
                return;
            }
            JsonObject response;
            try {
                collect.accept(step, answer);
                if (step + 1 < steps.size()) {
                    next(id, steps, deny, collect, result, step + 1);
                    return;
                }
                response = result.get();
            } catch (RuntimeException invalid) {
                response = deny;
            }
            respond.accept(id, response);
        });
    }

    public void expireAll() {
        files.clear();
        received.clear();
        awaitingTurn = null;
        if (pending.isEmpty()) {
            return;
        }

        var expired = pending.values().toArray(CompletableFuture<?>[]::new);
        // Detach all replies before cancellation runs their callbacks.
        pending.clear();
        for (var reply : expired) {
            reply.cancel(false);
        }
    }
}
