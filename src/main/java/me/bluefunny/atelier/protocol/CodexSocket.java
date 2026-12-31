package me.bluefunny.atelier.protocol;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/** Local app-server transport. Only the stdio child belongs to this connection. */
public final class CodexSocket implements AutoCloseable, WebSocket.Listener {
    public static final class RpcException extends RuntimeException {
        private final int code;

        RpcException(int code, String message) {
            super(message);
            this.code = code;
        }

        public int code() {
            return code;
        }
    }

    private static final int MESSAGE_LIMIT = 4 * 1024 * 1024;

    public static final class OversizedResponse extends IOException {
        OversizedResponse() {
            super("App-server response too large");
        }
    }

    @FunctionalInterface
    interface Incoming {
        void event(JsonObject event, int size);

        default void oversized(String method, String thread) throws IOException {
            throw new IOException("App-server notification too large");
        }
    }

    private final Incoming notification;
    private final Runnable onDisconnect;
    private final Map<Long, CompletableFuture<JsonObject>> pending = new ConcurrentHashMap<>();
    private final AtomicLong nextId = new AtomicLong();
    private final AtomicBoolean closed = new AtomicBoolean();
    private StringBuilder incoming = new StringBuilder();
    private Oversized oversized;
    private final Object sendLock = new Object();
    private CompletableFuture<Void> sendTail = CompletableFuture.completedFuture(null);
    private volatile WebSocket socket;
    public static final URI LOCAL = URI.create("stdio://localhost");
    private volatile Process child;
    private CodexSocket upstream;
    private Routes routes;
    private String thread;
    private boolean active;
    private Opening opening;
    private EventBuffer early;
    private long openedAfter;
    private final Map<String, Prompt> prompts = new HashMap<>();

    // One initialized pipe per game connection. Each view owns only its thread and callbacks.
    public static final class Service implements AutoCloseable {
        private CompletableFuture<CodexSocket> ready;
        private CodexSocket transport;
        private Routes current;

        @FunctionalInterface
        interface Launcher {
            CompletableFuture<CodexSocket> open(URI endpoint, Incoming notification, Runnable lost);
        }

        private final Launcher launcher;

        public Service() {
            this(CodexSocket::connect);
        }

        Service(Launcher launcher) {
            this.launcher = launcher;
        }

        private void retire(Routes expected) {
            CodexSocket pipe = null;
            synchronized (this) {
                if (current == expected) {
                    current = null;
                    ready = null;
                    pipe = transport;
                    transport = null;
                }
            }
            expected.lost();
            if (pipe != null) {
                pipe.close();
            }
        }

        public synchronized CompletableFuture<CodexSocket> attach(URI endpoint, Consumer<JsonObject> notification,
                Runnable onDisconnect) {
            if (!LOCAL.equals(endpoint)) {
                var routes = new Routes(false);
                return connect(endpoint, routes, routes::lost)
                        .thenApply(pipe -> routes.view(pipe, notification, onDisconnect));
            }

            if (ready == null) {
                var routes = new Routes(true);
                current = routes;
                var stage = new CompletableFuture<CodexSocket>();
                ready = stage;
                launcher.open(LOCAL, routes, () -> retire(routes)).thenCompose(pipe -> {
                    boolean accepted;
                    synchronized (this) {
                        accepted = current == routes;
                        if (accepted) {
                            transport = pipe;
                        }
                    }
                    if (!accepted) {
                        pipe.close();
                        return CompletableFuture.failedFuture(new IOException("World changed"));
                    }
                    return CodexThreads.initialize(pipe).thenApply(ignored -> pipe);
                }).whenComplete((pipe, failure) -> {
                    if (failure != null) {
                        retire(routes);
                        stage.completeExceptionally(failure);
                    } else {
                        stage.complete(pipe);
                    }
                });
                return stage.thenApply(pipe -> routes.view(pipe, notification, onDisconnect));
            }
            var routes = current;
            return ready.thenApply(pipe -> routes.view(pipe, notification, onDisconnect));
        }

        public void detach(CodexSocket view) {
            view.close();
        }

        @Override
        public void close() {
            Routes routes;
            synchronized (this) {
                routes = current;
            }
            if (routes != null) {
                retire(routes);
            }
        }
    }

