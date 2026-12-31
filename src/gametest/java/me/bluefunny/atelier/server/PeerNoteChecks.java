package me.bluefunny.atelier.server;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.moulberry.axiom.annotations.data.TextAnnotationData;
import com.moulberry.axiom.render.annotations.Annotations;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestDedicatedServerContext;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.fabricmc.fabric.api.util.TriState;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;

import me.lucko.fabric.api.permissions.v0.PermissionCheckEvent;

import me.bluefunny.atelier.axiom.AnnotationSpec;
import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.edit.NativeBatch;
import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.protocol.Values;

/** Exercise the server's shared-note stream through the observer's live annotation registry. */
public final class PeerNoteChecks implements AutoCloseable {
    private static final BlockPos START = new BlockPos(15, 82, -1);
    private static final int WAIT_TICKS = 200;
    private static ServerPlayer deniedRead;
    private static ServerPlayer deniedBuild;

    static {
        PermissionCheckEvent.EVENT.register((source, node) -> source instanceof CommandSourceStack stack
                && (deniedRead != null && stack.getEntity() == deniedRead && node.equals("atelier.read")
                        || deniedBuild != null && stack.getEntity() == deniedBuild && node.equals("atelier.build"))
                                ? TriState.FALSE
                                : TriState.DEFAULT);
    }

    private final TestDedicatedServerContext server;
    private final ClientGameTestContext context;
    private final UUID owner;
    private final UUID observer;
    private final UUID id = UUID.randomUUID();
    private final UUID pulse = UUID.randomUUID();
    private final String text = "Atelier peer\n" + id;
    private boolean created;
    private long movedRevision;
    private TextAnnotationData moved;
    private Runnable restoreDisplay;
    private JsonObject wireNote;
    private JsonObject replayed;
    private boolean pulsing;
    private boolean readLost;
    private boolean readRestored;

    private PeerNoteChecks(ClientGameTestContext context, TestDedicatedServerContext server, UUID owner,
            UUID observer) {
        this.context = context;
        this.server = server;
        this.owner = owner;
        this.observer = observer;
    }

    public static PeerNoteChecks observe(ClientGameTestContext context, TestDedicatedServerContext server) {
        var observer = context.computeOnClient(client -> client.player.getUUID());
        var owner = server.computeOnServer(game -> {
            var peer = game.getPlayerList().getPlayerByName("AtelierPeer");
            require(peer != null && !peer.getUUID().equals(observer) && peer.level() == game.overworld(),
                    "Shared note author must be the other online player in the overworld");
            return peer.getUUID();
        });
        var notes = new PeerNoteChecks(context, server, owner, observer);
        context.runOnClient(client -> require(Annotations.getData(notes.id) == null,
                "The observer's annotation registry already contains the fixture ID"));
        // The first delivered note orders the receiver registration before the two read requests.
        var restoreRequest = server.computeOnServer(game -> notes.watchReads(game.getPlayerList().getPlayer(observer)));
        boolean ready = false;
        try {
            notes.restoreDisplay = context.computeOnClient(client -> notes.watchDisplay());
            notes.createAndMove(context);
            var baseline = context.computeOnClient(client -> {
                require(notes.wireNote != null && Values.whole(notes.wireNote, "revision", 0) == notes.movedRevision,
                        "The observer did not receive the moved annotation revision");
                return notes.wireNote;
            });
            notes.checkReadOnly(baseline.getAsJsonObject("config"));
            notes.checkSameTickRead(baseline);
            notes.restoreDisplay();
            ready = true;
            return notes;
        } finally {
            server.runOnServer(game -> restoreRequest.run());
            if (!ready) {
                notes.close();
            }
        }
    }

    private void createAndMove(ClientGameTestContext context) {
        var config = new JsonObject();
        config.addProperty("mode", "text");
        config.addProperty("text", text);
        var points = new JsonArray();
        points.add(Values.point(START));
        config.add("points", points);
        var initial = server.computeOnServer(game -> AnnotationLedger.get(game.overworld())
                .create(owner, id, AnnotationSpec.parse(config)));
        created = true;
        checkNote(initial, START);
        var original = awaitText(context, null);

        var move = new JsonObject();
        move.addProperty("mode", "move");
        move.add("offset", Values.point(BlockPos.ZERO.east()));
        var updated = server.computeOnServer(game -> AnnotationLedger.get(game.overworld())
                .replace(owner, id, initial.revision(), initial.spec().change(move)));
        checkNote(updated, START.east());
        require(updated.revision() > initial.revision(), "Moving the shared note did not advance its revision");
        movedRevision = updated.revision();
        moved = awaitText(context, original);
    }

