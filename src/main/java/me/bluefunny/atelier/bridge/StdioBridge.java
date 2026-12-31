package me.bluefunny.atelier.bridge;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.ConnectException;
import java.net.Inet6Address;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Forwards newline-delimited UTF-8 protocol messages between stdio and a local game client. */
public final class StdioBridge {
    private static final long RECONNECT_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(3);

    private final long started = System.nanoTime();
    private int attempts;
    private String stage = "arguments";
    private String family = "unknown";

    private StdioBridge() {
    }

    // Never include exception messages, protocol frames, descriptor paths or credentials in host logs.
    private void report(String point, Exception failure) {
        String reason = switch (failure) {
            case BridgeDescriptor.Invalid invalid -> invalid.reason;
            case NoSuchFileException missing -> "missing";
            case AccessDeniedException denied -> "access_denied";
            case SecurityException denied -> "access_denied";
            case SocketTimeoutException timeout -> "timeout";
            case ConnectException refused -> "refused";
            case SocketException socket -> "socket_io";
            case java.nio.charset.CharacterCodingException encoding -> "invalid_encoding";
            case java.nio.file.InvalidPathException path -> "invalid_path";
            case IOException io -> "io";
            default -> "runtime";
        };
        int line = 0;
        for (var frame : failure.getStackTrace()) {
            if (StdioBridge.class.getName().equals(frame.getClassName())) {
                line = frame.getLineNumber();
                break;
            }
        }
        System.err.println("[Atelier] Local stdio bridge failed stage=" + point + " reason=" + reason
                + " type=" + failure.getClass().getSimpleName() + " attempts=" + attempts
                + " elapsed_ms=" + TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
                + " loopback=" + family + " line=" + line);
    }

    public static void main(String[] args) {
        if (args.length != 1 && (args.length != 2 || !"--resume".equals(args[1]))) {
            System.err.println("[Atelier] Usage: StdioBridge <local bridge descriptor> [--resume]");
            System.exit(2);
            return;
        }

        var bridge = new StdioBridge();
        try {
            var input = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
            Path descriptor = Path.of(args[0]);
            boolean resume = args.length == 2;
            if (!resume) {
                bridge.forwardUntilDisconnect(descriptor, input);
                return;
            }

            try (input) {
                String request = null;
                do {
                    request = bridge.forward(descriptor, input, request);
                } while (request != null);
            }
        } catch (IOException | RuntimeException failure) {
            bridge.report(bridge.stage, failure);
            System.exit(1);
        }
    }

    private void forwardUntilDisconnect(Path descriptor, BufferedReader input) throws IOException {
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

    private static BridgeDescriptor readDescriptor(Path descriptorPath) throws IOException {
        if (Files.notExists(descriptorPath, LinkOption.NOFOLLOW_LINKS)) {
            throw new NoSuchFileException(descriptorPath.toString());
        }
        if (Files.isSymbolicLink(descriptorPath)
                || !Files.isRegularFile(descriptorPath, LinkOption.NOFOLLOW_LINKS)) {
            throw new BridgeDescriptor.Invalid("not_regular");
        }

        return BridgeDescriptor.parse(Files.readString(descriptorPath, StandardCharsets.UTF_8));
    }

    private String forward(Path descriptorPath, BufferedReader input, String request) throws IOException {
        BufferedWriter standardOutput = new BufferedWriter(
                new OutputStreamWriter(new FileOutputStream(FileDescriptor.out), StandardCharsets.UTF_8));
        try (Connected connected = connect(descriptorPath, true)) {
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
                            report("receive", failure);
                        }
                    }
                });
                // Only carry forward a line which has never been sent. A lost reply is not a reason to retry.
                if (request == null) {
                    request = input.readLine();
                }
                while (request != null) {
                    if (request.startsWith("#")) {
                        throw new IOException("Invalid protocol frame");
                    }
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
        try (var connection = new StdioBridge().connect(descriptor, false)) {
            var socket = connection.socket();
            socket.setSoTimeout(3000);
            socket.getOutputStream()
                    .write((connection.token() + "\n#prompt " + signal + "\n").getBytes(StandardCharsets.UTF_8));
            socket.shutdownOutput();
            return new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))
                    .readLine();
        }
    }

    private Connected connect(Path path, boolean resume) throws IOException {
        long deadline = System.nanoTime() + RECONNECT_TIMEOUT_NANOS;
        while (true) {
            try {
                stage = "descriptor";
                family = "unknown";
                attempts++;
                var descriptor = readDescriptor(path);
                stage = "connect";
                var endpoint = descriptor.endpoint();
                family = endpoint.getAddress() instanceof Inet6Address ? "ipv6" : "ipv4";
                var socket = new Socket();
                try {
                    socket.connect(endpoint, 3000);
                    stage = "forward";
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

    private record Connected(Socket socket, String token) implements AutoCloseable {
        @Override
        public void close() throws IOException {
            socket.close();
        }
    }
}