    private record Opening(long after, boolean unbound) {
    }

    private record Routed(JsonObject event, long sequence) {
    }

    private record Prompt(String thread, JsonElement id) {
    }

    private static final class EventBuffer {
        final List<Routed> events = new ArrayList<>();
        final long priorGap;
        int chars;
        long lost;

        EventBuffer(long priorGap) {
            this.priorGap = priorGap;
        }

        boolean add(JsonObject event, long sequence, int size) {
            if (events.size() >= 256 || size > MESSAGE_LIMIT / 4 - chars) {
                lost = sequence;
                return false;
            }
            events.add(new Routed(event, sequence));
            chars += size;
            return true;
        }
    }

    private static final class Routes implements Incoming {
        private final boolean shared;
        private final Set<CodexSocket> views = new HashSet<>();
        private final Map<String, CodexSocket> owners = new HashMap<>();
        private final Map<String, EventBuffer> candidates = new HashMap<>();
        private final Map<String, Long> ended = new LinkedHashMap<>();
        private long sequence;
        private long unknownGap;
        private long expiredEnds;
        private int unbound;
        private boolean closed;
        private CodexSocket pipe;

        Routes(boolean shared) {
            this.shared = shared;
        }

        synchronized CodexSocket view(CodexSocket pipe, Consumer<JsonObject> notification, Runnable onDisconnect) {
            if (closed || pipe.closed.get()) {
                throw new CompletionException(new IOException("App-server closed"));
            }
            this.pipe = pipe;
            var view = new CodexSocket((event, size) -> notification.accept(event), onDisconnect);
            view.upstream = pipe;
            view.routes = this;
            views.add(view);
            return view;
        }

        void lost() {
            List<CodexSocket> old;
            synchronized (this) {
                if (closed) {
                    return;
                }
                closed = true;
                pipe = null;
                old = List.copyOf(views);
                views.clear();
                owners.clear();
                candidates.clear();
                ended.clear();
                for (var view : old) {
                    view.opening = null;
                    view.early = null;
                    view.prompts.clear();
                }
            }
            old.forEach(view -> view.disconnect(new IOException("App-server stopped")));
        }

        private boolean contains(CodexSocket view) {
            return !closed && views.contains(view) && !view.upstream.closed.get();
        }

        Opening begin(CodexSocket view, String knownThread) {
            if (view.thread != null || view.opening != null
                    || knownThread != null && owners.containsKey(knownThread)) {
                throw new IllegalStateException("Thread cannot be opened on this view");
            }
            var attempt = new Opening(sequence, knownThread == null);
            view.opening = attempt;
            if (attempt.unbound()) {
                unbound++;
            } else {
                owners.put(knownThread, view);
                view.thread = knownThread;
                view.early = new EventBuffer(0);
            }
            return attempt;
        }

        synchronized JsonObject opened(CodexSocket view, Opening attempt, JsonObject result) {
            if (!contains(view) || view.opening != attempt) {
                throw new CompletionException(new IOException("App-server view closed during setup"));
            }
            String id = text(object(result, "thread"), "id");
            if (id == null || id.isBlank() || (attempt.unbound() ? owners.containsKey(id) : !id.equals(view.thread))) {
                failed(view, attempt);
                throw new IllegalStateException("App-server returned the wrong thread");
            }
            if (attempt.unbound()) {
                var found = candidates.remove(id);
                owners.put(id, view);
                view.thread = id;
                view.early = found == null ? new EventBuffer(unknownGap) : found;
            }
            view.openedAfter = attempt.after();
            finishOpening(view);
            return result;
        }

        synchronized void failed(CodexSocket view, Opening attempt) {
            if (view.opening != attempt) {
                return;
            }
            if (view.thread != null) {
                owners.remove(view.thread, view);
                discard(view.upstream, view.early);
                view.thread = null;
                view.early = null;
            }
            finishOpening(view);
        }

        private void finishOpening(CodexSocket view) {
            if (view.opening != null && view.opening.unbound() && --unbound == 0) {
                candidates.values().forEach(buffer -> discard(view.upstream, buffer));
                candidates.clear();
                unknownGap = 0;
            }
            view.opening = null;
        }

