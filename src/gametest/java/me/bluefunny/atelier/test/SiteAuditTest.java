package me.bluefunny.atelier.test;

import java.util.HashSet;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.moulberry.axiom.render.regions.ChunkedBlockRegion;
import com.moulberry.axiom.utils.RegionHelper;
import com.moulberry.axiom.world_modification.Dispatcher;

import org.slf4j.LoggerFactory;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestServerContext;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.ShortTag;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.LeverBlock;
import net.minecraft.world.level.block.RedStoneWireBlock;
import net.minecraft.world.level.block.entity.BarrelBlockEntity;
import net.minecraft.world.level.block.entity.FurnaceBlockEntity;
import net.minecraft.world.level.block.state.properties.AttachFace;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.HistoryProbe;
import me.bluefunny.atelier.edit.BlockRevisions;
import me.bluefunny.atelier.edit.PlayerEdit;
import me.bluefunny.atelier.protocol.Values;

/** Exercises surveys, attribution and player-owned history with the game and MCP interface. */
final class SiteAuditTest {
    private SiteAuditTest() {
    }

    static void run(ClientGameTestContext context, TestServerContext server, StdioClient mcp) {
        checkUpdateBounds(context, server, mcp);
        checkProject(context, server, mcp);
        LoggerFactory.getLogger(SiteAuditTest.class).info(
                "Atelier verified pre-order survey conflicts, manual edits, 36 exclusions, scoped amendments and project isolation");
        checkBucketEdits(context, server, mcp);
        LoggerFactory.getLogger(SiteAuditTest.class).info(
                "Atelier verified bucket edit attribution, natural water flow and local rereads");
        checkFencePlacement(context, server, mcp);
        checkPairedAndInPlacePlacement(context, server, mcp);
        LoggerFactory.getLogger(SiteAuditTest.class).info(
                "Atelier verified placement attribution, fence neighbor reread, paired doors and slab stacking");
        checkWorldNbt(context, server, mcp);
        checkRunningFurnace(context, server, mcp);
        checkConnectionAcceptance(context, server, mcp);
    }

    private static void focus(ClientGameTestContext context, StdioClient mcp, BlockBox area) {
        var anchors = AtelierClient.session().anchors();
        context.waitFor(c -> !anchors.hasLocks(), 200);
        context.runOnClient(c -> anchors.clear());
        DesignTest.claimArea(context, mcp, area.min(), area.max());
    }

    private static void checkUpdateBounds(ClientGameTestContext context, TestServerContext server, StdioClient mcp) {
        var center = new BlockPos(5, 231, 9);
        var west = center.west().north();
        var east = center.east().south();
        var outside = center.south(3);
        var points = new BlockPos[]{west, east, outside};
        var area = BlockBox.of(west.below(), east.south(2).above());
        server.runOnServer(game -> {
            for (var at : points) {
                WorkflowTest.unsupportedWire(game.overworld(), at);
            }
        });
        try {
            focus(context, mcp, area);
            mcp.reread(area.min(), area.max());
            var radius = WorkflowTest.answerUpdate(context, mcp, "\"at\":" + Values.point(center) + ",\"radius\":1",
                    west, 0);
            require(radius.has("notified") && radius.get("notified").getAsInt() == 2,
                    "Radius did not cover exactly the two target wires: " + radius);
            server.runOnServer(game -> {
                var level = game.overworld();
                require(level.isEmptyBlock(west) && level.isEmptyBlock(east)
                        && level.getBlockState(outside).is(Blocks.REDSTONE_WIRE), "Radius escaped its boundary");
            });
            mcp.reread(area.min(), area.max());
            var box = WorkflowTest.answerUpdate(context, mcp,
                    "\"from\":" + Values.point(area.max()) + ",\"to\":" + Values.point(area.min()), outside, 0);
            require(box.has("notified") && box.get("notified").getAsInt() == 1,
                    "A box covering the entire claim did not notify its remaining wire: " + box);
            server.runOnServer(game -> require(game.overworld().isEmptyBlock(outside),
                    "The full-box update never reached the wire at its outer edge"));
        } finally {
            server.runOnServer(game -> {
                for (var at : points) {
                    game.overworld().setBlock(at, Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS);
                }
            });
            DesignTest.release(context, mcp);
        }
    }

    private static void checkWorldNbt(ClientGameTestContext context, TestServerContext server, StdioClient mcp) {
        var at = new BlockPos(5, 205, 9);
        var other = at.east();
        focus(context, mcp, BlockBox.of(at, other));
        String point = Values.point(at).toString();
        String read = """
                {"op":"read","at":%s,"source":"world"}
                """.formatted(point);
        String replace = """
                {"parts":[{"from":%s,"block":"stone"}]}
                """.formatted(point);
        server.runOnServer(game -> {
            var level = game.overworld();
            require(level.getBlockState(at).isAir() && level.getBlockState(other).isAir(), "NBT fixture is occupied");
            level.setBlock(at, Blocks.BARREL.defaultBlockState(), Block.UPDATE_CLIENTS);
        });

        try {
            require("world".equals(Values.required(mcp.call("nbt", read), "source")), "Missing live NBT baseline");
            var preview = mcp.call("build", """
                    {"parts":[{"from":%s,"block":"barrel[facing=east]"}]}
                    """.formatted(point));
            require("preview".equals(Values.required(preview, "phase")), "Missing NBT read preview: " + preview);
            server.runOnServer(game -> {
                var level = game.overworld();
                level.setBlock(at, level.getBlockState(at).setValue(BlockStateProperties.FACING, Direction.WEST),
                        Block.UPDATE_CLIENTS);
                var barrel = (BarrelBlockEntity) level.getBlockEntity(at);
                barrel.setItem(0, new ItemStack(Items.DIAMOND, 3));
                barrel.setChanged();
            });

            var projected = mcp.call("nbt", """
                    {"op":"read","at":%s,"source":"design"}
                    """.formatted(point));
            require("design".equals(Values.required(projected, "source"))
                    && Values.required(projected, "block").contains("facing=east")
                    && "world".equals(Values.required(projected, "contentsSource"))
                    && Values.required(projected, "snbt").contains("minecraft:diamond"),
                    "Expected projected state and actual stock: " + projected);
            context.runOnClient(c -> AtelierClient.session().design().discard());
            context.waitFor(c -> !AtelierClient.session().design().hasDraft(), 120);
            DesignTest.reclaim(context, mcp);
            mcp.expectChanged(replace, at);

            server.runOnServer(game -> {
                var level = game.overworld();
                level.setBlock(other, Blocks.BARREL.defaultBlockState(), Block.UPDATE_CLIENTS);
            });
            context.waitFor(c -> c.level.getBlockState(other).is(Blocks.BARREL), 100);
            server.runOnServer(game -> {
                var level = game.overworld();
                level.removeBlockEntity(other);
                require(!level.getChunkAt(other).getBlockEntities().containsKey(other), "Missing-entity fixture");
            });
            var failed = mcp.raw("nbt", """
                    {"op":"diff","at":%s,"other":%s,"source":"world"}
                    """.formatted(point, Values.point(other)));
            require(Values.flag(failed, "isError", false), "Incomplete world NBT diff was returned: " + failed);
            mcp.expectChanged(replace, at);

            var current = mcp.call("nbt", read);
            require("world".equals(Values.required(current, "source"))
                    && Values.required(current, "snbt").contains("minecraft:diamond"), "Missing stock: " + current);
            var refreshed = mcp.call("build", replace);
            require("preview".equals(Values.required(refreshed, "phase")) && refreshed.get("planned").getAsInt() == 1,
                    "A complete NBT reread did not refresh the cell: " + refreshed);
            server.runOnServer(game -> {
                var barrel = (BarrelBlockEntity) game.overworld().getBlockEntity(at);
                require(barrel.getItem(0).is(Items.DIAMOND) && barrel.getItem(0).getCount() == 3,
                        "A read or preview changed the actual stock");
            });
            context.runOnClient(c -> AtelierClient.session().design().discard());
            context.waitFor(c -> !AtelierClient.session().design().hasDraft(), 120);
            DesignTest.release(context, mcp);
        } finally {
            server.runOnServer(game -> {
                var level = game.overworld();
                level.removeBlockEntity(at);
                level.setBlock(at, Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS);
                level.setBlock(other, Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS);
            });
        }
    }

