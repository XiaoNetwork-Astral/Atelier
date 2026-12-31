package me.bluefunny.atelier.protocol;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Predicate;

import com.google.gson.JsonObject;

/** Holds submitted messages until the tools that were already running at submission have finished. */
public final class Mailbox {
    public static final int INPUT_LIMIT = 8192;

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

        Message append(String suffix, JsonObject snapshot) {
            if (suffix.length() >= INPUT_LIMIT - text.length()
                    || !(snapshot == null ? context.isEmpty() : context.equals(snapshot))) {
                return null;
            }
            return new Message(id, text + "\n" + suffix, context);
        }
    }

    public synchronized String appendQueued(long id, String text, JsonObject context, String destination) {
        if (messages.isEmpty()) {
            return null;
        }
        var tail = messages.getLast();
        if (tail.message.id() != id || tail.agentRequest || !Objects.equals(destination, tail.destination)
                || !inFlight.equals(tail.waitingFor)) {
            return null;
        }
        var merged = tail.message.append(text, context);
        if (merged == null) {
            return null;
        }
        tail.message = merged;
        return merged.text();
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
        messages.add(new QueuedMessage(message, new HashSet<>(inFlight), destination, false));
        return message;
    }

    // A lead can be waiting for exactly this child. Preserve all barriers on the player's queue.
    public synchronized Message submitAgentRequest(String text, JsonObject context, String destination) {
        Message message = new Message(nextMessageId(), text, context);
        messages.addFirst(new QueuedMessage(message, new HashSet<>(), destination, true));
        return message;
    }

    /** Binds offline submissions and reports messages addressed to a different connection. */
    public synchronized List<Message> select(String destination) {
        Objects.requireNonNull(destination, "destination");
        var discarded = new ArrayList<Message>();
        var iterator = messages.iterator();
        while (iterator.hasNext()) {
            var queued = iterator.next();
            if (queued.destination == null) {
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
        for (var queued : messages) {
            queued.waitingFor.clear();
        }
    }

    public synchronized boolean canExpedite(String destination, Set<Long> playerMessages) {
        return !messages.isEmpty() && messages.getFirst().addressedTo(destination, playerMessages);
    }

    public synchronized void expedite(String destination, Set<Long> playerMessages) {
        for (var queued : messages) {
            if (!queued.addressedTo(destination, playerMessages)) {
                break;
            }
            queued.waitingFor.clear();
        }
    }

    /** Tries the addressed prefix without releasing tool barriers on any rejected input. */
    public synchronized boolean pushExpedited(String destination, Set<Long> playerMessages,
            Predicate<Message> accept) {
        boolean accepted = false;
        var iterator = messages.iterator();
        while (iterator.hasNext()) {
            var queued = iterator.next();
            if (!queued.addressedTo(destination, playerMessages) || !accept.test(queued.message)) {
                break;
            }
            iterator.remove();
            accepted = true;
        }
        return accepted;
    }

    public List<Message> takeReady() {
        return takeReadyIf(message -> true);
    }

    public List<Message> takeReadyIf(Predicate<Message> accept) {
        List<Message> ready = new ArrayList<>();
        pushReady(message -> {
            if (!accept.test(message)) {
                return false;
            }
            ready.add(message);
            return true;
        });
        return List.copyOf(ready);
    }

    public synchronized void pushReady(Predicate<Message> accept) {
        Iterator<QueuedMessage> iterator = messages.iterator();
        while (iterator.hasNext()) {
            QueuedMessage queued = iterator.next();
            if (queued.waitingFor.isEmpty()) {
                if (!accept.test(queued.message)) {
                    break;
                }
                iterator.remove();
            }
        }
    }

    public synchronized boolean withdraw(long id) {
        for (int i = 0; i < messages.size(); i++) {
            if (messages.get(i).message.id() == id) {
                messages.remove(i);
                return true;
            }
        }
        return false;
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
        if (messages.isEmpty() || !messages.getFirst().waitingFor.isEmpty()) {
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
        private final Set<Long> waitingFor;
        private String destination;
        private final boolean agentRequest;

        private boolean addressedTo(String target, Set<Long> playerMessages) {
            return !agentRequest && Objects.equals(destination, target) && playerMessages.contains(message.id());
        }

        private QueuedMessage(Message message, Set<Long> waitingFor, String destination, boolean agentRequest) {
            this.message = message;
            this.waitingFor = waitingFor;
            this.destination = destination;
            this.agentRequest = agentRequest;
        }
    }
}
