package me.bluefunny.atelier.axiom;

import java.util.ArrayList;
import java.util.List;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;

import me.bluefunny.atelier.survey.WorldSurvey;

/** Transport boundaries are invisible to tools. Keep each complete biome cell on a single page. */
public final class CanvasPages {
    public static final int OPERATIONS = 3_000_000;
    private static final int WORKSPACE_CELLS = 3_000_000;
    // At most 8 bytes per input run or 6 bytes per output position before deflate and Base64.
    static final int CELLS = 8192;

    private CanvasPages() {
    }

    public static int workspaceCells(BlockBox area) {
        long width = (long) area.max().getX() - area.min().getX() + 1;
        long height = (long) area.max().getY() - area.min().getY() + 1;
        long depth = (long) area.max().getZ() - area.min().getZ() + 1;
        if (width > WORKSPACE_CELLS / height / depth) {
            throw new IllegalArgumentException("The complete Axiom input (" + width + " x " + height + " x " + depth
                    + " cells) exceeds the " + WORKSPACE_CELLS + "-cell snapshot budget. Transfer pages do not "
                    + "reduce this size. Separate requests can change boundary, selector or stroke behavior.");
        }
        return (int) (width * height * depth);
    }

    public static List<BlockBox> split(BlockBox area) {
        workspaceCells(area);
        var pages = new ArrayList<BlockBox>();
        divide(area, pages);
        return List.copyOf(pages);
    }

    private static void divide(BlockBox area, List<BlockBox> pages) {
        if (WorldSurvey.fitsWindow(area, CELLS)) {
            pages.add(area);
            return;
        }

        var min = area.min();
        var max = area.max();
        int width = max.getX() - min.getX();
        int height = max.getY() - min.getY();
        int depth = max.getZ() - min.getZ();
        // Splitting vertically cannot reduce the number of chunks to load.
        boolean vertical = height > Math.max(width, depth) && WorldSurvey.fitsWindow(area, WORKSPACE_CELLS);
        BlockPos end;
        BlockPos start;
        if (vertical) {
            int y = boundary(min.getY(), height);
            end = new BlockPos(max.getX(), y - 1, max.getZ());
            start = new BlockPos(min.getX(), y, min.getZ());
        } else if (width >= depth) {
            int x = boundary(min.getX(), width);
            end = new BlockPos(x - 1, max.getY(), max.getZ());
            start = new BlockPos(x, min.getY(), min.getZ());
        } else {
            int z = boundary(min.getZ(), depth);
            end = new BlockPos(max.getX(), max.getY(), z - 1);
            start = new BlockPos(min.getX(), min.getY(), z);
        }
        divide(BlockBox.of(min, end), pages);
        divide(BlockBox.of(start, max), pages);
    }

    private static int boundary(int low, int span) {
        return (low + span / 2 + 2) & ~3;
    }
}
