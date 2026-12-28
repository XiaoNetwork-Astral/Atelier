package me.bluefunny.atelier.client;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeoutException;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;

import me.bluefunny.atelier.AtelierPaths;
import me.bluefunny.atelier.bridge.LocalBridge;
import me.bluefunny.atelier.bridge.LocalBridge.Peer;
import me.bluefunny.atelier.client.axiom.AxiomRunner;
import me.bluefunny.atelier.client.axiom.EditorOverlays;
import me.bluefunny.atelier.client.camera.PictureTools;
import me.bluefunny.atelier.client.ui.AtelierScreen.Line;
import me.bluefunny.atelier.client.ui.ConnectionScreen;
import me.bluefunny.atelier.client.ui.Panel;
import me.bluefunny.atelier.client.ui.RegionCoordinates;
import me.bluefunny.atelier.client.ui.Workspace;
import me.bluefunny.atelier.geometry.ShapeMask;
import me.bluefunny.atelier.protocol.AccountQuota;
import me.bluefunny.atelier.protocol.AgentLoop;
import me.bluefunny.atelier.protocol.ApiProfile;
import me.bluefunny.atelier.protocol.ChatApi;
import me.bluefunny.atelier.protocol.CodexChat;
import me.bluefunny.atelier.protocol.CodexModels;
import me.bluefunny.atelier.protocol.CodexRecovery;
import me.bluefunny.atelier.protocol.CodexRequests;
import me.bluefunny.atelier.protocol.CodexSocket;
import me.bluefunny.atelier.protocol.CodexThreads;
import me.bluefunny.atelier.protocol.CodexTranscript;
import me.bluefunny.atelier.protocol.ConversationStore;
import me.bluefunny.atelier.protocol.ConversationStore.Chat;
import me.bluefunny.atelier.protocol.ConversationStore.Message;
import me.bluefunny.atelier.protocol.ExternalInput;
import me.bluefunny.atelier.protocol.HttpMcp;
import me.bluefunny.atelier.protocol.Mailbox;
import me.bluefunny.atelier.protocol.McpServer;
import me.bluefunny.atelier.protocol.ModelChoice;
import me.bluefunny.atelier.protocol.ModelConnection;
import me.bluefunny.atelier.protocol.NativeAgents;
import me.bluefunny.atelier.protocol.TaskPlan;
import me.bluefunny.atelier.protocol.ToolCatalog;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.server.ScratchSpace;
import me.bluefunny.atelier.subscription.PlanInference;
import me.bluefunny.atelier.subscription.SignIn;
import me.bluefunny.atelier.survey.SurveyMap;

/** One local player's conversation and the tools authorized for the current world. */
public final class AtelierSession {
    private static final int RECENT_THREADS = 4;

    private static long nextSession;
    final long identity = ++nextSession;
    String scope = UUID.randomUUID().toString();
    final AtelierSession root;
    private final Anchors anchors;
    private final PlacementPresets presets;

    public PlacementPresets presets() {
        return presets;
    }

    private final Workspace workspace;
    private final WorkResults results;
    private final Conversations conversations;
    private final EditorOverlays overlays = new EditorOverlays(
            this::playerImage);

    private boolean playerImage(String url) {
        for (int i = lines.size() - 1; i >= 0; i--) {
            var line = lines.get(i);
            if (line.player()) {
                return Arrays.asList(line.text().split("\\s+")).contains(url);
            }
        }

        return false;
    }

    public EditorOverlays editorOverlays() {
        return overlays;
    }

    private final Team team;
    final NativeAgents<Team.Agent> nativeAgents = new NativeAgents<>(Team.Agent::complete);
    private final Team.Agent assignment;
    private URI endpoint;
    private Path launcher;
    private final CodexRecovery recovery = new CodexRecovery();
    private String savedTier = "";

    public String connectionFailure() {
        return recovery.failure();
    }

    public boolean missingThread() {
        return "atelier.codex.failure.missing".equals(connectionFailure());
    }

    private void connectFailed(String key) {
        recovery.failed(key, System.nanoTime(), CodexSocket.LOCAL.equals(endpoint) && root.usageAllowed
                && world != null && workspace.selectedMode() == Mode.CODEX && !conversations.removed(this));
        setNotice(I18n.get(key));
    }

    private void rememberSettings() {
        if (codex != null) {
            savedModel = new Workspace.Defaults(codex.models().model(), codex.models().effort());
            savedTier = codex.models().tier();
            throughTurn = codex.throughTurn();
        }
    }

    private boolean dimensionChange;
    private String title;
    private Workspace.Defaults savedModel = new Workspace.Defaults("", "");

    Workspace.Defaults savedModel() {
        return savedModel;
    }

    private UUID bridgeId;
    private String throughTurn = "";

    // A tool-only MCP conversation may own server receipts without a single chat message.
    private boolean hadClaims;

    boolean hasHistory() {
        return hadClaims || constructionPaused || !tasks.steps().isEmpty() || !draft.isBlank() || title != null
                || lines.stream().anyMatch(AtelierSession::archivable);
    }

    private static boolean archivable(Line line) {
        if (line.event()) {
            return line.status().equals("answered") || line.status().equals("skipped")
                    || line.status().equals("decision") || line.status().equals("plan")
                    || line.status().equals("compacted");
        }

        return line.delivered() && !line.author().equals("Atelier");
    }

    private static Message archived(Line line) {
        return new Message(line.author(), line.text(), line.player(), line.event() ? line.status() : "", line.turn());
    }

    private Message snapshotMessage(Line line) {
        var point = points.get(line);
        if (point == null || !line.player() || !point.saved().getNow(false)) {
            return archived(line);
        }
        // The opaque marker grants no access. Only the server can resolve it in the original project.
        return new Message(line.author(), line.text(), true, "", "", point.marker());
    }

    private Line restoredLine(Message message) {
        var line = new Line(message.author(), message.text(), message.card(), message.player(), 0, 0,
                !message.card().isEmpty()).completed(message.turn());
        if (message.workPoint() != null) {
            points.put(line, Point.archived(message.workPoint()));
        }
        return line;
    }

    private void answered(String turn) {
        if (turn == null || turn.isBlank()) {
            return;
        }
        for (int i = lines.size() - 1; i >= 0; i--) {
            var line = lines.get(i);
            if (line.event() || !archivable(line)) {
                continue;
            }
            if (!line.player() && line.turn().isEmpty()) {
                lines.set(i, line.completed(turn));
                visible = null;
            }

            return;
        }
    }

    public Line branchPoint(Line selected) {
        if (assignment != null || connecting() || restoring) {
            return null;
        }
        if (selected == null) {
            for (var line : lines.reversed()) {
                if (!line.turn().isEmpty()) {
                    return line;
                }
            }

            return null;
        }
        boolean found = false;
        for (var line : lines) {
            if (line == selected) {
                found = true;
            } else if (found && line.player()) {
                return null;
            }

            if (found && !line.turn().isEmpty()) {
                return line;
            }
        }
        return null;
    }

    private Chat through(Line answer, AtelierSession next) {
        var kept = new ArrayList<Message>();
        for (var line : lines) {
            if (archivable(line) && !"decision".equals(line.status()) && !"plan".equals(line.status())) {
                kept.add(archived(line));
            }

            if (line == answer) {
                var source = snapshot();
                return new Chat(next.number, I18n.get("atelier.conversation.branch_title", title()), "",
                        source.model(), source.effort(), source.thread(), null, answer.turn(), kept,
                        UUID.fromString(next.scope), false, source.tier());
            }
        }

        throw new IllegalStateException("The selected answer is no longer available");
    }

    Chat snapshot() {
        var models = codexModels();
        var options = chatApi() == null ? null : chatApi().options();
        var plan = planProvider();
        var selection = savedModel;
        if (models != null) {
            selection = new Workspace.Defaults(models.model(), models.effort());
        } else if (options != null) {
            selection = new Workspace.Defaults(options.model(), options.effort());
        } else if (plan != null) {
            selection = new Workspace.Defaults(plan.model(), plan.effort());
        }

        var messages = lines.stream().filter(AtelierSession::archivable)
                .map(this::snapshotMessage).toList();
        return new Chat(number, title, draft, selection.model(), selection.effort(), lastThread, bridgeId,
                codex != null ? codex.throughTurn() : throughTurn, messages, UUID.fromString(scope),
                constructionPaused, models == null ? savedTier : models.tier(), tasks.steps(), hadClaims);
    }

    void restore(Chat chat, boolean online) {
        boolean newScope = !scope.equals(chat.scope().toString());
        if (newScope) {
            scope = chat.scope().toString();
            resumeMessages.clear();
            constructionPaused = chat.paused();
            if (constructionPaused) {
                externalInput.stop(System.currentTimeMillis());
            }

            hadClaims = chat.hadClaims();
        } else {
            constructionPaused |= chat.paused();
            hadClaims |= chat.hadClaims();
        }

        if (newScope || !online || tasks.steps().isEmpty()) {
            tasks.restore(chat.steps());
        }
        savedModel = new Workspace.Defaults(chat.model(), chat.effort());
        savedTier = chat.tier();
        title = chat.title();
        number = chat.number();
        draft = chat.draft();
        if (!online) {
            lastThread = chat.thread();
            bridgeId = chat.bridge();
            throughTurn = chat.throughTurn();
        }

        if (online && codex != null) {
            codex.models().prefer(chat.model(), chat.effort(), chat.tier());
            return;
        }
        points.clear();
        lines.clear();
        for (var message : chat.messages()) {
            lines.add(restoredLine(message));
        }

        visible = null;
        if (online && loop != null && !conversations.changingEndpoint(this)) {
            loop.restore(chat.messages(), chat.steps());
        }
    }

    CompletableFuture<Void> resume(AtelierSession next) throws IOException {
        return connectHistory(next, next.snapshot(), false);
    }

    CompletableFuture<Void> branch(AtelierSession source, Line answer, AtelierSession next) throws IOException {
        return connectHistory(next, source.through(answer, next), true);
    }

    private CompletableFuture<Void> connectHistory(AtelierSession next, Chat chat, boolean branch) throws IOException {
        if (codex != null) {
            if (branch && (chat.thread().isEmpty() || chat.throughTurn().isBlank())) {
                throw new IllegalStateException("Missing source turn");
            }

            return next.connectCodex(endpoint, branch ? "" : chat.thread(), launcher, branch ? chat : null)
                    .thenAccept(id -> {
                    });
        }
        if (api != null) {
            var provider = newConversationApi();
            if (provider instanceof ChatApi direct && root.appliedApi == null && !conversations.changingEndpoint(next)
                    && !chat.model().isBlank()
                    && direct.options().levels().contains(chat.effort())) {
                direct.configure(direct.options().withModel(chat.model(), chat.effort()));
            }

            if (provider instanceof PlanInference plan
                    && planModels().stream().anyMatch(m -> m.id().equals(chat.model())
                            && (chat.effort().isBlank() || m.efforts().contains(chat.effort())))) {
                plan.configure(chat.model(), chat.effort(), planImages(chat.model()));
            }

            next.connectApi(provider);
        } else {
            next.connectMcp(claudeChannel);
        }
        next.restore(chat, true);
        return CompletableFuture.completedFuture(null);
    }

    int number = 1;
    private BiConsumer<JsonObject, Design> renderer;

    public AtelierSession() {
        root = this;
        assignment = null;
        anchors = new Anchors();
        presets = new PlacementPresets(directory.resolve("placement-rules.json"));
        workspace = new Workspace(directory.resolve("workspace.properties"));
        conversations = new Conversations(this);
        results = new WorkResults(this);
        team = new Team(this);
        anchors.onRemove(id -> conversations.all().forEach(s -> s.results.removed(id)));
    }

    AtelierSession(AtelierSession parent, Team.Agent assignment) {
        root = parent.root;
        anchors = root.anchors;
        presets = root.presets;
        workspace = root.workspace;
        conversations = root.conversations;
        world = root.world;
        results = new WorkResults(this);
        team = new Team(this);
        this.assignment = assignment;
        design.renderer(root.renderer);
    }

    public Conversations conversations() {
        return conversations;
    }

    public AtelierSession conversation() {
        return assignment == null ? this : assignment.lead();
    }

    public AtelierSession rootSession() {
        return root;
    }

    public Team team() {
        return team;
    }

    public String title() {
        return title == null ? I18n.get("atelier.conversation", number) : title;
    }

    public void title(String value) {
        String name = value.strip();
        if (title == null && name.equals(title())) {
            return;
        }
        if (name.isEmpty() && title != null) {
            number = conversations.nextNumber();
        }

        title = name.isEmpty() ? null : name;
        if (world != null && assignment == null) {
            var update = new JsonObject();
            update.addProperty("op", "label");
            update.addProperty("conversation", scope);
            update.addProperty("conversationTitle", title());
            AtelierClient.scratch(update);
        }
    }

    boolean usesDefaultTitle() {
        return title == null;
    }

    public enum RunState {
        QUESTION("question", 0xffffda67),
        APPROVAL("approval", 0xffffbc66),
        REVIEW("review", 0xffff96d5),
        IDLE("idle",
                0xff91a9b6),
        WORKING("working",
                0xff66ccff),
        COMPLETE("complete",
                0xff57efa5),
        INTERRUPTED("interrupted", 0xffff6574),
        PAUSED("paused", 0xffffa097);

        private final String key;
        public final int color;

        RunState(String key, int color) {
            this.key = "atelier.run." + key;
            this.color = color;
        }

        public String label() {
            return I18n.get(key);
        }
    }

    private RunState outcome = RunState.IDLE;

    public boolean waitingForPlayer() {
        return team.question() != null || design.ready();
    }

    public RunState runState() {
        if (team.question() != null) {
            return team.question().approval() ? RunState.APPROVAL : RunState.QUESTION;
        }
        if (design.ready()) {
            return RunState.REVIEW;
        }

        if (team.working() || !outbox.isEmpty() || busy() || mailbox.executing() || results.active()
                || tasks.running()) {
            return RunState.WORKING;
        }
        return tasks.paused() ? RunState.PAUSED : outcome;
    }

    public void viewed() {
        if (runState() == RunState.COMPLETE) {
            outcome = RunState.IDLE;
        }
    }

    private void finishRun(boolean ok) {
        outcome = ok ? RunState.COMPLETE : RunState.INTERRUPTED;
    }

    void renderer(BiConsumer<JsonObject, Design> display) {
        renderer = display;
        design.renderer(display);
    }

