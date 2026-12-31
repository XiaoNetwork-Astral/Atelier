package me.bluefunny.atelier.test;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestServerContext;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderEvents;
import net.minecraft.client.gui.Font;
import net.minecraft.commands.arguments.EntityAnchorArgument;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.WallSide;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.BlockNames;
import me.bluefunny.atelier.client.HistoryProbe;
import me.bluefunny.atelier.client.preview.PreviewMotionChecks;
import me.bluefunny.atelier.client.preview.PreviewRenderer;
import me.bluefunny.atelier.client.ui.RegionCoordinates;
import me.bluefunny.atelier.edit.ActionReport;
import me.bluefunny.atelier.edit.BlockImage;
import me.bluefunny.atelier.edit.BuildAction;
import me.bluefunny.atelier.edit.NativeBatch;
import me.bluefunny.atelier.edit.ObservedBlock;
import me.bluefunny.atelier.protocol.Values;

/** Exercises visible previews alongside server-side write and undo checks. */
final class PreviewTest {
    private static final Logger LOGGER = LoggerFactory.getLogger(PreviewTest.class);
    private static final BlockBox AREA = BlockBox.of(new BlockPos(-12, 151, -12), new BlockPos(15, 175, 24));
    private static final BlockPos KEEP = new BlockPos(3, 157, 4);
    private static final BlockPos REMOVAL_LOG = new BlockPos(2, 157, 4);
    private static final BlockPos REMOVAL_WALL = new BlockPos(4, 158, 4);
    private static final List<Integer> LAMP_COLUMNS = List.of(-9, -5, -1, 3);
    private static final int CELLS_PER_LAMP = 6;
    private static final int LAMP_CELLS = LAMP_COLUMNS.size() * CELLS_PER_LAMP;

    private record PlayerState(Vec3 pos, Vec3 velocity, float yaw, float pitch, boolean flying) {
    }

    private PreviewTest() {
    }

    static void materialize(ClientGameTestContext context, TestServerContext server) {
        context.runOnClient(client -> PreviewMotionChecks.run());
        server.runOnServer(game -> {
            var player = game.getPlayerList().getPlayers().getFirst();
            player.getAbilities().flying = true;
            player.onUpdateAbilities();
            player.teleportTo(.5, 156, -5.5);
            player.setDeltaMovement(Vec3.ZERO);
        });

        context.waitFor(mc -> mc.player.getY() > 155, 100);
        var session = AtelierClient.session();
        var renderer = context.computeOnClient(client -> WindowTest.renderer());
        try (var mcp = new StdioClient(context, ChannelTest.connect(context, false))) {
            mcp.call("context", "{}");
            var pos = new BlockPos(0, 157, 0);
            look(context, Vec3.atCenterOf(pos));
            context.waitTicks(10);
            int region = DesignTest.claimArea(context, mcp, new BlockPos(-6, 154, 0), new BlockPos(6, 160, 4));

            for (var state : List.of(Blocks.SPRUCE_PLANKS, Blocks.STONE_BRICKS, Blocks.AIR)) {
                String block = BuiltInRegistries.BLOCK.getKey(state).getPath();
                boolean replacing = state == Blocks.STONE_BRICKS;
                var receipt = mcp.call("build", """
                        {"parts":[{"from":[0,157,0],"block":"%s"}]}
                        """.formatted(block));
                DesignTest.present(context, mcp);
                context.runOnClient(c -> require(!c.level.getBlockState(pos).is(state),
                        "Single edit leaked before approval"));
                DesignTest.approvePresented(context);
                context.waitFor(c -> c.level.getBlockState(pos).is(state)
                        && PreviewMotionChecks.playing(renderer, pos, state, replacing), 80);
                context.waitTicks(3);
                context.takeScreenshot("atelier-single-" + block);
                await(context, mcp, receipt.get("action").getAsString(), 1);
                HistoryProbe.awaitVerified(context);
                context.waitFor(c -> !PreviewMotionChecks.playing(renderer, pos, state, replacing), 40);
                context.takeScreenshot("atelier-single-" + block + "-end");
                DesignTest.reclaim(context, mcp);
                context.runOnClient(
                        c -> require(session.workspace().notices().bounds(c.getWindow().getGuiScaledWidth()) == null,
                                "Reclaiming the same selection left its previous completion on screen"));
                mcp.reread(pos, pos);
            }

            look(context, new Vec3(.5, 157, 4.5));
            var wall = mcp.call("build", """
                    {"parts":[{"from":[-6,154,4],"to":[6,159,4],"block":"spruce_planks"},
                    {"from":[-6,160,4],"to":[6,160,4],"block":"spruce_stairs"}]}
                    """);
            DesignTest.approve(context, mcp);
            for (int i = 0; i < 6; i++) {
                context.waitTicks(3);
                context.takeScreenshot("atelier-materialize-" + i);
            }

            await(context, mcp, wall.get("action").getAsString(), 91);
            HistoryProbe.awaitVerified(context);
            DesignTest.release(context, mcp);
            context.takeScreenshot("atelier-materialize-final");
            context.runOnClient(c -> DesignTest.removeArea(session.anchors(), region));
        } finally {
            context.runOnClient(c -> session.disconnect());
        }
    }

