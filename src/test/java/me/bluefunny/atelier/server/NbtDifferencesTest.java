package me.bluefunny.atelier.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.List;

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
    void focusedChangesPageInOrderWithoutEchoingEitherImage() {
        var left = new CompoundTag();
        var right = new CompoundTag();
        var leftItems = new CompoundTag();
        var rightItems = new CompoundTag();
        leftItems.putString("z", "secret from the left");
        rightItems.putString("z", "secret from the right");
        leftItems.putInt("a", 1);
        rightItems.putInt("a", 2);
        left.put("container.items", leftItems);
        right.put("container.items", rightItems);
        left.putString("unrelated", "not requested");
        left.putIntArray("indexed", new int[]{5, 12});

        var path = List.of("container.items");
        var a = NbtDifferences.select(left, path);
        var b = NbtDifferences.select(right, path);
        var first = NbtDifferences.paths(a, b, path, NbtDifferences.Cursor.START, 1);
        assertEquals(JsonParser.parseString("[[\"container.items\",\"a\"]]"), first.fields());
        assertNotNull(first.next());
        var last = NbtDifferences.paths(a, b, path, first.next(), 1);
        assertEquals(JsonParser.parseString("[[\"container.items\",\"z\"]]"), last.fields());
        assertNull(last.next());
        var read = NbtDifferences.read(a, path, NbtDifferences.Cursor.START, 1);
        assertEquals(JsonParser.parseString("[{\"path\":[\"container.items\",\"a\"],\"value\":\"1\"}]"), read.fields());
        assertNull(NbtDifferences.select(right, List.of("container", "items")));
        assertEquals("12", NbtDifferences.select(left, List.of("indexed", "1")).toString());
        assertNull(NbtDifferences.select(left, List.of("indexed", "2")));
    }

    @Test
    void aPathTooLargeToDisplayDoesNotPreventContinuingTheDiff() {
        var actual = new CompoundTag();
        actual.putInt("a".repeat(17000), 1);
        actual.putInt("b", 2);

        var first = NbtDifferences.paths(new CompoundTag(), actual, List.of(), NbtDifferences.Cursor.START, 1);
        assertEquals(1, first.omitted());
        assertTrue(first.fields().isEmpty());
        assertNotNull(first.next());
        var last = NbtDifferences.paths(new CompoundTag(), actual, List.of(), first.next(), 1);
        assertEquals(JsonParser.parseString("[[\"b\"]]"), last.fields());
        assertEquals(0, last.omitted());
        assertNull(last.next());
    }

    @Test
    void onlyTheIssuedNextPageCanFinishAReadForThatReader() {
        var tag = new CompoundTag();
        tag.putInt("first", 1);
        tag.putInt("second", 2);
        var pages = new NbtReadPages();
        Object reader = new Object(), mask = new Object();
        var first = NbtDifferences.read(tag, List.of(), NbtDifferences.Cursor.START, 1);
        var progress = pages.advance(null, null, reader, mask, "live read in scope", first, true, null);
        assertFalse(progress.covered());
        String snapshot = progress.snapshot();
        assertThrows(IllegalStateException.class, () -> pages.resume(snapshot, 2, reader, mask));
        assertThrows(IllegalStateException.class, () -> pages.resume(snapshot, 1, new Object(), mask));
        assertThrows(IllegalStateException.class, () -> pages.resume(snapshot, 1, reader, new Object()));

        var receipt = pages.resume(snapshot, 1, reader, mask);
        var last = NbtDifferences.read(tag, List.of(), receipt.cursor(), 1);
        for (String differentScope : List.of("new tag", "diff tool", "another conversation")) {
            assertThrows(IllegalStateException.class,
                    () -> pages.advance(snapshot, receipt, reader, mask, differentScope, last, true, null));
        }
        assertThrows(IllegalStateException.class,
                () -> pages.advance(snapshot, receipt, reader, mask, "live read in scope", last, true, () -> {
                    throw new IllegalStateException("Permission temporarily unavailable");
                }));
        assertTrue(pages.advance(snapshot, receipt, reader, mask, "live read in scope", last, true, null).covered());
        assertThrows(IllegalStateException.class, () -> pages.resume(snapshot, 1, reader, mask));
    }

    @Test
    void explicitRevocationEndsLivePaginationButPreservesIndependentDesignReads() {
        var tag = new CompoundTag();
        tag.putInt("first", 1);
        tag.putInt("second", 2);
        var pages = new NbtReadPages();
        Object reader = new Object(), mask = new Object();
        var first = NbtDifferences.read(tag, List.of(), NbtDifferences.Cursor.START, 1);
        var live = pages.advance(null, null, reader, mask, "live", first, true, null);
        var design = pages.advance(null, null, reader, mask, "design", first, false, null);
        pages.revokeLive(reader);
        assertThrows(IllegalStateException.class, () -> pages.resume(live.snapshot(), 1, reader, mask));

        var receipt = pages.resume(design.snapshot(), 1, reader, mask);
        var last = NbtDifferences.read(tag, List.of(), receipt.cursor(), 1);
        assertTrue(pages.advance(design.snapshot(), receipt, reader, mask, "design", last, false, null).covered());
    }

    @Test
    void aLaterPageCannotMakeUpForAnOmittedField() {
        var tag = new CompoundTag();
        tag.putInt("a".repeat(17000), 1);
        tag.putInt("tail", 2);
        var pages = new NbtReadPages();
        var empty = new CompoundTag();
        Object reader = new Object(), mask = new Object();
        var first = NbtDifferences.paths(empty, tag, List.of(), NbtDifferences.Cursor.START, 1);
        var started = pages.advance(null, null, reader, mask, "diff", first, true, null);
        var receipt = pages.resume(started.snapshot(), first.next().field(), reader, mask);
        var last = NbtDifferences.paths(empty, tag, List.of(), receipt.cursor(), 1);
        assertNull(last.next());
        assertFalse(pages.advance(started.snapshot(), receipt, reader, mask, "diff", last, true, () -> {
            throw new AssertionError("Omitted coverage must not be observed");
        }).covered());
    }

    @Test
    void trialSnapshotsBoundTheEscapedResponseWithoutHidingSmallInput() {
        var tag = new CompoundTag();
        tag.putString("label", "\\".repeat(18000));
        var full = new JsonObject();
        var bounded = new JsonObject();
        for (String field : List.of("input", "decoded", "reloaded")) {
            full.addProperty(field, tag.toString());
            NbtTrial.snapshot(bounded, field, tag);
            assertFalse(bounded.has(field));
            assertTrue(tag.toString().startsWith(bounded.get(field + "Preview").getAsString()));
            assertEquals(tag.toString().length(), bounded.get(field + "Characters").getAsInt());
        }
        assertTrue(full.toString().length() > 200000);
        assertTrue(bounded.toString().length() < 40000);

        tag.putString("label", "\\".repeat(4000));
        assertTrue(tag.toString().length() < 12 * 1024);
        NbtTrial.snapshot(bounded, "escapingDecides", tag);
        assertFalse(bounded.has("escapingDecides"));
        assertTrue(bounded.has("escapingDecidesPreview"));

        tag.putString("label", "Cargo");
        NbtTrial.snapshot(bounded, "small", tag);
        assertEquals(tag.toString(), bounded.get("small").getAsString());
    }

    @Test
    void aLargeReadFieldReassemblesBeforeAdvancingToItsSibling() {
        var tag = new CompoundTag();
        tag.putString("large", "雪𠮷\"".repeat(2500));
        tag.putInt("tail", 2);

        var cursor = NbtDifferences.Cursor.START;
        var reassembled = new StringBuilder();
        for (int pages = 0; pages < 20; pages++) {
            var page = NbtDifferences.read(tag, List.of(), cursor, 1);
            assertEquals(1, page.fields().size());
            var field = page.fields().get(0).getAsJsonObject();
            reassembled.append(field.get("fragment").getAsString());
            cursor = page.next();
            assertNotNull(cursor);
            if (field.get("last").getAsBoolean()) {
                var large = JsonParser.parseString(reassembled.toString()).getAsJsonObject();
                assertEquals(tag.get("large").toString(), large.get("value").getAsString());
                assertEquals("large", large.getAsJsonArray("path").get(0).getAsString());
                assertEquals(1, cursor.field());
                var tail = NbtDifferences.read(tag, List.of(), cursor, 1);
                assertEquals(JsonParser.parseString("[{\"path\":[\"tail\"],\"value\":\"2\"}]"), tail.fields());
                assertNull(tail.next());
                return;
            }
            assertEquals(0, cursor.field());
        }

        throw new AssertionError("Large field did not finish");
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
