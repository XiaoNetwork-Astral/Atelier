package me.bluefunny.atelier.client.axiom;

import static me.bluefunny.atelier.client.axiom.CanvasExamples.canvas;
import static me.bluefunny.atelier.client.axiom.CanvasExamples.changes;
import static me.bluefunny.atelier.client.axiom.CanvasExamples.config;
import static me.bluefunny.atelier.client.axiom.CanvasExamples.reject;

import java.util.Map;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.Half;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.minecraft.world.level.block.state.properties.StairsShape;

import me.bluefunny.atelier.axiom.AxiomTool;

final class TransformKernelChecks {
    private static final BlockState STONE = Blocks.STONE.defaultBlockState();
    private static final BlockState GOLD = Blocks.GOLD_BLOCK.defaultBlockState();
    private static final BlockState GLASS = Blocks.GLASS.defaultBlockState();
    private static final BlockState CHEST = Blocks.CHEST.defaultBlockState();

    private TransformKernelChecks() {
    }

    static void run() {
        CanvasExamples.verify(
                TransformKernelChecks::moveOverlapsFromSnapshot,
                TransformKernelChecks::cloneMirroredAndStackLinear,
                TransformKernelChecks::rejectBlockEntityCopies,
                TransformKernelChecks::rejectSameStateEntityCopies,
                TransformKernelChecks::smearStopsAtWall,
                TransformKernelChecks::smearNearestAndSignedHalfStep,
                TransformKernelChecks::rejectUnreadTransform,
                TransformKernelChecks::rotationCopiesAndTranslation,
                TransformKernelChecks::rotationPreservesSlabState,
                TransformKernelChecks::rotationPreservesStairShape,
                TransformKernelChecks::rotationPreservesAttachments,
                TransformKernelChecks::rotationPreservesDirectionalConnections,
                TransformKernelChecks::horizontalSweepRotatesFacing,
                TransformKernelChecks::sweepCrossesEveryCell,
                TransformKernelChecks::twistClearsOnlyVacatedCells,
                TransformKernelChecks::horizontalTwistPreservesOrRejectsSlabs,
                TransformKernelChecks::stampProjectedSpacing,
                TransformKernelChecks::stampMasksAndAir,
                TransformKernelChecks::stampTransformedNearFace);
    }

    private static void moveOverlapsFromSnapshot() {
        var before = Map.of(p(0), STONE, p(1), GOLD, p(2), GLASS);
        var cfg = config("{source:{from:[0,64,0],to:[1,64,0]},offset:[1,0,0]}");
        var moved = canvas(p(0), p(2), before);
        Transform.apply(moved, AxiomTool.BUILDER_MOVE, cfg);
        changes(moved, Map.of(p(0), Canvas.AIR, p(1), STONE, p(2), GOLD));

        var blocked = canvas(p(0), p(2), before);
        blocked.filter(pos -> !pos.equals(p(2)));
        reject(() -> Transform.apply(blocked, AxiomTool.BUILDER_MOVE, cfg), "complete source and destination");
        changes(blocked, Map.of());
    }

    private static void cloneMirroredAndStackLinear() {
        var source = Map.of(p(0), STONE, p(1), GOLD);
        var cloned = canvas(p(0), p(15), source);
        Transform.apply(cloned, AxiomTool.BUILDER_CLONE,
                config("{source:{from:[0,64,0],to:[1,64,0]},offset:[10,0,0],mirror:'x'}"));
        changes(cloned, Map.of(p(10), GOLD, p(11), STONE));
        Transform.apply(cloned, AxiomTool.BUILDER_CLONE,
                config("{source:{from:[0,64,0],to:[1,64,0]},offset:[14,0,0],mirror:'x'}"));
        changes(cloned, Map.of(p(10), GOLD, p(11), STONE, p(14), GOLD, p(15), STONE));

        var stacked = canvas(p(0), p(7), source);
        Transform.apply(stacked, AxiomTool.BUILDER_STACK,
                config("{source:{from:[0,64,0],to:[1,64,0]},offset:[3,0,0],count:2}"));
        changes(stacked, Map.of(p(3), STONE, p(4), GOLD, p(6), STONE, p(7), GOLD));
    }