        synchronized void activate(CodexSocket view, String thread, Consumer<JsonObject> replay) throws IOException {
            if (!contains(view) || view.active || view.opening != null || !thread.equals(view.thread)) {
                throw new IOException("App-server thread not ready");
            }
            var buffer = view.early;
            if (Math.max(buffer.priorGap, buffer.lost) > view.openedAfter) {
                detach(view);
                throw new IOException("App-server notifications missing; reread thread");
            }
            view.early = null;
            view.active = true;
            for (var routed : buffer.events) {
                if (!contains(view)) {
                    throw new IOException("App-server view closed during startup");
                }
                if (routed.sequence() > view.openedAfter) {
                    emit(view, thread, routed.event(), replay);
                }
            }
        }

        synchronized void detach(CodexSocket view) {
            if (!views.remove(view)) {
                return;
            }
            owners.values().removeIf(owner -> owner == view);
            discard(view.upstream, view.early);
            view.early = null;
            finishOpening(view);
            view.prompts.values().forEach(prompt -> view.upstream.reject(prompt.id(), -32000, "Thread not available"));
            view.prompts.clear();
            view.disconnect(new IOException("App-server view closed"));
            if (!shared) {
                view.upstream.close();
            }
        }

        @Override
        public synchronized void event(JsonObject event, int size) {
            if (closed) {
                return;
            }
            var method = text(event, "method");
            var params = object(event, "params");
            var id = text(params, "threadId");
            if (id == null && "thread/started".equals(method)) {
                id = text(object(params, "thread"), "id");
            }
            if (id == null) {
                if (account(method) && !event.has("id")) {
                    for (var view : List.copyOf(views)) {
                        if (view.active && contains(view)) {
                            view.notification.event(event.deepCopy(), size);
                        }
                    }
                } else {
                    reject(event);
                }
                return;
            }
            boolean request = event.has("id");
            if (request ? !event.get("id").isJsonPrimitive() : !threadEvent(method)) {
                return;
            }
            long at = ++sequence;
            if (terminal(method)) {
                rememberEnd(id, at);
            }
            var view = owners.get(id);
            if (view != null && contains(view)) {
                if (id.equals(view.thread) && threadEnded(method)) {
                    detach(view);
                } else if (view.active) {
                    if (id.equals(view.thread) || userInput(method) || nativeLifecycle(method)) {
                        emit(view, id, event, item -> view.notification.event(item, size));
                    } else {
                        reject(event);
                    }
                } else if (!view.early.add(event, at, size)) {
                    reject(event);
                    detach(view);
                }
            } else if (unbound > 0) {
                var buffer = candidate(id);
                if (buffer == null) {
                    unknownGap = at;
                    reject(event);
                } else if (threadEnded(method)) {
                    buffer.lost = at;
                } else if (!buffer.add(event, at, size)) {
                    reject(event);
                }
            } else {
                reject(event);
            }
        }

        @Override
        public synchronized void oversized(String method, String thread) {
            if (closed || thread == null || !threadEvent(method)) {
                return;
            }
            long at = ++sequence;
            if (terminal(method)) {
                rememberEnd(thread, at);
            }
            var view = owners.get(thread);
            if (view != null) {
                if (thread.equals(view.thread) || nativeLifecycle(method)) {
                    detach(view);
                }
            } else if (unbound > 0) {
                var buffer = candidate(thread);
                if (buffer == null) {
                    unknownGap = at;
                } else {
                    buffer.lost = at;
                }
            }
        }

        private EventBuffer candidate(String thread) {
            var buffer = candidates.get(thread);
            if (buffer == null && candidates.size() < 16) {
                buffer = new EventBuffer(unknownGap);
                candidates.put(thread, buffer);
            }
            return buffer;
        }

        private void rememberEnd(String thread, long at) {
            ended.remove(thread);
            ended.put(thread, at);
            if (ended.size() > 256) {
                var iterator = ended.values().iterator();
                expiredEnds = iterator.next();
                iterator.remove();
            }
        }

