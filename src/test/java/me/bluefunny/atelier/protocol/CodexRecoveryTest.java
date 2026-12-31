package me.bluefunny.atelier.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeoutException;

import org.junit.jupiter.api.Test;

final class CodexRecoveryTest {
    @Test
    void reconnectsAtMostOncePerIntervalAndStopsWhenMissingOrRevoked() {
        var retry = new CodexRecovery();
        long time = 19;
        for (int delay : new int[]{1, 2, 4, 8, 16, 32, 60, 60}) {
            retry.failed("lost", time, true);
            time += delay * 1_000_000_000L;
            assertFalse(retry.take(time - 1));
            assertTrue(retry.take(time));
            assertFalse(retry.take(time));
        }

        retry.failed("atelier.codex.failure.missing", time, true);
        assertFalse(retry.pending());
        assertEquals("atelier.codex.failure.missing", retry.failure());
        retry.failed("lost", time, false);
        assertFalse(retry.pending());
        retry.failed("lost", time, true);
        retry.reset();
        assertFalse(retry.pending());
        assertNull(retry.failure());
    }

    @Test
    void onlyAnExplicitResumeErrorForTheRequestedThreadCanProveLoss() {
        String thread = "example";
        var missing = new CodexSocket.RpcException(-32600, "no rollout found for thread example");
        assertTrue(CodexThreads.missing(new CompletionException(missing), thread));
        assertFalse(CodexThreads.missing(missing, "other"));
        assertFalse(CodexThreads.missing(new TimeoutException("thread not found"), thread));
        assertFalse(CodexThreads.missing(new CodexSocket.RpcException(403, "thread not found"), thread));
        assertFalse(CodexThreads.missing(new CodexSocket.RpcException(-32600,
                "access denied: thread not found"), thread));

        var failed = CodexThreads.stage(CompletableFuture.failedFuture(missing), "resume");
        var error = assertThrows(CompletionException.class, failed::join);
        assertEquals("atelier.codex.failure.resume", CodexThreads.failureKey(error));
        assertFalse(error.toString().contains(thread));
        assertFalse(CodexThreads.retryable(error));
    }

    @Test
    void transportFailuresRetryWithoutTreatingAuthenticationOrUnverifiableHistoryAsLoss() {
        for (var transientError : new Exception[]{new IOException(), new TimeoutException()}) {
            var failed = CodexThreads.stage(CompletableFuture.failedFuture(transientError), "resume");
            var error = assertThrows(CompletionException.class, failed::join);
            assertEquals("atelier.codex.failure.resume", CodexThreads.failureKey(error));
            assertTrue(CodexThreads.retryable(error));
        }

        var denied = new CodexSocket.RpcException(401, "private");
        var failed = CodexThreads.stage(CompletableFuture.failedFuture(denied), "resume");
        var error = assertThrows(CompletionException.class, failed::join);
        assertEquals("atelier.codex.turn.auth", CodexThreads.failureKey(error));
        assertFalse(error.toString().contains("private"));
        assertFalse(CodexThreads.retryable(error));
        assertFalse(CodexThreads.retryable(new CodexSocket.OversizedResponse()));
    }
}
