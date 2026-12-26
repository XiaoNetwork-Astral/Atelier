package me.bluefunny.atelier.test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Base64;
import java.util.concurrent.CompletableFuture;

import com.google.gson.JsonObject;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;

import me.bluefunny.atelier.edit.Structures;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.survey.WorldSurvey;

public final class StructuresTest {
    private StructuresTest() {
    }

    public static void run(ServerPlayer player) {
        var level = player.level();
        var stair = new BlockPos(10, 116, 2);
        var chest = stair.east();
        var target = new BlockPos(10, 116, 6);
        var oldStair = level.getBlockState(stair);
        var oldChest = level.getBlockState(chest);
        require(oldStair.isAir() && oldChest.isAir(), "Structure fixture must start empty");

        try {
            level.setBlock(stair, Blocks.OAK_STAIRS.defaultBlockState().setValue(StairBlock.FACING, Direction.EAST), 2);
            level.setBlock(chest, Blocks.CHEST.defaultBlockState(), 2);
            ((ChestBlockEntity) level.getBlockEntity(chest)).setItem(0, new ItemStack(Items.DIAMOND, 3));
            var args = new JsonObject();
            args.add("from", Values.point(stair));
            args.add("to", Values.point(chest));
            args.addProperty("preview", true);
            var preview = completed(Structures.export(player, args));
            require(preview.get("ready").getAsBoolean() && !preview.has("data"), "Preview must not return data");
            require(preview.get("blockEntityContentsOmitted").getAsInt() == 1
                    && preview.getAsJsonObject("omittedBlockEntityTypes").get("minecraft:chest").getAsInt() == 1,
                    "Preview must report omitted block entity types");
            args.remove("preview");
            var without = completed(Structures.export(player, args));
            require(preview.get("compressedBytes").getAsLong() == Base64.getDecoder().decode(
                    without.get("data").getAsString()).length, "Preview size differs from export");

            var large = new JsonObject();
            large.add("from", Values.point(stair));
            large.add("to", Values.point(stair.offset(32768, 0, 0)));
            large.addProperty("preview", true);
            var parts = completed(Structures.export(player, large));
            require(!parts.get("ready").getAsBoolean() && parts.getAsJsonArray("suggestedParts").size() == 2,
                    "Oversized preview must suggest two explicit parts");
            var suggestions = parts.getAsJsonArray("suggestedParts");
            var first = Values.box(suggestions.get(0).getAsJsonObject());
            var second = Values.box(suggestions.get(1).getAsJsonObject());
            require(first.min().equals(stair) && second.max().equals(stair.offset(32768, 0, 0))
                    && first.max().east().equals(second.min()), "Suggested slices must cover the requested range once");
            require(without.get("blockEntityContentsOmitted").getAsInt() == 1, "Omission must be reported");

            var importArgs = new JsonObject();
            importArgs.add("data", without.get("data"));
            importArgs.add("at", Values.point(target));
            var plan = Structures.importPlan(player, importArgs);
            var view = completed(WorldSurvey.read(player, plan.bounds(), false));
            var edits = plan.prepare(player, view).edits();
            require(edits.stream().anyMatch(edit -> edit.pos().equals(target)
                    && edit.target().state().getValue(StairBlock.FACING) == Direction.EAST), "Stair facing lost");
            require(edits.stream().anyMatch(edit -> edit.pos().equals(target.east())
                    && edit.target().data() == null), "Contents must be omitted by default");
            var nbt = NbtIo.readCompressed(new ByteArrayInputStream(Base64.getDecoder().decode(
                    without.get("data").getAsString())), NbtAccounter.create(16 * 1024 * 1024));
            var template = new StructureTemplate();
            template.load(level.registryAccess().lookupOrThrow(Registries.BLOCK), nbt);
            require(template.getSize().getX() == 2, "Vanilla template must load");
            args.addProperty("contents", true);

            var with = completed(Structures.export(player, args));
            importArgs.add("data", with.get("data"));
            importArgs.addProperty("contents", true);
            var withPlan = Structures.importPlan(player, importArgs);
            var withView = completed(WorldSurvey.read(player, withPlan.bounds(), false));
            require(withPlan.prepare(player, withView).edits().stream()
                    .anyMatch(edit -> edit.pos().equals(target.east()) && edit.target().data() != null
                            && edit.target().data().contains("Items")),
                    "Chest items lost");
            var malicious = nbt.copy();
            malicious.getListOrEmpty("palette").getCompoundOrEmpty(0).putString("Name", "minecraft:does_not_exist");
            importArgs.addProperty("data", encode(malicious));
            rejects(() -> Structures.importPlan(player, importArgs));
            malicious = nbt.copy();
            malicious.getListOrEmpty("size").set(0, IntTag.valueOf(Integer.MAX_VALUE));
            importArgs.addProperty("data", encode(malicious));
            rejects(() -> Structures.importPlan(player, importArgs));
        } catch (IOException e) {
            throw new AssertionError(e);
        } finally {
            level.setBlock(stair, oldStair, 2);
            level.setBlock(chest, oldChest, 2);
        }
    }

    private static String encode(CompoundTag tag) throws IOException {
        var bytes = new ByteArrayOutputStream();
        NbtIo.writeCompressed(tag, bytes);
        return Base64.getEncoder().encodeToString(bytes.toByteArray());
    }

    private static <T> T completed(CompletableFuture<T> future) {
        require(future.isDone(), "Fixture chunks must be loaded");
        return future.join();
    }

    private static void rejects(Runnable action) {
        try {
            action.run();
        } catch (IllegalArgumentException expected) {
            return;
        }

        throw new AssertionError("Expected structure rejection");
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
