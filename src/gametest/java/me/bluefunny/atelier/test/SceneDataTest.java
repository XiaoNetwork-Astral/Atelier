package me.bluefunny.atelier.test;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Base64;
import java.util.Map;
import java.util.zip.DeflaterOutputStream;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;

import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.survey.SceneData;

public final class SceneDataTest {
    private SceneDataTest() {
    }

    public static void run(ServerPlayer player) {
        JsonObject args = new JsonObject();
        args.add("from", Values.point(RiverFixture.WEST));
        args.add("to", Values.point(RiverFixture.PROTECTED.offset(1, 0, 0)));
        var future = SceneData.read(player, args);
        require(future.isDone(), "Fixture chunks must already be loaded");
        JsonObject scene = future.join();
        var blocks = SceneData.decode(scene);
        var snapshot = SceneData.snapshot(scene);

        for (int z = 8; z <= 9; z++) {
            for (int x = 15; x <= 16; x++) {
                BlockPos pos = new BlockPos(x, 80, z);
                var actual = player.level().getBlockState(pos);
                require(snapshot.knows(pos), "Loaded fixture cell should be observed: " + pos);
                require((actual.isAir() ? Blocks.AIR.defaultBlockState() : actual)
                        .equals(blocks.getOrDefault(pos, Blocks.AIR.defaultBlockState())), "State mismatch at " + pos);
            }
        }

        require(scene.get("unknown").getAsInt() == 0, "Loaded fixture contains unknown cells");
        JsonObject damaged = scene.deepCopy();
        damaged.addProperty("data", Base64.getEncoder().encodeToString(new byte[]{1, 2, 3}));
        rejects(() -> SceneData.decode(damaged));
        JsonObject wrongCount = scene.deepCopy();
        wrongCount.addProperty("unknown", 1);
        rejects(() -> SceneData.decode(wrongCount));
        JsonObject tooLarge = new JsonObject();
        tooLarge.add("from", Values.point(new BlockPos(0, 80, 0)));
        tooLarge.add("to", Values.point(new BlockPos(131072, 80, 0)));
        rejects(() -> SceneData.read(player, tooLarge));
        distinguishesUnknownFromAirWithinOneChunk();
    }

    private static void distinguishesUnknownFromAirWithinOneChunk() {
        var scene = new JsonObject();
        scene.add("from", Values.point(new BlockPos(5, 80, 8)));
        scene.add("to", Values.point(new BlockPos(9, 80, 8)));
        scene.addProperty("encoding", "block-state-rle-deflate-v1");
        scene.addProperty("unknown", 1);
        var chunks = new JsonArray();
        var chunk = new JsonArray();
        chunk.add(0);
        chunk.add(0);
        chunks.add(chunk);
        scene.add("missingChunks", chunks);
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(new DeflaterOutputStream(bytes))) {
            out.writeInt(-1);
            out.writeInt(1);
            out.writeInt(Block.getId(Blocks.AIR.defaultBlockState()));
            out.writeInt(2);
            out.writeInt(Block.getId(Blocks.CAVE_AIR.defaultBlockState()));
            out.writeInt(1);
            out.writeInt(Block.getId(Blocks.VOID_AIR.defaultBlockState()));
            out.writeInt(1);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }

        scene.addProperty("data", Base64.getEncoder().encodeToString(bytes.toByteArray()));
        var view = SceneData.snapshot(scene);
        require(!view.knows(new BlockPos(5, 80, 8)), "Reported unknown cell must stay unknown");
        require(view.knows(new BlockPos(6, 80, 8)), "Known air in the same chunk must remain known");
        require(!view.knows(new BlockPos(10, 80, 8)), "Out-of-bounds cell must stay unknown");
        require(view.blocks().isEmpty(), "Air and unknown cells should not acquire block models");

        var exact = SceneData.snapshotWithAirVariants(scene);
        require(!exact.knows(new BlockPos(5, 80, 8)) && exact.knows(new BlockPos(6, 80, 8)),
                "Exact air variants must not change the known cells");
        require(exact.blocks().equals(Map.of(
                new BlockPos(8, 80, 8), Blocks.CAVE_AIR.defaultBlockState(),
                new BlockPos(9, 80, 8), Blocks.VOID_AIR.defaultBlockState())),
                "Only distinct air blocks belong in the exact sparse snapshot");
    }

    private static void rejects(Runnable action) {
        try {
            action.run();
        } catch (IllegalArgumentException expected) {
            return;
        }

        throw new AssertionError("Expected invalid scene to be rejected");
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
