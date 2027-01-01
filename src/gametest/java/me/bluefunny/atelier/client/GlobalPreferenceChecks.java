package me.bluefunny.atelier.client;

import java.io.IOException;
import java.net.URI;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.List;
import java.util.UUID;

import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.block.Blocks;

import me.bluefunny.atelier.client.AtelierSession.Mode;
import me.bluefunny.atelier.client.ui.Workspace;
import me.bluefunny.atelier.config.Toml;
import me.bluefunny.atelier.edit.PlacementRules;
import me.bluefunny.atelier.protocol.ApiOptions;
import me.bluefunny.atelier.protocol.ApiProfile;
import me.bluefunny.atelier.protocol.ConversationStore;
import me.bluefunny.atelier.protocol.ConversationStore.Chat;
import me.bluefunny.atelier.protocol.ConversationStore.Message;
import me.bluefunny.atelier.protocol.ConversationStore.Page;

final class GlobalPreferenceChecks {
    private GlobalPreferenceChecks() {
    }

    static void run() {
        try (var fixture = new Fixture(Files.createTempDirectory("atelier-scope-"))) {
            checkPreferences(fixture.directory());
            checkPlacement(fixture.directory().resolve("config/atelier/placement.toml"));
        } catch (IOException failure) {
            throw new AssertionError("Could not replay isolated global preferences and placement rules", failure);
        }
    }

    // Replay two on-disk world histories independently of the live game's connection.
    private static void checkPreferences(Path directory) throws IOException {
        var config = Files.createDirectories(directory.resolve("config/atelier"));
        var legacy = Files.createDirectories(directory.resolve("legacy"));
        var player = new UUID(0, 1);
        String alpha = "save:scope-alpha";
        String bravo = "save:scope-bravo";
        String alphaKey = ConversationStore.key(player + ":" + alpha);
        String bravoKey = ConversationStore.key(player + ":" + bravo);
        String codex = "CODEX:scope-old-codex";
        var options = ApiOptions.defaults("scope-fixture", false);
        var first = new ApiProfile(URI.create("https://scope.invalid/alpha/v1"), "scope-old-synthetic-key", options);
        var last = new ApiProfile(URI.create("https://scope.invalid/bravo/v1"), "scope-last-synthetic-key", options);
        String firstProvider = first.providerKey();
        Files.writeString(legacy.resolve("workspace.properties"), """
                connection=API
                connection.%s=CODEX
                connection.%s.CODEX=%s
                connection.%s=API
                connection.%s.API=%s
                """.formatted(alphaKey, alphaKey, codex, bravoKey, bravoKey, firstProvider));

        var history = directory.resolve("history");
        seed(history, player, alpha, codex, "Old Alpha Codex transcript", 2);
        seed(history, player, bravo, firstProvider, "Old Bravo API transcript", 3);
        var workspace = new Workspace(config, legacy);
        require(workspace.selectedMode() == Mode.API, "Per-world preferences overrode the explicit global mode");

        var profileFile = config.resolve("api.toml");
        var profiles = new ApiProfile.Store(profileFile, legacy.resolve("api-profiles.json"));
        var defaults = ApiProfile.defaults();
        require(profiles.selected() == null && defaults.endpoint().equals(URI.create("https://api.deepseek.com"))
                && defaults.key().isEmpty(), "A fresh direct configuration did not default to unsigned-in DeepSeek");
        profiles.save(first);
        workspace.rememberProvider(firstProvider);
        workspace = new Workspace(config, legacy);
        require(firstProvider.equals(workspace.selectedProvider()), "The first global provider was not saved");
        require(profiles.credential(last.endpoint()).isEmpty(), "A new address reused the old direct credential");

        profiles.save(last);
        String lastProvider = last.providerKey();
        workspace.rememberProvider(lastProvider);
        String editedKey = "scope-edited-synthetic-key";
        Files.writeString(profileFile, Files.readString(profileFile).replace(last.key(), editedKey));
        profiles = new ApiProfile.Store(profileFile, legacy.resolve("api-profiles.json"));
        require(profiles.credential(first.endpoint()).isEmpty()
                && editedKey.equals(profiles.credential(last.endpoint())),
                "A reopened direct profile ignored the manual key edit or retained the previous login");
        require(lastProvider.equals(profiles.selected().providerKey()),
                "Editing the key changed the direct provider");

        for (String world : List.of(alpha, bravo)) {
            workspace = new Workspace(config, legacy);
            String historicalProvider = world.equals(alpha) ? codex : firstProvider;
            var pages = new ConversationStore(history, player, world).read();
            require(pages.size() == 1 && historicalProvider.equals(pages.getFirst().provider()),
                    "The replay did not preserve separate archives for the two worlds");
            require(workspace.selectedMode() == Mode.API && lastProvider.equals(workspace.selectedProvider())
                    && !historicalProvider.equals(workspace.selectedProvider()),
                    "A historical mode or different provider replaced the last global provider");
        }
    }