    CompletableFuture<Void> fork(AtelierSession next) throws IOException {
        if (api != null) {
            next.connectApi(next.assignment == null ? newConversationApi() : api.fork());
            if (next.assignment == null && next.chatApi() != null) {
                var old = next.chatApi().options();
                var defaults = workspace.defaults(Mode.API, old.model(), old.effort());
                if (old.levels().contains(defaults.effort()) && root.appliedApi == null) {
                    next.chatApi().configure(old.withModel(defaults.model(), defaults.effort()));
                }
            } else if (next.assignment == null && next.planProvider() != null) {
                var plan = next.planProvider();
                var defaults = workspace.defaults(Mode.SUBSCRIPTION, plan.model(), plan.effort());
                if (planModels().stream().anyMatch(m -> m.id().equals(defaults.model())
                        && (defaults.effort().isEmpty() || m.efforts().contains(defaults.effort())))) {
                    plan.configure(defaults.model(), defaults.effort(), planImages(defaults.model()));
                }
            }
        } else if (codex != null) {
            return next.connectCodex(endpoint, "", launcher).thenAccept(id -> {
                if (codex == null || next.codex == null) {
                    throw new IllegalStateException("Conversation closed");
                }

                if (next.assignment != null) {
                    next.codex.models().inherit(codex.models());
                }
            });
        } else if (localMcp()) {
            next.connectMcp(claudeChannel);
        } else {
            throw new IllegalStateException("Connection unavailable");
        }

        return CompletableFuture.completedFuture(null);
    }

    boolean managedModel() {
        return api != null || codex != null;
    }

    void retire() {
        disconnect();
        world = null;
        link.disconnect();
        results.reset();
    }

    void event(String message, int region, int worker) {
        event(message, region, worker, "");
    }

    void event(String message, int region, int worker, String kind) {
        append(new Line("", message, kind, false, region, worker, true));
    }

    private void progress(String text, String kind, int region) {
        if (!lines.isEmpty()) {
            var previous = lines.getLast();
            if (previous.event() && previous.status().equals(kind) && previous.region() == region) {
                if (previous.text().equals(text)) {
                    return;
                }

                lines.set(lines.size() - 1, new Line("", text, kind, false, region, 0, true));
                visible = null;
                return;
            }
        }

        event(text, region, 0, kind);
    }

    void taskProgress(boolean created) {
        String text = tasks.steps().isEmpty()
                ? I18n.get("atelier.task.cleared")
                : created
                        ? I18n.get("atelier.task.created", tasks.steps().size())
                        : I18n.get("atelier.task.updated", tasks.completed(), tasks.steps().size());
        progress(text, "plan", 0);
    }

    void designProgress(int size) {
        if (size > 0 && assignment == null && managedModel()) {
            progress(I18n.get("atelier.progress.design", size), "draft", 0);
        }
    }

    // Keep arbitrary upstream messages, request parameters and credentials out of history.
    private void toolFailure(JsonObject item) {
        if (!"mcpToolCall".equals(Values.text(item, "type", ""))
                || !"atelier".equals(Values.text(item, "server", ""))) {
            return;
        }

        String state = Values.text(item, "status", "");
        if (!state.equals("failed") && !state.equals("declined")) {
            return;
        }
        String name = Values.text(item, "tool", "");
        if (!name.matches("atelier_[a-z_]{1,40}")) {
            return;
        }

        String reason = item.has("error") ? item.get("error").toString().toLowerCase(Locale.ROOT) : "";
        String kind = reason.contains("-32601")
                ? "-32601"
                : state.equals("declined") || reason.contains("approv") || reason.contains("denied")
                        ? "approval"
                        : (reason.contains("timeout") || reason.contains("timed out")) ? "timeout" : "transport";
        if (kind.equals("approval")) {
            reportFailure(name, kind);
        }
    }

    private void reportFailure(String name, String code) {
        event(I18n.get("atelier.tool.failed", name), 0, 0, "tool:" + code);
    }

    private final ServerLink link = new ServerLink(() -> scope);
    private final Design design = new Design(this);

    public Design design() {
        return design;
    }

    public WorkResults results() {
        return results;
    }

    private final PictureTools pictures = new PictureTools(link);
    private final TaskPlan tasks = new TaskPlan();

    public TaskPlan tasks() {
        return tasks;
    }

    private final Mailbox mailbox = new Mailbox();
    private long pendingRecheck;
    private final List<Line> lines = new ArrayList<>();
    private List<Line> visible;
    private final Map<Long, Line> outbox = new LinkedHashMap<>();
    // Only uncertain deliveries need a transcript index for a later confirmation.
    private final Map<Long, Integer> pendingLines = new HashMap<>();

    public List<Line> queued() {
        return List.copyOf(outbox.values());
    }

    // A published message can still be in the outbox while its receipt is in flight.
    private QueueEdit queueEdit;

    public QueueEdit editQueued() {
        if (!ready() || outbox.isEmpty() || queueEdit != null) {
            return null;
        }
        var ids = mailbox.hold(outbox.keySet());
        if (loop != null) {
            ids.addAll(loop.hold(outbox.keySet()));
        }

        if (ids.isEmpty()) {
            return null;
        }
        queueEdit = new QueueEdit(outbox.keySet().stream().filter(ids::contains).toList());
        return queueEdit;
    }

    public final class QueueEdit {
        private final List<Long> ids;
        private final Map<Long, String> changes = new HashMap<>();
        private int index;

        private QueueEdit(List<Long> ids) {
            this.ids = ids;
        }

        public boolean active() {
            return queueEdit == this && ready() && ids.stream().allMatch(outbox::containsKey);
        }

        public void move(int direction) {
            index = Math.floorMod(index + direction, ids.size());
        }

        public Line selected() {
            return outbox.get(ids.get(index));
        }

        public String text(Line line) {
            var point = points.get(line);
            return point == null ? line.text() : changes.getOrDefault(point.id(), line.text());
        }

        public void text(String value) {
            changes.put(ids.get(index), value);
        }

        public boolean valid() {
            return changes.values().stream().noneMatch(String::isBlank);
        }

        public void finish(boolean save) {
            if (queueEdit != this) {
                return;
            }
            queueEdit = null;
            if (!save || !valid() || !ready() || !ids.stream().allMatch(outbox::containsKey)) {
                changes.clear();
            }

            for (var entry : changes.entrySet()) {
                var line = outbox.get(entry.getKey());
                if (line.text().equals(entry.getValue())) {
                    continue;
                }

                var updated = new Line(line.author(), entry.getValue(), "", true);
                outbox.put(entry.getKey(), updated);
                points.put(updated, points.remove(line));
            }
            mailbox.release(changes);
            if (loop != null) {
                loop.release(changes);
            }

            link.wake();
            deliver();
            if (loop != null) {
                loop.resumeQueued();
            }
        }
    }

    private final Path directory = AtelierPaths.directory(FabricLoader.getInstance().getConfigDir());
    private ClientLevel world;
    private LocalBridge bridge;
    private McpServer.Peer activePeer;
    private final ExternalInput externalInput = new ExternalInput();
    private HttpMcp http;
    private McpServer.Peer httpPeer;
    private final Map<McpServer.Peer, AtelierSession> httpOwners = new IdentityHashMap<>();

    boolean availableHttpSlot() {
        return !connecting && api == null && codex == null && !claudeChannel && activePeer == null && httpPeer == null
                && !hasHistory() && !stoppable() && !results.claimed() && !design.hasDraft() && !constructionPaused;
    }

    void releaseHttpSlot() {
        var peer = httpPeer;
        if (peer == null) {
            return;
        }

        httpPeer = null;
        root.httpOwners.remove(peer);
        if (root.http != null) {
            root.http.revoke(peer);
        }

        if (activePeer == peer) {
            activePeer = null;
        }
    }

    private boolean claudeChannel;
    private volatile boolean codexCatalog;
    private CodexSocket socket;
    private CodexChat codex;
    private final AccountQuota quota = new AccountQuota();

    public List<AccountQuota.Window> allowance() {
        if (codex == null || !ready()) {
            return List.of();
        }
        return quota.current(codex.models().model(), System.currentTimeMillis() / 1000);
    }

    private boolean vision() {
        if (api != null) {
            return api.vision();
        }
        if (codex == null) {
            return true;
        }

        return workspace.vision(Mode.CODEX, codex.models().current());
    }

    private boolean connecting;
    private String lastThread = "";
    private String probe;
    private boolean revertingThread;
    private final Map<String, McpServer.Peer> probedPeers = new HashMap<>();
    private final Map<String, CodexView> codexViews = new LinkedHashMap<>(RECENT_THREADS, 0.75f, true);
    private ModelConnection api;
    private ApiProfile appliedApi;
    private ApiProfile pendingApi;

    public ApiProfile apiProfile() {
        return root.appliedApi != null ? root.appliedApi : root.chatApi() == null ? null : root.chatApi().profile();
    }

    private ModelConnection newConversationApi() {
        return chatApi() != null && root.appliedApi != null ? root.appliedApi.connect() : api.fork();
    }

    boolean apiInFlight() {
        return busy() || restoring || !outbox.isEmpty() || mailbox.executing() || team.working() || design.locked()
                || !constructionPaused
                        && (waitingForPlayer() || design.reviewing() || results.active() || tasks.running()
                                || pendingRecheck != 0);
    }

    public void applyApi(ApiProfile profile) {
        if (this != root || !usageAllowed || world == null || world != AtelierClient.workLevel()) {
            throw new IllegalStateException("No world");
        }
        if (chatApi() == null) {
            connectApi(profile.connect());
            appliedApi = profile;
            return;
        }

        conversations.syncInitial();
        conversations.switchApi(profile.providerKey());
        appliedApi = profile;
        for (var session : conversations.clients()) {
            if (session.assignment == null && session.chatApi() != null) {
                session.pendingApi = profile;
                session.updateApi(false);
            }
        }
    }

    // New chats use the latest settings immediately. A child always forks its lead's live provider.
    // Keep the previous transcript readable until the player starts work at a different endpoint.
    private boolean updateApi(boolean sending) {
        if (assignment != null || chatApi() == null || apiInFlight()) {
            return true;
        }
        boolean separate = conversations.changingEndpoint(this);
        if (separate && !sending) {
            return true;
        }

        var next = pendingApi;
        if (separate) {
            if (!conversations.archiveBeforeSwitch(this)) {
                return false;
            }

            loop.interrupt();
            clearConversation();
            selectDestination(UUID.randomUUID().toString(), null);
            next = root.appliedApi;
        }

        if (next != null) {
            var replacement = next.connect();
            var previous = api;
            api = replacement;
            pendingApi = null;
            if (separate) {
                startApiLoop(++generation);
            }

            previous.close();
        }
        return true;
    }

    private Subscription subscription;
    private List<ModelChoice> planModels = List.of();

    public List<ModelChoice> planModels() {
        return root.planModels;
    }

    public void planModels(List<ModelChoice> models) {
        root.planModels = List.copyOf(models);
        for (var client : root.conversations.clients()) {
            if (client.planProvider() != null) {
                client.planProvider().catalog(root.planModels);
            }
        }
    }

    private CompletableFuture<Boolean> pendingSignOut;
    private AgentLoop loop;
    private long apiTurnStartedNanos;
    private long generation;
    private long authorization;
    private String destination;
    private String displayDestination;
    private String pendingDestination;
    private boolean constructionPaused;
    private boolean externalConversation;
    private final Set<Long> continuations = new HashSet<>();
    private final Set<Long> resumeMessages = new HashSet<>();
    private long stopSequence;
    private int stopLine = -1;
    private boolean showStopInChat;
    private String stopNotice = "";
    private JsonObject lastStop;
    private String draft = "";
    private String notice = "";
    private String historyAction;

    public Workspace workspace() {
        return workspace;
    }

    public boolean connecting() {
        return connecting || recovery.pending();
    }

    public boolean ready() {
        return world != null && !connecting && (api != null || codex != null || (bridge != null || httpPeer != null) &&
                (activePeer != null && activePeer.isOpen() || claudeChannel && bridge.firstChannel() != null));
    }

    public boolean nextApiStartsFresh() {
        return chatApi() != null && conversations.changingEndpoint(this) && !apiInFlight();
    }

    public String connectionKey() {
        if (nextApiStartsFresh()) {
            return "atelier.api.configured";
        }
        if (ready() && chatApi() != null) {
            return switch (chatApi().status()) {
                case 0 -> "atelier.api.configured";
                case 200 -> "atelier.online";
                default -> "atelier.api.request_failed";
            };
        }

        if (ready()) {
            return "atelier.online";
        }
        if (connecting) {
            return "atelier.codex.connecting";
        }

        if (localMcp()) {
            return "atelier.wait_peer";
        }
        return recovery.failure() != null ? "atelier.connection.failed" : "atelier.offline";
    }

    public String badge() {
        if (!ready()) {
            return I18n.get(connectionKey());
        }
        String source = switch (activeMode()) {
            case CODEX -> "Codex";
            case SUBSCRIPTION -> "ChatGPT";
            case CLAUDE -> "Claude Code";
            case MCP -> activePeer == httpPeer && httpPeer != null ? "MCP / HTTP" : "MCP / stdio";
            case API -> "API";
        };

        return I18n.get(connectionKey()) + " / " + source;
    }

    public boolean stoppable() {
        return restoring || busy() || tasks.running() || results.verifying() || results.building()
                || results.claimed() && !design.hasDraft()
                || mailbox.executing()
                || team.working()
                || design.locked();
    }

    public ChatApi chatApi() {
        return api instanceof ChatApi direct ? direct : null;
    }

    public String modelLabel() {
        if (codex != null) {
            return codex.models().label(I18n.get("atelier.model.auto"));
        }
        if (api != null) {
            return api.provider();
        }

        return "";
    }

    public String speaker() {
        if (codex != null) {
            return codex.speaker().isBlank()
                    ? I18n.get("atelier.assistant")
                    : codex.speaker().toLowerCase(Locale.ROOT);
        }

        if (api instanceof ChatApi chat) {
            return chat.options().model().toLowerCase(Locale.ROOT);
        }
        if (api instanceof PlanInference plan) {
            return plan.model().toLowerCase(Locale.ROOT);
        }

        return claudeChannel ? "Claude Code" : I18n.get("atelier.assistant");
    }

    public String liveText() {
        var live = api == null ? null : api.live();
        return live == null ? "" : live.text();
    }

    public String activityLabel() {
        if (team.question() != null) {
            return runState().label();
        }
        if (design.ready()) {
            return RunState.REVIEW.label();
        }

        if (nextApiStartsFresh()) {
            return I18n.get("atelier.api.fresh");
        }
        if (stopNotice != null && lastStop != null && "unknown".equals(Values.text(lastStop, "state", ""))) {
            return stopNotice;
        }

        if (!notice.isEmpty()) {
            return notice;
        }
        if (constructionPaused) {
            return I18n.get("atelier.paused");
        }

        if (results.building()) {
            return I18n.get("atelier.region.building");
        }
        if (results.verifying()) {
            return I18n.get("atelier.run.verifying");
        }

        var live = api == null ? null : api.live();
        if (live != null && !live.text().isEmpty()) {
            return I18n.get("atelier.streaming");
        }
        if (live != null && live.thinking() > 0) {
            return I18n.get("atelier.thought_progress", live.thinking());
        }

        if (busy()) {
            return I18n.get(codex != null && codex.compacting() ? "atelier.compacting" : "atelier.thinking");
        }
        return "";
    }

