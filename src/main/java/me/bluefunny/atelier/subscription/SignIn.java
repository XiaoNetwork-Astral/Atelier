package me.bluefunny.atelier.subscription;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import me.bluefunny.atelier.protocol.ModelConnection;
import me.bluefunny.atelier.protocol.ServiceError;
import me.bluefunny.atelier.subscription.SignInPage.Result;

/** User-initiated Sign in with ChatGPT for the local game client. */
public final class SignIn implements AutoCloseable {
    private static final String CALLBACK_PATH = "/auth/callback";
    private static final SecureRandom RANDOM = new SecureRandom();

    private final SubscriptionRegistrations registrations;
    private final OpenAiOAuth oauth;
    private final Clock clock;
    private final Duration timeout;
    private final ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(1, task -> {
        var thread = new Thread(task, "Atelier ChatGPT sign-in timeout");
        thread.setDaemon(true);
        return thread;
    });

    private final java.util.Set<Pending> listeners = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private Pending pending;
    private Session active;
    private CompletableFuture<Boolean> ending;
    private String retryClientId;
    private boolean closed;

    /**
     * @param privateDirectory
     *            the dedicated directory in this user's local application data
     */
    public SignIn(Path privateDirectory) {
        this(privateDirectory, new OpenAiOAuth(), Clock.systemUTC(), Duration.ofMinutes(10));
    }

    SignIn(Path privateDirectory, OpenAiOAuth oauth, Clock clock, Duration timeout) {
        this.registrations = new SubscriptionRegistrations(privateDirectory);
        this.oauth = oauth;
        this.clock = clock;
        this.timeout = timeout;
        timer.setRemoveOnCancelPolicy(true);
    }

    public List<Account> accounts() {
        return registrations.accounts().stream().map(SubscriptionRegistrations.Registration::account).toList();
    }

    /** Starts the loopback listener. The caller may then open the returned URI in the system browser. */
    public Attempt begin(String accountId, boolean requestConsent) {
        return begin(accountId, requestConsent, false);
    }

    public synchronized Attempt beginPreferred(boolean chinese) {
        var saved = registrations.accounts();
        return begin(saved.isEmpty() ? null : saved.getLast().account().id(), false, chinese);
    }

    public synchronized Attempt begin(String accountId, boolean requestConsent, boolean chinese) {
        if (closed) {
            throw new Failure(Reason.CLOSED);
        }
        if (pending != null || ending != null) {
            throw new Failure(Reason.BUSY);
        }
        if (active != null && !active.account.id().equals(accountId))
            throw new Failure(Reason.ACCOUNT_MISMATCH);
        var selected = accountId == null
                ? null
                : registrations.accounts().stream()
                        .filter(registration -> registration.account().id().equals(accountId))
                        .findFirst().orElseThrow(() -> new Failure(Reason.ACCOUNT_MISMATCH));
        String hostId = registrations.hostId();
        String clientId = selected == null ? retryClientId : selected.clientId();
        try {
            InetAddress loopback = InetAddress.getByAddress(new byte[]{127, 0, 0, 1});
            HttpServer server = HttpServer.create(new InetSocketAddress(loopback, 0), 4);
            var attempt = new Pending(server, selected, hostId, clientId, chinese);
            listeners.add(attempt);
            pending = attempt;
            try {
                URI authorize = OpenAiOAuth.authorize(clientId == null ? OpenAiOAuth.DYNAMIC_CLIENT_ID : clientId,
                        hostId, attempt.redirect, attempt.state, attempt.nonce,
                        OpenAiIdentity.base64(OpenAiIdentity.sha256(attempt.verifier)), requestConsent);
                server.createContext(CALLBACK_PATH, exchange -> receive(attempt, exchange));
                server.createContext(attempt.resultPath, exchange -> result(attempt, exchange));
                server.start();
                attempt.timeout = timer.schedule(() -> fail(attempt, new Failure(Reason.TIMEOUT)), timeout.toMillis(),
                        TimeUnit.MILLISECONDS);
                retryClientId = null;
                return new Attempt(authorize, attempt.completion.copy());
            } catch (RuntimeException failed) {
                pending = null;
                attempt.stopListener();
                throw new Failure(Reason.LOOPBACK_UNAVAILABLE, ServiceError.local(failed));
            }
        } catch (IOException failed) {
            throw new Failure(Reason.LOOPBACK_UNAVAILABLE, ServiceError.local(failed));
        }
    }