    static void run(ClientGameTestContext context, TestServerContext server, StdioClient mcp) {
        var original = server.computeOnServer(game -> {
            for (var pos : AREA) {
                require(game.overworld().getBlockState(pos).isAir(), "Preview fixture must be empty: " + pos);
            }

            var player = game.getPlayerList().getPlayers().getFirst();
            var saved = new PlayerState(player.position(), player.getDeltaMovement(), player.getYRot(),
                    player.getXRot(), player.getAbilities().flying);
            player.getAbilities().flying = true;
            player.onUpdateAbilities();
            player.teleportTo(4.5, 156, -5.5);
            player.setDeltaMovement(Vec3.ZERO);
            return saved;
        });

        var session = AtelierClient.session();
        var selected = session.anchors();
        try (var fixture = new PreviewCleanup(context, server, mcp, original, new ArrayList<>())) {
            var actions = fixture.actions();
            int region = DesignTest.claimArea(context, mcp, AREA.min(), AREA.max());
            var anchors = context.computeOnClient(client -> selected.all());
            context.waitFor(client -> client.player.position().distanceToSqr(4.5, 156, -5.5) < 0.25, 100);
            context.runOnClient(client -> PreviewMotionChecks.run());
            server.runOnServer(game -> reviseOutline());
            look(context, new Vec3(0.5, 159, 4.5));
            var draft = mcp.call("build", """
                    {"label":"Preview column",
                     "parts":[{"from":[0,153,4],"to":[0,166,4],"block":"quartz_block"}],
                     "options":{"pace":1,"interval":3}}
                    """);
            String column = track(actions, draft);
            require(draft.get("planned").getAsInt() == 14, "Column preview has wrong size");
            DesignTest.present(context, mcp);
            context.waitTicks(8);
            context.takeScreenshot("atelier-column-preview");
            server.runOnServer(game -> require(game.overworld().getBlockState(new BlockPos(0, 153, 4)).isAir(),
                    "Preview changed the world"));
            DesignTest.approvePresented(context);
            context.waitTicks(18);
            var middle = action(mcp, "status", column);
            require(middle.get("changed").getAsInt() > 0 && middle.get("changed").getAsInt() < 14,
                    "Column did not reach a partial stage: " + middle);
            context.takeScreenshot("atelier-column-moving");
            await(context, mcp, column, 14);
            context.waitTicks(12);
            context.takeScreenshot("atelier-column-complete");
            server.runOnServer(game -> {
                for (int y = 153; y <= 166; y++) {
                    require(game.overworld().getBlockState(new BlockPos(0, y, 4)).is(Blocks.QUARTZ_BLOCK),
                            "Column material or boundary mismatch at " + y);
                }

                require(game.overworld().getBlockState(new BlockPos(0, 152, 4)).isAir()
                        && game.overworld().getBlockState(new BlockPos(0, 167, 4)).isAir(),
                        "Column exceeded its boundary");
            });
            undo(context, mcp, actions, column, 14);
            assertAir(server, BlockBox.of(new BlockPos(0, 153, 4), new BlockPos(0, 166, 4)));

            assembly(context, server, mcp, actions);
            defaultSpeed(context, server, mcp, actions);
            removal(context, server, mcp, actions);
            lightsAndPaving(context, server, mcp, actions);
            largePreview(context, server, mcp, actions);
            require(context.computeOnClient(client -> selected.all().equals(anchors)),
                    "Hover or preview changed the player's anchors");
            releaseSelection(context, mcp, region);
        }
    }

    private record PreviewCleanup(ClientGameTestContext context, TestServerContext server, StdioClient mcp,
            PlayerState original, List<String> actions) implements AutoCloseable {
        @Override
        public void close() {
            for (String id : actions) {
                var current = action(mcp, "status", id);
                String phase = current.get("phase").getAsString();
                if (phase.equals("running") || phase.equals("queued") || phase.equals("preview")) {
                    action(mcp, "stop", id);

                    for (int i = 0; i < 100; i++) {
                        String stopped = action(mcp, "status", id).get("phase").getAsString();
                        if (stopped.equals("stopped") || stopped.equals("complete") || stopped.equals("conflict")) {
                            break;
                        }

                        context.waitTicks(2);
                    }
                }
            }
            server.runOnServer(game -> {
                var level = game.overworld();
                for (var pos : AREA) {
                    if (!level.getBlockState(pos).isAir()) {
                        level.setBlock(pos, Blocks.AIR.defaultBlockState(), 2);
                    }
                }

                var player = game.getPlayerList().getPlayers().getFirst();
                player.teleportTo(original.pos().x, original.pos().y, original.pos().z);
                player.setYRot(original.yaw());
                player.setXRot(original.pitch());
                player.setDeltaMovement(original.velocity());
                player.getAbilities().flying = original.flying();
                player.onUpdateAbilities();
            });
            context.runOnClient(client -> {
                client.player.setYRot(original.yaw());
                client.player.setXRot(original.pitch());
            });
        }
    }

    private static void releaseSelection(ClientGameTestContext context, StdioClient mcp, int id) {
        var session = AtelierClient.session();
        context.runOnClient(client -> require(!session.design().hasDraft(), "Selection still has an unfinished draft"));
        DesignTest.release(context, mcp);
        context.runOnClient(client -> DesignTest.removeArea(session.anchors(), id));
    }

