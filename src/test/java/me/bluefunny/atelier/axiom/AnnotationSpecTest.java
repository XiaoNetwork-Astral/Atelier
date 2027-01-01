package me.bluefunny.atelier.axiom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;

import org.junit.jupiter.api.Test;

import net.minecraft.core.BlockPos;

class AnnotationSpecTest {
    @Test
    void editingAndMovingATwoLineSignPreservesItsStyleAndOriginalValue() {
        var input = json("""
                {"mode":"text","points":[[4,68,-9]],"direction":"south","billboard":0,
                 "color":7986943,"scale":0.75,"shadow":false}
                """);
        input.addProperty("text", "入口\n向右走");
        var original = AnnotationSpec.parse(input);
        var snapshot = input.deepCopy();
        input.addProperty("text", "Not the sign");
        input.getAsJsonArray("points").get(0).getAsJsonArray().set(0, new JsonPrimitive(99));

        var patch = json("{\"mode\":\"edit\"}");
        patch.addProperty("text", "入口\n向左走");
        var edited = original.change(patch);
        patch.addProperty("text", "Not the edit");
        var moved = edited.change(json("{\"mode\":\"move\",\"offset\":[-3,2,7]}"));
        var exported = moved.config();
        assertEquals("text", moved.mode());
        assertEquals(List.of(new BlockPos(1, 70, -2)), moved.points());
        assertEquals(new BlockPos(1, 70, -2), moved.bounds().min());
        assertEquals(new BlockPos(1, 70, -2), moved.bounds().max());
        assertEquals("入口\n向左走", exported.get("text").getAsString());
        assertEquals("south", exported.get("direction").getAsString());
        assertEquals(7986943, exported.get("color").getAsInt());
        assertEquals(0, exported.get("billboard").getAsInt());
        assertEquals(0.75, exported.get("scale").getAsDouble());
        assertEquals(false, exported.get("shadow").getAsBoolean());

        exported.getAsJsonArray("points").get(0).getAsJsonArray().set(0, new JsonPrimitive(99));
        exported.remove("text");
        assertThrows(UnsupportedOperationException.class, () -> moved.points().set(0, BlockPos.ZERO));
        var fresh = moved.config();
        assertEquals("入口\n向左走", fresh.get("text").getAsString());
        assertEquals(json("{\"points\":[[1,70,-2]]}").get("points"), fresh.get("points"));
        assertEquals(List.of(new BlockPos(4, 68, -9)), edited.points());
        assertEquals(snapshot, original.config());
    }

    @Test
    void rightHandedRotationsTransformPointsAndGraphicalNormals() {
        var text = spec("{\"mode\":\"text\",\"points\":[[12,23,34]],\"text\":\"Way out\"}");
        var image = spec("""
                {"mode":"image","points":[[12,23,34]],"direction":"east","width":32,"opacity":0.5,
                 "url":"https://example.org/way%20out.png?size=32"}
                """);
        assertRotated(text, "x", 90, new BlockPos(12, 16, 33), "south");
        assertRotated(text, "z", 90, new BlockPos(7, 22, 34), "west");
        var rotatedImage = assertRotated(image, "y", -450, new BlockPos(6, 23, 32), "south");
        assertEquals(32.0, rotatedImage.get("width").getAsDouble());
        assertEquals(0.5, rotatedImage.get("opacity").getAsDouble());
        assertEquals("https://example.org/way%20out.png?size=32", rotatedImage.get("url").getAsString());
        assertEquals("east", image.config().get("direction").getAsString());
        assertEquals(List.of(new BlockPos(12, 23, 34)), image.points());
    }

    @Test
    void defaultPivotRetainsFirstCornerAndRecomputesBoxExtents() {
        var box = spec("{\"mode\":\"box\",\"points\":[[3,4,5],[6,5,9]]}");
        var rotated = box.change(json("{\"mode\":\"rotate\",\"angle\":90}"));
        assertEquals(List.of(new BlockPos(3, 4, 5), new BlockPos(7, 5, 2)), rotated.points());
        assertEquals(new BlockPos(3, 4, 2), rotated.bounds().min());
        assertEquals(new BlockPos(7, 5, 5), rotated.bounds().max());
        assertEquals(box.config(), rotated.change(json("{\"mode\":\"rotate\",\"angle\":-90}")).config());
        var single = spec("{\"mode\":\"box\",\"points\":[[1,2,3]]}");
        assertEquals(single.bounds().min(), single.bounds().max());
    }

