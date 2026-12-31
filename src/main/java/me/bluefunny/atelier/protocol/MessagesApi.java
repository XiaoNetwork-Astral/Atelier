package me.bluefunny.atelier.protocol;

import java.util.HashSet;
import java.util.Set;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

final class MessagesApi {
    static final String COMPACTION_BETA = "compact-2026-01-12";

    private MessagesApi() {
    }

    static JsonObject request(JsonArray history, JsonArray definitions) {
        var body = new JsonObject();
        if (definitions != null) {
            var tools = new JsonArray();
            for (var definition : definitions) {
                var schema = definition.getAsJsonObject();
                var tool = new JsonObject();
                tool.add("name", schema.get("name"));
                tool.add("description", schema.get("description"));
                tool.add("input_schema", schema.get("inputSchema"));
                tools.add(tool);
            }
            body.add("tools", tools);
        }
        var messages = new JsonArray();
        var system = new StringBuilder();
        for (var entry : history) {
            var message = entry.getAsJsonObject();
            String role = message.get("role").getAsString();
            var content = message.get("content");
            if (role.equals("system") || role.equals("developer")) {
                system.append(content.getAsString()).append('\n');
                continue;
            }

            String target = switch (role) {
                case "assistant" -> "assistant";
                case "user", "tool" -> "user";
                default -> throw new IllegalArgumentException("Invalid message role");
            };
            var last = messages.isEmpty() ? null : messages.get(messages.size() - 1).getAsJsonObject();
            if (last == null || !target.equals(last.get("role").getAsString())) {
                last = new JsonObject();
                last.addProperty("role", target);
                last.add("content", new JsonArray());
                messages.add(last);
            }

            var blocks = last.getAsJsonArray("content");
            if (role.equals("tool")) {
                var block = new JsonObject();
                block.addProperty("type", "tool_result");
                block.add("tool_use_id", message.get("tool_call_id"));
                block.add("content", content);
                blocks.add(block);
            } else if (role.equals("assistant") && message.has("messages_blocks")) {
                for (var raw : message.getAsJsonArray("messages_blocks")) {
                    blocks.add(raw.deepCopy());
                }
            } else if (content.isJsonArray()) {
                for (var element : content.getAsJsonArray()) {
                    var block = element.getAsJsonObject();
                    if ("image_url".equals(ModelChoice.text(block, "type"))) {
                        String data = block.getAsJsonObject("image_url").get("url").getAsString();
                        int index = data.indexOf(";base64,");
                        if (!data.startsWith("data:image/") || index < 0) {
                            throw new IllegalArgumentException("Expected inline image");
                        }

                        var source = new JsonObject();
                        source.addProperty("type", "base64");
                        source.addProperty("media_type", data.substring(5, index));
                        source.addProperty("data", data.substring(index + 8));
                        var image = new JsonObject();
                        image.addProperty("type", "image");
                        image.add("source", source);
                        blocks.add(image);
                    } else {
                        blocks.add(block);
                    }
                }
            } else {
                var block = new JsonObject();
                block.addProperty("type", "text");
                block.add("text", content);
                blocks.add(block);
            }
        }

        body.addProperty("system", system.toString());
        body.add("messages", messages);
        return body;
    }

    static void changedPrefix(JsonArray history, int start) {
        // Thinking signatures are valid only with their original prefix.
        for (int i = start; i < history.size(); i++) {
            var item = history.get(i).getAsJsonObject();
            if (item.has("messages_blocks")) {
                item.getAsJsonArray("messages_blocks").asList().removeIf(block -> {
                    String type = ModelChoice.text(block.getAsJsonObject(), "type");
                    return type.equals("thinking") || type.equals("redacted_thinking");
                });
            }
        }
    }

    static boolean hasSummary(JsonArray history) {
        for (var item : history) {
            var message = item.getAsJsonObject();
            if (message.has("messages_blocks") && message.getAsJsonArray("messages_blocks").size() == 1
                    && "compaction".equals(ModelChoice.text(
                            message.getAsJsonArray("messages_blocks").get(0).getAsJsonObject(), "type"))) {
                return true;
            }
        }
        return false;
    }

