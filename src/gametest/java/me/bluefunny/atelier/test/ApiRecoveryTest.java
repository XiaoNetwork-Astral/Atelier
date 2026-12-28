package me.bluefunny.atelier.test;

import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.SSLHandshakeException;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;

import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.protocol.ModelConnection;
import me.bluefunny.atelier.protocol.Values;

final class ApiRecoveryTest {
    private static final Logger LOGGER = LoggerFactory.getLogger(ApiRecoveryTest.class);
    private static final int PLANNED = 8;
    private static final int FIRST_BATCH = 2;
    private static final String RESUME = "Check the existing action and retry the original request number.";
    private static final String RECOVERED = "I found the stopped action and recovered its receipt.";

    private ApiRecoveryTest() {
    }

    static void run(ClientGameTestContext context, TestSingleplayerContext world) {
        var start = world.getServer().computeOnServer(server -> {
            var level = server.overworld();
            var chunk = server.getPlayerList().getPlayers().getFirst().chunkPosition();
            var from = new BlockPos(chunk.getMinBlockX() + 2, level.getMaxY() - 4, chunk.getMinBlockZ() + 2);
            for (int i = 0; i < PLANNED; i++) {
                require(level.getBlockState(from.east(i)).isAir(), "API fixture cell occupied: " + from.east(i));
            }

            return from;
        });
        String id = UUID.randomUUID().toString();
        // Allow the native receipt to reach the client before scheduling the second batch.
        String build = """
                {"label":"Standard API recovery","options":{"pace":%d,"interval":200,"request":"%s"},
                 "parts":[{"block":"minecraft:quartz_block","from":%s,"to":%s}]}
                """.formatted(FIRST_BATCH, id, Values.point(start), Values.point(start.east(PLANNED - 1)));

        var session = AtelierClient.session();
        int priorConversationCount = query(context, "action", "{\"op\":\"list\"}").get("total").getAsInt();
        context.waitFor(c -> !session.anchors().hasLocks(), 240);
        int area = context.computeOnClient(c -> {
            session.anchors().clear();
            session.anchors().add(start);
            session.anchors().extend(start.east(PLANNED - 1));
            return session.anchors().lastId();
        });
        boolean automatic = context.computeOnClient(c -> session.design().automatic());
        var model = new RecoveryModel(build, id, area);
        String status = actionArgs("status", id);
        String details = actionArgs("details", id);

        try {
            context.runOnClient(client -> session.connectApi(model));
            int previousCount = query(context, "action", "{\"op\":\"list\"}").get("total").getAsInt();
            require(previousCount == 0, "The new recovery conversation inherited earlier actions");
            long displayStart = context.computeOnClient(client -> {
                session.design().automatic(true);
                session.send("Build the eight-cell quartz strip in the recovery fixture.");
                require(session.status().endsWith(I18n.get("atelier.thinking")), "Unexpected initial API timer");
                // Age only the display timestamp, keeping the model and server on their normal schedules.
                long timestamp = System.nanoTime() - TimeUnit.SECONDS.toNanos(38);
                try {
                    var startTime = session.getClass().getDeclaredField("apiTurnStartedNanos");
                    startTime.setAccessible(true);
                    startTime.setLong(session, timestamp);
                } catch (ReflectiveOperationException failure) {
                    throw new AssertionError("Could not simulate a long API turn", failure);
                }

                require(session.status().endsWith(I18n.get("atelier.api.elapsed", 38)), "API elapsed time missing");
                return timestamp;
            });
            var end = start.east(PLANNED - 1);
            context.waitFor(
                    client -> model.accepted != null && (client.level.getBlockState(start).is(Blocks.QUARTZ_BLOCK)
                            || client.level.getBlockState(end).is(Blocks.QUARTZ_BLOCK)),
                    120);
            boolean forward = context
                    .computeOnClient(client -> client.level.getBlockState(start).is(Blocks.QUARTZ_BLOCK));
            var running = query(context, "action", status);
            for (int attempt = 0; attempt < 8 && running.get("processed").getAsInt() == 0; attempt++) {
                running = query(context, "action", status);
            }

            requireReceipt(running, id, "running");
            context.runOnClient(client -> {
                long before = TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - displayStart);
                String label = session.status();
                long after = TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - displayStart);
                require(label.contains(I18n.get("atelier.thinking"))
                        && (label.endsWith(I18n.get("atelier.api.elapsed", before))
                                || label.endsWith(I18n.get("atelier.api.elapsed", after))),
                        "The next model request reset the turn timer: " + label);
                model.outage.completeExceptionally(new IOException("Fixture outage"));
            });