    @Test
    void lineAndOutlinePreserveTheirOwnFieldsAndHandleReplacementPoints() {
        var path = "\"points\":[[3,8,3],[1,9,6],[6,7,0]]";
        var draw = spec("{\"mode\":\"draw\",\"width\":0.01," + path + "}");
        assertEquals(0.01, draw.config().get("width").getAsDouble());
        for (String mode : List.of("lines", "freehand")) {
            var outline = spec("{\"mode\":\"" + mode + "\"," + path + "}");
            assertEquals(new BlockPos(1, 7, 0), outline.bounds().min());
            assertEquals(new BlockPos(6, 9, 6), outline.bounds().max());
            var replaced = outline.change(json("{\"mode\":\"edit\",\"points\":[[-2,9,4],[2,1,-6]],\"color\":0}"));
            assertEquals(mode, replaced.mode());
            assertEquals(new BlockPos(-2, 1, -6), replaced.bounds().min());
            assertEquals(new BlockPos(2, 9, 4), replaced.bounds().max());
            assertThrows(IllegalArgumentException.class, () -> outline.change(json("{\"mode\":\"edit\",\"width\":1}")));
        }
    }

    @Test
    void rejectsFieldsFromOtherModesControlsAndInvalidNumericStyles() {
        for (String input : List.of(
                "{\"points\":[[0,0,0]],\"text\":\"Sign\"}",
                "{\"mode\":\"box\",\"points\":[[0,0,0]],\"scope\":\"shared\"}",
                "{\"mode\":\"box\",\"points\":[[0,0,0]],\"duration\":60}",
                "{\"mode\":\"box\",\"points\":[[0,0,0]],\"color\":16777216}",
                "{\"mode\":\"box\",\"points\":[[0,0,0]],\"color\":1.5}",
                "{\"mode\":\"draw\",\"points\":[[0,0,0],[1,0,0]],\"width\":32.00000000000000001}",
                "{\"mode\":\"text\",\"points\":[[0,0,0]],\"text\":\"Sign\",\"billboard\":3}",
                "{\"mode\":\"text\",\"points\":[[0,0,0]],\"text\":\"Sign\",\"opacity\":1}",
                "{\"mode\":\"text\",\"points\":[[0,0,0]],\"text\":\"Sign\",\"scale\":\"1\"}",
                "{\"mode\":\"text\",\"points\":[[0,0,0]],\"text\":\"Sign\",\"shadow\":\"false\"}",
                "{\"mode\":\"image\",\"points\":[[0,0,0]],\"url\":\"https://example.org/a\",\"opacity\":1e-500}")) {
            assertThrows(IllegalArgumentException.class, () -> spec(input), input);
        }
        var text = spec("{\"mode\":\"text\",\"points\":[[0,0,0]],\"text\":\"Sign\"}");
        var snapshot = text.config();
        for (String command : List.of(
                "{\"mode\":\"image\",\"url\":\"https://example.org/a\"}",
                "{\"mode\":\"edit\",\"url\":\"https://example.org/a\"}",
                "{\"mode\":\"edit\",\"revision\":1}",
                "{\"mode\":\"edit\",\"direction\":\"northeast\"}",
                "{\"mode\":\"move\",\"offset\":[0,0,0],\"text\":\"New\"}",
                "{\"mode\":\"move\",\"offset\":[0,1.5,0]}",
                "{\"mode\":\"rotate\",\"angle\":45}",
                "{\"mode\":\"rotate\",\"axis\":\"z\"}",
                "{\"mode\":\"rotate\",\"angle\":360,\"axis\":\"q\"}",
                "{\"mode\":\"rotate\",\"angle\":0,\"center\":[0,0,null]}")) {
            assertThrows(IllegalArgumentException.class, () -> text.change(json(command)), command);
        }
        assertEquals(snapshot, text.config());
    }

