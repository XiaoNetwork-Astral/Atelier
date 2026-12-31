package me.bluefunny.atelier.client;

import java.io.IOException;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.moulberry.axiom.clipboard.Clipboard;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestServerContext;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.world.Container;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BarrelBlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;

import me.bluefunny.atelier.protocol.Values;

public final class ArchiveTest {
    private static void check(boolean ok, Object message) {
        if (!ok) {
            throw new AssertionError(message);
        }
    }

    public static void run(ClientGameTestContext ctx, TestServerContext server) {
        var min = new BlockPos(-17, 120, -16);
        var max = min.offset(39, 17, 47);
        var barrel = min.offset(18, 5, 19);
        var empty = min.offset(32, 10, 31);
        var cells = List.of(min, min.east(), barrel, empty, max);
        server.runOnServer(game -> {
            var level = game.overworld();
            for (var cell : cells) {
                check(level.isEmptyBlock(cell) && level.isEmptyBlock(cell.above(50)), "Occupied fixture: " + cell);
            }
        });
        try {
            server.runOnServer(game -> {
                var level = game.overworld();
                level.setBlock(min, Blocks.CHEST.defaultBlockState(), 2);
                var chest = (ChestBlockEntity) level.getBlockEntity(min);
                chest.setItem(0, new ItemStack(Items.DIAMOND, 3));
                chest.setItem(17, new ItemStack(Items.IRON_INGOT, 7));
                level.setBlock(barrel, Blocks.BARREL.defaultBlockState(), 2);
                var marked = new ItemStack(Items.GOLD_INGOT, 5);
                marked.set(DataComponents.ENCHANTMENT_GLINT_OVERRIDE, true);
                ((BarrelBlockEntity) level.getBlockEntity(barrel)).setItem(8, marked);
                level.setBlock(empty, Blocks.CHEST.defaultBlockState(), 2);
                level.setBlock(max, Blocks.EMERALD_BLOCK.defaultBlockState(), 2);
                level.setBlock(min.east(), Blocks.GLASS.defaultBlockState(), 2);
            });
            roundTrip(ctx, server, min, max, barrel, empty, cells);
        } finally {
            try {
                ctx.runOnClient(game -> AtelierClient.session().disconnect());
            } finally {
                server.runOnServer(game -> {
                    var level = game.overworld();
                    for (var cell : cells) {
                        for (var pos : List.of(cell, cell.above(50))) {
                            if (level.getBlockEntity(pos) instanceof Container container) {
                                container.clearContent();
                            }
                            level.setBlock(pos, Blocks.AIR.defaultBlockState(), 2);
                        }
                    }
                });
            }
        }
    }

