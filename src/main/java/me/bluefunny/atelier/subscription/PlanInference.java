package me.bluefunny.atelier.subscription;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import me.bluefunny.atelier.protocol.ApiOptions;
import me.bluefunny.atelier.protocol.LiveReply;
import me.bluefunny.atelier.protocol.ModelChoice;
import me.bluefunny.atelier.protocol.ModelConnection;
import me.bluefunny.atelier.protocol.ModelRequests;
import me.bluefunny.atelier.protocol.ServiceError;
import me.bluefunny.atelier.protocol.ToolCatalog;
import me.bluefunny.atelier.protocol.ToolRole;

/** Calls OpenAI with the selected account's ChatGPT plan credential. */
public final class PlanInference implements ModelConnection {
    private static final URI RESPONSES = URI.create("https://api.openai.com/v1/responses");
    private static final URI MODELS = URI.create("https://api.openai.com/v1/models");
    private static final Duration TIMEOUT = Duration.ofMinutes(3);
    private static final int MAX_CATALOG_BYTES = 1024 * 1024;
    private static final int MAX_ERROR_BYTES = 16 * 1024;
    private static final Pattern REQUEST_ID = Pattern.compile("req_[A-Za-z0-9_-]{1,96}");
    private static final Pattern ERROR_PARAMETER = Pattern.compile(
            "(?:model|input|tools|tool_choice|reasoning|service_tier|include|store|stream|instructions"
                    + "|parallel_tool_calls|max_output_tokens|previous_response_id)"
                    + "(?:\\[\\d{1,6}\\]|\\.(?:content|type|tools|detail|name|namespace|parameters|strict"
                    + "|execution|effort|image_url|role|defer_loading|file_id|file_data))*");
    private static final Set<String> ERROR_CODES = Set.of(
            "subscription_sharing_user_not_eligible", "subscription_sharing_usage_limit_exceeded",
            "subscription_sharing_usage_unavailable", "subscription_sharing_unsupported_capability",
            "subscription_sharing_route_not_supported", "subscription_sharing_invalid_user",
            "subscription_sharing_user_unavailable", "chatpass_v2_scope_not_authorized",
            "chatpass_v2_invalid_authorization_context", "server_error", "rate_limit_exceeded",
            "invalid_request_error", "invalid_api_key", "context_length_exceeded", "model_not_found");

    private final Supplier<CompletableFuture<String>> token;
    private String model;
    private String effort;
    private boolean vision;
    private volatile LiveReply live;
    private List<ModelChoice> catalog = List.of();

    public void catalog(List<ModelChoice> models) {
        catalog = List.copyOf(models);
    }

    @Override
    public int contextWindow() {
        return catalog.stream().filter(item -> item.id().equals(model)).findFirst()
                .map(ModelChoice::contextWindow).orElse(0);
    }

    @Override
    public boolean nativeCompaction() {
        return true;
    }

    public void configure(String model, String effort, boolean vision) {
        if (!pending.isEmpty() || closed) {
            throw new IllegalStateException("Model is busy");
        }
        this.model = model;
        this.effort = effort;
        this.vision = vision;
        this.json = definitions();
    }

    public String model() {
        return model;
    }

    @Override
    public PlanInference fork() {
        var child = new PlanInference(token, model, vision, effort);
        child.catalog(catalog);
        return child;
    }

    public String effort() {
        return effort;
    }

    @Override
    public boolean vision() {
        return vision;
    }

    @Override
    public LiveReply live() {
        return live;
    }

    private ResponsesJson json;
    private ToolRole role = ToolRole.LEAD;

    @Override
    public void role(ToolRole role) {
        this.role = role;
        this.json = definitions();
    }

    private ResponsesJson definitions() {
        return new ResponsesJson(vision, true, role.scope(ToolCatalog.direct(null, vision)));
    }

    private final HttpClient http;
    private final Set<CompletableFuture<JsonObject>> pending = ConcurrentHashMap.newKeySet();
    private volatile boolean closed;

    public PlanInference(Supplier<CompletableFuture<String>> token, String model, boolean vision) {
        this(token, model, vision, "");
    }

    public PlanInference(Supplier<CompletableFuture<String>> token, String model, boolean vision, String effort) {
        this.effort = effort;
        this.vision = vision;
        this.token = Objects.requireNonNull(token);
        this.model = Objects.requireNonNull(model).strip();
        if (this.model.isEmpty()) {
            throw new IllegalArgumentException("Select a ChatGPT model");
        }

        json = definitions();
        http = SubscriptionTls.client();
    }

    @Override
    public String provider() {
        return "ChatGPT  " + model + (effort.isEmpty() ? "" : "  " + effort);
    }

    @Override
    public CompletableFuture<JsonObject> complete(JsonArray history) {
        return send(history, Purpose.TURN);
    }

