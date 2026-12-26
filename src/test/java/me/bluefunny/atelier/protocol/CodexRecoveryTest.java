package me.bluefunny.atelier.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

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

        retry.failed("failure.missing", time, true);
        assertFalse(retry.pending());
        assertEquals("failure.missing", retry.failure());
        retry.failed("lost", time, false);
        assertFalse(retry.pending());
        retry.failed("lost", time, true);
        retry.reset();
        assertFalse(retry.pending());
        assertNull(retry.failure());
    }
}