    public void cancel() {
        Pending attempt;
        synchronized (this) {
            attempt = pending;
            pending = null;
            retryClientId = null;
        }
        cancel(attempt);
    }

    public synchronized Account activeAccount() {
        return active == null ? null : active.account;
    }

    public synchronized boolean hasPlanAccess() {
        if (active == null || active.credentials == null || active.disabled != null
                || !active.credentials.planGranted()) {
            return false;
        }
        return active.credentials.refreshToken() != null || active.credentials.expiresAt().isAfter(clock.instant());
    }

    /** True only when the verified grant lacks ChatGPT plan usage permission. */
    public synchronized boolean needsPlanConsent() {
        return active != null && active.credentials != null && !active.credentials.planGranted();
    }

    /** Captures the selected session so existing model requests cannot silently switch accounts. */
    public synchronized Supplier<CompletableFuture<String>> tokenSupplier() {
        Session selected = active;
        return () -> accessToken(selected);
    }

    public synchronized CompletableFuture<String> accessToken() {
        return accessToken(active);
    }

    private synchronized CompletableFuture<String> accessToken(Session session) {
        if (closed) {
            return CompletableFuture.failedFuture(new Failure(Reason.CLOSED));
        }
        if (session == null || session != active || session.credentials == null) {
            return CompletableFuture.failedFuture(new Failure(Reason.SIGN_IN_REQUIRED));
        }
        if (session.disabled != null) {
            return CompletableFuture.failedFuture(new Failure(session.disabled));
        }
        var credentials = session.credentials;
        if (!credentials.planGranted()) {
            return CompletableFuture.failedFuture(new Failure(Reason.PLAN_REQUIRED));
        }
        var now = clock.instant();
        if (now.isBefore(credentials.refreshAt())
                || (credentials.refreshToken() == null && now.isBefore(credentials.expiresAt()))) {
            return CompletableFuture.completedFuture(credentials.accessToken());
        }
        if (credentials.refreshToken() == null) {
            session.credentials = null;
            return CompletableFuture.failedFuture(new Failure(Reason.SIGN_IN_REQUIRED));
        }
        var refresh = session.refresh == null ? startRefresh(session, credentials) : session.refresh;
        return refresh.thenApply(updated -> {
            synchronized (this) {
                if (session != active || session.credentials == null || !updated.expiresAt().isAfter(clock.instant())) {
                    throw new Failure(Reason.SIGN_IN_REQUIRED);
                }
                if (!updated.planGranted()) {
                    throw new Failure(Reason.PLAN_REQUIRED);
                }
                return updated.accessToken();
            }
        });
    }

    private CompletableFuture<OpenAiOAuth.Credentials> startRefresh(Session session, OpenAiOAuth.Credentials previous) {
        var completion = new CompletableFuture<OpenAiOAuth.Credentials>();
        session.refresh = completion;
        oauth.refresh(session.registration.clientId(), previous, session.nonce,
                subject -> session.registration.matches(session.hostId, subject)).whenComplete((updated, error) -> {
                    Failure failure = error == null ? null : safeFailure(error);
                    synchronized (this) {
                        if (session == active || session.revoking) {
                            if (failure == null) {
                                session.credentials = updated;
                            } else if (failure.reason() == Reason.SIGN_IN_REQUIRED) {
                                session.credentials = null;
                            } else if (failure.reason() == Reason.INVALID_CLIENT
                                    || failure.reason() == Reason.INVALID_IDENTITY
                                    || failure.reason() == Reason.ACCOUNT_MISMATCH) {
                                session.disabled = failure.reason();
                            }
                        }
                        session.refresh = null;
                    }
                    if (failure == null) {
                        completion.complete(updated);
                    } else {
                        completion.completeExceptionally(failure);
                    }
                });
        return completion;
    }