    private static void reviseOutline() {
        var prior = new ObservedBlock(BlockImage.of(Blocks.STONE.defaultBlockState()), 0);
        var edit = new NativeBatch.Edit(BlockPos.ZERO, prior, BlockImage.of(Blocks.QUARTZ_BLOCK.defaultBlockState()));
        var id = UUID.randomUUID();
        var action = new BuildAction(id, id, "Test", "Outline", 32, List.of(edit), Map.of());
        var initial = ActionReport.display(action, true);
        require(initial.get("placement").getAsBoolean() && !initial.get("removal").getAsBoolean(),
                "Placement was missing from the initial outline");
        initial.getAsJsonArray("regions").remove(0);
        var repeated = ActionReport.display(action, true);
        require(repeated.getAsJsonArray("regions").size() == 1, "A sent outline shared its mutable geometry");

        action.replaceRemaining(BlockImage.of(Blocks.AIR.defaultBlockState()));
        var revised = ActionReport.display(action, true);
        require(!revised.get("placement").getAsBoolean() && revised.get("removal").getAsBoolean()
                && revised.getAsJsonArray("regions").get(0).getAsJsonArray().get(6).getAsBoolean(),
                "Changing placement to air left the old geometry classification in the outline");
    }

    private static void assembly(ClientGameTestContext context, TestServerContext server, StdioClient mcp,
            List<String> actions) {
        look(context, new Vec3(6.5, 156.8, 8.5));
        var selected = AtelierClient.session().anchors();
        int pavilion = context.computeOnClient(client -> {
            require(selected.add(new BlockPos(2, 153, 5)) && selected.extend(new BlockPos(10, 161, 11)),
                    "Cannot select the pavilion");
            int id = selected.lastId();
            require(selected.rename(selected.managed().indexOf(selected.find(id)), "Pavilion"),
                    "Cannot name pavilion selection");
            return id;
        });

        context.waitTicks(10);
        context.takeScreenshot("atelier-hover");
        DesignTest.reclaim(context, mcp);
        context.runOnClient(client -> {
            var region = selected.find(pavilion);
            require(selected.locked(region), "Pavilion selection was not claimed");
            selected.remove(selected.managed().indexOf(region));
            require(region.equals(selected.find(pavilion)), "Could remove a claimed pavilion selection");
        });
        var plan = mcp.call("build", """
                {"label":"Pavilion","options":{"pace":12,"interval":2},
                "parts":[
                    {"from":[2,153,5],"to":[10,153,11],"block":"polished_andesite"},
                    {"from":[3,154,6],"to":[3,157,6],"block":"stripped_spruce_log"},
                    {"from":[9,154,6],"to":[9,157,6],"block":"stripped_spruce_log"},
                    {"from":[3,154,10],"to":[3,157,10],"block":"stripped_spruce_log"},
                    {"from":[9,154,10],"to":[9,157,10],"block":"stripped_spruce_log"},
                    {"from":[4,154,10],"to":[8,156,10],"block":"birch_planks"},
                    {"from":[3,157,7],"to":[3,157,9],"block":"spruce_planks"},
                    {"from":[9,157,7],"to":[9,157,9],"block":"spruce_planks"},
                    {"from":[4,157,10],"to":[8,157,10],"block":"spruce_planks"},
                    {"from":[4,157,6],"to":[8,157,6],"block":"spruce_planks"},
                    {"from":[4,156,6],"block":"sea_lantern"},
                    {"from":[8,156,6],"block":"sea_lantern"},
                    {"from":[2,158,5],"to":[10,158,11],"block":"dark_prismarine"},
                    {"from":[3,159,5],"to":[9,159,11],"block":"dark_prismarine"},
                    {"from":[4,160,5],"to":[8,160,11],"block":"prismarine_bricks"},
                    {"from":[5,161,5],"to":[7,161,11],"block":"spruce_planks"}]}
                """);
        int count = plan.get("planned").getAsInt();
        require(count == 280, "Unexpected pavilion size " + count);
        String id = track(actions, plan);
        DesignTest.present(context, mcp);
        context.waitTicks(10);
        DesignTest.approvePresented(context);

        for (int i = 0; i < 32; i++) {
            context.waitTick();
            context.takeScreenshot("atelier-assembly-" + i);
        }
        await(context, mcp, id, count);
        context.waitTicks(12);
        context.takeScreenshot("atelier-assembly-end");
        undo(context, mcp, actions, id, count);
        assertAir(server, BlockBox.of(new BlockPos(2, 153, 5), new BlockPos(10, 161, 11)));
        releaseSelection(context, mcp, pavilion);
    }

    private static void defaultSpeed(ClientGameTestContext context, TestServerContext server, StdioClient mcp,
            List<String> actions) {
        look(context, new Vec3(-1.5, 159.5, 4.5));
        DesignTest.reclaim(context, mcp);
        var reverse = mcp.call("build", """
                {"label":"Default-speed reverse column",
                 "parts":[{"shape":"line","from":[-2,166,4],"to":[-2,153,4],"block":"quartz_block"}]}
                """);
        String id = track(actions, reverse);
        var column = BlockBox.of(new BlockPos(-2, 153, 4), new BlockPos(-2, 166, 4));
        require(reverse.get("planned").getAsInt() == 14 && Values.box(column).equals(reverse.get("bounds"))
                && column.contains(Values.point(reverse, "cursor")),
                "Reverse preview exceeded its endpoints: " + reverse);
        DesignTest.present(context, mcp);
        context.waitTicks(9);
        DesignTest.approvePresented(context);
        context.waitTicks(3);
        context.takeScreenshot("atelier-column-default-moving");
        await(context, mcp, id, 14);
        server.runOnServer(game -> {
            for (var pos : column) {
                require(game.overworld().getBlockState(pos).is(Blocks.QUARTZ_BLOCK), "Column missing at " + pos);
            }
        });

        undo(context, mcp, actions, id, 14);
        assertAir(server, BlockBox.of(new BlockPos(-2, 153, 4), new BlockPos(-2, 166, 4)));
    }

