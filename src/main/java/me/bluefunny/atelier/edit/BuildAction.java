package me.bluefunny.atelier.edit;

import java.util.AbstractList;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.BiPredicate;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.IntSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import org.slf4j.LoggerFactory;

import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;

import me.bluefunny.atelier.axiom.AxiomTool;
import me.bluefunny.atelier.edit.NativeBatch.Change;
import me.bluefunny.atelier.edit.NativeBatch.Edit;
import me.bluefunny.atelier.edit.NativeBatch.Support;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.server.AtelierPermission.Decision;
import me.bluefunny.atelier.server.NbtTools;
import me.bluefunny.atelier.server.ScratchSpace;
import me.bluefunny.atelier.server.SelectionAccess;
import me.bluefunny.atelier.server.WorkOrigin;
import me.bluefunny.atelier.survey.WorldSurvey;

/** A single user's intent, independent of how many native dispatches it needs. Server thread only. */
public final class BuildAction {
    public enum Phase {
        PREVIEW,
        QUEUED,
        RUNNING,
        STOPPING,
        STOPPED,
        COMPLETE,
        CONFLICT
    }

    private final UUID id;
    private final UUID owner;
    private final String agent;
    private final String label;
    // Above the largest explicit pace (2048); only the server budget limits automatic scheduling.
    static final int AUTO_PACE = 4096;
    private final int pace;
    private final int interval;
    private final boolean recordedOrder;
    private List<Edit> edits;
    private List<Edit> tail = new ArrayList<>();
    private HistoryStorage storage;

    void storage(HistoryStorage storage) {
        this.storage = storage;
        changes.storage(storage);
    }

    public EditPages pages() {
        return edits instanceof EditPages pages ? pages : null;
    }

    public Iterable<Edit> linkedEdits() {
        return pages() == null ? edits : pages().linked();
    }

    public void persist() {
        if (pages() == null) {
            edits = EditPages.store(edits, recordedOrder);
        }
    }

    private void replace(List<Edit> next) {
        if (edits instanceof EditPages old && old != next) {
            old.close();
        }
        edits = next;
        refreshBounds();
    }

    private BlockBox packedBounds;

    private List<Edit> packHistory(List<Edit> source) {
        for (var edit : source) {
            packedBounds = packedBounds == null ? BlockBox.of(edit.pos()) : packedBounds.include(edit.pos());
            if (edit.support() != null) {
                packedBounds = packedBounds.include(edit.support().pos());
            }
        }

        return EditPages.pack(source, storage);
    }

    private void archive() {
        if (edits instanceof EditPages pages && pages.onDisk()) {
            var history = pages.snapshot(storage);
            pages.close();
            edits = history;
        } else if (storage != null && pages() == null) {
            edits = packHistory(edits);
        }

        if (storage != null && !tail.isEmpty()) {
            tail = packHistory(tail);
        }
        changes.seal();
        support.seal(changes);
        storeConflicts(skipped);
        excluded = HistoryExceptions.pack(excluded, storage);
        snapshot = null;
    }

    public void releaseStorage() {
        releaseReferences();
        if (edits instanceof EditPages pages) {
            pages.close();
        }
    }

    private BlockBox bounds;
    private boolean hasShapes;

    public boolean hasShapes() {
        return hasShapes;
    }

    private final ChangeLog changes = new ChangeLog();
    private final SupportCheck support = new SupportCheck();
    private Map<BlockPos, String> skipped = new LinkedHashMap<>();
    private final SectionCells rejectedGuards = new SectionCells();
    private Map<BlockPos, String> writeConflicts = HistoryExceptions.writeConflicts(skipped, rejectedGuards);
    private Map<BlockPos, ObservedBlock> dependencies;
    private SectionCells archivedDependencies;
    private SectionCells observedInputs;
    private BlockBox sourceArea;
    private Map<BlockPos, ObservedBlock> approvedReferences;
    private Map<BlockPos, BuildAction> projectedWrites = Map.of();
    private Map<BlockPos, String> excluded = Map.of();
    private JsonObject feedback = new JsonObject();
    private JsonObject displayOutline;
    private final JsonArray revisions = new JsonArray();
    private Phase phase = Phase.PREVIEW;
    private UUID design;
    private UUID repair;

    public void stageRepair(UUID version, UUID source) {
        stage(version);
        repair = source;
    }

    public UUID repair() {
        return repair;
    }

    private boolean committed;

    public void stage(UUID version) {
        design = version;
    }

    public UUID design() {
        return design;
    }

    public boolean staged() {
        return design != null && !committed;
    }

    private List<Edit> snapshot;

    public List<Edit> draftSnapshot() {
        if (snapshot == null) {
            snapshot = pages() == null ? EditPages.pack(edits, storage) : pages().snapshot(storage);
        }
        return snapshot;
    }

    public void restoreDraft(List<Edit> previous) {
        try (var restore = prepareDraftRestore(previous, previous.size() > EditPages.THRESHOLD)) {
            restore.install();
        }
    }

    public Revision prepareDraftRestore(List<Edit> previous, boolean paged) {
        return new Revision(previous, paged);
    }

    /** Prepare replacement and connection patches without altering the player's current preview. */
    public final class Revision implements AutoCloseable {
        private final UUID version = design;
        private final List<Edit> source = edits;
        private final SectionCells removed;
        private final Connections.Updates updates;
        private int pageIndex;
        private EditPages.Writer writer;
        private List<Edit> prepared;
        private boolean ready;
        private boolean storageOnly;
        private boolean installed;

        public Revision(SectionCells removed, Connections.Updates updates) {
            this.removed = removed;
            this.updates = updates;
        }

        private Revision(List<Edit> previous, boolean paged) {
            removed = null;
            updates = null;
            checkCurrent();
            prepared = paged && !previous.isEmpty() ? EditPages.store(previous) : new ArrayList<>(previous);
            ready = true;
        }

        private void checkCurrent() {
            if (edits != source || !staged() || phase != Phase.PREVIEW || !version.equals(design)) {
                throw new IllegalStateException("The previous preview changed during preparation");
            }
        }

        private List<Edit> revise(int start, int count) {
            var part = new ArrayList<Edit>(count);
            for (int i = start; i < start + count; i++) {
                var edit = source.get(i);
                if (!removed.contains(edit.pos())) {
                    var next = updates == null ? null : updates.find(edit.pos());
                    part.add(next == null ? edit : next);
                }
            }
            return part;
        }

        private boolean unchanged(EditPages.Page page) {
            return !removed.intersects(page) && (updates == null || !updates.positions().intersects(page));
        }

        /** At most one section of an on-disk action is decoded per server slice. */
        public boolean advance() {
            checkCurrent();
            if (ready) {
                return false;
            }
            if (pageIndex == 0 && !intersects(removed) && (updates == null || !intersects(updates.positions()))) {
                ready = true;
                return false;
            }
            if (source instanceof EditPages pages) {
                var page = pages.pages().get(pageIndex++);
                if (!removed.covers(page)) {
                    if (writer == null) {
                        writer = new EditPages.Writer(pages, this::unchanged);
                    }
                    if (!unchanged(page) || !writer.copy(page)) {
                        writer.append(revise(page.start(), page.count()));
                    }
                }
                if (pageIndex < pages.pages().size()) {
                    return true;
                }
                prepared = writer == null ? new ArrayList<>() : writer.finish();
            } else {
                prepared = revise(0, source.size());
            }
            ready = true;
            return false;
        }

        public int size() {
            return prepared == null ? source.size() : prepared.size();
        }

        public boolean streamsReplacement() {
            return prepared instanceof EditPages && !prepared.isEmpty();
        }

        // Reserve page storage before any revision in the design is installed.
        public void preparePages() {
            checkReady();
            var next = prepared == null ? source : prepared;
            if (!next.isEmpty() && !(next instanceof EditPages)) {
                storageOnly = prepared == null;
                prepared = EditPages.store(next, recordedOrder);
            }
        }

        // Carry source protections only for inherited cells from this action.
        public void carryTo(BuildAction addition, SectionCells inherited, SectionCells inheritedData) {
            if (prepared == null || storageOnly) {
                return;
            }
            var kept = new SectionCells();
            if (source instanceof EditPages pages) {
                for (var page : pages.pages()) {
                    inherited.copyIntersection(page, kept);
                }
            } else {
                for (var edit : source) {
                    if (inherited.contains(edit.pos())) {
                        kept.add(edit.pos());
                    }
                }
            }
            if (!kept.isEmpty()) {
                var imported = importAccess;
                if (imported == Structures.ImportAccess.CONTENTS && kept.stream().noneMatch(inheritedData::contains)) {
                    imported = Structures.ImportAccess.BLOCKS;
                }
                addition.inheritReferences(dependencies);
                addition.inheritNbtReads(BuildAction.this, kept, inheritedData);
                addition.requireSource(BuildAction.this, imported);
                var own = addition.protectedTarget;
                var prior = protectedTarget;
                addition.protectedTarget = (pos, image) -> own.test(pos, image)
                        || kept.contains(pos) && prior.test(pos, image);
                var ownSpace = addition.protectedSpace;
                var priorSpace = protectedSpace;
                addition.protectedSpace = pos -> ownSpace.test(pos) || priorSpace.test(pos);
            }
        }