    private static void checkRunningFurnace(ClientGameTestContext context, TestServerContext server, StdioClient mcp) {
        var running = new BlockPos(5, 207, 9);
        var stocked = running.east();
        var manual = stocked.east();
        var jumped = manual.east();
        var area = BlockBox.of(running, jumped);
        focus(context, mcp, area);
        server.runOnServer(game -> {
            for (var pos : area) {
                require(game.overworld().getBlockState(pos).isAir(), "Runtime fixture is occupied at " + pos);
            }
        });
        var config = ScratchTest.admin(context, "get", null, null);
        boolean enabled = config.getAsJsonObject("limits").get("nbtEdit").getAsBoolean();
        if (!enabled) {
            var settings = config.getAsJsonObject("limits").deepCopy();
            settings.add("revision", config.get("revision"));
            settings.addProperty("nbtEdit", true);
            settings.addProperty("acceptNbtRisk", true);
            var saved = ScratchTest.admin(context, "save", null, settings);
            require(saved.has("limits") && Values.flag(saved.getAsJsonObject("limits"), "nbtEdit", false),
                    "NBT runtime fixture needs NBT access: " + saved);
        }

        try {
            var build = mcp.call("build", """
                    {"parts":[{"from":%s,"to":%s,"block":"furnace[facing=north,lit=true]",
                     "nbt":{"set":[{"path":["lit_time_remaining"],"value":"30000s"},
                                   {"path":["lit_total_time"],"value":"30000s"}]}}]}
                    """.formatted(Values.point(running), Values.point(jumped)));
            DesignTest.approve(context, mcp);
            context.waitFor(c -> c.level.getBlockState(jumped).is(Blocks.FURNACE), 120);
            long revision = server.computeOnServer(game -> {
                var level = game.overworld();
                var furnace = (FurnaceBlockEntity) level.getBlockEntity(stocked);
                furnace.setItem(2, new ItemStack(Items.DIAMOND, 3));
                furnace.setChanged();

                var timer = (FurnaceBlockEntity) level.getBlockEntity(jumped);
                var data = timer.saveWithoutMetadata(game.registryAccess());
                require(data.get("lit_time_remaining") instanceof ShortTag original && original.value() > 29_000,
                        "Jump needs a freshly placed burning furnace");
                long timerRevision = BlockRevisions.at(level.getChunkAt(jumped), jumped);
                data.putShort("lit_time_remaining", (short) 1_000);
                var problems = new ProblemReporter.Collector();
                timer.loadWithComponents(TagValueInput.create(problems, game.registryAccess(), data));
                require(problems.isEmpty() && data.equals(timer.saveWithoutMetadata(game.registryAccess()))
                        && BlockRevisions.at(level.getChunkAt(jumped), jumped) == timerRevision,
                        "Jump must alter only the countdown without changing its revision");
                return BlockRevisions.at(level.getChunkAt(running), running);
            });
            require(await(context, mcp, Values.required(build, "action")).get("changed").getAsInt() == 4,
                    "Could not install the runtime fixture");
            var first = repairReport(context, mcp, 4, 0);
            var countdown = difference(first, running);
            require(Values.flag(countdown, "runtimeOnly", false)
                    && countdown.getAsJsonArray("nbtChanges").size() == 1
                    && countdown.getAsJsonArray("nbtChanges").get(0).getAsJsonObject().get("path").toString()
                            .equals("[\"lit_time_remaining\"]"),
                    "Live furnace did not expose the countdown: " + first);
            require(Values.flag(difference(first, manual), "runtimeOnly", false)
                    && !Values.flag(difference(first, stocked), "runtimeOnly", false),
                    "Inventory mutation was mistaken for ticking: " + first);

            var jump = difference(first, jumped);
            var jumpFields = jump.getAsJsonArray("nbtChanges");
            require(!Values.flag(jump, "runtimeOnly", false) && jumpFields.size() == 1
                    && jumpFields.get(0).getAsJsonObject().get("path").toString().equals("[\"lit_time_remaining\"]"),
                    "An impossible first countdown jump was treated as ordinary runtime drift: " + jump);
            requireUnselectable(mcp, first, stocked, running, stocked);
            requireUnselectable(mcp, first, jumped, jumped);
            server.runOnServer(game -> {
                var level = game.overworld();
                var state = level.getBlockState(manual).setValue(BlockStateProperties.HORIZONTAL_FACING,
                        Direction.EAST);
                var player = game.getPlayerList().getPlayers().getFirst();
                require(PlayerEdit.by(player.getUUID(), Set.of(manual),
                        () -> level.setBlock(manual, state, Block.UPDATE_CLIENTS)), "Player fixture edit failed");
            });
            requireUnselectable(mcp, first, manual, running, manual);

            var accepted = mcp.call("action", acceptDifferences(first, running));
            require(accepted.get("pendingVerification").getAsInt() == 1, "Countdown was not selected: " + accepted);
            var checked = repairReport(context, mcp, 3, 1);
            require(!Values.flag(difference(checked, stocked), "runtimeOnly", false)
                    && !Values.flag(difference(checked, jumped), "runtimeOnly", false)
                    && Values.required(difference(checked, manual), "actual").contains("facing=east"),
                    "Recheck lost the inventory, player edit or impossible countdown: " + checked);
            server.runOnServer(game -> {
                var level = game.overworld();
                var furnace = (FurnaceBlockEntity) level.getBlockEntity(stocked);
                var timer = level.getBlockEntity(jumped).saveWithoutMetadata(game.registryAccess());
                require(BlockRevisions.at(level.getChunkAt(running), running) == revision
                        && timer.get("lit_time_remaining") instanceof ShortTag remaining
                        && remaining.value() > 0 && remaining.value() <= 1_000
                        && furnace.getItem(2).is(Items.DIAMOND) && furnace.getItem(2).getCount() == 3
                        && level.getBlockState(manual)
                                .getValue(BlockStateProperties.HORIZONTAL_FACING) == Direction.EAST,
                        "Acceptance rewrote the world");
            });
            mcp.call("action", """
                    {"op":"repair_end","ticket":"%s","reason":"Keep the existing inventory and player edit"}
                    """.formatted(Values.required(checked, "ticket")));
            DesignTest.release(context, mcp);
        } finally {
            server.runOnServer(game -> {
                var level = game.overworld();
                for (var pos : area) {
                    level.removeBlockEntity(pos);
                    level.setBlock(pos, Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS);
                }
            });
            if (!enabled) {
                var current = ScratchTest.admin(context, "get", null, null);
                var settings = current.getAsJsonObject("limits");
                settings.add("revision", current.get("revision"));
                settings.addProperty("nbtEdit", false);
                var restored = ScratchTest.admin(context, "save", null, settings);
                require(restored.has("limits") && !Values.flag(restored.getAsJsonObject("limits"), "nbtEdit", true),
                        "Could not restore NBT editing settings: " + restored);
            }
        }
    }

