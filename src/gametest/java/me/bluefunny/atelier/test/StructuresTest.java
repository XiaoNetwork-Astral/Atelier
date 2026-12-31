package me.bluefunny.atelier.test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Base64;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

import com.google.gson.JsonObject;

import net.fabricmc.fabric.api.util.TriState;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.entity.BarrelBlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;

import me.lucko.fabric.api.permissions.v0.PermissionCheckEvent;

import me.bluefunny.atelier.edit.StructureUploads;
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
            var container = (ChestBlockEntity) level.getBlockEntity(chest);
            var label = Component.literal("Jigsaw command_block click_event").withStyle(ChatFormatting.GOLD);
            var diamond = new ItemStack(Items.DIAMOND, 3);
            diamond.set(DataComponents.CUSTOM_NAME, label);
            container.setItem(0, diamond);
            var args = new JsonObject();
            args.add("from", Values.point(stair));
            args.add("to", Values.point(chest));
            args.addProperty("preview", true);
            var preview = completed(Structures.export(player, args));
            require(preview.get("ready").getAsBoolean() && !preview.has("data"), "Preview must not return data");
            require(preview.get("blockEntityContentsOmitted").getAsInt() == 1
                    && preview.getAsJsonObject("omittedBlockEntityTypes").get("minecraft:chest").getAsInt() == 1,
                    "Preview must report omitted block entity types");
            args.addProperty("format", "schematic");
            var legacy = completed(Structures.export(player, args));
            String facing = BlockStateParser.serialize(level.getBlockState(stair));
            require(legacy.getAsJsonObject("palette").get(facing).getAsInt() == 1,
                    "Legacy preflight must report used states with orientation");
            args.remove("format");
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
            require(without.get("blockEntityContentsOmitted").getAsInt() == 1
                    && without.getAsJsonObject("omittedBlockEntityTypes").equals(
                            preview.getAsJsonObject("omittedBlockEntityTypes")),
                    "Omission must be reported");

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
            rejects(() -> Structures.importPlan(player, importArgs));
            importArgs.addProperty("contents", true);
            var withPlan = Structures.importPlan(player, importArgs);
            var withView = completed(WorldSurvey.read(player, withPlan.bounds(), false));
            var targetData = withPlan.prepare(player, withView).edits().stream()
                    .filter(edit -> edit.pos().equals(target.east())).findFirst().orElseThrow().target().data();
            var sourceItems = container.saveWithoutMetadata(level.registryAccess()).getListOrEmpty("Items");
            require(targetData != null && !sourceItems.isEmpty()
                    && targetData.getListOrEmpty("Items").equals(sourceItems),
                    "Chest items or ordinary label text were not preserved");

            var unused = nbt.copy();
            var palette = unused.getListOrEmpty("palette");
            palette.add(NbtUtils.writeBlockState(Blocks.JIGSAW.defaultBlockState()));
            var unknown = new CompoundTag();
            unknown.putString("Name", "minecraft:does_not_exist");
            palette.add(unknown);
            importArgs.addProperty("data", encode(unused));
            var unusedPlan = Structures.importPlan(player, importArgs);
            var unusedEdits = unusedPlan.prepare(player, view).edits();
            require(unusedPlan.importAccess() == Structures.ImportAccess.BLOCKS
                    && unusedEdits.size() == edits.size()
                    && edits.stream().allMatch(expected -> unusedEdits.stream().anyMatch(
                            edit -> edit.pos().equals(expected.pos()) && edit.target().equals(expected.target()))),
                    "Unused palette entries or content option changed the plan without carried contents");

            var restricted = nbt.copy();
            restricted.getListOrEmpty("palette").set(0, NbtUtils.writeBlockState(Blocks.JIGSAW.defaultBlockState()));
            importArgs.addProperty("data", encode(restricted));
            rejects(() -> Structures.importPlan(player, importArgs));
            var malicious = nbt.copy();
            malicious.getListOrEmpty("palette").getCompoundOrEmpty(0).putString("Name", "minecraft:does_not_exist");
            importArgs.addProperty("data", encode(malicious));
            rejects(() -> Structures.importPlan(player, importArgs));
            malicious = nbt.copy();
            malicious.getListOrEmpty("size").set(0, IntTag.valueOf(Integer.MAX_VALUE));
            importArgs.addProperty("data", encode(malicious));
            rejects(() -> Structures.importPlan(player, importArgs));

            var ordinaryEntities = nbt.copy();
            ordinaryEntities.getListOrEmpty("entities").add(new CompoundTag());
            importArgs.addProperty("data", encode(ordinaryEntities));
            rejects(() -> Structures.importPlan(player, importArgs));
            var version = nbt.copy();
            version.putInt("DataVersion", Structures.currentVersion() - 1);
            importArgs.addProperty("data", encode(version));
            rejects(() -> Structures.importPlan(player, importArgs));
            verifyUpload(player, target, without.get("data").getAsString(), encode(ordinaryEntities));
            verifyUploadAccess(player, target, with.get("data").getAsString(), without.get("data").getAsString());

            var interactive = new ItemStack(Items.DIAMOND, 3);
            var action = label.copy().withStyle(style -> style.withClickEvent(new ClickEvent.RunCommand("/say test")));
            interactive.set(DataComponents.CUSTOM_NAME, action);
            container.setItem(0, interactive);
            args.addProperty("preview", true);
            var rejectedPreview = completed(Structures.export(player, args));
            args.remove("preview");
            var rejectedExport = completed(Structures.export(player, args));
            require(!rejectedPreview.get("ready").getAsBoolean() && !rejectedPreview.has("suggestedParts")
                    && !rejectedExport.has("data") && rejectedExport.has("error")
                    && rejectedPreview.get("blocks").getAsInt() == 2
                    && rejectedPreview.getAsJsonObject("unsupportedBlockEntityTypes")
                            .equals(rejectedExport.getAsJsonObject("unsupportedBlockEntityTypes"))
                    && rejectedPreview.getAsJsonObject("unsupportedBlockEntityTypes").get("minecraft:chest")
                            .getAsInt() == 1
                    && rejectedExport.get("reason").getAsString().contains(chest.toShortString())
                    && container.getItem(0).get(DataComponents.CUSTOM_NAME).equals(action),
                    "Behavior-bearing text must block transfer with a diagnostic and keep the inventory intact");
            var interactiveImport = nbt.copy();
            interactiveImport.getListOrEmpty("blocks").getCompoundOrEmpty(1)
                    .put("nbt", container.saveWithoutMetadata(level.registryAccess()));
            importArgs.addProperty("data", encode(interactiveImport));
            rejects(() -> Structures.importPlan(player, importArgs));

            verifySplit(player, args, stair, chest, container);
            level.removeBlockEntity(chest);
            args.remove("contents");
            args.addProperty("preview", true);
            var missing = completed(Structures.export(player, args));
            require(!missing.get("ready").getAsBoolean()
                    && missing.get("reason").getAsString().contains(chest.toShortString())
                    && missing.getAsJsonObject("unsupportedBlockEntityTypes").get("minecraft:chest").getAsInt() == 1,
                    "A genuinely missing container must not be treated as a legal entity-free block");
        } catch (IOException e) {
            throw new AssertionError(e);
        } finally {
            level.setBlock(stair, oldStair, 2);
            level.setBlock(chest, oldChest, 2);
        }
    }

    private static void verifyUpload(ServerPlayer player, BlockPos target, String valid, String invalid) {
        var transfer = new StructureUploads();
        var page = new JsonObject();
        page.addProperty("request", UUID.randomUUID().toString());
        page.addProperty("conversation", UUID.randomUUID().toString());
        page.add("at", Values.point(target));
        page.add("partAt", Values.point(target));
        page.addProperty("partIndex", 0);
        page.addProperty("data", valid);
        require(transfer.receive(player, page, page.deepCopy()) == null, "An incomplete transfer produced a draft");
        page.add("partAt", Values.point(target.south()));
        page.addProperty("partIndex", 1);
        page.addProperty("lastPart", true);
        page.addProperty("data", invalid);
        rejectsUpload("structure_bad_part", () -> transfer.receive(player, page, page.deepCopy()));
        page.addProperty("data", valid);
        rejectsUpload("structure_bad_part", () -> transfer.receive(player, page, page.deepCopy()));
        require(player.level().getBlockState(target).isAir() && player.level().getBlockState(target.east()).isAir(),
                "Rejected multipart transfer touched the world");

        var uploads = new StructureUploads();
        var occupied = new JsonObject[4];
        for (int i = 0; i < occupied.length; i++) {
            occupied[i] = uploadPage(page, 0, false);
            require(uploads.receive(player, occupied[i], occupied[i].deepCopy()) == null,
                    "An open upload must not submit a plan");
        }
        var waiting = uploadPage(page, 0, false);
        rejectsUpload("structure_busy", () -> uploads.receive(player, waiting, waiting.deepCopy()));
        var single = uploadPage(page, 0, true);
        require(uploads.receive(player, single, single.deepCopy()) != null,
                "A complete page does not occupy an upload slot");
        var overflow = uploadPage(page, 0, true);
        overflow.add("partAt", Values.point(new BlockPos(Integer.MAX_VALUE, target.getY(), target.getZ())));
        rejectsUpload("structure_bad_part", () -> uploads.receive(player, overflow, overflow.deepCopy()));
        uploads.stop(occupied[0].get("conversation").getAsString());
        var cancelled = lastPage(occupied[0], target);
        rejectsUpload("structure_cancelled", () -> uploads.receive(player, cancelled, cancelled.deepCopy()));
        cancelled.add("conversation", occupied[1].get("conversation"));
        rejectsUpload("structure_unknown", () -> uploads.receive(player, cancelled, cancelled.deepCopy()));
        var other = lastPage(occupied[1], target);
        require(uploads.receive(player, other, other.deepCopy()) != null, "Stop cancelled another conversation");
        require(uploads.receive(player, waiting, waiting.deepCopy()) == null, "A freed slot was not reusable");

        long now = player.level().getGameTime();
        uploads.expire(now + 1199);
        var current = lastPage(occupied[2], target);
        require(uploads.receive(player, current, current.deepCopy()) != null, "Upload expired before its idle limit");
        uploads.expire(now + 1200);
        var expired = lastPage(occupied[3], target);
        rejectsUpload("structure_expired", () -> uploads.receive(player, expired, expired.deepCopy()));
        var unknown = uploadPage(expired, 1, true);
        rejectsUpload("structure_unknown", () -> uploads.receive(player, unknown, unknown.deepCopy()));
        require(uploads.receive(player, occupied[3], occupied[3].deepCopy()) == null,
                "An expired upload marker blocked a fresh first page");
        require(uploads.receive(player, expired, expired.deepCopy()) != null,
                "The restarted transfer did not accept its final page");
    }

    private static void verifyUploadAccess(ServerPlayer player, BlockPos target, String rich, String plain) {
        var permission = new AtomicReference<TriState>();
        PermissionCheckEvent.EVENT.register((source, node) -> {
            if (!node.equals("atelier.structure.contents") || !(source instanceof CommandSourceStack stack)
                    || stack.getEntity() != player) {
                return TriState.DEFAULT;
            }
            var status = permission.get();
            if (status == TriState.DEFAULT) {
                throw new IllegalStateException("Structure contents fixture unavailable");
            }
            return status == null ? TriState.DEFAULT : status;
        });
        var uploads = new StructureUploads();
        var first = new JsonObject();
        first.addProperty("request", UUID.randomUUID().toString());
        first.addProperty("conversation", UUID.randomUUID().toString());
        first.add("at", Values.point(target));
        first.add("partAt", Values.point(target));
        first.addProperty("partIndex", 0);
        first.addProperty("contents", true);
        first.addProperty("data", rich);
        var last = lastPage(first, target.south());
        last.addProperty("data", plain);
        try {
            require(uploads.receive(player, first, first.deepCopy()) == null, "First page staged prematurely");
            permission.set(TriState.DEFAULT);
            uploads.recheck(player);
            try {
                uploads.receive(player, last, last.deepCopy());
                throw new AssertionError("A plain final page bypassed an unavailable carried-contents permission");
            } catch (Structures.AccessFailure unavailable) {
                require(unavailable.code().equals("access_pending"), unavailable.getMessage());
            }

            permission.set(null);
            var plan = uploads.receive(player, last, last.deepCopy());
            require(plan != null && plan.prepare(player, completed(WorldSurvey.read(player, plan.bounds(), false)))
                    .edits().stream()
                    .anyMatch(edit -> edit.pos().equals(target.east()) && edit.target().data() != null),
                    "Original contents page did not survive a provider outage");

            require(uploads.receive(player, first, first.deepCopy()) == null, "Could not start another import");
            permission.set(TriState.FALSE);
            uploads.recheck(player);
            permission.set(null);
            rejectsUpload("structure_failed", () -> uploads.receive(player, last, last.deepCopy()));
            require(player.level().getBlockState(target).isAir() && player.level().getBlockState(target.east()).isAir(),
                    "A suspended or revoked upload changed its destination");
        } finally {
            permission.set(null);
        }
    }

    private static JsonObject uploadPage(JsonObject source, int index, boolean last) {
        var page = source.deepCopy();
        page.addProperty("request", UUID.randomUUID().toString());
        page.addProperty("conversation", UUID.randomUUID().toString());
        page.addProperty("partIndex", index);
        page.addProperty("lastPart", last);
        return page;
    }

    private static JsonObject lastPage(JsonObject first, BlockPos target) {
        var page = first.deepCopy();
        page.addProperty("partIndex", 1);
        page.addProperty("lastPart", true);
        page.add("partAt", Values.point(target));
        return page;
    }

    private static void rejectsUpload(String code, Runnable receive) {
        try {
            receive.run();
        } catch (StructureUploads.Rejected expected) {
            require(code.equals(expected.code()), "Expected " + code + " but got " + expected.code());
            return;
        }
        throw new AssertionError("Expected upload rejection " + code);
    }

    private static void verifySplit(ServerPlayer player, JsonObject args, BlockPos stair, BlockPos chest,
            ChestBlockEntity container) {
        var level = player.level();
        level.setBlock(stair, Blocks.BARREL.defaultBlockState(), 2);
        var barrel = (BarrelBlockEntity) level.getBlockEntity(stair);
        var random = new Random(79);
        for (int slot = 0; slot < 2; slot++) {
            barrel.setItem(slot, namedItem(random));
            container.setItem(slot, namedItem(random));
        }

        args.addProperty("preview", true);
        var preview = completed(Structures.export(player, args));
        var parts = preview.getAsJsonArray("suggestedParts");
        require(!preview.get("ready").getAsBoolean() && parts.size() == 2, "Preflight did not split compressed data");
        args.remove("preview");
        var export = completed(Structures.export(player, args));
        require(!export.has("data") && parts.equals(export.getAsJsonArray("suggestedParts")),
                "Preview and export disagree on transport splitting");
        for (var part : parts) {
            var area = Values.box(part.getAsJsonObject());
            require(area.min().equals(area.max()) && (area.min().equals(stair) || area.min().equals(chest)),
                    "Suggested part does not match a source cell");
            var request = part.getAsJsonObject().deepCopy();
            request.addProperty("contents", true);
            require(completed(Structures.export(player, request)).has("data"), "Split page is not transferable");
        }
    }

    private static ItemStack namedItem(Random random) {
        byte[] bytes = new byte[40_000];
        random.nextBytes(bytes);
        var item = new ItemStack(Items.DIAMOND);
        item.set(DataComponents.CUSTOM_NAME, Component.literal(Base64.getEncoder().encodeToString(bytes)));
        return item;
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