    public Anchors anchors() {
        return anchors;
    }

    public ServerLink link() {
        return link;
    }

    public Path descriptor() {
        return directory.resolve(this == root ? "bridge.json" : "bridge-" + scope + ".json");
    }

    public Path hookDescriptor() {
        return http() == null ? descriptor() : root.descriptor();
    }

    boolean returnFromVisit(ClientLevel level) {
        if (world == null || world.dimension() != level.dimension() || !visiting) {
            return false;
        }
        visiting = false;
        AtelierClient.returned(world);
        for (var session : conversations.clients()) {
            if (session.world != null && session.world.dimension() == level.dimension()) {
                session.world = level;
                session.link.returned(level);
            }
        }

        syncAccess();
        return true;
    }

    private boolean usageAllowed;
    private long accessGeneration;
    private boolean waitingToAttach;

    long accessGeneration() {
        return root.accessGeneration;
    }

    void usage(boolean allowed, long serial) {
        boolean revoked = usageAllowed && !allowed;
        usageAllowed = allowed;
        accessGeneration = serial;
        if (!revoked) {
            return;
        }

        waitingToAttach = false;
        for (var session : conversations.clients()) {
            if (session.assignment != null) {
                continue;
            }

            session.constructionPaused = true;
            session.resumeMessages.clear();
            session.cancelRecheck();
            session.disconnect(false);
            session.link.disconnect();
            session.design.reset();
            session.results.reset();
            session.mailbox.clear();
            session.event(I18n.get("atelier.access.revoked"), 0, 0);
        }

        conversations.codex.close();
    }

    private boolean visiting;

    void visiting() {
        visiting = world != null;
        anchors.cancelDrag();
    }

    ClientLevel workLevel(ClientLevel current) {
        // A forced departure can cross another dimension before the server restores the visitor.
        return visiting && current != null ? world : current;
    }

    public void join(ClientLevel level) {
        visiting = false;
        if (world != level) {
            dimensionChange = world != null;
            reset();
            world = level;
            anchors.enter(level.dimension().identifier().toString(), this::syncAccess);
            masksPending = true;
            access = new CompletableFuture<>();
        }
    }

    private CompletableFuture<Void> access = CompletableFuture.completedFuture(null);
    private boolean masksPending;
    private int privacyVersion;
    private boolean hasSyncedAccess;
    private JsonArray lastPrivate = new JsonArray();

    private final Set<String> visitedDimensions = new HashSet<>();
    private final Set<String> syncedDimensions = new HashSet<>();

    void masks(JsonObject event) {
        if (world == null || !world.dimension().identifier().toString().equals(Values.required(event, "dimension"))) {
            return;
        }
        var masks = event.getAsJsonArray("hidden").asList().stream().map(e -> Values.box(e.getAsJsonObject())).toList();
        if (Values.flag(event, "redactAll", false)) {
            masks = List.of(BlockBox.of(new BlockPos(-30000000, -2048, -30000000),
                    new BlockPos(30000000, 2047, 30000000)));
        }

        if (anchors.external(masks)) {
            privacyVersion++;
            redactAll();
        }
    }

    private void redactAll() {
        for (var item : conversations.clients()) {
            item.pictures.clear();
            item.cancelRecheck();
            item.cancelContinuations();
            item.mailbox.redact(anchors::redact);
            if (item.loop != null) {
                item.loop.redact(anchors::redact);
            }
        }
    }

    CompletableFuture<Void> accessReady() {
        return root.access;
    }

    private void syncAccess() {
        if (masksPending) {
            hasSyncedAccess = true;
            return;
        }

        hasSyncedAccess = true;
        var rules = anchors.restrictions();
        var hidden = rules.getAsJsonArray("private");
        if (!lastPrivate.equals(hidden)) {
            privacyVersion++;
            lastPrivate = hidden;
            redactAll();
        }

        var dimensions = new HashSet<>(syncedDimensions);
        dimensions.add(Values.required(rules, "dimension"));
        anchors.managed().forEach(a -> dimensions.add(a.dimension()));
        syncedDimensions.clear();
        var pending = new ArrayList<CompletableFuture<Void>>();
        for (String dimension : dimensions) {
            var update = anchors.restrictions(dimension);
            if (update.getAsJsonArray("read_only").size() + update.getAsJsonArray("private").size() > 0) {
                syncedDimensions.add(dimension);
            }

            pending.add(link.call("selection_access", update).thenAccept(reply -> {
                if (!Values.flag(reply, "applied", false)) {
                    throw new IllegalStateException("Server did not acknowledge selection permissions");
                }
            }));
        }

        var request = CompletableFuture.allOf(pending.toArray(CompletableFuture[]::new));
        access = request;
        request.whenComplete((ignored, failure) -> {
            if (request == access && failure != null) {
                setNotice(I18n.get("atelier.access_failed"));
                var client = Minecraft.getInstance();
                if (client.player != null) {
                    client.gui.hud.setOverlayMessage(
                            Component.translatable("atelier.access_failed")
                                    .withColor(Panel.AQUA & 0xffffff),
                            false);
                }
            }
        });
    }

    public void leave() {
        visiting = false;
        usageAllowed = false;
        accessGeneration = 0;
        waitingToAttach = false;
        dimensionChange = false;
        anchors.leave();
        results.leave();
        hasSyncedAccess = false;
        visitedDimensions.clear();
        syncedDimensions.clear();
        lastPrivate = new JsonArray();
        reset();
    }

    private void reset() {
        if (masksPending) {
            access.completeExceptionally(new IllegalStateException("Changed worlds"));
        }
        masksPending = false;
        workspace.leave();
        results.reset();
        design.reset();
        world = null;
        disconnect();
        if (!dimensionChange) {
            conversations.leave();
        }

        link.disconnect();
        access = CompletableFuture.completedFuture(null);
        clearConversation();
    }

    private void resetScope() {
        stopSequence++;
        link.clearStopObservation();
        pictures.clear();
        team.reset();
        design.reset();
        design.automatic(false);
        tasks.restore(List.of());
        remindedStep = null;
        results.leave();
        continuations.clear();
        setNotice("");
        stopNotice = "";
        lastStop = null;
        scope = UUID.randomUUID().toString();
        hadClaims = false;
        externalConversation = false;
        constructionPaused = false;
        resumeMessages.clear();
        externalInput.clear();
    }

    void clearConversation() {
        resetScope();
        title = null;
        savedModel = new Workspace.Defaults("", "");
        savedTier = "";
        bridgeId = null;
        throughTurn = "";
        mailbox.clear();
        outbox.clear();
        outcome = RunState.IDLE;
        pendingLines.clear();
        lastThread = "";
        displayDestination = null;
        codexViews.clear();
        points.clear();
        lines.clear();
        visible = null;
        draft = "";
        stopLine = -1;
        showStopInChat = false;
    }

    public void connectMcp() throws IOException {
        connectMcp(false);
    }

    public void connectMcp(boolean channel) throws IOException {
        if (localMcp() && claudeChannel == channel) {
            return;
        }
        // A stopped external host cannot resume by changing transports, even after an explicit disconnect.
        boolean keepStop = externalConversation && constructionPaused;
        openBridge(channel, descriptor(), false);
        selectDestination(UUID.randomUUID().toString(), null);
        externalConversation = true;
        String freshScope = scope;
        if (this == root) {
            conversations.attached(activeMode().name(), "");
        }
        // A restored conversation owns its saved stop, even when it takes over the root.
        if (keepStop && freshScope.equals(scope)) {
            constructionPaused = true;
            externalInput.stop(System.currentTimeMillis());
        }
    }

    private void openBridge(boolean channel, Path file, boolean sync) throws IOException {
        if (!root.usageAllowed) {
            throw new IOException("Atelier access required");
        }
        if (world == null || world != AtelierClient.workLevel()) {
            throw new IOException("No world");
        }

        disconnect(!sync, sync && recovery.failure() != null);
        long session = ++generation;
        codexCatalog = sync;
        var client = Minecraft.getInstance();
        bridge = LocalBridge.open(file,
                (peer, line) -> line.startsWith("#prompt ")
                        ? CompletableFuture.supplyAsync(
                                () -> promptReceipt(session, line), client)
                        : new McpServer(() -> bridgeTools(channel),
                                (tool, args, caller) -> call(session, peer, tool, args, caller),
                                channel, "atelier_message").handle(line),
                channel,
                peer -> client.execute(() -> {
                    if (generation == session) {
                        deliver();
                    }
                }),
                peer -> client.execute(() -> peerDisconnected(session, peer)));
        claudeChannel = channel;
        setNotice("");
    }

    private String promptReceipt(long session, String line) {
        if (session != generation || !root.usageAllowed || !localMcp()
                || !line.matches("#prompt [a-zA-Z0-9_:-]{1,160} [0-9]{13}")) {
            return "-";
        }

        var parts = line.split(" ");
        var targets = conversations.clients().stream().filter(s -> s.localMcp() && s.externalInput.matches(parts[1]))
                .toList();
        if (targets.size() != 1) {
            return "-";
        }

        var target = targets.getFirst();
        if (!target.constructionPaused || (target != this && target.httpPeer == null)) {
            return "-";
        }
        return target.externalInput.issue(parts[1], Long.parseLong(parts[2]), System.currentTimeMillis());
    }

    public HttpMcp http() {
        return root.http;
    }

    public void startHttp() throws IOException {
        startHttp(HttpMcp.Settings.LOCAL);
    }

    public void startHttp(HttpMcp.Settings settings) throws IOException {
        if (this != root) {
            root.startHttp(settings);
            return;
        }
        if (activeMode() != Mode.MCP || http != null || !usageAllowed) {
            return;
        }

        long session = generation;
        var client = Minecraft.getInstance();
        http = new HttpMcp(settings, peer -> new McpServer(() -> bridgeTools(false),
                (tool, args, caller) -> CompletableFuture.completedFuture(peer).thenComposeAsync(current -> {
                    if (!peer.isOpen() || session != generation || !usageAllowed || http == null
                            || world != AtelierClient.workLevel()) {
                        return CompletableFuture.completedFuture(error("Connection closed."));
                    }

                    var target = httpOwners.computeIfAbsent(peer, key -> {
                        var next = conversations.httpSession();
                        next.httpPeer = peer;
                        next.activePeer = peer;
                        next.selectDestination(UUID.randomUUID().toString(), null);
                        return next;
                    });
                    return target.call(target.generation, peer, tool, args, caller);
                }, client), false, "atelier_message"), peer -> client.execute(() -> {
                    var target = httpOwners.remove(peer);
                    if (target != null && target.httpPeer == peer) {
                        target.peerDisconnected(target.generation, peer);
                        target.httpPeer = null;
                    }
                }));
    }

    public void stopHttp() {
        if (this != root) {
            root.stopHttp();
            return;
        }
        if (http == null) {
            return;
        }

        var previous = http;
        http = null;
        previous.close();
    }

    private JsonArray bridgeTools(boolean channel) {
        // The ordinary bridge can attach to Codex while its host keeps the initial tool schema.
        var tools = codexCatalog ? ToolCatalog.managedTools(!channel) : ToolCatalog.tools(!channel);
        if (assignment != null) {
            assignment.role().scope(tools);
        }
        for (var entry : tools) {
            var tool = entry.getAsJsonObject();
            if (Set.of("atelier_context", "atelier_survey", "atelier_section", "atelier_axiom", "atelier_axiom_query")
                    .contains(tool.get("name").getAsString())) {
                var tags = new JsonObject();
                tags.addProperty("readOnlyHint", true);
                tool.add("annotations", tags);
            }
        }

        return tools;
    }

    private void peerDisconnected(long session, McpServer.Peer peer) {
        if (generation != session || activePeer != peer) {
            return;
        }
        // thread/revert replaces the MCP process. Keep the listener and its descriptor
        // alive until the new peer has proved it belongs to the same Codex thread.
        if (revertingThread) {
            activePeer = null;
            return;
        }
        finishRun(false);
        results.lostConnection();
        if (codex != null) {
            disconnectedCodex();
            return;
        }

        activePeer = null;
        externalInput.clear();
        if (constructionPaused) {
            externalInput.stop(System.currentTimeMillis());
        }

        authorization++;
        mailbox.finishTools();
        discard(destination);
        destination = UUID.randomUUID().toString();
        if (!constructionPaused) {
            stop(true, design.interruptReview());
        }

        link.cancelWaits();
    }

    public String lastThread() {
        return lastThread;
    }

    public CodexModels codexModels() {
        return codex == null ? null : codex.models();
    }

    public void refreshModels() {
        if (codex != null && socket != null) {
            codex.refreshModels();
        }
    }

    public String connectedThread() {
        return codex == null ? null : codex.thread();
    }

    public boolean localMcp() {
        return (bridge != null || httpPeer != null) && !connecting && codex == null;
    }

    public boolean canAttach() {
        return localMcp() && !claudeChannel && http() == null;
    }

    public CompletableFuture<String> connectCodex(URI endpoint, String existing, Path jar) throws IOException {
        return connectCodex(endpoint, existing, jar, null);
    }

