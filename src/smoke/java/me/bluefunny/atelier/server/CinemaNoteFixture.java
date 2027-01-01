package me.bluefunny.atelier.server;

import java.util.UUID;
import java.util.function.Consumer;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;

import me.bluefunny.atelier.axiom.AnnotationSpec;
import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.protocol.Values;

/** Seed the authoritative ledger while the two smoke clients are connected. */
public final class CinemaNoteFixture {
    private CinemaNoteFixture() {
    }

    public static void apply(ServerLevel level, UUID owner, UUID id, BlockPos at, int phase) {
        var ledger = AnnotationLedger.get(level);
        switch (phase) {
            case 0 -> {
                var command = new JsonObject();
                command.addProperty("mode", "text");
                command.addProperty("text", "Cinema\nEntrance");
                var points = new JsonArray();
                points.add(Values.point(at));
                command.add("points", points);
                ledger.create(owner, id, AnnotationSpec.parse(command));
            }
            case 1 -> {
                var prior = ledger.find(id);
                var command = new JsonObject();
                command.addProperty("mode", "move");
                command.add("offset", Values.point(BlockPos.ZERO.east()));
                var moved = ledger.replace(owner, id, prior.revision(), prior.spec().change(command));
                if (!moved.spec().points().getFirst().equals(at.east())) {
                    throw new AssertionError("Incorrect shared note target");
                }
            }
            case 2 -> ledger.erase(owner, id, ledger.find(id).revision());
            default -> throw new AssertionError("Unexpected shared note phase");
        }
    }

    public static long revision(ServerLevel level, UUID id) {
        var ledger = AnnotationLedger.get(level);
        var note = ledger.find(id);
        if (note == null || note.revision() != ledger.revision()) {
            throw new AssertionError("The shared note is not the unchanged latest annotation");
        }
        return note.revision();
    }

    @SuppressWarnings("unchecked")
    public static Runnable watchReads(ServerPlayer player, UUID conversation, Consumer<ServerPlayer> denyRead) {
        var connection = player.connection;
        var type = AtelierPackets.REQUEST_TYPE;
        var original = (ServerPlayNetworking.PlayPayloadHandler<AtelierPackets.Request>) ServerPlayNetworking
                .unregisterReceiver(connection, type.id());
        if (original == null) {
            throw new AssertionError("Missing Atelier request receiver");
        }
        ServerPlayNetworking.registerReceiver(connection, type, new ServerPlayNetworking.PlayPayloadHandler<>() {
            private Runnable first;

            @Override
            public void receive(AtelierPackets.Request packet, ServerPlayNetworking.Context handler) {
                if (!packet.tool().equals("annotation_shared") || !conversation.toString().equals(Values.text(
                        JsonParser.parseString(packet.arguments()).getAsJsonObject(), "conversation", ""))) {
                    original.receive(packet, handler);
                    return;
                }
                if (first == null) {
                    first = () -> original.receive(packet, handler);
                    return;
                }
                var game = handler.server();
                if (!game.isSameThread() || !AtelierPermission.READ.allowed(player)) {
                    throw new AssertionError("Expected an authorized observer on the server thread");
                }
                int tick = game.getTickCount();
                // Release both requests in one server turn, so a normal tick cannot observe the denied state.
                denyRead.accept(player);
                try {
                    if (AtelierPermission.READ.decision(player) != AtelierPermission.Decision.DENIED) {
                        throw new AssertionError("Could not deny read access to the observer");
                    }
                    first.run();
                } finally {
                    denyRead.accept(null);
                    first = null;
                }
                original.receive(packet, handler);
                if (game.getTickCount() != tick || !AtelierPermission.READ.allowed(player)) {
                    throw new AssertionError("The observer's read permission did not recover in the same tick");
                }
            }
        });
        return () -> {
            ServerPlayNetworking.unregisterReceiver(connection, type.id());
            ServerPlayNetworking.registerReceiver(connection, type, original);
        };
    }
}
