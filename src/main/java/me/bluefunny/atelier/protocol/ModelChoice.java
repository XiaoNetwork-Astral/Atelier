package me.bluefunny.atelier.protocol;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import com.google.gson.JsonObject;

/** A model and the controls actually advertised by the connected service. */
public record ModelChoice(String id, String name, List<String> efforts, String defaultEffort, List<Tier> tiers,
        boolean images, int contextWindow) {
    public ModelChoice(String id, String name, List<String> efforts, String defaultEffort, List<Tier> tiers,
            boolean images) {
        this(id, name, efforts, defaultEffort, tiers, images, 0);
    }

    public record Tier(String id, String name) {
        public String display() {
            return name.toLowerCase(Locale.ROOT);
        }
    }

    public ModelChoice(String id, String name, List<String> efforts, String defaultEffort) {
        this(id, name, efforts, defaultEffort, List.of(), false);
    }

    public String display() {
        return id.toLowerCase(Locale.ROOT);
    }

    public ModelChoice {
        tiers = List.copyOf(tiers);
        if (id.isBlank()) {
            throw new IllegalArgumentException("Missing model ID");
        }
        if (name.isBlank()) {
            name = id;
        }

        efforts = List.copyOf(efforts);
        if (!efforts.contains(defaultEffort)) {
            defaultEffort = "";
        }
    }

    public static ModelChoice parse(JsonObject model, boolean subscription) {
        String id = text(model, subscription ? "slug" : "model");
        if (!subscription && id.isBlank()) {
            id = text(model, "id");
        }

        List<String> levels = new ArrayList<>();
        for (String key : List.of("supportedReasoningEfforts", "supported_reasoning_levels",
                "supported_reasoning_efforts")) {
            if (!model.has(key) || !model.get(key).isJsonArray()) {
                continue;
            }

            for (var item : model.getAsJsonArray(key)) {
                String level = item.isJsonObject()
                        ? text(item.getAsJsonObject(), "reasoningEffort", "effort", "reasoning_effort")
                        : item.isJsonPrimitive() ? item.getAsString() : "";
                if (level.matches("[a-z][a-z0-9_-]{0,30}") && !levels.contains(level)) {
                    levels.add(level);
                }
            }
        }

        var tiers = new ArrayList<Tier>();
        if (!subscription) {
            // Standard speed is a per-turn option even when the catalog only lists upgrades.
            tiers.add(new Tier("default", "default"));
            var advertised = model.has("serviceTiers") ? model.get("serviceTiers") : model.get("additionalSpeedTiers");
            if (advertised != null && advertised.isJsonArray()) {
                for (var item : advertised.getAsJsonArray()) {
                    var tier = item.isJsonObject()
                            ? text(item.getAsJsonObject(), "id")
                            : item.isJsonPrimitive() ? item.getAsString() : "";
                    var label = item.isJsonObject() ? text(item.getAsJsonObject(), "name") : "";
                    if (!tier.isBlank() && tiers.stream().noneMatch(t -> t.id().equals(tier))) {
                        tiers.add(new Tier(tier, label.isBlank() ? tier : label));
                    }
                }
            }
        }

        return new ModelChoice(id, text(model, subscription ? "display_name" : "displayName"), levels,
                text(model, "defaultReasoningEffort", "default_reasoning_level", "default_reasoning_effort"), tiers,
                ModelImages.supports(model), contextWindow(model));
    }

    public static int contextWindow(JsonObject model) {
        int smallest = 0;
        for (String key : List.of("", "top_provider", "limits", "capabilities")) {
            if (!key.isEmpty() && (!model.has(key) || !model.get(key).isJsonObject())) {
                continue;
            }
            var source = key.isEmpty() ? model : model.getAsJsonObject(key);
            for (String name : List.of("context_window", "contextWindow", "context_length", "contextLength",
                    "max_context_tokens", "max_input_tokens", "maxInputTokens", "inputTokenLimit")) {
                var value = source.get(name);
                if (value == null || !value.isJsonPrimitive()) {
                    continue;
                }
                try {
                    int limit = Integer.parseInt(value.getAsString());
                    if (limit > 0 && (smallest == 0 || limit < smallest)) {
                        smallest = limit;
                    }
                } catch (NumberFormatException ignored) {
                    // Unknown metadata is not a capacity claim.
                }
            }
        }
        return smallest;
    }

    public String effortHint(String level) {
        if (!efforts.contains(level)) {
            return "";
        }
        if (level.equals("ultra")) {
            return "atelier.usage.ultra";
        }

        if (level.equals("max")) {
            return "atelier.usage.max";
        }
        if ((id.startsWith("gpt-5.1-codex") || id.startsWith("gpt-5.2"))
                && level.equals(efforts.contains("xhigh") ? "xhigh" : "high")) {
            return "atelier.usage.plus";
        }

        return "";
    }

    public String speedHint(String tier) {
        for (var candidate : tiers) {
            if (candidate.id().equals(tier)) {
                var label = candidate.display().replace(" ", "");
                if (label.equals("ultrafast") || tier.equals("ultrafast")) {
                    return "atelier.usage.ultrafast";
                }

                if (label.equals("fast") || tier.equals("fast") || tier.equals("priority")) {
                    return "atelier.usage.fast";
                }
            }
        }

        return "";
    }

    static String text(JsonObject source, String... keys) {
        for (String key : keys) {
            var value = source.get(key);
            if (value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()) {
                return value.getAsString().strip();
            }
        }

        return "";
    }
}
