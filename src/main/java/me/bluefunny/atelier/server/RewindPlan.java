package me.bluefunny.atelier.server;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.block.Blocks;

import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;

import me.bluefunny.atelier.edit.BlockLinks;
import me.bluefunny.atelier.edit.EditPages;
import me.bluefunny.atelier.edit.NativeBatch.Change;
import me.bluefunny.atelier.edit.NativeBatch.Edit;
import me.bluefunny.atelier.edit.SectionCells;

/** Index immutable receipts, keeping linked receipt proof separate from the section-local fold. */
final class RewindPlan {
    private record Source(UUID cohort, List<Change> log, int offset) {
    }

    record Projection(List<Edit> edits, List<Edit> witnesses, int writes) {
        void closeWitnesses() {
            if (witnesses instanceof EditPages pages) {
                pages.close();
            }
        }
    }

    private final List<Source> sources = new ArrayList<>();
    private final Map<UUID, Map<BlockPos, Edit>> linked = new HashMap<>();
    private final Map<UUID, Predicate<Edit>> cohortChecks = new HashMap<>();
    private final Long2ObjectLinkedOpenHashMap<LongArrayList> sections = new Long2ObjectLinkedOpenHashMap<>();
    // Only a vanilla partner in a different section can be absent from the current fold.
    private final Long2LongOpenHashMap crossing = new Long2LongOpenHashMap();
    private final LongLinkedOpenHashSet beltSections = new LongLinkedOpenHashSet();
    private final SectionCells beltCells = new SectionCells();
    private final Map<BlockPos, Edit> beltNet = new HashMap<>();
    private final SectionCells dispatchBefore = new SectionCells();
    private final SectionCells dispatchAfter = new SectionCells();
    private Iterator<Edit> beltEdits;
    final SectionCells conflicts = new SectionCells();
    private long remaining;
    private int source;
    private int index;
    private int writes;

    void add(UUID cohort, List<Change> log, int start) {
        if (start < log.size()) {
            sources.add(new Source(cohort, log, start));
            remaining += log.size() - start;
        }
    }