    private static void checkConnectionAcceptance(ClientGameTestContext context, TestServerContext server,
            StdioClient mcp) {
        var left = new BlockPos(5, 210, 9);
        var right = left.east(3);
        var tail = right.above();
        var filtered = left.above();
        var protectedCell = filtered.east();
        var area = BlockBox.of(left, tail.east());
        focus(context, mcp, area);
        server.runOnServer(game -> {
            for (var pos : area) {
                require(game.overworld().isEmptyBlock(pos), "Connection fixture is occupied at " + pos);
            }
        });

        try {
            var build = mcp.call("build", """
                    {"options":{"pace":1,"interval":25},"protect":[{"from":%s}],"parts":[
                     {"from":%s,"block":"oak_fence"},{"from":%s,"block":"oak_fence"},
                     {"from":%s,"block":"stone"},{"from":%s,"block":"bricks","only":"stone"},
                     {"from":%s,"block":"bricks"}]}
                    """.formatted(Values.point(protectedCell), Values.point(left), Values.point(right),
                    Values.point(tail), Values.point(filtered), Values.point(protectedCell)));
            require(build.get("excludedTotal").getAsInt() == 2, "The fixture needs both exclusion sources: " + build);
            DesignTest.approve(context, mcp);
            context.waitFor(c -> c.level.getBlockState(left).is(Blocks.OAK_FENCE)
                    && c.level.getBlockState(right).is(Blocks.OAK_FENCE), 120);
            long revision = server.computeOnServer(game -> {
                var level = game.overworld();
                require(level.isEmptyBlock(tail), "Verification fixture advanced too soon");
                for (var fence : new BlockPos[]{left, right}) {
                    level.setBlock(fence.east(), Blocks.OAK_FENCE.defaultBlockState(), Block.UPDATE_ALL);
                    require(level.getBlockState(fence).getValue(BlockStateProperties.EAST),
                            "Neighbor placement did not connect the approved fence");
                }
                return BlockRevisions.at(level.getChunkAt(left), left);
            });
            require(await(context, mcp, Values.required(build, "action")).get("changed").getAsInt() == 3,
                    "Connection fixture did not finish");
            var first = repairReport(context, mcp, 2, 0);
            for (var fence : new BlockPos[]{left, right}) {
                var difference = difference(first, fence);
                require(Values.flag(difference, "canAccept", false) && Values.flag(difference, "requiresReplan", false),
                        "Live solver-matched connection could not be accepted without a write: " + difference);
            }

            server.runOnServer(game -> game.overworld().setBlock(
                    right, Blocks.BIRCH_FENCE.defaultBlockState(), Block.UPDATE_ALL));
            requireUnselectable(mcp, first, right, left, right);
            var reread = mcp.call("action", """
                    {"op":"repair_page","ticket":"%s"}
                    """.formatted(Values.required(first, "ticket")));
            require(first.get("differences").equals(reread.get("differences")),
                    "A failed decision changed held verification evidence: " + reread);
            var accepted = mcp.call("action", acceptDifferences(first, left));
            require(accepted.get("pendingVerification").getAsInt() == 1, "Connection was not selected: " + accepted);
            var checked = repairReport(context, mcp, 1, 1);
            require(!Values.flag(difference(checked, right), "canAccept", false)
                    && Values.required(difference(checked, right), "actual").contains("birch_fence"),
                    "Recheck hid the real material change: " + checked);
            server.runOnServer(game -> {
                var level = game.overworld();
                require(level.getBlockState(left).getValue(BlockStateProperties.EAST)
                        && BlockRevisions.at(level.getChunkAt(left), left) == revision,
                        "Accepting a connection wrote to the approved fence");
            });
            var replan = mcp.call("action", """
                    {"op":"repair_replan","ticket":"%s","positions":[%s],"reason":"Use stone for the changed fence"}
                    """.formatted(Values.required(checked, "ticket"), Values.point(right)));
            require(Values.flag(replan, "replan", false), "Missing correction for the selected fence: " + replan);
            mcp.reread(area.min(), area.max());
            var denied = mcp.raw("build", """
                    {"parts":[{"from":%s,"block":"stone"},{"from":%s,"block":"bricks"}]}
                    """.formatted(Values.point(right), Values.point(protectedCell)));
            require(Values.flag(denied, "isError", false), "Same approval lost its explicit protection");
            var correction = mcp.call("build", """
                    {"parts":[{"from":%s,"block":"stone"},{"from":%s,"block":"bricks"}]}
                    """.formatted(Values.point(right), Values.point(filtered)));
            DesignTest.approve(context, mcp);
            require(await(context, mcp, Values.required(correction, "action")).get("changed").getAsInt() == 2,
                    "A temporary filter became a permanent protection");
            HistoryProbe.awaitVerified(context);
            server.runOnServer(game -> {
                var level = game.overworld();
                require(level.getBlockState(right).is(Blocks.STONE) && level.getBlockState(filtered).is(Blocks.BRICKS)
                        && level.isEmptyBlock(protectedCell), "Revised approval did not preserve per-cell intent");
            });
            finish(context, mcp, "build", """
                    {"parts":[{"from":%s,"block":"bricks"}]}
                    """.formatted(Values.point(protectedCell)));
            context.waitFor(c -> c.level.getBlockState(protectedCell).is(Blocks.BRICKS), 120);
            DesignTest.release(context, mcp);
        } finally {
            server.runOnServer(game -> {
                for (var pos : area) {
                    game.overworld().setBlock(pos, Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS);
                }
            });
        }
    }

    private static JsonObject repairReport(ClientGameTestContext context, StdioClient mcp, int remaining,
            int accepted) {
        for (int attempt = 0; attempt < 40; attempt++) {
            var delivery = mcp.raw("context", "{}");
            if (delivery.getAsJsonArray("content").size() > 1) {
                var messages = StdioClient.read(delivery, 1).getAsJsonArray("playerMessages");
                for (var message : messages) {
                    String text = Values.required(message.getAsJsonObject(), "text");
                    if (text.contains("自动验收")) {
                        var report = JsonParser.parseString(text.substring(text.indexOf('{'))).getAsJsonObject();
                        require(report.get("remaining").getAsInt() == remaining
                                && report.get("accepted").getAsInt() == accepted,
                                "Wrong verification report: " + report);
                        return report;
                    }
                }
            }
            context.waitTicks(5);
        }
        throw new AssertionError("Missing world verification report");
    }

