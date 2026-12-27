package me.bluefunny.atelier.test;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BedPart;
import net.minecraft.world.level.block.state.properties.ChestType;

import me.bluefunny.atelier.edit.BlockImage;
import me.bluefunny.atelier.edit.BuildAction;
import me.bluefunny.atelier.edit.BuildHistory;
import me.bluefunny.atelier.edit.DispatchTest;
import me.bluefunny.atelier.edit.NativeBatch;
import me.bluefunny.atelier.edit.NativeBatch.Edit;
import me.bluefunny.atelier.edit.ObservedBlock;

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

                tick(context, world, group.history());
                world.getServer().runOnServer(server -> require(server.overworld().isEmptyBlock(WEST)
                        && server.overworld().isEmptyBlock(EAST), "Cross-chunk undo failed"));
            }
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
