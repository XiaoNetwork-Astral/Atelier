package me.bluefunny.atelier.protocol;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongSupplier;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.Strictness;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import me.bluefunny.atelier.bridge.PrivateFile;
import me.bluefunny.atelier.config.Toml;

/** Each listener belongs to one world. Each HTTP session owns one independent conversation. */
public final class HttpMcp implements AutoCloseable {
    private static final Gson JSON = new GsonBuilder().setStrictness(Strictness.STRICT).create();
    private static final int MAX_BYTES = 4 * 1024 * 1024;
    private static final int MAX_SESSIONS = 128;
    private static final int MAX_RETIRED = 1024;
    private static final long IDLE_NANOS = TimeUnit.MINUTES.toNanos(2);
    private final Semaphore requests = new Semaphore(64);
    private final HttpServer listener;
    private static final String SESSION = "Mcp-Session-Id";
    private final Function<McpServer.Peer, McpServer> factory;
    private final Consumer<McpServer.Peer> onClosed;
    private final LongSupplier clock;
    private final Map<String, Binding> sessions = new HashMap<>();
    // Forgetting a retired identity cannot restore its claim; only a new exact peer can be claimed.
    private final LinkedHashMap<String, Long> retired = new LinkedHashMap<>();
    private final SecureRandom random = new SecureRandom();

    private final class Binding implements McpServer.Peer {
        final McpServer rpc;
        final String key;
        volatile boolean revoked;
        McpServer.Caller caller;
        long accessed;
        int inFlight;
        boolean claimed;

        Binding(String key, long now) {
            this.key = key;
            accessed = now;
            rpc = factory.apply(this);
        }

        @Override
        public boolean isOpen() {
            return !closed && !revoked;
        }

        boolean expired(long now) {
            return !claimed && inFlight == 0 && now - accessed >= IDLE_NANOS;
        }
    }

    public record Pending(McpServer.Peer peer, McpServer.Caller caller) {
    }

    public record Settings(String address, int port, boolean authenticate, String token) {

        public static final Settings LOCAL = new Settings("127.0.0.1", 0, true, "");

        public Settings {
            address = normalizeAddress(address);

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

        private static String normalizeAddress(String address) {
            address = address.strip();
            return address.startsWith("[") && address.endsWith("]")
                    ? address.substring(1, address.length() - 1)
                    : address;
        }

        public static boolean warnUnprotected(String address, boolean authenticate) {
            return !authenticate && !normalizeAddress(address).equals("127.0.0.1");
        }

        public boolean missingToken() {
            return authenticate && token.isEmpty();
        }

        @Override
        public String toString() {
            return "MCP HTTP settings";
        }
    }

    public record Profile(boolean http, Settings settings) {
        public static final Profile DEFAULT = new Profile(false, Settings.LOCAL);
        private static final String FILE = "mcp.toml";

        public static Profile read(Path directory, Path legacyDirectory) throws IOException {
            String source = PrivateFile.read(directory.resolve(FILE));
            if (source != null) {
                return fromConfig(Toml.parse(source));
            }

            String legacy = PrivateFile.read(legacyDirectory.resolve("mcp-settings.json"));
            if (legacy == null) {
                return DEFAULT;
            }

            JsonObject config;
            try {
                config = JSON.fromJson(legacy, JsonObject.class);
            } catch (JsonParseException invalid) {
                throw new IOException("Invalid MCP settings");
            }
            if (config == null || !config.has("settings")) {
                throw new IOException("Invalid MCP settings");
            }
            var profile = fromConfig(config);
            if (!profile.missingToken()) {
                profile.write(directory);
            }
            return profile;
        }

        public boolean missingToken() {
            return http && settings.missingToken();
        }

        private static Profile fromConfig(JsonObject config) throws IOException {
            try {
                boolean http = Values.flag(config, "http", DEFAULT.http());
                var value = config.get("settings");
                if (value == null) {
                    return new Profile(http, Settings.LOCAL);
                }

                var fields = value.getAsJsonObject();
                var defaults = Settings.LOCAL;
                return new Profile(http, new Settings(
                        Values.text(fields, "address", defaults.address()),
                        Values.integer(fields, "port", defaults.port(), 0, 65535),
                        Values.flag(fields, "authenticate", defaults.authenticate()),
                        Values.text(fields, "token", defaults.token())));
            } catch (IllegalArgumentException | IllegalStateException invalid) {
                throw new IOException("Invalid MCP settings");
            }
        }