    private static void rejectBlockEntityCopies() {
        var cfg = config("{source:{from:[0,64,0],to:[1,64,0]},offset:[2,0,0]}");
        var source = canvas(p(0), p(3), Map.of(p(0), STONE, p(1), CHEST), Map.of(p(1), Canvas.ENTITY_PRESENT));
        reject(() -> Transform.apply(source, AxiomTool.BUILDER_CLONE, cfg), "Source contains a block entity");
        changes(source, Map.of());

        var destination = canvas(p(0), p(3), Map.of(p(0), STONE, p(1), GOLD, p(3), CHEST),
                Map.of(p(3), Canvas.ENTITY_PRESENT));
        reject(() -> Transform.apply(destination, AxiomTool.BUILDER_CLONE, cfg),
                "Destination contains a block entity");
        changes(destination, Map.of());

        var stamp = canvas(p(0), p(3).above(), Map.of(p(0), CHEST, p(3), GLASS), Map.of(p(0), Canvas.ENTITY_PRESENT));
        stamp.filter(pos -> pos.equals(p(3)) || pos.equals(p(3).above()));
        reject(() -> Transform.apply(stamp, AxiomTool.STAMP,
                config("{source:{from:[0,64,0]},points:[[3,64,0]],maskMode:'origin'}")),
                "Source contains a block entity");
        changes(stamp, Map.of());
    }

    private static void rejectSameStateEntityCopies() {
        var barrel = Blocks.BARREL.defaultBlockState();
        var before = Map.of(p(0), STONE, p(1), barrel, p(3), barrel);
        var entities = Map.of(p(1), Canvas.ENTITY_PRESENT, p(3), Canvas.ENTITY_PRESENT);
        var offset = config("{source:{from:[0,64,0],to:[1,64,0]},offset:[2,0,0]}");
        var stack = config("{source:{from:[0,64,0],to:[1,64,0]},repeat:[1,0,0]}");
        var stay = config("{source:{from:[0,64,0],to:[1,64,0]},offset:[0,0,0]}");
        for (var tool : new AxiomTool[]{AxiomTool.BUILDER_CLONE, AxiomTool.BUILDER_STACK, AxiomTool.MODIFY}) {
            var c = canvas(p(0), p(3), before, entities);
            reject(() -> Transform.apply(c, tool, tool == AxiomTool.BUILDER_STACK ? stack : offset),
                    "Source contains a block entity");
            changes(c, Map.of());
            Transform.apply(c, tool, stay);
            changes(c, Map.of());
        }

        var kept = canvas(p(0), p(3), before, entities);
        offset.addProperty("keepExisting", true);
        Transform.apply(kept, AxiomTool.BUILDER_CLONE, offset);
        changes(kept, Map.of(p(2), STONE));
    }

    private static void smearStopsAtWall() {
        var before = Map.of(p(0), STONE, p(2), GLASS, p(4), GOLD);
        var cfg = config("{source:{from:[0,64,0],to:[1,64,0]},offset:[3,0,0]}");
        var againstWall = canvas(p(0), p(4), before);
        Transform.apply(againstWall, AxiomTool.BUILDER_SMEAR, cfg);
        changes(againstWall, Map.of(p(1), STONE));

        var withAir = canvas(p(0), p(4), before);
        cfg.addProperty("air", true);
        Transform.apply(withAir, AxiomTool.BUILDER_SMEAR, cfg);
        changes(withAir, Map.of(p(2), Canvas.AIR, p(4), Canvas.AIR));
    }

    private static void smearNearestAndSignedHalfStep() {
        var nearest = canvas(p(0), p(4), Map.of(p(0), STONE, p(1), GOLD));
        Transform.apply(nearest, AxiomTool.BUILDER_SMEAR,
                config("{source:{from:[0,64,0],to:[1,64,0]},offset:[3,0,0]}"));
        changes(nearest, Map.of(p(2), GOLD, p(3), GOLD, p(4), GOLD));

        var negative = canvas(new BlockPos(-2, 64, -1), p(0), Map.of(p(0), STONE));
        Transform.apply(negative, AxiomTool.BUILDER_SMEAR,
                config("{source:{from:[0,64,0]},offset:[-2,0,-1]}"));
        changes(negative, Map.of(new BlockPos(-1, 64, -1), STONE, new BlockPos(-2, 64, -1), STONE));

        var bounded = canvas(p(0), p(2), Map.of(p(0), STONE));
        reject(() -> Transform.apply(bounded, AxiomTool.BUILDER_SMEAR,
                config("{source:{from:[0,64,0]},offset:[3,0,0]}")), "Include");
        changes(bounded, Map.of());
    }

