package me.bluefunny.atelier.test;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import com.google.gson.JsonObject;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.Container;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BedPart;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;

import me.bluefunny.atelier.edit.ActionReport;
import me.bluefunny.atelier.edit.BlockImage;
import me.bluefunny.atelier.edit.BlockImage.EntityIssue;
import me.bluefunny.atelier.edit.BuildAction;
import me.bluefunny.atelier.edit.BuildHistory;
import me.bluefunny.atelier.edit.DispatchTest;
import me.bluefunny.atelier.edit.NativeBatch;
import me.bluefunny.atelier.edit.NativeBatch.Edit;
import me.bluefunny.atelier.edit.ObservedBlock;
import me.bluefunny.atelier.network.CellDelta;

final class BatchTest {
    private static final BlockPos WEST = new BlockPos(15, 143, 4);
    private static final BlockPos EAST = WEST.east();
    private static final BlockState BED = Blocks.WHITE_BED.defaultBlockState().setValue(BedBlock.FACING,
            Direction.EAST);
    private static final BlockState CHEST = Blocks.CHEST.defaultBlockState().setValue(ChestBlock.FACING,
            Direction.NORTH);

    private static Edit edit(ServerLevel level, BlockPos pos, BlockState state) {
        return new Edit(pos, ObservedBlock.read(level.getChunkAt(pos), pos), BlockImage.of(state));
    }

    private record Group(BuildHistory history, BuildAction left, BuildAction right) {
    }

    private record RejectedPatch(BuildHistory history, BuildAction action) {
    }

    private static void interruptedUndo(ClientGameTestContext context, TestSingleplayerContext world) {
        var server = world.getServer();
        var test = server.computeOnServer(s -> new InterruptedUndo(s.overworld(),
                s.getPlayerList().getPlayers().getFirst(), WEST.above(6)));
        for (int i = 0; i < 200; i++) {
            if (server.computeOnServer(s -> test.tick(s.overworld(), s.getPlayerList().getPlayers().getFirst()))) {
                return;
            }
            context.waitTick();
        }

        throw new AssertionError("Timed out waiting for an interrupted undo");
    }

    static void run(ClientGameTestContext context, TestSingleplayerContext world) {
        DispatchTest.run(context, world);
        interruptedUndo(context, world);
        rejectOneSidedPatch(context, world);
        rejectMissingEntity(context, world);
        isolateLinkedFailure(context, world);
        world.getServer().runOnServer(server -> {
            var level = server.overworld();
            for (var pos : List.of(WEST, EAST)) {
                level.setBlock(pos.below(), Blocks.STONE.defaultBlockState(), 2);
            }
        });

        for (var left : List.of(BED.setValue(BedBlock.PART, BedPart.FOOT),
                CHEST.setValue(ChestBlock.TYPE, ChestType.LEFT))) {
            var right = left.getBlock() instanceof BedBlock
                    ? BED.setValue(BedBlock.PART, BedPart.HEAD)
                    : CHEST.setValue(ChestBlock.TYPE, ChestType.RIGHT);
            for (var mode : List.of("changed", "stop", "complete")) {
                var group = world.getServer().computeOnServer(server -> {
                    var level = server.overworld();
                    var owner = server.getPlayerList().getPlayers().getFirst().getUUID();
                    var history = new BuildHistory(owner);
                    var a = history.add(new BuildAction(UUID.randomUUID(), owner, "a@owner", "west", 1,
                            List.of(edit(level, WEST, left)), Map.of()));
                    var b = history.add(new BuildAction(UUID.randomUUID(), owner, "b@owner", "east", 1,
                            List.of(edit(level, EAST, right)), Map.of()));
                    var id = UUID.randomUUID();
                    a.stage(id);
                    b.stage(id);

                    try {
                        BuildAction.approveDesign(List.of(a), 0);
                        throw new AssertionError("Approved an incomplete linked pair");
                    } catch (IllegalArgumentException expected) {
                        require(expected.getMessage().contains("15, 143, 4"), "Missing recovery position");
                    }

                    BuildAction.approveDesign(List.of(a, b), 0);
                    if (mode.equals("changed")) {
                        level.setBlock(EAST, Blocks.GOLD_BLOCK.defaultBlockState(), 2);
                    }
                    if (mode.equals("stop")) {
                        b.stop("stop");
                    }

                    return new Group(history, a, b);
                });
                tick(context, world, group.history());
                world.getServer().runOnServer(server -> {
                    var level = server.overworld();
                    if (!mode.equals("complete")) {
                        require(level.isEmptyBlock(WEST) && group.left().changes().isEmpty()
                                && group.left().skipped().containsKey(WEST), "Partial " + mode);
                        require(mode.equals("stop")
                                ? level.isEmptyBlock(EAST)
                                : level.getBlockState(EAST).is(Blocks.GOLD_BLOCK),
                                "Overwrote a player change");
                        level.setBlock(EAST, Blocks.AIR.defaultBlockState(), 2);
                        return;
                    }

                    require(level.getBlockState(WEST) == left && level.getBlockState(EAST) == right,
                            "Wrong structure " + group.left().skipped() + group.right().skipped());
                    var changes = List.of(group.left().changes().getFirst(), group.right().changes().getFirst());
                    require(changes.get(0).pos().equals(WEST) && changes.get(1).pos().equals(EAST),
                            "Wrong attribution");
                    var inverse = changes.stream()
                            .map(change -> new Edit(change.pos(), change.after(), change.before().image())).toList();
                    var player = server.getPlayerList().getPlayers().getFirst();
                    var pair = Map.of(WEST, inverse.getFirst(), EAST, inverse.getLast());
                    require(inverse.stream().allMatch(e -> NativeBatch.canRestore(player, e, pair)), "Rewind refused");
                    var undo = group.history().add(new BuildAction(UUID.randomUUID(), player.getUUID(), "Player@owner",
                            "undo", 1, inverse, Map.of()));
                    undo.guardRestore(() -> true, () -> true);
                    undo.start(0);
                });

                if (mode.equals("complete")) {
                    tick(context, world, group.history());
                }
                world.getServer().runOnServer(server -> require(server.overworld().isEmptyBlock(WEST)
                        && server.overworld().isEmptyBlock(EAST), "Cross-chunk undo failed"));
            }
        }
    }

