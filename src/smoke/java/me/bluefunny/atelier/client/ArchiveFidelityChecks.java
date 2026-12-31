package me.bluefunny.atelier.client;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import com.google.gson.JsonObject;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.Tag;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import me.bluefunny.atelier.edit.Structures;
import me.bluefunny.atelier.protocol.Values;

public final class ArchiveFidelityChecks {
    private static final List<BlockState> PALETTE = List.of(
            Blocks.STONE.defaultBlockState(), Blocks.CHEST.defaultBlockState(), Blocks.BARREL.defaultBlockState());

    private ArchiveFidelityChecks() {
    }

    public static void run() {
        var marked = stack(8, "minecraft:gold_ingot", 5);
        var components = new CompoundTag();
        components.putBoolean("minecraft:enchantment_glint_override", true);
        marked.put("components", components);
        var cargo = Map.of(
                BlockPos.ZERO, new Container(1, "minecraft:chest", items(stack(0, "minecraft:diamond", 3),
                        stack(17, "minecraft:iron_ingot", 7))),
                new BlockPos(16, 0, 1), new Container(2, "minecraft:barrel", items(marked)),
                new BlockPos(18, 0, 0), new Container(1, "minecraft:chest", items()));
        var origin = new BlockPos(-16, 120, 32);
        var source = new StructureClipboard();
        source.append(origin, BlockBox.of(origin, origin.offset(15, 0, 1)), page(0, 16, cargo));
        source.append(origin, BlockBox.of(origin.east(16), origin.offset(18, 0, 1)), page(16, 3, cargo));

        try {
            var directory = Files.createTempDirectory("atelier-archive-fidelity-");
            try {
                for (String format : List.of("bp", "schem")) {
                    roundTrip(directory.resolve("fidelity." + format), format, source, cargo);
                }
            } finally {
                Files.delete(directory);
            }
        } catch (IOException failure) {
            throw new AssertionError("Archive fidelity fixture failed", failure);
        }
    }

    private static CompoundTag page(int start, int width, Map<BlockPos, Container> cargo) {
        var root = new CompoundTag();
        root.putInt("DataVersion", Structures.currentVersion());
        root.put("size", Structures.vector(new BlockPos(width, 1, 2)));
        var palette = new ListTag();
        for (var state : PALETTE) {
            palette.add(NbtUtils.writeBlockState(state));
        }
        root.put("palette", palette);
        var blocks = new ListTag();
        for (int x = 0; x < width; x++) {
            for (int z = 0; z < 2; z++) {
                var block = new CompoundTag();
                block.put("pos", Structures.vector(new BlockPos(x, 0, z)));
                var entity = cargo.get(new BlockPos(start + x, 0, z));
                block.putInt("state", entity == null ? 0 : entity.state());
                if (entity != null) {
                    var nbt = new CompoundTag();
                    nbt.putString("id", entity.id());
                    nbt.put("Items", entity.items().copy());
                    block.put("nbt", nbt);
                }
                blocks.add(block);
            }
        }
        root.put("blocks", blocks);
        return root;
    }