        public void checkReady() {
            checkCurrent();
            if (!ready || installed) {
                throw new IllegalStateException("Preview revision is incomplete or already applied");
            }
        }

        // The caller checks all revisions first and closes replaced pages after the disk-free swaps.
        public BuildAction install() {
            checkReady();
            installed = true;
            if (prepared == null) {
                return null;
            }
            edits = prepared;
            if (storageOnly) {
                return null;
            }
            refreshBounds();
            return BuildAction.this;
        }

        @Override
        public void close() {
            if (writer != null) {
                writer.close();
            }
            if (prepared != null && (installed ? source : prepared) instanceof EditPages pages) {
                pages.close();
            }
        }
    }

    private void refreshBounds() {
        snapshot = null;
        displayOutline = null;
        guards = 0;
        hasNbtTargets = false;
        hasNbtReadTargets = false;
        if (edits instanceof EditPages pages) {
            hasNbtTargets = nbtTargets != null && nbtTargets.intersects(pages);
            hasNbtReadTargets = nbtReadTargets != null && nbtReadTargets.intersects(pages);
            for (var edit : pages.linked()) {
                if (edit.guard()) {
                    guards++;
                }
            }
            bounds = pages.bounds();
            hasShapes = pages.shaped();
            return;
        }

        bounds = null;
        hasShapes = false;
        for (var edit : edits) {
            if (edit.guard()) {
                guards++;
            }
            hasNbtTargets = hasNbtTargets || nbtTargets != null && nbtTargets.contains(edit.pos());
            hasNbtReadTargets = hasNbtReadTargets || nbtReadTargets != null && nbtReadTargets.contains(edit.pos());
            hasShapes |= Connections.shaped(edit);
            bounds = bounds == null ? BlockBox.of(edit.pos()) : bounds.include(edit.pos());
        }
    }

    // Only verified writes from this approval can advance the shared reference revisions.
    public static Map<BlockPos, ObservedBlock> approveDesign(List<BuildAction> actions, long tick) {
        var first = actions.getFirst();
        var references = new HashMap<BlockPos, ObservedBlock>();
        for (var action : actions) {
            if (!action.staged() || action.phase != Phase.PREVIEW || !first.owner.equals(action.owner)
                    || !first.design.equals(action.design)) {
                throw new IllegalStateException("Design changed");
            }

            if (!action.edits.isEmpty()) {
                action.dependencies.forEach((pos, observed) -> addReference(references, pos, observed));
            }
        }
        BlockLinks.validate(actions);
        var writes = findProjectedWrites(actions, references);
        Map<BlockPos, BuildAction> projected;
        if (writes.isEmpty()) {
            LinkedBatch.prepare(actions);
            projected = Map.of();
        } else {
            LinkedBatch.prepare(actions, batches -> validateProjectedOrder(actions, writes, batches));
            projected = new HashMap<>();
            writes.forEach((pos, write) -> projected.put(pos, write.action));
        }
        for (var action : actions) {
            action.approvedReferences = references.isEmpty() ? null : references;
            action.projectedWrites = projected;
            action.committed = true;
            action.start(tick);
        }

        return Collections.unmodifiableMap(references);
    }

    private static void addReference(Map<BlockPos, ObservedBlock> references, BlockPos pos, ObservedBlock observed) {
        var previous = references.putIfAbsent(pos, observed);
        if (previous != null && !previous.equals(observed)) {
            throw new IllegalStateException("Reference observations differ at " + pos.toShortString());
        }
    }

    private void forProjectedSupports(Consumer<Edit> visit) {
        var pages = pages();
        if (pages != null && pages.hasProjectedSupports()) {
            for (var page : pages.pages()) {
                if (page.supported()) {
                    for (int i = page.start(); i < page.start() + page.count(); i++) {
                        visitProjected(edits.get(i), visit);
                    }
                }
            }
        }
        for (var edit : pages == null ? edits : tail) {
            visitProjected(edit, visit);
        }
    }

    private static void visitProjected(Edit edit, Consumer<Edit> visit) {
        if (!edit.guard() && edit.support() != null && edit.support().projectedState() != null) {
            visit.accept(edit);
        }
    }

    private static final class ProjectedWrite {
        final BuildAction action;
        final Edit edit;
        DispatchGate gate;

        ProjectedWrite(BuildAction action, Edit edit) {
            this.action = action;
            this.edit = edit;
        }
    }

    private static final class DispatchGate {
        Set<DispatchGate> followers;
        int incoming;

        void precedes(DispatchGate other) {
            if (followers == null) {
                followers = new HashSet<>();
            }
            if (followers.add(other)) {
                other.incoming++;
            }
        }
    }

    private static Map<BlockPos, ProjectedWrite> findProjectedWrites(List<BuildAction> actions,
            Map<BlockPos, ObservedBlock> references) {
        var supports = new HashMap<BlockPos, Support>();
        for (var action : actions) {
            action.forProjectedSupports(edit -> {
                var support = edit.support();
                var previous = supports.putIfAbsent(support.pos(), support);
                if (previous != null && !previous.equals(support)) {
                    throw new IllegalStateException("Projected support differs at " + support.pos().toShortString());
                }
                addReference(references, support.pos(), support.observed());
            });
        }
        if (supports.isEmpty()) {
            return Map.of();
        }

        var writes = new HashMap<BlockPos, ProjectedWrite>();
        for (var action : actions) {
            var pages = action.pages();
            if (pages != null) {
                for (var pos : supports.keySet()) {
                    var edit = pages.find(pos);
                    if (edit != null) {
                        indexProjectedWrite(supports, writes, action, edit);
                    }
                }
            }
            for (var edit : pages == null ? action.edits : action.tail) {
                indexProjectedWrite(supports, writes, action, edit);
            }
        }
        for (var pos : supports.keySet()) {
            if (!writes.containsKey(pos)) {
                throw new IllegalStateException("Projected support has no matching approved write at "
                        + pos.toShortString());
            }
        }

        return writes;
    }

    private static void validateProjectedOrder(List<BuildAction> actions, Map<BlockPos, ProjectedWrite> writes,
            List<LinkedBatch> batches) {
        var gates = new ArrayList<DispatchGate>();
        var ordinary = new HashMap<BuildAction, TreeMap<BlockPos, DispatchGate>>();
        for (var write : writes.values()) {
            if (BlockLinks.partner(write.edit) == null) {
                write.gate = new DispatchGate();
                gates.add(write.gate);
                ordinary.computeIfAbsent(write.action, ignored -> new TreeMap<>(BuildOrder.POSITIONS))
                        .put(write.edit.pos(), write.gate);
            }
        }

        // Every participant must reach the same linked dispatch before any of its writes can be confirmed.
        int firstLinked = gates.size();
        var first = new HashMap<BuildAction, DispatchGate>();
        var last = new HashMap<BuildAction, DispatchGate>();
        for (var batch : batches) {
            var gate = new DispatchGate();
            gates.add(gate);
            batch.forEachPart((action, edits) -> {
                var previous = last.put(action, gate);
                if (previous == null) {
                    first.put(action, gate);
                } else {
                    previous.precedes(gate);
                }
                for (var edit : edits) {
                    var write = writes.get(edit.pos());
                    if (write != null && write.action == action) {
                        write.gate = gate;
                    }
                }
            });
        }

        for (var action : actions) {
            var ordered = ordinary.get(action);
            var linked = first.get(action);
            if (ordered != null) {
                DispatchGate previous = null;
                for (var next : ordered.values()) {
                    if (previous != null) {
                        previous.precedes(next);
                    }
                    previous = next;
                }
                if (linked != null) {
                    previous.precedes(linked);
                }
            }
            if (ordered != null || linked != null) {
                action.forProjectedSupports(edit -> {
                    if (BlockLinks.partner(edit) == null) {
                        var next = ordered == null ? null : ordered.ceilingEntry(edit.pos());
                        var dependent = next == null ? linked : next.getValue();
                        if (dependent != null) {
                            writes.get(edit.support().pos()).gate.precedes(dependent);
                        }
                    }
                });
            }
        }
        for (int i = 0; i < batches.size(); i++) {
            var gate = gates.get(firstLinked + i);
            batches.get(i).forEachPart((action, edits) -> {
                for (var edit : edits) {
                    visitProjected(edit, dependent -> writes.get(dependent.support().pos()).gate.precedes(gate));
                }
            });
        }

        var ready = new ArrayDeque<DispatchGate>();
        for (var gate : gates) {
            if (gate.incoming == 0) {
                ready.add(gate);
            }
        }
        int visited = 0;
        while (!ready.isEmpty()) {
            var gate = ready.remove();
            visited++;
            if (gate.followers != null) {
                for (var next : gate.followers) {
                    if (--next.incoming == 0) {
                        ready.add(next);
                    }
                }
            }
        }
        if (visited != gates.size()) {
            throw new IllegalStateException("Projected supports would wait on a circular construction dependency");
        }
    }