    private static JsonObject difference(JsonObject report, BlockPos pos) {
        var at = Values.point(pos);
        for (var element : report.getAsJsonArray("differences")) {
            var difference = element.getAsJsonObject();
            if (at.equals(difference.get("at"))) {
                return difference;
            }
        }
        throw new AssertionError("Missing difference at " + pos + ": " + report);
    }

    private static void requireUnselectable(StdioClient mcp, JsonObject report, BlockPos rejected,
            BlockPos... positions) {
        var result = mcp.call("action", acceptDifferences(report, positions));
        var unselectable = new JsonArray();
        unselectable.add(Values.point(rejected));
        require(unselectable.equals(result.get("unselectable")) && !result.has("pendingVerification"),
                "Acceptance did not reject the obsolete or unsafe evidence: " + result);
    }

    private static String acceptDifferences(JsonObject report, BlockPos... positions) {
        var points = new JsonArray();
        for (var pos : positions) {
            points.add(Values.point(pos));
        }
        return """
                {"op":"repair_accept","ticket":"%s","positions":%s,"reason":"Keep only the verified live result"}
                """.formatted(Values.required(report, "ticket"), points);
    }

    private static void checkProject(ClientGameTestContext context, TestServerContext server, StdioClient mcp) {
        focus(context, mcp, BlockBox.of(new BlockPos(5, 180, 1), new BlockPos(7, 190, 12)));
        server.runOnServer(game -> {
            var level = game.overworld();
            for (var pos : BlockBox.of(new BlockPos(5, 180, 1), new BlockPos(7, 190, 12))) {
                require(level.getBlockState(pos).isAir(), "Site fixture is not empty at " + pos);
            }

            level.setBlock(new BlockPos(5, 180, 1), Blocks.OAK_DOOR.defaultBlockState(), 2);
            level.setBlock(new BlockPos(5, 181, 1), Blocks.OAK_DOOR.defaultBlockState()
                    .setValue(DoorBlock.HALF, DoubleBlockHalf.UPPER), 2);
            level.setBlock(new BlockPos(6, 182, 1), Blocks.STONE.defaultBlockState(), 2);
        });
        survey(mcp);
        server.runOnServer(game -> {
            var level = game.overworld();
            level.setBlock(new BlockPos(5, 180, 1), Blocks.AIR.defaultBlockState(), 2);
            level.setBlock(new BlockPos(5, 181, 1), Blocks.AIR.defaultBlockState(), 2);
            level.setBlock(new BlockPos(7, 180, 1), Blocks.OAK_DOOR.defaultBlockState(), 2);
            level.setBlock(new BlockPos(7, 181, 1), Blocks.OAK_DOOR.defaultBlockState()
                    .setValue(DoorBlock.HALF, DoubleBlockHalf.UPPER), 2);
            // These changes need a fresh survey but do not belong to a player.
            level.setBlock(new BlockPos(5, 183, 1), Blocks.COPPER_BLOCK.defaultBlockState(), 2);
            level.setBlock(new BlockPos(6, 183, 1), Blocks.COPPER_BLOCK.defaultBlockState(), 2);
            var player = game.getPlayerList().getPlayers().getFirst();
            require(player.gameMode.destroyBlock(new BlockPos(6, 182, 1)), "Vanilla manual break failed");
        });
        manualEdit(context, new BlockPos(5, 182, 1), Blocks.GOLD_BLOCK);
        manualEdit(context, new BlockPos(7, 182, 1), Blocks.GOLD_BLOCK);
        manualUndo(context, new BlockPos(7, 182, 1), Blocks.AIR);
        mcp.expectChanged("""
                {"parts":[{"from":[5,183,1],"block":"stone_bricks"}]}
                """, new BlockPos(5, 183, 1));
        requireStaleConnection(mcp, 5, 180);
        var heightmap = mcp.call("survey", """
                {"from":[5,180,1],"to":[7,184,1],"mode":"heightmap","step":2,"load":false}
                """);
        require(heightmap.get("sampledColumns").getAsInt() == 2,
                "Heightmap did not skip the middle column: " + heightmap);
        requireStaleConnection(mcp, 6, 183);
        requireStaleConnection(mcp, 5, 180);
        var overview = mcp.call("survey", """
                {"from":[5,64,1],"to":[28,184,12],"mode":"heightmap","load":false}
                """);
        require(overview.get("step").getAsInt() == 2 && overview.get("sampledColumns").getAsInt() == 91
                && overview.get("unsampledColumns").getAsInt() == 197,
                "Large survey did not automatically skip the middle column: " + overview);
        requireStaleConnection(mcp, 6, 183);
        requireStaleConnection(mcp, 5, 180);
        var detail = mcp.call("survey", """
                {"from":[5,64,1],"to":[28,184,12],"mode":"heightmap","load":false,"options":{"detail":true}}
                """);
        require(detail.has("topY") && detail.has("waterSurfaceY")
                && detail.get("axes").equals(overview.get("axes"))
                && detail.get("volume").equals(overview.get("volume"))
                && detail.get("legend").equals(overview.get("legend"))
                && detail.get("sampledColumns").equals(overview.get("sampledColumns"))
                && detail.get("unsampledColumns").equals(overview.get("unsampledColumns")),
                "Detailed overview lost its grid or coverage: " + detail);
        SurveyTest.compareHeightmap(overview, detail);
        LoggerFactory.getLogger(SiteAuditTest.class).info(
                "Heightmap overview: compact={} characters, detail={} characters, bands={}",
                overview.toString().length(), detail.toString().length(),
                overview.has("bands") ? overview.getAsJsonArray("bands").size() : 0);
        finish(context, mcp, "build", """
                {"options":{"depends":[[5,183,1]]},"parts":[{"from":[5,184,1],"block":"stone_bricks"}]}
                """);
        DesignTest.reclaim(context, mcp);
        var terrain = mcp.call("survey", """
                {"from":[5,180,1],"to":[5,184,1],"mode":"terrain","load":false}
                """);
        require(terrain.get("groundColumnsMeasured").getAsInt() == 1, "Terrain surface was not measured: " + terrain);
        requireStaleConnection(mcp, 5, 180);
        survey(mcp);
        finish(context, mcp, "build", """
                {"options":{"depends":[[5,180,1],[7,180,1]]},"parts":[{"from":[6,183,1],"block":"stone_bricks"}]}
                """);
        var latest = mcp.call("project", "{\"op\":\"resume\"}");
        require(latest.get("playerChanges").getAsInt() == 3, "World update treated as a hand edit: " + latest);
        var playerId = context.computeOnClient(client -> client.player.getUUID().toString());
        for (var author : latest.getAsJsonArray("changedBy")) {
            require(author.getAsString().equals(playerId), "Manual edit attributed to the wrong player");
        }

        mcp.reread(new BlockPos(5, 182, 1), new BlockPos(7, 183, 1));
        finish(context, mcp, "build", """
                {"parts":[{"from":[5,183,1],"block":"stone_bricks"}]}
                """);
        mcp.changeProtection("""
                {"op":"put","kind":"protect","name":"hole","area":{"from":[6,182,1],"to":[6,182,1]}}
                """);
        DesignTest.reclaim(context, mcp);
        var fresh = mcp.call("build",
                """
                        {"parts":[{"from":[5,182,1],"to":[7,182,1],"block":"stone_bricks"}],"protect":[{"from":[7,182,1],"to":[7,182,1]}]}
                        """);
        require(fresh.get("planned").getAsInt() == 1 && fresh.get("excludedTotal").getAsInt() == 2,
                "Reread did not preserve explicit protections: " + fresh);
        DesignTest.approve(context, mcp);
        require(await(context, mcp, fresh.get("action").getAsString()).get("changed").getAsInt() == 1,
                "Reread target was not built");
        server.runOnServer(game -> {
            require(game.overworld().getBlockState(new BlockPos(6, 182, 1)).isAir()
                    && game.overworld().getBlockState(new BlockPos(7, 182, 1)).isAir(), "Retained cells changed");
        });

        HistoryProbe.awaitVerified(context);
        DesignTest.reclaim(context, mcp);
        checkRereadAfterWorldChange(context, server, mcp);
        DesignTest.reclaim(context, mcp);
        checkRedstonePropagation(context, server, mcp);
        checkWalkSurvey(server, mcp);

        DesignTest.reclaim(context, mcp);
        var excluded = mcp.call("build", """
                {"protect":[{"from":[5,186,1],"to":[7,186,12]}],"parts":[
                 {"from":[5,186,1],"to":[7,186,12],"block":"stone"},
                 {"from":[5,187,1],"block":"stone"}]}
                """);
        String excludedId = excluded.get("action").getAsString();
        require(excluded.get("excludedTotal").getAsInt() == 36, "Missing planned exclusions: " + excluded);
        DesignTest.approve(context, mcp);
        var status = await(context, mcp, excludedId);
        HistoryProbe.awaitVerified(context);
        require(status.get("excludedTotal").getAsInt() == 36, "Status lost exclusions: " + status);
        Set<String> positions = new HashSet<>();
        int offset = 0;
        do {
            var page = mcp.call("action", """
                    {"op":"details","action":"%s","options":{"offset":%d,"limit":20}}
                    """.formatted(excludedId, offset));
            for (var entry : page.getAsJsonArray("excluded")) {
                require(positions.add(entry.getAsJsonObject().getAsJsonArray("at").toString()),
                        "Duplicate exclusion: " + page);
            }

            offset = page.has("excludedNextOffset") ? page.get("excludedNextOffset").getAsInt() : -1;
        } while (offset >= 0);
        require(positions.size() == 36, "Incomplete exclusion pages: " + positions);
        for (int x = 5; x <= 7; x++) {
            for (int z = 1; z <= 12; z++) {
                require(positions.contains("[" + x + ",186," + z + "]"), "Missing exclusion at " + x + ",186," + z);
            }
        }

        DesignTest.reclaim(context, mcp);
        var plan = mcp.call("build", """
                {"label":"Audit palette","parts":[{"from":[5,188,1],"to":[7,188,1],"block":"stone"}]}
                """);
        String first = plan.get("action").getAsString();
        var denied = mcp.rejectedAction("""
                {"op":"replace_remaining","action":"%s","block":"gold_block",
                 "area":{"from":[6,188,1],"to":[7,188,1]},"options":{"only":"stone"}}
                """.formatted(first));
        require(denied.has("isError"), "A model could patch a palette outside the draft workflow: " + denied);
        var initial = mcp.call("action", "{\"op\":\"parameters\",\"action\":\"" + first + "\"}");
        require(initial.getAsJsonArray("parts").get(0).getAsJsonObject().get("block").getAsString().equals("stone"),
                "Declined patch changed the original input: " + initial);
        context.runOnClient(c -> AtelierClient.session().design().discard());
        context.waitFor(c -> !AtelierClient.session().design().hasDraft(), 120);
        DesignTest.reclaim(context, mcp);
        var revised = mcp.call("build", """
                {"label":"Audit palette","parts":[{"from":[5,188,1],"block":"stone"},
                {"from":[6,188,1],"to":[7,188,1],"block":"gold_block"}]}
                """);
        String id = revised.get("action").getAsString();
        var parameters = mcp.call("action", "{\"op\":\"parameters\",\"action\":\"" + id + "\"}");
        var parts = parameters.getAsJsonArray("parts");
        var amendment = parts.get(1).getAsJsonObject();
        require(parts.size() == 2 && parts.get(0).getAsJsonObject().get("block").getAsString().equals("stone")
                && amendment.get("block").getAsString().contains("gold_block")
                && amendment.getAsJsonArray("from").toString().equals("[6,188,1]")
                && amendment.getAsJsonArray("to").toString().equals("[7,188,1]"),
                "Revised palette parameters lost: " + parameters);
        DesignTest.approve(context, mcp);
        require(await(context, mcp, id).get("changed").getAsInt() == 3, "Palette build failed");
        server.runOnServer(game -> {
            var level = game.overworld();
            require(level.getBlockState(new BlockPos(5, 188, 1)).is(Blocks.STONE)
                    && level.getBlockState(new BlockPos(6, 188, 1)).is(Blocks.GOLD_BLOCK)
                    && level.getBlockState(new BlockPos(7, 188, 1)).is(Blocks.GOLD_BLOCK), "Scoped palette differs");
        });

        HistoryProbe.awaitVerified(context);
        var undo = HistoryProbe.playerAction(context, "{\"op\":\"undo\"}");
        require(await(context, mcp, undo.get("action").getAsString()).get("changed").getAsInt() == 3,
                "Implicit undo did not restore palette");
        server.runOnServer(game -> {
            for (int x = 5; x <= 7; x++) {
                require(game.overworld().getBlockState(new BlockPos(x, 188, 1)).isAir(),
                        "Undo left a palette block at " + x);
            }
        });
        var redo = HistoryProbe.playerAction(context, "{\"op\":\"redo\"}");
        require(await(context, mcp, redo.get("action").getAsString()).get("changed").getAsInt() == 3,
                "Implicit redo did not restore palette");
        server.runOnServer(game -> {
            var level = game.overworld();
            require(level.getBlockState(new BlockPos(5, 188, 1)).is(Blocks.STONE)
                    && level.getBlockState(new BlockPos(6, 188, 1)).is(Blocks.GOLD_BLOCK)
                    && level.getBlockState(new BlockPos(7, 188, 1)).is(Blocks.GOLD_BLOCK), "Redo lost amended palette");
        });

        var local = mcp.call("project", "{\"op\":\"history\"}");
        require(local.getAsJsonArray("history").asList().stream().anyMatch(a -> a.getAsJsonObject()
                .get("action").getAsString().equals(id)), "Revised palette missing from project history: " + local);
        var anchors = AtelierClient.session().anchors();
        context.waitFor(c -> !anchors.hasLocks(), 200);
        int other = context.computeOnClient(c -> {
            require(anchors.add(new BlockPos(26, 185, 7)), "Could not add the disjoint area");
            return anchors.lastId();
        });
        var separate = mcp.call("project", "{\"op\":\"history\",\"region\":" + other + "}");
        require(separate.get("actionCount").getAsInt() == 0 && separate.getAsJsonArray("history").isEmpty(),
                "Disjoint area inherited another project's receipts: " + separate);
        context.runOnClient(c -> {
            anchors.remove(anchors.managed().indexOf(anchors.find(other)));
            require(anchors.find(other) == null, "Disjoint area was not removed");
        });
        server.runOnServer(game -> {
            for (var pos : BlockBox.of(new BlockPos(5, 180, 1), new BlockPos(7, 190, 12))) {
                game.overworld().setBlock(pos, Blocks.AIR.defaultBlockState(), 2);
            }
        });
    }