    @Override
    public CompletableFuture<JsonObject> condense(JsonArray history, boolean nativeRequest) {
        return send(history, nativeRequest ? Purpose.COMPACT : Purpose.SUMMARY);
    }

    private CompletableFuture<JsonObject> send(JsonArray history, Purpose purpose) {
        var result = new CompletableFuture<JsonObject>();
        var progress = new LiveReply();
        live = purpose == Purpose.TURN ? progress : null;
        pending.add(result);
        result.whenComplete((reply, failure) -> {
            pending.remove(result);
            if (live == progress) {
                live = null;
            }
        });

        if (closed) {
            result.cancel(false);
            return result;
        }
        final String payload;
        boolean compact = purpose == Purpose.COMPACT;
        try {
            var body = compact ? json.compact(model, history) : json.request(model, history);
            if (!compact) {
                ApiOptions.reasoning(body, effort);
            }
            if (purpose != Purpose.TURN) {
                body.remove("tools");
            }
            payload = body.toString();
        } catch (RuntimeException malformed) {
            result.completeExceptionally(new Failure("Invalid conversation history"));
            return result;
        }

        start(result, token, credential -> {
            var endpoint = compact ? URI.create(RESPONSES + "/compact") : RESPONSES;
            var request = request(endpoint, credential, compact ? "application/json" : "text/event-stream")
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
                    .build();
            var response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
            try (var body = response.body()) {
                String id = requestId(response, credential);
                try {
                    checkStatus(response.statusCode(), body, id, credential);
                } catch (Failure failure) {
                    failure.retryAfter = ModelRequests.retryAfter(response.headers(), Instant.now());
                    throw failure;
                }
                if (compact) {
                    int limit = 16 * 1024 * 1024;
                    byte[] data = body.readNBytes(limit + 1);
                    if (data.length > limit) {
                        throw responseFailure("Compaction response too large", 200, id);
                    }
                    try {
                        return ResponsesJson.compacted(ResponsesJson.parse(new String(data, StandardCharsets.UTF_8)));
                    } catch (UnsupportedOperationException unsupported) {
                        throw new UnsupportedOperationException("Missing compacted window");
                    }
                }
                String contentType = response.headers().firstValue("Content-Type").orElse("");
                if (!"text/event-stream".equalsIgnoreCase(contentType.split(";", 2)[0].strip())) {
                    throw responseFailure("Unexpected Responses content type", 200, id);
                }

                try {
                    return ResponsesEvents.read(body, json, id, progress, credential);
                } catch (IOException interrupted) {
                    throw responseFailure("Responses stream was interrupted", 200, id);
                }
            }
        });
        return result;
    }

    public static CompletableFuture<List<ModelChoice>> models(Supplier<CompletableFuture<String>> token) {
        var result = new CompletableFuture<List<ModelChoice>>();
        var http = SubscriptionTls.client();
        result.whenComplete((models, failure) -> http.shutdownNow());
        start(result, token, credential -> {
            var request = request(MODELS, credential, "application/json").GET().build();
            var response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
            try (var body = response.body()) {
                String id = requestId(response, credential);
                try {
                    checkStatus(response.statusCode(), body, id, credential);
                } catch (Failure failure) {
                    failure.retryAfter = ModelRequests.retryAfter(response.headers(), Instant.now());
                    throw failure;
                }
                var data = body.readNBytes(MAX_CATALOG_BYTES + 1);
                if (data.length > MAX_CATALOG_BYTES) {
                    throw responseFailure("ChatGPT model catalog is too large", 200, id);
                }

                try {
                    return ResponsesJson.catalog(new String(data, StandardCharsets.UTF_8));
                } catch (RuntimeException malformed) {
                    throw responseFailure("Invalid ChatGPT model catalog", 200, id);
                }
            }
        });
        return result;
    }

    private static HttpRequest.Builder request(URI target, String credential, String accept) {
        return HttpRequest.newBuilder(target)
                .timeout(TIMEOUT)
                .header("Authorization", "Bearer " + credential)
                .header("Accept", accept);
    }

    private static String requestId(HttpResponse<InputStream> response, String credential) {
        return response.headers().firstValue("x-request-id")
                .filter(id -> REQUEST_ID.matcher(id).matches() && !id.contains(credential))
                .orElse(null);
    }

    static void checkStatus(int status, InputStream body, String requestId, String... secrets) {
        if (status == 200) {
            return;
        }
        JsonObject error = null;
        String shape = "unknown";
        try {
            var data = body.readNBytes(MAX_ERROR_BYTES + 1);
            if (data.length <= MAX_ERROR_BYTES) {
                var document = ResponsesJson.parse(new String(data, StandardCharsets.UTF_8));
                if (document != null) {
                    error = ResponsesJson.object(document, "error");
                    if (error != null) {
                        shape = "error";
                    } else {
                        if (document.has("detail")) {
                            shape = "detail";
                        }

                        error = document;
                    }
                }
            }
        } catch (IOException | RuntimeException ignored) {
            // An unreadable error body still leaves a usable HTTP status.
        }
        throw remoteFailure("HTTP " + status, status, error, requestId, shape, secrets);
    }

