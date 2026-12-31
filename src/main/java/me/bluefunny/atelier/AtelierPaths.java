package me.bluefunny.atelier;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

/** Reuse an existing installation in place. Never copy or merge private files. */
public final class AtelierPaths {
    private static final String[] LEGACY_CONFIGURATION = {
            "workspace.properties", "placement-rules.json", "mcp-settings.json",
            "api-profiles.json", "http-consents.txt"
    };

    private AtelierPaths() {
    }

    public static Path directory(Path parent) {
        return existing(configuration(parent), legacy(parent));
    }

    public static Path configuration(Path config) {
        return config.resolve("atelier");
    }

    public static Path legacy(Path parent) {
        return parent.resolve("axiom-atelier");
    }

    public static Path legacyConfiguration(Path current, Path legacy) {
        if (Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS)) {
            // A single old setting identifies the installation. Its readers must reject malformed files,
            // not replace them with settings or credentials from the other installation.
            for (String name : LEGACY_CONFIGURATION) {
                if (!Files.notExists(current.resolve(name), LinkOption.NOFOLLOW_LINKS)) {
                    return current;
                }
            }
        } else if (!Files.notExists(current, LinkOption.NOFOLLOW_LINKS)) {
            return current;
        }

        return Files.isDirectory(legacy, LinkOption.NOFOLLOW_LINKS) ? legacy : current;
    }

    public static Path conversationDirectory(Path current, Path legacy) {
        // New configuration files do not supersede a conversation archive in the old directory.
        return Files.notExists(current.resolve("conversations"), LinkOption.NOFOLLOW_LINKS)
                && Files.isDirectory(legacy, LinkOption.NOFOLLOW_LINKS)
                && Files.isDirectory(legacy.resolve("conversations"), LinkOption.NOFOLLOW_LINKS)
                        ? legacy
                        : current;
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
