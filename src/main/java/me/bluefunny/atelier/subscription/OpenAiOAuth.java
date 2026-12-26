package me.bluefunny.atelier.subscription;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import com.google.gson.JsonObject;

import me.bluefunny.atelier.protocol.ServiceError;

/** The public native OAuth client communicates only with OpenAI's production auth issuer. */
final class OpenAiOAuth implements AutoCloseable {
    static final String DYNAMIC_CLIENT_ID = "dynamic_agent_client";
    private static final String AUTHORIZE = OpenAiIdentity.ISSUER + "/api/accounts/authorize";
    private static final URI TOKEN = URI.create(OpenAiIdentity.ISSUER + "/api/accounts/oauth/token");
    private static final URI REVOKE = URI.create(OpenAiIdentity.ISSUER + "/api/accounts/oauth/revoke");
    private static final URI DISCOVERY = URI.create(OpenAiIdentity.ISSUER + "/.well-known/openid-configuration");
    private static final URI JWKS = URI.create(OpenAiIdentity.ISSUER + "/.well-known/jwks.json");
    private static final String RESOURCE = "https://api.openai.com/v1";
    private static final String PLAN_SCOPE = "chatgpt.tokens.use.direct";
    private static final String REQUEST_SCOPES = "openid profile email offline_access resource.invoke " + PLAN_SCOPE;
    private static final Set<String> TERMINAL_REFRESH_ERRORS = Set.of("invalid_grant", "invalid_refresh_token",
            "token_expired", "refresh_token_expired", "refresh_token_invalidated", "refresh_token_reused");
    private static final int MAX_BODY_BYTES = 65_536;
    private static final Duration TIMEOUT = Duration.ofSeconds(15);

    private final HttpClient http;
    private final Function<HttpRequest, CompletableFuture<Reply>> transport;
    private final Set<CompletableFuture<Reply>> requests = new HashSet<>();
    private boolean closed;

    OpenAiOAuth() {
        http = SubscriptionTls.client();
        transport = this::sendHttp;
    }

    OpenAiOAuth(Function<HttpRequest, CompletableFuture<Reply>> transport) {
        http = null;
        this.transport = transport;
    }

    static URI authorize(String clientId, String hostId, URI redirect, String state, String nonce, String challenge,
            boolean requestConsent) {
        var query = new LinkedHashMap<String, String>();
        query.put("client_id", clientId);
        query.put("ext_agent_host_id", hostId);
        if (DYNAMIC_CLIENT_ID.equals(clientId)) {
            query.put("agent_name_hint", "Atelier");
        }

        query.put("response_type", "code");
        query.put("redirect_uri", redirect.toString());
        query.put("scope", REQUEST_SCOPES);
        query.put("resource", RESOURCE);
        query.put("state", state);
        query.put("nonce", nonce);
        query.put("code_challenge_method", "S256");
        query.put("code_challenge", challenge);
        if (requestConsent) {
            query.put("prompt", "consent");
        }

        return URI.create(AUTHORIZE + '?' + form(query));
    }

    CompletableFuture<Authorization> exchange(String clientId, String code, String verifier, URI redirect,
            String nonce, BooleanSupplier pending) {
        if (!pending.getAsBoolean()) {
            return CompletableFuture.failedFuture(new SignIn.Failure(SignIn.Reason.CANCELLED));
        }

        return post(TOKEN, Map.of("grant_type", "authorization_code", "client_id", clientId, "code", code,
                "code_verifier", verifier, "redirect_uri", redirect.toString(), "resource", RESOURCE))
                .thenCompose(reply -> {
                    if (!pending.getAsBoolean()) {
                        throw new SignIn.Failure(SignIn.Reason.CANCELLED);
                    }

                    JsonObject tokens = tokenResponse(reply, false, clientId, code, verifier, nonce);
                    String identity = OpenAiIdentity.string(tokens, "id_token");
                    if (identity == null || identity.isBlank()) {
                        throw new SignIn.Failure(SignIn.Reason.INVALID_IDENTITY, "Missing id_token");
                    }

                    Credentials credentials = credentials(tokens, null);
                    return get(JWKS).thenApply(keys -> new Authorization(
                            OpenAiIdentity.verify(identity, successObject(keys), clientId, nonce, Instant.now()),
                            credentials));
                });
    }

    CompletableFuture<Credentials> refresh(String clientId, Credentials previous, String nonce,
            Predicate<String> sameSubject) {
        return post(TOKEN, Map.of("grant_type", "refresh_token", "client_id", clientId,
                "refresh_token", previous.refreshToken(), "resource", RESOURCE))
                .thenCompose(reply -> {
                    var tokens = tokenResponse(reply, true, clientId, previous.refreshToken(), previous.accessToken(),
                            nonce);
                    var updated = credentials(tokens, previous);
                    if (!tokens.has("id_token")) {
                        return CompletableFuture.completedFuture(updated);
                    }

                    String identity = OpenAiIdentity.string(tokens, "id_token");
                    return get(JWKS).thenApply(keys -> {
                        var profile = OpenAiIdentity.verify(identity, successObject(keys), clientId, nonce,
                                Instant.now(), true);
                        if (!sameSubject.test(profile.subject())) {
                            throw new SignIn.Failure(SignIn.Reason.ACCOUNT_MISMATCH,
                                    "Refreshed id_token subject changed");
                        }

                        return updated;
                    });
                });
    }