    private static void indexProjectedWrite(Map<BlockPos, Support> supports, Map<BlockPos, ProjectedWrite> writes,
            BuildAction action, Edit edit) {
        var support = supports.get(edit.pos());
        if (support != null && !edit.guard() && edit.before().equals(support.observed())
                && edit.target().state() == support.projectedState()
                && writes.putIfAbsent(edit.pos(), new ProjectedWrite(action, edit)) != null) {
            throw new IllegalStateException("Projected support has multiple writers at " + edit.pos().toShortString());
        }
    }

    public boolean spatiallyProtectedAt(BlockPos pos) {
        return protectedSpace.test(pos);
    }

    public boolean protectedAt(BlockPos pos, BlockImage image) {
        return spatiallyProtectedAt(pos) || protectedTarget.test(pos, image);
    }

    private void inheritReferences(Map<BlockPos, ObservedBlock> references) {
        if (references.isEmpty() || references == dependencies) {
            return;
        }
        if (dependencies.isEmpty()) {
            dependencies = references;
            return;
        }
        var merged = new HashMap<>(dependencies);
        references.forEach((pos, observed) -> {
            var previous = merged.putIfAbsent(pos, observed);
            if (previous != null && !previous.equals(observed)) {
                throw new IllegalStateException("Inherited reference differs at " + pos.toShortString());
            }
        });
        dependencies = Map.copyOf(merged);
    }

    private void inheritNbtReads(BuildAction source, SectionCells kept, SectionCells inheritedData) {
        if (!source.hasNbtReadTargets || inheritedData.isEmpty()) {
            return;
        }
        var candidates = kept.size() < inheritedData.size() ? kept : inheritedData;
        var other = candidates == kept ? inheritedData : kept;
        for (var pos : candidates) {
            if (other.contains(pos) && source.requiresNbtRead(pos) && !requiresNbtRead(pos)) {
                if (!ownsNbtReadTargets) {
                    var reads = new SectionCells();
                    if (nbtReadTargets != null) {
                        nbtReadTargets.sections(reads::add);
                    }
                    nbtReadTargets = reads;
                    ownsNbtReadTargets = true;
                }
                nbtReadTargets.add(pos);
                hasNbtReadTargets = true;
            }
        }
    }

    private void requireSource(BuildAction source, Structures.ImportAccess imported) {
        instruments.addAll(source.instruments);
        reverse = reverse.plus(source.reverse);
        scratchAccess |= source.scratchAccess;
        if (imported == Structures.ImportAccess.CONTENTS || importAccess == Structures.ImportAccess.NONE) {
            importAccess = imported;
        }
    }

    public void applyProtections(List<BuildAction> original) {
        for (var source : original) {
            requireSource(source, source.importAccess);
            if (source.requiresNbt()) {
                nbtAccess = source.nbtAccess;
                nbtTargets = null;
            }
            if (source.hasNbtReadTargets && (source.nbtReadTargets == null || intersects(source.nbtReadTargets))) {
                hasNbtReadTargets = true;
                nbtReadTargets = null;
                ownsNbtReadTargets = false;
            }
        }

        var rules = original.stream().map(a -> a.protectedTarget).distinct().toList();
        var own = protectedTarget;
        protectedTarget = (pos, image) -> own.test(pos, image)
                || rules.stream().anyMatch(rule -> rule.test(pos, image));
        var spaces = original.stream().map(a -> a.protectedSpace).distinct().toList();
        var ownSpace = protectedSpace;
        protectedSpace = pos -> ownSpace.test(pos) || spaces.stream().anyMatch(space -> space.test(pos));
    }

    private Consumer<Change> verifiedListener;

    public void onVerified(Consumer<Change> listener) {
        verifiedListener = listener;
    }

    void verified(Change change) {
        if (approvedReferences != null) {
            var source = projectedWrites.get(change.pos());
            if (source == null || source == this) {
                approvedReferences.replace(change.pos(), change.before(), change.after());
            }
        }
        if (verifiedListener != null) {
            verifiedListener.accept(change);
        }
    }

    private BiPredicate<BlockPos, BlockImage> protectedTarget = (pos, image) -> false;
    private Predicate<BlockPos> protectedSpace = pos -> false;

    public void addWrites(SectionCells targets) {
        var pages = pages();
        if (pages != null) {
            pages.addWrites(targets);
        }
        for (var edit : pages == null ? edits : tail) {
            if (!edit.guard()) {
                targets.add(edit.pos());
            }
        }
    }

    /** Return the exact remaining targets from a dispatch offset. */
    public SectionCells targetsFrom(int start) {
        var cells = new SectionCells();
        var pages = pages();
        if (pages != null) {
            for (var page : pages.pages()) {
                int end = page.start() + page.count();
                if (start <= page.start()) {
                    cells.add(page.section(), page.cells());
                } else if (start < end) {
                    for (int i = start; i < end; i++) {
                        cells.add(edits.get(i).pos());
                    }
                }
            }

            start = Math.max(start, pages.size());
        }
        var all = edits();
        for (int i = start; i < all.size(); i++) {
            cells.add(all.get(i).pos());
        }

        return cells;
    }

    public boolean intersects(Set<BlockPos> other) {
        if (pages() != null && other instanceof SectionCells cells) {
            return cells.intersects(pages()) || tail.stream().anyMatch(e -> cells.contains(e.pos()));
        }
        return edits().stream().anyMatch(e -> other.contains(e.pos()));
    }

    public boolean reserves(BlockBox area) {
        return reserved(page -> SectionCells.overlaps(page.section(), page.cells(), area), area::contains);
    }

    public boolean reserves(SectionCells positions) {
        return processed == 0 ? intersects(positions) : reserved(positions::intersects, positions::contains);
    }

    // Dispatched but unconfirmed writes still reserve their cells.
    private boolean reserved(Predicate<EditPages.Page> overlaps, Predicate<BlockPos> contains) {
        var pages = pages();
        if (pages != null) {
            for (var page : pages.pages()) {
                int end = page.start() + page.count();
                if (end <= processed || !overlaps.test(page)) {
                    continue;
                }
                if (page.start() >= processed) {
                    return true;
                }
                for (int i = processed; i < end; i++) {
                    if (contains.test(edits.get(i).pos())) {
                        return true;
                    }
                }
            }
        }
        var cells = pages == null ? edits : tail;
        for (int i = pages == null ? processed : Math.max(0, processed - pages.size()); i < cells.size(); i++) {
            if (contains.test(cells.get(i).pos())) {
                return true;
            }
        }
        return false;
    }

    public void sourceArea(BlockBox area) {
        sourceArea = area;
    }

    public BlockBox sourceArea() {
        return sourceArea;
    }

    /** A completed planner transfers its read mask without expanding it into individual coordinates. */
    public void observedInputs(SectionCells positions) {
        if (!positions.isEmpty()) {
            observedInputs = positions;
        }
    }

    /** Dependencies and skipped inputs can lie outside the actual edit bounds. */
    public SectionCells referenceCells() {
        var cells = new SectionCells();
        cells.addAll(dependencies.keySet());
        if (archivedDependencies != null) {
            archivedDependencies.sections(cells::add);
        }
        if (observedInputs != null) {
            observedInputs.sections(cells::add);
        }
        if (excluded instanceof HistoryExceptions packed) {
            packed.includeIn(cells);
        } else {
            cells.addAll(excluded.keySet());
        }
        var pages = pages();
        if (pages != null) {
            cells.addAll(pages.supports());
        }
        for (var edit : pages == null ? edits : tail) {
            if (edit.support() != null) {
                cells.add(edit.support().pos());
            }
        }
        return cells;
    }