    private CompletableFuture<String> connectCodex(URI endpoint, String existing, Path jar, Chat branch)
            throws IOException {
        if (!root.usageAllowed) {
            throw new IOException("Atelier access required");
        }
        if (!CodexSocket.LOCAL.equals(endpoint) || !existing.equals(lastThread)) {
            recovery.reset();
        }

        this.endpoint = endpoint;
        this.launcher = jar;
        boolean shared = canAttach() && !existing.isBlank();

        // Resuming a thread must reuse the descriptor that its running MCP bridge already knows.
        var previousView = codexViews.get(codexDestination(endpoint, existing));
        var recorded = branch != null ? branch : conversations.thread(existing);
        UUID descriptorId = shared
                ? null
                : previousView != null
                        ? previousView.bridgeId
                        : recorded != null && recorded.bridge() != null ? recorded.bridge() : UUID.randomUUID();

        var file = descriptorId == null ? descriptor() : directory.resolve("codex-" + descriptorId + ".json");
        if (!shared) {
            openBridge(false, file, true);
        }

        // Keep the pending destination separate until the new thread verifies its own bridge.
        connecting = true;
        pendingDestination = UUID.randomUUID().toString();
        probe = UUID.randomUUID().toString();
        String expected = probe;

        var client = Minecraft.getInstance();
        var early = new ArrayList<JsonObject>();
        long session = generation;
        var launch = CodexThreads.launcher(jar, file, !file.equals(descriptor()));

        // A notification can arrive before the handshake returns the thread and its history.
        var connected = conversations.codex.attach(endpoint, event -> client.execute(() -> {
            if (generation != session) {
                return;
            }
            if (codex != null) {
                quota.event(Values.text(event, "method", ""), System.currentTimeMillis() / 1000);
                nativeEvent(event);
                codex.event(event);
                if ("item/completed".equals(Values.text(event, "method", ""))) {
                    var p = event.getAsJsonObject("params");
                    if (p != null && codex.thread().equals(Values.text(p, "threadId", "")) && p.has("item")) {
                        toolFailure(p.getAsJsonObject("item"));
                    }
                }
            } else if (connecting && event.has("method")) {
                String method = event.get("method").getAsString();
                if (event.has("id") || method.equals("serverRequest/resolved") || method.startsWith("turn/")
                        || method.equals("item/started") || method.equals("item/completed")) {
                    if (early.size() == 256) {
                        early.removeFirst();
                    }

                    early.add(event);
                }
            }
        }), () -> client.execute(() -> {
            if (generation == session && codex != null) {
                disconnectedCodex();
            }
        }));

        return connected.thenComposeAsync(connection -> {
            if (generation != session) {
                conversations.codex.detach(connection);
                return CompletableFuture.<JsonObject>failedFuture(new IllegalStateException("Connection replaced"));
            }

            socket = connection;
            return CodexThreads.stage(CodexThreads.initialize(connection), "handshake")
                    .thenCompose(ignored -> CodexThreads.stage(
                            CodexThreads.open(connection, branch != null ? branch.thread() : existing, launch,
                                    branch != null ? branch.throughTurn() : ""),
                            branch != null ? "fork" : existing.isBlank() ? "start" : "resume"))
                    .thenCompose(
                            thread -> CodexThreads.stage(CodexThreads.verify(connection, thread, expected), "mcp"));
        }, client).thenApplyAsync(thread -> {
            if (generation != session) {
                throw new IllegalStateException("Connection replaced");
            }

            String id = thread.get("id").getAsString();
            McpServer.Peer peer = probedPeers.get(thread.get("atelierBridgePeer").getAsString());
            if (peer == null || !peer.isOpen()) {
                throw new IllegalStateException("The verified Atelier connection closed");
            }

            String target = codexDestination(endpoint, id);
            var view = codexViews.computeIfAbsent(target, ignored -> new CodexView());
            view.bridgeId = descriptorId;
            if (this == root && (shared || !id.equals(lastThread))) {
                conversations.closeOthers();
            }

            // Capture the previous view before changing its authorization or selecting the new one.
            var retained = id.equals(lastThread) && assignment == null ? snapshot() : recorded;
            if (shared) {
                authorization++;
                mailbox.finishTools();
                link.cancelWaits();
                if (activePeer != null && activePeer != peer) {
                    stop();
                }
            }

            selectDestination(target, pendingDestination);
            while (codexViews.size() > RECENT_THREADS) {
                codexViews.remove(codexViews.keySet().iterator().next());
            }
            pendingDestination = null;
            lastThread = id;
            bridgeId = descriptorId;
            activePeer = peer;
            codexCatalog = true;

            codex = new CodexChat(client, mailbox, id, view.transcript,
                    entry -> {
                        String author = entry.user()
                                ? I18n.get("atelier.you")
                                : entry.model() == null ? null : entry.model().toLowerCase(Locale.ROOT);
                        append(new Line(author == null || author.isBlank() ? speaker() : author, entry.text(), "",
                                entry.user()));
                    },
                    this::codexReceipt, socket::request, () -> {
                        if (!connecting) {
                            constructionPaused = false;
                        }
                    });

            if (previousView == null && recorded != null
                    && view.transcript.rememberThrough(thread, recorded.throughTurn())) {
                for (var message : recorded.messages()) {
                    append(restoredLine(message));
                }
            }

            codex.prompts(new CodexRequests(
                    prompt -> (assignment == null ? team : assignment.ownerTeam()).codexPrompt(prompt, assignment),
                    socket::respond));
            codex.answered(this::answered);
            codex.onCompacted(() -> event(I18n.get("atelier.compacted"), 0, 0, "compacted"));
            codex.history(thread);
            if (this == root) {
                conversations.attached(Mode.CODEX.name(), id);
            }

            if (retained != null && assignment == null) {
                restore(retained, true);
            }

            if (branch != null || existing.isBlank()) {
                codex.nameNewThread(UUID.fromString(scope), branch != null);
            }
            if (branch == null && existing.isBlank() && assignment == null) {
                var models = codex.models();
                var defaults = workspace.defaults(Mode.CODEX, models.model(), models.effort());
                models.prefer(defaults.model(), defaults.effort(), workspace.codexTier());
            }

            recovery.reset();
            refreshModels();

            // Replay buffered events after history and before delivering any queued player messages.
            early.forEach(codex::event);
            early.clear();
            connecting = false;
            setNotice("");
            deliver();
            return id;
        }, client).whenCompleteAsync((id, failure) -> {
            if (generation == session) {
                probe = null;
                probedPeers.clear();
            }

            // An obsolete completion must never tear down a newer connection.
            if (failure != null && generation == session) {
                if (shared) {
                    discard(pendingDestination);
                    pendingDestination = null;
                    connecting = false;
                    if (socket != null) {
                        conversations.codex.detach(socket);
                        socket = null;
                    }
                } else {
                    disconnect(false, true);
                    connectFailed(CodexThreads.failureKey(failure));
                }
            }
        }, client);
    }

    private void codexReceipt(long message, CodexChat.Delivery delivery) {
        if (delivery != CodexChat.Delivery.UNKNOWN && resumeMessages.remove(message)
                && delivery == CodexChat.Delivery.ACCEPTED && !connecting) {
            constructionPaused = false;
        }

        if (delivery != CodexChat.Delivery.ACCEPTED) {
            finishRun(false);
        }
        mark(message, switch (delivery) {
            case ACCEPTED -> "";
            case REJECTED -> "atelier.codex.rejected";
            case UNKNOWN -> "atelier.codex.unknown";
        });
    }

    public void connectApi(ModelConnection provider) {
        if (!root.usageAllowed || world == null || world != AtelierClient.workLevel()) {
            provider.close();
            throw new IllegalStateException("No world");
        }

        disconnect();
        long session = ++generation;
        selectDestination(UUID.randomUUID().toString(), null);
        if (assignment != null) {
            provider.role(assignment.role());
        }

        api = provider;
        startApiLoop(session);
        if (this == root) {
            conversations.attached(provider instanceof ChatApi direct
                    ? direct.profile().providerKey()
                    : provider instanceof PlanInference
                            ? "SUBSCRIPTION"
                            : "API:" + ConversationStore.key(provider.getClass().getName()),
                    "");
        }

        deliver();
    }

    private void startApiLoop(long session) {
        loop = new AgentLoop(Minecraft.getInstance(), history -> api.complete(history),
                (name, args) -> call(session, null, name, args),
                body -> append(new Line(speaker(), body, "")),
                reason -> modelFailed(session, reason), messages -> {
                    if (generation == session && world != null && world == AtelierClient.workLevel()) {
                        acknowledgeInstructions(messages);
                        messages.forEach(message -> mark(message.id(), ""));
                        outcome = RunState.WORKING;
                        apiWorking = true;
                        apiTurnStartedNanos = System.nanoTime();
                        setNotice("");
                    }
                });

        loop.context(() -> api, () -> event(I18n.get("atelier.compacted"), 0, 0, "compacted"));
        loop.answered(() -> answered("local"));
    }

    private void modelFailed(long session, String reason) {
        if (generation != session || world == null || world != AtelierClient.workLevel()) {
            return;
        }
        finishRun(false);
        constructionPaused = true;
        results.lostConnection();
        stop(true, design.interruptReview());
        link.cancelWaits();
        String key = "atelier.model_unavailable";
        if (subscription != null && !subscription.signIn().hasPlanAccess()) {
            key = "atelier.subscription.error_authorization";
        } else if (api instanceof PlanInference) {
            key = switch (reason) {
                case "HTTP 401", "invalid_api_key", "subscription_sharing_invalid_user",
                        "chatpass_v2_scope_not_authorized", "chatpass_v2_invalid_authorization_context" ->
                    "atelier.subscription.error_authorization";
                case "HTTP 403", "subscription_sharing_user_not_eligible" -> "atelier.subscription.no_access";
                case "HTTP 429", "rate_limit_exceeded", "subscription_sharing_usage_limit_exceeded" ->
                    "atelier.subscription.usage_limited";
                case "model_not_found", "subscription_sharing_unsupported_capability",
                        "subscription_sharing_route_not_supported" ->
                    "atelier.subscription.model_unsupported";
                case "context_length_exceeded" -> "atelier.subscription.context_limit";
                default -> key;
            };
        }

        String detail = reason == null || reason.isBlank() ? I18n.get(key) : reason;
        if (!"atelier.model_unavailable".equals(key) && !detail.equals(I18n.get(key))) {
            detail = I18n.get(key) + "  " + detail;
        }
        setNotice(I18n.get("atelier.failed", detail));
    }

    public SignIn subscriptionLogin() {
        if (this != root) {
            return root.subscriptionLogin();
        }
        return subscription == null ? null : subscription.signIn();
    }

    public void rememberSubscription(SignIn signIn) {
        if (connected() || subscription != null || !signIn.hasPlanAccess()) {
            throw new IllegalStateException("A new authorized ChatGPT session is required");
        }
        subscription = new Subscription(signIn, signIn.activeAccount().label());
        pendingSignOut = null;
    }

    public boolean planImages(String model) {
        return workspace.vision(Mode.SUBSCRIPTION,
                planModels().stream().filter(m -> m.id().equals(model)).findFirst().orElse(null));
    }

    public PlanInference planProvider() {
        return api instanceof PlanInference plan ? plan : null;
    }

    public void connectSubscription(SignIn signIn, String model, boolean vision, String effort) {
        if (signIn == null || signIn != subscriptionLogin()) {
            throw new IllegalStateException("Sign in to ChatGPT first");
        }
        Supplier<CompletableFuture<String>> tokens;
        synchronized (signIn) {
            if (!signIn.hasPlanAccess()) {
                throw new IllegalStateException("ChatGPT plan authorization is unavailable");
            }

            tokens = signIn.tokenSupplier();
        }
        if (stoppable()) {
            throw new IllegalStateException("Model is busy");
        }
        if (planProvider() != null) {
            planProvider().configure(model, effort, vision);
            return;
        }

        var provider = new PlanInference(tokens, model, vision, effort);
        provider.catalog(planModels());
        // connectApi disconnects the previous model. Keep this login for the new model.
        var previous = subscription;
        subscription = null;
        try {
            connectApi(provider);
        } catch (RuntimeException failure) {
            provider.close();
            subscription = previous;
            throw failure;
        }

        subscription = previous;
        pendingSignOut = null;
    }

    public String subscriptionAccount() {
        return subscription == null ? null : subscription.label();
    }

    public CompletableFuture<Boolean> signOutSubscription() {
        var current = subscription;
        if (current == null) {
            return pendingSignOut == null ? CompletableFuture.completedFuture(true) : pendingSignOut.copy();
        }

        subscription = null;
        try {
            disconnect();
            pendingSignOut = current.signIn().signOut().whenComplete((confirmed, error) -> current.signIn().close());
        } catch (RuntimeException failure) {
            current.signIn().close();
            pendingSignOut = CompletableFuture.completedFuture(false);
        }

        return pendingSignOut.copy();
    }

    private CompletableFuture<Void> loadSelections() {
        var level = world;
        var request = new JsonObject();
        request.addProperty("restore", visitedDimensions.add(level.dimension().identifier().toString()));
        return link.call("selection_masks", request).thenCompose(answer -> {
            if (answer.has("error") || !AtelierClient.inWorkLevel(level)) {
                throw new IllegalStateException("Could not synchronize region permissions");
            }
            if (!answer.has("entries")) {
                return CompletableFuture.completedFuture(null);
            }

            try {
                anchors.restore(answer.getAsJsonObject("entries"), level);
            } catch (RuntimeException invalid) {
                results.notify("failed", I18n.get("atelier.stash.invalid"));
                return CompletableFuture.completedFuture(null);
            }

            syncAccess();
            var ack = new JsonObject();
            ack.add("version", answer.get("version"));
            results.notify("complete", I18n.get("atelier.stash.restored", answer.getAsJsonObject("entries").size()));
            return access.thenCompose(ignored -> link.call("selection_restored", ack)).thenApply(ignored -> null);
        });
    }

    private void autoAttach(Path jar, String thread) {
        if (!root.usageAllowed || world == null || connecting || connected()) {
            return;
        }
        try {
            connectCodex(CodexSocket.LOCAL, thread, jar);
        } catch (IOException failure) {
            connectFailed("atelier.codex.failure.launch");
        }
    }

    private void disconnectedCodex() {
        boolean recover = CodexSocket.LOCAL.equals(endpoint) && workspace.selectedMode() == Mode.CODEX
                && world != null && root.usageAllowed && !conversations.removed(this);
        results.lostConnection();
        disconnect(false, recover);
        connectFailed("atelier.codex.lost");
    }

    private boolean apiWorking;

    void tick() {
        link.tick();
        overlays.tick(anchors, conversations.active() == this);
        if (recovery.take(System.nanoTime()) && world != null && root.usageAllowed
                && workspace.selectedMode() == Mode.CODEX && !conversations.removed(this)) {
            autoAttach(launcher, lastThread);
        }

        var mc = Minecraft.getInstance();
        if (masksPending && world != null && world == AtelierClient.workLevel() && mc.getConnection() != null
                && mc.player != null) {
            masksPending = false;
            if (dimensionChange) {
                conversations.restoreDimension();
            } else {
                conversations.enter(directory, mc);
            }

            dimensionChange = false;
            waitingToAttach = workspace.selectedMode() == Mode.CODEX && conversations.available();
            var waiting = access;
            access = CompletableFuture.completedFuture(null);
            if (hasSyncedAccess) {
                syncAccess();
            }

            access = CompletableFuture.allOf(access, loadSelections());
            access.whenComplete((ignored, error) -> {
                if (error == null) {
                    waiting.complete(null);
                } else {
                    waiting.completeExceptionally(error);
                }
            });
        }

        if (waitingToAttach && usageAllowed) {
            waitingToAttach = false;
            var path = ConnectionScreen.installedJar();
            if (workspace.selectedMode() == Mode.CODEX) {
                if (path != null) {
                    autoAttach(path, conversations.lastThread());
                } else {
                    setNotice(I18n.get("atelier.no_jar"));
                }
            }
        }

        if (codex != null && assignment == null && conversations.active() == this && socket != null && ready()) {
            quota.tick(codex.models().model(), codex.thread(), System.currentTimeMillis() / 1000, mc, socket::request);
        }
        String completion = codex == null ? null : codex.pollCompletion(nativeAgents.busy());
        if (assignment != null) {
            if (assignment.waitingForPlayer() || !assignment.active()) {
                return;
            }
            if (completion != null || loop != null && !loop.busy() && assignment.started()) {
                assignment.complete(completion == null || "completed".equals(completion));
            }

            return;
        }
        nativeAgents.tick(System.nanoTime(), Team.Agent::active);
        team.tick();
        if (completion != null) {
            finishRun("completed".equals(completion));
            if ("failed".equals(completion) || "interrupted".equals(completion)) {
                if ("failed".equals(completion)) {
                    results.lostConnection();
                    event(I18n.get(codex.failureKey()), 0, 0);
                }

                constructionPaused = true;
                stop(true, design.interruptReview());
            } else if (queueEdit == null) {
                design.finishTurn();
            }
        }

        if (loop != null && apiWorking && !loop.busy() && outcome == RunState.WORKING && queueEdit == null) {
            finishRun(true);
            design.finishTurn();
        }
        apiWorking = loop != null && loop.busy();
        design.resumeIfIdle();
        results.tick(busy() || team.working() || mailbox.executing() || !outbox.isEmpty() || restoring);
        if (pendingApi != null) {
            updateApi(false);
        }
    }

