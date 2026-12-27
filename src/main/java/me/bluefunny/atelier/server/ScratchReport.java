package me.bluefunny.atelier.server;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BiFunction;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.level.block.state.BlockState;

import me.bluefunny.atelier.protocol.Values;

/** Page by the number of matching entries, so a caller can also narrow a read to a sub-box. */
final class ScratchReport {
    private record Change(int tick, BlockState state) {
    }

    private record Entry<T>(BlockPos pos, T value) {
    }

    private final List<Entry<Change>> trace = new ArrayList<>();
    private final ScratchCells<Change> changes;

    ScratchReport(BlockBox bounds) {
        changes = new ScratchCells<>(bounds);
    }

    void clear() {
        trace.clear();
        changes.clear();
    }

    void changed(BlockPos pos, int tick, BlockState state) {
        // Preserve short pulses in the original 64-event trace. Beyond it a clock can run indefinitely,
        // so keep only the most recent change per cell for the rest of this run.
        var change = new Change(tick, state);
        if (trace.size() < 64) {
            trace.add(new Entry<>(pos.immutable(), change));
        } else {
            changes.put(pos, change);
        }
    }

    static long offset(JsonObject args, String key) {
        return Values.whole(args, key, 0);
    }

    void updates(JsonObject result, BlockBox area, long offset) {
        page(result, "updates", "nextUpdateOffset", trace, changes, area, offset,
                (pos, change) -> change.tick + " " + line(pos, change.state));
    }

    static void blocks(JsonObject result, ScratchCells<BlockState> states, BlockBox area, long offset) {
        page(result, "blocks", "nextOffset", List.of(), states, area, offset, ScratchReport::line);
    }

    private static String line(BlockPos pos, BlockState state) {
        return pos.toShortString() + " " + BlockStateParser.serialize(state);
    }

    private static <T> void page(JsonObject result, String field, String next, List<Entry<T>> trace,
            ScratchCells<T> cells, BlockBox area,
            long offset, BiFunction<BlockPos, T, String> format) {
        var page = new JsonArray();
        int length = 0;

        long skip = offset;
        for (var entry : trace) {
            if (!area.contains(entry.pos())) {
                continue;
            }
            if (skip > 0) {
                skip--;
                continue;
            }

            var line = format.apply(entry.pos(), entry.value());
            if (!page.isEmpty() && length + line.length() > 16_000) {
                result.addProperty(next, offset + page.size());
                result.add(field, page);
                return;
            }
            length += line.length();
            page.add(line);
        }

        for (var pos : cells.matching(area, skip)) {
            var line = format.apply(pos, cells.get(pos));
            if (!page.isEmpty() && (length + line.length() > 16_000 || page.size() >= 256)) {
                result.addProperty(next, offset + page.size());
                break;
            }

            length += line.length();
            page.add(line);
        }

        result.add(field, page);
    }

    static void actors(JsonObject result, List<Entity> actors, BlockPos base, BlockBox area, long offset) {
        var entities = new JsonArray();

        long skipped = 0;
        for (var actor : actors) {
            var pos = actor.blockPosition().subtract(base);
            if (actor.isRemoved() || !area.contains(pos) || skipped++ < offset) {
                continue;
            }
            if (entities.size() >= 128) {
                result.addProperty("nextEntityOffset", offset + entities.size());
                break;
            }

            var row = new JsonObject();

            row.add("at", Values.point(pos));
            row.addProperty("type", BuiltInRegistries.ENTITY_TYPE.getKey(actor.getType()).toString());

            if (actor instanceof ItemEntity item) {
                var stack = item.getItem();
                row.addProperty("item", BuiltInRegistries.ITEM.getKey(stack.getItem()).toString());
                row.addProperty("count", stack.getCount());
            }

            entities.add(row);
        }

        result.add("entities", entities);
    }
}