    private static void rejectUnreadTransform() {
        var cfg = config("{source:{from:[0,64,0],to:[1,64,0]},offset:[2,0,0],air:true}");
        var smear = canvas(p(0), p(3), Map.of(p(0), STONE, p(2), Blocks.VOID_AIR.defaultBlockState(), p(3), GLASS));
        reject(() -> Transform.apply(smear, AxiomTool.BUILDER_SMEAR, cfg), "Destination is void air");
        changes(smear, Map.of());

        var unknownSource = Map.of(p(0), STONE, p(1), Blocks.VOID_AIR.defaultBlockState(), p(3), GLASS);
        var modify = canvas(p(0), p(3), unknownSource);
        reject(() -> Transform.apply(modify, AxiomTool.MODIFY, cfg), "Source is void air");
        changes(modify, Map.of());

        var bounded = canvas(p(0), p(3), Map.of(p(0), STONE, p(3), Blocks.VOID_AIR.defaultBlockState()));
        reject(() -> Transform.apply(bounded, AxiomTool.MODIFY, cfg), "Destination is void air");
        changes(bounded, Map.of());
    }

    private static void rotationCopiesAndTranslation() {
        var rotated = canvas(new BlockPos(-1, 64, -1), new BlockPos(1, 71, 1),
                Map.of(p(1), observer(Direction.EAST)));
        Transform.apply(rotated, AxiomTool.MODIFY, config("""
                {source:{from:[1,64,0]},mode:'rotate',center:[0,64,0],copies:3,translation:[0,6,0]}
                """));
        changes(rotated, Map.of(new BlockPos(0, 66, -1), observer(Direction.NORTH),
                new BlockPos(-1, 68, 0), observer(Direction.WEST),
                new BlockPos(0, 70, 1), observer(Direction.SOUTH)));

        var defaults = canvas(p(0), new BlockPos(0, 71, 0), Map.of(p(0), STONE));
        Transform.apply(defaults, AxiomTool.MODIFY,
                config("{source:{from:[0,64,0]},mode:'rotate',translation:[0,7,0]}"));
        changes(defaults, Map.of(new BlockPos(0, 65, 0), STONE, new BlockPos(0, 66, 0), STONE,
                new BlockPos(0, 67, 0), STONE, new BlockPos(0, 68, 0), STONE, new BlockPos(0, 69, 0), STONE,
                new BlockPos(0, 70, 0), STONE, new BlockPos(0, 71, 0), STONE));

        var offset = canvas(new BlockPos(-2, 64, -1), new BlockPos(4, 64, 2), Map.of(p(2), STONE));
        Transform.apply(offset, AxiomTool.MODIFY, config("""
                {source:{from:[2,64,0]},mode:'rotate',center:[0.35,64,0],angle:180,copies:2,
                 translation:[1.2,0,0],offset:[0,0,1]}
                """));
        changes(offset, Map.of(new BlockPos(0, 64, 1), STONE, new BlockPos(3, 64, 2), STONE));

        var relative = canvas(p(0), p(5), Map.of(p(0), STONE, p(1), GOLD));
        Transform.apply(relative, AxiomTool.MODIFY, config("""
                {source:{from:[0,64,0],to:[1,64,0]},mode:'translate',offset:[1,0,0],relative:true,copies:2}
                """));
        changes(relative, Map.of(p(2), STONE, p(3), GOLD, p(4), STONE, p(5), GOLD));
    }

    private static void rotationPreservesSlabState() {
        var bottom = Blocks.STONE_SLAB.defaultBlockState().setValue(BlockStateProperties.SLAB_TYPE, SlabType.BOTTOM)
                .setValue(BlockStateProperties.WATERLOGGED, true);
        var top = bottom.setValue(BlockStateProperties.SLAB_TYPE, SlabType.TOP);
        var full = bottom.setValue(BlockStateProperties.SLAB_TYPE, SlabType.DOUBLE)
                .setValue(BlockStateProperties.WATERLOGGED, false);
        rotatedState("x", 180, bottom, top);
        rotatedState("y", 90, top, top);
        rotatedState("z", -180, top, bottom);
        rotatedState("x", -90, full, full);
        rotatedState("z", 90, full, full);
    }

