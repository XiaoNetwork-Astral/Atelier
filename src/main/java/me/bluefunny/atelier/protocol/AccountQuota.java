package me.bluefunny.atelier.protocol;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

/** Read only provider-reported allowance windows, never context length or request throughput. */
public final class AccountQuota {
    public record Window(int minutes, int remaining, long reset) {
    }

    private String model = "";
    private List<Window> windows = List.of();
    private long generation;
    private long nextRead;
    private long expiresAt;
    private boolean loading;

    public void clear() {
        generation++;
        windows = List.of();
        model = "";
        loading = false;
        nextRead = expiresAt = 0;
    }

    public void event(String method, long now) {
        if ("account/updated".equals(method) || "account/login/completed".equals(method)) {
            clear();
        } else if ("account/rateLimits/updated".equals(method)) {
            nextRead = Math.min(nextRead, now + 5);
        }
    }

    public List<Window> current(String selected, long now) {
        if (!selected.equals(model) || now >= expiresAt) {
            return List.of();
        }
        return windows.stream().filter(w -> w.reset() == 0 || w.reset() > now).toList();
    }

    public void tick(String selected, String thread, long now, Executor main,
            BiFunction<String, JsonObject, CompletableFuture<JsonObject>> request) {
        if (!selected.equals(model)) {
            clear();
            model = selected;
        }

        if (loading || now < nextRead || model.isEmpty() || thread.isBlank()) {
            return;
        }
        long token = generation;
        nextRead = now + 90;
        loading = true;
        var params = new JsonObject();
        params.addProperty("threadId", thread);
        params.addProperty("excludeResetCreditDetails", true);

        try {
            request.apply("account/rateLimits/read", params)
                    .orTimeout(20, TimeUnit.SECONDS)
                    .whenCompleteAsync((reply, failure) -> {
                        if (token != generation) {
                            return;
                        }

                        loading = false;
                        windows = failure == null ? parse(reply, selected, now) : List.of();
                        expiresAt = now + 180;
                        for (var window : windows) {
                            if (window.reset() > now) {
                                nextRead = Math.min(nextRead, window.reset());
                            }
                        }
                    }, main);
        } catch (RuntimeException unavailable) {
            windows = List.of();
            loading = false;
        }
    }

    private static JsonObject object(JsonElement element) {
        return element != null && element.isJsonObject() ? element.getAsJsonObject() : null;
    }

    public static List<Window> parse(JsonObject reply, String model, long now) {
        if (reply == null || model.isBlank()) {
            return List.of();
        }
        var buckets = object(reply.get("rateLimitsByLimitId"));
        JsonObject chosen = null;
        if (buckets != null) {
            chosen = object(buckets.get(model));
            if (chosen == null) {
                for (var entry : buckets.entrySet()) {
                    var info = object(entry.getValue());
                    if (info != null && model.equals(ModelChoice.text(info, "normalModelSlug"))) {
                        if (chosen != null) {
                            return List.of();
                        }

                        chosen = info;
                    }
                }
            }
            if (chosen == null) {
                chosen = object(buckets.get("codex"));
            }
        }

        if (chosen == null) {
            chosen = object(reply.get("rateLimits"));
        }
        if (chosen == null) {
            return List.of();
        }

        String slug = ModelChoice.text(chosen, "normalModelSlug");
        String id = ModelChoice.text(chosen, "limitId");
        if (!slug.isEmpty() && !slug.equals(model) && !id.equals(model)
                || slug.isEmpty() && !id.isEmpty() && !id.equals("codex") && !id.equals(model)) {
            return List.of();
        }

        var result = new ArrayList<Window>(2);
        for (String kind : List.of("primary", "secondary")) {
            var window = object(chosen.get(kind));
            if (window == null) {
                continue;
            }

            try {
                int duration = Math.toIntExact(integer(window, "windowDurationMins"));
                int used = Math.toIntExact(integer(window, "usedPercent"));
                long reset = !window.has("resetsAt") || window.get("resetsAt").isJsonNull()
                        ? 0
                        : integer(window, "resetsAt");
                if (duration <= 0 || used < 0 || used > 100 || reset != 0 && reset <= now) {
                    continue;
                }

                var known = new Window(duration, 100 - used, reset);
                if (!result.contains(known)) {
                    result.add(known);
                }
            } catch (RuntimeException invalid) {
                // Another window may still be valid.
            }
        }
        return List.copyOf(result);
    }

    private static long integer(JsonObject o, String key) {
        var value = o.getAsJsonPrimitive(key);
        if (value == null || !value.isNumber()) {
            throw new IllegalArgumentException();
        }

        return value.getAsBigDecimal().longValueExact();
    }
}
