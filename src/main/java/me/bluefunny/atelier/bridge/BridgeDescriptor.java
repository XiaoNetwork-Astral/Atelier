package me.bluefunny.atelier.bridge;

import java.io.IOException;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.util.regex.Pattern;

/** JDK-only wire format shared by the game and the standalone stdio process. */
record BridgeDescriptor(InetSocketAddress endpoint, String token) {
    private static final Pattern CONTENT = Pattern.compile("\\s*\\{\\s*"
            + "(?:\"address\"\\s*:\\s*\"(127\\.0\\.0\\.1|::1)\"\\s*,\\s*)?"
            + "\"port\"\\s*:\\s*(\\d+)\\s*,\\s*\"token\"\\s*:\\s*\"([0-9a-f]{64})\"\\s*}\\s*");

    static String format(ServerSocket listener, String token) {
        String address = listener.getInetAddress() instanceof Inet6Address ? "::1" : "127.0.0.1";
        return "{\"address\":\"" + address + "\",\"port\":" + listener.getLocalPort() + ",\"token\":\"" + token
                + "\"}\n";
    }

    static BridgeDescriptor parse(String contents) throws IOException {
        var match = CONTENT.matcher(contents);
        if (!match.matches()) {
            throw new Invalid("invalid_descriptor");
        }
        int port;
        try {
            port = Integer.parseInt(match.group(2));
        } catch (NumberFormatException failure) {
            throw new Invalid("invalid_port");
        }
        if (port < 1 || port > 65535) {
            throw new Invalid("invalid_port");
        }
        // Only pre-address descriptors use the old JVM default. Never try a second address with a token.
        String literal = match.group(1);
        InetAddress address = literal == null ? InetAddress.getLoopbackAddress() : InetAddress.getByName(literal);
        return new BridgeDescriptor(new InetSocketAddress(address, port), match.group(3));
    }

    static final class Invalid extends IOException {
        private static final long serialVersionUID = 1L;
        final String reason;

        Invalid(String reason) {
            super("Invalid local bridge descriptor: " + reason);
            this.reason = reason;
        }
    }
}
