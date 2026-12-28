package me.bluefunny.atelier.server;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.SectionPos;
import net.minecraft.core.UUIDUtil;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.ExtraCodecs;
import net.minecraft.util.datafix.DataFixTypes;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.saveddata.SavedData;

import it.unimi.dsi.fastutil.longs.Long2LongMap;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.shorts.Short2LongOpenHashMap;

import me.bluefunny.atelier.edit.BlockRevisions;
import me.bluefunny.atelier.edit.NativeBatch;
import me.bluefunny.atelier.edit.PlayerEdit;
import me.bluefunny.atelier.edit.SectionCells;
import me.bluefunny.atelier.survey.WorldSurvey;

/** Compact ownership masks survive world reloads without persisting undo images or container contents. */
final class SiteMarks extends SavedData {
    record Scope(UUID player, String project) {
    }

    record OwnershipKey(Scope owner, String name) {
        private static final String PROTECTION_PREFIX = "protect/";

        static OwnershipKey protection(Scope owner, String name) {
            return new OwnershipKey(owner, PROTECTION_PREFIX + name);
        }

        boolean isProtection() {
            return name.startsWith(PROTECTION_PREFIX);
        }
    }

    record ReviewKey(Scope owner, String name) {
        boolean camera() {
            return name.startsWith("camera/");
        }
    }

    private static final class ReviewWatch {
        private final ReviewKey key;
        private final ProjectBook.ReviewArea area;
        private boolean pending;
        private boolean reported;

        private ReviewWatch(ReviewKey key, ProjectBook.ReviewArea area, boolean pending) {
            this.key = key;
            this.area = area;
            this.pending = pending;
        }

        private ReviewWatch(UUID player, String project, String name, ProjectBook.ReviewArea area, boolean pending) {
            this(new ReviewKey(new Scope(player, project), name), area, pending);
        }

        private static final Codec<ReviewWatch> CODEC = RecordCodecBuilder.create(instance -> instance.group(
                UUIDUtil.CODEC.fieldOf("player").forGetter(watch -> watch.key.owner().player()),
                Codec.STRING.fieldOf("project").forGetter(watch -> watch.key.owner().project()),
                Codec.STRING.fieldOf("name").forGetter(watch -> watch.key.name()),
                ProjectBook.ReviewArea.CODEC.fieldOf("area").forGetter(watch -> watch.area),
                Codec.BOOL.optionalFieldOf("pending", false).forGetter(watch -> watch.pending))
                .apply(instance, ReviewWatch::new));
    }

    private record UnloadedSection(int index, Short2LongOpenHashMap revisions, UnloadedSection next) {
    }

    private record OwnershipArea(OwnershipKey key, BlockBox bounds) {
        private OwnershipArea(UUID player, String project, String name, BlockPos min, BlockPos max) {
            this(new OwnershipKey(new Scope(player, project), name), BlockBox.of(min, max));
        }

        static final Codec<OwnershipArea> CODEC = RecordCodecBuilder.create(instance -> instance.group(
                UUIDUtil.CODEC.fieldOf("player").forGetter(area -> area.key().owner().player()),
                Codec.STRING.fieldOf("project").forGetter(area -> area.key().owner().project()),
                Codec.STRING.fieldOf("name").forGetter(area -> area.key().name()),
                BlockPos.CODEC.fieldOf("min").forGetter(area -> area.bounds().min()),
                BlockPos.CODEC.fieldOf("max").forGetter(area -> area.bounds().max()))
                .apply(instance, OwnershipArea::new));
    }