    public boolean references(List<BlockBox> areas) {
        Predicate<BlockPos> denied = pos -> areas.stream().anyMatch(area -> area.contains(pos));
        if (dependencies.keySet().stream().anyMatch(denied)
                || archivedDependencies != null && areas.stream().anyMatch(archivedDependencies::overlaps)
                || observedInputs != null && areas.stream().anyMatch(observedInputs::overlaps)
                || sourceArea != null && areas.stream().anyMatch(area -> area.aabb().intersects(sourceArea.aabb()))) {
            return true;
        }
        if (excluded instanceof HistoryExceptions packed
                ? packed.overlaps(areas)
                : excluded.keySet().stream().anyMatch(denied)) {
            return true;
        }

        var pages = pages();
        if (pages != null) {
            if (pages.supports().stream().anyMatch(denied)) {
                return true;
            }

            for (var page : pages.pages()) {
                if (areas.stream().anyMatch(area -> SectionCells.overlaps(page.section(), page.cells(), area))) {
                    return true;
                }
            }
        }

        if (packedBounds != null && areas.stream().noneMatch(a -> a.aabb().intersects(packedBounds.aabb()))) {
            return false;
        }
        return (pages == null ? edits : tail).stream()
                .anyMatch(e -> denied.test(e.pos()) || e.support() != null && denied.test(e.support().pos()));
    }

    public Set<BlockPos> referencePositions() {
        return archivedDependencies == null ? dependencies.keySet() : Collections.unmodifiableSet(archivedDependencies);
    }

    public boolean sameReferences(Map<BlockPos, ObservedBlock> references) {
        return phase == Phase.PREVIEW && dependencies.equals(references);
    }

    private void checkPreview() {
        if (!staged() || phase != Phase.PREVIEW) {
            throw new IllegalStateException("Design changed");
        }
    }

    public void validateRange(ServerLevel level, ServerPlayer player, List<Edit> range,
            Map<BlockPos, ObservedBlock> changes, Set<BlockPos> dependenciesChanged) {
        validateReferences(level, referencePositions(), dependenciesChanged);
        validateTargets(level, player, range, changes, dependenciesChanged);
    }

    public void validateReferences(ServerLevel level, Set<BlockPos> positions, Set<BlockPos> changed) {
        checkPreview();
        if (edits.isEmpty()) {
            return;
        }
        for (var pos : positions) {
            var expected = dependencies.get(pos);
            if (expected != null && !expected.equals(current(level, pos))) {
                changed.add(pos);
            }
        }
    }

    public void validateTargets(ServerLevel level, ServerPlayer player, List<Edit> range,
            Map<BlockPos, ObservedBlock> changes, Set<BlockPos> dependenciesChanged) {
        checkPreview();
        if (edits.isEmpty()) {
            return;
        }
        for (var edit : range) {
            var pos = edit.pos();
            if (!NativeBatch.mayEdit(player, pos)) {
                throw new IllegalStateException("Outside build limits");
            }
            if (edit.support() != null && !edit.support().observed().equals(current(level, edit.support().pos()))) {
                dependenciesChanged.add(edit.support().pos());
            }

            var chunk = level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
            if (chunk == null) {
                throw new IllegalStateException("Design chunk unloaded");
            }
            var actual = ObservedBlock.read(chunk, pos);
            var before = edit.before();
            checkEntity(actual, pos);
            checkEntity(before, pos);
            if (edit.guard()) {
                if (!before.equals(actual)) {
                    dependenciesChanged.add(pos);
                }
                continue;
            }

            boolean entity = actual.image().state().hasBlockEntity() || before.image().state().hasBlockEntity();
            boolean contentsChanged = entity && (!Objects.equals(before.image().data(), actual.image().data())
                    || !BlockRevisions.unchanged(chunk, pos, before.revision(), ObservedBlock.Fields.CONTENTS));
            boolean changed = edit.changesBiome() || BlockLinks.partner(edit) != null
                    ? !before.equals(actual)
                    : before.image().state() != actual.image().state()
                            || !BlockRevisions.unchanged(chunk, pos, before.revision(), ObservedBlock.Fields.STATE);
            var candidate = changed || contentsChanged
                    ? new Edit(pos, actual, edit.target(), edit.support(), edit.pinned())
                    : edit;
            var denied = NativeBatch.denied(player, candidate);
            if (denied == null) {
                var issue = NativeBatch.entityProblem(candidate);
                if (issue != null) {
                    throw new IllegalStateException(issue);
                }
            } else if (!changed && !contentsChanged) {
                throw new IllegalStateException(denied + " at " + pos.toShortString());
            }
            if (contentsChanged || changed) {
                if (contentsChanged || denied != null || protectedAt(pos, actual.image())) {
                    dependenciesChanged.add(pos);
                } else {
                    changes.put(pos, actual);
                }
            }
        }
    }

    private static void checkEntity(ObservedBlock observed, BlockPos pos) {
        var issue = observed.image().entityIssue();
        if (issue != null) {
            throw new IllegalStateException(issue.message(pos));
        }
    }

    private static ObservedBlock current(ServerLevel level, BlockPos pos) {
        var chunk = level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
        if (chunk == null) {
            throw new IllegalStateException("Design chunk unloaded");
        }

        var observed = ObservedBlock.read(chunk, pos);
        checkEntity(observed, pos);
        return observed;
    }

    public static void rebase(List<BuildAction> actions, Map<BlockPos, ObservedBlock> changes) {
        var guards = new SectionCells();
        for (var action : actions) {
            for (var edit : action.linkedEdits()) {
                if (edit.guard() && changes.containsKey(edit.pos())) {
                    throw new IllegalStateException("Linked observation changed; read it before replanning");
                }
                if (!edit.onlyBiome()) {
                    var partner = BlockLinks.partner(edit.pos(), edit.target().state());
                    if (partner != null && changes.containsKey(partner)) {
                        guards.add(partner);
                    }
                }
            }
        }
        for (var action : actions) {
            action.rebase(changes, guards);
        }
    }

    private void rebase(Map<BlockPos, ObservedBlock> changes, SectionCells guards) {
        UnaryOperator<Edit> patch = e -> {
            var actual = changes.get(e.pos());
            if (actual == null) {
                return e;
            }
            var target = e.target();
            if (e.onlyBiome()) {
                if (target.data() == null) {
                    target = BlockImage.of(actual.image().state()).withBiome(target.biome());
                }
                if (target.matches(actual.image())) {
                    return guards.contains(e.pos()) ? new Edit(e.pos(), actual, actual.image()) : null;
                }
            }
            return new Edit(e.pos(), actual, target, e.support(), e.pinned());
        };
        if (edits instanceof EditPages pages) {
            replace(pages.rewrite(patch, changes.keySet()));
        } else {
            edits.replaceAll(patch);
            edits.removeIf(Objects::isNull);
            refreshBounds();
        }
    }

    public enum RewindInterruption {
        ACCESS("access_changed", "Rewind access changed"),
        PROTECTION("protection_changed", "Rewind protection changed"),
        WORLD("world_changed", "Rewind interrupted by a change"),
        STOPPED("stopped", "Rewind interrupted");

        private final String code;
        private final String reason;

        RewindInterruption(String code, String reason) {
            this.code = code;
            this.reason = reason;
        }

        public String code() {
            return code;
        }
    }

    private String reason = "";
    private Supplier<RewindInterruption> restoreGuard;
    private BooleanSupplier writeGuard;
    private IntSupplier beforeRestore;
    private Runnable releaseRead;
    private RewindInterruption rewindInterruption;
    private int rewindConflicts;
    private int rewindRemaining = -1;

    public RewindInterruption rewindInterruption() {
        return rewindInterruption;
    }

    public int rewindConflicts() {
        return rewindConflicts;
    }

    public int rewindRemaining() {
        return rewindRemaining;
    }

    public void watchRestore(Runnable release) {
        releaseRead = release;
    }

    private void releaseRestore() {
        if (releaseRead != null) {
            releaseRead.run();
            releaseRead = null;
        }
    }

    public void guardRestore(BooleanSupplier before, BooleanSupplier active) {
        restoreGuard = () -> !active.getAsBoolean()
                ? RewindInterruption.ACCESS
                : !before.getAsBoolean() ? RewindInterruption.WORLD : null;
    }

    public void guardRewind(IntSupplier before, Supplier<RewindInterruption> active, int writes) {
        beforeRestore = before;
        restoreGuard = active;
        rewindRemaining = writes;
    }

    public void guardWrites(BooleanSupplier active) {
        writeGuard = active;
    }

