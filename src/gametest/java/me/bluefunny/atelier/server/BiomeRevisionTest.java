package me.bluefunny.atelier.server;

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

import com.google.gson.JsonObject;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestServerContext;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.chunk.LevelChunkSection;

import me.bluefunny.atelier.edit.BiomePatch;
import me.bluefunny.atelier.edit.BlockRevisions;
import me.bluefunny.atelier.protocol.Values;

/** A draft must keep watching the first input window while the remaining windows wait for a tick. */
final class BiomeRevisionTest {
    private static final BlockPos ORIGIN = new BlockPos(4, 196, 8);
    private static final BlockPos CORNER = ORIGIN.offset(3, 3, 3);
    private static final BlockBox AREA = BlockBox.of(new BlockPos(0, 192, 0), new BlockPos(31, 207, 31));

    private record Submission(Worksite site, CompletableFuture<JsonObject> receipt, long tick) {
    }

    private BiomeRevisionTest() {
    }

    static void run(ClientGameTestContext context, TestServerContext server) {
        for (boolean restore : new boolean[]{false, true}) {
            var pending = server.computeOnServer(game -> begin(game.getPlayerList().getPlayers().getFirst()));
            try {
                for (int i = 0; i < 20; i++) {
                    context.waitTick();
                    if (server.computeOnServer(game -> game.overworld().getGameTime() > pending.tick()
                            && !pending.site().slices.idle())) {
                        break;
                    }
                }
                server.runOnServer(game -> interrupt(game.overworld(), pending, restore));
            } finally {
                server.runOnServer(game -> pending.site().close());
            }
        }
        server.runOnServer(game -> footprint(game.overworld()));
    }

    private static Submission begin(ServerPlayer player) {
        var args = Values.box(AREA);
        var conversation = UUID.randomUUID().toString();
        var review = UUID.randomUUID().toString();
        args.addProperty("conversation", conversation);
        args.addProperty("agent", "MCP@" + conversation);
        args.addProperty("request", UUID.randomUUID().toString());
        args.addProperty("review", review);
        args.addProperty("version", review);
        args.addProperty("op", "set_biome");
        var config = new JsonObject();
        config.addProperty("biome", "desert");
        args.add("config", config);
        var site = new Worksite(player);
        try {
            for (int page = 0; page < 2; page++) {
                args.addProperty("partIndex", page);
                var result = site.readCanvas(player, args);
                require(result.isDone() && result.join().get("lastPart").getAsBoolean() == (page == 1),
                        "Expected two loaded Axiom windows");
                args.add("canvas", result.join().get("canvas"));
            }
            args.addProperty("partIndex", 0);
            args.addProperty("window", 0);
            args.addProperty("data", BiomePatch.encode(Set.of(ORIGIN)));
            var receipt = site.receiveCanvas(player, args, true);
            require(!receipt.isDone(), "Expected a paged canvas verification");
            site.slices.advance();
            return new Submission(site, receipt, player.level().getGameTime());
        } catch (RuntimeException | AssertionError failure) {
            site.close();
            throw failure;
        }
    }

    private static void interrupt(ServerLevel level, Submission pending, boolean restore) {
        require(level.getGameTime() > pending.tick() && !pending.site().slices.idle() && !pending.receipt().isDone(),
                "Expected the second window to wait across server ticks");
        var chunk = level.getChunkAt(ORIGIN);
        var section = chunk.getSection(chunk.getSectionIndex(ORIGIN.getY()));
        var original = section.getNoiseBiome(1, 1, 2);
        try {
            fill(section, other(level, original));
            if (restore) {
                fill(section, original);
            }
            try {
                AccessTest.await(pending.site(), pending.receipt());
                throw new AssertionError("Accepted a mixed biome workspace");
            } catch (CompletionException failure) {
                require(failure.getCause().getMessage().contains("changed during submission"), failure.toString());
            }
        } finally {
            fill(section, original);
        }
    }

    private static void footprint(ServerLevel level) {
        var chunk = level.getChunkAt(ORIGIN);
        var section = chunk.getSection(chunk.getSectionIndex(ORIGIN.getY()));
        var original = section.getNoiseBiome(1, 1, 2);
        long before = BlockRevisions.at(chunk, CORNER);
        long neighbor = BlockRevisions.at(chunk, CORNER.east());
        try (var inspection = SiteMarks.get(level).new Inspection()) {
            for (var pos : BlockPos.betweenClosed(ORIGIN, CORNER.east())) {
                inspection.source(chunk, pos);
            }
            fill(section, original);
            require(inspection.changed.isEmpty(), "No-op biome write invalidated the workspace");
            fill(section, other(level, original));
            long changed = BlockRevisions.at(chunk, CORNER);
            fill(section, original);
            long restored = BlockRevisions.at(chunk, CORNER);
            require(changed != before && restored != before && restored != changed, "Biome ABA reused a revision");
            require(inspection.changed.size() == 64 && inspection.changed.contains(ORIGIN)
                    && inspection.changed.contains(CORNER) && BlockRevisions.at(chunk, CORNER.east()) == neighbor,
                    "The notification did not cover exactly one biome cell");
        } finally {
            fill(section, original);
        }
    }

    private static Holder<Biome> other(ServerLevel level, Holder<Biome> original) {
        return level.registryAccess().lookupOrThrow(Registries.BIOME)
                .getOrThrow(original.is(Biomes.DESERT) ? Biomes.FOREST : Biomes.DESERT);
    }

    private static void fill(LevelChunkSection section, Holder<Biome> value) {
        var prior = section.getBiomes();
        section.fillBiomesFromNoise((x, y, z, sampler) -> x == 1 && y == 49 && z == 2
                ? value
                : prior.get(x & 3, y & 3, z & 3), null, 0, 48, 0);
    }

    private static void require(boolean ok, String reason) {
        if (!ok) {
            throw new AssertionError(reason);
        }
    }
}
