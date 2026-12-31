package me.bluefunny.atelier.client.axiom;

import static me.bluefunny.atelier.axiom.AxiomTool.BUILDER_CLONE;
import static me.bluefunny.atelier.axiom.AxiomTool.BUILDER_ERASE;
import static me.bluefunny.atelier.axiom.AxiomTool.BUILDER_MIRROR;
import static me.bluefunny.atelier.axiom.AxiomTool.BUILDER_MOVE;
import static me.bluefunny.atelier.axiom.AxiomTool.BUILDER_STACK;
import static me.bluefunny.atelier.client.axiom.CanvasExamples.canvas;
import static me.bluefunny.atelier.client.axiom.CanvasExamples.changes;
import static me.bluefunny.atelier.client.axiom.CanvasExamples.config;
import static me.bluefunny.atelier.client.axiom.CanvasExamples.reject;
import static me.bluefunny.atelier.client.axiom.CanvasExamples.verify;

import java.util.HashMap;
import java.util.Map;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;

final class BuilderPlacementChecks {
    private static final BlockState STONE = Blocks.STONE.defaultBlockState();
    private static final BlockState GOLD = Blocks.GOLD_BLOCK.defaultBlockState();
    private static final BlockState GLASS = Blocks.GLASS.defaultBlockState();
    private static final BlockState LOG_X = Blocks.OAK_LOG.defaultBlockState()
            .setValue(BlockStateProperties.AXIS, Direction.Axis.X);
    private static final BlockState LOG_Z = Blocks.OAK_LOG.defaultBlockState()
            .setValue(BlockStateProperties.AXIS, Direction.Axis.Z);

    private BuilderPlacementChecks() {
    }

    static void run() {
        verify(BuilderPlacementChecks::moveResolvesOverlapBeforeClearing,
                BuilderPlacementChecks::moveKeepsHolesAndProtectsNonmembers,
                BuilderPlacementChecks::moveCentersParityChange,
                BuilderPlacementChecks::cloneKeepsHolesAndTransformsFullState,
                BuilderPlacementChecks::cloneCentersRotatedSparseSource,
                BuilderPlacementChecks::cloneCentersAfterFlipAndParityChange,
                BuilderPlacementChecks::cloneProtectsOccupiedAndVoidTargets,
                BuilderPlacementChecks::stackUsesOriginalDimensions,
                BuilderPlacementChecks::stackNegativeAndVerticalSparseCopies,
                BuilderPlacementChecks::stackLinearAndRejectsIncompleteCopies,
                BuilderPlacementChecks::eraseBoxOrConnectedByBlockType,
                BuilderPlacementChecks::eraseRejectsIncompleteOrUnsafeOutput,
                BuilderPlacementChecks::mirrorPlacesOnlyOneReflectedCopy);
    }

    private static void moveResolvesOverlapBeforeClearing() {
        var original = Map.of(p(0), STONE, p(1), GOLD, p(2), GLASS);
        var move = config("{source:{from:[0,64,0],to:[1,64,0]},offset:[1,0,0]}");
        var c = canvas(p(0), p(3), original);
        Transform.apply(c, BUILDER_MOVE, move);
        changes(c, Map.of(p(0), Canvas.AIR, p(1), STONE, p(2), GOLD));

        var keep = config("{source:{from:[0,64,0],to:[1,64,0]},offset:[1,0,0],keepExisting:true}");
        var blocked = canvas(p(0), p(3), original);
        reject(() -> Transform.apply(blocked, BUILDER_MOVE, keep), "lose source at 1, 64, 0");
        changes(blocked, Map.of());

        var overlap = canvas(p(0), p(3), Map.of(p(0), STONE, p(1), GOLD));
        Transform.apply(overlap, BUILDER_MOVE, keep);
        changes(overlap, Map.of(p(0), Canvas.AIR, p(1), STONE, p(2), GOLD));

        var protect = canvas(p(0), p(3), Map.of(p(0), STONE, p(3), GLASS));
        Transform.apply(protect, BUILDER_MOVE,
                config("{source:{from:[0,64,0],to:[1,64,0]},offset:[2,0,0],air:true,keepExisting:true}"));
        changes(protect, Map.of(p(0), Canvas.AIR, p(2), STONE));
    }

