package me.bluefunny.atelier.server;

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import org.slf4j.LoggerFactory;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.Blocks;

import me.bluefunny.atelier.edit.BuildPlan;
import me.bluefunny.atelier.protocol.Values;

public final class RewindTest {
    private RewindTest() {
    }

    public static void run(ClientGameTestContext context, TestSingleplayerContext world) {
        var server = world.getServer();
        var site = server.computeOnServer(s -> new Worksite(s.getPlayerList().getPlayers().getFirst()));
        var first = UUID.randomUUID();
        var second = UUID.randomUUID();
        var a = new BlockPos(15, 305, 8);
        var b = a.east();
        var c = b.east();
        var point = mark(first);
        server.runOnServer(s -> {
            var player = s.getPlayerList().getPlayers().getFirst();
            AccessTest.claim(site, player, first, UUID.randomUUID(), a, b);
            AccessTest.claim(site, player, second, UUID.randomUUID(), c);
            require(site.markRewind(player, point).get("available").getAsBoolean(), "Missing marker receipt");
            submit(site, player, a, first, "Codex");
            submit(site, player, b, first, "Codex/worker-1");
            submit(site, player, c, second, "Codex");

            var impostor = point.deepCopy();
            impostor.addProperty("conversation", second.toString());
            require(!site.rewind(player, impostor, false).join().get("available").getAsBoolean(), "Foreign marker");
            try {
                site.rewind(player, impostor, true);
                throw new AssertionError("Another session can use the marker");
            } catch (IllegalStateException expected) {
                require(expected.getMessage().contains("conversation"), "Unexpected error " + expected);
            }
        });

        finish(context, world, site);
        var late = mark(first);
        server.runOnServer(s -> {
            var player = s.getPlayerList().getPlayers().getFirst();
            var level = player.level();
            require(level.getBlockState(a).is(Blocks.STONE) && level.getBlockState(b).is(Blocks.STONE)
                    && level.getBlockState(c).is(Blocks.STONE), "Missing test edits");
            var applied = AccessTest.await(site, site.rewind(player, point, true));
            require(applied.get("planned").getAsInt() == 2, "Expected both lead and worker edits");
            require(site.rewind(player, point, true).join().get("action").equals(applied.get("action")),
                    "Rewind retry duplicated");
        });

        finish(context, world, site);
        server.runOnServer(s -> {
            var player = s.getPlayerList().getPlayers().getFirst();
            var level = player.level();
            require(level.getBlockState(a).isAir() && level.getBlockState(b).isAir()
                    && level.getBlockState(c).is(Blocks.STONE), "Cross-session rewind");
            site.markRewind(player, late);
            submit(site, player, a, first, "Codex");
            submit(site, player, b, first, "Codex/worker-1");
        });

        finish(context, world, site);
        server.runOnServer(s -> {
            var player = s.getPlayerList().getPlayers().getFirst();
            var applied = AccessTest.await(site, site.rewind(player, late, true));
            require(applied.has("action"), "No pending rewind");
            player.level().setBlock(b, Blocks.GOLD_BLOCK.defaultBlockState(), 2);
        });
        finish(context, world, site);
        server.runOnServer(s -> {
            var player = s.getPlayerList().getPlayers().getFirst();
            require(player.level().getBlockState(a).is(Blocks.STONE)
                    && player.level().getBlockState(b).is(Blocks.GOLD_BLOCK),
                    "A late conflict changed part of the group");
            late.addProperty("request", UUID.randomUUID().toString());
            require(AccessTest.await(site, site.rewind(player, late, true)).has("conflict"),
                    "Missing preflight conflict");

            for (int i = 0; i < 4095; i++) {
                site.markRewind(player, mark(second));
            }
            require(!site.rewind(player, point, false).join().get("available").getAsBoolean()
                    && site.rewind(player, late, false).join().get("available").getAsBoolean(),
                    "Old marker not retired");
            site.stop("End rewind test");
        });
        LoggerFactory.getLogger("RewindTest").info("Atelier prompt rewind checks passed");
    }

    private static JsonObject mark(UUID id) {
        var marker = new JsonObject();
        marker.addProperty("conversation", id.toString());
        marker.addProperty("marker", UUID.randomUUID().toString());
        marker.addProperty("request", UUID.randomUUID().toString());
        return marker;
    }

    private static void submit(Worksite site, ServerPlayer player, BlockPos pos, UUID conversation, String agent) {
        var args = Values.box(BlockBox.of(pos));
        args.addProperty("conversation", conversation.toString());
        args.addProperty("mode", "section");
        AccessTest.await(site, site.measure(player, args));
        args.remove("mode");
        var parts = new JsonArray();
        var part = Values.box(BlockBox.of(pos));
        part.addProperty("block", "stone");
        parts.add(part);
        args.remove("from");
        args.remove("to");
        args.add("parts", parts);
        args.addProperty("agent", agent + "@" + conversation);
        args.addProperty("request", UUID.randomUUID().toString());
        var result = AccessTest.await(site, site.submit(player, args,
                () -> CompletableFuture.completedFuture(BuildPlan.parse(player.level(), args))));
        require("queued".equals(Values.text(result, "phase", "")), result.toString());
    }

    private static void finish(ClientGameTestContext context, TestSingleplayerContext world, Worksite site) {
        for (int i = 0; i < 100; i++) {
            if (world.getServer().computeOnServer(s -> {
                site.tick();
                var args = new JsonObject();
                args.addProperty("op", "list");
                var list = site.action(s.getPlayerList().getPlayers().getFirst(), args).getAsJsonArray("actions");

                for (var item : list) {
                    if (Set.of("running", "queued", "stopping")
                            .contains(Values.required(item.getAsJsonObject(), "phase"))) {
                        return false;
                    }
                }

                return true;
            })) {
                return;
            }
            context.waitTick();
        }

        throw new AssertionError("Rewind did not finish");
    }

    private static void require(boolean yes, String text) {
        if (!yes) {
            throw new AssertionError(text);
        }
    }
}