            context.waitFor(client -> !session.busy() && session.link().idle()
                    && session.status().contains(I18n.get("atelier.failed", "SSLHandshakeException")), 80);
            var stopped = query(context, "action", status);
            requireReceipt(stopped, id, "stopped");
            var recorded = query(context, "action", details);
            require(recorded.entrySet().containsAll(stopped.entrySet())
                    && recorded.get("agent").getAsString().startsWith("API-"),
                    "Action details differ from the stopped summary or the API attribution: " + recorded);

            context.runOnClient(client -> {
                require(!session.status().contains(I18n.get("atelier.thinking")), "Failed API turn still looks active");
                session.send(RESUME);
                require(session.status().endsWith(I18n.get("atelier.thinking")),
                        "New API turn inherited the old timer");
            });
            context.waitFor(client -> !session.busy() && session.lines().getLast().text().equals(RECOVERED), 100);
            context.runOnClient(client -> {
                require(!session.status().contains(I18n.get("atelier.thinking")),
                        "Completed API turn still looks active");
                require(recorded.equals(model.recovered) && stopped.equals(model.retry),
                        "Resumed API returned different details or receipt: " + model.recovered + " / " + model.retry);
            });

            require(recorded.equals(query(context, "action", details)), "Retry rewrote the stopped action");
            int afterRetry = query(context, "action", "{\"op\":\"list\"}").get("total").getAsInt();
            require(afterRetry == previousCount + 1, "Expected exactly one API action, got " + afterRetry);
            LOGGER.info("Recovery action counts: previous conversation {}, API before {}, after retry {}",
                    priorConversationCount, previousCount, afterRetry);

