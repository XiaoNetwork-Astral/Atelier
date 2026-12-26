package me.bluefunny.atelier.client;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

import com.google.gson.JsonObject;

import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.language.I18n;

import me.bluefunny.atelier.client.AtelierSession.Mode;
import me.bluefunny.atelier.client.ui.AtelierScreen;
import me.bluefunny.atelier.client.ui.Workspace;
import me.bluefunny.atelier.protocol.CodexSocket;
import me.bluefunny.atelier.protocol.ConversationStore.Chat;
import me.bluefunny.atelier.protocol.ConversationStore.Page;
import me.bluefunny.atelier.protocol.Values;

/** One world and connection scheme. Threads own independent jobs, tool callbacks and drafts. */
public final class Conversations {
    private final AtelierSession root;
    private final List<AtelierSession> sessions = new ArrayList<>();
    private AtelierSession active;
    private int revision;
    private boolean opening;
    private boolean rootRemoved;
    final CodexSocket.Service codex = new CodexSocket.Service();
    private final ConversationArchive archive = new ConversationArchive();
    private String provider;
    private AtelierSession pending;
    private final Map<AtelierSession, String> priorApi = new IdentityHashMap<>();
    private boolean switched;

    void switchApi(String next) {
        if (next.equals(provider)) {
            return;
        }
        String previous = provider;
        switched = true;
        for (var session : sessions) {
            if (session.hasHistory() || session.apiInFlight()) {
                priorApi.putIfAbsent(session, previous);
            }

            if (next.equals(priorApi.get(session))) {
                priorApi.remove(session);
            }
        }
        provider = next;
        var page = archive.page(next);
        if (page != null) {
            for (var chat : page.chats()) {
                if (sessions.stream().anyMatch(s -> s.scope.equals(chat.scope().toString()))) {
                    continue;
                }

                var resumed = new AtelierSession(root, null);
                resumed.restore(chat, false);
                if (resumed.usesDefaultTitle()
                        && sessions.stream().anyMatch(s -> s.usesDefaultTitle() && s.number == resumed.number)) {
                    resumed.number = nextNumber();
                }

                sessions.add(resumed);
            }
        }
        revision++;
    }

    boolean changingEndpoint(AtelierSession session) {
        return priorApi.containsKey(session);
    }

    boolean archiveBeforeSwitch(AtelierSession session) {
        var old = priorApi.get(session);
        if (old == null) {
            return true;
        }
        if (!archive.merge(old, List.of(session), session, null)) {
            return false;
        }

        priorApi.remove(session);
        revision++;
        return true;
    }

    private boolean save(List<AtelierSession> group, AtelierSession selected, AtelierSession removed) {
        if (!switched) {
            return archive.save(provider, group, selected, removed != null);
        }
        if (removed != null) {
            String key = priorApi.getOrDefault(removed, provider);
            return archive.merge(key,
                    group.stream().filter(s -> key.equals(priorApi.getOrDefault(s, provider))).toList(), selected,
                    removed);
        }

        boolean saved = true;
        var keys = new LinkedHashSet<>(priorApi.values());
        keys.remove(provider);
        keys.add(provider);
        for (String key : keys) {
            saved &= archive.merge(key,
                    group.stream().filter(s -> key.equals(priorApi.getOrDefault(s, provider))).toList(), selected,
                    null);
        }

        return saved;
    }

    void enter(Path directory, Minecraft client) {
        var page = archive.open(directory, client);
        root.workspace().enter(archive.key(), page == null ? null : page.provider());
        if (page != null && root.workspace().selectedMode() != null
                && !page.provider().split(":")[0].equals(root.workspace().selectedMode().name())) {
            page = archive.page(root.workspace().selectedMode().name());
        }

        if (page != null && sessions.isEmpty() && !root.connected()) {
            provider = page.provider();
            root.workspace().restoreMode(provider);
            restore(page, page.selected(), false);
        }
    }

    boolean available() {
        return archive.available();
    }

    void restoreDimension() {
        var page = archive.page(root.workspace().selectedMode() == null ? "" : root.workspace().selectedMode().name());
        if (page != null && sessions.isEmpty()) {
            provider = page.provider();
            restore(page, page.selected(), false);
        }
    }

    void leave() {
        codex.close();
        archive.close();
    }

    Chat thread(String id) {
        return archive.thread(id);
    }

