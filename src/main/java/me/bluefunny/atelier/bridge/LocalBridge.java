package me.bluefunny.atelier.bridge;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.UserPrincipal;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedTransferQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import me.bluefunny.atelier.protocol.McpServer;

/** A loopback-only newline-delimited bridge for one local client instance. */
public final class LocalBridge implements AutoCloseable {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int MAX_IN_FLIGHT = 64;
    private static final int MAX_TOTAL_IN_FLIGHT = 256;
    private static final int STALE_PROBE_TIMEOUT_MILLIS = 500;
    private static final Outbound STOP = new Outbound(null, true, null);

    public enum NotificationStatus {
        READY,
        QUEUED,
        DISABLED,
        CLOSED,
        BUSY,
        WAITING_FOR_CHANNEL,
        AMBIGUOUS_TARGET,
        TARGET_UNAVAILABLE,
        PEER_AT_CAPACITY,
        BRIDGE_AT_CAPACITY,
        INVALID_FRAME
    }

    public enum NotificationReceipt {
        FLUSHED,
        NOT_SENT,
        UNCONFIRMED
    }

    private record Outbound(String value, boolean stop, Consumer<NotificationReceipt> receipt) {
        void complete(NotificationReceipt result) {
            if (receipt != null) {
                receipt.accept(result);
            }
        }
    }

    public static final class Peer implements McpServer.Peer {
        private final Socket socket;
        private final BlockingQueue<Outbound> responses = new LinkedTransferQueue<>();
        private final Semaphore inFlight = new Semaphore(MAX_IN_FLIGHT);
        private final Semaphore totalInFlight;
        private final Set<CompletableFuture<String>> pendingReplies = ConcurrentHashMap.newKeySet();
        private final AtomicBoolean failed = new AtomicBoolean();
        private volatile boolean announcedDisconnect;
        private boolean initializeSucceeded;
        private String hostSession = "";

        public String hostSession() {
            return hostSession;
        }

        private Peer(Socket socket, Semaphore totalInFlight) {
            this.socket = socket;
            this.totalInFlight = totalInFlight;
        }

        public boolean isOpen() {
            return !socket.isClosed() && !failed.get() && !announcedDisconnect;
        }

        private void releasePermit() {
            inFlight.release();
            totalInFlight.release();
        }

        private void cancelPendingReplies() {
            for (CompletableFuture<String> reply : pendingReplies) {
                reply.cancel(true);
            }
        }
    }

    private final ReentrantLock channelLock = new ReentrantLock();
    private final Set<Peer> channelConnections = new HashSet<>();
    private final boolean channels;
    private final Path descriptor;
    private final String descriptorContents;
    private final String token;
    private final ServerSocket listener;
    private final BiFunction<Peer, String, CompletableFuture<String>> handler;
    private final Consumer<Peer> channelReady;
    private final Consumer<Peer> disconnected;
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private final Object acceptLock = new Object();
    private final Set<Socket> connections = ConcurrentHashMap.newKeySet();
    private volatile boolean closed;
    private final Semaphore totalInFlight = new Semaphore(MAX_TOTAL_IN_FLIGHT);

    private LocalBridge(
            Path descriptor,
            String descriptorContents,
            String token,
            ServerSocket listener,
            BiFunction<Peer, String, CompletableFuture<String>> handler,
            boolean channels, Consumer<Peer> channelReady, Consumer<Peer> disconnected) {
        this.channels = channels;
        this.descriptor = descriptor;
        this.descriptorContents = descriptorContents;
        this.token = token;
        this.listener = listener;
        this.handler = handler;
        this.channelReady = channelReady;
        this.disconnected = disconnected;
        workers.submit(this::acceptConnections);
    }

    public static LocalBridge open(Path descriptor, Function<String, CompletableFuture<String>> handler)
            throws IOException {
        return open(descriptor, handler, false);
    }

    public static LocalBridge open(Path descriptor, Function<String, CompletableFuture<String>> handler,
            boolean channels) throws IOException {
        Objects.requireNonNull(handler, "handler");
        return open(descriptor, (peer, line) -> handler.apply(line), channels, peer -> {
        }, peer -> {
        });
    }