    // Project membership can change as roots move. A world edit belongs to a cell and an observing
    // player. Keep project-specific keys on named watches, never on the underlying change ledger.
    private record Layer(long section, UUID player, BitSet watched, BitSet changed,
            Map<String, BitSet> authors,
            BitSet surveyed, BitSet unread) {
        Layer {
            authors = new HashMap<>(authors);
            surveyed = (BitSet) surveyed.clone();
            unread = (BitSet) unread.clone();
        }

        // Older saves can contain one layer per project. Preserve all unread cells and never
        // invent a latest author when overlapping historical watches disagree.
        Layer merge(Layer other) {
            watched.or(other.watched);
            surveyed.or(other.surveyed);
            unread.or(other.unread);
            var overlap = (BitSet) changed.clone();
            overlap.and(other.changed);
            for (var entry : authors.entrySet()) {
                var ambiguous = (BitSet) overlap.clone();
                var same = other.authors.get(entry.getKey());
                if (same != null) {
                    ambiguous.andNot(same);
                }

                entry.getValue().andNot(ambiguous);
            }
            other.authors.forEach((name, bits) -> {
                var unique = (BitSet) bits.clone();
                unique.andNot(overlap);
                authors.computeIfAbsent(name, ignored -> new BitSet()).or(unique);
            });
            changed.or(other.changed);
            return this;
        }

        void edited(int cell, UUID player) {
            changed.set(cell);
            authors.values().forEach(bits -> bits.clear(cell));
            authors.computeIfAbsent(player.toString(), id -> new BitSet()).set(cell);
        }

        void clearEdit(int cell) {
            changed.clear(cell);
            authors.values().forEach(bits -> bits.clear(cell));
        }

        static final Codec<Layer> CODEC = RecordCodecBuilder.create(instance -> instance.group(
                Codec.LONG.fieldOf("section").forGetter(Layer::section),
                UUIDUtil.CODEC.fieldOf("player").forGetter(Layer::player),
                ExtraCodecs.BIT_SET.fieldOf("watched").forGetter(Layer::watched),
                ExtraCodecs.BIT_SET.fieldOf("changed").forGetter(Layer::changed),
                Codec.unboundedMap(Codec.STRING, ExtraCodecs.BIT_SET).optionalFieldOf("authors", Map.of())
                        .forGetter(Layer::authors),
                ExtraCodecs.BIT_SET.optionalFieldOf("surveyed", new BitSet()).forGetter(Layer::surveyed),
                ExtraCodecs.BIT_SET.optionalFieldOf("unread", new BitSet()).forGetter(Layer::unread))
                .apply(instance, Layer::new));
    }

    static final Codec<SiteMarks> CODEC = RecordCodecBuilder.create(instance -> instance.group(
            Layer.CODEC.listOf().fieldOf("layers").forGetter(SiteMarks::savedLayers),
            // Reuse the existing saved range list for protection watches as well as tasks.
            OwnershipArea.CODEC.listOf().optionalFieldOf("tasks", List.of())
                    .forGetter(marks -> List.copyOf(marks.ownershipAreas.values())),
            ReviewWatch.CODEC.listOf().optionalFieldOf("reviews", List.of())
                    .forGetter(marks -> List.copyOf(marks.reviews.values())),
            UndoRevisions.CODEC.optionalFieldOf("undo").forGetter(marks -> marks.undo.through() == 0
                    ? java.util.Optional.empty()
                    : java.util.Optional.of(marks.undo)))
            .apply(instance, SiteMarks::new));
    private static final WorldData<SiteMarks> DATA = new WorldData<>(new WorldData.Type<>("atelier_sites",
            () -> new SiteMarks(List.of(), List.of(), List.of()), CODEC, DataFixTypes.SAVED_DATA_COMMAND_STORAGE));

    private final Long2ObjectOpenHashMap<Map<UUID, Layer>> sections = new Long2ObjectOpenHashMap<>();
    private final Map<OwnershipKey, OwnershipArea> ownershipAreas = new HashMap<>();
    private final Map<ReviewKey, ReviewWatch> reviews = new HashMap<>();
    private final Long2ObjectOpenHashMap<LevelChunk> loadedChunks = new Long2ObjectOpenHashMap<>();
    // Live history can outlast a chunk instance. Keep only its allocated revisions until reload.
    private final Long2ObjectOpenHashMap<UnloadedSection> unloadedRevisions = new Long2ObjectOpenHashMap<>();

    private final UndoRevisions undo;

    private SiteMarks(List<Layer> saved, List<OwnershipArea> savedAreas, List<ReviewWatch> savedReviews) {
        this(saved, savedAreas, savedReviews, java.util.Optional.empty());
    }

