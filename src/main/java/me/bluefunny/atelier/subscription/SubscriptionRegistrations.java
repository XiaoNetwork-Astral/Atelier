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
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import java.util.function.UnaryOperator;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

/** Only the host ID and its verified registration mappings may reach disk. */
final class SubscriptionRegistrations {
    private static final int MAX_FILE_BYTES = 131_072;
    private static final String HOST_ID = "urn:uuid:[a-f0-9]{8}-[a-f0-9]{4}-4[a-f0-9]{3}-[89ab][a-f0-9]{3}-[a-f0-9]{12}";

    private final Path directory;
    private final Path file;
    private final boolean posix;

    SubscriptionRegistrations(Path directory) {
        if (!directory.isAbsolute()) {
            throw new IllegalArgumentException("A private absolute directory is required");
        }
        this.directory = directory.normalize();
        this.file = this.directory.resolve("chatgpt-registrations.json");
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
        return update(data -> data.hostId == null ? new Data("urn:uuid:" + UUID.randomUUID(), List.of()) : data).hostId;
    }

    Registration register(String hostId, String clientId, String subject) {
        String subjectHash = subjectHash(hostId, clientId, subject);
        Data result = update(data -> {
            if (!hostId.equals(data.hostId)) {
                throw new SignIn.Failure(SignIn.Reason.LOCAL_STORAGE);
            }

            for (Registration entry : data.registrations) {
                if (entry.clientId.equals(clientId)) {
                    if (!OpenAiIdentity.constantTimeEquals(entry.subjectHash, subjectHash)) {
                        throw new SignIn.Failure(SignIn.Reason.ACCOUNT_MISMATCH);
                    }

                    return data;
                }
            }
            var registrations = new ArrayList<>(data.registrations);
            registrations.add(new Registration(clientId, subjectHash, registrations.size() + 1));
            return new Data(hostId, List.copyOf(registrations));
        });
        return result.registrations.stream().filter(entry -> entry.clientId.equals(clientId)).findFirst().orElseThrow();
    }

    static boolean issuedClientId(String clientId) {
        return clientId != null && !OpenAiOAuth.DYNAMIC_CLIENT_ID.equals(clientId)
                && clientId.matches("[A-Za-z0-9_-]{1,256}");
    }

    private static String subjectHash(String hostId, String clientId, String subject) {
        return OpenAiIdentity.base64(OpenAiIdentity.sha256(hostId + '\0' + clientId + '\0' + subject));
    }

    private Data update(UnaryOperator<Data> change) {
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

                Data current = read();
                Data updated = change.apply(current);
                if (updated != current) {
                    write(updated);
                }

                return updated;
            }
        } catch (SignIn.Failure failure) {
            throw failure;
        } catch (IOException | RuntimeException invalid) {
            throw new SignIn.Failure(SignIn.Reason.LOCAL_STORAGE);
        }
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
}