    private boolean restoreAllowed() {
        if (restoreGuard != null) {
            var interruption = restoreGuard.get();
            if (interruption != null) {
                interruptRewind(interruption);
                return false;
            }
            if (beforeRestore != null) {
                int conflicts = beforeRestore.getAsInt();
                if (conflicts != 0) {
                    rewindConflicts = Math.max(conflicts, 0);
                    interruptRewind(conflicts > 0 ? RewindInterruption.WORLD : RewindInterruption.STOPPED);
                    return false;
                }
            }
        }
        return true;
    }

    private void interruptRewind(RewindInterruption interruption) {
        rewindInterruption = interruption;
        markStopping(interruption.reason);
    }

    private long earliestTick;
    private int linkedReceiptInterval;
    private long pacedTick = Long.MIN_VALUE;
    private int pacedCells;
    // Native dispatch and replay use physical slots; progress counts only requested writes.
    private int guards;
    private int pendingGuards;
    private int processedGuards;
    private int processed;
    private int dispatched;

    public int plannedWrites() {
        return edits.size() + tail.size() - guards;
    }

    int processedWrites() {
        return processed - processedGuards;
    }

    int pendingWrites() {
        return unconfirmed() - pendingGuards;
    }

    private CompletableFuture<NativeBatch.Result> inFlight;
    private CompletableFuture<NativeBatch.Result> transport;

    public BuildAction(UUID id, UUID owner, String agent, String label, int pace, List<Edit> edits,
            Map<BlockPos, ObservedBlock> dependencies) {
        this(id, owner, agent, label, pace, 0, edits, dependencies);
    }

    public BuildAction(UUID id, UUID owner, String agent, String label, int pace, int interval, List<Edit> edits,
            Map<BlockPos, ObservedBlock> dependencies) {
        this(id, owner, agent, label, pace, interval, edits, dependencies, false);
    }

    public static BuildAction restoration(UUID id, UUID owner, String agent, String label, int pace, List<Edit> edits) {
        return new BuildAction(id, owner, agent, label, pace, 0, edits, Map.of(), true);
    }

    boolean recordedOrder() {
        return recordedOrder;
    }

    private BuildAction(UUID id, UUID owner, String agent, String label, int pace, int interval, List<Edit> edits,
            Map<BlockPos, ObservedBlock> dependencies, boolean recordedOrder) {
        this.recordedOrder = recordedOrder;
        this.id = id;
        this.owner = owner;
        this.agent = agent;
        this.label = label;
        this.pace = Math.clamp(pace, 1, AUTO_PACE);
        this.interval = interval;
        this.edits = edits instanceof EditPages ? edits : new ArrayList<>(edits);
        refreshBounds();
        this.dependencies = Map.copyOf(dependencies);
    }

    public UUID id() {
        return id;
    }

    public UUID owner() {
        return owner;
    }

    public String conversation() {
        int separator = agent.lastIndexOf('@');
        return separator < 0 ? "" : agent.substring(separator + 1);
    }

    public String agent() {
        return agent;
    }

    public String label() {
        return label;
    }

    public Phase phase() {
        return phase;
    }

    public String reason() {
        return reason;
    }

    public List<Edit> edits() {
        if (tail.isEmpty()) {
            return edits instanceof EditPages ? edits : Collections.unmodifiableList(edits);
        }
        return new AbstractList<>() {
            @Override
            public Edit get(int i) {
                return i < edits.size() ? edits.get(i) : tail.get(i - edits.size());
            }

            @Override
            public int size() {
                return edits.size() + tail.size();
            }
        };
    }

    public BlockBox bounds() {
        return bounds;
    }

    public List<Change> changes() {
        return Collections.unmodifiableList(changes);
    }

    boolean hasLinkedChanges() {
        return changes.hasLinkedChanges();
    }

    public void checkSupport(ServerPlayer player, JsonObject report) {
        if (finished()) {
            support.addTo(player, report);
        }
    }

    public Map<BlockPos, String> skipped() {
        return skipped instanceof HistoryExceptions ? skipped : Collections.unmodifiableMap(skipped);
    }

    /** Rejected writes only; a failed linked observation is not another construction target. */
    public Map<BlockPos, String> writeConflicts() {
        return writeConflicts;
    }

    public boolean linkedReadbackFailed(BlockPos pos) {
        return NativeBatch.LINKED_READBACK_DIFFERS.equals(writeConflicts.get(pos));
    }

    private void storeConflicts(Map<BlockPos, String> rejected) {
        skipped = HistoryExceptions.pack(rejected, storage, rejectedGuards);
        writeConflicts = skipped.isEmpty() ? Map.of() : HistoryExceptions.writeConflicts(skipped, rejectedGuards);
    }

    public void recordPlan(BuildPlan.Draft draft, JsonObject feedback) {
        this.excluded = draft.excluded() instanceof HistoryExceptions
                ? draft.excluded()
                : Collections.unmodifiableMap(draft.excluded());
        this.protectedTarget = draft.protectedTarget();
        this.protectedSpace = draft.protectedSpace();
        this.feedback = feedback;
        displayOutline = null;
    }

    public Map<BlockPos, String> excluded() {
        return excluded;
    }

    JsonObject displayOutline() {
        if (displayOutline == null) {
            displayOutline = ActionReport.outline(this);
        }
        return displayOutline;
    }

    public JsonObject feedback() {
        return feedback;
    }

    public JsonArray revisions() {
        return revisions;
    }

    public int processed() {
        return processed;
    }

    public int unconfirmed() {
        return dispatched - processed;
    }

    boolean inFlight() {
        return inFlight != null;
    }

    CompletableFuture<NativeBatch.Result> activeTransport() {
        return transport == null || transport.isDone() ? null : transport;
    }

    public boolean finished() {
        return phase == Phase.COMPLETE || phase == Phase.CONFLICT || phase == Phase.STOPPED;
    }

    private boolean dispatchPrepared;

    void prepareRestoration() {
        if (!dispatchPrepared) {
            LinkedBatch.prepare(List.of(this));
            dispatchPrepared = true;
        }
    }

    public void start(long earliestTick) {
        if (staged()) {
            throw new IllegalStateException("Player approval required");
        }
        if (phase == Phase.PREVIEW) {
            if (!committed) {
                prepareRestoration();
            }

            this.earliestTick = earliestTick;
            phase = Phase.QUEUED;
        }
    }

    public void stop(String cause) {
        stop(cause, RewindInterruption.STOPPED);
    }

    public void stop(String cause, RewindInterruption interruption) {
        if (!finished()) {
            if (phase != Phase.STOPPING) {
                if (restoreGuard != null) {
                    rewindInterruption = interruption;
                }
                markStopping(cause);
            }
            collect();
        }
    }

    private void markStopping(String cause) {
        if (referenceIssue != null) {
            LoggerFactory.getLogger("Atelier").warn("[Atelier] Action {} stopped: {}", id, cause);
        }
        reason = cause;
        phase = Phase.STOPPING;
    }

    public void replaceRemaining(BlockImage material) {
        replaceRemaining(material, null, null);
    }

    public int replaceRemaining(BlockImage material, BlockBox area, String only) {
        return replaceRemaining(new BuildMaterials.Material(material, null), area, only, null);
    }

    public int replaceRemaining(ServerLevel level, String block, BlockBox area, String only) {
        var material = BuildMaterials.direct(level, block);
        return replaceRemaining(material, area, only, material.leafProperties() == null ? null : block);
    }

    private int replaceRemaining(BuildMaterials.Material material, BlockBox area, String only, String leafSpec) {
        if (committed) {
            throw new IllegalStateException("Cannot amend a reviewed design");
        }
        if (finished() || phase == Phase.STOPPING) {
            throw new IllegalStateException("The action is no longer accepting changes");
        }
        if (!tail.isEmpty() || !links.isEmpty() || BlockLinks.linked(material.image().state())) {
            throw new IllegalStateException("Revise linked structures as a complete design");
        }

        int updated = 0;
        int first = -1;
        if (pages() != null) {
            int[] counts = {0, -1, 0};
            var next = pages().rewrite(edit -> {
                int index = counts[2]++;
                if (index < dispatched) {
                    return edit;
                }

                var replacement = replaceTarget(edit, material, area, only);
                if (replacement != edit) {
                    counts[0]++;
                    if (counts[1] < 0) {
                        counts[1] = index;
                    }
                }

                return replacement;
            });
            updated = counts[0];
            first = counts[1];
            if (updated == 0) {
                next.close();
            } else {
                pages().close();
                snapshot = null;
                edits = next;
                hasShapes = next.shaped();
            }
        } else {
            for (int i = dispatched; i < edits.size(); i++) {
                var edit = edits.get(i);
                var replacement = replaceTarget(edit, material, area, only);
                if (replacement == edit) {
                    continue;
                }

                if (first < 0) {
                    first = i;
                }
                edits.set(i, replacement);
                updated++;
            }
        }

        if (updated != 0) {
            if (material.image().state().isAir()) {
                displayOutline = null;
            }

            var revision = new JsonObject();
            revision.addProperty("fromIndex", first);
            revision.add("at", Values.point(edits.get(first).pos()));
            revision.addProperty("block",
                    leafSpec == null ? BlockStateParser.serialize(material.image().state()) : leafSpec);
            revision.addProperty("count", updated);
            if (area != null) {
                revision.add("area", Values.box(area));
            }

            if (only != null) {
                revision.addProperty("only", only);
            }
            revisions.add(revision);
        }

        return updated;
    }