    private static void removal(ClientGameTestContext context, TestServerContext server, StdioClient mcp,
            List<String> actions) {
        server.runOnServer(game -> {
            for (int y = 154; y <= 160; y++) {
                for (int x = 2; x <= 4; x++) {
                    game.overworld().setBlock(new BlockPos(x, y, 4), Blocks.STONE_BRICKS.defaultBlockState(), 2);
                }
            }

            game.overworld().setBlock(KEEP, Blocks.GOLD_BLOCK.defaultBlockState(), 2);
            game.overworld().setBlock(REMOVAL_LOG, Blocks.OAK_LOG.defaultBlockState()
                    .setValue(BlockStateProperties.AXIS, Direction.Axis.X), 2);
            game.overworld().setBlock(REMOVAL_WALL, Blocks.MOSSY_COBBLESTONE_WALL.defaultBlockState()
                    .setValue(BlockStateProperties.NORTH_WALL, WallSide.TALL)
                    .setValue(BlockStateProperties.EAST_WALL, WallSide.TALL)
                    .setValue(BlockStateProperties.SOUTH_WALL, WallSide.TALL)
                    .setValue(BlockStateProperties.WEST_WALL, WallSide.TALL)
                    .setValue(BlockStateProperties.UP, false), 18);
        });
        look(context, Vec3.atCenterOf(REMOVAL_LOG));
        DesignTest.reclaim(context, mcp);
        var receipt = mcp.call("build", """
                {"label":"Remove scaffold, keep gold",
                 "parts":[{"from":[2,154,4],"to":[4,160,4],"block":"air"}],
                 "options":{"pace":8},"protect":[{"from":[3,157,4]}]}
                """);
        String id = track(actions, receipt);
        require(receipt.get("planned").getAsInt() == 20 && receipt.get("excludedTotal").getAsInt() == 1,
                "Protected center not distinguished in removal preview: " + receipt);
        DesignTest.present(context, mcp);
        checkRemovalHovers(context);
        DesignTest.approvePresented(context);
        await(context, mcp, id, 20);
        server.runOnServer(game -> {
            var level = game.overworld();

            for (int y = 154; y <= 160; y++) {
                for (int x = 2; x <= 4; x++) {
                    var pos = new BlockPos(x, y, 4);
                    require(pos.equals(KEEP)
                            ? level.getBlockState(pos).is(Blocks.GOLD_BLOCK)
                            : level.getBlockState(pos).isAir(), "Removal ignored keep/bounds at " + pos);
                }
            }
        });

        undo(context, mcp, actions, id, 20);
        server.runOnServer(game -> {
            for (int y = 154; y <= 160; y++) {
                for (int x = 2; x <= 4; x++) {
                    var pos = new BlockPos(x, y, 4);
                    var block = pos.equals(KEEP)
                            ? Blocks.GOLD_BLOCK
                            : pos.equals(REMOVAL_LOG)
                                    ? Blocks.OAK_LOG
                                    : pos.equals(REMOVAL_WALL) ? Blocks.MOSSY_COBBLESTONE_WALL : Blocks.STONE_BRICKS;
                    require(game.overworld().getBlockState(pos).is(block), "Removal undo failed at " + pos);
                    game.overworld().setBlock(pos, Blocks.AIR.defaultBlockState(), 2);
                }
            }
        });
    }

    private static void lightsAndPaving(ClientGameTestContext context, TestServerContext server, StdioClient mcp,
            List<String> actions) {
        look(context, new Vec3(-2, 155, 14));
        GameMeasurements.baseline(context, "preview lamp row baseline");
        measureLamps(context, server, mcp, actions, false);
        measureLamps(context, server, mcp, actions, true);
        var conflict = leaveIndependentConflict(context, server, mcp, actions);
        stopLamps(context, server, mcp, actions, conflict);

        DesignTest.reclaim(context, mcp);
        var paving = mcp.call("build", """
                {"label":"Paving",
                 "parts":[{"from":[-10,152,8],"to":[10,152,23],"block":"stone_bricks"}],
                 "options":{"pace":128,"interval":3}}
                """);
        String pavingId = track(actions, paving);
        require(paving.get("planned").getAsInt() == 336, "Paving dimensions differ");
        DesignTest.present(context, mcp);
        context.waitTicks(8);
        context.takeScreenshot("atelier-paving-preview");
        GameMeasurements.begin("preview paving 336 cells");

        try {
            long start = System.nanoTime();
            DesignTest.approvePresented(context);
            await(context, mcp, pavingId, 336);
            LOGGER.info("Preview paving 336 confirmed cells: {} ms wall time including tool calls and waits",
                    (System.nanoTime() - start) / 1_000_000.0);
        } finally {
            GameMeasurements.end();
        }

        server.runOnServer(game -> {
            var level = game.overworld();
            for (var pos : BlockBox.of(new BlockPos(-10, 152, 8), new BlockPos(10, 152, 23))) {
                require(level.getBlockState(pos).is(Blocks.STONE_BRICKS), "Paving missing at " + pos);
            }

            require(level.getBlockState(new BlockPos(11, 152, 23)).isAir(), "Paving exceeded its boundary");
        });
        undo(context, mcp, actions, pavingId, 336);
        assertAir(server, BlockBox.of(new BlockPos(-10, 152, 8), new BlockPos(10, 152, 23)));
    }