    private SiteMarks(List<Layer> saved, List<OwnershipArea> savedAreas, List<ReviewWatch> savedReviews,
            java.util.Optional<UndoRevisions> revisions) {
        undo = revisions.orElseGet(UndoRevisions::new);
        for (var layer : saved) {
            sections.computeIfAbsent(layer.section(), key -> new HashMap<>())
                    .merge(layer.player(), layer, Layer::merge);
        }

        for (var area : savedAreas) {
            ownershipAreas.put(area.key(), area);
        }
        for (var watch : savedReviews) {
            reviews.put(watch.key, watch);
        }
    }

    private List<Layer> savedLayers() {
        var saved = new ArrayList<Layer>();
        for (var owners : sections.values()) {
            for (var layer : owners.values()) {
                if (!layer.watched().isEmpty() || !layer.surveyed().isEmpty() || !layer.changed().isEmpty()) {
                    saved.add(layer);
                }
            }
        }

        // A save can precede the next cleanup tick. These layers are already encoded in the same
        // form as the ledger. The loader unions overlapping rows without persisting reader grants.
        for (var receipt : receipts) {
            saved.addAll(receipt.layers().values());
        }
        return saved;
    }

    static SiteMarks get(ServerLevel level) {
        return DATA.get(level.getDataStorage());
    }

    static void loaded(ServerLevel level, LevelChunk chunk) {
        if (ScratchSpace.temporary(level)) {
            return;
        }
        var marks = get(level);
        long key = chunk.getPos().toLong();
        marks.loadedChunks.put(key, chunk);

        for (var saved = marks.unloadedRevisions.remove(key); saved != null; saved = saved.next()) {
            var section = (BlockRevisions) chunk.getSection(saved.index());
            section.atelier$restoreRevisions(saved.revisions());
        }
        if (marks.undo.through() != 0) {
            for (int index = 0; index < chunk.getSectionsCount(); index++) {
                var section = SectionPos.of(chunk.getPos(), chunk.getSectionYFromSectionIndex(index));
                marks.undo.restore(section.asLong(), (BlockRevisions) chunk.getSection(index));
            }
        }
        if (!marks.sections.isEmpty() || !marks.ownershipAreas.isEmpty() || !marks.reviews.isEmpty()
                || !marks.inspections.isEmpty() || !marks.receipts.isEmpty()) {
            marks.listen(chunk);
        }
    }

    static void unloaded(ServerLevel level, LevelChunk chunk) {
        if (ScratchSpace.temporary(level)) {
            return;
        }
        var marks = get(level);
        long key = chunk.getPos().toLong();
        boolean current = marks.loadedChunks.remove(key, chunk);
        UnloadedSection saved = null;

        for (int i = 0; i < chunk.getSectionsCount(); i++) {
            var section = (BlockRevisions) chunk.getSection(i);
            var revisions = section.atelier$detachRevisions();
            if (current && revisions != null) {
                saved = new UnloadedSection(i, revisions, saved);
            }
        }

        if (saved != null) {
            marks.unloadedRevisions.put(key, saved);
        }
    }

    void task(Scope owner, String name, BlockBox bounds) {
        watchOwnership(new OwnershipKey(owner, name), bounds);
    }

    void protection(Scope owner, String name, BlockBox bounds) {
        watchOwnership(OwnershipKey.protection(owner, name), bounds);
    }

    void restoreProtections(UUID owner, Map<OwnershipKey, BlockBox> areas) {
        var removed = ownershipAreas.keySet().stream()
                .filter(key -> key.isProtection() && key.owner().player().equals(owner) && !areas.containsKey(key))
                .toList();
        removed.forEach(key -> watchOwnership(key, null));
        areas.forEach(this::watchOwnership);
    }

    private void watchOwnership(OwnershipKey key, BlockBox bounds) {
        var updated = bounds == null ? null : new OwnershipArea(key, bounds);
        var previous = updated == null ? ownershipAreas.remove(key) : ownershipAreas.put(key, updated);
        if (Objects.equals(previous, updated)) {
            return;
        }
        // Removing a watch only affects future edits; recorded ownership remains in the layer.
        refresh(previous == null ? null : previous.bounds(), bounds);
    }

