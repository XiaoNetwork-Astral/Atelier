package me.bluefunny.atelier.client;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import org.slf4j.LoggerFactory;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.toasts.SystemToast;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.storage.LevelResource;

import me.bluefunny.atelier.protocol.ConversationStore;
import me.bluefunny.atelier.protocol.ConversationStore.Chat;
import me.bluefunny.atelier.protocol.ConversationStore.Page;

/** One file per player and save or server. Each connection only sees its own transcript group. */
final class ConversationArchive {
    private final LinkedHashMap<String, Page> pages = new LinkedHashMap<>();
    private final LinkedHashMap<String, List<Page>> unsaved = new LinkedHashMap<>();
    static final SystemToast.SystemToastId SAVE_FAILED = new SystemToast.SystemToastId(10000L);
    private boolean warn;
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
        if (server == null || server.ip.isBlank() || !ServerAddress.isValidAddress(server.ip)) {
            return null;
        }
        var address = ServerAddress.parseString(server.ip);
        return "server:" + address.getHost().toLowerCase(Locale.ROOT) + ":" + address.getPort();
    }

    Page open(Path directory, Minecraft client) {
        try {
            String world = world(client);
            if (world != null) {
                key = ConversationStore.key(client.player.getUUID() + ":" + world);
                store = new ConversationStore(directory, client.player.getUUID(), world);
                var saved = store.read();

                for (var page : unsaved.getOrDefault(key, saved)) {
                    pages.put(page.provider(), page);
                }
                if (unsaved.containsKey(key)) {
                    persist(List.copyOf(pages.values()));
                }
            }
        } catch (IOException | RuntimeException failure) {
            store = null;
            warn = true;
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
        if (page == null || id.isBlank()) {
            return null;
        }

        return page.chats().stream().filter(chat -> id.equals(chat.thread())).findFirst().orElse(null);
    }

    boolean save(String provider, List<AtelierSession> sessions, AtelierSession active, boolean deleting) {
        if (provider == null) {
            return true;
        }
        var next = new LinkedHashMap<>(pages);
        sessions = sessions.stream().filter(AtelierSession::hasHistory).toList();
        if (sessions.isEmpty()) {
            if (next.remove(provider) == null) {
                return true;
            }
        } else {
            var chats = sessions.stream().map(AtelierSession::snapshot).toList();
            next.putFirst(provider, new Page(provider, Math.max(0, sessions.indexOf(active)), chats));
        }

        return apply(next, deleting);
    }

    // A hot switch can leave work running on more than one endpoint at once.
    // Replace only the scopes we own. Hidden conversations at either endpoint must survive.
    boolean merge(String provider, List<AtelierSession> sessions, AtelierSession active, AtelierSession removed) {
        var next = new LinkedHashMap<>(pages);
        var page = pages.get(provider);
        var chats = new LinkedHashMap<UUID, Chat>();
        if (page != null) {
            page.chats().forEach(chat -> chats.put(chat.scope(), chat));
        }

        if (removed != null) {
            chats.remove(UUID.fromString(removed.scope));
        }
        for (var session : sessions) {
            if (session.hasHistory()) {
                var chat = session.snapshot();
                chats.put(chat.scope(), chat);
            }
        }

        if (chats.isEmpty()) {
            next.remove(provider);
        } else {
            var ids = List.copyOf(chats.keySet());
            int selected = ids.indexOf(UUID.fromString(active.scope));
            if (selected < 0 && page != null) {
                selected = ids.indexOf(page.chats().get(page.selected()).scope());
            }

            next.putFirst(provider, new Page(provider, Math.max(0, selected), List.copyOf(chats.values())));
        }
        return apply(next, removed != null);
    }

    private boolean apply(LinkedHashMap<String, Page> next, boolean deleting) {
        var snapshot = List.copyOf(next.values());
        boolean saved = persist(snapshot);
        if (!saved) {
            if (deleting) {
                return false;
            }
            // Retry only a previously readable archive, and only for the same player and world.
            if (store != null) {
                unsaved.put(key, snapshot);
            }
        }
        pages.clear();
        pages.putAll(next);
        return saved;
    }

    private boolean persist(List<Page> snapshot) {
        if (key == null) {
            return true;
        }
        if (store != null) {
            try {
                store.write(snapshot);
                unsaved.remove(key);
                if (unsaved.isEmpty()) {
                    warn = false;
                    SystemToast.forceHide(Minecraft.getInstance().getToastManager(), SAVE_FAILED);
                }

                return true;
            } catch (IOException | RuntimeException failure) {
                LoggerFactory.getLogger("Atelier").warn("Could not save local conversations");
            }
        }

        warn = true;
        return false;
    }

    // The session HUD is cleared on connection changes. Show the warning after that transition.
    void tick() {
        if (!warn) {
            return;
        }
        warn = false;
        var client = Minecraft.getInstance();
        var manager = client.getToastManager();
        if (manager.getToast(SystemToast.class, SAVE_FAILED) == null) {
            manager.addToast(SystemToast.multiline(client, SAVE_FAILED, Component.translatable("screen.atelier.title"),
                    Component.translatable("atelier.conversation.save_failed")));
        }
    }

    void close() {
        key = null;
        pages.clear();
        store = null;
    }
}