    public boolean busy() {
        return loop != null && loop.busy() || codex != null && codex.busy();
    }

    public void disconnect() {
        disconnect(true);
    }

    private void disconnect(boolean all) {
        disconnect(all, false);
    }

    private void disconnect(boolean all, boolean recovering) {
        queueEdit = null;
        overlays.clear();
        rememberSettings();
        quota.clear();
        if (!recovering) {
            recovery.reset();
        }

        if (runState() == RunState.WORKING) {
            finishRun(false);
        }
        apiWorking = false;
        if (all && this == root) {
            waitingToAttach = false;
            conversations.closeOthers();
            if (!dimensionChange) {
                conversations.codex.close();
            }
        }

        nativeAgents.reset();
        if (!recovering) {
            team.reset();
        }
        generation++;
        externalInput.clear();
        if (constructionPaused) {
            externalInput.stop(System.currentTimeMillis());
        }

        authorization++;
        link.cancelWaits();
        boolean stop = !recovering && root.usageAllowed && connected() && world != null && assignment == null;
        connecting = false;
        revertingThread = false;
        probe = null;
        probedPeers.clear();
        discard(pendingDestination);
        pendingDestination = null;
        if (codex != null) {
            codex.interrupt();
            codex.close();
            codex = null;
        }

        discard(destination);
        destination = null;
        activePeer = null;
        codexCatalog = false;
        mailbox.release(Map.of());
        mailbox.finishTools();
        if (socket != null) {
            conversations.codex.detach(socket);
            socket = null;
        }

        appliedApi = pendingApi = null;
        if (api != null) {
            loop.interrupt();
            List.copyOf(outbox.keySet()).forEach(this::discard);
            api.close();
            api = null;
            loop = null;
        }

        if (subscription != null) {
            var previous = subscription;
            subscription = null;
            previous.signIn().close();
        }

        releaseHttpSlot();
        if (this == root) {
            stopHttp();
        }
        if (bridge != null) {
            bridge.close();
            bridge = null;
            claudeChannel = false;
        }

        setNotice("");
        if (stop) {
            stop(false, all ? null : design.interruptReview());
        }
    }

    public enum Mode {
        CODEX("atelier.codex.mode"),
        CLAUDE("atelier.claude_open"),
        MCP("atelier.mcp.other"),
        API(
                "atelier.api"),
        SUBSCRIPTION("atelier.subscription");

        public final String label;

        Mode(String label) {
            this.label = label;
        }
    }

    public Mode activeMode() {
        if (connecting || codex != null) {
            return Mode.CODEX;
        }
        if (api != null) {
            return api instanceof PlanInference ? Mode.SUBSCRIPTION : Mode.API;
        }

        if (bridge != null || httpPeer != null) {
            return claudeChannel ? Mode.CLAUDE : Mode.MCP;
        }
        return null;
    }

    public boolean connected() {
        return bridge != null || httpPeer != null || api != null;
    }

    public String status() {
        String mode = subscription != null && api != null
                ? I18n.get("atelier.subscription") + "  " + api.provider()
                : api != null
                        ? api.provider()
                        : connecting
                                ? I18n.get("atelier.codex.connecting")
                                : codex != null
                                        ? I18n.get("atelier.codex.online")
                                        : I18n.get(claudeChannel
                                                ? "atelier.claude"
                                                : connected() ? "atelier.mcp" : "atelier.offline");
        if (busy()) {
            mode += "  " + I18n.get("atelier.thinking");
            long seconds = loop == null ? 0 : (System.nanoTime() - apiTurnStartedNanos) / 1_000_000_000L;
            if (seconds >= 10) {
                mode += "  " + I18n.get("atelier.api.elapsed", seconds);
            }
        }

        boolean showStop = lastStop != null
                && (constructionPaused || !"confirmed".equals(Values.text(lastStop, "state", "")));
        if (!notice.isEmpty()) {
            mode = notice + "  " + mode;
        }

        return showStop ? stopNotice + "  " + mode : mode;
    }

    private void setNotice(String message) {
        historyAction = null;
        notice = message;
    }

    public List<Line> lines() {
        if (visible == null) {
            visible = List.copyOf(lines);
        }
        return visible;
    }

    void questionLine(Line previous, Line line) {
        if (previous == null) {
            append(line);
            return;
        }

        for (int i = lines.size() - 1; i >= 0; i--) {
            if (lines.get(i) == previous) {
                lines.set(i, line);
                visible = null;
                return;
            }
        }
    }

    private String remindedStep;

    void continueUnfinished() {
        if (constructionPaused || !tasks.running() || tasks.awaitingVerification() || waitingForPlayer()
                || !outbox.isEmpty() || busy() || team.working() || results.verifying() || !managedModel()) {
            return;
        }

        String step = tasks.active();
        if (!step.equals(remindedStep)) {
            remindedStep = step;
            if (continueQuestion("[Atelier] 清单中还有未完成的阶段，请继续当前任务。若任务已调整，更新清单。确实需要玩家决定时向玩家提问。"
                    + tasks.describe(false))) {
                return;
            }
        }

        tasks.pause("stalled");
        finishRun(false);
        results.incomplete();
        event(I18n.get("atelier.task.stalled"), 0, 0);
    }

    boolean continueQuestion(String task) {
        return continueQuestion(task, false);
    }

    private boolean continueQuestion(String task, boolean childRequest) {
        if (constructionPaused || !ready() || restoring || conversations.removed(this)) {
            return false;
        }
        var snapshot = anchors.snapshot(Minecraft.getInstance());
        design.describe(snapshot);
        var msg = childRequest
                ? mailbox.submitAgentRequest(task, snapshot, destination)
                : mailbox.submit(task, snapshot, destination);
        continuations.add(msg.id());
        outcome = RunState.WORKING;
        link.wake();
        deliver();
        return true;
    }

    void explainRepair(String reason) {
        append(new Line(speaker(), reason, ""));
    }

    private void append(Line line) {
        if (conversations.removed(this)) {
            return;
        }
        lines.add(line);
        visible = null;
    }

    private static String codexDestination(URI endpoint, String thread) {
        if (CodexSocket.LOCAL.equals(endpoint)) {
            return "stdio/" + thread;
        }
        return endpoint.getHost() + ":" + endpoint.getPort() + "/" + thread;
    }

    private void selectDestination(String target, String provisional) {
        for (var message : mailbox.select(target, provisional)) {
            discard(message.id());
        }
        destination = target;
        if (target.equals(displayDestination)) {
            return;
        }

        var previous = codexViews.get(displayDestination);
        if (previous != null) {
            previous.lines = List.copyOf(lines);
            previous.workPoints.clear();
            points.forEach((line, point) -> {
                if (point.saved().getNow(false)) {
                    previous.workPoints.put(line, point.marker());
                }
            });
            previous.receipts = Map.copyOf(pendingLines);
        }
        // Changing the root conversation must preserve other threads' transcripts and delivery receipts.
        // A new HTTP peer binds to an already selected, vacant MCP conversation.
        if (this == root && httpPeer == null) {
            resetScope();
        }
        points.clear();
        lines.clear();
        stopLine = -1;
        showStopInChat = false;
        visible = null;
        pendingLines.clear();
        var next = codexViews.get(target);
        if (next != null) {
            lines.addAll(next.lines);
            next.workPoints.forEach((line, marker) -> points.put(line, Point.archived(marker)));
            pendingLines.putAll(next.receipts);
        }

        outcome = RunState.IDLE;
        displayDestination = target;
        lastThread = "";
        bridgeId = null;
        throughTurn = "";
        savedModel = new Workspace.Defaults("", "");
        savedTier = "";
        title = null;
        draft = "";
    }

    private void discard(String target) {
        if (target != null) {
            mailbox.discard(target).forEach(message -> discard(message.id()));
        }
    }

    private void discard(long id) {
        resumeMessages.remove(id);
        mark(id, "atelier.undelivered");
    }

    public String draft() {
        return draft;
    }

    public void draft(String text) {
        draft = text;
    }

    private record Point(long id, UUID marker, List<TaskPlan.Step> steps,
            CompletableFuture<Boolean> marked, CompletableFuture<Boolean> saved) {
        static Point archived(UUID marker) {
            // Mailbox identifiers are positive and local to a live provider session.
            return new Point(0, marker, List.of(), CompletableFuture.completedFuture(true),
                    CompletableFuture.completedFuture(true));
        }
    }

    private final Map<Line, Point> points = new IdentityHashMap<>();
    private boolean restoring;

    public boolean workOnly(Line line) {
        var p = points.get(line);
        return p != null && p.id() == 0;
    }

    public boolean canRewind(Line line) {
        var p = points.get(line);
        return p != null && !restoring && !busy() && !design.locked() && !results.building() && !results.verifying()
                && !team.working()
                && outbox.isEmpty() && !mailbox.executing()
                && (workOnly(line)
                        ? AtelierClient.persistentUndo()
                        : codex != null ? codex.canRewind(p.id()) : loop == null || loop.canRewind(p.id()));
    }

    public CompletableFuture<Boolean> checkWorkRewind(Line line) {
        var p = points.get(line);
        if (p == null) {
            return CompletableFuture.completedFuture(false);
        }

        return p.marked().thenCompose(marked -> {
            if (!marked || points.get(line) != p || !canRewind(line)) {
                return CompletableFuture.completedFuture(false);
            }
            return link.call("rewind_check", rewindArgs(p)).handle((answer, failure) -> failure == null
                    && points.get(line) == p && Values.flag(answer, "available", false));
        });
    }

    private JsonObject rewindArgs(Point p) {
        var args = new JsonObject();
        args.addProperty("marker", p.marker().toString());
        args.addProperty("conversation", scope);
        return args;
    }

    private CompletableFuture<JsonObject> waitForRestore(JsonObject report) {
        if (report.has("error")) {
            return CompletableFuture
                    .failedFuture(new IllegalStateException(Values.text(report, "error", "Rewind unavailable")));
        }

        return switch (Values.text(report, "phase", "complete")) {
            case "complete", "stopped", "conflict" -> CompletableFuture.completedFuture(report);
            case "queued", "running", "stopping" ->
                link.waitForAction(Values.required(report, "action")).thenCompose(this::waitForRestore);
            default -> CompletableFuture
                    .failedFuture(new IllegalStateException("Rewind stopped. Check the worksite before retrying."));
        };
    }

    private CompletableFuture<JsonObject> checkRestore(JsonObject args, JsonObject result) {
        String status = Values.text(result, "phase", "complete");
        if (status.equals("complete")) {
            return CompletableFuture.completedFuture(result);
        }

        int count = Values.integer(result, "skipped", 0, 0, Integer.MAX_VALUE);
        if (Values.integer(result, "changed", 0, 0, Integer.MAX_VALUE) == 0) {
            return CompletableFuture.completedFuture(restoreConflict(count));
        }
        if (!"Rewind interrupted by a change".equals(Values.text(result, "reason", ""))
                || !scope.equals(Values.required(args, "conversation"))) {
            return CompletableFuture.failedFuture(new IllegalStateException(I18n.get("atelier.rewind.partial")));
        }

        var reverse = args.deepCopy();
        reverse.remove("version");
        reverse.addProperty("request", UUID.randomUUID().toString());
        reverse.add("compensate", result.get("action"));
        return link.call("rewind_apply", reverse).thenCompose(this::waitForRestore).handle((receipt, failure) -> {
            if (failure != null || receipt.has("conflict") || !"complete".equals(Values.text(receipt, "phase", ""))) {
                throw new IllegalStateException(I18n.get("atelier.rewind.partial"));
            }

            return restoreConflict(count);
        });
    }

    private static JsonObject restoreConflict(int count) {
        var result = new JsonObject();
        result.addProperty("conflict", Math.max(count, 1));
        return result;
    }

    private CompletableFuture<Void> revertThread(long point) {
        var client = Minecraft.getInstance();
        long session = generation;
        var connection = socket;
        var chat = codex;
        String expected = UUID.randomUUID().toString();
        probe = expected;
        revertingThread = true;
        var thread = new JsonObject();
        thread.addProperty("id", chat.thread());
        return chat.rewind(point).thenComposeAsync(ignored -> {
            if (generation != session) {
                return CompletableFuture.failedFuture(new IllegalStateException("Connection changed"));
            }

            return CodexThreads.verify(connection, thread, expected);
        }, client).thenAcceptAsync(verified -> {
            if (generation != session) {
                throw new IllegalStateException("Connection changed");
            }

            var peer = probedPeers.get(verified.get("atelierBridgePeer").getAsString());
            if (peer == null || !peer.isOpen()) {
                throw new IllegalStateException("The verified Atelier connection closed");
            }
            activePeer = peer;
        }, client).whenCompleteAsync((ignored, failure) -> {
            if (generation != session) {
                return;
            }

            revertingThread = false;
            probe = null;
            probedPeers.clear();
            if (failure != null && (activePeer == null || !activePeer.isOpen())) {
                results.lostConnection();
                disconnect();
            }
        }, client);
    }

    public CompletableFuture<Integer> rewind(Line line, boolean conversation, boolean work) {
        if (!canRewind(line) || !conversation && !work || conversation && workOnly(line)) {
            return CompletableFuture.failedFuture(new IllegalStateException("Wait until idle"));
        }
        var p = points.get(line);
        if (work && !p.marked().getNow(false)) {
            return CompletableFuture.failedFuture(new IllegalStateException("Construction rewind unavailable"));
        }

        int index = 0;
        while (index < lines.size() && lines.get(index) != line) {
            index++;
        }
        if (index == lines.size()) {
            return CompletableFuture.failedFuture(new IllegalStateException("Message not found"));
        }

        int position = index;
        long current = generation;
        var args = rewindArgs(p);
        team.guard(null, args);
        if (work) {
            args.addProperty("request", UUID.randomUUID().toString());
            design.beginRestore(args);
        }

        restoring = true;
        return (work
                ? link.call("rewind_apply", args).thenCompose(this::waitForRestore)
                        .thenCompose(report -> checkRestore(args, report))
                : CompletableFuture.completedFuture(new JsonObject()))
                .thenCompose(report -> {
                    if (report.has("conflict")) {
                        return CompletableFuture.completedFuture(report.get("conflict").getAsInt());
                    }

                    if (current != generation) {
                        throw new IllegalStateException("Connection changed");
                    }
                    if (Values.flag(report, "restoredDraft", false)) {
                        design.restored();
                    } else if (work && design.hasDraft()) {
                        design.discard();
                    }

                    if (!conversation) {
                        draft(line.text());
                        return CompletableFuture.completedFuture(0);
                    }
                    return (codex == null ? CompletableFuture.<Void>completedFuture(null) : revertThread(p.id()))
                            .handle((done, failure) -> {
                                if (failure != null) {
                                    if (work && current == generation) {
                                        setNotice(I18n.get("atelier.rewind.thread"));
                                        return -1;
                                    }

                                    throw new CompletionException(failure);
                                }
                                if (current != generation) {
                                    throw new IllegalStateException("Connection changed");
                                }
                                if (loop != null) {
                                    loop.rewind(p.id());
                                }

                                setNotice(loop == null && codex == null ? I18n.get("atelier.rewind.local") : "");
                                lines.subList(position, lines.size()).clear();
                                tasks.restore(p.steps());
                                points.values().removeIf(point -> point.id() >= p.id());
                                stopLine = -1;
                                pendingLines.entrySet().removeIf(e -> e.getValue() >= position);
                                visible = null;
                                outcome = RunState.IDLE;
                                draft(line.text());
                                return 0;
                            });
                }).whenComplete((result, error) -> {
                    design.endRestore();
                    restoring = false;
                    if (error != null) {
                        setNotice(I18n.get("atelier.failed", describe(error)));
                    }
                });
    }