        private static void emit(CodexSocket view, String thread, JsonObject event, Consumer<JsonObject> sink) {
            var id = event.get("id");
            if (id != null && id.isJsonPrimitive()) {
                if (view.prompts.containsKey(id.toString())) {
                    return;
                }
                if (view.prompts.size() >= 64) {
                    view.upstream.reject(id, -32000, "Thread not available");
                    return;
                }
                view.prompts.put(id.toString(), new Prompt(thread, id));
            } else if ("serverRequest/resolved".equals(text(event, "method"))) {
                var resolved = object(event, "params").get("requestId");
                var prompt = view.prompts.get(String.valueOf(resolved));
                if (prompt != null && thread.equals(prompt.thread())) {
                    view.prompts.remove(String.valueOf(resolved));
                }
            }
            sink.accept(event);
        }

        private void reject(JsonObject event) {
            var id = event.get("id");
            if (id != null && pipe != null) {
                pipe.reject(id, -32000, "Thread not available");
            }
        }

        private static void discard(CodexSocket pipe, EventBuffer buffer) {
            if (buffer == null) {
                return;
            }
            var pending = new HashMap<String, JsonElement>();
            for (var routed : buffer.events) {
                var event = routed.event();
                var id = event.get("id");
                if (id != null) {
                    pending.put(id.toString(), id);
                } else if ("serverRequest/resolved".equals(text(event, "method"))) {
                    pending.remove(String.valueOf(object(event, "params").get("requestId")));
                }
            }
            pending.values().forEach(id -> pipe.reject(id, -32000, "Thread not available"));
        }

        synchronized void respond(CodexSocket view, JsonElement id, JsonObject result) {
            if (contains(view) && view.prompts.remove(id.toString()) != null) {
                view.upstream.respond(id, result);
            }
        }

        synchronized long checkpoint(CodexSocket view) {
            if (!contains(view) || !view.active) {
                throw new IllegalStateException("App-server thread not ready");
            }
            return sequence;
        }

        synchronized void addNative(CodexSocket view, String thread, List<String> ancestors, long checkpoint) {
            if (!contains(view) || !view.active || thread.isBlank() || thread.equals(view.thread)
                    || owners.containsKey(thread) && owners.get(thread) != view
                    || checkpoint < expiredEnds || ended.getOrDefault(thread, 0L) > checkpoint
                    || ancestors.stream().anyMatch(id -> ended.getOrDefault(id, 0L) > checkpoint)) {
                throw new IllegalStateException("Native thread cannot be routed");
            }
            owners.put(thread, view);
        }

        synchronized void removeNative(CodexSocket view, String thread) {
            if (!thread.equals(view.thread) && owners.remove(thread, view)) {
                view.prompts.values().removeIf(prompt -> {
                    if (!thread.equals(prompt.thread())) {
                        return false;
                    }
                    view.upstream.reject(prompt.id(), -32000, "Thread not available");
                    return true;
                });
            }
        }
    }

    private static boolean account(String method) {
        return "account/updated".equals(method) || "account/login/completed".equals(method)
                || "account/rateLimits/updated".equals(method);
    }

    private static boolean terminal(String method) {
        return "turn/completed".equals(method) || threadEnded(method);
    }

    private static boolean threadEnded(String method) {
        return "thread/closed".equals(method) || "thread/archived".equals(method);
    }

    private static boolean nativeLifecycle(String method) {
        return terminal(method) || "turn/started".equals(method) || "serverRequest/resolved".equals(method);
    }

    private static boolean userInput(String method) {
        return "item/tool/requestUserInput".equals(method) || "tool/requestUserInput".equals(method);
    }

    private static boolean threadEvent(String method) {
        return terminal(method) || "thread/started".equals(method) || "thread/settings/updated".equals(method)
                || "turn/started".equals(method) || "item/started".equals(method) || "item/completed".equals(method)
                || "serverRequest/resolved".equals(method) || method != null && CodexRequests.supports(method);
    }

    private static JsonObject object(JsonObject parent, String key) {
        var value = parent == null ? null : parent.get(key);
        return value != null && value.isJsonObject() ? value.getAsJsonObject() : null;
    }

    private static String text(JsonObject parent, String key) {
        var value = parent == null ? null : parent.get(key);
        return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()
                ? value.getAsString()
                : null;
    }

    public void activate(String thread, Consumer<JsonObject> replay) throws IOException {
        routes.activate(this, thread, replay);
    }

    public long eventCheckpoint() {
        return routes.checkpoint(this);
    }

