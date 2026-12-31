package me.bluefunny.atelier.server;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;

import me.bluefunny.atelier.edit.BlockImage;
import me.bluefunny.atelier.edit.BlockLinks;
import me.bluefunny.atelier.edit.BuildAction;
import me.bluefunny.atelier.edit.Connections;
import me.bluefunny.atelier.edit.EditPages;
import me.bluefunny.atelier.edit.NativeBatch.Edit;
import me.bluefunny.atelier.edit.ObservedBlock;
import me.bluefunny.atelier.edit.ObservedBlock.Fields;
import me.bluefunny.atelier.edit.SectionCells;
import me.bluefunny.atelier.survey.WorldSurvey;

/** The same bounded read path validates a proposal and checks its actual result. */
final class EditScan {
    private static final int WINDOW_COLUMNS = 32;

    interface Visit {
        void accept(BuildAction action, List<Edit> range, WorldSurvey world, Set<BlockPos> reshaped);
    }

    interface VerifyVisit {
        void accept(BuildAction action, List<Edit> range, WorldSurvey world, Set<BlockPos> reshaped,
                Set<BlockPos> changedCompanions, Set<BlockPos> matchedConnections, boolean changedReference);
    }

    record Companion(BlockPos target, Edit guard) {
    }

    static final class CompanionIndex {
        private final Map<BuildAction, Map<BlockPos, Edit>> byAction = new HashMap<>();

        CompanionIndex(List<BuildAction> actions, Function<BuildAction, UUID> approval) {
            var groups = new HashMap<UUID, Map<BlockPos, Edit>>();
            for (var action : actions) {
                var batch = approval.apply(action);
                var guards = batch == null
                        ? new HashMap<BlockPos, Edit>()
                        : groups.computeIfAbsent(batch, id -> new HashMap<>());
                var pages = action.pages();
                if (pages != null) {
                    for (var guard : pages.guards()) {
                        guards.put(guard.pos(), guard);
                    }
                }
                // Approval keeps the linked dispatch tail separate from the ordinary pages.
                var edits = action.edits();
                for (int i = pages == null ? 0 : pages.size(); i < edits.size(); i++) {
                    var edit = edits.get(i);
                    if (edit.guard()) {
                        guards.put(edit.pos(), edit);
                    }
                }
                if (batch != null || !guards.isEmpty()) {
                    byAction.put(action, guards);
                }
            }
        }

        List<Companion> find(BuildAction action, List<Edit> edits) {
            var guards = byAction.get(action);
            if (guards == null || guards.isEmpty()) {
                return List.of();
            }

            var result = new ArrayList<Companion>();
            for (var edit : edits) {
                BlockLinks.visitGuards(edit, guards::get, guard -> result.add(new Companion(edit.pos(), guard)));
            }
            return result;
        }
    }

    private final class ReferenceScan implements AutoCloseable {
        private final Iterator<BuildAction> goals;
        private final Function<BuildAction, Set<BlockPos>> positions;
        private final ReferenceVisit visit;
        private final SiteMarks.Inspection inspection;
        private Iterator<BlockPos> cells = Collections.emptyIterator();
        private BuildAction goal;
        private BlockPos next;

        private ReferenceScan(Function<BuildAction, Set<BlockPos>> positions, ReferenceVisit visit,
                SiteMarks.Inspection inspection) {
            var unique = new LinkedHashSet<BuildAction>();
            ranges.forEach(range -> unique.add(range.action()));
            goals = unique.iterator();
            this.positions = positions;
            this.visit = visit;
            this.inspection = inspection;
        }

        CompletableFuture<Void> advance(BooleanSupplier stale) {
            while (next == null && !cells.hasNext()) {
                if (!goals.hasNext()) {
                    return null;
                }
                goal = goals.next();
                cells = positions.apply(goal).iterator();
            }
            var window = new LinkedHashSet<BlockPos>();
            var columns = new LongOpenHashSet();
            while (window.size() < 1024 && (next != null || cells.hasNext())) {
                var pos = next == null ? cells.next() : next;
                if (columns.add(ChunkPos.asLong(pos)) && columns.size() > WINDOW_COLUMNS) {
                    next = pos;
                    break;
                }
                window.add(pos);
                next = null;
            }
            var points = new SectionCells();
            points.addAll(window);
            return window(window.getFirst(), points, stale, view -> {
                register(view, inspection, points, Fields.ALL);
                visit.accept(goal, window, view);
            });
        }

