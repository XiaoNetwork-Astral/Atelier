package me.bluefunny.atelier.client.ui;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.List;
import java.util.Properties;
import java.util.Set;

import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;

import me.bluefunny.atelier.client.AtelierClient;

/** Isolates persistent preferences between offline suite groups, not between worlds in one group. */
public final class SuitePreferences {
    private SuitePreferences() {
    }

    public static void requireFreshDirectory(Minecraft client) {
        try {
            Path game = client.gameDirectory.toPath().toRealPath();
            Path config = FabricLoader.getInstance().getConfigDir().toAbsolutePath().normalize();
            var session = AtelierClient.session();
            Path current = session.configDirectory().toAbsolutePath().normalize();
            if (!config.equals(game.resolve("config")) || Files.isSymbolicLink(config)
                    || !current.equals(config.resolve("atelier")) || session.workspace().selectedMode() != null) {
                throw new IllegalArgumentException("The offline suite requires a new local Atelier profile");
            }
            for (String name : List.of("axiom-atelier", "atelier-selections.txt", "atelier-scratch.properties")) {
                if (!Files.notExists(config.resolve(name), LinkOption.NOFOLLOW_LINKS)) {
                    throw new IllegalArgumentException("The offline suite refuses legacy Atelier files");
                }
            }

            // Entry points can write defaults before Fabric calls the first test.
            var defaults = Set.of(current.resolve("connection.toml"), current.resolve("interface.toml"),
                    current.resolve("selection.toml"), current.resolve("selection-limits.toml"),
                    current.resolve("state/guidance.toml"));
            long start = ManagementFactory.getRuntimeMXBean().getStartTime();
            if (!Files.notExists(current, LinkOption.NOFOLLOW_LINKS)) {
                try (var contents = Files.walk(current)) {
                    var paths = contents.iterator();
                    while (paths.hasNext()) {
                        Path path = paths.next();
                        var attrs = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                        if (!attrs.isDirectory() && (!attrs.isRegularFile() || !defaults.contains(path)
                                || attrs.creationTime().toMillis() < start
                                || attrs.lastModifiedTime().toMillis() < start)) {
                            throw new IllegalArgumentException("The offline suite refuses existing Atelier data");
                        }
                    }
                }
            }
            Path saves = game.resolve("saves");
            if (!Files.notExists(saves, LinkOption.NOFOLLOW_LINKS)) {
                if (!Files.isDirectory(saves, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IllegalArgumentException("The offline suite refuses linked saves");
                }
                try (var worlds = Files.list(saves)) {
                    if (worlds.findAny().isPresent()) {
                        throw new IllegalArgumentException("The offline suite refuses existing worlds");
                    }
                }
            }
        } catch (IOException failure) {
            throw new UncheckedIOException("Could not check the offline suite directory", failure);
        }
    }

    public static Runnable capture() {
        var session = AtelierClient.session();
        var workspace = session.workspace();
        Path directory = session.configDirectory();
        var original = (Properties) settings(workspace).clone();
        int left = workspace.left;
        int top = workspace.top;
        return () -> {
            // Apply through the production writer so its TOML snapshots match what the next group reads.
            var draft = workspace.edit();
            var values = settings(draft);
            values.clear();
            values.putAll(original);
            try {
                workspace.apply(draft);
                workspace.left = left;
                workspace.top = top;
                for (String name : List.of("api.toml", "mcp.toml", "runtime/http-consents.txt")) {
                    var path = directory.resolve(name);
                    if (Files.isSymbolicLink(path.getParent()) || Files.isSymbolicLink(directory)) {
                        throw new IOException("Suite configuration directory was replaced by a link");
                    }
                    Files.deleteIfExists(path);
                }
            } catch (IOException failure) {
                throw new UncheckedIOException("Could not restore Atelier suite preferences", failure);
            }
        };
    }

    private static Properties settings(Workspace workspace) {
        try {
            var field = Workspace.class.getDeclaredField("settings");
            field.setAccessible(true);
            return (Properties) field.get(workspace);
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError("Could not isolate Atelier suite preferences", failure);
        }
    }
}
