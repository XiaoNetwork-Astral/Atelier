package me.bluefunny.atelier.protocol;

import java.util.List;

import com.google.gson.JsonObject;

/** Optional parameters are omitted unless the player selects a value. */
public record ApiOptions(Format format, String model, boolean vision, boolean stream, String effort,
        Double temperature, Double topP, Integer maxTokens, int timeoutSeconds, boolean autoVision,
        boolean thinkingSwitch) {

    public static final int DEFAULT_MESSAGES_MAX_TOKENS = 4096;

    public ApiOptions(Format format, String model, boolean vision, boolean stream, String effort, Double temperature,
            Double topP, Integer maxTokens, int timeoutSeconds) {
        this(format, model, vision, stream, effort, temperature, topP, maxTokens, timeoutSeconds, false, false);
    }

    public static List<String> levels(Format format, boolean thinkingSwitch) {
        return thinkingSwitch && format == Format.CHAT ? List.of("", "off", "low", "high", "max") : format.efforts;
    }

    public List<String> levels() {
        return levels(format, thinkingSwitch);
    }

    public enum Format {
        CHAT("Open AI Chat Completions", "chat/completions",
                List.of("", "none", "minimal", "low", "medium", "high", "xhigh", "max")),
        RESPONSES("Open AI Responses",
                "responses", CHAT.efforts),
        MESSAGES("Anthropic Messages", "messages",
                List.of("", "off", "adaptive", "low", "medium", "high", "max"));

        public final String title;
        public final String path;
        public final List<String> efforts;

        Format(String title, String path, List<String> efforts) {
            this.title = title;
            this.path = path;
            this.efforts = efforts;
        }
    }

    public ApiOptions {
        model = model.strip();
        if (model.isEmpty() || !levels(format, thinkingSwitch).contains(effort)
                || thinkingSwitch && format != Format.CHAT
                || temperature != null && (!Double.isFinite(temperature) || temperature < 0
                        || temperature > (format == Format.MESSAGES ? 1 : 2))
                || topP != null && (!Double.isFinite(topP) || topP < 0 || topP > 1)
                || maxTokens != null && maxTokens < 1
                || timeoutSeconds < 1 || timeoutSeconds > 3600) {
            throw new IllegalArgumentException("Invalid model settings");
        }
    }

    public static ApiOptions defaults(String model, boolean vision) {
        return new ApiOptions(Format.CHAT, model, vision, false, "", null, null, null, 180);
    }

    public ApiOptions withModel(String name, String level) {
        String selected = name.strip();
        return new ApiOptions(format, selected, vision && model.equals(selected), stream, level,
                temperature, topP, maxTokens, timeoutSeconds, autoVision, thinkingSwitch);
    }

    public int outputLimit() {
        return maxTokens != null ? maxTokens : format == Format.MESSAGES ? DEFAULT_MESSAGES_MAX_TOKENS : 0;
    }

    public String label() {
        return model + (effort.isBlank() ? "" : "  " + effort);
    }

    public static void reasoning(JsonObject body, String effort) {
        if (!effort.isBlank()) {
            var reasoning = new JsonObject();
            reasoning.addProperty("effort", effort);
            body.add("reasoning", reasoning);
        }
    }

    void apply(JsonObject body) {
        body.addProperty("model", model);
        body.addProperty("stream", stream);
        if (temperature != null) {
            body.addProperty("temperature", temperature);
        }

        if (topP != null) {
            body.addProperty("top_p", topP);
        }
        int limit = outputLimit();
        if (limit != 0) {
            body.addProperty(switch (format) {
                case CHAT -> thinkingSwitch ? "max_tokens" : "max_completion_tokens";
                case RESPONSES -> "max_output_tokens";
                case MESSAGES -> "max_tokens";
            }, limit);
        }

        if (effort.isEmpty()) {
            return;
        }
        switch (format) {
            case RESPONSES -> reasoning(body, effort);
            case MESSAGES, CHAT -> {
                if (format == Format.CHAT && !thinkingSwitch) {
                    body.addProperty("reasoning_effort", effort);
                    return;
                }

                boolean messages = format == Format.MESSAGES;
                var thinking = new JsonObject();
                thinking.addProperty("type", effort.equals("off") ? "disabled" : messages ? "adaptive" : "enabled");
                body.add("thinking", thinking);
                if (!effort.equals("off") && !effort.equals("adaptive")) {
                    if (messages) {
                        var config = new JsonObject();
                        config.addProperty("effort", effort);
                        body.add("output_config", config);
                    } else {
                        body.addProperty("reasoning_effort", effort);
                    }
                }
            }
        }
    }
}