    void attached(String key, String thread) {
        if (provider != null && !provider.equals(key)) {
            closeOthers();
        }
        provider = key;
        var page = archive.page(key);
        if (page == null || !sessions.isEmpty()) {
            return;
        }

        int index = page.selected();
        if (key.equals("CODEX")) {
            var chat = archive.thread(thread);
            index = chat == null ? -1 : page.chats().indexOf(chat);
        }

        restore(page, index, true);
    }

    private void restore(Page page, int primary, boolean online) {
        for (int i = 0; i < page.chats().size(); i++) {
            var session = i == primary ? root : new AtelierSession(root, null);
            session.restore(page.chats().get(i), online && session == root);
            sessions.add(session);
        }

        if (primary < 0) {
            root.number = nextNumber();
            sessions.add(root);
        }
        active = root;
        revision++;
    }

    public void newAfterMissing() {
        if (!root.missingThread() || root.connected() || opening) {
            return;
        }
        if (sessions.contains(root)) {
            var copy = new AtelierSession(root, null);
            copy.restore(root.snapshot(), false);
            sessions.set(sessions.indexOf(root), copy);
        }

        root.clearConversation();
        root.number = nextNumber();
        sessions.add(root);
        active = root;
        provider = Mode.CODEX.name();
        revision++;
    }

    public String lastThread() {
        if (Mode.CODEX.name().equals(provider) && !active.lastThread().isBlank()) {
            return active.lastThread();
        }
        var page = archive.page("CODEX");
        return page == null ? "" : page.chats().get(page.selected()).thread();
    }

    public Workspace.Defaults defaults(Mode mode, String model, String effort) {
        if (!root.connected() && provider != null
                && (provider.equals(mode.name()) || provider.startsWith(mode.name() + ":"))
                && !active.savedModel().model().isBlank()) {
            return active.savedModel();
        }

        return root.workspace().defaults(mode, model, effort);
    }

    private AtelierSession sourceFor(AtelierSession target) {
        if (root != target && root.ready()) {
            return root;
        }
        return sessions.stream().filter(s -> s != target && s.ready()).findFirst().orElse(null);
    }

    public boolean canResume(AtelierSession session) {
        return sessions.contains(session) && !session.connected() && !session.connecting()
                && sourceFor(session) != null;
    }

    public void resume(AtelierSession session) {
        if (!canResume(session) || opening) {
            return;
        }
        opening = true;
        revision++;
        try {
            sourceFor(session).resume(session).whenComplete((ignored, error) -> {
                if (!sessions.contains(session)) {
                    return;
                }

                opening = false;
                revision++;
                if (error != null) {
                    session.results().notify("failed", I18n.get("atelier.connect_failed"));
                }
            });
        } catch (IOException | RuntimeException failure) {
            opening = false;
            session.results().notify("failed", I18n.get("atelier.connect_failed"));
        }
    }

    int nextNumber() {
        var occupied = new BitSet();
        for (var session : sessions) {
            if (session.usesDefaultTitle()) {
                occupied.set(session.number);
            }
        }

        return occupied.nextClearBit(1);
    }

    Conversations(AtelierSession root) {
        this.root = active = root;
    }

    public void syncInitial() {
        if (!rootRemoved && sessions.isEmpty() && root.ready()
                && (root.anchors().hasSelection() || !root.lines().isEmpty() || root.stoppable())) {
            sessions.add(root);
            revision++;
        }
    }

    boolean removed(AtelierSession session) {
        return session == root && rootRemoved;
    }

    public boolean removable(AtelierSession session) {
        return !opening && sessions.contains(session) && !session.stoppable() && !session.results().claimed()
                && !session.design().hasDraft() && !session.design().ready() && session.team().question() == null;
    }

    public boolean remove(AtelierSession session) {
        if (!removable(session)) {
            return false;
        }
        int index = sessions.indexOf(session);
        var remaining = new ArrayList<>(sessions);
        remaining.remove(index);
        var selected = session != active
                ? active
                : remaining.isEmpty() ? root : remaining.get(Math.min(index, remaining.size() - 1));
        if (!save(remaining, selected, session)) {
            active.results().notify("failed", I18n.get("atelier.conversation.delete_failed"));
            return false;
        }

        priorApi.remove(session);
        sessions.remove(index);
        active = selected;
        revision++;
        if (session == root) {
            // The first session owns the shared connection. Keep it available for future forks.
            root.releaseHttpSlot();
            rootRemoved = true;
            root.clearConversation();
        } else {
            session.retire();
        }

        return true;
    }