    private void checkReadOnly(JsonObject expected) {
        try {
            server.runOnServer(game -> {
                var player = game.getPlayerList().getPlayer(observer);
                require(NativeBatch.canBuild(player) && AtelierPermission.ANNOTATION_SHARE.allowed(player),
                        "Expected an authorized observer before restricting annotation writes");
                deniedBuild = player;
                require(AtelierPermission.READ.allowed(player) && !NativeBatch.canBuild(player),
                        "The annotation observer is not read-only");
            });
            var listing = call(command("list", id));
            var entries = listing.getAsJsonArray("entries");
            require(!listing.has("error") && entries != null && entries.asList().stream()
                    .map(entry -> entry.getAsJsonObject()).anyMatch(this::matchesMoved),
                    "Read-only observer could not list the moved annotation: " + listing);
            var detail = call(command("get", id));
            var config = detail.getAsJsonObject("config");
            require(!detail.has("error") && matchesMoved(detail) && config != null
                    && config.equals(expected),
                    "Read-only observer could not get the moved annotation: " + detail);

            var write = command("text", id);
            var shape = write.getAsJsonObject("config");
            shape.addProperty("text", "Read-only observer must not create a note");
            var points = new JsonArray();
            points.add(Values.point(START.east(2)));
            shape.add("points", points);
            var rejected = call(write);
            require("access_revoked".equals(Values.text(rejected, "code", ""))
                    && "rejected".equals(Values.text(rejected, "submission", ""))
                    && rejected.has("error")
                    && !rejected.has("annotationTicket"), "Read-only observer submitted an annotation: " + rejected);
        } finally {
            server.runOnServer(game -> deniedBuild = null);
        }
    }

    private boolean matchesMoved(JsonObject entry) {
        return id.toString().equals(Values.text(entry, "id", ""))
                && Values.whole(entry, "revision", 0) == movedRevision
                && entry.has("mine") && !entry.get("mine").getAsBoolean();
    }

    private void checkSameTickRead(JsonObject baseline) {
        context.runOnClient(client -> {
            require(Annotations.getData(id) == moved && baseline.equals(wireNote),
                    "The observer did not hold the exact unchanged annotation revision before the read pulse");
            pulsing = true;
            var link = AtelierClient.session().link();
            // Both queries are real requests; their replies may be invalidated by the access transition.
            link.call("annotation_shared", command("get", pulse));
            link.call("annotation_shared", command("get", pulse));
        });
        context.waitFor(client -> readLost && readRestored && replayed != null
                && Annotations.getData(id) instanceof TextAnnotationData data && data != moved, WAIT_TICKS);
        moved = context.computeOnClient(client -> {
            require(baseline.equals(replayed), "Read recovery replayed a different annotation revision or shape");
            pulsing = false;
            return (TextAnnotationData) Annotations.getData(id);
        });
        server.runOnServer(game -> {
            var ledger = AnnotationLedger.get(game.overworld());
            var note = ledger.find(id);
            require(note != null && note.revision() == movedRevision && ledger.revision() == movedRevision,
                    "The annotation ledger changed during read-only observation or read recovery");
            checkNote(note, START.east());
        });
    }

    @SuppressWarnings("unchecked")
    private Runnable watchReads(ServerPlayer player) {
        var connection = player.connection;
        var type = AtelierPackets.REQUEST_TYPE;
        var original = (ServerPlayNetworking.PlayPayloadHandler<AtelierPackets.Request>) ServerPlayNetworking
                .unregisterReceiver(connection, type.id());
        require(original != null, "Missing Atelier request receiver");
        ServerPlayNetworking.registerReceiver(connection, type, new ServerPlayNetworking.PlayPayloadHandler<>() {
            private Runnable first;

            @Override
            public void receive(AtelierPackets.Request packet, ServerPlayNetworking.Context handler) {
                if (!packet.tool().equals("annotation_shared") || !pulse.toString().equals(Values.text(
                        JsonParser.parseString(packet.arguments()).getAsJsonObject(), "conversation", ""))) {
                    original.receive(packet, handler);
                    return;
                }
                if (first == null) {
                    first = () -> original.receive(packet, handler);
                    return;
                }
                var game = handler.server();
                require(game.isSameThread() && AtelierPermission.READ.allowed(player),
                        "Expected an authorized observer on the server thread");
                int tick = game.getTickCount();
                // Release both requests in one server turn, so a normal tick cannot observe the denied state.
                deniedRead = player;
                try {
                    require(AtelierPermission.READ.decision(player) == AtelierPermission.Decision.DENIED,
                            "Could not deny read access to the observer");
                    first.run();
                } finally {
                    deniedRead = null;
                    first = null;
                }
                original.receive(packet, handler);
                require(game.getTickCount() == tick && AtelierPermission.READ.allowed(player),
                        "The observer's read permission did not recover in the same tick");
            }
        });
        return () -> {
            ServerPlayNetworking.unregisterReceiver(connection, type.id());
            ServerPlayNetworking.registerReceiver(connection, type, original);
        };
    }

