package me.bluefunny.atelier.client.preview;

import java.util.ArrayList;
import java.util.List;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/** Checks render geometry with explicit times so the assertions are independent of frame rate. */
public final class PreviewMotionChecks {
    private static final long START = 1_000_000_000L;

    private PreviewMotionChecks() {
    }

    public static void run() {
        stableCallouts();
        followsReverseTurn();
        animatesDefaultBatch();
        animatesConfirmedEdits();
        distinguishesSeparatedParts();
    }

    private static void stableCallouts() {
        var first = new RegionCallout();
        var second = new RegionCallout();
        var crosshair = new RegionCallout.Rect(380, 207, 40, 36);
        var left = new RegionCallout.Rect(0, 0, 370, 450);
        var right = new RegionCallout.Rect(430, 0, 370, 450);
        float[] bounds = {.4f, .6f, .2f, .8f};
        for (int i = 0; i < 45; i++) {
            // Alternating obstacles should not flip the cards. A sustained change should.
            long now = START + i * 16_000_000L;
            var panel = i >= 18 || i % 2 == 1 ? right : left;
            var a = first.place(800, 450, 120, 63, crosshair, List.of(), panel, bounds, now);
            var b = second.place(800, 450, 120, 63, crosshair, List.of(a), panel, bounds, now);
            require(!a.overlaps(b), "Callouts competed for the same slot");
            if (i < 18)
                require(a.x() >= 400 && b.x() >= 400, "Transient obstruction flipped callouts");
            if (i == 44)
                require(a.x() < 400 && b.x() < 400, "Callouts did not move after a sustained change");
        }
    }
    private static void followsReverseTurn() {
        Preview preview = new Preview();
        List<BlockPos> cells = List.of(new BlockPos(4, 150, 1), new BlockPos(3, 150, 1), new BlockPos(2, 150, 1),
                new BlockPos(2, 150, 0));
        preview.apply(window(cells, true), START);
        preview.collectNearby(new Vec3(3, 150, 1), 128 * 128);
        var visible = preview.nearby.getFirst().cells;
        require(preview.reveal(START) == 0 && preview.reveal(START + 100_000_000L) < visible.get(2).distance
                && preview.reveal(START + 204_000_000L) > visible.getLast().distance, "Wrong sweep timing");
        require(visible.getFirst().enter == Direction.WEST && visible.get(2).exit == Direction.NORTH,
                "Reverse sweep cut across a turn");
        AABB part = PreviewGeometry.slice(new AABB(cells.getFirst()), Direction.WEST, 0, 0.25);
        require(part.minX == 4.75 && part.maxX == 5 && part.getXsize() == 0.25,
                "Partial selection did not grow inward from the entry face");
    }

    private static void animatesDefaultBatch() {
        Preview preview = new Preview();
        List<BlockPos> column = new ArrayList<>();
        for (int y = 153; y <= 166; y++) {
            column.add(new BlockPos(0, y, 4));
        }
        preview.apply(window(column, false), START);
        long confirmation = START + 300_000_000L;
        JsonObject progress = new JsonObject();
        progress.addProperty("phase", "complete");
        progress.addProperty("processed", column.size());
        progress.addProperty("changed", column.size());
        preview.apply(progress, confirmation);
        var cells = new java.util.LinkedHashSet<Integer>();
        for (int ms = 20; ms <= 1800; ms += 20) {
            preview.advanceTrail(confirmation + ms * 1_000_000L);
            preview.visitPlacements((cell, time) -> {
                require(time >= 0 && time < 1 && !cell.removal() && !cell.adjustment(),
                        "Unexpected placement animation");
                cells.add(cell.index);
            });
            if (ms == 120)
                require(cells.contains(0) && !cells.contains(13), "Column did not sweep in order");
        }
        require(new ArrayList<>(cells).equals(java.util.stream.IntStream.range(0, 14).boxed().toList()),
                "Lost placement or wrong sweep direction");
        require(!preview.animating(), "Material overlay outlived confirmed placements");
    }

    private static void animatesConfirmedEdits() {
        var preview = new Preview();
        var event = window(List.of(BlockPos.ZERO, BlockPos.ZERO.above(), BlockPos.ZERO.below()), false);
        var adjusted = new JsonArray();
        adjusted.add(1);
        event.add("adjusted", adjusted);
        event.getAsJsonArray("cells").get(0).getAsJsonArray().set(3,
                new com.google.gson.JsonPrimitive(Block.getId(Blocks.AIR.defaultBlockState())));
        preview.apply(event, START);
        require(!preview.animating(), "Preview alone animated changes");
        var done = new JsonObject();
        done.addProperty("phase", "complete");
        done.addProperty("processed", 3);
        done.addProperty("changed", 2);
        var missed = new JsonArray();
        missed.add(2);
        done.add("missed", missed);
        preview.apply(done, START + 10_000_000L);
        preview.advanceTrail(START + 120_000_000L);
        var cells = new ArrayList<Preview.Cell>();
        preview.visitPlacements((cell, time) -> cells.add(cell));
        require(cells.size() == 2 && cells.getFirst().removal() && cells.getLast().adjustment(),
                "Mixed batch lost an effect or animated a skipped edit");
        preview.advanceTrail(START + 1_900_000_000L);
        require(!preview.animating(), "Effects did not expire");
    }

    private static void distinguishesSeparatedParts() {
        Preview preview = new Preview();
        List<BlockPos> lamps = List.of(new BlockPos(0, 150, 0), new BlockPos(0, 151, 0),
                new BlockPos(4, 150, 0), new BlockPos(4, 151, 0));
        JsonObject event = window(lamps, false);
        preview.apply(event, START);
        preview.collectNearby(new Vec3(0, 150, 0), 128 * 128);
        var section = preview.nearby.getFirst();
        require(!preview.approximate() && preview.parts == 2 && section.cells.get(0).part == 1
                && section.cells.get(2).part == 2,
                "Separate lamp fixtures shared an identity");

        event.addProperty("planned", 3_000);
        event.addProperty("offset", 1024);
        preview.apply(event, START + 200_000_000L);
        preview.collectNearby(new Vec3(0, 150, 0), 128 * 128);
        require(preview.approximate() && preview.parts == 0
                && preview.nearby.getFirst().cells.stream().noneMatch(cell -> cell.part != 0),
                "Bounded detail window reported complete part numbers after replacing the window");
    }

    private static JsonObject window(List<BlockPos> positions, boolean removal) {
        JsonObject event = new JsonObject();
        event.addProperty("phase", "preview");
        event.addProperty("planned", positions.size());
        JsonArray cells = new JsonArray();
        int state = Block.getId((removal ? Blocks.AIR : Blocks.QUARTZ_BLOCK).defaultBlockState());
        for (BlockPos pos : positions) {
            JsonArray cell = new JsonArray();
            cell.add(pos.getX());
            cell.add(pos.getY());
            cell.add(pos.getZ());
            cell.add(state);
            cells.add(cell);
        }
        event.add("cells", cells);
        return event;
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
