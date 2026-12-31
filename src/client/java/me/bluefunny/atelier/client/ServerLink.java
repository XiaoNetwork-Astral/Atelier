package me.bluefunny.atelier.client;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;

import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.protocol.Values;

public final class ServerLink {
    private static final long STOP_CHECK_NANOS = 1_000_000_000L;
    private static final long STOP_OBSERVATION_NANOS = 20_000_000_000L;
    private static final int MAX_UNCONFIRMED_ACTIONS = 16;

    private final Supplier<String> conversation;

    ServerLink() {
        this(null);
    }

    ServerLink(Supplier<String> conversation) {
        this.conversation = conversation;
    }

    private final Map<Long, Pending> pending = new HashMap<>();
    private final Map<String, ReceiptCheck> unconfirmed = new LinkedHashMap<>();
    private final List<ActionWait> waits = new ArrayList<>();
    // Replies share one Fabric channel. All calls originate on the game thread.
    private static long nextId = 1L;
    private ClientLevel world;
    private ClientPacketListener session;
    private Identifier dimension;
    private StopObservation stopObservation;
    private int stopReceiptVersion;

    static final class UnsentRequest extends IllegalArgumentException {
        UnsentRequest(String message, Throwable cause) {
            super(message, cause);
        }
    }

    public CompletableFuture<JsonObject> call(String tool, JsonObject arguments) {
        Minecraft minecraft = Minecraft.getInstance();
        ClientPacketListener currentSession = minecraft.getConnection();
        if (AtelierClient.workLevel() == null || currentSession == null) {
            return failed("Connect to a world before calling a tool");
        }

        ClientLevel currentWorld = AtelierClient.workLevel();
        Identifier currentDimension = currentWorld.dimension().identifier();
        if (session != currentSession || world != currentWorld || !currentDimension.equals(dimension)) {
            disconnect();
            session = currentSession;
            world = currentWorld;
            dimension = currentDimension;
        }

        if (!ClientPlayNetworking.canSend(AtelierPackets.REQUEST_TYPE)) {
            return failed("The connected server does not support Atelier requests");
        }
        if (tool == null || tool.length() > 64) {
            return failed("Tool name must be at most 64 characters");
        }

        if (arguments == null) {
            return failed("Tool arguments are required");
        }

        var requestArguments = arguments;
        String scope = conversation == null ? null : conversation.get();
        // Include secondary calls in the same scope.
        if (tool.equals("atelier_project")) {
            requestArguments = arguments.deepCopy();
            requestArguments.add("projectRoots", AtelierClient.session().anchors().projectData());
        }

        if (scope != null
                && (tool.equals("atelier_action") || tool.equals("scene") || tool.equals("atelier_project"))) {
            if (!scope.equals(ReceiptCheck.text(requestArguments, "conversation"))) {
                if (requestArguments == arguments) {
                    requestArguments = arguments.deepCopy();
                }

                requestArguments.addProperty("conversation", scope);
            }
        }

        if (tool.equals("atelier_scratch") && "allocate".equals(ReceiptCheck.text(requestArguments, "op"))
                && !requestArguments.has("request")) {
            if (requestArguments == arguments) {
                requestArguments = arguments.deepCopy();
            }
            requestArguments.addProperty("request", UUID.randomUUID().toString());
        }

        long generation = AtelierClient.session().accessGeneration();
        if (generation != 0 || requestArguments.has("accessGeneration")) {
            if (requestArguments == arguments) {
                requestArguments = arguments.deepCopy();
            }

            requestArguments.addProperty("accessGeneration", generation);
        }

        if (nextId <= 0L || nextId == Long.MAX_VALUE) {
            return failed("Atelier request identifiers are exhausted for this client session");
        }

        long id = nextId++;
        List<CustomPacketPayload> payloads;
        try {
            payloads = AtelierPackets.requestPayloads(id, currentDimension, tool, requestArguments);
        } catch (IllegalArgumentException invalid) {
            return unsent(tool, requestArguments, invalid);
        }
        if (payloads.getFirst() instanceof AtelierPackets.RequestPart
                && !ClientPlayNetworking.canSend(AtelierPackets.REQUEST_PART_TYPE)) {
            return unsent(tool, requestArguments, new IllegalArgumentException(
                    "The connected server cannot receive this Atelier request in parts. Nothing submitted."));
        }

        CompletableFuture<JsonObject> future = new CompletableFuture<>();
        var check = ReceiptCheck.sent(tool, requestArguments, scope);
        var request = new Pending(id, future, currentSession, currentWorld, currentDimension, generation,
                AtelierClient.session().privacyVersion(), accessBound(tool, requestArguments), check);
        pending.put(id, request);
        boolean finalSend = false;
        try {
            AtelierClient.syncUndoPreference();
            for (int i = 0; i < payloads.size(); i++) {
                finalSend = i == payloads.size() - 1;
                ClientPlayNetworking.send(payloads.get(i));
            }
        } catch (RuntimeException failure) {
            pending.remove(id);
            if (finalSend) {
                recover(request, minecraft);
            } else {
                return unsent(tool, requestArguments, new IllegalStateException(
                        "The Atelier request was not fully sent. Nothing submitted.", failure));
            }
        }

        return future;
    }