    void restoreReviews(ServerLevel level, UUID owner, Map<ReviewKey, ProjectBook.ReviewArea> areas) {
        var removed = reviews.keySet().stream()
                .filter(key -> key.owner().player().equals(owner) && !areas.containsKey(key)).toList();
        removed.forEach(key -> watchReview(level, key, null));
        areas.forEach((key, area) -> {
            var previous = reviews.get(key);
            if (previous == null || !previous.area.equals(area) || !validReview(level, area.bounds())) {
                watchReview(level, key, area);
            }
        });
    }

    boolean watchReview(ServerLevel level, ReviewKey key, ProjectBook.ReviewArea area) {
        boolean valid = area == null || validReview(level, area.bounds());
        if (!valid) {
            area = null;
        }

        var previous = reviews.get(key);
        if (Objects.equals(previous == null ? null : previous.area, area)) {
            ackReview(key);
            return valid;
        }

        if (area == null) {
            reviews.remove(key);
        } else {
            reviews.put(key, new ReviewWatch(key, area, false));
        }

        refresh(previous == null ? null : previous.area.bounds(), area == null ? null : area.bounds());
        return valid;
    }

    void ackReview(ReviewKey key) {
        var watch = reviews.get(key);
        if (watch != null && watch.pending) {
            watch.pending = false;
            watch.reported = false;
            setDirty();
        }
    }

    static boolean validReview(ServerLevel level, BlockBox box) {
        return level.isInWorldBounds(box.min()) && level.isInWorldBounds(box.max());
    }

    private void refresh(BlockBox previous, BlockBox current) {
        setDirty();
        for (var chunk : loadedChunks.values()) {
            var pos = chunk.getPos();
            if ((previous != null && intersects(previous, pos)) || (current != null && intersects(current, pos))) {
                listen(chunk);
            }
        }
    }

    private static boolean intersects(BlockBox bounds, ChunkPos chunk) {
        return chunk.x >= (bounds.min().getX() >> 4) && chunk.x <= (bounds.max().getX() >> 4)
                && chunk.z >= (bounds.min().getZ() >> 4) && chunk.z <= (bounds.max().getZ() >> 4);
    }

    private List<OwnershipArea> ownershipAreasIn(ChunkPos pos) {
        return ownershipAreas.values().stream().filter(area -> intersects(area.bounds(), pos)).toList();
    }

    private void listen(LevelChunk chunk) {
        var nearbyAreas = ownershipAreasIn(chunk.getPos());
        var nearbyReviews = reviewsIn(chunk.getPos());
        for (int i = 0; i < chunk.getSectionsCount(); i++) {
            listen(chunk, i, nearbyAreas, nearbyReviews);
        }
    }

    private List<ReviewWatch> reviewsIn(ChunkPos pos) {
        return reviews.values().stream().filter(watch -> intersects(watch.area.bounds(), pos)).toList();
    }

    private static boolean inSection(BlockBox bounds, int y) {
        return y >= (bounds.min().getY() >> 4) && y <= (bounds.max().getY() >> 4);
    }