    private static void rotationPreservesAttachments() {
        var hatch = Canvas.state("oak_trapdoor[facing=east,half=bottom,open=false,waterlogged=true]");
        rotatedState("x", 180, hatch, Canvas.state("oak_trapdoor[facing=east,half=top,open=false,waterlogged=true]"));
        rotatedState("z", 180, Canvas.state("oak_button[face=floor,facing=east]"),
                Canvas.state("oak_button[face=ceiling,facing=west]"));
        rejectRotation("x", 90, hatch);

        var lantern = Canvas.state("lantern[hanging=false,waterlogged=false]");
        var hanging = Canvas.state("lantern[hanging=true,waterlogged=false]");
        rotatedState("x", 180, lantern, hanging);
        rotatedState("z", -180, hanging, lantern);
        rotatedState("z", 180, Canvas.state("soul_lantern[hanging=true,waterlogged=true]"),
                Canvas.state("soul_lantern[hanging=false,waterlogged=true]"));
        rotatedState("y", 90, hanging, hanging);
        rejectRotation("x", 90, lantern);
        rejectRotation("z", -90, hanging);

        var door = canvas(p(0), p(2).above(), Map.of(
                p(0), Canvas.state("oak_door[half=lower,facing=north,hinge=left]"),
                p(0).above(), Canvas.state("oak_door[half=upper,facing=north,hinge=left]")));
        Transform.apply(door, AxiomTool.MODIFY, config("""
                {source:{from:[0,64,0],to:[0,65,0]},mode:'rotate',axis:'x',angle:180,copies:1,offset:[2,0,0]}
                """));
        changes(door, Map.of(p(2), Canvas.state("oak_door[half=lower,facing=south,hinge=right]"),
                p(2).above(), Canvas.state("oak_door[half=upper,facing=south,hinge=right]")));
    }

    private static void rotationPreservesStairShape() {
        var outer = stair(Direction.NORTH, Half.BOTTOM, StairsShape.OUTER_LEFT);
        rotatedState("x", 180, outer, stair(Direction.SOUTH, Half.TOP, StairsShape.OUTER_RIGHT));
        rotatedState("y", 90, outer, stair(Direction.WEST, Half.BOTTOM, StairsShape.OUTER_LEFT));
        rotatedState("z", 180, stair(Direction.EAST, Half.TOP, StairsShape.INNER_RIGHT),
                stair(Direction.WEST, Half.BOTTOM, StairsShape.INNER_LEFT));
        rotatedState("z", -90, stair(Direction.EAST, Half.TOP, StairsShape.STRAIGHT),
                stair(Direction.EAST, Half.BOTTOM, StairsShape.STRAIGHT));
        rotatedState("x", 90, stair(Direction.SOUTH, Half.BOTTOM, StairsShape.INNER_RIGHT),
                stair(Direction.NORTH, Half.BOTTOM, StairsShape.INNER_LEFT));
        rotatedState("x", 90, stair(Direction.EAST, Half.BOTTOM, StairsShape.INNER_LEFT),
                stair(Direction.EAST, Half.TOP, StairsShape.INNER_LEFT));

        rejectRotation("x", 90, outer);
    }

    private static void rotationPreservesDirectionalConnections() {
        // A quarter turn carries north to up and up to south. Read both from the original state.
        rotatedState("x", 90, Canvas.state("glow_lichen[north=true,up=true,east=true,waterlogged=true]"),
                Canvas.state("glow_lichen[up=true,south=true,east=true,waterlogged=true]"));
        rotatedState("z", -90, Canvas.state("glow_lichen[west=true,down=true]"),
                Canvas.state("glow_lichen[up=true,west=true]"));
        rotatedState("x", 180, Canvas.state("oak_fence[north=true,east=true]"),
                Canvas.state("oak_fence[south=true,east=true]"));
        rotatedState("x", 180, Canvas.state("cobblestone_wall[north=tall,up=true]"),
                Canvas.state("cobblestone_wall[south=tall,up=true]"));
        rotatedState("x", 90, Canvas.state("vine[up=true]"), Canvas.state("vine[south=true]"));
        rejectRotation("x", 180, Canvas.state("vine[up=true]"));
        rejectRotation("x", 90, Canvas.state("oak_fence[north=true]"));
        rejectRotation("z", 180, Canvas.state("cobblestone_wall[west=low]"));
        rejectRotation("x", 180, Canvas.state("rail[shape=ascending_east]"));
        rejectRotation("z", 90, Canvas.state("redstone_wire[west=side]"));
    }

