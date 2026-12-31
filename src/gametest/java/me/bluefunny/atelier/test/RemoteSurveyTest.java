package me.bluefunny.atelier.test;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.moulberry.axiom.hooks.MinecraftServerExt;
import com.moulberry.axiom.restrictions.AxiomPermission;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestServerContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerChunkEvents;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;

import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.HistoryProbe;
import me.bluefunny.atelier.client.axiom.AxiomRunner;
import me.bluefunny.atelier.client.axiom.EditorOverlays;
import me.bluefunny.atelier.edit.BlockImage;
import me.bluefunny.atelier.edit.BuildAction;
import me.bluefunny.atelier.edit.BuildPlan;
import me.bluefunny.atelier.edit.NativeBatch;
import me.bluefunny.atelier.edit.ObservedBlock;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.survey.SceneData;
import me.bluefunny.atelier.survey.WorldSurvey;

final class RemoteSurveyTest {
    private static final Logger LOGGER = LoggerFactory.getLogger(RemoteSurveyTest.class);
    private static final BlockPos REMOTE = new BlockPos(1024, -64, 1024);
    private static final BlockPos TARGET = new BlockPos(REMOTE.getX(), 112, REMOTE.getZ());
    private static final AtomicReference<LevelChunk> SAMPLED_CHUNK = new AtomicReference<>();
    private static final AtomicReference<Retirement> RETIREMENT = new AtomicReference<>();

    static {
        ServerChunkEvents.CHUNK_UNLOAD.register((level, chunk) -> {
            var sampled = SAMPLED_CHUNK.get();
            if (sampled != null && sampled.getLevel() == level && sampled.getPos().equals(chunk.getPos())) {
                RETIREMENT.set(new Retirement(chunk, level.getGameTime()));
            }
        });
    }

    private RemoteSurveyTest() {
    }

    static void run(ClientGameTestContext context, TestSingleplayerContext world) {
        var position = context.computeOnClient(client -> {
            assertRemoteNotCached(client.level, REMOTE);
            return client.player.position();
        });
        var result = world.getServer().computeOnServer(server -> {
            var player = server.getPlayerList().getPlayers().getFirst();
            var region = BlockBox.of(REMOTE);
            var activePlayers = ((MinecraftServerExt) server).axiom$getAxiomServer().activeAxiomPlayers;
            if (!activePlayers.remove(player.getUUID())) {
                throw new AssertionError("Missing Axiom test player");
            }

            try {
                WorldSurvey.read(player, region, false);
                throw new AssertionError("Inactive Axiom player received chunk data");
            } catch (IllegalArgumentException expected) {
                // Restore the real session before the server advances.
            } finally {
                activePlayers.add(player.getUUID());
            }

            TestAccess.deny(player, AxiomPermission.CHUNK_REQUEST);
            try {
                assertUnloaded(server.overworld(), REMOTE);
                var missing = WorldSurvey.measure(player, region, "clearance", 1, false).getNow(null);
                if (missing == null || missing.get("measurable").getAsBoolean()
                        || missing.getAsJsonObject("volume").get("unknown").getAsLong() != 1) {
                    throw new AssertionError("An unloaded position must be unknown: " + missing);
                }
                try {
                    WorldSurvey.read(player, region, true).getNow(null);
                    throw new AssertionError("An unauthorized survey requested a missing chunk");
                } catch (IllegalStateException rejected) {
                    if (!rejected.getMessage().contains("CHUNK_REQUEST")) {
                        throw rejected;
                    }
                }
                assertUnloaded(server.overworld(), REMOTE);
            } finally {
                TestAccess.restore();
            }

            return WorldSurvey.read(player, region, true).thenApply(view -> {
                var actual = view.state(REMOTE);
                if (actual == null || actual != server.overworld().getBlockState(REMOTE)) {
                    throw new AssertionError("Remote chunk state differs from the server");
                }

                return actual;
            });
        });
        context.waitFor(client -> result.isDone(), 600);
        var state = result.join();
        context.runOnClient(client -> {
            assertRemoteNotCached(client.level, REMOTE);

            if (!client.player.position().equals(position)) {
                throw new AssertionError(
                        "Remote sampling moved the player from " + position + " to " + client.player.position());
            }
        });
        LOGGER.info("Atelier denied inactive session, reported missing data and remotely read {}", state);
        checkSampledRead(context, world);
        checkFlatMap(context, world);
        checkWalkAndMatch(context, world);
        checkCanvasAccess(context, world);
        checkLocalCanvasQueries(context, world);
        checkMixedRead(context, world);
        for (var reference : ReferenceState.values()) {
            checkUnloadedReference(context, world, reference);
        }
        checkExpiredBuildSurvey(context, world);
    }

