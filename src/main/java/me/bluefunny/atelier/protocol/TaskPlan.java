package me.bluefunny.atelier.protocol;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

/** A conversation owns its schedule. Only a verified stage can advance a construction step. */
public final class TaskPlan {
    private static final int MAX_STEPS = 128;
    private static final int PAGE_SIZE = 32;

    public record Step(String id, String title, boolean done, String receipt) {
        public Step {
            if (id == null || id.isBlank() || id.length() > 48 || title == null || title.isBlank()
                    || title.length() > 160
                    || id.codePoints().anyMatch(Character::isISOControl)
                    || title.codePoints().anyMatch(Character::isISOControl)) {
                throw new IllegalArgumentException("Use a single-line step id (up to 48 characters) "
                        + "and title (up to 160 characters)");
            }
        }
    }

    private List<Step> steps = List.of();
    private final Set<String> unverified = new HashSet<>();
    private String stage;
    private String bound;
    private String pause = "";
    private long revision;

    public List<Step> steps() {
        return steps;
    }

    public List<String> unverified() {
        return unverified.stream().sorted().toList();
    }

    public boolean hasUnverified() {
        return !unverified.isEmpty();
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
        return bound != null;
    }

    public long revision() {
        return revision;
    }

    public int completed() {
        return (int) steps.stream().filter(Step::done).count();
    }

    public JsonObject update(JsonObject args, boolean untrackedConstruction) {
        String op = Values.required(args, "op");
        if (op.equals("get")) {
            int offset = Values.integer(args, "offset", 0, 0, MAX_STEPS);
            int limit = Values.integer(args, "limit", PAGE_SIZE, 1, MAX_STEPS);
            var page = describe(true, offset, limit);
            page.addProperty("offset", offset);
            return page;
        }

        if (!op.equals("set") || !Set.of("op", "steps").containsAll(args.keySet())
                || !args.has("steps") || !args.get("steps").isJsonArray()) {
            throw new IllegalArgumentException("Use op=set with the ordered steps array, or op=get");
        }
        var input = args.getAsJsonArray("steps");
        if (input.size() > MAX_STEPS) {
            throw new IllegalArgumentException("Use up to 128 steps in the current plan. "
                    + "Group related work or replace completed steps with the next phase, keeping unfinished steps.");
        }

        var revised = new ArrayList<Step>(input.size());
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
            if (done && (id.equals(bound) || unverified.contains(id))) {
                throw new IllegalStateException("This construction step has no successful verification receipt");
            }
            if (untrackedConstruction && done && (existing == null || !existing.done())) {
                throw new IllegalStateException(
                        "Prepare unfinished steps only. Ongoing untracked construction does not complete a step.");
            }

            revised.add(new Step(id, Values.required(entry, "title").strip(), done,
                    done && existing != null ? existing.receipt() : null));
        }
        if (bound != null && !ids.contains(bound)) {
            throw new IllegalStateException("Keep the current step until verification or cancellation");
        }

        if (!steps.equals(revised) || !pause.isEmpty()) {
            steps = List.copyOf(revised);
            pause = "";
            revision++;
        }
        return describe(false);
    }

    public void begin(String version) {
        if (version.equals(stage)) {
            return;
        }
        if (bound != null) {
            throw new IllegalStateException("Wait for the active stage receipt before submitting another");
        }

        // Keep the last version even without a binding so repeated approval cannot adopt a new step.
        stage = version;
        if (pause.isEmpty()) {
            String next = active();
            if (!next.isEmpty()) {
                bound = next;
                unverified.add(next);
                revision++;
            }
        }
    }

    public boolean owns(String version) {
        return bound != null && stage.equals(version);
    }

    public boolean verified(String version) {
        if (!owns(version)) {
            return false;
        }
        steps = steps.stream().map(step -> step.id().equals(bound)
                ? new Step(step.id(), step.title(), true, version)
                : step).toList();
        unverified.remove(bound);
        bound = null;
        revision++;
        return true;
    }

    public void pause(String reason) {
        if (active().isEmpty()) {
            return;
        }
        bound = null;
        pause = reason;
        revision++;
    }

    public void restore(List<Step> snapshot) {
        restore(snapshot, List.of());
    }

    public void restore(List<Step> snapshot, List<String> pending) {
        steps = List.copyOf(snapshot);
        unverified.clear();
        unverified.addAll(pending);
        // An archived verification guard is not an active stage or a permission to resume it.
        stage = bound = null;
        pause = active().isEmpty() ? "" : "restored";
        revision++;
    }

    public JsonObject describe(boolean full) {
        return describe(full, 0, MAX_STEPS);
    }

    private JsonObject describe(boolean full, int offset, int limit) {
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
        if (awaitingVerification()) {
            result.addProperty("verifying", stage);
        }

        var list = new JsonArray();
        JsonObject verified = null;
        if (full) {
            int end = Math.min(offset + limit, steps.size());
            if (end < steps.size()) {
                result.addProperty("nextOffset", end);
            }
            for (int i = offset; i < end; i++) {
                var step = steps.get(i);
                list.add(describe(step));
                if (step.receipt() != null) {
                    if (verified == null) {
                        verified = new JsonObject();
                    }
                    verified.addProperty(step.id(), step.receipt());
                }
            }
        } else {
            for (var step : steps) {
                if (step.id().equals(next)) {
                    list.add(describe(step));
                    break;
                }
            }
        }
        result.add("steps", list);
        if (verified != null) {
            result.add("verified", verified);
        }
        return result;
    }

    private static JsonObject describe(Step step) {
        var item = new JsonObject();
        item.addProperty("id", step.id());
        item.addProperty("title", step.title());
        item.addProperty("done", step.done());
        return item;
    }
}
