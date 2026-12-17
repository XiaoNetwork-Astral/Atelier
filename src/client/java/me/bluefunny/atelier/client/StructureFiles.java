package me.bluefunny.atelier.client;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Base64;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Pattern;

import com.google.gson.JsonObject;

import me.bluefunny.atelier.AtelierPaths;
import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.protocol.Values;

/** The file name is local to this game instance. Neither side can supply a path. */
final class StructureFiles {
    private static final Pattern NAME = Pattern.compile("[\\p{L}\\p{N}_-]{1,64}");
    private static final Pattern DEVICE = Pattern.compile("(?i)CON|PRN|AUX|NUL|(?:COM|LPT)[0-9¹²³]");

    private StructureFiles() {
    }

    static CompletableFuture<JsonObject> exchange(Path game, ServerLink link, JsonObject args) {
        String name = Values.required(args, "name");
        if (!NAME.matcher(name).matches() || DEVICE.matcher(name).matches() || args.has("data")) {
            throw new IllegalArgumentException("Use a short structure name with letters, digits, _ or - and no suffix");
        }
        var root = AtelierPaths.directory(game);
        var directory = root.resolve("structures");
        var file = directory.resolve(name + ".nbt");
        if (Files.isSymbolicLink(root) || Files.isSymbolicLink(directory)) {
            throw new IllegalArgumentException("Use a local structures directory");
        }
        return switch (Values.required(args, "op")) {
            case "export" -> {
                boolean preview = Values.flag(args, "preview", false);
                if (!preview && Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IllegalArgumentException("Structure already exists. Use another name.");
                }
                yield link.call("structure_export", args).thenApply(reply -> preview ? reply : save(file, reply));
            }
            case "import" -> {
                args.addProperty("data", read(file));
                yield link.call("structure_import", args);
            }
            default -> throw new IllegalArgumentException("Use export or import");
        };
    }

    private static String read(Path file) {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("No such local structure");
        }
        try (var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = input.readNBytes(AtelierPackets.MAX_STRUCTURE_BYTES + 1);
            check(bytes);
            return Base64.getEncoder().encodeToString(bytes);
        } catch (IOException e) {
            throw new IllegalStateException("Unable to read this structure", e);
        }
    }

    private static JsonObject save(Path file, JsonObject reply) {
        if (reply.has("ok") && !reply.get("ok").getAsBoolean()) {
            return reply;
        }
        byte[] bytes = Base64.getDecoder().decode(Values.required(reply, "data"));
        reply.remove("data");
        check(bytes);
        try {
            Files.createDirectories(file.getParent());
            var temporary = Files.createTempFile(file.getParent(), "export-", ".tmp");
            try {
                Files.write(temporary, bytes);
                Files.move(temporary, file);
            } finally {
                Files.deleteIfExists(temporary);
            }
        } catch (FileAlreadyExistsException e) {
            throw new IllegalArgumentException("Structure already exists. Use another name.", e);
        } catch (IOException e) {
            throw new IllegalStateException("Unable to save this structure", e);
        }
        reply.addProperty("file", file.getFileName().toString());
        return reply;
    }

    private static void check(byte[] bytes) {
        if (bytes.length > AtelierPackets.MAX_STRUCTURE_BYTES || bytes.length < 2
                || bytes[0] != (byte) 0x1f || bytes[1] != (byte) 0x8b) {
            throw new IllegalArgumentException("Expected a compressed .nbt structure of at most 120000 bytes");
        }
    }
}