        @Override
        public void close() {
            inspection.close();
        }
    }

    @FunctionalInterface
    private interface ReferenceVisit {
        void accept(BuildAction goal, Set<BlockPos> range, WorldSurvey view);
    }

    private record Dependent(BuildAction action, BlockPos target) {
    }

    private final class BeltScan {
        private final ArrayDeque<BlockLinks.ApprovedBelt> pending = new ArrayDeque<>();
        private final Map<BlockLinks.ApprovedBelt, Set<BuildAction>> owners = new IdentityHashMap<>();
        private final Map<BuildAction, SectionCells> changed = new HashMap<>();
        private BlockLinks.ApprovedBelt belt;
        private int index;
        private int matching;
        private boolean invalid;

        private BeltScan() {
            for (var action : actions) {
                if (!verification.hasActiveTargets(action)) {
                    continue;
                }
                for (var approved : action.approvedBelts()) {
                    owners.computeIfAbsent(approved, key -> {
                        pending.add(key);
                        return new HashSet<>();
                    }).add(action);
                }
            }
        }

        private BuildAction activeOwner(BlockLinks.ApprovedBelt approved, BlockLinks.BeltMember member) {
            if (member.guard() || access.hiddenCell(member.pos())) {
                return null;
            }
            var action = verification.goalAt(member.pos());
            return owners.get(approved).contains(action) ? action : null;
        }

        private void markChanged(BlockLinks.ApprovedBelt approved) {
            for (var member : approved.members()) {
                var action = activeOwner(approved, member);
                if (action != null) {
                    changed.computeIfAbsent(action, key -> new SectionCells()).add(member.pos());
                }
            }
        }

        private CompletableFuture<Void> advance(BooleanSupplier stale, SiteMarks.Inspection inspection) {
            while (belt == null) {
                var next = pending.poll();
                if (next == null) {
                    return null;
                }
                if (next.members().stream().noneMatch(member -> activeOwner(next, member) != null)) {
                    continue;
                }
                if (!next.complete() || next.members().stream().anyMatch(member -> access.hiddenCell(member.pos()))) {
                    // Never request any part of a chain if its complete footprint is not readable.
                    markChanged(next);
                    continue;
                }
                belt = next;
                index = matching = 0;
                invalid = false;
            }

            var members = belt.members();
            var controller = members.getFirst().pos();
            int first = index;
            var columns = new LongOpenHashSet();
            var points = new SectionCells();
            while (index < members.size()) {
                var pos = members.get(index).pos();
                if (columns.add(ChunkPos.asLong(pos)) && columns.size() > WINDOW_COLUMNS) {
                    break;
                }
                points.add(pos);
                index++;
            }
            int end = index;
            return window(members.get(first).pos(), points, stale, view -> {
                register(view, inspection, points, Fields.ALL);
                for (int i = first; i < end; i++) {
                    var member = members.get(i);
                    var chunk = view.chunk(member.pos());
                    if (chunk.getBlockState(member.pos()) == member.state()) {
                        matching++;
                        invalid |= !BlockImage.initializedBelt(chunk, member.pos(), member.state(), controller,
                                members.size(), i);
                    } else {
                        invalid |= member.guard();
                    }
                }
                if (end == members.size()) {
                    // An entirely removed belt can still be rebuilt through normal per-cell checks.
                    if (invalid || matching != 0 && matching != members.size()) {
                        markChanged(belt);
                    }
                    belt = null;
                }
            });
        }
    }

    private final class CompanionScan implements AutoCloseable {
        private final CompanionIndex index;
        private final BeltScan belts;
        private final Map<BlockPos, List<Dependent>> dependents = new HashMap<>();
        private SiteMarks.Inspection inspection;