    private CompletableFuture<JsonObject> unsent(String tool, JsonObject args, RuntimeException failure) {
        if (tool.equals("management") && "response".equals(ReceiptCheck.text(args, "op"))
                && args.get("data") instanceof JsonObject data && !data.has("error")) {
            return call(tool, SelectionPanelData.undeliverable(args, failure.getMessage()));
        }
        return CompletableFuture.failedFuture(new UnsentRequest(failure.getMessage(), failure));
    }

    public void receive(AtelierPackets.Reply reply) {
        Pending request = pending.get(reply.id());
        if (request == null) {
            return;
        }

        Minecraft minecraft = Minecraft.getInstance();
        if (request.session != minecraft.getConnection() || AtelierClient.workLevel() != request.world
                || !request.dimension.equals(request.world.dimension().identifier())
                || !sameConversation(request.check)) {
            pending.remove(reply.id());
            request.unconfirmed();
            return;
        }

        if (!request.currentAccess()) {
            pending.remove(reply.id());
            invalidateAccess(request);
            return;
        }
        if (AtelierPackets.WORKING.equals(reply.json())) {
            request.received();
            return;
        }

        JsonObject result;
        try {
            String json = request.reply(reply);
            if (json == null) {
                request.received();
                return;
            }
            result = JsonParser.parseString(json).getAsJsonObject();
        } catch (RuntimeException invalid) {
            pending.remove(reply.id());
            recover(request, minecraft);
            return;
        }
        pending.remove(reply.id());
        finish(request, result);
    }

    private void finish(Pending request, JsonObject result) {
        var check = request.check;
        if (unconfirmedSubmission(result) || uncertainAction(result)) {
            if (check.allocatesLease()) {
                check.addLeaseRecovery(result);
            }
            retainUnconfirmed(request);
        } else if (!check.matchesLeaseReply(result)) {
            rememberUnconfirmed(request);
            return;
        } else if (result.has("phase")) {
            unconfirmed.remove(ReceiptCheck.id(result, "action"));
        }

        if (check.receiptLookup() && result.get("actions") instanceof JsonArray
                && !canCheckReceipt(request, Minecraft.getInstance())) {
            rememberUnconfirmed(request);
        } else if (result.has("actionNextOffset") && result.has("receiptSequence") && check.receiptLookup()) {
            readStopPages(request, result, stopReceiptVersion);
        } else {
            request.future.complete(result);
        }
    }

    private static boolean accessBound(String tool, JsonObject args) {
        return switch (tool) {
            case "atelier_axiom", "management", "scratch_settings", "selection_access",
                    "selection_outlines", "selection_masks", "selection_restored", "selection_stash",
                    "selection_visit" ->
                false;
            case "selection_claim" -> !(args.get("regions") instanceof JsonArray regions && regions.isEmpty());
            case "atelier_action" -> !"stop".equals(ReceiptCheck.text(args, "op"));
            default -> true;
        };
    }

