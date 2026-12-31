package me.bluefunny.atelier.client;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import com.google.gson.JsonIOException;

import org.slf4j.LoggerFactory;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.toasts.SystemToast;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.storage.LevelResource;

import me.bluefunny.atelier.protocol.ConversationStore;
import me.bluefunny.atelier.protocol.ConversationStore.Chat;
import me.bluefunny.atelier.protocol.ConversationStore.Page;

/** Local history is scoped to one player and save or server. */
final class ConversationArchive {
    private final LinkedHashMap<String, Page> pages = new LinkedHashMap<>();
    private final Map<Location, Pending> unsaved = new LinkedHashMap<>();
    private Failure warning;
    private Location warningSource;
    private SystemToast.SystemToastId warningId;
    private boolean warningPending;
    private ConversationStore store;
    private boolean recovering;
    private Location location;

    private record Location(Path directory, String key) {
    }

    private record Pending(ConversationStore store, boolean recovering, List<Page> pages) {
    }

    private enum Failure {
        UNREADABLE,
        STALE,
        WRITE
    }

    boolean available() {
        return location != null;
    }

    static String world(Minecraft client) throws IOException {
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

    void open(Path directory, Minecraft client) {
        close();
        try {
            String world = world(client);
            if (world != null) {
                var player = client.player.getUUID();
                location = new Location(directory.toAbsolutePath().normalize(),
                        ConversationStore.key(player + ":" + world));
                load(new ConversationStore(location.directory(), player, world));
            }
        } catch (IOException failure) {
            unreadable();
        }
    }

    private List<Page> read(ConversationStore source) {
        try {
            return source.read();
        } catch (IOException failure) {
            unreadable();
            return null;
        }
    }

    private void warn(Failure reason) {
        if (warning != reason || !java.util.Objects.equals(warningSource, location)) {
            // The previous toast can still be animating out when a new failure arrives.
            warningId = new SystemToast.SystemToastId(10000L);
            warningSource = location;
            warning = reason;
        }
        warningPending = true;
    }

    private void unreadable() {
        warn(Failure.UNREADABLE);
        LoggerFactory.getLogger("Atelier")
                .warn("[Atelier] Could not load local conversations. The archive will be left intact.");
    }

    private void load(ConversationStore primary) {
        var original = read(primary);
        var recovery = primary.recovery();
        var recovered = read(recovery);
        var pending = unsaved.get(location);
        boolean included = primary.includesRecovery(recovery);
        // A temporarily missing primary is not a repair while there are records in recovery.
        if (original != null && recovered != null && (included || !recovery.hasRecovery())
                && (pending == null || !pending.recovering())) {
            store = pending != null && pending.store() != null ? pending.store() : primary;
            putPages(pending == null ? original : pending.pages());
            if (pending != null) {
                persist(pending.pages(), null);
            }
            if (included) {
                clearRecovery(recovery);
            }
            return;
        }

        recovering = true;
        store = recovered == null ? null : recovery;
        if (recovered != null) {
            putPages(recovered);
        } else if (original != null) {
            putPages(original);
        }
        if (pending != null) {
            if (store != null && pending.store() != null && store.sameRevision(pending.store())) {
                pages.clear();
                putPages(pending.pages());
            } else {
                merge(pending.pages());
            }
            var snapshot = pages();
            if (!persist(snapshot, null)) {
                remember(snapshot);
                return;
            }
        }
        if (store == null || !primary.loadedFile()) {
            return;
        }

        var fallback = pages();
        pages.clear();
        putPages(original);
        store = primary;
        recovering = false;
        if (primary.includesRecovery(recovery)) {
            clearRecovery(recovery);
        } else {
            merge(fallback);
            // Commit to the repaired primary before exposing a writable merged view. If that fails,
            // continue checkpointing only the recovery history, without touching the repaired records.
            if (!persist(pages(), recovery)) {
                var current = read(recovery);
                pages.clear();
                if (current != null && recovery.hasRecovery()) {
                    putPages(current);
                    store = recovery;
                } else {
                    putPages(fallback);
                    store = null;
                }
                recovering = true;
            }
        }
    }

    private void putPages(List<Page> snapshot) {
        snapshot.forEach(page -> pages.put(page.provider(), page));
    }

    private void merge(List<Page> incoming) {
        var scopes = new HashSet<UUID>();
        pages.values().forEach(page -> page.chats().forEach(chat -> scopes.add(chat.scope())));
        var merged = new LinkedHashMap<String, Page>();
        for (var page : incoming) {
            var prior = pages.get(page.provider());
            var chats = new ArrayList<Chat>(prior == null ? List.of() : prior.chats());
            int selected = 0;
            for (int i = 0; i < page.chats().size(); i++) {
                var chat = page.chats().get(i);
                int index = -1;
                if (!scopes.add(chat.scope())) {
                    index = chats.indexOf(chat);
                    if (index < 0) {
                        var scope = UUID.randomUUID();
                        scopes.add(scope);
                        chat = new Chat(chat.number(), chat.title(), chat.draft(), chat.model(), chat.effort(),
                                chat.thread(), chat.bridge(), chat.throughTurn(), chat.messages(), scope,
                                chat.paused(), chat.tier(), chat.steps(), chat.hadClaims(), chat.binding(),
                                chat.unverified());
                    }
                }
                if (index < 0) {
                    index = chats.size();
                    chats.add(chat);
                }
                if (i == page.selected()) {
                    selected = index;
                }
            }
            merged.put(page.provider(), new Page(page.provider(), selected, chats));
        }
        pages.forEach(merged::putIfAbsent);
        pages.clear();
        pages.putAll(merged);
    }

    Page page(String key) {
        return pages.get(key);
    }

    List<Page> pages() {
        return List.copyOf(pages.values());
    }

    Chat thread(String provider, String id) {
        var page = page(provider);
        if (page == null || id.isBlank()) {
            return null;
        }

        return page.chats().stream().filter(chat -> id.equals(chat.thread())).findFirst().orElse(null);
    }

    boolean save(Map<String, List<AtelierSession>> groups, String selectedGroup, AtelierSession active,
            String removedGroup, AtelierSession removed, boolean retry) {
        var next = new LinkedHashMap<>(pages);
        for (var group : groups.entrySet()) {
            update(next, group.getKey(), group.getValue(), active,
                    group.getKey().equals(removedGroup) ? removed : null);
        }
        if (removedGroup != null && !groups.containsKey(removedGroup)) {
            update(next, removedGroup, List.of(), active, removed);
        }
        var selected = next.get(selectedGroup);
        if (selected != null) {
            next.putFirst(selectedGroup, selected);
        }

        var snapshot = List.copyOf(next.values());
        if (snapshot.equals(List.copyOf(pages.values()))) {
            if (!unsaved.containsKey(location)) {
                return true;
            }
            if (!retry) {
                return false;
            }
        }

        boolean saved = persist(snapshot, null);
        if (!saved) {
            if (removed != null) {
                return false;
            }
            remember(snapshot);
        }
        pages.clear();
        pages.putAll(next);
        return saved;
    }

    // An older endpoint remains intact while another one is in use.
    private void update(LinkedHashMap<String, Page> next, String provider, List<AtelierSession> sessions,
            AtelierSession active, AtelierSession removed) {
        var page = pages.get(provider);
        var chats = new LinkedHashMap<UUID, Chat>();
        if (page != null) {
            page.chats().forEach(chat -> chats.put(chat.scope(), chat));
        }
        if (removed != null) {
            chats.remove(UUID.fromString(removed.scope));
        }
        for (var session : sessions) {
            if (session.hasHistory() || session.hasPendingMessages() || !session.lastThread().isBlank()) {
                var chat = session.snapshot();
                chats.put(chat.scope(), chat);
            } else {
                chats.remove(UUID.fromString(session.scope));
            }
        }
        if (chats.isEmpty()) {
            next.remove(provider);
            return;
        }

        var ids = List.copyOf(chats.keySet());
        int selected = ids.indexOf(UUID.fromString(active.scope));
        if (selected < 0 && page != null) {
            selected = ids.indexOf(page.chats().get(page.selected()).scope());
        }
        next.put(provider, new Page(provider, Math.max(0, selected), List.copyOf(chats.values())));
    }

    private void remember(List<Page> snapshot) {
        if (location != null) {
            unsaved.put(location, new Pending(store, recovering, snapshot));
        }
    }

    private boolean persist(List<Page> snapshot, ConversationStore recovered) {
        if (store == null) {
            warn(available() ? Failure.UNREADABLE : Failure.WRITE);
            return false;
        }
        try {
            store.write(snapshot, recovered);
        } catch (ConversationStore.StaleArchive failure) {
            warn(Failure.STALE);
            return false;
        } catch (IOException | JsonIOException failure) {
            warn(Failure.WRITE);
            if (!unsaved.containsKey(location)) {
                LoggerFactory.getLogger("Atelier").warn("[Atelier] Could not save local conversations");
            }
            return false;
        }

        unsaved.remove(location);
        if (!recovering && warning != null && location.equals(warningSource)) {
            SystemToast.forceHide(Minecraft.getInstance().getToastManager(), warningId);
            warning = null;
            warningId = null;
            warningSource = null;
            warningPending = false;
        }
        if (recovered != null) {
            clearRecovery(recovered);
        }
        return true;
    }

    private void clearRecovery(ConversationStore recovered) {
        try {
            store.clearRecovery(recovered);
        } catch (ConversationStore.StaleArchive failure) {
            warn(Failure.STALE);
        } catch (IOException failure) {
            warn(Failure.WRITE);
            LoggerFactory.getLogger("Atelier").warn("[Atelier] Could not clear merged conversation recovery");
        }
    }

    // The session HUD is cleared on connection changes. Show the warning after that transition.
    void tick() {
        if (!warningPending) {
            return;
        }
        var message = switch (warning) {
            case UNREADABLE -> Component.translatable("atelier.conversation.archive_unreadable");
            case STALE -> Component.translatable("atelier.conversation.archive_stale");
            case WRITE -> Component.translatable("atelier.conversation.save_failed");
        };
        warningPending = false;
        var client = Minecraft.getInstance();
        var manager = client.getToastManager();
        if (manager.getToast(SystemToast.class, warningId) == null) {
            manager.addToast(SystemToast.multiline(client, warningId,
                    Component.translatable("screen.atelier.title"), message));
        }
    }

    void close() {
        location = null;
        pages.clear();
        store = null;
        recovering = false;
    }
}
