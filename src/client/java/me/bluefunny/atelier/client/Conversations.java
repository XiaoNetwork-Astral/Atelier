package me.bluefunny.atelier.client;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.google.gson.JsonObject;

import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.language.I18n;

import me.bluefunny.atelier.client.AtelierSession.Mode;
import me.bluefunny.atelier.client.ui.AtelierScreen;
import me.bluefunny.atelier.client.ui.Workspace;
import me.bluefunny.atelier.protocol.CodexSocket;
import me.bluefunny.atelier.protocol.ConversationStore;
import me.bluefunny.atelier.protocol.ConversationStore.Chat;
import me.bluefunny.atelier.protocol.ConversationStore.Page;
import me.bluefunny.atelier.protocol.Values;

/** One world. Threads own independent jobs, tool callbacks and drafts. */
public final class Conversations {
    private static final String HTTP = "MCP:HTTP";
    private static final long CHECKPOINT_NANOS = 5_000_000_000L;
    private final AtelierSession root;
    private final List<AtelierSession> sessions = new ArrayList<>();
    private final Map<AtelierSession, String> providers = new IdentityHashMap<>();
    private AtelierSession active;
    private int revision;
    private boolean rootRemoved;
    final CodexSocket.Service codex = new CodexSocket.Service();
    private final ConversationArchive archive = new ConversationArchive();
    private String provider;
    private String disconnectedRootProvider;
    private AtelierSession pending;
    private AtelierSession resuming;
    private AtelierSession openingHost;
    private long checkpointAt;

    static String codexKey(URI endpoint) {
        return "CODEX:" + ConversationStore.key(endpoint.toString());
    }

    public static String subscriptionKey(String accountId) {
        return "SUBSCRIPTION:" + ConversationStore.key(accountId);
    }

    private String key(AtelierSession session) {
        return providers.getOrDefault(session, provider);
    }

    void switchApi(String next) {
        if (next.equals(provider)) {
            return;
        }
        for (var session : sessions) {
            switchApi(session, next);
        }
        if (!sessions.contains(root)) {
            switchApi(root, next);
        }
        provider = next;
        root.workspace().rememberProvider(next);
        restoreLocal(archive.page(next));
        revision++;
    }

    private void switchApi(AtelierSession session, String next) {
        if (session.chatApi() == null) {
            return;
        }
        if (!session.hasHistory() && !session.apiInFlight()) {
            providers.put(session, next);
        } else if (!providers.containsKey(session)) {
            providers.put(session, provider);
        }
    }

    boolean changingEndpoint(AtelierSession session) {
        String previous = key(session);
        return previous != null && previous.startsWith("API:") && !previous.equals(provider);
    }

    boolean archiveBeforeSwitch(AtelierSession session) {
        if (!changingEndpoint(session)) {
            return true;
        }
        String old = key(session);
        if (!archive.save(Map.of(old, List.of(session)), old, session, null, null, true)) {
            return false;
        }
        if (session.hasHistory()) {
            var copy = new AtelierSession(root, null);
            copy.restore(session.snapshot(), false);
            copy.resumeOnOpen = true;
            sessions.add(copy);
            providers.put(copy, old);
            session.number = nextNumber();
        }
        providers.put(session, provider);
        revision++;
        return true;
    }

    private boolean save(List<AtelierSession> group, AtelierSession selected, AtelierSession removed, boolean retry) {
        var groups = new LinkedHashMap<String, List<AtelierSession>>();
        for (var session : group) {
            var key = key(session);
            if (key != null) {
                groups.computeIfAbsent(key, ignored -> new ArrayList<>()).add(session);
            }
        }
        return archive.save(groups, key(selected), selected, removed == null ? null : key(removed), removed, retry);
    }

    boolean checkpoint() {
        boolean saved = save(checkpointSessions(), active, null, true);
        checkpointAt = System.nanoTime() + CHECKPOINT_NANOS;
        return saved;
    }

    private List<AtelierSession> checkpointSessions() {
        var group = pending == null ? sessions : sessions.stream().filter(s -> s != pending).toList();
        if (!rootRemoved && key(root) != null && !group.contains(root)) {
            var withRoot = new ArrayList<>(group);
            withRoot.add(root);
            return withRoot;
        }
        return group;
    }

    void enter(Path directory, Minecraft client) {
        archive.open(directory, client);
        // Other providers' conversations remain available as detached history.
        var exact = archive.page(root.workspace().selectedProvider());
        if (exact != null && managed(exact.provider()) && !root.connected()) {
            root.restore(exact.chats().get(exact.selected()), false);
            providers.put(root, exact.provider());
            sessions.add(root);
        }
        restoreLocalPages(exact);
        if (exact != null) {
            var selected = find(exact.provider(), exact.chats().get(exact.selected()).scope());
            if (selected != null) {
                active = selected;
            }
        }
        checkpointAt = System.nanoTime() + CHECKPOINT_NANOS;
        revision++;
    }

