package me.bluefunny.atelier.client.axiom;

import java.util.Map;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.WallBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.DoorHingeSide;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.level.block.state.properties.Half;
import net.minecraft.world.level.block.state.properties.StairsShape;
import net.minecraft.world.level.block.state.properties.WallSide;

final class NeighborShapeChecks {
    private static final BlockPos CENTER = new BlockPos(0, 64, 0);
    private static final String EXPAND = "Expand from/to by one block";

    private NeighborShapeChecks() {
    }

    static void run() {
        CanvasExamples.verify(NeighborShapeChecks::fence, NeighborShapeChecks::paneAndGate,
                NeighborShapeChecks::wallCap, NeighborShapeChecks::stairs, NeighborShapeChecks::doorHalves,
                NeighborShapeChecks::invalidDoors, NeighborShapeChecks::mixedSnapshot,
                NeighborShapeChecks::noOpWithoutHalo, NeighborShapeChecks::unavailableWorldData,
                NeighborShapeChecks::unknownInputs);
    }

    private static void mixedSnapshot() {
        var torch = CENTER.west(2);
        var lower = CENTER.east(2);
        var upper = lower.above();
        var fence = Blocks.OAK_FENCE.defaultBlockState();
        var plant = Blocks.SUNFLOWER.defaultBlockState().setValue(BlockStateProperties.DOUBLE_BLOCK_HALF,
                DoubleBlockHalf.LOWER);
        var c = CanvasExamples.canvas(torch.offset(-1, -1, -1), upper.offset(1, 1, 1), Map.of(
                torch, Blocks.TORCH.defaultBlockState(), CENTER.west(), fence, CENTER, fence, CENTER.east(), fence,
                lower, plant, upper, plant.setValue(BlockStateProperties.DOUBLE_BLOCK_HALF, DoubleBlockHalf.UPPER)));
        c.filter(p -> p.equals(torch) || p.equals(CENTER) || p.equals(lower) || p.equals(upper));
        NeighborShapes.apply(c);
        // The unsupported plant half disappears, but its selected upper half sees the original lower half.
        CanvasExamples.changes(c, Map.of(torch, Canvas.AIR, lower, Canvas.AIR, CENTER,
                fence.setValue(BlockStateProperties.EAST, true).setValue(BlockStateProperties.WEST, true)));
    }

    private static void noOpWithoutHalo() {
        var c = CanvasExamples.canvas(CENTER, CENTER, Map.of(CENTER, Blocks.STONE.defaultBlockState()));
        NeighborShapes.apply(c);
        CanvasExamples.changes(c, Map.of());
    }

    private static void unavailableWorldData() {
        var lava = CENTER.east();
        var c = CanvasExamples.canvas(CENTER.offset(-1, -1, -1), lava.offset(1, 1, 1), Map.of(
                CENTER, Blocks.TORCH.defaultBlockState(), lava, Blocks.LAVA.defaultBlockState()));
        c.filter(p -> p.equals(CENTER) || p.equals(lava));
        // Lava's native tick delay needs world data not carried by the block snapshot.
        CanvasExamples.reject(() -> NeighborShapes.apply(c), "world data unavailable in the snapshot");
        CanvasExamples.changes(c, Map.of());
    }

    private static void fence() {
        var fence = Blocks.OAK_FENCE.defaultBlockState();
        var expected = fence.setValue(BlockStateProperties.EAST, true).setValue(BlockStateProperties.WEST, true);
        var first = single(Map.of(
                CENTER.west(), fence, CENTER, fence, CENTER.east(), fence));
        NeighborShapes.apply(first);
        CanvasExamples.changes(first, Map.of(CENTER, expected));

        var unchanged = single(Map.of(
                CENTER.west(), fence, CENTER, expected, CENTER.east(), fence));
        NeighborShapes.apply(unchanged);
        CanvasExamples.changes(unchanged, Map.of());
    }