    public void routeNativeThread(String thread, List<String> ancestors, long checkpoint) {
        routes.addNative(this, thread, ancestors, checkpoint);
    }

    public void unrouteNativeThread(String thread) {
        routes.removeNative(this, thread);
    }

    private static Path executable() throws IOException {
        boolean windows = File.separatorChar == '\\';
        String arch = System.getProperty("os.arch").equals("aarch64") ? "arm64" : "x64";
        String triple = arch.equals("arm64") ? "aarch64" : "x86_64";
        for (String dir : Objects.toString(System.getenv("PATH"), "").split(File.pathSeparator)) {
            try {
                var base = Path.of(dir.replace("\"", ""));
                if (!base.isAbsolute()) {
                    continue;
                }

                var exe = base.resolve(windows ? "codex.exe" : "codex");
                if (Files.isRegularFile(exe) && Files.isExecutable(exe)) {
                    return exe;
                }
                if (windows) {
                    var vendor = base.resolve("node_modules/@openai/codex/node_modules/@openai/codex-win32-" + arch
                            + "/vendor/" + triple + "-pc-windows-msvc");

                    for (var relative : List.of("bin/codex.exe", "codex/codex.exe")) {
                        exe = vendor.resolve(relative);
                        if (Files.isRegularFile(exe)) {
                            return exe;
                        }
                    }
                }
            } catch (InvalidPathException ignored) {
            }
        }

        throw new IOException("Codex CLI missing from PATH");
    }

    static CodexSocket launch(ProcessBuilder builder, Consumer<JsonObject> notification, Runnable onDisconnect)
            throws IOException {
        return launch(builder, (event, size) -> notification.accept(event), onDisconnect);
    }

    static CodexSocket launch(ProcessBuilder builder, Incoming notification, Runnable onDisconnect) throws IOException {
        var connection = new CodexSocket(notification, onDisconnect);
        var process = builder.redirectError(ProcessBuilder.Redirect.DISCARD).start();
        connection.child = process;
        Thread.ofVirtual().name("Atelier Codex input").start(() -> {
            try (var in = process.inputReader(StandardCharsets.UTF_8)) {
                char[] buffer = new char[8192];

                for (int n; (n = in.read(buffer)) >= 0;) {
                    for (int i = 0; i < n; i++) {
                        char c = buffer[i];
                        if (c == '\n') {
                            if (connection.oversized != null || !connection.incoming.isEmpty()) {
                                connection.parse();
                            }
                        } else if (c != '\r') {
                            if (connection.oversized == null && connection.incoming.length() < MESSAGE_LIMIT) {
                                connection.incoming.append(c);
                            } else {
                                connection.skipPayload().read(c);
                            }
                        }
                    }
                }

                throw new IOException("App-server stopped");
            } catch (Exception failure) {
                connection.disconnect(failure);
            }
        });
        return connection;
    }

    private Oversized skipPayload() {
        if (oversized == null) {
            oversized = new Oversized();
            oversized.read(incoming);
            incoming = new StringBuilder();
        }
        return oversized;
    }

    private void parse() throws IOException {
        if (closed.get()) {
            incoming.setLength(0);
            oversized = null;
            return;
        }
        if (oversized != null) {
            var envelope = oversized;
            oversized = null;
            if (envelope.method != null) {
                if (envelope.id != null) {
                    reject(envelope.id, -32000, "App-server request too large");
                }
                String thread = envelope.thread;
                if (thread == null && "thread/started".equals(envelope.method)) {
                    thread = envelope.started;
                }
                notification.oversized(envelope.method, thread);
            } else if (envelope.id != null) {
                var result = takeResponse(envelope.id);
                if (result != null) {
                    result.completeExceptionally(new OversizedResponse());
                }
            } else {
                throw new IOException("App-server message too large");
            }
            return;
        }

        int size = incoming.length();
        JsonElement parsed = JsonParser.parseString(incoming.toString());
        if (incoming.capacity() > 64 * 1024) {
            incoming = new StringBuilder();
        } else {
            incoming.setLength(0);
        }
        if (!parsed.isJsonObject()) {
            throw new IOException("Invalid app-server message");
        }

        receive(parsed.getAsJsonObject(), size);
    }