    private void listen(LevelChunk chunk, int index, List<OwnershipArea> nearbyAreas, List<ReviewWatch> nearbyReviews) {
        var section = (BlockRevisions) chunk.getSection(index);
        int y = chunk.getSectionYFromSectionIndex(index);
        var sectionPos = SectionPos.of(chunk.getPos(), y);
        Map<UUID, List<BlockBox>> areasByOwner = nearbyAreas.isEmpty() ? Map.of() : new HashMap<>();
        for (var area : nearbyAreas) {
            var bounds = area.bounds();
            if (inSection(bounds, y)) {
                areasByOwner.computeIfAbsent(area.key().owner().player(), key -> new ArrayList<>()).add(bounds);
            }
        }

        var sectionReviews = nearbyReviews.isEmpty()
                ? List.<ReviewWatch>of()
                : nearbyReviews.stream().filter(watch -> inSection(watch.area.bounds(), y)).toList();
        long key = sectionPos.asLong();
        if (areasByOwner.isEmpty() && sectionReviews.isEmpty() && !sections.containsKey(key)
                && inspections.stream().noneMatch(inspection -> inspection.sources.containsKey(key))
                && receipts.stream().noneMatch(receipt -> receipt.layers().containsKey(key))) {
            section.atelier$observe(null);
            return;
        }

        section.atelier$observe((cell, stateChanged) -> {
            publish(key);
            // Invalidate even if the same state or container contents are put back later.
            if (undo.invalidate(key, cell)) {
                setDirty();
            }
            var at = sectionPos.relativeToBlockPos((short) cell);
            if (!inspections.isEmpty()) {
                for (var observation : inspections) {
                    if (observation.read.contains(at)) {
                        observation.changed.add(at);
                    }
                }
            }

            for (var watch : sectionReviews) {
                // Camera snapshots contain block states only.
                if (!watch.pending && (stateChanged || !watch.key.camera()) && watch.area.contains(at)) {
                    watch.pending = true;
                    setDirty();
                }
            }

            var author = PlayerEdit.author(at);
            var owners = sections.get(key);
            if (owners != null) {
                for (var entry : owners.entrySet()) {
                    boolean inOwnershipArea = author != null && contains(areasByOwner.get(entry.getKey()), at);
                    recordChange(entry.getValue(), cell, author, inOwnershipArea);
                }
            }

            if (author != null) {
                for (var entry : areasByOwner.entrySet()) {
                    if ((owners == null || !owners.containsKey(entry.getKey())) && contains(entry.getValue(), at)) {
                        recordChange(layer(entry.getKey(), key), cell, author, true);
                    }
                }
            }
        });
    }

    private static boolean contains(List<BlockBox> boxes, BlockPos at) {
        return boxes != null && boxes.stream().anyMatch(box -> box.contains(at));
    }

    private final List<Inspection> inspections = new ArrayList<>();
    private final ArrayDeque<Iterator<Long2LongMap.Entry>> releases = new ArrayDeque<>();
    private final List<Receipt> receipts = new ArrayList<>();

    private record Receipt(String reader, Long2ObjectOpenHashMap<Layer> layers) {
    }

    // A complete measurement becomes visible at once. Only the touched section needs to be
    // merged before a mutation or a stale check. A new section can adopt its prepared layer.
    private void publish(long key) {
        if (receipts.isEmpty()) {
            return;
        }

        receipts.removeIf(receipt -> {
            var added = receipt.layers().remove(key);
            if (added != null) {
                var owners = sections.computeIfAbsent(key, ignored -> new HashMap<>());
                var previous = owners.putIfAbsent(added.player(), added);
                if (previous != null) {
                    previous.watched().or(added.watched());
                    if (!added.surveyed().isEmpty()) {
                        observe(previous, receipt.reader(), added.surveyed());
                    }
                }
            }
            return receipt.layers().isEmpty();
        });
    }

    private void releaseSection() {
        var cursor = releases.getFirst();
        var entry = cursor.next();
        long key = entry.getLongKey();
        publish(key);
        var chunk = loadedChunks.get(entry.getLongValue());
        if (chunk != null && !sections.containsKey(key)) {
            var column = chunk.getPos();
            int index = chunk.getSectionIndex(SectionPos.of(key).minBlockY());
            listen(chunk, index, ownershipAreasIn(column), reviewsIn(column));
        }
        if (!cursor.hasNext()) {
            releases.removeFirst();
        }
    }

    void maintain() {
        long end = System.nanoTime() + 500_000L;
        while (!releases.isEmpty()) {
            releaseSection();
            if (System.nanoTime() >= end) {
                break;
            }
        }
    }

    /** Changes made between two pages invalidate the earlier observation, including ABA changes. */
    final class Inspection implements AutoCloseable {
        final SectionCells read = new SectionCells();
        final SectionCells changed = new SectionCells();

