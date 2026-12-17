package me.bluefunny.atelier.protocol;

import java.util.ArrayList;
import java.util.List;

import com.google.gson.JsonObject;

/** A model and the controls actually advertised by the connected service. */
public record ModelChoice(String id, String name, List<String> efforts, String defaultEffort) {
    public ModelChoice {
        if (id.isBlank())
            throw new IllegalArgumentException("Missing model ID");
        if (name.isBlank())
            name = id;
        efforts = List.copyOf(efforts);
        if (!efforts.contains(defaultEffort))
            defaultEffort = "";
    }

    public static ModelChoice parse(JsonObject model, boolean subscription) {
        String id = text(model, subscription ? "slug" : "model");
        if (!subscription && id.isBlank())
            id = text(model, "id");
        List<String> levels = new ArrayList<>();
        for (String key : List.of("supportedReasoningEfforts", "supported_reasoning_levels",
                "supported_reasoning_efforts")) {
            if (!model.has(key) || !model.get(key).isJsonArray())
                continue;
            for (var item : model.getAsJsonArray(key)) {
                String level = item.isJsonObject()
                        ? text(item.getAsJsonObject(), "reasoningEffort", "effort", "reasoning_effort")
                        : item.isJsonPrimitive() ? item.getAsString() : "";
                if (level.matches("[a-z][a-z0-9_-]{0,30}") && !levels.contains(level))
                    levels.add(level);
            }
        }
        return new ModelChoice(id, text(model, subscription ? "display_name" : "displayName"), levels,
                text(model, "defaultReasoningEffort", "default_reasoning_level", "default_reasoning_effort"));
    }

    static String text(JsonObject source, String... keys) {
        for (String key : keys) {
            var value = source.get(key);
            if (value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString())
                return value.getAsString().strip();
        }
        return "";
    }
}
