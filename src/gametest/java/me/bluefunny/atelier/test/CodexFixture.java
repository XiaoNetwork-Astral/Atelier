package me.bluefunny.atelier.test;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketFrameAggregator;
import io.netty.handler.codec.http.websocketx.WebSocketServerProtocolHandler;
import io.netty.util.concurrent.DefaultThreadFactory;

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

    /** Scripted App Server with the real game MCP bridge, but no CLI or inference service. */
    static final class Offline implements AutoCloseable {
        private final NioEventLoopGroup io = new NioEventLoopGroup(1, new DefaultThreadFactory("Codex fixture", true));
        private final Channel listener;
        private final Path cwd;
        private final AtomicReference<Channel> connection = new AtomicReference<>();
        private final ConcurrentHashMap<String, ThreadState> threads = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<String, Bridge> extraPeers = new ConcurrentHashMap<>();
        private final CopyOnWriteArrayList<Submission> submissions = new CopyOnWriteArrayList<>();
        private final AtomicReference<String> heldInput = new AtomicReference<>();
        private final AtomicReference<Probe> nextProbe = new AtomicReference<>();
        final AtomicInteger starts = new AtomicInteger();
        final List<String> resumes = new CopyOnWriteArrayList<>();
        final List<String> proofReads = new CopyOnWriteArrayList<>();
        volatile String missing = "";
        volatile String wrongResumeId = "";
        volatile boolean wrongProbe;
        volatile boolean rejectVerification;

        Offline(Path cwd) {
            this.cwd = cwd.toAbsolutePath().normalize();
            try {
                listener = new ServerBootstrap().group(io).channel(NioServerSocketChannel.class)
                        .childHandler(new ChannelInitializer<SocketChannel>() {
                            @Override
                            protected void initChannel(SocketChannel channel) {
                                channel.pipeline().addLast(new HttpServerCodec(), new HttpObjectAggregator(8192),
                                        new WebSocketServerProtocolHandler("/", null, false, 4 * 1024 * 1024),
                                        new WebSocketFrameAggregator(4 * 1024 * 1024),
                                        new SimpleChannelInboundHandler<TextWebSocketFrame>() {
                                            @Override
                                            protected void channelRead0(ChannelHandlerContext ctx,
                                                    TextWebSocketFrame frame) {
                                                connection.set(ctx.channel());
                                                receive(ctx.channel(), json(frame.text()));
                                            }
                                        });
                            }
                        }).bind(new InetSocketAddress("127.0.0.1", 0)).syncUninterruptibly().channel();
            } catch (RuntimeException e) {
                io.shutdownGracefully(0, 1, TimeUnit.SECONDS);
                throw e;
            }
        }

        URI endpoint() {
            return URI.create("ws://127.0.0.1:" + ((InetSocketAddress) listener.localAddress()).getPort());
        }

        void hold(String text) {
            heldInput.set(text);
        }

        long submissions(String text) {
            return submissions.stream().filter(item -> item.text().equals(text)).count();
        }

        List<String> submittedTo(String thread) {
            return submissions.stream().filter(item -> item.thread().equals(thread)).map(Submission::text).toList();
        }

        void drop() {
            Channel attached = connection.getAndSet(null);
            if (attached != null) {
                attached.close().syncUninterruptibly();
            }
        }

        void completeWhileAway(String thread, String text) {
            threads.get(thread).complete(text);
        }

        Probe pauseProbe() {
            var probe = new Probe(new CompletableFuture<>(), new CompletableFuture<>());
            nextProbe.set(probe);
            return probe;
        }

        void closeWhenDisconnected() {
            connection.get().closeFuture().addListener(ignored -> Thread.startVirtualThread(this::close));
        }

        record Probe(CompletableFuture<Void> arrived, CompletableFuture<Void> release) {
        }

        CompletableFuture<JsonObject> tool(String lead, String caller, String tool, String args) {
            return CompletableFuture.supplyAsync(() -> {
                var thread = threads.get(lead);
                var bridge = caller.equals(lead)
                        ? thread.bridge
                        : extraPeers.computeIfAbsent(caller,
                                ignored -> new Bridge(thread.descriptor));
                var params = new JsonObject();
                params.addProperty("name", "atelier_" + tool);
                params.add("arguments", json(args));
                var meta = new JsonObject();
                meta.addProperty("threadId", caller);
                params.add("_meta", meta);
                var request = new JsonObject();
                request.addProperty("jsonrpc", "2.0");
                request.addProperty("id", 1);
                request.addProperty("method", "tools/call");
                request.add("params", params);
                return bridge.call(request);
            });
        }

        private void receive(Channel channel, JsonObject request) {
            if (!request.has("id") || !request.has("method")) {
                return;
            }
            var id = request.get("id");
            var params = request.getAsJsonObject("params");
            if (params == null) {
                params = new JsonObject();
            }

            String method = request.get("method").getAsString();
            String threadId = params.has("threadId") ? params.get("threadId").getAsString() : "";
            var thread = threads.get(threadId);
            switch (method) {
                case "initialize", "thread/name/set", "account/rateLimits/read" ->
                    reply(channel, id, new JsonObject());
                case "config/read" -> reply(channel, id, json("{\"config\":{\"mcp_servers\":{}}}"));
                case "account/read" -> reply(channel, id, json("""
                        {"account":{"type":"chatgpt","email":"fixture@example.invalid","planType":"plus"}}
                        """));
                case "model/list" -> reply(channel, id, json("""
                        {"data":[{"id":"fixture","model":"fixture","displayName":"Fixture","isDefault":true,
                        "defaultReasoningEffort":"medium","supportedReasoningEfforts":[]}]}
                        """));
                case "thread/start" -> {
                    int sequence = starts.incrementAndGet();
                    String name = "fixture-" + sequence;
                    thread = new ThreadState(name);
                    thread.configure(params);
                    threads.put(name, thread);
                    reply(channel, id, thread.opened(name));
                }
                case "thread/resume" -> {
                    resumes.add(threadId);
                    if (thread == null || threadId.equals(missing)) {
                        error(channel, id, -32600, "no rollout found for thread " + threadId);
                    } else {
                        thread.configure(params);
                        reply(channel, id, thread.opened(wrongResumeId.isEmpty() ? threadId : wrongResumeId));
                    }
                }
                case "thread/turns/list" -> {
                    if (thread == null) {
                        error(channel, id, -32602, "Unexpected history thread");
                    } else {
                        reply(channel, id, thread.history());
                    }
                }
                case "thread/read" -> {
                    if (thread != null) {
                        reply(channel, id, thread.opened(threadId));
                    } else {
                        proofReads.add(threadId);
                        if (!threadId.equals("fixture-child")) {
                            error(channel, id, -32000, "Timed out reading parent thread");
                        } else {
                            reply(channel, id, json("""
                                    {"thread":{"id":"fixture-child","source":{"subAgent":{"thread_spawn":{
                                    "depth":2,"parent_thread_id":"fixture-parent"}}}}}
                                    """));
                        }
                    }
                }
                case "mcpServer/tool/call" -> {
                    if (thread == null) {
                        error(channel, id, -32602, "Unexpected MCP thread");
                        return;
                    }

                    Probe probe = nextProbe.getAndSet(null);
                    tool(threadId, threadId, "context", params.getAsJsonObject("arguments").toString())
                            .whenComplete((result, failure) -> {
                                if (failure != null) {
                                    error(channel, id, -32000, "Fixture MCP call failed");
                                } else if (wrongProbe) {
                                    var contents = result.getAsJsonArray("content").get(0).getAsJsonObject();
                                    var info = json(contents.get("text").getAsString());
                                    info.addProperty("connection", "wrong-world");
                                    contents.addProperty("text", info.toString());
                                    reply(channel, id, result);
                                } else if (probe != null) {
                                    probe.arrived().complete(null);
                                    probe.release().thenRun(() -> reply(channel, id, result));
                                } else {
                                    reply(channel, id, result);
                                }
                            });
                }
                case "turn/interrupt" -> {
                    var turn = thread == null ? null : thread.interrupt(params.get("turnId").getAsString());
                    if (turn == null) {
                        error(channel, id, -32602, "Unexpected interrupt turn");
                    } else {
                        event(channel, "turn/completed", threadId, turn, null);
                        reply(channel, id, new JsonObject());
                    }
                }
                case "turn/steer" -> {
                    var input = params.getAsJsonArray("input");
                    var turn = thread == null
                            ? null
                            : thread.steer(params.get("expectedTurnId").getAsString(),
                                    input, params.get("clientUserMessageId"));
                    if (turn == null) {
                        error(channel, id, -32602, "Unexpected steering turn");
                        return;
                    }
                    String text = input.get(0).getAsJsonObject().get("text").getAsString();
                    submissions.add(new Submission(threadId, text));
                    var steered = new JsonObject();
                    steered.add("turnId", turn.get("id"));
                    reply(channel, id, steered);
                    var items = turn.getAsJsonArray("items");
                    event(channel, "item/completed", threadId, turn, items.get(items.size() - 1));
                }
                case "turn/start" -> {
                    if (thread == null) {
                        error(channel, id, -32602, "Unexpected turn thread");
                        return;
                    }
                    var input = params.getAsJsonArray("input");
                    String text = input.get(0).getAsJsonObject().get("text").getAsString();
                    var submission = new Submission(threadId, text);
                    if (rejectVerification && text.contains("[Atelier 自动验收]")) {
                        submissions.add(submission);
                        error(channel, id, -32602, "Verification request declined");
                        return;
                    }
                    var turn = thread.start(input, params.get("clientUserMessageId"));
                    submissions.add(submission);
                    var started = new JsonObject();
                    started.add("turn", turn.deepCopy());
                    reply(channel, id, started);
                    event(channel, "turn/started", threadId, turn, null);
                    event(channel, "item/completed", threadId, turn, turn.getAsJsonArray("items").get(0));
                    if (!text.equals(heldInput.get())) {
                        var complete = thread.complete("Fixture received the instruction");
                        event(channel, "item/completed", threadId, complete, complete.getAsJsonArray("items").get(1));
                        event(channel, "turn/completed", threadId, complete, null);
                    }
                }
                default -> error(channel, id, -32601, "Unsupported fixture request");
            }
        }

        private static void reply(Channel channel, JsonElement id, JsonObject result) {
            var response = new JsonObject();
            response.add("id", id);
            response.add("result", result);
            send(channel, response);
        }

        private static void error(Channel channel, JsonElement id, int code, String message) {
            var error = new JsonObject();
            error.addProperty("code", code);
            error.addProperty("message", message);
            var response = new JsonObject();
            response.add("id", id);
            response.add("error", error);
            send(channel, response);
        }

        private static void event(Channel channel, String method, String thread, JsonObject turn, JsonElement item) {
            var params = new JsonObject();
            params.addProperty("threadId", thread);
            if (item == null) {
                params.add("turn", turn);
            } else {
                params.add("turnId", turn.get("id"));
                params.add("item", item);
            }
            var notification = new JsonObject();
            notification.addProperty("method", method);
            notification.add("params", params);
            send(channel, notification);
        }

        private static void send(Channel channel, JsonObject message) {
            channel.writeAndFlush(new TextWebSocketFrame(message.toString()));
        }

        private static JsonObject json(String text) {
            return JsonParser.parseString(text).getAsJsonObject();
        }

        @Override
        public void close() {
            drop();
            threads.values().forEach(thread -> {
                if (thread.bridge != null) {
                    thread.bridge.close();
                }
            });
            extraPeers.values().forEach(Bridge::close);
            listener.close().syncUninterruptibly();
            io.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();
        }

        private record Submission(String thread, String text) {
        }

        private final class ThreadState {
            private final String id;
            private final List<JsonObject> turns = new ArrayList<>();
            private volatile Path descriptor;
            private volatile Bridge bridge;

            ThreadState(String id) {
                this.id = id;
            }

            void configure(JsonObject params) {
                var args = params.getAsJsonObject("config").getAsJsonObject("mcp_servers")
                        .getAsJsonObject("atelier").getAsJsonArray("args");
                descriptor = Path.of(args.get(2).getAsString());
                Bridge prior = bridge;
                bridge = new Bridge(descriptor);
                if (prior != null) {
                    prior.close();
                }
            }

            JsonObject opened(String name) {
                var thread = new JsonObject();
                thread.addProperty("id", name);
                thread.addProperty("cwd", cwd.toString());
                thread.addProperty("modelProvider", "openai");
                var result = new JsonObject();
                result.addProperty("model", "fixture");
                result.addProperty("modelProvider", "openai");
                result.addProperty("reasoningEffort", "medium");
                result.add("thread", thread);
                return result;
            }

            synchronized JsonObject history() {
                var page = new JsonObject();
                var data = new JsonArray();
                turns.reversed().forEach(turn -> data.add(turn.deepCopy()));
                page.add("data", data);
                return page;
            }

            private static JsonObject playerMessage(String suffix, JsonArray input, JsonElement clientId) {
                var user = new JsonObject();
                user.addProperty("id", "u-" + suffix);
                user.addProperty("type", "userMessage");
                user.add("clientUserMessageId", clientId);
                user.add("content", input.deepCopy());
                return user;
            }

            synchronized JsonObject start(JsonArray input, JsonElement clientId) {
                String suffix = id + "-" + (turns.size() + 1);
                var items = new JsonArray();
                items.add(playerMessage(suffix, input, clientId));
                var turn = new JsonObject();
                turn.addProperty("id", "turn-" + suffix);
                turn.addProperty("status", "inProgress");
                turn.add("items", items);
                turns.add(turn);
                return turn.deepCopy();
            }

            private JsonObject activeTurn(String expected) {
                if (turns.isEmpty()) {
                    return null;
                }
                var turn = turns.getLast();
                return expected.equals(turn.get("id").getAsString())
                        && "inProgress".equals(turn.get("status").getAsString()) ? turn : null;
            }

            synchronized JsonObject steer(String expected, JsonArray input, JsonElement clientId) {
                var turn = activeTurn(expected);
                if (turn == null) {
                    return null;
                }
                var items = turn.getAsJsonArray("items");
                items.add(playerMessage(expected + "-" + items.size(), input, clientId));
                return turn.deepCopy();
            }

            synchronized JsonObject interrupt(String expected) {
                var turn = activeTurn(expected);
                if (turn == null) {
                    return null;
                }
                turn.addProperty("status", "interrupted");
                return turn.deepCopy();
            }

            synchronized JsonObject complete(String text) {
                var turn = turns.getLast();
                var message = new JsonObject();
                message.addProperty("id", "a-" + turn.get("id").getAsString());
                message.addProperty("type", "agentMessage");
                message.addProperty("text", text);
                turn.getAsJsonArray("items").add(message);
                turn.addProperty("status", "completed");
                return turn.deepCopy();
            }
        }

        private static final class Bridge {
            private final Path descriptor;
            private volatile Socket socket;
            private BufferedReader input;
            private BufferedWriter output;

            Bridge(Path descriptor) {
                this.descriptor = descriptor;
            }

            synchronized JsonObject call(JsonObject request) {
                try {
                    if (socket == null) {
                        var info = json(Files.readString(descriptor));
                        var peer = new Socket();
                        socket = peer;
                        peer.connect(new InetSocketAddress("127.0.0.1", info.get("port").getAsInt()), 2000);
                        peer.setSoTimeout(8000);
                        input = new BufferedReader(
                                new InputStreamReader(peer.getInputStream(), StandardCharsets.UTF_8));
                        output = new BufferedWriter(
                                new OutputStreamWriter(peer.getOutputStream(), StandardCharsets.UTF_8));
                        output.write(info.get("token").getAsString());
                        output.newLine();
                    }
                    output.write(request.toString());
                    output.newLine();
                    output.flush();
                    String line = input.readLine();
                    if (line == null) {
                        throw new IOException("Fixture bridge closed");
                    }

                    var reply = json(line);
                    return reply.has("result") ? reply.getAsJsonObject("result") : reply;
                } catch (IOException failure) {
                    throw new UncheckedIOException(failure);
                }
            }

            void close() {
                var peer = socket;
                if (peer != null) {
                    try {
                        peer.close();
                    } catch (IOException ignored) {
                        // Closing the test socket already releases the bridge peer.
                    }
                }
            }
        }
    }
}