        private final Long2LongOpenHashMap sources = new Long2LongOpenHashMap();
        private boolean closed;

        Inspection() {
            inspections.add(this);
        }

        // Source pages need change detection without granting a read receipt or permanent ownership.
        void source(LevelChunk chunk, BlockPos pos) {
            if (closed) {
                throw new IllegalStateException("The source inspection was cancelled");
            }
            if (!read.add(pos)) {
                return;
            }

            track(chunk, SectionPos.asLong(pos), pos.getY());
        }

        private void track(LevelChunk chunk, long section, int y) {
            if (closed) {
                throw new IllegalStateException("The source inspection was cancelled");
            }
            if (sources.containsKey(section)) {
                return;
            }
            if (sources.size() >= 65_536) {
                throw new IllegalArgumentException("Too many source sections to monitor together. "
                        + "Dropping earlier pages would allow a mixed snapshot after a block change.");
            }

            // Charge cleanup to admission as well as idle ticks. Each new source pays for one
            // retired section, so a stream of short surveys cannot accumulate an unbounded queue.
            if (!releases.isEmpty()) {
                releaseSection();
            }
            var column = chunk.getPos();
            sources.put(section, column.toLong());
            if (!sections.containsKey(section)) {
                listen(chunk, chunk.getSectionIndex(y), ownershipAreasIn(column), reviewsIn(column));
            }
        }

        @Override
        public void close() {
            if (closed) {
                return;
            }
            closed = true;
            inspections.remove(this);
            if (!sources.isEmpty()) {
                releases.addLast(sources.long2LongEntrySet().iterator());
            }
        }
    }

    private final Map<Layer, Map<String, BitSet>> readers = new IdentityHashMap<>();

    private void recordChange(Layer layer, int cell, UUID author, boolean inOwnershipArea) {
        var seen = readers.get(layer);
        if (seen != null) {
            seen.values().forEach(bits -> bits.clear(cell));
        }

        boolean hasBaseline = layer.watched().get(cell) || layer.surveyed().get(cell);
        if (hasBaseline && !layer.unread().get(cell)) {
            layer.unread().set(cell);
            setDirty();
        }

        if (author != null && (hasBaseline || inOwnershipArea || layer.changed().get(cell))) {
            layer.edited(cell, author);
            setDirty();
        }
    }

    private Layer layer(Scope owner, LevelChunk chunk, BlockPos pos) {
        long key = SectionPos.asLong(pos);
        publish(key);
        boolean listen = !sections.containsKey(key);
        var layer = layer(owner.player(), key);
        if (listen) {
            var chunkPos = chunk.getPos();
            listen(chunk, chunk.getSectionIndex(pos.getY()), ownershipAreasIn(chunkPos), reviewsIn(chunkPos));
        }

        return layer;
    }

    private Layer layer(UUID owner, long section) {
        return sections.computeIfAbsent(section, key -> new HashMap<>()).computeIfAbsent(owner,
                id -> new Layer(section, id, new BitSet(), new BitSet(), Map.of(),
                        new BitSet(), new BitSet()));
    }

    void watch(Scope owner, LevelChunk chunk, BlockPos pos) {
        var watched = layer(owner, chunk, pos).watched();
        int index = SectionPos.sectionRelativePos(pos);
        if (!watched.get(index)) {
            watched.set(index);
            setDirty();
        }
    }

    void watch(Scope owner, LevelChunk chunk, long section, BitSet cells) {
        var pos = SectionPos.of(section).relativeToBlockPos((short) cells.nextSetBit(0));
        var watched = layer(owner, chunk, pos).watched();
        int previous = watched.cardinality();
        watched.or(cells);
        if (watched.cardinality() != previous) {
            setDirty();
        }
    }

    // Preparing a plan can span several ticks. Its temporary listener detects changes immediately,
    // but only the accepted action may establish a baseline for future manual edits.
    final class Proposal implements AutoCloseable {
        private final Inspection inspection = new Inspection();
        private final Receipt staged = new Receipt("", new Long2ObjectOpenHashMap<>());
        private final Scope owner;
        final SectionCells observed = inspection.read;