    public static LocalBridge open(Path descriptor, BiFunction<Peer, String, CompletableFuture<String>> handler,
            boolean channels, Consumer<Peer> channelReady, Consumer<Peer> disconnected) throws IOException {
        Path target = descriptor.toAbsolutePath().normalize();
        Objects.requireNonNull(handler, "handler");
        Objects.requireNonNull(channelReady, "channelReady");
        Objects.requireNonNull(disconnected, "disconnected");
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            removeStaleDescriptor(target);
        }

        Files.createDirectories(target.getParent());
        Path temporary = null;
        ServerSocket listener = null;
        String contents = null;
        try {
            temporary = Files.createTempFile(target.getParent(), ".bridge-", ".tmp");
            restrictToOwner(temporary);
            listener = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
            String token = randomToken();
            contents = BridgeDescriptor.format(listener, token);
            Files.writeString(temporary, contents, StandardCharsets.UTF_8);
            Files.move(temporary, target);
            return new LocalBridge(target, contents, token, listener, handler, channels, channelReady, disconnected);
        } catch (IOException | RuntimeException failure) {
            if (listener != null) {
                try {
                    listener.close();
                } catch (IOException closeFailure) {
                    failure.addSuppressed(closeFailure);
                }
            }

            if (temporary != null) {
                try {
                    Files.deleteIfExists(temporary);
                    if (contents != null && Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)
                            && contents.equals(Files.readString(target, StandardCharsets.UTF_8))) {
                        Files.deleteIfExists(target);
                    }
                } catch (IOException cleanupFailure) {
                    failure.addSuppressed(cleanupFailure);
                }
            }

