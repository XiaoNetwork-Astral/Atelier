package me.bluefunny.atelier.protocol;

/** Schedules another attachment only after a retryable transport failure. */
public final class CodexRecovery {
    private int failures;
    private long due;
    private String failure;

    public void reset() {
        failures = 0;
        due = 0;
        failure = null;
    }

    public void failed(String key, long now, boolean retryable) {
        failure = key;
        due = 0;
        if (!retryable || "atelier.codex.failure.missing".equals(key)) {
            return;
        }

        long seconds = Math.min(60, 1L << failures);
        failures = Math.min(failures + 1, 6);
        due = now + seconds * 1_000_000_000L;
    }

    public String failure() {
        return failure;
    }

    public boolean pending() {
        return due != 0;
    }

    public boolean take(long now) {
        if (due == 0 || now - due < 0) {
            return false;
        }
        due = 0;
        return true;
    }
}