    private static void checkSampledRead(ClientGameTestContext context, TestSingleplayerContext world) {
        var first = REMOTE.south(256);
        var last = first.east(64);
        var skipped = first.east(32);
        var request = Values.box(BlockBox.of(first, last));
        request.addProperty("mode", "summary");
        request.addProperty("step", 64);
        var observed = new AtomicBoolean();
        var result = world.getServer().computeOnServer(game -> {
            var player = game.getPlayerList().getPlayers().getFirst();
            var level = player.level();
            assertUnloaded(level, first);
            assertUnloaded(level, last);
            assertUnloaded(level, skipped);
            return WorldSurvey.measure(player, request, (view, cells) -> {
                var left = cells.get(SectionPos.asLong(first));
                var right = cells.get(SectionPos.asLong(last));
                if (cells.size() != 2 || left == null || right == null
                        || left.cardinality() != 1 || !left.get(SectionPos.sectionRelativePos(first))
                        || right.cardinality() != 1 || !right.get(SectionPos.sectionRelativePos(last))
                        || view.chunk(skipped) != null) {
                    throw new AssertionError("Sampled read granted observations outside its two cells: " + cells);
                }
                assertUnloaded(level, skipped);
                observed.set(true);
            });
        });
        context.waitFor(client -> result.isDone(), 600);
        var coverage = result.join().getAsJsonObject("volume");
        if (!observed.get() || coverage.get("known").getAsLong() != 2
                || coverage.get("unknown").getAsLong() != 0 || coverage.get("unsampled").getAsLong() != 63) {
            throw new AssertionError("Sampled read did not cover both endpoints: " + result.join());
        }
    }

    private static void checkFlatMap(ClientGameTestContext context, TestSingleplayerContext world) {
        var server = world.getServer();
        var first = REMOTE.south(512);
        var last = first.offset(64, 0, 64);
        var box = BlockBox.of(first, last);
        var request = Values.box(box);
        request.addProperty("mode", "map");
        request.addProperty("load", false);
        server.runOnServer(game -> {
            var player = game.getPlayerList().getPlayers().getFirst();
            var covered = new HashSet<BlockPos>();
            long offset = 0;
            do {
                request.addProperty("offset", offset);
                var page = WorldSurvey.measure(player, request).join();
                var bounds = page.getAsJsonObject("bounds");
                var tile = BlockBox.of(Values.point(bounds, "min"), Values.point(bounds, "max"));
                long cells = (long) tile.sizeX() * tile.sizeZ();
                if (tile.sizeY() != 1 || cells > 4096 || page.get("totalCells").getAsLong() != 4225
                        || page.get("sampledCells").getAsLong() != cells
                        || page.getAsJsonObject("volume").get("unknown").getAsLong() != cells) {
                    throw new AssertionError("Flat map counted an unreturned or unreadable tile: " + page);
                }
                for (var pos : tile) {
                    if (!box.contains(pos) || !covered.add(pos.immutable())) {
                        throw new AssertionError("Map tile does not stitch at " + pos);
                    }
                }
                if (!page.has("nextOffset")) {
                    break;
                }
                long next = page.get("nextOffset").getAsLong();
                if (next <= offset || covered.size() == 4225) {
                    throw new AssertionError("Invalid flat map continuation: " + page);
                }
                offset = next;
            } while (true);
            if (covered.size() != 4225) {
                throw new AssertionError("Map pages missed cells: " + covered.size());
            }
            assertUnloaded(player.level(), first);
            assertUnloaded(player.level(), last);
        });

        try {
            HistoryProbe.privateArea(context, BlockBox.of(last));
            server.runOnServer(game -> {
                var player = game.getPlayerList().getPlayers().getFirst();
                request.addProperty("offset", 0);
                request.addProperty("load", true);
                assertPrivateSurvey(() -> WorldSurvey.measure(player, request).join());
                assertUnloaded(player.level(), first);
            });
        } finally {
            HistoryProbe.privateArea(context, null);
        }
    }