    void accessChanged() {
        List<Pending> invalidated = null;
        for (var iterator = pending.values().iterator(); iterator.hasNext();) {
            var request = iterator.next();
            if (request.accessBound) {
                iterator.remove();
                if (invalidated == null) {
                    invalidated = new ArrayList<>();
                }
                invalidated.add(request);
            }
        }
        clearStopObservation();
        if (invalidated != null) {
            invalidated.forEach(this::invalidateAccess);
        }
    }

    private void invalidateAccess(Pending request) {
        if (request.check.readOnly()) {
            request.future.completeExceptionally(new IllegalStateException("Atelier access changed"));
        } else {
            rememberUnconfirmed(request);
        }
    }

    public boolean idle() {
        return pending.isEmpty() && waits.isEmpty();
    }

    public JsonArray unconfirmedActions() {
        var actions = new JsonArray();
        var minecraft = Minecraft.getInstance();
        if (AtelierClient.workLevel() == world && minecraft.getConnection() == session) {
            for (var check : unconfirmed.values()) {
                if (conversation == null || conversation.get().equals(check.scope())) {
                    actions.add(check.result());
                }
            }
        }

        return actions;
    }

    private void rememberUnconfirmed(Pending request) {
        retainUnconfirmed(request);
        request.unconfirmed();
    }

    private void retainUnconfirmed(Pending request) {
        var minecraft = Minecraft.getInstance();
        var check = request.check;
        if (!check.readOnly() && check.action() != null && AtelierClient.inWorkLevel(request.world)
                && request.session == minecraft.getConnection()) {
            retainUnconfirmed(check);
        }
    }

    void rememberActionUnknown(String id) {
        String scope = conversation == null ? null : conversation.get();
        retainUnconfirmed(new ReceiptCheck(id, null, false, false, false, scope, scope));
    }

    private void retainUnconfirmed(ReceiptCheck check) {
        unconfirmed.put(check.action(), check);
        if (unconfirmed.size() > MAX_UNCONFIRMED_ACTIONS) {
            unconfirmed.remove(unconfirmed.keySet().iterator().next());
        }
    }

    public void observeStop(JsonArray stopped, Consumer<List<JsonObject>> update) {
        var actions = new LinkedHashMap<String, JsonObject>();
        if (stopObservation != null && stopObservation.current()) {
            stopObservation.actions.forEach((id, action) -> {
                if (unsettled(action)) {
                    actions.put(id, action);
                }
            });
        }

        for (var item : stopped) {
            var action = item.getAsJsonObject();
            actions.put(action.get("action").getAsString(), action);
        }
        stopObservation = new StopObservation(actions, update);
        stopObservation.publish();
    }

    public void clearStopObservation() {
        stopObservation = null;
    }

    private static boolean unsettled(JsonObject action) {
        return running(action) || uncertainAction(action) || action.get("unconfirmed").getAsInt() > 0;
    }

    private static boolean unconfirmedSubmission(JsonObject result) {
        String submission = ReceiptCheck.text(result, "submission");
        return submission.equals("unconfirmed") || submission.equals("unknown");
    }

    private static boolean uncertainAction(JsonObject action) {
        return flag(action, "planning") || "unresolved".equals(ReceiptCheck.text(action, "phase"));
    }

    private static boolean flag(JsonObject value, String key) {
        return value.get(key) instanceof JsonPrimitive flag && flag.isBoolean() && flag.getAsBoolean();
    }