    private static void rejectRotation(String axis, int angle, BlockState source) {
        var rejected = canvas(p(0), p(2), Map.of(p(0), source));
        reject(() -> Transform.apply(rejected, AxiomTool.MODIFY, config("""
                {source:{from:[0,64,0]},mode:'rotate',axis:'%s',angle:%d,copies:1,offset:[2,0,0]}
                """.formatted(axis, angle))), "Cannot rotate block orientation");
        changes(rejected, Map.of());
    }

    private static void rotatedState(String axis, int angle, BlockState source, BlockState expected) {
        var rotated = canvas(p(0), p(2), Map.of(p(0), source));
        Transform.apply(rotated, AxiomTool.MODIFY, config("""
                {source:{from:[0,64,0]},mode:'rotate',axis:'%s',angle:%d,copies:1,offset:[2,0,0]}
                """.formatted(axis, angle)));
        changes(rotated, Map.of(p(2), expected));
    }

    private static void horizontalSweepRotatesFacing() {
        var cfg = config("{source:{from:[0,65,0]},mode:'revolve',axis:'x',center:[0,64,0],angle:90}");
        var corner = new BlockPos(0, 65, 1);
        var sweep = canvas(p(0), corner, Map.of(p(0).above(), observer(Direction.UP)));
        Transform.apply(sweep, AxiomTool.MODIFY, cfg);
        changes(sweep, Map.of(corner, observer(Direction.SOUTH), new BlockPos(0, 64, 1), observer(Direction.SOUTH)));

        var north = stair(Direction.NORTH, Half.BOTTOM, StairsShape.STRAIGHT);
        var stairs = canvas(p(0), corner, Map.of(p(0).above(), north));
        Transform.apply(stairs, AxiomTool.MODIFY, cfg);
        var top = north.setValue(StairBlock.HALF, Half.TOP);
        changes(stairs, Map.of(corner, top, new BlockPos(0, 64, 1), top));

        var east = stair(Direction.EAST, Half.BOTTOM, StairsShape.STRAIGHT);
        var unsupported = canvas(p(0), corner, Map.of(p(0).above(), east));
        reject(() -> Transform.apply(unsupported, AxiomTool.MODIFY, cfg), "Cannot rotate block orientation");
        changes(unsupported, Map.of());

        var slab = canvas(p(0).below(), corner, Map.of(p(0).above(), Blocks.STONE_SLAB.defaultBlockState()));
        cfg.addProperty("angle", 180);
        // The end is representable, but a sweep cannot skip the intermediate vertical slab.
        reject(() -> Transform.apply(slab, AxiomTool.MODIFY, cfg), "Cannot rotate block orientation");
        changes(slab, Map.of());
    }

    private static void sweepCrossesEveryCell() {
        var diagonal = canvas(p(0), new BlockPos(1, 64, 2), Map.of(p(0).south(), STONE));
        Transform.apply(diagonal, AxiomTool.MODIFY, config("""
                {source:{from:[0,64,0],to:[0,64,1]},mode:'revolve',angle:0,translation:[1,0,1]}
                """));
        changes(diagonal, Map.of(new BlockPos(1, 64, 2), STONE));

        var tangent = canvas(p(0), p(2).south(), Map.of(p(1), STONE));
        Transform.apply(tangent, AxiomTool.MODIFY, config("""
                {source:{from:[0,64,0],to:[1,64,0]},mode:'revolve',center:[1.5,64,0],angle:90}
                """));
        changes(tangent, Map.of(p(2).south(), STONE));

        var opposite = canvas(p(0).north(), p(2), Map.of(p(1), STONE));
        Transform.apply(opposite, AxiomTool.MODIFY, config("""
                {source:{from:[0,64,0],to:[1,64,0]},mode:'revolve',center:[1.5,64,0],angle:-90}
                """));
        changes(opposite, Map.of(p(2), STONE));

        var sweep = canvas(new BlockPos(0, 64, -2), p(2), Map.of(p(2), STONE));
        Transform.apply(sweep, AxiomTool.MODIFY,
                config("{source:{from:[2,64,0]},mode:'revolve',center:[0,64,0],angle:90}"));
        changes(sweep, Map.of(new BlockPos(2, 64, -1), STONE, new BlockPos(1, 64, -1), STONE,
                new BlockPos(1, 64, -2), STONE, new BlockPos(0, 64, -2), STONE));

        var climbing = canvas(p(-2), new BlockPos(2, 66, 2), Map.of(p(2), STONE));
        Transform.apply(climbing, AxiomTool.MODIFY, config("""
                {source:{from:[2,64,0]},mode:'revolve',center:[0,64,0],angle:-180,translation:[0,2,0]}
                """));
        changes(climbing, Map.of(new BlockPos(2, 64, 1), STONE, new BlockPos(1, 64, 1), STONE,
                new BlockPos(1, 65, 1), STONE, new BlockPos(1, 65, 2), STONE, new BlockPos(0, 65, 2), STONE,
                new BlockPos(-1, 65, 2), STONE, new BlockPos(-1, 65, 1), STONE, new BlockPos(-1, 66, 1), STONE,
                new BlockPos(-2, 66, 1), STONE, new BlockPos(-2, 66, 0), STONE));
    }

