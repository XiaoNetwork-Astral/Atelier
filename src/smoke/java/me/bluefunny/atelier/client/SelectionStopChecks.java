package me.bluefunny.atelier.client;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Blocks;

import me.bluefunny.atelier.client.ui.SelectionDetailsChecks;
import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.protocol.ModelConnection;
import me.bluefunny.atelier.protocol.Values;

/** Exercises forced permission stops and model loss against real client sessions. */
public final class SelectionStopChecks {
    private static final String STOPPED = "Selection stop probe";
    private static final String LATE_REPLY = "This old reply must never be published.";
    private final Anchors.Permission target;
    private final Model model = new Model();
    private AtelierSession session;
    private Anchors.Anchor selection;
    private Anchors.Anchor unrelated;
    private ModelLoss modelLoss;
    private int step;
    private int ticks;

    public SelectionStopChecks(Anchors.Permission target) {
        this.target = target;
    }

    public boolean tick(Minecraft client) {
        if (modelLoss != null) {
            return modelLoss.tick(client);
        }
        require(++ticks < 240, "Selection stop check stalled at step " + step);
        switch (step) {
            case 0 -> {
                session = AtelierClient.session();
                if (client.player == null || !session.siteReadable() || !session.selectionReady()) {
                    return false;
                }
                session.connectApi(model);
                selection = select(client.player.blockPosition().offset(3, 2, 0), STOPPED);
                unrelated = select(client.player.blockPosition().offset(5, 2, 0), "Unrelated stop probe");
            }
            case 1 -> {
                if (!session.selectionReady()) {
                    return false;
                }
                require(session.send("Inspect the fixture selection."), "Initial player input rejected");
            }
            case 2 -> {
                if (model.requests == 0) {
                    return false;
                }
                session.results().attach(selection.id());
                SelectionDetailsChecks.lockedToggles(session.anchors(), selection.id());
            }
            case 3 -> {
                if (!session.selectionReady()) {
                    return false;
                }
                var anchors = session.anchors();
                require(anchors.shown(selection) && !anchors.persistent(selection) && anchors.locked(selection)
                        && !session.constructionPaused() && session.busy(),
                        "Visibility or persistence settings interrupted active work");
                anchors.permission(unrelated, Anchors.Permission.READ);
                require(session.busy() && !session.constructionPaused() && anchors.locked(selection),
                        "Downgrading an unclaimed selection stopped unrelated work");
                anchors.permission(selection, target);
                require(!session.busy() && session.constructionPaused() && !anchors.locked(selection),
                        "Forced downgrade did not immediately stop and release its owner");
                require(anchors.permission(selection) == target, "The player's downgrade was not applied");
                model.reply.complete(answer(LATE_REPLY));
            }
            case 4 -> {
                if (!session.selectionReady()) {
                    return false;
                }
                require(model.requests == 1 && session.lines().stream().noneMatch(line -> LATE_REPLY.equals(line.text())
                        || line.author().equals("Atelier") && line.text().contains(I18n.get("atelier.stopped", 0, 0))),
                        "The stop started inference or published a late answer");
                require(session.send("Check the outcome without making edits."), "Fresh player input rejected");
            }
            case 5 -> {
                if (model.requests < 2) {
                    return false;
                }
                var current = lastContent("user").getAsJsonObject("selection");
                var stopped = current.getAsJsonObject("previousSelectionStop");
                require(stopped != null && stopped.keySet().equals(Set.of("code", "permission", "message"))
                        && "selection_permission_downgraded".equals(Values.text(stopped, "code", ""))
                        && target.name().equals(Values.text(stopped, "permission", ""))
                        && Values.text(stopped, "message", "").contains(target == Anchors.Permission.READ
                                ? "read-only (READ)"
                                : "no access (DENY)")
                        && !stopped.toString().contains(STOPPED), "Missing or unsafe model stop context: " + stopped);
                if (target == Anchors.Permission.DENY) {
                    require(!current.toString().contains(STOPPED), "Fresh context exposed the forbidden selection");
                }
                model.reply.complete(contextCall());
            }
            case 6 -> {
                if (model.requests < 3) {
                    return false;
                }
                var context = lastContent("tool");
                require(!context.has("selectionStop") && !Values.flag(context, "constructionPaused", true),
                        "Fresh instruction retained a stale stop or failed to obtain its ordinary grant: " + context);
                model.reply.complete(answer("Inspected without making changes."));
            }
            case 7 -> {
                if (session.busy()) {
                    return false;
                }
                var anchors = session.anchors();
                anchors.remove(anchors.managed().indexOf(selection));
                anchors.remove(anchors.managed().indexOf(unrelated));
                session.disconnect();
                modelLoss = new ModelLoss(session, target == Anchors.Permission.DENY);
            }
            default -> throw new AssertionError("Unexpected selection stop check step " + step);
        }
        step++;
        ticks = 0;
        return false;
    }