    // An over-limit message is discarded, retaining only its routing envelope, regardless of member order.
    private static final class Oversized {
        private final StringBuilder token = new StringBuilder();
        private int depth;
        private int params;
        private int nestedThread;
        private boolean key;
        private boolean quoted;
        private boolean escaped;
        private boolean capture;
        private boolean number;
        private String field;
        private JsonElement id;
        private String method;
        private String thread;
        private String started;

        void read(CharSequence chars) {
            for (int i = 0; i < chars.length(); i++) {
                read(chars.charAt(i));
            }
        }

        void read(char c) {
            if (quoted) {
                append(c);
                if (!escaped && c == '"') {
                    quoted = false;
                    save();
                } else {
                    escaped = !escaped && c == '\\';
                }
                return;
            }
            if (number) {
                if (c != ',' && c != '}' && c != ']' && !Character.isWhitespace(c)) {
                    append(c);
                    return;
                }
                number = false;
                save();
            }

            switch (c) {
                case '"' -> {
                    quoted = true;
                    capture = scope() && (key || target());
                    token.setLength(0);
                    append(c);
                }
                case '{', '[' -> {
                    boolean paramsObject = c == '{' && depth == 1 && "params".equals(field);
                    boolean threadObject = c == '{' && params != 0 && depth == params && "thread".equals(field);
                    depth++;
                    if (paramsObject) {
                        params = depth;
                    } else if (threadObject) {
                        nestedThread = depth;
                    }
                    key = scope() && c == '{';
                    field = null;
                }
                case '}', ']' -> {
                    if (depth == nestedThread) {
                        nestedThread = 0;
                    }
                    if (depth == params) {
                        params = 0;
                    }
                    depth--;
                    key = false;
                    field = null;
                }
                case ',' -> {
                    key = scope();
                    field = null;
                }
                case ':' -> key = false;
                default -> {
                    if (depth == 1 && "id".equals(field) && !Character.isWhitespace(c)) {
                        number = true;
                        capture = true;
                        token.setLength(0);
                        append(c);
                    }
                }
            }
        }

        private boolean scope() {
            return depth > 0 && (depth == 1 || depth == params || depth == nestedThread);
        }

        private boolean target() {
            if (depth == 1) {
                return "id".equals(field) || "method".equals(field);
            }
            return depth == params ? "threadId".equals(field) : "id".equals(field);
        }

        private void append(char c) {
            if (capture && token.length() <= 1024) {
                token.append(c);
            }
        }

        private void save() {
            if (!capture || token.length() > 1024) {
                return;
            }
            JsonElement value = JsonParser.parseString(token.toString());
            if (!value.isJsonPrimitive()) {
                return;
            }
            var primitive = value.getAsJsonPrimitive();
            if (key) {
                field = primitive.getAsString();
            } else if (depth == 1 && "id".equals(field)) {
                id = primitive;
            } else if (primitive.isString()) {
                if (depth == 1) {
                    method = primitive.getAsString();
                } else if (depth == params) {
                    thread = primitive.getAsString();
                } else {
                    started = primitive.getAsString();
                }
            }
        }
    }

    private CodexSocket(Incoming notification, Runnable onDisconnect) {
        this.notification = Objects.requireNonNull(notification, "notification");
        this.onDisconnect = Objects.requireNonNull(onDisconnect, "onDisconnect");
    }

    public static CompletableFuture<CodexSocket> connect(
            URI uri, Consumer<JsonObject> notification, Runnable onDisconnect) {
        Objects.requireNonNull(notification, "notification");
        return connect(uri, (event, size) -> notification.accept(event), onDisconnect);
    }

