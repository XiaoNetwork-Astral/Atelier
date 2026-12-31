package me.bluefunny.atelier.protocol;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;

import com.google.gson.JsonObject;

/** One progress stream per player, independent of chat, preview frames and ordinary toast lifetimes. */
public final class BuildProgress {
    private static final long EASE = 180_000_000L;
    private static final long FINISH = 850_000_000L;
    private final LinkedHashMap<String, Task> active = new LinkedHashMap<>();
    private final LinkedHashMap<String, Task> finished = new LinkedHashMap<>();

    public static final class Task {
        private final String label;
        private final int total;
        private int count;
        private double start;
        private double target;
        private long updated;
        private String phase = "running";

        private Task(String label, int total) {
            this.label = label;
            this.total = total;
        }

        public String label() {
            return label;
        }

        public int total() {
            return total;
        }

        public int count() {
            return count;
        }

        public String phase() {
            return phase;
        }

        public double fraction(long now) {
            double t = Math.clamp((now - updated) / (double) EASE, 0, 1);
            return target - (target - start) * (1 - t) * (1 - t);
        }

        private void advance(String state, int processed, long now) {
            if (processed == count && state.equals(phase)) {
                return;
            }
            start = fraction(now);
            updated = now;
            phase = state;
            count = Math.max(count, processed);
            target = state.equals("complete") ? 1 : Math.min(.999, count / (double) total);
        }
    }

    public record View(List<Task> tasks, int more) {
    }

    public void receive(JsonObject event, long now) {
        if (!Values.flag(event, "personal", false)) {
            return;
        }
        String id = Values.text(event, "action", "");
        if (id.isBlank()) {
            return;
        }

        String state = Values.text(event, "phase", "");
        boolean terminal = switch (state) {
            case "complete", "conflict", "stopped" -> true;
            default -> false;
        };

        if (!terminal && !state.equals("running") && !state.equals("stopping")) {
            return;
        }
        var task = active.get(id);
        if (task == null) {
            if (!state.equals("running") || finished.containsKey(id)) {
                return;
            }

            int total = Values.integer(event, "planned", 0, 0, Integer.MAX_VALUE);
            if (total == 0) {
                return;
            }
            task = new Task(Values.text(event, "label", ""), total);
            active.put(id, task);
        }

        task.advance(state, Values.integer(event, "processed", task.count, 0, task.total), now);
        if (terminal) {
            active.remove(id);
            finished.put(id, task);
            while (finished.size() > 8) {
                finished.pollFirstEntry();
            }
        }
    }

    public void dismiss(String id) {
        active.remove(id);
        finished.remove(id);
    }

    public void clear() {
        active.clear();
        finished.clear();
    }

    public View view(int limit, long now) {
        if (active.isEmpty() && finished.isEmpty()) {
            return null;
        }
        finished.values().removeIf(t -> now - t.updated >= FINISH);
        if (active.isEmpty() && finished.isEmpty()) {
            return null;
        }

        var list = new ArrayList<Task>();
        for (var task : active.reversed().values()) {
            if (list.size() == limit) {
                break;
            }

            list.add(task);
        }
        int more = active.size() - list.size();
        for (var task : finished.reversed().values()) {
            if (list.size() == limit) {
                break;
            }

            list.add(task);
        }
        return new View(list, more);
    }
}
