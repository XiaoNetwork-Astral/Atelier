package me.bluefunny.atelier.protocol;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Predicate;

import com.google.gson.JsonObject;

/** Holds submitted messages until the tools that were already running at submission have finished. */
public final class Mailbox {
    private final Set<Long> inFlight = new HashSet<>();
    private final List<QueuedMessage> messages = new ArrayList<>();
    private long nextToolId = 1;
    private long nextMessageId = 1;

    public record Message(long id, String text, JsonObject context) {
        public Message {
            Objects.requireNonNull(text, "text");
            context = context == null ? new JsonObject() : context.deepCopy();
        }

        @Override
        public JsonObject context() {
            return context.deepCopy();
        }

        void redact(Consumer<JsonObject> filter) {
            filter.accept(context);
        }

        Message revised(Map<Long, String> edits) {
            String value = edits.get(id);
            return value == null || value.isBlank() || text.equals(value) ? this : new Message(id, value, context);
        }
    }

    // Hold only the player's unsent entries. A child may still need to ask the lead a question.
    public synchronized Set<Long> hold(Set<Long> ids) {
        var held = new HashSet<Long>();
        for (var entry : messages) {
            if (ids.contains(entry.message.id())) {
                entry.held = true;
                held.add(entry.message.id());
            }
        }

        return held;
    }

    public synchronized void release(Map<Long, String> edits) {
        for (var entry : messages) {
            if (entry.held) {
                entry.message = entry.message.revised(edits);
                entry.held = false;
            }
        }
    }

    public synchronized long beginTool() {
        long id = nextToolId();
        inFlight.add(id);
        return id;
    }

    public synchronized void finishTool(long tool) {
        if (!inFlight.remove(tool)) {
            return;
        }
        for (QueuedMessage queued : messages) {
            queued.waitingFor.remove(tool);
        }
    }

    public synchronized Message submit(String text, JsonObject context) {
        return submit(text, context, null);
    }

    public synchronized Message submit(String text, JsonObject context, String destination) {
        Message message = new Message(nextMessageId(), text, context);
        messages.add(new QueuedMessage(message, new HashSet<>(inFlight), destination));
        return message;
    }

    // A lead can be waiting for exactly this child. Preserve all barriers on the player's queue.
    public synchronized Message submitAgentRequest(String text, JsonObject context, String destination) {
        Message message = new Message(nextMessageId(), text, context);
        messages.addFirst(new QueuedMessage(message, new HashSet<>(), destination));
        return message;
    }

    /** Binds offline or provisional submissions and reports messages addressed to a different connection. */
    public synchronized List<Message> select(String destination, String provisional) {
        Objects.requireNonNull(destination, "destination");
        var discarded = new ArrayList<Message>();
        var iterator = messages.iterator();
        while (iterator.hasNext()) {
            var queued = iterator.next();
            if (queued.destination == null || queued.destination.equals(provisional)) {
                queued.destination = destination;
            } else if (!queued.destination.equals(destination)) {
                discarded.add(queued.message);
                iterator.remove();
            }
        }

        return List.copyOf(discarded);
    }

    public synchronized List<Message> discard(String destination) {
        var discarded = new ArrayList<Message>();
        var iterator = messages.iterator();
        while (iterator.hasNext()) {
            var queued = iterator.next();
            if (Objects.equals(queued.destination, destination)) {
                discarded.add(queued.message);
                iterator.remove();
            }
        }

        return List.copyOf(discarded);
    }

    public synchronized void finishTools() {
        inFlight.clear();
        expedite();
    }

    public synchronized void expedite() {
        for (QueuedMessage queued : messages) {
            queued.waitingFor.clear();
        }
    }

    public List<Message> takeReady() {
        return takeReadyIf(message -> true);
    }

    public synchronized List<Message> takeReadyIf(Predicate<Message> accept) {
        List<Message> ready = new ArrayList<>();
        Iterator<QueuedMessage> iterator = messages.iterator();
        while (iterator.hasNext()) {
            QueuedMessage queued = iterator.next();
            if (queued.held) {
                break;
            }
            if (queued.waitingFor.isEmpty()) {
                if (!accept.test(queued.message)) {
                    break;
                }

                ready.add(queued.message);
                iterator.remove();
            }
        }
        return List.copyOf(ready);
    }

    public synchronized boolean withdraw(long id) {
        return messages.removeIf(entry -> entry.message.id() == id);
    }

    /** Redact unpublished snapshots when the player hides a region. */
    public synchronized void redact(Consumer<JsonObject> filter) {
        for (var queued : messages) {
            queued.message.redact(filter);
        }
    }

    public synchronized boolean executing() {
        return !inFlight.isEmpty();
    }

    public synchronized int pending() {
        return messages.size();
    }

    public synchronized Message pollReady() {
        if (messages.isEmpty() || messages.getFirst().held || !messages.getFirst().waitingFor.isEmpty()) {
            return null;
        }
        return messages.removeFirst().message;
    }

    public synchronized void clear() {
        messages.clear();
        inFlight.clear();
    }

    private long nextToolId() {
        if (nextToolId <= 0) {
            throw new IllegalStateException("Tool ID space is exhausted.");
        }
        return nextToolId++;
    }

    private long nextMessageId() {
        if (nextMessageId <= 0) {
            throw new IllegalStateException("Message ID space is exhausted.");
        }
        return nextMessageId++;
    }

    private static final class QueuedMessage {
        private Message message;
        private boolean held;
        private final Set<Long> waitingFor;
        private String destination;

        private QueuedMessage(Message message, Set<Long> waitingFor, String destination) {
            this.message = message;
            this.waitingFor = waitingFor;
            this.destination = destination;
        }
    }
}