    private static CompletableFuture<CodexSocket> connect(URI uri, Incoming notification, Runnable onDisconnect) {
        Objects.requireNonNull(uri, "uri");
        if (LOCAL.equals(uri)) {
            var result = new CompletableFuture<CodexSocket>();
            Thread.ofVirtual().name("Atelier Codex launch").start(() -> {
                try {
                    var connection = launch(
                            new ProcessBuilder(executable().toString(), "app-server", "--listen", "stdio://"),
                            notification, onDisconnect);
                    if (!result.complete(connection)) {
                        connection.close();
                    }
                } catch (Exception failure) {
                    result.completeExceptionally(failure);
                }
            });

            return CodexThreads.stage(result, "launch");
        }
        String host = uri.getHost();
        String path = uri.getRawPath();
        if (!"ws".equals(uri.getScheme()) || !("127.0.0.1".equals(host) || "[::1]".equals(host)
                || "::1".equals(host)) || uri.getPort() < 1 || uri.getPort() > 65535
                || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null
                || !(path == null || path.isEmpty() || "/".equals(path))) {
            return CompletableFuture
                    .failedFuture(new IllegalArgumentException("A local loopback WebSocket URL is required"));
        }

        CodexSocket connection = new CodexSocket(notification, onDisconnect);
        ProxySelector direct = new ProxySelector() {
            @Override
            public List<Proxy> select(URI ignored) {
                return List.of(Proxy.NO_PROXY);
            }

            @Override
            public void connectFailed(URI ignored, SocketAddress address, IOException error) {
            }
        };
        HttpClient client = HttpClient.newBuilder().proxy(direct).followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofSeconds(5)).build();
        CompletableFuture<CodexSocket> result = new CompletableFuture<>();
        client.newWebSocketBuilder().buildAsync(uri, connection).whenComplete((ws, failure) -> {
            if (failure != null) {
                result.completeExceptionally(failure);
            } else if (connection.closed.get()) {
                ws.abort();
                result.completeExceptionally(new IOException("Connection closed during setup"));
            } else if (!result.complete(connection)) {
                connection.close();
            }
        });

