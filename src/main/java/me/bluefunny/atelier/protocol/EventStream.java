package me.bluefunny.atelier.protocol;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.InterruptedIOException;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.Strictness;

/** SSE deltas are provisional. A missing terminal event never releases a partial tool batch. */
public final class EventStream {
    private static final int MAX_STREAM_CHARS = 8 * 1024 * 1024;
    private static final Gson JSON = new GsonBuilder().setStrictness(Strictness.STRICT).create();
    private final LiveReply live;
    private final StringBuilder text = new StringBuilder();
    private final StringBuilder reasoning = new StringBuilder();
    private final List<Call> calls = new ArrayList<>();
    private final JsonArray blocks = new JsonArray();
    private JsonObject block;
    private boolean started;
    private boolean refused;
    private String stop = "";
    private final StringBuilder fragment = new StringBuilder();

    EventStream(LiveReply live) {
        this.live = live;
    }

    JsonObject read(InputStream input, boolean messages, String... secrets) throws IOException {
        return read(input, messages, () -> {
        }, secrets);
    }

    JsonObject read(InputStream input, boolean messages, Runnable progress, String... secrets) throws IOException {
        var frames = new Frames(input);
        Frame frame;
        while ((frame = frames.next()) != null) {
            if (!messages && frame.data().strip().equals("[DONE]") && frame.matches("chat.completion.chunk")) {
                return finishChat();
            }

            var event = JSON.fromJson(frame.data(), JsonObject.class);
            if (event == null) {
                throw invalid();
            }
            String type = ModelChoice.text(event, "type");
            if ((event.has("error") && !event.get("error").isJsonNull()) || "error".equals(type)) {
                throw new ServiceError("Provider stream error", ServiceError.http(200, event, secrets));
            }
            if (messages) {
                if (!frame.matches(type)) {
                    throw invalid();
                }
                if (message(event, progress)) {
                    var result = new JsonObject();
                    result.addProperty("role", "assistant");
                    result.addProperty("type", "message");
                    result.add("content", blocks);
                    result.addProperty("stop_reason", stop);
                    return MessagesApi.reply(result);
                }
            } else {
                String object = ModelChoice.text(event, "object");
                if (!frame.matches("chat.completion.chunk")
                        || (!type.isEmpty() && !"chat.completion.chunk".equals(type))
                        || (!object.isEmpty() && !"chat.completion.chunk".equals(object))) {
                    throw invalid();
                }
                chat(event, progress);
            }
        }

        throw new ServiceError("Stream interrupted", "The stream ended before completion", Duration.ZERO, true);
    }

    private void chat(JsonObject event, Runnable progress) {
        for (var value : event.getAsJsonArray("choices")) {
            var choice = value.getAsJsonObject();
            if (choice.has("index") && index(choice) != 0) {
                continue;
            }
            if (!stop.isEmpty()) {
                throw invalid();
            }

            stop = ModelChoice.text(choice, "finish_reason");
            var delta = choice.getAsJsonObject("delta");
            boolean advanced = !stop.isEmpty();
            if (delta == null) {
                if (advanced) {
                    progress.run();
                }
                continue;
            }

            String role = piece(delta, "role");
            if (!role.isEmpty()) {
                if (!"assistant".equals(role)) {
                    throw invalid();
                }
                advanced |= !started;
                started = true;
            }
            String content = piece(delta, "content");
            String thought = piece(delta, "reasoning_content");
            String refusal = piece(delta, "refusal");
            advanced |= !content.isEmpty() || !thought.isEmpty() || !refusal.isEmpty();
            refused |= !refusal.isEmpty();
            text.append(content).append(refusal);
            reasoning.append(thought);
            if (live != null) {
                live.append(content);
                live.thinking(thought.length());
            }
            if (delta.has("tool_calls") && !delta.get("tool_calls").isJsonNull()) {
                for (var entry : delta.getAsJsonArray("tool_calls")) {
                    var part = entry.getAsJsonObject();
                    int index = index(part);
                    String type = piece(part, "type");
                    if (!type.isEmpty() && !"function".equals(type)) {
                        throw invalid();
                    }
                    if (index == calls.size()) {
                        calls.add(new Call());
                    }

                    var call = calls.get(index);
                    String id = piece(part, "id");
                    advanced |= !id.isEmpty();
                    call.id.append(id);
                    if (part.has("function")) {
                        var function = part.getAsJsonObject("function");
                        String name = piece(function, "name");
                        String args = piece(function, "arguments");
                        advanced |= !name.isEmpty() || !args.isEmpty();
                        call.name.append(name);
                        call.args.append(args);
                    }
                }
            }
            if (advanced) {
                progress.run();
            }
        }
    }

