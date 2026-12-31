package me.bluefunny.atelier.server;

import java.util.List;
import java.util.UUID;
import java.util.stream.LongStream;

import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;

import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.core.UUIDUtil;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.shorts.Short2LongOpenHashMap;

import me.bluefunny.atelier.edit.BlockRevisions;

/** Keeps current undo evidence across a restart, without retaining any block contents. */
final class UndoRevisions {
    private static final Codec<long[]> SECTION = Codec.LONG_STREAM.xmap(LongStream::toArray, LongStream::of);
    static final Codec<UndoRevisions> CODEC = RecordCodecBuilder.create(instance -> instance.group(
            UUIDUtil.CODEC.fieldOf("world").forGetter(UndoRevisions::world),
            Codec.LONG.fieldOf("through").forGetter(index -> index.through),
            SECTION.listOf().fieldOf("sections").forGetter(UndoRevisions::snapshot))
            .apply(instance, UndoRevisions::new));

    private final UUID world;
    private final Long2ObjectOpenHashMap<Short2LongOpenHashMap> sections = new Long2ObjectOpenHashMap<>();
    private long through;

    UndoRevisions() {
        this(UUID.randomUUID(), 0, List.of());
    }

    private UndoRevisions(UUID world, long through, List<long[]> saved) {
        this.world = world;
        this.through = through;
        if (through < 0 || through == Long.MAX_VALUE) {
            throw new IllegalArgumentException("Invalid undo revision clock");
        }

        BlockRevisions.Clock.reserve(through);
        for (var row : saved) {
            if (row.length < 3 || row.length > 8193 || row.length % 2 == 0 || sections.containsKey(row[0])) {
                throw new IllegalArgumentException("Invalid undo revision section");
            }
            var cells = new Short2LongOpenHashMap(row.length / 2);
            for (int i = 1; i < row.length; i += 2) {
                if (row[i] < 0 || row[i] >= 4096 || row[i + 1] <= 0 || row[i + 1] > through
                        || cells.put((short) row[i], row[i + 1]) != 0) {
                    throw new IllegalArgumentException("Invalid undo revision");
                }
            }
            sections.put(row[0], cells);
        }
    }

    UUID world() {
        return world;
    }

    long through() {
        return through;
    }

    private List<long[]> snapshot() {
        return sections.long2ObjectEntrySet().stream().map(entry -> {
            var row = new long[1 + entry.getValue().size() * 2];
            row[0] = entry.getLongKey();
            int i = 1;
            for (var cell : entry.getValue().short2LongEntrySet()) {
                row[i++] = cell.getShortKey();
                row[i++] = cell.getLongValue();
            }
            return row;
        }).toList();
    }

    boolean remember(BlockPos pos, long revision, boolean current) {
        through = Math.max(through, revision);
        if (!current) {
            return false;
        }

        long section = SectionPos.asLong(pos);
        var cells = sections.get(section);
        boolean first = cells == null;
        if (first) {
            cells = new Short2LongOpenHashMap();
            sections.put(section, cells);
        }
        cells.put(SectionPos.sectionRelativePos(pos), revision);
        return first;
    }

    boolean hasSection(long section) {
        return sections.containsKey(section);
    }

    boolean restore(long section, BlockRevisions live) {
        var cells = sections.get(section);
        if (cells == null) {
            return false;
        }
        live.atelier$restoreRevisions(cells.clone());
        return true;
    }

    boolean invalidate(long section, int cell) {
        var cells = sections.get(section);
        if (cells == null || cells.remove((short) cell) == 0) {
            return false;
        }
        if (cells.isEmpty()) {
            sections.remove(section);
        }
        return true;
    }
}