    private void checkStopped(long now) {
        var observation = stopObservation;
        if (observation == null) {
            return;
        }

        var minecraft = Minecraft.getInstance();
        if (!AtelierClient.inWorkLevel(world) || minecraft.getConnection() != session || !observation.current()) {
            stopObservation = null;
            return;
        }
        if (observation.ended) {
            return;
        }
        if (now >= observation.deadline) {
            observation.ended = true;
            observation.actions.replaceAll((id, action) -> unsettled(action) ? endObservation(id, action) : action);
            observation.publish();
            return;
        }
        if (observation.checking || now < observation.nextCheck) {
            return;
        }

        var queries = new ArrayList<CompletableFuture<Void>>();
        observation.checking = true;
        for (var entry : observation.actions.entrySet()) {
            if (unsettled(entry.getValue())) {
                queries.add(call("atelier_action", statusQuery(entry.getKey())).handle((reply, failure) -> {
                    if (stopObservation == observation && !observation.ended && observation.current()
                            && observation.actions.containsKey(entry.getKey())
                            && failure == null && reply.has("unconfirmed") && reply.has("action")
                            && entry.getKey().equals(reply.get("action").getAsString())) {
                        entry.setValue(reply);
                        observation.publish();
                    }

                    return null;
                }));
            }
        }
        CompletableFuture.allOf(queries.toArray(CompletableFuture[]::new)).whenComplete((ignored, failure) -> {
            observation.checking = false;
            observation.nextCheck = System.nanoTime() + STOP_CHECK_NANOS;
        });
    }

    public CompletableFuture<JsonObject> waitForAction(String id) {
        var args = statusQuery(id);
        String scope = conversation == null ? null : conversation.get();
        var initial = call("atelier_action", args);
        // Register on the same client turn, after call has selected the connection.
        var wait = new ActionWait(id, new CompletableFuture<>(), new CompletableFuture<>());
        waits.add(wait);
        var originalSession = session;
        var originalWorld = world;
        long generation = AtelierClient.session().accessGeneration();
        int privacy = AtelierClient.session().privacyVersion();
        initial.thenCompose(first -> {
            if (wait.result().isDone()) {
                return CompletableFuture.completedFuture(first);
            }
            if (!observationCurrent(originalSession, originalWorld, scope, generation, privacy)) {
                return failed("Check the action in its original world and conversation");
            }
            if (!running(first)) {
                return CompletableFuture.completedFuture(first);
            }

            long deadline = System.nanoTime() + STOP_OBSERVATION_NANOS;
            return wait.signal().completeOnTimeout(null, STOP_OBSERVATION_NANOS - STOP_CHECK_NANOS,
                    TimeUnit.NANOSECONDS).thenComposeAsync(ignored -> {
                        if (wait.result().isDone() || !observationCurrent(originalSession, originalWorld, scope,
                                generation, privacy)) {
                            return failed("Check the action in its original world and conversation");
                        }
                        long remaining = deadline - System.nanoTime();
                        if (remaining <= 0) {
                            return CompletableFuture.completedFuture(endObservation(id, first));
                        }

                        // Reserve time for one final status check without extending the observation window.
                        return call("atelier_action", args).copy()
                                .completeOnTimeout(null, remaining, TimeUnit.NANOSECONDS)
                                .handleAsync((result, error) -> {
                                    if (wait.result().isDone()) {
                                        return first;
                                    }
                                    if (!observationCurrent(originalSession, originalWorld, scope, generation,
                                            privacy)) {
                                        throw new IllegalStateException("Original action scope is no longer available");
                                    }
                                    if (error != null || result == null || result.has("error") || !result.has("phase")
                                            || !id.equals(ReceiptCheck.id(result, "action"))) {
                                        var unknown = Values.error("Observation ended without a verified result.");
                                        unknown.addProperty("action", id);
                                        unknown.addProperty("lastKnownPhase", ReceiptCheck.text(first, "phase"));
                                        unknown.addProperty("receiptUnavailable", true);
                                        return endObservation(id, unknown);
                                    }
                                    return running(result) || uncertainAction(result)
                                            ? endObservation(id, result)
                                            : result;
                                }, Minecraft.getInstance());
                    }, Minecraft.getInstance());
        }).whenComplete((value, error) -> {
            if (error == null) {
                wait.result().complete(value);
            } else {
                wait.result().completeExceptionally(error);
            }
        });
        return wait.result().whenComplete((value, error) -> waits.remove(wait));
    }

