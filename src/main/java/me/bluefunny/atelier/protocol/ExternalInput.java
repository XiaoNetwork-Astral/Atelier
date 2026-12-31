package me.bluefunny.atelier.protocol;

/** Tracks the external identity for diagnostics, not for in-game authorization. */
public final class ExternalInput {
    private static final long MAX_DELAY_MILLIS = 30_000;

    public enum Observation {
        OBSERVED,
        UNKNOWN_SOURCE,
        NOT_STOPPED,
        BEFORE_STOP,
        INVALID_TIMESTAMP,
        STALE,
        INVALID_FRAME,
        UNAVAILABLE
    }

    private McpServer.Peer active;
    private String session = "";
    private String thread = "";
    private long since;

    public boolean bind(McpServer.Peer peer, McpServer.Caller caller, String env) {
        String host = caller.session().isBlank() ? env : caller.session();
        if (active == peer) {
            return session.equals(host) && thread.equals(caller.thread());
        }

        if (active != null && active.isOpen()) {
            return false;
        }
        active = peer;
        session = host;
        thread = caller.thread();
        return true;
    }

    public void stop(long now) {
        since = now;
    }

    public void clear() {
        active = null;
        thread = session = "";
        since = 0;
    }

    public boolean matches(String id) {
        return active != null && active.isOpen() && !id.isBlank()
                && (id.equals(session) || id.equals(thread));
    }

    public Observation observe(String id, long sent, long now) {
        if (!matches(id)) {
            return Observation.UNKNOWN_SOURCE;
        }
        if (sent <= 0 || sent > now) {
            return Observation.INVALID_TIMESTAMP;
        }
        if (since == 0) {
            return Observation.NOT_STOPPED;
        }
        if (sent <= since) {
            return Observation.BEFORE_STOP;
        }

        return now - sent > MAX_DELAY_MILLIS ? Observation.STALE : Observation.OBSERVED;
    }
}