    boolean canAutoAttachCodex() {
        String selected = root.workspace().selectedProvider();
        return archive.available()
                && (Mode.CODEX.name().equals(selected) || codexKey(CodexSocket.LOCAL).equals(selected));
    }

    void leave() {
        codex.close();
        archive.close();
    }

    Chat thread(String key, String id) {
        if (id.isBlank()) {
            return null;
        }
        for (var session : sessions) {
            if (key.equals(key(session)) && id.equals(session.lastThread())) {
                return session.snapshot();
            }
        }
        return archive.thread(key, id);
    }

    void attached(String key, String thread, boolean keepSelection) {
        boolean sameRoot = key.equals(key(root)) && sessions.contains(root);
        disconnectedRootProvider = null;
        provider = key;
        root.workspace().rememberProvider(key);
        var page = archive.page(key);
        if (page != null && thread.isBlank() && !sameRoot) {
            var chat = page.chats().get(page.selected());
            var detached = find(key, chat.scope());
            if (detached == null || detached == root || !detached.hasSelectionResult(false)) {
                if (detached != null && !detached.connected()) {
                    chat = detached.snapshot();
                }
                root.restore(chat, true);
            }
        }
        providers.put(root, key);
        for (var it = sessions.iterator(); it.hasNext();) {
            var detached = it.next();
            if (detached != root && !detached.connected() && key.equals(key(detached))
                    && root.scope.equals(detached.scope)) {
                it.remove();
                providers.remove(detached);
                detached.retire();
            }
        }
        if (!sessions.contains(root) && root.hasHistory()) {
            sessions.addFirst(root);
        }
        restoreLocalPages(page);
        rootRemoved = false;
        if ((!sameRoot && !keepSelection) || !sessions.contains(active)) {
            active = root;
        }
        revision++;
    }

    private static boolean managed(String key) {
        return key.startsWith("API:") || key.startsWith("SUBSCRIPTION:") || key.startsWith("CODEX:");
    }

    private AtelierSession find(String key, UUID scope) {
        String id = scope.toString();
        return sessions.stream().filter(s -> key.equals(key(s)) && id.equals(s.scope)).findFirst().orElse(null);
    }

    private void restoreLocal(Page page) {
        if (page == null) {
            return;
        }
        for (var chat : page.chats()) {
            if (find(page.provider(), chat.scope()) == null) {
                var restored = new AtelierSession(root, null);
                restored.restore(chat, false);
                restored.resumeOnOpen = managed(page.provider());
                sessions.add(restored);
                providers.put(restored, page.provider());
            }
        }
    }

    private void restoreLocalPages(Page preferred) {
        restoreLocal(preferred);
        for (var page : archive.pages()) {
            if (page != preferred) {
                restoreLocal(page);
            }
        }
        if (!sessions.contains(root) && providers.containsKey(root)) {
            root.number = nextNumber();
        }
    }

    public String lastThread() {
        return lastThread(codexKey(CodexSocket.LOCAL));
    }

    String lastThread(String key) {
        if (key.equals(key(active)) && !active.lastThread().isBlank()) {
            return active.lastThread();
        }
        return archivedThread(key);
    }

    String archivedThread(String key) {
        var page = archive.page(key);
        return page == null ? "" : page.chats().get(page.selected()).thread();
    }

    public Workspace.Defaults defaults(String key, String model, String effort) {
        if (key.equals(key(active)) && !active.savedModel().model().isBlank()) {
            return active.savedModel();
        }
        var page = archive.page(key);
        if (page != null) {
            var chat = page.chats().get(page.selected());
            if (!chat.model().isBlank()) {
                return new Workspace.Defaults(chat.model(), chat.effort());
            }
        }
        return new Workspace.Defaults(model, effort);
    }

    private AtelierSession sourceFor(AtelierSession target) {
        String key = key(target);
        if (key == null) {
            return null;
        }
        if (root != target && root.ready() && !changingEndpoint(root) && key.equals(key(root))) {
            return root;
        }
        return sessions.stream().filter(s -> s != target && s.ready() && !changingEndpoint(s) && key.equals(key(s)))
                .findFirst().orElse(null);
    }

    private AtelierSession resumeHost(AtelierSession session) {
        String key = key(session);
        if (key == null || !managed(key) || !key.equals(root.workspace().selectedProvider())
                || session.connected() || session.connecting()) {
            return null;
        }
        var source = sourceFor(session);
        return source != null && source.historySourceFor(session) ? source : null;
    }

