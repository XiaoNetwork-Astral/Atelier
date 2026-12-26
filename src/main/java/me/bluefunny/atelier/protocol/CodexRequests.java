package me.bluefunny.atelier.protocol;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.Supplier;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

/** One client-thread inbox per verified Codex connection. Never persist prompts or grants. */
public final class CodexRequests {
    public record Prompt(String type, String detail, List<String> choices, boolean free) {
    }

    public record Answer(int index, String text) {
        public static Answer skipped() {
            return new Answer(-2, "Skipped by the player. Continue without an answer.");
        }
    }

    private record Pending(String turn, CompletableFuture<Answer> answer) {
    }

    private final Map<String, Pending> pending = new HashMap<>();
    private final Function<Prompt, CompletableFuture<Answer>> display;
    private final BiConsumer<JsonElement, JsonObject> respond;

    public CodexRequests(Function<Prompt, CompletableFuture<Answer>> display,
            BiConsumer<JsonElement, JsonObject> respond) {
        this.display = display;
        this.respond = respond;
    }

    private final Map<String, String> files = new HashMap<>();

    // Approval packets can omit the file paths. Only retain paths for live items on this turn.
    void item(JsonObject item, boolean started) {
        if (!"fileChange".equals(Values.text(item, "type", ""))) {
            return;
        }
        String id = Values.text(item, "id", "");
        files.remove(id);
        if (!started || id.isBlank() || files.size() >= 16 || !item.has("changes")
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
            if (paths.length() > 2400) {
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

    public void event(JsonObject event, String thread, String turn) {
        String method = Values.text(event, "method", "");
        JsonObject p = event.getAsJsonObject("params");
        if (p == null || !thread.equals(Values.text(p, "threadId", ""))) {
            return;
        }
        if (method.equals("serverRequest/resolved")) {
            var request = pending.remove(String.valueOf(p.get("requestId")));
            if (request != null) {
                request.answer.cancel(false);
            }

            return;
        }
        if (!event.has("id") || !supports(method)) {
            return;
        }

        JsonElement id = event.get("id");
        if (!id.isJsonPrimitive() || pending.containsKey(id.toString())) {
            return;
        }
        var deny = refused(method);
        if (turn == null || p.has("turnId") && !p.get("turnId").isJsonNull()
                && !new JsonPrimitive(turn).equals(p.get("turnId")) || pending.size() >= 16) {
            respond.accept(id, deny);
            return;
        }

        try {
            if (method.endsWith("requestUserInput")) {
                var questions = p.getAsJsonArray("questions");
                if (questions.isEmpty() || questions.size() > 3) {
                    throw new IllegalArgumentException();
                }

                var answers = new JsonObject();
                var tasks = new ArrayList<Prompt>();
                var ids = new ArrayList<String>();
                for (var element : questions) {
                    var question = element.getAsJsonObject();
                    if (Values.flag(question, "isSecret", false)) {
                        throw new IllegalArgumentException();
                    }

                    var options = new ArrayList<String>();
                    var detail = new StringBuilder(Values.required(question, "question"));
                    if (question.has("options") && question.get("options").isJsonArray()) {
                        for (var option : question.getAsJsonArray("options")) {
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
                    tasks.add(new Prompt("input", detail.toString(), List.copyOf(options),
                            options.isEmpty() || Values.flag(question, "isOther", false)));
                }

                next(id, turn, tasks, deny, (i, a) -> {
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
                    throw new IllegalArgumentException();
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
                type = method.startsWith("item/file") ? "file" : "command";
                detail = p.has("command") && p.get("command").isJsonPrimitive() ? p.get("command").getAsString() : "";
                if (type.equals("file")) {
                    detail = files.getOrDefault(Values.text(p, "itemId", ""), "");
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

            var prompt = new Prompt(type, detail.strip(), choices, free);
            next(id, turn, List.of(prompt), deny, (i, a) -> {
                if (a.index != 0) {
                    throw new IllegalArgumentException();
                }
            }, () -> allow, 0);
        } catch (RuntimeException invalid) {
            respond.accept(id, deny);
        }
    }

    private void next(JsonElement id, String turn, List<Prompt> steps, JsonObject deny,
            BiConsumer<Integer, Answer> collect,
            Supplier<JsonObject> result, int step) {
        var prompt = steps.get(step);
        if (prompt.detail.length() > 2400
                || prompt.detail.codePoints().anyMatch(c -> c == 167 || Character.getType(c) == Character.FORMAT
                        || Character.isISOControl(c) && c != '\n' && c != '\r' && c != '\t')
                || prompt.choices.size() > 6) {
            throw new IllegalArgumentException();
        }

        var reply = display.apply(prompt);
        var entry = new Pending(turn, reply);
        pending.put(id.toString(), entry);
        reply.whenComplete((answer, error) -> {
            if (!pending.remove(id.toString(), entry)) {
                return;
            }

            try {
                if (error != null || answer == null || (answer.index == -2
                        ? !prompt.type.equals("input")
                        : answer.index < 0 && (!prompt.free || answer.text.isBlank()))) {
                    throw new IllegalArgumentException();
                }

                collect.accept(step, answer);
                if (step + 1 < steps.size()) {
                    next(id, turn, steps, deny, collect, result, step + 1);
                } else {
                    respond.accept(id, result.get());
                }
            } catch (RuntimeException invalid) {
                respond.accept(id, deny);
            }
        });
    }

    public void expireExcept(String activeTurn) {
        files.clear();
        for (var entry : List.copyOf(pending.entrySet())) {
            if (!entry.getValue().turn.equals(activeTurn)) {
                pending.remove(entry.getKey());
                entry.getValue().answer.cancel(false);
            }
        }
    }
}
