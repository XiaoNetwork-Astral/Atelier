package me.bluefunny.atelier;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

/** Reuse an existing installation in place. Never copy or merge private files. */
public final class AtelierPaths {
    private AtelierPaths() {
    }

    public static Path directory(Path parent) {
        return existing(parent.resolve("atelier"), parent.resolve("axiom-atelier"));
    }

    public static Path registrations(Path home) {
        return existing(home.resolve(".atelier/chatgpt"), home.resolve(".axiom-atelier/chatgpt"));
    }

    private static Path existing(Path current, Path legacy) {
        return Files.notExists(current, LinkOption.NOFOLLOW_LINKS)
                && Files.isDirectory(legacy, LinkOption.NOFOLLOW_LINKS)
                        ? legacy
                        : current;
    }
}