    private boolean observationCurrent(ClientPacketListener origin, ClientLevel level, String scope,
            long generation, int privacy) {
        var root = AtelierClient.session();
        return origin == Minecraft.getInstance().getConnection() && AtelierClient.inWorkLevel(level)
                && generation == root.accessGeneration() && privacy == root.privacyVersion()
                && (conversation == null || Objects.equals(scope, conversation.get()));
    }

    private static JsonObject statusQuery(String id) {
        var args = new JsonObject();
        args.addProperty("op", "status");
        args.addProperty("action", id);
        return args;
    }

    private static JsonObject endObservation(String id, JsonObject status) {
        status.addProperty("observationEnded", true);
        status.add("check", statusQuery(id));
        return status;
    }

    private static boolean running(JsonObject event) {
        return switch (ReceiptCheck.text(event, "phase")) {
            case "queued", "running", "stopping" -> true;
            default -> false;
        };
    }

    public void progress(JsonObject event) {
        if (!waits.isEmpty() && !running(event) && event.has("action")) {
            String id = event.get("action").getAsString();
            for (var wait : List.copyOf(waits)) {
                if (wait.id().equals(id)) {
                    wait.signal().complete(null);
                }
            }
        }
    }

    void actionRedacted(String id) {
        stopReceiptVersion++;
        unconfirmed.remove(id);
        var observation = stopObservation;
        if (observation != null && observation.actions.remove(id) != null
                && observation.actions.values().stream().noneMatch(ServerLink::unsettled)) {
            stopObservation = null;
        }
        List<Pending> revoked = null;
        for (var iterator = pending.values().iterator(); iterator.hasNext();) {
            var request = iterator.next();
            if (id.equals(request.check.action())) {
                iterator.remove();
                if (revoked == null) {
                    revoked = new ArrayList<>();
                }
                revoked.add(request);
            }
        }
        IllegalStateException unavailable = null;
        for (var wait : List.copyOf(waits)) {
            if (wait.id().equals(id)) {
                if (unavailable == null) {
                    unavailable = new IllegalStateException("Action status is unavailable");
                }
                wait.result().completeExceptionally(unavailable);
                wait.signal().completeExceptionally(unavailable);
            }
        }
        if (revoked != null) {
            if (unavailable == null) {
                unavailable = new IllegalStateException("Action status is unavailable");
            }
            for (var request : revoked) {
                request.future.completeExceptionally(unavailable);
            }
        }
    }

    public void wake() {
        List.copyOf(waits).forEach(wait -> wait.signal().complete(null));
    }

    public void cancelWaits() {
        List.copyOf(waits).forEach(wait -> {
            wait.result().cancel(false);
            wait.signal().cancel(false);
        });
        waits.clear();
    }

    void returned(ClientLevel current) {
        if (session == Minecraft.getInstance().getConnection() && current.dimension().identifier().equals(dimension)) {
            world = current;
            pending.values().forEach(request -> request.world = current);
        }
    }

    public void disconnect() {
        clearStopObservation();
        cancelWaits();
        var previous = new ArrayList<>(pending.values());
        pending.clear();
        unconfirmed.clear();
        world = null;
        session = null;
        dimension = null;
        previous.forEach(Pending::unconfirmed);
    }

    public void tick() {
        long now = System.nanoTime();
        expireReplies(now, AtelierPackets.REPLY_TIMEOUT_NANOS);
        checkStopped(now);
    }

    private void expireReplies(long now, long timeoutNanos) {
        List<Pending> expired = null;
        var game = Minecraft.getInstance();
        for (var iterator = pending.values().iterator(); iterator.hasNext();) {
            var request = iterator.next();
            if (!currentScope(request, game) || now - request.startedAtNanos >= timeoutNanos) {
                if (expired == null) {
                    expired = new ArrayList<>();
                }
                expired.add(request);
                iterator.remove();
            }
        }
        // Completing a request can synchronously start another one.
        if (expired != null) {
            for (var request : expired) {
                recover(request, game);
            }
        }
    }

