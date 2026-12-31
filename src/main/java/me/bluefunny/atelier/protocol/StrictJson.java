package me.bluefunny.atelier.protocol;

import java.io.EOFException;
import java.io.IOException;
import java.io.StringReader;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonSyntaxException;
import com.google.gson.TypeAdapter;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;

/** Keep strict input handling with the game's Gson 2.10, including its legacy leniency exceptions. */
public final class StrictJson {
    private static final TypeAdapter<JsonElement> ELEMENT = new Gson().getAdapter(JsonElement.class);

    private StrictJson() {
    }

    public static JsonElement parse(String source) {
        return parse(source, false);
    }

    public static JsonObject parseObject(String source) {
        var value = parse(source, true);
        if (value == null || value.isJsonNull()) {
            return null;
        }
        if (value instanceof JsonObject object) {
            return object;
        }
        throw new JsonSyntaxException("Expected an object");
    }

    private static JsonElement parse(String source, boolean allowEmpty) {
        validate(source);
        try (var reader = new JsonReader(new StringReader(source))) {
            reader.setLenient(false);
            if (allowEmpty) {
                try {
                    reader.peek();
                } catch (EOFException empty) {
                    return null;
                }
            }
            JsonElement value = ELEMENT.read(reader);
            if (reader.peek() != JsonToken.END_DOCUMENT) {
                throw new JsonSyntaxException("Trailing content");
            }

            return value;
        } catch (IOException | NumberFormatException e) {
            throw new JsonSyntaxException(e);
        }
    }

    public static void validate(String source) {
        // The old reader accepts case-insensitive keywords, arbitrary control characters
        // inside strings and two non-JSON backslash escapes even in non-lenient mode.
        boolean string = false;
        for (int i = 0; i < source.length(); i++) {
            char c = source.charAt(i);
            if (c == '"') {
                string = !string;
            } else if (string && c == '\\') {
                if (++i == source.length() || "\"\\/bfnrtu".indexOf(source.charAt(i)) < 0) {
                    throw new JsonSyntaxException("Invalid JSON escape");
                }
            } else if (string ? c < 32 : c >= 'A' && c <= 'Z' && !exponent(source, i)) {
                throw new JsonSyntaxException("Invalid JSON character");
            }
        }
    }

    private static boolean exponent(String source, int index) {
        // JsonReader checks the number grammar. An E in truE or falsE is a different token.
        return source.charAt(index) == 'E' && index > 0
                && source.charAt(index - 1) >= '0' && source.charAt(index - 1) <= '9';
    }
}
