package me.bluefunny.atelier.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import me.bluefunny.atelier.config.Toml;

final class PlacementPresetsTest {
    private static final String LEAVES = "minecraft:oak_leaves";
    private static final String COPPER = "minecraft:cut_copper";
    private static final String MISSING_BLOCK = "missingmod:signal";

    @TempDir
    Path directory;

    @Test
    void migratesOnlyPlacementScalarsAndRetainsUnregisteredBlocksAcrossEdits() throws Exception {
        var toml = directory.resolve("atelier/placement.toml");
        var legacy = directory.resolve("placement-rules.json");
        String original = """
                {
                  "minecraft:oak_leaves": {"persistent": false, "$nbt": {"foo": true}, "$text.0": ["old"]},
                  "minecraft:cut_copper": {"$wax": "FALSE", "$text": "old"},
                  "missingmod:signal": {"level": 3, "enabled": false, "facing": "west"}
                }
                """;
        Files.writeString(legacy, original);

        var migrated = new PlacementPresets(toml, legacy);
        assertFalse(migrated.unreadable());
        assertTrue(Files.readString(toml).contains("[\"minecraft:oak_leaves\"]"));
        assertEquals(json("""
                {
                  "minecraft:oak_leaves": {"persistent": false},
                  "minecraft:cut_copper": {"$wax": "FALSE"},
                  "missingmod:signal": {"level": 3, "enabled": false, "facing": "west"}
                }
                """), Toml.read(toml));
        assertEquals(original, Files.readString(legacy));

        var reopened = new PlacementPresets(toml);
        assertEquals(json("{\"persistent\":\"false\"}"), reopened.getOverride(LEAVES));
        assertEquals(json("{\"$wax\":\"false\"}"), reopened.getOverride(COPPER));
        var defaults = json("{\"persistent\":\"true\"}");
        assertTrue(reopened.saveOverride(LEAVES, new JsonObject(), defaults));
        assertEquals(new JsonObject(), new PlacementPresets(toml).getOverride(LEAVES));
        assertTrue(reopened.saveOverride(LEAVES, json("{\"persistent\":true}"), defaults));
        assertNull(new PlacementPresets(toml).getOverride(LEAVES));
        assertEquals(json("""
                {
                  "minecraft:cut_copper": {"$wax": "FALSE"},
                  "missingmod:signal": {"level": 3, "enabled": false, "facing": "west"}
                }
                """), Toml.read(toml));
        assertEquals(original, Files.readString(legacy));
    }

    @Test
    void rejectsCorruptTomlWithoutFallbackAndRereadsRepairedFileBeforeSaving() throws Exception {
        var toml = directory.resolve("placement.toml");
        var legacy = directory.resolve("placement-rules.json");
        Files.writeString(legacy, "{\"minecraft:oak_leaves\":{\"persistent\":false}}");
        var presets = new PlacementPresets(toml, legacy);

        for (String broken : List.of("[unterminated", "not_a_table = true\n", """
                ["minecraft:oak_leaves".extra]
                persistent = false
                """, """
                ["minecraft:cut_copper"]
                "$wax" = "automatic"
                """)) {
            Files.writeString(toml, broken);
            var reopened = new PlacementPresets(toml, legacy);
            assertTrue(reopened.unreadable());
            assertNull(reopened.getOverride(LEAVES));
            assertFalse(presets.save(null, null));
            assertTrue(presets.unreadable());
            assertEquals(json("{\"persistent\":\"false\"}"), presets.getOverride(LEAVES));
            assertEquals(broken, Files.readString(toml));
        }

        Files.writeString(toml, """
                ["missingmod:signal"]
                enabled = false
                """);
        assertTrue(presets.saveOverride(COPPER, json("{\"$wax\":false}"), json("{\"$wax\":\"true\"}")));
        assertFalse(presets.unreadable());
        var reopened = new PlacementPresets(toml, legacy);
        assertNull(reopened.getOverride(LEAVES));
        assertEquals(json("{\"$wax\":\"false\"}"), reopened.getOverride(COPPER));
        assertEquals(json("{\"enabled\":\"false\"}"), reopened.getOverride(MISSING_BLOCK));
    }

    @Test
    void clearWritesAnEmptyTomlThatPreventsLegacyResurrection() throws Exception {
        var toml = directory.resolve("placement.toml");
        var legacy = directory.resolve("placement-rules.json");
        String broken = "{\"minecraft:oak_leaves\":{\"persistent\":null}}";
        Files.writeString(legacy, broken);
        var presets = new PlacementPresets(toml, legacy);
        assertTrue(presets.unreadable());
        assertFalse(presets.save(null, null));
        assertFalse(Files.exists(toml));
        assertEquals(broken, Files.readString(legacy));

        String repaired = "{\"minecraft:oak_leaves\":{\"persistent\":false}}";
        Files.writeString(legacy, repaired);
        assertTrue(presets.save(null, null));
        assertFalse(presets.unreadable());
        assertEquals(new JsonObject(), Toml.read(toml));
        assertNull(new PlacementPresets(toml, legacy).getOverride(LEAVES));
        assertEquals(repaired, Files.readString(legacy));

        Files.writeString(legacy, broken);
        assertFalse(new PlacementPresets(toml, legacy).unreadable());
    }

    @Test
    void failedSerializationLeavesDiskAndActiveRulesUnchanged() throws Exception {
        var toml = directory.resolve("placement.toml");
        String original = """
                ["minecraft:oak_leaves"]
                persistent = false
                """;
        Files.writeString(toml, original);
        var presets = new PlacementPresets(toml);
        var invalid = new JsonObject();
        invalid.addProperty("level", Double.NaN);

        assertFalse(presets.saveOverride(LEAVES, invalid, new JsonObject()));
        assertEquals(original, Files.readString(toml));
        assertEquals(json("{\"persistent\":\"false\"}"), presets.getOverride(LEAVES));
    }

    private static JsonObject json(String value) {
        return JsonParser.parseString(value).getAsJsonObject();
    }
}
