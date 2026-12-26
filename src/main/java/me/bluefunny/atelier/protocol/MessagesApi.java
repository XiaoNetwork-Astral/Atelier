package me.bluefunny.atelier.protocol;

import java.util.HashSet;
import java.util.Set;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

/** Converts the local agent history to Messages blocks, retaining signed thinking on tool turns. */
final class MessagesApi {
    private MessagesApi() {
    }

    static JsonObject request(JsonArray history, JsonArray functions) {
        var body = new JsonObject();
        var tools = new JsonArray();
        for (var definition : functions) {
            var tool = definition.getAsJsonObject().getAsJsonObject("function").deepCopy();
            tool.add("input_schema", tool.remove("parameters"));
            tools.add(tool);
        }

        body.add("tools", tools);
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

            String target = role.equals("assistant") ? "assistant" : "user";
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
            } else if (message.has("messages_blocks")) {
                blocks.addAll(message.getAsJsonArray("messages_blocks").deepCopy());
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

    static JsonObject reply(JsonObject response) {
        var blocks = response.getAsJsonArray("content");
        String stop = ModelChoice.text(response, "stop_reason");
        if (!Set.of("tool_use", "end_turn", "stop_sequence").contains(stop)) {
            throw new IllegalArgumentException("Incomplete message");
        }

        var text = new StringBuilder();
        var calls = new JsonArray();
        var ids = new HashSet<String>();
        for (var entry : blocks) {
            var block = entry.getAsJsonObject();
            switch (ModelChoice.text(block, "type")) {
                case "text" -> text.append(block.get("text").getAsString());
                case "thinking", "redacted_thinking" -> {
                }

                case "tool_use" -> {
                    String id = ModelChoice.text(block, "id");
                    if (id.isEmpty() || !ids.add(id)) {
                        throw new IllegalArgumentException("Duplicate tool ID");
                    }

                    var function = new JsonObject();
                    function.add("name", block.get("name"));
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
        if (calls.isEmpty() == stop.equals("tool_use")) {
            throw new IllegalArgumentException("Missing tool boundary");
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
