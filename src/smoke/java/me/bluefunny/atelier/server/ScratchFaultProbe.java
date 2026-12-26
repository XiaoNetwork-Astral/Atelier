package me.bluefunny.atelier.server;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import com.google.gson.JsonObject;

import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.block.Blocks;

import me.bluefunny.atelier.mixin.ScratchServerAccess;

/** Observe a disposable integrated server only. The production mod has no fault-injection packet. */
public final class ScratchFaultProbe {
    private ScratchFaultProbe() {
    }

    private static ScratchLevel level(MinecraftServer server) {
        if (!server.getWorldData().getLevelName().startsWith("atelier-test-")) {
            throw new AssertionError("Unexpected test world");
        }
        var levels = ((ScratchServerAccess) server).atelier$levels().values();
        var active = levels.stream().filter(ScratchLevel.class::isInstance)
                .map(ScratchLevel.class::cast).toList();
        if (active.size() != 1) {
            throw new AssertionError("Expected one owner-scoped dimension, found " + active.size());
        }

        return active.getFirst();
    }

    public static JsonObject observe(MinecraftServer server, boolean fail) {
        var level = level(server);
        var result = new JsonObject();
        result.addProperty("dimension", level.dimension().toString());
        result.addProperty("firstUnloaded", level.getChunkSource().getChunkNow(128, 128) == null);
        if (fail) {
            if (level.setBlock(new BlockPos(0, 64, 0), Blocks.STONE.defaultBlockState(), 3)) {
                throw new AssertionError("Unowned block write");
            }

            level.fault("verification", new IllegalStateException("simulated mod error"));
        }
        return result;
    }

    public static JsonObject barriers(MinecraftServer server) {
        var level = level(server);
        var all = level.plots.shells().iterator();
        var shell = all.next();
        var min = shell.min();
        var max = shell.max();
        if (all.hasNext() || shell.sizeX() != 1026 || shell.sizeY() != 384 || shell.sizeZ() != 1026) {
            throw new AssertionError("Unexpected plot " + shell);
        }

        var near = min.offset(1, 1, 1);
        var far = max.offset(-1, -1, -1);
        for (var pos : List.of(near.west(), near.below(), near.north(), far.east(), far.above(),
                far.south())) {
            if (!level.getBlockState(pos).is(Blocks.BARRIER)) {
                throw new AssertionError("Missing exterior barrier at " + pos + " for " + shell);
            }
        }

        if (!level.getBlockState(far).is(Blocks.GOLD_BLOCK) || !level.getBlockState(near).is(Blocks.STONE)) {
            throw new AssertionError("An interior corner was overwritten");
        }
        var middle = near.offset(512, 0, 512);
        if (level.getChunkSource().getChunkNow(middle.getX() >> 4, middle.getZ() >> 4) != null) {
            throw new AssertionError("Empty central chunk was loaded");
        }

        var result = new JsonObject();
        result.addProperty("faces", 6);
        return result;
    }

    private static Path measured;

    public static JsonObject exceedQuota(MinecraftServer server) {
        var level = level(server);
        measured = level.directory;
        var result = observe(server, false);
        try {
            var folder = Files.createDirectory(measured.resolve("test-sidecars"));
            var bytes = new byte[600 * 1024];
            Files.write(folder.resolve("first.bin"), bytes);
            Files.write(measured.resolve("second.bin"), bytes);
        } catch (IOException failure) {
            throw new AssertionError(failure);
        }

        return result;
    }

    public static boolean discarded() {
        return measured != null && Files.notExists(measured);
    }
}
