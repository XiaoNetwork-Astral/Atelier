package me.bluefunny.atelier.protocol;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/** SSE deltas are provisional. A missing terminal event never releases a partial tool batch. */
final class EventStream {
    private final LiveReply live;
    private final StringBuilder text = new StringBuilder();
    private final StringBuilder reasoning = new StringBuilder();
    private final List<Call> calls = new ArrayList<>();
    private final JsonArray blocks = new JsonArray();
    private JsonObject block;
    private String stop = "";
    private final StringBuilder fragment = new StringBuilder();

    EventStream(LiveReply live) {
        this.live = live;
    }

    JsonObject read(InputStream input, boolean messages, String... secrets) throws IOException {
        var reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8.newDecoder()));
        int budget = 8 * 1024 * 1024;
        String line;
        var data = new StringBuilder();
        while ((line = reader.readLine()) != null) {
            budget -= line.length() + 1;
            if (budget < 0) {
                throw invalid();
            }
            if (line.startsWith("data:")) {
                data.append(line.substring(5).stripLeading()).append('\n');
            }

            if (!line.isEmpty() || data.isEmpty()) {
                continue;
            }
            String json = data.toString().strip();
            data.setLength(0);
            if (!messages && json.equals("[DONE]")) {
                return finishChat();
            }

            var event = JsonParser.parseString(json).getAsJsonObject();
            if (event.has("error") && !event.get("error").isJsonNull()) {
                throw new ServiceError("Provider stream error", ServiceError.http(200, event, secrets));
            }
            if (messages) {
                if (message(event)) {
                    var result = new JsonObject();
                    result.add("content", blocks);
                    result.addProperty("stop_reason", stop);
                    return MessagesApi.reply(result);
                }
            } else {
                chat(event);
            }
        }

        throw new ServiceError("Stream interrupted", "The stream ended before completion");
    }

    private void chat(JsonObject event) {
        for (var value : event.getAsJsonArray("choices")) {
            var choice = value.getAsJsonObject();
            if (choice.has("index") && choice.get("index").getAsInt() != 0) {
                continue;
            }
            if (!stop.isEmpty()) {
                throw invalid();
            }

            stop = ModelChoice.text(choice, "finish_reason");
            var delta = choice.getAsJsonObject("delta");
            if (delta == null) {
                continue;
            }

            String content = piece(delta, "content");
            String thought = piece(delta, "reasoning_content");
            text.append(content);
            reasoning.append(thought);
            live.append(content);
            live.thinking(thought.length());
            if (delta.has("tool_calls") && delta.get("tool_calls").isJsonArray()) {
                for (var entry : delta.getAsJsonArray("tool_calls")) {
                    var part = entry.getAsJsonObject();
                    int index = part.get("index").getAsInt();
                    if (index == calls.size()) {
                        calls.add(new Call());
                    }

                    var call = calls.get(index);
                    call.id.append(piece(part, "id"));
                    if (part.has("function")) {
                        var function = part.getAsJsonObject("function");
                        call.name.append(piece(function, "name"));
                        call.args.append(piece(function, "arguments"));
                    }
                }
            }
        }
    }

    private record Call(StringBuilder id, StringBuilder name, StringBuilder args) {
        Call() {
            this(new StringBuilder(), new StringBuilder(), new StringBuilder());
        }

        JsonObject build() {
            if (id.isEmpty() || name.isEmpty() || !JsonParser.parseString(args.toString()).isJsonObject()) {
                throw invalid();
            }
            var function = new JsonObject();
            function.addProperty("name", name.toString());
            function.addProperty("arguments", args.toString());
            var result = new JsonObject();
            result.addProperty("type", "function");
            result.addProperty("id", id.toString());
            result.add("function", function);
            return result;
        }
    }

    private JsonObject finishChat() {
        if (!stop.equals(calls.isEmpty() ? "stop" : "tool_calls")) {
            throw invalid();
        }
        var result = new JsonObject();
        result.addProperty("role", "assistant");
        result.addProperty("content", text.toString());
        if (!reasoning.isEmpty()) {
            result.addProperty("reasoning_content", reasoning.toString());
        }

        if (!calls.isEmpty()) {
            var tools = new JsonArray();
            var ids = new HashSet<String>();
            for (var call : calls) {
                if (!ids.add(call.id.toString())) {
                    throw invalid();
                }

                tools.add(call.build());
            }
            result.add("tool_calls", tools);
        }
        return result;
    }

    private boolean message(JsonObject event) {
        switch (ModelChoice.text(event, "type")) {
            case "content_block_start" -> {
                if (block != null || event.get("index").getAsInt() != blocks.size()) {
                    throw invalid();
                }

                block = event.getAsJsonObject("content_block");
                fragment.setLength(0);
                text.setLength(0);
                reasoning.setLength(0);
            }

            case "content_block_delta" -> {
                if (block == null || event.get("index").getAsInt() != blocks.size()) {
                    throw invalid();
                }
                var delta = event.getAsJsonObject("delta");
                switch (ModelChoice.text(delta, "type")) {
                    case "text_delta" -> {
                        String value = piece(delta, "text");
                        text.append(value);
                        live.append(value);
                    }

                    case "input_json_delta" -> fragment.append(piece(delta, "partial_json"));
                    case "thinking_delta" -> {
                        String value = piece(delta, "thinking");
                        reasoning.append(value);
                        live.thinking(value.length());
                    }

                    case "signature_delta" -> block.add("signature", delta.get("signature"));
                    default -> throw invalid();
                }
            }
            case "content_block_stop" -> {
                if (block == null || event.get("index").getAsInt() != blocks.size()) {
                    throw invalid();
                }
                if (!fragment.isEmpty()) {
                    block.add("input", JsonParser.parseString(fragment.toString()).getAsJsonObject());
                }

                if (!text.isEmpty()) {
                    block.addProperty("text", text.toString());
                }
                if (!reasoning.isEmpty()) {
                    block.addProperty("thinking", reasoning.toString());
                }

                blocks.add(block);
                block = null;
            }
            case "message_delta" -> stop = ModelChoice.text(event.getAsJsonObject("delta"), "stop_reason");
            case "message_stop" -> {
                if (block != null) {
                    throw invalid();
                }

                return true;
            }
            case "message_start", "ping" -> {
            }
            default -> throw invalid();
        }

        return false;
    }

    private static String piece(JsonObject value, String name) {
        return !value.has(name) || value.get(name).isJsonNull() ? "" : value.get(name).getAsString();
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Invalid or incomplete stream");
    }
}