    private static void requireStaleConnection(StdioClient mcp, int x, int y) {
        mcp.expectChanged("""
                {"options":{"depends":[[%d,%d,1]]},"parts":[{"from":[6,184,1],"block":"stone_bricks"}]}
                """.formatted(x, y), new BlockPos(x, y, 1));
    }

    private static void checkRereadAfterWorldChange(ClientGameTestContext context, TestServerContext server,
            StdioClient mcp) {
        var manual = new BlockPos(5, 185, 1);
        var later = new BlockPos(6, 185, 1);
        manualEdit(context, manual, Blocks.GOLD_BLOCK);
        manualEdit(context, later, Blocks.GOLD_BLOCK);
        mcp.reread(manual, later);
        server.runOnServer(game -> game.overworld().setBlock(later, Blocks.COPPER_BLOCK.defaultBlockState(), 2));
        mcp.expectChanged("""
                {"parts":[{"from":[5,185,1],"to":[6,185,1],"block":"stone_bricks"}]}
                """, later);
        finish(context, mcp, "build", """
                {"parts":[{"from":[5,185,1],"block":"stone_bricks"}]}
                """);
        server.runOnServer(game -> {
            var level = game.overworld();
            require(level.getBlockState(manual).is(Blocks.STONE_BRICKS)
                    && level.getBlockState(later).is(Blocks.COPPER_BLOCK),
                    "The new world change was overwritten or the reread cell was not built");
        });
        mcp.call("section", """
                {"from":[6,185,1],"to":[6,185,1],"load":false}
                """);
        finish(context, mcp, "build", """
                {"parts":[{"from":[6,185,1],"block":"stone_bricks"}]}
                """);
    }

