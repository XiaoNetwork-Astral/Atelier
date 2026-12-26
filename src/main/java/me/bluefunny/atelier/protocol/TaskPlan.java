package me.bluefunny.atelier.protocol;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

/** A conversation owns its schedule. Only a verified stage can advance a construction step. */
public final class TaskPlan {
    public record Step(String id, String title, boolean done, String receipt) {
        public Step {
            if (id == null || id.isBlank() || id.length() > 48 || title == null || title.isBlank()
                    || title.length() > 160
                    || id.codePoints().anyMatch(Character::isISOControl)
                    || title.codePoints().anyMatch(Character::isISOControl)) {
                throw new IllegalArgumentException("Use a short step id and a single-line title");
            }
        }
    }

    private List<Step> steps = List.of();
    private String stage;
    private String bound;
    private String pause = "";
    private long revision;

    public List<Step> steps() {
        return steps;
    }

    public String active() {
        if (bound != null) {
            return bound;
        }
        for (var step : steps) {
            if (!step.done()) {
                return step.id();
            }
        }

        return "";
    }

    public boolean running() {
        return pause.isEmpty() && !active().isEmpty();
    }

    public boolean paused() {
        return !pause.isEmpty();
    }

    public boolean awaitingVerification() {
        return stage != null;
    }

    public long revision() {
        return revision;
    }

    public int completed() {
        return (int) steps.stream().filter(Step::done).count();
    }

    public JsonObject update(JsonObject args) {
        String op = Values.required(args, "op");
        if (op.equals("get")) {
            return describe(true);
        }

        if (!op.equals("set") || !args.has("steps") || !args.get("steps").isJsonArray()) {
            throw new IllegalArgumentException("Use op=set with the entire ordered steps array, or op=get");
        }
        var input = args.getAsJsonArray("steps");
        if (input.size() > 128) {
            throw new IllegalArgumentException("Use up to 128 stages per plan. Combine related steps.");
        }

        var revised = new ArrayList<Step>();
        var ids = new HashSet<String>();
        for (var item : input) {
            if (!item.isJsonObject()) {
                throw new IllegalArgumentException("Each step needs id and title");
            }

            var entry = item.getAsJsonObject();
            if (!Set.of("id", "title", "done").containsAll(entry.keySet())) {
                throw new IllegalArgumentException("Use id, title and optional done");
            }
            var id = Values.required(entry, "id").strip();
            if (!ids.add(id)) {
                throw new IllegalArgumentException("Duplicate step id");
            }

            var existing = steps.stream().filter(step -> step.id().equals(id)).findFirst().orElse(null);
            boolean done = Values.flag(entry, "done", existing != null && existing.done());
            if (id.equals(bound) && done) {
                throw new IllegalStateException("This step is still under verification");
            }

            revised.add(new Step(id, Values.required(entry, "title").strip(), done,
                    done && existing != null ? existing.receipt() : null));
        }
        if (bound != null && !ids.contains(bound)) {
            throw new IllegalStateException("Keep the current step until verification or cancellation");
        }

        steps = List.copyOf(revised);
        pause = "";
        revision++;
        return describe(false);
    }

    public void begin(String version) {
        if (!running() || owns(version)) {
            return;
        }
        if (stage != null) {
            throw new IllegalStateException("Wait for the active stage receipt before submitting another");
        }

        bound = active();
        stage = version;
        revision++;
    }

    public boolean owns(String version) {
        return stage != null && stage.equals(version);
    }

    public boolean verified(String version) {
        if (!owns(version)) {
            return false;
        }
        steps = steps.stream().map(step -> step.id().equals(bound)
                ? new Step(step.id(), step.title(), true, version)
                : step).toList();
        stage = bound = null;
        revision++;
        return true;
    }

    public void pause(String reason) {
        if (active().isEmpty()) {
            return;
        }
        stage = bound = null;
        pause = reason;
        revision++;
    }

    public void restore(List<Step> snapshot) {
        steps = List.copyOf(snapshot);
        stage = bound = null;
        pause = active().isEmpty() ? "" : "restored";
        revision++;
    }

    public JsonObject describe(boolean full) {
        var result = new JsonObject();
        result.addProperty("completed", completed());
        result.addProperty("total", steps.size());
        String next = active();
        if (!next.isEmpty()) {
            result.addProperty("current", next);
        }

        if (!pause.isEmpty()) {
            result.addProperty("paused", pause);
        }
        if (stage != null) {
            result.addProperty("verifying", stage);
        }

        var list = new JsonArray();
        for (var step : steps) {
            if (full || step.id().equals(next)) {
                var item = new JsonObject();
                item.addProperty("id", step.id());
                item.addProperty("title", step.title());
                item.addProperty("done", step.done());
                if (step.receipt() != null) {
                    item.addProperty("verified", step.receipt());
                }

                list.add(item);
            }
        }
        result.add("steps", list);
        return result;
    }
}