    private void cancelContinuations() {
        for (long id : continuations) {
            mailbox.withdraw(id);
            if (loop != null) {
                loop.withdraw(id);
            }
        }

        continuations.clear();
    }

    void cancelRecheck() {
        if (pendingRecheck == 0) {
            return;
        }
        boolean waiting = mailbox.withdraw(pendingRecheck) || loop != null && loop.withdraw(pendingRecheck);
        resumeMessages.remove(pendingRecheck);
        pendingRecheck = 0;
        if (waiting && outcome == RunState.WORKING && outbox.isEmpty() && !busy()) {
            outcome = RunState.IDLE;
        }
    }

    boolean recheck(JsonObject issue) {
        if (restoring || constructionPaused || conversations.removed(this) || !ready() || !root.access.isDone()
                || root.access.isCompletedExceptionally()) {
            return false;
        }
        if (issue.has("from") && anchors.hidden(Values.box(issue))) {
            return false;
        }

        for (var point : issue.getAsJsonArray("changes")) {
            if (anchors.hidden(BlockBox.of(Values.point(point, "changes")))) {
                return false;
            }
        }

        var snapshot = anchors.snapshot(Minecraft.getInstance());
        design.describe(snapshot);
        snapshot.add("siteChange", issue);
        pendingRecheck = mailbox.submit(
                "[Atelier 自动复核] 原方案尚未开工。请用 atelier_section 传顶层 source=world 重读 siteChange 中的变化位置，按原委托重新提交涉及的部分和完整投影。不要向玩家索要额外授权。",
                snapshot, destination).id();
        outcome = RunState.WORKING;
        link.wake();
        deliver();
        return true;
    }

    public boolean send(String text) {
        if (restoring || conversations.removed(this) || text.isBlank() || !ready() || !root.access.isDone()
                || root.access.isCompletedExceptionally()) {
            return false;
        }
        if (!updateApi(true)) {
            return false;
        }

        design.playerInput();
        remindedStep = null;
        if (design.reviewing() || design.failed()) {
            design.revise();
        }

        var snapshot = anchors.snapshot(Minecraft.getInstance());
        if (assignment == null && title == null) {
            snapshot.addProperty("nameConversation", "请根据首条委托调用 atelier_team op=title name=简短会话名，无需征求确认。");
        }
        if (assignment == null) {
            design.describe(snapshot);
        } else {
            assignment.describe(snapshot);
        }

        var message = mailbox.submit(text, snapshot, destination);
        if (constructionPaused) {
            resumeMessages.add(message.id());
        }
        var playerLine = new Line(I18n.get("atelier.you"), text, "", true);
        outcome = RunState.WORKING;
        outbox.put(message.id(), playerLine);
        var marker = new Point(message.id(), UUID.randomUUID(), tasks.steps(), new CompletableFuture<>(),
                new CompletableFuture<>());
        points.put(playerLine, marker);
        link.call("rewind_mark", rewindArgs(marker)).whenComplete((answer, failure) -> {
            boolean valid = failure == null && Values.flag(answer, "available", false);
            marker.saved().complete(valid && Values.flag(answer, "persistent", false));
            marker.marked().complete(valid);
        });
        link.wake();
        deliver();
        return true;
    }

    boolean constructionPaused() {
        return constructionPaused;
    }

    public void interrupt() {
        finishRun(false);
        constructionPaused = true;
        cancelRecheck();
        resumeMessages.clear();
        var interrupted = loop;
        if (interrupted != null) {
            interrupted.interrupt();
        }

        externalInput.stop(System.currentTimeMillis());
        stop(true, design.interruptReview(), "player");
        if (codex != null) {
            codex.interrupt();
        }

        mailbox.expedite();
        link.wake();
        deliver();
        if (interrupted != null && interrupted == loop) {
            interrupted.resumeQueued();
        }
    }

    private void deliver() {
        if (connecting) {
            return;
        }
        if (codex != null) {
            codex.deliver();
            return;
        }
        if (claudeChannel) {
            if (activePeer == null) {
                activePeer = bridge.firstChannel();
            }

            if (activePeer instanceof Peer channel) {
                long current = generation;
                mailbox.takeReadyIf(message -> bridge.offerNotification(channel, McpServer.channelEvent(message),
                        delivered -> Minecraft.getInstance().execute(() -> {
                            if (current != generation) {
                                return;
                            }
                            if (delivered && activePeer == channel) {
                                acknowledgeInstructions(List.of(message));
                                mark(message.id(), "atelier.channel_queued");
                            } else {
                                discard(message.id());
                            }
                        })));
            }

            return;
        }
        if (loop == null) {
            return;
        }

        var messages = mailbox.takeReady();
        if (!messages.isEmpty()) {
            loop.submit(messages);
        }
    }

    private void stop() {
        stop(false);
    }

    private void stop(boolean showInChat) {
        stop(showInChat, null);
    }

    private void stop(boolean showInChat, String retained) {
        stop(showInChat, retained, "connection");
    }

    private void stop(boolean showInChat, String retained, String source) {
        if (assignment != null) {
            assignment.complete(false);
            return;
        }

        authorization++;
        nativeAgents.reset();
        cancelContinuations();
        team.cancel();
        tasks.pause(source);
        if (retained == null) {
            design.reset();
            results.stop();
        }

        var currentWorld = world;
        if (currentWorld == null || currentWorld != AtelierClient.workLevel()) {
            return;
        }
        var args = new JsonObject();
        args.addProperty("op", "stop");
        args.addProperty("stopSource", source);
        args.addProperty("conversation", scope);
        if (retained != null) {
            args.addProperty("keepDesign", retained);
        }

        long sequence = ++stopSequence;
        if (showInChat) {
            showStopInChat = true;
            stopLine = -1;
        }

        if (showInChat || lastStop == null || !lastStop.has("actions")) {
            stopNotice = I18n.get("atelier.stopping");
            lastStop = new JsonObject();
            lastStop.addProperty("state", "requested");
        }

        link.call("atelier_action", args).whenComplete((reply, failure) -> {
            if (!AtelierClient.inWorkLevel(currentWorld) || stopSequence != sequence) {
                return;
            }
            if (failure != null || !reply.has("actions")) {
                stopNotice = I18n.get("atelier.unknown");
                lastStop.addProperty("state", "unknown");
                var check = new JsonObject();
                check.addProperty("op", "list");
                lastStop.add("check", check);
                return;
            }
            if (retained != null) {
                design.resumeReview(retained);
            }

            int cancelledPlans = reply.has("cancelledPlans") ? reply.get("cancelledPlans").getAsInt() : 0;
            var actions = reply.getAsJsonArray("actions");
            link.observeStop(actions, reports -> {
                if (AtelierClient.inWorkLevel(currentWorld) && stopSequence == sequence
                        && (showInChat || !reports.isEmpty() || cancelledPlans > 0 || !lastStop.has("actions"))) {
                    showStop(reports, cancelledPlans);
                }
            });
        });
    }

    private void showStop(List<JsonObject> actions, int cancelledPlans) {
        int changed = 0;
        int outstanding = 0;
        boolean settling = false;
        var positions = Component.empty();
        var receipts = new JsonArray();
        for (var action : actions) {
            changed += action.get("changed").getAsInt();
            outstanding += action.get("unconfirmed").getAsInt();
            settling |= "stopping".equals(Values.text(action, "phase", ""));
            var receipt = new JsonObject();

            for (String field : List.of("action", "phase", "changed", "unconfirmed", "lastChanged", "bounds")) {
                if (action.has(field)) {
                    receipt.add(field, action.get(field).deepCopy());
                }
            }

            receipts.add(receipt);
            if (action.has("lastChanged")) {
                String label = Values.text(action, "label", action.get("action").getAsString());
                if (!positions.getSiblings().isEmpty()) {
                    positions.append("  ");
                }

                positions.append(label + " ").append(
                        RegionCoordinates.point(Values.point(action, "lastChanged")));
            }
        }
        lastStop = new JsonObject();
        lastStop.addProperty("state", settling || outstanding > 0 ? "unconfirmed" : "confirmed");
        lastStop.addProperty("cancelledPlans", cancelledPlans);
        lastStop.add("actions", receipts);
        stopNotice = I18n.get("atelier.stopped", changed, outstanding);
        if (showStopInChat && !actions.isEmpty()) {
            var report = new Line("Atelier",
                    positions.getSiblings().isEmpty()
                            ? Component.literal(stopNotice)
                            : Component.translatable("atelier.stopped_at", changed,
                                    outstanding, positions));
            if (stopLine == -1) {
                stopLine = lines.size();
                append(report);
            } else {
                lines.set(stopLine, report);
                visible = null;
            }
        }
    }

    public void history(boolean redo) {
        var currentWorld = world;
        if (currentWorld == null || currentWorld != AtelierClient.workLevel()) {
            return;
        }

        var args = new JsonObject();
        args.addProperty("op", redo ? "redo" : "undo");
        args.addProperty("conversation", scope);
        args.addProperty("agent", "Player@" + scope);
        team.guard(null, args);
        String action = UUID.randomUUID().toString();
        args.addProperty("request", action);
        setNotice(I18n.get("atelier.history_pending"));
        historyAction = action;
        link.call("atelier_action", args).whenComplete((reply, failure) -> {
            if (!AtelierClient.inWorkLevel(currentWorld) || !action.equals(historyAction)) {
                return;
            }
            if (failure != null || !reply.has("action")) {
                String reason = failure != null ? describe(failure) : Values.text(reply, "error", "");
                setNotice(I18n.get("atelier.failed", reason));
                return;
            }

            historyProgress(reply);
        });
    }

    void historyProgress(JsonObject report) {
        if (historyAction == null || world != AtelierClient.workLevel()
                || !historyAction.equals(Values.text(report, "action", ""))) {
            return;
        }

        String phase = Values.text(report, "phase", "");
        if (("complete".equals(phase) || "conflict".equals(phase) || "stopped".equals(phase))
                && report.get("unconfirmed").getAsInt() == 0) {
            setNotice(I18n.get("atelier.history_done", report.get("changed").getAsInt(),
                    report.get("skipped").getAsInt(), I18n.get("atelier.preview." + phase)));
        }
    }

    private void nativeEvent(JsonObject event) {
        if (!event.has("params") || !event.get("params").isJsonObject()) {
            return;
        }
        var p = event.getAsJsonObject("params");
        switch (Values.text(event, "method", "")) {
            case "thread/closed", "thread/archived" -> nativeAgents.end(Values.text(p, "threadId", ""), false);
            case "turn/completed" -> nativeAgents.end(Values.text(p, "threadId", ""),
                    p.has("turn") && "completed".equals(Values.text(p.getAsJsonObject("turn"), "status", "")));
            default -> {
            }
        }
    }

    private CompletableFuture<List<String>> verifyNative(McpServer.Peer peer, String thread) {
        var main = Minecraft.getInstance();
        var connection = socket;
        var lead = codex.thread();
        String expected = nativeAgents.challenge(peer, thread);
        return NativeAgents.parents(thread, lead, workspace().limit(true), id -> {
            var params = new JsonObject();
            params.addProperty("threadId", id);
            params.addProperty("includeTurns", false);
            return connection.request("thread/read", params).thenApply(answer -> answer.getAsJsonObject("thread"));
        }).thenComposeAsync(parents -> {
            if (connection != socket || codex == null || !lead.equals(codex.thread())
                    || !expected.equals(nativeAgents.challenge(peer, thread))) {
                throw new IllegalStateException("Native agent connection changed");
            }

            var caller = new JsonObject();
            caller.addProperty("id", thread);
            return CodexThreads.verify(connection, caller, expected).thenApply(verified -> parents);
        }, main).handleAsync((parents, error) -> error == null && socket == connection && codex != null
                && lead.equals(codex.thread()) && expected.equals(nativeAgents.challenge(peer, thread))
                        ? parents
                        : null,
                main);
    }

    private boolean inToolWorld() {
        return world != null && world == AtelierClient.workLevel();
    }

    private CompletableFuture<JsonObject> call(long session, McpServer.Peer peer, String tool, JsonObject args) {
        return call(session, peer, tool, args, new McpServer.Caller("", "", ""));
    }