    /** Stops using the current session. False means remote revocation was not confirmed. */
    public CompletableFuture<Boolean> signOut() {
        Pending attempt;
        Session session;
        CompletableFuture<OpenAiOAuth.Credentials> refresh;
        CompletableFuture<Boolean> completion;
        synchronized (this) {
            if (closed) {
                return CompletableFuture.completedFuture(false);
            }
            if (ending != null) {
                return ending.copy();
            }
            attempt = pending;
            pending = null;
            retryClientId = null;
            session = active;
            active = null;
            refresh = session == null ? null : session.refresh;
            completion = new CompletableFuture<>();
            ending = completion;
            if (session != null) {
                session.revoking = true;
            }
        }
        cancel(attempt);
        var ready = refresh == null
                ? CompletableFuture.completedFuture(null)
                : refresh.handle((updated, error) -> null);
        ready.thenCompose(ignored -> revoke(session)).whenComplete((confirmed, error) -> {
            boolean revoked;
            synchronized (this) {
                ending = null;
                revoked = !closed && error == null && Boolean.TRUE.equals(confirmed);
            }
            completion.complete(revoked);
        });
        return completion.copy();
    }

    private CompletableFuture<Boolean> revoke(Session session) {
        if (session == null) {
            return CompletableFuture.completedFuture(true);
        }
        String refreshToken;
        synchronized (this) {
            refreshToken = session.credentials == null ? null : session.credentials.refreshToken();
            session.credentials = null;
            session.revoking = false;
        }
        return refreshToken == null
                ? CompletableFuture.completedFuture(true)
                : oauth.revoke(session.registration.clientId(), refreshToken);
    }

    private static boolean valid(Pending attempt, HttpExchange exchange, String path) {
        return "GET".equals(exchange.getRequestMethod())
                && path.equals(exchange.getRequestURI().getRawPath())
                && exchange.getRequestURI().getRawAuthority() == null
                && List.of(attempt.redirect.getAuthority()).equals(exchange.getRequestHeaders().get("Host"));
    }

    private void result(Pending attempt, HttpExchange exchange) throws IOException {
        try (exchange) {
            if (!valid(attempt, exchange, attempt.resultPath) || exchange.getRequestURI().getRawQuery() != null) {
                exchange.sendResponseHeaders(400, -1);
                return;
            }
            SignInPage.status(exchange, attempt.result, attempt.chinese);
        }
    }

    private void receive(Pending attempt, HttpExchange exchange) {
        Map<String, String> parameters = null;
        try (exchange) {
            if (!valid(attempt, exchange, CALLBACK_PATH)) {
                SignInPage.page(exchange, false, attempt.chinese, "", randomValue(18));
                return;
            }
            Map<String, String> query = query(exchange.getRequestURI().getRawQuery());
            if (!OpenAiIdentity.constantTimeEquals(attempt.state, query.get("state")) || !claim(attempt)) {
                SignInPage.page(exchange, false, attempt.chinese, "", randomValue(18));
                return;
            }
            parameters = query;
            SignInPage.page(exchange, true, attempt.chinese, attempt.resultPath, randomValue(18));
        } catch (IOException | RuntimeException ignored) {
            // A closed browser window does not invalidate an already authenticated callback.
        }
        if (parameters != null) {
            Map<String, String> accepted = parameters;
            CompletableFuture.runAsync(() -> exchange(attempt, accepted));
        }
    }

    private synchronized boolean claim(Pending attempt) {
        if (pending != attempt || attempt.callbackReceived) {
            return false;
        }
        attempt.callbackReceived = true;
        return true;
    }

    private void exchange(Pending attempt, Map<String, String> query) {
        if (!isPending(attempt)) {
            return;
        }
        if (query.containsKey("iss") && !OpenAiIdentity.ISSUER.equals(query.get("iss"))) {
            fail(attempt, new Failure(Reason.INVALID_CALLBACK, "Invalid OAuth callback issuer (iss)"));
            return;
        }
        if (query.containsKey("error")) {
            var reason = "access_denied".equals(query.get("error")) ? Reason.DECLINED : Reason.INVALID_CALLBACK;
            String detail = ServiceError.fields(query.get("error"), query.get("error_description"),
                    attempt.state, attempt.verifier, attempt.nonce, query.get("code"), query.get("client_id")).strip();
            fail(attempt, new Failure(reason, detail));
            return;
        }
        String clientId = query.get("client_id");
        if (clientId == null) {
            clientId = attempt.clientId;
        }
        String code = query.get("code");
        if (!SubscriptionRegistrations.issuedClientId(clientId) || code == null || !code.matches("[!-~]{1,4096}")
                || (attempt.clientId != null && !attempt.clientId.equals(clientId))) {
            fail(attempt, new Failure(Reason.INVALID_CALLBACK));
            return;
        }
        String issuedClientId = clientId;
        oauth.exchange(issuedClientId, code, attempt.verifier, attempt.redirect, attempt.nonce,
                () -> isPending(attempt))
                .whenComplete((authorization, error) -> {
                    if (error != null) {
                        Failure failure = safeFailure(error);
                        fail(attempt, failure, failure.reason() == Reason.INVALID_GRANT && attempt.selected == null
                                ? issuedClientId
                                : null);
                    } else {
                        accept(attempt, issuedClientId, authorization);
                    }
                });
    }