    private static void checkWalkAndMatch(ClientGameTestContext context, TestSingleplayerContext world) {
        var server = world.getServer();
        var start = server.computeOnServer(game -> {
            var player = game.getPlayerList().getPlayers().getFirst();
            return new BlockPos((player.getBlockX() & ~15) + 5, player.level().getMaxY() - 16,
                    (player.getBlockZ() & ~15) + 5);
        });
        try {
            HistoryProbe.privateArea(context, BlockBox.of(start.north()));
            server.runOnServer(game -> {
                var player = game.getPlayerList().getPlayers().getFirst();
                var end = start.east(2);
                var core = BlockBox.of(start, end.above(2));
                var request = Values.box(BlockBox.of(start, end));
                request.addProperty("mode", "walk");
                request.addProperty("load", false);
                var projection = new HashMap<BlockPos, BlockState>();
                for (var pos : core) {
                    var block = pos.getY() == start.getY() ? Blocks.STONE : Blocks.AIR;
                    projection.put(pos.immutable(), block.defaultBlockState());
                }

                var result = WorldSurvey.measure(player, request, null, projection).join();
                var bounds = result.getAsJsonObject("bounds");
                if (!result.get("connected").getAsBoolean() || result.get("steps").getAsInt() != 2
                        || !Values.point(bounds, "min").equals(start)
                        || !Values.point(bounds, "max").equals(end.above(2))
                        || result.getAsJsonObject("volume").get("known").getAsInt() != 9
                        || !result.getAsJsonArray("searchLimits").contains(new JsonPrimitive("authorization"))) {
                    throw new AssertionError("Private padding blocked or expanded a legal corridor: " + result);
                }

                projection.put(start.east(), Blocks.STONE_SLAB.defaultBlockState());
                result = WorldSurvey.measure(player, request, null, projection).join();
                if (result.get("connected").getAsBoolean()
                        || !result.getAsJsonArray("searchLimits").contains(new JsonPrimitive("unsupported_collision"))
                        || !result.get("conclusion").getAsString().contains("not proof of impassability")) {
                    throw new AssertionError("A partial shape was treated as a physical path verdict: " + result);
                }

                request.add("area", Values.box(BlockBox.of(start.north(), end.above(2))));
                assertPrivateSurvey(() -> WorldSurvey.measure(player, request, null, projection).join());
            });
        } finally {
            HistoryProbe.privateArea(context, null);
        }

        server.runOnServer(game -> {
            var player = game.getPlayerList().getPlayers().getFirst();
            var box = BlockBox.of(start, start.offset(6, 0, 5));
            var request = Values.box(box);
            request.addProperty("mode", "match");
            request.addProperty("block", "stone");
            request.addProperty("load", false);
            var projection = new HashMap<BlockPos, BlockState>();
            for (var pos : box) {
                projection.put(pos.immutable(), Blocks.AIR.defaultBlockState());
            }
            projection.put(start, Blocks.STONE.defaultBlockState());
            var result = WorldSurvey.measure(player, request, null, projection).join();
            if (result.get("matched").getAsInt() != 1 || result.get("different").getAsInt() != 41
                    || result.getAsJsonObject("volume").get("known").getAsInt() != 42
                    || !result.get("differencesTruncated").getAsBoolean()
                    || result.getAsJsonArray("differences").size() != 32) {
                throw new AssertionError("Difference samples changed the exact totals: " + result);
            }
        });
    }