    private static Edit replaceTarget(Edit edit, BuildMaterials.Material material, BlockBox area, String only) {
        var state = edit.target().state();
        if (state.isAir() || area != null && !area.contains(edit.pos())) {
            return edit;
        }

        var target = material.on(edit.before().image().state());
        if (target.equals(edit.target())) {
            return edit;
        }
        if (only != null) {
            String previous = BlockStateParser.serialize(state);
            String name = only.contains(":") ? only : "minecraft:" + only;
            if (!name.equals(previous) && !previous.startsWith(name + "[")) {
                return edit;
            }
        }

        return new Edit(edit.pos(), edit.before(), target, edit.support());
    }

    private int ordinary;
    private final ArrayDeque<LinkedBatch> links = new ArrayDeque<>();
    private List<BlockLinks.ApprovedBelt> approvedBelts = List.of();

    void recordApprovedBelt(BlockLinks.ApprovedBelt belt) {
        if (approvedBelts.isEmpty()) {
            approvedBelts = new ArrayList<>();
        }
        approvedBelts.add(belt);
    }

    public List<BlockLinks.ApprovedBelt> approvedBelts() {
        return approvedBelts.isEmpty() ? List.of() : Collections.unmodifiableList(approvedBelts);
    }

    void prepareOrder() {
        if (edits instanceof EditPages pages) {
            if (!pages.linked().isEmpty()) {
                // Dispatch linked groups intact, outside the ordinary section writes.
                var ordered = pages.detachLinked();
                pages.close();
                edits = ordered;
            }
            ordinary = edits.size();
            snapshot = null;
            return;
        }

        edits.removeIf(edit -> BlockLinks.partner(edit) != null);
        if (recordedOrder) {
            // Preserve receipt order within each chunk, including reverse order for undo.
            var chunks = new LinkedHashMap<Long, List<Edit>>();
            for (var edit : edits) {
                chunks.computeIfAbsent(ChunkPos.asLong(edit.pos()), ignored -> new ArrayList<>()).add(edit);
            }

            edits.clear();
            chunks.values().forEach(edits::addAll);
        } else {
            edits.sort(Comparator.comparing(Edit::pos, BuildOrder.POSITIONS));
        }

        ordinary = edits.size();
        snapshot = null;
    }

    void appendLinked(LinkedBatch batch, List<Edit> part) {
        links.add(batch);
        if (pages() == null) {
            edits.addAll(part);
        } else {
            tail.addAll(part);
        }
    }

    boolean restoring() {
        return restoreGuard != null;
    }

    boolean readyFor(LinkedBatch batch) {
        return phase == Phase.RUNNING && inFlight == null && ordinary == dispatched && links.peek() == batch;
    }

    int interval() {
        return interval;
    }

    void receiveLinked(List<Edit> part, CompletableFuture<NativeBatch.Result> result) {
        receiveLinked(part, result, result, interval);
    }

    void receiveLinked(List<Edit> part, CompletableFuture<NativeBatch.Result> result,
            CompletableFuture<NativeBatch.Result> transport, int linkedInterval) {
        links.remove();
        if (guards != 0) {
            for (var edit : part) {
                if (edit.guard()) {
                    pendingGuards++;
                }
            }
        }
        dispatched += part.size();
        ordinary = dispatched;
        linkedReceiptInterval = linkedInterval;
        inFlight = result;
        this.transport = transport;
    }

    public void tick(ServerLevel level, ServerPlayer player) {
        tick(level, player, pace);
    }

    public int dispatched() {
        return dispatched;
    }

    int tick(ServerLevel level, ServerPlayer player, int allowance) {
        collectAt(level.getGameTime());
        if (finished() || phase == Phase.PREVIEW || phase == Phase.STOPPING) {
            return 0;
        }
        var access = player == null || WorkOrigin.level(player) != level || !player.getUUID().equals(owner)
                ? Decision.DENIED
                : NativeBatch.buildDecision(player).and(instrumentDecision(player, true, true));
        if (access == Decision.DENIED) {
            stop("Owner left the world or lost permission", RewindInterruption.ACCESS);
        }
        if (access != Decision.ALLOWED || inFlight != null || !cadenceReady(level.getGameTime(), 1) || allowance <= 0) {
            return 0;
        }

        if (!restoreAllowed() || !writesAllowed()) {
            collect();
            return 0;
        }
        int previousDispatched = dispatched;
        int sent;
        if (dispatched == ordinary) {
            phase = Phase.RUNNING;
            sent = links.isEmpty() ? 0 : links.getFirst().dispatch(level, player, this);
        } else {
            int capacity = Math.min(Math.min(allowance, remainingPace(level.getGameTime())),
                    Math.min(ConstructionWrites.budget(level.getServer()).batchSize(), ordinary - dispatched));
            if (capacity == 0) {
                return 0;
            }
            var batch = new ArrayList<Edit>(capacity);
            var columns = new LongOpenHashSet();
            while (batch.size() < capacity) {
                var edit = edits.get(dispatched + batch.size());
                if (projectedPending(edit.support())
                        || columns.add(ChunkPos.asLong(edit.pos())) && columns.size() > 8) {
                    break;
                }
                batch.add(runtimeEdit(edit));
            }
            if (batch.isEmpty() || !prepareReferences(level, player)) {
                return 0;
            }

            var previous = phase;
            phase = Phase.RUNNING;
            var receipt = NativeBatch.trySubmitOrdinary(player, batch, () -> batchAccess(player),
                    () -> canWriteBatch(level), approvedReferences == null && verifiedListener == null
                            ? null
                            : this::verified,
                    restoring(), recordedOrder || restoring());
            if (receipt == null) {
                releaseReferences();
                phase = previous;
                return 0;
            }
            sent = batch.size();
            dispatched += sent;
            inFlight = transport = receipt;
            if (!receipt.isDone()) {
                retainReferences(level);
            }
        }

        collectAt(level.getGameTime());
        return dispatched == previousDispatched ? 0 : sent;
    }

    private int remainingPace(long tick) {
        return pacedTick == tick ? pace - pacedCells : pace;
    }

    boolean cadenceReady(long tick, int cells) {
        // A linked component larger than the requested pace gets its own turn, never a partial write.
        return tick >= earliestTick && (pacedTick != tick || cells <= remainingPace(tick));
    }

    void collectAt(long tick) {
        int previous = processed;
        collect();
        if (previous != processed) {
            // A faster participant cannot advance sooner just because its own interval is shorter.
            earliestTick = tick + Math.max(interval, linkedReceiptInterval);
            linkedReceiptInterval = 0;
            if (pace != AUTO_PACE) {
                pacedCells = (pacedTick == tick ? pacedCells : 0) + (processed - previous);
                pacedTick = tick;
            }
        }
    }

    private final EnumSet<AxiomTool> instruments = EnumSet.noneOf(AxiomTool.class);
    private boolean scratchAccess;

    public void requireScratch() {
        scratchAccess = true;
    }

    private Function<ServerPlayer, Decision> nbtAccess;
    private SectionCells nbtTargets;
    private boolean hasNbtTargets;
    private SectionCells nbtReadTargets;
    private boolean hasNbtReadTargets;
    private boolean ownsNbtReadTargets;

    public boolean requiresNbt() {
        return nbtAccess != null && (nbtTargets == null || hasNbtTargets);
    }

    public boolean requiresNbt(BlockPos pos) {
        return requiresNbt() && (nbtTargets == null || nbtTargets.contains(pos));
    }

    public void requireNbt(Function<ServerPlayer, Decision> allowed, SectionCells targets) {
        if (!targets.isEmpty()) {
            nbtAccess = allowed;
            nbtTargets = targets;
            hasNbtTargets = intersects(targets);
        }
    }

    public void requireNbtRead(SectionCells targets) {
        if (!targets.isEmpty()) {
            nbtReadTargets = targets;
            hasNbtReadTargets = intersects(targets);
            ownsNbtReadTargets = false;
        }
    }

