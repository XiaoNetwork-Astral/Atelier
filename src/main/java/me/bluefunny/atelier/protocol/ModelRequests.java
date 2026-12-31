package me.bluefunny.atelier.protocol;

import java.io.IOException;
import java.net.http.HttpHeaders;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

import javax.net.ssl.SSLHandshakeException;

/** Retries inference only. Tool execution and acceptance of a completed reply are outside this boundary. */
public final class ModelRequests {
    static final String FIRST_EVENT_TIMEOUT = "Timed out waiting for the first stream event";
    static final String STREAM_IDLE_TIMEOUT = "Stream stopped making progress";
    private static final int PER_ROUND = 5;
    private static final int ROUNDS = 3;

    private ModelRequests() {
    }

    public record Retry(int round, int attempt, String reason, Instant nextAttempt) {
    }

    static <T> CompletableFuture<T> send(Executor main, Supplier<CompletableFuture<T>> request,
            Consumer<Retry> progress) {
        return send(main, request, progress, ModelRequests::waitForRetry);
    }

    static <T> CompletableFuture<T> send(Executor main, Supplier<CompletableFuture<T>> request,
            Consumer<Retry> progress, Function<Duration, CompletableFuture<Void>> wait) {
        var sequence = new Sequence<>(main, request, progress, wait);
        sequence.attempt();
        return sequence.result;
    }

    private static CompletableFuture<Void> waitForRetry(Duration duration) {
        var result = new CompletableFuture<Void>();
        var timer = RetryTimer.EXECUTOR.schedule(() -> result.complete(null), duration.toNanos(), TimeUnit.NANOSECONDS);
        result.whenComplete((value, failure) -> {
            if (result.isCancelled()) {
                timer.cancel(false);
            }
        });
        return result;
    }

    private static final class RetryTimer {
        private static final ScheduledThreadPoolExecutor EXECUTOR = new ScheduledThreadPoolExecutor(1,
                Thread.ofPlatform().daemon().name("atelier-model-retry").factory());

        static {
            EXECUTOR.setRemoveOnCancelPolicy(true);
        }
    }