    private static void checkRedstonePropagation(ClientGameTestContext context, TestServerContext server,
            StdioClient mcp) {
        var lever = new BlockPos(5, 189, 12);
        var wire = new BlockPos(6, 189, 12);
        server.runOnServer(game -> {
            var level = game.overworld();
            level.setBlock(lever.below(), Blocks.STONE.defaultBlockState(), 3);
            level.setBlock(wire.below(), Blocks.STONE.defaultBlockState(), 3);
            level.setBlock(lever, Blocks.LEVER.defaultBlockState().setValue(LeverBlock.FACE, AttachFace.FLOOR), 3);
            level.setBlock(wire, Blocks.REDSTONE_WIRE.defaultBlockState(), 3);
            require(level.getBlockState(wire).getValue(RedStoneWireBlock.POWER) == 0, "Wire started powered");
        });
        String section = """
                {"from":[5,189,12],"to":[6,189,12],"load":false}
                """;
        mcp.call("section", section);
        server.runOnServer(game -> {
            var level = game.overworld();
            var player = game.getPlayerList().getPlayers().getFirst();
            player.gameMode.useItemOn(player, level, ItemStack.EMPTY, InteractionHand.MAIN_HAND,
                    new BlockHitResult(Vec3.atCenterOf(lever), Direction.UP, lever, false));
            require(level.getBlockState(lever).getValue(LeverBlock.POWERED)
                    && level.getBlockState(wire).getValue(RedStoneWireBlock.POWER) > 0,
                    "Player use did not synchronously power the wire");
        });
        mcp.expectChanged("""
                {"parts":[{"from":[6,189,12],"block":"stone_bricks"}]}
                """, new BlockPos(6, 189, 12));
        mcp.call("section", section);
        var refreshed = mcp.call("build", """
                {"parts":[{"from":[5,189,12],"to":[6,189,12],"block":"stone_bricks"}]}
                """);
        require(refreshed.get("planned").getAsInt() == 2,
                "Using a lever should not create a manual placement mark: " + refreshed);
        DesignTest.approve(context, mcp);
        require(await(context, mcp, refreshed.get("action").getAsString()).get("changed").getAsInt() == 2,
                "The refreshed lever and wire positions were not built");
        HistoryProbe.awaitVerified(context);
        server.runOnServer(game -> {
            var level = game.overworld();
            require(level.getBlockState(lever).is(Blocks.STONE_BRICKS)
                    && level.getBlockState(wire).is(Blocks.STONE_BRICKS),
                    "The lever or wire was incorrectly protected after an interaction");
        });
    }

    private static void checkFencePlacement(ClientGameTestContext context, TestServerContext server, StdioClient mcp) {
        var oldFence = new BlockPos(5, 202, 7);
        var newFence = oldFence.east();
        focus(context, mcp, BlockBox.of(oldFence, newFence));
        server.runOnServer(game -> {
            var level = game.overworld();
            require(level.getBlockState(oldFence).isAir() && level.getBlockState(newFence).isAir(),
                    "Fence fixture is occupied");
            level.setBlock(oldFence, Blocks.OAK_FENCE.defaultBlockState(), Block.UPDATE_CLIENTS);
        });

        try {
            String section = """
                    {"from":%s,"to":%s,"load":false}
                    """.formatted(Values.point(oldFence), Values.point(newFence));
            exact(mcp, section);
            String author = server.computeOnServer(game -> {
                var level = game.overworld();
                var player = game.getPlayerList().getPlayers().getFirst();
                var before = level.getBlockState(oldFence);
                require(before.equals(Blocks.OAK_FENCE.defaultBlockState()) && level.getBlockState(newFence).isAir(),
                        "The old fence must start isolated and the landing cell must start empty");
                var hit = new BlockHitResult(Vec3.atCenterOf(oldFence).add(0.125, 0, 0), Direction.EAST,
                        oldFence, false);
                require(placeBlock(player, Items.OAK_FENCE, hit), "Vanilla fence placement failed");

                var oldAfter = level.getBlockState(oldFence);
                var newAfter = level.getBlockState(newFence);
                require(oldAfter.equals(before.setValue(BlockStateProperties.EAST, true))
                        && newAfter.is(Blocks.OAK_FENCE) && newAfter.getValue(BlockStateProperties.WEST),
                        "Fence placement did not land in the next cell and connect to the old fence");
                return player.getUUID().toString();
            });

            requirePlayerChanges(mcp, author, Set.of(newFence));
            requireFencePreview(context, mcp, oldFence, newFence, false);
            exact(mcp, section);
            requirePlayerChanges(mcp, author, Set.of(newFence));
            requireFencePreview(context, mcp, oldFence, newFence, true);
        } finally {
            server.runOnServer(game -> {
                var level = game.overworld();
                level.setBlock(oldFence, Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS);
                level.setBlock(newFence, Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS);
            });
        }
    }

