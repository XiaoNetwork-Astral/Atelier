package me.bluefunny.atelier.client;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.moulberry.axiom.clipboard.Clipboard;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestServerContext;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.SnowLayerBlock;
import net.minecraft.world.level.block.state.BlockState;

import me.bluefunny.atelier.axiom.AxiomTool;
import me.bluefunny.atelier.client.axiom.EditorChecks;
import me.bluefunny.atelier.protocol.Values;

/** Exercise each editor operation through the model and the real player-approval and undo paths. */
public final class EditorWriteTest {
    private static final BlockPos CENTER = new BlockPos(0, 120, 0);

    private EditorWriteTest() {
    }

    public static void run(ClientGameTestContext ctx, TestServerContext server, String workflow) {
        var session = AtelierClient.session();
        var model = new StageTest.Model();
        var original = ctx.computeOnClient(c -> {
            session.connectApi(model);
            session.anchors().clear();
            session.anchors().add(CENTER.offset(-10, -8, -10));
            session.anchors().extend(CENTER.offset(11, 13, 11));
            return Clipboard.INSTANCE.getClipboard();
        });
        var selected = workflow.equals("editor")
                ? List.<AxiomTool>of()
                : Arrays.stream(workflow.substring("editor:".length()).split(",")).map(AxiomTool::find)
                        .toList();
        int tested = 0;

        try {
            for (var tool : AxiomTool.values()) {
                // The biome pair needs aligned bounds and is covered by NativeToolTest.
                if (!tool.edit() || tool == AxiomTool.SET_BIOME || tool == AxiomTool.BIOME_PAINTER
                        || !selected.isEmpty() && !selected.contains(tool)) {
                    continue;
                }
                System.out.println("Live editor starting " + tool);
                check(ctx, server, session, model, tool);
                require(ctx.computeOnClient(c -> Clipboard.INSTANCE.getClipboard() == original),
                        "Clipboard changed " + tool);
                tested++;
            }

            require(tested > 0, "No live editor case selected");
            System.out.println("Live editor approval, application and rewind passed for " + tested + " tools");
        } finally {
            ctx.runOnClient(c -> session.disconnect());
        }
    }

    private static void check(ClientGameTestContext ctx, TestServerContext server, AtelierSession session,
            StageTest.Model model, AxiomTool tool) {
        var args = EditorChecks.example(tool);
        var area = Values.box(args);
        server.runOnServer(game -> {
            var level = game.overworld();
            for (var p : area) {
                var block = p.getX() > 1 ? Blocks.GRANITE : Blocks.STONE;
                var inside = Math.abs(p.getX()) <= 5 && Math.abs(p.getZ()) <= 5 && p.getY() >= 117 && p.getY() <= 120;
                level.setBlock(p, (inside ? block : Blocks.AIR).defaultBlockState(), 18);
            }

            level.setBlock(CENTER.north(), Blocks.AIR.defaultBlockState(), 18);
            level.setBlock(CENTER.above().east(), Blocks.STONE.defaultBlockState(), 18);
            level.setBlock(CENTER.above(4).west(), Blocks.STONE.defaultBlockState(), 18);
            var special = CENTER.east(4).above();
            switch (tool) {
                case DRAIN, WATERLOG -> {
                    for (var side : Direction.Plane.HORIZONTAL) {
                        level.setBlock(special.relative(side), Blocks.GLASS.defaultBlockState(), 18);
                    }

                    level.setBlock(special,
                            (tool == AxiomTool.DRAIN ? Blocks.WATER : Blocks.OAK_SLAB).defaultBlockState(), 18);
                }
                case SMOOTH_SNOW ->
                    level.setBlock(special, Blocks.SNOW.defaultBlockState().setValue(SnowLayerBlock.LAYERS, 6), 18);
                case UPDATE_BLOCKS -> {
                    level.setBlock(special, Blocks.OAK_FENCE.defaultBlockState(), 18);
                    level.setBlock(special.west(), Blocks.STONE.defaultBlockState(), 18);
                }

                default -> {
                }
            }
        });
        ctx.waitFor(c -> !session.busy() && !session.anchors().hasLocks() && session.link().idle(), 200);
        var before = server.computeOnServer(game -> snapshot(game.overworld(), area));
        ctx.runOnClient(c -> require(session.send(tool.id()), "Turn refused " + tool));
        ctx.waitFor(c -> session.busy() && model.response != null && !model.response.isDone(), 100);
        ConversationTest.claim(ctx, session, session.anchors().lastId());
        // The fixture resets the scene externally between runs, including clearing and re-placing solid cells.
        var read = ConversationTest.tool(ctx, session, "section",
                "{'from':[-5,117,-5],'to':[5,124,5],'source':'world'}");
        require(!read.has("isError"), read);
        var marker = new HistoryProbe(ctx);
        var scene = ctx.computeOnClient(c -> session.link().call("axiom_scene", args.deepCopy()));
        ctx.waitFor(c -> scene.isDone(), 160);
        require(!scene.join().has("error"), scene.join());
        var expected = ctx.computeOnClient(c -> EditorChecks.expected(scene.join(), tool, args.deepCopy()));
        var receipt = ConversationTest.tool(ctx, session, "axiom_edit", args.toString());
        require(!receipt.has("isError"), receipt);
        var proposal = ConversationTest.tool(ctx, session, "action", "{'op':'present'}");
        require(!proposal.has("isError"), proposal);
        ctx.runOnClient(c -> model.done());
        ctx.waitFor(c -> session.design().canApprove(), 200);
        server.runOnServer(game -> require(before.equals(snapshot(game.overworld(), area)), "Premature write " + tool));
        ctx.runOnClient(c -> session.design().approve());
        ctx.waitFor(c -> !session.design().hasDraft() && !session.anchors().hasLocks(), 1200);

        var actual = server.computeOnServer(game -> snapshot(game.overworld(), area));
        var after = new HashMap<>(before);
        expected.forEach((pos, image) -> after.put(pos, image.state()));
        verify(after, actual, "Apply " + tool);
        marker.rewind(expected.size());
        server.runOnServer(game -> verify(before, snapshot(game.overworld(), area), "Rewind " + tool));
        System.out.println("Live editor verified " + tool + " blocks=" + expected.size());
    }

    private static Map<BlockPos, BlockState> snapshot(ServerLevel level, BlockBox area) {
        var result = new HashMap<BlockPos, BlockState>();
        for (var p : area) {
            result.put(p.immutable(), level.getBlockState(p));
        }

        return result;
    }

    private static void verify(Map<BlockPos, BlockState> expected, Map<BlockPos, BlockState> actual, String task) {
        expected.forEach((pos, state) -> {
            if (state != actual.get(pos)) {
                throw new AssertionError(task + " at " + pos + " expected " + state + " found " + actual.get(pos));
            }
        });
    }

    private static void require(boolean value, Object message) {
        if (!value) {
            throw new AssertionError(message);
        }
    }
}