    private Anchors.Anchor select(BlockPos pos, String name) {
        var anchors = session.anchors();
        require(anchors.add(pos), "Could not create the selection stop fixture");
        int id = anchors.lastId();
        require(anchors.rename(anchors.find(id), name), "Could not name the selection stop fixture");
        var a = anchors.find(id);
        anchors.permission(a, Anchors.Permission.WRITE);
        return a;
    }

    private JsonObject lastContent(String role) {
        for (var entry : model.history.asList().reversed()) {
            var message = entry.getAsJsonObject();
            if (role.equals(Values.text(message, "role", ""))) {
                return JsonParser.parseString(Values.required(message, "content")).getAsJsonObject();
            }
        }
        throw new AssertionError("Missing model message of role " + role);
    }

    private static JsonObject contextCall() {
        return JsonParser.parseString("""
                {"role":"assistant","tool_calls":[{"id":"stop-context","type":"function",
                  "function":{"name":"atelier_context","arguments":"{}"}}]}
                """).getAsJsonObject();
    }

    private static JsonObject answer(String text) {
        var answer = new JsonObject();
        answer.addProperty("role", "assistant");
        answer.addProperty("content", text);
        return answer;
    }

    private static void require(boolean condition, String failure) {
        if (!condition) {
            throw new AssertionError(failure);
        }
    }

    /** The model connection is independent of both the game connection and the selection-save receiver. */
    private static final class ModelLoss {
        private static final String NAME = "Model loss stop probe";
        private static final String INSTRUCTION = "Build the paced model loss fixture.";
        private static final int CELLS = 5;
        private static final int INTERVAL = 40;

        private final AtelierSession session;
        private final boolean dropReceipt;
        private Runnable restoreReceiver;
        private Runnable heldReply;
        private CompletableFuture<BridgePeer> opening;
        private CompletableFuture<JsonObject> reply;
        private CompletableFuture<Void> save;
        private CompletableFuture<Site> snapshot;
        private CompletableFuture<Void> cleanup;
        private BridgePeer peer;
        private Anchors.Anchor region;
        private Site stopped;
        private String build;
        private String action;
        private int initialActions;
        private int changed;
        private int step;
        private int ticks;

        ModelLoss(AtelierSession session, boolean dropReceipt) {
            this.session = session;
            this.dropReceipt = dropReceipt;
        }

        boolean tick(Minecraft client) {
            try {
                return advance(client);
            } catch (IOException | RuntimeException | AssertionError failure) {
                releaseReply();
                if (opening != null) {
                    opening.thenAccept(connected -> {
                        try {
                            connected.close();
                        } catch (IOException closing) {
                            failure.addSuppressed(closing);
                        }
                    });
                }
                throw new AssertionError("Model loss with " + (dropReceipt ? "failed" : "pending")
                        + " save receipt, step " + step, failure);
            }
        }

        @SuppressWarnings("unchecked")
        private void delaySaveReply() {
            // A lockstep game test must keep both tick loops running while the model disconnects.
            var type = AtelierPackets.REPLY_TYPE;
            var original = (ClientPlayNetworking.PlayPayloadHandler<AtelierPackets.Reply>) ClientPlayNetworking
                    .unregisterReceiver(type.id());
            require(original != null, "Missing client reply receiver");
            restoreReceiver = () -> {
                ClientPlayNetworking.unregisterReceiver(type.id());
                ClientPlayNetworking.registerReceiver(type, original);
            };
            ClientPlayNetworking.registerReceiver(type, (packet, context) -> {
                if (heldReply == null && packet.json().contains("\"applied\":true")) {
                    heldReply = () -> original.receive(packet, context);
                } else {
                    original.receive(packet, context);
                }
            });
        }

