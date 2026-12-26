package me.bluefunny.atelier.client;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.resources.ResourceLocation;

import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.protocol.Values;

public final class ServerLink {
    private static final long TIMEOUT_NANOS = 60_000_000_000L;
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
    private ResourceLocation dimension;
    private StopObservation stopObservation;

    public CompletableFuture<JsonObject> call(String tool, JsonObject arguments) {
        Minecraft minecraft = Minecraft.getInstance();
        ClientPacketListener currentSession = minecraft.getConnection();
        if (minecraft.level == null || currentSession == null) {
            return failed("Connect to a world before calling a tool");
        }

        ClientLevel currentWorld = minecraft.level;
        ResourceLocation currentDimension = currentWorld.dimension().location();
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

        // Include secondary calls (status polling, screenshots and receipt recovery) in the same scope.
        if (tool.equals("atelier_project")) {
            if (arguments.toString().length() > AtelierPackets.MAX_ARGUMENTS_LENGTH) {
                return failed("Shorten the project record");
            }
            arguments = arguments.deepCopy();
            arguments.add("projectRoots", AtelierClient.session().anchors().projectData());
        }

        if (conversation != null
                && (tool.equals("atelier_action") || tool.equals("scene") || tool.equals("atelier_project"))) {
            if (!conversation.get().equals(ReceiptCheck.text(arguments, "conversation"))) {
                arguments = arguments.deepCopy();
                arguments.addProperty("conversation", conversation.get());
            }
        }

        long generation = AtelierClient.session().accessGeneration();
        if (generation != 0 || arguments.has("accessGeneration")) {
            arguments = arguments.deepCopy();
            arguments.addProperty("accessGeneration", generation);
        }

        String argumentsJson = arguments.toString();
        if (argumentsJson.length() > AtelierPackets.argumentLimit(tool)) {
            return failed("Tool arguments too large. Split the request into smaller regions.");
        }
        if (nextId <= 0L || nextId == Long.MAX_VALUE) {
            return failed("Atelier request identifiers are exhausted for this client session");
        }

        long id = nextId++;
        CompletableFuture<JsonObject> future = new CompletableFuture<>();
        var check = ReceiptCheck.sent(tool, arguments, conversation == null ? null : conversation.get());
        var request = new Pending(id, future, System.nanoTime(), currentSession, currentWorld, currentDimension, check);
        pending.put(id, request);
        try {
            ClientPlayNetworking.send(new AtelierPackets.Request(id, currentDimension, tool, argumentsJson));
        } catch (RuntimeException failure) {
            pending.remove(id);
            rememberUnconfirmed(request);
        }

        return future;
    }

    public void receive(AtelierPackets.Reply reply) {
        Pending request = pending.remove(reply.id());
        if (request == null) {
            return;
        }

        Minecraft minecraft = Minecraft.getInstance();
        if (request.session() != minecraft.getConnection()
                || minecraft.level != request.world()
                || !request.dimension().equals(minecraft.level.dimension().location())) {
            request.unconfirmed();
            return;
        }

        if (AtelierPackets.WORKING.equals(reply.json())) {
            pending.put(reply.id(), new Pending(reply.id(), request.future(), System.nanoTime(), request.session(),
                    request.world(), request.dimension(), request.check()));
            return;
        }

        JsonObject result;
        try {
            result = JsonParser.parseString(reply.json()).getAsJsonObject();
        } catch (RuntimeException invalid) {
            rememberUnconfirmed(request);
            return;
        }
        if (result.has("phase")) {
            unconfirmed.remove(ReceiptCheck.id(result, "action"));
        }

        request.future().complete(result);
    }

    public boolean idle() {
        return pending.isEmpty() && waits.isEmpty();
    }

    public JsonArray unconfirmedActions() {
        var actions = new JsonArray();
        var minecraft = Minecraft.getInstance();
        if (minecraft.level == world && minecraft.getConnection() == session) {
            for (var check : unconfirmed.values()) {
                if (conversation == null || conversation.get().equals(check.scope())) {
                    actions.add(check.result());
                }
            }
        }

        return actions;
    }

