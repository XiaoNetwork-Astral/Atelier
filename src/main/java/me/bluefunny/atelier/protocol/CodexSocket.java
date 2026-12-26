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
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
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

    private final Consumer<JsonObject> notification;
    private final Runnable onDisconnect;
    private final Map<Long, CompletableFuture<JsonObject>> pending = new ConcurrentHashMap<>();
    private final AtomicLong nextId = new AtomicLong();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final StringBuilder incoming = new StringBuilder();
    private final Object sendLock = new Object();
    private CompletableFuture<Void> sendTail = CompletableFuture.completedFuture(null);
    private volatile WebSocket socket;
    public static final URI LOCAL = URI.create("stdio://localhost");
    private volatile Process child;
    private CodexSocket upstream;

    // One initialized pipe per game connection. Each view owns only its thread and callbacks.
    public static final class Service implements AutoCloseable {
        private final Set<CodexSocket> views = ConcurrentHashMap.newKeySet();
        private CompletableFuture<CodexSocket> ready;
        private CodexSocket transport;
        private volatile int epoch;

        @FunctionalInterface
        interface Launcher {
            CompletableFuture<CodexSocket> open(URI endpoint, Consumer<JsonObject> notification, Runnable lost);
        }

        private final Launcher launcher;

        public Service() {
            this(CodexSocket::connect);
        }

        Service(Launcher launcher) {
            this.launcher = launcher;
        }

        private void deliver(int token, JsonObject event) {
            if (token != epoch) {
                return;
            }
            for (var view : views) {
                if (!view.closed.get()) {
                    view.notification.accept(event.deepCopy());
                }
            }
        }

        private synchronized void lost(int expected) {
            if (expected != epoch) {
                return;
            }
            epoch++;
            ready = null;
            transport = null;
            var old = List.copyOf(views);
            views.clear();
            old.forEach(v -> v.disconnect(new IOException("App-server stopped")));
        }

        public synchronized CompletableFuture<CodexSocket> attach(URI endpoint, Consumer<JsonObject> notification,
                Runnable onDisconnect) {
            if (!LOCAL.equals(endpoint)) {
                return connect(endpoint, notification, onDisconnect);
            }

            int token = epoch;
            if (ready == null) {
                var launch = launcher.open(LOCAL, event -> deliver(token, event), () -> lost(token));
                ready = launch.thenCompose(pipe -> {
                    synchronized (this) {
                        if (token != epoch) {
                            pipe.close();
                            return CompletableFuture.failedFuture(new IOException("World changed"));
                        }

                        transport = pipe;
                    }
                    return CodexThreads.initialize(pipe).thenApply(ignored -> pipe);
                });
                var stage = ready;
                stage.whenComplete((pipe, error) -> {
                    if (error != null) {
                        closeIfCurrent(token);
                    }
                });

                return view(stage, token, notification, onDisconnect);
            }
            return view(ready, token, notification, onDisconnect);
        }

        private CompletableFuture<CodexSocket> view(CompletableFuture<CodexSocket> stage, int token,
                Consumer<JsonObject> notification, Runnable onDisconnect) {
            return stage.thenApply(pipe -> {
                synchronized (this) {
                    if (token != epoch || pipe.closed.get()) {
                        throw new IllegalStateException("App-server closed");
                    }

                    var view = new CodexSocket(notification, onDisconnect);
                    view.upstream = pipe;
                    views.add(view);
                    return view;
                }
            });
        }

        public synchronized void detach(CodexSocket view) {
            views.remove(view);
            view.close();
        }

        private synchronized void closeIfCurrent(int token) {
            if (token == epoch) {
                close();
            }
        }

        @Override
        public synchronized void close() {
            var pipe = transport;
            lost(epoch);
            if (pipe != null) {
                pipe.close();
            }
        }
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
                            if (!connection.incoming.isEmpty()) {
                                connection.parse();
                            }
                        } else if (c != '\r') {
                            connection.incoming.append(c);
                            if (connection.incoming.length() > 4 * 1024 * 1024) {
                                throw new IOException("App-server message too large");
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

    private void parse() throws IOException {
        JsonElement parsed = JsonParser.parseString(incoming.toString());
        incoming.setLength(0);
        if (!parsed.isJsonObject()) {
            throw new IOException("Invalid app-server message");
        }

        receive(parsed.getAsJsonObject());
    }

    private CodexSocket(Consumer<JsonObject> notification, Runnable onDisconnect) {
        this.notification = Objects.requireNonNull(notification, "notification");
        this.onDisconnect = Objects.requireNonNull(onDisconnect, "onDisconnect");
    }

    public static CompletableFuture<CodexSocket> connect(
            URI uri, Consumer<JsonObject> notification, Runnable onDisconnect) {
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
                result.completeExceptionally(new IllegalStateException("Connection closed during setup"));
            } else if (!result.complete(connection)) {
                connection.close();
            }
        });

        return result;
    }

    public CompletableFuture<JsonObject> request(String method, JsonObject params) {
        Objects.requireNonNull(method, "method");
        if (upstream != null) {
            if (closed.get()) {
                return CompletableFuture.failedFuture(new IOException("Session closed"));
            }

            if (method.equals("initialize")) {
                return CompletableFuture.completedFuture(new JsonObject());
            }
            return upstream.request(method, params);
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
        if (upstream != null) {
            if (!closed.get() && !method.equals("initialized")) {
                upstream.notify(method, params);
            }

            return;
        }
        Objects.requireNonNull(method, "method");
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
        sendTail.whenComplete((ignored, failure) -> {
            if (failure != null) {
                disconnect(failure);
            }
        });
    }

    @Override
    public void onOpen(WebSocket webSocket) {
        socket = webSocket;
        webSocket.request(1);
    }

    @Override
    public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
        try {
            incoming.append(data);
            if (incoming.length() > 4 * 1024 * 1024) {
                throw new IOException("WebSocket message too large");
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
            if (!closed.get()) {
                upstream.respond(id, result);
            }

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

    private void receive(JsonObject message) throws IOException {
        if (message.has("method")) {
            if (message.has("id") && !CodexRequests.supports(message.get("method").getAsString())) {
                JsonObject error = new JsonObject();
                error.addProperty("code", -32601);
                error.addProperty("message", "Method not found");
                JsonObject response = new JsonObject();
                response.add("id", message.get("id").deepCopy());
                response.add("error", error);

                synchronized (sendLock) {
                    if (!closed.get()) {
                        queueSend(response.toString());
                    }
                }
            } else {
                notification.accept(message.deepCopy());
            }

            return;
        }
        JsonElement id = message.get("id");
        if (id == null || !id.isJsonPrimitive() || !id.getAsJsonPrimitive().isNumber()) {
            return;
        }

        long number;
        try {
            number = Long.parseLong(id.getAsString());
        } catch (NumberFormatException ignored) {
            return;
        }

        CompletableFuture<JsonObject> result = pending.remove(number);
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
            result.complete(message.getAsJsonObject("result").deepCopy());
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
        disconnect(new IOException("Connection closed"));
    }
}
