package me.bluefunny.atelier.subscription;

import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.HashSet;

import com.google.gson.JsonObject;

import me.bluefunny.atelier.protocol.EventStream;
import me.bluefunny.atelier.protocol.LiveReply;
import me.bluefunny.atelier.protocol.ModelConnection;
import me.bluefunny.atelier.protocol.ServiceError;

/** Streams provisional previews and returns the finalized reply only on completion. */
public final class ResponsesEvents {
    private ResponsesEvents() {
    }

    public static JsonObject read(InputStream body, ResponsesJson json, LiveReply live, String... secrets)
            throws IOException {
        return read(body, json, live, () -> {
        }, secrets);
    }

    public static JsonObject read(InputStream body, ResponsesJson json, LiveReply live, Runnable progress,
            String... secrets) throws IOException {
        var frames = new EventStream.Frames(body);
        var reasoning = new HashMap<String, JsonObject>();
        var completedItems = new HashSet<String>();
        int phase = 0;

        try {
            EventStream.Frame frame;
            while ((frame = frames.next()) != null) {
                String data = frame.data().strip();
                if ("[DONE]".equals(data)) {
                    throw new PlanInference.Failure("Responses stream ended without a completion event");
                }
                if (data.startsWith("<")) {
                    throw new PlanInference.Failure("Received HTML instead of an event stream");
                }
                var event = ResponsesJson.parse(data);
                if (event == null) {
                    throw invalid();
                }

                String type = ResponsesJson.string(event, "type");
                if (type.isEmpty()) {
                    if ("error".equals(frame.type())) {
                        throw failed(event, secrets);
                    }
                    throw new PlanInference.Failure("Received JSON without a Responses event type");
                }
                if (!frame.matches(type)
                        || (!type.startsWith("response.") && !"error".equals(type) && !"ping".equals(type))) {
                    throw invalid();
                }
                if (event.has("error") && !event.get("error").isJsonNull()) {
                    throw failed(event, secrets);
                }

                switch (type) {
                    case "response.created", "response.in_progress" -> {
                        int next = "response.created".equals(type) ? 1 : 2;
                        if (phase < next && ResponsesJson.object(event, "response") != null) {
                            progress.run();
                            phase = next;
                        }
                    }
                    case "response.output_text.delta", "response.reasoning_summary_text.delta",
                            "response.reasoning_text.delta", "response.refusal.delta",
                            "response.function_call_arguments.delta" -> {
                        String delta = ResponsesJson.string(event, "delta");
                        if (!delta.isEmpty()) {
                            progress.run();
                            if (live != null) {
                                switch (type) {
                                    case "response.output_text.delta" -> live.append(delta);
                                    case "response.reasoning_summary_text.delta", "response.reasoning_text.delta" ->
                                        live.thinking(delta.length());
                                    default -> {
                                    }
                                }
                            }
                        }
                    }
                    case "response.completed" -> {
                        var response = ResponsesJson.object(event, "response");
                        return json.reply(response, reasoning);
                    }
                    case "response.failed" -> {
                        var response = ResponsesJson.object(event, "response");
                        throw failed(response, secrets);
                    }
                    case "response.incomplete" -> {
                        var response = ResponsesJson.object(event, "response");
                        var details = response == null ? null : ResponsesJson.object(response, "incomplete_details");
                        String reason = details == null ? "" : ResponsesJson.string(details, "reason");
                        if ("max_output_tokens".equals(reason)) {
                            throw new ServiceError("Response length limit", reason);
                        }
                        if ("content_filter".equals(reason)) {
                            throw new ServiceError("Provider refused the request", reason);
                        }
                        throw new PlanInference.Failure("Responses stream was incomplete");
                    }
                    case "response.cancelled" -> throw new PlanInference.Failure("Responses stream was incomplete");
                    case "error" -> throw failed(event, secrets);
                    case "response.output_item.done" -> {
                        var item = ResponsesJson.object(event, "item");
                        if (item != null) {
                            String id = ResponsesJson.string(item, "id");
                            String itemType = ResponsesJson.string(item, "type");
                            if (!id.isEmpty() && ("message".equals(itemType) || "function_call".equals(itemType)
                                    || "reasoning".equals(itemType))) {
                                if (completedItems.add(id)) {
                                    progress.run();
                                }
                                if ("reasoning".equals(itemType)) {
                                    reasoning.put(id, item);
                                }
                            }
                        }
                    }
                    default -> {
                    }
                }
            }
        } catch (EventStream.FramingFailure failure) {
            throw new PlanInference.Failure(failure.getMessage());
        } catch (RuntimeException failure) {
            if (failure instanceof ModelConnection.Problem) {
                throw failure;
            }
            throw invalid();
        }

        throw new PlanInference.Failure("Responses stream ended before completion");
    }

    private static PlanInference.Failure failed(JsonObject event, String... secrets) {
        var error = event == null ? null : ResponsesJson.object(event, "error");
        return PlanInference.remoteFailure("Responses stream failed", 200, error == null ? event : error, secrets);
    }

    private static PlanInference.Failure invalid() {
        return new PlanInference.Failure("Invalid Responses stream");
    }
}