    private boolean currentScope(Pending request, Minecraft game) {
        return request.session == game.getConnection() && AtelierClient.inWorkLevel(request.world)
                && request.currentAccess() && sameConversation(request.check);
    }

    private boolean sameConversation(ReceiptCheck check) {
        return conversation == null || Objects.equals(check.scope(), conversation.get());
    }

    private boolean canCheckReceipt(Pending request, Minecraft game) {
        var root = AtelierClient.session();
        return currentScope(request, game) && request.generation == root.accessGeneration()
                && request.privacy == root.privacyVersion();
    }

    private void recover(Pending request, Minecraft game) {
        if (!request.currentAccess()) {
            invalidateAccess(request);
            return;
        }
        var check = request.check;
        if (!check.receiptLookup() || !canCheckReceipt(request, game)) {
            rememberUnconfirmed(request);
            return;
        }
        // Check the original submission only. A reply timeout never authorizes a second write.
        lookup(request, 0).whenComplete((value, error) -> {
            if (error == null && canCheckReceipt(request, game) && verifiedReceipt(value)) {
                finish(request, value);
            } else if (error == null && check.newAction() && canCheckReceipt(request, game)
                    && (flag(value, "receiptUnavailable") || flag(value, "receiptPending"))
                    && (conversation == null || Objects.equals(check.scope(), check.receiptConversation()))) {
                var query = statusQuery(check.action());
                query.addProperty("conversation", check.receiptConversation());
                call("atelier_action", query).whenComplete((status, failure) -> {
                    if (failure == null && canCheckReceipt(request, game) && !status.has("error")
                            && status.has("phase") && check.action().equals(ReceiptCheck.id(status, "action"))) {
                        finish(request, status);
                    } else {
                        rememberUnconfirmed(request);
                    }
                });
            } else {
                rememberUnconfirmed(request);
            }
        });
    }

    private CompletableFuture<JsonObject> lookup(Pending request, int offset) {
        var query = new JsonObject();
        query.addProperty("sequence", request.id);
        if (!request.check.receiptConversation().isEmpty()) {
            query.addProperty("conversation", request.check.receiptConversation());
        }
        if (offset > 0) {
            query.addProperty("offset", offset);
        }
        return call("receipt_lookup", query);
    }

    private static boolean verifiedReceipt(JsonObject value) {
        return flag(value, "receiptFound") && !unconfirmedSubmission(value) && value.remove("receiptFound") != null;
    }

    private boolean canReadStop(Pending request, Minecraft game, int version) {
        return version == stopReceiptVersion && AtelierClient.session().siteReadable()
                && canCheckReceipt(request, game);
    }

    private static boolean receiptAccessDenied(JsonObject page) {
        return flag(page, "redacted") || switch (ReceiptCheck.text(page, "code")) {
            case "access_changed", "access_pending", "access_revoked", "selection_required" -> true;
            default -> false;
        };
    }