    private static void seed(Path directory, UUID player, String world, String provider, String text, long scope)
            throws IOException {
        var store = new ConversationStore(directory, player, world);
        store.read();
        var chat = new Chat(1, null, "", "", "", "", null, "", List.of(new Message("Fixture", text, true)),
                new UUID(0, scope), false, "");
        store.write(List.of(new Page(provider, 0, List.of(chat))));
    }

    private static void checkPlacement(Path file) throws IOException {
        String leaves = "minecraft:oak_leaves";
        String copper = "minecraft:copper_block";
        String missing = "atelier_scope_missing:signal";
        Files.writeString(file, """
                ["minecraft:oak_leaves"]
                persistent = false

                ["minecraft:copper_block"]
                "$wax" = false

                ["atelier_scope_missing:signal"]
                enabled = false
                """);
        var presets = new PlacementPresets(file);
        require(!presets.unreadable() && !BuiltInRegistries.BLOCK.containsKey(ResourceLocation.tryParse(missing)),
                "The placement fixture was unreadable or the absent block was registered");
        var copperBlock = BuiltInRegistries.BLOCK.getValue(ResourceLocation.tryParse(copper));
        require("true".equals(PlacementRules.defaults(Blocks.OAK_LEAVES).get("persistent").getAsString())
                && "false".equals(presets.get(Blocks.OAK_LEAVES).get("persistent").getAsString())
                && "true".equals(PlacementRules.defaults(copperBlock).get("$wax").getAsString())
                && "false".equals(presets.get(copperBlock).get("$wax").getAsString()),
                "The TOML overrides did not disable leaf persistence and copper wax defaults");

        var args = JsonParser.parseString("""
                {"parts":[{"block":"minecraft:oak_leaves[distance=2]"},
                  {"palette":[{"block":"minecraft:copper_block"},{"block":"atelier_scope_missing:signal"}]}]}
                """).getAsJsonObject();
        presets.attach(args);
        var sent = args.getAsJsonObject("placementRules");
        var disabled = new JsonPrimitive(false);
        require(sent != null && sent.size() == 2 && disabled.equals(sent.getAsJsonObject(leaves).get("persistent"))
                && disabled.equals(sent.getAsJsonObject(copper).get("$wax")) && !sent.has(missing),
                "The build payload must send the registered false overrides without the missing mod rule");

        require(presets.save(Blocks.BIRCH_LEAVES, presets.get(Blocks.OAK_LEAVES)),
                "Could not save a registered block override");
        var retained = Toml.read(file).getAsJsonObject(missing);
        require(retained != null && disabled.equals(retained.get("enabled")),
                "Saving a registered block discarded the missing mod rule");
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private record Fixture(Path directory) implements AutoCloseable {
        @Override
        public void close() throws IOException {
            Files.walkFileTree(directory, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                    Files.delete(file);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path path, IOException failure) throws IOException {
                    if (failure != null) {
                        throw failure;
                    }
                    Files.delete(path);
                    return FileVisitResult.CONTINUE;
                }
            });
        }
    }
}