    static void requestCompaction(JsonObject request) {
        var edit = new JsonObject();
        edit.addProperty("type", "compact_20260112");
        edit.addProperty("pause_after_compaction", true);
        var edits = new JsonArray();
        edits.add(edit);
        var management = new JsonObject();
        management.add("edits", edits);
        request.add("context_management", management);
        request.addProperty("stream", false);
    }

    static JsonObject compacted(JsonObject body) {
        String stop = stopReason(body);
        if (!"compaction".equals(stop)) {
            throw new UnsupportedOperationException("Provider did not compact the message");
        }
        var blocks = body.getAsJsonArray("content");
        if (blocks == null || blocks.size() != 1 || !blocks.get(0).isJsonObject()) {
            throw new IllegalArgumentException("Invalid compaction content");
        }
        var block = blocks.get(0).getAsJsonObject();
        if (!"compaction".equals(ModelChoice.text(block, "type")) || ModelChoice.text(block, "content").isBlank()) {
            throw new IllegalArgumentException("Invalid compaction block");
        }
        var message = AgentLoop.message("assistant", "Earlier context, not permission to resume work.");
        message.add("messages_blocks", blocks);
        return message;
    }

    private static String stopReason(JsonObject response) {
        if (!"assistant".equals(ModelChoice.text(response, "role"))
                || response.has("type") && !"message".equals(ModelChoice.text(response, "type"))) {
            throw new IllegalArgumentException("Invalid message role or type");
        }
        String stop = ModelChoice.text(response, "stop_reason");
        if ("max_tokens".equals(stop)) {
            throw new ServiceError("Response length limit", "max_tokens");
        }
        if ("refusal".equals(stop)) {
            throw new ServiceError("Provider refused the request", "refusal");
        }
        return stop;
    }

    static JsonObject reply(JsonObject response) {
        String stop = stopReason(response);
        if (!Set.of("tool_use", "end_turn", "stop_sequence").contains(stop)) {
            throw new IllegalArgumentException("Incomplete message");
        }
        var blocks = response.getAsJsonArray("content");

        var text = new StringBuilder();
        var calls = new JsonArray();
        var ids = new HashSet<String>();
        for (var entry : blocks) {
            var block = entry.getAsJsonObject();
            switch (ModelChoice.text(block, "type")) {
                case "text" -> {
                    var value = block.getAsJsonPrimitive("text");
                    if (value == null || !value.isString()) {
                        throw new IllegalArgumentException("Invalid text block");
                    }
                    text.append(value.getAsString());
                }
                case "thinking", "redacted_thinking" -> {
                    String proof = "thinking".equals(ModelChoice.text(block, "type")) ? "signature" : "data";
                    if (ModelChoice.text(block, proof).isEmpty()) {
                        throw new IllegalArgumentException("Invalid thinking block");
                    }
                }

                case "tool_use" -> {
                    String id = ModelChoice.text(block, "id");
                    String name = ModelChoice.text(block, "name");
                    if (id.isEmpty() || name.isEmpty() || !ids.add(id)) {
                        throw new IllegalArgumentException("Invalid tool identity");
                    }

                    var function = new JsonObject();
                    function.addProperty("name", name);
                    function.addProperty("arguments", block.getAsJsonObject("input").toString());
                    var call = new JsonObject();
                    call.addProperty("type", "function");
                    call.addProperty("id", id);
                    call.add("function", function);
                    calls.add(call);
                }

                default -> throw new IllegalArgumentException("Unsupported block");
            }
        }
        if (calls.isEmpty() == stop.equals("tool_use") || calls.isEmpty() && text.toString().isBlank()) {
            throw new IllegalArgumentException("Missing message or tool boundary");
        }

        var result = new JsonObject();
        result.addProperty("role", "assistant");
        result.addProperty("content", text.toString());
        result.add("messages_blocks", blocks);
        if (!calls.isEmpty()) {
            result.add("tool_calls", calls);
        }

        return result;
    }
}