    @SuppressWarnings("unchecked")
    private Runnable watchDisplay() {
        var type = AtelierPackets.DISPLAY_TYPE;
        var original = (ClientPlayNetworking.PlayPayloadHandler<AtelierPackets.Display>) ClientPlayNetworking
                .unregisterReceiver(type.id());
        require(original != null, "Missing Atelier display receiver");
        ClientPlayNetworking.registerReceiver(type, (packet, handler) -> {
            original.receive(packet, handler);
            var event = JsonParser.parseString(packet.json()).getAsJsonObject();
            if (event.has("annotationSync")) {
                for (var item : event.getAsJsonArray("entries")) {
                    var entry = item.getAsJsonObject();
                    if (id.toString().equals(Values.text(entry, "id", ""))) {
                        wireNote = entry;
                        if (readLost) {
                            replayed = entry;
                        }
                    }
                }
            } else if (pulsing && event.has("usageAllowed")) {
                boolean allowed = Values.flag(event.getAsJsonObject("capabilities").getAsJsonObject("readWorld"),
                        "allowed", false);
                if (!allowed) {
                    require(!readLost && Annotations.getData(id) == null,
                            "Publishing read loss did not clear the observer's annotation");
                    readLost = true;
                } else if (readLost) {
                    readRestored = true;
                }
            }
        });
        return () -> {
            ClientPlayNetworking.unregisterReceiver(type.id());
            ClientPlayNetworking.registerReceiver(type, original);
        };
    }

    private JsonObject command(String mode, UUID scope) {
        var args = new JsonObject();
        args.addProperty("op", "annotation");
        args.addProperty("conversation", scope.toString());
        var config = new JsonObject();
        config.addProperty("scope", "shared");
        config.addProperty("mode", mode);
        if (mode.equals("get")) {
            config.addProperty("id", id.toString());
        }
        args.add("config", config);
        return args;
    }

    private JsonObject call(JsonObject args) {
        var future = context.computeOnClient(client -> AtelierClient.session().link().call("annotation_shared", args));
        context.waitFor(client -> future.isDone(), WAIT_TICKS);
        return future.join();
    }

    private void restoreDisplay() {
        if (restoreDisplay != null) {
            context.runOnClient(client -> restoreDisplay.run());
            restoreDisplay = null;
        }
    }

    public void checkRevoked(ClientGameTestContext context) {
        context.waitFor(client -> Annotations.getData(id) == null, WAIT_TICKS);
    }

    public void finish(ClientGameTestContext context, TestDedicatedServerContext server) {
        awaitText(context, moved);
        server.runOnServer(game -> {
            var ledger = AnnotationLedger.get(game.overworld());
            var erased = ledger.erase(owner, id, movedRevision);
            checkNote(erased, START.east());
            require(ledger.find(id) == null, "The shared note survived deletion in the server ledger");
        });
        created = false;
        context.waitFor(client -> Annotations.getData(id) == null, WAIT_TICKS);
    }

    @Override
    public void close() {
        restoreDisplay();
        if (!created) {
            return;
        }
        server.runOnServer(game -> {
            var ledger = AnnotationLedger.get(game.overworld());
            var note = ledger.find(id);
            if (note != null) {
                ledger.erase(owner, id, note.revision());
            }
        });
        created = false;
    }

    private void checkNote(AnnotationLedger.Item item, BlockPos position) {
        require(item.id().equals(id) && item.owner().equals(owner) && item.spec().mode().equals("text")
                && item.spec().points().equals(List.of(position))
                && item.spec().config().get("text").getAsString().equals(text),
                "The server stored the wrong shared note at " + position);
    }

    private TextAnnotationData awaitText(ClientGameTestContext context, TextAnnotationData previous) {
        var observed = new AtomicReference<TextAnnotationData>();
        context.waitFor(client -> {
            if (Annotations.getData(id) instanceof TextAnnotationData data && data != previous) {
                observed.set(data);
                return true;
            }
            return false;
        }, WAIT_TICKS);
        return observed.get();
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
