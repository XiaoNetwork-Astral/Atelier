package me.bluefunny.atelier.test;

import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.moulberry.axiom.render.regions.ChunkedBlockRegion;
import com.moulberry.axiom.utils.RegionHelper;
import com.moulberry.axiom.world_modification.Dispatcher;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestServerContext;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.LeverBlock;
import net.minecraft.world.level.block.RedStoneWireBlock;
import net.minecraft.world.level.block.state.properties.AttachFace;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import me.bluefunny.atelier.protocol.Values;

/** Exercises survey, ownership and history through the published MCP interface. */
final class SiteAuditTest {
    private SiteAuditTest() {
    }

    static void run(ClientGameTestContext context, TestServerContext server, StdioClient mcp) {
        String previous = mcp.call("project", "{\"op\":\"resume\"}").get("project").getAsString();
        try {
            checkProject(context, server, mcp);
            org.slf4j.LoggerFactory.getLogger(SiteAuditTest.class).info(
                    "Atelier verified pre-order survey conflicts, manual edits, 36 exclusions, scoped amendments and" +
                            " project isolation");
            checkBucketEdits(context, server, mcp);
            org.slf4j.LoggerFactory.getLogger(SiteAuditTest.class).info(
                    "Atelier verified bucket edit attribution, natural water flow and local release");
            checkFencePlacement(server, mcp);
            checkPairedAndInPlacePlacement(server, mcp);
            org.slf4j.LoggerFactory.getLogger(SiteAuditTest.class).info(
                    "Atelier verified placement protection, fence neighbor reread, paired doors and slab stacking");
        } finally {
            var select = new JsonObject();
            select.addProperty("op", "select");
            select.addProperty("project", previous);
            mcp.call("project", select.toString());
        }
    }

