package me.bluefunny.atelier.client;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeoutException;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.Level;

import me.bluefunny.atelier.AtelierPaths;
import me.bluefunny.atelier.axiom.AxiomTool;
import me.bluefunny.atelier.bridge.LocalBridge;
import me.bluefunny.atelier.bridge.LocalBridge.Peer;
import me.bluefunny.atelier.client.axiom.AxiomRunner;
import me.bluefunny.atelier.client.axiom.EditorOverlays;
import me.bluefunny.atelier.client.axiom.SharedOverlays;
import me.bluefunny.atelier.client.camera.PictureTools;
import me.bluefunny.atelier.client.ui.ApiScreen;
import me.bluefunny.atelier.client.ui.AtelierScreen.Line;
import me.bluefunny.atelier.client.ui.ConnectionScreen;
import me.bluefunny.atelier.client.ui.SubscriptionScreen;
import me.bluefunny.atelier.client.ui.Workspace;
import me.bluefunny.atelier.network.AtelierPackets;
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
import me.bluefunny.atelier.protocol.ConversationStore.CodexMessage;
import me.bluefunny.atelier.protocol.ConversationStore.Message;
import me.bluefunny.atelier.protocol.ConversationStore.PersistenceReceipt;
import me.bluefunny.atelier.protocol.ExternalInput;
import me.bluefunny.atelier.protocol.HttpMcp;
import me.bluefunny.atelier.protocol.Mailbox;
import me.bluefunny.atelier.protocol.McpServer;
import me.bluefunny.atelier.protocol.ModelChoice;
import me.bluefunny.atelier.protocol.ModelConnection;
import me.bluefunny.atelier.protocol.NativeAgents;
import me.bluefunny.atelier.protocol.PonderData;
import me.bluefunny.atelier.protocol.SharedAnnotation;
import me.bluefunny.atelier.protocol.TaskPlan;
import me.bluefunny.atelier.protocol.ToolCatalog;
import me.bluefunny.atelier.protocol.ToolRole;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.server.ScratchSpace;
import me.bluefunny.atelier.subscription.PlanInference;
import me.bluefunny.atelier.subscription.SignIn;
import me.bluefunny.atelier.survey.SurveyMap;

/** One local player's conversation and the tools authorized for the current world. */
public final class AtelierSession {
    private static final int RECENT_THREADS = 4;
    private static final SubscriptionRestoreSource DEFAULT_SUBSCRIPTION_SOURCE = new SubscriptionRestoreSource(
            () -> new SignIn(AtelierPaths.registrations(Path.of(System.getProperty("user.home")))),
            PlanInference::models, null);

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
    private WorkResults results;
    private final Conversations conversations;
    private final EditorOverlays overlays = new EditorOverlays(
            this::playerImage);

    boolean playerImage(String url) {
        for (int i = lines.size() - 1; i >= 0; i--) {
            var line = lines.get(i);
            if (!line.player()) {
                continue;
            }

            return suppliedImage(line.text(), url);
        }
        return false;
    }

    static boolean suppliedImage(String text, String url) {
        for (int at = text.indexOf(url); at >= 0 && at < text.length(); at = text.indexOf(url, at + 1)) {
            int end = at + url.length();
            int before = at == 0 ? -1 : text.codePointBefore(at);
            int quote = "“‘「『（【〔《〈\"'`".indexOf(before);
            if (quote >= 0) {
                // Punctuation inside a quoted path or query belongs to the supplied address.
                if (text.indexOf("”’」』）】〕》〉\"'`".charAt(quote), at) == end) {
                    return true;
                }
            } else if ((at == 0 || imageDelimiter(before))
                    && (end == text.length() || imageDelimiter(text.codePointAt(end)))) {
                return true;
            }
        }
        return false;
    }

    private static boolean imageDelimiter(int c) {
        return Character.isWhitespace(c) || Character.isSpaceChar(c)
                || "，。！？；：、（）【】〔〕《》〈〉「」『』“”‘’".indexOf(c) >= 0;
    }

    public EditorOverlays editorOverlays() {
        return overlays;
    }

    private final Team team;
    final NativeAgents<Team.Agent> nativeAgents = new NativeAgents<>(Team.Agent::complete);
    private final Team.Agent assignment;
    private URI endpoint;
    private URI threadEndpoint;
    private Path launcher;
    private String retryThread = "";
    private final CodexRecovery recovery = new CodexRecovery();
    private String savedTier = "";

    public String connectionFailure() {
        return recovery.pending() ? null : recovery.failure();
    }

    public boolean missingThread() {
        return "atelier.codex.failure.missing".equals(connectionFailure());
    }

    private void connectFailed(String key, boolean retryable) {
        recovery.failed(key, System.nanoTime(), retryable && inToolWorld()
                && workspace.selectedMode() == Mode.CODEX && !conversations.removed(this));
        if (!recovery.pending()) {
            setNotice(I18n.get(key));
        }
    }

    private void rememberSettings() {
        var models = codexModels();
        savedModel = modelSelection(models);
        if (models != null) {
            savedTier = models.tier();
            throughTurn = codex.checkpoint();
        }
    }

