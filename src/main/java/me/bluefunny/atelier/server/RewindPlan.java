package me.bluefunny.atelier.server;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;

import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;

import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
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
    // Only a partner in a different section can be absent from the current fold.
    private final Long2LongOpenHashMap crossing = new Long2LongOpenHashMap();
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
                long ref = ((long) source << 32) | index;
                sections.computeIfAbsent(id, k -> new LongArrayList()).add(ref);
                trackPartner(change, id, ref);
                if (change.companion() != null) {
                    // A complemented index refers to the unchanged half of this receipt. Fold
                    // it at the same point in time as any earlier or later writes to that half.
                    long other = SectionPos.asLong(change.companionPos());
                    sections.computeIfAbsent(other, k -> new LongArrayList()).add(~ref);
                }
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

    private Change change(long ref) {
        if (ref < 0) {
            var owner = change(~ref);
            return new Change(owner.companionPos(), owner.companion(), owner.companion(), null);
        }
        return sources.get((int) (ref >>> 32)).log.get((int) ref);
    }

    private void trackPartner(Change change, long section, long ref) {
        var before = change.before().image();
        var after = change.after().image();
        if (before.sameBlock(after)) {
            return;
        }
        var pos = change.pos();
        long key = pos.asLong();
        long first = crossing.getOrDefault(key, -1L);
        if (first >= 0) {
            if (change(first).before().image().sameBlock(after)) {
                crossing.remove(key);
            }
        } else {
            var partner = BlockLinks.partner(pos, before.state());
            if (partner != null && SectionPos.asLong(partner) != section) {
                crossing.put(key, ref);
            }
        }
    }

    private List<Edit> fold(LongArrayList refs) {
        var edits = new LinkedHashMap<BlockPos, Edit>();
        for (int i = 0; i < refs.size(); i++) {
            var change = change(refs.getLong(i));
            var pos = change.pos();
            var earlier = edits.get(pos);
            if (earlier != null && !earlier.before().equals(change.before())) {
                conflicts.add(pos);
            }

            edits.put(pos, new Edit(pos, change.after(), earlier == null ? change.before().image() : earlier.target()));
        }
        // A net-zero half is needed only when its partner still has a real block or NBT change.
        edits.values().removeIf(edit -> {
            if (!edit.before().image().equals(edit.target())) {
                return false;
            }
            var partner = BlockLinks.partner(edit.pos(), edit.target().state());
            if (partner == null) {
                return true;
            }
            var other = edits.get(partner);
            return other == null
                    ? !crossing.containsKey(partner.asLong())
                    : other.before().image().sameBlock(other.target());
        });
        return new ArrayList<>(edits.values());
    }
}
