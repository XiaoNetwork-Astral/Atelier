package me.bluefunny.atelier.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.google.gson.JsonSyntaxException;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

final class StrictJsonTest {
    @ParameterizedTest
    @ValueSource(strings = {"truE", "falsE", "NULL", "[True]", "\"ab\ncd\"", "\"\\'\"", "\"\\\n\"",
            "{\"key\":true} false", "{'k':0}", "1 /*comment*/", "[]\f", "00", "\"\\u12xz\""})
    void rejectsLegacyExtensions(String input) {
        assertThrows(JsonSyntaxException.class, () -> StrictJson.parse(input));
    }

    @Test
    void distinguishesAbsentObjectsFromMalformedDocuments() {
        assertNull(StrictJson.parseObject(" \t\r\n"));
        assertNull(StrictJson.parseObject("null"));
        assertThrows(JsonSyntaxException.class, () -> StrictJson.parseObject("{"));
        assertThrows(JsonSyntaxException.class, () -> StrictJson.parseObject("[]"));
        assertThrows(JsonSyntaxException.class, () -> StrictJson.parseObject("null {}"));
    }

    @Test
    void preservesStringsAndScientificNotation() {
        var values = StrictJson.parse("[1E-2,1.25E+3,\"\\\"truE\\\"\\nA\\\\Z\"]").getAsJsonArray();
        assertEquals(0.01, values.get(0).getAsDouble());
        assertEquals(1250, values.get(1).getAsInt());
        assertEquals("\"truE\"\nA\\Z", values.get(2).getAsString());
    }
}