    private static void isolateLinkedFailure(ClientGameTestContext context, TestSingleplayerContext world) {
        var server = world.getServer();
        var stale = WEST.south(2);
        var intact = stale.south();
        var lower = Blocks.OAK_DOOR.defaultBlockState().setValue(DoorBlock.HALF, DoubleBlockHalf.LOWER);
        var upper = lower.setValue(DoorBlock.HALF, DoubleBlockHalf.UPPER);
        var group = server.computeOnServer(s -> {
            var level = s.overworld();
            var owner = s.getPlayerList().getPlayers().getFirst().getUUID();
            for (var pos : List.of(stale, intact)) {
                require(level.isEmptyBlock(pos) && level.isEmptyBlock(pos.above()) && level.isEmptyBlock(pos.below()),
                        "Isolated door fixture is occupied");
                level.setBlock(pos.below(), Blocks.STONE.defaultBlockState(), Block.UPDATE_CLIENTS);
            }

            var edits = List.of(edit(level, stale, lower), edit(level, stale.above(), upper),
                    edit(level, intact, lower), edit(level, intact.above(), upper));
            var history = new BuildHistory(owner);
            var action = history.add(new BuildAction(UUID.randomUUID(), owner, "test", "isolated doors", 4, edits,
                    Map.of()));
            action.stage(UUID.randomUUID());
            BuildAction.approveDesign(List.of(action), 0);
            level.setBlock(stale.above(), Blocks.GOLD_BLOCK.defaultBlockState(), Block.UPDATE_CLIENTS);
            return new RejectedPatch(history, action);
        });

        try {
            tick(context, world, group.history());
            server.runOnServer(s -> {
                var level = s.overworld();
                var action = group.action();
                require(level.isEmptyBlock(stale) && level.getBlockState(stale.above()).is(Blocks.GOLD_BLOCK)
                        && level.getBlockState(intact) == lower && level.getBlockState(intact.above()) == upper,
                        "A rejected door affected a different structural group");
                require(action.skipped().keySet().equals(Set.of(stale, stale.above()))
                        && Set.copyOf(action.changes().stream().map(NativeBatch.Change::pos).toList())
                                .equals(Set.of(intact, intact.above())),
                        ActionReport.summary(action).toString());
            });
        } finally {
            server.runOnServer(s -> {
                for (var pos : List.of(stale, intact)) {
                    for (var cell : List.of(pos.below(), pos, pos.above())) {
                        s.overworld().setBlock(cell, Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS
                                | Block.UPDATE_KNOWN_SHAPE | Block.UPDATE_SUPPRESS_DROPS);
                    }
                }
            });
        }
    }

