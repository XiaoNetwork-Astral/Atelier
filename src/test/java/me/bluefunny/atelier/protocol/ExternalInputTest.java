package me.bluefunny.atelier.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class ExternalInputTest {
    @Test
    void hostProofIsLocalFreshAndSingleUse() {
        var input = new ExternalInput();
        McpServer.Peer peer = () -> true;
        assertTrue(input.bind(peer, new McpServer.Caller("thread-a", "host-1", "item"), ""));
        assertFalse(input.bind(peer, new McpServer.Caller("thread-b", "host-1", "item"), ""));
        assertEquals("-", input.issue("host-1", 1001, 1001));
        input.stop(2000);
        assertEquals("-", input.issue("host-2", 2001, 2002));
        assertEquals("-", input.issue("host-1", 1999, 2001));

        String token = input.issue("thread-a", 2001, 2001);
        assertFalse(input.consume("wrong", 2002));
        assertTrue(input.consume(token, 2002));
        assertFalse(input.consume(token, 2003));
        String second = input.issue("host-1", 2002, 2004);
        input.stop(2010);
        assertFalse(input.consume(second, 2012));
        String latest = input.issue("host-1", 2011, 2012);
        input.clear();
        assertFalse(input.consume(latest, 2013));
    }
}