    private void readStopPages(Pending request, JsonObject result, int version) {
        var game = Minecraft.getInstance();
        if (!canReadStop(request, game, version)) {
            rememberUnconfirmed(request);
            return;
        }

        int offset;
        int total;
        JsonArray actions;
        try {
            offset = Values.integer(result, "actionNextOffset", 0, 1, Integer.MAX_VALUE);
            total = Values.integer(result, "actionTotal", 0, 1, Integer.MAX_VALUE);
            actions = result.getAsJsonArray("actions");
            if (offset != actions.size() || offset >= total
                    || result.get("receiptSequence").getAsLong() != request.id) {
                throw new IllegalArgumentException("Invalid stop receipt cursor");
            }
        } catch (RuntimeException invalid) {
            incompleteStop(request, result);
            return;
        }

        lookup(request, offset).whenComplete((page, error) -> {
            if (!canReadStop(request, game, version) || error == null && receiptAccessDenied(page)) {
                rememberUnconfirmed(request);
                return;
            }
            try {
                if (error != null || !verifiedReceipt(page) || page.has("error")
                        || page.get("receiptSequence").getAsLong() != request.id
                        || Values.integer(page, "actionTotal", 0, 1, Integer.MAX_VALUE) != total) {
                    incompleteStop(request, result);
                    return;
                }

                var next = page.getAsJsonArray("actions");
                int end = offset + next.size();
                int cursor = Values.integer(page, "actionNextOffset", 0, 0, Integer.MAX_VALUE);
                if (next.size() == 0 || end > total || (end == total ? cursor != 0 : cursor != end)) {
                    incompleteStop(request, result);
                    return;
                }
                actions.addAll(next);
                if (cursor == 0) {
                    result.remove("actionNextOffset");
                    request.future.complete(result);
                } else {
                    result.addProperty("actionNextOffset", cursor);
                    readStopPages(request, result, version);
                }
            } catch (RuntimeException invalid) {
                incompleteStop(request, result);
            }
        });
    }

    private static void incompleteStop(Pending request, JsonObject result) {
        result.addProperty("receiptIncomplete", true);
        request.future.complete(result);
    }

    private static CompletableFuture<JsonObject> failed(String message) {
        return CompletableFuture.failedFuture(new UnsentRequest(message, null));
    }

    private static final class Pending {
        private final long id;
        private final CompletableFuture<JsonObject> future;
        private long startedAtNanos = System.nanoTime();
        private final ClientPacketListener session;
        private ClientLevel world;
        private final Identifier dimension;
        private final long generation;
        private final int privacy;
        private final boolean accessBound;
        private final ReceiptCheck check;
        private AtelierPackets.ReplyAssembly assembly;

        private Pending(long id, CompletableFuture<JsonObject> future, ClientPacketListener session,
                ClientLevel world, Identifier dimension, long generation, int privacy, boolean accessBound,
                ReceiptCheck check) {
            this.id = id;
            this.future = future;
            this.session = session;
            this.world = world;
            this.dimension = dimension;
            this.generation = generation;
            this.privacy = privacy;
            this.accessBound = accessBound;
            this.check = check;
        }

        private String reply(AtelierPackets.Reply reply) {
            if (assembly == null) {
                if (!reply.fragmented()) {
                    return reply.json();
                }
                assembly = new AtelierPackets.ReplyAssembly();
            }

            return assembly.accept(reply);
        }

        private void received() {
            startedAtNanos = System.nanoTime();
        }

        private boolean currentAccess() {
            return !accessBound || generation == AtelierClient.session().accessGeneration();
        }

        private void unconfirmed() {
            future.completeExceptionally(new UnconfirmedReply(check));
        }
    }

    static final class UnconfirmedReply extends IllegalStateException {
        private final ReceiptCheck check;

        private UnconfirmedReply(ReceiptCheck check) {
            super(check.message());
            this.check = check;
        }

        JsonObject result() {
            return check.result();
        }
    }

    static void addAllocationRecovery(String tool, JsonObject args, JsonObject result) {
        if ("atelier_scratch".equals(tool)) {
            var check = ReceiptCheck.sent(tool, args, null);
            if (check.allocatesLease()) {
                check.addLeaseRecovery(result);
            }
        }
    }

