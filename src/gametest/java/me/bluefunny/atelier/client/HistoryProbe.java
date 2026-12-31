package me.bluefunny.atelier.client;

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestServerContext;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;

import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.protocol.Values;

public final class HistoryProbe {
    public static final String VISIT_LABEL = "Return with pending receipt";
    private final JsonObject point = new JsonObject();
    private final ClientGameTestContext ctx;
    private final AtelierSession session = AtelierClient.session();

    /** Exercise the internal history engine independently of the model-facing tool catalog. */
    public static JsonObject playerAction(ClientGameTestContext ctx, String input) {
        var args = JsonParser.parseString(input).getAsJsonObject();
        if (!Set.of("undo", "redo", "replace_remaining").contains(args.get("op").getAsString())) {
            throw new IllegalArgumentException("Expected an internal history operation");
        }

        var response = ctx.computeOnClient(c -> {
            var active = AtelierClient.session();
            args.addProperty("conversation", active.scope);
            args.addProperty("agent", "Player@" + active.scope);
            active.team().guard(null, args);
            if (!args.has("request")) {
                args.addProperty("request", UUID.randomUUID().toString());
            }

            return active.link().call("atelier_action", args);
        });
        ctx.waitFor(c -> response.isDone(), 200);
        return response.join();
    }

    public static void awaitSite(ClientGameTestContext ctx, boolean readable) {
        ctx.waitFor(c -> {
            var session = AtelierClient.session();
            return session.siteReadable() == readable && (!readable || session.accessReady().isDone()
                    && !session.accessReady().isCompletedExceptionally());
        }, 120);
    }

    public static String scope(ClientGameTestContext ctx) {
        return ctx.computeOnClient(c -> AtelierClient.session().scope);
    }

    public static void startFreshConversation(ClientGameTestContext ctx) {
        ctx.runOnClient(c -> {
            var active = AtelierClient.session();
            active.disconnect();
            active.clearConversation();
        });
    }

    public static JsonObject restrictRunningAction(ClientGameTestContext ctx, String action, BlockBox area) {
        ctx.runOnClient(c -> {
            var active = AtelierClient.session();
            if (!active.results().building() || !active.anchors().hasLocks()) {
                throw new AssertionError("No known running action to stop");
            }
        });
        var terminal = new CompletableFuture<JsonObject>();
        try (var display = watchStop(ctx, action, terminal)) {
            privateArea(ctx, area);
            ctx.waitFor(c -> terminal.isDone(), 160);
            return terminal.join();
        }
    }

    public static JsonObject restrictApproval(ClientGameTestContext ctx, TestServerContext server, String action,
            BlockBox area, Runnable present, CompletableFuture<Void> consumed, Runnable inspect) {
        var mask = privacyMask(area);
        var deferred = new CompletableFuture<Runnable>();
        var sequence = new AtomicLong();
        var attempts = new AtomicInteger();
        var terminal = new CompletableFuture<JsonObject>();
        var answer = new CompletableFuture<JsonObject>();
        try (var request = deferMask(server, mask, deferred, sequence, attempts);
                var display = watchStop(ctx, action, terminal);
                var reply = watchClient(ctx, AtelierPackets.REPLY_TYPE, packet -> {
                    if (sequence.get() == packet.id() && !AtelierPackets.WORKING.equals(packet.json())) {
                        answer.complete(JsonParser.parseString(packet.json()).getAsJsonObject());
                    }
                })) {
            // Replacing a Fabric receiver sends unregister/register notifications to the other side.
            ctx.waitFor(c -> ClientPlayNetworking.canSend(AtelierPackets.REQUEST_TYPE), 100);
            var applied = ctx.computeOnClient(c -> AtelierClient.session().link().call("selection_access", mask));
            ctx.waitFor(c -> deferred.isDone() || applied.isDone(), 100);
            if (!deferred.isDone()) {
                throw new AssertionError("Permission change bypassed the held approval: " + applied.join());
            }
            present.run();
            ctx.waitFor(c -> terminal.isDone() && answer.isDone() && applied.isDone(), 200);
            requireApplied(applied.join());
            var response = answer.join();
            if (!Values.flag(response, "cancelled", false) || response.has("awaitingPlayer")
                    || response.has("started")) {
                throw new AssertionError("The pending automatic approval was not cancelled: " + response);
            }
            ctx.waitFor(c -> {
                if (!consumed.isDone()) {
                    return false;
                }
                consumed.join();
                var active = AtelierClient.session();
                if (active.busy() || !active.link().idle()) {
                    return false;
                }
                // Read the design in the same idle turn, before a normal model reminder can make it busy again.
                inspect.run();
                return true;
            }, 160);
            if (attempts.get() != 1) {
                throw new AssertionError("Cancelled automatic approval retried: " + attempts.get());
            }
            return terminal.join();
        }
    }