        public void write(Path directory) throws IOException {
            if (missingToken()) {
                throw new IllegalArgumentException("A bearer token is required for HTTP MCP");
            }

            var file = directory.resolve(FILE);
            // Do not replace an existing profile that cannot be decoded.
            PrivateFile.read(file);

            var fields = new JsonObject();
            fields.addProperty("address", settings.address());
            fields.addProperty("port", settings.port());
            fields.addProperty("authenticate", settings.authenticate());
            fields.addProperty("token", settings.token());
            var config = new JsonObject();
            config.addProperty("http", http);
            config.add("settings", fields);
            PrivateFile.write(file, Toml.format(config));
        }
    }

    private final String host;
    private final boolean wildcard;
    private final Settings settings;

    public Settings settings() {
        return settings;
    }

    private final String authorization;
    private final ExecutorService workers;
    private volatile boolean closed;

    public HttpMcp(Settings settings, Function<McpServer.Peer, McpServer> factory, Consumer<McpServer.Peer> onClosed)
            throws IOException {
        this(settings, factory, onClosed, System::nanoTime);
    }

    HttpMcp(Settings settings, Function<McpServer.Peer, McpServer> factory, Consumer<McpServer.Peer> onClosed,
            LongSupplier clock) throws IOException {
        if (settings.missingToken()) {
            throw new IllegalArgumentException("A bearer token is required to start HTTP MCP");
        }

        this.factory = factory;
        this.onClosed = onClosed;
        this.settings = settings;
        this.clock = clock;
        authorization = settings.authenticate() ? "Bearer " + settings.token() : null;
        listener = HttpServer.create(new InetSocketAddress(settings.address(), settings.port()), 16);
        wildcard = listener.getAddress().getAddress().isAnyLocalAddress();
        host = authority(wildcard ? settings.address().contains(":") ? "::1" : "127.0.0.1" : settings.address(),
                listener.getAddress().getPort());
        listener.createContext("/mcp", this::handle);
        workers = Executors.newVirtualThreadPerTaskExecutor();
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

    private String newSessionId() {
        byte[] key = new byte[32];
        random.nextBytes(key);
        return HexFormat.of().formatHex(key);
    }

    public synchronized List<Pending> pending() {
        long now = clock.getAsLong();
        return sessions.values().stream()
                .filter(binding -> binding.isOpen() && binding.caller != null && !binding.claimed
                        && !binding.expired(now))
                .map(binding -> new Pending(binding, binding.caller))
                .toList();
    }

    public synchronized boolean claim(McpServer.Peer peer) {
        if (!(peer instanceof Binding binding) || sessions.get(binding.key) != binding || !binding.isOpen()
                || binding.caller == null || binding.claimed || binding.expired(clock.getAsLong())) {
            return false;
        }

        binding.claimed = true;
        return true;
    }

    public synchronized void revoke(McpServer.Peer peer) {
        if (peer instanceof Binding binding && sessions.get(binding.key) == binding) {
            if (binding.key.startsWith("client:")) {
                if (retired.size() == MAX_RETIRED) {
                    retired.pollFirstEntry();
                }
                retired.put(binding.key, clock.getAsLong());
            }
            closeBinding(binding.key);
        }
    }

    private void closeBinding(String key) {
        var removed = sessions.remove(key);
        if (removed != null) {
            removed.revoked = true;
            onClosed.accept(removed);
        }
    }

    @Override
    public void close() {
        synchronized (this) {
            if (closed) {
                return;
            }

            closed = true;
            retired.clear();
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
                reject(exchange, null, Problem.BUSY);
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
            reject(exchange, null, Problem.TOO_LARGE);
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
        if (route.problem != null) {
            reject(exchange, request.get("id"), route.problem);
            return;
        }
        if (route.session != null) {
            exchange.getResponseHeaders().set(SESSION, route.session);
        }

        try {
            String reply = route.binding.rpc.dispatch(request, route.caller,
                    route.caller == null ? null : () -> admission(route.binding, route.caller)).get();
            if (reply == null) {
                exchange.sendResponseHeaders(202, -1);
            } else {
                send(exchange, 200, reply);
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException failure) {
            reject(exchange, request.get("id"), Problem.UNKNOWN);
        } finally {
            if (route.binding.key != null) {
                finished(route.binding);
            }
        }
    }

    private enum Problem {
        INVALID(400, "invalid_request", "Invalid session or caller metadata.", false),
        IDENTITY(403, "identity_mismatch", "This session belongs to a different caller.", false),
        ENDED(404, "session_ended", "This session is no longer available.", false),
        TOO_LARGE(413, "request_too_large", "Request exceeds 4 MiB.", false),
        BUSY(429, "request_busy", "Too many requests in flight.", true),
        CAPACITY(429, "session_capacity", "No session slots available. Close a session or wait for an unused slot.",
                false),
        OFFLINE(503, "connection_closed", "Connection closed.", false),
        UNKNOWN(500, "outcome_unknown", "Check the outcome before sending another request.", false);

        final int status;
        final String state;
        final String message;
        final boolean retryable;

        Problem(int status, String state, String message, boolean retryable) {
            this.status = status;
            this.state = state;
            this.message = message;
            this.retryable = retryable;
        }
    }

    private static void reject(HttpExchange exchange, JsonElement id, Problem problem) throws IOException {
        var data = new JsonObject();
        data.addProperty("state", problem.state);
        data.addProperty("retryable", problem.retryable);
        send(exchange, problem.status, McpServer.error(id, problem == Problem.INVALID ? -32600 : -32000,
                problem.message, data).toString());
    }

    private record Route(Binding binding, String session, McpServer.Caller caller, Problem problem) {
        Route(Problem problem) {
            this(null, null, null, problem);
        }
    }

    private synchronized JsonObject admission(Binding binding, McpServer.Caller caller) {
        if (!binding.isOpen()) {
            return McpServer.unavailableTool("connection_closed", "Connection closed. Do not repeat this request.");
        }
        if (binding.caller != null && !binding.caller.equals(caller)) {
            return McpServer.unavailableTool("identity_mismatch", "This session belongs to a different caller.");
        }
        if (binding.claimed) {
            return null;
        }

        binding.caller = caller;
        return McpServer.unavailableTool("waiting_for_binding",
                "Waiting for the player to bind this connection. This request was not queued. "
                        + "After binding, use a new context call to receive player messages.");
    }

    private synchronized void finished(Binding binding) {
        binding.inFlight--;
        binding.accessed = clock.getAsLong();
    }

    private synchronized Route route(Headers headers, JsonObject request) {
        if (closed) {
            return new Route(Problem.OFFLINE);
        }
        String method = request.get("method").getAsString();
        boolean modern = McpServer.MODERN_VERSION.equals(headers.getFirst("MCP-Protocol-Version"));
        boolean call = "tools/call".equals(method) && request.has("id");
        var ids = headers.getOrDefault(SESSION, List.of());
        boolean initializing = "initialize".equals(method);
        if (ids.size() > 1 || !ids.isEmpty() && (modern || initializing)) {
            return new Route(Problem.INVALID);
        }

        long now = clock.getAsLong();
        if (modern && !call) {
            // Discovery and capability checks carry no player data.
            return new Route(new Binding(null, now), null, null, null);
        }
        var caller = call ? McpServer.Caller.from(object(request, "params")) : null;
        if (modern && caller.session().isEmpty() && caller.thread().isEmpty()
                || initializing && !request.has("id") || !modern && !initializing && ids.isEmpty()) {
            return new Route(Problem.INVALID);
        }

        String key = modern
                ? "client:" + caller.session() + "/" + caller.thread()
                : initializing ? newSessionId() : ids.getFirst();
        if (!modern && key.startsWith("client:")) {
            return new Route(Problem.ENDED);
        }
        if (modern) {
            Long ended = retired.get(key);
            if (ended != null) {
                if (now - ended < IDLE_NANOS) {
                    return new Route(Problem.ENDED);
                }
                retired.remove(key);
            }
        }

        var binding = sessions.get(key);
        if (binding != null && binding.expired(now)) {
            closeBinding(key);
            binding = null;
        }

        if (binding == null) {
            if (!modern && !initializing) {
                return new Route(Problem.ENDED);
            }
            if (sessions.size() >= MAX_SESSIONS) {
                for (var id : List.copyOf(sessions.keySet())) {
                    var old = sessions.get(id);
                    if (old != null && old.expired(now)) {
                        closeBinding(id);
                    }
                }
                if (sessions.size() >= MAX_SESSIONS) {
                    return new Route(Problem.CAPACITY);
                }
            }
            binding = new Binding(key, now);
            sessions.put(key, binding);
        }

        if (call && binding.caller != null && !binding.caller.equals(caller)) {
            return new Route(Problem.IDENTITY);
        }
        binding.inFlight++;
        return new Route(binding, initializing ? key : null, caller, null);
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
