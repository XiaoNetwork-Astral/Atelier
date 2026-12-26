package me.bluefunny.atelier.protocol;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.function.Consumer;
import java.util.function.Function;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.Strictness;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/** Each listener belongs to one world. Each HTTP session owns one independent conversation. */
public final class HttpMcp implements AutoCloseable {
    private static final Gson JSON = new GsonBuilder().setStrictness(Strictness.STRICT).create();
    private static final int MAX_BYTES = 4 * 1024 * 1024;
    private final Semaphore requests = new Semaphore(64);
    private final HttpServer listener;
    private static final String SESSION = "Mcp-Session-Id";
    private final Function<McpServer.Peer, McpServer> factory;
    private final Consumer<McpServer.Peer> onClosed;
    private final Map<String, Binding> sessions = new HashMap<>();
    private final Map<String, Boolean> retired = new HashMap<>();
    private final SecureRandom random = new SecureRandom();

    private final class Binding implements McpServer.Peer {
        final McpServer rpc = factory.apply(this);
        volatile boolean revoked;
        private String principal;
        private long accessed = System.nanoTime();

        @Override
        public boolean isOpen() {
            return !closed && !revoked;
        }

        boolean matches(String id) {
            if (principal == null) {
                principal = id;
            }
            return principal.equals(id);
        }
    }

    public record Settings(String address, int port, boolean authenticate, String token) {

        public static final Settings LOCAL = new Settings("127.0.0.1", 0, true, "");
        public Settings {
            address = address.strip();
            if (address.startsWith("[") && address.endsWith("]")) {
                address = address.substring(1, address.length() - 1);
            }

            if (port < 0 || port > 65535 || address.length() > 253 ||
                    !(address.matches("[a-zA-Z0-9_.-]+")
                            || address.indexOf(':') >= 0 && address.matches("[0-9a-fA-F:.]+"))) {
                throw new IllegalArgumentException("Invalid MCP listener");
            }

            token = token.strip();
            if (token.length() > 4096 || !token.isEmpty() && !token.matches("[A-Za-z0-9._~+/-]+=*")) {
                throw new IllegalArgumentException("Invalid bearer token");
            }
        }

        public boolean warnUnprotected() {
            return !authenticate && !address.equals("127.0.0.1");
        }

        @Override
        public String toString() {
            return "MCP HTTP settings";
        }
    }

    private final String host;
    private final boolean wildcard;
    private final Settings settings;

    public Settings settings() {
        return settings;
    }

    private final String authorization;
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private volatile boolean closed;

    public HttpMcp(Function<McpServer.Peer, McpServer> factory) throws IOException {
        this(factory, unused -> {
        });
    }

    public HttpMcp(Function<McpServer.Peer, McpServer> factory, Consumer<McpServer.Peer> onClosed) throws IOException {
        this(Settings.LOCAL, factory, onClosed);
    }

    public HttpMcp(Settings settings, Function<McpServer.Peer, McpServer> factory, Consumer<McpServer.Peer> onClosed)
            throws IOException {
        this.factory = factory;
        this.onClosed = onClosed;
        this.settings = settings;
        authorization = settings.authenticate()
                ? "Bearer " + (settings.token().isEmpty() ? token() : settings.token())
                : null;
        listener = HttpServer.create(new InetSocketAddress(settings.address(), settings.port()), 16);
        wildcard = listener.getAddress().getAddress().isAnyLocalAddress();
        host = authority(wildcard ? settings.address().contains(":") ? "::1" : "127.0.0.1" : settings.address(),
                listener.getAddress().getPort());
        listener.createContext("/mcp", this::handle);
        listener.setExecutor(workers);
        listener.start();
    }

    public boolean isOpen() {
        return !closed;
    }

    public String url() {
        return "http://" + host + "/mcp";
    }

    /** Only exported on explicit copy. Never include this in diagnostics or the URL. */
    public JsonObject configuration() {
        var config = new JsonObject();
        config.addProperty("type", "http");
        config.addProperty("url", url());
        if (authorization != null) {
            var headers = new JsonObject();
            headers.addProperty("Authorization", authorization);
            config.add("headers", headers);
        }

        return config;
    }

    private String token() {
        byte[] key = new byte[32];
        random.nextBytes(key);
        return HexFormat.of().formatHex(key);
    }

    public synchronized void revoke(McpServer.Peer peer) {
        for (var key : List.copyOf(sessions.keySet())) {
            if (sessions.get(key) == peer) {
                closeBinding(key);
                break;
            }
        }
    }

    private void closeBinding(String key) {
        var removed = sessions.remove(key);
        if (removed == null) {
            return;
        }

        removed.revoked = true;
        if (key.startsWith("client:")) {
            retired.put(key, true);
        }
        onClosed.accept(removed);
    }