            throw failure;
        }
    }

    public Peer uniqueChannel() {
        if (closed || !channels || !channelLock.tryLock()) {
            return null;
        }

        try {
            return !closed && channelConnections.size() == 1 ? onlyOpenChannel() : null;
        } finally {
            channelLock.unlock();
        }
    }

    /** A read-only snapshot; READY does not reserve capacity. */
    public NotificationStatus notificationStatus(Peer peer) {
        return notification(peer, null, null);
    }

    /** QUEUED is not a delivery receipt; a flush does not confirm remote processing. */
    public NotificationStatus offerNotification(Peer peer, String line, Consumer<NotificationReceipt> receipt) {
        if (line == null || line.indexOf('\n') >= 0 || line.indexOf('\r') >= 0) {
            return NotificationStatus.INVALID_FRAME;
        }

        return notification(peer, line, receipt);
    }

    private NotificationStatus notification(Peer peer, String line, Consumer<NotificationReceipt> receipt) {
        if (closed) {
            return NotificationStatus.CLOSED;
        }
        if (!channels) {
            return NotificationStatus.DISABLED;
        }
        if (!channelLock.tryLock()) {
            return NotificationStatus.BUSY;
        }

        try {
            if (closed) {
                return NotificationStatus.CLOSED;
            }

            if (peer == null) {
                if (channelConnections.size() > 1) {
                    return NotificationStatus.AMBIGUOUS_TARGET;
                }
                peer = onlyOpenChannel();
                if (peer == null) {
                    return NotificationStatus.WAITING_FOR_CHANNEL;
                }
            } else if (!channelConnections.contains(peer) || !peer.isOpen()) {
                return NotificationStatus.TARGET_UNAVAILABLE;
            }

            if (line == null) {
                if (peer.inFlight.availablePermits() == 0) {
                    return NotificationStatus.PEER_AT_CAPACITY;
                }
                return totalInFlight.availablePermits() == 0
                        ? NotificationStatus.BRIDGE_AT_CAPACITY
                        : NotificationStatus.READY;
            }
            if (!peer.inFlight.tryAcquire()) {
                return NotificationStatus.PEER_AT_CAPACITY;
            }
            if (!totalInFlight.tryAcquire()) {
                peer.inFlight.release();
                return NotificationStatus.BRIDGE_AT_CAPACITY;
            }

            peer.responses.add(new Outbound(line, false, receipt));
            return NotificationStatus.QUEUED;
        } finally {
            channelLock.unlock();
        }
    }

    private Peer onlyOpenChannel() {
        if (channelConnections.isEmpty()) {
            return null;
        }

        Peer peer = channelConnections.iterator().next();
        return peer.isOpen() ? peer : null;
    }

    @Override
    public void close() {
        synchronized (acceptLock) {
            if (closed) {
                return;
            }

            closed = true;
        }
        try {
            listener.close();
        } catch (IOException ignored) {
            // Closing every active connection below releases their workers.
        }
        for (Socket connection : connections) {
            closeQuietly(connection);
        }
        workers.shutdownNow();
        try {
            if (Files.isRegularFile(descriptor, LinkOption.NOFOLLOW_LINKS)
                    && Files.readString(descriptor, StandardCharsets.UTF_8).equals(descriptorContents)) {
                Files.deleteIfExists(descriptor);
            }
        } catch (IOException ignored) {
            // The descriptor may already have been removed or replaced by its owner.
        }
    }

    private void acceptConnections() {
        while (!closed) {
            try {
                handOffAccepted(listener.accept());
            } catch (IOException failure) {
                if (!closed) {
                    close();
                }

                return;
            }
        }
    }

    void handOffAccepted(Socket socket) {
        boolean dispatched = false;
        try {
            synchronized (acceptLock) {
                if (closed) {
                    return;
                }

                connections.add(socket);
                workers.submit(() -> serve(socket));
                dispatched = true;
            }
        } finally {
            if (!dispatched) {
                closeQuietly(socket);
                connections.remove(socket);
            }
        }
    }

    private void serve(Socket socket) {
        Peer connection = new Peer(socket, totalInFlight);
        Future<?> writer = null;
        boolean authenticated = false;
        try {
            BufferedReader input = socketReader(socket);
            socket.setSoTimeout(3000);
            String suppliedToken = input.readLine();
            if (suppliedToken == null || !constantTimeEquals(token, suppliedToken)) {
                return;
            }

            authenticated = true;
            socket.setSoTimeout(0);
            writer = workers.submit(() -> writeReplies(connection));
            String line;
            boolean first = true;
            while (!closed && (line = input.readLine()) != null) {
                boolean initial = first;
                first = false;
                if (initial && line.matches("#client [a-zA-Z0-9_:-]{1,160}")) {
                    connection.hostSession = line.substring(8);
                    continue;
                }
                boolean prompt = initial && line.startsWith("#prompt ");
                if (line.startsWith("#") && !prompt) {
                    return;
                }

                JsonObject request = channels ? parseObject(line) : null;
                JsonElement initializeId = initializeId(request);
                if (request != null && !request.has("id") && isMethod(request, "notifications/initialized")) {
                    boolean ready;
                    channelLock.lock();
                    try {
                        ready = connection.initializeSucceeded && connection.isOpen()
                                && channelConnections.add(connection);
                    } finally {
                        channelLock.unlock();
                    }

                    if (ready) {
                        channelReady.accept(connection);
                    }
                }
                connection.inFlight.acquire();
                boolean totalPermitAcquired = false;
                boolean completionOwnsPermit = false;

                try {
                    totalInFlight.acquire();
                    totalPermitAcquired = true;
                    CompletableFuture<String> reply = handler.apply(connection, line);
                    if (reply != null) {
                        completionOwnsPermit = true;
                        connection.pendingReplies.add(reply);
                        reply.whenComplete((value, failure) -> {
                            connection.pendingReplies.remove(reply);
                            if (initializeId != null && failure == null && successfulInitialize(value, initializeId)) {
                                channelLock.lock();

                                try {
                                    connection.initializeSucceeded = true;
                                } finally {
                                    channelLock.unlock();
                                }
                            }

                            enqueueReply(connection, value, failure);
                        });
                    }
                } catch (RuntimeException failure) {
                    // A rejected request has no reply and does not retain an in-flight slot.
                } finally {
                    if (!completionOwnsPermit) {
                        if (totalPermitAcquired) {
                            totalInFlight.release();
                        }

                        connection.inFlight.release();
                    }
                }
                if (prompt) {
                    break;
                }
            }

            channelLock.lock();
            try {
                channelConnections.remove(connection);
            } finally {
                channelLock.unlock();
            }

            announceDisconnect(connection);
            boolean drained = false;
            while (!closed && !connection.failed.get()) {
                if (connection.inFlight.tryAcquire(MAX_IN_FLIGHT, 100, TimeUnit.MILLISECONDS)) {
                    drained = true;
                    break;
                }
            }

            if (drained) {
                connection.responses.put(STOP);
                writer.get();
                if (!closed && !socket.isClosed()) {
                    socket.shutdownOutput();
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (IOException | ExecutionException ignored) {
            // A transport or writer failure ends only this connection.
        } finally {
            channelLock.lock();
            try {
                connection.failed.set(true);
                channelConnections.remove(connection);
            } finally {
                channelLock.unlock();
            }

            closeQuietly(socket);
            connection.cancelPendingReplies();
            if (writer != null && !writer.isDone()) {
                writer.cancel(true);
            }

            connections.remove(socket);
            if (authenticated) {
                announceDisconnect(connection);
            }
        }
    }

    private void announceDisconnect(Peer peer) {
        if (!peer.announcedDisconnect) {
            peer.announcedDisconnect = true;
            disconnected.accept(peer);
        }
    }

    private static JsonObject parseObject(String line) {
        try {
            JsonElement value = JsonParser.parseString(line);
            return value.isJsonObject() ? value.getAsJsonObject() : null;
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static JsonElement initializeId(JsonObject request) {
        if (request == null || !request.has("id") || request.get("id").isJsonNull()
                || !isMethod(request, "initialize")) {
            return null;
        }

        return request.get("id");
    }

    private static boolean isMethod(JsonObject request, String method) {
        return request.has("jsonrpc") && request.get("jsonrpc").isJsonPrimitive()
                && "2.0".equals(request.get("jsonrpc").getAsString())
                && request.has("method") && request.get("method").isJsonPrimitive()
                && method.equals(request.get("method").getAsString());
    }

    private static boolean successfulInitialize(String line, JsonElement id) {
        JsonObject response = line == null ? null : parseObject(line);
        return response != null && id.equals(response.get("id")) && response.has("result")
                && response.get("result").isJsonObject() && !response.has("error");
    }

    private void enqueueReply(Peer connection, String value, Throwable failure) {
        if (failure != null || value == null || value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0
                || closed || connection.failed.get()) {
            connection.releasePermit();
            return;
        }

        Outbound response = new Outbound(value, false, null);
        if (!connection.responses.offer(response)) {
            connection.releasePermit();
            connection.failed.set(true);
            closeQuietly(connection.socket);
            return;
        }
        if ((closed || connection.failed.get()) && connection.responses.remove(response)) {
            connection.releasePermit();
        }
    }

    private void writeReplies(Peer connection) {
        try {
            BufferedWriter output = socketWriter(connection.socket);
            while (true) {
                Outbound response = connection.responses.take();
                if (response.stop()) {
                    return;
                }

                var result = NotificationReceipt.UNCONFIRMED;
                try {
                    output.write(response.value());
                    output.newLine();
                    output.flush();
                    result = NotificationReceipt.FLUSHED;
                } finally {
                    connection.releasePermit();
                    response.complete(result);
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (IOException failure) {
            closeQuietly(connection.socket);
        } finally {
            channelLock.lock();

            try {
                connection.failed.set(true);
                channelConnections.remove(connection);
            } finally {
                channelLock.unlock();
            }

            Outbound response;
            while ((response = connection.responses.poll()) != null) {
                if (!response.stop()) {
                    connection.releasePermit();
                    response.complete(NotificationReceipt.NOT_SENT);
                }
            }
        }
    }

    private static void removeStaleDescriptor(Path descriptor) throws IOException {
        if (Files.isSymbolicLink(descriptor)
                || !Files.isRegularFile(descriptor, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Bridge descriptor exists but is not a regular file owned by this user");
        }

        UserPrincipal owner = currentUser();
        if (!owner.equals(Files.getOwner(descriptor))) {
            throw new IOException("Bridge descriptor exists but is owned by another user; it was left untouched");
        }
        verifyPrivatePermissions(descriptor, owner);
        String previousContents = Files.readString(descriptor, StandardCharsets.UTF_8);
        BridgeDescriptor previous;
        try {
            previous = BridgeDescriptor.parse(previousContents);
        } catch (BridgeDescriptor.Invalid invalid) {
            throw new IOException("Existing bridge descriptor is invalid; it was left untouched", invalid);
        }
        if (isPortOccupied(previous.endpoint())) {
            throw new IOException(
                    "Existing bridge descriptor still has a listener or occupied port; it was left untouched");
        }

        if (Files.isSymbolicLink(descriptor)
                || !Files.isRegularFile(descriptor, LinkOption.NOFOLLOW_LINKS)
                || !owner.equals(Files.getOwner(descriptor))
                || !Files.readString(descriptor, StandardCharsets.UTF_8).equals(previousContents)) {
            throw new IOException("Bridge descriptor changed during stale-file verification; it was left untouched");
        }

        Files.delete(descriptor);
    }

    private static boolean isPortOccupied(InetSocketAddress endpoint) throws IOException {
        try (Socket probe = new Socket()) {
            probe.connect(endpoint, STALE_PROBE_TIMEOUT_MILLIS);
            return true;
        } catch (ConnectException refused) {
            return false;
        } catch (IOException failure) {
            throw new IOException("Cannot verify existing bridge descriptor; it was left untouched", failure);
        }
    }

    static UserPrincipal currentUser() throws IOException {
        String username = System.getProperty("user.name");
        if (username == null || username.isBlank()) {
            throw new IOException("Cannot identify current user for bridge descriptor verification");
        }

        try {
            return FileSystems.getDefault().getUserPrincipalLookupService().lookupPrincipalByName(username);
        } catch (IOException | RuntimeException failure) {
            throw new IOException("Cannot identify current user for bridge descriptor verification", failure);
        }
    }

    static void verifyPrivatePermissions(Path path, UserPrincipal owner) throws IOException {
        try {
            Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS);
            if (!permissions.equals(Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE))) {
                throw new IOException("Existing bridge descriptor permissions are not private; it was left untouched");
            }
        } catch (UnsupportedOperationException ignored) {
            AclFileAttributeView view = Files.getFileAttributeView(path, AclFileAttributeView.class);
            if (view == null) {
                throw new IOException("Cannot verify existing bridge descriptor permissions; it was left untouched");
            }

            for (AclEntry entry : view.getAcl()) {
                if (entry.type() == AclEntryType.ALLOW && !owner.equals(entry.principal())
                        && !entry.permissions().isEmpty()) {
                    throw new IOException(
                            "Existing bridge descriptor permissions are not private; it was left untouched");
                }
            }
        }
    }

    private static BufferedReader socketReader(Socket socket) throws IOException {
        return new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
    }

    private static BufferedWriter socketWriter(Socket socket) throws IOException {
        return new BufferedWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8));
    }

    private static String randomToken() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    private static boolean constantTimeEquals(String first, String second) {
        return MessageDigest.isEqual(
                first.getBytes(StandardCharsets.UTF_8), second.getBytes(StandardCharsets.UTF_8));
    }

    static void restrictToOwner(Path path) throws IOException {
        try {
            Files.setPosixFilePermissions(path, Set.of(
                    PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE));
        } catch (UnsupportedOperationException ignored) {
            AclFileAttributeView view = Files.getFileAttributeView(path, AclFileAttributeView.class);
            if (view != null) {
                UserPrincipal currentUser = currentUser();
                UserPrincipal owner = Files.getOwner(path);
                if (!currentUser.equals(owner)) {
                    throw new IOException("Bridge descriptor is not owned by the current user");
                }

                AclEntry ownerAccess = AclEntry.newBuilder()
                        .setType(AclEntryType.ALLOW)
                        .setPrincipal(currentUser)
                        .setPermissions(EnumSet.allOf(AclEntryPermission.class))
                        .build();
                view.setAcl(List.of(ownerAccess));
            } else {
                throw new IOException("Cannot restrict bridge descriptor permissions");
            }
        }
    }

    private static void closeQuietly(Socket socket) {
        try {
            socket.close();
        } catch (IOException ignored) {
        }
    }
}
