package me.bluefunny.atelier.server;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.NoSuchElementException;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;

import me.bluefunny.atelier.geometry.Shapes;
import me.bluefunny.atelier.survey.WorldSurvey;

/** Read a bounded group of columns at a time, while their source chunks still have tickets. */
final class ScratchImport implements Iterator<BlockBox> {
    private final BlockPos end;
    private final BlockPos start;
    private final int width;
    private final int depth;
    private final int height;
    private BlockPos cursor;

    ScratchImport(BlockBox area) {
        start = area.min();
        end = area.max();
        cursor = start;
        width = Math.min(64, area.sizeX());
        depth = Math.min(64, area.sizeZ());
        height = Math.min(4096 / (width * depth), area.sizeY());
    }

    @Override
    public boolean hasNext() {
        return cursor != null;
    }

    @Override
    public BlockBox next() {
        if (cursor == null) {
            throw new NoSuchElementException();
        }

        var low = cursor;
        var high = new BlockPos(Math.min(end.getX(), low.getX() + width - 1),
                Math.min(end.getY(), low.getY() + height - 1), Math.min(end.getZ(), low.getZ() + depth - 1));
        if (high.getY() < end.getY()) {
            cursor = new BlockPos(low.getX(), high.getY() + 1, low.getZ());
        } else if (high.getX() < end.getX()) {
            cursor = new BlockPos(high.getX() + 1, start.getY(), low.getZ());
        } else if (high.getZ() < end.getZ()) {
            cursor = new BlockPos(start.getX(), start.getY(), high.getZ() + 1);
        } else {
            cursor = null;
        }

        return BlockBox.of(low, high);
    }

    CompletableFuture<Boolean> readNext(ServerPlayer player, BooleanSupplier cancelled, Runnable check,
            DraftProjection projection, BiConsumer<WorldSurvey, BlockPos> copy) {
        check.run();
        var origin = WorkOrigin.level(player);
        var area = next();
        var columns = new ArrayList<BlockPos>();
        for (int x = area.min().getX() >> 4; x <= area.max().getX() >> 4; x++) {
            for (int z = area.min().getZ() >> 4; z <= area.max().getZ() >> 4; z++) {
                columns.add(new BlockPos(Math.max(x << 4, area.min().getX()), area.min().getY(),
                        Math.max(z << 4, area.min().getZ())));
            }
        }

        return WorldSurvey.readForBuild(player, area, cancelled, columns).thenApply(view -> {
            check.run();
            for (var pos : columns) {
                var chunk = view.chunk(pos);
                if (chunk == null || origin.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4) != chunk) {
                    throw new IllegalStateException("Source chunk changed near " + pos.toShortString());
                }
            }
            view.withProjection(projection);
            Shapes.positions(area).forEachRemaining(pos -> copy.accept(view, pos));
            return hasNext();
        });
    }
}
