package me.bluefunny.atelier.test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.sun.net.httpserver.HttpServer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestServerContext;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;

import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.HistoryProbe;
import me.bluefunny.atelier.protocol.ChatApi;
import me.bluefunny.atelier.protocol.Values;

/** An explicit, synthetic handoff from a stdio client to a fresh text-only provider. */
final class LiveResumeTest {
    private static final Logger LOGGER = LoggerFactory.getLogger(LiveResumeTest.class);
    private static final String API_PREFIX = "/handoff/v1";
    private static final String ROUTE_QUERY = "fixture=handoff";
    private static final String OFFLINE_DRAFT = "Unsubmitted in the previous local MCP chat";
    private static final BlockPos MANUAL = new BlockPos(16, 80, 5);
    private static final BlockBox DECK = BlockBox.of(new BlockPos(13, 80, 0), new BlockPos(17, 80, 16));
    private static final BlockBox SOUTH = BlockBox.of(new BlockPos(13, 80, 9), DECK.max());

    private LiveResumeTest() {
    }

    static void prepare(ClientGameTestContext context, TestServerContext world) {
        var session = AtelierClient.session();
        var path = context.computeOnClient(client -> {
            try {
                session.connectMcp();
                return session.descriptor().toAbsolutePath();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });

        try (var mcp = new StdioClient(context, path)) {
            int root = DesignTest.claimArea(context, mcp, DECK.min(), DECK.max());
            require(mcp.call("project", "{\"op\":\"projects\"}").getAsJsonArray("projects").size() == 1,
                    "The bridge needs one visible project root");
            mcp.call("project", """
                    {"op":"put","kind":"goal","name":"河岸步道","state":"active",
                     "note":"云杉木板桥面，总宽五格。中线从北岸 [15,80,0] 到南岸 [15,80,16]，含两端。只铺桥面。"}
                    """);
            mcp.changeProtection("""
                    {"op":"put","kind":"protect","name":"河道金块","area":{"from":[15,80,9]}}
                    """);
            var deck = mcp.call("build", """
                    {"label":"北半桥","parts":[{"from":[15,80,0],"to":[15,80,8],"width":5,"block":"spruce_planks"}]}
                    """);
            require("preview".equals(Values.required(deck, "phase")) && deck.get("planned").getAsInt() == 45,
                    "The north span was not submitted as a 45-cell preview");
            DesignTest.approve(context, mcp);
            var result = mcp.call("action", """
                    {"op":"wait","action":"%s"}
                    """.formatted(Values.required(deck, "action")));
            require("complete".equals(Values.required(result, "phase")) && result.get("changed").getAsInt() == 45,
                    "Synthetic handoff did not prepare the north span");
            HistoryProbe.awaitVerified(context);
            mcp.call("project", """
                    {"op":"put","kind":"joint","name":"桥中线","state":"ready","area":{"from":[13,80,8],"to":[17,80,8]},
                     "note":"北半桥到 [15,80,8] 已完工，衔接时沿用中心线和标高。"}
                    """);
            mcp.call("project", """
                    {"op":"put","kind":"task","name":"南半桥","state":"pending","area":%s,
                     "note":"南半桥尚未铺设。从第 9 行接到南岸，只补空缺，保留金块和绿宝石块。"}
                    """.formatted(Values.box(SOUTH)));
            SiteAuditTest.manualEdit(context, MANUAL, Blocks.EMERALD_BLOCK);
            world.runOnServer(server -> require(
                    server.overworld().getBlockState(MANUAL).is(Blocks.EMERALD_BLOCK),
                    "The player's bridge edit was not confirmed on the server"));
            DesignTest.release(context, mcp);
            HistoryProbe.stash(context, root);
            context.runOnClient(client -> session.draft(OFFLINE_DRAFT));
        } finally {
            context.runOnClient(client -> session.disconnect());
        }
    }

    static void run(ClientGameTestContext context, TestServerContext world) {
        var session = AtelierClient.session();
        HistoryProbe.awaitSite(context, true);
        context.runOnClient(client -> {
            var anchors = session.anchors();
            var protectedCell = BlockBox.of(RiverFixture.PROTECTED);
            var protectedArea = anchors.entries().stream().filter(a -> a.bounds().equals(protectedCell))
                    .findFirst().orElseThrow();
            require(anchors.all().size() == 2 && anchors.all().contains(DECK) && protectedArea.ai()
                    && anchors.persistent(protectedArea) && !anchors.adopted(protectedArea)
                    && anchors.readOnly(protectedArea), "The saved bridge protection changed: " + anchors.entries());
        });
        context.waitFor(client -> session.conversations().all().stream()
                .anyMatch(chat -> !chat.connected() && chat.draft().equals(OFFLINE_DRAFT)), 100);
        context.runOnClient(client -> require(session.lines().isEmpty() && !session.connected()
                && !session.anchors().hasLocks() && !session.design().hasDraft(),
                "The handoff restored a live connection, claim or draft"));
        var history = CreativeTest.readTool(context, "project", "{\"op\":\"history\"}");
        var saved = history.getAsJsonArray("history");
        require(history.get("actionCount").getAsInt() == 1 && saved.size() == 1
                && saved.get(0).getAsJsonObject().get("changed").getAsInt() == 45,
                "The restored bridge root did not expose the completed north span");

        int region = context.computeOnClient(client -> session.anchors().entries().stream()
                .filter(a -> a.bounds().equals(DECK)).findFirst().orElseThrow().id());
        var requests = new AtomicInteger();
        var replayFailure = new AtomicReference<Throwable>();
        var approved = new CompletableFuture<Void>();
        HttpServer replayServer = replay(region, requests, replayFailure, approved);
        var endpoint = URI.create("http://127.0.0.1:" + replayServer.getAddress().getPort() + API_PREFIX
                + '?' + ROUTE_QUERY);
        try (var provider = new ChatApi(endpoint, "handoff-fixture", "", false)) {
            context.runOnClient(client -> session.connectApi(provider));
            context.waitTick();
            context.runOnClient(client -> {
                require(provider.calls() == 0 && requests.get() == 0, "Connecting replayed old instructions");
                require(!session.design().automatic()
                        && session.send("接着当前工程把桥面铺完，保留我改的地方和金块。只补缺口，最后检查一遍。"),
                        "The fresh session did not accept a bridge request in manual mode");
            });

            long start = System.nanoTime();
            do {
                if (replayFailure.get() != null) {
                    throw new AssertionError("Handoff replay failed at request " + requests.get(), replayFailure.get());
                }
                require(provider.calls() <= 14 && System.nanoTime() - start < TimeUnit.MINUTES.toNanos(3),
                        "Handoff exceeded the test budget after " + requests.get() + " requests");
                if (CreativeTest.approveFixtureReview(context, provider, cell -> {
                    var pos = Values.point(cell, "at");
                    return SOUTH.contains(pos) && !pos.equals(RiverFixture.PROTECTED)
                            && "minecraft:air".equals(Values.required(cell, "from"))
                            && "minecraft:spruce_planks".equals(Values.required(cell, "to"));
                })) {
                    context.waitFor(client -> !session.design().hasDraft(), 100);
                    approved.complete(null);
                }
                context.waitTick();
            } while (context.computeOnClient(client -> session.stoppable() || session.design().ready()
                    || !session.link().idle()));

            context.runOnClient(client -> require(!session.design().hasDraft()
                    && session.status().equals(provider.provider()) && provider.calls() > 0
                    && session.lines().reversed().stream().filter(line -> !line.event()).findFirst()
                            .filter(line -> !line.player() && !line.text().isBlank()).isPresent(),
                    "The fresh model did not settle its submitted work"));
            var result = CreativeTest.readTool(context, "action", "{\"op\":\"list\",\"limit\":128}");
            var actions = result.getAsJsonArray("actions");
            require(result.get("total").getAsInt() == actions.size(), "The continuation receipt list is incomplete");
            int changed = 0;
            for (var item : actions) {
                var action = item.getAsJsonObject();
                int cells = action.get("changed").getAsInt();
                require(cells == 0 || "complete".equals(Values.required(action, "phase")),
                        "Unfinished action changed the south span");
                changed += cells;
            }
            require(requests.get() == 7, "The handoff replayed or skipped a model request");
            require(provider.contextWindow() == 131_072, "The versioned gateway's model capacity was not applied");
            LOGGER.info("Atelier offline handoff used {} requests and changed {} blocks", provider.calls(), changed);
            require(changed == 39, "Fresh model did not fill exactly the remaining 39 cells");
            world.runOnServer(server -> {
                for (var pos : BlockBox.of(new BlockPos(12, 80, 0), new BlockPos(18, 80, 16))) {
                    var expected = pos.equals(MANUAL)
                            ? Blocks.EMERALD_BLOCK
                            : pos.equals(RiverFixture.PROTECTED)
                                    ? Blocks.GOLD_BLOCK
                                    : pos.getX() == 12 || pos.getX() == 18 ? Blocks.AIR : Blocks.SPRUCE_PLANKS;
                    require(server.overworld().getBlockState(pos).is(expected), "Unexpected result at " + pos);
                }
            });

            dimensionRoundTrip(context, world, provider, requests);
            LOGGER.info("Fresh text-only provider connected both banks and kept both markers");
        } finally {
            context.runOnClient(client -> {
                session.draft("");
                session.disconnect();
            });
            approved.cancel(false);
            replayServer.stop(0);
        }
    }

    private static void dimensionRoundTrip(ClientGameTestContext context, TestServerContext world, ChatApi provider,
            AtomicInteger requests) {
        var session = AtelierClient.session();
        var connection = context.computeOnClient(client -> client.getConnection());
        var originalScope = HistoryProbe.scope(context);
        long calls = provider.calls();
        int turns = requests.get();
        var history = context.computeOnClient(client -> {
            session.draft("Unsubmitted in the original dimension");
            return List.copyOf(session.lines());
        });
        Vec3 home = world.computeOnServer(server -> server.getPlayerList().getPlayers().getFirst().position());
        try {
            teleport(world, Level.NETHER, new Vec3(0.5, 130, 0.5));
            context.waitFor(client -> client.getConnection() == connection && client.level != null
                    && Level.NETHER.equals(client.level.dimension()) && session.link().idle(), 200);
            context.runOnClient(client -> require(session.ready() && session.chatApi() == provider
                    && session.lines().containsAll(history)
                    && session.draft().equals("Unsubmitted in the original dimension")
                    && !session.design().hasDraft() && !session.anchors().hasLocks(),
                    "Ordinary dimension travel lost the text session or inherited its prior work authorization"));
            require(originalScope.equals(HistoryProbe.scope(context)), "A dimension change replaced the text chat");
        } finally {
            teleport(world, Level.OVERWORLD, home);
            context.waitFor(client -> client.getConnection() == connection && client.level != null
                    && Level.OVERWORLD.equals(client.level.dimension()) && session.link().idle(), 200);
        }
        context.runOnClient(client -> require(session.lines().containsAll(history)
                && session.draft().equals("Unsubmitted in the original dimension")
                && provider.calls() == calls && requests.get() == turns,
                "The round trip replayed a request or discarded the unsent text"));
    }

    private static void teleport(TestServerContext world, ResourceKey<Level> dimension, Vec3 position) {
        world.runOnServer(server -> {
            var player = server.getPlayerList().getPlayers().getFirst();
            var target = server.getLevel(dimension);
            require(target != null && (player.level() == target || player.teleportTo(target,
                    position.x, position.y, position.z, Set.of(), player.getYRot(), player.getXRot(), false)),
                    "Could not travel to the fixture dimension");
        });
    }

    private static HttpServer replay(int region, AtomicInteger requests, AtomicReference<Throwable> replayFailure,
            CompletableFuture<Void> approved) {
        try {
            var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext(API_PREFIX + "/models", exchange -> {
                try (exchange) {
                    require("GET".equals(exchange.getRequestMethod())
                            && ROUTE_QUERY.equals(exchange.getRequestURI().getRawQuery()),
                            "Metadata lookup did not preserve the gateway query");
                    byte[] response = """
                            {"data":[{"id":"handoff-fixture","vision":false,"context_window":131072}]}
                            """.getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, response.length);
                    exchange.getResponseBody().write(response);
                } catch (IOException | RuntimeException | AssertionError failure) {
                    replayFailure.compareAndSet(null, failure);
                    throw failure;
                }
            });
            server.createContext(API_PREFIX + "/chat/completions", exchange -> {
                try (exchange) {
                    require("POST".equals(exchange.getRequestMethod())
                            && ROUTE_QUERY.equals(exchange.getRequestURI().getRawQuery()),
                            "Inference did not use the normalized, versioned gateway route");
                    var input = JsonParser.parseString(new String(exchange.getRequestBody().readAllBytes(),
                            StandardCharsets.UTF_8)).getAsJsonObject();
                    var messages = input.getAsJsonArray("messages");
                    var last = messages.get(messages.size() - 1).getAsJsonObject();
                    int step = requests.getAndIncrement();
                    if (step == 0) {
                        require("user".equals(Values.required(last, "role"))
                                && last.toString().contains("只补缺口") && !messages.toString().contains("北半桥")
                                && !messages.toString().contains(OFFLINE_DRAFT),
                                "The new provider received stale local bridge history or lost the player request");
                    } else {
                        require("tool".equals(Values.required(last, "role"))
                                && ("handoff-" + (step - 1)).equals(Values.required(last, "tool_call_id")),
                                "The continuation replayed an earlier request instead of reading its tool result");
                    }

                    String message = switch (step) {
                        case 0 -> tool(step, "context", "{\"help\":\"project\"}");
                        case 1 -> {
                            var help = JsonParser.parseString(Values.required(last, "content")).getAsJsonObject();
                            require("atelier_project".equals(Values.required(help, "tool"))
                                    && !Values.required(help, "usage").isBlank(),
                                    "The fresh model could not discover project history");
                            yield tool(step, "project", "{\"op\":\"history\"}");
                        }
                        case 2 -> {
                            var previous = JsonParser.parseString(Values.required(last, "content")).getAsJsonObject();
                            require(previous.get("actionCount").getAsInt() == 1
                                    && previous.getAsJsonArray("history").get(0).getAsJsonObject()
                                            .get("changed").getAsInt() == 45,
                                    "The fresh model did not read the completed north-span receipt");
                            yield tool(step, "action", "{\"op\":\"claim\",\"regions\":[" + region + "]}");
                        }
                        case 3 -> tool(step, "build", """
                                {"label":"南半桥","parts":[
                                  {"block":"spruce_planks","from":[13,80,10],"to":[17,80,16]},
                                  {"block":"spruce_planks","from":[13,80,9],"to":[14,80,9]},
                                  {"block":"spruce_planks","from":[16,80,9],"to":[17,80,9]}]}
                                """);
                        case 4 -> tool(step, "action", "{\"op\":\"present\"}");
                        case 5 -> {
                            var review = JsonParser.parseString(Values.required(last, "content")).getAsJsonObject();
                            require(Values.flag(review, "awaitingPlayer", false), "Expected a manual review");
                            // A wait on a preview returns immediately, before the approved action exists.
                            approved.orTimeout(10, TimeUnit.SECONDS).join();
                            var build = messages.asList().stream().map(item -> item.getAsJsonObject())
                                    .filter(item -> item.has("tool_call_id")
                                            && "handoff-3".equals(Values.required(item, "tool_call_id")))
                                    .findFirst().orElseThrow();
                            var receipt = JsonParser.parseString(Values.required(build, "content")).getAsJsonObject();
                            require(receipt.get("planned").getAsInt() == 39, "Replay proposed the wrong south span");
                            yield tool(step, "action", """
                                    {"op":"wait","action":"%s"}
                                    """.formatted(Values.required(receipt, "action")));
                        }
                        case 6 -> {
                            var result = JsonParser.parseString(Values.required(last, "content")).getAsJsonObject();
                            require("complete".equals(Values.required(result, "phase"))
                                    && result.get("changed").getAsInt() == 39,
                                    "Missing completed south-span receipt: " + result.get("phase"));
                            yield "{\"role\":\"assistant\",\"content\":\"南半桥已完成，保留原有标记。\"}";
                        }
                        default -> throw new AssertionError("A stale model request reached the handoff provider");
                    };
                    String finish = step == 6 ? "stop" : "tool_calls";
                    byte[] response = ("""
                            {"choices":[{"finish_reason":"%s","message":%s}]}
                            """.formatted(finish, message)).getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, response.length);
                    exchange.getResponseBody().write(response);
                } catch (IOException | RuntimeException | AssertionError failure) {
                    replayFailure.compareAndSet(null, failure);
                    throw failure;
                }
            });
            server.start();
            return server;
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    private static String tool(int step, String name, String args) {
        return """
                {"role":"assistant","tool_calls":[{"id":"handoff-%d","type":"function",
                  "function":{"name":"atelier_%s","arguments":%s}}]}
                """.formatted(step, name, new JsonPrimitive(args));
    }

    private static void require(boolean value, String message) {
        if (!value) {
            throw new AssertionError(message);
        }
    }
}