        private void releaseReply() {
            if (restoreReceiver != null) {
                restoreReceiver.run();
                restoreReceiver = null;
                if (heldReply != null) {
                    var deliver = heldReply;
                    heldReply = null;
                    deliver.run();
                }
            }
        }

        private boolean advance(Minecraft client) throws IOException {
            require(++ticks < 240, "Model loss check stalled");
            var server = client.getSingleplayerServer();
            require(server != null, "Model loss fixture requires the integrated server");
            var anchors = session.anchors();
            if (reply != null && !reply.isDone()) {
                return false;
            }
            switch (step) {
                case 0 -> {
                    if (!session.siteReadable() || !session.selectionReady() || !AtelierClient.ADMIN.idle()) {
                        return false;
                    }
                    session.connectMcp();
                    session.design().automatic(false);
                    var from = client.player.blockPosition().offset(2, 6, 2);
                    var to = from.east(CELLS - 1);
                    require(anchors.add(from) && anchors.extend(to), "Could not select the paced row");
                    int id = anchors.lastId();
                    require(anchors.rename(anchors.find(id), NAME), "Could not name the paced row");
                    region = anchors.find(id);
                    require(anchors.permission(region) == Anchors.Permission.WRITE && !anchors.persistent(region),
                            "Expected a temporary writable selection");
                    build = """
                            {"options":{"pace":1,"interval":%d},
                             "parts":[{"from":%s,"to":%s,"block":"stone"}]}
                            """.formatted(INTERVAL, Values.point(from), Values.point(to));
                    snapshot = server.submit(() -> site(server.overworld()));
                    opening = BridgePeer.open(session.descriptor());
                }
                case 1 -> {
                    if (!opening.isDone() || !snapshot.isDone() || !session.selectionReady()) {
                        return false;
                    }
                    peer = opening.join();
                    require(snapshot.join().written().isEmpty(), "Paced row was not empty on the server");
                    reply = peer.call("context", "{}");
                }
                case 2 -> {
                    body(reply.join());
                    require(session.ready(), "The MCP peer did not bind to the session");
                    reply = action("list");
                }
                case 3 -> {
                    var list = reply.join();
                    require(list.has("total"), "Could not query the server action baseline: " + list);
                    initialActions = list.get("total").getAsInt();
                    require(session.send(INSTRUCTION), "Player could not authorize the fixture");
                    reply = peer.call("context", "{}");
                }
                case 4 -> {
                    var delivered = reply.join();
                    require(!Values.flag(body(delivered), "constructionPaused", true)
                            && delivered.getAsJsonArray("content").size() == 2,
                            "Player instruction did not unpause the bound peer: " + delivered);
                    var messages = body(delivered, 1).getAsJsonArray("playerMessages");
                    require(messages.size() == 1 && INSTRUCTION.equals(Values.required(
                            messages.get(0).getAsJsonObject(), "text")), "Incorrect fixture instruction: " + messages);
                    reply = peer.call("action", "{\"op\":\"claim\",\"regions\":[" + region.id() + "]}");
                }
                case 5 -> {
                    body(reply.join());
                    require(anchors.locked(region), "The approved work would not own the fixture selection");
                    reply = peer.call("build", build);
                }
                case 6 -> {
                    var draft = body(reply.join());
                    require("preview".equals(Values.required(draft, "phase")), "Build bypassed approval: " + draft);
                    action = Values.required(draft, "action");
                    reply = peer.call("action", "{\"op\":\"present\"}");
                }
                case 7 -> {
                    require(Values.flag(body(reply.join()), "awaitingPlayer", false) && session.design().canApprove(),
                            "No player approval available for the paced row");
                    session.design().approve();
                }
                case 8 -> {
                    if (!session.results().building()) {
                        return false;
                    }
                    reply = action("status");
                }
                case 9 -> {
                    var active = reply.join();
                    String phase = Values.text(active, "phase", "");
                    require(active.has("changed"), "Could not query live construction: " + active);
                    int written = active.get("changed").getAsInt();
                    if (Set.of("queued", "running").contains(phase) && written == 0) {
                        reply = action("status");
                        return false;
                    }
                    require("running".equals(phase) && written > 0 && written < CELLS,
                            "Expected real, partially executed construction: " + active);
                }
                case 10 -> {
                    if (!AtelierClient.ADMIN.idle()) {
                        return false;
                    }
                    if (!dropReceipt) {
                        delaySaveReply();
                    }
                    require(session.results().building() && anchors.locked(region)
                            && !session.constructionPaused() && session.selectionReady(),
                            "Work was not locked and live");
                    require(anchors.setPersistent(region, true) && anchors.persistent(region),
                            "Could not toggle persistence on the locked selection");
                    save = session.accessReady();
                    require(!save.isDone(), "Expected a real selection write in flight");
                    if (dropReceipt) {
                        // Lose only the reply receiver, not the sent write or the player connection.
                        AtelierClient.ADMIN.disconnect();
                        require(save.isCompletedExceptionally(), "Selection write did not lose its receipt");
                    }
                    peer.close();
                    peer = null;
                }
                case 11 -> {
                    if (!session.constructionPaused() || !dropReceipt && heldReply == null) {
                        return false;
                    }
                    require(!session.ready() && !session.selectionReady() && (dropReceipt
                            ? save.isCompletedExceptionally()
                            : !save.isDone()),
                            "The MCP peer was not lost while selection access was unconfirmed");
                    releaseReply();
                    reply = action("status");
                }
                case 12 -> {
                    var receipt = reply.join();
                    require("Connection closed".equals(Values.text(receipt, "reason", "")),
                            "The server did not stop the approved action for model loss: " + receipt);
                    if ("stopping".equals(Values.required(receipt, "phase"))) {
                        reply = action("status");
                        return false;
                    }
                    changed = receipt.get("changed").getAsInt();
                    require("stopped".equals(Values.required(receipt, "phase")) && changed > 0 && changed < CELLS
                            && receipt.get("unconfirmed").getAsInt() == 0, "No confirmed partial stop: " + receipt);
                    snapshot = server.submit(() -> site(server.overworld()));
                    var query = new JsonObject();
                    query.addProperty("dimension", region.dimension());
                    query.addProperty("persistent", true);
                    reply = AtelierClient.ADMIN.call("selection_masks", query);
                }
                case 13 -> {
                    if (!snapshot.isDone() || !save.isDone()) {
                        return false;
                    }
                    require(save.isCompletedExceptionally() == dropReceipt, "Unexpected selection save outcome");
                    stopped = snapshot.join();
                    require(stopped.written().size() == changed, "Server blocks did not match the stopped receipt");
                    var saved = reply.join().getAsJsonObject("persistent");
                    require(saved != null && saved.entrySet().stream().map(e -> e.getValue().getAsJsonObject())
                            .anyMatch(row -> NAME.equals(Values.required(row, "name"))
                                    && "WRITE".equals(Values.required(row, "permission"))),
                            "The actual save did not preserve the selection's write setting: " + saved);
                    require(anchors.setPersistent(region, false), "Could not undo the fixture persistence gesture");
                    save = session.accessReady();
                    opening = BridgePeer.open(session.descriptor());
                }
                case 14 -> {
                    if (!opening.isDone() || !save.isDone()) {
                        return false;
                    }
                    save.join();
                    peer = opening.join();
                    reply = peer.call("context", "{}");
                }
                case 15 -> {
                    var context = reply.join();
                    require(Values.flag(body(context), "constructionPaused", false)
                            && context.getAsJsonArray("content").size() == 1
                            && !context.toString().contains(INSTRUCTION),
                            "Reconnecting authorized or delivered old work again: " + context);
                    reply = peer.call("build", build);
                }
                case 16 -> {
                    var denied = reply.join();
                    require(Values.flag(denied, "isError", false)
                            && Values.required(body(denied, 0), "error").contains("new player message"),
                            "Replacement peer could repeat the approved action: " + denied);
                }
                case 17 -> {
                    // Observe two actual dispatch opportunities before checking for late writes or submissions.
                    if (server.getTickCount() < stopped.tick() + 2 * INTERVAL) {
                        return false;
                    }
                    reply = action("list");
                    snapshot = server.submit(() -> site(server.overworld()));
                }
                case 18 -> {
                    if (!snapshot.isDone() || anchors.locked(region)) {
                        return false;
                    }
                    var list = reply.join();
                    require(list.has("total") && list.get("total").getAsInt() == initialActions + 1
                            && list.get("planning").getAsInt() == 0
                            && list.getAsJsonArray("actions").asList().stream().map(e -> e.getAsJsonObject())
                                    .filter(row -> action.equals(Values.required(row, "action"))).count() == 1,
                            "Approved action executed more than once: " + list);
                    require(snapshot.join().written().equals(stopped.written()), "A stopped action wrote a late cell");
                    anchors.removeAnchor(region);
                    save = session.accessReady();
                    peer.close();
                    peer = null;
                    session.disconnect();
                    cleanup = server.submit(() -> stopped.written().forEach(
                            cell -> server.overworld().setBlock(cell, Blocks.AIR.defaultBlockState(), 2)));
                }
                case 19 -> {
                    if (!cleanup.isDone() || !save.isDone()) {
                        return false;
                    }
                    cleanup.join();
                    save.join();
                    return true;
                }
                default -> throw new AssertionError("Unexpected model loss step " + step);
            }
            step++;
            ticks = 0;
            return false;
        }