    public AtelierSession active() {
        return active;
    }

    public List<AtelierSession> all() {
        return List.copyOf(sessions);
    }

    public int revision() {
        return revision;
    }

    public boolean opening() {
        return opening;
    }

    List<AtelierSession> clients() {
        var result = new ArrayList<>(sessions);
        if (!sessions.contains(root)) {
            result.add(root);
        }

        for (var session : sessions) {
            session.team().clients(result);
        }
        return result;
    }

    public AtelierSession linked(int region) {
        for (var session : sessions) {
            if (session.results().owns(region)) {
                return session;
            }
        }

        return requesting(region);
    }

    AtelierSession requesting(int region) {
        for (var session : sessions) {
            if (session.team().references(region)) {
                return session;
            }
        }

        return null;
    }

    AtelierSession recipient(JsonObject event) {
        String agent = Values.text(event, "agent", "");
        for (var session : sessions) {
            if (agent.endsWith("@" + session.scope)) {
                return session;
            }
        }

        return agent.contains("@") || rootRemoved ? null : root;
    }

    public void select(AtelierSession session) {
        if (sessions.contains(session)) {
            active = session;
            revision++;
        }
    }

    // A new peer can take an unused entry, never a previous client's conversation.
    AtelierSession httpSession() {
        if (!rootRemoved && root.availableHttpSlot()) {
            if (!sessions.contains(root)) {
                sessions.add(root);
                revision++;
            }

            return root;
        }
        for (var session : sessions) {
            if (session.availableHttpSlot()) {
                return session;
            }
        }

        var next = new AtelierSession(root, null);
        next.number = nextNumber();
        sessions.add(next);
        if (rootRemoved && active == root) {
            active = next;
        }

        revision++;
        return next;
    }

    public void create() {
        if (opening || !active.ready() || !root.anchors().hasSelection()) {
            return;
        }
        syncInitial();
        open(active, null, active);
    }

    public boolean canBranch(AtelierSession source, AtelierScreen.Line selected) {
        return !opening && !changingEndpoint(source) && sessions.contains(source)
                && (source.ready() || canResume(source))
                && source.branchPoint(selected) != null;
    }

    public boolean branch(AtelierSession source, AtelierScreen.Line selected) {
        if (!canBranch(source, selected)) {
            return false;
        }
        return open(source, source.branchPoint(selected), source.ready() ? source : sourceFor(source));
    }

    private boolean open(AtelierSession source, AtelierScreen.Line answer,
            AtelierSession host) {
        var previous = active;
        var next = new AtelierSession(source, null);
        next.number = nextNumber();
        sessions.add(next);
        pending = next;
        active = next;
        opening = true;
        revision++;

        try {
            var action = answer == null ? source.fork(next) : host.branch(source, answer, next);
            action.whenComplete((ignored, error) -> {
                if (!sessions.contains(next)) {
                    return;
                }
                if (error != null) {
                    failed(previous, next);
                } else {
                    pending = null;
                    opening = false;
                    revision++;
                }
            });
        } catch (IOException | RuntimeException failure) {
            failed(previous, next);
        }

        return sessions.contains(next);
    }

    private void failed(AtelierSession source, AtelierSession next) {
        if (active == next) {
            active = source;
        }
        sessions.remove(next);
        pending = null;
        next.retire();
        opening = false;
        revision++;
        source.results().notify("failed", I18n.get("atelier.connect_failed"));
    }

    void closeOthers() {
        var prior = all();
        var saved = prior.stream().filter(s -> s != pending).toList();
        if (saved.isEmpty() && !rootRemoved && root.hasHistory()) {
            saved = List.of(root);
        }

        save(saved, active, null);
        switched = false;
        priorApi.clear();
        pending = null;
        provider = null;
        sessions.clear();
        rootRemoved = false;
        root.number = 1;
        active = root;
        opening = false;
        revision++;

        for (var s : prior) {
            if (s != root) {
                s.retire();
            }
        }
    }

    void tick() {
        archive.tick();
        root.tick();
        syncInitial();
        for (var s : all()) {
            if (s != root) {
                s.tick();
            }
        }

        root.anchors().retireChildren();
    }
}
