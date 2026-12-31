package me.bluefunny.atelier.subscription;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.Strictness;

import me.bluefunny.atelier.protocol.ModelChoice;
import me.bluefunny.atelier.protocol.ServiceError;
import me.bluefunny.atelier.protocol.ToolCatalog;

/** Translates between the local conversation and stateless Responses input. */
public final class ResponsesJson {
    private static final Gson JSON = new GsonBuilder().setStrictness(Strictness.STRICT).create();
    private static final String NAMESPACE = "atelier";
    private static final String PREFIX = NAMESPACE + "_";
    private static final String REPLAY = "responses_output";

    private final boolean vision;
    private final boolean grouped;
    private final JsonArray tools;
    private final Set<String> functions;

    ResponsesJson(boolean vision) {
        this(vision, true);
    }

    public ResponsesJson(boolean vision, boolean grouped) {
        this(vision, grouped, ToolCatalog.direct(null, vision));
    }

    public ResponsesJson(boolean vision, boolean grouped, JsonArray catalog) {
        this.grouped = grouped;
        this.vision = vision;
        functions = new HashSet<>();
        if (catalog == null) {
            tools = null;
            return;
        }

        var definitions = new JsonArray();
        for (var tool : catalog) {
            var schema = tool.getAsJsonObject();
            String name = string(schema, "name");
            if (name.equals("atelier_message") || (!vision && name.equals("atelier_capture"))) {
                continue;
            }

            String leaf = grouped ? name.substring(PREFIX.length()) : name;
            functions.add(leaf);
            var function = item("function");
            function.addProperty("name", leaf);
            function.add("description", schema.get("description"));
            function.add("parameters", schema.get("inputSchema"));
            function.addProperty("strict", false);
            definitions.add(function);
        }

        if (!grouped) {
            tools = definitions;
            return;
        }
        var namespace = item("namespace");
        namespace.addProperty("name", NAMESPACE);
        namespace.addProperty("description", "Read the Minecraft world and manage Atelier construction.");
        namespace.add("tools", definitions);
        tools = new JsonArray();
        tools.add(namespace);
    }

    public static ResponsesJson forSummary(boolean vision) {
        return new ResponsesJson(vision, false, null);
    }

    public JsonObject request(String model, JsonArray history) {
        return request(model, history, true);
    }

    JsonObject request(String model, JsonArray history, boolean offerTools) {
        var request = request(history, offerTools ? tools : null);
        request.addProperty("model", model);
        request.addProperty("stream", true);
        return request;
    }

    public JsonObject request(JsonArray history) {
        return request(history, tools);
    }

    private JsonObject request(JsonArray history, JsonArray tools) {
        var request = new JsonObject();
        request.addProperty("store", false);
        var include = new JsonArray();
        include.add("reasoning.encrypted_content");
        request.add("include", include);
        request.add("input", input(history, vision, false));
        if (tools != null) {
            request.add("tools", tools);
        }
        return request;
    }

    public JsonObject compact(String model, JsonArray history) {
        return compact(model, history, vision);
    }

    public static JsonObject compact(String model, JsonArray history, boolean vision) {
        var request = new JsonObject();
        request.addProperty("model", model);
        request.add("input", input(history, vision, true));
        return request;
    }

    private static JsonArray input(JsonArray history, boolean vision, boolean compact) {
        var input = new JsonArray();
        for (var entry : history) {
            var message = entry.getAsJsonObject();
            switch (string(message, "role")) {
                case "system", "developer" -> input.add(message("developer", string(message, "content")));
                case "user" -> addUserMessage(input, message, vision);
                case "assistant" -> {
                    // AgentLoop retains this field with the tool batch or standalone reply.
                    if (message.has(REPLAY)) {
                        for (var retained : message.getAsJsonArray(REPLAY)) {
                            if (compact && "configuration_update".equals(
                                    string(retained.getAsJsonObject(), "type"))) {
                                continue;
                            }
                            input.add(retained.deepCopy());
                        }
                    } else {
                        input.add(message("assistant", string(message, "content")));
                    }
                }

                case "tool" -> {
                    var output = item("function_call_output");
                    output.addProperty("call_id", string(message, "tool_call_id"));
                    output.addProperty("output", string(message, "content"));
                    input.add(output);
                }

                default -> throw invalid();
            }
        }

        return input;
    }

    public static JsonObject compacted(JsonObject response) {
        if (response == null || !response.has("output") || !response.get("output").isJsonArray()
                || response.has("status") && !"completed".equals(string(response, "status"))
                || response.has("error") && !response.get("error").isJsonNull()) {
            throw new UnsupportedOperationException("Provider does not support compacted output");
        }
        var output = response.getAsJsonArray("output");
        boolean found = false;
        for (var element : output) {
            if (!element.isJsonObject()) {
                throw new UnsupportedOperationException("Invalid compaction item");
            }
            var item = element.getAsJsonObject();
            if ("compaction".equals(string(item, "type")) && !string(item, "encrypted_content").isBlank()) {
                found = true;
            }
        }
        if (!found) {
            throw new UnsupportedOperationException("Missing compaction item");
        }
        // The output is an opaque window. Never decode it or dispatch function calls from the window.
        var summary = message("assistant", "Earlier context, not permission to resume work.");
        summary.add(REPLAY, output.deepCopy());
        return summary;
    }

