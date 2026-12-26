package me.bluefunny.atelier.client;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.block.Block;

import me.bluefunny.atelier.edit.PlacementRules;

public final class PlacementPresets {
    private final Path path;
    private JsonObject overrides = new JsonObject();
    private boolean unreadable;

    public PlacementPresets(Path path) {
        this.path = path;
        if (Files.isRegularFile(path)) {
            try (var reader = Files.newBufferedReader(path)) {
                overrides = JsonParser.parseReader(reader).getAsJsonObject();
            } catch (RuntimeException | IOException ex) {
                unreadable = true;
            }
        }
    }

    public boolean unreadable() {
        return unreadable;
    }

    private static JsonObject states(JsonObject rule) {
        var copy = rule.deepCopy();
        copy.keySet().removeIf(k -> k.equals("$nbt") || k.startsWith("$text"));
        return copy;
    }

    public JsonObject get(Block block) {
        String key = PlacementRules.id(block);
        var value = overrides.get(key);
        return value == null
                ? PlacementRules.defaults(block)
                : value.isJsonObject() ? states(value.getAsJsonObject()) : new JsonObject();
    }

    public boolean save(Block block, JsonObject rule) {
        if (unreadable && block != null) {
            return false;
        }
        JsonObject updated = block == null ? new JsonObject() : overrides.deepCopy();
        if (block != null) {
            String key = PlacementRules.id(block);
            rule = states(rule);
            if (rule.equals(PlacementRules.defaults(block))) {
                updated.remove(key);
            } else {
                updated.add(key, rule.deepCopy());
            }
        }

        try {
            Files.createDirectories(path.getParent());
            var temporary = path.resolveSibling(path.getFileName() + ".tmp");
            Files.writeString(temporary, updated.toString());
            Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            overrides = updated;
            unreadable = false;
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    public void attach(JsonObject args) {
        args.remove("placementRules");
        if (overrides.isEmpty() || !args.has("parts") || !args.get("parts").isJsonArray()) {
            return;
        }

        var active = new JsonObject();
        for (var part : args.getAsJsonArray("parts")) {
            if (part.isJsonObject()) {
                var p = part.getAsJsonObject();
                collect(p, active);
                if (p.has("palette") && p.get("palette").isJsonArray()) {
                    for (var entry : p.getAsJsonArray("palette")) {
                        if (entry.isJsonObject()) {
                            collect(entry.getAsJsonObject(), active);
                        }
                    }
                }
            }
        }

        if (!active.isEmpty()) {
            args.add("placementRules", active);
        }
    }

    private void collect(JsonObject part, JsonObject active) {
        if (!part.has("block") || !part.get("block").isJsonPrimitive()) {
            return;
        }
        String spec = part.get("block").getAsString();
        int bracket = spec.indexOf('[');
        var id = ResourceLocation.tryParse((bracket < 0 ? spec : spec.substring(0, bracket)).strip());
        if (id != null && overrides.has(id.toString()) && BuiltInRegistries.BLOCK.containsKey(id)) {
            active.add(id.toString(), get(BuiltInRegistries.BLOCK.getValue(id)));
        }
    }
}
