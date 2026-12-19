package me.bluefunny.atelier.protocol;

import java.io.IOException;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/** Local-only transport for the experimental Codex app-server WebSocket protocol. */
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

    private CodexSocket(Consumer<JsonObject> notification, Runnable onDisconnect) {
        this.notification = Objects.requireNonNull(notification, "notification");
        this.onDisconnect = Objects.requireNonNull(onDisconnect, "onDisconnect");
    }

    public static CompletableFuture<CodexSocket> connect(
            URI uri, Consumer<JsonObject> notification, Runnable onDisconnect) {
        Objects.requireNonNull(uri, "uri");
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
        long id = nextId.incrementAndGet();
        CompletableFuture<JsonObject> result = new CompletableFuture<>();
        JsonObject message = message(method, params);
        message.addProperty("id", id);
        synchronized (sendLock) {
            if (closed.get())
                return CompletableFuture.failedFuture(new IOException("Connection closed"));
            pending.put(id, result);
            queueSend(message.toString());
        }
        result.whenComplete((value, failure) -> pending.remove(id, result));
        return result.orTimeout(60, java.util.concurrent.TimeUnit.SECONDS);
    }

    public void notify(String method, JsonObject params) {
        Objects.requireNonNull(method, "method");
        synchronized (sendLock) {
            if (closed.get())
                throw new IllegalStateException("Connection closed");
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
            if (closed.get())
                return CompletableFuture.failedFuture(new IOException("Connection closed"));
            return socket.sendText(text, true).thenApply(ws -> null);
        });
        sendTail.whenComplete((ignored, failure) -> {
            if (failure != null)
                disconnect(failure);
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
            if (incoming.length() > 4 * 1024 * 1024)
                throw new IOException("WebSocket message too large");
            if (last) {
                JsonElement parsed = JsonParser.parseString(incoming.toString());
                incoming.setLength(0);
                if (!parsed.isJsonObject())
                    throw new IOException("Invalid app-server message");
                receive(parsed.getAsJsonObject());
            }
            webSocket.request(1);
        } catch (Exception failure) {
            disconnect(failure);
        }
        return null;
    }

    public void respond(JsonElement id, JsonObject result) {
        var response = new JsonObject();
        response.add("id", id);
        response.add("result", result);
        synchronized (sendLock) {
            if (!closed.get())
                queueSend(response.toString());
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
                    if (!closed.get())
                        queueSend(response.toString());
                }
            } else {
                notification.accept(message.deepCopy());
            }
            return;
        }
        JsonElement id = message.get("id");
        if (id == null || !id.isJsonPrimitive() || !id.getAsJsonPrimitive().isNumber())
            return;
        long number;
        try {
            number = Long.parseLong(id.getAsString());
        } catch (NumberFormatException ignored) {
            return;
        }
        CompletableFuture<JsonObject> result = pending.remove(number);
        if (result == null)
            return;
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
            if (!closed.compareAndSet(false, true))
                return;
        }
        WebSocket current = socket;
        if (current != null)
            current.abort();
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