    private record Call(StringBuilder id, StringBuilder name, StringBuilder args) {
        Call() {
            this(new StringBuilder(), new StringBuilder(), new StringBuilder());
        }

        JsonObject build() {
            String arguments = args.toString();
            if (id.isEmpty() || name.isEmpty() || JSON.fromJson(arguments, JsonObject.class) == null) {
                throw invalid();
            }
            var function = new JsonObject();
            function.addProperty("name", name.toString());
            function.addProperty("arguments", arguments);
            var result = new JsonObject();
            result.addProperty("type", "function");
            result.addProperty("id", id.toString());
            result.add("function", function);
            return result;
        }
    }

    private JsonObject finishChat() {
        if ("length".equals(stop)) {
            throw new ServiceError("Response length limit", "length");
        }
        if ("content_filter".equals(stop) || "refusal".equals(stop)) {
            throw new ServiceError("Response refused", stop);
        }
        if (!stop.equals(calls.isEmpty() ? "stop" : "tool_calls") || refused && !calls.isEmpty()) {
            throw invalid();
        }
        var result = new JsonObject();
        result.addProperty("role", "assistant");
        result.addProperty("content", text.toString());
        if (!reasoning.isEmpty()) {
            result.addProperty("reasoning_content", reasoning.toString());
        }

        if (!calls.isEmpty()) {
            var tools = new JsonArray();
            var ids = new HashSet<String>();
            for (var call : calls) {
                if (!ids.add(call.id.toString())) {
                    throw invalid();
                }

                tools.add(call.build());
            }
            result.add("tool_calls", tools);
        }
        return result;
    }

    private boolean message(JsonObject event, Runnable progress) {
        String type = ModelChoice.text(event, "type");
        if (!started && !"message_start".equals(type) && !"ping".equals(type)) {
            throw invalid();
        }
        switch (type) {
            case "message_start" -> {
                var initial = event.getAsJsonObject("message");
                if (started || initial == null || !"assistant".equals(piece(initial, "role"))
                        || initial.has("type") && !"message".equals(piece(initial, "type"))
                        || initial.has("content") && !initial.getAsJsonArray("content").isEmpty()
                        || !piece(initial, "stop_reason").isEmpty()) {
                    throw invalid();
                }
                started = true;
            }
            case "content_block_start" -> {
                if (block != null || !stop.isEmpty() || index(event) != blocks.size()) {
                    throw invalid();
                }
                block = event.getAsJsonObject("content_block");
                fragment.setLength(0);
                text.setLength(0);
                text.append(piece(block, "text"));
                reasoning.setLength(0);
                reasoning.append(piece(block, "thinking"));
            }
            case "content_block_delta" -> {
                if (block == null || index(event) != blocks.size()) {
                    throw invalid();
                }
                var delta = event.getAsJsonObject("delta");
                String blockType = piece(block, "type");
                String value = switch (ModelChoice.text(delta, "type")) {
                    case "text_delta" -> {
                        requireBlock(blockType, "text");
                        String content = piece(delta, "text");
                        text.append(content);
                        if (live != null) {
                            live.append(content);
                        }
                        yield content;
                    }
                    case "input_json_delta" -> {
                        requireBlock(blockType, "tool_use");
                        String arguments = piece(delta, "partial_json");
                        fragment.append(arguments);
                        yield arguments;
                    }
                    case "thinking_delta" -> {
                        requireBlock(blockType, "thinking");
                        String thought = piece(delta, "thinking");
                        reasoning.append(thought);
                        if (live != null) {
                            live.thinking(thought.length());
                        }
                        yield thought;
                    }
                    case "signature_delta" -> {
                        requireBlock(blockType, "thinking");
                        String signature = piece(delta, "signature");
                        block.addProperty("signature", signature);
                        yield signature;
                    }
                    default -> throw invalid();
                };
                if (value.isEmpty()) {
                    return false;
                }
            }
            case "content_block_stop" -> {
                if (block == null || index(event) != blocks.size()) {
                    throw invalid();
                }
                if (!fragment.isEmpty()) {
                    block.add("input", JSON.fromJson(fragment.toString(), JsonObject.class));
                }

                if (!text.isEmpty()) {
                    block.addProperty("text", text.toString());
                }
                if (!reasoning.isEmpty()) {
                    block.addProperty("thinking", reasoning.toString());
                }

                blocks.add(block);
                block = null;
            }
            case "message_delta" -> {
                if (block != null || !stop.isEmpty()) {
                    throw invalid();
                }
                stop = piece(event.getAsJsonObject("delta"), "stop_reason");
                if (stop.isEmpty()) {
                    return false;
                }
            }
            case "message_stop" -> {
                if (block != null || stop.isEmpty()) {
                    throw invalid();
                }
                return true;
            }
            case "ping" -> {
                return false;
            }
            default -> throw invalid();
        }
        progress.run();
        return false;
    }

