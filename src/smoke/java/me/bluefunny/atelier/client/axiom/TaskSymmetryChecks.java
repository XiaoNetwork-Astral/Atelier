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
import net.minecraft.world.level.block.state.properties.StairsShape;

import me.bluefunny.atelier.axiom.CanvasPages;

/** Independent block-center, orientation, and atomic rejection examples. */
public final class TaskSymmetryChecks {
    private static final BlockState STONE = Blocks.STONE.defaultBlockState();
    private static final BlockState GOLD = Blocks.GOLD_BLOCK.defaultBlockState();

    private TaskSymmetryChecks() {
    }

    public static void run() {
        CanvasExamples.verify(TaskSymmetryChecks::persistsOnlyWithinItsTask,
                TaskSymmetryChecks::rotatesReflectionsWithoutDuplicateChanges,
                TaskSymmetryChecks::mirrorsCompleteState, TaskSymmetryChecks::copiesExplicitAir,
                TaskSymmetryChecks::invalidSettingsKeepTheLastValidTask,
                TaskSymmetryChecks::rejectsBoundsAndMaskBeforeCopying,
                TaskSymmetryChecks::rejectsHolesAndBlockEntities, TaskSymmetryChecks::rejectsConflictsAndBudget,
                TaskSymmetryChecks::checksDestinationMaterialBeforeAddingCopies);
    }

    private static void persistsOnlyWithinItsTask() {
        var task = xTask();
        var other = new TaskSymmetry();
        var query = config("{mode:'get'}");
        var expected = config("""
                {active:true,area:{from:[-3,64,0],to:[3,64,0]},center:[1,64.5,0.5],axes:'x',rotate:false}
                """);
        require(task.active() && task.configure(query).equals(expected), "The active task was not queryable");
        require(!other.active() && !other.configure(query).get("active").getAsBoolean(), "Task state leaked");

        var first = line();
        first.put(p(0), STONE);
        task.expand(first, null);
        changes(first, Map.of(p(0), STONE, p(1), STONE));

        var second = line();
        second.put(p(2), GOLD);
        task.expand(second, null);
        changes(second, Map.of(p(2), GOLD, p(-1), GOLD));

        var isolated = line();
        isolated.put(p(0), STONE);
        other.expand(isolated, null);
        changes(isolated, Map.of(p(0), STONE));
        other.configure(config("""
                {mode:'set',area:{from:[-3,64,0],to:[3,64,0]},center:[0,64.5,0.5],axes:'x'}
                """));

        require(!task.configure(config("{mode:'clear'}")).get("active").getAsBoolean() && !task.active(),
                "Clear left the task active");
        var third = line();
        third.put(p(3), STONE);
        task.expand(third, null);
        changes(third, Map.of(p(3), STONE));

        var stillActive = line();
        stillActive.put(p(0), GOLD);
        other.expand(stillActive, null);
        changes(stillActive, Map.of(p(0), GOLD, p(-1), GOLD));
        other.clear();
        require(!other.active(), "Direct task teardown did not clear symmetry");
    }

    private static void rotatesReflectionsWithoutDuplicateChanges() {
        var task = new TaskSymmetry();
        var reply = task.configure(config("""
                {mode:'set',area:{from:[2,64,2],to:[-2,64,-2]},center:[0.5,64.5,0.5],axes:'zx',rotate:true}
                """));
        require(reply.get("axes").getAsString().equals("xz"), "Axes were not returned in declared order");
        var c = canvas(p(-2, 64, -2), p(2, 64, 2), Map.of());
        var east = observer(Direction.EAST);
        var south = observer(Direction.SOUTH);
        var west = observer(Direction.WEST);
        var north = observer(Direction.NORTH);
        c.put(p(1, 64, 2), east);
        task.expand(c, null);
        // Turning (+1,+2) clockwise gives (-2,+1), and reflecting X first gives (-1,+2) facing west.
        changes(c, Map.of(p(1, 64, 2), east, p(-2, 64, 1), south, p(-1, 64, -2), west,
                p(2, 64, -1), north, p(-1, 64, 2), west, p(-2, 64, -1), north,
                p(1, 64, -2), east, p(2, 64, 1), south));
    }