    private static void paneAndGate() {
        var pane = Blocks.GLASS_PANE.defaultBlockState().setValue(BlockStateProperties.WATERLOGGED, true)
                .setValue(BlockStateProperties.WEST, true);
        var panes = single(Map.of(
                CENTER, pane, CENTER.north(), Blocks.GLASS_PANE.defaultBlockState(),
                CENTER.east(), Blocks.STONE.defaultBlockState()));
        NeighborShapes.apply(panes);
        CanvasExamples.changes(panes, Map.of(CENTER, pane.setValue(BlockStateProperties.WEST, false)
                .setValue(BlockStateProperties.NORTH, true).setValue(BlockStateProperties.EAST, true)));

        var gate = Blocks.OAK_FENCE_GATE.defaultBlockState().setValue(FenceGateBlock.FACING, Direction.NORTH)
                .setValue(FenceGateBlock.OPEN, true).setValue(FenceGateBlock.POWERED, true);
        var gates = single(Map.of(
                CENTER, gate, CENTER.east(), Blocks.COBBLESTONE_WALL.defaultBlockState()));
        NeighborShapes.apply(gates);
        CanvasExamples.changes(gates, Map.of(CENTER, gate.setValue(FenceGateBlock.IN_WALL, true)));
    }

    private static void wallCap() {
        var neighbor = Blocks.COBBLESTONE_WALL.defaultBlockState();
        var wall = neighbor.setValue(WallBlock.UP, false).setValue(BlockStateProperties.WEST_WALL, WallSide.TALL)
                .setValue(BlockStateProperties.WATERLOGGED, true);
        var expected = wall.setValue(WallBlock.UP, true).setValue(BlockStateProperties.WEST_WALL, WallSide.NONE);
        var open = single(Map.of(CENTER, wall, CENTER.east(), neighbor));
        NeighborShapes.apply(open);
        CanvasExamples.changes(open, Map.of(CENTER, expected.setValue(BlockStateProperties.EAST_WALL, WallSide.LOW)));

        var capped = single(Map.of(
                CENTER, wall, CENTER.east(), neighbor, CENTER.above(), Blocks.STONE.defaultBlockState()));
        NeighborShapes.apply(capped);
        CanvasExamples.changes(capped,
                Map.of(CENTER, expected.setValue(BlockStateProperties.EAST_WALL, WallSide.TALL)));
    }

    private static void stairs() {
        var stair = Blocks.OAK_STAIRS.defaultBlockState().setValue(StairBlock.FACING, Direction.EAST)
                .setValue(StairBlock.HALF, Half.TOP).setValue(BlockStateProperties.WATERLOGGED, true);
        var front = Blocks.SPRUCE_STAIRS.defaultBlockState().setValue(StairBlock.FACING, Direction.NORTH)
                .setValue(StairBlock.HALF, Half.TOP);
        // North is left of east; the southern stair in the next case blocks this corner.
        var outer = single(Map.of(CENTER, stair, CENTER.east(), front));
        NeighborShapes.apply(outer);
        CanvasExamples.changes(outer, Map.of(CENTER, stair.setValue(StairBlock.SHAPE, StairsShape.OUTER_LEFT)));

        var outerLeft = stair.setValue(StairBlock.SHAPE, StairsShape.OUTER_LEFT);
        var blocked = single(Map.of(
                CENTER, outerLeft, CENTER.east(), front, CENTER.south(), stair));
        NeighborShapes.apply(blocked);
        CanvasExamples.changes(blocked, Map.of(CENTER, stair));

        var back = front.setValue(StairBlock.FACING, Direction.SOUTH);
        var inner = single(Map.of(CENTER, stair, CENTER.west(), back));
        NeighborShapes.apply(inner);
        CanvasExamples.changes(inner, Map.of(CENTER, stair.setValue(StairBlock.SHAPE, StairsShape.INNER_RIGHT)));
    }

    private static void doorHalves() {
        var lower = Blocks.OAK_DOOR.defaultBlockState().setValue(DoorBlock.HALF, DoubleBlockHalf.LOWER)
                .setValue(DoorBlock.FACING, Direction.NORTH).setValue(DoorBlock.HINGE, DoorHingeSide.LEFT)
                .setValue(DoorBlock.OPEN, false).setValue(DoorBlock.POWERED, false);
        var upper = lower.setValue(DoorBlock.HALF, DoubleBlockHalf.UPPER).setValue(DoorBlock.FACING, Direction.EAST)
                .setValue(DoorBlock.HINGE, DoorHingeSide.RIGHT).setValue(DoorBlock.OPEN, true)
                .setValue(DoorBlock.POWERED, true);
        var above = CENTER.above();
        var c = CanvasExamples.canvas(CENTER.offset(-1, -1, -1), above.offset(1, 1, 1), Map.of(
                CENTER.below(), Blocks.STONE.defaultBlockState(), CENTER, lower, above, upper));
        c.filter(p -> p.equals(CENTER) || p.equals(above));
        NeighborShapes.apply(c);
        // Both halves copy their original counterpart, even though both halves are selected.
        CanvasExamples.changes(c, Map.of(CENTER, upper.setValue(DoorBlock.HALF, DoubleBlockHalf.LOWER),
                above, lower.setValue(DoorBlock.HALF, DoubleBlockHalf.UPPER)));
    }