    private static void checkProject(ClientGameTestContext context, TestServerContext server, StdioClient mcp) {
        String project = "site-audit-" + UUID.randomUUID();
        mcp.call("project", "{\"op\":\"select\",\"project\":\"" + project + "\"}");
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
        var unobserved = mcp.call("build", """
                {"parts":[{"from":[5,183,1],"block":"stone_bricks"}]}
                """);
        require(unobserved.get("planned").getAsInt() == 0 && unobserved.toString().contains("changed since survey"),
                "An unobserved change must be read before overwriting it");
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
        org.slf4j.LoggerFactory.getLogger(SiteAuditTest.class).info(
                "Heightmap overview: compact={} characters, detail={} characters, bands={}",
                overview.toString().length(), detail.toString().length(),
                overview.has("bands") ? overview.getAsJsonArray("bands").size() : 0);
        finish(context, mcp, "build", """
                {"options":{"depends":[[5,183,1]]},"parts":[{"from":[5,184,1],"block":"stone_bricks"}]}
                """);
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
        require(latest.get("protectedChanges").getAsInt() == 3, "World update treated as a hand edit: " + latest);
        var playerId = context.computeOnClient(client -> client.player.getUUID().toString());
        for (var author : latest.getAsJsonArray("changedBy")) {
            require(author.getAsString().equals(playerId), "Manual edit attributed to the wrong player");
        }
        var protectedEdit = mcp.call("build", """
                {"parts":[{"from":[5,182,1],"to":[7,182,1],"block":"stone_bricks"},
                          {"from":[5,183,1],"block":"stone_bricks"}]}
                """);
        require(protectedEdit.get("excludedTotal").getAsInt() == 3 && protectedEdit.get("planned").getAsInt() == 1,
                "Manual edit, hole or ABA was not protected: " + protectedEdit);
        require(await(context, mcp, protectedEdit.get("action").getAsString()).get("changed").getAsInt() == 1,
                "Unchanged cell was not built");
        mcp.call("project", """
                {"op":"put","kind":"protect","name":"hole","area":{"from":[6,182,1],"to":[6,182,1]}}
                """);
        var release = mcp.call("action", """
                {"op":"release","area":{"from":[5,182,1],"to":[7,182,1]},
                 "options":{"keep":[{"from":[7,182,1],"to":[7,182,1]}]}}
                """);
        require(release.get("released").getAsInt() == 1, "Release ignored retained cells: " + release);
        var afterRelease = mcp.call("build", """
                {"parts":[{"from":[5,182,1],"to":[7,182,1],"block":"stone_bricks"}]}
                """);
        require(afterRelease.get("planned").getAsInt() == 1 && afterRelease.get("excludedTotal").getAsInt() == 2,
                "Release did not preserve keep and project protection: " + afterRelease);
        require(await(context, mcp, afterRelease.get("action").getAsString()).get("changed").getAsInt() == 1,
                "Released cell was not built");
        server.runOnServer(game -> {
            require(game.overworld().getBlockState(new BlockPos(6, 182, 1)).isAir()
                    && game.overworld().getBlockState(new BlockPos(7, 182, 1)).isAir(), "Retained cells changed");
        });
        checkReleaseAfterWorldChange(context, server, mcp);
        checkRedstonePropagation(context, server, mcp);
        checkWalkSurvey(server, mcp);

        var excluded = mcp.call("build", """
                {"protect":[{"from":[5,186,1],"to":[7,186,12]}],"parts":[
                 {"from":[5,186,1],"to":[7,186,12],"block":"stone"},
                 {"from":[5,187,1],"block":"stone"}]}
                """);
        String excludedId = excluded.get("action").getAsString();
        require(excluded.get("excludedTotal").getAsInt() == 36, "Missing planned exclusions: " + excluded);
        var status = await(context, mcp, excludedId);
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

        var plan = mcp.call("build", """
                {"label":"Audit palette","preview":true,"parts":[{"from":[5,188,1],"to":[7,188,1],"block":"stone"}]}
                """);
        String id = plan.get("action").getAsString();
        var changed = mcp.call("action", """
                {"op":"replace_remaining","action":"%s","block":"gold_block",
                 "area":{"from":[6,188,1],"to":[7,188,1]},"options":{"only":"stone"}}
                """.formatted(id));
        require(changed.get("replaced").getAsInt() == 2, "Scoped replacement failed: " + changed);
        var parameters = mcp.call("action", "{\"op\":\"parameters\",\"action\":\"" + id + "\"}");
        var amendment = parameters.getAsJsonArray("amendments").get(0).getAsJsonObject();
        require(parameters.getAsJsonArray("parts").get(0).getAsJsonObject().get("block").getAsString().equals("stone")
                && parameters.get("originalInput").getAsBoolean()
                && parameters.getAsJsonArray("amendments").size() == 1
                && amendment.get("count").getAsInt() == 2 && amendment.get("block").getAsString().contains("gold_block")
                && amendment.get("only").getAsString().equals("stone")
                && amendment.getAsJsonObject("area").getAsJsonArray("from").toString().equals("[6,188,1]")
                && amendment.getAsJsonObject("area").getAsJsonArray("to").toString().equals("[7,188,1]"),
                "Original input or amendment lost: " + parameters);
        mcp.call("action", "{\"op\":\"start\",\"action\":\"" + id + "\"}");
        require(await(context, mcp, id).get("changed").getAsInt() == 3, "Palette build failed");
        server.runOnServer(game -> {
            var level = game.overworld();
            require(level.getBlockState(new BlockPos(5, 188, 1)).is(Blocks.STONE)
                    && level.getBlockState(new BlockPos(6, 188, 1)).is(Blocks.GOLD_BLOCK)
                    && level.getBlockState(new BlockPos(7, 188, 1)).is(Blocks.GOLD_BLOCK), "Scoped palette differs");
        });
        var undo = mcp.call("action", "{\"op\":\"undo\"}");
        require(await(context, mcp, undo.get("action").getAsString()).get("changed").getAsInt() == 3,
                "Implicit undo did not restore palette");
        server.runOnServer(game -> {
            for (int x = 5; x <= 7; x++) {
                require(game.overworld().getBlockState(new BlockPos(x, 188, 1)).isAir(),
                        "Undo left a palette block at " + x);
            }
        });
        var redo = mcp.call("action", "{\"op\":\"redo\"}");
        require(await(context, mcp, redo.get("action").getAsString()).get("changed").getAsInt() == 3,
                "Implicit redo did not restore palette");
        server.runOnServer(game -> {
            var level = game.overworld();
            require(level.getBlockState(new BlockPos(5, 188, 1)).is(Blocks.STONE)
                    && level.getBlockState(new BlockPos(6, 188, 1)).is(Blocks.GOLD_BLOCK)
                    && level.getBlockState(new BlockPos(7, 188, 1)).is(Blocks.GOLD_BLOCK), "Redo lost amended palette");
        });
        mcp.call("project", "{\"op\":\"select\",\"project\":\"" + project + "-other\"}");
        var list = mcp.call("action", "{\"op\":\"list\"}");
        require(list.get("total").getAsInt() == 0, "Another project can list actions: " + list);
        var foreign = mcp.raw("action", "{\"op\":\"parameters\",\"action\":\"" + id + "\"}");
        require(foreign.has("isError") && foreign.get("isError").getAsBoolean(),
                "Another project read parameters: " + foreign);
        server.runOnServer(game -> {
            for (var pos : BlockBox.of(new BlockPos(5, 180, 1), new BlockPos(7, 190, 12))) {
                game.overworld().setBlock(pos, Blocks.AIR.defaultBlockState(), 2);
            }
        });
    }

