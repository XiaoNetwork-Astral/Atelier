package me.bluefunny.atelier.client;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;

import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.protocol.ModelConnection;
import me.bluefunny.atelier.protocol.Values;

/** Keeps real review and permission decisions tied to their execution and verification receipts. */
public final class ReviewReceiptProbe {
    private final String request = UUID.randomUUID().toString();
    private final Model model = new Model();
    private AtelierSession session;
    private Anchors.Anchor claimed;
    private Anchors.Anchor unrelated;
    private BlockPos pos;
    private BlockPos end;
    private String version;
    private long reviewed;
    private CompletableFuture<JsonObject> decision;
    private int step;
    private int ticks;
    private CompletableFuture<JsonObject> pending;

    public boolean tick(Minecraft client) {
        require(++ticks < 240, "Review receipt probe stalled at step " + step);
        if (pending != null && !pending.isDone()) {
            return false;
        }
        switch (step) {
            case 0 -> {
                if (client.player == null || client.level == null || !AtelierClient.session().reviewAccessible()) {
                    return false;
                }
                session = AtelierClient.session();
                pos = client.player.blockPosition().offset(2, 4, 2);
                end = pos.east(4);
                for (var cell : BlockPos.betweenClosed(pos, end)) {
                    require(client.level.isEmptyBlock(cell), "Review fixture occupied at " + cell);
                }
                session.connectApi(model);
                session.design().automatic(false);
                var anchors = session.anchors();
                anchors.clear();
                require(anchors.add(pos) && anchors.extend(end), "No paced review selection");
                claimed = anchors.find(anchors.lastId());
                require(client.level.isEmptyBlock(pos.south(2)) && anchors.add(pos.south(2)),
                        "No unrelated writable selection");
                unrelated = anchors.find(anchors.lastId());
            }
            case 1 -> {
                if (!session.reviewAccessible() || !session.link().idle()) {
                    return false;
                }
                require(session.send("Stage one stone block."), "Fixture instruction rejected");
            }
            case 2 -> {
                if (!model.waiting()) {
                    return false;
                }
                claim(claimed);
            }
            case 3 -> {
                success();
                tool("build", build("stone", "Fixture"));
            }
            case 4 -> {
                require(request.equals(Values.required(success(), "action")), "Missing staged receipt");
                tool("action", "{\"op\":\"present\"}");
            }
            case 5 -> {
                success();
                require(session.design().canApprove(), "Player review did not open");
                reviewed = session.design().rewindRevision();
                tool("build", build("stone", "Fixture"));
            }
            case 6 -> {
                require(request.equals(Values.required(success(), "action")), "Replay changed the action identity");
                tool("build", build("glass", "x".repeat(AtelierPackets.argumentLimit("atelier_build") + 1))
                        .replace(request, UUID.randomUUID().toString()));
            }
            case 7 -> {
                var failure = pending.handle((reply, error) -> error).join();
                while (failure instanceof java.util.concurrent.CompletionException) {
                    failure = failure.getCause();
                }
                require(failure instanceof ServerLink.UnsentRequest,
                        "Oversized edit did not fail before sending a packet");
                require(session.design().canApprove() && session.design().rewindRevision() == reviewed
                        && placed(client) == 0, "Unchanged review was revoked or started early");
                version = session.design().rewindVersion();
                session.design().approve();
            }
            case 8 -> {
                int count = session.results().building() ? placed(client) : 0;
                if (count == 0 || !session.consentReady()) {
                    return false;
                }
                require(count < 5 && session.anchors().locked(claimed), "No paced construction to schedule");
                decision = ReadOnlyDecisionChecks.request(session, claimed);
                ReadOnlyDecisionChecks.pending(session, claimed, decision);
            }
            case 9 -> {
                require(session.results().building() && session.anchors().locked(claimed)
                        && !session.constructionPaused(), "Unanswered request stopped real construction");
                ReadOnlyDecisionChecks.pending(session, claimed, decision).answer(0);
                pending = decision;
                decision = null;
            }
            case 10 -> {
                ReadOnlyDecisionChecks.receipt(pending.join(), claimed, false, true);
                require(session.results().building() && session.anchors().locked(claimed)
                        && session.anchors().permission(claimed) == Anchors.Permission.WRITE
                        && !session.constructionPaused(),
                        "Scheduling stopped work or changed access before acceptance");
            }
            case 11 -> {
                var report = new JsonObject();
                session.results().describe(report);
                var verification = report.getAsJsonObject("lastVerification");
                if (verification == null || !version.equals(Values.required(verification, "stage"))) {
                    return false;
                }
                require(Values.flag(verification, "verified", false)
                        && !Values.flag(verification, "interrupted", false)
                        && verification.get("remaining").getAsInt() == 0 && placed(client) == 5,
                        "The paced design was not written and verified: " + verification);
                require(session.anchors().locked(claimed)
                        && session.anchors().permission(claimed) == Anchors.Permission.WRITE,
                        "The verified selection changed before release");
                model.answer();
            }
            case 12 -> {
                if (!released() || !session.consentReady()) {
                    return false;
                }
                require(session.anchors().permission(claimed) == Anchors.Permission.READ
                        && session.anchors().permission(unrelated) == Anchors.Permission.WRITE,
                        "Release did not apply read-only only to the approved site");
                require(session.send("Build the other selection, then verify it."), "Conflict instruction rejected");
            }
            case 13 -> {
                if (!model.waiting()) {
                    return false;
                }
                claim(unrelated);
            }
            case 14 -> {
                success();
                tool("build", """
                        {"parts":[{"from":%s,"block":"stone"}],"protect":["gold_block"]}
                        """.formatted(Values.point(unrelated.from())));
            }
            case 15 -> {
                success();
                tool("action", "{\"op\":\"present\"}");
            }
            case 16 -> {
                success();
                require(session.design().canApprove(), "Conflict fixture did not present a review");
                var confirmation = ReadOnlyDecisionChecks.request(session, unrelated);
                ReadOnlyDecisionChecks.pending(session, unrelated, confirmation).answer(0);
                pending = confirmation;
            }
            case 17 -> {
                ReadOnlyDecisionChecks.receipt(pending.join(), unrelated, false, true);
                require(session.anchors().locked(unrelated) && client.level.isEmptyBlock(unrelated.from()),
                        "Scheduling started an unapproved design");
                session.design().approve();
            }
            case 18 -> {
                if (session.results().building() || session.design().hasDraft()
                        || !client.level.getBlockState(unrelated.from()).is(Blocks.STONE)) {
                    return false;
                }
                var server = client.getSingleplayerServer();
                pending = server.submit(() -> {
                    var level = server.overworld();
                    require(level.getBlockState(unrelated.from()).is(Blocks.STONE)
                            && level.setBlock(unrelated.from(), Blocks.GOLD_BLOCK.defaultBlockState(), 2),
                            "Could not displace the confirmed write");
                    return new JsonObject();
                });
            }
            case 19 -> model.answer();
            case 20 -> {
                if (!model.waiting()) {
                    return false;
                }
                String prompt = JsonParser.parseString(model.message.get("content").getAsString()).getAsJsonObject()
                        .get("text").getAsString();
                require(prompt.contains("自动验收"), "Expected a real verification report: " + prompt);
                var report = JsonParser.parseString(prompt.substring(prompt.indexOf('{'))).getAsJsonObject();
                require(report.get("remaining").getAsInt() == 1 && report.get("blocked").getAsInt() == 1
                        && Values.point(report.getAsJsonArray("differences").get(0).getAsJsonObject(), "at")
                                .equals(unrelated.from()),
                        "Wrong protected difference: " + report);
                tool("action", """
                        {"op":"repair_end","ticket":"%s","reason":"Leave the protected replacement for player review"}
                        """.formatted(Values.required(report, "ticket")));
            }
            case 21 -> {
                success();
                model.answer();
            }
            case 22 -> {
                if (!released()) {
                    return false;
                }
                require(session.anchors().permission(unrelated) == Anchors.Permission.WRITE
                        && session.anchors().permission(claimed) == Anchors.Permission.READ
                        && session.results().differences(unrelated).positions().equals(List.of(unrelated.from()))
                        && client.level.getBlockState(unrelated.from()).is(Blocks.GOLD_BLOCK),
                        "Conflicted work applied the old read-only appointment or lost its difference");
                session.disconnect();
                return true;
            }
            default -> throw new AssertionError("Unexpected review scenario step " + step);
        }
        step++;
        ticks = 0;
        return false;
    }

