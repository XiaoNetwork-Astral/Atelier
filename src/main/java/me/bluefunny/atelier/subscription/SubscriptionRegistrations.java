package me.bluefunny.atelier.subscription;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import me.bluefunny.atelier.bridge.PrivateFile;

/** The local host registration history and its one private ChatGPT login. */
final class SubscriptionRegistrations {
    private static final int MAX_FILE_BYTES = 131_072;
    private static final String HOST_ID = "urn:uuid:[a-f0-9]{8}-[a-f0-9]{4}-4[a-f0-9]{3}-[89ab][a-f0-9]{3}-[a-f0-9]{12}";

    private static final Object STORAGE = new Object();
    private static final Map<RefreshKey, CompletableFuture<RefreshResult>> REFRESHES = new HashMap<>();
    private static final Set<Path> SIGNING_OUT = new HashSet<>();

    private final Path directory;
    private final Path file;
    private final Path loginFile;
    private final boolean posix;

    SubscriptionRegistrations(Path directory) {
        if (!directory.isAbsolute()) {
            throw new IllegalArgumentException("A private absolute directory is required");
        }
        this.directory = directory.normalize();
        this.file = this.directory.resolve("chatgpt-registrations.json");
        this.loginFile = this.directory.resolve("chatgpt-login.json");
        this.posix = directory.getFileSystem().supportedFileAttributeViews().contains("posix");
    }

    List<Registration> accounts() {
        try {
            return Files.notExists(directory, LinkOption.NOFOLLOW_LINKS) ? List.of() : read().registrations;
        } catch (IOException | RuntimeException invalid) {
            throw new SignIn.Failure(SignIn.Reason.LOCAL_STORAGE);
        }
    }

    String hostId() {
        return transact(data -> {
            if (data.hostId != null) {
                return data.hostId;
            }
            String id = "urn:uuid:" + UUID.randomUUID();
            write(new Data(id, List.of()));
            return id;
        });
    }

    SubscriptionLogin save(String hostId, String clientId, String subject, String nonce, String label,
            OpenAiOAuth.Credentials credentials) {
        String subjectHash = subjectHash(hostId, clientId, subject);
        return transact(data -> {
            requireNotSigningOut();
            if (!hostId.equals(data.hostId)) {
                throw new SignIn.Failure(SignIn.Reason.LOCAL_STORAGE);
            }

            Registration registration = null;
            for (Registration entry : data.registrations) {
                if (entry.clientId.equals(clientId)) {
                    if (!OpenAiIdentity.constantTimeEquals(entry.subjectHash, subjectHash)) {
                        throw new SignIn.Failure(SignIn.Reason.ACCOUNT_MISMATCH);
                    }
                    registration = entry;
                    break;
                }
            }
            if (registration == null) {
                var entries = new ArrayList<>(data.registrations);
                registration = new Registration(clientId, subjectHash, entries.size() + 1);
                entries.add(registration);
                data = new Data(hostId, entries);
                write(data);
            }

            // Explicit authorization can replace unusable contents without bypassing private-file checks.
            var login = new SubscriptionLogin(UUID.randomUUID().toString(), hostId, registration, nonce,
                    label == null || label.isBlank() ? null : label, credentials);
            PrivateFile.write(loginFile, login.format());
            return login;
        });
    }

