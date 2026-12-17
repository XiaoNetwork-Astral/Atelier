package dev.axiomatelier.client.preview;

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
        followsReverseTurn();
        animatesDefaultBatch();
        distinguishesSeparatedParts();
    }

    private static void followsReverseTurn() {
        Preview preview = new Preview();
        List<BlockPos> cells = List.of(new BlockPos(4, 150, 1), new BlockPos(3, 150, 1), new BlockPos(2, 150, 1),
                new BlockPos(2, 150, 0));
        preview.apply(window(cells, true), START);
        Vec3 first = preview.pointer(preview.reveal(START), START);
        Vec3 middle = preview.pointer(preview.reveal(START + 100_000_000L), START + 100_000_000L);
        Vec3 turn = preview.pointer(preview.reveal(START + 204_000_000L), START + 204_000_000L);
        require(first.x == 5 && first.z == 1.5, "Removal sweep did not start at the first cell's westbound entry");
        require(middle.x < first.x && middle.z == first.z, "Reverse sweep expanded in the wrong direction");
        require(turn.x == 2.5 && turn.z < first.z, "Pointer cut across the turn");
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
        int previous = 0;
        List<Integer> bands = new ArrayList<>();
        for (int frame = 1; frame <= 17; frame++) {
            preview.advanceTrail(confirmation + frame * 20_000_000L);
            bands.clear();
            preview.visitBand((cell, front) -> bands.add(cell.index));
            require(!bands.isEmpty() && bands.size() <= 2, "A batch displayed more than one narrow moving band");
            int current = bands.getFirst();
            require(current >= previous && current <= previous + 1, "Band skipped or reversed on a default batch");
            previous = current;
        }
        require(previous == column.size() - 1, "Band did not reach the last placed block");
        preview.advanceTrail(confirmation + 380_000_000L);
        bands.clear();
        preview.visitBand((cell, front) -> bands.add(cell.index));
        require(bands.isEmpty(), "Completed cell retained the milk overlay");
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
