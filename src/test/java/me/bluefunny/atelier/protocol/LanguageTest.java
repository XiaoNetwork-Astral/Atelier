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
    void translationsCoverEnglishKeysAndArguments() throws IOException {
        var en = read("en_us");
        var zh = read("zh_cn");
        assertEquals(en.keySet(), zh.keySet());
        for (String key : en.keySet()) {
            String source = en.get(key).getAsString(), translation = zh.get(key).getAsString();
            assertFalse(source.isBlank() || translation.isBlank(), key);
            assertEquals(PLACEHOLDER.matcher(source).results().count(),
                    PLACEHOLDER.matcher(translation).results().count(), key);
        }
    }
}