    private static void assertPrivateSurvey(Runnable operation) {
        try {
            operation.run();
        } catch (IllegalArgumentException | CompletionException denied) {
            var cause = denied instanceof CompletionException ? denied.getCause() : denied;
            if (cause instanceof IllegalArgumentException && cause.getMessage().contains("Private selection")) {
                return;
            }
            throw denied;
        }
        throw new AssertionError("Survey admitted a private selection");
    }

    private static void checkCanvasAccess(ClientGameTestContext context, TestSingleplayerContext world) {
        var server = world.getServer();
        var middle = REMOTE.south(128);
        var area = BlockBox.of(middle.west(), middle.east());
        var analysis = Values.box(area);
        analysis.addProperty("op", "analyze");
        analysis.addProperty("conversation", UUID.randomUUID().toString());

        try {
            HistoryProbe.privateArea(context, BlockBox.of(middle));
            assertCanvasDenied(callCanvas(context, analysis), "Private selection");
            server.runOnServer(game -> assertUnloaded(game.overworld(), middle));
        } finally {
            HistoryProbe.privateArea(context, null);
        }

        try {
            server.runOnServer(game -> TestAccess.deny(game.getPlayerList().getPlayers().getFirst(),
                    AxiomPermission.CHUNK_REQUEST));
            assertCanvasDenied(callCanvas(context, analysis), "CHUNK_REQUEST");
            server.runOnServer(game -> assertUnloaded(game.overworld(), middle));
        } finally {
            server.runOnServer(game -> TestAccess.restore());
        }

        try {
            server.runOnServer(game -> TestAccess.deny(game.getPlayerList().getPlayers().getFirst(),
                    AxiomPermission.BUILD_SECTION));
            var reply = callCanvas(context, analysis);
            if (reply.has("error") || !reply.get("lastPart").getAsBoolean()) {
                throw new AssertionError("Read-only Axiom analysis could not obtain a complete page: " + reply);
            }
            var scene = SceneData.snapshot(reply);
            for (var pos : area) {
                if (!scene.knows(pos)) {
                    throw new AssertionError("Axiom analysis exposed a partially loaded scene at " + pos);
                }
            }
        } finally {
            server.runOnServer(game -> TestAccess.restore());
        }
        context.runOnClient(client -> assertRemoteNotCached(client.level, middle));
    }

    private static void checkLocalCanvasQueries(ClientGameTestContext context, TestSingleplayerContext world) {
        var server = world.getServer();
        var local = server.computeOnServer(game -> game.getPlayerList().getPlayers().getFirst().blockPosition());
        var owned = new EditorOverlays(url -> false);
        var foreign = new EditorOverlays(url -> false);
        var marker = Values.box(BlockBox.of(local));
        marker.addProperty("op", "annotation");
        marker.addProperty("conversation", UUID.randomUUID().toString());
        var config = new JsonObject();
        config.addProperty("mode", "text");
        config.addProperty("text", "Session annotation");
        var points = new JsonArray();
        points.add(Values.point(local));
        config.add("points", points);
        marker.add("config", config);

        var id = Values.required(callQuery(context, marker, owned), "id");
        var from = REMOTE.south(768);
        var to = from.offset(3000, 0, 4000);
        var ruler = Values.box(BlockBox.of(from, to));
        ruler.addProperty("op", "ruler");
        ruler.add("conversation", marker.get("conversation"));
        var geometry = new JsonObject();
        var endpoints = new JsonArray();
        endpoints.add(Values.point(from));
        endpoints.add(Values.point(to));
        geometry.add("points", endpoints);
        ruler.add("config", geometry);

        try {
            HistoryProbe.privateArea(context, BlockBox.of(from));
            server.runOnServer(game -> TestAccess.deny(game.getPlayerList().getPlayers().getFirst(),
                    AxiomPermission.CHUNK_REQUEST));
            var length = callQuery(context, ruler, owned);
            if (length.has("error") || length.get("length").getAsDouble() != 5000
                    || length.has("data") || length.has("canvas")) {
                throw new AssertionError("Geometry depended on a canvas or revealed scene data: " + length);
            }

            var erase = new JsonObject();
            erase.addProperty("op", "annotation");
            erase.add("conversation", marker.get("conversation"));
            var removal = new JsonObject();
            removal.addProperty("mode", "erase");
            removal.addProperty("id", id);
            erase.add("config", removal);
            if (callQuery(context, erase, foreign).get("removed").getAsBoolean()
                    || !callQuery(context, erase, owned).get("removed").getAsBoolean()
                    || callQuery(context, erase, owned).get("removed").getAsBoolean()) {
                throw new AssertionError("An overlay erased another session's annotation");
            }
            server.runOnServer(game -> assertUnloaded(game.overworld(), from));
        } finally {
            HistoryProbe.privateArea(context, null);
            server.runOnServer(game -> TestAccess.restore());
            context.runOnClient(client -> owned.clear());
        }
    }