    private static void twistClearsOnlyVacatedCells() {
        var flat = canvas(p(0), p(5), Map.of(p(1), STONE));
        Transform.apply(flat, AxiomTool.MODIFY,
                config("{source:{from:[0,64,0],to:[1,64,0]},mode:'twist',angle:90,at:[4,64,0]}"));
        changes(flat, Map.of());

        var before = Map.of(p(2), STONE, p(2).above(), GOLD);
        var cfg = config("""
                {source:{from:[0,64,0],to:[2,65,0]},mode:'twist',angle:90,center:[0,64,0]}
                """);
        var top = new BlockPos(0, 65, -2);
        var twist = canvas(new BlockPos(0, 64, -2), p(2).above(), before);
        Transform.apply(twist, AxiomTool.MODIFY, cfg);
        changes(twist, Map.of(p(2).above(), Canvas.AIR, top, GOLD));

        var blocked = canvas(new BlockPos(0, 64, -2), p(2).above(), before);
        blocked.filter(pos -> !pos.equals(top));
        reject(() -> Transform.apply(blocked, AxiomTool.MODIFY, cfg), "complete source and destination");
        changes(blocked, Map.of());
    }

    private static void horizontalTwistPreservesOrRejectsSlabs() {
        var bottom = Blocks.STONE_SLAB.defaultBlockState().setValue(BlockStateProperties.SLAB_TYPE, SlabType.BOTTOM);
        var before = Map.of(p(0), STONE, p(0).south(), bottom);
        var cfg = config("""
                {source:{from:[0,64,0],to:[0,64,1]},mode:'twist',axis:'z',angle:180,offset:[2,0,0]}
                """);
        var twist = canvas(p(0), p(2).south(), before);
        Transform.apply(twist, AxiomTool.MODIFY, cfg);
        changes(twist, Map.of(p(0).south(), Canvas.AIR,
                p(2).south(), bottom.setValue(BlockStateProperties.SLAB_TYPE, SlabType.TOP)));

        var rejected = canvas(p(0), p(2).south(), before);
        cfg.addProperty("angle", -90);
        reject(() -> Transform.apply(rejected, AxiomTool.MODIFY, cfg), "Cannot rotate block orientation");
        changes(rejected, Map.of());
    }

    private static void stampProjectedSpacing() {
        var source = Map.of(p(0), STONE, p(5), GLASS, p(6), GLASS);
        var cfg = config("""
                {source:{from:[0,64,0]},points:[[5,64,0],[6,64,0]],minSpacingPercentage:100,
                 baseChance:1,randomYaw:false,randomXZFlip:false,seed:1}
                """);
        var spaced = canvas(p(0), p(6).above(), source);
        Transform.apply(spaced, AxiomTool.STAMP, cfg);
        changes(spaced, Map.of(p(5).above(), STONE));

        var unrestricted = canvas(p(0), p(6).above(), source);
        cfg.addProperty("minSpacingPercentage", 0);
        Transform.apply(unrestricted, AxiomTool.STAMP, cfg);
        changes(unrestricted, Map.of(p(5).above(), STONE, p(6).above(), STONE));

        var differentHeights = canvas(p(0), new BlockPos(6, 67, 0),
                Map.of(p(0), STONE, p(5), GLASS, new BlockPos(6, 66, 0), GLASS));
        Transform.apply(differentHeights, AxiomTool.STAMP, config("""
                {source:{from:[0,64,0]},points:[[5,64,0],[6,66,0]],minSpacingPercentage:100,seed:1}
                """));
        changes(differentHeights, Map.of(p(5).above(), STONE));
    }