    private static void measureLamps(ClientGameTestContext context, TestServerContext server, StdioClient mcp,
            List<String> actions, boolean merged) {
        String mode = merged ? "merged" : "individual";
        var groups = merged ? List.of(LAMP_COLUMNS) : LAMP_COLUMNS.stream().map(List::of).toList();
        var marker = new HistoryProbe(context);
        GameMeasurements.begin("preview four lamps " + mode);
        try {
            long start = System.nanoTime();
            long first = 0;

            for (var columns : groups) {
                DesignTest.reclaim(context, mcp);
                String id = previewLamps(mcp, actions, "Street lights " + mode, columns, 4, 3);
                DesignTest.approve(context, mcp);
                int expected = columns.size() * CELLS_PER_LAMP;
                if (first == 0) {
                    first = firstLampBlock(context, server);
                    context.takeScreenshot(merged ? "atelier-lights-moving" : "atelier-light-default-moving");
                }

                await(context, mcp, id, expected);
            }
            long complete = System.nanoTime();
            LOGGER.info("Preview lamps {}: {} cells in {} actions, first server-observed placement {} ms, "
                    + "all receipts confirmed {} ms; wall time includes MCP, waits and a screenshot",
                    mode, LAMP_CELLS, groups.size(), (first - start) / 1_000_000.0, (complete - start) / 1_000_000.0);
        } finally {
            GameMeasurements.end();
        }

        requireLampCells(context, server, LAMP_CELLS);
        HistoryProbe.awaitVerified(context);
        marker.rewind(LAMP_CELLS);
        context.waitTicks(12);
        requireLampCells(context, server, 0);
    }

    private static BlockPos leaveIndependentConflict(ClientGameTestContext context, TestServerContext server,
            StdioClient mcp, List<String> actions) {
        var pos = new BlockPos(11, 152, 14);
        DesignTest.reclaim(context, mcp);
        track(actions, mcp.call("build", """
                {"parts":[{"from":[11,152,14],"block":"stone_bricks"}]}
                """));
        DesignTest.approve(context, mcp);
        context.waitFor(c -> c.level.getBlockState(pos).is(Blocks.STONE_BRICKS), 80);
        server.runOnServer(game -> require(game.overworld().setBlock(pos, Blocks.GOLD_BLOCK.defaultBlockState(), 2),
                "Could not create an independent conflict"));

        for (int i = 0; i < 40; i++) {
            var contextReply = mcp.raw("context", "{}");
            if (contextReply.getAsJsonArray("content").size() > 1) {
                var messages = StdioClient.read(contextReply, 1).getAsJsonArray("playerMessages");
                for (var entry : messages) {
                    String text = Values.required(entry.getAsJsonObject(), "text");
                    if (!text.contains("自动验收")) {
                        continue;
                    }

                    var report = JsonParser.parseString(text.substring(text.indexOf('{'))).getAsJsonObject();
                    require(report.get("remaining").getAsInt() == 1, "Unexpected conflict report: " + report);
                    var difference = report.getAsJsonArray("differences").get(0).getAsJsonObject();
                    require(Values.point(pos).equals(difference.get("at"))
                            && "minecraft:gold_block".equals(Values.required(difference, "actual")),
                            "Readback missed the independent conflict: " + report);
                    mcp.call("action", """
                            {"op":"repair_end","ticket":"%s","reason":"Do not overwrite the independent change"}
                            """.formatted(Values.required(report, "ticket")));
                    DesignTest.release(context, mcp);
                    HistoryProbe.awaitResiduals(context, Set.of(pos));
                    return pos;
                }
            }
            context.waitTicks(5);
        }
        throw new AssertionError("No readback for the independent conflict");
    }

    private static void stopLamps(ClientGameTestContext context, TestServerContext server, StdioClient mcp,
            List<String> actions, BlockPos conflict) {
        String label = "Street lights stop test";
        var design = AtelierClient.session().design();
        context.runOnClient(client -> require(!design.automatic(), "Unexpected automatic approval"));
        DesignTest.reclaim(context, mcp);
        String id = previewLamps(mcp, actions, label, LAMP_COLUMNS, 1, 8);
        DesignTest.present(context, mcp);
        context.waitTicks(8);
        context.takeScreenshot("atelier-lights-preview");
        checkLampHovers(context);
        requireLampCells(context, server, 0);
        look(context, new Vec3(-2, 155, 14));

        GameMeasurements.begin("preview merged lamps stop");
        int confirmed;
        try {
            context.runOnClient(client -> design.approve());
            firstLampBlock(context, server);
            int beforeStop = server.computeOnServer(game -> lampCells(game.overworld(), false));
            var status = action(mcp, "stop", id);

            for (int i = 0; i < 100 && status.get("phase").getAsString().equals("stopping"); i++) {
                context.waitTicks(2);
                status = action(mcp, "status", id);
            }
            confirmed = status.get("changed").getAsInt();
            require(status.get("phase").getAsString().equals("stopped") && status.get("unconfirmed").getAsInt() == 0
                    && beforeStop > 0 && confirmed >= beforeStop && confirmed < LAMP_CELLS,
                    "Street lights did not stop mid-row: " + status);
            requireLampCells(context, server, confirmed);
            context.waitTicks(12);
            requireLampCells(context, server, confirmed);
            LOGGER.info("Preview lamps stopped: {} present before request, {} confirmed on stop, "
                    + "{} extra during stop, {} never written; client and server collisions agree",
                    beforeStop, confirmed, confirmed - beforeStop, LAMP_CELLS - confirmed);
        } finally {
            GameMeasurements.end();
        }

        HistoryProbe.awaitVerified(context);
        var outcome = mcp.call("context", "{}").getAsJsonObject("lastVerification");
        require(outcome != null && !outcome.get("verified").getAsBoolean()
                && outcome.get("remaining").getAsInt() == LAMP_CELLS - confirmed,
                "Stopped lamps lost their pending targets: " + outcome);
        requireLampCells(context, server, confirmed);
        var beforeUndo = server.computeOnServer(game -> {
            var points = new HashSet<BlockPos>();
            for (int x : LAMP_COLUMNS) {
                for (int y = 153; y <= 158; y++) {
                    var pos = new BlockPos(x, y, 14);
                    if (game.overworld().getBlockState(pos).isAir()) {
                        points.add(pos);
                    }
                }
            }
            require(points.size() == LAMP_CELLS - confirmed, "Expected only unwritten lamp cells");
            points.add(conflict);
            return points;
        });
        HistoryProbe.awaitResiduals(context, beforeUndo);
        undo(context, mcp, actions, id, confirmed);
        requireLampCells(context, server, 0);
        HistoryProbe.awaitResiduals(context, Set.of(conflict));
        require(server.computeOnServer(game -> game.overworld().getBlockState(conflict).is(Blocks.GOLD_BLOCK)),
                "Lamp undo rewrote the independent conflict");
    }