        private CompanionScan(Function<BuildAction, UUID> approval) {
            index = new CompanionIndex(actions, approval);
            belts = verification != null && actions.stream().anyMatch(action -> !action.approvedBelts().isEmpty())
                    ? new BeltScan()
                    : null;
        }

        Set<BlockPos> observe(BuildAction action, WorldSurvey view, List<Edit> edits, List<Companion> companions) {
            var failedBelts = belts == null ? null : belts.changed.get(action);
            if (companions.isEmpty()) {
                return failedBelts == null ? Set.of() : failedBelts;
            }
            if (inspection == null) {
                inspection = marks.new Inspection();
            }

            var changed = new SectionCells();
            if (failedBelts != null) {
                for (var edit : edits) {
                    if (failedBelts.contains(edit.pos())) {
                        changed.add(edit.pos());
                    }
                }
            }
            for (var companion : companions) {
                var guard = companion.guard();
                var pos = guard.pos();
                var chunk = view.chunk(pos);
                if (chunk == null) {
                    throw new IllegalStateException("Linked observation unavailable");
                }

                inspection.source(chunk, pos);
                dependents.computeIfAbsent(pos, key -> new ArrayList<>())
                        .add(new Dependent(action, companion.target()));
                if (!guard.before().matches(chunk, pos, Fields.ALL)) {
                    changed.add(companion.target());
                }
            }
            return changed;
        }

        void finish(BiConsumer<BuildAction, SectionCells> changed) {
            if (inspection == null || inspection.changed.isEmpty()) {
                return;
            }

            var byGoal = new HashMap<BuildAction, SectionCells>();
            for (var pos : inspection.changed) {
                for (var hit : dependents.get(pos)) {
                    byGoal.computeIfAbsent(hit.action(), action -> new SectionCells()).add(hit.target());
                }
            }
            byGoal.forEach(changed);
        }

        @Override
        public void close() {
            if (inspection != null) {
                inspection.close();
            }
        }
    }

    private record Range(BuildAction action, List<Edit> edits, EditPages.Page page) {
    }

    private static final class ShapeCheck {
        private final Range range;
        private SectionCells inputs;
        private final Set<BlockPos> differences;
        private final Set<BlockPos> matched;

        private ShapeCheck(Range range, SectionCells inputs, Set<BlockPos> differences, Set<BlockPos> matched) {
            this.range = range;
            this.inputs = inputs;
            this.differences = differences;
            this.matched = matched;
        }
    }

    private final ArrayDeque<Range> ranges = new ArrayDeque<>();
    private final List<BuildAction> actions;
    private final DraftProjection overlay;
    private final SelectionAccess access;
    private final ServerPlayer player;
    private final SiteMarks marks;
    private RepairCycle verification;
    private SectionCells targets;

    EditScan(List<BuildAction> actions, ServerPlayer player, SiteMarks marks) {
        this(actions, player, marks, true);
    }