    @SuppressWarnings("unchecked")
    private static Tap deferMask(TestServerContext server, JsonObject mask, CompletableFuture<Runnable> deferred,
            AtomicLong sequence, AtomicInteger attempts) {
        return server.computeOnServer(game -> {
            var connection = game.getPlayerList().getPlayers().getFirst().connection;
            var original = (ServerPlayNetworking.PlayPayloadHandler<AtelierPackets.Request>) ServerPlayNetworking
                    .unregisterReceiver(connection, AtelierPackets.REQUEST_TYPE.id());
            if (original == null) {
                throw new AssertionError("The Atelier request channel has no receiver");
            }
            ServerPlayNetworking.registerReceiver(connection, AtelierPackets.REQUEST_TYPE, (packet, context) -> {
                if (packet.tool().equals("selection_access")) {
                    var args = JsonParser.parseString(packet.arguments()).getAsJsonObject();
                    if (mask.get("private").equals(args.get("private"))) {
                        deferred.complete(() -> original.receive(packet, context));
                        return;
                    }
                }
                boolean first = packet.tool().equals("design_approve") && attempts.incrementAndGet() == 1;
                Runnable revoke = first ? deferred.getNow(null) : null;
                if (first) {
                    var args = JsonParser.parseString(packet.arguments()).getAsJsonObject();
                    if (revoke == null || !args.has("automaticApproval")) {
                        throw new AssertionError("Expected a held mask and an automatic approval");
                    }
                    sequence.set(packet.id());
                }
                original.receive(packet, context);
                if (revoke != null) {
                    // The multi-range approval enqueues validation. Deliver the held wire request before a slice runs.
                    revoke.run();
                }
            });
            return (Tap) () -> server.runOnServer(s -> {
                ServerPlayNetworking.unregisterReceiver(connection, AtelierPackets.REQUEST_TYPE.id());
                ServerPlayNetworking.registerReceiver(connection, AtelierPackets.REQUEST_TYPE, original);
            });
        });
    }

    private static Tap watchStop(ClientGameTestContext ctx, String action, CompletableFuture<JsonObject> terminal) {
        return watchClient(ctx, AtelierPackets.DISPLAY_TYPE, packet -> {
            var event = JsonParser.parseString(packet.json()).getAsJsonObject();
            if (action.equals(Values.text(event, "action", "")) && "stopped".equals(Values.text(event, "phase", ""))) {
                if (event.has("verify")) {
                    if (!event.keySet().equals(Set.of("action", "agent", "personal", "phase", "redacted",
                            "verify", "interrupted")) || !Values.flag(event, "personal", false)
                            || !Values.flag(event, "redacted", false) || !Values.flag(event, "interrupted", false)) {
                        terminal.completeExceptionally(
                                new AssertionError("Invalid verification interruption: " + event));
                    }
                    return;
                }
                terminal.complete(event);
            }
        });
    }

    @SuppressWarnings("unchecked")
    private static <T extends CustomPacketPayload> Tap watchClient(ClientGameTestContext ctx,
            CustomPacketPayload.Type<T> type, Consumer<T> observer) {
        return ctx.computeOnClient(c -> {
            var original = (ClientPlayNetworking.PlayPayloadHandler<T>) ClientPlayNetworking
                    .unregisterReceiver(type.id());
            if (original == null) {
                throw new AssertionError("Missing receiver: " + type.id());
            }
            ClientPlayNetworking.registerReceiver(type, (packet, context) -> {
                original.receive(packet, context);
                observer.accept(packet);
            });
            return (Tap) () -> ctx.runOnClient(client -> {
                ClientPlayNetworking.unregisterReceiver(type.id());
                ClientPlayNetworking.registerReceiver(type, original);
            });
        });
    }

    private interface Tap extends AutoCloseable {
        @Override
        void close();
    }

    public static void privateArea(ClientGameTestContext ctx, BlockBox area) {
        var args = privacyMask(area);
        var applied = ctx.computeOnClient(c -> AtelierClient.session().link().call("selection_access", args));
        ctx.waitFor(c -> applied.isDone(), 100);
        requireApplied(applied.join());
    }