        Proposal(Scope owner) {
            this.owner = owner;
        }

        void watch(LevelChunk chunk, long section, BitSet cells) {
            inspection.track(chunk, section, SectionPos.of(section).minBlockY());
            observed.add(section, cells);
            stage(section, cells);
        }

        void watch(LevelChunk chunk, BlockPos pos) {
            inspection.source(chunk, pos);
            staged(SectionPos.asLong(pos)).watched().set(SectionPos.sectionRelativePos(pos));
        }

        private Layer staged(long section) {
            return staged.layers().computeIfAbsent(section, key -> new Layer(key, owner.player(),
                    new BitSet(), new BitSet(), Map.of(), new BitSet(), new BitSet()));
        }

        void stage(long section, BitSet cells) {
            staged(section).watched().or(cells);
        }

        boolean changed() {
            return !inspection.changed.isEmpty();
        }

        void accept() {
            if (inspection.closed || changed()) {
                throw new IllegalStateException("Plan observations are no longer current");
            }
            if (!staged.layers().isEmpty()) {
                receipts.add(staged);
                setDirty();
            }
            close();
        }

        @Override
        public void close() {
            inspection.close();
        }
    }

    SectionCells stale(Scope owner, String reader,
            SectionCells cells) {
        var changed = new SectionCells();
        cells.sections((id, mask) -> {
            publish(id);
            var owners = sections.get(id.longValue());
            var layer = owners == null ? null : owners.get(owner.player());
            if (layer == null || !layer.unread().intersects(mask) && !layer.changed().intersects(mask)) {
                return;
            }

            var dirty = (BitSet) layer.unread().clone();
            dirty.or(layer.changed());
            dirty.and(mask);
            var byReader = readers.get(layer);
            if (byReader != null && byReader.containsKey(reader)) {
                dirty.andNot(byReader.get(reader));
            }

            if (!dirty.isEmpty()) {
                changed.add(id, dirty);
            }
        });
        return changed;
    }

    // Read receipts do not erase attribution.
    void observe(Scope owner, String reader, WorldSurvey view, Long2ObjectMap<BitSet> cells) {
        for (var entry : cells.long2ObjectEntrySet()) {
            var known = entry.getValue();
            var section = SectionPos.of(entry.getLongKey());
            var pos = section.relativeToBlockPos((short) known.nextSetBit(0));
            observe(layer(owner, view.chunk(pos), pos), reader, known);
        }
    }

    CompletableFuture<Void> observe(Scope owner, String reader, Inspection inspection,
            List<SectionCells> measured, WorkSlices slices, BooleanSupplier cancelled) {
        var pending = new Receipt(reader, new Long2ObjectOpenHashMap<>());
        var pages = new ArrayDeque<>(measured);
        return slices.run(() -> {
            if (inspection.closed || !inspection.changed.isEmpty() || cancelled.getAsBoolean()) {
                throw new IllegalStateException("Survey changed before its read receipt was complete");
            }

            long end = System.nanoTime() + 500_000L;
            while (!pages.isEmpty()) {
                var cells = pages.getFirst();
                if (cells.isEmpty()) {
                    pages.removeFirst();
                    continue;
                }

                cells.drainSection((key, bits) -> {
                    var layer = pending.layers().get(key.longValue());
                    if (layer == null) {
                        layer = new Layer(key, owner.player(), new BitSet(), new BitSet(), Map.of(), bits,
                                new BitSet());
                        pending.layers().put(key.longValue(), layer);
                    } else {
                        layer.surveyed().or(bits);
                    }
                });
                if (System.nanoTime() >= end) {
                    break;
                }
            }
            return CompletableFuture.completedFuture(!pages.isEmpty());
        }, () -> {
            if (!pending.layers().isEmpty()) {
                receipts.add(pending);
                setDirty();
            }
            return null;
        });
    }

