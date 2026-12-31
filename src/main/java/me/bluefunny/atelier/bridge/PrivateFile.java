package me.bluefunny.atelier.bridge;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;

/** Small local configuration files that must never become readable by other users. */
public final class PrivateFile {
    private static final int LIMIT = 1024 * 1024;

    private PrivateFile() {
    }

    private static void verify(Path file) throws IOException {
        if (Files.isSymbolicLink(file.getParent()) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                || !Files.getOwner(file, LinkOption.NOFOLLOW_LINKS).equals(LocalBridge.currentUser())) {
            throw new IOException("Invalid private configuration file");
        }

        LocalBridge.verifyPrivatePermissions(file, Files.getOwner(file, LinkOption.NOFOLLOW_LINKS));
    }

    public static String read(Path file) throws IOException {
        if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        verify(file);
        try (var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            var bytes = input.readNBytes(LIMIT + 1);
            if (bytes.length > LIMIT) {
                throw new IOException("Configuration is too large");
            }

            return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        }
    }

    public static void write(Path file, String content) throws IOException {
        var data = content.getBytes(StandardCharsets.UTF_8);
        if (data.length > LIMIT) {
            throw new IOException("Configuration is too large");
        }

        Path folder = file.getParent();
        Files.createDirectories(folder);
        if (!Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Invalid private configuration directory");
        }
        if (!Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) {
            verify(file);
        }

        var temp = Files.createTempFile(folder, ".atelier-", ".tmp");
        try {
            LocalBridge.restrictToOwner(temp);
            verify(temp);
            Files.write(temp, data, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING,
                    LinkOption.NOFOLLOW_LINKS);
            Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
    }
}
