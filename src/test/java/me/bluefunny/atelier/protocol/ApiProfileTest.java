package me.bluefunny.atelier.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class ApiProfileTest {
    @TempDir
    Path directory;

    @Test
    void scopesCredentialsToTheFullAddressAndPersistsClearing() throws Exception {
        var file = directory.resolve("api.json");
        var store = new ApiProfile.Store(file);
        var a = URI.create("https://api.example.org/v1/chat/completions");
        var b = a.resolve("/v1/responses");
        var options = new ApiOptions(ApiOptions.Format.CHAT, "model", true, true, "high", 0.2, 0.85, 800, 200, false,
                true);
        var first = new ApiProfile(a, "synthetic-secret", options);
        assertNull(store.selected());
        store.save(first);
        store = new ApiProfile.Store(file);
        assertEquals(first, store.selected());
        assertFalse(first.toString().contains(first.key()));
        assertEquals("", store.credential(b));
        assertEquals("", store.credential(URI.create("http://api.example.org/v1/chat/completions")));
        store.save(new ApiProfile(b, "different", ApiOptions.defaults("other", false)));
        assertEquals(first.key(), store.credential(a));
        store.save(new ApiProfile(a, "", options));
        assertEquals("", store.credential(a));
        assertEquals("different", store.credential(b));
        assertFalse(Files.readString(file).contains(first.key()));
    }

    @Test
    void unreadableProfilesAreNeverOverwritten() throws Exception {
        var file = directory.resolve("api.json");
        var store = new ApiProfile.Store(file);
        var profile = new ApiProfile(URI.create("https://api.example.org/chat"), "secret",
                ApiOptions.defaults("model", false));
        store.save(profile);
        Files.writeString(file, "corrupt");
        assertThrows(IOException.class, store::selected);
        assertThrows(IOException.class, () -> store.save(profile));
        assertEquals("corrupt", Files.readString(file));
    }

    @Test
    void recognizesBaseAddressesAndPreservesCustomRoutes() {
        for (String suffix : List.of("", "/", "/v1", "/v1/")) {
            assertTrue(ApiProfile.missingPath(URI.create("https://api.deepseek.com" + suffix)));
        }

        for (String suffix : List.of("/chat/completions", "/v1/chat/completions", "/custom")) {
            assertFalse(ApiProfile.missingPath(URI.create("https://api.deepseek.com" + suffix)));
        }
        assertFalse(ApiProfile.missingPath(URI.create("http://localhost:8000/")));
    }
}
