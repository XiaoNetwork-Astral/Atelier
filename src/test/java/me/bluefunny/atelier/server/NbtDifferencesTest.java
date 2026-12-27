package me.bluefunny.atelier.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.junit.jupiter.api.Test;

import net.minecraft.nbt.CompoundTag;

final class NbtDifferencesTest {
    @Test
    void aDiffReportsTheLimitEvenIfTheLastFieldExactlyFillsThePage() {
        var expected = new CompoundTag();
        for (int count = 1; count <= 129; count++) {
            expected.putInt("key" + count, count);
            if (count >= 127) {
                var result = new JsonObject();
                NbtDifferences.paths(expected, new CompoundTag(), result);
                assertEquals(count >= 128, result.get("pathLimitReached").getAsBoolean());
                assertEquals(Math.min(count, 128), result.getAsJsonArray("changedPaths").size());
            }
        }
    }

    @Test
    void anExactPageHasNoPhantomContinuation() {
        var expected = new CompoundTag();
        for (int i = 0; i < 128; i++) {
            expected.putInt("key" + i, i);
        }

        var actual = new CompoundTag();
        var item = new JsonObject();
        assertNull(NbtDifferences.page(expected, actual, item, NbtDifferences.Cursor.START));
        assertEquals(128, item.getAsJsonArray("nbtChanges").size());
        assertFalse(item.has("nbtIncomplete"));

        expected.putInt("last", 128);
        var cursor = NbtDifferences.page(expected, actual, item, NbtDifferences.Cursor.START);
        assertNotNull(cursor);
        assertEquals(128, cursor.field());
        assertTrue(item.get("nbtIncomplete").getAsBoolean());
        var tail = new JsonObject();
        assertNull(NbtDifferences.page(expected, actual, tail, cursor));
        var fields = tail.getAsJsonArray("nbtChanges");
        assertEquals(1, fields.size());
        assertEquals("last", fields.get(0).getAsJsonObject().getAsJsonArray("path").get(0).getAsString());
    }

    @Test
    void largeFieldsRoundTripAndResumeAtTheNextField() {
        var expected = new CompoundTag();
        expected.putInt("a", 1);
        expected.putString("b", "𠮷引号\"".repeat(2600));
        expected.putInt("c", 3);
        var actual = new CompoundTag();
        actual.putString("b", "gone");
        var cursor = NbtDifferences.Cursor.START;
        var content = new StringBuilder();
        var fields = new JsonArray();
        int pages = 0;
        do {
            var item = new JsonObject();
            cursor = NbtDifferences.page(expected, actual, item, cursor);
            assertEquals(cursor != null, item.has("nbtIncomplete"));
            assertTrue(item.toString().getBytes(StandardCharsets.UTF_8).length <= 17000);

            for (var entry : item.getAsJsonArray("nbtChanges")) {
                var field = entry.getAsJsonObject();
                if (field.has("fragment")) {
                    var fragment = field.get("fragment").getAsString();
                    assertFalse(Character.isHighSurrogate(fragment.charAt(fragment.length() - 1)));
                    content.append(fragment);
                    if (field.get("last").getAsBoolean()) {
                        fields.add(JsonParser.parseString(content.toString()));
                    }
                } else {
                    fields.add(field);
                }
            }

            assertTrue(++pages < 30);
        } while (cursor != null);
        assertTrue(pages > 3);
        assertEquals(3, fields.size());
        assertEquals(expected.get("b").toString(), fields.get(1).getAsJsonObject().get("target").getAsString());
        assertEquals(actual.get("b").toString(), fields.get(1).getAsJsonObject().get("actual").getAsString());
        assertTrue(fields.get(2).getAsJsonObject().get("actual").isJsonNull());
    }
}