    private static void invalidDoors() {
        var lower = Blocks.OAK_DOOR.defaultBlockState().setValue(DoorBlock.HALF, DoubleBlockHalf.LOWER);
        var unsupported = CanvasExamples.canvas(CENTER.below(), CENTER, Map.of(CENTER, lower));
        unsupported.filter(CENTER::equals);
        NeighborShapes.apply(unsupported);
        CanvasExamples.changes(unsupported, Map.of(CENTER, Canvas.AIR));

        var unpaired = single(Map.of(
                CENTER.below(), Blocks.STONE.defaultBlockState(), CENTER, lower));
        NeighborShapes.apply(unpaired);
        CanvasExamples.changes(unpaired, Map.of(CENTER, Canvas.AIR));
    }

    private static void unknownInputs() {
        var fence = Blocks.OAK_FENCE.defaultBlockState();
        var edge = CENTER.east().east();
        var partial = CanvasExamples.canvas(CENTER.offset(-1, -1, -1), edge.offset(0, 1, 1), Map.of(
                CENTER.west(), fence, CENTER, fence, edge, fence));
        partial.filter(p -> p.equals(CENTER) || p.equals(edge));
        CanvasExamples.reject(() -> NeighborShapes.apply(partial), EXPAND);
        CanvasExamples.changes(partial, Map.of());

        var sentinel = single(Map.of(
                CENTER, fence, CENTER.north(), Blocks.VOID_AIR.defaultBlockState()));
        CanvasExamples.reject(() -> NeighborShapes.apply(sentinel), CENTER.north().toShortString());
        CanvasExamples.changes(sentinel, Map.of());

        var unreceived = new Canvas(BlockBox.of(CENTER.offset(-1, -1, -1), CENTER.offset(1, 1, 1)));
        CanvasExamples.appendCell(unreceived, CENTER, fence);
        CanvasExamples.appendCell(unreceived, CENTER.below(), Canvas.AIR);
        CanvasExamples.appendCell(unreceived, CENTER.above(), Canvas.AIR);
        unreceived.filter(CENTER::equals);
        CanvasExamples.reject(() -> NeighborShapes.apply(unreceived), CENTER.north().toShortString());
        CanvasExamples.changes(unreceived, Map.of());

        var stair = Blocks.OAK_STAIRS.defaultBlockState().setValue(StairBlock.FACING, Direction.EAST);
        var corner = new Canvas(BlockBox.of(CENTER.offset(-1, -1, -1), CENTER.offset(1, 1, 1)));
        CanvasExamples.appendCell(corner, CENTER, stair);
        CanvasExamples.appendCell(corner, CENTER.east(), stair.setValue(StairBlock.FACING, Direction.NORTH));
        CanvasExamples.appendCell(corner, CENTER.west(), Canvas.AIR);
        CanvasExamples.appendCell(corner, CENTER.above(), Canvas.AIR);
        CanvasExamples.appendCell(corner, CENTER.below(), Canvas.AIR);
        CanvasExamples.appendCell(corner, CENTER.north(), Canvas.AIR);
        corner.filter(CENTER::equals);
        CanvasExamples.reject(() -> NeighborShapes.apply(corner), CENTER.south().toShortString());
        CanvasExamples.changes(corner, Map.of());
    }

    private static Canvas single(Map<BlockPos, BlockState> states) {
        var c = CanvasExamples.canvas(CENTER.offset(-1, -1, -1), CENTER.offset(1, 1, 1), states);
        c.filter(CENTER::equals);
        return c;
    }
}