    private static JsonObject callQuery(ClientGameTestContext context, JsonObject args, EditorOverlays overlays) {
        var result = context.computeOnClient(
                client -> AxiomRunner.query(AtelierClient.session().link(), args, overlays, () -> true));
        context.waitFor(client -> result.isDone(), 600);
        return result.join();
    }

    private static JsonObject callCanvas(ClientGameTestContext context, JsonObject args) {
        var result = context.computeOnClient(client -> AtelierClient.session().link().call("axiom_scene", args));
        context.waitFor(client -> result.isDone(), 600);
        return result.join();
    }

    private static void assertCanvasDenied(JsonObject reply, String reason) {
        if (!reply.has("error") || !reply.get("error").getAsString().contains(reason)
                || reply.has("data") || reply.has("canvas")) {
            throw new AssertionError("Expected Axiom scene denial for " + reason + ": " + reply);
        }
    }

    private static void assertUnloaded(ServerLevel level, BlockPos at) {
        if (level.getChunkSource().getChunkNow(at.getX() >> 4, at.getZ() >> 4) != null) {
            throw new AssertionError("An unrequested test chunk was loaded at " + at);
        }
    }

    private static void checkMixedRead(ClientGameTestContext context, TestSingleplayerContext world) {
        var result = world.getServer().computeOnServer(game -> {
            var player = game.getPlayerList().getPlayers().getFirst();
            var cache = player.level().getChunkSource();
            var cold = REMOTE.offset(16, 0, 0);
            return WorldSurvey.read(player, BlockBox.of(REMOTE), true).thenCompose(first -> {
                if (first.chunk(REMOTE) == null || cache.getChunkNow(cold.getX() >> 4, cold.getZ() >> 4) != null) {
                    throw new AssertionError("Expected one live and one unloaded survey chunk");
                }
                // Force the mixed read to outlast the ticket that loaded its first chunk.
                var far = new BlockPos(-4096, REMOTE.getY(), -4096);
                var queued = WorldSurvey.read(player, BlockBox.of(far, far.offset(127, 0, 127)), true);
                return WorldSurvey.read(player, BlockBox.of(REMOTE, cold), true).thenAccept(mixed -> {
                    if (!queued.isDone()) {
                        throw new AssertionError("Mixed survey bypassed the pending load");
                    }

                    queued.join();
                    if (mixed.state(cold) == null || mixed.state(REMOTE) == null
                            || mixed.chunk(REMOTE) != first.chunk(REMOTE)
                            || cache.getChunkNow(REMOTE.getX() >> 4, REMOTE.getZ() >> 4) != first.chunk(REMOTE)
                            || cache.getChunkNow(cold.getX() >> 4, cold.getZ() >> 4) != mixed.chunk(cold)) {
                        throw new AssertionError("Mixed survey lost the early chunk or observed detached data");
                    }
                });
            });
        });

        context.waitFor(client -> result.isDone(), 600);
        result.join();
        context.waitTicks(30);
        world.getServer().runOnServer(game -> {
            var cache = game.overworld().getChunkSource();
            int x = REMOTE.getX() >> 4;
            int z = REMOTE.getZ() >> 4;
            if (cache.getChunkNow(x, z) != null || cache.getChunkNow(x + 1, z) != null) {
                throw new AssertionError("Completed survey kept its remote chunks loaded");
            }
        });

        LOGGER.info("Atelier retained and released early and late chunks in a mixed survey");
    }