    private CompletableFuture<JsonObject> call(long session, McpServer.Peer peer, String tool, JsonObject args,
            McpServer.Caller caller) {
        var client = Minecraft.getInstance();
        var result = new CompletableFuture<JsonObject>();
        client.execute(() -> {
            if (!root.usageAllowed || conversations.removed(this) || generation != session || world == null
                    || !inToolWorld()) {
                result.complete(error("This connection is no longer authorized for the current world"));
                return;
            }
            if (connecting || revertingThread) {
                if (peer != null && peer.isOpen() && "atelier_context".equals(tool)
                        && "connection".equals(Values.text(args, "help", ""))) {
                    String key = UUID.randomUUID().toString();
                    probedPeers.put(key, peer);
                    var info = new JsonObject();
                    info.addProperty("connection", probe);
                    info.addProperty("peer", key);
                    result.complete(content(info));
                } else {
                    result.complete(
                            error("Atelier is verifying the Codex thread. Retry after the connection is ready."));
                }

                return;
            }
            if (tool.equals("atelier_agent_reply") && (peer == null || codex == null || assignment != null
                    || !codex.thread().equals(caller.thread()))) {
                result.complete(error("Only the verified Codex lead can answer a child request."));
                return;
            }
            if (codex != null && peer != null && !codex.thread().equals(caller.thread())) {
                var thread = caller.thread();
                if ("atelier_context".equals(tool) && "connection".equals(Values.text(args, "help", ""))) {
                    var proof = nativeAgents.challenge(peer, thread);
                    if (proof != null) {
                        var info = new JsonObject();
                        info.addProperty("connection", proof);
                        info.addProperty("peer", "child");
                        result.complete(content(info));
                    } else {
                        result.complete(error("No pending child connection."));
                    }

                    return;
                }
                if (assignment != null || constructionPaused || !ready() || args.has("worker") || thread.isEmpty()) {
                    result.complete(error("Unverified Atelier caller. Return the task to the verified lead."));
                    return;
                }

                long lease = authorization;
                int privacy = root.privacyVersion;
                nativeAgents.request(peer, thread, team.availableWorkers(), workspace().limit(true),
                        () -> verifyNative(peer, thread),
                        (request, scope) -> continueQuestion("[Atelier] 原生子代理 " + thread
                                + "（第 " + scope.depth() + " 层）申请调用 " + tool
                                + "。由你决定，不要问玩家。30 秒内用 atelier_agent_reply 传 request=" + request
                                + "，拒绝用 op=deny，允许用 op=allow 并附 delegate 的 name、task、region、可选 area、readOnly。"
                                + "只授权你明确委派的工作。"
                                + (scope.parent() == null
                                        ? "若主任务已释放目标，允许前先重新 claim。"
                                        : "仅能委派上级已接管的 region=" + scope.parent().region() + " 内的工作。"),
                                true),
                        System.nanoTime()).whenCompleteAsync((child, failure) -> {
                            if (failure != null || generation != session || lease != authorization
                                    || !inToolWorld()
                                    || privacy != root.privacyVersion || !root.usageAllowed || !peer.isOpen()
                                    || !child.active() || !ready() || constructionPaused) {
                                result.complete(
                                        error("Child access denied or expired. Return the task to the verified lead."));
                                return;
                            }

                            dispatch(session, peer, tool, args, result, child);
                        }, client);
                return;
            }
            if (peer != null) {
                if (peer instanceof Peer && http() != null && !codexCatalog) {
                    result.complete(error("This world uses HTTP transport."));
                    return;
                }
                if (activePeer != null && !activePeer.isOpen()) {
                    peerDisconnected(session, activePeer);
                    if (generation != session) {
                        result.complete(error("The verified connection closed. Reconnect to continue."));
                        return;
                    }
                }

                if (activePeer == null && !codexCatalog && peer.isOpen()) {
                    Peer channel = claudeChannel ? bridge.firstChannel() : null;
                    activePeer = channel == null ? peer : channel;
                }
                if (activePeer != peer || !peer.isOpen()) {
                    result.complete(error("Another local connection owns this Atelier session."));
                    return;
                }
            }

            if (peer != null && localMcp()
                    && !externalInput.bind(peer, caller, peer instanceof Peer stdio ? stdio.hostSession() : "")) {
                result.complete(error("This connection is bound to a different external conversation."));
                return;
            }

            dispatch(session, peer, tool, args, result, null);
        });
        return result;
    }

    private void dispatch(long session, McpServer.Peer peer, String tool, JsonObject args,
            CompletableFuture<JsonObject> result, Team.Agent child) {
        var client = Minecraft.getInstance();
        long lease = authorization;
        long id = mailbox.beginTool();
        int originalPrivacy = root.privacyVersion;
        CompletableFuture<JsonObject> work;

        try {
            if (root.access.isDone()) {
                root.access.join();
                work = invokeCaller(tool, args, child);
            } else {
                work = root.access.thenCompose(ignored -> {
                    if (session != generation || !inToolWorld()
                            || originalPrivacy != root.privacyVersion
                            || lease != authorization) {
                        throw new IllegalStateException("Selection access changed. Retry.");
                    }

                    return invokeCaller(tool, args, child);
                });
            }
        } catch (RuntimeException failure) {
            work = CompletableFuture.failedFuture(failure);
        }

        work.whenCompleteAsync((output, failure) -> {
            mailbox.finishTool(id);
            var cause = failure == null ? null : unwrap(failure);
            if (generation != session || authorization != lease || !inToolWorld()
                    || (peer != null && !peer.isOpen())) {
                result.complete(cause instanceof ServerLink.UnconfirmedReply unknown
                        ? content(unknown.result())
                        : error("The world or connection changed. Check the action before retrying."));
                return;
            }
            if (originalPrivacy != root.privacyVersion) {
                deliver();
                result.complete(error(
                        "Selection access changed after dispatch. Inspect the result. Do not repeat the write."));
                return;
            }

            deliver();
            var messages = localMcp() ? takePlayerMessages() : null;
            var response = cause == null
                    ? output
                    : cause instanceof ServerLink.UnconfirmedReply unknown
                            ? content(unknown.result())
                            : error(describe(cause));
            if (cause == null && "atelier_context".equals(tool) && !args.has("help") && !args.has("message_id")) {
                output.addProperty("constructionPaused", constructionPaused);
                response = content(output);
            }

            if (messages != null) {
                response.getAsJsonArray("content").add(text(messages.toString()));
            }
            if (cause == null && !response.has("isError") && child == null && assignment == null && managedModel()) {
                switch (tool) {
                    case "atelier_survey", "atelier_section" -> {
                        if (!"distance".equals(Values.text(args, "mode", ""))) {
                            progress(I18n
                                    .get(args.has("review") ? "atelier.progress.inspected" : "atelier.progress.survey"),
                                    "survey", 0);
                        }
                    }

                    case "atelier_capture" -> progress(I18n.get("atelier.progress.capture"), "capture", 0);
                }
            }
            // The tool response already carries a precise diagnostic to the caller.
            result.complete(response);
        }, client);
    }

    CompletableFuture<JsonObject> invoke(String tool, JsonObject args) {
        return invokeCaller(tool, args, null);
    }

    private CompletableFuture<JsonObject> invokeCaller(String tool, JsonObject args, Team.Agent child) {
        ToolCatalog.expandOptions(tool, args);
        if (tool.equals("atelier_build")) {
            ToolCatalog.checkBuildParts(args);
        }

        if (child != null) {
            return child.invoke(tool, args);
        }
        if (assignment != null) {
            return assignment.invoke(tool, args);
        }

        return invoke(tool, args, team.external(args));
    }

    CompletableFuture<JsonObject> invoke(String tool, JsonObject args, Team.Agent worker) {
        // Only the session can supply routing, review and ownership metadata.
        args.remove("review");
        args.remove("conversation");
        args.remove("keepDesign");
        args.remove("stopSource");
        args.remove("assignment");
        args.remove("reserved");
        args.remove("agent");

        if (design.superseded()
                && (changesWorld(tool, args) || tool.equals("atelier_team") || tool.equals("atelier_agent_reply")
                        || tool.equals("atelier_action") && "claim".equals(Values.text(args, "op", "")))) {
            return CompletableFuture.completedFuture(error("Player started original design. End this review."));
        }

        if (worker != null) {
            worker.check(tool, args);
        }

        if (constructionPaused && worker == null && localMcp() && tool.equals("atelier_action")
                && "resume".equals(Values.text(args, "op", ""))
                && externalInput.consume(Values.text(args, "ticket", ""), System.currentTimeMillis())) {
            constructionPaused = false;
        }

        if (constructionPaused && requiresInstruction(tool, args)) {
            return CompletableFuture
                    .completedFuture(error("Construction paused. Wait for a new player message in this conversation."));
        }

        return switch (tool) {
            case "atelier_agent_reply" -> answerAgent(args, worker);
            case "atelier_team" -> invokeTeam(args, worker);
            case "atelier_task" -> updateSchedule(args, worker);
            case "atelier_action" -> invokeAction(tool, args, worker);
            case "atelier_context" -> invokeContext(args, worker);
            case "atelier_mark" -> markSelection(args, worker);
            case "atelier_message" -> displayMessage(args);
            case "atelier_capture" -> captureImage(args);
            case "atelier_axiom" -> link.call(tool, args).thenApply(AtelierSession::content);
            case "atelier_axiom_query" -> queryAxiom(args, worker);
            case "atelier_scratch" -> invokeScratch(tool, args, worker);
            case "atelier_axiom_edit", "atelier_build", "atelier_stamp", "atelier_shape", "atelier_terrain",
                    "atelier_structure", "atelier_nbt" ->
                invokeEdit(tool, args, worker);
            case "atelier_section", "atelier_survey" -> invokeSurvey(tool, args);
            case "atelier_project" -> invokeProject(tool, args);
            default -> throw new IllegalArgumentException("Unknown Atelier tool");
        };
    }

    private CompletableFuture<JsonObject> answerAgent(JsonObject args, Team.Agent worker) {
        if (worker != null || codex == null || !ready() || design.reviewing() && !design.canReview()) {
            throw new IllegalStateException("No active Codex lead.");
        }
        return CompletableFuture.completedFuture(content(team.answerNative(args)));
    }

    private CompletableFuture<JsonObject> invokeTeam(JsonObject args, Team.Agent worker) {
        if ((design.reviewing() && !design.canReview())
                && !Set.of("resize", "stash").contains(Values.text(args, "op", ""))) {
            throw new IllegalStateException("Wait for the player.");
        }

        return team.call(worker, args).thenApply(AtelierSession::content);
    }

    private CompletableFuture<JsonObject> updateSchedule(JsonObject args, Team.Agent worker) {
        if (worker != null) {
            throw new IllegalStateException("Only the lead manages the schedule.");
        }
        if (results.building() && !tasks.awaitingVerification() && "set".equals(Values.text(args, "op", ""))) {
            throw new IllegalStateException(
                    "Wait for unplanned construction to settle before attaching a new schedule.");
        }

        var previous = tasks.steps();
        var schedule = tasks.update(args);
        if (!previous.equals(tasks.steps())) {
            taskProgress(previous.isEmpty());
        }

        return CompletableFuture.completedFuture(content(schedule));
    }

    private CompletableFuture<JsonObject> invokeAction(String tool, JsonObject args, Team.Agent worker) {
        String op = Values.text(args, "op", "");
        if (Set.of("repair", "repair_page", "repair_accept", "repair_replan", "repair_end").contains(op)) {
            if (worker != null || constructionPaused || !access.isDone() || access.isCompletedExceptionally()) {
                throw new IllegalStateException("Repair unavailable");
            }

            return results.repair(args).thenApply(AtelierSession::content);
        }
        if (op.equals("claim")) {
            if (constructionPaused || design.reviewing() && !design.canReview()) {
                return CompletableFuture.completedFuture(error("Wait for the player's next instruction."));
            }

            String claimingScope = scope;
            return results.claim(args).thenApply(receipt -> {
                if (scope.equals(claimingScope)) {
                    hadClaims = true;
                }

                for (var id : receipt.getAsJsonArray("regions")) {
                    team.claimed(id.getAsInt());
                }
                return content(receipt);
            });
        }

        if ((op.equals("present") || op.equals("finish")) && team.working()) {
            return CompletableFuture.completedFuture(error("Finish delegated work and questions first."));
        }
        if (op.equals("present")) {
            return design.submitComplete().thenApply(AtelierSession::content);
        }

        if (op.equals("finish")) {
            if (design.hasDraft() && !design.reviewing()) {
                if (design.size() > 0) {
                    return CompletableFuture.completedFuture(error("Submit the design with action present."));
                }

                if (!design.locked()) {
                    design.discard();
                }
            }
            if (!managedModel()) {
                answered("local");
                finishRun(true);
            }

            if (!design.hasDraft()) {
                results.seal();
            }
            return CompletableFuture.completedFuture(content(new JsonObject()));
        }

        if (changesWorld(tool, args)) {
            return CompletableFuture.completedFuture(
                    error("Only the player can change live work. Submit the complete design with action present."));
        }

        return invokeEdit(tool, args, worker);
    }

    private CompletableFuture<JsonObject> invokeContext(JsonObject args, Team.Agent worker) {
        if (args.has("help")) {
            String topic = Values.required(args, "help").replaceFirst("^atelier_", "");
            if (worker != null && !worker.role().allows("atelier_" + topic, null)) {
                throw new IllegalArgumentException("That operation belongs to the main agent.");
            }

            return CompletableFuture.completedFuture(
                    content(ToolCatalog.help(Values.required(args, "help"), vision(),
                            managedModel())));
        }

        if (args.has("message_id")) {
            if (codex == null) {
                String context = claudeChannel
                        ? "Use selection from the player channel event."
                        : api == null
                                ? "Use context from the corresponding playerMessages entry."
                                : "Use selection from the player input.";
                return CompletableFuture.completedFuture(error("message_id is only for Codex. " + context));
            }

            var selection = new JsonObject();
            codex.addSelection(selection, Values.required(args, "message_id"), anchors::readableSnapshot);
            return CompletableFuture.completedFuture(selection.has("submitted")
                    ? content(selection)
                    : error("No saved selection for that message. Check selection in the original input or "
                            + "submittedMessages in atelier_context."));
        }
        // Add the pause state when the reply's player-message delivery is known.
        var snapshot = contextSnapshot();
        if (worker != null) {
            worker.describe(snapshot);
        }
        return includeReceipts(snapshot);
    }

    private CompletableFuture<JsonObject> includeReceipts(JsonObject snapshot) {
        var stopped = lastStop == null ? null : lastStop.deepCopy();
        var unknown = link.unconfirmedActions();
        if (!anchors.hasHidden()) {
            if (stopped != null) {
                snapshot.add("lastStop", stopped);
            }
            if (!unknown.isEmpty()) {
                snapshot.add("unconfirmedActions", unknown);
            }
            return CompletableFuture.completedFuture(snapshot);
        }

        // Cached bounds omit source areas, skipped cells and dependencies. Recheck the original receipts.
        var ids = new HashSet<String>();
        if (stopped != null && stopped.has("actions")) {
            stopped.getAsJsonArray("actions")
                    .forEach(item -> ids.add(Values.required(item.getAsJsonObject(), "action")));
        }
        unknown.forEach(item -> ids.add(Values.required(item.getAsJsonObject(), "action")));
        var visible = new HashSet<String>();
        int version = root.privacyVersion;
        String conversation = scope;
        var checked = root.access;
        var ordered = new ArrayList<>(ids);
        for (int start = 0; start < ordered.size(); start += 128) {
            var page = new JsonArray();
            ordered.subList(start, Math.min(start + 128, ordered.size())).forEach(page::add);
            var query = new JsonObject();
            query.addProperty("op", "readable");
            query.add("actions", page);
            checked = checked.thenCompose(ignored -> link.call("atelier_action", query).thenAccept(
                    result -> result.getAsJsonArray("actions").forEach(id -> visible.add(id.getAsString()))));
        }

        return checked.handle((ignored, failure) -> {
            if (failure == null && version == root.privacyVersion && conversation.equals(scope)) {
                addReadableReceipts(snapshot, stopped, unknown, visible);
            }
            return snapshot;
        });
    }