    SubscriptionLogin restore(Instant now) {
        if (Files.notExists(loginFile, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        return transact(data -> {
            var login = readLogin(data);
            if (login != null && login.credentials().refreshToken() == null
                    && !login.credentials().expiresAt().isAfter(now)) {
                Files.deleteIfExists(loginFile);
                return null;
            }
            return login;
        });
    }

    CompletableFuture<RefreshResult> refresh(SubscriptionLogin previous,
            Function<SubscriptionLogin, CompletableFuture<OpenAiOAuth.Credentials>> start) {
        var key = new RefreshKey(directory, previous.id());
        CompletableFuture<RefreshResult> operation;
        synchronized (STORAGE) {
            var current = transact(this::readLogin);
            if (current == null || !previous.id().equals(current.id())) {
                return CompletableFuture.failedFuture(new SignIn.Failure(SignIn.Reason.SIGN_IN_REQUIRED));
            }
            if (!previous.equals(current)) {
                return CompletableFuture.completedFuture(new RefreshResult(current, true));
            }
            operation = REFRESHES.get(key);
            if (operation != null) {
                return operation;
            }

            operation = new CompletableFuture<>();
            REFRESHES.put(key, operation);
        }

        var completion = operation;
        start.apply(previous).whenComplete((credentials, error) -> {
            RefreshResult result = null;
            var failure = error == null ? null : SignIn.safeFailure(error);
            synchronized (STORAGE) {
                try {
                    result = finishRefresh(previous, credentials, failure);
                    failure = null;
                } catch (SignIn.Failure failed) {
                    failure = failed;
                } finally {
                    REFRESHES.remove(key);
                }
            }
            if (failure == null) {
                completion.complete(result);
            } else {
                completion.completeExceptionally(failure);
            }
        });
        return completion;
    }

    private RefreshResult finishRefresh(SubscriptionLogin previous, OpenAiOAuth.Credentials credentials,
            SignIn.Failure failure) {
        return transact(data -> {
            var current = readLogin(data);
            boolean sameLogin = current != null && previous.id().equals(current.id());
            if (sameLogin && !previous.equals(current)) {
                return new RefreshResult(current, true);
            }
            if (failure != null) {
                if (sameLogin && terminal(failure.reason())) {
                    Files.deleteIfExists(loginFile);
                }

                throw failure;
            }
            var updated = previous.withCredentials(credentials);
            if (sameLogin) {
                try {
                    PrivateFile.write(loginFile, updated.format());
                } catch (IOException failed) {
                    Files.deleteIfExists(loginFile);
                    throw failed;
                }
            }
            return new RefreshResult(updated, sameLogin);
        });
    }

    static boolean terminal(SignIn.Reason reason) {
        return switch (reason) {
            case SIGN_IN_REQUIRED, INVALID_CLIENT, INVALID_IDENTITY, ACCOUNT_MISMATCH -> true;
            default -> false;
        };
    }

    void requireNotSigningOut() {
        synchronized (STORAGE) {
            if (SIGNING_OUT.contains(directory)) {
                throw new SignIn.Failure(SignIn.Reason.BUSY);
            }
        }
    }

    void finishSignOut() {
        synchronized (STORAGE) {
            SIGNING_OUT.remove(directory);
        }
    }

    RemovedLogin removeLogin(SubscriptionLogin expected, boolean revoking) {
        if (Files.notExists(loginFile, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        return transact(data -> {
            var current = readLogin(data);
            if (current == null || !expected.id().equals(current.id())) {
                return null;
            }
            Files.deleteIfExists(loginFile);
            if (!revoking) {
                return null;
            }
            SIGNING_OUT.add(directory);
            return new RemovedLogin(current, REFRESHES.get(new RefreshKey(directory, current.id())));
        });
    }

    static boolean issuedClientId(String clientId) {
        return clientId != null && !OpenAiOAuth.DYNAMIC_CLIENT_ID.equals(clientId)
                && clientId.matches("[A-Za-z0-9_-]{1,256}");
    }

    private static String subjectHash(String hostId, String clientId, String subject) {
        return OpenAiIdentity.base64(OpenAiIdentity.sha256(hostId + '\0' + clientId + '\0' + subject));
    }

    private <T> T transact(Transaction<T> operation) {
        synchronized (STORAGE) {
            try {
                if (posix) {
                    Files.createDirectories(directory, PosixFilePermissions.asFileAttribute(
                            PosixFilePermissions.fromString("rwx------")));
                } else {
                    Files.createDirectories(directory);
                }

                checkDirectory();
                Path lockFile = directory.resolve("chatgpt-registrations.lock");
                try (var channel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                        LinkOption.NOFOLLOW_LINKS); var lock = channel.tryLock()) {
                    if (lock == null) {
                        throw new IOException();
                    }
                    return operation.apply(read());
                }
            } catch (SignIn.Failure failure) {
                throw failure;
            } catch (IOException | RuntimeException invalid) {
                throw new SignIn.Failure(SignIn.Reason.LOCAL_STORAGE);
            }
        }
    }

    private SubscriptionLogin readLogin(Data data) throws IOException {
        String content = PrivateFile.read(loginFile);
        return content == null ? null : SubscriptionLogin.parse(content, data.hostId, data.registrations);
    }

    private void checkDirectory() throws IOException {
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException();
        }
    }

    private Data read() throws IOException {
        checkDirectory();
        if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) {
            return new Data(null, List.of());
        }

        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException();
        }
        JsonObject json;
        try (var input = Files.newInputStream(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = input.readNBytes(MAX_FILE_BYTES + 1);
            if (bytes.length > MAX_FILE_BYTES) {
                throw new IOException();
            }

            json = OpenAiIdentity.parseObject(OpenAiIdentity.utf8(bytes));
        }
        String hostId = OpenAiIdentity.string(json, "host_id");
        if (hostId == null || !hostId.matches(HOST_ID)) {
            throw new IOException();
        }

        var registrations = new ArrayList<Registration>();
        var clients = new HashSet<String>();
        for (var element : json.getAsJsonArray("registrations")) {
            var record = element.getAsJsonObject();
            String clientId = OpenAiIdentity.string(record, "client_id");
            String subjectHash = OpenAiIdentity.string(record, "subject_hash");
            if (!issuedClientId(clientId) || !clients.add(clientId) || subjectHash == null
                    || !subjectHash.matches("[A-Za-z0-9_-]{43}")) {
                throw new IOException();
            }

            registrations.add(new Registration(clientId, subjectHash, registrations.size() + 1));
        }
        return new Data(hostId, List.copyOf(registrations));
    }

    private void write(Data data) throws IOException {
        var json = new JsonObject();
        json.addProperty("host_id", data.hostId);
        var registrations = new JsonArray();
        for (Registration entry : data.registrations) {
            var registration = new JsonObject();
            registration.addProperty("client_id", entry.clientId);
            registration.addProperty("subject_hash", entry.subjectHash);
            registrations.add(registration);
        }

        json.add("registrations", registrations);
        byte[] bytes = json.toString().getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_FILE_BYTES) {
            throw new IOException();
        }

        Path temporary = posix
                ? Files.createTempFile(directory, "chatgpt-", ".tmp", PosixFilePermissions.asFileAttribute(
                        PosixFilePermissions.fromString("rw-------")))
                : Files.createTempFile(directory, "chatgpt-", ".tmp");
        try {
            Files.write(temporary, bytes);
            Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    record Registration(String clientId, String subjectHash, int labelNumber) {
        SignIn.Account account() {
            return new SignIn.Account(OpenAiIdentity.base64(OpenAiIdentity.sha256(clientId)), "ChatGPT " + labelNumber);
        }

        boolean matches(String hostId, String subject) {
            return OpenAiIdentity.constantTimeEquals(subjectHash, SubscriptionRegistrations.subjectHash(hostId,
                    clientId, subject));
        }

        @Override
        public String toString() {
            return "Registration[" + labelNumber + "]";
        }
    }

    private record Data(String hostId, List<Registration> registrations) {
    }

    @FunctionalInterface
    private interface Transaction<T> {
        T apply(Data data) throws IOException;
    }

    private record RefreshKey(Path directory, String loginId) {
    }

    record RefreshResult(SubscriptionLogin login, boolean current) {
    }

    record RemovedLogin(SubscriptionLogin login, CompletableFuture<RefreshResult> refresh) {
    }
}
