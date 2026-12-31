package me.bluefunny.atelier.server;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiPredicate;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerPlayer;

import me.bluefunny.atelier.edit.BlockImage;
import me.bluefunny.atelier.edit.BuildAction;
import me.bluefunny.atelier.edit.BuildHistory;
import me.bluefunny.atelier.edit.BuildPlan;
import me.bluefunny.atelier.edit.Connections;
import me.bluefunny.atelier.edit.EditPages;
import me.bluefunny.atelier.edit.HistoryExceptions;
import me.bluefunny.atelier.edit.NativeBatch.Edit;
import me.bluefunny.atelier.edit.ObservedBlock;
import me.bluefunny.atelier.edit.SectionCells;
import me.bluefunny.atelier.survey.WorldSurvey;

/** A proposal has exactly one receipt. No page becomes visible until all of them have passed validation. */
final class DraftAssembly implements AutoCloseable {
    private record Guard(Edit edit, boolean projected) {
    }

    private final EditPages.Writer writer;
    private final ArrayList<Edit> small = new ArrayList<>();
    private final Map<BlockPos, ObservedBlock> dependencies = new HashMap<>();
    private Map<BlockPos, Guard> companions;
    private Iterator<Map.Entry<Long, Map<BlockPos, Edit>>> companionSections;
    private Map<BlockPos, String> excluded = new LinkedHashMap<>();
    private final HistoryExceptions.Builder packed = new HistoryExceptions.Builder();
    private final Connections.Plan connections;
    private BiPredicate<BlockPos, BlockImage> guard = (pos, image) -> false;
    private Predicate<BlockPos> protectedSpace = pos -> false;
    final SectionCells replaced = new SectionCells();
    final SectionCells indirect = new SectionCells();
    final List<BlockBox> regions;
    final SiteMarks.Proposal proposal;
    final SectionCells observed;
    private EditPages pages;
    private EditPages.Revision revision;
    private Map<BlockPos, Edit> byPos;
    private final List<BuildAction.Revision> previous = new ArrayList<>();
    private int nextAction;
    private long retained;
    private boolean stream;
    private int nextFile;

    DraftAssembly(boolean paged, Connections.Plan connections, SiteMarks.Proposal proposal, List<BlockBox> regions) {
        this.proposal = proposal;
        this.regions = regions;
        observed = proposal.observed;
        try {
            this.writer = paged ? new EditPages.Writer() : null;
        } catch (RuntimeException ex) {
            proposal.close();
            throw ex;
        }
        this.connections = connections;
    }

    void append(BuildPlan plan, BuildPlan.Draft part, Predicate<BlockPos> mayReplace) {
        part.dependencies().forEach(this::dependOn);
        for (var companion : plan.companions()) {
            var edit = companion.guard();
            var pos = edit.pos();
            proposal.watchCompanion(companion.chunk(), pos);
            indirect.add(pos);
            if (companions == null) {
                companions = new HashMap<>();
            }
            var prior = companions.putIfAbsent(pos, new Guard(edit, companion.projected()));
            if (prior != null && !prior.edit().before().equals(edit.before())) {
                throw new IllegalStateException("A linked observation changed during preparation. Read it again.");
            }
        }
        guard = part.protectedTarget();
        protectedSpace = part.protectedSpace();
        if (writer == null) {
            excluded.putAll(part.excluded());
        } else {
            packed.append(part.excluded());
        }
        var positions = plan.proposedPositions(part);
        // Matching the world can still withdraw an earlier preview. Filter each page while
        // preparing it, before the connection pass uses it as a replacement.
        if (mayReplace != null) {
            positions.removeIf(mayReplace.negate());
        }
        if (connections != null) {
            connections.collect(part.edits(), positions, replaced);
        }

        replaced.addAll(positions);
        if (writer == null) {
            small.addAll(part.edits());
        } else {
            writer.append(part.edits());
        }
    }

    private void dependOn(BlockPos pos, ObservedBlock observation) {
        var old = dependencies.putIfAbsent(pos, observation);
        if (old != null && !old.equals(observation)) {
            throw new IllegalStateException("A reference block changed during preparation. Read it again.");
        }
    }

    SectionCells logicalReplacements() {
        SectionCells writes = null;
        Iterable<Edit> edits = pages == null ? small : pages.guards();
        for (var edit : edits) {
            if (edit.guard() && replaced.contains(edit.pos())) {
                if (writes == null) {
                    writes = new SectionCells();
                    replaced.sections(writes::add);
                }
                writes.remove(edit.pos());
            }
        }
        return writes == null ? replaced : writes;
    }

    void revise(BuildAction action) {
        previous.add(action.new Revision(replaced, connections == null ? null : connections.updates()));
    }

    boolean preparing() {
        return nextAction < previous.size() || stream && nextFile < previous.size();
    }

    boolean advance(List<Edit> addition) {
        if (nextAction < previous.size()) {
            var current = previous.get(nextAction);
            if (current.advance()) {
                return true;
            }
            retained += current.size();
            stream |= current.streamsReplacement();
            if (++nextAction < previous.size()) {
                return true;
            }
            stream |= retained + addition.size() > EditPages.THRESHOLD
                    || addition instanceof EditPages && !addition.isEmpty();
        }
        // Convert at most one old action per slice, including unchanged small actions.
        if (stream) {
            previous.get(nextFile++).preparePages();
        }
        return preparing();
    }

