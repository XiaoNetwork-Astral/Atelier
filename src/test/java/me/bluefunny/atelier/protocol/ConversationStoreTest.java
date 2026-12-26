package me.bluefunny.atelier.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import com.google.gson.JsonParser;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import me.bluefunny.atelier.protocol.ConversationStore.Chat;
import me.bluefunny.atelier.protocol.ConversationStore.Message;
import me.bluefunny.atelier.protocol.ConversationStore.Page;

final class ConversationStoreTest {
    @TempDir
    Path directory;
    private final UUID player = UUID.randomUUID();
    private final Chat chat = new Chat(1, "桥", "撤回前的草稿", "model", "high", "thread", UUID.randomUUID(), "turn",
            List.of(new Message("You", "Hello", true), new Message("model", "你好", false)), UUID.randomUUID(), true,
            "priority");
    private final List<Page> pages = List.of(new Page("CODEX", 0, List.of(chat)));

    @AfterEach
    void checkArchiveCleanup() throws IOException, InterruptedException {
        Path folder = directory.resolve("conversations");
        if (Files.notExists(folder)) {
            return;
        }

        Path archive;
        try (var files = Files.list(folder)) {
            var paths = files.toList();
            assertEquals(1, paths.size(), "Unexpected archive or temporary file left behind");
            archive = paths.getFirst();
            assertTrue(archive.getFileName().toString().endsWith(".json"));
        }

        Files.delete(archive);
        // Windows may temporarily retain the directory entry after the file has been unlinked.
        for (int retry = 0;; retry++) {
            try {
                Files.delete(folder);
                return;
            } catch (DirectoryNotEmptyException pending) {
                if (retry >= 25) {
                    throw pending;
                }

                Thread.sleep(10);
            }
        }
    }

    @Test
    void preservesToolOnlyOwnershipWithoutInventingChatMessages() throws IOException {
        var storage = new ConversationStore(directory, player, "server:localhost:25565");
        assertTrue(storage.read().isEmpty());
        var toolOnly = new Chat(1, null, "", "", "", "", null, "", List.of(), UUID.randomUUID(), false,
                "", List.of(), true);
        var saved = List.of(new Page("MCP", 0, List.of(toolOnly)));
        storage.write(saved);
        assertEquals(saved, new ConversationStore(directory, player, "server:localhost:25565").read());
    }

    @Test
    void separatesPlayerWorldAndServerAndPersistsDeletion() throws IOException {
        var storage = new ConversationStore(directory, player, "server:localhost:25565");
        assertTrue(storage.read().isEmpty());
        storage.write(pages);
        var reopened = new ConversationStore(directory, player, "server:localhost:25565");
        assertEquals(pages, reopened.read());

        for (var name : List.of("server:localhost:25566", "save:localhost:25565", "server:elsewhere:25565")) {
            assertTrue(new ConversationStore(directory, player, name).read().isEmpty());
        }
        assertTrue(new ConversationStore(directory, UUID.randomUUID(), "server:localhost:25565").read().isEmpty());
        reopened.write(List.of());
        assertTrue(storage.read().isEmpty());
    }

    @Test
    void upgradesLegacyChatsWithIndependentScopes() throws IOException {
        var storage = new ConversationStore(directory, player, "save:legacy");
        storage.read();
        storage.write(pages);
        try (var files = Files.list(directory.resolve("conversations"))) {
            var file = files.findFirst().orElseThrow();
            var json = JsonParser.parseString(Files.readString(file)).getAsJsonObject();
            var chats = json.getAsJsonArray("pages").get(0).getAsJsonObject().getAsJsonArray("chats");
            var legacy = chats.get(0).getAsJsonObject();
            legacy.remove("scope");
            legacy.remove("paused");
            var other = legacy.deepCopy();
            other.addProperty("number", 2);
            chats.add(other);
            Files.writeString(file, json.toString());
        }

        var upgraded = storage.read();
        var records = upgraded.getFirst().chats();
        assertEquals(chat.messages(), records.getFirst().messages());
        assertFalse(records.getFirst().paused());
        Assertions.assertNotEquals(records.getFirst().scope(), records.getLast().scope());
        storage.write(upgraded);
        assertEquals(upgraded, storage.read());
    }

    @Test
    void preservesUnreadableAndFutureArchives() throws IOException {
        var storage = new ConversationStore(directory, player, "save:private-folder");
        storage.read();
        storage.write(pages);
        try (var files = Files.list(directory.resolve("conversations"))) {
            var file = files.findFirst().orElseThrow();
            assertFalse(file.toString().contains("private-folder"));

            for (var text : List.of("{", "null", "{\"version\":2,\"pages\":[]}", "{\"version\":1,\"pages\":[null]}")) {
                Files.writeString(file, text);
                assertThrows(IOException.class, storage::read);
                assertThrows(IOException.class, () -> storage.write(pages));
                assertEquals(text, Files.readString(file));
            }
        }
    }
}