    private void rememberUnconfirmed(Pending request) {
        var minecraft = Minecraft.getInstance();
        var check = request.check();
        if (check.action() != null && request.world() == minecraft.level
                && request.session() == minecraft.getConnection()) {
            unconfirmed.put(check.action(), check);
            if (unconfirmed.size() > MAX_UNCONFIRMED_ACTIONS) {
                unconfirmed.remove(unconfirmed.keySet().iterator().next());
            }
        }

        request.unconfirmed();
    }

    public void observeStop(JsonArray stopped, Consumer<List<JsonObject>> update) {
        var actions = new LinkedHashMap<String, JsonObject>();
        if (stopObservation != null) {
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
        return running(action) || action.get("unconfirmed").getAsInt() > 0;
    }

    private void checkStopped(long now) {
        var observation = stopObservation;
        if (observation == null) {
            return;
        }

        var minecraft = Minecraft.getInstance();
        if (minecraft.level != world || minecraft.getConnection() != session) {
            stopObservation = null;
            return;
        }
        if (now >= observation.deadline || observation.checking || now < observation.nextCheck) {
            return;
        }

        var queries = new ArrayList<CompletableFuture<Void>>();
        observation.checking = true;
        for (var entry : observation.actions.entrySet()) {
            if (unsettled(entry.getValue())) {
                var args = new JsonObject();
                args.addProperty("op", "status");
                args.addProperty("action", entry.getKey());
                queries.add(call("atelier_action", args).handle((reply, failure) -> {
                    if (stopObservation == observation && failure == null && reply.has("unconfirmed")
                            && reply.has("action") && entry.getKey().equals(reply.get("action").getAsString())) {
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
        var args = new JsonObject();
        args.addProperty("op", "status");
        args.addProperty("action", id);
        var wait = new ActionWait(id, new CompletableFuture<>());
        // Subscribe before querying so a fast completion between the request and reply cannot get lost.
        waits.add(wait);
        return call("atelier_action", args).thenCompose(first -> {
            if (!running(first)) {
                return CompletableFuture.completedFuture(first);
            }

            return wait.signal().completeOnTimeout(null, 20, TimeUnit.SECONDS)
                    .thenComposeAsync(ignored -> call("atelier_action", args), Minecraft.getInstance());
        }).whenComplete((value, error) -> waits.remove(wait));
    }

    private static boolean running(JsonObject event) {
        if (!event.has("phase")) {
            return false;
        }
        return switch (event.get("phase").getAsString()) {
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

    public void wake() {
        List.copyOf(waits).forEach(wait -> wait.signal().complete(null));
    }

    public void cancelWaits() {
        List.copyOf(waits).forEach(wait -> wait.signal().cancel(false));
        waits.clear();
    }

    // This link carries only isolated trial operations. A visit can span its request and reply.
    void followVisit(ClientLevel current) {
        if (session != Minecraft.getInstance().getConnection()) {
            return;
        }
        dimension = current.dimension().location();
        world = current;
        pending.replaceAll((id, request) -> new Pending(id, request.future, request.startedAtNanos,
                request.session, current, dimension, request.check));
    }

    void returned(ClientLevel current) {
        if (session == Minecraft.getInstance().getConnection() && current.dimension().location().equals(dimension)) {
            world = current;
            pending.replaceAll((id, request) -> new Pending(id, request.future, request.startedAtNanos,
                    request.session, current, request.dimension, request.check));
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
        var expired = new ArrayList<Pending>();
        Iterator<Map.Entry<Long, Pending>> iterator = pending.entrySet().iterator();
        while (iterator.hasNext()) {
            Pending request = iterator.next().getValue();
            Minecraft minecraft = Minecraft.getInstance();
            if (request.session() != minecraft.getConnection() || minecraft.level != request.world()
                    || now - request.startedAtNanos() >= TIMEOUT_NANOS) {
                expired.add(request);
                iterator.remove();
            }
        }
        // Completing a request can synchronously start another one.
        for (var request : expired) {
            var game = Minecraft.getInstance();
            if (request.check().readOnly() || request.session() != game.getConnection()
                    || request.world() != game.level) {
                rememberUnconfirmed(request);
                continue;
            }
            // Query by transport receipt; never submit a write twice after an ambiguous timeout.
            var lookup = new JsonObject();
            lookup.addProperty("sequence", request.id());
            call("receipt_lookup", lookup).whenComplete((value, error) -> {
                if (error == null && !value.has("receiptUnavailable") && !value.has("error")
                        && request.session() == game.getConnection() && request.world() == game.level) {
                    request.future().complete(value);
                } else {
                    rememberUnconfirmed(request);
                }
            });
        }

        checkStopped(now);
    }

    private static CompletableFuture<JsonObject> failed(String message) {
        return CompletableFuture.failedFuture(new IllegalArgumentException(message));
    }

    private record Pending(
            long id, CompletableFuture<JsonObject> future,
            long startedAtNanos,
            ClientPacketListener session,
            ClientLevel world,
            ResourceLocation dimension,
            ReceiptCheck check) {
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

    private record ReceiptCheck(String action, String request, boolean readOnly, String scope) {
        private static ReceiptCheck sent(String tool, JsonObject args, String scope) {
            if (AtelierPackets.readOnly(tool, args)) {
                return new ReceiptCheck(null, null, true, scope);
            }

            return switch (tool) {
                case "atelier_scratch" -> "export".equals(text(args, "op"))
                        ? newAction(args, scope)
                        : new ReceiptCheck(null, null, false, scope);
                case "atelier_nbt" -> "patch".equals(text(args, "op"))
                        ? newAction(args, scope)
                        : new ReceiptCheck(null, null, false, scope);
                case "atelier_build", "atelier_stamp", "atelier_terrain", "axiom_apply", "structure_import",
                        "rewind_apply" ->
                    newAction(args, scope);
                case "atelier_action" -> Set.of("undo", "redo").contains(text(args, "op"))
                        ? newAction(args, scope)
                        : new ReceiptCheck(id(args, "action"), null, false, scope);
                default -> new ReceiptCheck(null, null, false, scope);
            };
        }

        private static ReceiptCheck newAction(JsonObject args, String scope) {
            String request = id(args, "request");
            return new ReceiptCheck(request, request, false, scope);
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

        private String message() {
            if (action != null) {
                return "The action outcome is unknown. In the original world and project, call atelier_action with "
                        + "op=status and this action ID before retrying."
                        + (request == null
                                ? ""
                                : " If necessary, retry the original submission with the same request ID.");
            }

            if (readOnly) {
                return "The read did not return a verified result. Retry the query in the same world.";
            }
            return "Write outcome unknown. Inspect status and the original world. Do not repeat the write.";
        }

        private JsonObject result() {
            var result = Values.error(message());
            if (!readOnly) {
                result.addProperty("submission", "unknown");
            }

            if (action != null) {
                result.addProperty("action", action);
                var query = new JsonObject();
                query.addProperty("op", "status");
                query.addProperty("action", action);
                result.add("check", query);
            }

            if (request != null) {
                result.addProperty("request", request);
                result.addProperty("submission", "unknown");
            }
            return result;
        }
    }

    private record ActionWait(String id, CompletableFuture<Void> signal) {
    }

    private final class StopObservation {
        private final Map<String, JsonObject> actions;
        private final Consumer<List<JsonObject>> update;
        private final long deadline = System.nanoTime() + STOP_OBSERVATION_NANOS;
        private long nextCheck;
        private boolean checking;

        private StopObservation(Map<String, JsonObject> actions, Consumer<List<JsonObject>> update) {
            this.actions = actions;
            this.update = update;
        }

        private void publish() {
            update.accept(List.copyOf(actions.values()));
            if (actions.values().stream().noneMatch(ServerLink::unsettled)) {
                stopObservation = null;
            }
        }
    }
}
