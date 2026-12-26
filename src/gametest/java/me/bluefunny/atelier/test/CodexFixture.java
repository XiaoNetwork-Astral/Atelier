package me.bluefunny.atelier.test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/** Isolated app-server and a local, deterministic Responses API for game tests. */
final class CodexFixture implements AutoCloseable {
    private final HttpServer model;
    private final Process process;
    private final URI endpoint;
    final AtomicInteger unrelated = new AtomicInteger();
    private final AtomicInteger requests = new AtomicInteger();
    private volatile String lastModel = "";
    private volatile String lastEffort = "";
    private final AtomicReference<String> lastUserText = new AtomicReference<>("");

    private CodexFixture(HttpServer model, Process process, int port) {
        this.model = model;
        this.process = process;
        this.endpoint = URI.create("ws://127.0.0.1:" + port);
    }

    static CodexFixture start(Path executable, Path isolatedDirectory) {
        HttpServer model = null;
        Process process = null;
        try {
            Path base = Files.createTempDirectory(Files.createDirectories(isolatedDirectory), "codex-fixture-")
                    .toAbsolutePath();
            Path home = Files.createDirectory(base.resolve("home"));
            Path workspace = Files.createDirectory(base.resolve("workspace"));
            Path codex = Files.createDirectory(home.resolve(".codex"));
            Files.writeString(codex.resolve("AGENTS.md"), "FIXTURE_USER_INSTRUCTIONS");
            Files.createDirectory(base.resolve(".git"));
            Files.writeString(base.resolve("AGENTS.md"), "FIXTURE_PROJECT_INSTRUCTIONS");
            Path appdata = Files.createDirectory(base.resolve("appdata"));
            Path localAppdata = Files.createDirectory(base.resolve("localappdata"));
            Path temp = Files.createDirectory(base.resolve("temp"));
            InetAddress loopback = InetAddress.getByName("127.0.0.1");
            model = HttpServer.create(new InetSocketAddress(loopback, 0), 0);

            int modelPort = model.getAddress().getPort();
            var catalog = codex.resolve("models.json");
            Files.writeString(catalog,
                    """
                                    {"models":[{"slug":"gpt-6.3-astra","display_name":"Test model","description":"Local test",
                                    "default_reasoning_level":"medium","supported_reasoning_levels":[
                            {"effort":"low","description":"Test"},{"effort":"medium","description":"Test"},
                            {"effort":"high","description":"Test"},{"effort":"xhigh","description":"Test"},{"effort":"max","description":"Test"},
                            {"effort":"ultra","description":"Test"},{"effort":"persistent","description":"Test"}],
                                    "shell_type":"unified_exec","visibility":"list","supported_in_api":true,"priority":1,
                                    "base_instructions":"Local fixture","support_verbosity":false,"truncation_policy":{"mode":"tokens","limit":10000},
                                    "use_responses_lite":true,"supports_reasoning_summaries":true,"supports_reasoning_effort_updates":true,"experimental_supported_tools":[]}]}
                                    """);
            Files.writeString(codex.resolve("config.toml"), """
                    model_catalog_json = "%s"
                    model = "gpt-6.3-astra"
                    model_provider = "fixture"
                    sandbox_mode = "read-only"
                    check_for_update_on_startup = false
                    [analytics]
                    enabled = false
                    [model_providers.fixture]
                    name = "Local fixture"
                    base_url = "http://127.0.0.1:%d/v1"
                    wire_api = "responses"
                    supports_websockets = false
                    request_max_retries = 0
                    stream_max_retries = 0
                    [mcp_servers.unrelated]
                    url = "http://127.0.0.1:%d/unrelated"
                    """.formatted(catalog.toString().replace('\\', '/'), modelPort, modelPort), StandardCharsets.UTF_8);
            if (Boolean.getBoolean("atelier.test.promptRead")) {
                Files.writeString(codex.resolve("config.toml"), """
                        [mcp_servers.atelier]
                        enabled=false
                        command="disabled-placeholder"
                        [mcp_servers.atelier.tools.atelier_context]
                        approval_mode="prompt"
                        """, StandardOpenOption.APPEND);
            }
            int port;
            try (var reservation = new ServerSocket(0, 1, loopback)) {
                port = reservation.getLocalPort();
            }

            var builder = new ProcessBuilder(executable.toAbsolutePath().toString(), "app-server", "--listen",
                    "ws://127.0.0.1:" + port).directory(workspace.toFile())
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD);
            var environment = builder.environment();
            environment.keySet().removeIf(key -> !List.of("SystemRoot", "WINDIR").stream()
                    .anyMatch(key::equalsIgnoreCase));
            environment.put("CODEX_HOME", codex.toString());
            environment.put("HOME", home.toString());
            environment.put("USERPROFILE", home.toString());
            environment.put("APPDATA", appdata.toString());
            environment.put("LOCALAPPDATA", localAppdata.toString());
            environment.put("TEMP", temp.toString());
            environment.put("TMP", temp.toString());
            environment.put("XDG_CONFIG_HOME", home.resolve("config").toString());
            environment.put("XDG_DATA_HOME", home.resolve("data").toString());
            environment.put("XDG_CACHE_HOME", home.resolve("cache").toString());
            environment.put("HTTP_PROXY", "http://127.0.0.1:9");
            environment.put("HTTPS_PROXY", "http://127.0.0.1:9");
            environment.put("ALL_PROXY", "http://127.0.0.1:9");
            environment.put("NO_PROXY", "127.0.0.1,localhost");
            process = builder.start();
            CodexFixture fixture = new CodexFixture(model, process, port);
            model.createContext("/unrelated", exchange -> {
                fixture.unrelated.incrementAndGet();
                exchange.sendResponseHeaders(404, -1);
                exchange.close();
            });

            model.createContext("/", fixture::handle);
            model.start();
            return fixture;
        } catch (IOException | RuntimeException e) {
            if (process != null) {
                process.destroyForcibly();
            }

            if (model != null) {
                model.stop(0);
            }
            if (e instanceof IOException io) {
                throw new UncheckedIOException(io);
            }

            throw (RuntimeException) e;
        }
    }

    URI endpoint() {
        return endpoint;
    }

    int requests() {
        return requests.get();
    }

    String lastModel() {
        return lastModel;
    }

    String lastEffort() {
        return lastEffort;
    }

    String lastUserText() {
        return lastUserText.get();
    }

    private final AtomicReference<String> tool = new AtomicReference<>();
    volatile CodexChildTest child;
    volatile String probeOutput = "";
    volatile boolean roleReceived;

    void callNext(String name) {
        probeOutput = "";
        tool.set(name);
    }

    private void toolCall(HttpExchange exchange, String name) throws IOException {
        toolCall(exchange, "mcp__atelier", "atelier_" + name, name.equals("mark")
                ? "{\"name\":\"Local probe\",\"from\":[1,72,2]}"
                : name.equals("survey") ? "{\"from\":[15,65,0],\"to\":[16,66,1]}" : "{}");
    }

    static void toolCall(HttpExchange exchange, String namespace, String name, String arguments) throws IOException {
        var item = new JsonObject();
        item.addProperty("id", "fc_" + UUID.randomUUID());
        item.addProperty("call_id", "call_" + UUID.randomUUID());
        item.addProperty("type", "function_call");
        if (!namespace.isEmpty()) {
            item.addProperty("namespace", namespace);
        }

        item.addProperty("name", name);
        item.addProperty("arguments", arguments);
        String id = "resp_" + UUID.randomUUID();
        String s = "event: response.created\ndata: {\"type\":\"response.created\",\"response\":{\"id\":\"" + id
                + "\"}}\n\n"
                + "event: response.output_item.done\ndata: {\"type\":\"response.output_item.done\",\"item\":" + item
                + "}\n\n"
                + "event: response.completed\ndata: {\"type\":\"response.completed\",\"response\":{\"id\":\"" + id
                + "\"}}\n\n";
        send(exchange, "text/event-stream", s);
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            String path = exchange.getRequestURI().getPath();
            if (exchange.getRequestMethod().equals("GET") && path.endsWith("/models")) {
                send(exchange, "application/json", "{\"object\":\"list\",\"data\":[]}");
                return;
            }
            if (!exchange.getRequestMethod().equals("POST") || !path.equals("/v1/responses")) {
                exchange.sendResponseHeaders(404, -1);
                return;
            }

            byte[] body = exchange.getRequestBody().readNBytes(4 * 1024 * 1024 + 1);
            if (body.length > 4 * 1024 * 1024) {
                exchange.sendResponseHeaders(413, -1);
                return;
            }

            try {
                var request = JsonParser.parseString(new String(body, StandardCharsets.UTF_8)).getAsJsonObject();
                if (!request.toString().contains("FIXTURE_USER_INSTRUCTIONS")) {
                    exchange.sendResponseHeaders(400, -1);
                    return;
                }
                if (child != null && child.handle(exchange, request)) {
                    return;
                }
                if (tool.get() != null) {
                    roleReceived = request.toString().contains("你通过 Atelier 为当前 Minecraft 世界的玩家工作");
                }

                lastModel = request.get("model").getAsString();
                lastEffort = request.has("reasoning") && request.getAsJsonObject("reasoning").has("effort")
                        ? request.getAsJsonObject("reasoning").get("effort").getAsString()
                        : "";
                var input = request.getAsJsonArray("input");
                if (input != null) {
                    for (var element : input) {
                        if (!element.isJsonObject()) {
                            continue;
                        }

                        var item = element.getAsJsonObject();
                        if (item.has("output") && item.has("call_id")) {
                            probeOutput = item.get("output").toString();
                        }
                        if (!item.has("role") || !"user".equals(item.get("role").getAsString())
                                || !item.has("content") || !item.get("content").isJsonArray()) {
                            continue;
                        }

                        for (var content : item.getAsJsonArray("content")) {
                            if (content.isJsonObject() && content.getAsJsonObject().has("text")) {
                                lastUserText.set(content.getAsJsonObject().get("text").getAsString());
                            }
                        }
                    }
                }
            } catch (RuntimeException e) {
                exchange.sendResponseHeaders(400, -1);
                return;
            }

            requests.incrementAndGet();
            String next = tool.getAndSet(null);
            if (next != null) {
                toolCall(exchange, next);
                return;
            }

            String id = "resp_" + UUID.randomUUID().toString().replace("-", "");
            String message = "msg_" + UUID.randomUUID().toString().replace("-", "");
            String bodyText = """
                    event: response.created
                    data: {"type":"response.created","response":{"id":"%s"}}

                    event: response.output_item.done
                    data: {"type":"response.output_item.done","item":{"type":"message","role":"assistant","id":"%s",\
                    "content":[{"type":"output_text","text":"Atelier fixture response"}]}}

                    event: response.completed
                    data: {"type":"response.completed","response":{"id":"%s","usage":{"input_tokens":0,\
                    "input_tokens_details":null,"output_tokens":0,"output_tokens_details":null,"total_tokens":0}}}

                    """
                    .formatted(id, message, id);
            send(exchange, "text/event-stream", bodyText);
        }
    }

    private static void send(HttpExchange exchange, String type, String content) throws IOException {
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", type);
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    @Override
    public void close() {
        process.destroy();
        try {
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                process.waitFor(5, TimeUnit.SECONDS);
            }
        } catch (InterruptedException e) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
        } finally {
            model.stop(0);
            lastUserText.set("");
        }
    }
}
