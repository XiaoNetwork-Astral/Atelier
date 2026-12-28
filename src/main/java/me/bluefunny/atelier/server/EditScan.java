package me.bluefunny.atelier.server;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;

import me.bluefunny.atelier.edit.BuildAction;
import me.bluefunny.atelier.edit.Connections;
import me.bluefunny.atelier.edit.EditPages;
import me.bluefunny.atelier.edit.NativeBatch.Edit;
import me.bluefunny.atelier.edit.SectionCells;
import me.bluefunny.atelier.survey.WorldSurvey;

/** The same bounded read path validates a proposal and checks its actual result. */
final class EditScan {
    interface Visit {
        void accept(BuildAction action, List<Edit> range, WorldSurvey world, Set<BlockPos> reshaped);
    }

    private record Range(BuildAction action, List<Edit> edits, EditPages.Page page) {
    }

    private final ArrayDeque<Range> ranges = new ArrayDeque<>();
    private final DraftProjection overlay;
    private final SelectionAccess access;
    private final ServerPlayer player;
    private final SiteMarks marks;
    private final SiteMarks.Scope scope;
    private SectionCells targets;

    EditScan(List<BuildAction> actions, ServerPlayer player, SiteMarks marks, SiteMarks.Scope scope) {
        this(actions, player, marks, scope, true);
    }

    EditScan(List<BuildAction> actions, ServerPlayer player, SiteMarks marks, SiteMarks.Scope scope, boolean shapes) {
        overlay = shapes ? new DraftProjection() : null;
        this.player = player;
        this.access = SelectionAccess.current(player);
        this.marks = marks;
        this.scope = scope;
        for (var action : actions) {
            if (overlay != null) {
                overlay.include(action);
            }

            var edits = action.edits();
            int start = 0;
            if (action.pages() != null) {
                for (var page : action.pages().pages()) {
                    ranges.add(new Range(action, edits.subList(page.start(), page.start() + page.count()), page));
                }

                start = action.pages().size();
            }
            // Small actions and linked tails may span many non-contiguous chunks.
            while (start < edits.size()) {
                int end = Math.min(edits.size(), start + 1024);
                var chunks = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
                for (int i = start; i < end; i++) {
                    chunks.add(ChunkPos.asLong(edits.get(i).pos()));
                    if (chunks.size() > 32) {
                        end = i;
                        break;
                    }
                }

                ranges.add(new Range(action, edits.subList(start, end), null));
                start = end;
            }
        }
    }

    // A verified position belongs to just one goal. Consecutive visits to the same
    // section let the repair log seal it once, including small additions and linked tails.
    EditScan bySection(SectionCells targets) {
        long total = ranges.stream().mapToLong(r -> r.edits().size()).sum();
        if (targets.size() < total) {
            this.targets = targets;
            // A replaced page needs neither a disk read nor a chunk lease.
            ranges.removeIf(r -> r.page() != null
                    ? !targets.intersects(r.page())
                    : r.edits().stream().noneMatch(e -> targets.contains(e.pos())));
        }
        if (targets.size() <= EditPages.THRESHOLD) {
            return this;
        }

        var sections = new LinkedHashMap<Long, List<Range>>();
        for (var range : ranges) {
            if (range.page() != null) {
                sections.computeIfAbsent(range.page().section(), key -> new ArrayList<>()).add(range);
                continue;
            }

            var grouped = new LinkedHashMap<Long, List<Edit>>();
            for (var edit : range.edits()) {
                grouped.computeIfAbsent(SectionPos.asLong(edit.pos()), key -> new ArrayList<>())
                        .add(edit);
            }

            grouped.forEach((key, part) -> sections.computeIfAbsent(key, k -> new ArrayList<>())
                    .add(new Range(range.action(), part, null)));
        }
        ranges.clear();
        sections.values().forEach(ranges::addAll);
        return this;
    }

    <T> CompletableFuture<T> run(WorkSlices slices, BooleanSupplier stale, Set<BlockPos> references,
            Visit visit, Function<SectionCells, T> finish) {
        var inspection = marks.new Inspection();
        BooleanSupplier cancelled = () -> stale.getAsBoolean() || !access.equals(SelectionAccess.current(player));
        Supplier<CompletableFuture<Boolean>> step = () -> {
            if (cancelled.getAsBoolean()) {
                throw new IllegalStateException("Cancelled while checking the world");
            }

            var range = ranges.poll();
            if (range == null) {
                return CompletableFuture.completedFuture(false);
            }
            return read(range, cancelled, references, visit, inspection).thenApply(done -> !ranges.isEmpty());
        };
        Supplier<T> done = () -> {
            if (cancelled.getAsBoolean()) {
                throw new IllegalStateException("Design changed during validation");
            }

            return finish.apply(inspection.changed);
        };
        try {
            var future = ranges.size() > 1 ? slices.run(step, done) : step.get().thenApply(last -> done.get());
            return future.whenComplete((v, failure) -> inspection.close());
        } catch (RuntimeException e) {
            inspection.close();
            throw e;
        }
    }

    private CompletableFuture<Void> read(Range range, BooleanSupplier stale, Set<BlockPos> references, Visit visit,
            SiteMarks.Inspection inspection) {
        var level = WorkOrigin.level(player);
        var points = new SectionCells();
        points.addAll(range.action().referencePositions());
        points.addAll(references);
        var page = range.page();
        boolean shaped = overlay != null && (page == null ? range.action().hasShapes() : page.shaped());
        if (page != null) {
            points.add(page.section(), page.cells());
        }

        if (page == null || page.supported() || shaped) {
            for (var edit : range.edits()) {
                if (page == null) {
                    points.add(edit.pos());
                }

                if (edit.support() != null) {
                    points.add(edit.support().pos());
                }
                if (shaped && Connections.shaped(edit)) {
                    for (var side : Direction.values()) {
                        var pos = edit.pos().relative(side);
                        if (WorldSurvey.inBounds(level, pos) && !access.hiddenCell(pos)) {
                            points.add(pos);
                        }
                    }
                }
            }
        }

        var at = range.edits().getFirst().pos();
        var requested = new ArrayList<BlockPos>();
        points.sections((id, mask) -> {
            var first = SectionPos.of(id).relativeToBlockPos((short) mask.nextSetBit(0));
            if (access.hidden().isEmpty()) {
                requested.add(first);
            } else {
                SectionCells.each(id, mask, requested::add);
            }
        });

        return WorldSurvey.readWindow(player, BlockBox.of(at), stale,
                () -> ranges.stream().limit(32).map(r -> r.edits().getFirst().pos()).toList(),
                requested).thenAccept(view -> {
                    if (stale.getAsBoolean()) {
                        throw new IllegalStateException("Stopped while loading chunks");
                    }

                    points.sections((id, mask) -> {
                        var first = SectionPos.of(id).relativeToBlockPos((short) mask.nextSetBit(0));
                        var chunk = view.chunk(first);
                        if (chunk == null) {
                            throw new IllegalStateException("Observation unavailable");
                        }

                        marks.watch(scope, chunk, id, mask);
                        inspection.read.add(id, mask);
                    });
                    var reshaped = shaped
                            ? Connections.changedIn(level, range.edits(),
                                    p -> targets == null || targets.contains(p) ? overlay.find(p) : null,
                                    p -> access.readableNeighbor(level, p))
                            : Set.<BlockPos>of();
                    visit.accept(range.action(), range.edits(), view, reshaped);
                });
    }
}