    private static void roundTrip(ClientGameTestContext ctx, TestServerContext server, BlockPos min, BlockPos max,
            BlockPos barrel, BlockPos empty, List<BlockPos> cells) {
        var session = AtelierClient.session();
        var model = new StageTest.Model();
        var clipboard = ctx.computeOnClient(game -> {
            session.connectApi(model);
            session.anchors().clear();
            session.anchors().add(min.above(50));
            session.anchors().extend(max.above(50));
            return Clipboard.INSTANCE.getClipboard();
        });
        ctx.waitFor(game -> session.link().idle(), 100);

        for (String format : List.of("bp", "schem")) {
            var name = "测试 结构 " + UUID.randomUUID();
            var args = new JsonObject();
            args.addProperty("name", name);
            args.addProperty("format", format);
            var archive = ctx.computeOnClient(game -> AxiomArchive.resolve(game.gameDirectory.toPath(), args, true));
            check(Files.notExists(archive.file()), archive);

            try {
                ctx.runOnClient(game -> check(session.send("export"), "Unable to start archive turn"));
                ctx.waitFor(game -> session.busy() && model.response != null && !model.response.isDone(), 120);
                String common = "'name':'" + name + "','format':'" + format + "'";
                String export = "{'op':'export'," + common
                        + ",'from':[-17,120,-16],'to':[22,137,31],'options':{'contents':true";
                var preview = ConversationTest.tool(ctx, session, "structure", export + ",'preview':true}}");
                check(!preview.has("isError") && preview.toString().contains("34560")
                        && Files.notExists(archive.file()), preview);
                var output = ConversationTest.tool(ctx, session, "structure", export + "}}");
                check(!output.has("isError") && Files.isRegularFile(archive.file()), output);

                var bytes = Files.readAllBytes(archive.file());
                ctx.runOnClient(game -> {
                    var data = archive.read();
                    var lo = data.region().min();
                    check(data.region().count() == 34_560 && data.entities().size() == 3,
                            "Native round trip lost blocks or block entities: " + format);
                    check(data.region().getBlockState(lo).is(Blocks.CHEST)
                            && data.region().getBlockState(lo.east()).is(Blocks.GLASS)
                            && data.region().getBlockState(lo.offset(18, 5, 19)).is(Blocks.BARREL)
                            && data.region().getBlockState(lo.offset(32, 10, 31)).is(Blocks.CHEST)
                            && data.region().getBlockState(lo.offset(39, 17, 47)).is(Blocks.EMERALD_BLOCK), format);
                    checkItems(data, lo, stack(0, "minecraft:diamond", 3), stack(17, "minecraft:iron_ingot", 7));
                    var marked = stack(8, "minecraft:gold_ingot", 5);
                    var components = new CompoundTag();
                    components.putBoolean("minecraft:enchantment_glint_override", true);
                    marked.put("components", components);
                    checkItems(data, lo.offset(18, 5, 19), marked);
                    checkItems(data, lo.offset(32, 10, 31));
                    check(Clipboard.INSTANCE.getClipboard() == clipboard, "Export replaced player clipboard");

                    var bad = args.deepCopy();
                    bad.addProperty("name", "../bad");
                    try {
                        AxiomArchive.resolve(game.gameDirectory.toPath(), bad, true);
                        throw new AssertionError("Directory traversal accepted");
                    } catch (IllegalArgumentException expected) {
                    }
                });

                ctx.runOnClient(game -> {
                    try {
                        session.invoke("atelier_structure", JsonParser.parseString(export + "}}").getAsJsonObject());
                        throw new AssertionError("Duplicate export was not refused");
                    } catch (IllegalArgumentException expected) {
                        check("Structure already exists. Use another name.".equals(expected.getMessage()), expected);
                    }
                });

                check(Arrays.equals(bytes, Files.readAllBytes(archive.file())), "Existing export replaced");
                if (format.equals("bp")) {
                    ConversationTest.claim(ctx, session, session.anchors().lastId());
                    rejectInvalidIds(ctx, server, session, bytes, min.above(50), cells);
                    var result = ConversationTest.tool(ctx, session, "structure",
                            "{'op':'import'," + common + ",'at':[-17,170,-16],'options':{'contents':true,'air':true}}");
                    check(!result.has("isError"), result);
                    var receipt = ConversationTest.tool(ctx, session, "action", "{'op':'present'}");
                    check(!receipt.has("isError"), receipt);
                    ctx.runOnClient(game -> model.done());
                    ctx.waitFor(game -> session.design().canApprove(), 120);
                    server.runOnServer(game -> {
                        for (var cell : cells) {
                            check(game.overworld().isEmptyBlock(cell.above(50)), "Modified world before approval");
                        }
                    });
                    ctx.runOnClient(game -> session.design().approve());
                    ctx.waitFor(game -> !session.anchors().hasLocks()
                            && game.level.getBlockState(max.above(50)).is(Blocks.EMERALD_BLOCK), 240);
                    server.runOnServer(game -> {
                        var level = game.overworld();
                        var chest = (ChestBlockEntity) level.getBlockEntity(min.above(50));
                        check(chest != null && chest.getItem(0).is(Items.DIAMOND) && chest.getItem(0).getCount() == 3
                                && chest.getItem(17).is(Items.IRON_INGOT) && chest.getItem(17).getCount() == 7,
                                "Imported chest inventory differs");
                        var loaded = (BarrelBlockEntity) level.getBlockEntity(barrel.above(50));
                        check(loaded != null, "Imported barrel is missing");
                        var marked = loaded.getItem(8);
                        check(marked.is(Items.GOLD_INGOT) && marked.getCount() == 5
                                && Boolean.TRUE.equals(marked.get(DataComponents.ENCHANTMENT_GLINT_OVERRIDE)),
                                "Imported barrel inventory or item component differs");
                        var blank = (ChestBlockEntity) level.getBlockEntity(empty.above(50));
                        check(blank != null && blank.isEmpty(), "Imported empty chest differs");
                        checkUnusedSlots(chest, 0, 17);
                        checkUnusedSlots(loaded, 8, -1);
                    });
                } else {
                    ctx.runOnClient(game -> model.done());
                }

                ctx.waitFor(game -> !session.busy(), 100);
            } catch (IOException failure) {
                throw new AssertionError(failure);
            } finally {
                try {
                    Files.deleteIfExists(archive.file());
                } catch (IOException failure) {
                    throw new AssertionError(failure);
                }
            }
        }
    }

