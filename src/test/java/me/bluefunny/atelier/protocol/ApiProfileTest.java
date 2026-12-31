package me.bluefunny.atelier.protocol;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import me.bluefunny.atelier.bridge.PrivateFile;

final class ApiProfileTest {
    @TempDir
    Path directory;

    @Test
    void replacesTheOnlyLoginAndScopesCredentialsToTheFullAddress() throws Exception {
        var file = directory.resolve("api.toml");
        var store = new ApiProfile.Store(file);
        var a = URI.create("https://api.example.org/v1/chat/completions");
        var b = a.resolve("/tenant/原稿/v1/responses");
        var options = new ApiOptions(ApiOptions.Format.CHAT, "model", true, true, "high", 0.2, 0.85, 800, 200, false,
                true);
        var first = new ApiProfile(a, "synthetic-secret", options);
        assertNull(store.selected());
        store.save(first);
        store = new ApiProfile.Store(file);
        assertEquals(first, store.selected());
        assertEquals(first.key(), store.credential(a));
        assertFalse(first.toString().contains(first.key()));
        assertEquals("", store.credential(b));
        assertEquals("", store.credential(URI.create("http://api.example.org/v1/chat/completions")));
        assertEquals("", store.credential(URI.create("https://other.example.org/v1/chat/completions")));
        assertEquals("", store.credential(URI.create(a + "?api-version=2026-01-01")));
        assertEquals("", store.credential(URI.create("https://api.example.org/v1")));
        var replacement = new ApiProfile(b, "different", ApiOptions.defaults("other", false));
        store.save(replacement);
        store = new ApiProfile.Store(file);
        assertEquals(replacement, store.selected());
        assertEquals("", store.credential(a));
        assertEquals(replacement.key(), store.credential(b));
        assertEquals("", store.credential(URI.create(b.toASCIIString())));
        assertFalse(Files.readString(file).contains(first.key()));

        var cleared = new ApiProfile(b, "", replacement.options());
        store.save(cleared);
        assertEquals(cleared, new ApiProfile.Store(file).selected());
        assertFalse(Files.readString(file).contains(replacement.key()));
    }

    @Test
    void unreadableProfilesAreNeverOverwrittenOrReplacedByLegacyValues() throws Exception {
        var file = directory.resolve("api.toml");
        var store = new ApiProfile.Store(file);
        var profile = new ApiProfile(URI.create("https://api.example.org/chat"), "secret",
                ApiOptions.defaults("model", false));
        store.save(profile);
        var legacy = directory.resolve("api-profiles.json");
        String old = legacy(profile, profile);
        PrivateFile.write(legacy, old);
        Files.writeString(file, "corrupt");
        assertThrows(IOException.class, store::saved);
        assertThrows(IOException.class, store::selected);
        assertThrows(IOException.class, () -> store.save(profile));
        assertEquals("corrupt", Files.readString(file));
        assertEquals(old, Files.readString(legacy));
    }

    @Test
    void rejectsMalformedUtf8InCommentsAndStringsWithoutOverwritingTheProfile() throws Exception {
        var file = directory.resolve("api.toml");
        var store = new ApiProfile.Store(file);
        var original = profile("original");
        var replacement = profile("replacement");
        store.save(original);
        String valid = Files.readString(file);

        for (String source : List.of("# bad \u00ff byte\n" + valid, valid.replace(original.key(), "bad-\u00ff-key"))) {
            byte[] malformed = source.getBytes(StandardCharsets.ISO_8859_1);
            Files.write(file, malformed);
            assertThrows(IOException.class, store::saved);
            assertThrows(IOException.class, store::selected);
            assertThrows(IOException.class, () -> store.save(replacement));
            assertArrayEquals(malformed, Files.readAllBytes(file));
        }

        Files.writeString(file, valid);
        store.save(replacement);
        assertEquals(replacement, store.selected());
    }