    CompletableFuture<Projection> prepare(WorkSlices slices, BooleanSupplier cancelled) {
        if (remaining <= EditPages.THRESHOLD) {
            index(Integer.MAX_VALUE);
            while (prepareBelts()) {
                // The small projection fits in one planning step.
            }
            var edits = new ArrayList<Edit>();
            var witnesses = new ArrayList<Edit>();
            while (!sections.isEmpty()) {
                var page = fold(sections.removeFirst());
                edits.addAll(page.edits());
                witnesses.addAll(page.witnesses());
            }

            linked.clear();
            cohortChecks.clear();
            return CompletableFuture.completedFuture(new Projection(edits, witnesses, writes));
        }
        var writer = EditPages.Writer.forHistory();
        var witnessWriter = new EditPages.Writer[1];
        return slices.run(() -> {
            if (cancelled.getAsBoolean()) {
                throw new IllegalStateException("Rewind cancelled");
            }
            if (remaining > 0) {
                index(8192);
            } else if (!prepareBelts()) {
                var page = fold(sections.removeFirst());
                writer.append(page.edits());
                if (!page.witnesses().isEmpty()) {
                    if (witnessWriter[0] == null) {
                        witnessWriter[0] = EditPages.Writer.forHistory();
                    }
                    witnessWriter[0].append(page.witnesses());
                }
            }

            return CompletableFuture.completedFuture(!sections.isEmpty());
        }, () -> new Projection(writer.finish(), witnessWriter[0] == null ? List.of() : witnessWriter[0].finish(),
                writes))
                .whenComplete((result, failure) -> {
                    linked.clear();
                    cohortChecks.clear();
                    writer.close();
                    if (witnessWriter[0] != null) {
                        witnessWriter[0].close();
                    }
                });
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
                trackLinked(part.cohort(), id, change);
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

    private void trackLinked(UUID cohort, long section, Change change) {
        var pos = change.pos();
        var before = change.before().image();
        var after = change.after().image();
        if (BlockLinks.isBelt(before.state()) || BlockLinks.isBelt(after.state())) {
            beltSections.add(section);
            beltCells.add(pos);
        } else if (before.biome() == after.biome() && !BlockLinks.linked(before.state())
                && !BlockLinks.linked(after.state())) {
            return;
        }
        var group = linked.computeIfAbsent(cohort, id -> new HashMap<>());
        group.put(pos, new Edit(pos, change.after(), before));
        if (change.companion() != null) {
            var other = change.companionPos();
            group.putIfAbsent(other, new Edit(other, change.companion(), change.companion().image()));
        }
    }

    private boolean prepareBelts() {
        if (!beltSections.isEmpty()) {
            var refs = sections.get(beltSections.removeFirstLong());
            for (int i = 0; i < refs.size(); i++) {
                var change = change(refs.getLong(i));
                var pos = change.pos();
                if (beltCells.contains(pos)) {
                    var earlier = beltNet.get(pos);
                    var first = earlier == null ? change.before().image() : earlier.target();
                    beltNet.put(pos, new Edit(pos, change.after(), first));
                }
            }
            return true;
        }
        if (beltNet.isEmpty()) {
            return false;
        }
        if (beltEdits == null) {
            beltCells.clear();
            beltEdits = beltNet.values().iterator();
        }
        for (int i = 0; i < 256 && beltEdits.hasNext(); i++) {
            var edit = beltEdits.next();
            if (!edit.before().image().sameBlock(edit.target())) {
                keepBelt(edit, true, dispatchBefore);
                keepBelt(edit, false, dispatchAfter);
            }
        }
        if (beltEdits.hasNext()) {
            return true;
        }

        beltNet.clear();
        beltEdits = null;
        return false;
    }

    private void keepBelt(Edit edit, boolean original, SectionCells dispatch) {
        var state = original ? edit.before().image().state() : edit.target().state();
        if (!BlockLinks.isBelt(state) || dispatch.contains(edit.pos())) {
            return;
        }
        // A missing receipt is not an unloaded chunk and must not become an implicit guard from the live world.
        var chain = BlockLinks.beltChain(edit.pos(), state, pos -> {
            var member = beltNet.get(pos);
            if (member == null || member.onlyBiome()) {
                return Blocks.AIR.defaultBlockState();
            }
            return original ? member.before().image().state() : member.target().state();
        });
        if (chain.status() != BlockLinks.BeltStatus.COMPLETE) {
            throw new IllegalStateException("Rewind history lacks a complete belt at " + chain.at().toShortString());
        }
        dispatch.addAll(chain.positions());
    }

    private Projection fold(LongArrayList refs) {
        var edits = new LinkedHashMap<BlockPos, Edit>();
        for (int i = 0; i < refs.size(); i++) {
            long ref = refs.getLong(i);
            var change = change(ref);
            var pos = change.pos();
            if (ref >= 0) {
                var cohort = sources.get((int) (ref >>> 32)).cohort();
                var group = linked.get(cohort);
                var edit = group == null ? null : group.get(pos);
                if (edit != null && !cohortChecks.computeIfAbsent(cohort, id -> BlockLinks.completeness(group))
                        .test(edit)) {
                    throw new IllegalStateException("Rewind history is incomplete");
                }
            }
            var earlier = edits.get(pos);
            if (earlier != null && !earlier.before().equals(change.before())) {
                conflicts.add(pos);
            }

            edits.put(pos, new Edit(pos, change.after(), earlier == null ? change.before().image() : earlier.target()));
        }
        var targets = new ArrayList<Edit>();
        var witnesses = new ArrayList<Edit>();
        int count = 0;
        for (var edit : edits.values()) {
            var partner = BlockLinks.partner(edit.pos(), edit.target().state());
            var other = partner == null ? null : edits.get(partner);
            boolean requiredPartner = partner != null && (other == null
                    ? crossing.containsKey(partner.asLong())
                    : !other.before().image().sameBlock(other.target()));
            boolean changed = !edit.before().image().equals(edit.target());
            if (changed || requiredPartner || dispatchBefore.contains(edit.pos())
                    || dispatchAfter.contains(edit.pos())) {
                targets.add(edit);
                if (changed) {
                    count++;
                }
            } else {
                // A net-zero history still has a latest revision. Check it without dispatching a write.
                witnesses.add(edit);
            }
        }
        writes += count;
        return new Projection(targets, witnesses, count);
    }
}
