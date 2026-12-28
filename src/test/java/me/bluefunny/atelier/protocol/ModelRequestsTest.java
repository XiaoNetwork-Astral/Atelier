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
        var future = ModelRequests.send(Runnable::run, () -> {
            long seconds = attempts.incrementAndGet() == 3 ? 120 : 0;
            return CompletableFuture.failedFuture(
                    new ServiceError("HTTP 429", "rate_limit_exceeded", Duration.ofSeconds(seconds), false));
        }, delay -> {
            delays.add(delay.toSeconds());
            return CompletableFuture.completedFuture(null);
        });
        assertThrows(CompletionException.class, future::join);
        assertEquals(15, attempts.get());
        assertEquals(List.of(2L, 2L, 120L, 2L, 30L, 2L, 2L, 2L, 2L, 60L, 2L, 2L, 2L, 2L), delays);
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
        assertFalse(ModelRequests.temporary(new ServiceError("HTTP 403", "rate_limit_exceeded")));
        assertFalse(ModelRequests.temporary(new IllegalArgumentException("server_error")));
        assertTrue(ModelRequests.temporary(new ServiceError("HTTP 503", "unavailable")));
    }

    @Test
    void cancelsEitherAnActiveRequestOrItsScheduledRetry() {
        var pending = new CompletableFuture<String>();
        var inFlight = ModelRequests.send(Runnable::run, () -> pending);
        inFlight.cancel(true);
        assertTrue(pending.isCancelled());

        var attempts = new AtomicInteger();
        var timer = new CompletableFuture<Void>();
        var delayed = ModelRequests.send(Runnable::run, () -> {
            attempts.incrementAndGet();
            return CompletableFuture.failedFuture(new ServiceError("HTTP 502", "upstream"));
        }, delay -> timer);
        delayed.cancel(true);
        assertTrue(timer.isCancelled());
        timer.complete(null);
        assertEquals(1, attempts.get());
    }
}