    CompletableFuture<Boolean> revoke(String clientId, String refreshToken) {
        return revoke(clientId, refreshToken, 0);
    }

    private CompletableFuture<Boolean> revoke(String clientId, String refreshToken, int retries) {
        return get(DISCOVERY).thenCompose(metadata -> {
            if (metadata.status() >= 500) {
                throw new SignIn.Failure(SignIn.Reason.UNAVAILABLE);
            }
            if (metadata.status() != 200) {
                return CompletableFuture.completedFuture(false);
            }

            JsonObject config;
            try {
                config = object(metadata);
            } catch (SignIn.Failure invalid) {
                return CompletableFuture.completedFuture(false);
            }

            if (!OpenAiIdentity.ISSUER.equals(OpenAiIdentity.string(config, "issuer"))
                    || !REVOKE.toString().equals(OpenAiIdentity.string(config, "revocation_endpoint"))) {
                return CompletableFuture.completedFuture(false);
            }
            return post(REVOKE, Map.of("token", refreshToken, "token_type_hint", "refresh_token", "client_id",
                    clientId)).thenApply(reply -> {
                        if (reply.status() >= 500) {
                            throw new SignIn.Failure(SignIn.Reason.UNAVAILABLE);
                        }

                        return reply.status() == 200 && reply.body().isBlank();
                    });
        }).exceptionallyCompose(failed -> {
            if (retries >= 2 || isClosed()) {
                return CompletableFuture.completedFuture(false);
            }

            return CompletableFuture.supplyAsync(() -> null,
                    CompletableFuture.delayedExecutor(500L << retries, TimeUnit.MILLISECONDS))
                    .thenCompose(unused -> revoke(clientId, refreshToken, retries + 1));
        });
    }

    private CompletableFuture<Reply> get(URI endpoint) {
        return send(HttpRequest.newBuilder(endpoint).timeout(TIMEOUT).header("Accept", "application/json").GET()
                .build());
    }