    private static JsonObject privacyMask(BlockBox area) {
        var hidden = new JsonArray();
        if (area != null) {
            hidden.add(Values.box(area));
        }
        var args = new JsonObject();
        args.add("private", hidden);
        args.add("read_only", new JsonArray());
        return args;
    }

    private static void requireApplied(JsonObject reply) {
        if (!Values.flag(reply, "applied", false)) {
            throw new AssertionError("The server did not apply the fixture mask: " + reply);
        }
    }

    public static void stash(ClientGameTestContext ctx, int region) {
        var receipt = ctx.computeOnClient(c -> {
            var team = AtelierClient.session().team();
            var args = new JsonObject();
            args.addProperty("op", "stash");
            args.addProperty("region", region);
            var response = team.call(null, args);
            if (response.isDone() || team.question() == null) {
                throw new AssertionError("No player decision requested for selection " + region);
            }

            team.question().answer(0);
            return response;
        });
        ctx.waitFor(c -> receipt.isDone(), 160);
        if (!receipt.join().has("saved") || !receipt.join().get("saved").getAsBoolean()) {
            throw new AssertionError("Stash was not saved: " + receipt.join());
        }
    }

    public HistoryProbe(ClientGameTestContext ctx) {
        this.ctx = ctx;
        point.addProperty("marker", UUID.randomUUID().toString());
        point.addProperty("conversation", session.scope);
        var saved = ctx.computeOnClient(c -> session.link().call("rewind_mark", point));
        ctx.waitFor(c -> saved.isDone(), 180);
        var report = saved.join();
        if (report.has("error") || !report.get("available").getAsBoolean()) {
            throw new AssertionError("Cannot create marker " + report);
        }
    }

    public void checkWorkAvailable(boolean available) {
        awaitVerified(ctx);
        var check = ctx.computeOnClient(c -> session.link().call("rewind_check", point));
        ctx.waitFor(c -> check.isDone(), 180);
        var report = check.join();
        if (report.has("error") || report.get("available").getAsBoolean() != available
                || report.get("draftAvailable").getAsBoolean()) {
            throw new AssertionError("Unexpected world-only rewind availability " + report);
        }
    }

    /** Match the player's rewind gate. A final write receipt can precede the world verification. */
    public static void awaitVerified(ClientGameTestContext ctx) {
        ctx.waitFor(c -> {
            var results = AtelierClient.session().results();
            return !results.building() && !results.verifying();
        }, 1200);
    }

    public static void awaitResiduals(ClientGameTestContext ctx, Set<BlockPos> expected) {
        var results = AtelierClient.session().results();
        ctx.waitFor(c -> results.residuals().equals(expected), 160);
    }

    private JsonObject apply() {
        awaitVerified(ctx);
        point.addProperty("request", UUID.randomUUID().toString());
        var prepared = ctx.computeOnClient(c -> session.link().call("rewind_apply", point));
        ctx.waitFor(c -> prepared.isDone(), 3600);
        return prepared.join();
    }

    void verifyEmptyRewind() {
        var report = apply();
        if (!report.isEmpty()) {
            throw new AssertionError("Expected no world changes after marker, got " + report);
        }
    }

    public void rejected(int conflicts) {
        var report = apply();
        if (report.has("action") || !report.has("conflict") || report.get("conflict").getAsInt() != conflicts) {
            throw new AssertionError("Unexpected rejected rewind " + report);
        }
    }

    public void rewind(int expected) {
        JsonObject report = apply();
        if (!report.has("planned") || report.get("planned").getAsInt() != expected
                || report.has("restoredDraft") && report.get("restoredDraft").getAsBoolean()) {
            throw new AssertionError("Unexpected world rewind receipt " + report);
        }

        for (int n = 0; n < 12 && !report.get("phase").getAsString().equals("complete"); n++) {
            var id = report.get("action").getAsString();
            var finished = ctx.computeOnClient(c -> session.link().waitForAction(id));
            ctx.waitFor(c -> finished.isDone(), 1800);
            report = finished.join();
            if (report.has("error") || report.get("skipped").getAsInt() != 0) {
                throw new AssertionError("Rewind interrupted " + report);
            }
        }

        if (!"complete".equals(report.get("phase").getAsString()) || report.get("changed").getAsInt() != expected) {
            throw new AssertionError("Incomplete rewind " + report);
        }
    }
}
