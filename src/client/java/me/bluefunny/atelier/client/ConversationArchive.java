package me.bluefunny.atelier.client;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;

import org.slf4j.LoggerFactory;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.minecraft.world.level.storage.LevelResource;

import me.bluefunny.atelier.protocol.ConversationStore;
import me.bluefunny.atelier.protocol.ConversationStore.Chat;
import me.bluefunny.atelier.protocol.ConversationStore.Page;

/** One file per player and save or server. Each connection only sees its own transcript group. */
final class ConversationArchive {
    private final LinkedHashMap<String, Page> pages = new LinkedHashMap<>();
    private ConversationStore store;
    private String key;
    boolean available() {
        return store != null;
    }
    String key() {
        return key;
    }

    private static String world(Minecraft client) throws IOException {
        var local = client.getSingleplayerServer();
        if (local != null) {
            var folder = local.getWorldPath(LevelResource.ROOT).toRealPath();
            var created = Files.readAttributes(folder, BasicFileAttributes.class).creationTime();
            return "save:" + folder + ":" + created;
        }
        var server = client.getCurrentServer();
        if (server == null || server.ip.isBlank() || !ServerAddress.isValidAddress(server.ip))
            return null;
        var address = ServerAddress.parseString(server.ip);
        return "server:" + address.getHost().toLowerCase(Locale.ROOT) + ":" + address.getPort();
    }

    Page open(Path directory, Minecraft client) {
        try {
            String world = world(client);
            if (world != null) {
                key = ConversationStore.key(client.player.getUUID() + ":" + world);
                store = new ConversationStore(directory, client.player.getUUID(), world);
                for (var page : store.read())
                    pages.put(page.provider(), page);
            }
        } catch (IOException | RuntimeException failure) {
            store = null;
            LoggerFactory.getLogger("Atelier")
                    .warn("Could not load local conversations. The archive will be left intact.");
        }
        return pages.isEmpty() ? null : pages.firstEntry().getValue();
    }

    Page page(String key) {
        return pages.get(key);
    }

    Chat thread(String id) {
        var page = page("CODEX");
        if (page == null || id.isBlank())
            return null;
        return page.chats().stream().filter(chat -> id.equals(chat.thread())).findFirst().orElse(null);
    }

    void save(String provider, List<AtelierSession> sessions, AtelierSession active) {
        if (provider == null)
            return;
        sessions = sessions.stream().filter(AtelierSession::hasHistory).toList();
        if (sessions.isEmpty()) {
            if (pages.remove(provider) == null)
                return;
        } else {
            var chats = sessions.stream().map(AtelierSession::snapshot).toList();
            pages.putFirst(provider, new Page(provider, Math.max(0, sessions.indexOf(active)), chats));
        }
        if (store != null)
            try {
                store.write(List.copyOf(pages.values()));
            } catch (IOException | RuntimeException failure) {
                LoggerFactory.getLogger("Atelier").warn("Could not save local conversations");
            }
    }

    void close() {
        key = null;
        pages.clear();
        store = null;
    }
}
