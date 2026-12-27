package me.bluefunny.atelier.server;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import com.google.gson.JsonObject;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;

final class ScratchTrialTest {
    @BeforeAll
    static void initializeBlocks() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static ScratchTrial unmountedTrial() {
        var owner = new ScratchTrial.Owner(UUID.randomUUID(), "transfer-test");
        return new ScratchTrial(owner, null, new BlockPos(8, 8, 8), 12000);
    }

    @Test
    void aFailedDimensionOpenDoesNotLeakPathsOrRepeatTheSameNoticeWhenPolled() {
        var trial = unmountedTrial();
        var failure = new ScratchLevel.Unavailable(new IOException("private world path"));
        assertFalse(failure.getMessage().contains("private world path"));
        assertTrue(trial.unavailable(failure));
        assertFalse(trial.unavailable(failure));
    }

    @Test
    void delayedCompletionCannotUnlockAReplacementTransfer() {
        var trial = unmountedTrial();
        var first = new CompletableFuture<JsonObject>();
        var second = new CompletableFuture<JsonObject>();
        var cancelled = new CompletableFuture<Boolean>();
        trial.transfer(stopped -> first.thenApply(result -> {
            cancelled.complete(stopped.getAsBoolean());
            return result;
        }));
        assertTrue(trial.transferring());

        trial.freeze(true);
        trial.freeze(false);
        assertThrows(IllegalStateException.class, () -> trial.checkResume(false));
        trial.checkResume(true);
        trial.resume();

        trial.transfer(stopped -> second);
        first.complete(new JsonObject());
        assertTrue(cancelled.getNow(false));
        assertTrue(trial.transferring());

        second.complete(new JsonObject());
        assertFalse(trial.transferring());
    }

    @Test
    void rejectionAndAsynchronousFailureReleaseTheTransfer() {
        var trial = unmountedTrial();
        assertThrows(IllegalArgumentException.class, () -> trial.transfer(stopped -> {
            throw new IllegalArgumentException("Invalid request");
        }));
        assertFalse(trial.transferring());

        var pending = new CompletableFuture<JsonObject>();
        var receipt = trial.transfer(stopped -> pending);
        pending.completeExceptionally(new IllegalStateException("Access changed"));
        assertTrue(receipt.isCompletedExceptionally());
        assertFalse(trial.transferring());
    }
}
