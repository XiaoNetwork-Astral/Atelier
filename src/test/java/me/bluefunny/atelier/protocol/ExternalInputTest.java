package me.bluefunny.atelier.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;

import me.bluefunny.atelier.protocol.ExternalInput.Observation;

class ExternalInputTest {
    @Test
    void promptObservationRequiresTheCurrentPeerAndPostStopSourceTime() {
        var input = new ExternalInput();
        var open = new AtomicBoolean(true);
        McpServer.Peer peer = open::get;
        assertTrue(input.bind(peer, new McpServer.Caller("thread-a", "host-1"), ""));
        assertFalse(input.bind(peer, new McpServer.Caller("thread-b", "host-1"), ""));
        assertEquals(Observation.NOT_STOPPED, input.observe("host-1", 1001, 1001));
        input.stop(2000);
        assertEquals(Observation.UNKNOWN_SOURCE, input.observe("host-2", 2001, 2002));
        assertEquals(Observation.BEFORE_STOP, input.observe("host-1", 1999, 2001));
        assertEquals(Observation.INVALID_TIMESTAMP, input.observe("host-1", 2003, 2002));
        assertEquals(Observation.OBSERVED, input.observe("thread-a", 2001, 12_001));
        assertEquals(Observation.STALE, input.observe("thread-a", 2001, 32_002));

        input.stop(40_000);
        assertEquals(Observation.BEFORE_STOP, input.observe("host-1", 39_999, 40_002));
        open.set(false);
        McpServer.Peer replacement = () -> true;
        assertTrue(input.bind(replacement, new McpServer.Caller("thread-b", ""), "host-2"));
        assertEquals(Observation.UNKNOWN_SOURCE, input.observe("thread-a", 40_001, 40_002));
        assertEquals(Observation.OBSERVED, input.observe("host-2", 40_001, 40_002));
        input.clear();
        assertFalse(input.matches("host-2"));
    }
}