    private static void roundTrip(Path file, String format, StructureClipboard source, Map<BlockPos, Container> cargo)
            throws IOException {
        var args = new JsonObject();
        args.addProperty("name", "fidelity");
        args.addProperty("format", format);
        var target = AxiomArchive.resolve(Minecraft.getInstance().gameDirectory.toPath(), args, true).target();
        var archive = new AxiomArchive(file, "fidelity", format, target);
        try {
            archive.save(source);
            var actual = archive.read();
            actual.validateContents(true);
            var min = actual.region().min();
            check(actual.region().count() == 38 && actual.region().max().subtract(min).equals(new BlockPos(18, 0, 1)),
                    format + " changed the 19 by 1 by 2 fixture");
            check(actual.entities().size() == 3, format + " changed the block entity count");
            for (int x = 0; x <= 18; x++) {
                for (int z = 0; z < 2; z++) {
                    var relative = new BlockPos(x, 0, z);
                    var at = min.offset(relative);
                    var expected = cargo.get(relative);
                    var entity = actual.entities().get(at.asLong());
                    check(actual.region().getBlockState(at) == PALETTE.get(expected == null ? 0 : expected.state()),
                            format + " changed the state at " + relative);
                    if (expected == null) {
                        check(entity == null, format + " added a block entity at " + relative);
                    } else {
                        check(entity != null && expected.items().equals(
                                StructureClipboard.decompress(entity).getList("Items", Tag.TAG_COMPOUND)),
                                format + " changed the inventory at " + relative);
                    }
                }
            }

            var saved = Files.readAllBytes(file);
            try {
                archive.save(source);
                throw new AssertionError(format + " replaced an existing fixture archive");
            } catch (IllegalStateException refusal) {
                if (!(refusal.getCause() instanceof FileAlreadyExistsException)) {
                    throw refusal;
                }
            }
            check(Arrays.equals(saved, Files.readAllBytes(file)), format + " changed the refused target");
            if (format.equals("bp")) {
                rejectInvalidIds(saved, cargo.get(BlockPos.ZERO).items());
            }
        } finally {
            Files.deleteIfExists(file);
        }
    }

    private static void rejectInvalidIds(byte[] blueprint, ListTag cargo) throws IOException {
        var client = Minecraft.getInstance();
        var session = AtelierClient.session();
        var game = client.gameDirectory.toPath();
        var target = client.player.blockPosition().atY(300);
        var destination = BlockBox.of(target, target.offset(18, 0, 1));
        checkEmptyDestination(client, destination);
        for (String id : InvalidBlueprintIds.IDS) {
            var args = new JsonObject();
            args.addProperty("name", "invalid-entity-" + UUID.randomUUID());
            args.addProperty("format", "bp");
            args.addProperty("op", "import");
            args.addProperty("request", UUID.randomUUID().toString());
            args.addProperty("conversation", session.scope);
            args.addProperty("contents", true);
            args.add("at", Values.point(target));

            byte[] damaged = InvalidBlueprintIds.withChestId(blueprint, cargo, id);
            var file = AxiomArchive.resolve(game, args, false).file();
            Files.createDirectories(file.getParent());
            Files.createFile(file);
            try {
                Files.write(file, damaged);
                var entered = new AtomicBoolean();
                var result = StructureFiles.exchange(game, session.link(), args, () -> {
                    check(!entered.getAndSet(true), "Invalid block entity entered upload: " + id);
                    return true;
                });
                check(result.isDone(), "Invalid block entity reached asynchronous upload: " + id);
                InvalidBlueprintIds.requireRefusal(result.join(), id);
                checkEmptyDestination(client, destination);
            } finally {
                Files.delete(file);
            }
        }
    }

    private static void checkEmptyDestination(Minecraft client, BlockBox destination) {
        var server = client.getSingleplayerServer();
        server.submit(() -> {
            var level = server.overworld();
            for (var at : BlockPos.betweenClosed(destination.min(), destination.max())) {
                var chunk = level.getChunkSource().getChunkNow(at.getX() >> 4, at.getZ() >> 4);
                check(chunk != null && chunk.getBlockState(at).isAir() && !chunk.getBlockEntities().containsKey(at),
                        "Expected unchanged empty blueprint destination at " + at);
            }
        }).orTimeout(5, TimeUnit.SECONDS).join();
    }

    private static CompoundTag stack(int slot, String id, int count) {
        var tag = new CompoundTag();
        tag.putByte("Slot", (byte) slot);
        tag.putString("id", id);
        tag.putInt("count", count);
        return tag;
    }

    private static ListTag items(CompoundTag... stacks) {
        var items = new ListTag();
        items.addAll(List.of(stacks));
        return items;
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private record Container(int state, String id, ListTag items) {
    }
}