    private CompletableFuture<Reply> post(URI endpoint, Map<String, String> values) {
        return send(HttpRequest.newBuilder(endpoint).timeout(TIMEOUT).header("Accept", "application/json")
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form(values))).build());
    }

    private CompletableFuture<Reply> send(HttpRequest request) {
        CompletableFuture<Reply> result;
        try {
            synchronized (this) {
                if (closed) {
                    return CompletableFuture.failedFuture(new SignIn.Failure(SignIn.Reason.CLOSED));
                }

                result = transport.apply(request);
                requests.add(result);
            }
        } catch (RuntimeException failed) {
            return CompletableFuture.failedFuture(new SignIn.Failure(SignIn.Reason.UNAVAILABLE));
        }

        return result.handle((reply, error) -> {
            synchronized (this) {
                requests.remove(result);
            }
            if (error != null) {
                throw isClosed()
                        ? new SignIn.Failure(SignIn.Reason.CLOSED)
                        : new SignIn.Failure(SignIn.Reason.UNAVAILABLE, ServiceError.local(error));
            }

            return reply;
        });
    }

    private static String form(Map<String, String> parameters) {
        return parameters.entrySet().stream().map(entry -> encode(entry.getKey()) + '=' + encode(entry.getValue()))
                .collect(Collectors.joining("&"));
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static JsonObject successObject(Reply reply) {
        if (reply.status() != 200) {
            throw new SignIn.Failure(SignIn.Reason.UNAVAILABLE, ServiceError.http(reply.status(), reply.body()));
        }
        return object(reply);
    }

    private static JsonObject object(Reply reply) {
        try {
            return OpenAiIdentity.parseObject(reply.body());
        } catch (IOException | RuntimeException failed) {
            throw new SignIn.Failure(SignIn.Reason.UNAVAILABLE,
                    "HTTP " + reply.status() + "  Invalid OAuth response (" + failed.getClass().getSimpleName() + ")");
        }
    }

    private static JsonObject tokenResponse(Reply reply, boolean refreshing, String... secrets) {
        if (reply.status() == 200) {
            return object(reply);
        }
        String detail = ServiceError.http(reply.status(), reply.body(), secrets);
        if (reply.status() == 400 || reply.status() == 401) {
            JsonObject response = object(reply);
            String error = OpenAiIdentity.string(response, "error");
            if (error == null && response.has("error") && response.get("error").isJsonObject()) {
                error = OpenAiIdentity.string(response.getAsJsonObject("error"), "code");
            }

            if ("invalid_client".equals(error)) {
                throw new SignIn.Failure(SignIn.Reason.INVALID_CLIENT, detail);
            }
            if (refreshing && error != null && TERMINAL_REFRESH_ERRORS.contains(error)) {
                throw new SignIn.Failure(SignIn.Reason.SIGN_IN_REQUIRED, detail);
            }
            if ("invalid_grant".equals(error)) {
                throw new SignIn.Failure(SignIn.Reason.INVALID_GRANT, detail);
            }
        }

        throw new SignIn.Failure(SignIn.Reason.UNAVAILABLE, detail);
    }

    private static Credentials credentials(JsonObject tokens, Credentials previous) {
        try {
            String accessToken = OpenAiIdentity.string(tokens, "access_token");
            String refreshToken = OpenAiIdentity.string(tokens, "refresh_token");
            String type = OpenAiIdentity.string(tokens, "token_type");
            long seconds = OpenAiIdentity.integer(tokens, "expires_in");
            String scope = OpenAiIdentity.string(tokens, "scope");
            if (scope == null && (tokens.has("scope") || previous == null)) {
                throw new IllegalArgumentException();
            }

            Set<String> scopes = scope == null
                    ? previous.scopes()
                    : Stream.of(scope.split(" +")).collect(Collectors.toUnmodifiableSet());
            if (!"Bearer".equalsIgnoreCase(type) || !tokenValue(accessToken) || seconds < 1 || seconds > 86_400
                    || (refreshToken != null && !tokenValue(refreshToken))
                    || (tokens.has("refresh_token") && refreshToken == null)
                    || (scopes.contains("offline_access") && refreshToken == null)) {
                throw new IllegalArgumentException();
            }

            Instant expiresAt = Instant.now().plusSeconds(seconds);
            return new Credentials(accessToken, refreshToken, scopes, expiresAt,
                    expiresAt.minusSeconds(Math.min(seconds / 10, 60)));
        } catch (RuntimeException invalid) {
            throw new SignIn.Failure(SignIn.Reason.UNAVAILABLE,
                    "Invalid OAuth token fields (" + invalid.getClass().getSimpleName() + ")");
        }
    }

    private static boolean tokenValue(String token) {
        return token != null && token.length() <= 32_768 && token.matches("[A-Za-z0-9._~+/-]+=*");
    }

    private CompletableFuture<Reply> sendHttp(HttpRequest request) {
        var pending = http.sendAsync(request, ignored -> new LimitedBody());
        return pending.copy().orTimeout(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS).whenComplete((result, error) -> {
            if (error != null) {
                pending.cancel(true);
            }
        }).thenApply(response -> {
            try {
                return new Reply(response.statusCode(), OpenAiIdentity.utf8(response.body()));
            } catch (IOException invalid) {
                throw new SignIn.Failure(SignIn.Reason.UNAVAILABLE);
            }
        });
    }

    @Override
    public void close() {
        List<CompletableFuture<Reply>> pending;
        synchronized (this) {
            closed = true;
            pending = List.copyOf(requests);
            requests.clear();
        }

        pending.forEach(request -> request.cancel(true));
        if (http != null) {
            http.shutdownNow();
        }
    }

    private synchronized boolean isClosed() {
        return closed;
    }

    record Reply(int status, String body) {
        @Override
        public String toString() {
            return "OAuth response [HTTP " + status + ']';
        }
    }

    record Authorization(OpenAiIdentity.Profile profile, Credentials credentials) {
        @Override
        public String toString() {
            return "OAuth authorization";
        }
    }

    record Credentials(String accessToken, String refreshToken, Set<String> scopes, Instant expiresAt,
            Instant refreshAt) {
        boolean planGranted() {
            return scopes.contains(PLAN_SCOPE) && scopes.contains("resource.invoke");
        }

        @Override
        public String toString() {
            return "OAuth credentials";
        }
    }

    private static final class LimitedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final HttpResponse.BodySubscriber<byte[]> body = HttpResponse.BodySubscribers.ofByteArray();
        private Flow.Subscription subscription;
        private int remaining = MAX_BODY_BYTES;

        @Override
        public CompletionStage<byte[]> getBody() {
            return body.getBody();
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            body.onSubscribe(subscription);
        }

        @Override
        public void onNext(List<ByteBuffer> buffers) {
            for (ByteBuffer buffer : buffers) {
                remaining -= buffer.remaining();
                if (remaining < 0) {
                    subscription.cancel();
                    body.onError(new IOException("OAuth response exceeds the size limit"));
                    return;
                }
            }

            body.onNext(buffers);
        }

        @Override
        public void onError(Throwable error) {
            body.onError(error);
        }

        @Override
        public void onComplete() {
            body.onComplete();
        }
    }
}