    private static void checkExpiredBuildSurvey(ClientGameTestContext context, TestSingleplayerContext world) {
        var server = world.getServer();
        var area = BlockBox.of(TARGET);
        try {
            var surveyed = server.computeOnServer(game -> {
                var player = game.getPlayerList().getPlayers().getFirst();
                var level = player.level();
                return WorldSurvey.read(player, area, true).thenCompose(view -> {
                    if (view.state(TARGET) != Blocks.AIR.defaultBlockState()) {
                        throw new AssertionError("The expired survey fixture must start empty");
                    }

                    level.setBlock(TARGET, Blocks.STONE.defaultBlockState(), 2);
                    var order = JsonParser.parseString("""
                            {"parts":[{"from":[%d,%d,%d],"block":"stone"}]}
                            """.formatted(TARGET.getX(), TARGET.getY(), TARGET.getZ())).getAsJsonObject();
                    var plan = BuildPlan.request(level, order);
                    return plan.survey(player).thenApply(sample -> {
                        if (sample.state(TARGET) != Blocks.STONE.defaultBlockState()) {
                            throw new AssertionError("The original build survey missed the already-matching target");
                        }

                        SAMPLED_CHUNK.set(sample.chunk(TARGET));
                        return new SampledBuild(plan, sample);
                    });
                });
            });
            context.waitFor(client -> surveyed.isDone(), 600);
            var fixture = surveyed.join();
            awaitRetirement(context, server, fixture.view().chunk(TARGET));

            var verified = server.computeOnServer(game -> {
                var player = game.getPlayerList().getPlayers().getFirst();
                var level = player.level();
                return WorldSurvey.read(player, area, true).thenCompose(reloaded -> {
                    if (reloaded.chunk(TARGET) == fixture.view().chunk(TARGET)
                            || reloaded.state(TARGET) != Blocks.STONE.defaultBlockState()) {
                        throw new AssertionError("The target was not reloaded from the original terrain: "
                                + retirementState(fixture.view().chunk(TARGET)));
                    }

                    level.setBlock(TARGET, Blocks.GOLD_BLOCK.defaultBlockState(), 2);
                    if (fixture.view().state(TARGET) != Blocks.STONE.defaultBlockState()
                            || reloaded.state(TARGET) != Blocks.GOLD_BLOCK.defaultBlockState()) {
                        throw new AssertionError("Expected different materials in the detached and current chunks");
                    }

                    try {
                        fixture.plan().prepare(player, fixture.view());
                        throw new AssertionError("Preparation accepted a detached chunk as an already-matching target");
                    } catch (IllegalStateException expired) {
                        if (!expired.getMessage().contains("Chunk data expired at " + TARGET.toShortString())) {
                            throw expired;
                        }
                    }

                    return fixture.plan().survey(player).thenAccept(current -> {
                        var edits = fixture.plan().prepare(player, current).edits();
                        if (edits.size() != 1 || !edits.getFirst().pos().equals(TARGET)
                                || !edits.getFirst().before().image().state().is(Blocks.GOLD_BLOCK)) {
                            throw new AssertionError(
                                    "A fresh survey did not plan the edit against the current material");
                        }
                    });
                });
            });

            context.waitFor(client -> verified.isDone(), 600);
            verified.join();
            LOGGER.info(
                    "Atelier rejected a detached target before preparation and replanned against the reloaded chunk");
        } finally {
            SAMPLED_CHUNK.set(null);
            RETIREMENT.set(null);
            server.runOnServer(game -> game.overworld().setBlock(TARGET, Blocks.AIR.defaultBlockState(), 2));
        }
    }