    void inherit(BuildAction addition, SectionCells inherited, SectionCells inheritedData) {
        if (!inherited.isEmpty()) {
            previous.forEach(revision -> revision.carryTo(addition, inherited, inheritedData));
        }
    }

    List<BuildAction> install(BuildHistory history, BuildAction addition) {
        if (preparing()) {
            throw new IllegalStateException("Design storage is not ready");
        }
        previous.forEach(BuildAction.Revision::checkReady);
        if (stream && !addition.edits().isEmpty()) {
            addition.persist();
            pages = addition.pages();
        }
        // The history may also page a standalone action that grew while resolving neighbors.
        if (history.add(addition) != addition) {
            throw new IllegalStateException("The request already belongs to another action");
        }
        pages = null;
        var changed = new ArrayList<BuildAction>();
        for (var revision : previous) {
            var action = revision.install();
            if (action != null) {
                changed.add(action);
            }
        }
        return changed;
    }

    boolean needsConnections() {
        return connections != null && connections.pending() || companions != null;
    }

    CompletableFuture<Boolean> connect(ServerPlayer player, BooleanSupplier cancelled, Runnable guard) {
        guard.run();
        if (connections == null || !connections.pending()) {
            return CompletableFuture.completedFuture(mergeCompanions());
        }

        if (writer != null && pages == null) {
            openPages();
            revision = pages.new Revision();
        } else if (writer == null) {
            indexSmall();
        }

        var window = connections.window();
        return WorldSurvey.readWindow(player, BlockBox.of(window.getFirst()), cancelled, null, window)
                .thenApply(view -> {
                    guard.run();
                    Consumer<BlockPos> watch = pos -> {
                        proposal.watch(view.chunk(pos), pos);
                        indirect.add(pos);
                    };
                    if (revision != null) {
                        connections.resolve(revision::find, replaced, excluded.keySet(), watch, revision::apply);
                    } else {
                        connections.resolve(byPos::get, replaced, excluded.keySet(), watch, (section, changes) -> {
                            for (var next : changes.values()) {
                                if (byPos.put(next.pos(), next) == null) {
                                    small.add(next);
                                }
                            }
                        });
                    }
                    return true;
                });
    }

    private void openPages() {
        pages = writer.finish();
        excluded = packed.finish();
    }

    private void indexSmall() {
        if (byPos == null) {
            byPos = new HashMap<>();
            small.forEach(edit -> byPos.put(edit.pos(), edit));
        }
    }

    private boolean mergeCompanions() {
        if (companionSections != null && companionSections.hasNext()) {
            var section = companionSections.next();
            revision.apply(section.getKey(), section.getValue());
            return true;
        }
        if (revision != null && revision.copyNext()) {
            return true;
        }
        if (companions == null) {
            return false;
        }
        if (writer == null) {
            indexSmall();
            companions.forEach((pos, guard) -> {
                if (!byPos.containsKey(pos) && needsGuard(guard)) {
                    byPos.put(pos, guard.edit());
                    small.add(guard.edit());
                    replaced.add(pos);
                }
            });
        } else {
            if (pages == null) {
                openPages();
            } else if (revision != null) {
                finishRevision();
            }

            var groups = new LinkedHashMap<Long, Map<BlockPos, Edit>>();
            for (var guard : companions.values()) {
                var pos = guard.edit().pos();
                if (needsGuard(guard) && pages.find(pos) == null) {
                    groups.computeIfAbsent(SectionPos.asLong(pos), key -> new HashMap<>()).put(pos, guard.edit());
                    replaced.add(pos);
                }
            }
            if (!groups.isEmpty()) {
                revision = pages.new Revision();
                companionSections = groups.entrySet().iterator();
            }
        }
        companions = null;
        return companionSections != null && companionSections.hasNext();
    }

    private boolean needsGuard(Guard guard) {
        return !guard.projected() || replaced.contains(guard.edit().pos());
    }

    private void finishRevision() {
        var resolved = revision.finish();
        if (pages != resolved) {
            pages.close();
            pages = resolved;
        }
        revision = null;
    }

    BuildPlan.Draft finish(BuildPlan plan) {
        if (needsConnections()) {
            throw new IllegalStateException("Connections have not been resolved");
        }
        if (writer != null) {
            if (pages == null) {
                openPages();
            } else if (revision != null) {
                finishRevision();
            }
            if (!pages.isEmpty() || !packed.isEmpty()) {
                plan.feedback().remove("alreadyMatched");
            }
        } else if (byPos != null) {
            small.replaceAll(edit -> byPos.get(edit.pos()));
        }
        List<Edit> edits = pages == null ? small : pages;
        plan.finishNbt(edits);
        return new BuildPlan.Draft(edits, dependencies, excluded, guard, protectedSpace);
    }

    @Override
    public void close() {
        proposal.close();
        previous.forEach(BuildAction.Revision::close);
        if (connections != null) {
            connections.close();
        }
        if (revision != null) {
            revision.close();
        }
        if (pages != null) {
            pages.close();
        }

        if (writer != null) {
            writer.close();
        }
    }
}
