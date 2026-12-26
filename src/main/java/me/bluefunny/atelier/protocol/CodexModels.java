package me.bluefunny.atelier.protocol;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.BiFunction;

import com.google.gson.JsonObject;

/** Choices belong to the attached thread. Overrides are only sent at the start of a new turn. */
public final class CodexModels {
    private List<ModelChoice> catalog = List.of();
    private String model = "";
    private String effort = "";
    private boolean override;
    private boolean submitted;
    private CompletableFuture<Void> refreshing;
    private int revision;

    private String tier = "";
    private boolean tierChanged;

    public String tier() {
        return tier;
    }

    public void tier(String value) {
        if (!value.isEmpty()
                && (current() == null || current().tiers().stream().noneMatch(t -> t.id().equals(value)))) {
            throw new IllegalArgumentException("Unsupported service tier");
        }
        if (!tier.equals(value)) {
            tier = value;
            tierChanged = true;
            revision++;
        }
    }

    public String model() {
        return model;
    }

    public String effort() {
        return effort;
    }

    public List<ModelChoice> catalog() {
        return catalog;
    }

    public ModelChoice current() {
        return catalog.stream().filter(item -> item.id().equals(model)).findFirst().orElse(null);
    }

    public String label(String fallback) {
        return (model.isEmpty() ? fallback : model) + "  " + (effort.isEmpty() ? fallback : effort);
    }

    public int revision() {
        return revision;
    }

    public boolean loading() {
        return refreshing != null;
    }

    void attached(JsonObject thread) {
        tier = ModelChoice.text(thread, "serviceTier");
        tierChanged = false;
        model = ModelChoice.text(thread, "model");
        effort = ModelChoice.text(thread, "reasoningEffort");
        override = submitted = false;
        revision++;
    }

    void updated(JsonObject settings) {
        // Preserve an unsent selection while another client changes the shared thread.
        if (settings == null || override && !submitted || ModelChoice.text(settings, "model").isBlank()) {
            return;
        }
        model = ModelChoice.text(settings, "model");
        effort = ModelChoice.text(settings, "effort");
        if (settings.has("serviceTier") && !tierChanged) {
            tier = ModelChoice.text(settings, "serviceTier");
        }

        override = submitted = false;
        revision++;
    }

    private String preferred;
    private String preferredEffort;
    private String preferredTier;

    public void prefer(String model, String effort) {
        prefer(model, effort, "");
    }

    public void prefer(String model, String effort, String service) {
        if (model.isBlank() || this.model.equals(model) && this.effort.equals(effort) && service.equals(tier)) {
            return;
        }
        preferred = model;
        preferredEffort = effort;
        preferredTier = service;
    }

    public void inherit(CodexModels source) {
        if (source.model.isBlank()) {
            return;
        }
        if (catalog.isEmpty()) {
            catalog = source.catalog;
        }

        var chosen = catalog.stream().filter(entry -> entry.id().equals(source.model)).findFirst().orElse(null);
        if (chosen == null) {
            if (!catalog.isEmpty()) {
                return;
            }

            model = source.model;
            effort = source.effort;
        } else {
            select(chosen, chosen.efforts().contains(source.effort) ? source.effort : chosen.defaultEffort());
            tier(chosen.tiers().stream().anyMatch(t -> t.id().equals(source.tier)) ? source.tier : "");
        }

        override = true;
        submitted = false;
        revision++;
    }

    public void select(ModelChoice choice, String level) {
        if (!catalog.contains(choice) || !level.isEmpty() && !choice.efforts().contains(level)) {
            throw new IllegalArgumentException("Unsupported Codex selection");
        }
        if (!choice.id().equals(model) && !tier.isBlank()
                && choice.tiers().stream().noneMatch(t -> t.id().equals(tier))) {
            tier("");
        }

        model = choice.id();
        effort = level;
        override = true;
        submitted = false;
        revision++;
    }

    void apply(JsonObject params) {
        if (tier.equals("default")) {
            params.addProperty("serviceTierForTurn", "default");
        } else if (tierChanged) {
            params.addProperty("serviceTier", tier.isEmpty() ? (String) null : tier);
        }

        if (override) {
            submitted = true;
            params.addProperty("model", model);
            if (!effort.isEmpty()) {
                params.addProperty("effort", effort);
            }
        }
    }

    boolean resolvingDefault() {
        return loading() && preferred != null && !override;
    }

    public CompletableFuture<Void> refresh(BiFunction<String, JsonObject, CompletableFuture<JsonObject>> rpc,
            Executor main) {
        if (refreshing != null) {
            return refreshing;
        }

        var result = new CompletableFuture<Void>();
        refreshing = result;
        revision++;
        CompletableFuture.completedFuture("").thenCompose(cursor -> load(rpc, new ArrayList<>(), cursor))
                .whenCompleteAsync((entries, failure) -> {
                    if (failure == null) {
                        catalog = entries;
                        if (preferred != null && !override) {
                            entries.stream().filter(item -> item.id().equals(preferred)).findFirst().ifPresent(item -> {
                                if (!model.equals(preferred) || !effort.equals(preferredEffort)) {
                                    select(item, preferredEffort.isEmpty() || item.efforts().contains(preferredEffort)
                                            ? preferredEffort
                                            : item.defaultEffort());
                                }

                                tier(item.tiers().stream().anyMatch(t -> t.id().equals(preferredTier))
                                        ? preferredTier
                                        : "");
                            });
                        }
                    }

                    if (failure == null && current() != null && !tier.isBlank() &&
                            current().tiers().stream().noneMatch(t -> t.id().equals(tier))) {
                        tier("");
                    }
                    preferred = preferredEffort = preferredTier = null;
                }, main).whenComplete((ignored, failure) -> {
                    refreshing = null;
                    revision++;
                    result.complete(null);
                });

        return result;
    }

    private static CompletableFuture<List<ModelChoice>> load(
            BiFunction<String, JsonObject, CompletableFuture<JsonObject>> rpc,
            List<ModelChoice> entries, String cursor) {
        var params = new JsonObject();
        params.addProperty("limit", 100);
        if (!cursor.isBlank()) {
            params.addProperty("cursor", cursor);
        }

        return rpc.apply("model/list", params).thenCompose(reply -> {
            int before = entries.size();
            for (var entry : reply.getAsJsonArray("data")) {
                var info = entry.getAsJsonObject();
                if (info.has("hidden") && info.get("hidden").getAsBoolean()) {
                    continue;
                }

                var choice = ModelChoice.parse(info, false);
                if (entries.stream().noneMatch(row -> row.id().equals(choice.id()))) {
                    entries.add(choice);
                }
            }

            String next = ModelChoice.text(reply, "nextCursor");
            if (next.isEmpty() || next.equals(cursor) || entries.size() == before || entries.size() >= 1000) {
                return CompletableFuture.completedFuture(List.copyOf(entries));
            }
            return load(rpc, entries, next);
        });
    }
}