    private static void awaitRetirement(ClientGameTestContext context, TestServerContext server, LevelChunk sampled) {
        boolean flushed = false;
        for (int i = 0; i < 600; i++) {
            boolean inaccessible = server.computeOnServer(game -> {
                var cache = game.overworld().getChunkSource();
                var pos = sampled.getPos();
                return cache.getChunkNow(pos.x, pos.z) == null;
            });

            if (inaccessible && RETIREMENT.get() != null) {
                return;
            }
            if (inaccessible && !flushed) {
                // FULL can disappear before ChunkMap drains its save and unload queue.
                server.runOnServer(game -> game.overworld().getChunkSource().save(true));
                flushed = true;
            }
            context.waitTick();
        }

        var observed = server.computeOnServer(game -> retirementState(sampled));
        throw new AssertionError("The sampled build chunk did not retire, flushed=" + flushed + ": " + observed);
    }

    private static String retirementState(LevelChunk sampled) {
        var level = (ServerLevel) sampled.getLevel();
        var cache = level.getChunkSource();
        var pos = sampled.getPos();
        var holder = cache.chunkMap.getUpdatingChunkIfPresent(pos.toLong());
        var retired = RETIREMENT.get();
        return "tick=" + level.getGameTime() + ", noSave=" + level.noSave()
                + ", sampled=" + System.identityHashCode(sampled)
                + ", current=" + System.identityHashCode(cache.getChunkNow(pos.x, pos.z))
                + ", holder="
                + (holder == null ? "absent" : holder.getTicketLevel() + "/" + holder.getSaveSyncFuture().isDone())
                + ", unload="
                + (retired == null ? "unobserved" : System.identityHashCode(retired.chunk()) + "@" + retired.tick())
                + ", cache=" + cache.getChunkDebugData(pos);
    }

    private enum ReferenceState {
        DENIED,
        UNCHANGED,
        CHANGED
    }