    @Override
    public void close() {
        synchronized (this) {
            if (closed) {
                return;
            }

            closed = true;
            for (var key : List.copyOf(sessions.keySet())) {
                closeBinding(key);
            }
        }

        listener.stop(0);
        workers.shutdownNow();
    }

    private synchronized int disconnect(Headers headers) {
        if (headers.getOrDefault(SESSION, List.of()).size() != 1) {
            return 400;
        }
        String id = headers.getFirst(SESSION);
        if (!sessions.containsKey(id) || id.startsWith("client:")) {
            return 404;
        }

        closeBinding(id);
        return 204;
    }

    private static String authority(String address, int port) {
        String hostname = address.contains(":") ? "[" + address + "]" : address;
        return port == 80 ? hostname : hostname + ":" + port;
    }

    // A wildcard bind can only accept the literal address of the interface reached by this request.
    private boolean trusted(HttpExchange exchange) {
        Headers headers = exchange.getRequestHeaders();
        var hosts = headers.getOrDefault("Host", List.of());
        if (hosts.size() != 1) {
            return false;
        }

        var local = exchange.getLocalAddress();
        var actual = hosts.getFirst();
        if (!host.equalsIgnoreCase(actual) &&
                !(wildcard
                        && authority(local.getAddress().getHostAddress(), local.getPort()).equalsIgnoreCase(actual))) {
            return false;
        }

        var origins = headers.get("Origin");
        return origins == null || origins.size() == 1 && ("http://" + actual).equalsIgnoreCase(origins.getFirst());
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            Headers headers = exchange.getRequestHeaders();
            if (!trusted(exchange)) {
                exchange.sendResponseHeaders(403, -1);
                return;
            }
            if (!"/mcp".equals(exchange.getRequestURI().toString())) {
                exchange.sendResponseHeaders(404, -1);
                return;
            }

            var auth = headers.get("Authorization");
            if (authorization != null && (auth == null || auth.size() != 1 || !MessageDigest.isEqual(
                    authorization.getBytes(StandardCharsets.UTF_8),
                    auth.getFirst().getBytes(StandardCharsets.UTF_8)))) {
                exchange.getResponseHeaders().set("WWW-Authenticate", "Bearer");
                exchange.sendResponseHeaders(401, -1);
                return;
            }
            if ("DELETE".equals(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(disconnect(headers), -1);
                return;
            }
            if (!"POST".equals(exchange.getRequestMethod())) {
                exchange.getResponseHeaders().set("Allow", "POST, DELETE");
                exchange.sendResponseHeaders(405, -1);
                return;
            }

            String type = headers.getFirst("Content-Type");
            if (type == null || !"application/json".equalsIgnoreCase(type.split(";", 2)[0].strip())) {
                exchange.sendResponseHeaders(415, -1);
                return;
            }
            if (!requests.tryAcquire()) {
                exchange.sendResponseHeaders(429, -1);
                return;
            }

            try {
                post(exchange);
            } finally {
                requests.release();
            }
        }
    }