    private record ReceiptCheck(String action, String request, boolean readOnly, boolean receiptLookup,
            boolean transportOnly, String scope, String receiptConversation) {
        private static ReceiptCheck sent(String tool, JsonObject args, String scope) {
            String op = text(args, "op");
            boolean readOnly = AtelierPackets.readOnly(tool, args);
            boolean lookup = AtelierPackets.receiptLookup(tool, args);
            boolean transportOnly = tool.equals("axiom_buffer")
                    || (tool.equals("structure_import") || tool.equals("blueprint_upload")) && !lookup;
            boolean lease = tool.equals("atelier_scratch")
                    && (op.equals("allocate") || op.equals("read") && args.has("request") && !args.has("lease"));
            boolean newAction = switch (tool) {
                case "atelier_build", "atelier_stamp", "atelier_terrain", "axiom_apply", "rewind_apply",
                        "repair_apply" ->
                    true;
                case "atelier_nbt" -> op.equals("patch");
                case "atelier_action" -> op.equals("undo") || op.equals("redo");
                case "structure_import" -> !transportOnly;
                case "atelier_scratch" -> op.equals("export");
                default -> false;
            };
            String request = lease || newAction ? id(args, "request") : null;
            String action = newAction ? request : tool.equals("atelier_action") ? id(args, "action") : null;
            return new ReceiptCheck(action, request, readOnly, lookup, transportOnly, scope,
                    text(args, "conversation"));
        }

        private boolean newAction() {
            return action != null && action.equals(request);
        }

        private static String text(JsonObject args, String key) {
            var value = args.get(key);
            return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()
                    ? value.getAsString()
                    : "";
        }

        private static String id(JsonObject args, String key) {
            try {
                return UUID.fromString(text(args, key).strip()).toString();
            } catch (IllegalArgumentException invalid) {
                return null;
            }
        }

        private boolean identifiesLease() {
            return action == null && request != null;
        }

        private boolean allocatesLease() {
            return identifiesLease() && !readOnly;
        }

        private boolean matchesLeaseReply(JsonObject reply) {
            return !identifiesLease() || !text(reply, "error").isEmpty()
                    || request.equals(id(reply, "request")) && id(reply, "lease") != null;
        }

        private void addLeaseRecovery(JsonObject result) {
            result.addProperty("request", request);
            var query = new JsonObject();
            query.addProperty("op", "read");
            query.addProperty("request", request);
            result.add("check", query);
        }

        private String message() {
            if (readOnly) {
                return "The read did not return a verified result. Retry the query in the same world.";
            }
            if (transportOnly) {
                return "A transfer page was not confirmed. No construction was submitted by this page.";
            }
            if (action != null) {
                return "The action outcome is unknown. Do not submit it again. In the original world and project, "
                        + "call atelier_action with op=status and this action ID.";
            }

            if (allocatesLease()) {
                return "Scratch allocation outcome unknown. Do not allocate again. In the original conversation, "
                        + "call atelier_scratch with op=read and this request ID.";
            }

            return "Write outcome unknown. Inspect status and the original world. Do not repeat the write.";
        }

        private JsonObject result() {
            var result = Values.error(message());
            if (transportOnly) {
                result.addProperty("submission", "not_submitted");
            } else if (!readOnly) {
                result.addProperty("submission", "unknown");
            }

            if (action != null) {
                result.addProperty("action", action);
                result.add("check", statusQuery(action));
            }

            if (allocatesLease()) {
                addLeaseRecovery(result);
            } else if (request != null) {
                result.addProperty("request", request);
            }
            return result;
        }
    }

    private record ActionWait(String id, CompletableFuture<Void> signal, CompletableFuture<JsonObject> result) {
    }

    private final class StopObservation {
        private final Map<String, JsonObject> actions;
        private final Consumer<List<JsonObject>> update;
        private final long deadline = System.nanoTime() + STOP_OBSERVATION_NANOS;
        private final ClientPacketListener originSession = session;
        private final ClientLevel originWorld = world;
        private final String scope = conversation == null ? null : conversation.get();
        private final long generation = AtelierClient.session().accessGeneration();
        private final int privacy = AtelierClient.session().privacyVersion();
        private long nextCheck;
        private boolean checking;
        private boolean ended;

        private StopObservation(Map<String, JsonObject> actions, Consumer<List<JsonObject>> update) {
            this.actions = actions;
            this.update = update;
        }

        private boolean current() {
            return observationCurrent(originSession, originWorld, scope, generation, privacy);
        }

        private void publish() {
            update.accept(List.copyOf(actions.values()));
            if (stopObservation == this && actions.values().stream().noneMatch(ServerLink::unsettled)) {
                stopObservation = null;
            }
        }
    }
}