    private static void moveKeepsHolesAndProtectsNonmembers() {
        var before = Map.of(p(0), STONE, p(1), GLASS, p(2), GOLD, p(5), GLASS);
        var c = canvas(p(0), p(6), before);
        var sparse = "sourceSelector:{op:'box_select',config:{box:{from:[0,64,0],to:[2,64,0]}},"
                + "steps:[{combine:'subtract',op:'box_select',config:{box:{from:[1,64,0]}}}]}";
        Transform.apply(c, BUILDER_MOVE, config("{" + sparse + ",offset:[4,0,0],air:true}"));
        changes(c, Map.of(p(0), Canvas.AIR, p(2), Canvas.AIR, p(4), STONE, p(6), GOLD));

        var hole = canvas(p(0), p(6), before);
        reject(() -> Transform.apply(hole, BUILDER_MOVE,
                config("{" + sparse + ",offset:[1,0,0],keepExisting:true}")), "lose source at 0, 64, 0");
        changes(hole, Map.of());
    }

    private static void moveCentersParityChange() {
        var c = canvas(p(0, 64, -1), p(5, 64, 1), Map.of(p(0), STONE, p(1), STONE));
        Transform.apply(c, BUILDER_MOVE,
                config("{source:{from:[0,64,0],to:[1,64,0]},offset:[3,0,0],rotate:90}"));
        changes(c, Map.of(p(0), Canvas.AIR, p(1), Canvas.AIR, p(3, 64, -1), STONE, p(3), STONE));
    }

    private static void cloneKeepsHolesAndTransformsFullState() {
        var cave = Blocks.CAVE_AIR.defaultBlockState();
        var c = canvas(p(0), p(16), Map.of(p(0), observer(Direction.EAST), p(1), GLASS, p(2), cave,
                p(3), GOLD, p(9), STONE, p(10), GLASS));
        c.filter(pos -> pos.getX() >= 8);
        var sparse = "sourceSelector:{op:'box_select',config:{box:{from:[0,64,0],to:[3,64,0]}},"
                + "steps:[{combine:'subtract',op:'box_select',config:{box:{from:[1,64,0]}}}]}";
        Transform.apply(c, BUILDER_CLONE, config("{" + sparse + ",offset:[8,0,0],mirror:'x',air:true}"));
        changes(c, Map.of(p(8), GOLD, p(9), cave, p(11), observer(Direction.WEST)));
        Transform.apply(c, BUILDER_CLONE, config("{" + sparse + ",offset:[13,0,0],mirror:'x'}"));
        changes(c, Map.of(p(8), GOLD, p(9), cave, p(11), observer(Direction.WEST), p(13), GOLD,
                p(16), observer(Direction.WEST)));

        var empty = canvas(p(0), p(16), Map.of(p(0), STONE));
        reject(() -> Transform.apply(empty, BUILDER_CLONE, config("{offset:[8,0,0],sourceSelector:{op:'box_select',"
                + "config:{box:{from:[0,64,0]}},steps:[{op:'box_select',combine:'intersect',"
                + "config:{box:{from:[1,64,0]}}}]}}")), "Empty sourceSelector");
        changes(empty, Map.of());
    }

    private static void cloneCentersRotatedSparseSource() {
        var c = canvas(p(-6, 64, -3), p(7, 64, 3),
                Map.of(p(0), LOG_X, p(1), GOLD, p(2), LOG_X, p(6), GLASS, p(-4), GLASS));
        var cfg = config("""
                {sourceSelector:{op:'box_select',config:{box:{from:[0,64,0],to:[2,64,0]}},
                 steps:[{combine:'subtract',op:'box_select',config:{box:{from:[1,64,0]}}}]},
                 offset:[5,0,0],rotate:90,air:true}
                """);
        Transform.apply(c, BUILDER_CLONE, cfg);
        changes(c, Map.of(p(6, 64, -1), LOG_Z, p(6, 64, 1), LOG_Z));
        cfg.add("offset", config("{offset:[-5,0,0]}").get("offset"));
        Transform.apply(c, BUILDER_CLONE, cfg);
        changes(c, Map.of(p(6, 64, -1), LOG_Z, p(6, 64, 1), LOG_Z,
                p(-4, 64, -1), LOG_Z, p(-4, 64, 1), LOG_Z));
    }

