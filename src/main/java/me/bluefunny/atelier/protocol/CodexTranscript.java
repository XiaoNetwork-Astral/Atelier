package me.bluefunny.atelier.protocol;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Predicate;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

/** Filters Codex thread items into the messages that belong in the player transcript. */
public final class CodexTranscript {
    private static final int SELECTION_LIMIT = 64;
    private static final int RECENT_ITEMS = 8192;
    private static final int RECENT_ANSWERS = 256;

    public record Entry(String id, boolean user, String text, String clientId, String model) {
        public Entry(String id, boolean user, String text, String clientId) {
            this(id, user, text, clientId, null);
        }
    }

    record Reply(String turn, String item) {
    }

    private final LinkedHashMap<String, Boolean> seenItems = new LinkedHashMap<>();
    private final Set<String> answeredTurns = new LinkedHashSet<>();
    private final Map<String, Submission> selections = new LinkedHashMap<>();
    private String currentSelection;
    private long userVersion;

    void clearSelection() {
        currentSelection = null;
        userVersion++;
    }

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
        int end = 0;
        for (int points = 0; points < 160 && end < text.length(); points++) {
            end += Character.charCount(text.codePointAt(end));
        }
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
     * Adds visible messages from history in turn and item order. Messages already seen through live events are omitted,
     * so this can safely fill a transcript after reconnecting.
     */
    public List<Entry> history(JsonObject thread) {
        List<Entry> entries = new ArrayList<>();
        history(thread, entries::add, (turn, item) -> {
        }, () -> {
        });
        return List.copyOf(entries);
    }

    Reply history(JsonObject thread, Consumer<Entry> output, BiConsumer<String, String> answered, Runnable compacted) {
        JsonArray turns = array(thread, "turns");
        return turns == null ? null : history(turns, turns.size(), output, answered, compacted, null);
    }

    // A checkpoint has no output sink: record item IDs without decoding the remembered messages.
    private Reply history(JsonArray turns, int limit, Consumer<Entry> output, BiConsumer<String, String> answered,
            Runnable compacted, BiConsumer<String, String> checkpointUserItem) {
        boolean emit = output != null;
        Reply activeReply = null;
        for (int i = 0; i < limit; i++) {
            var turnElement = turns.get(i);
            if (!turnElement.isJsonObject()) {
                continue;
            }
            var turn = turnElement.getAsJsonObject();
            JsonArray items = array(turn, "items");
            if (items == null) {
                continue;
            }

            String model = emit ? string(turn, "model") : null;
            String turnId = string(turn, "id");
            String status = string(turn, "status");
            boolean completed = "completed".equals(status);
            String reply = null;
            for (var itemElement : items) {
                if (!itemElement.isJsonObject()) {
                    continue;
                }

                var item = itemElement.getAsJsonObject();
                String type = string(item, "type");
                if ("contextCompaction".equals(type)) {
                    if (completed && completeCompaction(item) && emit) {
                        compacted.run();
                    }

                    continue;
                }
                if ("userMessage".equals(type)) {
                    reply = null;
                }
                String id = messageId(item, type);
                if (id == null) {
                    continue;
                }
                if (!emit) {
                    if (checkpointUserItem != null && "userMessage".equals(type)) {
                        checkpointUserItem.accept(id, clientId(item));
                    }
                    rememberItem(id, false);
                    continue;
                }
                var seen = seenItems.get(id);
                if (Boolean.FALSE.equals(seen) || withheld(item, type, id)) {
                    continue;
                }
                if (seen != null) {
                    // A reply seen live is still evidence when its completed turn is reread.
                    if ("agentMessage".equals(type)) {
                        reply = id;
                    }
                    continue;
                }
                var entry = visibleMessage(item, type, id, model);
                if (entry != null) {
                    rememberItem(id, true);
                    output.accept(entry);
                    if (!entry.user()) {
                        reply = id;
                    }
                }
            }

            if (completed && (!emit || reply != null) && remember(answeredTurns, turnId, RECENT_ANSWERS) && emit) {
                answered.accept(turnId, reply);
            }
            if ("inProgress".equals(status)) {
                activeReply = reply == null ? null : new Reply(turnId, reply);
            }
        }
        return activeReply;
    }

