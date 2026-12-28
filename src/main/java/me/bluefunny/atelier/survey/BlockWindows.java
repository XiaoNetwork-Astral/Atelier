package me.bluefunny.atelier.survey;

import java.util.Iterator;
import java.util.NoSuchElementException;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;

/** Split a scan at row and layer boundaries without changing its X, Z, Y order. */
public final class BlockWindows implements Iterator<BlockBox> {
    private final BlockBox area;
    private final int limit;
    private final boolean verticalRows;
    private int x;
    private int y;
    private int z;
    private boolean done;

    public BlockWindows(BlockBox area, int limit) {
        this(area, limit, false, 0);
    }

    BlockWindows(BlockBox area, int limit, boolean verticalRows, long offset) {
        if (limit <= 0) {
            throw new IllegalArgumentException("A scan window must contain at least one cell");
        }
        this.area = area;
        this.limit = limit;
        this.verticalRows = verticalRows;
        x = area.min().getX() + (int) (offset % area.sizeX());
        long row = offset / area.sizeX();
        y = area.min().getY() + (int) (verticalRows ? row % area.sizeY() : row / area.sizeZ());
        z = area.min().getZ() + (int) (verticalRows ? row / area.sizeY() : row % area.sizeZ());
    }

    private static int end(int first, int last, int cells, int chunks) {
        long boundary = ((long) (first >> 4) + chunks) * 16 - 1;
        return (int) Math.min(last, Math.min((long) first + cells - 1, boundary));
    }

    @Override
    public boolean hasNext() {
        return !done;
    }

    @Override
    public BlockBox next() {
        if (done) {
            throw new NoSuchElementException();
        }
        var start = new BlockPos(x, y, z);
        int right = end(x, area.max().getX(), limit, WorldSurvey.MAX_CHUNKS);
        int back = z;
        int high = y;
        if (x == area.min().getX() && right == area.max().getX()) {
            int rows = limit / (right - x + 1);
            int columns = (right >> 4) - (x >> 4) + 1;
            if (verticalRows) {
                high = (int) Math.min(area.max().getY(), (long) y + rows - 1);
                if (y == area.min().getY() && high == area.max().getY()) {
                    back = end(z, area.max().getZ(), rows / (high - y + 1), WorldSurvey.MAX_CHUNKS / columns);
                }
            } else {
                back = end(z, area.max().getZ(), rows, WorldSurvey.MAX_CHUNKS / columns);
                if (z == area.min().getZ() && back == area.max().getZ()) {
                    high = (int) Math.min(area.max().getY(), (long) y + rows / (back - z + 1) - 1);
                }
            }
        }

        if (right < area.max().getX()) {
            x = right + 1;
        } else if (verticalRows) {
            x = area.min().getX();
            if (high < area.max().getY()) {
                y = high + 1;
            } else {
                y = area.min().getY();
                if (back < area.max().getZ()) {
                    z = back + 1;
                } else {
                    done = true;
                }
            }
        } else {
            x = area.min().getX();
            if (back < area.max().getZ()) {
                z = back + 1;
            } else {
                z = area.min().getZ();
                if (high < area.max().getY()) {
                    y = high + 1;
                } else {
                    done = true;
                }
            }
        }
        return BlockBox.of(start, new BlockPos(right, high, back));
    }
}
