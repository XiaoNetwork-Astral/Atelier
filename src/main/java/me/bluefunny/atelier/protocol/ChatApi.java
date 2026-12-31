package me.bluefunny.atelier.protocol;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.Strictness;

import me.bluefunny.atelier.subscription.ResponsesEvents;
import me.bluefunny.atelier.subscription.ResponsesJson;

/** A single, explicitly selected provider endpoint. Credentials never enter the tool protocol. */
public final class ChatApi implements ModelConnection {
    private static final Gson JSON = new GsonBuilder().setStrictness(Strictness.STRICT).create();
    private static final int MAX_RESPONSE_BYTES = 16 * 1024 * 1024;
    private static final Duration STREAM_WAIT = Duration.ofSeconds(60);

    private final URI endpoint;
    private final URI target;
    private volatile int status;

    /** 0 until the first reply, then the HTTP status or -1 on transport or decoding failure. */
    public int status() {
        return status;
    }

    public ApiProfile profile() {
        return new ApiProfile(endpoint, key, options);
    }

    private volatile ApiOptions options;
    private volatile LiveReply live;
    private final Set<CompletableFuture<JsonObject>> pending = ConcurrentHashMap
            .newKeySet();
    private volatile boolean closed;

    @Override
    public LiveReply live() {
        return live;
    }

    public ApiOptions options() {
        return options;
    }

    @Override
    public ChatApi fork() {
        if (closed) {
            throw new IllegalStateException("Connection closed");
        }

        return new ChatApi(endpoint, key, options, streamWait);
    }

    private final String key;
    private final HttpClient http;
    private final Duration streamWait;

    @Override
    public boolean vision() {
        var settings = options;
        return vision(settings, metadata.get(settings.model()));
    }

    private static boolean vision(ApiOptions settings, ModelImages.Metadata model) {
        return settings.autoVision()
                ? model != null && model.images() == ModelImages.ImageSupport.SUPPORTED
                : settings.vision();
    }

    private long calls;
    private long inputTokens;
    private long outputTokens;

    public ChatApi(URI endpoint, String model, String key, boolean vision) {
        this(endpoint, key, ApiOptions.defaults(model, vision));
    }

    public ChatApi(URI endpoint, String key, ApiOptions options) {
        this(endpoint, key, options, STREAM_WAIT);
    }