    public boolean canResume(AtelierSession session) {
        return sessions.contains(session) && (root.canResumeHttp(session) || resumeHost(session) != null);
    }

    public boolean resuming(AtelierSession session) {
        return resuming == session;
    }

    /** Only the foreground chat asks for an automatic attempt; HTTP binding always needs a click. */
    public void resumeSelected() {
        var session = active;
        if (session.resumeOnOpen && !opening()) {
            var host = resumeHost(session);
            if (host != null && host.knownHistoryIdentity() && session.knownHistoryIdentity()) {
                resumeManaged(session, host);
            }
        }
    }

    public void resume(AtelierSession session) {
        if (!sessions.contains(session) || opening()) {
            return;
        }
        if (root.canResumeHttp(session)) {
            root.resumeHttp(session);
            return;
        }
        var host = resumeHost(session);
        if (host != null) {
            resumeManaged(session, host);
        }
    }

    private void resumeManaged(AtelierSession session, AtelierSession host) {
        session.resumeOnOpen = false;
        resuming = session;
        openingHost = host;
        revision++;
        try {
            host.resume(session, key(session)).whenComplete((ignored, error) -> finishResume(session, error));
        } catch (IOException | RuntimeException failure) {
            finishResume(session, failure);
        }
    }

    private void finishResume(AtelierSession session, Throwable failure) {
        if (resuming != session) {
            return;
        }
        resuming = null;
        openingHost = null;
        revision++;
        if (failure != null) {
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
        if (!rootRemoved && !sessions.contains(root) && root.ready()
                && (root.anchors().hasSelection() || root.hasHistory() || root.stoppable())) {
            sessions.addFirst(root);
            revision++;
        }
    }

    boolean removed(AtelierSession session) {
        return session == root && rootRemoved;
    }

    public boolean removable(AtelierSession session) {
        return sessions.contains(session) && session != pending && session != resuming && session != openingHost
                && !session.stoppable() && !session.results().claimed() && !session.design().hasDraft()
                && !session.design().ready() && session.team().question() == null
                && !session.hasParkedSelectionWork() && !session.hasSelectionResult(true);
    }

    public String removalScope(AtelierSession session) {
        return removable(session) ? session.scope : null;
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
        if (!save(remaining, selected, session, true)) {
            active.results().notify("failed", I18n.get("atelier.conversation.delete_failed"));
            return false;
        }

        boolean sameDisconnectedRoot = session != root && disconnectedRootProvider != null
                && disconnectedRootProvider.equals(key(session)) && root.scope.equals(session.scope);
        providers.remove(session);
        sessions.remove(index);
        active = selected;
        revision++;
        if (session == root) {
            // The first session owns the shared connection. Keep it available for future forks.
            root.releaseHttpSlot();
            rootRemoved = true;
            root.clearConversation();
        } else {
            if (sameDisconnectedRoot) {
                clearDisconnectedRoot();
            }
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
        return pending != null || resuming != null;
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
        if (!rootRemoved && root.results().owns(region)) {
            return root;
        }
        return requesting(region);
    }

    AtelierSession requesting(int region) {
        for (var session : sessions) {
            if (session.team().references(region)) {
                return session;
            }
        }
        return !rootRemoved && root.team().references(region) ? root : null;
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

    // A fresh claim may take an unused entry, never another peer's history.
    AtelierSession httpSession() {
        if (!rootRemoved && root.availableHttpSlot()) {
            if (!sessions.contains(root)) {
                sessions.addFirst(root);
            }
            return selectHttp(root);
        }
        for (var session : sessions) {
            if (session != pending && session != resuming && session.availableHttpSlot()) {
                return selectHttp(session);
            }
        }

        var next = new AtelierSession(root, null);
        next.number = nextNumber();
        sessions.add(next);
        return selectHttp(next);
    }

    boolean httpHistory(AtelierSession session) {
        return sessions.contains(session) && HTTP.equals(key(session)) && session.hasHistory()
                && session.awaitingHttpRebind();
    }

    AtelierSession httpSession(UUID authorizedScope) {
        var target = find(HTTP, authorizedScope);
        return target != null && httpHistory(target) ? selectHttp(target) : null;
    }

    private AtelierSession selectHttp(AtelierSession session) {
        providers.put(session, HTTP);
        root.workspace().rememberProvider(HTTP);
        active = session;
        revision++;
        return session;
    }

    public boolean canCreate() {
        return !opening() && root.anchors().hasSelection() && (root.canResumeHttp(null) || creationSource() != null);
    }

    public void create() {
        if (opening() || !root.anchors().hasSelection()) {
            return;
        }
        if (root.canResumeHttp(null)) {
            root.resumeHttp(null);
            return;
        }
        var source = creationSource();
        if (source != null) {
            syncInitial();
            open(source, null, source);
        }
    }

    private AtelierSession creationSource() {
        var source = active.ready() ? active : root.ready() ? root : sourceFor(active);
        return source != null && (root.http() == null || source.activeMode() != Mode.MCP) ? source : null;
    }

    private AtelierSession branchHost(AtelierSession source) {
        String key = key(source);
        if (opening() || key == null || !managed(key) || changingEndpoint(source) || !sessions.contains(source)) {
            return null;
        }

        return source.ready() ? source : resumeHost(source);
    }

    public AtelierScreen.Line branchAnswer(AtelierSession source, AtelierScreen.Line selected) {
        return branchHost(source) == null ? null : source.branchPoint(selected);
    }

    public boolean canBranch(AtelierSession source, AtelierScreen.Line selected) {
        return branchAnswer(source, selected) != null;
    }

    public boolean branch(AtelierSession source, AtelierScreen.Line selected) {
        var host = branchHost(source);
        if (host == null) {
            return false;
        }

        var answer = source.branchPoint(selected);
        return answer != null && open(source, answer, host);
    }

    private boolean open(AtelierSession source, AtelierScreen.Line answer, AtelierSession host) {
        var previous = active;
        var next = new AtelierSession(source, null);
        next.number = nextNumber();
        sessions.add(next);
        providers.put(next, answer == null && changingEndpoint(source) ? provider : key(source));
        pending = next;
        openingHost = host;
        active = next;
        revision++;

        try {
            var action = answer == null ? source.fork(next) : host.branch(source, answer, next);
            action.whenComplete((ignored, error) -> {
                if (pending != next) {
                    return;
                }
                if (error != null) {
                    failed(previous, next);
                } else {
                    pending = null;
                    openingHost = null;
                    revision++;
                }
            });
        } catch (IOException | RuntimeException failure) {
            failed(previous, next);
        }

        return sessions.contains(next);
    }

    private void failed(AtelierSession previous, AtelierSession next) {
        if (active == next) {
            active = sessions.contains(previous) ? previous : root;
        }
        sessions.remove(next);
        providers.remove(next);
        pending = null;
        openingHost = null;
        next.retire();
        revision++;
        active.results().notify("failed", I18n.get("atelier.connect_failed"));
    }

    void closeOthers(boolean keepLocal) {
        var prior = all();
        boolean saved = checkpoint();
        String rootProvider = key(root);
        if (rootProvider != null) {
            disconnectedRootProvider = rootProvider;
        }
        pending = null;
        resuming = null;
        openingHost = null;
        provider = null;
        sessions.clear();
        rootRemoved = false;
        root.number = 1;
        active = root;

        for (var session : prior) {
            if (session != root) {
                if (keepLocal && (session.results().active() || session.hasParkedSelectionWork()
                        || session.hasSelectionResult(false))) {
                    session.disconnect();
                    sessions.add(session);
                } else {
                    session.retire();
                }
            }
        }
        providers.keySet().retainAll(sessions);
        if (keepLocal) {
            String selectedProvider = root.workspace().selectedProvider();
            if (saved && archive.available() && replacingRootProvider(selectedProvider)) {
                clearDisconnectedRoot();
            }
            var page = archive.page(selectedProvider);
            restoreLocalPages(page);
            if (page != null) {
                var selected = find(page.provider(), page.chats().get(page.selected()).scope());
                if (selected != null) {
                    active = selected;
                }
            }
        } else {
            disconnectedRootProvider = null;
        }
        revision++;
    }

    boolean prepareConnection(String next) {
        if (!replacingRootProvider(next)) {
            return true;
        }
        String previous = disconnectedRootProvider;
        // A detached copy may have changed since the root disconnected.
        var detached = find(previous, UUID.fromString(root.scope));
        var old = detached == null ? root : detached;
        if (!archive.available() && (old.hasHistory() || old.hasPendingMessages() || !old.lastThread().isBlank())) {
            return false;
        }
        if (!archive.save(Map.of(previous, List.of(old)), previous, old, null, null, true)) {
            return false;
        }
        clearDisconnectedRoot();
        return true;
    }

    private boolean replacingRootProvider(String next) {
        return disconnectedRootProvider != null && !disconnectedRootProvider.equals(next);
    }

    private void clearDisconnectedRoot() {
        disconnectedRootProvider = null;
        root.clearConversation();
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
        long now = System.nanoTime();
        if (archive.available() && now - checkpointAt >= 0) {
            save(checkpointSessions(), active, null, false);
            checkpointAt = now + CHECKPOINT_NANOS;
        }
    }
}