    private synchronized boolean isPending(Pending attempt) {
        return pending == attempt;
    }

    private void accept(Pending attempt, String clientId, OpenAiOAuth.Authorization authorization) {
        Account account;
        try {
            synchronized (this) {
                if (pending != attempt) {
                    return;
                }
                if (attempt.selected != null
                        && !attempt.selected.matches(attempt.hostId, authorization.profile().subject())) {
                    throw new Failure(Reason.ACCOUNT_MISMATCH);
                }
                var registration = registrations.register(attempt.hostId, clientId, authorization.profile().subject());
                if (active != null) {
                    active.credentials = null;
                }
                account = registration.account();
                var name = authorization.profile().displayName();
                if (name != null && !name.isBlank())
                    account = new Account(account.id(), name);
                active = new Session(registration, authorization.credentials(), account, attempt.hostId, attempt.nonce);
                pending = null;
            }
        } catch (RuntimeException invalid) {
            fail(attempt, safeFailure(invalid));
            return;
        }
        attempt.finish(authorization.credentials().planGranted() ? Result.APPROVED : Result.LIMITED);
        attempt.completion.complete(account);
    }

    private void fail(Pending attempt, Failure failure) {
        fail(attempt, failure, null);
    }

    private void fail(Pending attempt, Failure failure, String retryClient) {
        synchronized (this) {
            if (pending != attempt) {
                return;
            }
            pending = null;
            retryClientId = retryClient;
        }
        attempt.finish(failure.reason() == Reason.DECLINED ? Result.CANCELLED : Result.FAILED);
        attempt.completion.completeExceptionally(failure);
    }

    private static void cancel(Pending attempt) {
        if (attempt != null) {
            attempt.finish(Result.CANCELLED);
            attempt.completion.completeExceptionally(new Failure(Reason.CANCELLED));
        }
    }

    private static Map<String, String> query(String raw) {
        if (raw == null || raw.length() > 8192) {
            return Map.of();
        }
        var parameters = new HashMap<String, String>();
        try {
            for (String parameter : raw.split("&")) {
                int equals = parameter.indexOf('=');
                if (equals <= 0) {
                    return Map.of();
                }
                String key = URLDecoder.decode(parameter.substring(0, equals), StandardCharsets.UTF_8);
                String value = URLDecoder.decode(parameter.substring(equals + 1), StandardCharsets.UTF_8);
                if (parameters.putIfAbsent(key, value) != null) {
                    return Map.of();
                }
            }
        } catch (IllegalArgumentException invalidEncoding) {
            return Map.of();
        }
        return parameters;
    }

    private static String randomValue(int length) {
        byte[] bytes = new byte[length];
        RANDOM.nextBytes(bytes);
        return OpenAiIdentity.base64(bytes);
    }

    private static Failure safeFailure(Throwable error) {
        Throwable cause = error instanceof CompletionException completion ? completion.getCause() : error;
        return cause instanceof Failure failure ? failure : new Failure(Reason.UNAVAILABLE);
    }

    @Override
    public void close() {
        Pending attempt;
        CompletableFuture<Boolean> signOut;
        synchronized (this) {
            if (closed) {
                return;
            }
            closed = true;
            attempt = pending;
            pending = null;
            retryClientId = null;
            if (active != null) {
                active.credentials = null;
                active = null;
            }
            signOut = ending;
        }
        cancel(attempt);
        oauth.close();
        timer.shutdownNow();
        listeners.forEach(Pending::stopListener);
        if (signOut != null) {
            signOut.complete(false);
        }
    }