        private CompletableFuture<JsonObject> action(String op) {
            var args = new JsonObject();
            args.addProperty("op", op);
            if ("status".equals(op)) {
                args.addProperty("action", action);
            }
            return session.link().call("atelier_action", args);
        }

        private Site site(ServerLevel level) {
            var written = new HashSet<BlockPos>();
            for (var cell : BlockPos.betweenClosed(region.from(), region.to())) {
                var state = level.getBlockState(cell);
                if (state.is(Blocks.STONE)) {
                    written.add(cell.immutable());
                } else {
                    require(state.isAir(), "Unexpected block at " + cell + ": " + state);
                }
            }
            return new Site(level.getServer().getTickCount(), written);
        }

        private record Site(int tick, Set<BlockPos> written) {
        }

        private static JsonObject body(JsonObject response) {
            require(!Values.flag(response, "isError", false), "Fixture tool failed: " + response);
            return body(response, 0);
        }

        private static JsonObject body(JsonObject response, int index) {
            return JsonParser.parseString(Values.required(response.getAsJsonArray("content").get(index)
                    .getAsJsonObject(), "text")).getAsJsonObject();
        }
    }

    private static final class BridgePeer implements AutoCloseable {
        private final Socket socket;
        private final BufferedReader input;
        private final BufferedWriter output;
        private int sequence;