    @Test
    void deepSeekDefaultsAreNotAnExistingLogin() throws Exception {
        var file = directory.resolve("api.toml");
        assertNull(new ApiProfile.Store(file).selected());
        var defaults = ApiProfile.defaults();
        assertEquals(URI.create("https://api.deepseek.com"), defaults.endpoint());
        assertEquals("", defaults.key());
        assertEquals(ApiOptions.Format.CHAT, defaults.options().format());
        var body = new JsonObject();
        defaults.options().apply(body);
        assertEquals("deepseek-flash", body.get("model").getAsString());
        assertEquals("enabled", body.getAsJsonObject("thinking").get("type").getAsString());
        assertEquals("high", body.get("reasoning_effort").getAsString());
        assertFalse(defaults.options().vision());
        assertEquals(URI.create("https://api.deepseek.com/chat/completions"),
                ApiProfile.requestEndpoint(defaults.endpoint(), defaults.options().format()));
        assertEquals(URI.create("https://api.deepseek.com/v1/chat/completions"),
                ApiProfile.requestEndpoint(defaults.endpoint().resolve("/v1"), defaults.options().format()));
        assertFalse(Files.exists(file));
    }

    @Test
    void migratesTheSelectedLoginAndKeepsTheOldFileWithoutReusingIt() throws Exception {
        var file = directory.resolve("atelier/api.toml");
        var oldFile = directory.resolve("legacy/api-profiles.json");
        var previous = profile("previous");
        var selected = profile("selected");
        String old = legacy(selected, previous, selected);
        PrivateFile.write(oldFile, old);

        var store = new ApiProfile.Store(file, oldFile);
        assertNull(store.saved());
        assertFalse(Files.exists(file));
        assertEquals(selected, store.selected());
        assertEquals(selected, new ApiProfile.Store(file).saved());
        assertEquals("", store.credential(previous.endpoint()));
        assertFalse(Files.readString(file).contains(previous.key()));
        assertEquals(old, Files.readString(oldFile));

        var replacement = profile("replacement");
        store.save(replacement);
        assertEquals(replacement, new ApiProfile.Store(file, oldFile).selected());
        assertEquals("", store.credential(selected.endpoint()));
        assertEquals(old, Files.readString(oldFile));
    }

    @Test
    void refusesConflictingLegacySelectionsAndLeavesBothFilesUntouched() throws Exception {
        var root = directory.resolve("atelier");
        var file = root.resolve("api.toml");
        var previousFile = root.resolve("api-profiles.json");
        var oldFile = directory.resolve("legacy/api-profiles.json");
        var previous = profile("previous");
        var old = profile("old");
        String previousText = legacy(previous, previous, old);
        String oldText = legacy(old, previous, old);
        PrivateFile.write(previousFile, previousText);
        PrivateFile.write(oldFile, oldText);

        var store = new ApiProfile.Store(file, oldFile);
        assertThrows(IOException.class, store::selected);
        assertThrows(IOException.class, () -> store.save(profile("replacement")));
        assertFalse(Files.exists(file));
        assertEquals(previousText, Files.readString(previousFile));
        assertEquals(oldText, Files.readString(oldFile));
    }

    @Test
    void rejectsAmbiguousLegacyDataAndInvalidFileLocations() throws Exception {
        var file = directory.resolve("api.toml");
        var legacyFile = directory.resolve("api-profiles.json");
        var a = profile("first");
        var b = profile("second");
        var profiles = new Gson().toJson(Map.of(a.endpoint().toString(), a, b.endpoint().toString(), b));
        String ambiguous = "{\"profiles\":" + profiles + "}";
        PrivateFile.write(legacyFile, ambiguous);
        var store = new ApiProfile.Store(file);
        assertThrows(IOException.class, store::selected);
        assertThrows(IOException.class, () -> store.save(a));
        assertFalse(Files.exists(file));
        assertEquals(ambiguous, Files.readString(legacyFile));

        var blocked = directory.resolve("blocked");
        Files.writeString(blocked, "keep");
        var inaccessible = new ApiProfile.Store(blocked.resolve("atelier/api.toml"));
        assertThrows(IOException.class, inaccessible::selected);
        assertThrows(IOException.class, () -> inaccessible.save(a));
        assertEquals("keep", Files.readString(blocked));

        Files.createDirectory(file);
        assertThrows(IOException.class, store::selected);
        assertThrows(IOException.class, () -> store.save(a));
        assertTrue(Files.isDirectory(file));
    }

    private static ApiProfile profile(String name) {
        return new ApiProfile(URI.create("https://" + name + ".example.org/chat"), "fixture-" + name + "-token",
                ApiOptions.defaults(name, false));
    }