    private static void rejectInvalidIds(ClientGameTestContext ctx, TestServerContext server, AtelierSession session,
            byte[] blueprint, BlockPos target, List<BlockPos> cells) throws IOException {
        var cargo = new ListTag();
        cargo.add(stack(0, "minecraft:diamond", 3));
        cargo.add(stack(17, "minecraft:iron_ingot", 7));
        for (String id : InvalidBlueprintIds.IDS) {
            var args = new JsonObject();
            args.addProperty("op", "import");
            args.addProperty("format", "bp");
            args.addProperty("name", "invalid-entity-" + UUID.randomUUID());
            args.add("at", Values.point(target));
            var options = new JsonObject();
            options.addProperty("contents", true);
            options.addProperty("air", true);
            args.add("options", options);

            byte[] damaged = InvalidBlueprintIds.withChestId(blueprint, cargo, id);
            var file = ctx
                    .computeOnClient(game -> AxiomArchive.resolve(game.gameDirectory.toPath(), args, false).file());
            Files.createFile(file);
            try {
                Files.write(file, damaged);
                ctx.runOnClient(game -> {
                    var future = session.invoke("atelier_structure", args);
                    check(future.isDone(), "Invalid block entity reached asynchronous upload: " + id);
                    var envelope = future.join();
                    check(envelope.has("isError") && envelope.get("isError").getAsBoolean(), envelope);
                    var text = envelope.getAsJsonArray("content").get(0).getAsJsonObject().get("text").getAsString();
                    InvalidBlueprintIds.requireRefusal(JsonParser.parseString(text).getAsJsonObject(), id);
                });
                server.runOnServer(game -> {
                    var level = game.overworld();
                    for (var cell : cells) {
                        var at = cell.above(50);
                        check(level.isEmptyBlock(at) && level.getBlockEntity(at) == null,
                                "Rejected blueprint changed the world at " + at + ": " + id);
                    }
                });
            } finally {
                Files.delete(file);
            }
        }
    }

    private static CompoundTag stack(int slot, String id, int count) {
        var item = new CompoundTag();
        item.putByte("Slot", (byte) slot);
        item.putString("id", id);
        item.putInt("count", count);
        return item;
    }

    private static void checkItems(StructureClipboard data, BlockPos pos, CompoundTag... expected) {
        var entity = data.entities().get(pos.asLong());
        check(entity != null, "Missing block entity at " + pos);
        var items = new ListTag();
        items.addAll(List.of(expected));
        check(StructureClipboard.decompress(entity).getListOrEmpty("Items").equals(items),
                "Inventory differs at " + pos);
    }

    private static void checkUnusedSlots(Container container, int first, int second) {
        for (int slot = 0; slot < container.getContainerSize(); slot++) {
            if (slot != first && slot != second) {
                check(container.getItem(slot).isEmpty(), "Unexpected item in slot " + slot);
            }
        }
    }
}