        private BridgePeer(Socket socket) throws IOException {
            this.socket = socket;
            input = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            output = new BufferedWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8));
        }

        static CompletableFuture<BridgePeer> open(Path path) {
            return CompletableFuture.supplyAsync(() -> {
                try {
                    var descriptor = JsonParser.parseString(Files.readString(path)).getAsJsonObject();
                    var socket = new Socket(Proxy.NO_PROXY);
                    try {
                        socket.connect(new InetSocketAddress(Values.required(descriptor, "address"),
                                descriptor.get("port").getAsInt()), 2000);
                        socket.setSoTimeout(5000);
                        var peer = new BridgePeer(socket);
                        peer.write(Values.required(descriptor, "token"));
                        return peer;
                    } catch (IOException | RuntimeException failure) {
                        socket.close();
                        throw failure;
                    }
                } catch (IOException failure) {
                    throw new UncheckedIOException(failure);
                }
            });
        }

        CompletableFuture<JsonObject> call(String name, String arguments) {
            int id = ++sequence;
            return CompletableFuture.supplyAsync(() -> {
                try {
                    write("""
                            {"jsonrpc":"2.0","id":%d,"method":"tools/call",
                             "params":{"name":"atelier_%s","arguments":%s}}
                            """.formatted(id, name, arguments).replace("\n", ""));
                    String line = input.readLine();
                    require(line != null, "Bridge disconnected before replying to " + name);
                    var response = JsonParser.parseString(line).getAsJsonObject();
                    require(response.has("result") && response.get("id").getAsInt() == id,
                            "Unexpected bridge response to " + name + ": " + response);
                    return response.getAsJsonObject("result");
                } catch (IOException failure) {
                    throw new UncheckedIOException(failure);
                }
            });
        }

        private void write(String frame) throws IOException {
            output.write(frame);
            output.newLine();
            output.flush();
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }

    private static final class Model implements ModelConnection {
        private int requests;
        private JsonArray history;
        private CompletableFuture<JsonObject> reply;

        @Override
        public String provider() {
            return "Selection stop fixture";
        }

        @Override
        public CompletableFuture<JsonObject> complete(JsonArray input) {
            requests++;
            history = input;
            reply = new CompletableFuture<>();
            return reply;
        }

        @Override
        public void close() {
            if (reply != null) {
                reply.cancel(false);
            }
        }
    }
}