    private static void checkUnloadedReference(ClientGameTestContext context, TestSingleplayerContext world,
            ReferenceState state) {
        var server = world.getServer();
        var planned = server.computeOnServer(game -> {
            var player = game.getPlayerList().getPlayers().getFirst();
            var level = player.level();
            var first = new BlockPos(player.getBlockX(), level.getMaxY() - 16, player.getBlockZ());
            var second = first.above();
            var local = level.getChunkAt(first);
            var beforeFirst = ObservedBlock.read(local, first);
            var beforeSecond = ObservedBlock.read(local, second);
            if (!beforeFirst.image().state().is(Blocks.AIR) || !beforeSecond.image().state().is(Blocks.AIR)) {
                throw new AssertionError("Remote reference fixture is not empty");
            }

            var stone = BlockImage.of(Blocks.STONE.defaultBlockState());
            var edits = List.of(new NativeBatch.Edit(first, beforeFirst, stone),
                    new NativeBatch.Edit(second, beforeSecond, stone));
            return WorldSurvey.read(player, BlockBox.of(REMOTE), true).thenApply(view -> {
                var remote = view.chunk(REMOTE);
                if (remote == null) {
                    throw new AssertionError("Remote reference was not measured");
                }
                SAMPLED_CHUNK.set(remote);
                var action = new BuildAction(UUID.randomUUID(), player.getUUID(), "test", "Remote reference", 1, 200,
                        edits, Map.of(REMOTE, ObservedBlock.read(remote, REMOTE)));
                action.start(level.getGameTime());
                // Vertical traversal reverses in alternating chunks. Capture the scheduled order before dispatch.
                var order = action.edits();
                var fixture = new RemoteBuild(action, order.getFirst().pos(), order.getLast().pos());
                action.tick(level, player);
                return fixture;
            });
        });
        context.waitFor(client -> planned.isDone(), 600);
        var fixture = planned.join();
        var action = fixture.action();

        var sampled = SAMPLED_CHUNK.get();
        try {
            advanceReference(context, server, action, true);
            awaitRetirement(context, server, sampled);
            server.runOnServer(game -> {
                var level = game.overworld();
                assertUnloaded(level, REMOTE);
                if (action.finished() || action.unconfirmed() != 0 || action.changes().size() != 1
                        || !action.changes().getFirst().pos().equals(fixture.first())
                        || !level.getBlockState(fixture.first()).is(Blocks.STONE)
                        || !level.getBlockState(fixture.second()).isAir()) {
                    throw new AssertionError("Missing first batch before reference check: " + action.reason());
                }
                if (state == ReferenceState.DENIED) {
                    TestAccess.deny(game.getPlayerList().getPlayers().getFirst(), AxiomPermission.CHUNK_REQUEST);
                } else if (state == ReferenceState.CHANGED) {
                    if (!level.setBlock(REMOTE, Blocks.GOLD_BLOCK.defaultBlockState(), 2)) {
                        throw new AssertionError("Could not change the freshly loaded reference");
                    }
                }
            });
            advanceReference(context, server, action, false);
            server.runOnServer(game -> {
                var level = game.overworld();
                var issue = action.referenceIssue();
                boolean denied = state == ReferenceState.DENIED;
                if (denied) {
                    assertUnloaded(level, REMOTE);
                }
                boolean complete = state == ReferenceState.UNCHANGED;
                boolean expected = complete
                        ? action.phase() == BuildAction.Phase.COMPLETE && action.changes().size() == 2
                                && action.changes().getLast().pos().equals(fixture.second()) && issue == null
                                && level.getBlockState(fixture.second()).is(Blocks.STONE)
                        : action.phase() == BuildAction.Phase.STOPPED && action.changes().size() == 1
                                && level.getBlockState(fixture.second()).isAir()
                                && issue != null && issue.position().equals(REMOTE) && issue.unloaded() == denied
                                && action.reason().contains(REMOTE.toShortString())
                                && action.reason().contains(denied
                                        ? "unknown because its chunk is unloaded"
                                        : "reference point changed");
                if (!expected || action.unconfirmed() != 0 || !level.getBlockState(fixture.first()).is(Blocks.STONE)
                        || !action.changes().getFirst().pos().equals(fixture.first())) {
                    throw new AssertionError("Unexpected result after reference " + state + ": " + action.phase()
                            + ", " + action.changes().size() + " writes, " + action.unconfirmed() + " pending, first="
                            + level.getBlockState(fixture.first()) + ", second=" + level.getBlockState(fixture.second())
                            + ", " + action.reason());
                }
            });
            LOGGER.info("Atelier remote reference {} after unload: {}", state, action.phase());
        } finally {
            SAMPLED_CHUNK.set(null);
            RETIREMENT.set(null);
            server.runOnServer(game -> {
                if (state == ReferenceState.DENIED) {
                    TestAccess.restore();
                } else if (state == ReferenceState.CHANGED) {
                    game.overworld().setBlock(REMOTE, sampled.getBlockState(REMOTE), 2);
                }
                action.stop("Remote reference fixture finished");
                var air = Blocks.AIR.defaultBlockState();
                game.overworld().setBlock(fixture.first(), air, 2);
                game.overworld().setBlock(fixture.second(), air, 2);
            });
        }
    }

    private static void advanceReference(ClientGameTestContext context, TestServerContext server, BuildAction action,
            boolean firstBatch) {
        for (int tick = 0; tick < 600; tick++) {
            if (server.computeOnServer(game -> {
                action.tick(game.overworld(), game.getPlayerList().getPlayers().getFirst());
                return action.finished() || firstBatch && !action.changes().isEmpty();
            })) {
                return;
            }
            context.waitTick();
        }
        throw new AssertionError("Reference check stalled: " + action.phase() + ", " + action.reason());
    }

    private static void assertRemoteNotCached(ClientLevel level, BlockPos at) {
        // ClientLevel.hasChunk always answers true. Ask for the real cached chunk without a fallback.
        if (level.getChunkSource().getChunk(at.getX() >> 4, at.getZ() >> 4, ChunkStatus.FULL, false) != null) {
            throw new AssertionError("Remote test chunk is in the player's view at " + at);
        }
    }

    private record RemoteBuild(BuildAction action, BlockPos first, BlockPos second) {
    }

    private record SampledBuild(BuildPlan plan, WorldSurvey view) {
    }

    private record Retirement(LevelChunk chunk, long tick) {
    }
}