        return result;
    }

    public CompletableFuture<JsonObject> request(String method, JsonObject params) {
        Objects.requireNonNull(method, "method");
        if (upstream != null) {
            synchronized (routes) {
                if (!routes.contains(this)) {
                    return CompletableFuture.failedFuture(new IOException("Session closed"));
                }

                if (routes.shared && method.equals("initialize")) {
                    return CompletableFuture.completedFuture(new JsonObject());
                }
                if (!method.equals("thread/start") && !method.equals("thread/resume")
                        && !method.equals("thread/fork")) {
                    return upstream.request(method, params);
                }
                Opening attempt;
                try {
                    attempt = routes.begin(this, method.equals("thread/resume") ? text(params, "threadId") : null);
                } catch (IllegalStateException failure) {
                    return CompletableFuture.failedFuture(failure);
                }
                return upstream.request(method, params).thenApply(result -> routes.opened(this, attempt, result))
                        .whenComplete((result, failure) -> {
                            if (failure != null) {
                                routes.failed(this, attempt);
                            }
                        });
            }
        }

        long id = nextId.incrementAndGet();
        CompletableFuture<JsonObject> result = new CompletableFuture<>();
        JsonObject message = message(method, params);
        message.addProperty("id", id);
        synchronized (sendLock) {
            if (closed.get()) {
                return CompletableFuture.failedFuture(new IOException("Connection closed"));
            }

            pending.put(id, result);
            queueSend(message.toString());
        }
        result.whenComplete((value, failure) -> pending.remove(id, result));
        return result.orTimeout(60, TimeUnit.SECONDS);
    }

    public void notify(String method, JsonObject params) {
        Objects.requireNonNull(method, "method");
        if (upstream != null) {
            synchronized (routes) {
                if (routes.contains(this) && (!routes.shared || !method.equals("initialized"))) {
                    upstream.notify(method, params);
                }
            }
            return;
        }
        synchronized (sendLock) {
            if (closed.get()) {
                throw new IllegalStateException("Connection closed");
            }

            queueSend(message(method, params).toString());
        }
    }

    private static JsonObject message(String method, JsonObject params) {
        JsonObject message = new JsonObject();
        message.addProperty("method", method);
        message.add("params", params == null ? new JsonObject() : params.deepCopy());
        return message;
    }

    // Caller holds sendLock; WebSocket permits only one outstanding text send.
    private void queueSend(String text) {
        sendTail = sendTail.thenCompose(ignored -> {
            if (closed.get()) {
                return CompletableFuture.failedFuture(new IOException("Connection closed"));
            }

            if (child != null) {
                return CompletableFuture.runAsync(() -> {
                    try {
                        var out = child.getOutputStream();
                        out.write((text + "\n").getBytes(StandardCharsets.UTF_8));
                        out.flush();
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                }, Thread::startVirtualThread);
            }

            return socket.sendText(text, true).thenApply(ws -> null);
        });
        sendTail.exceptionallyAsync(failure -> {
            disconnect(failure);
            return null;
        }, Thread::startVirtualThread);
    }

    @Override
    public void onOpen(WebSocket webSocket) {
        socket = webSocket;
        webSocket.request(1);
    }

    @Override
    public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
        try {
            if (oversized == null && data.length() <= MESSAGE_LIMIT - incoming.length()) {
                incoming.append(data);
            } else {
                skipPayload().read(data);
            }
            if (last) {
                parse();
            }

            webSocket.request(1);
        } catch (Exception failure) {
            disconnect(failure);
        }
        return null;
    }

    public void respond(JsonElement id, JsonObject result) {
        if (upstream != null) {
            routes.respond(this, id, result);
            return;
        }
        var response = new JsonObject();
        response.add("id", id);
        response.add("result", result);
        synchronized (sendLock) {
            if (!closed.get()) {
                queueSend(response.toString());
            }
        }
    }

    private void reject(JsonElement id, int code, String reason) {
        if (!id.isJsonPrimitive()) {
            return;
        }
        JsonObject error = new JsonObject();
        error.addProperty("code", code);
        error.addProperty("message", reason);
        JsonObject response = new JsonObject();
        response.add("id", id);
        response.add("error", error);
        synchronized (sendLock) {
            if (!closed.get()) {
                queueSend(response.toString());
            }
        }
    }

    private CompletableFuture<JsonObject> takeResponse(JsonElement id) {
        if (id == null || !id.isJsonPrimitive() || !id.getAsJsonPrimitive().isNumber()) {
            return null;
        }
        try {
            return pending.remove(Long.parseLong(id.getAsString()));
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private void receive(JsonObject message, int size) {
        String method = text(message, "method");
        if (method != null) {
            if (message.has("id") && !CodexRequests.supports(method)) {
                reject(message.get("id"), -32601, "Method not found");
            } else {
                notification.event(message, size);
            }
            return;
        }

        CompletableFuture<JsonObject> result = takeResponse(message.get("id"));
        if (result == null) {
            return;
        }
        if (message.has("error") && message.get("error").isJsonObject()) {
            JsonObject error = message.getAsJsonObject("error");
            try {
                result.completeExceptionally(new RpcException(error.get("code").getAsInt(),
                        error.get("message").getAsString()));
            } catch (RuntimeException invalid) {
                result.completeExceptionally(new IOException("Invalid app-server error", invalid));
            }
        } else if (message.has("result") && message.get("result").isJsonObject()) {
            result.complete(message.getAsJsonObject("result"));
        } else {
            result.completeExceptionally(new IOException("Invalid app-server response"));
        }
    }

    @Override
    public CompletionStage<?> onBinary(WebSocket webSocket, ByteBuffer data, boolean last) {
        disconnect(new IOException("Unexpected binary WebSocket message"));
        return null;
    }

    @Override
    public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
        disconnect(new IOException("App-server connection closed"));
        return null;
    }

    @Override
    public void onError(WebSocket webSocket, Throwable error) {
        disconnect(error);
    }

    private void disconnect(Throwable failure) {
        synchronized (sendLock) {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
        }

        var process = child;
        if (process != null && process.isAlive()) {
            Thread.startVirtualThread(() -> {
                var owned = process.descendants().toList();
                try {
                    process.getOutputStream().close();
                } catch (IOException ignored) {
                }

                try {
                    process.waitFor(1500, TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }

                if (process.isAlive()) {
                    process.destroyForcibly();
                }
                for (var p : owned) {
                    if (p.isAlive()) {
                        p.destroyForcibly();
                    }
                }
            });
        }

        WebSocket current = socket;
        if (current != null) {
            current.abort();
        }
        pending.forEach((id, future) -> future.completeExceptionally(failure));
        pending.clear();
        try {
            onDisconnect.run();
        } catch (RuntimeException ignored) {
        }
    }

    @Override
    public void close() {
        if (routes != null) {
            routes.detach(this);
        } else {
            disconnect(new IOException("Connection closed"));
        }
    }
}
