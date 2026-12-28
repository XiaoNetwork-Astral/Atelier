package me.bluefunny.atelier.test;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import com.google.gson.JsonParser;
import com.moulberry.axiom.hooks.MinecraftServerExt;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestServerContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerChunkEvents;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;

import me.bluefunny.atelier.edit.BlockImage;
import me.bluefunny.atelier.edit.BuildAction;
import me.bluefunny.atelier.edit.BuildPlan;
import me.bluefunny.atelier.edit.NativeBatch;
import me.bluefunny.atelier.edit.ObservedBlock;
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
            assertRemoteNotCached(client.level);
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

            var missing = WorldSurvey.measure(player, region, "clearance", 1, false).join();
            if (missing.get("measurable").getAsBoolean()
                    || missing.getAsJsonObject("volume").get("unknown").getAsLong() != 1) {
                throw new AssertionError("An unloaded position must be unknown: " + missing);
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
            assertRemoteNotCached(client.level);

            if (!client.player.position().equals(position)) {
                throw new AssertionError(
                        "Remote sampling moved the player from " + position + " to " + client.player.position());
            }
        });
        LOGGER.info("Atelier A3 denied inactive session, reported missing data and remotely read {}", state);
        checkMixedRead(context, world);
        checkUnloadedReference(context, world);
        checkExpiredBuildSurvey(context, world);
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
                    var plan = BuildPlan.parse(level, order);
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

    private static void checkUnloadedReference(ClientGameTestContext context, TestSingleplayerContext world) {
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
                // Leave enough time between batches for Axiom's temporary chunk ticket to expire normally.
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

        try {
            for (int i = 0; i < 600; i++) {
                if (server.computeOnServer(game -> {
                    action.tick(game.overworld(), game.getPlayerList().getPlayers().getFirst());
                    return action.finished();
                })) {
                    break;
                }

                context.waitTick();
            }
            server.runOnServer(game -> {
                var level = game.overworld();
                if (level.getChunkSource().getChunkNow(REMOTE.getX() >> 4, REMOTE.getZ() >> 4) != null
                        || action.phase() != BuildAction.Phase.STOPPED || action.unconfirmed() != 0
                        || action.changes().size() != 1 || !action.changes().getFirst().pos().equals(fixture.first())
                        || !level.getBlockState(fixture.first()).is(Blocks.STONE)
                        || !level.getBlockState(fixture.second()).isAir()
                        || !action.reason().contains(REMOTE.toShortString())
                        || !action.reason().contains("unknown because its chunk is unloaded")) {
                    throw new AssertionError("Remote reference did not stop the remaining batch after unloading: "
                            + action.phase() + ", " + action.changes().size() + " writes, " + action.unconfirmed()
                            + " pending, first=" + level.getBlockState(fixture.first()) + ", second="
                            + level.getBlockState(fixture.second()) + ", " + action.reason());
                }
            });

            LOGGER.info("Atelier retained the first batch and stopped at an unloaded reference: {}", action.reason());
        } finally {
            server.runOnServer(game -> {
                action.stop("Remote reference fixture finished");
                var air = Blocks.AIR.defaultBlockState();
                game.overworld().setBlock(fixture.first(), air, 2);
                game.overworld().setBlock(fixture.second(), air, 2);
            });
        }
    }

    private static void assertRemoteNotCached(ClientLevel level) {
        // ClientLevel.hasChunk always answers true. Ask for the real cached chunk without a fallback.
        if (level.getChunkSource().getChunk(REMOTE.getX() >> 4, REMOTE.getZ() >> 4, ChunkStatus.FULL, false) != null) {
            throw new AssertionError("Remote test chunk is in the player's view");
        }
    }

    private record RemoteBuild(BuildAction action, BlockPos first, BlockPos second) {
    }

    private record SampledBuild(BuildPlan plan, WorldSurvey view) {
    }

    private record Retirement(LevelChunk chunk, long tick) {
    }
}