    boolean pendingCompaction(String id) {
        return id != null && !id.isBlank() && !seenItems.containsKey(id);
    }

    boolean completeCompaction(JsonObject item) {
        var status = string(item, "status");
        var id = string(item, "id");
        return (status == null || status.equals("completed")) && (!item.has("error") || item.get("error").isJsonNull())
                && rememberItem(id, false);
    }

    /** A resumed thread can coalesce steers. Keep the player's exact lines through the last completed turn. */
    public boolean rememberThrough(JsonObject thread, String id) {
        return rememberThrough(thread, id, null);
    }

    public boolean rememberThrough(JsonObject thread, String id, BiConsumer<String, String> userItem) {
        var turns = array(thread, "turns");
        if (id == null || id.isBlank() || turns == null) {
            return false;
        }
        for (int i = 0; i < turns.size(); i++) {
            var value = turns.get(i);
            if (value.isJsonObject()) {
                var turn = value.getAsJsonObject();
                var status = string(turn, "status");
                if (id.equals(string(turn, "id")) && (status == null || switch (status) {
                    case "completed", "interrupted", "failed" -> true;
                    default -> false;
                })) {
                    history(turns, i + 1, null, null, null, userItem);
                    return true;
                }
            }
        }

        return false;
    }

    /** Accepts the {@code params.item} payload of an {@code item/completed} notification. */
    public Optional<Entry> accept(JsonObject item) {
        String type = string(item, "type");
        String id = messageId(item, type);
        if (id == null || withheld(item, type, id) || seenItems.containsKey(id)) {
            return Optional.empty();
        }
        var entry = visibleMessage(item, type, id, null);
        if (entry != null) {
            rememberItem(id, true);
        }
        return Optional.ofNullable(entry);
    }

    private static String messageId(JsonObject item, String type) {
        if (!"userMessage".equals(type) && !"agentMessage".equals(type)) {
            return null;
        }

        String id = string(item, "id");
        return id == null || id.isBlank() ? null : id;
    }

    private boolean withheld(JsonObject item, String type, String id) {
        if (!"agentMessage".equals(type) || !isModeratedAway(item)) {
            return false;
        }
        if (!rememberItem(id, false)) {
            seenItems.replace(id, false);
        }
        return true;
    }

    private boolean rememberItem(String id, boolean visible) {
        if (id == null || id.isBlank() || seenItems.putIfAbsent(id, visible) != null) {
            return false;
        }
        if (seenItems.size() > RECENT_ITEMS) {
            seenItems.pollFirstEntry();
        }
        return true;
    }

    private static boolean remember(Set<String> ids, String id, int limit) {
        if (id == null || id.isBlank() || !ids.add(id)) {
            return false;
        }
        if (ids.size() > limit) {
            var oldest = ids.iterator();
            oldest.next();
            oldest.remove();
        }
        return true;
    }

    private static Entry visibleMessage(JsonObject item, String type, String id, String turnModel) {
        if ("userMessage".equals(type)) {
            String text = userText(array(item, "content"));
            if (text.isEmpty()) {
                return null;
            }

            return new Entry(id, true, text, clientId(item));
        }

        String text = string(item, "text");
        if (text == null || text.isEmpty()) {
            return null;
        }

        String model = string(item, "model");
        return new Entry(id, false, text, null, model == null || model.isBlank() ? turnModel : model);
    }

    private static String clientId(JsonObject item) {
        String id = string(item, "clientId");
        return id == null || id.isBlank() ? string(item, "clientUserMessageId") : id;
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