    private static void requireStaleConnection(StdioClient mcp, int x, int y) {
        var reply = mcp.raw("build", """
                {"options":{"depends":[[%d,%d,1]]},"parts":[{"from":[6,184,1],"block":"stone_bricks"}]}
                """.formatted(x, y));
        require(reply.has("isError") && reply.get("isError").getAsBoolean()
                && reply.toString().contains("Connection changed since survey"),
                "Stale dependency accepted at " + x + "," + y + ",1: " + reply);
    }

    private static void checkReleaseAfterWorldChange(ClientGameTestContext context, TestServerContext server,
            StdioClient mcp) {
        var manual = new BlockPos(5, 185, 1);
        var later = new BlockPos(6, 185, 1);
        manualEdit(context, manual, Blocks.GOLD_BLOCK);
        manualEdit(context, later, Blocks.GOLD_BLOCK);
        server.runOnServer(game -> game.overworld().setBlock(later, Blocks.COPPER_BLOCK.defaultBlockState(), 2));
        var released = mcp.call("action", """
                {"op":"release","area":{"from":[5,185,1],"to":[6,185,1]}}
                """);
        require(released.get("released").getAsInt() == 2, "The two manual edits were not released: " + released);
        var build = mcp.call("build", """
                {"parts":[{"from":[5,185,1],"to":[6,185,1],"block":"stone_bricks"}]}
                """);
        require(build.get("planned").getAsInt() == 1 && build.toString().contains("changed since survey"),
                "Release swallowed the later world change or blocked the released hand edit: " + build);
        require(await(context, mcp, build.get("action").getAsString()).get("changed").getAsInt() == 1,
                "The released hand edit was not built");
        server.runOnServer(game -> {
            var level = game.overworld();
            require(level.getBlockState(manual).is(Blocks.STONE_BRICKS)
                    && level.getBlockState(later).is(Blocks.COPPER_BLOCK),
                    "The new world change was overwritten or the released cell was not built");
        });
        mcp.call("survey", """
                {"from":[6,185,1],"mode":"section","load":false}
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
                {"from":[5,189,12],"to":[6,189,12],"mode":"section","load":false}
                """;
        mcp.call("survey", section);
        server.runOnServer(game -> {
            var level = game.overworld();
            var player = game.getPlayerList().getPlayers().getFirst();
            player.gameMode.useItemOn(player, level, ItemStack.EMPTY, InteractionHand.MAIN_HAND,
                    new BlockHitResult(Vec3.atCenterOf(lever), Direction.UP, lever, false));
            require(level.getBlockState(lever).getValue(LeverBlock.POWERED)
                    && level.getBlockState(wire).getValue(RedStoneWireBlock.POWER) > 0,
                    "Player use did not synchronously power the wire");
        });
        var stale = mcp.call("build", """
                {"parts":[{"from":[6,189,12],"block":"stone_bricks"}]}
                """);
        require(stale.get("planned").getAsInt() == 0 && stale.toString().contains("changed since survey"),
                "The redstone update was not treated as an unread world change: " + stale);
        mcp.call("survey", section);
        var refreshed = mcp.call("build", """
                {"parts":[{"from":[5,189,12],"to":[6,189,12],"block":"stone_bricks"}]}
                """);
        require(refreshed.get("planned").getAsInt() == 1 && refreshed.toString().contains("edited by a player"),
                "Fresh survey did not preserve just the player's lever change: " + refreshed);
        require(await(context, mcp, refreshed.get("action").getAsString()).get("changed").getAsInt() == 1,
                "The refreshed wire position was not built");
        server.runOnServer(game -> {
            var level = game.overworld();
            require(level.getBlockState(lever).is(Blocks.LEVER) && level.getBlockState(wire).is(Blocks.STONE_BRICKS),
                    "The lever was overwritten or the wire position was not built");
        });
    }

    private static void checkFencePlacement(TestServerContext server, StdioClient mcp) {
        var oldFence = new BlockPos(5, 202, 7);
        var newFence = oldFence.east();
        mcp.call("project", "{\"op\":\"select\",\"project\":\"fence-audit-" + UUID.randomUUID() + "\"}");
        server.runOnServer(game -> {
            var level = game.overworld();
            require(level.getBlockState(oldFence).isAir() && level.getBlockState(newFence).isAir(),
                    "Fence fixture is occupied");
            level.setBlock(oldFence, Blocks.OAK_FENCE.defaultBlockState(), Block.UPDATE_CLIENTS);
        });
        try {
            String section = """
                    {"from":%s,"to":%s,"mode":"section","load":false}
                    """.formatted(Values.point(oldFence), Values.point(newFence));
            survey(mcp, section);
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

            requireProtectedPlacement(mcp, author, Set.of(newFence));
            requireFencePreview(mcp, oldFence, newFence, false);
            survey(mcp, section);
            requireProtectedPlacement(mcp, author, Set.of(newFence));
            requireFencePreview(mcp, oldFence, newFence, true);
        } finally {
            server.runOnServer(game -> {
                var level = game.overworld();
                level.setBlock(oldFence, Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS);
                level.setBlock(newFence, Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS);
            });
        }
    }

    private static void checkPairedAndInPlacePlacement(TestServerContext server, StdioClient mcp) {
        var door = new BlockPos(5, 202, 9);
        var slab = door.east();
        var fixture = BlockBox.of(door.below(), slab.above());
        mcp.call("project", "{\"op\":\"select\",\"project\":\"placement-audit-" + UUID.randomUUID() + "\"}");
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
            survey(mcp, """
                    {"from":%s,"to":%s,"mode":"section","load":false}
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
            requireProtectedPlacement(mcp, author, Set.of(door, door.above(), slab));
        } finally {
            server.runOnServer(game -> {
                for (var pos : fixture) {
                    game.overworld().setBlock(pos, Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS);
                }
            });
        }
    }

    private static void requireProtectedPlacement(StdioClient mcp, String author, Set<BlockPos> targets) {
        var resume = mcp.call("project", "{\"op\":\"resume\"}");
        require(resume.has("protectedChanges") && resume.get("protectedChanges").getAsInt() == targets.size()
                && resume.getAsJsonArray("changedPositions").size() == targets.size()
                && resume.getAsJsonArray("changedPositions").asList().stream()
                        .map(entry -> Values.point(entry, "changedPositions"))
                        .collect(Collectors.toSet()).equals(targets)
                && resume.getAsJsonArray("changedBy").size() == targets.size()
                && resume.getAsJsonArray("changedBy").asList().stream()
                        .allMatch(entry -> entry.isJsonPrimitive() && author.equals(entry.getAsString())),
                "Protection should contain only the player's direct edits: " + resume);
    }

    private static void requireFencePreview(StdioClient mcp, BlockPos oldFence, BlockPos newFence, boolean reread) {
        var receipt = mcp.call("build", """
                {"preview":true,"parts":[{"from":%s,"to":%s,"block":"stone_bricks"}]}
                """.formatted(Values.point(oldFence), Values.point(newFence)));
        try {
            var excluded = receipt.getAsJsonArray("excluded");
            require(excluded != null && hasExclusion(excluded, newFence, "edited by a player")
                    && receipt.get("planned").getAsInt() == (reread ? 1 : 0)
                    && excluded.size() == (reread ? 1 : 2)
                    && (reread || hasExclusion(excluded, oldFence, "changed since survey; survey again")),
                    "Fence preview has incorrect exclusions (reread=" + reread + "): " + receipt);
        } finally {
            mcp.call("action", "{\"op\":\"stop\",\"action\":\"" + receipt.get("action").getAsString() + "\"}");
        }
    }

    private static boolean hasExclusion(JsonArray excluded, BlockPos pos, String reason) {
        return excluded.asList().stream().map(JsonElement::getAsJsonObject)
                .anyMatch(entry -> Values.point(pos).equals(entry.get("at"))
                        && reason.equals(entry.get("reason").getAsString()));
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
                {"from":%s,"to":%s,"mode":"section","load":false}
                """.formatted(Values.point(pickup.below()), Values.point(flow));
        mcp.call("project", "{\"op\":\"select\",\"project\":\"bucket-audit-" + UUID.randomUUID() + "\"}");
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
            survey(mcp, section);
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

            survey(mcp, section);
            requireProtectedPlacement(mcp, author, Set.of(pickup, pour));

            var bucketTargets = """
                    {"from":%s,"block":"stone_bricks"},{"from":%s,"block":"stone_bricks"}
                    """.formatted(Values.point(pickup), Values.point(pour));
            var build = mcp.call("build", """
                    {"parts":[%s,{"from":%s,"block":"stone_bricks"}]}
                    """.formatted(bucketTargets, Values.point(flow)));
            var built = await(context, mcp, build.get("action").getAsString());
            require(built.get("phase").getAsString().equals("complete") && built.get("changed").getAsInt() == 1,
                    "Construction should change only the flowing neighbor: " + built);
            server.runOnServer(game -> {
                var level = game.overworld();
                require(level.getBlockState(pickup).isAir() && level.getFluidState(pour).isSource()
                        && level.getBlockState(flow).is(Blocks.STONE_BRICKS), "The bucket edits were not preserved");
            });

            var released = mcp.call("action", """
                    {"op":"release","area":{"from":%s,"to":%s}}
                    """.formatted(Values.point(pickup), Values.point(pour)));
            require(released.get("released").getAsInt() == 2, "The two bucket edits were not released: " + released);
            finish(context, mcp, "build", "{\"parts\":[" + bucketTargets + "]}");
            server.runOnServer(game -> require(game.overworld().getBlockState(pickup).is(Blocks.STONE_BRICKS)
                    && game.overworld().getBlockState(pour).is(Blocks.STONE_BRICKS),
                    "Released bucket edits were not built"));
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
        survey(mcp, """
                {"from":[5,180,1],"to":[7,190,12],"mode":"summary","load":true}
                """);
    }

    private static void survey(StdioClient mcp, String args) {
        var report = mcp.call("survey", args);
        require(report.get("ok").getAsBoolean() && report.getAsJsonObject("volume").get("unknown").getAsInt() == 0,
                "Survey incomplete: " + report);
    }

    private static String finish(ClientGameTestContext context, StdioClient mcp, String tool, String args) {
        var receipt = mcp.call(tool, args);
        String id = receipt.get("action").getAsString();
        var result = await(context, mcp, id);
        require(result.get("phase").getAsString().equals("complete") && result.get("changed").getAsInt() > 0,
                "Action failed: " + result);
        return id;
    }

    private static JsonObject await(ClientGameTestContext context, StdioClient mcp, String id) {
        for (int i = 0; i < 120; i++) {
            var status = mcp.call("action", "{\"op\":\"status\",\"action\":\"" + id + "\"}");
            String phase = status.get("phase").getAsString();
            if (!phase.equals("queued") && !phase.equals("running") && !phase.equals("preview"))
                return status;
            context.waitTicks(2);
        }
        throw new AssertionError("Action timed out: " + id);
    }

    private static void require(boolean condition, String message) {
        if (!condition)
            throw new AssertionError(message);
    }
}
