package me.bluefunny.atelier.bridge;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Forwards newline-delimited UTF-8 protocol messages between stdio and a local game client. */
public final class StdioBridge {
    private static final Pattern DESCRIPTOR = Pattern.compile(
            "\\s*\\{\\s*\\\"port\\\"\\s*:\\s*(\\d+)\\s*,\\s*\\\"token\\\"\\s*:\\s*\\\"([0-9a-f]{64})\\\"\\s*}\\s*");
    private static final long RECONNECT_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(3);

    private StdioBridge() {
    }

    public static void main(String[] args) {
        if (args.length != 1 && (args.length != 2 || !"--resume".equals(args[1]))) {
            System.err.println("Usage: StdioBridge <local bridge descriptor> [--resume]");
            System.exit(2);
            return;
        }

        try {
            var input = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
            Path descriptor = Path.of(args[0]);
            boolean resume = args.length == 2;
            if (!resume) {
                forwardUntilDisconnect(descriptor, input);
                return;
            }

            try (input) {
                String request = null;
                do {
                    request = forward(descriptor, input, request, true);
                } while (request != null);
            }
        } catch (IOException | RuntimeException failure) {
            System.err.println("Local stdio bridge failed: " + failure.getMessage());
            System.exit(1);
        }
    }

    private static void forwardUntilDisconnect(Path descriptor, BufferedReader input) throws IOException {
        BufferedWriter standardOutput = new BufferedWriter(
                new OutputStreamWriter(new FileOutputStream(FileDescriptor.out), StandardCharsets.UTF_8));
        try (Connected connected = connect(descriptor, false)) {
            Socket socket = connected.socket();
            socket.setTcpNoDelay(true);
            BufferedReader socketInput = new BufferedReader(
                    new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            BufferedWriter socketOutput = new BufferedWriter(
                    new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8));
            socketOutput.write(connected.token());
            socketOutput.newLine();
            String claude = System.getenv("CLAUDE_CODE_SESSION_ID");
            if (claude != null && claude.matches("[a-zA-Z0-9_:-]{1,160}")) {
                socketOutput.write("#client " + claude);
                socketOutput.newLine();
            }

            socketOutput.flush();
            AtomicReference<IOException> sendFailure = new AtomicReference<>();
            Thread.ofVirtual().start(() -> {
                try {
                    String request;
                    while ((request = input.readLine()) != null) {
                        if (request.startsWith("#")) {
                            throw new IOException("Invalid protocol frame");
                        }

                        socketOutput.write(request);
                        socketOutput.newLine();
                        socketOutput.flush();
                    }
                    socket.shutdownOutput();
                } catch (IOException failure) {
                    if (!socket.isClosed()) {
                        sendFailure.set(failure);

                        try {
                            socket.close();
                        } catch (IOException closeFailure) {
                            failure.addSuppressed(closeFailure);
                        }
                    }
                }
            });

            try {
                String response;
                while ((response = socketInput.readLine()) != null) {
                    standardOutput.write(response);
                    standardOutput.newLine();
                    standardOutput.flush();
                }
            } catch (IOException failure) {
                IOException sending = sendFailure.get();
                throw sending != null ? sending : failure;
            }

            IOException sending = sendFailure.get();
            if (sending != null) {
                throw sending;
            }
        }
    }

    private static Descriptor readDescriptor(Path descriptorPath) throws IOException {
        if (Files.notExists(descriptorPath, LinkOption.NOFOLLOW_LINKS)) {
            throw new NoSuchFileException(descriptorPath.toString());
        }
        if (Files.isSymbolicLink(descriptorPath)
                || !Files.isRegularFile(descriptorPath, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Bridge descriptor must be a regular, non-symlink file");
        }

        Matcher matcher = DESCRIPTOR.matcher(Files.readString(descriptorPath, StandardCharsets.UTF_8));
        if (!matcher.matches()) {
            throw new IOException("Invalid local bridge descriptor");
        }
        int port;
        try {
            port = Integer.parseInt(matcher.group(1));
        } catch (NumberFormatException failure) {
            throw new IOException("Invalid local bridge port", failure);
        }
        if (port < 1 || port > 65535) {
            throw new IOException("Invalid local bridge port");
        }

        return new Descriptor(port, matcher.group(2));
    }

    private static String forward(Path descriptorPath, BufferedReader input, String request, boolean resume)
            throws IOException {
        BufferedWriter standardOutput = new BufferedWriter(
                new OutputStreamWriter(new FileOutputStream(FileDescriptor.out), StandardCharsets.UTF_8));
        try (Connected connected = connect(descriptorPath, resume)) {
            Socket socket = connected.socket();
            socket.setTcpNoDelay(true);
            try (BufferedReader socketInput = new BufferedReader(
                    new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
                    BufferedWriter socketOutput = new BufferedWriter(
                            new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8))) {
                socketOutput.write(connected.token());
                socketOutput.newLine();
                socketOutput.flush();

                Thread receiver = Thread.ofVirtual().start(() -> {
                    try {
                        String response;
                        while ((response = socketInput.readLine()) != null) {
                            synchronized (standardOutput) {
                                standardOutput.write(response);
                                standardOutput.newLine();
                                standardOutput.flush();
                            }
                        }
                    } catch (IOException failure) {
                        if (!socket.isClosed()) {
                            System.err.println("Local stdio bridge receive failed: " + failure.getMessage());
                        }
                    }
                });
                // Only carry forward a line which has never been sent. A lost reply is not a reason to retry.
                if (request == null) {
                    request = input.readLine();
                }
                while (request != null) {
                    if (!receiver.isAlive()) {
                        return request;
                    }

                    socketOutput.write(request);
                    socketOutput.newLine();
                    socketOutput.flush();
                    request = input.readLine();
                }

                socket.shutdownOutput();
                try {
                    receiver.join();
                    return null;
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted while waiting for local replies", interrupted);
                }
            }
        }
    }

    static String prompt(Path descriptor, String signal) throws IOException {
        try (var connection = connect(descriptor, false)) {
            var socket = connection.socket();
            socket.setSoTimeout(1500);
            socket.getOutputStream()
                    .write((connection.token() + "\n#prompt " + signal + "\n").getBytes(StandardCharsets.UTF_8));
            return new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))
                    .readLine();
        }
    }

    private static Connected connect(Path path, boolean resume) throws IOException {
        long deadline = System.nanoTime() + RECONNECT_TIMEOUT_NANOS;
        while (true) {
            try {
                var descriptor = readDescriptor(path);
                var socket = new Socket();
                try {
                    socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), descriptor.port()), 3000);
                    return new Connected(socket, descriptor.token());
                } catch (IOException failure) {
                    socket.close();
                    throw failure;
                }
            } catch (NoSuchFileException | ConnectException unavailable) {
                if (!resume || System.nanoTime() >= deadline) {
                    throw unavailable;
                }

                try {
                    Thread.sleep(75);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted while connecting to the local bridge", interrupted);
                }
            }
        }
    }

    private record Descriptor(int port, String token) {
    }

    private record Connected(Socket socket, String token) implements AutoCloseable {
        @Override
        public void close() throws IOException {
            socket.close();
        }
    }
}
