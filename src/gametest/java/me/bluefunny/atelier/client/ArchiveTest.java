package me.bluefunny.atelier.client;

import java.io.IOException;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import com.google.gson.JsonObject;
import com.moulberry.axiom.clipboard.Clipboard;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestServerContext;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.ChestBlockEntity;

public final class ArchiveTest {
    private static void check(boolean ok, Object message) {
        if (!ok) {
            throw new AssertionError(message);
        }
    }

    public static void run(ClientGameTestContext ctx, TestServerContext server) {
        var session = AtelierClient.session();
        var model = new StageTest.Model();
        var min = new BlockPos(-17, 120, -16);
        var max = min.offset(39, 17, 47);
        server.runOnServer(game -> {
            var level = game.overworld();
            level.setBlock(min, Blocks.CHEST.defaultBlockState(), 2);
            ((ChestBlockEntity) level.getBlockEntity(min)).setItem(0, new ItemStack(Items.DIAMOND, 3));
            level.setBlock(max, Blocks.EMERALD_BLOCK.defaultBlockState(), 2);
            level.setBlock(min.east(), Blocks.GLASS.defaultBlockState(), 2);
        });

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
                    check(data.region().getBlockState(lo).is(Blocks.CHEST)
                            && data.region().getBlockState(lo.east()).is(Blocks.GLASS)
                            && data.region().getBlockState(lo.offset(39, 17, 47)).is(Blocks.EMERALD_BLOCK)
                            && data.entities().size() == 1,
                            "Native round trip failed " + format + " " + lo + " " + data.region().max() + " "
                                    + data.entities().size());
                    check(Clipboard.INSTANCE.getClipboard() == clipboard, "Export replaced player clipboard");

                    var bad = args.deepCopy();
                    bad.addProperty("name", "../bad");
                    try {
                        AxiomArchive.resolve(game.gameDirectory.toPath(), bad, true);
                        throw new AssertionError("Directory traversal accepted");
                    } catch (IllegalArgumentException expected) {
                    }
                });

                try {
                    var result = ConversationTest.tool(ctx, session, "structure", export + "}}");
                    check(result.has("isError"), result);
                } catch (RuntimeException expected) {
                    check(expected.toString().contains("already exists"), expected);
                }

                check(Arrays.equals(bytes, Files.readAllBytes(archive.file())), "Existing export replaced");
                if (format.equals("bp")) {
                    ConversationTest.claim(ctx, session, session.anchors().lastId());
                    var result = ConversationTest.tool(ctx, session, "structure",
                            "{'op':'import'," + common + ",'at':[-17,170,-16],'options':{'contents':true,'air':true}}");
                    check(!result.has("isError"), result);
                    var receipt = ConversationTest.tool(ctx, session, "action", "{'op':'present'}");
                    check(!receipt.has("isError"), receipt);
                    ctx.runOnClient(game -> model.done());
                    ctx.waitFor(game -> session.design().canApprove(), 120);
                    server.runOnServer(game -> check(game.overworld().isEmptyBlock(min.above(50)),
                            "Modified world before approval"));
                    ctx.runOnClient(game -> session.design().approve());
                    ctx.waitFor(game -> !session.anchors().hasLocks()
                            && game.level.getBlockState(max.above(50)).is(Blocks.EMERALD_BLOCK), 240);
                    server.runOnServer(game -> check(((ChestBlockEntity) game.overworld().getBlockEntity(min.above(50)))
                            .getItem(0).getCount() == 3, "Container data lost"));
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

        ctx.runOnClient(game -> session.disconnect());
    }
}
