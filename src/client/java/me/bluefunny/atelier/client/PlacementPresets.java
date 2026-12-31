package me.bluefunny.atelier.client;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.Strictness;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.block.Block;

import me.bluefunny.atelier.config.Toml;
import me.bluefunny.atelier.edit.PlacementRules;

public final class PlacementPresets {
    private static final Gson JSON = new GsonBuilder().setStrictness(Strictness.STRICT).create();

    private final Path path;
    private final Path legacy;
    private JsonObject overrides = new JsonObject();
    private boolean unreadable;

    public PlacementPresets(Path path) {
        this(path, null);
    }

    public PlacementPresets(Path path, Path legacy) {
        this.path = path.toAbsolutePath();
        this.legacy = legacy == null ? null : legacy.toAbsolutePath();
        try {
            overrides = read(true);
        } catch (IOException | RuntimeException failure) {
            unreadable = true;
        }
    }

    private JsonObject read(boolean migrate) throws IOException {
        var rules = Toml.read(path);
        if (rules != null) {
            return checkedRules(rules, false);
        }
        if (legacy == null || Files.notExists(legacy, LinkOption.NOFOLLOW_LINKS)) {
            return new JsonObject();
        }
        if (!Files.isRegularFile(legacy, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(legacy.getParent())) {
            throw new IOException("Invalid legacy placement rule file");
        }

        try (var reader = Files.newBufferedReader(legacy)) {
            rules = checkedRules(JSON.fromJson(reader, JsonObject.class), true);
        }
        if (migrate) {
            Toml.write(path, rules);
        }
        return rules;
    }

    public boolean unreadable() {
        return unreadable;
    }

    private static boolean retired(String field) {
        return field.equals("$nbt") || field.startsWith("$text");
    }

    private static JsonObject checkedRules(JsonObject rules, boolean fromLegacy) throws IOException {
        if (rules == null) {
            throw new IOException("Invalid placement rules");
        }
        for (var value : rules.asMap().values()) {
            if (!(value instanceof JsonObject rule)) {
                throw new IOException("Expected a placement rule table");
            }
            checkRule(rule, fromLegacy);
        }
        return rules;
    }

    private static void checkRule(JsonObject rule, boolean allowRetiredNonScalars) throws IOException {
        var fields = rule.entrySet().iterator();
        while (fields.hasNext()) {
            var field = fields.next();
            var value = field.getValue();
            if (retired(field.getKey())) {
                if (!allowRetiredNonScalars && !value.isJsonPrimitive()) {
                    throw new IOException("Expected a scalar placement setting");
                }
                fields.remove();
            } else {
                if (!value.isJsonPrimitive()) {
                    throw new IOException("Expected a scalar placement setting");
                }
                if (field.getKey().equals("$wax") && !"true".equalsIgnoreCase(value.getAsString())
                        && !"false".equalsIgnoreCase(value.getAsString())) {
                    throw new IOException("Invalid placement wax setting");
                }
            }
        }
    }

    private static String editorValue(String field, JsonElement value) {
        return field.equals("$wax") ? Boolean.toString(value.getAsBoolean()) : value.getAsString();
    }

    JsonObject getOverride(String id) {
        var rule = overrides.getAsJsonObject(id);
        if (rule == null) {
            return null;
        }
        var result = new JsonObject();
        rule.entrySet()
                .forEach(field -> result.addProperty(field.getKey(), editorValue(field.getKey(), field.getValue())));
        return result;
    }

    public JsonObject get(Block block) {
        var rule = getOverride(PlacementRules.id(block));
        return rule == null ? PlacementRules.defaults(block) : rule;
    }

    public boolean save(Block block, JsonObject rule) {
        return block == null
                ? saveOverride(null, null, null)
                : saveOverride(PlacementRules.id(block), rule, PlacementRules.defaults(block));
    }

    boolean saveOverride(String id, JsonObject rule, JsonObject defaults) {
        JsonObject updated;
        try {
            updated = read(false);
            unreadable = false;
        } catch (IOException | RuntimeException failure) {
            unreadable = true;
            return false;
        }

        try {
            if (id == null) {
                updated = new JsonObject();
            } else {
                var candidate = rule.deepCopy();
                checkRule(candidate, true);
                if (matchesDefaults(candidate, defaults)) {
                    updated.remove(id);
                } else {
                    updated.add(id, candidate);
                }
            }
            Toml.write(path, updated);
            overrides = updated;
            return true;
        } catch (IOException | SecurityException failure) {
            return false;
        }
    }

    private static boolean matchesDefaults(JsonObject rule, JsonObject defaults) {
        if (rule.size() != defaults.size()) {
            return false;
        }
        for (var field : defaults.entrySet()) {
            var value = rule.get(field.getKey());
            if (value == null || !editorValue(field.getKey(), value).equals(field.getValue().getAsString())) {
                return false;
            }
        }
        return true;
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
        var id = Identifier.tryParse((bracket < 0 ? spec : spec.substring(0, bracket)).strip());
        if (id != null) {
            String key = id.toString();
            var rule = overrides.get(key);
            if (rule != null && BuiltInRegistries.BLOCK.containsKey(id)) {
                active.add(key, rule.deepCopy());
            }
        }
    }
}