    private static String legacy(ApiProfile selected, ApiProfile... entries) {
        var gson = new GsonBuilder().serializeNulls().create();
        var profiles = new JsonObject();
        for (var profile : entries) {
            profiles.add(profile.endpoint().toString(), gson.toJsonTree(profile));
        }
        var saved = new JsonObject();
        saved.addProperty("selected", selected.endpoint().toString());
        saved.add("profiles", profiles);
        return gson.toJson(saved);
    }

    @Test
    void routesGatewayBaseAddressesWithoutChangingCustomPathsOrVersionQueries() {
        String gateway = "https://api.example.org:8443";
        String version = "?api-version=2026-01-01&tag=a%2Fb";
        for (var format : ApiOptions.Format.values()) {
            var expected = URI.create(gateway + "/v1/" + format.path + version);
            for (String suffix : List.of("", "/", "/v1", "/v1/")) {
                var address = URI.create(gateway + suffix + version);
                var profile = new ApiProfile(address, "", new ApiOptions(format, "model", false, false,
                        "", null, null, null, 180));
                assertEquals(address, profile.endpoint());
                assertEquals(expected, ApiProfile.requestEndpoint(profile.endpoint(), format));
            }
        }

        for (String suffix : List.of("/chat/completions", "/v1/chat/completions", "/custom/%2F/")) {
            var custom = URI.create(gateway + suffix + version);
            assertEquals(custom, ApiProfile.requestEndpoint(custom, ApiOptions.Format.CHAT));
        }
        assertEquals(URI.create(gateway + "/tenant%2Fteam/openai/v1/responses" + version),
                ApiProfile.requestEndpoint(URI.create(gateway + "/tenant%2Fteam/openai/v1/" + version),
                        ApiOptions.Format.RESPONSES));
        assertEquals(URI.create("http://localhost:8000/v1/chat/completions"),
                ApiProfile.requestEndpoint(URI.create("http://localhost:8000/"), ApiOptions.Format.CHAT));
    }

    @Test
    void keepsExplicitImageConsentWithTheSelectedModel() {
        var options = ApiOptions.defaults("first", true);
        assertTrue(options.withModel(" first ", "low").vision());
        assertFalse(options.withModel("second", "low").vision());
    }

    @Test
    void sendsTheRequiredMessagesDefaultOrAnExplicitOutputLimit() {
        var defaults = new ApiOptions(ApiOptions.Format.MESSAGES, "first", false, false, "",
                null, null, null, 180);
        var request = new JsonObject();
        defaults.apply(request);
        assertEquals(4096, request.get("max_tokens").getAsInt());
        var explicit = new ApiOptions(ApiOptions.Format.MESSAGES, "first", false, false, "",
                null, 0.0, 8192, 180);
        explicit.apply(request);
        assertEquals(8192, request.get("max_tokens").getAsInt());
        assertEquals(0.0, request.get("top_p").getAsDouble());
    }

    @Test
    void interpretsCapabilitiesOnlyFromTheSelectedModel() {
        var catalog = JsonParser.parseString("""
                {"data":[
                    {"id":"vision","capabilities":{"image_input":{"supported":true}},"context_length":128e3},
                    {"id":"text","architecture":{"input_modalities":["text"]},"context_length":32000.5,
                     "limits":{"input_token_limit":64000}},
                    {"id":"unlisted","input_modalities":[]}
                ]}
                """).getAsJsonObject();
        assertEquals(new ModelImages.Metadata(ModelImages.ImageSupport.SUPPORTED, 128_000),
                ModelImages.metadata(catalog, "vision"));
        assertEquals(new ModelImages.Metadata(ModelImages.ImageSupport.UNSUPPORTED, 64_000),
                ModelImages.metadata(catalog, "text"));
        assertEquals(new ModelImages.Metadata(ModelImages.ImageSupport.UNKNOWN, 0),
                ModelImages.metadata(catalog, "unlisted"));
        assertEquals(new ModelImages.Metadata(ModelImages.ImageSupport.UNKNOWN, 0),
                ModelImages.metadata(catalog, "missing"));
        assertNull(ModelImages.metadata(JsonParser.parseString("{}").getAsJsonObject(), "vision"));
    }
}
