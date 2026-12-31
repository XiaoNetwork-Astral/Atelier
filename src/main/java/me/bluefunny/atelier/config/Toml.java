package me.bluefunny.atelier.config;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.CharacterCodingException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.HexFormat;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.regex.Pattern;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

/** Atelier modules use TOML tables and single-line scalar values, never executable expressions. */
public final class Toml {
    private static final Pattern KEY = Pattern.compile("[A-Za-z0-9_-]+");
    private static final int MAX_NUMBER_LENGTH = 96;
    private static final Pattern NUMBER = Pattern.compile(
            "[+-]?(?:0|[1-9](?:_?[0-9])*)(?:\\.[0-9](?:_?[0-9])*)?(?:[eE][+-]?[0-9](?:_?[0-9])*)?");

    private Toml() {
    }

    public static JsonObject read(Path file) throws IOException {
        file = file.toAbsolutePath();
        if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(file.getParent())) {
            throw new IOException("Invalid settings file");
        }
        try {
            return parse(Files.readString(file));
        } catch (CharacterCodingException invalid) {
            throw new IOException("Invalid UTF-8 settings file");
        }
    }

    public static void write(Path file, JsonObject values) throws IOException {
        write(file, format(values));
    }

    public static void write(Path file, String text) throws IOException {
        file = file.toAbsolutePath();
        var directory = file.getParent();
        if (directory == null || Files.isSymbolicLink(directory) || (!Files.notExists(file, LinkOption.NOFOLLOW_LINKS)
                && !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS))) {
            throw new IOException("Invalid settings path");
        }
        Files.createDirectories(directory);
        var temp = Files.createTempFile(directory, ".atelier-", ".tmp");
        try {
            Files.writeString(temp, text);
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (CharacterCodingException invalid) {
            throw new IOException("Invalid Unicode settings text");
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    public static JsonObject parse(String text) throws IOException {
        var root = new JsonObject();
        var table = root;
        var defined = new IdentityHashMap<JsonObject, Definition>();
        int number = 0;
        int start = 0;
        while (start < text.length()) {
            int newline = text.indexOf('\n', start);
            int limit = newline < 0 ? text.length() : newline;
            if (newline >= 0 && limit > start && text.charAt(limit - 1) == '\r') {
                limit--;
            }
            var line = new Line(text, start, limit, ++number);
            start = newline < 0 ? text.length() : newline + 1;
            line.validate();
            line.space();
            if (line.end()) {
                continue;
            }
            boolean heading = line.take('[');
            var target = heading ? root : table;
            while (true) {
                String name = line.name();
                line.space();
                if (!heading && line.take('=')) {
                    if (target.has(name)) {
                        throw line.invalid();
                    }
                    line.space();
                    target.add(name, line.value());
                    break;
                }
                boolean last = heading && line.take(']');
                if (!last && !line.take('.')) {
                    throw line.invalid();
                }
                JsonObject next;
                var child = target.get(name);
                if (child == null) {
                    next = new JsonObject();
                    target.add(name, next);
                } else if (child instanceof JsonObject existing) {
                    next = existing;
                } else {
                    throw line.invalid();
                }
                // Only parents implied by a table heading can be defined later.
                var definition = defined.get(next);
                if (last) {
                    if (definition != null) {
                        throw line.invalid();
                    }
                    defined.put(next, Definition.HEADER);
                    table = next;
                    break;
                }
                if (!heading) {
                    if (definition == Definition.HEADER) {
                        throw line.invalid();
                    }
                    if (definition == null) {
                        defined.put(next, Definition.DOTTED);
                    }
                }
                target = next;
            }
            line.space();
            if (!line.end()) {
                throw line.invalid();
            }
        }
        return root;
    }

    private enum Definition {
        HEADER,
        DOTTED
    }

    private static boolean forbiddenRaw(char ch) {
        return (ch < ' ' && ch != '\t') || ch == 0x7f;
    }

    private static boolean startsSurrogatePair(String text, int index, int limit) {
        return Character.isHighSurrogate(text.charAt(index)) && index + 1 < limit
                && Character.isLowSurrogate(text.charAt(index + 1));
    }

    private static final class Line {
        private final String text;
        private final int limit;
        private final int number;
        private int pos;

        Line(String text, int start, int limit, int number) {
            this.text = text;
            this.pos = start;
            this.limit = limit;
            this.number = number;
        }

        void validate() throws IOException {
            for (int i = pos; i < limit; i++) {
                char ch = text.charAt(i);
                if (forbiddenRaw(ch)) {
                    throw invalid();
                }
                if (Character.isSurrogate(ch)) {
                    if (!startsSurrogatePair(text, i, limit)) {
                        throw invalid();
                    }
                    i++;
                }
            }
        }

        IOException invalid() {
            // A line may contain credentials. Never include its contents in a diagnostic.
            return new IOException("Invalid or unsupported TOML at line " + number);
        }

        boolean take(char ch) {
            if (pos < limit && text.charAt(pos) == ch) {
                pos++;
                return true;
            }
            return false;
        }

        boolean end() {
            return pos == limit || text.charAt(pos) == '#';
        }

        void space() {
            while (pos < limit && (text.charAt(pos) == ' ' || text.charAt(pos) == '\t')) {
                pos++;
            }
        }

        String name() throws IOException {
            space();
            if (take('"')) {
                return string('"');
            }
            if (take('\'')) {
                return string('\'');
            }
            var matcher = KEY.matcher(text).region(pos, limit);
            if (!matcher.lookingAt()) {
                throw invalid();
            }
            pos = matcher.end();
            return matcher.group();
        }

        JsonPrimitive value() throws IOException {
            if (take('"')) {
                return new JsonPrimitive(string('"'));
            }
            if (take('\'')) {
                return new JsonPrimitive(string('\''));
            }
            int start = pos;
            while (!end() && text.charAt(pos) != ' ' && text.charAt(pos) != '\t') {
                if (pos - start == MAX_NUMBER_LENGTH) {
                    throw invalid();
                }
                pos++;
            }
            String token = text.substring(start, pos);
            if (token.equals("true") || token.equals("false")) {
                return new JsonPrimitive(Boolean.parseBoolean(token));
            }
            var value = number(token);
            if (value == null) {
                throw invalid();
            }
            return new JsonPrimitive(value);
        }

        String string(char quote) throws IOException {
            StringBuilder result = null;
            int start = pos;
            while (pos < limit) {
                char c = text.charAt(pos++);
                if (c == quote) {
                    return result == null
                            ? text.substring(start, pos - 1)
                            : result.append(text, start, pos - 1).toString();
                }
                if (quote == '\'' || c != '\\') {
                    continue;
                }
                if (pos == limit) {
                    throw invalid();
                }
                if (result == null) {
                    result = new StringBuilder();
                }
                result.append(text, start, pos - 1);
                char escaped = text.charAt(pos++);
                switch (escaped) {
                    case '"', '\\' -> result.append(escaped);
                    case 'b' -> result.append('\b');
                    case 'f' -> result.append('\f');
                    case 'n' -> result.append('\n');
                    case 'r' -> result.append('\r');
                    case 't' -> result.append('\t');
                    case 'u', 'U' -> result.appendCodePoint(codePoint(escaped == 'U' ? 8 : 4));
                    default -> throw invalid();
                }
                start = pos;
            }
            throw invalid();
        }

        private int codePoint(int count) throws IOException {
            int code = 0;
            for (int i = 0; i < count; i++) {
                if (pos == limit || !HexFormat.isHexDigit(text.charAt(pos))) {
                    throw invalid();
                }
                code = code << 4 | HexFormat.fromHexDigit(text.charAt(pos++));
            }
            if (!Character.isValidCodePoint(code) || (code >= 0xd800 && code <= 0xdfff)) {
                throw invalid();
            }
            return code;
        }
    }

    private static boolean isDecimal(String digits) {
        return digits.indexOf('.') >= 0 || digits.indexOf('e') >= 0 || digits.indexOf('E') >= 0;
    }

    private static Number number(String token) {
        if (token.length() > MAX_NUMBER_LENGTH || !NUMBER.matcher(token).matches()) {
            return null;
        }
        String digits = token.replace("_", "");
        try {
            if (!isDecimal(digits)) {
                return Long.valueOf(digits);
            }
            var value = new BigDecimal(digits);
            double binary = value.doubleValue();
            if (!Double.isFinite(binary) || (binary == 0 && value.signum() != 0)) {
                return null;
            }
            if (binary == 0 && digits.charAt(0) == '-') {
                return -0.0;
            }
            return value;
        } catch (NumberFormatException invalid) {
            return null;
        }
    }

    public static String format(JsonObject values) throws IOException {
        var text = new StringBuilder();
        var path = new StringBuilder();
        var active = Collections.newSetFromMap(new IdentityHashMap<JsonObject, Boolean>());
        var tables = new ArrayDeque<Table>();
        active.add(values);
        tables.push(new Table(values, 0));
        appendScalars(text, path, values);
        while (!tables.isEmpty()) {
            var table = tables.peek();
            if (!table.fields().hasNext()) {
                active.remove(table.values());
                tables.pop();
                continue;
            }
            var field = table.fields().next();
            if (!(field.getValue() instanceof JsonObject child)) {
                continue;
            }
            if (!active.add(child)) {
                throw new IOException("Cyclic settings tables");
            }
            path.setLength(table.pathLength());
            if (!path.isEmpty()) {
                path.append('.');
            }
            appendKey(path, field.getKey());
            appendScalars(text, path, child);
            tables.push(new Table(child, path.length()));
        }
        return text.toString();
    }

    private record Table(JsonObject values, int pathLength, Iterator<Map.Entry<String, JsonElement>> fields) {
        Table(JsonObject values, int pathLength) {
            this(values, pathLength, values.entrySet().iterator());
        }
    }

    private static void appendScalars(StringBuilder out, StringBuilder path, JsonObject values) throws IOException {
        boolean needsHeader = !path.isEmpty();
        if (needsHeader && values.size() == 0) {
            appendHeader(out, path);
            return;
        }
        for (var field : values.entrySet()) {
            if (field.getValue() instanceof JsonObject) {
                continue;
            }
            if (!(field.getValue() instanceof JsonPrimitive atom)) {
                throw new IOException("Expected a scalar setting");
            }
            // Tables with only subtables are implied by their children's headings.
            if (needsHeader) {
                appendHeader(out, path);
                needsHeader = false;
            }
            appendKey(out, field.getKey());
            out.append(" = ");
            if (atom.isString()) {
                appendQuoted(out, atom.getAsString());
            } else {
                String encoded = atom.getAsString();
                if (atom.isNumber()) {
                    if (atom.getAsNumber() instanceof BigDecimal && !isDecimal(encoded)) {
                        encoded += ".0";
                    }
                    if (number(encoded) == null) {
                        throw new IOException("Invalid numeric setting");
                    }
                }
                out.append(encoded);
            }
            out.append('\n');
        }
    }

    private static void appendHeader(StringBuilder out, StringBuilder path) {
        if (!out.isEmpty()) {
            out.append('\n');
        }
        out.append('[').append(path).append("]\n");
    }

    private static void appendKey(StringBuilder out, String key) throws IOException {
        if (KEY.matcher(key).matches()) {
            out.append(key);
        } else {
            appendQuoted(out, key);
        }
    }

    private static void appendQuoted(StringBuilder out, String text) throws IOException {
        out.append('"');
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            switch (ch) {
                case '"', '\\' -> out.append('\\').append(ch);
                case '\b' -> out.append("\\b");
                case '\f' -> out.append("\\f");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (forbiddenRaw(ch)) {
                        out.append("\\u00").append(Character.forDigit(ch >>> 4, 16))
                                .append(Character.forDigit(ch & 15, 16));
                    } else if (Character.isSurrogate(ch)) {
                        if (!startsSurrogatePair(text, i, text.length())) {
                            throw new IOException("Invalid Unicode settings text");
                        }
                        out.append(ch).append(text.charAt(++i));
                    } else {
                        out.append(ch);
                    }
                }
            }
        }
        out.append('"');
    }
}
