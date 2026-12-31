package me.bluefunny.atelier.client.axiom;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.moulberry.axiom.mask.LuaHelper;

import org.luaj.vm2.LuaTable;
import org.luaj.vm2.LuaValue;

import net.minecraft.world.level.block.Blocks;

import me.bluefunny.atelier.protocol.Values;

/** Bind literal values once per program. Declarations never become script source. */
final class ScriptParameters {
    private ScriptParameters() {
    }

    static LuaTable bind(JsonObject cfg) {
        var result = new LuaTable();
        var bindings = cfg.has("variables") ? object(cfg.get("variables"), "variables") : null;
        if (!cfg.has("parameters")) {
            if (bindings != null) {
                bindings.entrySet().forEach(e -> result.set(e.getKey(), variable(e.getKey(), e.getValue())));
            }
            return result;
        }
        var groups = object(cfg.get("parameters"), "parameters");
        if (groups.isEmpty() || groups.size() > 16) {
            throw new IllegalArgumentException("parameters needs 1 to 16 groups");
        }
        checkOverrides(bindings, groups, "variables");
        int count = 0;
        for (var entry : groups.entrySet()) {
            String group = entry.getKey();
            var declarations = object(entry.getValue(), "parameters." + group);
            count += declarations.size();
            if (group.isBlank() || group.length() > 64 || group.contains(".") || declarations.isEmpty() || count > 64) {
                throw new IllegalArgumentException(
                        "Use nonempty groups without dots in the name and at most 64 fields in total");
            }
            var supplied = bindings != null && bindings.has(group)
                    ? object(bindings.get(group), "variables." + group)
                    : null;
            checkOverrides(supplied, declarations, "variables." + group);
            for (var field : declarations.entrySet()) {
                String key = field.getKey();
                if (key.isBlank() || key.length() > 64) {
                    throw new IllegalArgumentException("Expected a parameter name of 1 to 64 characters");
                }
                String path = group + "." + key;
                var spec = object(field.getValue(), "parameters." + path);
                String type = Values.required(spec, "type");
                boolean numeric = type.equals("integer") || type.equals("float");
                for (String name : spec.keySet()) {
                    if (!(name.equals("type") || name.equals("default")
                            || numeric && (name.equals("min") || name.equals("max")))) {
                        throw new IllegalArgumentException("Unsupported parameters." + path + "." + name);
                    }
                }
                var value = spec.has("default") ? parameter(path, spec, type, spec, "default") : null;
                if (supplied != null && supplied.has(key)) {
                    value = parameter(path, spec, type, supplied, key);
                }
                if (value == null) {
                    throw new IllegalArgumentException("Missing variables." + path);
                }
                result.set(path, value);
            }
        }
        return result;
    }

    private static JsonObject object(JsonElement value, String name) {
        if (!value.isJsonObject()) {
            throw new IllegalArgumentException(name + " must be an object");
        }
        return value.getAsJsonObject();
    }

    private static void checkOverrides(JsonObject input, JsonObject declared, String path) {
        if (input != null) {
            for (String field : input.keySet()) {
                if (!declared.has(field)) {
                    throw new IllegalArgumentException("Undeclared " + path + "." + field);
                }
            }
        }
    }

    private static LuaValue parameter(String path, JsonObject spec, String type, JsonObject input, String key) {
        try {
            return switch (type) {
                case "boolean" -> LuaValue.valueOf(Values.flag(input, key, false));
                case "integer" -> {
                    int min = Values.integer(spec, "min", -1_000_000_000, -1_000_000_000, 1_000_000_000);
                    int max = Values.integer(spec, "max", 1_000_000_000, min, 1_000_000_000);
                    yield LuaValue.valueOf(Values.integer(input, key, 0, min, max));
                }
                case "float" -> {
                    double min = Canvas.number(spec, "min", -1e9, -1e9, 1e9);
                    double max = Canvas.number(spec, "max", 1e9, min, 1e9);
                    yield LuaValue.valueOf(Canvas.number(input.get(key), key, min, max));
                }
                case "block" -> blockVariable(Values.required(input, key));
                default -> throw new IllegalArgumentException("Expected boolean, integer, float or block");
            };
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Invalid Lua parameter " + path + ": " + e.getMessage(), e);
        }
    }

    private static LuaValue blockVariable(String text) {
        var state = Canvas.state(text);
        if (state.is(Blocks.VOID_AIR)) {
            throw new IllegalArgumentException("VOID_AIR is not a Lua brush material");
        }
        return LuaValue.valueOf(LuaHelper.stateToInternalId(state));
    }

    private static LuaValue variable(String name, JsonElement value) {
        if (value.isJsonPrimitive()) {
            var primitive = value.getAsJsonPrimitive();
            if (primitive.isBoolean()) {
                return LuaValue.valueOf(primitive.getAsBoolean());
            }
            if (primitive.isNumber()) {
                return LuaValue.valueOf(Canvas.number(primitive, "variables." + name, -1e9, 1e9));
            }
            if (primitive.isString()) {
                return blockVariable(primitive.getAsString());
            }
        }
        throw new IllegalArgumentException("variables." + name + " must be a boolean, number or block state string");
    }
}