    private static void mirrorsCompleteState() {
        var topLeft = Blocks.OAK_STAIRS.defaultBlockState().setValue(StairBlock.FACING, Direction.NORTH)
                .setValue(StairBlock.HALF, Half.TOP).setValue(StairBlock.SHAPE, StairsShape.OUTER_LEFT)
                .setValue(BlockStateProperties.WATERLOGGED, true);
        var horizontal = line();
        horizontal.put(p(0), topLeft);
        xTask().expand(horizontal, null);
        changes(horizontal, Map.of(p(0), topLeft, p(1), topLeft.setValue(StairBlock.SHAPE, StairsShape.OUTER_RIGHT)));

        var vertical = new TaskSymmetry();
        vertical.configure(config("""
                {mode:'set',area:{from:[0,63,0],to:[2,64,0]},center:[0.5,64,0.5],axes:'y'}
                """));
        var lowerStair = p(0, 63, 0);
        var lowerObserver = p(1, 63, 0);
        var c = canvas(lowerStair, p(2), Map.of());
        var up = observer(Direction.UP);
        c.put(p(0), topLeft);
        c.put(p(1), up);
        vertical.expand(c, null);
        changes(c, Map.of(p(0), topLeft, lowerStair, topLeft.setValue(StairBlock.HALF, Half.BOTTOM),
                p(1), up, lowerObserver, observer(Direction.DOWN)));

        var unsupported = canvas(lowerStair, p(2), Map.of());
        var rail = Blocks.RAIL.defaultBlockState();
        unsupported.put(p(0), STONE);
        unsupported.put(p(1), rail);
        reject(() -> vertical.expand(unsupported, null), "cannot reflect shape across Y");
        changes(unsupported, Map.of(p(0), STONE, p(1), rail));
    }

    private static void copiesExplicitAir() {
        var c = canvas(p(-3), p(3), Map.of(p(0), STONE, p(1), GOLD));
        c.put(p(0), Canvas.AIR);
        xTask().expand(c, null);
        changes(c, Map.of(p(0), Canvas.AIR, p(1), Canvas.AIR));

        var alreadyThere = canvas(p(-3), p(3), Map.of(p(1), STONE));
        alreadyThere.put(p(0), STONE);
        xTask().expand(alreadyThere, null);
        changes(alreadyThere, Map.of(p(0), STONE));
    }

    private static void invalidSettingsKeepTheLastValidTask() {
        var task = xTask();
        var before = task.configure(config("{mode:'get'}"));
        reject(() -> task.configure(config("""
                {mode:'set',area:{from:[-3,64,0],to:[3,64,0]},center:[4.5,64.5,0.5],axes:'x'}
                """)), "center is outside the task area");
        reject(() -> task.configure(config("""
                {mode:'set',area:{from:[-3,64,0],to:[3,64,0]},center:[1.0000000000000001,64.5,0.5],axes:'x'}
                """)), "half-block grid");
        reject(() -> task.configure(config("""
                {mode:'set',area:{from:[-3,64,0],to:[3,64,0]},center:[1,64.5,0.5],rotate:true}
                """)), "center x and z");
        require(task.configure(config("{mode:'get'}")).equals(before), "A rejected setting replaced the active task");
        var c = line();
        c.put(p(0), STONE);
        task.expand(c, null);
        changes(c, Map.of(p(0), STONE, p(1), STONE));
    }

    private static void rejectsBoundsAndMaskBeforeCopying() {
        var narrow = new TaskSymmetry();
        narrow.configure(config("""
                {mode:'set',area:{from:[-2,64,0],to:[2,64,0]},center:[0,64.5,0.5],axes:'x'}
                """));
        var targetOutside = line();
        targetOutside.put(p(-1), STONE);
        targetOutside.put(p(2), GOLD);
        reject(() -> narrow.expand(targetOutside, null), "target outside the task area");
        changes(targetOutside, Map.of(p(-1), STONE, p(2), GOLD));

        var sourceOutside = line();
        sourceOutside.put(p(-1), STONE);
        sourceOutside.put(p(3), GOLD);
        reject(() -> narrow.expand(sourceOutside, null), "original outside the task area");
        changes(sourceOutside, Map.of(p(-1), STONE, p(3), GOLD));

        var next = line();
        next.put(p(-1), STONE);
        narrow.expand(next, null);
        changes(next, Map.of(p(-1), STONE, p(0), STONE));

        var task = xTask();
        var canvasOutside = canvas(p(-1), p(1), Map.of());
        canvasOutside.put(p(-1), STONE);
        reject(() -> task.expand(canvasOutside, null), "outside the canvas");
        changes(canvasOutside, Map.of(p(-1), STONE));

        var masked = line();
        masked.filter(pos -> !pos.equals(p(1)));
        masked.put(p(-1), STONE);
        masked.put(p(0), GOLD);
        reject(() -> task.expand(masked, null), "outside the selection mask");
        changes(masked, Map.of(p(-1), STONE, p(0), GOLD));
    }

