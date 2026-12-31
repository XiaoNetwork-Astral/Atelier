package me.bluefunny.atelier.protocol;

import java.io.IOException;
import java.io.StringReader;
import java.math.BigDecimal;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Set;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.google.gson.Strictness;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;

import me.bluefunny.atelier.bridge.PrivateFile;
import me.bluefunny.atelier.config.Toml;

/** Login settings. The archive and tools use a non-secret provider key. */
public record ApiProfile(URI endpoint, String key, ApiOptions options) {

    private static final URI DEEPSEEK = URI.create("https://api.deepseek.com");

    public ApiProfile {
        ChatApi.validate(endpoint, options.model());
        key = key.strip();
        if (key.length() > 4096 || key.codePoints().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Invalid API key");
        }
    }

    /** Display defaults only; they are not a saved login. */
    public static ApiProfile defaults() {
        return new ApiProfile(DEEPSEEK, "", new ApiOptions(ApiOptions.Format.CHAT, "deepseek-flash",
                false, false, "high", null, null, null, 180, false, true));
    }

    public ChatApi connect() {
        return new ChatApi(endpoint, key, options);
    }

    public String providerKey() {
        return "API:" + ConversationStore.key(options.format() + ":" + endpoint);
    }

    @Override
    public String toString() {
        return "API configuration";
    }

    /** Derive the wire address without changing the configured address used to scope credentials. */
    public static URI requestEndpoint(URI endpoint, ApiOptions.Format format) {
        String path = endpoint.getRawPath();
        if (path.isEmpty() || path.equals("/")) {
            boolean deepSeekChat = format == ApiOptions.Format.CHAT
                    && DEEPSEEK.getScheme().equalsIgnoreCase(endpoint.getScheme())
                    && DEEPSEEK.getHost().equalsIgnoreCase(endpoint.getHost())
                    && (endpoint.getPort() == -1 || endpoint.getPort() == 443);
            return withPath(endpoint, (deepSeekChat ? "/" : "/v1/") + format.path);
        }
        if (path.endsWith("/v1")) {
            return withPath(endpoint, path + "/" + format.path);
        }
        if (path.endsWith("/v1/")) {
            return withPath(endpoint, path + format.path);
        }
        return endpoint;
    }

    static URI withPath(URI endpoint, String rawPath) {
        String query = endpoint.getRawQuery();
        return URI.create(endpoint.getScheme() + "://" + endpoint.getRawAuthority()
                + rawPath + (query == null ? "" : "?" + query));
    }

    public static final class Store {
        private static final Gson JSON = new Gson();
        private static final String LEGACY_NAME = "api-profiles.json";
        private static final Set<String> PROFILE_FIELDS = Set.of("endpoint", "key", "options");
        private static final Set<String> OPTION_FIELDS = Set.of("format", "model", "vision", "stream", "effort",
                "temperature", "topP", "maxTokens", "timeoutSeconds", "autoVision", "thinkingSwitch");

        private final Path file;
        private final Path previousFile;
        private final Path legacyFile;

        public Store(Path file) {
            this(file, null);
        }

        /** Also consider a profile file in the legacy configuration directory. */
        public Store(Path file, Path legacyFile) {
            this.file = file.toAbsolutePath();
            this.previousFile = this.file.resolveSibling(LEGACY_NAME);
            this.legacyFile = legacyFile == null ? previousFile : legacyFile.toAbsolutePath();
        }

        public ApiProfile selected() throws IOException {
            synchronized (Store.class) {
                var profile = saved();
                if (profile != null) {
                    return profile;
                }

                profile = legacy();
                if (profile != null) {
                    var existing = saved();
                    if (existing != null) {
                        return existing;
                    }
                    write(profile);
                }
                return profile;
            }
        }

        public String credential(URI endpoint) throws IOException {
            var profile = selected();
            return profile != null && profile.endpoint.toString().equals(endpoint.toString()) ? profile.key : "";
        }

        public void save(ApiProfile next) throws IOException {
            synchronized (Store.class) {
                if (saved() == null) {
                    legacy();
                }
                write(next);
            }
        }

        /** Read the current login without consulting or migrating previous configurations. */
        public ApiProfile saved() throws IOException {
            String source = read(file);
            if (source == null) {
                return null;
            }
            try {
                return profile(Toml.parse(source));
            } catch (IOException | RuntimeException invalid) {
                throw invalidConfiguration();
            }
        }

        private ApiProfile legacy() throws IOException {
            var previous = legacy(previousFile);
            if (legacyFile.equals(previousFile)) {
                return previous;
            }

            var old = legacy(legacyFile);
            if (previous != null && old != null && (!previous.equals(old)
                    || !previous.endpoint.toString().equals(old.endpoint.toString()))) {
                throw new IOException("Conflicting legacy API configurations");
            }
            return previous != null ? previous : old;
        }

