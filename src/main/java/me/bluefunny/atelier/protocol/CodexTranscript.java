package me.bluefunny.atelier.protocol;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Predicate;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

/** Filters Codex thread items into the messages that belong in the player transcript. */
public final class CodexTranscript {
    private static final int SELECTION_LIMIT = 64;

    public record Entry(String id, boolean user, String text, String clientId, String model) {
        public Entry(String id, boolean user, String text, String clientId) {
            this(id, user, text, clientId, null);
        }
    }

    private final Set<String> seenIds = new HashSet<>();
    private final Map<String, Submission> selections = new LinkedHashMap<>();
    private String currentSelection;
    private long userVersion;

    void rewind(long id) {
        selections.values().removeIf(selection -> selection.id >= id);
        if (!selections.containsKey(currentSelection)) {
            currentSelection = null;
        }
    }

    void submit(String clientId, Mailbox.Message message) {
        var selection = message.context();
        selection.addProperty("clientUserMessageId", clientId);
        String text = message.text();
        int end = text.offsetByCodePoints(0, Math.min(160, text.codePointCount(0, text.length())));
        String excerpt = end == text.length() ? text : text.substring(0, end) + "…";
        selections.put(clientId, new Submission(message.id(), excerpt, selection, userVersion));
        if (selections.size() > SELECTION_LIMIT) {
            selections.remove(selections.keySet().iterator().next());
        }
    }

    Submission associate(Entry entry, boolean current) {
        Submission submission = selections.get(entry.clientId());
        if (current) {
            userVersion++;
            currentSelection = submission == null ? null : entry.clientId();
        }

        if (submission != null) {
            submission.selection.addProperty("itemId", entry.id());
            submission.accepted = true;
        }
        return submission;
    }

    void acceptSubmission(String clientId) {
        var submission = selections.get(clientId);
        if (submission != null) {
            submission.accepted = true;
            if (!submission.selection.has("itemId") && submission.userVersion == userVersion) {
                currentSelection = clientId;
            }
        }
    }

    boolean observed(String clientId) {
        var submission = selections.get(clientId);
        return submission != null && submission.selection.has("itemId");
    }

    void uncertain(String clientId) {
        var submission = selections.get(clientId);
        if (submission != null) {
            submission.uncertain = true;
        }

        clearCurrent(clientId);
    }

    void reject(String clientId) {
        selections.remove(clientId);
        clearCurrent(clientId);
    }

    private void clearCurrent(String clientId) {
        if (clientId.equals(currentSelection)) {
            currentSelection = null;
        }
    }

    void addSelections(JsonObject context, String messageId) {
        addSelections(context, messageId, selection -> true);
    }

    void addSelections(JsonObject context, String messageId, Predicate<JsonObject> visible) {
        if (messageId != null) {
            var exact = selections.get(messageId);
            if (exact == null) {
                exact = selections.values().stream()
                        .filter(entry -> messageId.equals(string(entry.selection, "itemId"))).findFirst().orElse(null);
            }

            if (exact != null && exact.accepted && !exact.uncertain && visible.test(exact.selection)) {
                context.add("submitted", exact.selection.deepCopy());
            }
            return;
        }

        var current = selections.get(currentSelection);
        if (current != null && visible.test(current.selection)) {
            context.add("submitted", current.selection.deepCopy());
        }
        var previous = new JsonArray();
        for (var submission : selections.values()) {
            if (submission.accepted && !submission.uncertain && visible.test(submission.selection)) {
                var reference = new JsonObject();
                reference.addProperty("message", submission.excerpt);
                reference.add("clientUserMessageId", submission.selection.get("clientUserMessageId"));
                if (submission.selection.has("itemId")) {
                    reference.add("itemId", submission.selection.get("itemId"));
                }

                previous.add(reference);
            }
        }
        if (!previous.isEmpty()) {
            context.add("submittedMessages", previous);
        }
    }

    static final class Submission {
        private final long id;
        private final String excerpt;
        private final JsonObject selection;
        private final long userVersion;
        private boolean accepted;
        private boolean uncertain;

        private Submission(long id, String excerpt, JsonObject selection, long userVersion) {
            this.id = id;
            this.excerpt = excerpt;
            this.selection = selection;
            this.userVersion = userVersion;
        }

        Long confirm() {
            if (!uncertain) {
                return null;
            }
            uncertain = false;
            return id;
        }
    }

    /**
     * Adds visible messages from a {@code thread/read} response in turn and item order. Messages already seen through
     * live events are omitted, so this can safely fill a transcript after reconnecting.
     */
    public List<Entry> history(JsonObject thread) {
        List<Entry> entries = new ArrayList<>();
        history(thread, entries::add, ignored -> {
        }, () -> {
        });
        return List.copyOf(entries);
    }

