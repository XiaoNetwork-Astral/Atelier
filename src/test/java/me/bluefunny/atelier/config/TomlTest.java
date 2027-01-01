package me.bluefunny.atelier.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class TomlTest {
    @TempDir
    Path directory;

    @Test
    void readsHandwrittenTablesAndDistinguishesDottedPathsFromQuotedKeys() throws IOException {
        var file = directory.resolve("module.toml");
        assertNull(Toml.read(file));
        String settings = """
                # Lines can be indented and use CRLF.
                \tmodel . name \t= true# trailing comment
                'model.name' = 'C:\\new#folder'
                model . fallback = "say \\\"hi\\\"\\t#\\\\\\u0023\\U0001F642" # trailing comment
                "" = "empty key"

                [ world . "build.x" ] # nested table
                ready = true
                [ world ] # declare a previously implicit parent
                visible = false
                [ model.details ] # extend a table created by dotted keys
                '' = 'ok'
                [ "flat.table".child ]
                """.replace("\n", "\r\n") + "value = 7";
        Files.writeString(file, settings);

        var root = Toml.read(file);
        assertEquals("C:\\new#folder", root.get("model.name").getAsString());
        assertEquals("empty key", root.get("").getAsString());
        var model = root.getAsJsonObject("model");
        assertTrue(model.get("name").getAsBoolean());
        assertEquals("say \"hi\"\t#\\#🙂", model.get("fallback").getAsString());
        assertEquals("ok", model.getAsJsonObject("details").get("").getAsString());
        var world = root.getAsJsonObject("world");
        assertFalse(world.get("visible").getAsBoolean());
        assertTrue(world.getAsJsonObject("build.x").get("ready").getAsBoolean());
        assertEquals(7L, root.getAsJsonObject("flat.table").getAsJsonObject("child").get("value").getAsLong());
    }

    @Test
    void rejectsDuplicateDefinitionsAndTableValueConflicts() throws IOException {
        var file = directory.resolve("duplicate.toml");
        for (String entry : List.of(
                "key = 1\n'key' = 2",
                "[table]\n[\"ta\\u0062le\"]",
                "[a.b]\n[a . 'b']",
                "a.b = 1\n'a'.\"b\" = 2",
                "a.b = 1\n[a]",
                "a.b.c = 1\n[a.b]",
                "[a.b]\n[a]\nb.c = 1",
                "[a.b.c]\n[a]\nb.d = 1\n[a.b]",
                "a = 1\n[a.b]",
                "[a.b]\n[a]\nb = 1",
                "a.b = 1\na.b.c = 2")) {
            Files.writeString(file, entry);
            assertThrows(IOException.class, () -> Toml.read(file), entry);
        }
    }

    @Test
    void acceptsSignedIntegerLimitsAndFiniteDecimalValues() throws IOException {
        var file = directory.resolve("numbers.toml");
        Files.writeString(file, """
                min = -9_223_372_036_854_775_808
                max = +9_223_372_036_854_775_807
                decimal = +1_2.3_4E-1
                largest = 1.7976931348623157e308
                smallest = 4.9e-324
                signed_zero = -0.0
                """);
        var values = Toml.read(file);
        assertEquals(Long.MIN_VALUE, values.get("min").getAsLong());
        assertEquals(Long.MAX_VALUE, assertInstanceOf(Long.class, values.get("max").getAsNumber()).longValue());
        assertEquals(new BigDecimal("1.234"), values.get("decimal").getAsBigDecimal());
        assertEquals(Double.MAX_VALUE, values.get("largest").getAsDouble());
        assertEquals(Double.MIN_VALUE, values.get("smallest").getAsDouble());
        assertEquals(Long.MIN_VALUE, Double.doubleToRawLongBits(values.get("signed_zero").getAsDouble()));
    }

    @Test
    void rejectsOutOfRangeNumbersAndUnsupportedValuesWithoutEchoingSource() throws IOException {
        var file = directory.resolve("invalid.toml");
        for (String value : List.of(
                "9223372036854775808", "-9223372036854775809", "1e309", "1e-325", "1e99999999999999999999",
                "012", "1__2", "1_", "1._0", "1.", ".5", "1e+", "1e_2",
                "inf", "nan", "0x10", "2026-01-01", "[1]", "{ a = 1 }", "null", "TRUE",
                "\"\"\"multiline\"\"\"", "'''multiline'''", "true false", "", "\"unterminated", "\"a\\q\"")) {
            Files.writeString(file, "# valid first line\r\nkey = " + value + " # credential-fixture\r\n");
            var error = assertThrows(IOException.class, () -> Toml.read(file), value);
            assertEquals("Invalid or unsupported TOML at line 2", error.getMessage());
            assertNull(error.getCause());
        }
        assertThrows(IOException.class, () -> Toml.parse("[[array_of_tables]]"));
    }

    @Test
    void rejectsRawControlsAndInvalidUnicodeButAllowsEscapedControls() throws IOException {
        var file = directory.resolve("unicode.toml");
        Files.writeString(file, "value = \"�🙂\\u0000\\u007f\t\" # tab\t\r\n");
        assertEquals("�🙂\0\177\t", Toml.read(file).get("value").getAsString());

        for (String entry : List.of(
                "value = \"raw\0control\"", "value = 'raw\177control'", "value =\u00a0true", "value = true\r",
                "value = true\rother = false", "# credential-fixture\013", "value = true # trailing\177",
                "value = \"\\u１２３４\"", "value = \"\\uD800\"", "value = \"\\U00110000\"",
                "value = \"\\UFFFFFFFF\"", "value = \"\\u12\"", "value = \"\\")) {
            Files.writeString(file, entry);
            assertThrows(IOException.class, () -> Toml.read(file), entry);
        }
        for (String entry : List.of("# credential-fixture" + (char) 0xd800, "value = '" + (char) 0xdc00 + "'")) {
            assertEquals("Invalid or unsupported TOML at line 1",
                    assertThrows(IOException.class, () -> Toml.parse(entry)).getMessage());
        }
        for (byte[] invalid : List.of(
                new byte[]{'#', (byte) 0xc0, (byte) 0xaf},
                new byte[]{'#', (byte) 0xed, (byte) 0xa0, (byte) 0x80},
                new byte[]{'#', (byte) 0xf0, (byte) 0x9f})) {
            Files.write(file, invalid);
            var error = assertThrows(IOException.class, () -> Toml.read(file));
            assertEquals("Invalid UTF-8 settings file", error.getMessage());
            assertNull(error.getCause());
        }
    }

    @Test
    void writesScalarsAndTableNamesInTomlAndPreservesModuleComments() throws IOException {
        var file = directory.resolve("atelier/module.toml");
        var values = new JsonObject();
        values.addProperty("decimal", new BigDecimal("1.0e1"));
        values.addProperty("dotted.key", "#\"\\\n\177🙂");
        var table = new JsonObject();
        table.addProperty("enabled", true);
        values.add("table.name", table);
        values.add("empty", new JsonObject());
        Toml.write(file, values);
        assertEquals("""
                decimal = 10.0
                "dotted.key" = "#\\\"\\\\\\n\\u007f🙂"

                ["table.name"]
                enabled = true

                [empty]
                """, Files.readString(file));
        assertInstanceOf(BigDecimal.class, Toml.read(file).get("decimal").getAsNumber());

        String handWritten = "# module help\nvalue = true # inline help\n";
        Toml.write(file, handWritten);
        assertEquals(handWritten, Files.readString(file));
        assertTrue(Toml.read(file).get("value").getAsBoolean());
    }

    @Test
    void rejectsInvalidValuesWithoutReplacingAnExistingFile() throws IOException {
        var file = directory.resolve("existing.toml");
        String original = "# keep this file\nenabled = true\n";
        Files.writeString(file, original);
        var values = new JsonObject();
        values.add("data", new JsonArray());
        assertThrows(IOException.class, () -> Toml.write(file, values));
        values.add("data", null);
        assertThrows(IOException.class, () -> Toml.write(file, values));
        values.addProperty("data", new BigInteger("9223372036854775808"));
        assertThrows(IOException.class, () -> Toml.write(file, values));
        values.addProperty("data", Double.POSITIVE_INFINITY);
        assertThrows(IOException.class, () -> Toml.write(file, values));
        values.addProperty("data", new BigDecimal("1e-325"));
        assertThrows(IOException.class, () -> Toml.write(file, values));
        values.addProperty("data", "credential-fixture" + (char) 0xd800);
        var error = assertThrows(IOException.class, () -> Toml.write(file, values));
        assertEquals("Invalid Unicode settings text", error.getMessage());
        assertNull(error.getCause());
        assertThrows(IOException.class, () -> Toml.write(file, "# credential-fixture" + (char) 0xdc00));
        values.add("data", values);
        assertThrows(IOException.class, () -> Toml.write(file, values));
        assertEquals(original, Files.readString(file));
    }

    @Test
    void writesDeeplyNestedTablesWithoutRecursiveTraversal() throws IOException {
        var file = directory.resolve("deep.toml");
        String source = "[" + "subtable.".repeat(4096) + "leaf]\nvalue = 8\n";
        Files.writeString(file, source);
        var root = Toml.read(file);
        var table = root;
        for (int i = 0; i < 4096; i++) {
            table = table.getAsJsonObject("subtable");
        }
        var leaf = table.getAsJsonObject("leaf");
        assertEquals(8, leaf.get("value").getAsInt());
        leaf.addProperty("value", 9);
        Toml.write(file, root);
        assertEquals(source.replace("value = 8", "value = 9"), Files.readString(file));
    }
}