    private void observe(Layer layer, String reader, BitSet known) {
        int prior = layer.surveyed().cardinality();
        layer.surveyed().or(known);
        if (layer.surveyed().cardinality() != prior) {
            setDirty();
        }

        var dirty = (BitSet) layer.unread().clone();
        dirty.or(layer.changed());
        dirty.and(known);
        if (!dirty.isEmpty()) {
            acknowledged(layer, reader).or(dirty);
        }
    }

    String author(Scope owner, BlockPos pos) {
        var owners = sections.get(SectionPos.asLong(pos));
        var layer = owners == null ? null : owners.get(owner.player());
        if (layer != null) {
            int index = SectionPos.sectionRelativePos(pos);
            for (var entry : layer.authors().entrySet()) {
                if (entry.getValue().get(index)) {
                    return entry.getKey();
                }
            }
        }

        return null;
    }

    void flushReviews(Scope owner, ProjectBook book) {
        for (var watch : reviews.values()) {
            if (watch.pending && !watch.reported && watch.key.owner().player().equals(owner.player())) {
                book.reviewChange(watch.key.owner().project(), watch.key.name());
                watch.reported = true;
            }
        }
    }

    boolean stale(Scope owner, String reader, BlockPos pos) {
        publish(SectionPos.asLong(pos));
        var owners = sections.get(SectionPos.asLong(pos));
        var layer = owners == null ? null : owners.get(owner.player());
        if (layer == null) {
            return false;
        }

        int cell = SectionPos.sectionRelativePos(pos);
        if (!layer.unread().get(cell) && !layer.changed().get(cell)) {
            return false;
        }
        var byReader = readers.get(layer);
        return byReader == null || !byReader.containsKey(reader) || !byReader.get(reader).get(cell);
    }

    private BitSet acknowledged(Layer layer, String reader) {
        var byReader = readers.computeIfAbsent(layer, k -> new LinkedHashMap<>());
        if (byReader.size() >= 128 && !byReader.containsKey(reader)) {
            byReader.remove(byReader.keySet().iterator().next());
        }

        return byReader.computeIfAbsent(reader, k -> new BitSet());
    }

    UndoRevisions undo() {
        return undo;
    }

    void confirm(Scope owner, String writer, ServerLevel level, NativeBatch.Change change) {
        confirm(owner, writer, level, change, false);
    }

    void confirm(Scope owner, String writer, ServerLevel level, NativeBatch.Change change, boolean persistent) {
        var pos = change.pos();
        var chunk = level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
        // A later edit can land between native completion and collection of the receipt.
        boolean current = chunk != null && BlockRevisions.at(chunk, pos) == change.after().revision();
        if (persistent) {
            undo.remember(pos, change.after().revision(), current);
            setDirty();
        }
        if (current) {
            watch(owner, chunk, pos);
            var layer = sections.get(SectionPos.asLong(pos)).get(owner.player());
            int index = SectionPos.sectionRelativePos(pos);
            layer.clearEdit(index);
            // The write receipt is a read of the resulting state for this conversation alone.
            // Other readers are invalidated at mutation time, not when this receipt arrives.
            layer.unread().set(index);
            acknowledged(layer, writer).set(index);
            setDirty();
        }
    }

    int visitChanges(Scope owner, BlockBox area, Predicate<BlockPos> visitor) {
        int count = 0;
        for (var entry : sections.long2ObjectEntrySet()) {
            var layer = entry.getValue().get(owner.player());
            if (layer == null || layer.changed().isEmpty()) {
                continue;
            }

            var section = SectionPos.of(entry.getLongKey());
            if (area != null && !area.aabb().intersects(BlockBox.of(section.origin(),
                    section.origin().offset(15, 15, 15)).aabb())) {
                continue;
            }

            var changed = layer.changed();
            for (int i = changed.nextSetBit(0); i >= 0; i = changed.nextSetBit(i + 1)) {
                var pos = section.relativeToBlockPos((short) i);
                if ((area == null || area.contains(pos)) && visitor.test(pos)) {
                    count++;
                }
            }
        }

        return count;
    }

    @Override
    public CompoundTag save(CompoundTag tag,
            HolderLookup.Provider registries) {
        return WorldData.save(CODEC, this, tag, registries);
    }
}