    EditScan(List<BuildAction> actions, ServerPlayer player, SiteMarks marks, boolean shapes) {
        overlay = shapes ? new DraftProjection() : null;
        this.actions = actions;
        this.player = player;
        this.access = SelectionAccess.current(player);
        this.marks = marks;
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
                var chunks = new LongOpenHashSet();
                for (int i = start; i < end; i++) {
                    chunks.add(ChunkPos.asLong(edits.get(i).pos()));
                    if (chunks.size() > WINDOW_COLUMNS) {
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
    EditScan bySection(RepairCycle verification) {
        this.verification = verification;
        var targets = verification.targets;
        ranges.removeIf(r -> !verification.hasActiveTargets(r.action()));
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
        return run(slices, stale, references, null, null, Set.of(),
                (action, range, world, reshaped, companions, matched, unsafe) -> visit.accept(action, range, world,
                        reshaped),
                finish);
    }

    <T> CompletableFuture<T> validate(WorkSlices slices, BooleanSupplier stale,
            BiConsumer<BuildAction, Set<BlockPos>> validateReferences, Visit visit, Function<SectionCells, T> finish) {
        var sources = new ReferenceScan(BuildAction::referencePositions,
                (action, range, world) -> validateReferences.accept(action, range), marks.new Inspection());
        return run(slices, stale, Set.of(), sources, null, Set.of(),
                (action, range, world, reshaped, companions, matched, unsafe) -> visit.accept(action, range, world,
                        reshaped),
                changed -> {
                    sources.inspection.changed.sections(changed::add);
                    return finish.apply(changed);
                });
    }

    <T> CompletableFuture<T> verify(WorkSlices slices, BooleanSupplier stale,
            Function<BuildAction, Map<BlockPos, ObservedBlock>> references, Function<BuildAction, UUID> approval,
            VerifyVisit visit, BiConsumer<BuildAction, SectionCells> lateCompanions,
            Consumer<BuildAction> lateReferences, Function<SectionCells, T> finish) {
        var evidence = new HashMap<BuildAction, Map<BlockPos, ObservedBlock>>();
        var unsafe = new HashSet<BuildAction>();
        var companions = new CompanionScan(approval);
        var sources = new ReferenceScan(goal -> evidence.computeIfAbsent(goal, references).keySet(),
                (goal, range, world) -> {
                    var approved = evidence.get(goal);
                    for (var pos : range) {
                        if (!approved.get(pos).matches(world.chunk(pos), pos, Fields.ALL)) {
                            unsafe.add(goal);
                        }
                    }
                }, marks.new Inspection());
        return run(slices, stale, Set.of(), sources, companions, unsafe, visit, changed -> {
            companions.finish(lateCompanions);
            if (!sources.inspection.changed.isEmpty()) {
                evidence.forEach((goal, refs) -> {
                    if (sources.inspection.changedAt(refs.keySet())) {
                        lateReferences.accept(goal);
                    }
                });
            }
            return finish.apply(changed);
        });
    }

    private <T> CompletableFuture<T> run(WorkSlices slices, BooleanSupplier stale, Set<BlockPos> references,
            ReferenceScan sources, CompanionScan companions, Set<BuildAction> unsafe, VerifyVisit visit,
            Function<SectionCells, T> finish) {
        var inspection = marks.new Inspection();
        var shapes = overlay == null ? null : marks.new Inspection();
        BooleanSupplier cancelled = () -> stale.getAsBoolean() || !access.equals(SelectionAccess.current(player))
                || !WorldSurvey.canRead(player);
        var checked = new ArrayList<ShapeCheck>();
        Supplier<CompletableFuture<Boolean>> step = new Supplier<>() {
            private Iterator<ShapeCheck> rechecks = Collections.emptyIterator();
            private SectionCells mutated;

            @Override
            public CompletableFuture<Boolean> get() {
                requireActive(cancelled);
                if (sources != null) {
                    var sourceWindow = sources.advance(cancelled);
                    if (sourceWindow != null) {
                        return sourceWindow.thenApply(done -> true);
                    }
                }
                if (companions != null && companions.belts != null) {
                    var beltWindow = companions.belts.advance(cancelled, inspection);
                    if (beltWindow != null) {
                        return beltWindow.thenApply(done -> true);
                    }
                }
                var range = ranges.poll();
                if (range != null) {
                    return read(range, cancelled, references, sources == null, visit, inspection, shapes, checked,
                            companions, unsafe.contains(range.action()))
                            .thenApply(done -> !ranges.isEmpty() || shapes != null && shapes.sourceChanged());
                }

                if (shapes == null) {
                    return CompletableFuture.completedFuture(false);
                }
                if (!rechecks.hasNext()) {
                    if (!shapes.sourceChanged()) {
                        return CompletableFuture.completedFuture(false);
                    }

                    mutated = shapes.takeChanges();
                    rechecks = checked.iterator();
                }

                var check = rechecks.next();
                if (Collections.disjoint(mutated, check.inputs)) {
                    return CompletableFuture.completedFuture(more());
                }

                var edits = selected(check.range, companions != null);
                var points = new SectionCells();
                shapeInputs(edits, points);
                return window(edits.getFirst().pos(), points, cancelled, view -> {
                    var current = shapes(check.range, edits, shapes);
                    // A raw neighbor change matters only if it changed a solved output.
                    changedOutputs(check.differences, current.differences, inspection.changed);
                    changedOutputs(check.matched, current.matched, inspection.changed);
                    check.inputs = current.inputs;
                }).thenApply(done -> more());
            }

            private boolean more() {
                return rechecks.hasNext() || shapes.sourceChanged();
            }
        };
        Supplier<T> done = () -> {
            requireActive(cancelled);
            return finish.apply(inspection.changed);
        };
        try {
            var future = ranges.size() > 1
                    ? slices.run(step, done)
                    : step.get().thenCompose(
                            more -> more ? slices.run(step, done) : CompletableFuture.completedFuture(done.get()));
            return future.whenComplete((v, failure) -> close(inspection, shapes, sources, companions));
        } catch (RuntimeException e) {
            close(inspection, shapes, sources, companions);
            throw e;
        }
    }

    private static void changedOutputs(Set<BlockPos> before, Set<BlockPos> after, SectionCells changed) {
        after.stream().filter(p -> !before.contains(p)).forEach(changed::add);
        before.stream().filter(p -> !after.contains(p)).forEach(changed::add);
    }

    private static void close(SiteMarks.Inspection inspection, SiteMarks.Inspection shapes,
            ReferenceScan sources, CompanionScan companions) {
        inspection.close();
        if (shapes != null) {
            shapes.close();
        }
        if (sources != null) {
            sources.close();
        }
        if (companions != null) {
            companions.close();
        }
    }

    private CompletableFuture<Void> read(Range range, BooleanSupplier stale, Set<BlockPos> references,
            boolean combined, VerifyVisit visit, SiteMarks.Inspection inspection, SiteMarks.Inspection shapes,
            List<ShapeCheck> checked, CompanionScan companions, boolean unsafe) {
        var edits = selected(range, companions != null);
        if (edits.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }

        var exact = new SectionCells();
        if (combined) {
            exact.addAll(range.action().referencePositions());
        }
        exact.addAll(references);
        var blocks = new SectionCells();
        var page = range.page();
        boolean usePage = edits == range.edits() && page != null && (shapes == null || !page.linked());
        if (usePage) {
            (shapes == null ? exact : blocks).add(page.section(), page.cells());
        }
        if (!usePage || page.supported()) {
            for (var edit : edits) {
                if (!usePage) {
                    if (shapes == null || edit.changesBiome() || BlockLinks.partner(edit) != null) {
                        exact.add(edit.pos());
                    } else {
                        blocks.add(edit.pos());
                    }
                }
                if (edit.support() != null) {
                    exact.add(edit.support().pos());
                }
            }
        }

        var points = new SectionCells();
        exact.sections(points::add);
        blocks.sections(points::add);
        var local = companions == null || page != null && !page.linked()
                ? List.<Companion>of()
                : companions.index.find(range.action(), edits);
        for (var companion : local) {
            points.add(companion.guard().pos());
        }
        boolean shaped = shapes != null && (page == null ? range.action().hasShapes() : page.shaped());
        if (shaped) {
            shapeInputs(edits, points);
        }

        if (!combined && edits.size() > 1) {
            var columns = new LongOpenHashSet();
            points.sections((id, mask) -> {
                var section = SectionPos.of(id);
                columns.add(ChunkPos.asLong(section.x(), section.z()));
            });
            if (columns.size() > WINDOW_COLUMNS) {
                int middle = edits.size() / 2;
                ranges.addFirst(new Range(range.action(), edits.subList(middle, edits.size()), null));
                ranges.addFirst(new Range(range.action(), edits.subList(0, middle), null));
                return CompletableFuture.completedFuture(null);
            }
        }

        return window(edits.getFirst().pos(), points, stale, view -> {
            register(view, inspection, exact, Fields.ALL);
            register(view, inspection, blocks, Fields.BLOCK);
            var reshaped = Set.<BlockPos>of();
            var matched = Set.<BlockPos>of();
            if (shaped) {
                var check = shapes(range, edits, shapes);
                if (!check.inputs.isEmpty()) {
                    checked.add(check);
                }
                reshaped = check.differences;
                matched = check.matched;
            }
            var changed = companions == null
                    ? Set.<BlockPos>of()
                    : companions.observe(range.action(), view, edits, local);
            visit.accept(range.action(), edits, view, reshaped, changed, matched, unsafe);
        });
    }

    private List<Edit> selected(Range range, boolean verify) {
        if (targets == null && (!verify || range.page() != null && !range.page().linked())) {
            return range.edits();
        }

        return range.edits().stream()
                .filter(edit -> (!verify || !edit.guard())
                        && (targets == null || verification.activeTarget(range.action(), edit.pos())))
                .toList();
    }

    private Edit planned(BlockPos pos) {
        return verification != null && !verification.targets.contains(pos) ? null : overlay.find(pos);
    }

    private ShapeCheck shapes(Range range, List<Edit> edits, SiteMarks.Inspection shapes) {
        var level = WorkOrigin.level(player);
        var inputs = new SectionCells();
        BiConsumer<LevelChunk, BlockPos> observe = (chunk, pos) -> {
            shapes.stateSource(chunk, pos);
            inputs.add(pos);
        };
        Predicate<BlockPos> readable = pos -> access.readableNeighbor(level, pos);
        var changed = Connections.changedIn(level, edits, this::planned, readable, observe);
        Set<BlockPos> matched = Set.of();
        if (verification != null && !changed.isEmpty()) {
            var solved = new SectionCells();
            for (var edit : edits) {
                var pos = edit.pos();
                if (changed.contains(pos) && DraftProjection.matchesConnection(level, edit, level.getBlockState(pos),
                        this::planned, readable, observe)) {
                    solved.add(pos);
                }
            }
            matched = solved;
        }
        return new ShapeCheck(range, inputs, changed, matched);
    }

    private void shapeInputs(List<Edit> edits, SectionCells points) {
        var level = WorkOrigin.level(player);
        Consumer<BlockPos> visible = pos -> {
            if (WorldSurvey.inBounds(level, pos) && !access.hiddenCell(pos)) {
                points.add(pos);
            }
        };
        for (var edit : edits) {
            if (verification != null && Connections.shaped(edit)) {
                points.add(edit.pos());
            }
            Connections.inputs(edit, visible);
        }
    }

    private static void register(WorldSurvey view, SiteMarks.Inspection inspection, SectionCells points, int fields) {
        points.sections((id, mask) -> {
            var first = SectionPos.of(id).relativeToBlockPos((short) mask.nextSetBit(0));
            var chunk = view.chunk(first);
            if (chunk == null) {
                throw new IllegalStateException("Observation unavailable");
            }

            inspection.source(chunk, id, mask, fields);
        });
    }

    private CompletableFuture<Void> window(BlockPos at, SectionCells points, BooleanSupplier stale,
            Consumer<WorldSurvey> consume) {
        var requested = new ArrayList<BlockPos>();
        points.sections((id, mask) -> {
            if (access.hidden().isEmpty()) {
                requested.add(SectionPos.of(id).relativeToBlockPos((short) mask.nextSetBit(0)));
            } else {
                SectionCells.each(id, mask, requested::add);
            }
        });

        return WorldSurvey.readWindow(player, BlockBox.of(at), stale,
                () -> ranges.stream().limit(32).map(r -> r.edits().getFirst().pos()).toList(),
                requested).thenAccept(view -> {
                    requireActive(stale);
                    consume.accept(view);
                });
    }

    private static void requireActive(BooleanSupplier stale) {
        if (stale.getAsBoolean()) {
            throw new IllegalStateException("Cancelled while checking the world");
        }
    }
}