        private static ApiProfile legacy(Path file) throws IOException {
            String source = read(file);
            if (source == null) {
                return null;
            }

            try (var reader = new JsonReader(new StringReader(source))) {
                reader.setStrictness(Strictness.STRICT);
                var saved = legacyObject(reader, 0);
                fields(saved, Set.of("selected", "profiles"));
                if (reader.peek() != JsonToken.END_DOCUMENT) {
                    throw invalidConfiguration();
                }

                var profiles = saved.getAsJsonObject("profiles");
                var selection = saved.get("selected");
                String selected = selection == null || selection.isJsonNull() ? "" : string(saved, "selected", "");
                if (selected.isEmpty() && profiles.size() == 1) {
                    selected = profiles.keySet().iterator().next();
                }
                ApiProfile profile = null;
                for (var entry : profiles.entrySet()) {
                    var candidate = profile(entry.getValue().getAsJsonObject());
                    if (!candidate.endpoint.toString().equals(entry.getKey())) {
                        throw invalidConfiguration();
                    }
                    if (entry.getKey().equals(selected)) {
                        profile = candidate;
                    }
                }
                if (profile != null) {
                    return profile;
                }
            } catch (IOException | RuntimeException invalid) {
                throw invalidConfiguration();
            }
            throw invalidConfiguration();
        }

        private static String read(Path file) throws IOException {
            if (!file.equals(file.normalize()) || file.getParent() == null) {
                throw new IOException("Invalid API configuration path");
            }
            for (var parent = file.getParent(); parent != null; parent = parent.getParent()) {
                if (!Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS)
                        && !Files.notExists(parent, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("Invalid API configuration directory");
                }
            }
            return PrivateFile.read(file);
        }

        private static JsonObject legacyObject(JsonReader reader, int depth) throws IOException {
            if (depth > 3) {
                throw invalidConfiguration();
            }
            var result = new JsonObject();
            reader.beginObject();
            while (reader.hasNext()) {
                var name = reader.nextName();
                if (result.has(name)) {
                    throw invalidConfiguration();
                }
                switch (reader.peek()) {
                    case BEGIN_OBJECT -> result.add(name, legacyObject(reader, depth + 1));
                    case STRING -> result.addProperty(name, reader.nextString());
                    case BOOLEAN -> result.addProperty(name, reader.nextBoolean());
                    case NUMBER -> result.addProperty(name, new BigDecimal(reader.nextString()));
                    case NULL -> {
                        reader.nextNull();
                        result.add(name, JsonNull.INSTANCE);
                    }
                    default -> throw invalidConfiguration();
                }
            }
            reader.endObject();
            return result;
        }

        private static void fields(JsonObject object, Set<String> allowed) throws IOException {
            if (!allowed.containsAll(object.keySet())) {
                throw invalidConfiguration();
            }
        }

        private static ApiProfile profile(JsonObject object) throws IOException {
            fields(object, PROFILE_FIELDS);
            var options = object.getAsJsonObject("options");
            fields(options, OPTION_FIELDS);
            var temperature = number(options, "temperature");
            var topP = number(options, "topP");
            var maxTokens = number(options, "maxTokens");
            var timeout = number(options, "timeoutSeconds");
            return new ApiProfile(URI.create(string(object, "endpoint", "")), string(object, "key", null),
                    new ApiOptions(ApiOptions.Format.valueOf(string(options, "format", "")),
                            string(options, "model", ""), flag(options, "vision"), flag(options, "stream"),
                            string(options, "effort", ""), temperature == null ? null : temperature.getAsDouble(),
                            topP == null ? null : topP.getAsDouble(),
                            maxTokens == null ? null : maxTokens.getAsBigDecimal().intValueExact(),
                            timeout == null ? 180 : timeout.getAsBigDecimal().intValueExact(),
                            flag(options, "autoVision"), flag(options, "thinkingSwitch")));
        }

        private static String string(JsonObject object, String name, String defaultValue) throws IOException {
            JsonElement field = object.get(name);
            if (field == null && defaultValue != null) {
                return defaultValue;
            }
            if (field instanceof JsonPrimitive value && value.isString()) {
                return value.getAsString();
            }
            throw invalidConfiguration();
        }

        private static boolean flag(JsonObject object, String name) throws IOException {
            JsonElement field = object.get(name);
            if (field == null) {
                return false;
            }
            if (field instanceof JsonPrimitive value && value.isBoolean()) {
                return value.getAsBoolean();
            }
            throw invalidConfiguration();
        }

        private static JsonPrimitive number(JsonObject object, String name) throws IOException {
            JsonElement field = object.get(name);
            if (field == null || field.isJsonNull()) {
                return null;
            }
            if (field instanceof JsonPrimitive value && value.isNumber()) {
                return value;
            }
            throw invalidConfiguration();
        }

        private void write(ApiProfile profile) throws IOException {
            var object = new JsonObject();
            object.addProperty("endpoint", profile.endpoint.toString());
            object.addProperty("key", profile.key);
            object.add("options", JSON.toJsonTree(profile.options));
            PrivateFile.write(file, Toml.format(object));
        }

        private static IOException invalidConfiguration() {
            return new IOException("Invalid API configuration");
        }
    }
}