    private static void rejectsHolesAndBlockEntities() {
        var task = xTask();
        var hole = canvas(p(-3), p(3), Map.of(p(1), Blocks.VOID_AIR.defaultBlockState()));
        hole.put(p(-1), STONE);
        hole.put(p(0), GOLD);
        reject(() -> task.expand(hole, null), "canvas hole");
        changes(hole, Map.of(p(-1), STONE, p(0), GOLD));

        for (int flag : new int[]{Canvas.ENTITY_PRESENT, Canvas.ENTITY_MISSING, Canvas.ENTITY_UNKNOWN}) {
            var flagged = canvas(p(-3), p(3), Map.of(), Map.of(p(1), flag));
            flagged.put(p(0), STONE);
            reject(() -> task.expand(flagged, null), "present or unverified block entities");
            changes(flagged, Map.of(p(0), STONE));
        }

        var chest = Blocks.CHEST.defaultBlockState();
        var occupied = canvas(p(-3), p(3), Map.of(p(1), chest));
        occupied.put(p(0), STONE);
        reject(() -> task.expand(occupied, null), "block entities");
        changes(occupied, Map.of(p(0), STONE));

        var creation = line();
        creation.put(p(0), chest);
        reject(() -> task.expand(creation, null), "block entities");
        changes(creation, Map.of(p(0), chest));
    }

    private static void rejectsConflictsAndBudget() {
        var task = xTask();
        var conflict = line();
        conflict.put(p(-1), STONE);
        conflict.put(p(0), observer(Direction.NORTH));
        conflict.put(p(1), observer(Direction.SOUTH));
        reject(() -> task.expand(conflict, null), "conflict at 1, 64, 0");
        changes(conflict, Map.of(p(-1), STONE, p(0), observer(Direction.NORTH), p(1), observer(Direction.SOUTH)));

        var onPlane = new TaskSymmetry();
        onPlane.configure(config("""
                {mode:'set',area:{from:[-3,64,0],to:[3,64,0]},center:[0.5,64.5,0.5],axes:'x'}
                """));
        var fixed = line();
        fixed.put(p(0), observer(Direction.EAST));
        reject(() -> onPlane.expand(fixed, null), "conflict at");
        changes(fixed, Map.of(p(0), observer(Direction.EAST)));

        var limited = line();
        limited.put(p(0), STONE);
        limited.cost(CanvasPages.OPERATIONS - 3);
        reject(() -> task.expand(limited, null), "steps left");
        changes(limited, Map.of(p(0), STONE));
        limited.requireCost(2);
    }

    private static void checksDestinationMaterialBeforeAddingCopies() {
        var task = xTask();
        for (var ineligible : new BlockState[]{STONE, GOLD}) {
            var c = canvas(p(-3), p(3), Map.of(p(1), ineligible));
            c.put(p(-1), STONE);
            c.put(p(0), GOLD);
            reject(() -> task.expand(c, BlockState::isAir), "blocked by the destination filter at 1, 64, 0");
            changes(c, Map.of(p(-1), STONE, p(0), GOLD));
        }

        var allowed = canvas(p(-3), p(3), Map.of(p(1), Blocks.CAVE_AIR.defaultBlockState()));
        allowed.put(p(0), GOLD);
        task.expand(allowed, BlockState::isAir);
        changes(allowed, Map.of(p(0), GOLD, p(1), GOLD));
    }

    private static TaskSymmetry xTask() {
        var task = new TaskSymmetry();
        task.configure(config("""
                {mode:'set',area:{from:[-3,64,0],to:[3,64,0]},center:[1,64.5,0.5],axes:'x'}
                """));
        return task;
    }

    private static Canvas line() {
        return canvas(p(-3), p(3), Map.of());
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

    private static void require(boolean condition, String detail) {
        if (!condition) {
            throw new AssertionError(detail);
        }
    }
}