    private int placed(Minecraft client) {
        int count = 0;
        for (var cell : BlockPos.betweenClosed(pos, end)) {
            if (client.level.getBlockState(cell).is(Blocks.STONE)) {
                count++;
            }
        }
        return count;
    }

    private boolean released() {
        return !session.busy() && !session.results().active() && !session.design().hasDraft()
                && !session.anchors().hasLocks();
    }

    private void claim(Anchors.Anchor region) {
        tool("action", "{\"op\":\"claim\",\"regions\":[" + region.id() + "]}");
    }

    private String build(String block, String label) {
        return """
                {"options":{"request":"%s","pace":1,"interval":30},"label":"%s",
                 "parts":[{"from":%s,"to":%s,"block":"%s"}]}
                """.formatted(request, label, Values.point(pos), Values.point(end), block);
    }

    private void tool(String name, String args) {
        pending = session.invoke("atelier_" + name, JsonParser.parseString(args).getAsJsonObject());
    }

    private JsonObject success() {
        var reply = pending.join();
        require(!reply.has("isError"), "Fixture tool failed: " + reply);
        return JsonParser
                .parseString(reply.getAsJsonArray("content").get(0).getAsJsonObject().get("text").getAsString())
                .getAsJsonObject();
    }

    private static void require(boolean condition, String problem) {
        if (!condition) {
            throw new AssertionError(problem);
        }
    }

    private static final class Model implements ModelConnection {
        JsonObject message;
        CompletableFuture<JsonObject> response;

        boolean waiting() {
            return response != null && !response.isDone();
        }

        void answer() {
            require(waiting(), "No active fixture turn");
            var reply = new JsonObject();
            reply.addProperty("role", "assistant");
            reply.addProperty("content", "Ready for approval.");
            response.complete(reply);
        }

        @Override
        public String provider() {
            return "Review receipt fixture";
        }

        @Override
        public ModelConnection fork() {
            return new Model();
        }

        @Override
        public CompletableFuture<JsonObject> complete(JsonArray history) {
            message = history.asList().getLast().getAsJsonObject();
            return response = new CompletableFuture<>();
        }

        @Override
        public void close() {
            if (response != null) {
                response.cancel(false);
            }
        }
    }
}
