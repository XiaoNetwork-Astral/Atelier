package me.bluefunny.atelier.server;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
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
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.saveddata.SavedData;

import it.unimi.dsi.fastutil.longs.Long2LongMap;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.shorts.Short2LongOpenHashMap;

import me.bluefunny.atelier.edit.BlockImage;
import me.bluefunny.atelier.edit.BlockRevisions;
import me.bluefunny.atelier.edit.EditPages;
import me.bluefunny.atelier.edit.NativeBatch;
import me.bluefunny.atelier.edit.NbtBatch;
import me.bluefunny.atelier.edit.ObservedBlock;
import me.bluefunny.atelier.edit.ObservedBlock.Fields;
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

    private record FieldCells(BitSet state, BitSet contents, BitSet biome) {

        private static final Codec<FieldCells> CODEC = RecordCodecBuilder.create(instance -> instance.group(
                ExtraCodecs.BIT_SET.fieldOf("state").forGetter(FieldCells::state),
                ExtraCodecs.BIT_SET.fieldOf("contents").forGetter(FieldCells::contents),
                ExtraCodecs.BIT_SET.fieldOf("biome").forGetter(FieldCells::biome))
                .apply(instance, FieldCells::new));

        FieldCells() {
            this(new BitSet(0), new BitSet(0), new BitSet(0));
        }

        void merge(FieldCells other) {
            state.or(other.state);
            contents.or(other.contents);
            biome.or(other.biome);
        }

        boolean mark(int cell, int fields) {
            return mark(state, cell, fields, Fields.STATE)
                    | mark(contents, cell, fields, Fields.CONTENTS)
                    | mark(biome, cell, fields, Fields.BIOME);
        }

        private static boolean mark(BitSet cells, int cell, int fields, int field) {
            if ((fields & field) == 0 || cells.get(cell)) {
                return false;
            }

            cells.set(cell);
            return true;
        }

        void clear(int cell, int fields) {
            if ((fields & Fields.STATE) != 0) {
                state.clear(cell);
            }
            if ((fields & Fields.CONTENTS) != 0) {
                contents.clear(cell);
            }
            if ((fields & Fields.BIOME) != 0) {
                biome.clear(cell);
            }
        }

        void acknowledge(FieldCells dirty, BitSet known, int fields) {
            if ((fields & Fields.STATE) != 0) {
                include(state, dirty.state, known, null);
            }
            if ((fields & Fields.CONTENTS) != 0) {
                include(contents, dirty.contents, known, null);
            }
            if ((fields & Fields.BIOME) != 0) {
                include(biome, dirty.biome, known, null);
            }
        }

        void unread(BitSet result, BitSet mask, FieldCells seen, int fields) {
            if ((fields & Fields.STATE) != 0) {
                include(result, state, mask, seen == null ? null : seen.state);
            }
            if ((fields & Fields.CONTENTS) != 0) {
                include(result, contents, mask, seen == null ? null : seen.contents);
            }
            if ((fields & Fields.BIOME) != 0) {
                include(result, biome, mask, seen == null ? null : seen.biome);
            }
        }

        boolean unread(int cell, FieldCells seen, int fields) {
            return (fields & Fields.STATE) != 0 && state.get(cell) && (seen == null || !seen.state.get(cell))
                    || (fields & Fields.CONTENTS) != 0 && contents.get(cell)
                            && (seen == null || !seen.contents.get(cell))
                    || (fields & Fields.BIOME) != 0 && biome.get(cell) && (seen == null || !seen.biome.get(cell));
        }

        boolean intersects(BitSet mask, int fields) {
            return (fields & Fields.STATE) != 0 && state.intersects(mask)
                    || (fields & Fields.CONTENTS) != 0 && contents.intersects(mask)
                    || (fields & Fields.BIOME) != 0 && biome.intersects(mask);
        }

        private static void include(BitSet result, BitSet dirty, BitSet mask, BitSet seen) {
            for (int cell = dirty.nextSetBit(0); cell >= 0; cell = dirty.nextSetBit(cell + 1)) {
                if (mask.get(cell) && (seen == null || !seen.get(cell))) {
                    result.set(cell);
                }
            }
        }
    }

    // Project membership can change as roots move. A world edit belongs to a cell and an observing
    // player. Keep project-specific keys on named watches, never on the underlying change ledger.
    private record Layer(long section, UUID player, BitSet watched, BitSet changed,
            Map<String, BitSet> authors,
            BitSet surveyed, FieldCells dirty) {
        Layer {
            authors = new HashMap<>(authors);
        }

        private Layer(long section, UUID player, BitSet watched, BitSet changed, Map<String, BitSet> authors,
                Optional<BitSet> surveyed, Optional<BitSet> unread, Optional<FieldCells> dirty) {
            this(section, player, watched, changed, authors, surveyed.orElseGet(BitSet::new),
                    dirty.orElseGet(() -> legacyChanges(changed, unread)));
        }

        private static FieldCells legacyChanges(BitSet changed, Optional<BitSet> unread) {
            var prior = (BitSet) changed.clone();
            unread.ifPresent(prior::or);
            // Old records did not distinguish content from state or biome.
            return new FieldCells(prior, (BitSet) prior.clone(), (BitSet) prior.clone());
        }

        // Older saves can contain one layer per project. Preserve all unread cells and never
        // invent a latest author when overlapping historical watches disagree.
        Layer merge(Layer other) {
            watched.or(other.watched);
            surveyed.or(other.surveyed);
            dirty.merge(other.dirty);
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
                ExtraCodecs.BIT_SET.optionalFieldOf("surveyed").forGetter(layer -> Optional.of(layer.surveyed())),
                ExtraCodecs.BIT_SET.optionalFieldOf("unread").forGetter(layer -> Optional.<BitSet>empty()),
                FieldCells.CODEC.optionalFieldOf("fieldChanges").forGetter(layer -> Optional.of(layer.dirty())))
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
        var previous = marks.loadedChunks.put(key, chunk);
        if (previous != null && previous != chunk) {
            marks.sourceReplaced(key);
        }

        for (var saved = marks.unloadedRevisions.remove(key); saved != null; saved = saved.next()) {
            var section = (BlockRevisions) chunk.getSection(saved.index());
            section.atelier$restoreRevisions(saved.revisions());
        }
        boolean listen = !marks.sections.isEmpty() || !marks.ownershipAreas.isEmpty() || !marks.reviews.isEmpty()
                || !marks.inspections.isEmpty() || !marks.receipts.isEmpty();
        if (marks.undo.through() != 0) {
            for (int index = 0; index < chunk.getSectionsCount(); index++) {
                var section = SectionPos.of(chunk.getPos(), chunk.getSectionYFromSectionIndex(index));
                listen |= marks.undo.restore(section.asLong(), (BlockRevisions) chunk.getSection(index));
            }
        }
        if (listen) {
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
        if (current) {
            marks.sourceReplaced(key);
        }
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

    private void sourceReplaced(long column) {
        for (var inspection : inspections) {
            if (inspection.sameChunks != null && inspection.sameChunks.contains(column)) {
                inspection.sourceReplaced = true;
            }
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
            section.atelier$observe(undo.hasSection(key) ? (cell, fields) -> {
                if (invalidateUndo(key, cell) && !undo.hasSection(key)) {
                    section.atelier$observe(null);
                }
            } : null);
            return;
        }

        section.atelier$observe((cell, fields) -> {
            publish(key);
            invalidateUndo(key, cell);
            var at = sectionPos.relativeToBlockPos((short) cell);
            var author = PlayerEdit.author(at);
            for (var observation : inspections) {
                observation.mutated(chunk, at, fields, author);
            }

            for (var watch : sectionReviews) {
                // Camera snapshots contain block states only.
                if (!watch.pending && ((fields & Fields.STATE) != 0 || !watch.key.camera())
                        && watch.area.contains(at)) {
                    watch.pending = true;
                    setDirty();
                }
            }

            var owners = sections.get(key);
            // A visible block without an entity has no hidden contents to re-read.
            boolean emptyContents = (fields & Fields.STATE) != 0 && !chunk.getBlockState(at).hasBlockEntity();
            int dirtyFields = emptyContents ? fields & ~Fields.CONTENTS : fields;
            if (owners != null) {
                for (var entry : owners.entrySet()) {
                    boolean inOwnershipArea = author != null && contains(areasByOwner.get(entry.getKey()), at);
                    recordChange(entry.getValue(), cell, author, inOwnershipArea, dirtyFields, emptyContents);
                }
            }

            if (author != null) {
                for (var entry : areasByOwner.entrySet()) {
                    if ((owners == null || !owners.containsKey(entry.getKey())) && contains(entry.getValue(), at)) {
                        recordChange(layer(entry.getKey(), key), cell, author, true, dirtyFields, emptyContents);
                    }
                }
            }
        });
    }

    private boolean invalidateUndo(long section, int cell) {
        if (!undo.invalidate(section, cell)) {
            return false;
        }

        setDirty();
        return true;
    }

    private static boolean contains(List<BlockBox> boxes, BlockPos at) {
        return boxes != null && boxes.stream().anyMatch(box -> box.contains(at));
    }

    private final List<Inspection> inspections = new ArrayList<>();
    private final ArrayDeque<Iterator<Long2LongMap.Entry>> releases = new ArrayDeque<>();
    private final List<Receipt> receipts = new ArrayList<>();

    private record Receipt(String reader, Long2ObjectOpenHashMap<Layer> layers,
            Long2ObjectOpenHashMap<BitSet> emptyContents) {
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
                var empty = receipt.emptyContents() == null ? null : receipt.emptyContents().remove(key);
                var owners = sections.computeIfAbsent(key, ignored -> new HashMap<>());
                var previous = owners.putIfAbsent(added.player(), added);
                if (previous != null) {
                    previous.watched().or(added.watched());
                    if (!added.surveyed().isEmpty()) {
                        observe(previous, receipt.reader(), added.surveyed(), Fields.STATE);
                        if (empty != null && previous.dirty().contents().intersects(empty)) {
                            acknowledged(previous, receipt.reader()).acknowledge(previous.dirty(), empty,
                                    Fields.CONTENTS);
                        }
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

    private static final class TrialCountdown {
        private final LevelChunk chunk;
        private final BlockEntity entity;
        private final BlockImage baseline;
        private long tick;
        private int spent;

        TrialCountdown(LevelChunk chunk, BlockEntity entity, BlockImage baseline) {
            this.chunk = chunk;
            this.entity = entity;
            this.baseline = baseline;
            tick = chunk.getLevel().getGameTime();
        }

        boolean continuous(BlockPos pos) {
            return !entity.isRemoved() && chunk.getBlockEntities().get(pos) == entity
                    && chunk.getBlockState(pos) == baseline.state();
        }

        boolean advanced(LevelChunk current, BlockPos pos) {
            if (current != chunk || !continuous(pos)) {
                return false;
            }

            int next = NbtFields.furnaceCountdown(baseline, BlockImage.read(current, pos));
            long now = current.getLevel().getGameTime();
            if (next <= spent || next - spent > now - tick) {
                return false;
            }

            tick = now;
            spent = next;
            return true;
        }
    }

    /** Changes made between two pages invalidate the earlier observation, including ABA changes. */
    final class Inspection implements AutoCloseable {
        final SectionCells read = new SectionCells();
        SectionCells changed = new SectionCells();

        private final Long2ObjectOpenHashMap<FieldCells> readFields = new Long2ObjectOpenHashMap<>();
        private final Long2LongOpenHashMap sources = new Long2LongOpenHashMap();
        private Long2ObjectOpenHashMap<BitSet> emptyContents;
        private LongOpenHashSet sameChunks;
        private Map<BlockPos, TrialCountdown> trialCountdowns;
        private boolean sourceReplaced;
        private boolean closed;

        Inspection() {
            inspections.add(this);
        }

        // Source pages need change detection without granting a read receipt or permanent ownership.
        void source(LevelChunk chunk, BlockPos pos) {
            source(chunk, pos, Fields.ALL);
        }

        void stateSource(LevelChunk chunk, BlockPos pos) {
            source(chunk, pos, Fields.STATE);
        }

        void surveyedState(LevelChunk chunk, BlockPos pos) {
            stateSource(chunk, pos);
            long section = SectionPos.asLong(pos);
            int cell = SectionPos.sectionRelativePos(pos);
            var owners = sections.get(section);
            if (owners != null && owners.values().stream().anyMatch(layer -> layer.dirty().contents().get(cell))
                    && !chunk.getBlockState(pos).hasBlockEntity()) {
                if (emptyContents == null) {
                    emptyContents = new Long2ObjectOpenHashMap<>();
                }
                emptyContents.computeIfAbsent(section, key -> new BitSet(0)).set(cell);
            }
        }

        void source(LevelChunk chunk, BlockPos pos, int fields) {
            long section = SectionPos.asLong(pos);
            track(section, chunk.getPos().toLong(), chunk);
            read.add(pos);
            readFields.computeIfAbsent(section, key -> new FieldCells())
                    .mark(SectionPos.sectionRelativePos(pos), fields);
        }

        void source(LevelChunk chunk, long section, BitSet cells, int fields) {
            if (!cells.isEmpty()) {
                source(section, chunk.getPos().toLong(), chunk, cells, fields);
            }
        }

        void source(SectionCells positions, int fields) {
            positions.sections((section, cells) -> {
                if (!cells.isEmpty()) {
                    var at = SectionPos.of(section);
                    long column = ChunkPos.asLong(at.x(), at.z());
                    source(section, column, loadedChunks.get(column), cells, fields);
                }
            });
        }

        private void source(long section, long column, LevelChunk chunk, BitSet cells, int fields) {
            track(section, column, chunk);
            read.add(section, cells);
            var known = readFields.computeIfAbsent(section, key -> new FieldCells());
            if ((fields & Fields.STATE) != 0) {
                known.state().or(cells);
            }
            if ((fields & Fields.CONTENTS) != 0) {
                known.contents().or(cells);
            }
            if ((fields & Fields.BIOME) != 0) {
                known.biome().or(cells);
            }
        }

        void requireSameChunks() {
            sameChunks = new LongOpenHashSet(sources.values());
        }

        boolean sourceChanged() {
            return sourceReplaced || !changed.isEmpty();
        }

        boolean changedAt(Collection<BlockPos> positions) {
            return !changed.isEmpty() && !Collections.disjoint(changed, positions);
        }

        SectionCells takeChanges() {
            var previous = changed;
            changed = new SectionCells();
            return previous;
        }

        private void mutated(LevelChunk chunk, BlockPos pos, int fields, UUID author) {
            var known = readFields.get(SectionPos.asLong(pos));
            if (known == null || !known.unread(SectionPos.sectionRelativePos(pos), null, fields)) {
                return;
            }

            var countdown = trialCountdowns == null ? null : trialCountdowns.get(pos);
            if (countdown != null) {
                if (fields == Fields.CONTENTS && author == null && countdown.advanced(chunk, pos)) {
                    return;
                }
                trialCountdowns.remove(pos);
            }
            changed.add(pos);
        }

        private void track(long section, long column, LevelChunk chunk) {
            if (closed) {
                throw new IllegalStateException("The source inspection was cancelled");
            }
            if (sources.containsKey(section)) {
                return;
            }
            if (sources.size() >= 65_536) {
                throw new IllegalArgumentException("Too many source sections to monitor together.");
            }

            // Charge cleanup to admission as well as idle ticks. Each new source pays for one
            // retired section, so a stream of short surveys cannot accumulate an unbounded queue.
            if (!releases.isEmpty()) {
                releaseSection();
            }
            sources.put(section, column);
            if (sameChunks != null) {
                sameChunks.add(column);
            }
            if (chunk != null && !sections.containsKey(section)) {
                int y = SectionPos.of(section).minBlockY();
                var chunkPos = chunk.getPos();
                listen(chunk, chunk.getSectionIndex(y), ownershipAreasIn(chunkPos), reviewsIn(chunkPos));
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

    private final Map<Layer, Map<String, FieldCells>> readers = new IdentityHashMap<>();

    private void recordChange(Layer layer, int cell, UUID author, boolean inOwnershipArea, int fields,
            boolean emptyContents) {
        var seen = readers.get(layer);
        if (seen != null) {
            int affected = (fields & Fields.STATE) != 0 ? fields | Fields.CONTENTS : fields;
            seen.values().forEach(bits -> bits.clear(cell, affected));
        }

        if (emptyContents && layer.dirty().contents().get(cell)) {
            layer.dirty().contents().clear(cell);
            setDirty();
        }

        boolean hasBaseline = layer.watched().get(cell) || layer.surveyed().get(cell);
        if ((hasBaseline || inOwnershipArea || layer.changed().get(cell)) && layer.dirty().mark(cell, fields)) {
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
                        new BitSet(), new FieldCells()));
    }

    void watch(Scope owner, LevelChunk chunk, BlockPos pos) {
        var watched = layer(owner, chunk, pos).watched();
        int index = SectionPos.sectionRelativePos(pos);
        if (!watched.get(index)) {
            watched.set(index);
            setDirty();
        }
    }

    // Preparing a plan can span several ticks. Its temporary listener detects changes immediately,
    // but only the accepted action may establish a baseline for future manual edits.
    final class Proposal implements AutoCloseable {
        private final Inspection inspection = new Inspection();
        private final Receipt staged = new Receipt("", new Long2ObjectOpenHashMap<>(), null);
        private final Scope owner;
        private Inspection companions;
        final SectionCells observed = inspection.read;

        Proposal(Scope owner) {
            this.owner = owner;
        }

        void watch(LevelChunk chunk, long section, BitSet cells, int fields) {
            if (!cells.isEmpty()) {
                inspection.source(chunk, section, cells, fields);
                stage(section, cells);
            }
        }

        void watch(LevelChunk chunk, BlockPos pos) {
            inspection.source(chunk, pos, Fields.BLOCK);
            staged(SectionPos.asLong(pos)).watched().set(SectionPos.sectionRelativePos(pos));
        }

        void watchCompanion(LevelChunk chunk, BlockPos pos) {
            if (companions == null) {
                companions = new Inspection();
            }

            companions.source(chunk, pos);
        }

        // Only trial sample cells can tolerate ticking. The planned write keeps its original baseline.
        void allowTrialCountdown(ServerLevel level, String reader, List<NativeBatch.Edit> edits,
                List<NbtBatch.Sample> samples) {
            for (var sample : samples) {
                if (edits instanceof EditPages pages) {
                    var edit = pages.find(sample.reference());
                    if (edit != null) {
                        allowTrialCountdown(level, reader, edit);
                    }
                } else {
                    for (var edit : edits) {
                        if (edit.pos().equals(sample.reference())) {
                            allowTrialCountdown(level, reader, edit);
                            break;
                        }
                    }
                }
            }
        }

        private void allowTrialCountdown(ServerLevel level, String reader, NativeBatch.Edit edit) {
            var pos = edit.pos();
            var before = edit.before();
            var state = before.image().state();
            if (edit.target().state() != state || !NbtFields.burningFurnace(before.image())) {
                return;
            }

            long section = SectionPos.asLong(pos);
            short cell = SectionPos.sectionRelativePos(pos);
            var fields = inspection.readFields.get(section);
            // References need the original observation, even when the same cell is also a trial target.
            if (fields == null || !fields.contents().get(cell) || fields.biome().get(cell)
                    || SiteMarks.this.stale(owner, reader, pos, Fields.CONTENTS)) {
                return;
            }

            var chunk = level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
            if (chunk == null) {
                return;
            }

            var entity = chunk.getBlockEntities().get(pos);
            if (!NbtFields.vanillaFurnaceEntity(state, entity) || !before.matches(chunk, pos, Fields.BLOCK)) {
                return;
            }

            if (inspection.trialCountdowns == null) {
                inspection.trialCountdowns = new HashMap<>();
                inspection.sameChunks = new LongOpenHashSet();
            }
            inspection.trialCountdowns.put(pos, new TrialCountdown(chunk, entity, before.image()));
            inspection.sameChunks.add(inspection.sources.get(section));
        }

        SectionCells stale(String reader) {
            var result = new SectionCells();
            inspection.readFields.long2ObjectEntrySet().forEach(entry -> {
                long section = entry.getLongKey();
                var layer = publishedLayer(owner, section);
                if (layer == null) {
                    return;
                }

                var known = entry.getValue();
                if (!layer.dirty().state().intersects(known.state())
                        && !layer.dirty().contents().intersects(known.contents())
                        && !layer.dirty().biome().intersects(known.biome())) {
                    return;
                }

                var seen = acknowledgedBy(layer, reader);
                var dirty = new BitSet(0);
                layer.dirty().unread(dirty, known.contents(), seen, Fields.CONTENTS);
                if (inspection.trialCountdowns != null && !dirty.isEmpty()) {
                    inspection.trialCountdowns.forEach((pos, countdown) -> {
                        if (countdown.spent != 0 && SectionPos.asLong(pos) == section) {
                            dirty.clear(SectionPos.sectionRelativePos(pos));
                        }
                    });
                }
                layer.dirty().unread(dirty, known.state(), seen, Fields.STATE);
                layer.dirty().unread(dirty, known.biome(), seen, Fields.BIOME);
                if (!dirty.isEmpty()) {
                    result.add(section, dirty);
                }
            });
            return result;
        }

        private Layer staged(long section) {
            return staged.layers().computeIfAbsent(section, key -> new Layer(key, owner.player(),
                    new BitSet(), new BitSet(), Map.of(), new BitSet(), new FieldCells()));
        }

        void stage(long section, BitSet cells) {
            staged(section).watched().or(cells);
        }

        boolean changed() {
            if (inspection.sourceChanged() || companions != null && companions.sourceChanged()) {
                return true;
            }
            if (inspection.trialCountdowns != null) {
                for (var entry : inspection.trialCountdowns.entrySet()) {
                    if (!entry.getValue().continuous(entry.getKey())) {
                        return true;
                    }
                }
            }
            return false;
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
            if (companions != null) {
                companions.close();
            }
        }
    }

    SectionCells stale(Scope owner, String reader, SectionCells cells) {
        return stale(owner, reader, cells, Fields.BLOCK);
    }

    SectionCells stale(Scope owner, String reader, SectionCells cells, int fields) {
        var changed = new SectionCells();
        cells.sections((id, mask) -> {
            var layer = publishedLayer(owner, id);
            if (layer != null && layer.dirty().intersects(mask, fields)) {
                var unread = new BitSet(0);
                layer.dirty().unread(unread, mask, acknowledgedBy(layer, reader), fields);
                if (!unread.isEmpty()) {
                    changed.add(id, unread);
                }
            }
        });
        return changed;
    }

    // Read receipts do not erase attribution.
    void observe(Scope owner, String reader, WorldSurvey view, Long2ObjectMap<BitSet> cells) {
        for (var entry : cells.long2ObjectEntrySet()) {
            var known = entry.getValue();
            if (!known.isEmpty()) {
                var section = SectionPos.of(entry.getLongKey());
                var pos = section.relativeToBlockPos((short) known.nextSetBit(0));
                var chunk = view.chunk(pos);
                var layer = layer(owner, chunk, pos);
                observe(layer, reader, known, Fields.STATE);
                var dirty = layer.dirty().contents();
                if (dirty.intersects(known)) {
                    for (int cell = dirty.nextSetBit(0); cell >= 0; cell = dirty.nextSetBit(cell + 1)) {
                        if (known.get(cell) && !chunk.getBlockState(section.relativeToBlockPos((short) cell))
                                .hasBlockEntity()) {
                            acknowledged(layer, reader).mark(cell, Fields.CONTENTS);
                        }
                    }
                }
            }
        }
    }

    void observe(Scope owner, String reader, Map<BlockPos, ObservedBlock.Version> reads, int fields) {
        for (var entry : reads.entrySet()) {
            if (!entry.getValue().current(entry.getKey())) {
                throw new IllegalStateException("World changed before its read receipt was complete");
            }
        }

        reads.forEach((pos, version) -> {
            var chunk = version.chunk();
            var known = new BitSet(0);
            known.set(SectionPos.sectionRelativePos(pos));
            int covered = (fields & Fields.STATE) != 0 && !chunk.getBlockState(pos).hasBlockEntity()
                    ? fields | Fields.CONTENTS
                    : fields;
            observe(layer(owner, chunk, pos), reader, known, covered);
        });
    }

    CompletableFuture<Void> observe(Scope owner, String reader, Inspection inspection,
            List<SectionCells> measured, WorkSlices slices, BooleanSupplier cancelled) {
        var pending = new Receipt(reader, new Long2ObjectOpenHashMap<>(),
                inspection.emptyContents == null ? null : new Long2ObjectOpenHashMap<>());
        var pages = new ArrayDeque<>(measured);
        return slices.run(() -> {
            if (inspection.closed || inspection.sourceChanged() || cancelled.getAsBoolean()) {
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
                    long section = key;
                    var known = inspection.readFields.get(section);
                    if (known == null || !coveredBy(bits, known.state())) {
                        throw new IllegalStateException("Cannot acknowledge cells outside the measured world");
                    }
                    if (pending.emptyContents() != null) {
                        var empty = inspection.emptyContents.get(section);
                        if (empty != null && empty.intersects(bits)) {
                            FieldCells.include(pending.emptyContents().computeIfAbsent(section, id -> new BitSet(0)),
                                    empty, bits, null);
                        }
                    }
                    var layer = pending.layers().get(section);
                    if (layer == null) {
                        layer = new Layer(key, owner.player(), new BitSet(), new BitSet(), Map.of(), bits,
                                new FieldCells());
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
            if (inspection.closed || inspection.sourceChanged() || cancelled.getAsBoolean()) {
                throw new IllegalStateException("Survey changed before its read receipt was complete");
            }
            if (!pending.layers().isEmpty()) {
                receipts.add(pending);
                setDirty();
            }
            return null;
        });
    }

    private static boolean coveredBy(BitSet cells, BitSet covered) {
        for (int i = cells.nextSetBit(0); i >= 0; i = cells.nextSetBit(i + 1)) {
            if (!covered.get(i)) {
                return false;
            }
        }
        return true;
    }

    void observeBiomes(Scope owner, String reader, SectionCells positions) {
        positions.sections((section, cells) -> {
            var layer = publishedLayer(owner, section);
            if (layer != null && layer.dirty().intersects(cells, Fields.BIOME)) {
                acknowledged(layer, reader).acknowledge(layer.dirty(), cells, Fields.BIOME);
            }
        });
    }

    private void observe(Layer layer, String reader, BitSet known, int fields) {
        int prior = layer.surveyed().cardinality();
        layer.surveyed().or(known);
        if (layer.surveyed().cardinality() != prior) {
            setDirty();
        }

        if (layer.dirty().intersects(known, fields)) {
            acknowledged(layer, reader).acknowledge(layer.dirty(), known, fields);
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
        return stale(owner, reader, pos, Fields.BLOCK);
    }

    private Layer publishedLayer(Scope owner, long section) {
        publish(section);
        var owners = sections.get(section);
        return owners == null ? null : owners.get(owner.player());
    }

    boolean stale(Scope owner, String reader, BlockPos pos, int fields) {
        var layer = publishedLayer(owner, SectionPos.asLong(pos));
        if (layer == null) {
            return false;
        }

        return layer.dirty().unread(SectionPos.sectionRelativePos(pos), acknowledgedBy(layer, reader), fields);
    }

    private FieldCells acknowledgedBy(Layer layer, String reader) {
        var byReader = readers.get(layer);
        return byReader == null ? null : byReader.get(reader);
    }

    private FieldCells acknowledged(Layer layer, String reader) {
        var byReader = readers.computeIfAbsent(layer, k -> new LinkedHashMap<>());
        if (byReader.size() >= 128 && !byReader.containsKey(reader)) {
            byReader.remove(byReader.keySet().iterator().next());
        }

        return byReader.computeIfAbsent(reader, k -> new FieldCells());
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
            if (change.companion() != null) {
                rememberCompanion(level, change.companionPos(), change.companion().revision());
            }
            setDirty();
        }
        if (current) {
            watch(owner, chunk, pos);
            var layer = sections.get(SectionPos.asLong(pos)).get(owner.player());
            int index = SectionPos.sectionRelativePos(pos);
            layer.clearEdit(index);
            // The write receipt is a read of the resulting state for this conversation alone.
            // Other readers are invalidated at mutation time, not when this receipt arrives.
            var before = change.before().image();
            var after = change.after().image();
            int fields = (before.state() != after.state() ? Fields.STATE : 0)
                    | (!Objects.equals(before.data(), after.data()) ? Fields.CONTENTS : 0)
                    | (!Objects.equals(before.biome(), after.biome()) ? Fields.BIOME : 0);
            layer.dirty().mark(index, fields);
            acknowledged(layer, writer).mark(index, Fields.ALL);
            setDirty();
        }
    }

    private void rememberCompanion(ServerLevel level, BlockPos pos, long revision) {
        var chunk = level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
        if (chunk == null || !BlockRevisions.unchanged(chunk, pos, revision, Fields.ALL)) {
            // Reserve even unavailable observations so the live clock cannot reissue a journal revision.
            undo.remember(pos, revision, false);
            return;
        }

        if (undo.remember(pos, revision, true) && !sections.containsKey(SectionPos.asLong(pos))) {
            var column = chunk.getPos();
            listen(chunk, chunk.getSectionIndex(pos.getY()), ownershipAreasIn(column), reviewsIn(column));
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
    public CompoundTag save(CompoundTag tag, HolderLookup.Provider registries) {
        return WorldData.save(CODEC, this, tag, registries);
    }
}