    private static void cloneCentersAfterFlipAndParityChange() {
        var c = canvas(p(0, 64, -3), p(8, 65, 4), Map.of(
                p(0), STONE, p(3), STONE, p(0).above(), GOLD, p(3).above(), GOLD,
                p(6, 64, -1), GLASS, p(6).above(), GLASS));
        Transform.apply(c, BUILDER_CLONE, config("""
                {sourceSelector:{op:'box_select',config:{box:{from:[0,64,0],to:[3,65,0]}},
                 steps:[{combine:'subtract',op:'box_select',config:{box:{from:[1,64,0],to:[2,65,0]}}}]},
                 offset:[5,0,0],mirror:'y',rotate:90,air:true}
                """));
        changes(c, Map.of(p(6, 64, -2), GOLD, p(6, 64, 1), GOLD,
                p(6, 65, -2), STONE, p(6, 65, 1), STONE));
    }

    private static void cloneProtectsOccupiedAndVoidTargets() {
        var c = canvas(p(0), p(5), Map.of(p(0), STONE, p(1), GOLD, p(3), GLASS));
        Transform.apply(c, BUILDER_CLONE,
                config("{source:{from:[0,64,0],to:[1,64,0]},offset:[3,0,0],keepExisting:true}"));
        changes(c, Map.of(p(4), GOLD));

        var sentinel = Blocks.VOID_AIR.defaultBlockState();
        var badTarget = canvas(p(0), p(5), Map.of(p(0), STONE, p(1), GOLD, p(4), sentinel));
        reject(() -> Transform.apply(badTarget, BUILDER_MOVE,
                config("{source:{from:[0,64,0],to:[1,64,0]},offset:[3,0,0]}")), "Destination is void air");
        changes(badTarget, Map.of());
        var badSource = canvas(p(0), p(5), Map.of(p(0), STONE, p(1), sentinel));
        reject(() -> Transform.apply(badSource, BUILDER_CLONE,
                config("{source:{from:[0,64,0],to:[1,64,0]},offset:[3,0,0],air:true}")), "Source is void air");
        changes(badSource, Map.of());
    }

    private static void stackUsesOriginalDimensions() {
        var before = new HashMap<BlockPos, BlockState>();
        seat(before, 0, 0);
        var c = canvas(p(0, 64, -3), p(3, 64, 2), before);
        Transform.apply(c, BUILDER_STACK,
                config("{source:{from:[0,64,0],to:[1,64,2]},repeat:[1,0,-1]}"));
        var expected = new HashMap<BlockPos, BlockState>();
        seat(expected, 2, 0);
        seat(expected, 0, -3);
        seat(expected, 2, -3);
        changes(c, expected);
    }

    private static void stackNegativeAndVerticalSparseCopies() {
        var c = canvas(p(-4, 64, 0), p(1, 65, 2), Map.of(p(0), STONE, p(1, 64, 2), GOLD,
                p(0, 64, 1), GLASS, p(-2, 64, 1), GLASS));
        Transform.apply(c, BUILDER_STACK, config("{sourceSelector:{op:'box_select',config:{box:{from:[0,64,0]}},"
                + "steps:[{op:'box_select',combine:'add',config:{box:{from:[1,64,2]}}}]},repeat:[-2,1,0],air:true}"));
        changes(c, Map.of(p(-2), STONE, p(-1, 64, 2), GOLD, p(-4), STONE, p(-3, 64, 2), GOLD,
                p(0, 65, 0), STONE, p(1, 65, 2), GOLD, p(-2, 65, 0), STONE, p(-1, 65, 2), GOLD,
                p(-4, 65, 0), STONE, p(-3, 65, 2), GOLD));
    }