    private static void rejectOneSidedPatch(ClientGameTestContext context, TestSingleplayerContext world) {
        var server = world.getServer();
        var left = WEST.above(2);
        var right = left.east();
        int flags = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE;
        var failure = server.computeOnServer(s -> {
            var level = s.overworld();
            var owner = s.getPlayerList().getPlayers().getFirst().getUUID();
            level.setBlock(left, CHEST.setValue(ChestBlock.TYPE, ChestType.LEFT), flags);
            level.setBlock(right, CHEST.setValue(ChestBlock.TYPE, ChestType.RIGHT), flags);
            ((Container) level.getBlockEntity(left)).setItem(0, new ItemStack(Items.DIAMOND, 2));
            var before = ObservedBlock.read(level.getChunkAt(left), left);
            var other = ObservedBlock.read(level.getChunkAt(right), right);
            var chest = new ChestBlockEntity(left, before.image().state());
            chest.setItem(0, new ItemStack(Items.STONE, 3));
            var target = new BlockImage(before.image().state(), chest.saveWithoutMetadata(level.registryAccess()));
            var history = new BuildHistory(owner);
            var action = history.add(new BuildAction(UUID.randomUUID(), owner, "edit@owner", "inventory", 1,
                    List.of(new Edit(left, before, target), new Edit(right, other, other.image())), Map.of()));
            action.stage(UUID.randomUUID());
            BuildAction.approveDesign(List.of(action), 0);
            ((Container) level.getBlockEntity(right)).setItem(0, new ItemStack(Items.GOLD_INGOT, 7));
            return new RejectedPatch(history, action);
        });

        try {
            tick(context, world, failure.history());
            server.runOnServer(s -> {
                var action = failure.action();
                var summary = ActionReport.summary(action);
                require(action.phase() == BuildAction.Phase.CONFLICT && action.changes().isEmpty()
                        && action.skipped().keySet().equals(Set.of(left, right))
                        && action.writeConflicts().keySet().equals(Set.of(left)), summary.toString());
                require(summary.get("planned").getAsInt() == 1 && summary.get("processed").getAsInt() == 1
                        && summary.get("skipped").getAsInt() == 1 && summary.get("changed").getAsInt() == 0,
                        summary.toString());

                var event = new JsonObject();
                ActionReport.outcomes(event, action, 0, 0, true);
                var missed = new HashSet<BlockPos>();
                require(event.has("missedAt") && CellDelta.each(event.getAsJsonArray("missedAt"), missed::add) == 1
                        && missed.equals(Set.of(left)) && !event.has("verifiedAt"), event.toString());

                var level = s.overworld();
                var leftItem = ((Container) level.getBlockEntity(left)).getItem(0);
                var rightItem = ((Container) level.getBlockEntity(right)).getItem(0);
                require(leftItem.is(Items.DIAMOND) && leftItem.getCount() == 2
                        && rightItem.is(Items.GOLD_INGOT) && rightItem.getCount() == 7,
                        "Native rejection rewrote one of the inventories");
            });
        } finally {
            server.runOnServer(s -> {
                var level = s.overworld();
                for (var pos : List.of(left, right)) {
                    ((Container) level.getBlockEntity(pos)).clearContent();
                    level.setBlock(pos, Blocks.AIR.defaultBlockState(), flags);
                }
            });
        }
    }

