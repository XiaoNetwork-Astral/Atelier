package me.bluefunny.atelier.subscription;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;

import com.google.gson.JsonObject;

/** Reads a terminal Responses event before releasing text or any tool calls. */
public final class ResponsesEvents {
    private static final int MAX_STREAM_CHARS = 8 * 1024 * 1024;

    private ResponsesEvents() {
    }

    static JsonObject read(InputStream body, ResponsesJson json, String requestId) throws IOException {
        return read(body, json, requestId, new me.bluefunny.atelier.protocol.LiveReply());
    }

    public static JsonObject read(InputStream body, ResponsesJson json, String requestId,
            me.bluefunny.atelier.protocol.LiveReply live, String... secrets) throws IOException {
        var reader = new BufferedReader(new InputStreamReader(body, StandardCharsets.UTF_8.newDecoder()));
        var data = new StringBuilder();
        var reasoning = new HashMap<String, JsonObject>();
        String eventType = "";
        int chars = 0;
        try {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.length() >= MAX_STREAM_CHARS - chars) {
                    throw PlanInference.responseFailure("Responses stream is too large", 200, requestId);
                }
                chars += line.length() + 1;
                if (line.isEmpty()) {
                    if (!data.isEmpty()) {
                        data.setLength(data.length() - 1);
                        var event = ResponsesJson.parse(data.toString());
                        if (event == null) {
                            throw invalid(requestId);
                        }
                        String type = ResponsesJson.string(event, "type");
                        if (type.isEmpty() || (!eventType.isEmpty() && !eventType.equals(type))) {
                            throw invalid(requestId);
                        }
                        switch (type) {
                            case "response.output_text.delta" -> live.append(ResponsesJson.string(event, "delta"));
                            case "response.reasoning_summary_text.delta", "response.reasoning_text.delta" ->
                                live.thinking(ResponsesJson.string(event, "delta").length());
                            case "response.completed" -> {
                                var response = ResponsesJson.object(event, "response");
                                return json.reply(response, reasoning);
                            }
                            case "response.failed" -> {
                                var response = ResponsesJson.object(event, "response");
                                var error = response == null ? null : ResponsesJson.object(response, "error");
                                throw PlanInference.remoteFailure("Responses stream failed", 200, error, requestId,
                                        "error", secrets);
                            }
                            case "response.incomplete", "response.cancelled" -> throw PlanInference.responseFailure(
                                    "Responses stream was incomplete", 200, requestId);
                            case "error" -> throw PlanInference.remoteFailure(
                                    "Responses stream failed", 200, event, requestId, "error", secrets);
                            case "response.output_item.done" -> {
                                var item = ResponsesJson.object(event, "item");
                                if (item != null && "reasoning".equals(ResponsesJson.string(item, "type"))) {
                                    String id = ResponsesJson.string(item, "id");
                                    if (!id.isEmpty()) {
                                        reasoning.put(id, item);
                                    }
                                }
                            }
                            default -> {
                                // Deltas are provisional. The terminal event carries the finalized response.
                            }
                        }
                        data.setLength(0);
                    }
                    eventType = "";
                    continue;
                }
                int colon = line.indexOf(':');
                String field = colon < 0 ? line : line.substring(0, colon);
                String value = colon < 0 ? "" : line.substring(colon + 1);
                if (value.startsWith(" ")) {
                    value = value.substring(1);
                }
                if ("event".equals(field)) {
                    eventType = value;
                } else if ("data".equals(field)) {
                    data.append(value).append('\n');
                }
            }
        } catch (PlanInference.Failure failure) {
            throw failure;
        } catch (RuntimeException malformed) {
            throw invalid(requestId);
        }
        throw PlanInference.responseFailure("Responses stream ended before completion", 200, requestId);
    }

    private static PlanInference.Failure invalid(String requestId) {
        return PlanInference.responseFailure("Invalid Responses stream", 200, requestId);
    }
}