    private static void stackLinearAndRejectsIncompleteCopies() {
        var before = Map.of(p(0), STONE, p(1), GOLD);
        var linear = canvas(p(0), p(7), before);
        Transform.apply(linear, BUILDER_STACK,
                config("{source:{from:[0,64,0],to:[1,64,0]},offset:[3,0,0],count:2}"));
        changes(linear, Map.of(p(3), STONE, p(4), GOLD, p(6), STONE, p(7), GOLD));

        var blocked = canvas(p(0), p(7), before);
        blocked.filter(pos -> !pos.equals(p(5)));
        reject(() -> Transform.apply(blocked, BUILDER_STACK,
                config("{source:{from:[0,64,0],to:[1,64,0]},repeat:[2,0,0]}")), "excludes builder write");
        reject(() -> Transform.apply(blocked, BUILDER_STACK,
                config("{source:{from:[0,64,0]},repeat:[1,0,0],offset:[3,0,0]}")), "repeat cannot be combined");
        reject(() -> Transform.apply(blocked, BUILDER_STACK,
                config("{source:{from:[0,64,0]},repeat:[16,16,0]}")), "at most 256 additional copies");
        changes(blocked, Map.of());
    }

    private static void eraseBoxOrConnectedByBlockType() {
        var diagonal = p(1, 65, 1);
        var continued = p(2, 64, 2);
        var max = p(4, 66, 4);
        var before = Map.of(p(0), LOG_X, diagonal, LOG_Z, continued, Blocks.OAK_LOG.defaultBlockState(),
                p(3, 65, 3), Blocks.SPRUCE_LOG.defaultBlockState(), max, LOG_X);
        var connected = canvas(p(0), max, before);
        Transform.apply(connected, BUILDER_ERASE, config("{at:[0,64,0],limit:3}"));
        changes(connected, Map.of(p(0), Canvas.AIR, diagonal, Canvas.AIR, continued, Canvas.AIR));

        var box = canvas(p(0), max, before);
        Transform.apply(box, BUILDER_ERASE, config("{source:{from:[0,64,0],to:[1,64,1]}}"));
        changes(box, Map.of(p(0), Canvas.AIR));
    }

    private static void eraseRejectsIncompleteOrUnsafeOutput() {
        var diagonal = p(1, 65, 1);
        var before = Map.of(p(0), LOG_X, diagonal, LOG_Z);
        var limited = canvas(p(0), diagonal, before);
        reject(() -> Transform.apply(limited, BUILDER_ERASE, config("{at:[0,64,0],limit:1}")), "exceeds limit 1");
        changes(limited, Map.of());

        var masked = canvas(p(0), diagonal, before);
        masked.filter(p(0)::equals);
        reject(() -> Transform.apply(masked, BUILDER_ERASE, config("{at:[0,64,0]}")), "excludes connected erase");
        changes(masked, Map.of());

        var chest = canvas(p(0), p(1), Map.of(p(0), Blocks.CHEST.defaultBlockState()),
                Map.of(p(0), Canvas.ENTITY_PRESENT));
        reject(() -> Transform.apply(chest, BUILDER_ERASE, config("{at:[0,64,0]}")), "contains a block entity");
        changes(chest, Map.of());
    }

    private static void mirrorPlacesOnlyOneReflectedCopy() {
        var c = canvas(p(0), p(4), Map.of(p(0), observer(Direction.EAST)));
        Transform.apply(c, BUILDER_MIRROR,
                config("{source:{from:[0,64,0]},center:[0,64,0],axis:'x',even:true}"));
        Transform.apply(c, BUILDER_CLONE, config("{source:{from:[0,64,0]},offset:[3,0,0]}"));
        changes(c, Map.of(p(1), observer(Direction.WEST), p(3), observer(Direction.EAST)));
    }

    private static void seat(Map<BlockPos, BlockState> cells, int x, int z) {
        cells.put(p(x, 64, z), STONE);
        cells.put(p(x + 1, 64, z), GOLD);
        cells.put(p(x, 64, z + 1), GLASS);
        cells.put(p(x + 1, 64, z + 1), observer(Direction.NORTH));
        cells.put(p(x, 64, z + 2), LOG_X);
        cells.put(p(x + 1, 64, z + 2), LOG_Z);
    }

    private static BlockState observer(Direction direction) {
        return Blocks.OBSERVER.defaultBlockState().setValue(BlockStateProperties.FACING, direction)
                .setValue(BlockStateProperties.POWERED, true);
    }

    private static BlockPos p(int x) {
        return p(x, 64, 0);
    }

    private static BlockPos p(int x, int y, int z) {
        return new BlockPos(x, y, z);
    }
}