    private void post(HttpExchange exchange) throws IOException {
        byte[] body = exchange.getRequestBody().readNBytes(MAX_BYTES + 1);
        if (body.length > MAX_BYTES) {
            exchange.sendResponseHeaders(413, -1);
            return;
        }

        JsonObject request;
        try {
            var parsed = JSON.fromJson(StandardCharsets.UTF_8.newDecoder()
                    .decode(ByteBuffer.wrap(body)).toString(), JsonElement.class);
            request = parsed.isJsonObject() ? parsed.getAsJsonObject() : new JsonObject();
        } catch (CharacterCodingException | RuntimeException invalid) {
            send(exchange, 400, McpServer.error(null, -32700, "Parse error", null).toString());
            return;
        }

        var error = validate(exchange.getRequestHeaders(), request);
        if (error != null) {
            send(exchange, 400, error.toString());
            return;
        }

        var route = route(exchange.getRequestHeaders(), request);
        if (route.error != 0) {
            exchange.sendResponseHeaders(route.error, -1);
            return;
        }
        if (route.session != null) {
            exchange.getResponseHeaders().set(SESSION, route.session);
        }

        try {
            String reply = route.binding.rpc.dispatch(request).get();
            if (reply == null) {
                exchange.sendResponseHeaders(202, -1);
            } else {
                send(exchange, 200, reply);
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException failure) {
            exchange.sendResponseHeaders(500, -1);
        }
    }

    private record Route(Binding binding, String session, int error) {
        Route(int code) {
            this(null, null, code);
        }
    }

    private synchronized Route route(Headers headers, JsonObject request) {
        if (closed) {
            return new Route(503);
        }
        String method = request.get("method").getAsString();
        boolean modern = McpServer.MODERN_VERSION.equals(headers.getFirst("MCP-Protocol-Version"));
        boolean call = "tools/call".equals(method);
        var ids = headers.getOrDefault(SESSION, List.of());
        if (ids.size() > 1 || !ids.isEmpty() && (modern || "initialize".equals(method))) {
            return new Route(400);
        }

        var caller = McpServer.Caller.from(object(request, "params"));
        String principal = caller.session() + "/" + caller.thread();
        String session = null;
        Binding binding;
        if (modern && !call) {
            // Discovery and capability checks carry no player data.
            return new Route(new Binding(), null, 0);
        }
        if (modern || method.equals("initialize")) {
            if (modern && caller.session().isEmpty() && caller.thread().isEmpty()) {
                return new Route(400);
            }

            if (!modern && !request.has("id")) {
                return new Route(400);
            }
            var key = modern ? "client:" + principal : token();
            if (retired.containsKey(key)) {
                return new Route(404);
            }

            if (!sessions.containsKey(key)) {
                long now = System.nanoTime();
                for (var id : List.copyOf(sessions.keySet())) {
                    var old = sessions.get(id);
                    if (old.principal == null && now - old.accessed > 120_000_000_000L) {
                        closeBinding(id);
                    }
                }

                if (sessions.size() >= 128 || modern && retired.size() >= 1024) {
                    return new Route(429);
                }
                sessions.put(key, new Binding());
            }

            binding = sessions.get(key);
            if (!modern) {
                session = key;
            }
        } else {
            if (ids.isEmpty()) {
                return new Route(400);
            }

            var id = ids.getFirst();
            binding = sessions.get(id);
            if (binding == null || id.startsWith("client:")) {
                return new Route(404);
            }
        }

        if (call && !binding.matches(principal)) {
            return new Route(403);
        }
        binding.accessed = System.nanoTime();
        return new Route(binding, session, 0);
    }

    private static JsonObject validate(Headers headers, JsonObject request) {
        var id = request.get("id");
        String method = McpServer.stringValue(request.get("method"));
        if (!"2.0".equals(McpServer.stringValue(request.get("jsonrpc"))) || method == null
                || !McpServer.isValidId(id)) {
            return McpServer.error(null, -32600, "Invalid Request", null);
        }

        String version = headers.getFirst("MCP-Protocol-Version");
        if (headers.getOrDefault("MCP-Protocol-Version", List.of()).size() > 1) {
            return McpServer.error(id, -32020, "Header mismatch", null);
        }
        if (version != null && !McpServer.MODERN_VERSION.equals(version)
                && !McpServer.LEGACY_VERSIONS.contains(version)) {
            var data = new JsonObject();
            var versions = new JsonArray();
            versions.add(McpServer.MODERN_VERSION);
            McpServer.LEGACY_VERSIONS.forEach(versions::add);
            data.add("supported", versions);
            data.addProperty("requested", version);
            return McpServer.error(id, -32022, "Unsupported protocol version", data);
        }

        var params = object(request, "params");
        var meta = object(params, "_meta");
        String requested = McpServer.stringValue(meta.get(McpServer.PROTOCOL_VERSION_KEY));
        boolean modern = McpServer.MODERN_VERSION.equals(version) || requested != null;
        boolean named = switch (method) {
            case "tools/call", "prompts/get", "resources/read" -> true;
            default -> false;
        };
        String name = named
                ? McpServer.stringValue(params.get(method.equals("resources/read") ? "uri" : "name"))
                : null;
        if (modern
                && (!McpServer.MODERN_VERSION.equals(requested) || !matches(headers, "MCP-Protocol-Version", requested))
                || (modern || headers.containsKey("Mcp-Method")) && !matches(headers, "Mcp-Method", method)
                || (modern && named || headers.containsKey("Mcp-Name")) && !matches(headers, "Mcp-Name", name)) {
            return McpServer.error(id, -32020, "Header mismatch", null);
        }

        return null;
    }

    private static JsonObject object(JsonObject value, String key) {
        return value.has(key) && value.get(key).isJsonObject() ? value.getAsJsonObject(key) : new JsonObject();
    }

    private static boolean matches(Headers headers, String key, String expected) {
        var values = headers.get(key);
        if (expected == null || values == null || values.size() != 1) {
            return false;
        }

        String value = values.getFirst();
        if (key.equals("Mcp-Name") && value.startsWith("=?base64?") && value.endsWith("?=")) {
            return value.equals(
                    "=?base64?" + Base64.getEncoder().encodeToString(expected.getBytes(StandardCharsets.UTF_8)) + "?=");
        }

        return expected.equals(value);
    }

    private static void send(HttpExchange exchange, int status, String response) throws IOException {
        byte[] data = response.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(status, data.length);
        exchange.getResponseBody().write(data);
    }
}
