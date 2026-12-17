package dev.axiomatelier.client;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Supplier;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.resources.language.I18n;

import dev.axiomatelier.bridge.LocalBridge;
import dev.axiomatelier.bridge.LocalBridge.Peer;
import dev.axiomatelier.client.camera.PictureTools;
import dev.axiomatelier.client.ui.AtelierScreen;
import dev.axiomatelier.client.ui.AtelierScreen.Line;
import dev.axiomatelier.client.ui.ConnectionScreen;
import dev.axiomatelier.geometry.ShapeMask;
import dev.axiomatelier.protocol.AgentLoop;
import dev.axiomatelier.protocol.CodexChat;
import dev.axiomatelier.protocol.CodexSocket;
import dev.axiomatelier.protocol.CodexThreads;
import dev.axiomatelier.protocol.CodexTranscript;
import dev.axiomatelier.protocol.Mailbox;
import dev.axiomatelier.protocol.McpServer;
import dev.axiomatelier.protocol.ModelConnection;
import dev.axiomatelier.protocol.ToolCatalog;
import dev.axiomatelier.protocol.Values;
import dev.axiomatelier.subscription.PlanInference;
import dev.axiomatelier.subscription.SignIn;

/** One local player's conversation and the tools authorized for the current world. */
public final class AtelierSession implements AtelierScreen.Session {
    private static final int RECENT_THREADS = 4;

    private final Anchors anchors = new Anchors();
    private final ServerLink link = new ServerLink();
    private final PictureTools pictures = new PictureTools(link);
    private final Mailbox mailbox = new Mailbox();
    private final List<Line> lines = new ArrayList<>();
    private List<Line> visible;
    private final Map<Long, Integer> pendingLines = new HashMap<>();
    private final List<Line> undelivered = new ArrayList<>();
    private final Path directory = FabricLoader.getInstance().getConfigDir().resolve("axiom-atelier");
    private ClientLevel world;
    private LocalBridge bridge;
    private Peer activePeer;
    private boolean claudeChannel;
    private volatile boolean codexCatalog;
    private CodexSocket socket;
    private CodexChat codex;
    private boolean connecting;
    private String lastThread = "";
    private String probe;
    private final Map<String, Peer> probedPeers = new HashMap<>();
    private final Map<String, CodexView> codexViews = new LinkedHashMap<>(RECENT_THREADS, 0.75f, true);
    private ModelConnection api;
    private Subscription subscription;
    private CompletableFuture<Boolean> pendingSignOut;
    private AgentLoop loop;
    private long apiTurnStartedNanos;
    private long generation;
    private long authorization;
    private String destination;
    private String displayDestination;
    private String pendingDestination;
    private boolean constructionPaused;
    private final Set<Long> resumeMessages = new HashSet<>();
    private long stopSequence;
    private int stopLine = -1;
    private boolean showStopInChat;
    private String stopNotice = "";
    private JsonObject lastStop;
    private String draft = "";
    private String notice = "";
    private String historyAction;

    public Anchors anchors() {
        return anchors;
    }

    public ServerLink link() {
        return link;
    }

    public Path descriptor() {
        return directory.resolve("bridge.json");
    }

    public void join(ClientLevel level) {
        if (world != level) {
            leave();
            world = level;
        }
    }

    public void leave() {
        world = null;
        disconnect();
        link.disconnect();
        pictures.clear();
        anchors.clear();
        mailbox.clear();
        pendingLines.clear();
        undelivered.clear();
        lastThread = "";
        displayDestination = null;
        codexViews.clear();
        lines.clear();
        visible = null;
        draft = "";
        setNotice("");
        stopNotice = "";
        lastStop = null;
        stopLine = -1;
        showStopInChat = false;
        constructionPaused = false;
        resumeMessages.clear();
    }

    public void connectMcp() throws IOException {
        connectMcp(false);
    }

    public void connectMcp(boolean channel) throws IOException {
        if (localMcp() && claudeChannel == channel) {
            return;
        }
        openBridge(channel, descriptor(), false);
        selectDestination(UUID.randomUUID().toString(), null);
    }

