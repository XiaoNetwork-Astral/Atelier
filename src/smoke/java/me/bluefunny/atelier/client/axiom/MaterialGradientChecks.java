package me.bluefunny.atelier.client.axiom;

import static me.bluefunny.atelier.client.axiom.CanvasExamples.config;
import static me.bluefunny.atelier.client.axiom.CanvasExamples.reject;
import static me.bluefunny.atelier.client.axiom.CanvasExamples.verify;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

final class MaterialGradientChecks {
    private MaterialGradientChecks() {
    }

    static void run() {
        verify(MaterialGradientChecks::endpoints, MaterialGradientChecks::equidistant,
                MaterialGradientChecks::grayscale, MaterialGradientChecks::chromatic,
                MaterialGradientChecks::automatic, MaterialGradientChecks::invalidCounts,
                MaterialGradientChecks::invalidMaterials);
    }

    private static void endpoints() {
        var result = query("{'start':'oak_log','end':'minecraft:quartz_pillar[axis=x]',"
                + "'steps':2,'palette':['stone']}");
        palette(result, "oak_log[axis=y]", "quartz_pillar[axis=x]");
    }

    private static void equidistant() {
        // Both candidates are precisely one half of the endpoint distance from the midpoint.
        var cfg = "{'start':'gray_concrete','end':'red_concrete','steps':3,'palette':";
        var first = query(cfg + "['red_concrete','gray_concrete']}");
        palette(first, "gray_concrete", "red_concrete", "red_concrete");
        var second = query(cfg + "['gray_concrete','red_concrete']}");
        palette(second, "gray_concrete", "gray_concrete", "red_concrete");
        text(second, "tieBreak", "palette_order");
    }

    private static void grayscale() {
        // Neutral Oklab L values: black .213, gray .418, light gray .683, white 1.000.
        // The 2/5 target is .528, below the .551 midpoint between grays; raw RGB would pick light gray.
        var result = query("{'start':'black_concrete','end':'white_concrete','steps':6,"
                + "'palette':['light_gray_concrete','gray_concrete']}");
        palette(result, "black_concrete", "gray_concrete", "gray_concrete", "light_gray_concrete",
                "light_gray_concrete", "white_concrete");
        array(result, "colors", "#191919", "#4C4C4C", "#4C4C4C", "#999999", "#999999", "#FFFFFF");
        text(result, "colorSpace", "Oklab");
        text(result, "paletteSource", "explicit");
    }

    private static void chromatic() {
        // At 1/2, the target is about (.476, .028, -.044); gray is closer than purple despite its L gap.
        // At 3/4, the target is about (.478, -.021, -.093); purple is now closer than gray.
        var result = query("{'start':'red_concrete','end':'blue_concrete','steps':5,"
                + "'palette':['purple_concrete','gray_concrete']}");
        palette(result, "red_concrete", "gray_concrete", "gray_concrete", "purple_concrete", "blue_concrete");
        array(result, "colors", "#993333", "#4C4C4C", "#4C4C4C", "#7F3FB2", "#334CB2");
    }

    private static void automatic() {
        // A same-color interval quantizes to the first default state by name, not the registry order.
        var result = query("{'start':'blue_wool','end':'blue_concrete','steps':4}");
        palette(result, "blue_wool", "blue_concrete", "blue_concrete", "blue_concrete");
        array(result, "colors", "#334CB2", "#334CB2", "#334CB2", "#334CB2");
        text(result, "paletteSource", "vanilla_decorative_blocks");
        text(result, "tieBreak", "block_state_order");
        String source = result.get("colorSource").getAsString();
        if (!source.contains("Unshaded") || !source.contains("map color") || !source.contains("empty block getter")) {
            throw new AssertionError("Expected the world-independent color sampling basis, got " + source);
        }
    }

    private static void invalidCounts() {
        String args = "{'start':'stone','end':'white_concrete'";
        reject(() -> query(args + "}"), "steps");
        reject(() -> query(args + ",'steps':1}"), "steps");
        reject(() -> query(args + ",'steps':65}"), "steps");
        reject(() -> query(args + ",'steps':2.5}"), "integer");
        reject(() -> query(args + ",'steps':'3'}"), "integer");
    }

    private static void invalidMaterials() {
        reject(() -> query("{'end':'stone','steps':2}"), "Missing start");
        reject(() -> query("{'start':'atelier:missing','end':'stone','steps':2}"), "block state for start");
        reject(() -> query("{'start':'stone','end':'oak_log[axis=q]','steps':2}"), "block state for end");
        reject(() -> query("{'start':'stone{}','end':'stone','steps':2}"), "block state for start");
        reject(() -> query("{'start':'air','end':'stone','steps':2}"), "start needs a colored block");
        reject(() -> query("{'start':'stone','end':'water','steps':2}"), "end needs a colored block");
        String args = "{'start':'stone','end':'white_concrete','steps':2,'palette':";
        reject(() -> query(args + "[]}"), "palette entries");
        reject(() -> query(args + "'stone'}"), "palette entries");
        reject(() -> query(args + "[1]}"), "palette[0]");
        reject(() -> query(args + "['stone','chest']}"), "palette[1] needs a colored block");
    }

    private static JsonObject query(String cfg) {
        return MaterialGradient.query(config(cfg));
    }

    private static void palette(JsonObject result, String... paths) {
        var states = new String[paths.length];
        for (int i = 0; i < paths.length; i++) {
            states[i] = "minecraft:" + paths[i];
        }
        array(result, "palette", states);
        if (result.get("steps").getAsInt() != paths.length) {
            throw new AssertionError("Wrong inclusive step count: " + result);
        }
    }

    private static void array(JsonObject result, String field, String... expected) {
        var values = new JsonArray(expected.length);
        for (String value : expected) {
            values.add(value);
        }
        if (!values.equals(result.get(field))) {
            throw new AssertionError("Expected " + field + " " + values + ", got " + result.get(field));
        }
    }

    private static void text(JsonObject result, String field, String expected) {
        if (!expected.equals(result.get(field).getAsString())) {
            throw new AssertionError("Expected " + field + " " + expected + ", got " + result.get(field));
        }
    }
}
