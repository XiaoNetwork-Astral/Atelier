package me.bluefunny.atelier.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

import com.google.gson.JsonObject;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;

import org.junit.jupiter.api.Test;

final class LanguageTest {
    private static final Pattern PLACEHOLDER = Pattern.compile("%%|%(?:([1-9][0-9]*)\\$)?s");

    private static JsonObject read(String language) throws IOException {
        var file = Path.of("src/client/resources/assets/atelier/lang", language + ".json");
        var translations = new JsonObject();
        try (var reader = new JsonReader(Files.newBufferedReader(file))) {
            reader.beginObject();
            while (reader.hasNext()) {
                String key = reader.nextName();
                String context = language + " " + key;
                assertFalse(translations.has(key), "Duplicate translation: " + context);
                assertEquals(JsonToken.STRING, reader.peek(), context);
                translations.addProperty(key, reader.nextString());
            }
            reader.endObject();
            assertEquals(JsonToken.END_DOCUMENT, reader.peek(), language);
        }
        return translations;
    }

    private static List<Integer> argumentSlots(String text) {
        var slots = new ArrayList<Integer>();
        var matcher = PLACEHOLDER.matcher(text);
        int next = 1;
        while (matcher.find()) {
            if (!matcher.group().equals("%%")) {
                String position = matcher.group(1);
                slots.add(position == null ? next++ : Integer.parseInt(position));
            }
        }
        slots.sort(null);
        return slots;
    }

    @Test
    void playerLabelsNeverUseDotSeparators() throws IOException {
        var dots = Pattern.compile("[\\u00b7\\u2022\\u2027\\u2219\\u22c5\\u30fb]");
        for (String language : new String[]{"zh_cn", "en_us"}) {
            for (var entry : read(language).entrySet()) {
                assertFalse(dots.matcher(entry.getValue().getAsString()).find(), language + " " + entry.getKey());
            }
        }
    }

    @Test
    void interfaceTextKeepsOnlyNonSentenceDots() throws IOException {
        var stop = Pattern.compile("[。．]|\\.(?=\\s|$|[)\"）])");
        for (String language : new String[]{"zh_cn", "en_us"}) {
            for (var entry : read(language).entrySet()) {
                assertFalse(stop.matcher(entry.getValue().getAsString()).find(), language + " " + entry.getKey());
            }
        }
    }

    @Test
    void translationsCoverEnglishKeysAndArguments() throws IOException {
        var en = read("en_us");
        var zh = read("zh_cn");
        assertEquals(en.keySet(), zh.keySet());
        for (String key : en.keySet()) {
            String source = en.get(key).getAsString();
            String translation = zh.get(key).getAsString();
            assertFalse(source.isBlank() || translation.isBlank(), key);
            assertEquals(argumentSlots(source), argumentSlots(translation), key);
        }
    }

    @Test
    void draftStorageMessagesAcceptTheirArguments() throws IOException {
        assertMessageArguments(Map.of(
                "atelier.scratch.diskReset", 1,
                "atelier.scratch.diskQuotaExceeded", 2,
                "atelier.scratch.diskMeasurement", 2,
                "atelier.scratch.storage_usage", 2,
                "atelier.scratch.storage_at_least", 2,
                "atelier.scratch.storage_unknown", 1));
    }

    @Test
    void draftChoicesIdentifyTheirTargetAndOverloadStage() throws IOException {
        assertMessageArguments(Map.of(
                "atelier.scratch.overload", 4,
                "atelier.scratch.overloads", 1,
                "atelier.scratch.renew_queue", 1,
                "atelier.scratch.renew_plot", 1,
                "atelier.conversation.drafts_delete_detail", 1));
    }

    @Test
    void connectionWarningsIdentifyTheirTargets() throws IOException {
        assertMessageArguments(Map.of(
                "atelier.api.running", 2,
                "atelier.api.pending_route", 2,
                "atelier.api.next_route", 2,
                "atelier.connection.switch_scope", 1,
                "atelier.connection.retry_status", 4,
                "atelier.mcp.running_http", 1,
                "atelier.mcp.shared_scope", 1));
    }

    @Test
    void selectionDecisionsAcceptTheirArguments() throws IOException {
        assertMessageArguments(Map.of(
                "atelier.decision.batch", 1,
                "atelier.team.resize.target", 3,
                "atelier.team.resize.before", 2,
                "atelier.team.resize.after", 2,
                "atelier.team.resize.blocks", 1,
                "atelier.update.confirm", 1,
                "atelier.team.read_only.now", 2,
                "atelier.team.read_only.after", 2,
                "atelier.team.read_only.applied", 1,
                "atelier.differences.index", 2));
    }

    private static void assertMessageArguments(Map<String, Integer> messages) throws IOException {
        for (String language : new String[]{"zh_cn", "en_us"}) {
            var translations = read(language);
            for (var message : messages.entrySet()) {
                String key = message.getKey();
                String context = language + " " + key;
                var text = translations.get(key);
                assertNotNull(text, context);
                assertEquals(IntStream.rangeClosed(1, message.getValue()).boxed().toList(),
                        argumentSlots(text.getAsString()), context);
            }
        }
    }
}
