package me.bluefunny.atelier.server;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;

import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;

import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;

import me.bluefunny.atelier.edit.BlockLinks;
import me.bluefunny.atelier.edit.EditPages;
import me.bluefunny.atelier.edit.NativeBatch.Change;
import me.bluefunny.atelier.edit.NativeBatch.Edit;
import me.bluefunny.atelier.edit.SectionCells;

/** Index immutable receipts in chronological order. Only the current section needs per-cell objects. */
final class RewindPlan {
    private record Source(List<Change> log, int offset) {
    }

    private final List<Source> sources = new ArrayList<>();
    private final Long2ObjectLinkedOpenHashMap<LongArrayList> sections = new Long2ObjectLinkedOpenHashMap<>();
    final SectionCells conflicts = new SectionCells();
    private long remaining;
    private int source;
    private int index;

    void add(List<Change> log, int start) {
        if (start < log.size()) {
            sources.add(new Source(log, start));
            remaining += log.size() - start;
        }
    }

    CompletableFuture<List<Edit>> prepare(WorkSlices slices, BooleanSupplier cancelled) {
        if (remaining <= EditPages.THRESHOLD) {
            index(Integer.MAX_VALUE);
            var all = new ArrayList<Edit>();
            while (!sections.isEmpty()) {
                all.addAll(fold(sections.removeFirst()));
            }

            return CompletableFuture.completedFuture(all);
        }
        var writer = EditPages.Writer.forHistory();
        return slices.<List<Edit>>run(() -> {
            if (cancelled.getAsBoolean()) {
                throw new IllegalStateException("Rewind cancelled");
            }
            if (remaining > 0) {
                index(8192);
            } else {
                writer.append(fold(sections.removeFirst()));
            }

            return CompletableFuture.completedFuture(!sections.isEmpty());
        }, writer::finish).whenComplete((result, failure) -> writer.close());
    }

    private void index(int budget) {
        while (source < sources.size() && budget > 0) {
            var part = sources.get(source);
            index = Math.max(index, part.offset);
            while (index < part.log.size() && budget > 0) {
                var change = part.log.get(index);
                var id = SectionPos.asLong(change.pos());
                sections.computeIfAbsent(id, k -> new LongArrayList()).add(((long) source << 32) | index);
                index++;
                remaining--;
                budget--;
            }

            if (index == part.log.size()) {
                source++;
                index = 0;
            }
        }
    }

    private List<Edit> fold(LongArrayList refs) {
        var edits = new LinkedHashMap<BlockPos, Edit>();
        for (int i = 0; i < refs.size(); i++) {
            long ref = refs.getLong(i);
            var change = sources.get((int) (ref >>> 32)).log.get((int) ref);
            var pos = change.pos();
            var earlier = edits.get(pos);
            if (earlier != null && !earlier.before().equals(change.before())) {
                conflicts.add(pos);
            }

            edits.put(pos, new Edit(pos, change.after(), earlier == null ? change.before().image() : earlier.target()));
        }
        edits.values().removeIf(e -> e.before().image().equals(e.target())
                && BlockLinks.partner(e.pos(), e.target().state()) == null);
        return new ArrayList<>(edits.values());
    }
}