    private static String previewLamps(StdioClient mcp, List<String> actions, String label, List<Integer> columns,
            int pace, int interval) {
        var parts = new JsonArray();
        for (int x : columns) {
            var post = Values.box(BlockBox.of(new BlockPos(x, 153, 14), new BlockPos(x, 157, 14)));
            post.addProperty("block", "iron_block");
            parts.add(post);
            var lantern = Values.box(BlockBox.of(new BlockPos(x, 158, 14)));
            lantern.addProperty("block", "sea_lantern");
            parts.add(lantern);
        }

        var args = new JsonObject();
        args.add("parts", parts);
        args.addProperty("label", label);
        var options = new JsonObject();
        options.addProperty("pace", pace);
        options.addProperty("interval", interval);
        args.add("options", options);
        var result = mcp.call("build", args.toString());
        String id = track(actions, result);
        require(result.get("planned").getAsInt() == columns.size() * CELLS_PER_LAMP,
                "Street light plan differs: " + result);
        return id;
    }

    private static long firstLampBlock(ClientGameTestContext context, TestServerContext server) {
        for (int i = 0; i < 100; i++) {
            long observed = server.computeOnServer(
                    game -> lampCells(game.overworld(), false) > 0 ? System.nanoTime() : 0L);
            if (observed != 0) {
                return observed;
            }

            context.waitTick();
        }
        throw new AssertionError("No lamp block appeared on the server");
    }

    private static void requireLampCells(ClientGameTestContext context, TestServerContext server, int expected) {
        server.runOnServer(game -> require(lampCells(game.overworld(), true) == expected,
                "Server lamp state did not match " + expected + " confirmed cells"));
        context.waitFor(client -> lampCells(client.level, false) == expected, 60);
        context.runOnClient(client -> require(lampCells(client.level, true) == expected,
                "Client lamp state did not match " + expected + " confirmed cells"));
    }

    private static int lampCells(Level level, boolean checkCollision) {
        int count = 0;
        for (int x : LAMP_COLUMNS) {
            for (int y = 153; y <= 158; y++) {
                var pos = new BlockPos(x, y, 14);
                var state = level.getBlockState(pos);
                if (checkCollision) {
                    require(state.isAir() || state.is(y == 158 ? Blocks.SEA_LANTERN : Blocks.IRON_BLOCK),
                            "Wrong lamp material at " + pos);
                    require(level.noCollision(new AABB(pos).deflate(0.1)) == state.isAir(),
                            "Lamp collision did not match the block at " + pos);
                    require(level.getBlockState(pos.east()).isAir(), "Lamp exceeded its footprint at " + pos.east());
                }

                if (!state.isAir()) {
                    count++;
                }
            }
        }

        return count;
    }

    private static void checkRemovalHovers(ClientGameTestContext context) {
        try {
            var card = context.computeOnClient(client -> projectionCard());
            var title = field(card, "title");
            var lines = field(card, "lines");
            var color = field(card, "color");
            var edge = field(card, "previousEdge");
            var expectedTitle = Component.translatable("atelier.preview.remove",
                    BlockNames.display(Blocks.OAK_LOG).getString());
            var coords = Component.translatable("atelier.preview.coords").append(RegionCoordinates.point(REMOVAL_LOG));
            context.waitFor(client -> expectedTitle.getString().equals(read(title, card))
                    && (int) read(color, card) == 0xffff6569 && (int) read(edge, card) >= 0
                    && List.of(coords, Component.translatable("atelier.preview.states"), stateLine("axis", "x"))
                            .equals(read(lines, card)),
                    30);
            context.waitTicks(6);
            context.takeScreenshot("atelier-removal-hover");

            look(context, Vec3.atCenterOf(REMOVAL_WALL));
            var wallTitle = Component.translatable("atelier.preview.remove",
                    BlockNames.display(Blocks.MOSSY_COBBLESTONE_WALL).getString());
            var wallCoords = Component.translatable("atelier.preview.coords")
                    .append(RegionCoordinates.point(REMOVAL_WALL));
            var wallStates = List.of(stateLine("north", "tall"), stateLine("east", "tall"),
                    stateLine("south", "tall"), stateLine("west", "tall"));
            context.waitFor(client -> {
                if (!wallTitle.getString().equals(read(title, card))) {
                    return false;
                }
                var details = (List<?>) read(lines, card);
                return wallCoords.equals(details.getFirst()) && details.containsAll(wallStates);
            }, 30);
            context.runOnClient(client -> checkNarrowLayout(card, client.font, wallStates));
            context.waitTicks(6);
            context.takeScreenshot("atelier-removal-hover-states");

            var updated = field(card, "updated");
            var destination = field(card, "destination");
            long beforeResize = context.computeOnClient(client -> (long) read(updated, card));
            var savedScale = context.computeOnClient(client -> client.getWindow().getGuiScale());
            try {
                context.runOnClient(client -> {
                    var window = client.getWindow();
                    window.setGuiScale(Math.max(1, window.getHeight() / 98));
                });
                context.waitFor(client -> (long) read(updated, card) > beforeResize
                        && wallTitle.getString().equals(read(title, card))
                        && onScreen(read(destination, card), client.getWindow().getGuiScaledWidth(),
                                client.getWindow().getGuiScaledHeight()),
                        30);
                context.waitTicks(3);
                context.takeScreenshot("atelier-removal-hover-narrow");
            } finally {
                context.runOnClient(client -> client.getWindow().setGuiScale(savedScale));
                look(context, Vec3.atCenterOf(REMOVAL_LOG));
            }
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError("Could not inspect the live removal hover", failure);
        }
    }