    @Test
    void rejectsDegenerateTooLongSparseOrUndisplayableGeometry() {
        for (String input : List.of(
                "{\"mode\":\"draw\",\"points\":[[0,0,0],[0,0,0]]}",
                "{\"mode\":\"draw\",\"points\":[[0,0,0],[600,0,0],[0,0,0]]}",
                "{\"mode\":\"lines\",\"points\":[[0,0,0],[8193,0,0]]}",
                "{\"mode\":\"freehand\",\"points\":[[0,0,0],null,[1,0,0]]}",
                "{\"mode\":\"freehand\",\"points\":[[0,0,0],[1,0,\"0\"]]}",
                "{\"mode\":\"box\",\"points\":[[0,0,0],[1,0,0],[2,0,0]]}",
                "{\"mode\":\"box\",\"points\":[[8388608,0,0]]}",
                "{\"mode\":\"box\",\"points\":[[0,-2049,0]]}",
                "{\"mode\":\"text\",\"points\":[[0,0,0],[1,0,0]],\"text\":\"Sign\"}")) {
            assertThrows(IllegalArgumentException.class, () -> spec(input), input);
        }
        var outline = json("{\"mode\":\"lines\",\"points\":[]}");
        var points = outline.getAsJsonArray("points");
        for (int x = 0; x < 64; x++) {
            var point = new JsonArray(3);
            point.add(x);
            point.add(0);
            point.add(0);
            points.add(point);
        }
        assertEquals(new BlockPos(63, 0, 0), AnnotationSpec.parse(outline).bounds().max());
        points.add(points.get(0));
        assertThrows(IllegalArgumentException.class, () -> AnnotationSpec.parse(outline));
        var edge = spec("{\"mode\":\"box\",\"points\":[[8388607,0,0]]}");
        assertThrows(IllegalArgumentException.class,
                () -> edge.change(json("{\"mode\":\"move\",\"offset\":[2147483647,0,0]}")));
        assertThrows(IllegalArgumentException.class,
                () -> edge.change(json("{\"mode\":\"rotate\",\"axis\":\"z\",\"center\":[0,0,0],\"angle\":90}")));
        assertEquals(List.of(new BlockPos(8388607, 0, 0)), edge.points());
    }

    @Test
    void textAllowsNewlinesAndCountsUtf16ButRejectsSpoofingAndInvisibleText() {
        var sign = json("{\"mode\":\"text\",\"points\":[[0,0,0]]}");
        String limit = "A".repeat(157) + "\n😀";
        sign.addProperty("text", limit);
        assertEquals(limit, AnnotationSpec.parse(sign).config().get("text").getAsString());
        for (String invalid : List.of(limit + "x", "\n\u00a0\u2003", "A\tB", "A\rB", "A\u202eB", "A\u200bB",
                "A\u00a7cB", "A" + (char) 0xd800, "\u0301")) {
            sign.addProperty("text", invalid);
            assertThrows(IllegalArgumentException.class, () -> AnnotationSpec.parse(sign));
        }
    }

    @Test
    void imageAcceptsOnlySyntacticallyCleanHttpsSources() {
        var image = json("{\"mode\":\"image\",\"points\":[[0,0,0]],\"opacity\":0}");
        String clean = "https://example.org:8443/a%20b.png?q=1";
        image.addProperty("url", clean);
        assertEquals(clean, AnnotationSpec.parse(image).config().get("url").getAsString());
        for (String invalid : List.of("http://example.org/a", "https:///a", "https://ex_ample.org/a",
                "https://user:pass@example.org/a", "https://example.org:65536/a", "https://example.org:/a",
                "https://example.org/a%0a", "https://example.org/a?q=%C2%85", "https://example.org/a\n",
                " https://example.org/a", "https://example.org/a#fragment",
                "https://example.org/" + "a".repeat(2048))) {
            image.addProperty("url", invalid);
            assertThrows(IllegalArgumentException.class, () -> AnnotationSpec.parse(image));
        }
    }

    private static JsonObject assertRotated(AnnotationSpec original, String axis, int angle, BlockPos position,
            String orientation) {
        var result = original.change(json("""
                {"mode":"rotate","axis":"%s","center":[10,20,30],"angle":%d}
                """.formatted(axis, angle)));
        assertEquals(List.of(position), result.points());
        var config = result.config();
        assertEquals(orientation, config.get("direction").getAsString());
        return config;
    }

    private static AnnotationSpec spec(String value) {
        return AnnotationSpec.parse(json(value));
    }

    private static JsonObject json(String value) {
        return JsonParser.parseString(value).getAsJsonObject();
    }
}