    ChatApi(URI endpoint, String key, ApiOptions options, Duration streamWait) {
        validate(endpoint, options.model());
        this.endpoint = endpoint;
        this.target = ApiProfile.requestEndpoint(endpoint, options.format());
        this.key = key.strip();
        this.streamWait = streamWait;
        http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(15))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        configure(options);
    }

    public void configure(ApiOptions settings) {
        if (closed || pending.stream().anyMatch(future -> !future.isDone())
                || options != null && options.format() != settings.format()) {
            throw new IllegalStateException("Cannot change provider during a request");
        }
        options = settings;
    }

    private final Map<String, ModelImages.Metadata> metadata = new ConcurrentHashMap<>();

    @Override
    public int contextWindow() {
        var current = metadata.get(options.model());
        return current == null ? 0 : current.contextWindow();
    }

    @Override
    public int outputReserve() {
        return options.outputLimit();
    }

    @Override
    public boolean nativeCompaction() {
        return options.format() == ApiOptions.Format.MESSAGES || options.format() == ApiOptions.Format.RESPONSES
                && target.getRawPath().endsWith("/responses");
    }

    private volatile ToolRole role = ToolRole.LEAD;

    @Override
    public void role(ToolRole role) {
        this.role = role;
    }

    private static JsonArray chatTools(JsonArray definitions) {
        var tools = new JsonArray();
        for (var tool : definitions) {
            var schema = tool.getAsJsonObject();
            String name = schema.get("name").getAsString();
            var function = new JsonObject();
            function.addProperty("name", name);
            function.add("description", schema.get("description"));
            function.add("parameters", schema.get("inputSchema"));
            var definition = new JsonObject();
            definition.addProperty("type", "function");
            definition.add("function", function);
            tools.add(definition);
        }
        return tools;
    }

    public static void validate(URI endpoint, String model) {
        if (endpoint == null || endpoint.getHost() == null || endpoint.getUserInfo() != null
                || endpoint.getFragment() != null || credentialQuery(endpoint.getRawQuery()) || model.isBlank()
                || endpoint.getPort() == 0 || endpoint.getPort() > 65535 || endpoint.getRawAuthority().endsWith(":")
                || !("https".equalsIgnoreCase(endpoint.getScheme()) || "http".equalsIgnoreCase(endpoint.getScheme()))) {
            throw new IllegalArgumentException("Provide a model and an HTTP or HTTPS endpoint");
        }
    }

    private static boolean credentialQuery(String query) {
        if (query == null) {
            return false;
        }
        for (var pair : query.split("&")) {
            int separator = pair.indexOf('=');
            if (separator > 0) {
                var name = java.net.URLDecoder.decode(pair.substring(0, separator), StandardCharsets.UTF_8);
                switch (name.toLowerCase(Locale.ROOT).replace('-', '_')) {
                    case "key", "api_key", "apikey", "token", "access_token", "authorization" -> {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /** Classify literal loopback addresses without resolving user-entered host names. */
    public static String remoteHttpDestination(URI endpoint) {
        if (endpoint == null || !"http".equalsIgnoreCase(endpoint.getScheme()) || endpoint.getHost() == null) {
            return null;
        }
        String host = endpoint.getHost().toLowerCase(Locale.ROOT);
        if (host.equals("localhost") || host.equals("localhost.") || host.matches("127(?:\\.\\d{1,3}){3}")
                || host.matches("\\[[0:]+:0*1\\]")) {
            return null;
        }

        return host + ":" + (endpoint.getPort() == -1 ? 80 : endpoint.getPort());
    }

    @Override
    public String provider() {
        return options.label() + "  " + endpoint.getHost();
    }

    public long calls() {
        return calls;
    }

    public long inputTokens() {
        return inputTokens;
    }

    public long outputTokens() {
        return outputTokens;
    }

    private record PreparedRequest(HttpRequest request, boolean stream, ResponsesJson responses, JsonArray offered) {
    }

    private PreparedRequest request(JsonArray messages, Purpose purpose, ApiOptions settings, ToolRole requestRole)
            throws InterruptedException {
        var model = metadata.get(settings.model());
        if (model == null) {
            model = probe(settings);
            if (model != null) {
                metadata.put(settings.model(), model);
            }
        }

        boolean vision = vision(settings, model);
        var format = settings.format();
        boolean anthropic = format == ApiOptions.Format.MESSAGES;
        boolean turn = purpose == Purpose.TURN;
        boolean compact = purpose == Purpose.COMPACT;
        URI requestTarget = target;
        JsonArray history = messages;
        ResponsesJson responses = null;
        JsonArray offered = null;
        JsonObject request;
        if (compact && format == ApiOptions.Format.RESPONSES) {
            requestTarget = ApiProfile.withPath(target, target.getRawPath() + "/compact");
            request = ResponsesJson.compact(settings.model(), messages, vision);
        } else {
            var definitions = turn ? requestRole.scope(ToolCatalog.direct(messages, vision)) : null;
            if (format == ApiOptions.Format.RESPONSES) {
                responses = turn
                        ? new ResponsesJson(vision, false, definitions)
                        : ResponsesJson.forSummary(vision);
                request = responses.request(messages);
            } else {
                offered = definitions;
                history = vision ? messages : withoutImages(messages);
                if (anthropic) {
                    request = MessagesApi.request(history, definitions);
                } else {
                    request = new JsonObject();
                    request.add("messages", history);
                    if (definitions != null) {
                        request.add("tools", chatTools(definitions));
                    }
                }
            }

            settings.apply(request);
            if (compact && anthropic) {
                MessagesApi.requestCompaction(request);
            }
        }
        boolean stream = settings.stream() && !compact;
        var builder = HttpRequest.newBuilder(requestTarget)
                .header("Content-Type", "application/json")
                .header("Accept", stream ? "text/event-stream" : "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(request.toString(), StandardCharsets.UTF_8));
        if (anthropic) {
            builder.header("anthropic-version", "2023-06-01");
            if (compact || MessagesApi.hasSummary(history)) {
                builder.header("anthropic-beta", MessagesApi.COMPACTION_BETA);
            }
        }

        if (!key.isEmpty()) {
            builder.header(anthropic ? "x-api-key" : "Authorization", anthropic ? key : "Bearer " + key);
        }
        return new PreparedRequest(builder.build(), stream, responses, offered);
    }

    private ModelImages.Metadata probe(ApiOptions settings) throws InterruptedException {
        if (!target.getRawPath().endsWith("/" + settings.format().path)) {
            return null;
        }

        // The catalog is optional and has its own deadline, including consumption of its body.
        var lookup = new FutureTask<>(() -> ModelImages.detect(http, target, key, settings));
        Thread.ofVirtual().start(lookup);
        try {
            return lookup.get(2, TimeUnit.SECONDS);
        } catch (ExecutionException | TimeoutException unavailable) {
            return null;
        } finally {
            lookup.cancel(true);
        }
    }

    @Override
    public CompletableFuture<JsonObject> complete(JsonArray messages) {
        return send(messages, Purpose.TURN);
    }

    @Override
    public CompletableFuture<JsonObject> condense(JsonArray history, boolean nativeRequest) {
        if (nativeRequest && !nativeCompaction()) {
            return CompletableFuture.failedFuture(new UnsupportedOperationException("Native compaction unavailable"));
        }
        return send(history, nativeRequest ? Purpose.COMPACT : Purpose.SUMMARY);
    }

    private CompletableFuture<JsonObject> send(JsonArray messages, Purpose purpose) {
        var result = new CompletableFuture<JsonObject>();
        var settings = options;
        var requestRole = role;
        var progress = purpose == Purpose.TURN && settings.stream() ? new LiveReply() : null;
        live = progress;
        pending.add(result);
        calls++;
        var worker = Thread.ofVirtual().unstarted(() -> {
            if (result.isDone()) {
                return;
            }

            try {
                var prepared = request(messages, purpose, settings, requestRole);
                if (result.isDone()) {
                    return;
                }
                var sender = Thread.currentThread();
                var received = new AtomicReference<HttpResponse<InputStream>>();
                var absolute = Duration.ofSeconds(settings.timeoutSeconds());
                Consumer<ServiceError> onExpired = expired -> {
                    if (!result.isDone()) {
                        var response = received.get();
                        if (response != null && response.statusCode() != 200) {
                            status = response.statusCode();
                            expired = httpError(response, "HTTP " + response.statusCode());
                        } else {
                            status = -1;
                        }
                        if (result.completeExceptionally(expired)) {
                            sender.interrupt();
                        }
                    }
                };
                try (var deadline = prepared.stream()
                        ? new EventStream.Deadline(streamWait, streamWait, absolute, onExpired)
                        : new EventStream.Deadline(absolute, onExpired)) {
                    var response = http.send(prepared.request(), HttpResponse.BodyHandlers.ofInputStream());
                    received.set(response);
                    try (var body = response.body()) {
                        var answer = read(response, progress, purpose, settings, prepared, deadline);
                        if (purpose != Purpose.COMPACT && prepared.responses() == null) {
                            checkAdvertisedCalls(answer, prepared.offered());
                        }
                        deadline.check();
                        status = response.statusCode();
                        result.complete(answer);
                    }
                }
            } catch (InterruptedException cancelled) {
                Thread.currentThread().interrupt();
                result.cancel(false);
            } catch (IOException | RuntimeException error) {
                if (result.isDone()) {
                    return;
                }
                String message = error.getMessage();
                status = message != null && message.matches("HTTP [0-9]{3}")
                        ? Integer.parseInt(message.substring(5))
                        : -1;
                if (error instanceof Problem problem) {
                    result.completeExceptionally(
                            new ServiceError(error.getMessage(), ServiceError.clean(problem.detail(), key),
                                    problem.retryAfter(), problem.transportFailure()));
                } else if (error instanceof UnsupportedOperationException && purpose == Purpose.COMPACT) {
                    result.completeExceptionally(new UnsupportedOperationException("Native compaction unsupported"));
                } else if (error instanceof IOException transport) {
                    result.completeExceptionally(ServiceError.transport(transport, key));
                } else {
                    result.completeExceptionally(new ServiceError("Invalid provider response",
                            "Invalid provider response (" + error.getClass().getSimpleName() + ")"));
                }
            }
        });

        result.whenComplete((value, failure) -> {
            pending.remove(result);
            if (progress != null && live == progress) {
                live = null;
            }

            if (result.isCancelled()) {
                worker.interrupt();
            }
        });
        if (closed) {
            result.cancel(false);
        } else {
            worker.start();
        }

        return result;
    }

    private static void checkAdvertisedCalls(JsonObject reply, JsonArray offered) {
        var calls = reply.get("tool_calls");
        if (calls == null || calls.isJsonNull()) {
            return;
        }

        calls : for (var call : calls.getAsJsonArray()) {
            var name = call.getAsJsonObject().getAsJsonObject("function").get("name");
            if (offered != null) {
                for (var tool : offered) {
                    if (tool.getAsJsonObject().get("name").equals(name)) {
                        continue calls;
                    }
                }
            }
            throw new ServiceError("Invalid provider response",
                    "The provider requested a tool not offered on this turn.");
        }
    }

    private static JsonArray withoutImages(JsonArray source) {
        JsonArray filtered = null;
        for (int i = 0; i < source.size(); i++) {
            var message = source.get(i).getAsJsonObject();
            var content = message.get("content");
            JsonArray text = null;
            if (content instanceof JsonArray blocks) {
                if (blocks.isEmpty()) {
                    text = blocks;
                }

                for (int j = 0; j < blocks.size(); j++) {
                    var block = blocks.get(j);
                    if (block instanceof JsonObject item && "image_url".equals(ModelChoice.text(item, "type"))) {
                        if (text == null) {
                            text = prefix(blocks, j);
                        }
                    } else if (text != null) {
                        text.add(block);
                    }
                }
            }
            if (text != null) {
                if (filtered == null) {
                    filtered = prefix(source, i);
                }
                if (!text.isEmpty()) {
                    var copy = new JsonObject();
                    message.entrySet().forEach(field -> copy.add(field.getKey(), field.getValue()));
                    copy.add("content", text);
                    filtered.add(copy);
                }
            } else if (filtered != null) {
                filtered.add(message);
            }
        }
        return filtered == null ? source : filtered;
    }

    private static JsonArray prefix(JsonArray source, int end) {
        var prefix = new JsonArray(source.size());
        for (int i = 0; i < end; i++) {
            prefix.add(source.get(i));
        }
        return prefix;
    }

    private JsonObject read(HttpResponse<InputStream> response, LiveReply progress, Purpose purpose,
            ApiOptions settings, PreparedRequest prepared, EventStream.Deadline deadline) throws IOException {
        if (response.statusCode() != 200) {
            int status = response.statusCode();
            String detail = "HTTP " + status;
            try {
                deadline.progress();
                byte[] data = response.body().readNBytes(65_537);
                if (data.length <= 65_536) {
                    detail = ServiceError.http(status, new String(data, StandardCharsets.UTF_8), key);
                }
            } catch (IOException | ServiceError ignored) {
                // A partial response still has a useful HTTP status.
            }
            throw httpError(response, detail);
        }
        boolean messages = settings.format() == ApiOptions.Format.MESSAGES;
        var responses = prepared.responses();
        if (prepared.stream()) {
            if (responses != null) {
                return ResponsesEvents.read(response.body(), responses, progress, deadline::progress, key);
            }

            return new EventStream(progress).read(response.body(), messages, deadline::progress, key);
        }

        var body = readDocument(response.body(), deadline);
        if (body.has("error") && !body.get("error").isJsonNull()) {
            throw new ServiceError("Provider error", ServiceError.http(200, body, key));
        }
        if (purpose == Purpose.COMPACT) {
            return messages ? MessagesApi.compacted(body) : ResponsesJson.compacted(body);
        }
        if (responses != null) {
            return responses.reply(body, Map.of());
        }
        return messages ? MessagesApi.reply(body) : chatReply(body);
    }

    private static ServiceError httpError(HttpResponse<?> response, String detail) {
        return new ServiceError("HTTP " + response.statusCode(), detail,
                ModelRequests.retryAfter(response.headers(), Instant.now()), false);
    }

    private static JsonObject readDocument(InputStream input, EventStream.Deadline deadline) throws IOException {
        byte[] bytes = input.readNBytes(MAX_RESPONSE_BYTES + 1);
        deadline.check();
        if (bytes.length > MAX_RESPONSE_BYTES) {
            throw new ServiceError("Response too large", "JSON response exceeds its byte limit");
        }
        final String raw;
        try {
            raw = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException malformed) {
            throw new ServiceError("Invalid provider response", "Provider response is not UTF-8");
        }
        if (raw.stripLeading().startsWith("<")) {
            throw new ServiceError("Invalid provider response", "Expected JSON, received a markup page");
        }
        var body = JSON.fromJson(raw, JsonObject.class);
        if (body == null) {
            throw new IllegalArgumentException("Missing provider response");
        }
        return body;
    }

    private JsonObject chatReply(JsonObject body) {
        var choices = body.getAsJsonArray("choices");
        if (body.has("object") && !"chat.completion".equals(ModelChoice.text(body, "object")) || choices.size() != 1) {
            throw new IllegalArgumentException("Expected one chat choice");
        }
        var choice = choices.get(0).getAsJsonObject();
        String stop = ModelChoice.text(choice, "finish_reason");
        if ("length".equals(stop)) {
            throw new ServiceError("Response length limit", stop);
        }
        if ("content_filter".equals(stop) || "refusal".equals(stop)) {
            throw new ServiceError("Provider refused the request", stop);
        }

        var message = choice.getAsJsonObject("message");
        if (choice.has("delta") || !"assistant".equals(ModelChoice.text(message, "role"))
                || message.has("function_call") && !message.get("function_call").isJsonNull()) {
            throw new IllegalArgumentException("Invalid assistant message");
        }
        var calls = message.get("tool_calls");
        String refusal = ModelChoice.text(message, "refusal");
        if (calls != null && !calls.isJsonNull() && !calls.getAsJsonArray().isEmpty()) {
            if (!"tool_calls".equals(stop) || message.has("refusal") && !message.get("refusal").isJsonNull()
                    && !isEmptyString(message, "refusal")) {
                throw new IllegalArgumentException("Missing tool boundary");
            }
            var ids = new HashSet<String>();
            for (var entry : calls.getAsJsonArray()) {
                var call = entry.getAsJsonObject();
                var function = call.getAsJsonObject("function");
                String id = ModelChoice.text(call, "id");
                if (!"function".equals(ModelChoice.text(call, "type")) || id.isEmpty() || !ids.add(id)
                        || ModelChoice.text(function, "name").isEmpty()
                        || JSON.fromJson(ModelChoice.text(function, "arguments"), JsonObject.class) == null) {
                    throw new IllegalArgumentException("Invalid chat tool call");
                }
            }
        } else {
            if (!stop.isEmpty() && !"stop".equals(stop)) {
                throw new IllegalArgumentException("Incomplete chat message");
            }
            if (ModelChoice.text(message, "content").isEmpty()) {
                if (refusal.isEmpty()) {
                    throw new IllegalArgumentException("Missing chat content");
                }
                message.addProperty("content", message.get("refusal").getAsString());
            }
        }
        if (body.has("usage") && body.get("usage").isJsonObject()) {
            var usage = body.getAsJsonObject("usage");
            if (usage.has("prompt_tokens") && usage.has("completion_tokens")) {
                inputTokens += usage.get("prompt_tokens").getAsLong();
                outputTokens += usage.get("completion_tokens").getAsLong();
            }
        }

        return message;
    }

    private static boolean isEmptyString(JsonObject source, String key) {
        var field = source.get(key);
        return field.isJsonPrimitive() && field.getAsJsonPrimitive().isString() && field.getAsString().isEmpty();
    }

    @Override
    public void close() {
        closed = true;
        pending.forEach(future -> future.cancel(true));
        http.shutdownNow();
    }
}
