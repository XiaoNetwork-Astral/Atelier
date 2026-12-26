package me.bluefunny.atelier.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.junit.jupiter.api.Test;

final class LanguageTest {
    private static final Pattern PLACEHOLDER = Pattern.compile("%(?:\\d+\\$)?s");

    private static JsonObject read(String language) throws IOException {
        var file = Path.of("src/client/resources/assets/atelier/lang", language + ".json");
        return JsonParser.parseString(Files.readString(file)).getAsJsonObject();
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
            assertEquals(PLACEHOLDER.matcher(source).results().count(),
                    PLACEHOLDER.matcher(translation).results().count(), key);
        }
    }
}