    public boolean requiresNbtRead(BlockPos pos) {
        return hasNbtReadTargets && (nbtReadTargets == null || nbtReadTargets.contains(pos));
    }

    private Structures.ImportAccess importAccess = Structures.ImportAccess.NONE;

    public boolean protectedContents(Edit edit) {
        return edit.target().data() != null && (requiresNbtRead(edit.pos())
                || importAccess == Structures.ImportAccess.CONTENTS || edit.before().image().data() != null);
    }

    public void requireImport(Structures.ImportAccess access) {
        importAccess = access;
    }

    public void instruments(Set<AxiomTool> required) {
        instruments.addAll(required);
    }

    record Requirements(boolean scratch, Function<ServerPlayer, Decision> nbt, boolean nbtRead,
            Structures.ImportAccess imported, Set<AxiomTool> tools) {

        private static final Requirements NONE = new Requirements(false, null, false, Structures.ImportAccess.NONE,
                Set.of());

        Requirements plus(Requirements other) {
            var combined = EnumSet.noneOf(AxiomTool.class);
            combined.addAll(tools);
            combined.addAll(other.tools);
            var access = imported == Structures.ImportAccess.NONE || other.imported == Structures.ImportAccess.CONTENTS
                    ? other.imported
                    : imported;
            return new Requirements(scratch || other.scratch, nbt != null ? nbt : other.nbt, nbtRead || other.nbtRead,
                    access, Set.copyOf(combined));
        }

        void check(ServerPlayer player) {
            if (nbt != null) {
                requireDecision(nbt.apply(player), "NBT editing disabled or permission revoked");
            }
            if (scratch) {
                requireDecision(ScratchSpace.useDecision(player), "Scratch access revoked");
            }
            if (nbtRead) {
                requireDecision(NbtTools.readDecision(player), "Block entity read permission revoked");
            }
            imported.require(player);
            tools.forEach(tool -> tool.require(player));
        }
    }

    private Requirements reverse = Requirements.NONE;

    Requirements requirements() {
        return new Requirements(scratchAccess, requiresNbt() ? nbtAccess : null, hasNbtReadTargets, importAccess,
                Set.copyOf(instruments));
    }

    Requirements reverseRequirements() {
        return reverse;
    }

    private void apply(Requirements requirements) {
        scratchAccess = requirements.scratch();
        nbtAccess = requirements.nbt();
        nbtTargets = null;
        hasNbtReadTargets = requirements.nbtRead();
        nbtReadTargets = null;
        ownsNbtReadTargets = false;
        requireImport(requirements.imported());
        instruments(requirements.tools());
    }

    public void checkReverse(ServerPlayer player) {
        reverse.check(player);
    }

    // Restoration can recreate a restricted import and must require the corresponding permissions.
    public void reverseOf(BuildAction source) {
        apply(requirements().plus(source.reverse));
        reverse = reverse.plus(source.requirements());
    }

    void restoreReceipt(Phase terminal, String cause, Requirements requirements, Requirements reverse,
            List<Edit> conflicts, Map<BlockPos, String> rejected) {
        phase = terminal;
        if (!finished()) {
            throw new IllegalArgumentException("An unfinished action cannot be restored");
        }
        reason = cause;
        apply(requirements);
        this.reverse = reverse;
        changes.seal();
        for (var rejectedEdit : conflicts) {
            if (rejectedEdit.guard()) {
                guards++;
                if (rejected.containsKey(rejectedEdit.pos())) {
                    rejectedGuards.add(rejectedEdit.pos());
                }
            }
            var pos = rejectedEdit.pos();
            bounds = bounds == null ? BlockBox.of(pos) : bounds.include(pos);
        }
        var missing = EditPages.pack(conflicts, storage);
        edits = new AbstractList<>() {
            @Override
            public Edit get(int index) {
                if (index >= changes.size()) {
                    return missing.get(index - changes.size());
                }
                var change = changes.get(index);
                return new Edit(change.pos(), change.before(), change.after().image(), null, change.pinned());
            }

            @Override
            public int size() {
                return changes.size() + missing.size();
            }
        };
        processed = edits.size();
        dispatched = processed;
        processedGuards = guards;
        storeConflicts(rejected);
    }

    void restoreChange(Change change) {
        changes.add(change);
        bounds = bounds == null ? BlockBox.of(change.pos()) : bounds.include(change.pos());
    }

    public void checkNbt(ServerPlayer player) {
        if (requiresNbt()) {
            requireDecision(nbtAccess.apply(player), "NBT editing disabled or permission revoked");
        }
    }

    public void checkInstruments(ServerPlayer player) {
        checkSourceInstruments(player, true, true);
    }

    public void checkSourceInstruments(ServerPlayer player, boolean includesNbt, boolean includesLiveNbt) {
        if (includesNbt) {
            checkNbt(player);
        }
        if (includesLiveNbt && hasNbtReadTargets) {
            requireDecision(NbtTools.readDecision(player), "Block entity read permission revoked");
        }
        if (scratchAccess) {
            requireDecision(ScratchSpace.useDecision(player), "Scratch access revoked");
        }

        importAccess.require(player);
        instruments.forEach(t -> t.require(player));
    }

    private static void requireDecision(Decision decision, String denied) {
        if (decision != Decision.ALLOWED) {
            throw new IllegalStateException(decision == Decision.DENIED
                    ? denied
                    : "Permissions could not be checked. Try again when the provider is available.");
        }
    }

    public Decision instrumentDecision(ServerPlayer player, boolean includesNbt, boolean includesLiveNbt) {
        var result = importAccess.decision(player);
        if (scratchAccess) {
            result = result.and(ScratchSpace.useDecision(player));
        }
        if (includesNbt && requiresNbt()) {
            result = result.and(nbtAccess.apply(player));
        }
        if (includesLiveNbt && hasNbtReadTargets) {
            result = result.and(NbtTools.readDecision(player));
        }
        for (var tool : instruments) {
            if (result == Decision.DENIED) {
                break;
            }
            result = result.and(tool.decision(player));
        }
        return result;
    }

    Decision batchAccess(ServerPlayer player) {
        if (phase != Phase.RUNNING) {
            return Decision.DENIED;
        }
        var decision = instrumentDecision(player, true, true);
        if (decision == Decision.DENIED) {
            if (restoreGuard != null) {
                interruptRewind(RewindInterruption.ACCESS);
            } else {
                markStopping("Tool or import permission revoked");
            }
        }
        return decision;
    }

    boolean canWriteBatch(ServerLevel level) {
        if (phase != Phase.RUNNING || !restoreAllowed() || !writesAllowed()) {
            return false;
        }

        if (!dependencies.isEmpty() && !referencesAllowed(level, level.getServer().getPlayerList().getPlayer(owner))) {
            markStopping("Construction access changed");
            return false;
        }
        var failure = dependencyFailure(level);
        if (failure != null) {
            // The native guard can run before submit returns its receipt.
            referenceIssue = failure.issue();
            markStopping(failure.reason());
            return false;
        }
        return true;
    }

    private boolean writesAllowed() {
        if (writeGuard != null && !writeGuard.getAsBoolean()) {
            markStopping("Construction access changed");
            return false;
        }
        return true;
    }

    public record ReferenceIssue(BlockPos position, boolean unloaded) {
    }

    private ReferenceIssue referenceIssue;

    public ReferenceIssue referenceIssue() {
        return referenceIssue;
    }

    private boolean projectedPending(Support support) {
        if (support == null || support.projectedState() == null) {
            return false;
        }
        var source = projectedWrites.get(support.pos());
        return source != null && !source.finished() && resolvedSupport(support) == null
                && !source.writeConflicts().containsKey(support.pos());
    }

    private ObservedBlock resolvedSupport(Support support) {
        var latest = approvedReferences == null ? null : approvedReferences.get(support.pos());
        return latest != null && !latest.equals(support.observed())
                && latest.image().state() == support.projectedState()
                        ? latest
                        : null;
    }

    Edit runtimeEdit(Edit edit) {
        var support = edit.support();
        if (support != null && support.projectedState() != null) {
            var observed = resolvedSupport(support);
            if (observed != null) {
                return new Edit(edit.pos(), edit.before(), edit.target(), new Support(support.pos(), observed),
                        edit.pinned());
            }
        }
        return edit;
    }

    boolean prepareDependencies(ServerLevel level, ServerPlayer player, List<Edit> part) {
        if (!cadenceReady(level.getGameTime(), part.size())) {
            return false;
        }
        for (var edit : part) {
            if (projectedPending(edit.support())) {
                return false;
            }
        }
        return prepareReferences(level, player);
    }