    public static Duration retryAfter(HttpHeaders headers, Instant now) {
        var header = headers.firstValue("Retry-After").orElse("").strip();
        if (header.isEmpty()) {
            return Duration.ZERO;
        }
        try {
            if (header.matches("[0-9]+")) {
                return Duration.ofSeconds(Long.parseLong(header));
            }
            var when = ZonedDateTime.parse(header, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
            return when.isAfter(now) ? Duration.between(now, when) : Duration.ZERO;
        } catch (RuntimeException malformed) {
            return Duration.ZERO;
        }
    }

    static Throwable cause(Throwable failure) {
        while (failure instanceof CompletionException && failure.getCause() != null) {
            failure = failure.getCause();
        }
        return failure;
    }

    static int status(Throwable failure) {
        String message = failure.getMessage();
        if (message == null || !message.startsWith("HTTP ") || message.length() < 8
                || message.length() > 8 && !Character.isWhitespace(message.charAt(8))) {
            return 0;
        }
        int status = 0;
        for (int i = 5; i < 8; i++) {
            char digit = message.charAt(i);
            if (digit < '0' || digit > '9') {
                return 0;
            }
            status = 10 * status + digit - '0';
        }
        return status;
    }

    static String detail(ModelConnection.Problem problem) {
        return (problem.code() + " " + problem.detail()).toLowerCase(Locale.ROOT);
    }

    static boolean denied(String detail) {
        return detail.contains("insufficient_quota") || detail.contains("quota_exceeded")
                || detail.contains("exceeded your current quota") || detail.contains("usage_limit_exceeded")
                || detail.contains("credit balance") || detail.contains("insufficient balance")
                || detail.contains("billing") || detail.contains("invalid_api_key")
                || detail.contains("invalid api key") || detail.contains("incorrect api key")
                || detail.contains("unauthorized") || detail.contains("not_authorized")
                || detail.contains("not authorized") || detail.contains("permission denied")
                || detail.contains("permission_denied") || detail.contains("permission_error")
                || detail.contains("authentication_error") || detail.contains("invalid_authorization")
                || detail.contains("access_denied") || detail.contains("access denied")
                || detail.contains("not_eligible")
                || detail.contains("subscription_sharing_invalid_user")
                || detail.contains("quota exhausted") || detail.contains("insufficient_credits")
                || detail.contains("insufficient credits") || detail.contains("quota_exhausted")
                || detail.contains("额度耗尽") || detail.contains("额度已耗尽") || detail.contains("余额不足")
                || detail.contains("余额已耗尽") || detail.contains("余额耗尽");
    }

    static boolean temporary(Throwable failure) {
        if (failure instanceof TimeoutException || failure instanceof IOException
                && !(failure instanceof SSLHandshakeException)) {
            return true;
        }
        if (!(failure instanceof ModelConnection.Problem problem)) {
            return false;
        }
        String detail = detail(problem);
        int status = status(failure);
        if (denied(detail) || ContextWindow.overflow(status, detail) || ContextWindow.unsupportedCode(detail)) {
            return false;
        }
        if (status >= 400) {
            return switch (status) {
                case 408, 425, 429, 500, 502, 503, 504, 507, 529 -> true;
                default -> false;
            };
        }
        return problem.transportFailure() || detail.contains("server_error") || detail.contains("overloaded_error")
                || detail.contains("rate_limit_exceeded") || detail.contains("rate_limit_error")
                || detail.contains("temporarily_unavailable") || detail.contains("stream ended before completion")
                || detail.contains("stream was interrupted");
    }

    private static String reason(Throwable failure) {
        int status = status(failure);
        if (status >= 400) {
            return "HTTP " + status;
        }
        if (failure instanceof HttpTimeoutException || failure instanceof TimeoutException) {
            return "Model request timed out";
        }
        if (failure instanceof ModelConnection.Problem problem) {
            if (problem.transportFailure()) {
                return switch (String.valueOf(failure.getMessage())) {
                    case FIRST_EVENT_TIMEOUT -> FIRST_EVENT_TIMEOUT;
                    case STREAM_IDLE_TIMEOUT -> STREAM_IDLE_TIMEOUT;
                    default -> "Model connection interrupted";
                };
            }
            String detail = detail(problem);
            if (detail.contains("stream ended before completion") || detail.contains("stream was interrupted")) {
                return "Model connection interrupted";
            }
            if (detail.contains("rate_limit")) {
                return "Model rate limited";
            }
            return "Model service temporarily unavailable";
        }
        return "Model connection interrupted";
    }

    private static Duration delay(int attempts, Throwable failure) {
        int seconds = attempts % PER_ROUND == 0 ? Math.min(60, 30 * (attempts / PER_ROUND)) : 2;
        var local = Duration.ofSeconds(seconds);
        if (failure instanceof ModelConnection.Problem problem && problem.retryAfter().compareTo(local) > 0) {
            return problem.retryAfter();
        }
        return local;
    }

    private static final class Sequence<T> {
        private final Executor main;
        private final Supplier<CompletableFuture<T>> request;
        private final Consumer<Retry> progress;
        private final Function<Duration, CompletableFuture<Void>> pause;
        private final CompletableFuture<T> result = new CompletableFuture<>();
        private volatile CompletableFuture<?> pending;
        private int attempts;

        private Sequence(Executor main, Supplier<CompletableFuture<T>> request, Consumer<Retry> progress,
                Function<Duration, CompletableFuture<Void>> pause) {
            this.main = main;
            this.request = request;
            this.progress = progress;
            this.pause = pause;
            result.whenComplete((value, failure) -> {
                var current = pending;
                if (result.isCancelled() && current != null) {
                    current.cancel(true);
                }
            });
        }

        private void attempt() {
            if (result.isDone()) {
                return;
            }
            try {
                if (attempts++ > 0) {
                    progress.accept(null);
                }
                var next = request.get();
                pending = next;
                if (result.isDone()) {
                    next.cancel(true);
                    return;
                }
                next.whenCompleteAsync(this::finish, main);
            } catch (RuntimeException failure) {
                finish(null, failure);
            }
        }

        private void finish(T value, Throwable error) {
            if (result.isDone()) {
                return;
            }
            if (error == null) {
                result.complete(value);
                return;
            }
            var failure = cause(error);
            if (failure instanceof CancellationException || attempts >= PER_ROUND * ROUNDS || !temporary(failure)) {
                result.completeExceptionally(failure);
                return;
            }
            try {
                var delay = delay(attempts, failure);
                var retry = new Retry(attempts / PER_ROUND + 1, attempts % PER_ROUND + 1,
                        reason(failure), Instant.now().plus(delay));
                var timer = pause.apply(delay);
                pending = timer;
                if (result.isDone()) {
                    timer.cancel(false);
                    return;
                }
                progress.accept(retry);
                timer.whenCompleteAsync((ignored, cancelled) -> {
                    if (cancelled != null) {
                        result.completeExceptionally(cancelled);
                    } else {
                        attempt();
                    }
                }, main);
            } catch (RuntimeException unavailable) {
                result.completeExceptionally(failure);
            }
        }
    }
}