    private void openBridge(boolean channel, Path file, boolean sync) throws IOException {
        if (world == null || world != Minecraft.getInstance().level) {
            throw new IOException("No world");
        }
        disconnect();
        long session = ++generation;
        codexCatalog = sync;
        var client = Minecraft.getInstance();
        bridge = LocalBridge.open(file,
                (peer, line) -> new McpServer(() -> bridgeTools(channel),
                        (tool, args) -> call(session, peer, tool, args),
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

    private JsonArray bridgeTools(boolean channel) {
        // The ordinary bridge can attach to Codex while its host keeps the initial tool schema.
        var tools = ToolCatalog.tools(!channel);
        if (codexCatalog) {
            tools.asList().removeIf(item -> item.getAsJsonObject().get("name").getAsString().equals("atelier_message"));
        }
        return tools;
    }

    private void peerDisconnected(long session, Peer peer) {
        if (generation != session || activePeer != peer) {
            return;
        }
        if (codex != null) {
            disconnect();
            setNotice(I18n.get("atelier.codex.lost"));
            return;
        }
        activePeer = null;
        authorization++;
        mailbox.finishTools();
        discard(destination);
        destination = UUID.randomUUID().toString();
        if (!constructionPaused) {
            stop(true);
        }
        link.cancelWaits();
    }

    public String lastThread() {
        return lastThread;
    }

    public String connectedThread() {
        return codex == null ? null : codex.thread();
    }

    public boolean localMcp() {
        return bridge != null && !connecting && codex == null;
    }

    public boolean canAttach() {
        return localMcp() && !claudeChannel;
    }

    public CompletableFuture<String> connectCodex(URI endpoint, String existing, Path jar) throws IOException {
        boolean shared = canAttach() && !existing.isBlank();
        var previousView = codexViews.get(codexDestination(endpoint, existing));
        var file = shared
                ? descriptor()
                : previousView != null
                        ? previousView.descriptor
                        : directory.resolve("codex-" + UUID.randomUUID() + ".json");
        if (!shared) {
            openBridge(false, file, true);
        }
        connecting = true;
        pendingDestination = UUID.randomUUID().toString();
        probe = UUID.randomUUID().toString();
        String expected = probe;
        var client = Minecraft.getInstance();
        var early = new ArrayList<JsonObject>();
        long session = generation;
        var launch = CodexThreads.launcher(jar, file, !file.equals(descriptor()));
        var connected = CodexSocket.connect(endpoint, event -> client.execute(() -> {
            if (generation != session) {
                return;
            }
            if (codex != null) {
                codex.event(event);
            } else if (connecting && event.has("method")) {
                String method = event.get("method").getAsString();
                if (method.startsWith("turn/") || method.equals("item/started") || method.equals("item/completed")) {
                    if (early.size() == 256) {
                        early.removeFirst();
                    }
                    early.add(event);
                }
            }
        }), () -> client.execute(() -> {
            if (generation == session && codex != null) {
                disconnect();
                setNotice(I18n.get("atelier.codex.lost"));
            }
        }));
        return connected.thenComposeAsync(connection -> {
            if (generation != session) {
                connection.close();
                return CompletableFuture.<JsonObject>failedFuture(new IllegalStateException("Connection replaced"));
            }
            socket = connection;
            return CodexThreads.initialize(connection)
                    .thenCompose(ignored -> CodexThreads.open(connection, existing, launch))
                    .thenCompose(thread -> CodexThreads.verify(connection, thread, expected));
        }, client).thenApplyAsync(thread -> {
            if (generation != session) {
                throw new IllegalStateException("Connection replaced");
            }
            String id = thread.get("id").getAsString();
            Peer peer = probedPeers.get(thread.get("atelierBridgePeer").getAsString());
            if (peer == null || !peer.isOpen()) {
                throw new IllegalStateException("The verified Atelier connection closed");
            }
            String target = codexDestination(endpoint, id);
            var view = codexViews.computeIfAbsent(target, ignored -> new CodexView());
            view.descriptor = file;
            selectDestination(target, pendingDestination);
            while (codexViews.size() > RECENT_THREADS) {
                codexViews.remove(codexViews.keySet().iterator().next());
            }
            pendingDestination = null;
            lastThread = id;
            boolean switchedPeer = activePeer != null && activePeer != peer;
            activePeer = peer;
            codexCatalog = true;
            if (shared) {
                authorization++;
                mailbox.finishTools();
                link.cancelWaits();
                if (switchedPeer) {
                    stop();
                }
            }
            codex = new CodexChat(client, mailbox, id, view.transcript,
                    entry -> append(new Line(entry.user() ? I18n.get("atelier.you") : "Codex", entry.text(), "")),
                    this::codexReceipt, socket::request, () -> {
                        if (!connecting) {
                            constructionPaused = false;
                        }
                    });
            codex.history(thread);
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
            if (failure != null && generation == session) {
                if (shared) {
                    discard(pendingDestination);
                    pendingDestination = null;
                    connecting = false;
                    if (socket != null) {
                        socket.close();
                        socket = null;
                    }
                } else {
                    disconnect();
                }
                setNotice(I18n.get("atelier.codex.failed"));
            }
        }, client);
    }

    private void codexReceipt(long message, CodexChat.Delivery delivery) {
        if (delivery != CodexChat.Delivery.UNKNOWN && resumeMessages.remove(message)
                && delivery == CodexChat.Delivery.ACCEPTED && !connecting) {
            constructionPaused = false;
        }
        mark(message, switch (delivery) {
            case ACCEPTED -> "atelier.submitted";
            case REJECTED -> "atelier.codex.rejected";
            case UNKNOWN -> "atelier.codex.unknown";
        });
    }

    public void connectApi(ModelConnection provider) {
        if (world == null || world != Minecraft.getInstance().level) {
            provider.close();
            throw new IllegalStateException("No world");
        }
        disconnect();
        long session = ++generation;
        selectDestination(UUID.randomUUID().toString(), null);
        api = provider;
        loop = new AgentLoop(Minecraft.getInstance(), api::complete, (name, args) -> call(session, null, name, args),
                body -> append(new Line("Atelier", body, "")),
                reason -> modelFailed(session, reason), () -> {
                    if (generation == session && world != null && world == Minecraft.getInstance().level) {
                        apiTurnStartedNanos = System.nanoTime();
                        constructionPaused = false;
                        setNotice("");
                    }
                });
        deliver();
    }

    private void modelFailed(long session, String reason) {
        if (generation != session || world == null || world != Minecraft.getInstance().level) {
            return;
        }
        constructionPaused = true;
        stop(true);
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
        setNotice(I18n.get("atelier.failed", I18n.get(key)));
    }

    public void connectSubscription(SignIn signIn, String model, boolean vision) {
        Objects.requireNonNull(signIn, "signIn");
        Supplier<CompletableFuture<String>> tokens;
        SignIn.Account account;
        synchronized (signIn) {
            if (!signIn.hasPlanAccess()) {
                throw new IllegalStateException("ChatGPT plan authorization is unavailable");
            }
            account = signIn.activeAccount();
            tokens = signIn.tokenSupplier();
        }
        var provider = new PlanInference(tokens, model, vision);
        var previous = subscription;
        boolean alreadyOwned = previous != null && previous.signIn() == signIn;
        if (alreadyOwned) {
            subscription = null;
        }
        try {
            connectApi(provider);
        } catch (RuntimeException failure) {
            provider.close();
            if (alreadyOwned) {
                subscription = previous;
            }
            throw failure;
        }
        subscription = new Subscription(signIn, account.label());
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

    public boolean busy() {
        return loop != null && loop.busy() || codex != null && codex.busy();
    }

    public void disconnect() {
        generation++;
        authorization++;
        link.cancelWaits();
        boolean stop = connected() && world != null;
        connecting = false;
        probe = null;
        probedPeers.clear();
        discard(pendingDestination);
        pendingDestination = null;
        if (codex != null) {
            codex.close();
            codex = null;
        } else {
            discard(destination);
        }
        destination = null;
        activePeer = null;
        codexCatalog = false;
        mailbox.finishTools();
        if (socket != null) {
            socket.close();
            socket = null;
        }
        if (api != null) {
            loop.interrupt();
            api.close();
            api = null;
            loop = null;
        }
        if (subscription != null) {
            var previous = subscription;
            subscription = null;
            previous.signIn().close();
        }
        if (bridge != null) {
            bridge.close();
            bridge = null;
            claudeChannel = false;
        }
        setNotice("");
        if (stop) {
            stop();
        }
    }

    public boolean connected() {
        return bridge != null || api != null;
    }

    @Override
    public String status() {
        String mode = subscription != null
                ? I18n.get("atelier.subscription") + " · " + api.provider()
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
            mode += " · " + I18n.get("atelier.thinking");
            long seconds = loop == null ? 0 : (System.nanoTime() - apiTurnStartedNanos) / 1_000_000_000L;
            if (seconds >= 10) {
                mode += " · " + I18n.get("atelier.api.elapsed", seconds);
            }
        }
        boolean showStop = lastStop != null
                && (constructionPaused || !"confirmed".equals(Values.text(lastStop, "state", "")));
        if (!notice.isEmpty()) {
            mode = notice + " · " + mode;
        }
        return showStop ? stopNotice + " · " + mode : mode;
    }

    private void setNotice(String message) {
        historyAction = null;
        notice = message;
    }

    @Override
    public List<Line> lines() {
        if (visible == null) {
            visible = List.copyOf(lines);
        }
        return visible;
    }

    private void append(Line line) {
        lines.add(line);
        visible = null;
    }

    private static String codexDestination(URI endpoint, String thread) {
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
        constructionPaused = false;
        resumeMessages.clear();
        var queued = mailbox.pendingIds();
        var pending = pendingLines.entrySet().stream().filter(entry -> queued.contains(entry.getKey()))
                .sorted(Map.Entry.comparingByKey())
                .map(entry -> Map.entry(entry.getKey(), lines.get(entry.getValue()))).toList();
        var previous = codexViews.get(displayDestination);
        if (previous != null) {
            rememberCodex(previous, queued);
        }
        lines.clear();
        stopLine = -1;
        showStopInChat = false;
        visible = null;
        pendingLines.clear();
        var next = codexViews.get(target);
        if (next == null) {
            lines.addAll(undelivered);
        } else {
            lines.addAll(next.lines);
            lines.addAll(undelivered.subList(next.undeliveredCount, undelivered.size()));
            pendingLines.putAll(next.receipts);
        }
        for (var entry : pending) {
            pendingLines.put(entry.getKey(), lines.size());
            append(entry.getValue());
        }
        displayDestination = target;
    }

    private void rememberCodex(CodexView view, Set<Long> queued) {
        var moving = new HashSet<Integer>();
        var receipts = new HashMap<Integer, Long>();
        pendingLines.forEach((id, index) -> {
            if (queued.contains(id)) {
                moving.add(index);
            } else {
                receipts.put(index, id);
            }
        });
        var savedLines = new ArrayList<Line>();
        var savedReceipts = new HashMap<Long, Integer>();
        for (int index = 0; index < lines.size(); index++) {
            if (moving.contains(index)) {
                continue;
            }
            Long id = receipts.get(index);
            if (id != null) {
                savedReceipts.put(id, savedLines.size());
            }
            savedLines.add(lines.get(index));
        }
        view.lines = List.copyOf(savedLines);
        view.receipts = Map.copyOf(savedReceipts);
        view.undeliveredCount = undelivered.size();
    }

    private void discard(String target) {
        if (target != null) {
            mailbox.discard(target).forEach(message -> discard(message.id()));
        }
    }

    private void discard(long id) {
        resumeMessages.remove(id);
        Integer index = pendingLines.get(id);
        mark(id, "atelier.undelivered");
        if (index != null) {
            undelivered.add(lines.get(index));
        }
    }

    @Override
    public String draft() {
        return draft;
    }

    @Override
    public void draft(String text) {
        draft = text;
    }

    @Override
    public void send(String text) {
        if (text.isBlank() || world == null) {
            return;
        }
        var message = mailbox.submit(text, anchors.snapshot(Minecraft.getInstance()),
                connecting ? pendingDestination : destination);
        if (constructionPaused) {
            resumeMessages.add(message.id());
        }
        pendingLines.put(message.id(), lines.size());
        append(new Line(I18n.get("atelier.you"), text, I18n.get("atelier.pending")));
        link.wake();
        deliver();
    }

    @Override
    public void interrupt() {
        constructionPaused = true;
        resumeMessages.clear();
        resumeMessages.addAll(mailbox.pendingIds());
        var interrupted = loop;
        if (interrupted != null) {
            interrupted.interrupt();
        }
        stop(true);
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
            if (activePeer != null) {
                var queued = mailbox
                        .takeReadyIf(message -> bridge.offerNotification(activePeer, McpServer.channelEvent(message)));
                if (!queued.isEmpty()) {
                    constructionPaused = false;
                    queued.forEach(message -> mark(message.id(), "atelier.channel_queued"));
                }
            }
            return;
        }
        if (loop == null) {
            return;
        }
        var messages = mailbox.takeReady();
        if (!messages.isEmpty()) {
            loop.submit(messages);
            messages.forEach(message -> mark(message.id(), "atelier.submitted"));
        }
    }

    private void stop() {
        stop(false);
    }

    private void stop(boolean showInChat) {
        var currentWorld = world;
        if (currentWorld == null || currentWorld != Minecraft.getInstance().level) {
            return;
        }
        var args = new JsonObject();
        args.addProperty("op", "stop");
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
            if (world != currentWorld || stopSequence != sequence) {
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
            int cancelledPlans = reply.has("cancelledPlans") ? reply.get("cancelledPlans").getAsInt() : 0;
            var actions = reply.getAsJsonArray("actions");
            link.observeStop(actions, reports -> {
                if (world == currentWorld && stopSequence == sequence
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
        var positions = new ArrayList<String>();
        var receipts = new JsonArray();
        for (var action : actions) {
            changed += action.get("changed").getAsInt();
            outstanding += action.get("unconfirmed").getAsInt();
            settling |= "stopping".equals(Values.text(action, "phase", ""));
            var receipt = new JsonObject();
            for (String field : List.of("action", "phase", "changed", "unconfirmed", "lastChanged")) {
                if (action.has(field)) {
                    receipt.add(field, action.get(field).deepCopy());
                }
            }
            receipts.add(receipt);
            if (action.has("lastChanged")) {
                String label = Values.text(action, "label", action.get("action").getAsString());
                positions.add(label + " " + action.get("lastChanged"));
            }
        }
        lastStop = new JsonObject();
        lastStop.addProperty("state", settling || outstanding > 0 ? "unconfirmed" : "confirmed");
        lastStop.addProperty("cancelledPlans", cancelledPlans);
        lastStop.add("actions", receipts);
        stopNotice = I18n.get("atelier.stopped", changed, outstanding);
        if (showStopInChat && !actions.isEmpty()) {
            var report = new Line("Atelier", positions.isEmpty()
                    ? stopNotice
                    : I18n.get("atelier.stopped_at", changed, outstanding, String.join(" · ", positions)), "");
            if (stopLine == -1) {
                stopLine = lines.size();
                append(report);
            } else {
                lines.set(stopLine, report);
                visible = null;
            }
        }
    }

    @Override
    public void history(boolean redo) {
        var currentWorld = world;
        if (currentWorld == null || currentWorld != Minecraft.getInstance().level) {
            return;
        }
        var args = new JsonObject();
        args.addProperty("op", redo ? "redo" : "undo");
        String action = UUID.randomUUID().toString();
        args.addProperty("request", action);
        setNotice(I18n.get("atelier.history_pending"));
        historyAction = action;
        link.call("atelier_action", args).whenComplete((reply, failure) -> {
            if (world != currentWorld || !action.equals(historyAction)) {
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
        if (historyAction == null || world != Minecraft.getInstance().level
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

    @Override
    public void connections() {
        var client = Minecraft.getInstance();
        client.setScreen(new ConnectionScreen(client.screen, this));
    }

    private CompletableFuture<JsonObject> call(long session, Peer peer, String tool, JsonObject args) {
        var client = Minecraft.getInstance();
        var result = new CompletableFuture<JsonObject>();
        client.execute(() -> {
            if (generation != session || world == null || world != client.level) {
                result.complete(error("This connection is no longer authorized for the current world"));
                return;
            }
            if (connecting) {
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
            if (peer != null) {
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
            long lease = authorization;
            long id = mailbox.beginTool();
            CompletableFuture<JsonObject> work;
            try {
                work = invoke(tool, args);
            } catch (RuntimeException failure) {
                work = CompletableFuture.failedFuture(failure);
            }
            work.whenCompleteAsync((output, failure) -> {
                mailbox.finishTool(id);
                var cause = failure == null ? null : unwrap(failure);
                if (generation != session || authorization != lease || world != client.level
                        || (peer != null && !peer.isOpen())) {
                    result.complete(cause instanceof ServerLink.UnconfirmedReply unknown
                            ? content(unknown.result())
                            : error("The world or connection changed. Check the action before retrying."));
                    return;
                }
                deliver();
                var messages = bridge != null && codex == null && !connecting ? takePlayerMessages() : null;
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
                result.complete(response);
            }, client);
        });
        return result;
    }

    private CompletableFuture<JsonObject> invoke(String tool, JsonObject args) {
        ToolCatalog.expandOptions(args);
        if (constructionPaused && changesWorld(tool, args)) {
            String instruction = codex == null && api == null
                    ? " After a new external player instruction, "
                            + "call atelier_action with op=resume before submitting edits."
                    : " Wait for a new player instruction.";
            return CompletableFuture.completedFuture(error("The player stopped construction." + instruction));
        }
        switch (tool) {
            case "atelier_context" -> {
                if (args.has("help")) {
                    return CompletableFuture.completedFuture(content(ToolCatalog.help(Values.required(args, "help"))));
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
                    codex.addSelection(selection, Values.required(args, "message_id"));
                    return CompletableFuture.completedFuture(selection.has("submitted")
                            ? content(selection)
                            : error("No saved selection for that message. Check selection in the original input or "
                                    + "submittedMessages in atelier_context."));
                }
                // Add the pause state when the reply's player-message delivery is known.
                return CompletableFuture.completedFuture(contextSnapshot());
            }
            case "atelier_message" -> {
                if (codex != null) {
                    return CompletableFuture.completedFuture(error("Reply directly in the connected Codex thread."));
                }
                var text = Values.required(args, "text");
                if (text.length() > 8192) {
                    throw new IllegalArgumentException("Send a shorter message");
                }
                append(new Line("Atelier", text, ""));
                var reply = new JsonObject();
                reply.addProperty("displayed", true);
                return CompletableFuture.completedFuture(content(reply));
            }
            case "atelier_capture" -> {
                return pictures.capture(args);
            }
            case "atelier_build", "atelier_stamp", "atelier_action", "atelier_shape", "atelier_terrain",
                    "atelier_structure" -> {
                if (tool.equals("atelier_action") && "resume".equals(Values.text(args, "op", ""))) {
                    if (codex != null || api != null) {
                        return CompletableFuture
                                .completedFuture(error("Submit a new player message to resume construction."));
                    }
                    constructionPaused = false;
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
                args.addProperty("agent", mode + "-" + authorization);
                if (tool.equals("atelier_structure")) {
                    return StructureFiles.exchange(FabricLoader.getInstance().getGameDir(), link, args)
                            .thenApply(AtelierSession::content);
                }
            }
            case "atelier_survey", "atelier_project" -> {
            }
            default -> throw new IllegalArgumentException("Unknown Atelier tool");
        }
        return link.call(tool, args).thenApply(AtelierSession::content);
    }

    private JsonObject contextSnapshot() {
        var snapshot = anchors.snapshot(Minecraft.getInstance());
        snapshot.addProperty("mode", codex != null ? "Codex" : api == null ? "MCP" : apiMode());
        snapshot.addProperty("delivery", claudeChannel
                ? "channel or next tool result"
                : api == null && codex == null ? "next tool result" : "direct");
        if (lastStop != null) {
            snapshot.add("lastStop", lastStop.deepCopy());
        }
        var unconfirmed = link.unconfirmedActions();
        if (!unconfirmed.isEmpty()) {
            snapshot.add("unconfirmedActions", unconfirmed);
        }
        if (codex != null) {
            codex.addSelection(snapshot);
        }
        return snapshot;
    }

    private static boolean changesWorld(String tool, JsonObject args) {
        String op = Values.text(args, "op", "");
        return switch (tool) {
            case "atelier_build", "atelier_stamp", "atelier_shape", "atelier_terrain" -> true;
            case "atelier_structure" -> "import".equals(op);
            case "atelier_action" -> switch (op) {
                case "start", "replace_remaining", "undo", "redo", "release" -> true;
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

    private static String describe(Throwable failure) {
        failure = unwrap(failure);
        if (failure instanceof IllegalArgumentException || failure instanceof IllegalStateException
                || failure instanceof java.util.concurrent.TimeoutException) {
            return failure.getMessage();
        }
        return "No confirmed result. Inspect current actions before retrying.";
    }

    private JsonObject takePlayerMessages() {
        var ready = mailbox.takeReady();
        if (ready.isEmpty()) {
            return null;
        }
        constructionPaused = false;
        var envelope = new JsonObject();
        var messages = new JsonArray();
        for (var message : ready) {
            var value = new JsonObject();
            value.addProperty("id", message.id());
            value.addProperty("text", message.text());
            value.add("context", message.context());
            messages.add(value);
            resumeMessages.remove(message.id());
            mark(message.id(), "atelier.attached");
        }
        envelope.add("playerMessages", messages);
        return envelope;
    }

    private void mark(long id, String status) {
        var index = "atelier.codex.unknown".equals(status) ? pendingLines.get(id) : pendingLines.remove(id);
        if (index != null) {
            var line = lines.get(index);
            lines.set(index, new Line(line.author(), line.text(), I18n.get(status)));
            visible = null;
        }
    }

    private static JsonObject error(String description) {
        return content(Values.error(description));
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
        private Path descriptor;
        private List<Line> lines = List.of();
        private Map<Long, Integer> receipts = Map.of();
        private int undeliveredCount;
    }

    private record Subscription(SignIn signIn, String label) {
    }
}
