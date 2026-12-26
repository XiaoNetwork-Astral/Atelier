package me.bluefunny.atelier.protocol;

/** Reattach the original thread after transport loss. Never replay instructions. */
public final class CodexRecovery {
    private int failures;
    private long due;
    private String failure;

    public void reset() {
        failures = 0;
        due = 0;
        failure = null;
    }

    public void failed(String key, long now, boolean local) {
        failure = key;
        due = 0;
        if (!local || key.endsWith(".missing")) {
            return;
        }

        long seconds = Math.min(60, 1L << Math.min(failures, 6));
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
