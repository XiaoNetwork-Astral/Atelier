package me.bluefunny.atelier.protocol;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.function.Function;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.Strictness;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/** Stateless Streamable HTTP. One temporary local bearer credential represents one Atelier peer. */
public final class HttpMcp implements McpServer.Peer, AutoCloseable {
    private static final com.google.gson.Gson JSON = new GsonBuilder().setStrictness(Strictness.STRICT).create();
    private static final int MAX_BYTES = 4 * 1024 * 1024;
    private final Semaphore requests = new Semaphore(64);
    private final HttpServer listener;
    private final McpServer rpc;
    private final String host;
    private final String authorization;
    private final java.util.concurrent.ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private volatile boolean closed;

    public HttpMcp(Function<McpServer.Peer, McpServer> factory) throws IOException {
        rpc = factory.apply(this);
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        authorization = "Bearer " + HexFormat.of().formatHex(key);
        listener = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 16);
        host = "127.0.0.1:" + listener.getAddress().getPort();
        listener.createContext("/mcp", this::handle);
        listener.setExecutor(workers);
        listener.start();
    }

    public String url() {
        return "http://" + host + "/mcp";
    }

    /** Only exported on explicit copy. Never include this in diagnostics or the URL. */
    public JsonObject configuration() {
        var config = new JsonObject();
        config.addProperty("type", "http");
        config.addProperty("url", url());
        var headers = new JsonObject();
        headers.addProperty("Authorization", authorization);
        config.add("headers", headers);
        return config;
    }

    @Override
    public boolean isOpen() {
        return !closed;
    }

    @Override
    public void close() {
        closed = true;
        listener.stop(0);
        workers.shutdownNow();
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            Headers headers = exchange.getRequestHeaders();
            if (!headers.getOrDefault("Host", List.of()).equals(List.of(host))
                    || headers.containsKey("Origin") && !headers.get("Origin").equals(List.of("http://" + host))) {
                exchange.sendResponseHeaders(403, -1);
                return;
            }
            if (!"/mcp".equals(exchange.getRequestURI().toString())) {
                exchange.sendResponseHeaders(404, -1);
                return;
            }
            var auth = headers.get("Authorization");
            if (auth == null || auth.size() != 1 || !MessageDigest.isEqual(
                    authorization.getBytes(StandardCharsets.UTF_8), auth.getFirst().getBytes(StandardCharsets.UTF_8))) {
                exchange.getResponseHeaders().set("WWW-Authenticate", "Bearer");
                exchange.sendResponseHeaders(401, -1);
                return;
            }
            if (!"POST".equals(exchange.getRequestMethod())) {
                exchange.getResponseHeaders().set("Allow", "POST");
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
                    .decode(java.nio.ByteBuffer.wrap(body)).toString(), com.google.gson.JsonElement.class);
            request = parsed.isJsonObject() ? parsed.getAsJsonObject() : new JsonObject();
        } catch (java.nio.charset.CharacterCodingException | RuntimeException invalid) {
            send(exchange, 400, McpServer.error(null, -32700, "Parse error", null).toString());
            return;
        }
        var error = validate(exchange.getRequestHeaders(), request);
        if (error != null) {
            send(exchange, 400, error.toString());
            return;
        }
        try {
            String reply = rpc.dispatch(request).get();
            if (reply == null)
                exchange.sendResponseHeaders(202, -1);
            else
                send(exchange, 200, reply);
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException failure) {
            exchange.sendResponseHeaders(500, -1);
        }
    }

    private static JsonObject validate(Headers headers, JsonObject request) {
        var id = request.get("id");
        String method = McpServer.stringValue(request.get("method"));
        if (!"2.0".equals(McpServer.stringValue(request.get("jsonrpc"))) || method == null || !McpServer.isValidId(id))
            return McpServer.error(null, -32600, "Invalid Request", null);
        String version = headers.getFirst("MCP-Protocol-Version");
        if (headers.getOrDefault("MCP-Protocol-Version", List.of()).size() > 1)
            return McpServer.error(id, -32020, "Header mismatch", null);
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
                || (modern && named || headers.containsKey("Mcp-Name")) && !matches(headers, "Mcp-Name", name))
            return McpServer.error(id, -32020, "Header mismatch", null);
        return null;
    }

    private static JsonObject object(JsonObject value, String key) {
        return value.has(key) && value.get(key).isJsonObject() ? value.getAsJsonObject(key) : new JsonObject();
    }

    private static boolean matches(Headers headers, String key, String expected) {
        var values = headers.get(key);
        if (expected == null || values == null || values.size() != 1)
            return false;
        String value = values.getFirst();
        if (key.equals("Mcp-Name") && value.startsWith("=?base64?") && value.endsWith("?="))
            return value.equals(
                    "=?base64?" + Base64.getEncoder().encodeToString(expected.getBytes(StandardCharsets.UTF_8)) + "?=");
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