    private static void requireBlock(String actual, String expected) {
        if (!expected.equals(actual)) {
            throw invalid();
        }
    }

    private static int index(JsonObject value) {
        var index = value.get("index");
        if (index == null || !index.isJsonPrimitive() || !index.getAsJsonPrimitive().isNumber()) {
            throw invalid();
        }
        return index.getAsBigDecimal().intValueExact();
    }

    private static String piece(JsonObject value, String name) {
        var field = value.get(name);
        if (field == null || field.isJsonNull()) {
            return "";
        }
        if (!field.isJsonPrimitive() || !field.getAsJsonPrimitive().isString()) {
            throw invalid();
        }
        return field.getAsString();
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Invalid or incomplete stream");
    }

    public record Frame(String type, String data) {
        public boolean matches(String expected) {
            return type.isEmpty() || "message".equals(type) || type.equals(expected);
        }
    }

    public static final class FramingFailure extends IllegalArgumentException {
        private FramingFailure(String message) {
            super(message);
        }
    }

    /** Counts consumed characters before assembling a line or an event, including ignored fields and heartbeats. */
    public static final class Frames {
        private final InputStreamReader reader;
        private final char[] chunk = new char[4096];
        private final StringBuilder line = new StringBuilder();
        private final StringBuilder data = new StringBuilder();
        private int budget = MAX_STREAM_CHARS;
        private int start;
        private int end;
        private boolean first = true;
        private boolean skipLf;

        public Frames(InputStream input) {
            reader = new InputStreamReader(input, StandardCharsets.UTF_8.newDecoder());
        }

        public Frame next() throws IOException {
            String type = "";
            data.setLength(0);
            while (readLine()) {
                if (line.isEmpty()) {
                    if (!data.isEmpty()) {
                        data.setLength(data.length() - 1);
                        return new Frame(type, data.toString());
                    }
                    type = "";
                    continue;
                }
                int colon = line.indexOf(":");
                int fieldEnd = colon < 0 ? line.length() : colon;
                int value = colon < 0 ? line.length() : colon + 1;
                if (value < line.length() && line.charAt(value) == ' ') {
                    value++;
                }
                if (field(line, fieldEnd, "event")) {
                    type = line.substring(value);
                } else if (field(line, fieldEnd, "data")) {
                    data.append(line, value, line.length()).append('\n');
                } else if (fieldEnd != 0) {
                    rejectDocument();
                }
            }
            return null;
        }

        private static boolean field(StringBuilder line, int end, String name) {
            if (end != name.length()) {
                return false;
            }
            for (int i = 0; i < end; i++) {
                if (line.charAt(i) != name.charAt(i)) {
                    return false;
                }
            }
            return true;
        }

