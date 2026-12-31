package me.bluefunny.atelier.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.http.HttpHeaders;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

final class ModelRequestsTest {
    @Test
    void hasThreeFixedRoundsAndHonorsTheLongerServerWait() {
        var attempts = new AtomicInteger();
        var delays = new ArrayList<Long>();
        var retries = new ArrayList<ModelRequests.Retry>();
        var future = ModelRequests.send(Runnable::run, () -> {
            long seconds = attempts.incrementAndGet() == 3 ? 120 : 0;
            return CompletableFuture.failedFuture(
                    new ServiceError("HTTP 429  rate_limit_exceeded", "Slow down", Duration.ofSeconds(seconds), false));
        }, retry -> {
            if (retry != null) {
                retries.add(retry);
            }
        }, delay -> {
            delays.add(delay.toSeconds());
            return CompletableFuture.completedFuture(null);
        });
        assertThrows(CompletionException.class, future::join);
        assertEquals(15, attempts.get());
        assertEquals(List.of(2L, 2L, 120L, 2L, 30L, 2L, 2L, 2L, 2L, 60L, 2L, 2L, 2L, 2L), delays);
        assertEquals(List.of("1:2", "1:3", "1:4", "1:5", "2:1", "2:2", "2:3", "2:4", "2:5",
                "3:1", "3:2", "3:3", "3:4", "3:5"),
                retries.stream().map(retry -> retry.round() + ":" + retry.attempt()).toList());
        assertTrue(retries.stream().allMatch(retry -> "HTTP 429".equals(retry.reason())));
        var headers = HttpHeaders.of(Map.of("Retry-After", List.of("Wed, 21 Oct 2015 07:28:00 GMT")),
                (n, v) -> true);
        assertEquals(Duration.ofSeconds(90),
                ModelRequests.retryAfter(headers, Instant.parse("2015-10-21T07:26:30Z")));
    }

    @Test
    void failsFastOnPermanentProblemsEvenWhenTheProviderUses429() {
        for (var detail : List.of("insufficient_quota", "subscription_sharing_usage_limit_exceeded",
                "billing_hard_limit_reached", "invalid_api_key", "permission_denied", "insufficient balance",
                "quota exhausted", "insufficient_credits", "余额已耗尽")) {
            assertFalse(ModelRequests.temporary(new ServiceError("HTTP 429", detail)));
        }
        assertFalse(ModelRequests.temporary(new ServiceError("HTTP 403  rate_limit_exceeded", "")));
        assertFalse(ModelRequests.temporary(new ServiceError("HTTP 503", "chatpass_v2_scope_not_authorized")));
        assertFalse(ModelRequests.temporary(new ServiceError("HTTP 503", "maximum context length exceeded")));
        assertFalse(ModelRequests.temporary(new IllegalArgumentException("server_error")));
        assertTrue(ModelRequests.temporary(new ServiceError("HTTP 503", "unavailable")));
    }

    @Test
    void exposesFirstEventAndIdleTimeoutsButDoesNotRetryAbsoluteTimeout() {
        var failures = new ArrayList<>(List.of(
                new ServiceError(ModelRequests.FIRST_EVENT_TIMEOUT, "", Duration.ZERO, true),
                new ServiceError(ModelRequests.STREAM_IDLE_TIMEOUT, "", Duration.ZERO, true),
                new ServiceError("Stream reached its absolute time limit", "")));
        var reasons = new ArrayList<String>();
        var result = ModelRequests.send(Runnable::run, () -> CompletableFuture.failedFuture(failures.removeFirst()),
                retry -> {
                    if (retry != null) {
                        reasons.add(retry.reason());
                    }
                }, delay -> CompletableFuture.completedFuture(null));
        var error = assertThrows(CompletionException.class, result::join);
        assertEquals("Stream reached its absolute time limit", error.getCause().getMessage());
        assertEquals(List.of(ModelRequests.FIRST_EVENT_TIMEOUT, ModelRequests.STREAM_IDLE_TIMEOUT), reasons);
    }

    @Test
    void cancelsEitherAnActiveRequestOrItsScheduledRetry() {
        var pending = new CompletableFuture<String>();
        var inFlight = ModelRequests.send(Runnable::run, () -> pending, retry -> {
        });
        inFlight.cancel(true);
        assertTrue(pending.isCancelled());

        var attempts = new AtomicInteger();
        var timer = new CompletableFuture<Void>();
        var delayed = ModelRequests.send(Runnable::run, () -> {
            attempts.incrementAndGet();
            return CompletableFuture.failedFuture(new ServiceError("HTTP 502", "upstream"));
        }, retry -> {
        }, delay -> timer);
        delayed.cancel(true);
        assertTrue(timer.isCancelled());
        timer.complete(null);
        assertEquals(1, attempts.get());
    }
}