    private CodexThreads.Binding threadBinding;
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
        return hadClaims || constructionPaused || tasks.hasUnverified() || !tasks.steps().isEmpty()
                || queueEdit != null || !draft.isBlank() || title != null
                || lines.stream().anyMatch(AtelierSession::archivable);
    }

    boolean hasPendingMessages() {
        return queueEdit != null || !outbox.isEmpty();
    }

    private static boolean archivable(Line line) {
        if (line.event()) {
            return switch (line.status()) {
                case "answered", "skipped", "decision", "plan", "compacted" -> true;
                case "expired", "denied" -> line.persistence() != null;
                default -> false;
            };
        }

        return (line.delivered() || line.player()) && !line.author().equals("Atelier");
    }

    private static String archiveCard(Line line) {
        if (line.player() && !line.delivered()) {
            return "atelier.codex.unknown".equals(line.status()) ? "delivery_unknown" : "undelivered";
        }
        return line.event() ? line.status() : "";
    }

    private Message snapshotMessage(Line line, String card) {
        var identity = codexLines.get(line);
        var point = points.get(line);
        // The opaque marker grants no access. Only the server can resolve it in the original project.
        var marker = point != null && (card.isEmpty() || identity != null && card.equals("delivery_unknown"))
                && point.saved().getNow(false) ? point.marker() : null;
        return new Message(line.author(), line.text(), line.player(), card, line.turn(), marker, identity,
                line.persistence());
    }

    private Line restoredLine(Message message, boolean localOnly) {
        Line line;
        if (message.player() && !message.card().isEmpty()) {
            String key = message.card().equals("undelivered") ? "atelier.undelivered" : "atelier.codex.unknown";
            line = new Line(message.author(), message.text(), key, true);
        } else {
            line = new Line(message.author(), message.text(), message.card(), message.player(), 0, 0,
                    !message.card().isEmpty(), null, message.card().isEmpty(), localOnly ? "" : message.turn(),
                    message.persistence());
        }
        if (message.workPoint() != null && (!localOnly || line.delivered())) {
            points.put(line, Point.archived(message.workPoint()));
        }
        if (!localOnly && message.codex() != null) {
            codexLines.put(line, message.codex());
        }
        return line;
    }

    private void answeredCodex(String turn, String itemId) {
        var reply = codexLines.find(itemId, null);
        if (reply != null && !reply.player() && reply.turn().isEmpty()) {
            replaceCodexLine(reply, reply.completed(turn));
        }
    }

    private boolean replaceCodexLine(Line previous, Line next) {
        for (int i = lines.size() - 1; i >= 0; i--) {
            if (lines.get(i) == previous) {
                lines.set(i, next);
                codexLines.move(previous, next);
                visible = null;
                return true;
            }
        }
        return false;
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
            if (archivable(line) && (!line.player() || line.delivered()) && line.persistence() == null
                    && !"decision".equals(line.status()) && !"plan".equals(line.status())) {
                kept.add(new Message(line.author(), line.text(), line.player(), archiveCard(line), line.turn()));
            }

            if (line == answer) {
                var models = codexModels();
                var selection = modelSelection(models);
                return new Chat(next.number, I18n.get("atelier.conversation.branch_title", title()), "",
                        selection.model(), selection.effort(), lastThread, null, answer.turn(), kept,
                        UUID.fromString(next.scope), false, models == null ? savedTier : models.tier());
            }
        }

        throw new IllegalStateException("The selected answer is no longer available");
    }

    private Workspace.Defaults modelSelection(CodexModels models) {
        if (models != null) {
            return new Workspace.Defaults(models.model(), models.effort());
        }
        var direct = chatApi();
        if (direct != null) {
            var options = direct.options();
            return new Workspace.Defaults(options.model(), options.effort());
        }
        var plan = planProvider();
        return plan == null ? savedModel : new Workspace.Defaults(plan.model(), plan.effort());
    }

    Chat snapshot() {
        var models = codexModels();
        var selection = modelSelection(models);
        var messages = new ArrayList<Message>();
        lines.stream().filter(AtelierSession::archivable)
                .map(line -> snapshotMessage(line, archiveCard(line))).forEach(messages::add);
        outbox.values().forEach(line -> messages.add(snapshotMessage(line, "delivery_unknown")));
        if (queueEdit != null) {
            messages.add(snapshotMessage(queueEdit.unsent(false), "undelivered"));
        }
        return new Chat(number, title, draft, selection.model(), selection.effort(), lastThread, bridgeId,
                codex != null ? codex.checkpoint() : throughTurn, messages, UUID.fromString(scope),
                constructionPaused, models == null ? savedTier : models.tier(), tasks.steps(), hadClaims,
                threadBinding, tasks.unverified());
    }

    void restore(Chat chat, boolean online) {
        boolean newScope = !scope.equals(chat.scope().toString());
        if (newScope) {
            scope = chat.scope().toString();
            selectionStop = null;
            invalidateInstructions();
            trialGrant = -1;
            constructionPaused = chat.paused();
            if (constructionPaused) {
                externalInput.stop(System.currentTimeMillis());
            }

            hadClaims = chat.hadClaims();
        } else {
            constructionPaused |= chat.paused();
            hadClaims |= chat.hadClaims();
        }

        if (newScope || !online || tasks.steps().isEmpty() && !tasks.hasUnverified()) {
            tasks.restore(chat.steps(), chat.unverified());
        }
        savedModel = new Workspace.Defaults(chat.model(), chat.effort());
        savedTier = chat.tier();
        if (online && api != null) {
            preferSavedModel(api, chat);
        }
        title = chat.title();
        number = chat.number();
        draft = chat.draft();
        if (!online) {
            lastThread = chat.thread();
            bridgeId = chat.bridge();
            throughTurn = chat.throughTurn();
            threadBinding = chat.binding();
        }

        if (online && codex != null) {
            codex.models().prefer(chat.model(), chat.effort(), chat.tier());
            return;
        }
        pendingLines.keySet().removeAll(channelReceipts);
        channelReceipts.clear();
        points.clear();
        lines.clear();
        codexLines = new CodexLines();
        for (var message : chat.messages()) {
            lines.add(restoredLine(message, false));
        }

        visible = null;
        if (online && loop != null && !conversations.changingEndpoint(this)) {
            loop.restore(chat.messages().stream()
                    .filter(message -> message.player()
                            ? message.card().isEmpty()
                            : !(message.card().equals("expired") || message.card().equals("denied")))
                    .toList(), chat.steps());
        }
    }

    boolean historySourceFor(AtelierSession target) {
        return ready() && !connecting() && usageAllowed() && selectionReady() && inToolWorld()
                && target.world == world && root.gameConnection == Minecraft.getInstance().getConnection()
                && (api != null || codex != null && !target.lastThread.isBlank()
                        && (threadBinding == null || target.threadBinding == null
                                || threadBinding.account().equals(target.threadBinding.account())));
    }

    boolean knownHistoryIdentity() {
        return lastThread.isBlank() || threadBinding != null;
    }

    CompletableFuture<Void> resume(AtelierSession next, String key) throws IOException {
        if (codex != null) {
            long sourceGeneration = generation;
            BooleanSupplier current = () -> generation == sourceGeneration && key.equals(workspace.selectedProvider())
                    && historySourceFor(next);
            return next.connectCodex(endpoint, next.lastThread, launcher, null, current).thenAccept(id -> {
            });
        }
        next.connectApi(api.fork(), key, false);
        next.constructionPaused = true;
        return CompletableFuture.completedFuture(null);
    }

    CompletableFuture<Void> branch(AtelierSession source, Line answer, AtelierSession next) throws IOException {
        var chat = source.through(answer, next);
        if (codex != null) {
            if (chat.thread().isEmpty() || chat.throughTurn().isBlank()) {
                throw new IllegalStateException("Missing source turn");
            }

            return next.connectCodex(endpoint, "", launcher, chat, null).thenAccept(id -> {
            });
        }
        next.connectApi(newConversationApi());
        next.restore(chat, true);
        return CompletableFuture.completedFuture(null);
    }

    private void preferSavedModel(ModelConnection provider, Chat chat) {
        if (provider instanceof ChatApi direct && !conversations.changingEndpoint(this) && !chat.model().isBlank()
                && direct.options().levels().contains(chat.effort())) {
            direct.configure(direct.options().withModel(chat.model(), chat.effort()));
        } else if (provider instanceof PlanInference plan
                && planModels().stream().anyMatch(model -> model.id().equals(chat.model())
                        && (chat.effort().isBlank() || model.efforts().contains(chat.effort())))) {
            plan.configure(chat.model(), chat.effort(), planImages(chat.model()));
        }
    }

    int number = 1;
    boolean resumeOnOpen;
    private BiConsumer<JsonObject, Design> renderer;

    public AtelierSession() {
        root = this;
        assignment = null;
        anchors = new Anchors();
        var config = FabricLoader.getInstance().getConfigDir();
        directory = AtelierPaths.configuration(config);
        previousDirectory = AtelierPaths.legacy(config);
        legacyDirectory = AtelierPaths.legacyConfiguration(directory, previousDirectory);
        runtimeDirectory = directory.resolve("runtime");
        presets = new PlacementPresets(directory.resolve("placement.toml"),
                legacyDirectory.resolve("placement-rules.json"));
        workspace = new Workspace(directory, legacyDirectory);
        conversations = new Conversations(this);
        results = new WorkResults(this);
        team = new Team(this);
        anchors.onRemove(id -> conversations.all().forEach(s -> s.results.removed(id)));
        anchors.onOutlineChange(() -> outlinesPending = true);
        anchors.onDowngrade((id, permission) -> {
            var family = anchors.family(id);
            var affected = conversations.all().stream()
                    .filter(s -> s.results.owns(id) || family.stream().anyMatch(a -> s.results.owns(a.id())))
                    .toList();
            for (var session : affected) {
                session.interrupt(true, permission);
            }
        });
    }

    AtelierSession(AtelierSession parent, Team.Agent assignment) {
        root = parent.root;
        directory = root.directory;
        previousDirectory = root.previousDirectory;
        legacyDirectory = root.legacyDirectory;
        runtimeDirectory = root.runtimeDirectory;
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

    public boolean usesDefaultTitle() {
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
                || !constructionPaused && tasks.running()) {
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
            if (next.assignment == null && next.planProvider() != null) {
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
        for (var site : parkedSites.values()) {
            site.results().reset();
        }
        parkedSites.clear();
        results.leave();
        link.disconnect();
    }

    boolean hasSelectionResult(boolean unresolvedOnly) {
        return hasSelectionResult(unresolvedOnly, null);
    }

    private boolean hasSelectionResult(boolean unresolvedOnly, String dimension) {
        for (var anchor : anchors.managed()) {
            if (dimension == null || dimension.equals(anchor.dimension())) {
                var outcome = anchors.outcome(anchor, this);
                if (outcome != null && (!unresolvedOnly || outcome.unresolved())) {
                    return true;
                }
            }
        }
        return false;
    }

    boolean hasParkedSelectionWork() {
        return parkedSites.values().stream().anyMatch(site -> site.results().claimed() || site.review() != null);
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
            designProgress++;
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
        if (reason.contains("-32601")) {
            return;
        }

        if (state.equals("declined") || reason.contains("approv") || reason.contains("denied")) {
            event(I18n.get("atelier.tool.failed", name), 0, 0, "tool:approval");
        }
    }

    private final ServerLink link = new ServerLink(() -> scope);
    private Design design = new Design(this);

    public Design design() {
        return design;
    }

    public WorkResults results() {
        return results;
    }

    public WorkResults results(Anchors.Anchor target) {
        var site = parkedSites.get(target.dimension());
        return site == null ? results : site.results();
    }

    private final PictureTools pictures = new PictureTools(link);
    private final Set<CompletableFuture<JsonObject>> cameraSaves = new HashSet<>();
    private final TaskPlan tasks = new TaskPlan();

    public TaskPlan tasks() {
        return tasks;
    }

    private final Mailbox mailbox = new Mailbox();
    private long pendingRecheck;
    private final List<Line> lines = new ArrayList<>();
    private CodexLines codexLines = new CodexLines();
    private List<Line> visible;
    private final LinkedHashMap<Long, Line> outbox = new LinkedHashMap<>();
    private final Set<Long> channelReceipts = new HashSet<>();
    // Only uncertain deliveries need a transcript index for a later confirmation.
    private final Map<Long, Integer> pendingLines = new HashMap<>();

    public List<Line> queued() {
        return List.copyOf(outbox.values());
    }

    // A line can remain in the outbox while its delivery receipt is in flight.
    private QueueEdit queueEdit;

    public QueueEdit editQueued(boolean newest) {
        if (!ready() || outbox.isEmpty() || queueEdit != null) {
            return null;
        }
        var entries = (newest ? outbox.reversed() : outbox).entrySet().iterator();
        while (entries.hasNext()) {
            var entry = entries.next();
            long id = entry.getKey();
            if (!mailbox.withdraw(id) && (loop == null || !loop.withdraw(id))) {
                continue;
            }
            // Re-submission is new input. Never transfer a work marker, destination or instruction grant.
            var original = entry.getValue();
            entries.remove();
            points.remove(original);
            resumeMessages.remove(id);
            queueEdit = new QueueEdit(original);
            if (assignment == null) {
                conversations.checkpoint();
            }
            return queueEdit;
        }
        return null;
    }

    private void preserveQueueEdit() {
        var edit = queueEdit;
        if (edit == null) {
            return;
        }
        queueEdit = null;
        boolean recovered = draft.isBlank() && !edit.text.isBlank();
        if (recovered) {
            draft = edit.text;
        }
        append(edit.unsent(recovered));
    }

    public final class QueueEdit {
        private final Line original;
        private final BooleanSupplier current = rewindSession();
        private String text;

        private QueueEdit(Line original) {
            this.original = original;
            text = original.text();
        }

        public boolean active() {
            return queueEdit == this && ready() && current.getAsBoolean();
        }

        public String text() {
            return text;
        }

        public void text(String value) {
            text = value;
        }

        public boolean valid() {
            return validInput(text);
        }

        private Line unsent(boolean recovered) {
            String retained = recovered || text.isBlank() ? original.text() : text;
            return new Line(original.author(), retained, "atelier.undelivered", true);
        }

        public boolean finish(boolean submit) {
            if (queueEdit != this || submit && (!active() || !valid())) {
                return false;
            }
            if (submit) {
                return send(text, this);
            }
            queueEdit = null;
            append(unsent(false));
            if (assignment == null) {
                conversations.checkpoint();
            }
            return true;
        }
    }

    private final Path directory;
    private final Path previousDirectory;
    private final Path legacyDirectory;
    private final Path runtimeDirectory;
    private ClientLevel world;
    private ClientPacketListener gameConnection;
    private LocalBridge bridge;
    private McpServer.Peer activePeer;
    private final ExternalInput externalInput = new ExternalInput();
    private HttpMcp http;
    private McpServer.Peer httpPeer;
    private final Map<McpServer.Peer, AtelierSession> httpOwners = new IdentityHashMap<>();

    boolean availableHttpSlot() {
        return !connecting && subscriptionRestore == null && api == null && codex == null && !claudeChannel
                && activePeer == null && httpPeer == null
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
    private Peer retryChannel;
    private volatile boolean codexCatalog;
    private CodexSocket socket;
    private CodexChat codex;
    private String codexInput;
    private long codexInputGrant;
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

    public ApiProfile liveApiProfile() {
        var direct = chatApi();
        return direct == null ? null : direct.profile();
    }

    public ApiProfile pendingApiProfile() {
        return conversations.changingEndpoint(this) ? root.appliedApi : pendingApi;
    }

    public boolean apiInFlight() {
        return busy() || restoring || !outbox.isEmpty() || mailbox.executing() || team.working() || design.locked()
                || !constructionPaused
                        && (waitingForPlayer() || design.reviewing() || results.active() || tasks.running()
                                || pendingRecheck != 0);
    }

    public void applyApi(ApiProfile profile) {
        if (this != root || !inToolWorld()) {
            throw new IllegalStateException("No world");
        }
        if (chatApi() == null) {
            connectApi(profile.connect());
            appliedApi = profile;
            return;
        }

        var previous = apiProfile();
        conversations.syncInitial();
        conversations.switchApi(profile.providerKey());
        appliedApi = profile;
        for (var session : conversations.clients()) {
            var current = session.liveApiProfile();
            if (session.assignment == null && current != null) {
                var local = (session.pendingApi != null ? session.pendingApi : current).options();
                session.pendingApi = profile;
                var defaults = previous.options();
                if (profile.providerKey().equals(current.providerKey())
                        && current.providerKey().equals(previous.providerKey())
                        && (!local.model().equals(defaults.model()) || !local.effort().equals(defaults.effort()))
                        && profile.options().levels().contains(local.effort())) {
                    session.pendingApi = new ApiProfile(profile.endpoint(), profile.key(),
                            profile.options().withModel(local.model(), local.effort()));
                }

                session.updateApi(false);
            }
        }
    }

    // New chats use the latest settings immediately. A child always forks its lead's live provider.
    // Keep the previous transcript readable until the player starts work at a different endpoint.
    private boolean updateApi(boolean sending) {
        if (assignment != null || chatApi() == null) {
            return true;
        }
        boolean separate = conversations.changingEndpoint(this);
        if (apiInFlight()) {
            return !sending || pendingApiProfile() == null;
        }
        if (separate && !sending) {
            return true;
        }

        var next = pendingApi;
        if (separate) {
            if (!conversations.archiveBeforeSwitch(this)) {
                return false;
            }

            loop.interrupt();
            String retainedDraft = draft;
            boolean paused = constructionPaused;
            clearConversation();
            draft = retainedDraft;
            constructionPaused = paused;
            destination = displayDestination = UUID.randomUUID().toString();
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
    private SubscriptionRestore subscriptionRestore;
    private SubscriptionRestoreSource subscriptionSource = DEFAULT_SUBSCRIPTION_SOURCE;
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
    private boolean constructionPaused;
    private SelectionStop selectionStop;
    private long lastPlayerInput;
    private long stoppedThrough;
    private boolean externalConversation;
    private boolean detachedExternalStop;
    private final Set<Long> continuations = new HashSet<>();
    private final Map<Long, Consumer<CodexChat.Delivery>> teamReceipts = new HashMap<>();
    private final Set<Long> apiReceipts = new HashSet<>();
    private final Map<Long, VerificationContinuation> verificationContinuations = new HashMap<>();

    private enum InstructionScope {
        WORLD,
        ISOLATED
    }

    private final Map<Long, InstructionScope> resumeMessages = new HashMap<>();
    private long trialGrant = -1;
    private long stopSequence;
    private String stopNotice = "";
    private JsonObject lastStop;
    private long emptyRewindAuthorization = -1;
    private String draft = "";
    private String notice = "";
    private String historyAction;

    public Workspace workspace() {
        return workspace;
    }

    public boolean connecting() {
        return connecting || subscriptionRestore != null || recovery.pending();
    }

    public boolean ready() {
        if (world == null || connecting || subscriptionRestore != null) {
            return false;
        }
        if (api != null) {
            return assignment == null || usageAllowed();
        }

        return usageAllowed() && (codex != null || (bridge != null || httpPeer != null)
                && (activePeer != null && activePeer.isOpen() || claudeChannel && bridge.uniqueChannel() != null));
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
        if (root.accessPending && (connecting() || codex != null || localMcp())) {
            return "atelier.access_failed";
        }
        if (subscriptionRestore != null) {
            return "atelier.subscription.loading_models";
        }
        if (connecting()) {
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

    public boolean awaitingStopConfirmation() {
        return lastStop != null && !"confirmed".equals(Values.text(lastStop, "state", ""));
    }

    public String activityLabel() {
        if (awaitingStopConfirmation()) {
            // Receipt counts belong in status details, not in the chat activity row.
            return "unconfirmed".equals(Values.text(lastStop, "state", "")) ? I18n.get("atelier.unknown") : stopNotice;
        }
        if (team.question() != null) {
            return runState().label();
        }
        if (design.ready()) {
            return RunState.REVIEW.label();
        }

        if (nextApiStartsFresh()) {
            return I18n.get("atelier.api.fresh");
        }
        boolean rewoundToEmpty = emptyRewindAuthorization == authorization && outcome == RunState.IDLE
                && lines.isEmpty();
        if (!notice.isEmpty()) {
            return notice;
        }
        if (constructionPaused) {
            // A rewind can empty the transcript without lifting the construction pause.
            if (rewoundToEmpty && outbox.isEmpty() && pendingLines.isEmpty() && !stoppable() && !design.hasDraft()
                    && !results.active() && tasks.steps().isEmpty() && !tasks.hasUnverified()
                    && siteReadable() && selectionReady()
                    && (lastStop == null || !Values.flag(lastStop, "receiptIncomplete", false)
                            && lastStop.getAsJsonArray("actions").isEmpty()
                            && lastStop.get("cancelledPlans").getAsInt() == 0)) {
                return "";
            }
            return outcome == RunState.INTERRUPTED ? outcome.label() : I18n.get("atelier.paused");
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

        var retry = loop == null ? null : loop.retry();
        if (retry != null) {
            long seconds = Math.max(0, retry.nextAttempt().getEpochSecond() - java.time.Instant.now().getEpochSecond());
            return I18n.get("atelier.connection.retry_status", retry.round(), retry.attempt(), seconds, retry.reason());
        }
        if (busy()) {
            return I18n.get(codex != null && codex.compacting() ? "atelier.compacting" : "atelier.thinking");
        }
        return "";
    }

    public Anchors anchors() {
        return anchors;
    }

    public String selectionReferenceProblem(Anchors.Anchor target) {
        if (conversations.active() != this || conversations.removed(this) || !ready()
                || !inToolWorld() || target == null || anchors.find(target.id()) != target || !anchors.here(target)) {
            return "atelier.insert.unavailable";
        }
        if (!siteReadable() || !selectionReady() || anchors.hidden(target.bounds())) {
            return "atelier.insert.restricted";
        }
        return null;
    }

    public ServerLink link() {
        return link;
    }

    public Path configDirectory() {
        return directory;
    }

    public Path legacyDirectory() {
        return legacyDirectory;
    }

    public Path descriptor() {
        return runtimeDirectory.resolve(this == root ? "bridge.json" : "bridge-" + scope + ".json");
    }

    public Path hookDescriptor() {
        return http() == null ? descriptor() : root.descriptor();
    }

    boolean returnFromVisit(ClientLevel level) {
        if (level == null || world == null || !world.dimension().equals(level.dimension()) || !visiting) {
            return false;
        }
        visiting = false;
        AtelierClient.returned(world);
        for (var session : conversations.clients()) {
            if (session.world != null && session.world.dimension().equals(level.dimension())) {
                session.world = level;
                session.link.returned(level);
            }
        }

        syncAccess();
        return true;
    }

    private boolean viewOutlines;
    private boolean usageAllowed;
    private boolean accessPending = true;
    private long accessGeneration;
    private JsonObject capabilities = new JsonObject();
    private RestoreSelection waitingToAttach;
    private boolean startupConnectionSuppressed;

    public boolean usageAllowed() {
        return root.usageAllowed && !root.accessPending;
    }

    public String externalAccessProblem() {
        return usageAllowed()
                ? null
                : I18n.get(root.accessPending ? "atelier.access_failed" : "atelier.access.revoked");
    }

    private JsonObject accessError() {
        var reply = Values.error(externalAccessProblem());
        reply.addProperty("code", root.accessPending ? "access_pending" : "access_revoked");
        return content(reply);
    }

    boolean siteReadable() {
        var read = root.capabilities.getAsJsonObject("readWorld");
        return usageAllowed() && (read == null || Values.flag(read, "allowed", false));
    }

    boolean canViewOutlines() {
        return !root.accessPending && root.viewOutlines;
    }

    boolean selectionReady() {
        return root.access.isDone() && !root.access.isCompletedExceptionally();
    }

    boolean reviewAccessible() {
        return inToolWorld() && siteReadable() && selectionReady();
    }

    long accessGeneration() {
        return root.accessGeneration;
    }

    int privacyVersion() {
        return root.privacyVersion;
    }

    long teamRequestLease() {
        return mailbox.executing() && !constructionPaused && ready() && inToolWorld() ? generation : -1;
    }

    boolean usage(JsonObject status) {
        long serial = status.get("accessGeneration").getAsLong();
        if (serial >= accessGeneration) {
            viewOutlines = Values.flag(status, "viewOutlines", false);
        }
        return usage(status.get("usageAllowed").getAsBoolean(), Values.flag(status, "accessPending", false),
                serial, status.getAsJsonObject("capabilities"));
    }

    void usage(boolean allowed, long serial) {
        usage(allowed, false, serial, capabilities);
    }

    private boolean usage(boolean allowed, boolean pending, long serial, JsonObject operations) {
        if (serial < accessGeneration) {
            return false;
        }

        boolean readable = siteReadable();
        var priorRead = capabilities.getAsJsonObject("readWorld");
        boolean wasAllowed = usageAllowed();
        boolean revoked = usageAllowed && !allowed && !pending;
        boolean generationChanged = accessGeneration != serial;
        if (!pending) {
            usageAllowed = allowed;
        }
        accessPending = pending;
        accessGeneration = serial;
        if (operations != null) {
            capabilities = operations;
        }

        boolean lostUsage = wasAllowed && !usageAllowed();
        boolean lostRead = readable && !siteReadable();
        var read = capabilities.getAsJsonObject("readWorld");
        boolean readWasPending = priorRead != null && "access_pending".equals(Values.text(priorRead, "reason", ""));
        boolean readRevoked = (lostRead || readWasPending) && !pending && read != null
                && !Values.flag(read, "allowed", false) && !"access_pending".equals(Values.text(read, "reason", ""));
        boolean suspend = lostUsage || lostRead;
        boolean invalidate = generationChanged || suspend || readRevoked;
        if (lostUsage) {
            anchors.cancelDrag();
        }
        if (invalidate && subscriptionRestore != null) {
            waitingToAttach = subscriptionRestore.selection();
            cancelSubscriptionRestore();
        }
        if (revoked) {
            waitingToAttach = null;
        } else if (!startupConnectionSuppressed && !wasAllowed && usageAllowed()
                && workspace.selectedMode() == Mode.CODEX && !connected()) {
            waitingToAttach = new RestoreSelection(Mode.CODEX, workspace.selectedProvider());
        }
        for (var session : conversations.clients()) {
            if (session.assignment == null && (suspend || revoked || readRevoked) && session.hasWorkContext()) {
                session.suspendForAccess(revoked, readRevoked);
            }
            if ((revoked || readRevoked) && session.lastStop != null) {
                session.redactStop();
            }
            if (invalidate) {
                session.link.accessChanged();
            }
        }
        if (revoked) {
            conversations.codex.close();
        } else if ((!wasAllowed && usageAllowed() || !readable && siteReadable()) && hasSyncedAccess) {
            syncAccess();
            if (!readable && siteReadable()) {
                for (var session : conversations.clients()) {
                    if (session.assignment == null) {
                        session.design.resumeProjection();
                    }
                }
            }
        }
        return invalidate;
    }

    private boolean hasWorkContext() {
        return connected() || connecting() || stoppable() || results.active() || design.hasDraft()
                || !parkedSites.isEmpty();
    }

    private void suspendForAccess(boolean revoked, boolean readRevoked) {
        authorization++;
        selectionStop = null;
        constructionPaused = true;
        invalidateInstructions();
        preserveQueueEdit();
        cancelRecheck();
        cancelContinuations();
        discard(destination);
        externalInput.stop(System.currentTimeMillis());
        link.cancelWaits();
        overlays.clear();
        pictures.clear();
        cancelCameraSaves();
        resetNativeRequests();
        team.cancel();
        teamReceipts.clear();
        apiReceipts.clear();
        if (revoked || readRevoked) {
            tasks.pause("access");
        }
        results.lostConnection();
        readbacksPending = !revoked && !readRevoked;
        if (loop != null) {
            loop.interrupt();
            List.copyOf(outbox.keySet()).forEach(this::discard);
            // A text-only turn must not receive tool output from the previous read lease.
            startApiLoop(++generation);
        } else if (revoked && (connected() || connecting)) {
            disconnect(false);
        } else if (codex != null) {
            codex.interrupt();
        }
        if (outcome == RunState.WORKING) {
            finishRun(false);
        }
        if (revoked) {
            recovery.reset();
            event(I18n.get("atelier.access.revoked"), 0, 0);
        }
        if (revoked || readRevoked) {
            parkedSites.replaceAll((dimension, site) -> {
                site.results().reset();
                if (site.review() != null) {
                    site.review().reset();
                }
                return new SiteProgress(site.results(), null, null, null);
            });
            design.reset();
            results.reset();
        }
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
        if (level == null || world == level) {
            return;
        }

        var connection = Minecraft.getInstance().getConnection();
        if (gameConnection != null && gameConnection != connection) {
            leave();
        }

        boolean newGame = world == null;
        if (!newGame) {
            if (subscriptionRestore != null) {
                waitingToAttach = subscriptionRestore.selection();
                cancelSubscriptionRestore();
            }
            boolean changedDimension = !world.dimension().equals(level.dimension());
            conversations.checkpoint();
            for (var session : conversations.clients()) {
                if (session.assignment == null) {
                    if (session.hasWorkContext()) {
                        session.suspendForAccess(false, false);
                        if (changedDimension) {
                            session.restoreSiteChat();
                        }
                    }
                    session.switchSite(level);
                }
            }
        }
        clearReceiptStatus();
        world = level;
        anchors.enter(level.dimension().identifier().toString(), this::syncAccess);
        masksPending = true;
        access = new CompletableFuture<>();
        if (newGame) {
            startupConnectionSuppressed = false;
            openingWorld = true;
            gameConnection = connection;
        }
    }

    private void restoreSiteChat() {
        if (loop != null) {
            var messages = lines.stream().filter(line -> !line.event() && line.delivered() && archivable(line))
                    .map(line -> new Message(line.author(), line.text(), line.player())).toList();
            loop.restore(messages, List.of());
        }
    }

    private boolean openingWorld;
    private final Map<String, SiteProgress> parkedSites = new HashMap<>();

    private record SiteProgress(WorkResults results, Design review, JsonObject stopped, String historyAction) {
    }

    private void switchSite(ClientLevel level) {
        if (world == null) {
            world = level;
            return;
        }

        link.disconnect();
        selectionStop = null;
        stopSequence++;
        String prior = world.dimension().identifier().toString();
        String next = level.dimension().identifier().toString();
        var review = design.interruptReview() == null ? null : design;
        if (review == null) {
            design.reset();
        } else {
            review.renderer(null);
        }
        if (results.active() || review != null || lastStop != null || historyAction != null
                || hasSelectionResult(false, prior)) {
            parkedSites.put(prior, new SiteProgress(results, review, lastStop, historyAction));
        }
        workspace.notices().remove(this, false);

        // Old receipts only become readable again in their own dimension, under a new read lease.
        var saved = parkedSites.remove(next);
        results = saved == null ? new WorkResults(this) : saved.results();
        design = saved == null || saved.review() == null ? new Design(this) : saved.review();
        design.renderer(root.renderer);
        lastStop = saved == null ? null : saved.stopped();
        stopNotice = lastStop == null ? "" : I18n.get("atelier.unknown");
        historyAction = saved == null ? null : saved.historyAction();
        readbacksPending = saved != null;
        world = level;
    }

    private CompletableFuture<Void> access = CompletableFuture.completedFuture(null);
    private boolean masksPending;
    private int privacyVersion;
    private boolean hasSyncedAccess;
    private boolean outlinesPending;
    private boolean loadingSelections;
    private List<BlockBox> lastPrivate = List.of();
    private CompletableFuture<Void> selectionWrites = CompletableFuture.completedFuture(null);
    private CompletableFuture<Void> accessWrite;

    private final Map<String, JsonObject> confirmedSelections = new HashMap<>();
    private final Map<String, JsonObject> unconfirmedSelections = new HashMap<>();
    private final Set<String> managedOnly = new HashSet<>();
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
        Consumer<JsonObject> filter = snapshot -> {
            anchors.redact(snapshot);
            snapshot.remove("siteChange");
        };
        for (var item : conversations.clients()) {
            item.pictures.clear();
            item.cancelCameraSaves();
            item.cancelRecheck();
            item.cancelContinuations();
            item.results.redactHidden();
            if (item.lastStop != null && Values.flag(item.lastStop, "receiptIncomplete", false)) {
                removeStopCursor(item.lastStop);
            }
            item.mailbox.redact(filter);
            if (item.loop != null) {
                item.loop.redact(filter);
            }
        }
    }

    CompletableFuture<Void> accessReady() {
        return root.access;
    }

    private void syncAccess() {
        hasSyncedAccess = true;
        if (world == null || masksPending || loadingSelections
                || !confirmedSelections.containsKey(selectionDimension())) {
            return;
        }
        access = publishSelections(false);
        accessWrite = access;
    }

    private String selectionDimension() {
        return world.dimension().identifier().toString();
    }

    private CompletableFuture<Void> publishSelections(boolean outlinesOnly) {
        outlinesPending = false;
        if (!outlinesOnly) {
            var hidden = anchors.privateAreas();
            if (!lastPrivate.equals(hidden)) {
                privacyVersion++;
                lastPrivate = hidden;
                redactAll();
            }
        }

        var dimensions = new HashSet<>(syncedDimensions);
        dimensions.addAll(unconfirmedSelections.keySet());
        dimensions.add(selectionDimension());
        anchors.managed().forEach(a -> dimensions.add(a.dimension()));
        var updates = new ArrayList<JsonObject>();
        for (String dimension : dimensions) {
            if (confirmedSelections.containsKey(dimension)) {
                updates.add(outlinesOnly ? anchors.temporaryOutlines(dimension) : anchors.restrictions(dimension));
            }
        }

        // A second gesture can finish before the first reply. Compare with the last acknowledged
        // snapshot at send time, not with the optimistic local state when the gesture began.
        var connection = gameConnection;
        var request = selectionWrites.handle((done, error) -> null).thenCompose(ignored -> {
            if (connection != gameConnection || connection != Minecraft.getInstance().getConnection()) {
                throw new IllegalStateException("Changed selection connection");
            }
            var pending = new ArrayList<CompletableFuture<Void>>();
            for (var update : updates) {
                String dimension = Values.required(update, "dimension");
                if (outlinesOnly) {
                    // A temporary geometry edit cannot replace an independent mask or persistent snapshot.
                    if (!update.getAsJsonObject("outlines").isEmpty() || syncedDimensions.contains(dimension)) {
                        syncedDimensions.add(dimension);
                        pending.add(AtelierClient.ADMIN.call("selection_outlines", update).thenAccept(reply -> {
                            if (!Values.flag(reply, "applied", false) || connection != gameConnection) {
                                throw new IllegalStateException("Server did not acknowledge selection outlines");
                            }
                        }));
                    }
                } else if (unconfirmedSelections.containsKey(dimension)) {
                    // A lost acknowledgement can hide a successful save, including the inverse of this edit.
                    pending.add(selectionSnapshot(dimension).thenCompose(answer -> {
                        checkUnconfirmed(dimension, answer.getAsJsonObject("persistent"));
                        return sendSelections(connection, dimension, update);
                    }));
                } else {
                    pending.add(sendSelections(connection, dimension, update));
                }
            }
            return CompletableFuture.allOf(pending.toArray(CompletableFuture[]::new));
        });
        selectionWrites = request;
        request.whenComplete((ignored, failure) -> {
            if (request == selectionWrites && failure != null && connection == gameConnection) {
                if (outlinesOnly) {
                    setNotice(I18n.get("atelier.peer_outlines.failed"));
                } else {
                    selectionFailure();
                }
            }
        });
        return request;
    }

    private CompletableFuture<Void> sendSelections(ClientPacketListener connection, String dimension,
            JsonObject update) {
        var next = update.getAsJsonObject("persistent");
        var before = confirmedSelections.get(dimension);
        boolean saved = !next.equals(before);
        if (saved) {
            update.add("expected", before);
            unconfirmedSelections.put(dimension, next);
        } else {
            update.remove("persistent");
        }
        if (!AtelierClient.outlines().supported()) {
            update.remove("outlines");
        }
        boolean active = !next.isEmpty() || !update.getAsJsonArray("private").isEmpty()
                || !update.getAsJsonArray("ai_private").isEmpty()
                || !update.getAsJsonArray("read_only").isEmpty()
                || !update.getAsJsonArray("ai_read_only").isEmpty()
                || update.get("outlines") instanceof JsonObject outlines && !outlines.isEmpty();
        if (!active && !saved && !syncedDimensions.contains(dimension)) {
            return CompletableFuture.completedFuture(null);
        }
        if (active) {
            syncedDimensions.add(dimension);
        }
        return AtelierClient.ADMIN.call("selection_access", update).thenAccept(reply -> {
            if (!Values.flag(reply, "applied", false) || connection != gameConnection) {
                throw new IllegalStateException("Server did not acknowledge selection permissions");
            }
            if (saved) {
                confirmSelections(dimension, next);
                unconfirmedSelections.remove(dimension);
            }
            if (!active) {
                syncedDimensions.remove(dimension);
            }
        });
    }

    private void confirmSelections(String dimension, JsonObject saved) {
        confirmedSelections.put(dimension, saved);
        if (receiptStatus != null && receiptStatus.dimension.equals(dimension)) {
            clearReceiptStatus();
        }
    }

    private void checkUnconfirmed(String dimension, JsonObject saved) {
        var attempted = unconfirmedSelections.get(dimension);
        if (attempted == null) {
            return;
        }
        if (!saved.equals(attempted) && !saved.equals(confirmedSelections.get(dimension))) {
            throw new IllegalStateException("Persistent selections changed during confirmation");
        }
        confirmSelections(dimension, saved);
        unconfirmedSelections.remove(dimension);
    }

    private CompletableFuture<JsonObject> selectionSnapshot(String dimension) {
        var request = new JsonObject();
        request.addProperty("dimension", dimension);
        request.addProperty("persistent", true);
        var connection = gameConnection;
        return AtelierClient.ADMIN.call("selection_masks", request).thenApply(reply -> {
            if (connection != gameConnection || connection != Minecraft.getInstance().getConnection()
                    || !dimension.equals(Values.text(reply, "dimension", ""))
                    || !(reply.get("persistent") instanceof JsonObject)) {
                throw new IllegalStateException("Could not verify persistent selections");
            }
            return reply;
        });
    }

    CompletableFuture<Void> loadManagedSelections(JsonArray dimensions) {
        var level = world;
        var waiting = access;
        // A list may verify a lost write, but must neither replay it nor bypass a failed world load.
        var ready = waiting == accessWrite ? waiting.handle((done, error) -> null) : waiting;
        return ready.thenCompose(ignored -> {
            if (world != level || waiting != access) {
                throw new IllegalStateException("Changed management world");
            }
            var pending = new ArrayList<CompletableFuture<Void>>();
            for (String dimension : unconfirmedSelections.keySet()) {
                pending.add(selectionSnapshot(dimension).thenAccept(answer -> {
                    var saved = answer.getAsJsonObject("persistent");
                    if (world != level || waiting != access
                            || !saved.equals(anchors.restrictions(dimension).get("persistent"))) {
                        throw new IllegalStateException("Unconfirmed managed selections");
                    }
                    checkUnconfirmed(dimension, saved);
                }));
            }
            for (var item : dimensions) {
                String dimension = item.getAsString();
                if (confirmedSelections.containsKey(dimension)) {
                    continue;
                }
                pending.add(selectionSnapshot(dimension).thenAccept(answer -> {
                    if (world != level || waiting != access) {
                        throw new IllegalStateException("Changed management world");
                    }
                    if (confirmedSelections.containsKey(dimension)) {
                        return;
                    }
                    int edge = Level.MAX_LEVEL_SIZE;
                    var bounds = BlockBox.of(new BlockPos(-edge, answer.get("minY").getAsInt(), -edge),
                            new BlockPos(edge - 1, answer.get("maxY").getAsInt(), edge - 1));
                    var saved = answer.getAsJsonObject("persistent");
                    anchors.restorePersistent(saved, dimension, bounds::contains);
                    confirmSelections(dimension, saved);
                    // Include even a deletion of the last row. Stashes still wait for the first actual visit.
                    syncedDimensions.add(dimension);
                    managedOnly.add(dimension);
                }));
            }
            return CompletableFuture.allOf(pending.toArray(CompletableFuture[]::new));
        });
    }

    private void selectionFailure() {
        String message = I18n.get("atelier.access_failed");
        setNotice(message);
        if (Minecraft.getInstance().player != null) {
            results.notify("failed", message);
        }
    }

    public void leave() {
        visiting = false;
        viewOutlines = false;
        usageAllowed = false;
        accessPending = true;
        accessGeneration = 0;
        capabilities = new JsonObject();
        waitingToAttach = null;
        openingWorld = false;
        gameConnection = null;
        clearReceiptWorld();
        anchors.leave();
        results.leave();
        hasSyncedAccess = false;
        outlinesPending = false;
        confirmedSelections.clear();
        unconfirmedSelections.clear();
        managedOnly.clear();
        syncedDimensions.clear();
        selectionWrites = CompletableFuture.completedFuture(null);
        accessWrite = null;
        loadingSelections = false;
        lastPrivate = List.of();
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
        conversations.leave();

        link.disconnect();
        access = CompletableFuture.completedFuture(null);
        clearConversation();
        detachedExternalStop = false;
    }

    private void resetScope() {
        overlays.clearSymmetry();
        restoring = false;
        stopSequence++;
        link.clearStopObservation();
        readbacksPending = false;
        parkedSites.clear();
        pictures.clear();
        cancelCameraSaves();
        team.reset();
        design.reset();
        design.automatic(false);
        tasks.restore(List.of());
        remindedStep = null;
        designProgress = remindedDesign = remindedVerifications = 0;
        results.leave();
        continuations.clear();
        verificationContinuations.clear();
        setNotice("");
        stopNotice = "";
        lastStop = null;
        selectionStop = null;
        emptyRewindAuthorization = -1;
        historyAction = null;
        teamReceipts.clear();
        apiReceipts.clear();
        channelReceipts.clear();
        scope = UUID.randomUUID().toString();
        hadClaims = false;
        externalConversation = false;
        trialGrant = -1;
        constructionPaused = false;
        invalidateInstructions();
        externalInput.clear();
    }

    void clearConversation() {
        // A provider change may archive this scope before the next external host connects.
        if (this == root && world != null && externalConversation && constructionPaused) {
            detachedExternalStop = true;
        }
        resetScope();
        title = null;
        savedModel = new Workspace.Defaults("", "");
        savedTier = "";
        bridgeId = null;
        throughTurn = "";
        threadBinding = null;
        threadEndpoint = null;
        retryThread = "";
        mailbox.clear();
        queueEdit = null;
        outbox.clear();
        outcome = RunState.IDLE;
        pendingLines.clear();
        lastThread = "";
        displayDestination = null;
        codexViews.clear();
        points.clear();
        lines.clear();
        codexLines = new CodexLines();
        visible = null;
        draft = "";
    }

    public void connectMcp() throws IOException {
        connectMcp(false);
    }

    public void connectMcp(boolean channel) throws IOException {
        if (localMcp() && claudeChannel == channel) {
            return;
        }
        // A stopped external host cannot resume by changing transports, even after an explicit disconnect.
        boolean keepStop = detachedExternalStop || externalConversation && constructionPaused;
        openBridge(channel, descriptor(), false);
        selectDestination(UUID.randomUUID().toString());
        externalConversation = true;
        String freshScope = scope;
        if (this == root) {
            conversations.attached(activeMode().name(), "", false);
            detachedExternalStop = false;
        }
        // A restored conversation owns its saved stop, even when it takes over the root.
        if (keepStop && freshScope.equals(scope)) {
            constructionPaused = true;
            externalInput.stop(System.currentTimeMillis());
        }
    }

    private void openBridge(boolean channel, Path file, boolean sync) throws IOException {
        var denied = externalAccessProblem();
        if (denied != null) {
            throw new IOException(denied);
        }
        if (world == null || world != AtelierClient.workLevel()) {
            throw new IOException("No world");
        }

        disconnect(!sync, sync && recovery.failure() != null);
        if (!sync && this == root && !conversations.prepareConnection((channel ? Mode.CLAUDE : Mode.MCP).name())) {
            throw new IOException("Could not preserve the previous conversation");
        }
        long session = ++generation;
        codexCatalog = sync;
        var client = Minecraft.getInstance();
        bridge = LocalBridge.open(file,
                (peer, line) -> line.startsWith("#prompt ")
                        ? CompletableFuture.supplyAsync(
                                () -> promptReceipt(session, line), client)
                        : bridgeRequest(session, peer, channel, line),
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
        if (session != generation || !siteReadable() || !selectionReady() || !localMcp()
                || !line.matches("#prompt [a-zA-Z0-9_:-]{1,160} [0-9]{13}")) {
            return "-";
        }

        var parts = line.split(" ");
        if (httpPeer != null || http() != null || !externalInput.matches(parts[1])) {
            return "UNAVAILABLE";
        }

        return externalInput.observe(parts[1], Long.parseLong(parts[2]), System.currentTimeMillis()).name();
    }

    public HttpMcp http() {
        return root.http;
    }

    public void startHttp(HttpMcp.Settings settings) throws IOException {
        if (activeMode() != Mode.MCP || http != null) {
            return;
        }
        var denied = externalAccessProblem();
        if (denied != null) {
            throw new IOException(denied);
        }

        long session = generation;
        var client = Minecraft.getInstance();
        http = new HttpMcp(settings, peer -> new McpServer(() -> bridgeTools(false, true),
                (tool, args, caller) -> CompletableFuture.completedFuture(peer).thenComposeAsync(current -> {
                    if (!peer.isOpen() || session != generation || http == null || !inToolWorld()) {
                        return CompletableFuture.completedFuture(error("Connection closed."));
                    }
                    if (!usageAllowed()) {
                        return CompletableFuture.completedFuture(accessError());
                    }

                    var target = httpOwners.get(peer);
                    return target == null
                            ? CompletableFuture.completedFuture(error("This connection is waiting for player binding."))
                            : target.call(target.generation, peer, tool, args, caller);
                }, client), false, "atelier_message"), peer -> client.execute(() -> {
                    var target = httpOwners.remove(peer);
                    if (target != null && target.httpPeer == peer) {
                        target.peerDisconnected(target.generation, peer);
                        target.httpPeer = null;
                    }
                }));
    }

    boolean awaitingHttpRebind() {
        return api == null && codex == null && !connecting() && !claudeChannel && httpPeer == null
                && activePeer == null;
    }

    boolean canResumeHttp(AtelierSession target) {
        return pendingHttpPeer(target) != null;
    }

    private McpServer.Peer pendingHttpPeer(AtelierSession target) {
        if (this != root || http == null || !usageAllowed() || !selectionReady() || !inToolWorld()
                || (target == null
                        ? !anchors.hasSelection()
                        : !http.settings().authenticate() || !conversations.httpHistory(target))) {
            return null;
        }

        var pending = http.pending();
        if (pending.size() != 1) {
            return null;
        }

        return pending.getFirst().peer();
    }

    void resumeHttp(AtelierSession target) {
        var peer = pendingHttpPeer(target);
        if (peer == null || !http.claim(peer)) {
            return;
        }

        var next = target == null
                ? conversations.httpSession()
                : conversations.httpSession(UUID.fromString(target.scope));
        if (next == null) {
            http.revoke(peer);
            return;
        }

        next.httpPeer = peer;
        next.activePeer = peer;
        next.externalConversation = true;
        next.destination = next.displayDestination = UUID.randomUUID().toString();
        next.mailbox.select(next.destination).forEach(message -> next.discard(message.id()));
        httpOwners.put(peer, next);
        conversations.checkpoint();
    }

    public void stopHttp() {
        if (http == null) {
            return;
        }

        var previous = http;
        http = null;
        previous.close();
    }

    private CompletableFuture<String> bridgeRequest(long session, Peer peer, boolean channel, String line) {
        if (channel || !codexCatalog) {
            return handleBridgeRequest(session, peer, channel, line, false, true);
        }

        // Read the live client model and policy without blocking the bridge or moving JSON-RPC work to the client.
        return CompletableFuture.supplyAsync(() -> generation == session ? bridgeVision() : null,
                Minecraft.getInstance()).thenComposeAsync(
                        images -> images == null
                                ? CompletableFuture.completedFuture(null)
                                : handleBridgeRequest(session, peer, channel, line, true, images));
    }

    private boolean bridgeVision() {
        var models = codex == null ? null : codex.models();
        var model = models == null ? null : models.current();
        return workspace.vision(Mode.CODEX, model);
    }

    private CompletableFuture<String> handleBridgeRequest(long session, Peer peer, boolean channel, String line,
            boolean managed, boolean images) {
        return new McpServer(() -> bridgeTools(managed, images),
                (tool, args, caller) -> call(session, peer, tool, args, caller),
                channel, "atelier_message").handle(line);
    }

    private JsonArray bridgeTools(boolean managed, boolean images) {
        var tools = managed ? ToolCatalog.managedTools(true, images) : ToolCatalog.tools(false);
        if (assignment != null) {
            assignment.role().scope(tools);
        }
        for (var entry : tools) {
            var tool = entry.getAsJsonObject();
            String name = tool.get("name").getAsString();
            if (name.equals("atelier_context") || name.equals("atelier_axiom")) {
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
        if (codex != null) {
            disconnectedCodex();
            return;
        }

        if (runState() == RunState.WORKING || !outbox.isEmpty() || results.active()) {
            suspendForModelLoss();
        } else {
            team.detachRequests(this);
            authorization++;
        }
        if (claudeChannel) {
            markChannelOutboxUnknown();
        }
        activePeer = null;
        selectionStop = null;
        externalInput.clear();
        externalInput.stop(System.currentTimeMillis());
        mailbox.finishTools();
        destination = UUID.randomUUID().toString();
        mailbox.select(destination);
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
        return connectCodex(endpoint, existing, jar, null, null);
    }

    private CompletableFuture<String> connectCodex(URI endpoint, String existing, Path jar, Chat branch,
            BooleanSupplier currentHistory) throws IOException {
        var denied = externalAccessProblem();
        if (denied != null) {
            throw new IOException(denied);
        }
        String providerKey = Conversations.codexKey(endpoint);
        if (branch == null && !existing.isBlank() && conversations.clients().stream()
                .anyMatch(other -> other != this && endpoint.equals(other.endpoint)
                        && existing.equals(other.connectedThread()))) {
            throw new IOException("This Codex thread already belongs to another conversation");
        }

        var recorded = branch != null ? branch : conversations.thread(providerKey, existing);
        boolean ownThread = branch == null && !existing.isBlank() && existing.equals(lastThread)
                && (endpoint.equals(threadEndpoint)
                        || recorded != null && scope.equals(recorded.scope().toString()));
        if (!ownThread) {
            recovery.reset();
        }

        this.endpoint = endpoint;
        this.launcher = jar;
        retryThread = existing;
        boolean shared = canAttach() && !existing.isBlank();

        // Resuming a thread must reuse the descriptor that its running MCP bridge already knows.
        var previousView = codexViews.get(codexDestination(endpoint, existing));
        var retained = ownThread && assignment == null ? snapshot() : recorded;
        boolean retainedScope = retained != null && (scope.equals(retained.scope().toString())
                || this == root && retained == recorded && !hasHistory());
        String checkpoint = retained == null ? "" : retained.throughTurn();
        var binding = retained == null || !existing.equals(retained.thread()) ? null : retained.binding();
        UUID descriptorId = shared
                ? null
                : previousView != null
                        ? previousView.bridgeId
                        : retained != null && retained.bridge() != null ? retained.bridge() : UUID.randomUUID();

        var file = descriptorId == null ? descriptor() : runtimeDirectory.resolve("codex-" + descriptorId + ".json");
        if (!shared) {
            openBridge(false, file, true);
        }

        connecting = true;
        probe = UUID.randomUUID().toString();
        String expected = probe;
        var expectedWorld = world;
        String expectedScope = scope;
        long expectedAuthorization = authorization;
        var selectedAtStart = conversations.active();

        var client = Minecraft.getInstance();
        long session = generation;
        var launch = CodexThreads.launcher(jar, file, !file.equals(descriptor()));
        boolean[] replacing = {false};

        var connected = conversations.codex.attach(endpoint, event -> client.execute(() -> {
            if (generation == session && codex != null) {
                codexEvent(event);
            }
        }), () -> client.execute(() -> {
            if (generation == session && codex != null) {
                disconnectedCodex();
            }
        }));

        return connected.thenComposeAsync(connection -> {
            if (generation != session || currentHistory != null && !currentHistory.getAsBoolean()) {
                conversations.codex.detach(connection);
                return CompletableFuture.<VerifiedThread>failedFuture(new IllegalStateException("Connection replaced"));
            }

            socket = connection;
            return CodexThreads.stage(CodexThreads.initialize(connection), "handshake")
                    .thenCompose(ignored -> CodexThreads.stage(
                            CodexThreads.open(connection, branch != null ? branch.thread() : existing, launch,
                                    branch != null ? branch.throughTurn() : "", checkpoint),
                            branch != null ? "fork" : existing.isBlank() ? "start" : "resume"))
                    .exceptionallyComposeAsync(failure -> {
                        if (currentHistory != null || assignment != null || branch != null || binding == null
                                || generation != session
                                || !retainedScope
                                || world != expectedWorld || !inToolWorld() || !expectedScope.equals(scope)
                                || authorization != expectedAuthorization || !usageAllowed()
                                || !CodexThreads.failureKey(failure).endsWith(".missing")) {
                            return CompletableFuture.failedFuture(failure);
                        }

                        replacing[0] = true;
                        return CodexThreads.replace(connection, existing, launch, binding, failure);
                    }, client)
                    .thenCompose(thread -> CodexThreads.stage(CodexThreads.verify(connection, thread, expected), "mcp"))
                    .thenCompose(thread -> CodexThreads.binding(connection, thread)
                            .thenApply(verified -> new VerifiedThread(thread, verified)));
        }, client).thenApplyAsync(result -> {
            if (generation != session || world != expectedWorld || !inToolWorld()
                    || !expectedScope.equals(scope) || authorization != expectedAuthorization
                    || currentHistory != null && !currentHistory.getAsBoolean()) {
                throw new IllegalStateException("Connection replaced");
            }
            var deniedNow = externalAccessProblem();
            if (deniedNow != null) {
                throw new IllegalStateException(deniedNow);
            }

            if (binding != null && !binding.equals(result.binding())) {
                throw new IllegalStateException("The previous Codex account or workspace no longer matches");
            }

            var thread = result.thread();
            String id = thread.get("id").getAsString();
            McpServer.Peer peer = probedPeers.get(thread.get("atelierBridgePeer").getAsString());
            if (peer == null || !peer.isOpen()) {
                throw new IllegalStateException("The verified Atelier connection closed");
            }

            String target = codexDestination(endpoint, id);
            var replay = new ArrayList<JsonObject>();
            try {
                socket.activate(id, replay::add);
            } catch (IOException failure) {
                throw new CompletionException(failure);
            }
            var view = codexViews.computeIfAbsent(target, ignored -> new CodexView());
            view.bridgeId = descriptorId;

            boolean keepScope = ownThread || replacing[0] && retained != null && expectedScope.equals(
                    retained.scope().toString());
            if (shared) {
                authorization++;
                mailbox.finishTools();
                link.cancelWaits();
                if (activePeer != null && activePeer != peer) {
                    stop(null, "connection", null);
                }
            }

            if (keepScope) {
                mailbox.select(target).forEach(message -> discard(message.id()));
                destination = displayDestination = target;
                if (replacing[0]) {
                    pendingLines.clear();
                    teamReceipts.clear();
                    codexLines = new CodexLines();
                    throughTurn = "";
                    for (int i = 0; i < lines.size(); i++) {
                        var line = lines.get(i);
                        if (!line.turn().isEmpty()) {
                            var local = line.completed("");
                            var point = points.remove(line);
                            if (point != null && point.saved().getNow(false)) {
                                points.put(local, Point.archived(point.marker()));
                            }
                            lines.set(i, local);
                        }
                    }
                    visible = null;
                }
            } else {
                if (this == root) {
                    conversations.checkpoint();
                }
                selectDestination(target);
            }
            while (codexViews.size() > RECENT_THREADS) {
                codexViews.remove(codexViews.keySet().iterator().next());
            }
            lastThread = id;
            bridgeId = descriptorId;
            threadBinding = result.binding();
            threadEndpoint = endpoint;
            activePeer = peer;
            codexCatalog = true;

            var verified = socket;
            codex = new CodexChat(client, mailbox, id, view.transcript,
                    entry -> {
                        String author = entry.user()
                                ? I18n.get("atelier.you")
                                : entry.model() == null ? null : entry.model().toLowerCase(Locale.ROOT);
                        var line = new Line(author == null || author.isBlank() ? speaker() : author, entry.text(), "",
                                entry.user());
                        append(line);
                        codexLines.put(line, new CodexMessage(entry.id(), null));
                    },
                    this::codexReceipt, (method, params) -> codexRequest(verified, method, params), () -> {
                        if (!connecting && externalTurnGrant == authorization && siteReadable() && selectionReady()) {
                            selectionStop = null;
                            constructionPaused = false;
                        }
                    });

            codex.trackMessages((message, clientId) -> {
                var queued = outbox.get(message);
                if (queued != null) {
                    codexLines.put(queued, new CodexMessage(null, clientId));
                }
            }, entry -> mergeCodexMessage(entry.id(), entry.clientId(), entry.user()));

            if (previousView == null && retained != null) {
                if (lines.isEmpty()) {
                    for (var message : retained.messages()) {
                        append(restoredLine(message, replacing[0]));
                    }
                }
                if (!replacing[0]) {
                    view.transcript.rememberThrough(thread, retained.throughTurn(),
                            (itemId, clientId) -> mergeCodexMessage(itemId, clientId, true));
                }
            }

            var ownerTeam = assignment == null ? team : assignment.ownerTeam();
            codex.prompts(new CodexRequests(prompt -> ownerTeam.codexPrompt(prompt, assignment),
                    socket::respond, ownerTeam::promptRejected));
            codex.answered(this::answeredCodex);
            codex.onCompacted(() -> event(I18n.get("atelier.compacted"), 0, 0, "compacted"));
            codex.history(thread);
            if (retained != null && assignment == null) {
                restore(retained, true);
            }
            if (branch == null && !existing.isBlank()) {
                constructionPaused = true;
            }
            if (this == root) {
                startupConnectionSuppressed = false;
                conversations.attached(providerKey, id, conversations.active() != selectedAtStart);
            }

            if (branch != null || existing.isBlank() || replacing[0]) {
                codex.nameNewThread(UUID.fromString(scope), branch != null);
            }
            if (branch == null && existing.isBlank() && assignment == null) {
                var models = codex.models();
                var defaults = workspace.defaults(Mode.CODEX, models.model(), models.effort());
                models.prefer(defaults.model(), defaults.effort(), workspace.codexTier());
            }

            // Buffered events can reconcile receipts but cannot grant a new write lease.
            replay.forEach(this::codexEvent);
            recovery.reset();
            refreshModels();
            connecting = false;
            setNotice("");
            conversations.checkpoint();
            if (currentHistory == null) {
                deliver();
            }
            return id;
        }, client).whenCompleteAsync((id, failure) -> {
            if (generation == session) {
                probe = null;
                probedPeers.clear();
            }

            // An obsolete completion must never tear down a newer connection.
            if (failure != null && generation == session) {
                if (shared) {
                    connecting = false;
                    if (socket != null) {
                        conversations.codex.detach(socket);
                        socket = null;
                    }
                    connectFailed(CodexThreads.failureKey(failure), false);
                } else {
                    disconnect(false, true);
                    connectFailed(CodexThreads.failureKey(failure),
                            currentHistory == null && branch == null && !existing.isBlank() && !replacing[0]
                                    && CodexThreads.retryable(failure));
                }
            }
        }, client);
    }

    private record VerifiedThread(JsonObject thread, CodexThreads.Binding binding) {
    }

    private long externalTurnGrant = -1;

    private void codexEvent(JsonObject event) {
        String method = Values.text(event, "method", "");
        quota.event(method, System.currentTimeMillis() / 1000);
        var args = event.get("params");
        var params = args != null && args.isJsonObject() ? args.getAsJsonObject() : null;
        if (params != null && codex.thread().equals(Values.text(params, "threadId", ""))) {
            if ("turn/started".equals(method)) {
                externalTurnGrant = connecting ? -1 : authorization;
            } else if ("item/completed".equals(method) && params.has("item")) {
                toolFailure(params.getAsJsonObject("item"));
            }
        }
        nativeEvent(event);
        codex.event(event);
    }

    private CompletableFuture<JsonObject> codexRequest(CodexSocket connection, String method, JsonObject params) {
        if (method.equals("turn/start") || method.equals("turn/steer")) {
            String input = Values.required(params, "clientUserMessageId");
            if (!input.equals(codexInput)) {
                codexInput = input;
                codexInputGrant = authorization;
            }
            // A rejected steer can retry the same input, but can't obtain a new grant for it.
            if (!usageAllowed() || codexInputGrant != authorization) {
                return CompletableFuture.failedFuture(new IllegalStateException("Atelier input access changed."));
            }
        }
        return connection.request(method, params);
    }

    private boolean mergeCodexMessage(String itemId, String clientId, boolean player) {
        var line = codexLines.find(itemId, player ? clientId : null);
        if (line == null || line.player() != player) {
            return false;
        }

        var identity = codexLines.get(line);
        if (!itemId.equals(identity.itemId())) {
            codexLines.put(line, new CodexMessage(itemId, identity.clientId()));
        }
        if (!line.delivered()) {
            // A cold receipt confirms the archived card, not a mailbox instruction or a work grant.
            var delivered = new Line(line.author(), line.text(), "", true);
            if (replaceCodexLine(line, delivered)) {
                var point = points.remove(line);
                if (point != null) {
                    pendingLines.remove(point.id());
                    points.put(delivered, point);
                }
            }
        }
        return true;
    }

    private void invalidateInstructions() {
        // Mailbox IDs are monotonic for this session. Earlier submissions still own their history rows.
        stoppedThrough = lastPlayerInput;
        resumeMessages.clear();
    }

    private void codexReceipt(long message, CodexChat.Delivery delivery) {
        if (message > stoppedThrough) {
            if (delivery == CodexChat.Delivery.ACCEPTED) {
                instructionClaimed(message);
            }
            if (delivery != CodexChat.Delivery.UNKNOWN) {
                var grant = resumeMessages.remove(message);
                if (delivery == CodexChat.Delivery.ACCEPTED && !connecting) {
                    acceptInstruction(grant);
                }
            }
            if (delivery != CodexChat.Delivery.ACCEPTED && outcome != RunState.PAUSED) {
                finishRun(false);
            }
        }
        mark(message, switch (delivery) {
            case ACCEPTED -> "";
            case REJECTED -> "atelier.codex.rejected";
            case UNKNOWN -> "atelier.codex.unknown";
        });
    }

    public void connectApi(ModelConnection provider) {
        String key = provider instanceof ChatApi direct
                ? direct.profile().providerKey()
                : provider instanceof PlanInference && subscriptionLogin() != null
                        ? Conversations.subscriptionKey(subscriptionLogin().activeAccount().id())
                        : "API:" + ConversationStore.key(provider.getClass().getName());
        connectApi(provider, key, true);
    }

    private void connectApi(ModelConnection provider, String key, boolean sendPending) {
        if (!inToolWorld() || assignment != null && !usageAllowed()) {
            provider.close();
            throw new IllegalStateException("No world");
        }

        var retained = sendPending ? null : snapshot();
        disconnect(sendPending);
        if (this == root && !conversations.prepareConnection(key)) {
            provider.close();
            throw new IllegalStateException("Could not preserve the previous conversation");
        }
        long session = ++generation;
        String target = UUID.randomUUID().toString();
        if (sendPending) {
            selectDestination(target);
        } else {
            destination = displayDestination = target;
            mailbox.select(target).forEach(message -> discard(message.id()));
        }
        if (assignment != null) {
            provider.role(assignment.role());
        }

        api = provider;
        startApiLoop(session);
        if (retained != null) {
            restore(retained, true);
        }
        if (this == root) {
            conversations.attached(key, "", !sendPending);
        }

        if (sendPending) {
            deliver();
        }
    }

    private void startApiLoop(long session) {
        var client = Minecraft.getInstance();
        loop = new AgentLoop(client, history -> {
            var request = api.complete(history);
            if (!apiReceipts.isEmpty()) {
                var sent = List.copyOf(apiReceipts);
                request.thenAcceptAsync(reply -> {
                    if (generation == session) {
                        for (long id : sent) {
                            if (apiReceipts.remove(id)) {
                                reportTeamReceipt(id, CodexChat.Delivery.ACCEPTED, false);
                            }
                        }
                    }
                }, client);
            }
            return request;
        },
                (name, args) -> call(session, null, name, args),
                body -> append(new Line(speaker(), body, "")),
                reason -> modelFailed(session, reason), messages -> {
                    if (generation == session && world != null && world == AtelierClient.workLevel()) {
                        acknowledgeInstructions(messages);
                        for (var message : messages) {
                            if (teamReceipts.containsKey(message.id())) {
                                apiReceipts.add(message.id());
                            }
                            mark(message.id(), "");
                        }
                        outcome = RunState.WORKING;
                        apiWorking = true;
                        apiTurnStartedNanos = System.nanoTime();
                        setNotice("");
                    }
                });

        loop.guidance(assignment == null ? ToolRole.LEAD : assignment.role());
        loop.context(() -> api, () -> event(I18n.get("atelier.compacted"), 0, 0, "compacted"));
        loop.answered(() -> answered("local"));
    }

    private void modelFailed(long session, String reason) {
        if (generation != session || world == null || world != AtelierClient.workLevel()) {
            return;
        }
        suspendForModelLoss();
        List.copyOf(outbox.keySet()).forEach(this::discard);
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
                case "context_compaction_failed" -> "atelier.model_unavailable";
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

    public boolean planImages(String model) {
        return workspace.vision(Mode.SUBSCRIPTION,
                planModels().stream().filter(m -> m.id().equals(model)).findFirst().orElse(null));
    }

    public PlanInference planProvider() {
        return api instanceof PlanInference plan ? plan : null;
    }

    public void connectSubscription(SignIn signIn, String model, boolean vision, String effort,
            List<ModelChoice> catalog) {
        var previous = subscription;
        if (this != root || signIn == null || !inToolWorld() || connecting()
                || previous != null && previous.signIn() != signIn
                || connected() && planProvider() == null) {
            throw new IllegalStateException("A new authorized ChatGPT session is required");
        }
        Supplier<CompletableFuture<String>> tokens;
        SignIn.Account account;
        synchronized (signIn) {
            if (!signIn.hasPlanAccess()) {
                throw new IllegalStateException("ChatGPT plan authorization is unavailable");
            }

            tokens = signIn.tokenSupplier();
            account = signIn.activeAccount();
        }
        if (stoppable()) {
            throw new IllegalStateException("Model is busy");
        }
        if (planProvider() != null) {
            planProvider().configure(model, effort, vision);
            planModels(catalog);
            return;
        }

        attachSubscription(signIn, account, tokens, model, vision, effort, catalog, true);
    }

    private void attachSubscription(SignIn signIn, SignIn.Account account, Supplier<CompletableFuture<String>> tokens,
            String model, boolean vision, String effort, List<ModelChoice> catalog, boolean sendPending) {
        var previous = subscription;
        var inference = subscriptionSource.inference();
        PlanInference provider;
        if (inference == null) {
            provider = new PlanInference(tokens, model, vision, effort);
        } else {
            provider = inference.apply(tokens);
            provider.configure(model, effort, vision);
        }
        provider.catalog(catalog);
        subscription = null;
        try {
            connectApi(provider, Conversations.subscriptionKey(account.id()), sendPending);
        } catch (RuntimeException failure) {
            provider.close();
            subscription = previous;
            throw failure;
        }

        subscription = new Subscription(signIn, account.label());
        pendingSignOut = null;
        planModels(catalog);
    }

    Runnable subscriptionRestoreSource(Supplier<SignIn> login,
            Function<Supplier<CompletableFuture<String>>, CompletableFuture<List<ModelChoice>>> catalog,
            Function<Supplier<CompletableFuture<String>>, PlanInference> inference) {
        var previous = subscriptionSource;
        subscriptionSource = new SubscriptionRestoreSource(login, catalog, inference);
        return () -> subscriptionSource = previous;
    }

    void restoreSubscription(SignIn login,
            Function<Supplier<CompletableFuture<String>>, CompletableFuture<List<ModelChoice>>> catalog) {
        if (login == subscriptionLogin() || subscriptionRestore != null && login == subscriptionRestore.login()) {
            return;
        }
        String selectedProvider = workspace.selectedProvider();
        if (!canRestoreConnection() || workspace.selectedMode() != Mode.SUBSCRIPTION || selectedProvider == null
                || pendingSignOut != null && !pendingSignOut.isDone()) {
            login.close();
            return;
        }

        var selection = new RestoreSelection(Mode.SUBSCRIPTION, selectedProvider);
        var client = Minecraft.getInstance();
        SubscriptionRestore restore;
        Supplier<CompletableFuture<String>> tokens;
        try {
            synchronized (login) {
                var account = login.restore();
                if (account == null || !login.hasPlanAccess()
                        || !Mode.SUBSCRIPTION.name().equals(selectedProvider)
                                && !Conversations.subscriptionKey(account.id()).equals(selectedProvider)) {
                    login.close();
                    return;
                }
                restore = new SubscriptionRestore(login, account, selection, world, gameConnection,
                        scope, generation, authorization, accessGeneration, access);
                tokens = login.tokenSupplier();
            }
        } catch (RuntimeException failure) {
            login.close();
            setNotice(I18n.get("atelier.subscription.error_generic"));
            return;
        }

        subscriptionRestore = restore;
        try {
            catalog.apply(tokens).whenComplete((models, failure) -> client
                    .execute(() -> finishSubscriptionRestore(restore, tokens, models, failure)));
        } catch (RuntimeException failure) {
            finishSubscriptionRestore(restore, tokens, null, failure);
        }
    }

    private boolean currentSubscriptionRestore(SubscriptionRestore restore) {
        return restore.selection().matches(workspace) && world == restore.world() && inToolWorld()
                && gameConnection == restore.connection() && gameConnection == Minecraft.getInstance().getConnection()
                && scope.equals(restore.scope())
                && !conversations.removed(this) && generation == restore.generation()
                && authorization == restore.authorization() && accessGeneration == restore.accessGeneration()
                && access == restore.access() && usageAllowed() && selectionReady() && !connected()
                && restore.login().activeAccount() == restore.account() && restore.login().hasPlanAccess();
    }

    private void finishSubscriptionRestore(SubscriptionRestore restore, Supplier<CompletableFuture<String>> tokens,
            List<ModelChoice> models, Throwable failure) {
        if (subscriptionRestore != restore) {
            return;
        }
        if (!currentSubscriptionRestore(restore)) {
            cancelSubscriptionRestore();
            return;
        }

        subscriptionRestore = null;
        try {
            if (failure != null) {
                setNotice(I18n.get("atelier.subscription.models_failed"));
                return;
            }
            if (models.isEmpty()) {
                setNotice(I18n.get("atelier.subscription.no_models"));
                return;
            }
            var first = models.getFirst();
            var saved = workspace.defaults(Mode.SUBSCRIPTION, first.id(), first.defaultEffort());
            var scoped = conversations.defaults(Conversations.subscriptionKey(restore.account().id()), "", "");
            var defaults = SubscriptionScreen.selectDefaults(models, scoped, saved);
            var choice = models.stream().filter(model -> model.id().equals(defaults.model())).findFirst().orElseThrow();
            attachSubscription(restore.login(), restore.account(), tokens, defaults.model(),
                    workspace.vision(Mode.SUBSCRIPTION, choice), defaults.effort(), models, false);
        } catch (RuntimeException problem) {
            setNotice(I18n.get("atelier.subscription.connect_failed"));
        } finally {
            if (subscriptionLogin() != restore.login()) {
                restore.login().close();
            }
        }
    }

    private void cancelSubscriptionRestore() {
        var restore = subscriptionRestore;
        if (restore != null) {
            subscriptionRestore = null;
            restore.login().close();
        }
    }

    public String subscriptionAccount() {
        return subscription == null ? null : subscription.label();
    }

    public CompletableFuture<Boolean> signOutSubscription() {
        var login = subscription != null
                ? subscription.signIn()
                : subscriptionRestore == null ? null : subscriptionRestore.login();
        if (login == null) {
            return pendingSignOut == null ? CompletableFuture.completedFuture(true) : pendingSignOut.copy();
        }

        subscription = null;
        subscriptionRestore = null;
        try {
            disconnect();
            pendingSignOut = login.signOut().whenComplete((confirmed, error) -> login.close());
        } catch (RuntimeException failure) {
            login.close();
            pendingSignOut = CompletableFuture.completedFuture(false);
        }

        return pendingSignOut.copy();
    }

    private void finishSelectionLoad(boolean refresh) {
        var waiting = access;
        loadSelections(refresh).whenComplete((ignored, error) -> {
            if (error == null) {
                waiting.complete(null);
            } else {
                if (waiting == access) {
                    loadingSelections = false;
                    selectionFailure();
                }
                waiting.completeExceptionally(error);
            }
        });
    }

    void resubscribeOutlines(ClientLevel level) {
        var request = new JsonObject();
        var outlines = AtelierClient.outlines();
        long epoch = outlines.subscribe(request, level);
        if (epoch != 0) {
            AtelierClient.ADMIN.call("selection_masks", request).thenAccept(answer -> outlines.confirm(epoch, answer));
        }
    }

    private CompletableFuture<Void> loadSelections(boolean refresh) {
        var level = world;
        String dimension = selectionDimension();
        boolean first = !confirmedSelections.containsKey(dimension);
        var request = new JsonObject();
        boolean restore = first || managedOnly.contains(dimension);
        request.addProperty("restore", restore);
        request.addProperty("annotationSync", true);
        request.addProperty("persistent", refresh);
        var outlines = AtelierClient.outlines();
        long epoch = outlines.subscribe(request, level);
        var waiting = access;
        loadingSelections = true;
        return AtelierClient.ADMIN.call("selection_masks", request).thenCompose(answer -> {
            if (answer.has("error") || waiting != access || !AtelierClient.inWorkLevel(level)) {
                throw new IllegalStateException("Could not synchronize region permissions");
            }
            outlines.confirm(epoch, answer);
            boolean acknowledge = false;
            if (restore || refresh) {
                var saved = answer.getAsJsonObject("persistent");
                if (saved == null) {
                    throw new IllegalStateException("Server did not supply persistent selections");
                }
                if (first) {
                    anchors.restorePersistent(saved, level);
                } else {
                    checkUnconfirmed(dimension, saved);
                    anchors.reconcilePersistent(confirmedSelections.get(dimension), saved, level);
                }
                managedOnly.remove(dimension);
                confirmSelections(dimension, saved);
                hasSyncedAccess |= !saved.isEmpty();
            }
            if (answer.has("entries")) {
                try {
                    anchors.restore(answer.getAsJsonObject("entries"), level);
                    acknowledge = true;
                } catch (RuntimeException invalid) {
                    results.notify("failed", I18n.get("atelier.stash.invalid"));
                }
            }

            loadingSelections = false;
            hasSyncedAccess |= acknowledge;
            CompletableFuture<Void> synced = hasSyncedAccess
                    ? publishSelections(false)
                    : CompletableFuture.completedFuture(null);
            if (!acknowledge) {
                return synced;
            }
            var ack = new JsonObject();
            ack.add("version", answer.get("version"));
            return synced.thenCompose(ignored -> AtelierClient.ADMIN.call("selection_restored", ack))
                    .thenAccept(reply -> {
                        if (reply.has("error")) {
                            throw new IllegalStateException("The server did not acknowledge the restored selections");
                        }
                        results.notify("complete",
                                I18n.get("atelier.stash.restored", answer.getAsJsonObject("entries").size()));
                    });
        });
    }

    private boolean canRestoreConnection() {
        return this == root && usageAllowed() && selectionReady() && inToolWorld()
                && gameConnection != null && gameConnection == Minecraft.getInstance().getConnection()
                && !connected() && !connecting() && !conversations.removed(this);
    }

    private void autoAttachSelected() {
        var selection = waitingToAttach;
        if (selection == null) {
            return;
        }
        if (selection.provider() == null || !selection.matches(workspace)) {
            waitingToAttach = null;
            return;
        }
        if (!canRestoreConnection()) {
            return;
        }

        waitingToAttach = null;
        switch (selection.mode()) {
            case API -> restoreApi(selection.provider());
            case SUBSCRIPTION -> {
                var source = subscriptionSource;
                SignIn login;
                try {
                    login = source.login().get();
                } catch (RuntimeException failure) {
                    setNotice(I18n.get("atelier.subscription.error_generic"));
                    return;
                }
                restoreSubscription(login, source.catalog());
            }
            case CODEX -> {
                if (threadEndpoint != null && launcher != null && !lastThread.isBlank()
                        && Conversations.codexKey(threadEndpoint).equals(selection.provider())) {
                    autoAttach(threadEndpoint, launcher, lastThread);
                } else if (conversations.canAutoAttachCodex()) {
                    var path = ConnectionScreen.installedJar();
                    if (path != null) {
                        String key = Conversations.codexKey(CodexSocket.LOCAL);
                        autoAttach(CodexSocket.LOCAL, path, conversations.archivedThread(key));
                    } else {
                        setNotice(I18n.get("atelier.no_jar"));
                    }
                }
            }
            case CLAUDE, MCP -> {
            }
        }
    }

    private void restoreApi(String provider) {
        if (!provider.startsWith("API:")) {
            return;
        }
        ApiProfile profile;
        try {
            profile = new ApiProfile.Store(directory.resolve("api.toml")).saved();
            if (profile == null || !profile.providerKey().equals(provider)
                    || !ApiScreen.confirmedForRestore(this, profile)) {
                return;
            }
        } catch (IOException | SecurityException failure) {
            setNotice(I18n.get("atelier.api.storage_failed"));
            return;
        }

        try {
            connectApi(profile.connect(), provider, false);
            appliedApi = profile;
        } catch (IllegalStateException failure) {
            setNotice(I18n.get("atelier.api.connect_failed"));
        }
    }

    private void autoAttach(URI endpoint, Path jar, String thread) {
        if (!usageAllowed() || !selectionReady() || !inToolWorld() || connecting || connected()) {
            return;
        }
        try {
            connectCodex(endpoint, thread, jar);
        } catch (IOException failure) {
            connectFailed("atelier.codex.failure.launch", true);
        }
    }

    private void disconnectedCodex() {
        retryThread = lastThread;
        // A resumable transport loss revokes new instructions, not an already approved server job.
        suspendForModelLoss(retryThread.isBlank());
        disconnect(false, true);
        connectFailed("atelier.codex.lost", !retryThread.isBlank());
    }

    private boolean apiWorking;

    void tick() {
        link.tick();
        // A lost write receipt blocks world tools, not display-only updates after a verified load.
        // Keep that failed lease intact so an owner list can still check the authoritative snapshot.
        if (outlinesPending && world != null && !masksPending && !loadingSelections && !visiting
                && selectionWrites.isDone() && (selectionReady() || access == accessWrite)
                && confirmedSelections.containsKey(selectionDimension())) {
            if (AtelierClient.outlines().supported()) {
                publishSelections(true);
            } else {
                outlinesPending = false;
            }
        }
        overlays.tick(anchors, conversations.active() == this);
        if (usageAllowed() && selectionReady() && inToolWorld() && workspace.selectedMode() == Mode.CODEX
                && !conversations.removed(this) && recovery.take(System.nanoTime())) {
            autoAttach(endpoint, launcher, retryThread);
        }

        var mc = Minecraft.getInstance();
        if (masksPending && world != null && world == AtelierClient.workLevel() && mc.getConnection() != null
                && mc.player != null) {
            masksPending = false;
            if (openingWorld) {
                gameConnection = mc.getConnection();
                conversations.enter(AtelierPaths.conversationDirectory(directory, previousDirectory), mc);
                openingWorld = false;
                var mode = workspace.selectedMode();
                if (!startupConnectionSuppressed && (mode == Mode.API || mode == Mode.SUBSCRIPTION
                        || mode == Mode.CODEX)) {
                    waitingToAttach = new RestoreSelection(mode, workspace.selectedProvider());
                }
            }
            finishSelectionLoad(false);
        }

        if (subscriptionRestore != null && !currentSubscriptionRestore(subscriptionRestore)) {
            cancelSubscriptionRestore();
        }
        autoAttachSelected();
        if (retryChannel != null) {
            if (activePeer != retryChannel || !retryChannel.isOpen() || mailbox.pending() == 0) {
                retryChannel = null;
            } else if (bridge.notificationStatus(retryChannel) == LocalBridge.NotificationStatus.READY) {
                deliver();
            }
        }

        if (codex != null && assignment == null && conversations.active() == this && socket != null && ready()) {
            quota.tick(codex.models().model(), codex.thread(), System.currentTimeMillis() / 1000, mc, socket::request);
        }
        String completion = codex == null ? null : codex.pollCompletion(nativeAgents.busy() || team.blocksDelivery());
        if (assignment != null) {
            if (assignment.waitingForPlayer() || !assignment.active()) {
                return;
            }
            if (completion != null || loop != null && !loop.busy() && assignment.started()) {
                assignment.complete(completion == null || "completed".equals(completion));
            }

            return;
        }
        long now = System.nanoTime();
        nativeAgents.tick(now, Team.Agent::active);
        if (!nativePrompts.isEmpty()) {
            nativePrompts.values().removeIf(route -> {
                if (!route.live.getAsBoolean() || route.assigned && route.worker() == null) {
                    route.close();
                    return true;
                }
                route.expireVerification(now);
                return false;
            });
        }
        team.tick();
        if (completion != null) {
            if ("failed".equals(completion) || "interrupted".equals(completion)) {
                if (!constructionPaused) {
                    suspendForModelLoss();
                }
                if ("failed".equals(completion)) {
                    event(I18n.get(codex.failureKey()), 0, 0);
                }
            } else if (!constructionPaused) {
                finishRun(true);
                design.finishTurn();
            }
        }

        if (loop != null && apiWorking && !loop.busy() && outcome == RunState.WORKING) {
            finishRun(true);
            design.finishTurn();
        }
        apiWorking = loop != null && loop.busy();
        if (inToolWorld() && siteReadable() && selectionReady()) {
            if (readbacksPending) {
                readbacksPending = false;
                results.resumeReadbacks();
                reconcileHistory();
            }
            design.resumeIfIdle();
            results.tick(busy() || team.working() || mailbox.executing() || !outbox.isEmpty() || restoring);
        }
        updatePlanImages();
        if (pendingApi != null) {
            updateApi(false);
        }
    }

    private boolean readbacksPending;

    private void suspendForModelLoss() {
        suspendForModelLoss(true);
    }

    private void suspendForModelLoss(boolean stopConstruction) {
        // Stopping already authorized work must not wait for a selection save receipt.
        boolean running = stopConstruction && !constructionPaused && assignment == null && siteReadable()
                && (design.approving() || results.building() || results.verifying());
        authorization++;
        selectionStop = null;
        constructionPaused = true;
        (assignment == null ? team : assignment.ownerTeam()).detachRequests(this);
        settleApiReceipts(CodexChat.Delivery.UNKNOWN);
        invalidateInstructions();
        preserveQueueEdit();
        cancelRecheck();
        cancelContinuations();
        discard(destination);
        link.cancelWaits();
        if (outcome != RunState.PAUSED) {
            finishRun(false);
        }
        results.lostConnection();
        if (running) {
            requestStop(true, design.rewindVersion(), "connection", false);
        }
        readbacksPending = true;
    }

    private void updatePlanImages() {
        var plan = planProvider();
        if (plan != null && !busy() && outbox.isEmpty()) {
            boolean images = planImages(plan.model());
            if (images != plan.vision()) {
                plan.configure(plan.model(), plan.effort(), images);
            }
        }
    }

    public boolean busy() {
        return loop != null && loop.busy() || codex != null && codex.busy();
    }

    public void disconnect() {
        resumeOnOpen = false;
        if (this == root) {
            startupConnectionSuppressed = true;
        }
        disconnect(true);
    }

    private void disconnect(boolean all) {
        disconnect(all, false);
    }

    private void disconnect(boolean all, boolean recovering) {
        selectionStop = null;
        preserveQueueEdit();
        cancelCameraSaves();
        overlays.clear();
        rememberSettings();
        quota.clear();
        if (!recovering) {
            recovery.reset();
        }

        if (outcome != RunState.PAUSED && runState() == RunState.WORKING) {
            finishRun(false);
        }
        apiWorking = false;
        if (all && this == root) {
            waitingToAttach = null;
        }
        cancelSubscriptionRestore();

        resetNativeRequests();
        if (!recovering) {
            team.reset();
            teamReceipts.clear();
            apiReceipts.clear();
        }
        generation++;
        restoring = false;
        externalInput.clear();
        if (constructionPaused) {
            externalInput.stop(System.currentTimeMillis());
        }

        authorization++;
        link.cancelWaits();
        boolean stop = !recovering && usageAllowed() && connected() && world != null && assignment == null;
        connecting = false;
        revertingThread = false;
        probe = null;
        probedPeers.clear();
        if (codex != null) {
            if (!recovering) {
                codex.interrupt();
            }
            codex.close();
            codex = null;
        }

        discard(destination);
        if (claudeChannel) {
            markChannelOutboxUnknown();
        }
        destination = null;
        activePeer = null;
        codexCatalog = false;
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
            stop(all ? null : design.interruptReview(), "connection", null);
        }
        if (all && this == root) {
            conversations.closeOthers(world != null);
            conversations.codex.close();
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
        if (subscriptionRestore != null) {
            return Mode.SUBSCRIPTION;
        }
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
        String mode;
        if (api != null) {
            mode = subscription != null ? I18n.get("atelier.subscription") + "  " + api.provider() : api.provider();
        } else if (subscriptionRestore != null) {
            mode = I18n.get("atelier.subscription.loading_models");
        } else if (connecting) {
            mode = I18n.get("atelier.codex.connecting");
        } else if (codex != null) {
            mode = I18n.get("atelier.codex.online");
        } else {
            mode = I18n.get(claudeChannel ? "atelier.claude" : connected() ? "atelier.mcp" : "atelier.offline");
        }
        if (root.accessPending && api == null && (connecting || subscriptionRestore != null
                || codex != null || localMcp())) {
            mode = I18n.get("atelier.access_failed") + "  " + mode;
        }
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

        var receipt = line.persistence();
        for (int i = lines.size() - 1; i >= 0; i--) {
            var copy = lines.get(i);
            if (copy == previous || receipt != null && receipt.equals(copy.persistence())) {
                lines.set(i, line);
                visible = null;
                if (receipt == null) {
                    return;
                }
            }
        }
        if (receipt != null) {
            // A thread view can have copied the original card while its confirmation was in flight.
            for (var view : codexViews.values()) {
                ArrayList<Line> changed = null;
                for (int i = 0; i < view.lines.size(); i++) {
                    if (receipt.equals(view.lines.get(i).persistence())) {
                        if (changed == null) {
                            changed = new ArrayList<>(view.lines);
                        }
                        changed.set(i, line);
                    }
                }
                if (changed != null) {
                    view.lines = List.copyOf(changed);
                }
            }
        }
    }

    private String receiptWorld;
    private boolean receiptWorldResolved;
    private PersistenceStatus receiptStatus;

    private void clearReceiptStatus() {
        if (receiptStatus != null) {
            // An open chat can still hold the previous layout's status until its next frame.
            receiptStatus.confirmed = null;
            receiptStatus = null;
        }
    }

    private void clearReceiptWorld() {
        clearReceiptStatus();
        receiptWorld = null;
        receiptWorldResolved = false;
    }

    private String persistenceWorld() {
        var client = Minecraft.getInstance();
        var connection = client.getConnection();
        if (connection == null || connection != gameConnection || client.player == null) {
            clearReceiptWorld();
            return null;
        }
        if (!receiptWorldResolved) {
            receiptWorldResolved = true;
            try {
                String key = ConversationArchive.world(client);
                if (key != null) {
                    receiptWorld = ConversationStore.key(client.player.getUUID() + "\n" + key);
                }
            } catch (IOException unavailable) {
                // Without a stable world identity, the card cannot be linked to live selections.
            }
        }
        return receiptWorld;
    }

    private static String persistenceFootprint(String world, String dimension, BlockBox bounds) {
        return ConversationStore.key(world + "\n" + dimension + "\n" + bounds.min().toShortString()
                + "\n" + bounds.max().toShortString());
    }

    PersistenceReceipt persistenceReceipt(UUID request, Anchors.Anchor target) {
        String namespace = root.persistenceWorld();
        return namespace == null
                ? null
                : new PersistenceReceipt(request, anchors.stashKey(target),
                        persistenceFootprint(namespace, target.dimension(), target.bounds()));
    }

    public PersistenceStatus persistenceStatus() {
        if (!root.reviewAccessible() || Minecraft.getInstance().level != root.world) {
            root.clearReceiptWorld();
            return null;
        }
        String dimension = root.selectionDimension();
        var confirmed = root.confirmedSelections.get(dimension);
        if (confirmed == null || confirmed.isEmpty()) {
            root.clearReceiptStatus();
            return null;
        }
        String namespace = root.persistenceWorld();
        if (namespace == null) {
            return null;
        }
        var status = root.receiptStatus;
        if (status == null || status.confirmed != confirmed || status.privacy != root.privacyVersion
                || !status.world.equals(namespace) || !status.dimension.equals(dimension)) {
            root.clearReceiptStatus();
            status = new PersistenceStatus(namespace, dimension, confirmed, anchors, root.privacyVersion);
            root.receiptStatus = status;
        }
        return status;
    }

    public static final class PersistenceStatus {
        private final String world;
        private final String dimension;
        private JsonObject confirmed;
        private final Anchors anchors;
        private final int privacy;

        private PersistenceStatus(String world, String dimension, JsonObject confirmed, Anchors anchors, int privacy) {
            this.world = world;
            this.dimension = dimension;
            this.confirmed = confirmed;
            this.anchors = anchors;
            this.privacy = privacy;
        }

        public boolean keptReadOnly(Line line) {
            var receipt = line.persistence();
            if (confirmed == null || receipt == null || !line.status().equals("expired")
                    || !(confirmed.get(receipt.selection().toString()) instanceof JsonObject selection)
                    || !Anchors.Permission.READ.name().equals(Values.required(selection, "permission"))) {
                return false;
            }
            var bounds = BlockBox.of(Values.point(selection, "from"), Values.point(selection, "to"));
            return !anchors.hidden(bounds)
                    && receipt.footprint().equals(persistenceFootprint(world, dimension, bounds));
        }
    }

    private String remindedStep;
    private long designProgress;
    private long remindedDesign;
    private long remindedVerifications;

    void continueUnfinished() {
        if (constructionPaused || !tasks.running() || tasks.awaitingVerification() || waitingForPlayer()
                || !outbox.isEmpty() || busy() || team.working() || results.verifying() || !managedModel()) {
            return;
        }

        if (!ready() || !siteReadable() || !selectionReady()) {
            return;
        }

        String step = tasks.active();
        long verified = tasks.steps().stream().filter(item -> item.receipt() != null).count();
        boolean progressed = !step.equals(remindedStep) || remindedDesign != designProgress
                || remindedVerifications != verified;
        if (progressed && (designProgress != 0 || verified != 0)) {
            if (continueQuestion("[Atelier] 清单中还有未完成的阶段，请继续当前任务。若任务已调整，更新清单。确实需要玩家决定时向玩家提问。"
                    + tasks.describe(false))) {
                remindedStep = step;
                remindedDesign = designProgress;
                remindedVerifications = verified;
            }
            return;
        }

        tasks.pause("stalled");
        finishRun(false);
        results.incomplete();
        event(I18n.get("atelier.task.stalled"), 0, 0);
    }

    boolean continueQuestion(String task) {
        return continueTeam(task, false, null);
    }

    private record VerificationContinuation(String stage, String ticket) {
    }

    boolean continueVerification(String stage, String ticket, String task) {
        return queueContinuation(task, false, new VerificationContinuation(stage, ticket), null);
    }

    boolean continueTeam(String task, boolean childRequest, Consumer<CodexChat.Delivery> receipt) {
        return queueContinuation(task, childRequest, null, receipt);
    }

    private boolean queueContinuation(String task, boolean childRequest, VerificationContinuation verification,
            Consumer<CodexChat.Delivery> receipt) {
        if (constructionPaused || !ready() || !siteReadable() || !selectionReady() || !inToolWorld()
                || restoring || conversations.removed(this)) {
            return false;
        }
        var snapshot = anchors.snapshot(Minecraft.getInstance());
        design.describe(snapshot);
        var msg = childRequest
                ? mailbox.submitAgentRequest(task, snapshot, destination)
                : mailbox.submit(task, snapshot, destination);
        continuations.add(msg.id());
        if (receipt != null) {
            teamReceipts.put(msg.id(), receipt);
        }
        if (verification != null) {
            verificationContinuations.put(msg.id(), verification);
        }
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
        return Conversations.codexKey(endpoint) + "/" + thread;
    }

    private void selectDestination(String target) {
        for (var message : mailbox.select(target)) {
            discard(message.id());
        }
        destination = target;
        if (target.equals(displayDestination)) {
            return;
        }

        preserveQueueEdit();
        var previous = codexViews.get(displayDestination);
        if (previous != null) {
            previous.lines = List.copyOf(lines);
            previous.identities = codexLines;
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
        visible = null;
        pendingLines.clear();
        var next = codexViews.get(target);
        codexLines = next == null ? new CodexLines() : next.identities;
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
        threadEndpoint = null;
        threadBinding = null;
    }

    private void discard(String target) {
        if (target != null) {
            mailbox.discard(target).forEach(message -> discard(message.id()));
        }
    }

    private void markChannelOutboxUnknown() {
        retryChannel = null;
        List.copyOf(outbox.keySet()).forEach(id -> mark(id, "atelier.codex.unknown"));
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

    private record Point(long id, UUID marker, List<TaskPlan.Step> steps, List<String> unverified,
            CompletableFuture<Boolean> marked, CompletableFuture<Boolean> saved) {
        static Point archived(UUID marker) {
            // Mailbox identifiers are positive and local to a live provider session.
            return new Point(0, marker, List.of(), List.of(), CompletableFuture.completedFuture(true),
                    CompletableFuture.completedFuture(true));
        }
    }

    private final Map<Line, Point> points = new IdentityHashMap<>();
    private boolean restoring;

    public enum RewindScope {
        UNAVAILABLE,
        WORK,
        DRAFT
    }

    public static final class RewindCheck {
        private static final RewindCheck UNAVAILABLE = new RewindCheck(RewindScope.UNAVAILABLE, 0,
                null, null, null, 0, null);

        private final RewindScope scope;
        private final int conflicts;
        private final Line line;
        private final BooleanSupplier samePoint;
        private final String version;
        private final long revision;
        private final String draftTicket;

        private RewindCheck(RewindScope scope, int conflicts, Line line, BooleanSupplier samePoint,
                String version, long revision, String draftTicket) {
            this.scope = scope;
            this.conflicts = conflicts;
            this.line = line;
            this.samePoint = samePoint;
            this.version = version;
            this.revision = revision;
            this.draftTicket = draftTicket;
        }

        public RewindScope scope() {
            return scope;
        }

        public int conflicts() {
            return conflicts;
        }
    }

    public boolean workOnly(Line line) {
        var p = points.get(line);
        return p != null && p.id() == 0;
    }

    public boolean canRewind(Line line) {
        var p = points.get(line);
        return p != null && (p.id() != 0 || line.delivered()) && !restoring && !busy() && !design.locked()
                && !results.building() && !results.verifying()
                && !team.working()
                && !hasPendingMessages() && !mailbox.executing()
                && (p.id() == 0 || (codex != null ? codex.canRewind(p.id()) : loop == null || loop.canRewind(p.id())));
    }

    public CompletableFuture<RewindCheck> checkWorkRewind(Line line) {
        var p = points.get(line);
        if (p == null || !canRewind(line) || !inToolWorld()) {
            return CompletableFuture.completedFuture(RewindCheck.UNAVAILABLE);
        }

        var args = rewindArgs(p);
        String version = design.rewindVersion();
        if (version != null) {
            args.addProperty("version", version);
        }
        var access = root.access;
        long revision = design.rewindRevision();
        BooleanSupplier sameSession = rewindSession();
        BooleanSupplier samePoint = () -> sameSession.getAsBoolean() && conversations.active() == this
                && points.get(line) == p;
        BooleanSupplier granted = workLease(samePoint);
        BooleanSupplier current = () -> granted.getAsBoolean() && canRewind(line)
                && revision == design.rewindRevision();
        return p.marked().thenCompose(marked -> {
            if (!marked) {
                return CompletableFuture.completedFuture(RewindCheck.UNAVAILABLE);
            }

            return access.thenCompose(ignored -> {
                if (!current.getAsBoolean()) {
                    return CompletableFuture.completedFuture(RewindCheck.UNAVAILABLE);
                }
                return link.call("rewind_check", args).thenApply(answer -> {
                    if (!current.getAsBoolean()) {
                        return RewindCheck.UNAVAILABLE;
                    }
                    int conflicts = Values.integer(answer, "conflict", 0, 0, Integer.MAX_VALUE);
                    if (conflicts > 0) {
                        return new RewindCheck(RewindScope.UNAVAILABLE, conflicts, null, null, null, 0, null);
                    }
                    if (!Values.flag(answer, "available", false)) {
                        return RewindCheck.UNAVAILABLE;
                    }
                    if (Values.flag(answer, "draftAvailable", false)) {
                        String ticket = Values.text(answer, "draftTicket", "");
                        return version != null && !ticket.isEmpty()
                                ? new RewindCheck(RewindScope.DRAFT, 0, line, samePoint, version, revision, ticket)
                                : RewindCheck.UNAVAILABLE;
                    }
                    return new RewindCheck(RewindScope.WORK, 0, line, samePoint, null, 0, null);
                });
            });
        }).exceptionally(failure -> RewindCheck.UNAVAILABLE);
    }

    private BooleanSupplier rewindSession() {
        long connection = generation;
        String conversation = scope;
        var level = world;
        return () -> !conversations.removed(this) && connection == generation && conversation.equals(scope)
                && level == world && inToolWorld();
    }

    BooleanSupplier siteReadLease() {
        return siteReadLease(rewindSession());
    }

    boolean consentReady() {
        return Minecraft.getInstance().level == world && canConsent();
    }

    boolean designConsentReady() {
        return canConsent() && confirmedCamera();
    }

    private boolean confirmedCamera() {
        // A forced return can pass through another world. Only the confirmed draft camera may approve work at home.
        var camera = Minecraft.getInstance().level;
        return camera == world || root.visiting && ScratchSpace.isScratch(camera.dimension())
                && AtelierClient.visitOrigin() != null;
    }

    private boolean canConsent() {
        return !constructionPaused && ready() && reviewAccessible()
                && !conversations.removed(this);
    }

    BooleanSupplier consentLease() {
        return consentLease(siteReadLease());
    }

    private BooleanSupplier consentLease(BooleanSupplier readable) {
        var client = Minecraft.getInstance();
        var player = client.player;
        var owner = player == null ? null : player.getUUID();
        var connection = client.getConnection();
        long grant = authorization;
        return () -> owner != null && client.player != null && owner.equals(client.player.getUUID())
                && connection == client.getConnection() && grant == authorization && readable.getAsBoolean();
    }

    private BooleanSupplier siteReadLease(BooleanSupplier sameSession) {
        long permission = accessGeneration();
        int privacy = root.privacyVersion;
        return () -> sameSession.getAsBoolean() && siteReadable() && permission == accessGeneration()
                && privacy == root.privacyVersion;
    }

    private BooleanSupplier workLease(BooleanSupplier sameSession) {
        var readable = siteReadLease(sameSession);
        long lease = authorization;
        var access = root.access;
        return () -> readable.getAsBoolean() && lease == authorization && access == root.access;
    }

    private JsonObject rewindArgs(Point p) {
        var args = new JsonObject();
        args.addProperty("marker", p.marker().toString());
        args.addProperty("conversation", scope);
        return args;
    }

    private CompletableFuture<JsonObject> waitForRestore(JsonObject report, BooleanSupplier live) {
        if (Values.flag(report, "observationEnded", false)) {
            return CompletableFuture.failedFuture(unconfirmedRewind(report));
        }
        if (report.has("error")) {
            return CompletableFuture.failedFuture(rewindFailure(report));
        }

        return switch (Values.text(report, "phase", "complete")) {
            case "complete", "stopped", "conflict" -> CompletableFuture.completedFuture(report);
            case "queued", "running", "stopping" -> live.getAsBoolean()
                    ? link.waitForAction(Values.required(report, "action"))
                            .thenCompose(receipt -> waitForRestore(receipt, live))
                    : CompletableFuture.failedFuture(new IllegalStateException(I18n.get("atelier.rewind.partial")));
            default -> CompletableFuture.failedFuture(rewindFailure(report));
        };
    }

    private static String rewindReason(JsonObject report) {
        return switch (Values.text(report, "reasonCode", "")) {
            case "access_changed" -> I18n.get("atelier.reason.access");
            case "protection_changed" -> I18n.get("atelier.reason.protected");
            case "world_changed" -> I18n.get("atelier.rewind.reason.changed");
            case "stopped" -> I18n.get("atelier.rewind.reason.stopped");
            default -> Values.text(report, "reason", Values.text(report, "error", I18n.get("atelier.rewind.partial")));
        };
    }

    private static IllegalStateException rewindFailure(JsonObject report) {
        String reason = rewindReason(report);
        if (report.has("changed") && report.has("remaining")) {
            return new IllegalStateException(I18n.get("atelier.rewind.blocked", reason,
                    report.get("changed").getAsInt(), report.get("remaining").getAsInt()));
        }
        return new IllegalStateException(reason);
    }

    private CompletableFuture<JsonObject> checkRestore(JsonObject args, JsonObject result,
            BooleanSupplier sameSession, BooleanSupplier granted) {
        if (Values.integer(result, "unconfirmed", 0, 0, Integer.MAX_VALUE) > 0) {
            return CompletableFuture.failedFuture(unconfirmedRewind(result));
        }
        if ("complete".equals(Values.text(result, "phase", "complete"))) {
            return CompletableFuture.completedFuture(result);
        }

        int conflicts = Values.integer(result, "conflict", 0, 0, Integer.MAX_VALUE);
        if (Values.integer(result, "changed", 0, 0, Integer.MAX_VALUE) == 0 && conflicts > 0) {
            return CompletableFuture.completedFuture(result);
        }
        if (Values.flag(args, "restoreDraft", false) || !granted.getAsBoolean()
                || !Values.flag(result, "compensatable", false)) {
            return CompletableFuture.failedFuture(rewindFailure(result));
        }

        // Compensation is a separate, server-authorized action, never a replay of the interrupted request.
        var reverse = args.deepCopy();
        reverse.addProperty("request", UUID.randomUUID().toString());
        reverse.add("compensate", result.get("action"));
        return link.call("rewind_apply", reverse).thenCompose(receipt -> waitForRestore(receipt, sameSession))
                .handle((receipt, failure) -> {
                    if (failure != null) {
                        throw unconfirmedRewind(result);
                    }
                    if (Values.integer(receipt, "unconfirmed", 0, 0, Integer.MAX_VALUE) > 0) {
                        throw unconfirmedRewind(receipt);
                    }
                    if (Values.integer(receipt, "conflict", 0, 0, Integer.MAX_VALUE) > 0
                            || !"complete".equals(Values.text(receipt, "phase", ""))) {
                        if (Values.integer(receipt, "changed", 0, 0, Integer.MAX_VALUE) == 0) {
                            throw rewindFailure(result);
                        }

                        throw unconfirmedRewind(receipt);
                    }

                    if (conflicts == 0) {
                        throw new IllegalStateException(I18n.get("atelier.rewind.recovered", rewindReason(result)));
                    }
                    return result;
                });
    }

    private static IllegalStateException unconfirmedRewind(JsonObject report) {
        String message = I18n.get("atelier.rewind.partial");
        return new IllegalStateException(report.has("reasonCode") ? rewindReason(report) + "  " + message : message);
    }

    private static String restoredWork(JsonObject report) {
        if (Values.flag(report, "restoredDraft", false)) {
            return I18n.get("atelier.rewind.draft_done");
        }

        int changed = Values.integer(report, "changed", 0, 0, Integer.MAX_VALUE);
        return changed > 0 ? I18n.get("atelier.rewind.work_done", changed) : I18n.get("atelier.rewind.work_unchanged");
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

    private CompletableFuture<Integer> rejectRewind(String reason) {
        setNotice(I18n.get("atelier.failed", reason));
        return CompletableFuture.failedFuture(new IllegalStateException(reason));
    }

    public CompletableFuture<Integer> rewind(Line line, boolean conversation, RewindCheck check) {
        boolean work = check != null;
        if (!canRewind(line) || !conversation && !work || conversation && workOnly(line)) {
            return rejectRewind("Wait until idle");
        }
        var p = points.get(line);
        if (work && (check.scope == RewindScope.UNAVAILABLE || check.line != line || !check.samePoint.getAsBoolean()
                || !p.marked().getNow(false) || !siteReadable() || !selectionReady())) {
            return rejectRewind("Construction rewind unavailable");
        }

        boolean draft = work && check.scope == RewindScope.DRAFT;
        if (draft && (check.revision != design.rewindRevision() || !check.version.equals(design.rewindVersion()))) {
            return rejectRewind("Draft changed. Check the rewind again.");
        }

        int index = 0;
        while (index < lines.size() && lines.get(index) != line) {
            index++;
        }
        if (index == lines.size()) {
            return rejectRewind("Message not found");
        }

        int position = index;
        long current = generation;
        String conversationScope = scope;
        var args = rewindArgs(p);
        team.guard(null, args);
        if (work) {
            args.addProperty("request", UUID.randomUUID().toString());
            args.addProperty("restoreDraft", draft);
            if (draft) {
                args.addProperty("version", check.version);
                args.addProperty("draftTicket", check.draftTicket);
            }
            design.beginRestore();
        }

        BooleanSupplier sameSession = rewindSession();
        BooleanSupplier granted = workLease(sameSession);
        restoring = true;
        return (work
                ? root.access.thenCompose(ignored -> granted.getAsBoolean()
                        ? link.call("rewind_apply", args)
                        : CompletableFuture.failedFuture(new IllegalStateException(I18n.get("atelier.reason.access"))))
                        .thenCompose(report -> waitForRestore(report, sameSession))
                        .thenCompose(report -> checkRestore(args, report, sameSession, granted))
                : CompletableFuture.completedFuture(new JsonObject()))
                .thenCompose(report -> {
                    if (current != generation || work && !sameSession.getAsBoolean()) {
                        throw new IllegalStateException(
                                work ? I18n.get("atelier.rewind.partial") : "Connection changed");
                    }
                    int conflicts = Values.integer(report, "conflict", 0, 0, Integer.MAX_VALUE);
                    if (conflicts > 0) {
                        return CompletableFuture.completedFuture(conflicts);
                    }

                    if (draft) {
                        if (!Values.flag(report, "restoredDraft", false)) {
                            throw new IllegalStateException("Draft rewind unavailable. Check the rewind again.");
                        }
                        design.restored();
                    }

                    String workNotice = work ? restoredWork(report) : "";
                    if (!conversation) {
                        setNotice(workNotice);
                        return CompletableFuture.completedFuture(0);
                    }
                    return (codex == null ? CompletableFuture.<Void>completedFuture(null) : revertThread(p.id()))
                            .handle((done, failure) -> {
                                if (failure != null) {
                                    if (work && current == generation && conversationScope.equals(scope)) {
                                        setNotice(workNotice + "  " + I18n.get("atelier.rewind.thread"));
                                        return -1;
                                    }

                                    throw new CompletionException(failure);
                                }
                                if (current != generation || !conversationScope.equals(scope)) {
                                    throw new IllegalStateException("Connection changed");
                                }
                                if (loop != null) {
                                    loop.rewind(p.id());
                                }

                                String textNotice = loop == null && codex == null
                                        ? I18n.get("atelier.rewind.local")
                                        : "";
                                setNotice(workNotice.isEmpty()
                                        ? textNotice
                                        : textNotice.isEmpty() ? workNotice : workNotice + "  " + textNotice);
                                var removed = lines.subList(position, lines.size());
                                removed.forEach(codexLines::remove);
                                removed.clear();
                                tasks.restore(p.steps(), p.unverified());
                                points.values().removeIf(point -> point.id() >= p.id());
                                pendingLines.entrySet().removeIf(e -> e.getValue() >= position);
                                visible = null;
                                outcome = RunState.IDLE;
                                emptyRewindAuthorization = lines.isEmpty() ? authorization : -1;
                                draft(line.text());
                                return 0;
                            });
                }).whenComplete((result, error) -> {
                    if (current == generation && conversationScope.equals(scope)) {
                        design.endRestore();
                        restoring = false;
                        if (error != null) {
                            setNotice(I18n.get("atelier.failed", describe(error)));
                        }
                    }
                });
    }

    private void cancelContinuations() {
        var cancelled = new ArrayList<Long>();
        for (long id : continuations) {
            boolean waiting = mailbox.withdraw(id);
            if (!waiting && loop != null) {
                // A failed API loop can already have cleared its queue. Claimed inputs leave continuations.
                loop.withdraw(id);
                waiting = true;
            }
            if (waiting && teamReceipts.containsKey(id)) {
                cancelled.add(id);
            }
        }

        continuations.clear();
        verificationContinuations.clear();
        for (long id : cancelled) {
            var receipt = teamReceipts.remove(id);
            if (receipt != null) {
                receipt.accept(CodexChat.Delivery.REJECTED);
            }
        }
    }

    void withdrawVerification(String stage, String ticket) {
        var verification = new VerificationContinuation(stage, ticket);
        verificationContinuations.entrySet().removeIf(entry -> {
            long id = entry.getKey();
            if (!verification.equals(entry.getValue())) {
                return false;
            }
            mailbox.withdraw(id);
            if (loop != null) {
                loop.withdraw(id);
            }
            continuations.remove(id);
            return true;
        });
    }

    void redactVerification(String stage) {
        if (loop != null) {
            loop.redactVerification(stage);
        }
        verificationContinuations.entrySet().removeIf(entry -> {
            if (!stage.equals(entry.getValue().stage())) {
                return false;
            }
            mailbox.withdraw(entry.getKey());
            continuations.remove(entry.getKey());
            return true;
        });
    }

    void cancelRecheck() {
        if (pendingRecheck == 0) {
            return;
        }
        boolean waiting = mailbox.withdraw(pendingRecheck) || loop != null && loop.withdraw(pendingRecheck);
        pendingRecheck = 0;
        if (waiting && outcome == RunState.WORKING && outbox.isEmpty() && !busy()) {
            outcome = RunState.IDLE;
        }
    }

    boolean recheck(JsonObject issue) {
        if (restoring || constructionPaused || conversations.removed(this) || !ready() || !siteReadable()
                || !selectionReady() || !issue.has("changes")) {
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
                "[Atelier 自动复核] 原方案尚未开工。请用 atelier_section 顶层 source=world 按 siteChange.changes"
                        + " 逐点重读；只有确认范围内每格都可读才合并连续小区，勿框取稀疏位置间的空洞。"
                        + "有 nextOffset 时，调用 atelier_action op=change_page，传 siteChange.ticket 和"
                        + " options.offset=nextOffset；逐页复核至没有 nextOffset。按原委托重新提交涉及的部分"
                        + "和完整投影。无法安全覆盖的内容或未知的实际支撑应保留并说明，不要向玩家索要额外授权。",
                snapshot, destination).id();
        outcome = RunState.WORKING;
        link.wake();
        deliver();
        return true;
    }

    private boolean appendQueued(String text, JsonObject snapshot, InstructionScope grant) {
        var tail = outbox.lastEntry();
        if (tail == null || resumeMessages.get(tail.getKey()) != grant) {
            return false;
        }
        long id = tail.getKey();
        String joined = mailbox.appendQueued(id, text, snapshot, destination);
        if (joined == null && loop != null && mailbox.pending() == 0 && !mailbox.executing()) {
            joined = loop.appendQueued(id, text, snapshot);
        }
        if (joined == null) {
            return false;
        }

        var original = tail.getValue();
        var updated = new Line(original.author(), joined, "", true);
        outbox.put(id, updated);
        points.put(updated, points.remove(original));
        return true;
    }

    public boolean canSendNow() {
        return !outbox.isEmpty() && !restoring && !conversations.removed(this) && inToolWorld() && ready()
                && selectionReady() && (codex != null ? codex.canDeliver() : claudeChannel)
                && mailbox.canExpedite(destination, outbox.keySet());
    }

    public boolean sendNow() {
        if (!canSendNow()) {
            return false;
        }
        if (codex != null) {
            mailbox.expedite(destination, outbox.keySet());
            deliver();
            return true;
        }

        var channel = channelPeer();
        return channel != null && mailbox.pushExpedited(destination, outbox.keySet(),
                message -> offerChannelMessage(channel, message));
    }

    public boolean send(String text) {
        return send(text, null);
    }

    public static boolean validInput(String text) {
        return text.length() <= Mailbox.INPUT_LIMIT && !text.isBlank();
    }

    private boolean send(String text, QueueEdit edit) {
        if (restoring || conversations.removed(this) || !validInput(text) || !inToolWorld() || !ready()
                || api == null && !selectionReady() || claudeChannel && channelPeer() == null) {
            return false;
        }
        if (!updateApi(true) || edit != null && !edit.active()) {
            return false;
        }
        if (edit != null) {
            queueEdit = null;
        }

        updatePlanImages();
        boolean site = siteReadable() && selectionReady();
        remindedStep = null;
        if (!site) {
            constructionPaused = true;
        }

        var snapshot = site ? anchors.snapshot(Minecraft.getInstance()) : new JsonObject();
        describeAccess(snapshot);
        var stopped = currentSelectionStop();
        if (stopped != null) {
            // This explains the previous turn in a genuine player submission, not an instruction to resume it.
            snapshot.add("previousSelectionStop", stopped.describe());
        }
        if (site && assignment == null && title == null) {
            snapshot.addProperty("nameConversation", "请根据首条委托调用 atelier_team op=title name=简短会话名，无需征求确认。");
        }
        if (site && assignment == null) {
            design.describe(snapshot);
        } else if (site) {
            assignment.lead().design().describe(snapshot);
            assignment.describe(snapshot);
        }

        var grant = constructionPaused && (site || isolatedOnly())
                ? (site ? InstructionScope.WORLD : InstructionScope.ISOLATED)
                : null;
        if (!appendQueued(text, snapshot, grant)) {
            queueInput(text, snapshot, grant, site);
        }
        deliver();
        if (assignment == null) {
            conversations.checkpoint();
        }
        return true;
    }

    private void queueInput(String text, JsonObject snapshot, InstructionScope grant, boolean site) {
        var message = mailbox.submit(text, snapshot, destination);
        lastPlayerInput = message.id();
        if (grant != null) {
            resumeMessages.put(message.id(), grant);
        }
        var playerLine = new Line(I18n.get("atelier.you"), text, "", true);
        outbox.put(message.id(), playerLine);
        var marker = new Point(message.id(), UUID.randomUUID(), tasks.steps(), tasks.unverified(),
                new CompletableFuture<>(), new CompletableFuture<>());
        points.put(playerLine, marker);
        if (site) {
            var readable = siteReadLease();
            link.call("rewind_mark", rewindArgs(marker)).whenComplete((answer, failure) -> {
                boolean valid = failure == null && readable.getAsBoolean() && Values.flag(answer, "available", false);
                marker.saved().complete(valid && Values.flag(answer, "persistent", false));
                marker.marked().complete(valid);
            });
            link.wake();
        } else {
            marker.saved().complete(false);
            marker.marked().complete(false);
        }
    }

    boolean constructionPaused() {
        return constructionPaused;
    }

    public void interrupt() {
        interrupt(false, null);
    }

    private void interrupt(boolean restricted, Anchors.Permission permission) {
        outcome = RunState.PAUSED;
        constructionPaused = true;
        preserveQueueEdit();
        cancelRecheck();
        invalidateInstructions();
        if (loop != null) {
            loop.interrupt();
        }

        externalInput.stop(System.currentTimeMillis());
        if (restricted) {
            stop(null, "access", permission);
        } else {
            stop(design.interruptReview(), "player", null);
        }
        discard(destination);
        if (codex != null) {
            codex.interrupt();
        } else {
            for (long id : List.copyOf(outbox.keySet())) {
                if (!channelReceipts.contains(id)) {
                    discard(id);
                }
            }
        }

        conversations.checkpoint();
    }

    private void deliver() {
        if (connecting || api == null && !usageAllowed()) {
            return;
        }
        if (codex != null) {
            codex.deliver();
            return;
        }
        if (claudeChannel) {
            var channel = channelPeer();
            if (channel != null) {
                retryChannel = null;
                mailbox.pushReady(message -> offerChannelMessage(channel, message));
            }
            return;
        }
        if (loop == null) {
            return;
        }

        var messages = mailbox.takeReady();
        if (!messages.isEmpty()) {
            if (!verificationContinuations.isEmpty()) {
                for (var message : messages) {
                    var verification = verificationContinuations.get(message.id());
                    if (verification != null) {
                        loop.verificationInput(message.id(), verification.stage(), verification.ticket());
                    }
                }
            }
            loop.submit(messages);
        }
    }

    private Peer channelPeer() {
        if (activePeer == null) {
            activePeer = bridge.uniqueChannel();
        }
        return activePeer instanceof Peer channel ? channel : null;
    }

    private boolean offerChannelMessage(Peer channel, Mailbox.Message message) {
        long current = generation;
        long lease = authorization;
        long id = message.id();
        String currentScope = scope;
        var status = bridge.offerNotification(channel, McpServer.channelEvent(message),
                receipt -> Minecraft.getInstance().execute(() -> {
                    if (!currentScope.equals(scope) || !channelReceipts.remove(id)) {
                        return;
                    }
                    // A late receipt still owns its transcript line, but not the stopped instruction's lease.
                    if (receipt == LocalBridge.NotificationReceipt.FLUSHED && current == generation
                            && lease == authorization && activePeer == channel && channel.isOpen()) {
                        acknowledgeInstruction(id);
                    } else {
                        resumeMessages.remove(id);
                    }
                    switch (receipt) {
                        case FLUSHED -> mark(id, "atelier.channel_queued");
                        case NOT_SENT -> discard(id);
                        case UNCONFIRMED -> mark(id, "atelier.codex.unknown");
                    }
                }));
        if (status != LocalBridge.NotificationStatus.QUEUED) {
            if (status == LocalBridge.NotificationStatus.BUSY
                    || status == LocalBridge.NotificationStatus.PEER_AT_CAPACITY
                    || status == LocalBridge.NotificationStatus.BRIDGE_AT_CAPACITY) {
                // Retry normal delivery only: a failed expedited send never releases a tool barrier.
                retryChannel = channel;
            }
            return false;
        }
        channelReceipts.add(id);
        return true;
    }

    private void stop(String retained, String source, Anchors.Permission permission) {
        if (assignment != null) {
            assignment.complete(false);
            return;
        }

        authorization++;
        selectionStop = (permission == Anchors.Permission.READ || permission == Anchors.Permission.DENY)
                && (api != null || activePeer != null && activePeer.isOpen())
                        ? new SelectionStop(permission, generation, authorization, lastPlayerInput, activePeer)
                        : null;
        overlays.clearSymmetry();
        cancelCameraSaves();
        resetNativeRequests();
        cancelContinuations();
        team.cancel();
        teamReceipts.clear();
        apiReceipts.clear();
        tasks.pause(source);
        if (retained == null) {
            design.reset();
            results.stop(source.equals("access"));
        }
        requestStop(source.equals("player"), retained, source, retained != null);
    }

    private record SelectionStop(Anchors.Permission permission, long generation, long authorization,
            long lastPlayerInput, McpServer.Peer peer) {
        JsonObject describe() {
            var status = new JsonObject();
            status.addProperty("code", "selection_permission_downgraded");
            status.addProperty("permission", permission.name());
            String access = permission == Anchors.Permission.READ ? "read-only (READ)" : "no access (DENY)";
            status.addProperty("message", "The player changed a selection to " + access
                    + ". Atelier stopped construction. Check action receipts; do not repeat writes.");
            return status;
        }
    }

    private SelectionStop currentSelectionStop() {
        var stopped = selectionStop;
        return stopped != null && constructionPaused && stopped.generation() == generation
                && stopped.authorization() == authorization && stopped.peer() == activePeer
                && (activePeer == null || activePeer.isOpen()) ? stopped : null;
    }

    private static void addSelectionStop(JsonObject response, SelectionStop stopped) {
        var data = new JsonObject();
        data.add("selectionStop", stopped.describe());
        response.getAsJsonArray("content").add(text(data.toString()));
    }

    private void requestStop(boolean replaceReceipt, String retained, String source, boolean resumeReview) {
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
        if (replaceReceipt || lastStop == null || !lastStop.has("actions")) {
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
            if (resumeReview) {
                design.resumeReview(retained);
            }

            int cancelledPlans = reply.has("cancelledPlans") ? reply.get("cancelledPlans").getAsInt() : 0;
            var actions = reply.getAsJsonArray("actions");
            link.observeStop(actions, reports -> {
                if (AtelierClient.inWorkLevel(currentWorld) && stopSequence == sequence
                        && (replaceReceipt || !reports.isEmpty() || cancelledPlans > 0 || !lastStop.has("actions"))) {
                    recordStop(reports, cancelledPlans, reply);
                }
            });
        });
    }

    private void recordStop(List<JsonObject> actions, int cancelledPlans, JsonObject receiptPage) {
        int changed = 0;
        int outstanding = 0;
        boolean incomplete = Values.flag(receiptPage, "receiptIncomplete", false);
        boolean settling = incomplete;
        boolean located = false;
        var receipts = new JsonArray();
        for (var action : actions) {
            changed += action.get("changed").getAsInt();
            outstanding += action.get("unconfirmed").getAsInt();
            boolean waiting = Values.flag(action, "observationEnded", false)
                    || Set.of("queued", "running", "stopping", "unresolved").contains(Values.text(action, "phase", ""));
            settling |= waiting;
            incomplete |= waiting && (Values.flag(action, "observationEnded", false)
                    || !"stopping".equals(Values.text(action, "phase", ""))
                    || action.get("unconfirmed").getAsInt() == 0);
            var receipt = new JsonObject();

            for (String field : List.of("action", "phase", "changed", "unconfirmed", "lastChanged", "bounds",
                    "observationEnded", "check")) {
                if (action.has(field)) {
                    receipt.add(field, action.get(field).deepCopy());
                }
            }

            receipts.add(receipt);
            located |= !waiting && action.has("lastChanged");
        }
        lastStop = new JsonObject();
        lastStop.addProperty("state", settling || outstanding > 0 ? "unconfirmed" : "confirmed");
        lastStop.addProperty("cancelledPlans", cancelledPlans);
        lastStop.add("actions", receipts);
        if (Values.flag(receiptPage, "receiptIncomplete", false)) {
            for (String field : List.of("receiptIncomplete", "receiptSequence", "actionNextOffset", "actionTotal")) {
                if (receiptPage.has(field)) {
                    lastStop.add(field, receiptPage.get(field));
                }
            }
        }
        boolean unknown = incomplete || settling && !located;
        stopNotice = unknown ? I18n.get("atelier.unknown") : I18n.get("atelier.stopped", changed, outstanding);
    }

    public void history(boolean redo) {
        var currentWorld = world;
        if (currentWorld == null || currentWorld != AtelierClient.workLevel()) {
            return;
        }
        if (!usageAllowed()) {
            setNotice(externalAccessProblem());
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

    void actionRedacted(String id) {
        if (id.equals(historyAction)) {
            setNotice(I18n.get("atelier.unknown"));
        }
        if (lastStop == null || !lastStop.has("actions") || !lastStop.getAsJsonArray("actions").asList()
                .removeIf(item -> id.equals(Values.required(item.getAsJsonObject(), "action")))) {
            return;
        }

        lastStop.remove("cancelledPlans");
        if (Values.flag(lastStop, "receiptIncomplete", false)) {
            link.clearStopObservation();
            removeStopCursor(lastStop);
        }
        showUnknownStop();
    }

    private static void removeStopCursor(JsonObject receipt) {
        receipt.remove("receiptSequence");
        receipt.remove("actionNextOffset");
        receipt.remove("actionTotal");
    }

    private void redactStop() {
        stopSequence++;
        link.clearStopObservation();
        lastStop = new JsonObject();
        showUnknownStop();
    }

    private void showUnknownStop() {
        lastStop.addProperty("state", "unknown");
        stopNotice = I18n.get("atelier.unknown");
    }

    private void reconcileHistory() {
        String action = historyAction;
        if (action == null) {
            return;
        }

        var readable = siteReadLease();
        var request = new JsonObject();
        request.addProperty("op", "status");
        request.addProperty("action", action);
        link.call("atelier_action", request).thenAccept(report -> {
            if (readable.getAsBoolean() && action.equals(historyAction)) {
                historyProgress(report);
            }
        });
    }

    void historyProgress(JsonObject report) {
        if (historyAction == null || world != AtelierClient.workLevel()
                || !historyAction.equals(Values.text(report, "action", ""))) {
            return;
        }

        String phase = Values.text(report, "phase", "");
        if ("complete".equals(phase) || "conflict".equals(phase) || "stopped".equals(phase)) {
            if (report.get("unconfirmed").getAsInt() > 0) {
                notice = I18n.get("atelier.unknown");
                return;
            }

            String status = report.has("reasonCode") ? rewindReason(report) : I18n.get("atelier.preview." + phase);
            setNotice(I18n.get("atelier.history_done", report.get("changed").getAsInt(),
                    report.get("skipped").getAsInt(), status));
        }
    }

    private static final long NATIVE_TURN_WAIT_NANOS = 5_000_000_000L;
    private final Map<String, NativePromptRoute> nativePrompts = new HashMap<>();

    private final class NativePromptRoute {
        private final CodexSocket connection;
        private final McpServer.Peer peer;
        private final String thread;
        private final List<String> parents;
        private final BooleanSupplier live;
        private final CodexRequests requests;
        private String turn;
        private long waitingUntil;
        private boolean verificationExpired;
        private boolean assigned;

        private NativePromptRoute(CodexSocket connection, McpServer.Peer peer, String thread, List<String> parents,
                BooleanSupplier live) {
            this.connection = connection;
            this.peer = peer;
            this.thread = thread;
            this.parents = parents;
            this.live = live;
            requests = new CodexRequests(prompt -> {
                var worker = worker();
                return worker == null ? CompletableFuture.completedFuture(null) : team.codexPrompt(prompt, worker);
            }, (id, result) -> {
                var answers = result.getAsJsonObject("answers");
                if (answers != null && !answers.isEmpty() && worker() == null) {
                    result = new JsonObject();
                    result.add("answers", new JsonObject());
                }
                connection.respond(id, result);
            }, team::promptRejected);
        }

        private Team.Agent worker() {
            var worker = live.getAsBoolean() ? nativeAgents.worker(thread) : null;
            return worker != null && worker.active() ? worker : null;
        }

        private void prompt(JsonObject event) {
            if (worker() == null) {
                requests.decline(event);
                return;
            }
            assigned = true;
            long now = System.nanoTime();
            expireVerification(now);
            if (turn == null && !verificationExpired) {
                if (waitingUntil == 0) {
                    waitingUntil = now + NATIVE_TURN_WAIT_NANOS;
                }
                requests.awaitTurn(event, thread);
            } else {
                requests.event(event, thread, turn);
            }
        }

        private void expireVerification(long now) {
            if (waitingUntil != 0 && now - waitingUntil >= 0) {
                waitingUntil = 0;
                verificationExpired = true;
                requests.verifiedTurn(null);
            }
        }

        private void started(String id) {
            if (id.isBlank() || id.equals(turn)) {
                return;
            }
            if (turn != null) {
                requests.expireAll();
            }
            turn = id;
            waitingUntil = 0;
            requests.verifiedTurn(id);
        }

        private void close() {
            requests.expireAll();
            connection.unrouteNativeThread(thread);
        }
    }

    private static String nativeTurnId(JsonElement turn) {
        var id = turn instanceof JsonObject object ? object.get("id") : null;
        return id instanceof JsonPrimitive value && value.isString() ? value.getAsString() : "";
    }

    private void closeNativeRoute(String thread) {
        var route = nativePrompts.remove(thread);
        if (route != null) {
            route.close();
        }
    }

    private void resetNativeRequests() {
        nativeAgents.reset();
        List.copyOf(nativePrompts.keySet()).forEach(this::closeNativeRoute);
    }

    private void nativeEvent(JsonObject event) {
        if (!event.has("params") || !event.get("params").isJsonObject()) {
            return;
        }

        var p = event.getAsJsonObject("params");
        String thread = Values.text(p, "threadId", "");
        var route = nativePrompts.get(thread);
        String method = Values.text(event, "method", "");
        if ("thread/closed".equals(method) || "thread/archived".equals(method) || "turn/completed".equals(method)) {
            if (!"turn/completed".equals(method) && codex.thread().equals(thread)) {
                resetNativeRequests();
                return;
            }

            nativeAgents.end(thread, p.get("turn") instanceof JsonObject turn
                    && turn.get("status") instanceof JsonPrimitive status && status.isString()
                    && "completed".equals(status.getAsString()));
            for (var child : List.copyOf(nativePrompts.entrySet())) {
                if (child.getKey().equals(thread) || child.getValue().parents.contains(thread)) {
                    closeNativeRoute(child.getKey());
                }
            }
        } else if (route != null) {
            if (!route.live.getAsBoolean()) {
                closeNativeRoute(thread);
                return;
            }
            switch (method) {
                case "turn/started" -> {
                    route.expireVerification(System.nanoTime());
                    route.started(nativeTurnId(p.get("turn")));
                }
                case "serverRequest/resolved" -> route.requests.event(event, thread, route.turn);
                case "item/tool/requestUserInput", "tool/requestUserInput" -> route.prompt(event);
                default -> route.requests.decline(event);
            }
        }
    }

    private CompletableFuture<List<String>> verifyNative(McpServer.Peer peer, String thread) {
        var main = Minecraft.getInstance();
        var connection = socket;
        var lead = codex.thread();
        var leadPeer = activePeer;
        var sameSession = rewindSession();
        long lease = authorization;
        var live = siteReadLease(() -> sameSession.getAsBoolean() && socket == connection && codex != null
                && lead.equals(codex.thread()) && leadPeer != null && activePeer == leadPeer && leadPeer.isOpen()
                && peer.isOpen() && lease == authorization && !constructionPaused);
        String expected = nativeAgents.challenge(peer, thread);
        long checkpoint = connection.eventCheckpoint();
        return NativeAgents.parents(thread, lead, workspace().limit(true), id -> {
            var params = new JsonObject();
            params.addProperty("threadId", id);
            params.addProperty("includeTurns", false);
            return connection.request("thread/read", params).thenApply(answer -> answer.getAsJsonObject("thread"));
        }).thenComposeAsync(parents -> {
            if (!live.getAsBoolean() || !expected.equals(nativeAgents.challenge(peer, thread))) {
                throw new IllegalStateException("Native agent connection changed");
            }

            var caller = new JsonObject();
            caller.addProperty("id", thread);
            return CodexThreads.verify(connection, caller, expected).thenApply(verified -> parents);
        }, main).thenApplyAsync(parents -> {
            if (!live.getAsBoolean() || !expected.equals(nativeAgents.challenge(peer, thread))) {
                throw new IllegalStateException("Native agent connection changed");
            }

            var ancestry = new ArrayList<>(parents);
            ancestry.add(lead);
            closeNativeRoute(thread);
            connection.routeNativeThread(thread, ancestry, checkpoint);
            var route = new NativePromptRoute(connection, peer, thread, parents, live);
            nativePrompts.put(thread, route);

            var query = new JsonObject();
            query.addProperty("threadId", thread);
            query.addProperty("limit", 1);
            query.addProperty("itemsView", "summary");
            connection.request("thread/turns/list", query).thenAcceptAsync(reply -> {
                if (nativePrompts.get(thread) != route || !route.live.getAsBoolean() || route.turn != null) {
                    return;
                }

                route.expireVerification(System.nanoTime());
                if (!route.verificationExpired && reply.get("data") instanceof JsonArray turns && !turns.isEmpty()
                        && turns.get(0) instanceof JsonObject turn && turn.get("status") instanceof JsonPrimitive status
                        && status.isString() && "inProgress".equals(status.getAsString())) {
                    route.started(nativeTurnId(turn));
                }
            }, main);
            return parents;
        }, main);
    }

    private CompletableFuture<Boolean> requestNativeDecision(String task) {
        var delivered = new CompletableFuture<Boolean>();
        if (!continueTeam(task, true, receipt -> delivered.complete(receipt == CodexChat.Delivery.ACCEPTED))) {
            delivered.complete(false);
        }

        return delivered;
    }

    private boolean inToolWorld() {
        return world != null && world == AtelierClient.workLevel();
    }

    private CompletableFuture<JsonObject> call(long session, McpServer.Peer peer, String tool, JsonObject args) {
        return call(session, peer, tool, args, new McpServer.Caller("", ""));
    }

    private CompletableFuture<JsonObject> call(long session, McpServer.Peer peer, String tool, JsonObject args,
            McpServer.Caller caller) {
        var client = Minecraft.getInstance();
        var result = new CompletableFuture<JsonObject>();
        client.execute(() -> {
            if (conversations.removed(this) || generation != session || !inToolWorld()) {
                result.complete(error("This connection is no longer authorized for the current world"));
                return;
            }
            if ((peer != null || assignment != null) && !usageAllowed()) {
                result.complete(accessError());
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
                long permission = accessGeneration();
                int privacy = root.privacyVersion;
                nativeAgents.request(peer, thread, team.availableWorkers(), workspace().limit(true),
                        () -> verifyNative(peer, thread),
                        (request, scope) -> requestNativeDecision("[Atelier] 原生子代理 " + thread
                                + "（第 " + scope.depth() + " 层）申请调用 " + tool
                                + "。由你决定，不要问玩家。30 秒内用 atelier_agent_reply 传 request=" + request
                                + "，拒绝用 op=deny，允许用 op=allow 并附 delegate 的 name、task、region、可选 area、readOnly。"
                                + "只授权你明确委派的工作。"
                                + (scope.parent() == null
                                        ? "若主任务已释放目标，允许前先重新 claim。"
                                        : "仅能委派上级已接管的 region=" + scope.parent().region() + " 内的工作。")),
                        System.nanoTime()).whenCompleteAsync((child, failure) -> {
                            var route = nativePrompts.get(thread);
                            if (failure != null && route != null && route.peer == peer
                                    && nativeAgents.worker(thread) == null) {
                                closeNativeRoute(thread);
                            }
                            if (failure != null || generation != session || lease != authorization
                                    || permission != accessGeneration() || !inToolWorld()
                                    || privacy != root.privacyVersion || !usageAllowed() || !peer.isOpen()
                                    || !child.active() || !ready() || constructionPaused) {
                                result.complete(
                                        error("Child access denied or expired. Return the task to the verified lead."));
                                return;
                            }

                            if (route != null && route.peer == peer) {
                                route.assigned = true;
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
                    if (claudeChannel) {
                        activePeer = bridge.uniqueChannel();
                    } else {
                        activePeer = peer;
                    }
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
        long permission = accessGeneration();
        long id = mailbox.beginTool();
        int originalPrivacy = root.privacyVersion;
        String originalScope = scope;
        CompletableFuture<JsonObject> work;

        try {
            if (!requiresSelectionAccess(tool, args) || !usageAllowed() || selectionReady()) {
                work = invokeCaller(tool, args, child, peer);
            } else {
                work = root.access.thenCompose(ignored -> {
                    if (session != generation || !inToolWorld() || permission != accessGeneration()
                            || originalPrivacy != root.privacyVersion || lease != authorization) {
                        throw new IllegalStateException("Selection access changed before dispatch. Recheck context.");
                    }
                    return invokeCaller(tool, args, child, peer);
                });
            }
        } catch (RuntimeException failure) {
            work = CompletableFuture.failedFuture(failure);
        }

        work.whenCompleteAsync((output, failure) -> {
            mailbox.finishTool(id);
            var cause = failure == null ? null : unwrap(failure);
            if (generation != session || authorization != lease || permission != accessGeneration()
                    || !inToolWorld() || peer != null && !peer.isOpen()) {
                var response = cause instanceof ServerLink.UnconfirmedReply unknown
                        ? content(unknown.result())
                        : error("Access, world or connection changed. Check the outcome; do not repeat a write.");
                var stopped = currentSelectionStop();
                // The old payload remains invalid. Only a call from the lease just interrupted may see why.
                if (stopped != null && stopped.authorization() == lease + 1 && generation == session
                        && permission == accessGeneration() && inToolWorld() && originalScope.equals(scope)
                        && (child != null || stopped.peer() == peer) && (peer == null || peer.isOpen())) {
                    addSelectionStop(response, stopped);
                }
                result.complete(response);
                return;
            }
            if (originalPrivacy != root.privacyVersion) {
                deliver();
                var rejected = Values.error(
                        "Selection access changed after dispatch. Check the outcome; do not repeat the write.");
                if (cause == null || cause instanceof ServerLink.UnconfirmedReply) {
                    ServerLink.addAllocationRecovery(tool, args, rejected);
                }
                result.complete(content(rejected));
                return;
            }

            deliver();
            // Channel mail has its own admission and receipt; do not bypass a rejected push in a tool reply.
            var messages = localMcp() && !claudeChannel && usageAllowed() ? takePlayerMessages() : null;
            var response = cause == null
                    ? output
                    : cause instanceof ServerLink.UnconfirmedReply unknown
                            ? content(unknown.result())
                            : error(describe(cause));
            var stopped = originalScope.equals(scope) ? currentSelectionStop() : null;
            if (cause == null && "atelier_context".equals(tool) && !args.has("help") && !args.has("message_id")) {
                output.addProperty("constructionPaused", constructionPaused);
                if (stopped != null) {
                    output.add("selectionStop", stopped.describe());
                }
                response = content(output);
            } else if (stopped != null) {
                addSelectionStop(response, stopped);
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
            result.complete(response);
        }, client);
    }

    CompletableFuture<JsonObject> invoke(String tool, JsonObject args) {
        return invokeCaller(tool, args, null, null);
    }

    private CompletableFuture<JsonObject> invokeCaller(String tool, JsonObject args, Team.Agent child,
            McpServer.Peer peer) {
        ToolCatalog.expandOptions(tool, args);
        if (tool.equals("atelier_build")) {
            ToolCatalog.checkBuildParts(args);
        }

        if (child != null) {
            return child.invoke(tool, args, this, peer);
        }
        if (assignment != null) {
            return assignment.invoke(tool, args, this, peer);
        }

        return invoke(tool, args, team.external(args), this, peer);
    }

    CompletableFuture<JsonObject> invoke(String tool, JsonObject args, Team.Agent worker, AtelierSession caller,
            McpServer.Peer peer) {
        // Only the session can supply routing, review and ownership metadata.
        args.remove("review");
        args.remove("revisePresented");
        args.remove("conversation");
        args.remove("keepDesign");
        args.remove("stopSource");
        args.remove("assignment");
        args.remove("reserved");
        args.remove("agent");

        if (!usageAllowed() && (worker != null || requiresUsage(tool, args))) {
            return CompletableFuture.completedFuture(accessError());
        }
        if (requiresSelectionAccess(tool, args) && !selectionReady()) {
            var failure = Values.error(I18n.get("atelier.access_failed"));
            failure.addProperty("code", "access_pending");
            return CompletableFuture.completedFuture(content(failure));
        }

        if (design.superseded()
                && (changesWorld(tool, args) || tool.equals("atelier_team") && requiresInstruction(tool, args)
                        || tool.equals("atelier_agent_reply")
                        || tool.equals("atelier_action") && "claim".equals(Values.text(args, "op", "")))) {
            return CompletableFuture.completedFuture(error("Player started original design. End this review."));
        }

        if (worker != null) {
            worker.check(tool, args);
        }

        if (constructionPaused && (tool.equals("atelier_nbt")
                || tool.equals("atelier_structure") && "export".equals(Values.text(args, "op", "")))) {
            // Stopped diagnostics may inspect loaded blocks, but must not request absent chunks.
            args.addProperty("load", false);
        }
        if (constructionPaused && requiresInstruction(tool, args)
                && (worker != null || !authorizedTrial(tool, args))) {
            if (tool.equals("atelier_survey") || tool.equals("atelier_section")) {
                return CompletableFuture.completedFuture(
                        error("Construction paused. Use load=false for passive survey or section diagnostics."));
            }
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
            case "atelier_axiom" -> link.call(tool, args)
                    .thenApply(reply -> content(worker == null ? reply : worker.role().scopeAxiom(reply)));
            case "atelier_axiom_query" -> queryAxiom(args, worker);
            case "atelier_scratch" -> invokeScratch(tool, args, worker, caller, peer);
            case "atelier_structure" -> switch (Values.required(args, "op")) {
                case "inspect", "list" -> browseBlueprints(args);
                default -> invokeEdit(tool, args, worker);
            };
            case "atelier_axiom_edit", "atelier_build", "atelier_stamp", "atelier_shape", "atelier_terrain",
                    "atelier_nbt" ->
                invokeEdit(tool, args, worker);
            case "atelier_section", "atelier_survey" -> invokeSurvey(tool, args);
            case "atelier_entity" -> invokeEntities(args);
            case "atelier_project" -> invokeProject(tool, args);
            default -> throw new IllegalArgumentException("Unknown Atelier tool");
        };
    }

    private CompletableFuture<JsonObject> answerAgent(JsonObject args, Team.Agent worker) {
        if (worker != null || codex == null || !ready()) {
            throw new IllegalStateException("No active Codex lead.");
        }
        return CompletableFuture.completedFuture(content(team.answerNative(args)));
    }

    private CompletableFuture<JsonObject> invokeTeam(JsonObject args, Team.Agent worker) {
        String op = Values.required(args, "op");
        return team.call(worker, args).thenApply(reply -> {
            if (op.equals("status")) {
                boolean readable = siteReadable() && selectionReady();
                for (var item : reply.getAsJsonArray("agents")) {
                    var agent = item.getAsJsonObject();
                    var area = anchors.find(agent.get("region").getAsInt());
                    if (!readable || area == null || anchors.hidden(area.bounds())) {
                        agent.remove("region");
                        agent.remove("report");
                    }
                }
            }
            return content(reply);
        });
    }

    private CompletableFuture<JsonObject> updateSchedule(JsonObject args, Team.Agent worker) {
        if (worker != null) {
            throw new IllegalStateException("Only the lead manages the schedule.");
        }
        if ("get".equals(Values.text(args, "op", "")) && (!siteReadable() || !selectionReady())) {
            var schedule = new JsonObject();
            schedule.addProperty("completed", tasks.completed());
            schedule.addProperty("total", tasks.steps().size());
            schedule.addProperty("paused", tasks.paused() || constructionPaused);
            return CompletableFuture.completedFuture(content(schedule));
        }

        var previous = tasks.steps();
        var schedule = tasks.update(args, results.building() && !tasks.awaitingVerification());
        if (!previous.equals(tasks.steps())) {
            taskProgress(previous.isEmpty());
        }

        return CompletableFuture.completedFuture(content(schedule));
    }

    private CompletableFuture<JsonObject> invokeAction(String tool, JsonObject args, Team.Agent worker) {
        String op = Values.text(args, "op", "");
        if (Set.of("repair", "repair_page", "repair_accept", "repair_replan", "repair_end").contains(op)) {
            if (worker != null || constructionPaused && !op.equals("repair_page") || !selectionReady()) {
                throw new IllegalStateException("Repair unavailable");
            }

            return results.repair(args).thenApply(AtelierSession::content);
        }
        if (op.equals("claim")) {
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

        if (op.equals("present")) {
            return design.submitComplete().thenApply(AtelierSession::content);
        }

        if (op.equals("finish")) {
            if (team.blocksDelivery()) {
                return CompletableFuture.completedFuture(error("Finish delegated work and questions first."));
            }
            if (design.unfinished()) {
                return CompletableFuture.completedFuture(
                        error("Resolve pending edits and present the complete design, or stop to abandon it."));
            }
            if (design.hasDraft() && !design.reviewing() && !design.locked()) {
                design.discard();
            }
            if (!managedModel()) {
                answered("local");
                finishRun(true);
            }

            overlays.clearSymmetry();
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
            return CompletableFuture.completedFuture(content(ToolCatalog.help(
                    Values.required(args, "help"), vision(), managedModel(),
                    worker == null ? ToolRole.LEAD : worker.role())));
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

            if (!usageAllowed()) {
                return CompletableFuture.completedFuture(accessError());
            }
            if (!siteReadable()) {
                return CompletableFuture.completedFuture(siteReadError());
            }
            if (!selectionReady()) {
                return CompletableFuture.completedFuture(error(I18n.get("atelier.access_failed")));
            }
            var selection = new JsonObject();
            codex.addSelection(selection, Values.required(args, "message_id"), anchors::readableSnapshot);
            return CompletableFuture.completedFuture(selection.has("submitted")
                    ? content(selection)
                    : error("No saved selection for that message. Check selection in the original input or "
                            + "submittedMessages in atelier_context."));
        }
        // Add the pause state when the reply's player-message delivery is known.
        boolean readable = siteReadable() && selectionReady();
        var snapshot = contextSnapshot(readable);
        if (readable) {
            if (worker != null) {
                worker.describe(snapshot);
            }
            return includeReceipts(snapshot);
        }
        if (lastStop != null) {
            var status = new JsonObject();
            status.add("state", lastStop.get("state"));
            snapshot.add("lastStop", status);
        }
        return CompletableFuture.completedFuture(snapshot);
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
            if (actions.asList()
                    .removeIf(item -> !visible.contains(Values.required(item.getAsJsonObject(), "action")))) {
                removeStopCursor(stopped);
            }
            if (!actions.isEmpty()) {
                boolean pending = Values.flag(stopped, "receiptIncomplete", false)
                        || actions.asList().stream().map(item -> item.getAsJsonObject())
                                .anyMatch(item -> Set.of("queued", "running", "stopping")
                                        .contains(Values.text(item, "phase", ""))
                                        || Values.flag(item, "observationEnded", false)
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
        var mark = anchors.mark(args);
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

        if (!siteReadable()) {
            return CompletableFuture.completedFuture(siteReadError());
        }

        var capture = pictures.capture(args, design.readVersion(args));
        if (args.has("save")) {
            // Cancel the camera write continuation even if the image is still rendering.
            cameraSaves.add(capture);
            capture.whenCompleteAsync((reply, failure) -> cameraSaves.remove(capture), Minecraft.getInstance());
        }
        return capture;
    }

    private void cancelCameraSaves() {
        while (!cameraSaves.isEmpty()) {
            var pending = cameraSaves.iterator();
            var save = pending.next();
            pending.remove();
            save.cancel(false);
        }
    }

    private CompletableFuture<JsonObject> sharedAnnotation(JsonObject args) {
        boolean read = SharedAnnotation.readOnly(args);
        String origin = scope;
        args.addProperty("conversation", origin);
        var config = args.getAsJsonObject("config");
        String url = config.has("url") ? Values.required(config, "url") : null;
        if (url != null) {
            SharedOverlays.requireImage(url, this::playerImage);
        }
        var granted = consentLease();
        return link.call("annotation_shared", args).thenCompose(reply -> {
            var ticket = reply.remove("annotationTicket");
            if (ticket == null) {
                return CompletableFuture.completedFuture(reply);
            }
            if (read || !granted.getAsBoolean() || !origin.equals(scope)) {
                return CompletableFuture.completedFuture(Values.error("Shared annotation approval expired."));
            }
            return team.confirmAnnotation(reply, () -> {
                if (!granted.getAsBoolean() || !consentReady() || !origin.equals(scope)) {
                    return CompletableFuture.completedFuture(Values.error("Shared annotation approval expired."));
                }
                if (url != null) {
                    SharedOverlays.requireImage(url, this::playerImage);
                }
                var approval = new JsonObject();
                approval.addProperty("conversation", origin);
                approval.add("annotationTicket", ticket);
                return link.call("annotation_commit", approval);
            });
        }).thenApply(AtelierSession::content);
    }

    private CompletableFuture<JsonObject> queryAxiom(JsonObject args, Team.Agent worker) {
        if (!siteReadable()) {
            return CompletableFuture.completedFuture(siteReadError());
        }
        if (SharedAnnotation.requested(args)) {
            return sharedAnnotation(args);
        }
        if (!AxiomTool.find(Values.required(args, "op")).metadataOnly(args)) {
            String version = design.readVersion(args);
            if (version != null) {
                args.addProperty("review", version);
            }
        }

        args.addProperty("conversation", scope);
        var readable = siteReadLease();
        long grant = authorization;
        return AxiomRunner
                .query(link, args, overlays,
                        () -> readable.getAsBoolean() && grant == authorization && ready()
                                && (worker == null || worker.active()))
                .thenApply(AtelierSession::content);
    }

    private CompletableFuture<JsonObject> invokeScratch(String tool, JsonObject args, Team.Agent worker,
            AtelierSession caller, McpServer.Peer peer) {
        String op = Values.required(args, "op");
        if ("renew".equals(op)) {
            return renewScratch(Values.id(args, "lease"), worker, caller, peer).thenApply(AtelierSession::content);
        }

        args.addProperty("conversationTitle", title());
        args.addProperty("conversation", scope);
        args.addProperty("operator", worker == null ? 0 : worker.id());
        if (worker != null) {
            args.addProperty("operatorName", worker.name());
        }

        if (op.equals("ponder") && (PonderData.query(args) || "load".equals(Values.text(args, "action", "")))) {
            return readPonder(args, worker, caller, peer).thenApply(AtelierSession::content);
        }

        if (!changesWorld(tool, args)) {
            if ("allocate".equals(op) && !args.has("request")) {
                args.addProperty("request", UUID.randomUUID().toString());
            } else if ("import".equals(op)) {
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

    private CompletableFuture<JsonObject> readPonder(JsonObject args, Team.Agent worker, AtelierSession caller,
            McpServer.Peer peer) {
        boolean query = PonderData.query(args);
        // Compilation can span ticks. Keep the original grants until the lesson is ready to send.
        var session = consentLease(rewindSession());
        var source = caller == this ? session : caller.consentLease(caller.rewindSession());
        long permission = accessGeneration();
        int privacy = privacyVersion();
        BooleanSupplier current = () -> session.getAsBoolean() && (caller == this || source.getAsBoolean())
                && usageAllowed() && permission == accessGeneration() && privacy == privacyVersion()
                && (peer == null || peer.isOpen()) && (worker == null || worker.active())
                && (query || selectionReady() && (!constructionPaused
                        || worker == null && authorizedTrial("atelier_scratch", args)));
        var reading = PonderReader.read(args, current);
        if (query) {
            return reading;
        }
        return reading.thenCompose(lesson -> {
            if (!current.getAsBoolean()) {
                throw new IllegalStateException("Ponder access changed. No lesson was sent.");
            }
            // Do not attach the compiled frames to the model's request or conversation history.
            var request = args.deepCopy();
            request.add("lesson", lesson);
            return AtelierClient.trial(request);
        });
    }

    private BooleanSupplier renewalLease() {
        if (!isolatedOnly()) {
            var consent = consentLease();
            return () -> consent.getAsBoolean() && designConsentReady();
        }
        // An isolated draft can be renewed under the same player instruction without a live-world read grant.
        var session = rewindSession();
        long permission = accessGeneration();
        int privacy = privacyVersion();
        return consentLease(() -> session.getAsBoolean() && ready() && confirmedCamera() && isolatedOnly()
                && trialGrant == authorization && permission == accessGeneration() && privacy == privacyVersion());
    }

    private CompletableFuture<JsonObject> renewScratch(UUID lease, Team.Agent worker, AtelierSession caller,
            McpServer.Peer peer) {
        var consent = renewalLease();
        var callerConsent = caller == this ? consent : caller.renewalLease();
        BooleanSupplier current = () -> consent.getAsBoolean()
                && (caller == this || callerConsent.getAsBoolean())
                && (peer == null || peer.isOpen());
        if (!current.getAsBoolean()) {
            return CompletableFuture.completedFuture(Values.error("Scratch renewal approval is unavailable."));
        }

        // Only the approved management exchange can send the review version back to the server.
        var request = new JsonObject();
        request.addProperty("op", "renewReview");
        request.addProperty("conversation", scope);
        request.addProperty("lease", lease.toString());
        return AtelierClient.scratch(request)
                .exceptionally(
                        failure -> Values.error("Scratch renewal review could not be confirmed. No approval was sent."))
                .thenCompose(review -> {
                    if (!current.getAsBoolean()) {
                        return CompletableFuture.completedFuture(Values.error("Scratch renewal approval expired."));
                    }
                    if (review.has("error")) {
                        return CompletableFuture.completedFuture(Values.error(Values.required(review, "error")));
                    }

                    int number = Values.integer(review, "number", 0, 0, Integer.MAX_VALUE);
                    var version = review.get("renewVersion");
                    if (number == 0 || !(review.get("allocated") instanceof JsonPrimitive allocated)
                            || !allocated.isBoolean() || !(version instanceof JsonPrimitive token) || !token.isString()
                            || token.getAsString().isBlank()) {
                        return CompletableFuture
                                .completedFuture(Values.error("The server did not provide a scratch renewal review."));
                    }
                    return team.renewScratch(worker, number, allocated.getAsBoolean(), current)
                            .thenCompose(decision -> {
                                if (decision.has("error")) {
                                    return CompletableFuture.completedFuture(decision);
                                }
                                if (!Values.flag(decision, "extend", false) || !current.getAsBoolean()) {
                                    return CompletableFuture
                                            .completedFuture(Values.error("Scratch renewal approval expired."));
                                }

                                request.addProperty("op", "renewApprove");
                                request.addProperty("renewVersion", token.getAsString());
                                return AtelierClient.scratch(request).handle((receipt, failure) -> {
                                    if (failure == null && receipt.has("error")) {
                                        return Values.error(Values.required(receipt, "error"));
                                    }
                                    if (failure == null && Values.flag(receipt, "renewed", false)) {
                                        var renewed = new JsonObject();
                                        renewed.addProperty("renewed", true);
                                        return renewed;
                                    }
                                    return Values.error(
                                            "Scratch renewal was not confirmed. Use atelier_scratch read before retrying.");
                                });
                            });
                });
    }

    private void attachIdentity(JsonObject args, Team.Agent worker, boolean reader) {
        String mode = codex != null ? "Codex" : api != null ? apiMode() : claudeChannel ? "Claude" : "MCP";
        // Stopping revokes write authority, not a lead's existing read-only pagination identity.
        String actor = reader ? mode : mode + "-" + authorization;
        args.addProperty("agent", actor + (worker == null ? "" : "/worker-" + worker.id()) + "@" + scope);
        args.addProperty("conversation", scope);
    }

    private CompletableFuture<JsonObject> invokeEdit(String tool, JsonObject args, Team.Agent worker) {
        if (tool.equals("atelier_nbt") && !changesWorld(tool, args)) {
            var version = design.readVersion(args);
            if (version != null) {
                args.addProperty("review", version);
            }

            attachIdentity(args, worker, true);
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
            var block = Values.required(args, "block");
            var parts = new JsonArray();
            for (var mask : NativeShape.masks(args)) {
                var part = new JsonObject();
                part.addProperty("shape", "native");
                part.addProperty("block", block);
                part.add("mask", mask);
                parts.add(part);
            }
            args.add("parts", parts);
            tool = "atelier_build";
        }

        if (!args.has("request")) {
            args.addProperty("request", UUID.randomUUID().toString());
        } else if (changesWorld(tool, args)) {
            args.addProperty("request", Values.id(args, "request").toString());
        }
        if (!tool.equals("atelier_scratch")) {
            presets.attach(args);
        }

        attachIdentity(args, worker, false);
        if (changesWorld(tool, args)) {
            team.guard(worker, args);
        }

        boolean pausedPreview = constructionPaused && tool.equals("atelier_structure")
                && "export".equals(Values.text(args, "op", "")) && Values.flag(args, "preview", false);
        long fileLease = authorization;
        long permission = accessGeneration();
        var fileWorld = AtelierClient.workLevel();
        BooleanSupplier liveFile = () -> (!constructionPaused || pausedPreview)
                && fileLease == authorization && permission == accessGeneration()
                && usageAllowed() && AtelierClient.inWorkLevel(fileWorld) && ready()
                && (worker == null || worker.active());
        if (!tool.equals("atelier_action") && changesWorld(tool, args)) {
            String operation = tool;
            return design.submit(args, () -> exchangeEdit(operation, args, liveFile, worker == null))
                    .thenApply(AtelierSession::content);
        }

        if (tool.equals("atelier_structure")) {
            return transferBlueprint(args, liveFile).thenApply(AtelierSession::content);
        }
        if (tool.equals("atelier_action") && "stop".equals(Values.text(args, "op", ""))) {
            return design.stop(args).thenApply(AtelierSession::content);
        }

        return link.call(tool, args).thenApply(AtelierSession::content);
    }

    private CompletableFuture<JsonObject> exchangeEdit(String tool, JsonObject args, BooleanSupplier liveFile,
            boolean lead) {
        return switch (tool) {
            case "atelier_axiom_edit" -> AxiomRunner.edit(link, args, lead ? overlays : null,
                    () -> liveFile.getAsBoolean() && !constructionPaused);
            case "atelier_structure" -> transferBlueprint(args, liveFile);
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
            if (!mapImage || !result.has("rows")) {
                return content(result);
            }

            var picture = SurveyMap.image(result);
            if (!Values.flag(args, "detail", false)) {
                result.remove("rows");
            }

            var reply = content(result);
            reply.getAsJsonArray("content").add(picture);
            return reply;
        });
    }

    private CompletableFuture<JsonObject> projectRequest(String tool, JsonObject args) {
        var level = world;
        var reply = link.call(tool, args);
        if (!"protect".equals(Values.text(args, "kind", ""))
                || !Set.of("put", "remove").contains(Values.text(args, "op", ""))) {
            return reply;
        }
        return reply.thenCompose(result -> {
            if (result.has("error") || result.has("protectionVersion")) {
                return CompletableFuture.completedFuture(result);
            }
            if (!AtelierClient.inWorkLevel(level) || !selectionReady()) {
                throw new IllegalStateException("Selection state changed while updating the project");
            }
            // The model receives the project receipt only. Administrative data never enters its transcript.
            root.access = new CompletableFuture<>();
            root.finishSelectionLoad(true);
            return root.access.thenApply(ignored -> result);
        });
    }

    private CompletableFuture<JsonObject> browseBlueprints(JsonObject args) {
        if (!args.has("shared") && "inspect".equals(Values.text(args, "op", ""))) {
            return CompletableFuture.completedFuture(content(
                    StructureFiles.inspect(FabricLoader.getInstance().getGameDir(), args)));
        }
        boolean image = Values.flag(args, "image", false);
        if (image && !vision()) {
            return CompletableFuture.completedFuture(error("Use inspect without image for the text height map."));
        }
        args.remove("image");
        return link.call("blueprint_get", args).thenApply(data -> {
            if (!image || data.has("error")) {
                return content(data);
            }
            var thumbnail = SurveyMap.image(data);
            data.remove("rows");
            var result = content(data);
            result.getAsJsonArray("content").add(thumbnail);
            return result;
        });
    }

    private CompletableFuture<JsonObject> transferBlueprint(JsonObject args, BooleanSupplier live) {
        var game = FabricLoader.getInstance().getGameDir();
        return args.has("shared")
                ? BlueprintExchange.exchange(game, link, args, live,
                        changesWorld("atelier_structure", args) ? null : team)
                : StructureFiles.exchange(game, link, args, live);
    }

    private CompletableFuture<JsonObject> invokeEntities(JsonObject args) {
        boolean read = AtelierPackets.readOnly("atelier_entity", args);
        if (!read && (design.hasDraft() || results.building())) {
            return CompletableFuture.completedFuture(error("Finish or discard the current block design first."));
        }
        String origin = scope;
        args.addProperty("conversation", origin);
        var granted = consentLease();
        return link.call("atelier_entity", args).thenCompose(reply -> {
            var ticket = reply.remove("entityTicket");
            if (ticket == null) {
                return CompletableFuture.completedFuture(reply);
            }
            if (read || !granted.getAsBoolean() || !origin.equals(scope)) {
                return CompletableFuture.completedFuture(Values.error("Entity approval expired."));
            }
            return team.confirmEntities(reply, () -> {
                if (!granted.getAsBoolean() || !consentReady() || !origin.equals(scope)
                        || design.hasDraft() || results.building()) {
                    return CompletableFuture.completedFuture(Values.error("Entity approval expired."));
                }
                var approval = new JsonObject();
                approval.addProperty("conversation", origin);
                approval.add("entityTicket", ticket);
                return link.call("entity_commit", approval);
            });
        }).thenApply(AtelierSession::content);
    }

    private CompletableFuture<JsonObject> invokeProject(String tool, JsonObject args) {
        args.remove("projectRoots");
        args.remove("protectionVersion");
        args.addProperty("conversation", scope);
        var granted = consentLease();
        return projectRequest(tool, args).thenCompose(result -> {
            if (!result.has("protectionVersion")) {
                return CompletableFuture.completedFuture(result);
            }
            if (!granted.getAsBoolean()) {
                return CompletableFuture.completedFuture(Values.error("Protection approval expired."));
            }

            var version = result.get("protectionVersion");
            return team.confirmProtection(Values.required(args, "name"), result, () -> {
                if (!granted.getAsBoolean() || !consentReady()) {
                    return CompletableFuture.completedFuture(Values.error("Protection approval expired."));
                }

                args.add("protectionVersion", version);
                return projectRequest("atelier_project", args);
            });
        }).thenApply(AtelierSession::content);
    }

    private JsonObject contextSnapshot(boolean readable) {
        var snapshot = readable ? anchors.snapshot(Minecraft.getInstance()) : new JsonObject();
        describeAccess(snapshot);
        if (readable) {
            design.describe(snapshot);
            results.describe(snapshot);
            if (codex != null) {
                codex.addSelection(snapshot, null, anchors::readableSnapshot);
            }
        }

        return snapshot;
    }

    private void describeAccess(JsonObject snapshot) {
        String mode = codex != null ? "Codex" : api == null ? (claudeChannel ? "Claude" : "MCP") : apiMode();
        snapshot.addProperty("mode", mode);
        snapshot.addProperty("title", title());
        snapshot.addProperty("delivery", claudeChannel
                ? "channel"
                : api == null && codex == null ? "next tool result" : "direct");
        snapshot.addProperty("vision", vision());
        snapshot.addProperty("constructionPaused", constructionPaused);
        snapshot.addProperty("usageAllowed", usageAllowed());
        snapshot.addProperty("accessPending", root.accessPending);
        snapshot.addProperty("selectionReady", selectionReady());
        snapshot.add("capabilities", root.capabilities);
    }

    private JsonObject siteReadError() {
        var read = root.capabilities.getAsJsonObject("readWorld");
        boolean pending = "access_pending".equals(Values.text(read, "reason", ""));
        var result = Values.error(pending
                ? "Site read access cannot currently be verified. Recheck context."
                : "Site read access is unavailable. Check capabilities.readWorld in atelier_context.");
        result.addProperty("code", pending ? "access_pending" : "access_revoked");
        return content(result);
    }

    private static boolean requiresUsage(String tool, JsonObject args) {
        return switch (tool) {
            case "atelier_context", "atelier_message", "atelier_axiom" -> false;
            case "atelier_team" -> !Set.of("status", "title").contains(Values.text(args, "op", ""));
            case "atelier_task" -> !"get".equals(Values.text(args, "op", ""));
            case "atelier_survey" -> !coordinateDistance(args);
            default -> true;
        };
    }

    private static boolean requiresSelectionAccess(String tool, JsonObject args) {
        return switch (tool) {
            case "atelier_structure" -> args.has("shared") || !"inspect".equals(Values.text(args, "op", ""));
            case "atelier_scratch" -> !AtelierPackets.readOnly(tool, args);
            default -> requiresUsage(tool, args);
        };
    }

    private static boolean coordinateDistance(JsonObject args) {
        return "distance".equals(Values.text(args, "mode", ""));
    }

    private boolean isolatedOnly() {
        var read = root.capabilities.getAsJsonObject("readWorld");
        return usageAllowed() && selectionReady() && read != null && !Values.flag(read, "allowed", false)
                && !"access_pending".equals(Values.text(read, "reason", ""));
    }

    private boolean authorizedTrial(String tool, JsonObject args) {
        if (trialGrant != authorization || !isolatedOnly()) {
            return false;
        }
        return switch (tool) {
            case "atelier_scratch" -> ScratchSpace.local(args);
            case "atelier_nbt" ->
                "simulate".equals(Values.text(args, "op", "")) && args.has("block") && !args.has("at");
            default -> false;
        };
    }

    private static boolean requiresInstruction(String tool, JsonObject args) {
        String op = Values.text(args, "op", "");
        return switch (tool) {
            case "atelier_action" -> !AtelierPackets.readOnly(tool, args)
                    && !op.equals("wait") && !op.equals("repair_page");
            case "atelier_team" -> !"status".equals(op);
            case "atelier_structure" -> !Set.of("list", "inspect").contains(op)
                    && !("export".equals(op) && Values.flag(args, "preview", false));
            case "atelier_project", "atelier_scratch", "atelier_nbt" -> !AtelierPackets.readOnly(tool, args);
            case "atelier_axiom_query" -> Set.of("annotation", "rebuild", "task_symmetry").contains(op)
                    && !SharedAnnotation.readOnly(args);
            case "atelier_capture" -> args.has("save");
            case "atelier_section" -> !AtelierPackets.readOnly("atelier_survey", args);
            case "atelier_survey" -> !coordinateDistance(args) && !AtelierPackets.readOnly(tool, args);
            case "atelier_mark", "atelier_agent_reply" -> true;
            case "atelier_task" -> !"get".equals(op);
            default -> changesWorld(tool, args);
        };
    }

    static boolean changesWorld(String tool, JsonObject args) {
        String op = Values.text(args, "op", "");
        return switch (tool) {
            case "atelier_axiom_edit", "atelier_build", "atelier_stamp", "atelier_shape", "atelier_terrain" -> true;
            case "atelier_structure" -> "import".equals(op);
            case "atelier_scratch" -> "export".equals(op);
            case "atelier_entity" -> !AtelierPackets.readOnly(tool, args);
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

    private void instructionClaimed(long id) {
        boolean queued = outbox.containsKey(id);
        if (selectionStop != null && id > selectionStop.lastPlayerInput()
                && (queued || pendingLines.containsKey(id))) {
            selectionStop = null;
        }
        if (queued) {
            // The outbox already reports pending work. Only a claimed instruction starts a turn.
            outcome = RunState.WORKING;
        }
        if (id == pendingRecheck) {
            pendingRecheck = 0;
        }
        var verification = verificationContinuations.get(id);
        if (verification != null) {
            results.verificationClaimed(verification.stage(), verification.ticket());
        }
        if ((outbox.containsKey(id) || pendingLines.containsKey(id)) && reviewAccessible()) {
            design.playerInput();
        }
    }

    // A message sent without world read access cannot turn into a world grant on delivery or recovery.
    private void acceptInstruction(InstructionScope grant) {
        if (grant == InstructionScope.WORLD && siteReadable() && selectionReady()) {
            constructionPaused = false;
        } else if (grant == InstructionScope.ISOLATED && isolatedOnly()) {
            trialGrant = authorization;
        }
    }

    private void acknowledgeInstructions(List<Mailbox.Message> accepted) {
        for (var message : accepted) {
            acknowledgeInstruction(message.id());
        }
    }

    private void acknowledgeInstruction(long id) {
        instructionClaimed(id);
        var grant = resumeMessages.remove(id);
        if (outbox.containsKey(id)) {
            acceptInstruction(grant);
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
            reportTeamReceipt(message.id(), CodexChat.Delivery.UNKNOWN, false);
            mark(message.id(), "atelier.attached");
        }

        envelope.add("playerMessages", messages);
        return envelope;
    }

    private void settleApiReceipts(CodexChat.Delivery delivery) {
        if (!apiReceipts.isEmpty()) {
            var delivered = List.copyOf(apiReceipts);
            apiReceipts.clear();
            delivered.forEach(id -> reportTeamReceipt(id, delivery, false));
        }
    }

    private void reportTeamReceipt(long id, CodexChat.Delivery delivery, boolean checkLater) {
        var receipt = checkLater ? teamReceipts.get(id) : teamReceipts.remove(id);
        if (receipt != null) {
            receipt.accept(delivery);
        }
    }

    private void mark(long id, String status) {
        continuations.remove(id);
        boolean unknown = "atelier.codex.unknown".equals(status);
        var verification = unknown ? verificationContinuations.get(id) : verificationContinuations.remove(id);
        if (verification != null && (unknown || "atelier.undelivered".equals(status)
                || "atelier.codex.rejected".equals(status))) {
            results.verificationDeliveryFailed(verification.stage(), verification.ticket(), unknown);
        }
        if (!apiReceipts.contains(id)) {
            var delivery = unknown
                    ? CodexChat.Delivery.UNKNOWN
                    : status.isEmpty() || "atelier.attached".equals(status) || "atelier.channel_queued".equals(status)
                            ? CodexChat.Delivery.ACCEPTED
                            : CodexChat.Delivery.REJECTED;
            reportTeamReceipt(id, delivery, unknown && codex != null);
        }
        var queued = outbox.remove(id);
        var index = pendingLines.remove(id);
        if (queued == null && index == null) {
            return;
        }

        var line = queued == null ? lines.get(index) : queued;
        var sent = new Line(line.author(), line.text(), status, true, 0, 0, false, null,
                status.isEmpty() || status.equals("atelier.attached") || status.equals("atelier.channel_queued"));
        if (index == null) {
            if (unknown && (codex != null || channelReceipts.contains(id))) {
                pendingLines.put(id, lines.size());
            }
            append(sent);
        } else {
            lines.set(index, sent);
            visible = null;
        }

        if (sent.delivered() || unknown) {
            codexLines.move(line, sent);
        } else {
            codexLines.remove(line);
        }
        var boundary = points.remove(line);
        if (boundary != null) {
            points.put(sent, boundary);
        }
    }

    private static JsonObject error(String description) {
        return content(Values.error(description));
    }

    void scratchControl(JsonObject event) {
        int number = event.get("number").getAsInt();
        String key = "scratch:" + number;
        String state = Values.required(event, "scratchState");
        boolean created = Values.flag(event, "created", false);
        boolean frozen = state.equals("frozen");
        boolean ended = state.equals("released");
        var label = Component.translatable("atelier.scratch.name", number);
        var text = ended
                ? Component.translatable("atelier.scratch.ended", label)
                : Component.translatable("atelier.scratch.control", label,
                        Component.translatable("atelier.scratch." + state));
        var row = new Line("", text.getString(), ended ? "scratchEnded" : key, false, 0, 0, true, text);
        if (created) {
            append(row);
        } else {
            for (int i = lines.size() - 1; i >= 0; i--) {
                if (lines.get(i).status().equals(key)) {
                    lines.set(i, row);
                    visible = null;
                    break;
                }
            }
        }
        workspace.notices().scratch(this, key, ended ? null : text, created || frozen);
    }

    void scratchUnavailable() {
        event(I18n.get("atelier.scratch.unavailable"), 0, 0);
        continueQuestion("[Atelier] 临时草稿维度创建失败，请检查服务器存储及模组。草稿仍在排队，稍后用 read 重试或用 release 释放");
    }

    void scratchReset(int diskMiB) {
        String retained = "租约、静态设计和排队顺序保留，试跑结果已清除。请用 read 核对状态。";
        if (diskMiB > 0) {
            event(I18n.get("atelier.scratch.diskReset", diskMiB), 0, 0);
            continueQuestion("[Atelier] 草稿维度临时文件超过 " + diskMiB
                    + " MiB，受影响的草稿已冻结，需管理员恢复。" + retained);
            return;
        }

        event(I18n.get("atelier.scratch.reset"), 0, 0);
        continueQuestion("[Atelier] 草稿维度异常，已停止试跑并回收临时维度。" + retained);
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

    private static final class CodexLines {
        private final Map<Line, CodexMessage> entries = new IdentityHashMap<>();
        private final Map<String, Line> items = new HashMap<>();
        private final Map<String, Line> submissions = new HashMap<>();

        CodexMessage get(Line line) {
            return entries.get(line);
        }

        Line find(String itemId, String clientId) {
            var item = items.get(itemId);
            if (item != null || clientId == null) {
                return item;
            }
            var submitted = submissions.get(clientId);
            return submitted != null && entries.get(submitted).itemId() == null ? submitted : null;
        }

        void put(Line line, CodexMessage identity) {
            remove(line);
            entries.put(line, identity);
            if (identity.itemId() != null) {
                items.put(identity.itemId(), line);
            }
            if (identity.clientId() != null) {
                submissions.put(identity.clientId(), line);
            }
        }

        void move(Line old, Line line) {
            var identity = remove(old);
            if (identity != null) {
                put(line, identity);
            }
        }

        CodexMessage remove(Line line) {
            var identity = entries.remove(line);
            if (identity != null) {
                if (items.get(identity.itemId()) == line) {
                    items.remove(identity.itemId());
                }
                if (submissions.get(identity.clientId()) == line) {
                    submissions.remove(identity.clientId());
                }
            }
            return identity;
        }
    }

    private static final class CodexView {
        private final CodexTranscript transcript = new CodexTranscript();
        private UUID bridgeId;
        private List<Line> lines = List.of();
        private CodexLines identities = new CodexLines();
        private Map<Long, Integer> receipts = Map.of();
        private final Map<Line, UUID> workPoints = new IdentityHashMap<>();
    }

    private record RestoreSelection(Mode mode, String provider) {
        boolean matches(Workspace workspace) {
            return workspace.selectedMode() == mode && Objects.equals(workspace.selectedProvider(), provider);
        }
    }

    private record SubscriptionRestoreSource(Supplier<SignIn> login,
            Function<Supplier<CompletableFuture<String>>, CompletableFuture<List<ModelChoice>>> catalog,
            Function<Supplier<CompletableFuture<String>>, PlanInference> inference) {
    }

    private record SubscriptionRestore(SignIn login, SignIn.Account account, RestoreSelection selection,
            ClientLevel world, ClientPacketListener connection, String scope,
            long generation, long authorization, long accessGeneration, CompletableFuture<Void> access) {
    }

    private record Subscription(SignIn signIn, String label) {
    }
}