    private static void addUserMessage(JsonArray input, JsonObject source, boolean vision) {
        if (!source.get("content").isJsonArray()) {
            input.add(message("user", string(source, "content")));
            return;
        }

        var content = new JsonArray();
        for (var entry : source.getAsJsonArray("content")) {
            var block = entry.getAsJsonObject();
            switch (string(block, "type")) {
                case "text" -> {
                    var text = item("input_text");
                    text.addProperty("text", string(block, "text"));
                    content.add(text);
                }

                case "image_url" -> {
                    if (vision) {
                        var image = item("input_image");
                        image.addProperty("image_url", string(block.getAsJsonObject("image_url"), "url"));
                        image.addProperty("detail", "auto");
                        content.add(image);
                    }
                }

                default -> throw invalid();
            }
        }
        if (!content.isEmpty()) {
            var user = new JsonObject();
            user.addProperty("role", "user");
            user.add("content", content);
            input.add(user);
        }
    }

    public JsonObject reply(JsonObject response, Map<String, JsonObject> completedReasoning) {
        if (response == null || response.has("error") && !response.get("error").isJsonNull()
                || response.has("object") && !"response".equals(string(response, "object"))) {
            throw invalid();
        }
        String status = string(response, "status");
        if ("incomplete".equals(status)) {
            var detail = object(response, "incomplete_details");
            String reason = detail == null ? "" : string(detail, "reason");
            if ("max_output_tokens".equals(reason)) {
                throw new ServiceError("Response length limit", "max_output_tokens");
            }
            if ("content_filter".equals(reason)) {
                throw new ServiceError("Provider refused the request", "content_filter");
            }
        }
        if (!"completed".equals(status) || response.has("incomplete_details")
                && !response.get("incomplete_details").isJsonNull()) {
            throw invalid();
        }
        var calls = new JsonArray();
        var ids = new HashSet<String>();
        var replay = new JsonArray();
        var text = new StringBuilder();
        boolean refused = false;

        for (var entry : response.getAsJsonArray("output")) {
            var output = entry.getAsJsonObject();
            if (output.has("status") && !output.get("status").isJsonNull()
                    && !"completed".equals(string(output, "status"))) {
                throw invalid();
            }

            switch (string(output, "type")) {
                case "message" -> {
                    if (!"assistant".equals(string(output, "role"))) {
                        throw invalid();
                    }

                    for (var part : output.getAsJsonArray("content")) {
                        var block = part.getAsJsonObject();
                        switch (string(block, "type")) {
                            case "output_text" -> text.append(requiredString(block, "text"));
                            case "refusal" -> {
                                refused = true;
                                text.append(requiredString(block, "refusal"));
                            }

                            default -> throw invalid();
                        }
                    }
                }
                case "function_call" -> calls.add(call(output, ids));
                case "reasoning" -> {
                    var done = completedReasoning.get(string(output, "id"));
                    if (done != null && !string(done, "encrypted_content").isEmpty()) {
                        output = done;
                    }
                }
                case "configuration_update" -> {
                    continue;
                }
                default -> throw invalid();
            }
            var retained = output.deepCopy();
            retained.remove("created_by");
            replay.add(retained);
        }

        if ((refused && !calls.isEmpty()) || (calls.isEmpty() && text.toString().isBlank())) {
            throw invalid();
        }
        var reply = message("assistant", text.toString());
        reply.add(REPLAY, replay);
        if (!calls.isEmpty()) {
            reply.add("tool_calls", calls);
        }

        return reply;
    }

    private JsonObject call(JsonObject item, Set<String> ids) {
        String namespace = string(item, "namespace");
        String method = string(item, "name");
        String id = string(item, "call_id");
        String args = string(item, "arguments");
        var caller = object(item, "caller");
        if ((!namespace.isEmpty() && (!grouped || !NAMESPACE.equals(namespace))) || !functions.contains(method)
                || id.isBlank() || !ids.add(id) || parse(args) == null
                || (item.has("caller") && !item.get("caller").isJsonNull()
                        && (caller == null || !"direct".equals(string(caller, "type"))))) {
            throw invalid();
        }

        var function = new JsonObject();
        function.addProperty("name", grouped ? PREFIX + method : method);
        function.addProperty("arguments", args);
        var call = item("function");
        call.addProperty("id", id);
        call.add("function", function);
        return call;
    }

    static List<ModelChoice> catalog(String body) {
        var models = new ArrayList<ModelChoice>();
        var seen = new HashSet<String>();
        var catalog = parse(body);
        if (catalog == null || !catalog.has("models") || !catalog.get("models").isJsonArray()) {
            throw invalid();
        }

        for (var entry : catalog.getAsJsonArray("models")) {
            if (!(entry instanceof JsonObject model)) {
                continue;
            }
            String slug = string(model, "slug").strip();
            if ("list".equals(string(model, "visibility")) && !slug.isEmpty() && seen.add(slug)) {
                models.add(ModelChoice.parse(model, true));
            }
        }

        return List.copyOf(models);
    }

    static JsonObject parse(String text) {
        return JSON.fromJson(text, JsonObject.class);
    }

    static JsonObject object(JsonObject source, String key) {
        var value = source.get(key);
        return value != null && value.isJsonObject() ? value.getAsJsonObject() : null;
    }

    static String string(JsonObject source, String key) {
        var value = source.get(key);
        return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()
                ? value.getAsString()
                : "";
    }

    private static String requiredString(JsonObject source, String key) {
        var value = source.get(key);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
            throw invalid();
        }
        return value.getAsString();
    }

    private static JsonObject item(String type) {
        var item = new JsonObject();
        item.addProperty("type", type);
        return item;
    }

    private static JsonObject message(String role, String text) {
        var message = new JsonObject();
        message.addProperty("role", role);
        message.addProperty("content", text);
        return message;
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Invalid conversation item");
    }
}