            context.runOnClient(c -> require(!session.design().hasDraft(),
                    "A receipt replay opened an empty draft after the model finished"));
            context.waitFor(c -> !session.anchors().hasLocks(), 100);
            verifyWorldAndClear(world, start, forward, stopped, recorded);
        } finally {
            context.runOnClient(client -> {
                session.disconnect();
                session.design().automatic(automatic);
                session.anchors().clear();
            });
        }

        LOGGER.info("Atelier standard API outage stopped action {} after {}/{} real game writes."
                + " The next player message read the saved details and replayed the same number after simulated"
                + " inference failure. The server world and exactly one action matched.", id, FIRST_BATCH, PLANNED);
    }

    private static void verifyWorldAndClear(TestSingleplayerContext world, BlockPos start, boolean forward,
            JsonObject status, JsonObject details) {
        var first = forward ? start : start.east(PLANNED - 1);
        var last = Values.point(first.east(forward ? FIRST_BATCH - 1 : 1 - FIRST_BATCH));
        var expected = JsonParser.parseString("""
                [{"at":%s,"from":"minecraft:air","to":"minecraft:quartz_block"},
                 {"at":%s,"from":"minecraft:air","to":"minecraft:quartz_block"}]
                """.formatted(Values.point(first), last));
        require(expected.equals(details.get("changes")) && !details.has("nextOffset")
                && last.equals(status.get("lastChanged")), "Unexpected confirmed API changes: " + details);
        world.getServer().runOnServer(server -> {
            var level = server.overworld();
            for (int i = 0; i < PLANNED; i++) {
                var pos = first.east(forward ? i : -i);
                var state = level.getBlockState(pos);
                require(i < FIRST_BATCH ? state.is(Blocks.QUARTZ_BLOCK) : state.isAir(),
                        "API history does not match the world at " + pos + ": " + state);
            }

            for (int i = 0; i < FIRST_BATCH; i++) {
                level.setBlock(first.east(forward ? i : -i), Blocks.AIR.defaultBlockState(), 2);
            }
        });
    }

    private static JsonObject query(ClientGameTestContext context, String tool, String args) {
        var result = context.computeOnClient(client -> AtelierClient.session().link()
                .call("atelier_" + tool, JsonParser.parseString(args).getAsJsonObject()));
        context.waitFor(client -> result.isDone(), 60);
        return result.join();
    }

    private static String actionArgs(String operation, String id) {
        return "{\"op\":\"%s\",\"action\":\"%s\"}".formatted(operation, id);
    }

    private static void requireReceipt(JsonObject receipt, String id, String phase) {
        require(id.equals(Values.text(receipt, "action", "")) && phase.equals(Values.text(receipt, "phase", ""))
                && receipt.get("planned").getAsInt() == PLANNED
                && receipt.get("processed").getAsInt() == FIRST_BATCH
                && receipt.get("changed").getAsInt() == FIRST_BATCH
                && receipt.get("unconfirmed").getAsInt() == 0 && receipt.get("skipped").getAsInt() == 0,
                "Expected " + phase + " API receipt with one confirmed batch: " + receipt);
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private static final class RecoveryModel implements ModelConnection {
        private final String build;
        private final String id;
        private final CompletableFuture<JsonObject> outage = new CompletableFuture<>();
        private int step;
        private JsonObject accepted;
        private JsonObject recovered;
        private JsonObject retry;

        private final int area;

        RecoveryModel(String build, String id, int area) {
            this.area = area;
            this.build = build;
            this.id = id;
        }

        @Override
        public String provider() {
            return "Recovery fixture";
        }

        @Override
        public CompletableFuture<JsonObject> complete(JsonArray history) {
            var last = history.get(history.size() - 1).getAsJsonObject();
            return switch (step++) {
                case 0 -> tool("reserve", "atelier_action", "{\"op\":\"claim\",\"regions\":[" + area + "]}");
                case 1 -> {
                    result(last, "reserve");
                    yield tool("build", "atelier_build", build);
                }

                case 2 -> {
                    var receipt = result(last, "build");
                    if (!id.equals(receipt.get("action").getAsString())
                            || receipt.get("planned").getAsInt() != PLANNED) {
                        throw new IllegalStateException("Wrong API build acceptance: " + receipt);
                    }

                    accepted = last;
                    yield tool("start", "atelier_action", "{\"op\":\"present\"}");
                }
                case 3 -> {
                    var submitted = result(last, "start");
                    require(submitted.has("started"), "Automatic design was not started: " + submitted);
                    yield outage;
                }

                case 4 -> {
                    // A dropped inference retries the same input. A TLS failure must stop it and the active build.
                    require(history.contains(accepted) && result(last, "start").has("started"),
                            "Inference retry lost the submitted action");
                    yield CompletableFuture.failedFuture(new SSLHandshakeException("Fixture TLS failure"));
                }
                case 5 -> {
                    if (!"user".equals(last.get("role").getAsString())
                            || !RESUME.equals(content(last).get("text").getAsString())
                            || !history.contains(accepted)) {
                        throw new IllegalStateException("Resume input or original API receipt is missing");
                    }

                    yield tool("read", "atelier_action", actionArgs("details", id));
                }
                case 6 -> {
                    recovered = result(last, "read");
                    yield tool("reclaim", "atelier_action", "{\"op\":\"claim\",\"regions\":[" + area + "]}");
                }

                case 7 -> {
                    result(last, "reclaim");
                    yield tool("retry", "atelier_build", build);
                }
                case 8 -> {
                    retry = result(last, "retry");
                    yield reply("{\"role\":\"assistant\",\"content\":" + new JsonPrimitive(RECOVERED) + "}");
                }

                default -> throw new IllegalStateException("Unexpected model request");
            };
        }

        @Override
        public void close() {
            outage.cancel(true);
        }

        private static CompletableFuture<JsonObject> tool(String id, String name, String args) {
            return reply("""
                    {"role":"assistant","tool_calls":[{"id":"%s","type":"function",
                     "function":{"name":"%s","arguments":%s}}]}
                    """.formatted(id, name, new JsonPrimitive(args)));
        }

        private static CompletableFuture<JsonObject> reply(String json) {
            return CompletableFuture.completedFuture(JsonParser.parseString(json).getAsJsonObject());
        }

        private static JsonObject result(JsonObject message, String call) {
            if (!"tool".equals(message.get("role").getAsString())
                    || !call.equals(message.get("tool_call_id").getAsString())) {
                throw new IllegalStateException("Expected tool result for " + call);
            }

            return content(message);
        }

        private static JsonObject content(JsonObject message) {
            return JsonParser.parseString(message.get("content").getAsString()).getAsJsonObject();
        }
    }
}
