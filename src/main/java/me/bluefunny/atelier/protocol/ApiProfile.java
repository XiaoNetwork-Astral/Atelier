package me.bluefunny.atelier.protocol;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

import com.google.gson.Gson;

import me.bluefunny.atelier.bridge.PrivateFile;

/** Only the settings editor reads credentials. The archive and tools use a non-secret provider key. */
public record ApiProfile(URI endpoint, String key, ApiOptions options) {

    private static final Gson JSON = new Gson();

    public ApiProfile {
        ChatApi.validate(endpoint, options.model());
        key = key.strip();
        if (key.length() > 4096 || key.codePoints().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Invalid API key");
        }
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

    public static boolean missingPath(URI uri) {
        if (uri == null || uri.getHost() == null) {
            return false;
        }
        String path = uri.getRawPath().replaceAll("/+$", "");
        return (path.isEmpty() || path.equals("/v1")) &&
                !("http".equalsIgnoreCase(uri.getScheme()) && ChatApi.remoteHttpDestination(uri) == null);
    }

    public static final class Store {
        private final Path file;

        private record Saved(String selected, Map<String, ApiProfile> profiles) {
        }

        public Store(Path file) {
            this.file = file;
        }

        private Saved read() throws IOException {
            String source = PrivateFile.read(file);
            if (source == null) {
                return new Saved("", Map.of());
            }

            try {
                var saved = JSON.fromJson(source, Saved.class);
                if (!saved.profiles.containsKey(saved.selected)) {
                    throw new IllegalArgumentException();
                }

                saved.profiles.forEach((id, value) -> {
                    if (!value.endpoint.toString().equals(id)) {
                        throw new IllegalArgumentException();
                    }
                });
                return saved;
            } catch (RuntimeException invalid) {
                throw new IOException("Invalid API configuration");
            }
        }

        public ApiProfile selected() throws IOException {
            var saved = read();
            return saved.profiles.get(saved.selected);
        }

        public String credential(URI endpoint) throws IOException {
            var profile = read().profiles.get(endpoint.toString());
            return profile == null ? "" : profile.key;
        }

        public void save(ApiProfile next) throws IOException {
            var profiles = new LinkedHashMap<>(read().profiles);
            String url = next.endpoint.toString();
            profiles.put(url, next);
            PrivateFile.write(file, JSON.toJson(new Saved(url, profiles)));
        }
    }
}