    private static void checkPairedAndInPlacePlacement(ClientGameTestContext context, TestServerContext server,
            StdioClient mcp) {
        var door = new BlockPos(5, 202, 9);
        var slab = door.east();
        var fixture = BlockBox.of(door.below(), slab.above());
        focus(context, mcp, fixture);
        server.runOnServer(game -> {
            var level = game.overworld();

            for (var pos : fixture) {
                require(level.getBlockState(pos).isAir(), "Placement fixture is occupied at " + pos);
            }
            level.setBlock(door.below(), Blocks.STONE.defaultBlockState(), Block.UPDATE_CLIENTS);
            level.setBlock(slab, Blocks.STONE_SLAB.defaultBlockState().setValue(BlockStateProperties.SLAB_TYPE,
                    SlabType.BOTTOM), Block.UPDATE_CLIENTS);
        });

        try {
            exact(mcp, """
                    {"from":%s,"to":%s,"load":false}
                    """.formatted(Values.point(door.below()), Values.point(slab.above())));
            String author = server.computeOnServer(game -> {
                var level = game.overworld();
                var player = game.getPlayerList().getPlayers().getFirst();
                var support = door.below();
                require(placeBlock(player, Items.OAK_DOOR, new BlockHitResult(Vec3.atCenterOf(support).add(0, 0.5, 0),
                        Direction.UP, support, false)), "Vanilla door placement failed");
                var lower = level.getBlockState(door);
                var upper = level.getBlockState(door.above());
                require(lower.is(Blocks.OAK_DOOR) && lower.getValue(DoorBlock.HALF) == DoubleBlockHalf.LOWER
                        && upper.equals(lower.setValue(DoorBlock.HALF, DoubleBlockHalf.UPPER)),
                        "Vanilla placement did not create a paired door");
                require(placeBlock(player, Items.STONE_SLAB,
                        new BlockHitResult(Vec3.atCenterOf(slab), Direction.UP, slab, false)),
                        "Vanilla slab stacking failed");
                var stacked = level.getBlockState(slab);
                require(stacked.is(Blocks.STONE_SLAB)
                        && stacked.getValue(BlockStateProperties.SLAB_TYPE) == SlabType.DOUBLE
                        && level.getBlockState(slab.above()).isAir(),
                        "Slab did not stack in place");
                return player.getUUID().toString();
            });

            requirePlayerChanges(mcp, author, Set.of(door, door.above(), slab));
            mcp.call("action", "{\"op\":\"finish\"}");
        } finally {
            server.runOnServer(game -> {
                for (var pos : fixture) {
                    game.overworld().setBlock(pos, Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS);
                }
            });
        }
    }

    private static void requirePlayerChanges(StdioClient mcp, String author, Set<BlockPos> targets) {
        var resume = mcp.call("project", "{\"op\":\"resume\"}");
        require(resume.has("playerChanges") && resume.get("playerChanges").getAsInt() == targets.size()
                && resume.getAsJsonArray("changedPositions").size() == targets.size()
                && resume.getAsJsonArray("changedPositions").asList().stream()
                        .map(entry -> Values.point(entry, "changedPositions"))
                        .collect(Collectors.toSet()).equals(targets)
                && resume.getAsJsonArray("changedBy").size() == targets.size()
                && resume.getAsJsonArray("changedBy").asList().stream()
                        .allMatch(entry -> entry.isJsonPrimitive() && author.equals(entry.getAsString())),
                "Only the player's direct edits should be attributed: " + resume);
    }

    private static void requireFencePreview(ClientGameTestContext context, StdioClient mcp, BlockPos oldFence,
            BlockPos newFence, boolean reread) {
        var request = """
                {"parts":[{"from":%s,"to":%s,"block":"stone_bricks"}]}
                """.formatted(Values.point(oldFence), Values.point(newFence));
        if (!reread) {
            mcp.expectChanged(request, oldFence, newFence);
            return;
        }

        var receipt = mcp.call("build", request);
        try {
            require(receipt.get("planned").getAsInt() == 2, "Reread must include both fence cells: " + receipt);
        } finally {
            context.runOnClient(c -> AtelierClient.session().design().discard());
            context.waitFor(c -> !AtelierClient.session().design().hasDraft(), 120);
        }
    }

    private static boolean placeBlock(ServerPlayer player, Item item, BlockHitResult hit) {
        var oldStack = player.getItemInHand(InteractionHand.MAIN_HAND);
        var stack = new ItemStack(item);
        try {
            player.setItemInHand(InteractionHand.MAIN_HAND, stack);
            return player.gameMode.useItemOn(player, player.level(), stack, InteractionHand.MAIN_HAND, hit)
                    .consumesAction();
        } finally {
            player.setItemInHand(InteractionHand.MAIN_HAND, oldStack);
        }
    }

    private static void checkWalkSurvey(TestServerContext server, StdioClient mcp) {
        server.runOnServer(game -> {
            for (int x = 5; x <= 7; x++) {
                game.overworld().setBlock(new BlockPos(x, 190, 10), Blocks.STONE.defaultBlockState(), 2);
            }
        });
        var walk = mcp.call("survey", """
                {"mode":"walk","from":[7,190,10],"to":[5,190,10],"load":false}
                """);
        require(walk.get("connected").getAsBoolean() && walk.get("steps").getAsInt() == 2
                && walk.getAsJsonArray("from").toString().equals("[7,190,10]")
                && walk.getAsJsonObject("bounds").getAsJsonArray("min").toString().equals("[1,188,6]")
                && walk.getAsJsonObject("bounds").getAsJsonArray("max").toString().equals("[11,194,14]"),
                "Survey walk did not preserve the endpoint order and default bounds: " + walk);
        var bounded = mcp.call("survey", """
                {"mode":"walk","from":[7,190,10],"to":[5,190,10],"load":false,
                 "options":{"area":{"from":[5,190,10],"to":[7,192,10]},"detail":true}}
                """);
        require(bounded.get("connected").getAsBoolean() && bounded.get("steps").getAsInt() == 2
                && bounded.get("reachablePositions").getAsInt() == 3
                && bounded.getAsJsonObject("bounds").getAsJsonArray("max").toString().equals("[7,192,10]"),
                "Survey walk did not honor the explicit search bounds: " + bounded);
    }