    private static void stampMasksAndAir() {
        var hit = p(5);
        var output = hit.above();
        var glass = p(6).above();
        var before = Map.of(p(0), STONE, hit, GLASS, glass, GLASS);
        var cfg = config("{source:{from:[0,64,0],to:[1,64,0]},points:[[5,64,0]],maskMode:'all'}");
        var noAir = canvas(p(0), glass, before);
        Transform.apply(noAir, AxiomTool.STAMP, cfg);
        changes(noAir, Map.of(output, STONE));

        var withAir = canvas(p(0), glass, before);
        cfg.addProperty("air", true);
        Transform.apply(withAir, AxiomTool.STAMP, cfg);
        changes(withAir, Map.of(output, STONE, glass, Canvas.AIR));

        var outputOnly = canvas(p(0), glass, before);
        outputOnly.filter(output::equals);
        Transform.apply(outputOnly, AxiomTool.STAMP, cfg);
        changes(outputOnly, Map.of(output, STONE));

        var matchedOutputOnly = canvas(p(0), glass, before);
        matchedOutputOnly.filter(output::equals);
        cfg.add("match", config("{air:true}"));
        Transform.apply(matchedOutputOnly, AxiomTool.STAMP, cfg);
        changes(matchedOutputOnly, Map.of());
        cfg.addProperty("maskMode", "blocks");
        Transform.apply(matchedOutputOnly, AxiomTool.STAMP, cfg);
        changes(matchedOutputOnly, Map.of(output, STONE));

        var originOnly = canvas(p(0), new BlockPos(6, 67, 0), before);
        originOnly.filter(hit::equals);
        Transform.apply(originOnly, AxiomTool.STAMP, config("""
                {source:{from:[0,64,0]},points:[[5,67,0]],placeMode:'surface',maskMode:'origin'}
                """));
        changes(originOnly, Map.of());
        var admitted = canvas(p(0), new BlockPos(6, 67, 0), before);
        admitted.filter(pos -> pos.equals(hit) || pos.equals(output));
        Transform.apply(admitted, AxiomTool.STAMP, config("""
                {source:{from:[0,64,0]},points:[[5,67,0]],placeMode:'surface',maskMode:'origin'}
                """));
        changes(admitted, Map.of(output, STONE));

        var bounded = canvas(p(0), p(5), Map.of(p(0), STONE, hit, GLASS));
        bounded.filter(hit::equals);
        reject(() -> Transform.apply(bounded, AxiomTool.STAMP,
                config("{source:{from:[0,64,0]},points:[[5,64,0]],maskMode:'origin'}")), "Include");
        changes(bounded, Map.of());
    }

    private static void stampTransformedNearFace() {
        var hit = p(5).above();
        var lower = new BlockPos(0, 63, 0);
        var flipped = canvas(lower, p(6).above(), Map.of(p(0), STONE, p(2).above(), GOLD, hit, GLASS));
        Transform.apply(flipped, AxiomTool.STAMP, config("""
                {source:{from:[0,64,0],to:[2,65,0]},points:[[5,65,0]],direction:'down'}
                """));
        changes(flipped, Map.of(p(4), STONE, new BlockPos(6, 63, 0), GOLD));
    }

    private static BlockState stair(Direction facing, Half half, StairsShape shape) {
        return Blocks.OAK_STAIRS.defaultBlockState().setValue(StairBlock.FACING, facing)
                .setValue(StairBlock.HALF, half).setValue(StairBlock.SHAPE, shape)
                .setValue(BlockStateProperties.WATERLOGGED, true);
    }

    private static BlockState observer(Direction direction) {
        return Blocks.OBSERVER.defaultBlockState().setValue(BlockStateProperties.FACING, direction);
    }

    private static BlockPos p(int x) {
        return new BlockPos(x, 64, 0);
    }
}
