package me.bluefunny.atelier.protocol;

import java.util.UUID;

/** A host receipt is valid for a single stop and the exact peer that received it. */
public final class ExternalInput {
    private McpServer.Peer active;
    private String session = "";
    private String thread = "";
    private String ticket = "";
    private long since;
    private long expires;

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
        ticket = "";
        return true;
    }

    public void stop(long now) {
        ticket = "";
        since = now;
    }

    public void clear() {
        active = null;
        thread = session = ticket = "";
        since = 0;
    }

    public boolean matches(String id) {
        return active != null && active.isOpen() && !id.isBlank()
                && (id.equals(session) || id.equals(thread));
    }

    public String issue(String id, long sent, long now) {
        if (!matches(id) || since <= 0 || sent <= since || sent > now || now - sent > 5000) {
            return "-";
        }
        ticket = UUID.randomUUID().toString();
        expires = now + 600_000;
        return ticket;
    }

    public boolean consume(String token, long now) {
        if (ticket.isEmpty() || !ticket.equals(token) || now > expires || active == null || !active.isOpen()) {
            return false;
        }
        ticket = "";
        return true;
    }
}