    static void addReadableReceipts(JsonObject snapshot, JsonObject stopped, JsonArray unknown, Set<String> visible) {
        if (stopped != null && stopped.has("actions")) {
            var actions = stopped.getAsJsonArray("actions");
            actions.asList().removeIf(item -> !visible.contains(Values.required(item.getAsJsonObject(), "action")));
            if (!actions.isEmpty()) {
                boolean pending = actions.asList().stream().map(item -> item.getAsJsonObject())
                        .anyMatch(item -> "stopping".equals(Values.text(item, "phase", ""))
                                || item.get("unconfirmed").getAsInt() > 0);
                stopped.addProperty("state", pending ? "unconfirmed" : "confirmed");
                stopped.remove("cancelledPlans");
                snapshot.add("lastStop", stopped);
            }
        }

        unknown.asList().removeIf(item -> !visible.contains(Values.required(item.getAsJsonObject(), "action")));
        if (!unknown.isEmpty()) {
            snapshot.add("unconfirmedActions", unknown);
        }
    }

    private CompletableFuture<JsonObject> markSelection(JsonObject args, Team.Agent worker) {
        var mark = anchors.mark(Minecraft.getInstance(), args);
        String owner = scope;
        return root.access.thenApply(ignored -> {
            if (owner.equals(scope) && worker == null && managedModel()) {
                progress(I18n.get("atelier.progress.mark", mark.get("label").getAsString()),
                        "selection", mark.get("id").getAsInt());
            }

            return content(mark);
        });
    }

    private CompletableFuture<JsonObject> displayMessage(JsonObject args) {
        if (codex != null) {
            return CompletableFuture.completedFuture(error("Reply directly in the connected Codex thread."));
        }

        var text = Values.required(args, "text");
        if (text.length() > 8192) {
            throw new IllegalArgumentException("Send a shorter message");
        }
        append(new Line(speaker(), text, ""));
        if (!managedModel()) {
            answered("local");
            finishRun(true);
        }

        var reply = new JsonObject();
        reply.addProperty("displayed", true);
        return CompletableFuture.completedFuture(content(reply));
    }

    private CompletableFuture<JsonObject> captureImage(JsonObject args) {
        if (!vision()) {
            throw new IllegalArgumentException("Images disabled. Use survey map or section.");
        }

        return pictures.capture(args, design.readVersion(args));
    }

    private CompletableFuture<JsonObject> queryAxiom(JsonObject args, Team.Agent worker) {
        String version = design.readVersion(args);
        if (version != null) {
            args.addProperty("review", version);
        }

        args.addProperty("conversation", scope);
        long grant = authorization;
        return AxiomRunner
                .query(link, args, overlays,
                        () -> grant == authorization && ready() && (worker == null || worker.active()))
                .thenApply(AtelierSession::content);
    }

    private CompletableFuture<JsonObject> invokeScratch(String tool, JsonObject args, Team.Agent worker) {
        args.addProperty("conversationTitle", title());
        args.addProperty("conversation", scope);
        args.addProperty("operator", worker == null ? 0 : worker.id());
        if (worker != null) {
            args.addProperty("operatorName", worker.name());
        }

        if (!changesWorld(tool, args)) {
            if ("import".equals(Values.required(args, "op"))) {
                var version = design.readVersion(args);
                if (version != null) {
                    args.addProperty("review", version);
                }
            }

            return (ScratchSpace.local(args)
                    ? AtelierClient.trial(args)
                    : link.call(tool, args)).thenApply(AtelierSession::content);
        }

        // Exports pass through the same review and permission checks as other edits.
        return invokeEdit(tool, args, worker);
    }

    private CompletableFuture<JsonObject> invokeEdit(String tool, JsonObject args, Team.Agent worker) {
        if (tool.equals("atelier_nbt") && !changesWorld(tool, args)) {
            var version = design.readVersion(args);
            if (version != null) {
                args.addProperty("review", version);
            }

            args.addProperty("conversation", scope);
            return link.call(tool, args).thenApply(AtelierSession::content);
        }
        if (tool.equals("atelier_action") && "resume".equals(Values.text(args, "op", ""))) {
            if (codex != null || api != null) {
                return CompletableFuture
                        .completedFuture(error("Submit a new player message to resume construction."));
            }

            var resumed = new JsonObject();
            resumed.addProperty("constructionPaused", false);
            return CompletableFuture.completedFuture(content(resumed));
        }
        if (tool.equals("atelier_action") && "wait".equals(Values.text(args, "op", ""))) {
            return link.waitForAction(Values.id(args, "action").toString()).thenApply(AtelierSession::content);
        }

        if (tool.equals("atelier_shape")) {
            var part = new JsonObject();
            part.addProperty("shape", "native");
            part.addProperty("block", Values.required(args, "block"));
            part.addProperty("only", Values.text(args, "only", "all"));
            args.remove("only");
            part.add("mask", ShapeMask.encode(NativeShape.calculate(args)));
            var parts = new JsonArray();
            parts.add(part);
            args.add("parts", parts);
            tool = "atelier_build";
        }

        if (!args.has("request")) {
            args.addProperty("request", UUID.randomUUID().toString());
        }
        String mode = codex != null ? "Codex" : api != null ? apiMode() : claudeChannel ? "Claude" : "MCP";
        if (!tool.equals("atelier_scratch")) {
            presets.attach(args);
        }

        args.addProperty("agent",
                mode + "-" + authorization + (worker == null ? "" : "/worker-" + worker.id()) + "@" + scope);
        args.addProperty("conversation", scope);
        if (changesWorld(tool, args)) {
            team.guard(worker, args);
        }

        // File dialogs can outlive both the current grant and the world that opened them.
        long fileLease = authorization;
        var fileWorld = AtelierClient.workLevel();
        BooleanSupplier liveFile = () -> fileLease == authorization
                && AtelierClient.inWorkLevel(fileWorld) && ready() && (worker == null || worker.active());
        if (!tool.equals("atelier_action") && changesWorld(tool, args)) {
            String operation = tool;
            return design.submit(args, () -> exchangeEdit(operation, args, liveFile))
                    .thenApply(AtelierSession::content);
        }

        if (tool.equals("atelier_structure")) {
            return StructureFiles.exchange(FabricLoader.getInstance().getGameDir(), link, args, liveFile)
                    .thenApply(AtelierSession::content);
        }

        return link.call(tool, args).thenApply(AtelierSession::content);
    }

    private CompletableFuture<JsonObject> exchangeEdit(String tool, JsonObject args, BooleanSupplier liveFile) {
        return switch (tool) {
            case "atelier_axiom_edit" -> AxiomRunner.exchange(link, args, true,
                    () -> liveFile.getAsBoolean() && !constructionPaused);
            case "atelier_structure" -> StructureFiles.exchange(FabricLoader.getInstance().getGameDir(), link,
                    args, liveFile);
            default -> link.call(tool, args);
        };
    }

    private CompletableFuture<JsonObject> invokeSurvey(String tool, JsonObject args) {
        if (tool.equals("atelier_section")) {
            args.addProperty("mode", "section");
        }
        args.addProperty("conversation", scope);
        if ("distance".equals(Values.text(args, "mode", ""))) {
            var span = Anchors.pointSpan(Values.point(args, "from"), Values.point(args, "to"));
            span.remove("survey");
            span.addProperty("source", "coordinates");
            return CompletableFuture.completedFuture(content(span));
        }

        boolean mapImage = vision()
                && "map".equals(Values.text(args, "mode", "")) && Values.flag(args, "image", false);
        if (args.has("area") && !"walk".equals(Values.text(args, "mode", ""))) {
            var bounds = args.remove("area").getAsJsonObject();
            if (args.has("from") || args.has("to")) {
                throw new IllegalArgumentException("Use area or from/to");
            }

            args.add("from", bounds.get(bounds.has("from") ? "from" : "min"));
            args.add("to", bounds.get(bounds.has("to") ? "to" : "max"));
        }
        var version = design.readVersion(args);
        if (version != null) {
            args.addProperty("review", version);
        }

        return link.call("atelier_survey", args).thenApply(result -> {
            result.addProperty("source", version == null ? "world" : "design");
            var reply = content(result);
            if (mapImage && result.has("rows")) {
                var picture = SurveyMap.image(result);
                if (!Values.flag(args, "detail", false)) {
                    result.remove("rows");
                }

                reply = content(result);
                reply.getAsJsonArray("content").add(picture);
            }
            return reply;
        });
    }

    private CompletableFuture<JsonObject> invokeProject(String tool, JsonObject args) {
        args.remove("projectRoots");
        args.remove("protectionVersion");
        args.addProperty("conversation", scope);
        String origin = scope;
        long lease = authorization;
        return link.call(tool, args).thenCompose(result -> {
            if (!result.has("protectionVersion")) {
                return CompletableFuture.completedFuture(result);
            }

            return team.confirmProtection(Values.required(args, "name"), result, () -> {
                if (lease != authorization || constructionPaused || !origin.equals(scope)) {
                    return CompletableFuture.completedFuture(Values
                            .error("Protection unchanged. Do not repeat without a new player instruction."));
                }

                args.add("protectionVersion", result.get("protectionVersion"));
                return link.call("atelier_project", args);
            });
        }).thenApply(AtelierSession::content);
    }

    private JsonObject contextSnapshot() {
        var snapshot = anchors.snapshot(Minecraft.getInstance());
        design.describe(snapshot);
        results.describe(snapshot);
        snapshot.addProperty("mode", codex != null ? "Codex" : api == null ? "MCP" : apiMode());
        snapshot.addProperty("delivery", claudeChannel
                ? "channel or next tool result"
                : api == null && codex == null ? "next tool result" : "direct");
        if (codex != null) {
            codex.addSelection(snapshot, null, anchors::readableSnapshot);
        }

        return snapshot;
    }

    private static boolean requiresInstruction(String tool, JsonObject args) {
        var op = Values.text(args, "op", args.has("action") ? "status" : "list");
        return switch (tool) {
            case "atelier_action" -> !Set.of("list", "status", "details", "parameters", "wait").contains(op);
            case "atelier_mark", "atelier_team", "atelier_agent_reply", "atelier_structure", "atelier_scratch" -> true;
            case "atelier_nbt" -> "simulate".equals(op) || "patch".equals(op);
            case "atelier_task" -> !"get".equals(op);
            case "atelier_project" -> Set.of("put", "remove", "ack", "select").contains(op);
            default -> changesWorld(tool, args);
        };
    }

    static boolean changesWorld(String tool, JsonObject args) {
        String op = Values.text(args, "op", "");
        return switch (tool) {
            case "atelier_axiom_edit", "atelier_build", "atelier_stamp", "atelier_shape", "atelier_terrain" -> true;
            case "atelier_structure" -> "import".equals(op);
            case "atelier_scratch" -> "export".equals(op);
            case "atelier_nbt" -> "patch".equals(op);
            case "atelier_action" -> switch (op) {
                case "start", "replace_remaining", "undo", "redo" -> true;
                default -> false;
            };

            default -> false;
        };
    }

    private String apiMode() {
        return api instanceof PlanInference ? "ChatGPTSubscription" : "API";
    }

    private static Throwable unwrap(Throwable failure) {
        while (failure instanceof CompletionException && failure.getCause() != null) {
            failure = failure.getCause();
        }
        return failure;
    }

    static String describe(Throwable failure) {
        failure = unwrap(failure);
        if (failure instanceof IllegalArgumentException || failure instanceof IllegalStateException
                || failure instanceof TimeoutException) {
            return failure.getMessage();
        }

        return "No confirmed result. Inspect current actions before retrying.";
    }

    // Only player messages queued after the most recent stop can reopen the write gate.
    private void acknowledgeInstructions(List<Mailbox.Message> accepted) {
        for (var message : accepted) {
            if (message.id() == pendingRecheck) {
                pendingRecheck = 0;
            }

            if (resumeMessages.remove(message.id()) && outbox.containsKey(message.id())) {
                constructionPaused = false;
            }
        }
    }

    private JsonObject takePlayerMessages() {
        var ready = mailbox.takeReady();
        if (ready.isEmpty()) {
            return null;
        }

        acknowledgeInstructions(ready);
        outcome = RunState.WORKING;
        var envelope = new JsonObject();
        var messages = new JsonArray();
        for (var message : ready) {
            var value = new JsonObject();
            value.addProperty("id", message.id());
            value.addProperty("text", message.text());
            value.add("context", message.context());
            messages.add(value);
            mark(message.id(), "atelier.attached");
        }

        envelope.add("playerMessages", messages);
        return envelope;
    }

    private Line mark(long id, String status) {
        continuations.remove(id);
        var queued = outbox.remove(id);
        var index = pendingLines.remove(id);
        if (queued == null && index == null) {
            return null;
        }

        var line = queued == null ? lines.get(index) : queued;
        var sent = new Line(line.author(), line.text(), status.isEmpty() ? "" : I18n.get(status), true, 0, 0, false,
                null,
                status.isEmpty() || status.equals("atelier.attached") || status.equals("atelier.channel_queued"));
        if (index == null) {
            if ("atelier.codex.unknown".equals(status)) {
                pendingLines.put(id, lines.size());
            }

            append(sent);
        } else {
            lines.set(index, sent);
            visible = null;
        }

        var boundary = points.remove(line);
        if (boundary != null) {
            points.put(sent, boundary);
        }
        return sent;
    }

    private static JsonObject error(String description) {
        return content(Values.error(description));
    }

    void scratchUnavailable() {
        event(I18n.get("atelier.scratch.unavailable"), 0, 0);
        continueQuestion("[Atelier] 临时草稿维度创建失败，请检查服务器存储及模组。草稿仍在排队，稍后用 read 重试或用 release 释放");
    }

    void scratchReset(int diskMiB) {
        String leases = "故障维度中已分地的租约已失效，原排队租约可用 read 核对当前状态";
        if (diskMiB > 0) {
            event(I18n.get("atelier.scratch.diskReset", diskMiB), 0, 0);
            continueQuestion("[Atelier] 草稿维度临时文件总量超过 " + diskMiB
                    + " MiB，已停跑并回收临时维度，请减少写盘。" + leases);
            return;
        }

        event(I18n.get("atelier.scratch.reset"), 0, 0);
        continueQuestion("[Atelier] 草稿维度试跑异常，已停止并重置临时维度，请核对任务状态后调整方案。" + leases);
    }

    private static JsonObject content(JsonObject data) {
        var result = new JsonObject();
        var content = new JsonArray();
        content.add(text(data.toString()));
        result.add("content", content);
        if (data.has("ok") && !data.get("ok").getAsBoolean()) {
            result.addProperty("isError", true);
        }

        return result;
    }

    private static JsonObject text(String message) {
        var item = new JsonObject();
        item.addProperty("type", "text");
        item.addProperty("text", message);
        return item;
    }

    private static final class CodexView {
        private final CodexTranscript transcript = new CodexTranscript();
        private UUID bridgeId;
        private List<Line> lines = List.of();
        private Map<Long, Integer> receipts = Map.of();
        private final Map<Line, UUID> workPoints = new IdentityHashMap<>();
    }

    private record Subscription(SignIn signIn, String label) {
    }
}