    static Failure remoteFailure(String message, int status, JsonObject error, String requestId, String bodyShape,
            String... secrets) {
        String code = error == null ? "" : ResponsesJson.string(error, "code");
        String param = error == null ? "" : ResponsesJson.string(error, "param");
        return new Failure(message, status, ERROR_CODES.contains(code) ? code : null,
                param.length() <= 128 && ERROR_PARAMETER.matcher(param).matches() ? param : null, requestId, bodyShape,
                ServiceError.http(status, error, secrets));
    }

    static Failure responseFailure(String message, int status, String requestId) {
        return new Failure(message, status, null, null, requestId, null);
    }

    private static <T> void start(CompletableFuture<T> result, Supplier<CompletableFuture<String>> token,
            Request<T> send) {
        // The HTTP request timeout can expire before streaming starts. Bound body consumption too.
        result.orTimeout(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
        try {
            token.get().whenComplete((credential, unavailable) -> {
                if (result.isDone()) {
                    return;
                }
                if (unavailable != null || credential == null || credential.isBlank()) {
                    var cause = unavailable instanceof CompletionException
                            ? unavailable.getCause()
                            : unavailable;
                    result.completeExceptionally(cause instanceof SignIn.Failure
                            ? cause
                            : new Failure("ChatGPT plan authorization is unavailable"));
                    return;
                }

                var worker = Thread.ofVirtual().unstarted(() -> {
                    if (result.isDone()) {
                        return;
                    }
                    try {
                        result.complete(send.run(credential));
                    } catch (Failure failure) {
                        result.completeExceptionally(failure.redacted(credential));
                    } catch (UnsupportedOperationException unsupported) {
                        result.completeExceptionally(new UnsupportedOperationException("Unsupported plan operation"));
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        result.completeExceptionally(new Failure("ChatGPT plan request was interrupted"));
                    } catch (IOException | RuntimeException failure) {
                        // Do not chain transport or JSON exceptions, which may contain credentials or payloads.
                        result.completeExceptionally(failure instanceof IOException transport
                                ? ServiceError.transport(transport, credential)
                                : new Failure("ChatGPT plan request failed"));
                    }
                });
                result.whenComplete((value, failure) -> {
                    if (result.isCancelled() || failure instanceof TimeoutException) {
                        worker.interrupt();
                    }
                });

                worker.start();
            });
        } catch (RuntimeException unavailable) {
            result.completeExceptionally(new Failure("ChatGPT plan authorization is unavailable"));
        }
    }

    @Override
    public void close() {
        closed = true;
        pending.forEach(result -> result.cancel(true));
        http.shutdownNow();
    }

    @FunctionalInterface
    private interface Request<T> {
        T run(String credential) throws IOException, InterruptedException;
    }

    /** Diagnostic fields are limited to recognized protocol values. */
    public static final class Failure extends IllegalStateException implements Problem {
        private final int statusCode;
        private final String code;
        private final String parameter;
        private final String requestId;
        private final String bodyShape;
        private final String detail;
        private Duration retryAfter = Duration.ZERO;

        @Override
        public Duration retryAfter() {
            return retryAfter;
        }

        private Failure(String message) {
            this(message, 0, null, null, null, null);
        }

        private Failure(String message, int statusCode, String code, String parameter, String requestId,
                String bodyShape) {
            this(message, statusCode, code, parameter, requestId, bodyShape, message);
        }

        private Failure(String message, int statusCode, String code, String parameter, String requestId,
                String bodyShape, String detail) {
            super(message);
            this.detail = detail;
            this.statusCode = statusCode;
            this.code = code;
            this.parameter = parameter;
            this.requestId = requestId;
            this.bodyShape = bodyShape;
        }

        @Override
        public String detail() {
            return detail;
        }

        private Failure redacted(String credential) {
            var safe = new Failure(getMessage(), statusCode, code, parameter, requestId, bodyShape,
                    ServiceError.clean(detail, credential));
            safe.retryAfter = retryAfter;
            return safe;
        }

        public int statusCode() {
            return statusCode;
        }

        @Override
        public String code() {
            return code;
        }

        public String parameter() {
            return parameter;
        }

        public String requestId() {
            return requestId;
        }

        public String bodyShape() {
            return bodyShape;
        }

        public boolean requiresSignIn() {
            return statusCode == 401 || "subscription_sharing_invalid_user".equals(code)
                    || "chatpass_v2_scope_not_authorized".equals(code)
                    || "chatpass_v2_invalid_authorization_context".equals(code);
        }
    }
}
