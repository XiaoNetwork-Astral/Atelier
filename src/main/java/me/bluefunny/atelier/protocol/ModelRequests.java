package me.bluefunny.atelier.protocol;

import java.io.IOException;
import java.net.http.HttpHeaders;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import java.util.function.Supplier;

import javax.net.ssl.SSLHandshakeException;

/** Retries inference only. Tool execution and acceptance of a completed reply are outside this boundary. */
public final class ModelRequests {
    private static final int PER_ROUND = 5;
    private static final int ROUNDS = 3;

    private ModelRequests() {
    }

    static <T> CompletableFuture<T> send(Executor main, Supplier<CompletableFuture<T>> request) {
        return send(main, request, duration -> {
            var timer = new CompletableFuture<Void>();
            CompletableFuture.delayedExecutor(duration.toMillis(), TimeUnit.MILLISECONDS)
                    .execute(() -> timer.complete(null));
            return timer;
        });
    }

    static <T> CompletableFuture<T> send(Executor main, Supplier<CompletableFuture<T>> request,
            Function<Duration, CompletableFuture<Void>> wait) {
        var sequence = new Sequence<>(main, request, wait);
        sequence.attempt();
        return sequence.result;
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

    static boolean temporary(Throwable failure) {
        if (failure instanceof TimeoutException || failure instanceof IOException
                && !(failure instanceof SSLHandshakeException)) {
            return true;
        }
        if (!(failure instanceof ModelConnection.Problem problem)) {
            return false;
        }
        String detail = (problem.code() + " " + problem.detail()).toLowerCase(Locale.ROOT);
        if (detail.contains("insufficient_quota") || detail.contains("quota_exceeded")
                || detail.contains("exceeded your current quota") || detail.contains("usage_limit_exceeded")
                || detail.contains("credit balance") || detail.contains("insufficient balance")
                || detail.contains("billing") || detail.contains("invalid_api_key")
                || detail.contains("unauthorized") || detail.contains("permission_denied")
                || detail.contains("access_denied") || detail.contains("context_length_exceeded")
                || detail.contains("quota exhausted") || detail.contains("insufficient_credits")
                || detail.contains("insufficient credits") || detail.contains("quota_exhausted")
                || detail.contains("额度耗尽") || detail.contains("额度已耗尽") || detail.contains("余额不足")
                || detail.contains("余额已耗尽") || detail.contains("余额耗尽")) {
            return false;
        }
        var code = failure.getMessage();
        if (code != null && code.matches("HTTP [0-9]{3}")) {
            return switch (Integer.parseInt(code.substring(5))) {
                case 408, 425, 429, 500, 502, 503, 504, 507, 529 -> true;
                default -> false;
            };
        }
        return problem.transportFailure() || detail.contains("server_error") || detail.contains("overloaded_error")
                || detail.contains("rate_limit_exceeded") || detail.contains("rate_limit_error")
                || detail.contains("temporarily_unavailable") || detail.contains("stream ended before completion")
                || detail.contains("stream was interrupted");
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
        private final Function<Duration, CompletableFuture<Void>> pause;
        private final CompletableFuture<T> result = new CompletableFuture<>();
        private volatile CompletableFuture<?> pending;
        private int attempts;

        private Sequence(Executor main, Supplier<CompletableFuture<T>> request,
                Function<Duration, CompletableFuture<Void>> pause) {
            this.main = main;
            this.request = request;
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
            attempts++;
            try {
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
                var timer = pause.apply(delay(attempts, failure));
                pending = timer;
                if (result.isDone()) {
                    timer.cancel(false);
                    return;
                }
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
