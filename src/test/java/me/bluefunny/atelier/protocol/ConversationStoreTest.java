package me.bluefunny.atelier.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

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
            List.of(new Message("You", "Hello", true), new Message("model", "你好", false)));
    private final List<Page> pages = List.of(new Page("CODEX", 0, List.of(chat)));

    @Test
    void separatesPlayerWorldAndServerAndPersistsDeletion() throws IOException {
        var storage = new ConversationStore(directory, player, "server:localhost:25565");
        assertTrue(storage.read().isEmpty());
        storage.write(pages);
        var reopened = new ConversationStore(directory, player, "server:localhost:25565");
        assertEquals(pages, reopened.read());
        for (var name : List.of("server:localhost:25566", "save:localhost:25565", "server:elsewhere:25565"))
            assertTrue(new ConversationStore(directory, player, name).read().isEmpty());
        assertTrue(new ConversationStore(directory, UUID.randomUUID(), "server:localhost:25565").read().isEmpty());
        reopened.write(List.of());
        assertTrue(storage.read().isEmpty());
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