    private static Component stateLine(String property, String value) {
        return Component.translatable("atelier.preview.field", property)
                .append(Component.literal(value).withColor(0x86edae));
    }

    private static void checkNarrowLayout(Object card, Font font, List<Component> expectedStates) {
        try {
            var width = card.getClass().getDeclaredMethod("projectionWidth", Font.class);
            var fit = card.getClass().getDeclaredMethod("fitProjection", Font.class, int.class, int.class, int.class);
            width.setAccessible(true);
            fit.setAccessible(true);
            int natural = (int) width.invoke(card, font);
            var layout = fit.invoke(card, font, natural, 65, 66);
            require(layout != null && (int) read(field(layout, "width"), layout) <= 65
                    && (int) read(field(layout, "height"), layout) <= 66,
                    "A narrow, short hover card did not fit the available screen");

            var pages = layout.getClass().getDeclaredMethod("pages");
            var page = layout.getClass().getDeclaredMethod("page", long.class);
            pages.setAccessible(true);
            page.setAccessible(true);
            int count = (int) pages.invoke(layout);
            int rows = (int) read(field(layout, "rows"), layout);
            var detail = (List<?>) read(field(layout, "details"), layout);
            long interval = (long) read(field(card, "PAGE_TIME"), null);
            require(count > 1, "A card with too many visible states did not page");
            var text = new StringBuilder();
            for (int i = 0; i < count; i++) {
                int index = (int) page.invoke(layout, i * interval);
                require(index == i, "Waiting did not make the next page reachable");
                for (int row = index * rows; row < Math.min((index + 1) * rows, detail.size()); row++) {
                    var wrapped = (FormattedCharSequence) detail.get(row);
                    require(font.width(wrapped) <= 49, "A styled hover line overflowed the card");
                    wrapped.accept((offset, style, codePoint) -> {
                        text.appendCodePoint(codePoint);
                        return true;
                    });
                }
            }
            String contents = text.toString().replaceAll("\\s", "");
            for (var expected : expectedStates) {
                require(contents.contains(expected.getString().replaceAll("\\s", "")),
                        "A source state was lost when wrapping or paging the card: " + expected.getString());
            }
            require((int) page.invoke(layout, count * interval) == 0, "Automatic paging never returned to the start");
            checkObstructedLayout(card, font);
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError("Could not inspect constrained hover pages", failure);
        }
    }

    private static void checkObstructedLayout(Object source, Font font) throws ReflectiveOperationException {
        var type = source.getClass();
        var ctor = type.getDeclaredConstructor();
        ctor.setAccessible(true);
        var card = ctor.newInstance();
        for (var name : List.of("title", "lines", "coordinates")) {
            var member = field(source, name);
            member.set(card, read(member, source));
        }

        var rect = Class.forName(type.getName() + "$Rect");
        var makeRect = rect.getDeclaredConstructor(int.class, int.class, int.class, int.class);
        makeRect.setAccessible(true);
        var crosshair = makeRect.newInstance(70, 38, 40, 36);
        var chat = makeRect.newInstance(6, 6, 62, 100);
        var region = makeRect.newInstance(116, 74, 58, 31);
        var place = type.getDeclaredMethod("placeProjection", Font.class, int.class, int.class, rect, List.class,
                rect, rect, float[].class, long.class);
        var overlaps = rect.getDeclaredMethod("overlaps", rect);
        place.setAccessible(true);
        overlaps.setAccessible(true);
        var slot = place.invoke(card, font, 180, 112, crosshair, List.of(region), chat, null,
                new float[]{.46f, .54f, .46f, .54f}, 1L);
        require(onScreen(slot, 180, 112) && !(boolean) overlaps.invoke(slot, crosshair)
                && !(boolean) overlaps.invoke(slot, chat) && !(boolean) overlaps.invoke(slot, region),
                "A crowded hover ignored a usable slot clear of the chat, selection, and crosshair");
    }

    private static boolean onScreen(Object rect, int width, int height) {
        if (rect == null) {
            return false;
        }
        try {
            int x = (int) read(field(rect, "x"), rect);
            int y = (int) read(field(rect, "y"), rect);
            return x >= 6 && y >= 6 && x + (int) read(field(rect, "w"), rect) <= width - 6
                    && y + (int) read(field(rect, "h"), rect) <= height - 6;
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError("Could not inspect the hover card bounds", failure);
        }
    }