    private CompletableFuture<Void> loadingReferences;
    private ReferenceTickets referenceTickets;

    private static final class ReferenceTickets {
        private final ServerLevel level;
        // A throttled batch can wait longer than any fixed ticket lifetime. releaseReferences owns these tickets.
        private final TicketType<Long> ticket = TicketType.<Long>create("atelier_reference", Long::compare, 0);
        private final LongOpenHashSet chunks = new LongOpenHashSet();

        ReferenceTickets(ServerLevel level) {
            this.level = level;
        }

        void keep(BlockPos pos) {
            long chunk = ChunkPos.asLong(pos);
            if (chunks.add(chunk)) {
                level.getChunkSource().addRegionTicket(ticket, new ChunkPos(chunk), 0, chunk);
            }
        }

        void release() {
            for (long chunk : chunks) {
                level.getChunkSource().removeRegionTicket(ticket, new ChunkPos(chunk), 0, chunk);
            }
        }
    }

    void releaseReferences() {
        loadingReferences = null;
        if (referenceTickets != null) {
            referenceTickets.release();
            referenceTickets = null;
        }
    }

    private boolean referencesAllowed(ServerLevel level, ServerPlayer player) {
        if (player == null) {
            return false;
        }
        var access = SelectionAccess.current(player);
        for (var pos : dependencies.keySet()) {
            if (access.hiddenCell(pos) || !WorldSurvey.inBounds(level, pos)) {
                return false;
            }
        }
        return true;
    }

    private boolean prepareReferences(ServerLevel level, ServerPlayer player) {
        if (dependencies.isEmpty()) {
            return true;
        }
        if (!referencesAllowed(level, player)) {
            stop("Construction access changed", RewindInterruption.ACCESS);
            return false;
        }
        if (loadingReferences != null) {
            if (!loadingReferences.isDone()) {
                return false;
            }
            try {
                loadingReferences.join();
                loadingReferences = null;
            } catch (CompletionException failure) {
                if (failure.getCause() instanceof WorldSurvey.ChunkQueueFull) {
                    loadingReferences = null;
                } else {
                    var problem = dependencyFailure(level);
                    if (problem == null) {
                        stop("Reference observations are unavailable");
                    } else {
                        stopForReference(problem);
                    }
                }
                return false;
            }
            var failure = dependencyFailure(level);
            if (failure != null) {
                stopForReference(failure);
                return false;
            }
        } else {
            var failure = dependencyFailure(level);
            if (failure != null) {
                if (failure.issue() != null && failure.issue().unloaded()) {
                    loadReferences(level, player);
                } else {
                    stopForReference(failure);
                }
                return false;
            }
        }

        return true;
    }

    void retainReferences(ServerLevel level) {
        if (dependencies.isEmpty()) {
            return;
        }
        if (referenceTickets == null) {
            referenceTickets = new ReferenceTickets(level);
        }
        dependencies.keySet().forEach(referenceTickets::keep);
    }

    private void loadReferences(ServerLevel level, ServerPlayer player) {
        var missing = new LinkedHashMap<Long, List<BlockPos>>();
        if (referenceTickets == null) {
            referenceTickets = new ReferenceTickets(level);
        }
        var tickets = referenceTickets;
        var cache = level.getChunkSource();
        for (var pos : dependencies.keySet()) {
            if (cache.getChunkNow(pos.getX() >> 4, pos.getZ() >> 4) == null) {
                missing.computeIfAbsent(ChunkPos.asLong(pos), key -> new ArrayList<>()).add(pos);
            } else {
                tickets.keep(pos);
            }
        }
        CompletableFuture<Void> loading = CompletableFuture.completedFuture(null);
        var columns = missing.values().iterator();
        while (columns.hasNext()) {
            var window = new ArrayList<BlockPos>();
            BlockBox bounds = null;
            for (int i = 0; i < 64 && columns.hasNext(); i++) {
                for (var pos : columns.next()) {
                    window.add(pos);
                    bounds = bounds == null ? BlockBox.of(pos) : bounds.include(pos);
                }
            }
            var area = bounds;
            loading = loading.thenCompose(ignored -> {
                BooleanSupplier cancelled = () -> referenceTickets != tickets || finished() || phase == Phase.STOPPING;
                if (cancelled.getAsBoolean()) {
                    return CompletableFuture.completedFuture(null);
                }
                return WorldSurvey.readForBuild(player, area, cancelled, window)
                        .thenAccept(view -> {
                            if (referenceTickets == tickets && view.currentChunks()) {
                                for (var pos : window) {
                                    if (view.chunk(pos) != null) {
                                        tickets.keep(pos);
                                    }
                                }
                            }
                        });
            });
        }
        loadingReferences = loading;
    }

    private record ReferenceFailure(ReferenceIssue issue, String reason) {
    }

    private void stopForReference(ReferenceFailure failure) {
        referenceIssue = failure.issue();
        stop(failure.reason());
    }

    private ReferenceFailure dependencyFailure(ServerLevel level) {
        var cache = level.getChunkSource();
        BlockPos unloaded = null;
        for (var entry : dependencies.entrySet()) {
            var pos = entry.getKey();
            var chunk = cache.getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
            if (chunk == null) {
                if (unloaded == null) {
                    unloaded = pos;
                }
                continue;
            }
            var expected = approvedReferences == null ? entry.getValue() : approvedReferences.get(pos);
            var actual = ObservedBlock.read(chunk, pos);
            var issue = actual.image().entityIssue();
            if (issue != null) {
                return new ReferenceFailure(null, issue.message(pos));
            }
            if (!expected.equals(actual)) {
                return new ReferenceFailure(new ReferenceIssue(pos, false), "A reference point changed at "
                        + pos.toShortString() + ". Read that point again before replanning.");
            }
        }
        return unloaded == null
                ? null
                : new ReferenceFailure(new ReferenceIssue(unloaded, true), "A reference point at "
                        + unloaded.toShortString() + " is unknown because its chunk is unloaded. Read it again first.");
    }

    private void collect() {
        if (finished()) {
            return;
        }
        if (inFlight != null) {
            if (!inFlight.isDone()) {
                return;
            }

            var result = inFlight.join();
            if (result == NativeBatch.RETRY_SMALLER) {
                // No slot reached the world; retain the rewind baseline and retry from the same index.
                dispatched = processed;
            } else {
                recordResult(result);
                processed = dispatched;
            }
            inFlight = null;
            transport = null;
            releaseReferences();
        }

        if (phase == Phase.STOPPING) {
            phase = Phase.STOPPED;
        } else if (phase == Phase.RUNNING && processed == edits().size()) {
            phase = skipped.isEmpty() ? Phase.COMPLETE : Phase.CONFLICT;
        }

        if (finished()) {
            releaseReferences();
            verifiedListener = null;
            archive();
            links.clear();
            beforeRestore = null;
            releaseRestore();
            restoreGuard = null;
            writeGuard = null;
            // Release observation images, but keep exact dependency positions for later privacy checks.
            if (!dependencies.isEmpty()) {
                archivedDependencies = new SectionCells();
                archivedDependencies.addAll(dependencies.keySet());
            }
            dependencies = Map.of();
            approvedReferences = null;
            projectedWrites = Map.of();
            displayOutline = null;
        }
    }

    private void recordResult(NativeBatch.Result result) {
        for (var change : result.changes()) {
            changes.add(change);
            support.record(change, changes.size() - 1);
        }

        if (restoreGuard != null) {
            for (var change : result.changes()) {
                if (rewindRemaining >= 0 && !result.skipped().containsKey(change.pos())) {
                    rewindRemaining--;
                }
            }
            beforeRestore = null;
            releaseRestore();
            if (rewindInterruption == null && !result.skipped().isEmpty()) {
                rewindConflicts = result.conflicts();
                interruptRewind(switch (result.failure()) {
                    case ACCESS_CHANGED -> RewindInterruption.ACCESS;
                    case WORLD_CHANGED -> RewindInterruption.WORLD;
                    case NONE, INTERRUPTED -> RewindInterruption.STOPPED;
                });
            }
        }
        if (pendingGuards != 0) {
            if (!result.skipped().isEmpty()) {
                var slots = edits();
                for (int i = processed; i < dispatched; i++) {
                    var slot = slots.get(i);
                    if (slot.guard() && result.skipped().containsKey(slot.pos())) {
                        rejectedGuards.add(slot.pos());
                    }
                }
            }
            processedGuards += pendingGuards;
            pendingGuards = 0;
        }
        skipped.putAll(result.skipped());
    }
}