    public record Account(String id, String label) {
        @Override
        public String toString() {
            return "ChatGPT account";
        }
    }

    public record Attempt(URI uri, CompletableFuture<Account> completion) {
        @Override
        public String toString() {
            return "ChatGPT sign-in attempt";
        }
    }

    public enum Reason {
        CANCELLED("ChatGPT sign-in was cancelled"), TIMEOUT("ChatGPT sign-in expired"), DECLINED(
                "ChatGPT authorization was declined"), INVALID_CALLBACK(
                        "The ChatGPT authorization callback was invalid"), INVALID_IDENTITY(
                                "The ChatGPT identity could not be verified"), ACCOUNT_MISMATCH(
                                        "The ChatGPT account does not match the saved registration"), INVALID_GRANT(
                                                "The ChatGPT authorization code expired or was already used"), INVALID_CLIENT(
                                                        "ChatGPT rejected this client registration"), PLAN_REQUIRED(
                                                                "ChatGPT plan usage was not granted"), SIGN_IN_REQUIRED(
                                                                        "Sign in with ChatGPT again"), UNAVAILABLE(
                                                                                "ChatGPT authorization is currently unavailable"), LOOPBACK_UNAVAILABLE(
                                                                                        "Could not start the local ChatGPT callback listener"), LOCAL_STORAGE(
                                                                                                "Could not read or save local ChatGPT registrations"), BUSY(
                                                                                                        "Another ChatGPT authorization operation is in progress"), CLOSED(
                                                                                                                "The ChatGPT connection has closed");

        private final String message;

        Reason(String message) {
            this.message = message;
        }
    }

    public static final class Failure extends IllegalStateException implements ModelConnection.Problem {
        private final String detail;
        private final Reason reason;

        Failure(Reason reason) {
            this(reason, reason.message);
        }

        Failure(Reason reason, String detail) {
            super(reason.message);
            this.detail = detail == null || detail.isBlank() ? reason.message : detail;
            this.reason = reason;
        }

        @Override
        public String code() {
            return reason.name();
        }

        @Override
        public String detail() {
            return detail;
        }

        public Reason reason() {
            return reason;
        }
    }

    private final class Pending {
        private final String resultPath = "/auth/result/" + randomValue(24);
        private volatile Result result = Result.VERIFYING;
        private final boolean chinese;
        private final HttpServer server;
        private final URI redirect;
        private final String hostId;
        private final String clientId;
        private final SubscriptionRegistrations.Registration selected;
        private final String state = randomValue(32);
        private final String nonce = randomValue(32);
        private final String verifier = randomValue(64);
        private final CompletableFuture<Account> completion = new CompletableFuture<>();
        private final AtomicBoolean stopped = new AtomicBoolean();
        private ScheduledFuture<?> timeout;
        private boolean callbackReceived;

        private Pending(HttpServer server, SubscriptionRegistrations.Registration selected, String hostId,
                String clientId, boolean chinese) {
            this.chinese = chinese;
            this.server = server;
            this.selected = selected;
            this.hostId = hostId;
            this.clientId = clientId;
            this.redirect = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + CALLBACK_PATH);
        }

        private void stopListener() {
            if (stopped.compareAndSet(false, true)) {
                listeners.remove(this);
                server.stop(0);
            }
        }

        private void finish(Result outcome) {
            result = outcome;
            if (timeout != null)
                timeout.cancel(false);
            synchronized (SignIn.this) {
                if (callbackReceived && !closed) {
                    timer.schedule(this::stopListener, 30, TimeUnit.SECONDS);
                    return;
                }
            }
            stopListener();
        }
    }

    private static final class Session {
        private final SubscriptionRegistrations.Registration registration;
        private final Account account;
        private final String hostId;
        private final String nonce;
        private OpenAiOAuth.Credentials credentials;
        private CompletableFuture<OpenAiOAuth.Credentials> refresh;
        private Reason disabled;
        private boolean revoking;

        private Session(SubscriptionRegistrations.Registration registration, OpenAiOAuth.Credentials credentials,
                Account account, String hostId, String nonce) {
            this.hostId = hostId;
            this.nonce = nonce;
            this.account = account;
            this.registration = registration;
            this.credentials = credentials;
        }
    }
}
