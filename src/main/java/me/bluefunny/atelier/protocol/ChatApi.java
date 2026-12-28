package me.bluefunny.atelier.protocol;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import me.bluefunny.atelier.subscription.ResponsesEvents;
import me.bluefunny.atelier.subscription.ResponsesJson;

/** A single, explicitly selected provider endpoint. Credentials never enter the tool protocol. */
public final class ChatApi implements ModelConnection {
    private final URI endpoint;
    private volatile int status;

    /** 0 until the first reply, then the HTTP status or -1 on transport or decoding failure. */
    public int status() {
        return status;
    }

    public ApiProfile profile() {
        return new ApiProfile(endpoint, key, options);
    }

    private ApiOptions options;
    private ResponsesJson responses;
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

        return new ChatApi(endpoint, key, options);
    }

    public URI endpoint() {
        return endpoint;
    }

    private final String key;
    private final JsonArray tools = new JsonArray();
    private final HttpClient http;
    private volatile boolean vision;

    @Override
    public boolean vision() {
        return vision;
    }

    private long calls;
    private long inputTokens;
    private long outputTokens;

    public ChatApi(URI endpoint, String model, String key, boolean vision) {
        this(endpoint, key, ApiOptions.defaults(model, vision));
    }

    public ChatApi(URI endpoint, String key, ApiOptions options) {
        validate(endpoint, options.model());
        this.endpoint = endpoint;
        this.key = key.strip();
        http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(15))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        configure(options);
    }

    public void configure(ApiOptions settings) {
        if (closed || !pending.isEmpty() || options != null && options.format() != settings.format()) {
            throw new IllegalStateException("Cannot change provider during a request");
        }
        options = settings;
        vision = options.vision();
        detected = !settings.autoVision() && capacities.containsKey(settings.model());
        contextWindow = capacities.getOrDefault(settings.model(), 0);
    }

    private volatile boolean detected;
    private volatile int contextWindow;
    private final Map<String, Integer> capacities = new ConcurrentHashMap<>();

    @Override
    public int contextWindow() {
        return contextWindow;
    }

    @Override
    public int outputReserve() {
        return options.maxTokens() == null ? 0 : options.maxTokens();
    }

    @Override
    public boolean nativeCompaction() {
        return options.format() == ApiOptions.Format.MESSAGES || options.format() == ApiOptions.Format.RESPONSES
                && endpoint.getRawPath().endsWith("/responses");
    }

    private ToolRole role = ToolRole.LEAD;

    @Override
    public void role(ToolRole role) {
        this.role = role;
    }

    private void catalog(JsonArray messages) {
        var definitions = role.scope(ToolCatalog.direct(messages, vision));
        responses = options.format() == ApiOptions.Format.RESPONSES
                ? new ResponsesJson(vision, false, definitions)
                : null;
        tools.asList().clear();
        if (responses != null) {
            return;
        }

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
    }

    public static void validate(URI endpoint, String model) {
        if (endpoint == null || endpoint.getHost() == null || endpoint.getUserInfo() != null
                || endpoint.getFragment() != null || endpoint.getQuery() != null || model.isBlank()
                || endpoint.getPort() == 0 || endpoint.getPort() > 65535 || endpoint.getRawAuthority().endsWith(":")
                || !("https".equalsIgnoreCase(endpoint.getScheme()) || "http".equalsIgnoreCase(endpoint.getScheme()))) {
            throw new IllegalArgumentException("Provide a model and a full HTTP or HTTPS endpoint");
        }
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

    private HttpRequest request(JsonArray messages, Purpose purpose) throws InterruptedException {
        if (!detected) {
            var model = ModelImages.detect(http, endpoint, key, options);
            if (options.autoVision()) {
                vision = ModelImages.supports(model);
            }
            contextWindow = ModelChoice.contextWindow(model);
            capacities.put(options.model(), contextWindow);
            detected = true;
        }

        catalog(messages);
        var history = vision ? messages.deepCopy() : withoutImages(messages);
        boolean anthropic = options.format() == ApiOptions.Format.MESSAGES;
        var request = new JsonObject();
        if (responses != null) {
            request = responses.request(options.model(), history);
        } else if (anthropic) {
            request = MessagesApi.request(history, tools);
        } else {
            request.add("messages", history);
            request.add("tools", tools);
        }

        options.apply(request);
        boolean compact = purpose == Purpose.COMPACT;
        URI target = endpoint;
        if (purpose != Purpose.TURN) {
            request.remove("tools");
        }
        if (compact && responses != null) {
            target = URI.create(endpoint.toString() + "/compact");
            request = responses.compact(options.model(), history);
        } else if (compact && anthropic) {
            var parameter = new JsonObject();
            parameter.addProperty("type", "summarize");
            request.add("compaction", parameter);
            request.addProperty("stream", false);
        }
        var builder = HttpRequest.newBuilder(target)
                .timeout(Duration.ofSeconds(options.timeoutSeconds()))
                .header("Content-Type", "application/json")
                .header("Accept", options.stream() && !compact ? "text/event-stream" : "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(request.toString(), StandardCharsets.UTF_8));
        if (anthropic) {
            builder.header("anthropic-version", "2023-06-01");
            if (compact || MessagesApi.hasSummary(history)) {
                builder.header("anthropic-beta", "compact-2026-09-04");
            }
        }

        if (!key.isEmpty()) {
            builder.header(anthropic ? "x-api-key" : "Authorization", anthropic ? key : "Bearer " + key);
        }
        return builder.build();
    }

    @Override
    public CompletableFuture<JsonObject> complete(JsonArray messages) {
        return send(messages, Purpose.TURN);
    }

    @Override
    public CompletableFuture<JsonObject> condense(JsonArray history, boolean nativeRequest) {
        return send(history, nativeRequest ? Purpose.COMPACT : Purpose.SUMMARY);
    }

    private CompletableFuture<JsonObject> send(JsonArray messages, Purpose purpose) {
        var result = new CompletableFuture<JsonObject>();
        var progress = new LiveReply();
        live = purpose == Purpose.TURN && options.stream() ? progress : null;
        pending.add(result);
        calls++;
        var worker = Thread.ofVirtual().unstarted(() -> {
            if (result.isDone()) {
                return;
            }

            try {
                var response = http.send(request(messages, purpose), HttpResponse.BodyHandlers.ofInputStream());
                try (var body = response.body()) {
                    var answer = read(response, progress, purpose);
                    status = response.statusCode();
                    result.complete(answer);
                }
            } catch (InterruptedException cancelled) {
                Thread.currentThread().interrupt();
                result.cancel(false);
            } catch (IOException | RuntimeException error) {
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
                    String detail = "Response length limit".equals(error.getMessage())
                            ? error.getMessage()
                            : "Invalid provider response (" + error.getClass().getSimpleName() + ")";
                    result.completeExceptionally(new ServiceError("Invalid provider response", detail));
                }
            }
        });

        result.whenComplete((value, failure) -> {
            pending.remove(result);
            if (live == progress) {
                live = null;
            }

            if (failure instanceof TimeoutException) {
                status = -1;
            }
            if (result.isCancelled() || failure instanceof TimeoutException) {
                worker.interrupt();
            }
        });
        result.orTimeout(options.timeoutSeconds(), TimeUnit.SECONDS);
        if (closed) {
            result.cancel(false);
        } else {
            worker.start();
        }

        return result;
    }

    private static JsonArray withoutImages(JsonArray source) {
        var messages = source.deepCopy();
        for (int i = messages.size() - 1; i >= 0; i--) {
            var message = messages.get(i).getAsJsonObject();
            if (!message.has("content") || !message.get("content").isJsonArray()) {
                continue;
            }

            var content = message.getAsJsonArray("content");
            for (int j = content.size() - 1; j >= 0; j--) {
                var block = content.get(j);
                if (block.isJsonObject() && block.getAsJsonObject().has("type")
                        && "image_url".equals(block.getAsJsonObject().get("type").getAsString())) {
                    content.remove(j);
                }
            }

            if (content.isEmpty()) {
                messages.remove(i);
            }
        }
        return messages;
    }

    private JsonObject read(HttpResponse<InputStream> response, LiveReply progress, Purpose purpose)
            throws IOException {
        if (response.statusCode() != 200) {
            int status = response.statusCode();
            String detail = "HTTP " + status;
            try {
                byte[] data = response.body().readNBytes(65_537);
                if (data.length <= 65_536) {
                    detail = ServiceError.http(status, new String(data, StandardCharsets.UTF_8), key);
                }
            } catch (IOException ignored) {
                // A partial response still has a useful HTTP status.
            }
            throw new ServiceError("HTTP " + status, detail,
                    ModelRequests.retryAfter(response.headers(), Instant.now()), false);
        }
        if (options.stream() && purpose != Purpose.COMPACT) {
            if (responses != null) {
                return ResponsesEvents.read(response.body(), responses, null, progress, key);
            }

            return new EventStream(progress).read(response.body(), options.format() == ApiOptions.Format.MESSAGES, key);
        }
        int maxBytes = 16 * 1024 * 1024;
        byte[] body = response.body().readNBytes(maxBytes + 1);
        if (body.length > maxBytes) {
            throw new ServiceError("Response too large", "Response too large");
        }

        String raw = new String(body, StandardCharsets.UTF_8);
        if (purpose == Purpose.COMPACT) {
            var result = JsonParser.parseString(raw).getAsJsonObject();
            if (result.has("error") && !result.get("error").isJsonNull()) {
                throw new ServiceError("Provider error", ServiceError.http(200, result, key));
            }
            return responses == null ? MessagesApi.compacted(result) : ResponsesJson.compacted(result);
        }
        return readBody(raw);
    }

    private JsonObject readBody(String raw) {
        var body = JsonParser.parseString(raw).getAsJsonObject();
        if (body.has("error") && !body.get("error").isJsonNull()) {
            throw new ServiceError("Provider error", ServiceError.http(200, body, key));
        }
        if (responses != null) {
            return responses.reply(body, Map.of());
        }

        if (options.format() == ApiOptions.Format.MESSAGES) {
            return MessagesApi.reply(body);
        }
        if (body.has("usage") && body.get("usage").isJsonObject()) {
            var usage = body.getAsJsonObject("usage");
            if (usage.has("prompt_tokens") && usage.has("completion_tokens")) {
                inputTokens += usage.get("prompt_tokens").getAsLong();
                outputTokens += usage.get("completion_tokens").getAsLong();
            }
        }

        var choice = body.getAsJsonArray("choices").get(0).getAsJsonObject();
        if (choice.has("finish_reason") && "length".equals(choice.get("finish_reason").getAsString())) {
            throw new IllegalStateException("Response length limit");
        }
        return choice.getAsJsonObject("message");
    }

    @Override
    public void close() {
        closed = true;
        pending.forEach(future -> future.cancel(true));
        http.shutdownNow();
    }
}
