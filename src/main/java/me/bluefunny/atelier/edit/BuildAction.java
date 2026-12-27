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

    public boolean reconnect(Map<BlockPos, Edit> updates) {
        if (updates.isEmpty() || !staged() || phase != Phase.PREVIEW) {
            return false;
        }
        if (edits instanceof EditPages pages) {
            if (updates.keySet().stream().noneMatch(pos -> pages.find(pos) != null)) {
                return false;
            }

            replace(pages.rewrite(e -> updates.getOrDefault(e.pos(), e), updates.keySet(), false));
            return true;
        }
        boolean changed = false;
        for (int i = 0; i < edits.size(); i++) {
            var next = updates.get(edits.get(i).pos());
            if (next != null) {
                edits.set(i, next);
                changed = true;
            }
        }

        if (changed) {
            snapshot = null;
        }
        return changed;
    }

    public boolean supersede(Set<BlockPos> positions) {
        if (!staged() || phase != Phase.PREVIEW || positions.isEmpty()) {
            return false;
        }
        if (edits instanceof EditPages pages) {
            if (positions instanceof SectionCells bits
                    ? !bits.intersects(pages)
                    : positions.stream().noneMatch(pages::containsCell)) {
                return false;
            }

            replace(pages.rewrite(e -> positions.contains(e.pos()) ? null : e, positions, true));
            return true;
        }
        if (!edits.removeIf(e -> positions.contains(e.pos()))) {
            return false;
        }

        refreshBounds();
        return true;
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

    public void applyProtections(List<BuildAction> original) {
        for (var source : original) {
            instruments.addAll(source.instruments);
            scratchAccess |= source.scratchAccess;
            if (source.nbtAccess != null) {
                requireNbt(source.nbtAccess);
            }

            if (source.importAccess == Structures.ImportAccess.CONTENTS
                    || importAccess == Structures.ImportAccess.NONE) {
                importAccess = source.importAccess;
            }
        }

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

    public boolean references(List<BlockBox> areas) {
        Predicate<BlockPos> denied = pos -> areas.stream().anyMatch(area -> area.contains(pos));
        if (dependencies.keySet().stream().anyMatch(denied)) {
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

    public void rebase(Map<BlockPos, ObservedBlock> changes) {
        UnaryOperator<Edit> patch = e -> changes.containsKey(e.pos())
                ? new Edit(e.pos(), changes.get(e.pos()), e.onlyBiome()
                        ? changes.get(e.pos()).image().withBiome(e.target().biome())
                        : e.target(), e.support(), e.pinned())
                : e;
        if (edits instanceof EditPages pages) {
            replace(pages.rewrite(patch, changes.keySet(), false));
        } else {
            edits.replaceAll(patch);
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
        this.excluded = Collections.unmodifiableMap(draft.excluded());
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
        if (player == null || player.level() != level || !player.getUUID().equals(owner)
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
            dependencies = Map.of();
            approvedReferences = null;
            displayOutline = null;
        }
    }
}