    private static void rejectMissingEntity(ClientGameTestContext context, TestSingleplayerContext world) {
        var server = world.getServer();
        var left = WEST.above(4);
        var right = left.east();
        var air = Blocks.AIR.defaultBlockState();
        var leftChest = CHEST.setValue(ChestBlock.TYPE, ChestType.LEFT);
        var rightChest = CHEST.setValue(ChestBlock.TYPE, ChestType.RIGHT);
        int flags = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE | Block.UPDATE_SUPPRESS_DROPS;
        var edits = server.computeOnServer(s -> {
            var level = s.overworld();
            require(level.isEmptyBlock(left) && level.isEmptyBlock(right), "Missing entity fixture is occupied");
            level.setBlock(left, leftChest, flags);
            level.setBlock(right, rightChest, flags);
            ((Container) level.getBlockEntity(left)).setItem(0, new ItemStack(Items.DIAMOND, 2));
            return List.of(edit(level, left, air), edit(level, right, air));
        });

        try {
            // The initial vanilla update can recreate a removed chest entity while broadcasting the pair.
            context.waitFor(client -> client.level.getBlockState(left) == leftChest
                    && client.level.getBlockState(right) == rightChest, 120);
            var missing = server.computeOnServer(s -> {
                var level = s.overworld();
                var player = s.getPlayerList().getPlayers().getFirst();
                level.removeBlockEntity(right);
                var damaged = edit(level, right, air);
                var draft = new BuildAction(UUID.randomUUID(), player.getUUID(), "test", "break chests", 2,
                        List.of(edits.getFirst(), damaged), Map.of());
                draft.stage(UUID.randomUUID());
                var rebased = new HashMap<BlockPos, ObservedBlock>();
                var conflicts = new HashSet<BlockPos>();
                try {
                    draft.validateRange(level, player, draft.edits(), rebased, conflicts);
                    throw new AssertionError("Approval trusted an unchanged but unreadable container");
                } catch (IllegalStateException expected) {
                    require(expected.getMessage().contains(EntityIssue.MISSING.message(right)),
                            "Approval did not report the missing entity at " + right.toShortString());
                }
                require(rebased.isEmpty() && conflicts.isEmpty() && draft.changes().isEmpty(),
                        "Approval produced partial results for the damaged pair");
                require(!NativeBatch.canRestore(player, damaged, Map.of(left, edits.getFirst(), right, damaged)),
                        "Rewind preflight trusted a missing container");
                return damaged.before();
            });

            for (boolean rewind : List.of(false, true)) {
                var failure = server.computeOnServer(s -> {
                    var owner = s.getPlayerList().getPlayers().getFirst().getUUID();
                    var history = new BuildHistory(owner);
                    var action = history.add(rewind
                            ? BuildAction.restoration(UUID.randomUUID(), owner, "test", "rewind chests", 2, edits)
                            : new BuildAction(UUID.randomUUID(), owner, "test", "break chests", 2, edits, Map.of()));
                    if (rewind) {
                        action.guardRestore(() -> true, () -> true);
                    }
                    action.start(0);
                    return new RejectedPatch(history, action);
                });

                tick(context, world, failure.history());
                server.runOnServer(s -> {
                    var action = failure.action();
                    var summary = ActionReport.summary(action);
                    require(action.changes().isEmpty() && action.skipped().keySet().equals(Set.of(left, right))
                            && EntityIssue.MISSING.message(right).equals(action.skipped().get(right)),
                            summary.toString());
                    require(rewind
                            ? action.phase() == BuildAction.Phase.STOPPED
                                    && action.rewindInterruption() == BuildAction.RewindInterruption.WORLD
                            : action.phase() == BuildAction.Phase.CONFLICT, summary.toString());

                    var level = s.overworld();
                    var stock = ((Container) level.getBlockEntity(left)).getItem(0);
                    var operation = rewind ? "rewind" : "write";
                    require(edits.getFirst().before().equals(ObservedBlock.read(level.getChunkAt(left), left)),
                            "The left chest changed during a rejected " + operation);
                    require(level.getChunkAt(right).getBlockEntities().get(right) == null,
                            "The missing right chest entity reappeared during a rejected " + operation);
                    require(missing.equals(ObservedBlock.read(level.getChunkAt(right), right)),
                            "The damaged chest observation changed during a rejected " + operation);
                    require(stock.is(Items.DIAMOND) && stock.getCount() == 2,
                            "A missing container allowed an inventory change during a rejected " + operation);
                });
            }
        } finally {
            server.runOnServer(s -> {
                var level = s.overworld();
                for (var pos : List.of(left, right)) {
                    level.removeBlockEntity(pos);
                    level.setBlock(pos, air, flags);
                }
            });
        }
    }

    private static void tick(ClientGameTestContext context, TestSingleplayerContext world, BuildHistory history) {
        for (int i = 0; i < 100; i++) {
            if (world.getServer().computeOnServer(server -> {
                history.tick(server.overworld(), server.getPlayerList().getPlayers().getFirst());
                return history.pending().isEmpty();
            })) {
                return;
            }

            context.waitTick();
        }
        throw new AssertionError("Timed out on a linked dispatch");
    }

    private static void require(boolean check, String error) {
        if (!check) {
            throw new AssertionError(error);
        }
    }
}