    private static Object projectionCard() throws ReflectiveOperationException {
        var renderer = liveRenderer();
        return field(renderer, "projectionCard").get(renderer);
    }

    private static Field field(Object owner, String name) throws ReflectiveOperationException {
        var field = owner.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static void checkLampHovers(ClientGameTestContext context) {
        try {
            var card = context.computeOnClient(client -> projectionCard());
            var title = field(card, "title");
            var lines = field(card, "lines");
            var edge = field(card, "previousEdge");

            for (int i = 0; i < LAMP_COLUMNS.size(); i++) {
                int number = i + 1;
                look(context, new Vec3(LAMP_COLUMNS.get(i) + 0.5, 155.5, 14.5));
                context.waitFor(client -> {
                    var pos = new BlockPos(LAMP_COLUMNS.get(number - 1), 155, 14);
                    return (int) read(edge, card) >= 0
                            && Blocks.IRON_BLOCK.getName().getString().equals(read(title, card))
                            && List.of(Component.translatable("atelier.preview.coords")
                                    .append(RegionCoordinates.point(pos)))
                                    .equals(read(lines, card));
                }, 30);
                context.takeScreenshot("atelier-lights-hover-" + number);
            }
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError("Could not inspect the live preview hover", failure);
        }
    }

    static PreviewRenderer liveRenderer() throws ReflectiveOperationException {
        // Read the renderer that registered its instance method with the actual world render event.
        var event = WorldRenderEvents.END;
        var handlers = event.getClass().getDeclaredField("handlers");
        handlers.setAccessible(true);
        for (var handler : (Object[]) handlers.get(event)) {
            for (var field : handler.getClass().getDeclaredFields()) {
                if (field.getType() == PreviewRenderer.class) {
                    field.setAccessible(true);
                    return (PreviewRenderer) field.get(handler);
                }
            }
        }

        throw new AssertionError("No live preview renderer is registered");
    }

    private static Object read(Field field, Object renderer) {
        try {
            return field.get(renderer);
        } catch (IllegalAccessException failure) {
            throw new AssertionError("Could not read the rendered hover", failure);
        }
    }

    private static void largePreview(ClientGameTestContext context, TestServerContext server, StdioClient mcp,
            List<String> actions) {
        look(context, new Vec3(0.5, 161.5, 15.5));
        DesignTest.reclaim(context, mcp);
        var large = mcp.call("build", """
                {"label":"Large estimate",
                 "parts":[{"from":[-10,160,8],"to":[10,169,21],"block":"quartz_block"}]}
                """);
        String largeId = track(actions, large);
        var parallel = mcp.call("build", """
                {"label":"Concurrent marker",
                 "parts":[{"from":[-2,154,7],"to":[-2,156,7],"block":"sea_lantern"}]}
                """);
        String parallelId = track(actions, parallel);
        require(large.get("planned").getAsInt() == 2940 && parallel.get("planned").getAsInt() == 3,
                "Large or concurrent preview was truncated during planning");
        DesignTest.present(context, mcp);
        context.waitTicks(12);
        context.takeScreenshot("atelier-large-preview");
        look(context, new Vec3(0.5, 169.5, 8.5));
        context.takeScreenshot("atelier-large-estimated-range");
        assertAir(server, BlockBox.of(new BlockPos(-10, 160, 8), new BlockPos(10, 169, 21)));
        var session = AtelierClient.session();
        context.runOnClient(c -> session.design().discard());
        context.waitFor(c -> !session.design().hasDraft() && session.link().idle(), 100);

        for (String id : List.of(largeId, parallelId)) {
            var status = action(mcp, "status", id);
            require("stopped".equals(Values.required(status, "phase")) && status.get("changed").getAsInt() == 0,
                    "Discard did not settle the preview without writes: " + status);
        }
    }

    private static void assertAir(TestServerContext server, BlockBox bounds) {
        server.runOnServer(game -> {
            for (var pos : bounds) {
                require(game.overworld().getBlockState(pos).isAir(), "Undo left a block at " + pos);
            }
        });
    }

    private static void look(ClientGameTestContext context, Vec3 target) {
        context.runOnClient(client -> client.player.lookAt(EntityAnchorArgument.Anchor.EYES, target));
        context.waitTicks(3);
    }

    private static String track(List<String> actions, JsonObject receipt) {
        String id = receipt.get("action").getAsString();
        actions.add(id);
        return id;
    }

    private static JsonObject action(StdioClient mcp, String op, String id) {
        return mcp.call("action", "{\"op\":\"" + op + "\",\"action\":\"" + id + "\"}");
    }

    private static void undo(ClientGameTestContext context, StdioClient mcp, List<String> actions, String id,
            int expected) {
        HistoryProbe.awaitVerified(context);
        String inverse = track(actions, HistoryProbe.playerAction(context,
                "{\"op\":\"undo\",\"action\":\"" + id + "\"}"));
        await(context, mcp, inverse, expected);
    }

    private static void await(ClientGameTestContext context, StdioClient mcp, String id, int expected) {
        for (int i = 0; i < 300; i++) {
            var state = action(mcp, "status", id);
            String phase = state.get("phase").getAsString();
            if (!phase.equals("queued") && !phase.equals("running")) {
                require(phase.equals("complete") && state.get("changed").getAsInt() == expected
                        && state.get("unconfirmed").getAsInt() == 0, "Preview action failed: " + state);
                return;
            }

            context.waitTicks(2);
        }
        throw new AssertionError("Preview action timed out: " + id);
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