        private void rejectDocument() {
            int i = 0;
            while (i < line.length() && Character.isWhitespace(line.charAt(i))) {
                i++;
            }
            if (i < line.length()) {
                switch (line.charAt(i)) {
                    case '<' -> throw new FramingFailure("Received HTML instead of an event stream");
                    case '{', '[' -> throw new FramingFailure("Received JSON instead of an event stream");
                    default -> {
                    }
                }
            }
        }

        private boolean readLine() throws IOException {
            line.setLength(0);
            while (true) {
                if (start == end) {
                    if (Thread.currentThread().isInterrupted()) {
                        throw new InterruptedIOException("Interrupted event stream");
                    }
                    start = 0;
                    try {
                        end = reader.read(chunk);
                    } catch (CharacterCodingException badEncoding) {
                        throw new FramingFailure("Invalid UTF-8 event stream");
                    }
                    if (end < 0) {
                        end = 0;
                        return !line.isEmpty();
                    }
                }
                if (first) {
                    first = false;
                    if (chunk[start] == '\uFEFF') {
                        start++;
                        consume(1);
                        continue;
                    }
                }
                if (skipLf) {
                    skipLf = false;
                    if (chunk[start] == '\n') {
                        start++;
                        consume(1);
                        continue;
                    }
                }
                int limit = start;
                while (limit < end && chunk[limit] != '\n' && chunk[limit] != '\r') {
                    limit++;
                }
                int chars = limit - start;
                boolean newline = limit < end;
                consume(chars + (newline ? 1 : 0));
                line.append(chunk, start, chars);
                start = limit;
                if (newline) {
                    skipLf = chunk[start++] == '\r';
                    return true;
                }
            }
        }

        private void consume(int chars) {
            budget -= chars;
            if (budget < 0) {
                throw new FramingFailure("Event stream is too large");
            }
        }
    }

    /** Times the first useful event, subsequent meaningful progress, and the entire exchange separately. */
    public static final class Deadline implements AutoCloseable {
        private final long start = System.nanoTime();
        private final long absolute;
        private final long idle;
        private final boolean stream;
        private long next;
        private boolean first = true;
        private boolean closed;

        public Deadline(Duration first, Duration idle, Duration absolute, Consumer<ServiceError> onExpired) {
            this(first.toNanos(), idle.toNanos(), absolute, true, onExpired);
        }

        Deadline(Duration absolute, Consumer<ServiceError> onExpired) {
            this(Long.MAX_VALUE, 0, absolute, false, onExpired);
        }

        private Deadline(long first, long idle, Duration absolute, boolean stream, Consumer<ServiceError> onExpired) {
            next = first;
            this.idle = idle;
            this.absolute = absolute.toNanos();
            this.stream = stream;
            Thread.ofVirtual().start(() -> watch(onExpired));
        }

        public synchronized void progress() {
            long elapsed = System.nanoTime() - start;
            check(elapsed);
            if (stream) {
                next = elapsed + idle;
                if (first) {
                    first = false;
                    notifyAll();
                }
            }
        }

        public synchronized void check() {
            check(System.nanoTime() - start);
        }

        private void check(long elapsed) {
            if (elapsed >= Math.min(next, absolute)) {
                throw timeout();
            }
        }

        private ServiceError timeout() {
            if (!stream) {
                return new ServiceError("Model request reached its time limit", "Model request reached its time limit");
            }
            String summary = absolute <= next
                    ? "Stream reached its absolute time limit"
                    : first ? ModelRequests.FIRST_EVENT_TIMEOUT : ModelRequests.STREAM_IDLE_TIMEOUT;
            return new ServiceError(summary, summary, Duration.ZERO, absolute > next);
        }

        private void watch(Consumer<ServiceError> onExpired) {
            ServiceError expiry;
            synchronized (this) {
                while (true) {
                    if (closed) {
                        return;
                    }
                    long remaining = Math.min(next, absolute) - (System.nanoTime() - start);
                    if (remaining <= 0) {
                        expiry = timeout();
                        break;
                    }
                    try {
                        TimeUnit.NANOSECONDS.timedWait(this, remaining);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
            }
            onExpired.accept(expiry);
        }

        @Override
        public synchronized void close() {
            closed = true;
            notifyAll();
        }
    }
}
