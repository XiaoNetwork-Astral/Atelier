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

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import me.bluefunny.atelier.protocol.ApiOptions;
import me.bluefunny.atelier.protocol.EventStream;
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
    private static final Duration STREAM_IDLE = Duration.ofSeconds(90);
    private static final Duration STREAM_LIMIT = Duration.ofMinutes(30);
    private static final int MAX_CATALOG_BYTES = 1024 * 1024;
    private static final int MAX_ERROR_BYTES = 16 * 1024;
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
        var child = new PlanInference(token, model, vision, effort, responses, firstPacket, streamIdle, streamLimit);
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
    private final URI responses;
    private final Duration firstPacket;
    private final Duration streamIdle;
    private final Duration streamLimit;
    private final Set<CompletableFuture<JsonObject>> pending = ConcurrentHashMap.newKeySet();
    private volatile boolean closed;

    public PlanInference(Supplier<CompletableFuture<String>> token, String model, boolean vision) {
        this(token, model, vision, "");
    }

    public PlanInference(Supplier<CompletableFuture<String>> token, String model, boolean vision, String effort) {
        this(token, model, vision, effort, RESPONSES, TIMEOUT, STREAM_IDLE, STREAM_LIMIT);
    }

    PlanInference(Supplier<CompletableFuture<String>> token, String model, boolean vision, String effort,
            URI responses, Duration firstPacket, Duration streamIdle, Duration streamLimit) {
        this.responses = responses;
        this.firstPacket = firstPacket;
        this.streamIdle = streamIdle;
        this.streamLimit = streamLimit;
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
        boolean turn = purpose == Purpose.TURN;
        var progress = turn ? new LiveReply() : null;
        live = progress;
        pending.add(result);
        result.whenComplete((reply, failure) -> {
            pending.remove(result);
            if (progress != null && live == progress) {
                live = null;
            }
        });

        if (closed) {
            result.cancel(false);
            return result;
        }
        final String payload;
        boolean compact = purpose == Purpose.COMPACT;
        var codec = purpose == Purpose.SUMMARY ? ResponsesJson.forSummary(vision) : json;
        try {
            var body = compact ? codec.compact(model, history) : codec.request(model, history, turn);
            if (!compact) {
                ApiOptions.reasoning(body, effort);
            }
            payload = body.toString();
        } catch (RuntimeException malformed) {
            result.completeExceptionally(new Failure("Invalid conversation history"));
            return result;
        }

        start(result, token, compact, credential -> {
            var endpoint = compact ? URI.create(responses + "/compact") : responses;
            var request = request(endpoint, credential, compact ? "application/json" : "text/event-stream")
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8));
            if (!compact) {
                return readInference(request.build(), codec, progress, credential);
            }

            var response = http.send(request.timeout(TIMEOUT).build(), HttpResponse.BodyHandlers.ofInputStream());
            try (var body = response.body()) {
                checkStatus(response, credential);
                int limit = 16 * 1024 * 1024;
                byte[] data = body.readNBytes(limit + 1);
                if (data.length > limit) {
                    throw new Failure("Compaction response too large");
                }
                return ResponsesJson.compacted(ResponsesJson.parse(new String(data, StandardCharsets.UTF_8)));
            }
        });
        return result;
    }

    private JsonObject readInference(HttpRequest request, ResponsesJson codec, LiveReply progress,
            String credential) throws IOException, InterruptedException {
        var worker = Thread.currentThread();
        try (var deadline = new EventStream.Deadline(firstPacket, streamIdle, streamLimit,
                expired -> worker.interrupt())) {
            HttpResponse<InputStream> response;
            try {
                response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
            } catch (IOException | InterruptedException failure) {
                deadline.check();
                throw failure;
            }

            try (var body = response.body()) {
                checkStatus(response, credential);
                try {
                    JsonObject reply;
                    try {
                        reply = ResponsesEvents.read(body, codec, progress, deadline::progress, credential);
                    } catch (IOException interrupted) {
                        deadline.check();
                        throw new Failure("Responses stream was interrupted");
                    }
                    deadline.check();
                    return reply;
                } catch (Failure failure) {
                    failure.retryAfter = ModelRequests.retryAfter(response.headers(), Instant.now());
                    throw failure;
                } catch (ServiceError failure) {
                    var after = ModelRequests.retryAfter(response.headers(), Instant.now());
                    if (after.compareTo(failure.retryAfter()) > 0) {
                        throw new ServiceError(failure.getMessage(), failure.detail(), after,
                                failure.transportFailure());
                    }
                    throw failure;
                }
            }
        }
    }

    public static CompletableFuture<List<ModelChoice>> models(Supplier<CompletableFuture<String>> token) {
        var result = new CompletableFuture<List<ModelChoice>>();
        var http = SubscriptionTls.client();
        result.whenComplete((models, failure) -> http.shutdownNow());
        start(result, token, true, credential -> {
            var request = request(MODELS, credential, "application/json").timeout(TIMEOUT).GET().build();
            return readCatalog(http.send(request, HttpResponse.BodyHandlers.ofInputStream()), credential);
        });
        return result;
    }

    private static List<ModelChoice> readCatalog(HttpResponse<InputStream> response, String credential)
            throws IOException {
        try (var body = response.body()) {
            checkStatus(response, credential);
            var data = body.readNBytes(MAX_CATALOG_BYTES + 1);
            if (data.length > MAX_CATALOG_BYTES) {
                throw new Failure("ChatGPT model catalog is too large");
            }

            try {
                return ResponsesJson.catalog(new String(data, StandardCharsets.UTF_8));
            } catch (RuntimeException malformed) {
                throw new Failure("Invalid ChatGPT model catalog");
            }
        }
    }

    private static HttpRequest.Builder request(URI target, String credential, String accept) {
        return HttpRequest.newBuilder(target)
                .header("Authorization", "Bearer " + credential)
                .header("Accept", accept);
    }

    private static void checkStatus(HttpResponse<InputStream> response, String credential) {
        try {
            checkStatus(response.statusCode(), response.body(), credential);
        } catch (Failure failure) {
            failure.retryAfter = ModelRequests.retryAfter(response.headers(), Instant.now());
            throw failure;
        }
    }

    static void checkStatus(int status, InputStream body, String... secrets) {
        if (status == 200) {
            return;
        }
        JsonObject error = null;
        try {
            var data = body.readNBytes(MAX_ERROR_BYTES + 1);
            if (data.length <= MAX_ERROR_BYTES) {
                var document = ResponsesJson.parse(new String(data, StandardCharsets.UTF_8));
                if (document != null) {
                    error = ResponsesJson.object(document, "error");
                    if (error == null) {
                        error = document;
                    }
                }
            }
        } catch (IOException | RuntimeException ignored) {
            // An unreadable error body still leaves a usable HTTP status.
        }
        throw remoteFailure("HTTP " + status, status, error, secrets);
    }

    static Failure remoteFailure(String message, int status, JsonObject error, String... secrets) {
        String code = error == null ? "" : ResponsesJson.string(error, "code");
        return new Failure(message, ERROR_CODES.contains(code) ? code : null,
                ServiceError.http(status, error, secrets));
    }

    private static <T> void start(CompletableFuture<T> result, Supplier<CompletableFuture<String>> token,
            boolean boundedBody, Request<T> send) {
        if (boundedBody) {
            result.orTimeout(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
        }
        try {
            var authorization = token.get();
            if (!boundedBody) {
                authorization = authorization.copy().orTimeout(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
            }
            authorization.whenComplete((credential, unavailable) -> {
                if (result.isDone()) {
                    return;
                }
                if (unavailable != null || credential == null || credential.isBlank()) {
                    var cause = unavailable instanceof CompletionException
                            ? unavailable.getCause()
                            : unavailable;
                    if (cause instanceof TimeoutException) {
                        result.completeExceptionally(
                                new TimeoutException("Timed out waiting for ChatGPT plan authorization"));
                    } else {
                        result.completeExceptionally(cause instanceof SignIn.Failure
                                ? cause
                                : new Failure("ChatGPT plan authorization is unavailable"));
                    }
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
                    } catch (ServiceError failure) {
                        result.completeExceptionally(new ServiceError(failure.getMessage(),
                                ServiceError.clean(failure.detail(), credential), failure.retryAfter(),
                                failure.transportFailure()));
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
        private final String code;
        private final String detail;
        private Duration retryAfter = Duration.ZERO;

        @Override
        public Duration retryAfter() {
            return retryAfter;
        }

        Failure(String message) {
            this(message, null, message);
        }

        private Failure(String message, String code, String detail) {
            super(message);
            this.detail = detail;
            this.code = code;
        }

        @Override
        public String detail() {
            return detail;
        }

        private Failure redacted(String credential) {
            var safe = new Failure(getMessage(), code, ServiceError.clean(detail, credential));
            safe.retryAfter = retryAfter;
            return safe;
        }

        @Override
        public String code() {
            return code;
        }
    }
}