    private static void checkBucketEdits(ClientGameTestContext context, TestServerContext server, StdioClient mcp) {
        var pickup = new BlockPos(5, 196, 7);
        var pour = new BlockPos(10, 196, 7);
        var flow = pour.east();
        var targets = Set.of(pickup, pour, flow);
        var fixture = BlockBox.of(pickup.offset(-1, -1, -1), flow.offset(1, 3, 1));
        var section = """
                {"from":%s,"to":%s,"load":false}
                """.formatted(Values.point(pickup.below()), Values.point(flow));
        focus(context, mcp, fixture);
        server.runOnServer(game -> {
            for (var pos : fixture) {
                require(game.overworld().getBlockState(pos).isAir(), "Bucket fixture is occupied at " + pos);
            }
        });

        try {
            server.runOnServer(game -> {
                var level = game.overworld();
                for (var target : targets) {
                    level.setBlock(target.below(), Blocks.STONE.defaultBlockState(), Block.UPDATE_CLIENTS);
                    for (var direction : Direction.Plane.HORIZONTAL) {
                        var neighbor = target.relative(direction);
                        if (!targets.contains(neighbor)) {
                            level.setBlock(neighbor, Blocks.STONE.defaultBlockState(), Block.UPDATE_CLIENTS);
                        }
                    }
                }

                level.setBlock(pickup, Blocks.WATER.defaultBlockState(), Block.UPDATE_ALL);
                require(level.getFluidState(pickup).isSource(), "The pickup basin needs an isolated water source");
            });
            exact(mcp, section);
            String author = server.computeOnServer(game -> {
                var level = game.overworld();
                var player = game.getPlayerList().getPlayers().getFirst();
                require(player.level() == level && level.getBlockState(pour).isAir()
                        && level.getBlockState(flow).isAir(), "The receiving basin must start dry");
                require(!useBucket(player, pour, Items.BUCKET), "An empty bucket interacted with the dry basin");
                require(useBucket(player, pickup, Items.BUCKET) && level.getBlockState(pickup).isAir(),
                        "An empty bucket did not remove its water source");
                require(useBucket(player, pour, Items.WATER_BUCKET) && level.getFluidState(pour).isSource(),
                        "A full bucket did not place a water source");
                return player.getUUID().toString();
            });

            context.waitFor(client -> !client.level.getFluidState(flow).isEmpty(), 200);
            server.runOnServer(game -> {
                var level = game.overworld();
                require(level.getBlockState(pickup).isAir() && level.getFluidState(pour).isSource()
                        && level.getBlockState(flow).is(Blocks.WATER) && !level.getFluidState(flow).isSource(),
                        "The basins did not retain the pickup gap, poured source and flowing neighbor");
            });

            exact(mcp, section);
            requirePlayerChanges(mcp, author, Set.of(pickup, pour));

            var bucketTargets = """
                    {"from":%s,"block":"stone_bricks"},{"from":%s,"block":"stone_bricks"}
                    """.formatted(Values.point(pickup), Values.point(pour));
            var receipt = mcp.call("build", """
                    {"parts":[{"from":%s,"block":"stone_bricks"}]}
                    """.formatted(Values.point(flow)));
            DesignTest.approve(context, mcp);
            var built = await(context, mcp, receipt.get("action").getAsString());
            require(built.get("phase").getAsString().equals("complete") && built.get("changed").getAsInt() == 1,
                    "Construction should change only the flowing neighbor: " + built);
            server.runOnServer(game -> {
                var level = game.overworld();
                require(level.getBlockState(pickup).isAir() && level.getFluidState(pour).isSource()
                        && level.getBlockState(flow).is(Blocks.STONE_BRICKS), "The bucket edits were not preserved");
            });

            HistoryProbe.awaitVerified(context);
            mcp.reread(pickup, pickup);
            mcp.reread(pour, pour);
            finish(context, mcp, "build", "{\"parts\":[" + bucketTargets + "]}");
            server.runOnServer(game -> require(game.overworld().getBlockState(pickup).is(Blocks.STONE_BRICKS)
                    && game.overworld().getBlockState(pour).is(Blocks.STONE_BRICKS),
                    "Reread bucket edits were not built"));
        } finally {
            server.runOnServer(game -> {
                for (var pos : fixture) {
                    game.overworld().setBlock(pos, Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS);
                }
            });
        }
    }

    private static boolean useBucket(ServerPlayer player, BlockPos pos, Item item) {
        var oldPosition = player.position();
        float oldPitch = player.getXRot();
        var inventory = player.getInventory();
        // Creative pickup can add the filled bucket to a spare inventory slot.
        var oldItems = IntStream.range(0, inventory.getContainerSize()).mapToObj(slot -> inventory.getItem(slot).copy())
                .toList();
        try {
            player.setPos(pos.getX() + 0.5, pos.getY() + 1, pos.getZ() + 0.5);
            player.setXRot(90);
            var stack = new ItemStack(item);
            player.setItemInHand(InteractionHand.MAIN_HAND, stack);
            return player.gameMode.useItem(player, player.level(), stack, InteractionHand.MAIN_HAND).consumesAction();
        } finally {
            for (int slot = 0; slot < oldItems.size(); slot++) {
                inventory.setItem(slot, oldItems.get(slot));
            }

            player.setPos(oldPosition);
            player.setXRot(oldPitch);
        }
    }

    static void manualEdit(ClientGameTestContext context, BlockPos pos, Block block) {
        context.runOnClient(client -> {
            var region = new ChunkedBlockRegion();
            region.addBlock(pos, block.defaultBlockState());
            RegionHelper.pushBlockRegionChange(region, "Player adjustment");
        });
        context.waitFor(client -> client.level.getBlockState(pos).is(block), 200);
        context.waitTicks(3);
    }

    static void manualUndo(ClientGameTestContext context, BlockPos pos, Block expected) {
        context.runOnClient(client -> Dispatcher.setHistoryPosition(Dispatcher.getHistoryPosition(false) - 1));
        context.waitFor(client -> client.level.getBlockState(pos).is(expected), 200);
        context.waitTicks(3);
    }

    private static void survey(StdioClient mcp) {
        complete(mcp.call("survey", """
                {"from":[5,180,1],"to":[7,190,12],"mode":"summary","load":true}
                """));
    }

    private static void exact(StdioClient mcp, String args) {
        complete(mcp.call("section", args));
    }

    private static void complete(JsonObject report) {
        require(report.get("ok").getAsBoolean() && report.getAsJsonObject("volume").get("unknown").getAsInt() == 0,
                "Survey incomplete: " + report);
    }

    private static void finish(ClientGameTestContext context, StdioClient mcp, String tool, String args) {
        DesignTest.reclaim(context, mcp);
        var receipt = mcp.call(tool, args);
        DesignTest.approve(context, mcp);
        var result = await(context, mcp, receipt.get("action").getAsString());
        require(result.get("phase").getAsString().equals("complete") && result.get("changed").getAsInt() > 0,
                "Action failed: " + result);
        HistoryProbe.awaitVerified(context);
    }

    private static JsonObject await(ClientGameTestContext context, StdioClient mcp, String id) {
        for (int i = 0; i < 120; i++) {
            var status = mcp.call("action", "{\"op\":\"status\",\"action\":\"" + id + "\"}");
            String phase = status.get("phase").getAsString();
            if (!phase.equals("queued") && !phase.equals("running") && !phase.equals("preview")) {
                return status;
            }

            context.waitTicks(2);
        }
        throw new AssertionError("Action timed out: " + id);
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