    void history(JsonObject thread, Consumer<Entry> output,
            Consumer<String> answered, Runnable compacted) {
        JsonArray turns = array(thread, "turns");
        if (turns == null) {
            return;
        }

        for (JsonElement turnElement : turns) {
            if (!turnElement.isJsonObject()) {
                continue;
            }
            var turn = turnElement.getAsJsonObject();
            String model = string(turn, "model");
            JsonArray items = array(turn, "items");
            if (items == null) {
                continue;
            }

            boolean reply = false;
            for (JsonElement itemElement : items) {
                if (!itemElement.isJsonObject()) {
                    continue;
                }

                var item = itemElement.getAsJsonObject();
                if ("contextCompaction".equals(string(item, "type"))) {
                    if ("completed".equals(string(turn, "status")) && completeCompaction(item)) {
                        compacted.run();
                    }

                    continue;
                }
                var entry = accept(item, model);
                if (entry.isPresent()) {
                    output.accept(entry.get());
                    reply = !entry.get().user();
                }
            }

            if (reply && "completed".equals(string(turn, "status"))) {
                answered.accept(string(turn, "id"));
            }
        }
    }

    boolean pendingCompaction(String id) {
        return id != null && !id.isBlank() && !seenIds.contains(id);
    }

    boolean completeCompaction(JsonObject item) {
        var status = string(item, "status");
        var id = string(item, "id");
        return (status == null || status.equals("completed")) && (!item.has("error") || item.get("error").isJsonNull())
                && pendingCompaction(id) && seenIds.add(id);
    }

    /** A resumed thread can coalesce steers. Keep the player's exact lines through the last completed turn. */
    public boolean rememberThrough(JsonObject thread, String id) {
        if (id.isBlank() || !thread.has("turns")) {
            return false;
        }
        var prefix = new JsonArray();
        for (var item : thread.getAsJsonArray("turns")) {
            prefix.add(item);
            if (id.equals(string(item.getAsJsonObject(), "id"))) {
                var covered = new JsonObject();
                covered.add("turns", prefix);
                history(covered);
                return true;
            }
        }

        return false;
    }

    /** Accepts the {@code params.item} payload of an {@code item/completed} notification. */
    public Optional<Entry> accept(JsonObject item) {
        return accept(item, null);
    }

    private Optional<Entry> accept(JsonObject item, String turnModel) {
        if (item == null) {
            return Optional.empty();
        }
        String type = string(item, "type");
        if (!"userMessage".equals(type) && !"agentMessage".equals(type)) {
            return Optional.empty();
        }

        String id = string(item, "id");
        if (id == null || id.isEmpty() || !seenIds.add(id)) {
            return Optional.empty();
        }

        if ("userMessage".equals(type)) {
            String text = userText(array(item, "content"));
            if (text.isEmpty()) {
                return Optional.empty();
            }

            String clientId = string(item, "clientId");
            return Optional.of(new Entry(id, true, text,
                    clientId != null ? clientId : string(item, "clientUserMessageId")));
        }

        if (isModeratedAway(item)) {
            return Optional.empty();
        }
        String text = string(item, "text");
        if (text == null || text.isEmpty()) {
            return Optional.empty();
        }

        String model = string(item, "model");
        return Optional.of(new Entry(id, false, text, null, model == null || model.isBlank() ? turnModel : model));
    }

    private static boolean isModeratedAway(JsonObject item) {
        JsonElement moderationElement = item.get("moderation");
        if (moderationElement == null || moderationElement.isJsonNull()) {
            return false;
        }
        if (!moderationElement.isJsonObject()) {
            return true;
        }

        JsonObject moderation = moderationElement.getAsJsonObject();
        JsonElement moderated = moderation.get("moderated");
        if (moderated == null || !moderated.isJsonPrimitive()
                || !moderated.getAsJsonPrimitive().isBoolean()) {
            return true;
        }
        if (moderated.getAsBoolean()) {
            return true;
        }

        JsonElement displayElement = moderation.get("display");
        if (displayElement == null || displayElement.isJsonNull()) {
            return false;
        }
        if (!displayElement.isJsonObject()) {
            return true;
        }

        String mode = string(displayElement.getAsJsonObject(), "mode");
        // Fail closed for future/unknown display modes rather than exposing hidden content.
        return !"show".equals(mode);
    }

    private static String userText(JsonArray content) {
        if (content == null) {
            return "";
        }
        StringBuilder text = new StringBuilder();
        for (JsonElement element : content) {
            if (!element.isJsonObject()) {
                continue;
            }

            JsonObject part = element.getAsJsonObject();
            if ("text".equals(string(part, "type"))) {
                String value = string(part, "text");
                if (value != null) {
                    if (!text.isEmpty()) {
                        text.append('\n');
                    }

                    text.append(value);
                }
            }
        }
        return text.toString();
    }

    private static JsonArray array(JsonObject object, String key) {
        if (object == null) {
            return null;
        }
        JsonElement value = object.get(key);
        return value != null && value.isJsonArray() ? value.getAsJsonArray() : null;
    }

    private static String string(JsonObject object, String key) {
        return object == null ? null : string(object.get(key));
    }

    private static String string(JsonElement value) {
        return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()
                ? value.getAsString()
                : null;
    }
}
