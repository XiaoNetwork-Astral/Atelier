package me.bluefunny.atelier.edit;

import java.util.AbstractList;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiPredicate;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import org.slf4j.LoggerFactory;

import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;

import me.bluefunny.atelier.axiom.AxiomTool;
import me.bluefunny.atelier.edit.NativeBatch.Change;
import me.bluefunny.atelier.edit.NativeBatch.Edit;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.server.ScratchSpace;
import me.bluefunny.atelier.server.WorkOrigin;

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
        skipped = HistoryExceptions.pack(skipped, storage);
        excluded = HistoryExceptions.pack(excluded, storage);
        snapshot = null;
    }

    public void releaseStorage() {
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
    private Map<BlockPos, ObservedBlock> dependencies;
    private SectionCells archivedDependencies;
    private BlockBox sourceArea;
    private Map<BlockPos, ObservedBlock> approvedReferences;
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
        if (!staged() || phase != Phase.PREVIEW) {
            throw new IllegalStateException("Draft already closed");
        }
        replace(previous.size() > EditPages.THRESHOLD ? EditPages.store(previous) : new ArrayList<>(previous));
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

        // A design can outgrow the client window even when each individual action is small.
        // Hold this copy privately until all other actions have also reserved their storage.
        public void preparePages() {
            checkReady();
            var next = prepared == null ? source : prepared;
            if (!next.isEmpty() && !(next instanceof EditPages)) {
                storageOnly = prepared == null;
                prepared = EditPages.store(next, recordedOrder);
            }
        }

        // Carry only the original placement's cells, not its entire preview or open page files.
        public void carryTo(BuildAction addition, SectionCells inherited) {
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
                addition.requireSource(BuildAction.this);
                var own = addition.protectedTarget;
                var prior = protectedTarget;
                addition.protectedTarget = (pos, state) -> own.test(pos, state)
                        || kept.contains(pos) && prior.test(pos, state);
            }
        }

        public void checkReady() {
            checkCurrent();
            if (!ready || installed) {
                throw new IllegalStateException("Preview revision is incomplete or already applied");
            }
        }

        // All actions are checked together before the first swap. Defer closing the old files
        // until after the swaps, so this step performs no disk operations.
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
        if (edits instanceof EditPages pages) {
            bounds = pages.bounds();
            hasShapes = pages.shaped();
            undispatchedPlacements = pages.placements();
            return;
        }

        bounds = null;
        hasShapes = false;
        undispatchedPlacements = 0;
        for (var edit : edits) {
            hasShapes |= Connections.shaped(edit);
            bounds = bounds == null ? BlockBox.of(edit.pos()) : bounds.include(edit.pos());
            if (!edit.target().state().isAir()) {
                undispatchedPlacements++;
            }
        }

        displayOutline = null;
    }

    // A later part may place a block used as a reference by an earlier part. Only
    // verified writes from this one approval can advance its expected revision.
    public static Map<BlockPos, ObservedBlock> approveDesign(List<BuildAction> actions, long tick) {
        var first = actions.getFirst();
        var references = new HashMap<BlockPos, ObservedBlock>();
        for (var action : actions) {
            if (!action.staged() || action.phase != Phase.PREVIEW || !first.owner.equals(action.owner)
                    || !first.design.equals(action.design)) {
                throw new IllegalStateException("Design changed");
            }

            references.putAll(action.dependencies);
        }
        BlockLinks.validate(actions);
        LinkedBatch.prepare(actions);
        for (var action : actions) {
            action.approvedReferences = references.isEmpty() ? null : references;
            action.committed = true;
            action.start(tick);
        }

        return Collections.unmodifiableMap(references);
    }

    public boolean protectedAt(BlockPos pos, BlockState state) {
        return protectedTarget.test(pos, state);
    }

    private void requireSource(BuildAction source) {
        instruments.addAll(source.instruments);
        reverse = reverse.plus(source.reverse);
        scratchAccess |= source.scratchAccess;
        if (source.nbtAccess != null) {
            requireNbt(source.nbtAccess);
        }
        if (source.importAccess == Structures.ImportAccess.CONTENTS
                || importAccess == Structures.ImportAccess.NONE) {
            importAccess = source.importAccess;
        }
    }

    public void applyProtections(List<BuildAction> original) {
        original.forEach(this::requireSource);

        var rules = original.stream().map(a -> a.protectedTarget).distinct().toList();
        var own = protectedTarget;
        protectedTarget = (pos, state) -> own.test(pos, state)
                || rules.stream().anyMatch(rule -> rule.test(pos, state));
    }

    void verified(Change change) {
        if (approvedReferences != null) {
            approvedReferences.replace(change.pos(), change.before(), change.after());
        }
    }

    private BiPredicate<BlockPos, BlockState> protectedTarget = (
            pos, state) -> false;

    /** Exact remaining targets in dispatch order, including linked cells moved behind the pages. */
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

    // Dispatched but unconfirmed writes still own their cells. Inspect individual positions
    // only in the partially completed page and the linked tail.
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
            archivedDependencies = positions;
        }
    }

    /** Dependencies and skipped inputs can lie outside the actual edit bounds. */
    public SectionCells referenceCells() {
        var cells = new SectionCells();
        cells.addAll(dependencies.keySet());
        if (archivedDependencies != null) {
            archivedDependencies.sections(cells::add);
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

    public void collectValidationPositions(Set<BlockPos> positions) {
        positions.addAll(dependencies.keySet());
        for (var edit : edits) {
            positions.add(edit.pos());
            if (edit.support() != null) {
                positions.add(edit.support().pos());
            }
        }
    }

    public Set<BlockPos> referencePositions() {
        return dependencies.keySet();
    }

    public void validateDesign(ServerLevel level, ServerPlayer player, Map<BlockPos, ObservedBlock> changes,
            Set<BlockPos> dependenciesChanged) {
        validateRange(level, player, edits, changes, dependenciesChanged);
    }

    public void validateRange(ServerLevel level, ServerPlayer player, List<Edit> range,
            Map<BlockPos, ObservedBlock> changes,
            Set<BlockPos> dependenciesChanged) {
        if (!staged() || phase != Phase.PREVIEW) {
            throw new IllegalStateException("Design changed");
        }
        if (edits.isEmpty()) {
            return;
        }

        for (var entry : dependencies.entrySet()) {
            if (!entry.getValue().equals(current(level, entry.getKey()))) {
                dependenciesChanged.add(entry.getKey());
            }
        }

        for (var edit : range) {
            var pos = edit.pos();
            if (!NativeBatch.mayEdit(player, pos)) {
                throw new IllegalStateException("Outside build limits");
            }
            if (edit.support() != null && !edit.support().observed().equals(current(level, edit.support().pos()))) {
                dependenciesChanged.add(edit.support().pos());
            }

            var actual = current(level, pos);
            if (!actual.equals(edit.before())) {
                if (protectedTarget.test(pos, actual.image().state()) ||
                        NativeBatch.denied(player,
                                new Edit(pos, actual, edit.target(), edit.support(), edit.pinned())) != null) {
                    dependenciesChanged.add(pos);
                } else {
                    changes.put(pos, actual);
                }
            }
        }
    }

    private static ObservedBlock current(ServerLevel level, BlockPos pos) {
        var chunk = level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
        if (chunk == null) {
            throw new IllegalStateException("Design chunk unloaded");
        }

        return ObservedBlock.read(chunk, pos);
    }

    public static void rebase(List<BuildAction> actions, Map<BlockPos, ObservedBlock> changes) {
        var guards = new SectionCells();
        for (var action : actions) {
            for (var edit : action.linkedEdits()) {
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
                if (actual.image().biome() == target.biome()) {
                    return guards.contains(e.pos()) ? new Edit(e.pos(), actual, actual.image()) : null;
                }
                target = actual.image().withBiome(target.biome());
            }
            return new Edit(e.pos(), actual, target, e.support(), e.pinned());
        };
        if (edits instanceof EditPages pages) {
            replace(pages.rewrite(patch, changes.keySet(), false));
        } else {
            edits.replaceAll(patch);
            edits.removeIf(Objects::isNull);
            refreshBounds();
        }
    }

    private String reason = "";
    private BooleanSupplier restoreGuard;
    private BooleanSupplier beforeRestore;
    private Runnable releaseRead;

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
        this.beforeRestore = before;
        this.restoreGuard = active;
    }

    private long earliestTick;
    private int processed;
    private int dispatched;
    private int undispatchedPlacements;
    private CompletableFuture<NativeBatch.Result> inFlight;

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
        this.pace = Math.clamp(pace, 1, 4096);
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

    public void checkSupport(ServerPlayer player, JsonObject report) {
        if (finished()) {
            support.addTo(player, report);
        }
    }

    public Map<BlockPos, String> skipped() {
        return skipped instanceof HistoryExceptions ? skipped : Collections.unmodifiableMap(skipped);
    }

    public void recordPlan(BuildPlan.Draft draft, JsonObject feedback) {
        this.excluded = draft.excluded() instanceof HistoryExceptions
                ? draft.excluded()
                : Collections.unmodifiableMap(draft.excluded());
        this.protectedTarget = draft.protectedTarget();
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

    public int undispatchedPlacements() {
        return undispatchedPlacements;
    }

    boolean inFlight() {
        return inFlight != null;
    }

    public boolean finished() {
        return phase == Phase.COMPLETE || phase == Phase.CONFLICT || phase == Phase.STOPPED;
    }

    public void start(long earliestTick) {
        if (staged()) {
            throw new IllegalStateException("Player approval required");
        }
        if (phase == Phase.PREVIEW) {
            if (!committed) {
                LinkedBatch.prepare(List.of(this));
            }

            this.earliestTick = earliestTick;
            phase = Phase.QUEUED;
        }
    }

    public void stop(String cause) {
        if (!finished()) {
            markStopping(cause);
            collect();
        }
    }

    private void markStopping(String cause) {
        if (referenceIssue != null) {
            LoggerFactory.getLogger("Atelier").warn("Action {} stopped: {}", id, cause);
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
        if (finished() || phase == Phase.STOPPING) {
            throw new IllegalStateException("The action is no longer accepting changes");
        }
        if (!tail.isEmpty() || !links.isEmpty()
                || BlockLinks.partner(BlockPos.ZERO, material.image().state()) != null) {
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
                undispatchedPlacements -= updated;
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

    void prepareOrder() {
        if (edits instanceof EditPages pages) {
            if (!pages.linked().isEmpty()) {
                // Keep section-local order for ordinary edits. Move linked cells into the
                // dispatch tail so no ordinary section write can split a group.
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
            // Undo may deliberately run backwards. Group chunks without reordering their receipts.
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

    void receiveLinked(List<Edit> part, CompletableFuture<NativeBatch.Result> result) {
        links.remove();
        for (var edit : part) {
            if (!edit.target().state().isAir()) {
                undispatchedPlacements--;
            }
        }

        dispatched += part.size();
        ordinary = dispatched;
        inFlight = result;
    }

    public void tick(ServerLevel level, ServerPlayer player) {
        tick(level, player, pace);
    }

    public int dispatched() {
        return dispatched;
    }

    void tick(ServerLevel level, ServerPlayer player, int allowance) {
        collectAt(level.getGameTime());
        if (finished() || phase == Phase.PREVIEW || inFlight != null || level.getGameTime() < earliestTick
                || allowance <= 0) {
            return;
        }
        if (player == null || WorkOrigin.level(player) != level || !player.getUUID().equals(owner)
                || !NativeBatch.canBuild(player) || !toolsAllowed(player)) {
            stop("Owner left the world or lost permission");
            return;
        }

        var failure = dependencyFailure(level);
        if (failure != null) {
            stop(failure);
            return;
        }

        if (beforeRestore != null) {
            if (!beforeRestore.getAsBoolean()) {
                stop("Rewind preflight changed before dispatch");
                return;
            }

            beforeRestore = null;
            releaseRestore();
        }
        phase = Phase.RUNNING;
        if (dispatched < edits().size()) {
            if (dispatched == ordinary) {
                links.getFirst().dispatch(level, player, this);
                collectAt(level.getGameTime());
                return;
            }

            int capacity = Math.min(Math.min(allowance, pace), ordinary - dispatched);
            var batch = new ArrayList<Edit>(capacity);
            var columns = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
            while (batch.size() < capacity) {
                var edit = edits.get(dispatched);
                // Keep the native transaction local while coalescing small adjacent sections.
                if (columns.add(ChunkPos.asLong(edit.pos())) && columns.size() > 8) {
                    break;
                }
                batch.add(edit);
                if (!edit.target().state().isAir()) {
                    undispatchedPlacements--;
                }

                dispatched++;
            }
            inFlight = NativeBatch.submit(player, batch, () -> canWriteBatch(level),
                    approvedReferences == null ? null : this::verified, restoreGuard != null);
        }

        collectAt(level.getGameTime());
    }

    private void collectAt(long tick) {
        int previous = processed;
        collect();
        if (previous != processed) {
            earliestTick = tick + interval;
        }
    }

    private final EnumSet<AxiomTool> instruments = EnumSet.noneOf(AxiomTool.class);
    private boolean scratchAccess;

    public void requireScratch() {
        scratchAccess = true;
    }

    private Predicate<ServerPlayer> nbtAccess;

    public boolean requiresNbt() {
        return nbtAccess != null;
    }

    public void requireNbt(Predicate<ServerPlayer> allowed) {
        nbtAccess = allowed;
    }

    private Structures.ImportAccess importAccess = Structures.ImportAccess.NONE;

    public void requireImport(Structures.ImportAccess access) {
        importAccess = access;
    }

    public void instruments(Set<AxiomTool> required) {
        instruments.addAll(required);
    }

    record Requirements(boolean scratch, Predicate<ServerPlayer> nbt, Structures.ImportAccess imported,
            Set<AxiomTool> tools) {

        private static final Requirements NONE = new Requirements(false, null, Structures.ImportAccess.NONE, Set.of());

        Requirements plus(Requirements other) {
            var combined = EnumSet.noneOf(AxiomTool.class);
            combined.addAll(tools);
            combined.addAll(other.tools);
            var access = imported == Structures.ImportAccess.NONE || other.imported == Structures.ImportAccess.CONTENTS
                    ? other.imported
                    : imported;
            return new Requirements(scratch || other.scratch, nbt != null ? nbt : other.nbt, access,
                    Set.copyOf(combined));
        }

        void check(ServerPlayer player) {
            if (nbt != null && !nbt.test(player)) {
                throw new IllegalStateException("NBT editing disabled or permission revoked");
            }
            if (scratch && !ScratchSpace.canUse(player)) {
                throw new IllegalStateException("Scratch access revoked");
            }
            imported.require(player);
            tools.forEach(tool -> tool.require(player));
        }
    }

    private Requirements reverse = Requirements.NONE;

    Requirements requirements() {
        return new Requirements(scratchAccess, nbtAccess, importAccess, Set.copyOf(instruments));
    }

    Requirements reverseRequirements() {
        return reverse;
    }

    private void apply(Requirements requirements) {
        scratchAccess = requirements.scratch();
        nbtAccess = requirements.nbt();
        requireImport(requirements.imported());
        instruments(requirements.tools());
    }

    public void checkReverse(ServerPlayer player) {
        reverse.check(player);
    }

    // Reversing an undo or a compensation can recreate a restricted import just like a redo.
    public void reverseOf(BuildAction source) {
        apply(requirements().plus(source.reverse));
        reverse = reverse.plus(source.requirements());
    }

    // A recovered action is a receipt. There is deliberately no path from this method to the queue.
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
        skipped = HistoryExceptions.pack(rejected, storage);
        for (var rejectedEdit : conflicts) {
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
        undispatchedPlacements = 0;
    }

    void restoreChange(Change change) {
        changes.add(change);
        bounds = bounds == null ? BlockBox.of(change.pos()) : bounds.include(change.pos());
    }

    public void checkNbt(ServerPlayer player) {
        if (nbtAccess != null && !nbtAccess.test(player)) {
            throw new IllegalStateException("NBT editing disabled or permission revoked");
        }
    }

    public void checkInstruments(ServerPlayer player) {
        checkNbt(player);
        if (scratchAccess && !ScratchSpace.canUse(player)) {
            throw new IllegalStateException("Scratch access revoked");
        }

        importAccess.require(player);
        instruments.forEach(t -> t.require(player));
    }

    private boolean toolsAllowed(ServerPlayer player) {
        return player != null && (!scratchAccess || ScratchSpace.canUse(player))
                && (nbtAccess == null || nbtAccess.test(player)) && importAccess.allowed(player)
                && instruments.stream().allMatch(t -> t.allowed(player));
    }

    boolean canWriteBatch(ServerLevel level) {
        if (phase != Phase.RUNNING) {
            return false;
        }
        if ((scratchAccess || nbtAccess != null || !instruments.isEmpty()
                || importAccess != Structures.ImportAccess.NONE)
                && !toolsAllowed(level.getServer().getPlayerList().getPlayer(owner))) {
            markStopping("Tool or import permission revoked");
            return false;
        }
        if (restoreGuard != null && !restoreGuard.getAsBoolean()) {
            markStopping("Rewind access changed");
            return false;
        }

        var failure = dependencyFailure(level);
        if (failure != null) {
            // The native guard can run before submit returns its receipt.
            markStopping(failure);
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

    private String dependencyFailure(ServerLevel level) {
        referenceIssue = null;
        for (var entry : dependencies.entrySet()) {
            var pos = entry.getKey();
            var chunk = level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
            if (chunk == null) {
                if (!staged()) {
                    referenceIssue = new ReferenceIssue(pos, true);
                }

                return "A reference point at " + pos.toShortString() + " is unknown because its chunk is unloaded. "
                        + "Read that point again before replanning or split the action into smaller parts.";
            }
            var expected = approvedReferences == null ? entry.getValue() : approvedReferences.get(pos);
            if (!expected.equals(ObservedBlock.read(chunk, pos))) {
                if (!staged()) {
                    referenceIssue = new ReferenceIssue(pos, false);
                }

                return "A reference point changed at " + pos.toShortString()
                        + ". Read that point again before replanning.";
            }
        }
        return null;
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
            for (var change : result.changes()) {
                changes.add(change);
                support.record(change, changes.size() - 1);
            }

            skipped.putAll(result.skipped());
            if (restoreGuard != null && !skipped.isEmpty()) {
                markStopping("Rewind interrupted by a change");
            }
            processed = dispatched;
            inFlight = null;
        }

        if (phase == Phase.STOPPING) {
            phase = Phase.STOPPED;
        } else if (phase == Phase.RUNNING && processed == edits().size()) {
            phase = skipped.isEmpty() ? Phase.COMPLETE : Phase.CONFLICT;
        }

        if (finished()) {
            archive();
            links.clear();
            beforeRestore = null;
            releaseRestore();
            restoreGuard = null;
            // Release observation images, but keep exact dependency positions for later privacy checks.
            if (!dependencies.isEmpty()) {
                if (archivedDependencies == null) {
                    archivedDependencies = new SectionCells();
                }
                archivedDependencies.addAll(dependencies.keySet());
            }
            dependencies = Map.of();
            approvedReferences = null;
            displayOutline = null;
        }
    }
}
