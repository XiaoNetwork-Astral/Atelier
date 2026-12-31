package me.bluefunny.atelier.edit;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.serialization.Codec;
import com.mojang.serialization.DataResult;
import com.mojang.serialization.Dynamic;

import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.UUIDUtil;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.ByteArrayTag;
import net.minecraft.nbt.ByteTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.LongTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.StringTag;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.datafix.DataFixTypes;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.saveddata.SavedData;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;

import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.protocol.BlueprintPath;
import me.bluefunny.atelier.protocol.Values;

/** Overworld catalog of immutable, independently versioned shared blueprints. */
public final class BlueprintShelf extends SavedData {
    private static final int FORMAT = 1;
    private static final int MAX_ENTRIES = 512;
    private static final int MAX_BYTES = 64 * 1024 * 1024;
    private static final int MAX_ENTRY_BYTES = 8 * 1024 * 1024;
    private static final int MAX_PARTS = 2048;
    private static final int MAX_BLOCKS = 1_048_576;
    private static final int MAX_PAGE_NBT = 16 * 1024 * 1024;
    private static final int MAX_THUMBNAIL = 32;
    private static final int PAGE_ENTRIES = 32;
    private static final int MAX_CURSORS = 64;
    private static final int HORIZONTAL_RANGE = 1 << 25;
    private static final int VERTICAL_RANGE = 1 << 11;
    private static final String HEIGHTS = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ";
    private static final Set<String> ROOT_FIELDS = Set.of("format", "catalog", "entries");
    private static final Set<String> ENTRY_FIELDS = Set.of(
            "shared", "owner", "revision", "size", "blocks", "contents", "dataVersion", "pages", "rows");
    private static final Set<String> PAGE_FIELDS = Set.of("at", "data");

    // A failed read must stay cached rather than look like an absent, writable catalog.
    static final Codec<BlueprintShelf> CODEC = Codec.PASSTHROUGH.flatXmap(
            value -> DataResult.success(decode(value.getValue())), BlueprintShelf::encode);
    private static final SavedData.Factory<BlueprintShelf> TYPE = new SavedData.Factory<>(BlueprintShelf::new,
            (tag, registries) -> decode(tag), DataFixTypes.SAVED_DATA_COMMAND_STORAGE);

    private record Query(UUID viewer, String directory, long since) {
    }

    private final TreeMap<String, Entry> entries = new TreeMap<>();
    private final LinkedHashMap<Query, Integer> cursors = new LinkedHashMap<>(16, 0.75f, true);
    private final IllegalArgumentException loadFailure;
    private long catalog;
    private int compressedBytes;

    BlueprintShelf() {
        this(null);
    }

    private BlueprintShelf(IllegalArgumentException loadFailure) {
        this.loadFailure = loadFailure;
    }

    public static BlueprintShelf get(ServerPlayer player) {
        var shelf = player.serverLevel().getServer().overworld().getDataStorage()
                .computeIfAbsent(TYPE, "atelier_blueprint_shelf");
        shelf.requireHealthy();
        return shelf;
    }

    public synchronized JsonObject list(UUID viewer, JsonObject args) {
        requireHealthy();
        String directory = BlueprintPath.check(Values.text(args, "directory", ""), true);
        long since = Values.whole(args, "since", -1);
        int offset = Values.integer(args, "offset", 0, 0, MAX_ENTRIES);
        long requestedCatalog = Values.whole(args, "catalog", -1);
        var query = new Query(viewer, directory, since);
        if ((requestedCatalog != -1 && requestedCatalog != catalog)
                || (offset != 0 && (requestedCatalog == -1 || offset % PAGE_ENTRIES != 0
                        || offset > cursors.getOrDefault(query, 0)))) {
            throw new IllegalArgumentException("Blueprint list page expired or changed; restart at offset 0");
        }
        boolean replace = since == -1 || since > catalog;
        var result = new JsonObject();
        result.addProperty("catalog", catalog);
        result.addProperty("replace", replace);
        var page = new JsonArray();
        result.add("entries", page);
        String prefix = directory.isEmpty() ? "" : directory + "/";
        int skipped = 0;
        for (var entry : entries.tailMap(prefix, true).values()) {
            if (!entry.shared.startsWith(prefix)) {
                break;
            }
            if (!replace && entry.revision <= since) {
                continue;
            }
            if (skipped < offset) {
                skipped++;
                continue;
            }
            if (page.size() == PAGE_ENTRIES) {
                int next = offset + PAGE_ENTRIES;
                cursors.merge(query, next, Math::max);
                if (cursors.size() > MAX_CURSORS) {
                    cursors.pollFirstEntry();
                }
                result.addProperty("nextOffset", next);
                break;
            }
            page.add(entry.describe(viewer, false));
        }
        return result;
    }

    public synchronized Entry entry(String shared, long revision) {
        requireHealthy();
        shared = BlueprintPath.check(shared, false);
        var entry = entries.get(shared);
        if (entry == null) {
            throw new IllegalArgumentException("Shared blueprint does not exist: " + shared);
        }
        if (revision != 0 && entry.revision != revision) {
            throw new IllegalArgumentException("Shared blueprint revision changed; inspect it again");
        }
        entry.requireCompatible();
        return entry;
    }

    /** Accepts canonical pages already validated by the upload receiver for the current world DataVersion. */
    public synchronized JsonObject publish(UUID owner, String shared, long expected, BlockPos size, int blocks,
            boolean contents, List<Page> pages, List<String> rows) {
        requireHealthy();
        shared = BlueprintPath.check(shared, false);
        var previous = entries.get(shared);
        if (expected == 0) {
            if (previous != null) {
                throw new IllegalArgumentException("Shared blueprint already exists: " + shared);
            }
            if (entries.size() == MAX_ENTRIES) {
                throw new IllegalArgumentException("Shared blueprint catalog is full");
            }
        } else {
            if (previous == null || previous.revision != expected) {
                throw new IllegalArgumentException("Shared blueprint revision changed; inspect it again");
            }
            if (!previous.owner.equals(owner)) {
                throw new IllegalArgumentException("Only the original author can replace this shared blueprint");
            }
        }
        if (catalog == Long.MAX_VALUE) {
            throw new IllegalArgumentException("Shared blueprint catalog has exhausted its revisions");
        }
        int remaining = MAX_BYTES - compressedBytes + (previous == null ? 0 : previous.bytes);
        var entry = checkedEntry(owner, shared, catalog + 1, size, blocks, contents,
                Structures.currentVersion(), pages, rows, remaining);
        entries.put(shared, entry);
        catalog = entry.revision;
        compressedBytes = MAX_BYTES - remaining + entry.bytes;
        cursors.clear();
        setDirty();
        return entry.describe(owner, false);
    }

    public static final class Entry {
        private final UUID owner;
        private final String shared;
        private final long revision;
        private final BlockPos size;
        private final int blocks;
        private final boolean contents;
        private final int dataVersion;
        private final List<Page> pages;
        private final List<String> rows;
        private final int bytes;

        private Entry(UUID owner, String shared, long revision, BlockPos size, int blocks, boolean contents,
                int dataVersion, List<Page> pages, List<String> rows, int bytes) {
            this.owner = owner;
            this.shared = shared;
            this.revision = revision;
            this.size = size;
            this.blocks = blocks;
            this.contents = contents;
            this.dataVersion = dataVersion;
            this.pages = pages;
            this.rows = rows;
            this.bytes = bytes;
        }

        public JsonObject describe(UUID viewer, boolean thumbnail) {
            var result = new JsonObject();
            result.addProperty("shared", shared);
            result.addProperty("revision", revision);
            result.addProperty("mine", owner.equals(viewer));
            result.addProperty("parts", parts());
            result.addProperty("blocks", blocks);
            result.add("size", Values.point(size));
            result.addProperty("contents", contents);
            result.addProperty("dataVersion", dataVersion);
            result.addProperty("compatible", dataVersion == Structures.currentVersion());
            if (thumbnail) {
                requireCompatible();
                var image = new JsonArray();
                rows.forEach(image::add);
                result.add("rows", image);
                result.addProperty("right,down", "east,south");
                result.addProperty("legend", ". = empty, ~ = water, 0-9/A-Z = low to high");
            }
            return result;
        }

        public boolean contents() {
            return contents;
        }

        public int parts() {
            return pages.size();
        }

        public Page page(int index) {
            requireCompatible();
            if (index < 0 || index >= parts()) {
                throw new IllegalArgumentException("Shared blueprint part index is outside this revision");
            }
            return pages.get(index);
        }

        public long revision() {
            return revision;
        }

        public int dataVersion() {
            return dataVersion;
        }

        private void requireCompatible() {
            if (dataVersion != Structures.currentVersion()) {
                throw new IllegalArgumentException("Shared blueprint DataVersion " + dataVersion
                        + " is incompatible with world DataVersion " + Structures.currentVersion());
            }
        }
    }

    public static final class Page {
        private final BlockPos at;
        private final byte[] bytes;

        public Page(BlockPos at, byte[] bytes) {
            this.at = at.immutable();
            if (!packable(this.at) || bytes.length == 0 || bytes.length > AtelierPackets.MAX_STRUCTURE_BYTES) {
                throw new IllegalArgumentException("Invalid shared blueprint part coordinate or compressed size");
            }
            this.bytes = bytes.clone();
        }

        public BlockPos at() {
            return at;
        }

        public String data() {
            return Base64.getEncoder().encodeToString(bytes);
        }
    }

    private void requireHealthy() {
        if (loadFailure != null) {
            throw new IllegalStateException("Shared blueprint catalog is damaged: " + loadFailure.getMessage(),
                    loadFailure);
        }
    }

    private static Entry checkedEntry(UUID owner, String shared, long revision, BlockPos size, int blocks,
            boolean contents, int dataVersion, List<Page> pages, List<String> rows, int remaining) {
        size = size.immutable();
        if (owner == null || revision < 1 || dataVersion < 1 || size.getX() < 1 || size.getY() < 1
                || size.getZ() < 1 || size.getX() > HORIZONTAL_RANGE || size.getY() > VERTICAL_RANGE
                || size.getZ() > HORIZONTAL_RANGE || blocks < 1 || blocks > MAX_BLOCKS
                || blocks > (long) size.getX() * size.getY() * size.getZ()
                || pages.isEmpty() || pages.size() > Math.min(blocks, MAX_PARTS)
                || rows.isEmpty() || rows.size() > MAX_THUMBNAIL) {
            throw new IllegalArgumentException("Invalid shared blueprint metadata or limits");
        }
        pages = List.copyOf(pages);
        rows = List.copyOf(rows);
        int width = rows.getFirst().length();
        if (width == 0 || width > MAX_THUMBNAIL) {
            throw new IllegalArgumentException("Invalid shared blueprint thumbnail width");
        }
        for (String row : rows) {
            if (row.length() != width) {
                throw new IllegalArgumentException("Shared blueprint thumbnail rows must have equal widths");
            }
            for (int i = 0; i < width; i++) {
                char cell = row.charAt(i);
                if (cell != '.' && cell != '~' && HEIGHTS.indexOf(cell) < 0) {
                    throw new IllegalArgumentException("Invalid shared blueprint thumbnail cell");
                }
            }
        }
        int bytes = 0;
        for (var page : pages) {
            bytes += page.bytes.length;
            if (bytes > MAX_ENTRY_BYTES || bytes > remaining) {
                throw new IllegalArgumentException("Shared blueprint compressed storage limit exceeded");
            }
        }
        return new Entry(owner, shared, revision, size, blocks, contents, dataVersion, pages, rows, bytes);
    }

    private static void validateSavedPages(Entry entry) {
        var validator = entry.dataVersion == Structures.currentVersion()
                ? new PageValidator(entry.size, entry.blocks, entry.contents)
                : null;
        for (var page : entry.pages) {
            var root = readPage(page);
            if (!(root.get("DataVersion") instanceof IntTag version) || version.getAsInt() != entry.dataVersion) {
                throw new IllegalArgumentException("Shared blueprint part does not match its declared DataVersion");
            }
            if (validator != null) {
                validator.accept(page.at, root);
            }
        }
        if (validator != null) {
            validator.finish();
        }
    }

    private static CompoundTag readPage(Page page) {
        try {
            return NbtIo.readCompressed(new ByteArrayInputStream(page.bytes), NbtAccounter.create(MAX_PAGE_NBT));
        } catch (IOException | RuntimeException invalid) {
            throw new IllegalArgumentException("Invalid or oversized shared blueprint part NBT", invalid);
        }
    }

    private static boolean packable(BlockPos pos) {
        return pos.getX() >= -HORIZONTAL_RANGE && pos.getX() < HORIZONTAL_RANGE
                && pos.getY() >= -VERTICAL_RANGE && pos.getY() < VERTICAL_RANGE
                && pos.getZ() >= -HORIZONTAL_RANGE && pos.getZ() < HORIZONTAL_RANGE;
    }

    private static final class PageValidator {
        private final BlockPos size;
        private final int blocks;
        private final boolean contents;
        private final LongOpenHashSet seen;
        private int minX = Integer.MAX_VALUE;
        private int minY = Integer.MAX_VALUE;
        private int minZ = Integer.MAX_VALUE;
        private int maxX;
        private int maxY;
        private int maxZ;
        private boolean carriesContents;

        private PageValidator(BlockPos size, int blocks, boolean contents) {
            this.size = size;
            this.blocks = blocks;
            this.contents = contents;
            this.seen = new LongOpenHashSet(Math.min(blocks, BuildPlan.MAX_BLOCKS));
        }

        private void accept(BlockPos at, CompoundTag root) {
            var dimensions = Structures.validateTemplate(root);
            var cells = (ListTag) root.get("blocks");
            var states = (ListTag) root.get("palette");
            if (dimensions.getX() > BuildPlan.MAX_BLOCKS / (long) dimensions.getY() / dimensions.getZ()
                    || cells.isEmpty() || cells.size() > blocks - seen.size() || states.size() > BuildPlan.MAX_BLOCKS) {
                throw new IllegalArgumentException(
                        "Shared blueprint part exceeds its declared block or palette limits");
            }
            var palette = new BlockState[states.size()];
            var registry = BuiltInRegistries.BLOCK.asLookup();
            for (int i = 0; i < palette.length; i++) {
                if (!(states.get(i) instanceof CompoundTag state)) {
                    throw new IllegalArgumentException("Invalid shared blueprint palette entry");
                }
                palette[i] = Structures.readPaletteEntry(registry, state);
                Structures.validateState(palette[i]);
            }
            for (var value : cells) {
                if (!(value instanceof CompoundTag cell)) {
                    throw new IllegalArgumentException("Invalid shared blueprint block entry");
                }
                var relative = Structures.validateBlock(cell, dimensions, palette.length);
                int x = at.getX() + relative.getX();
                int y = at.getY() + relative.getY();
                int z = at.getZ() + relative.getZ();
                if (x < 0 || y < 0 || z < 0 || x >= size.getX() || y >= size.getY() || z >= size.getZ()) {
                    throw new IllegalArgumentException("Shared blueprint block lies outside its relative bounds");
                }
                // Flatten the bounded volume without allocating a key per block.
                if (!seen.add(((long) x * size.getZ() + z) * size.getY() + y)) {
                    throw new IllegalArgumentException("Duplicate shared blueprint block position");
                }
                minX = Math.min(minX, x);
                minY = Math.min(minY, y);
                minZ = Math.min(minZ, z);
                maxX = Math.max(maxX, x);
                maxY = Math.max(maxY, y);
                maxZ = Math.max(maxZ, z);
                if (cell.get("nbt") instanceof CompoundTag data) {
                    if (!contents) {
                        throw new IllegalArgumentException(
                                "Shared blueprint carries unrequested block entity contents");
                    }
                    Structures.validateBlockData(palette[((IntTag) cell.get("state")).getAsInt()], data);
                    carriesContents = true;
                }
            }
        }

        private void finish() {
            if (seen.size() != blocks || minX != 0 || minY != 0 || minZ != 0
                    || maxX != size.getX() - 1 || maxY != size.getY() - 1 || maxZ != size.getZ() - 1
                    || contents != carriesContents) {
                throw new IllegalArgumentException("Shared blueprint blocks do not match their bounds or metadata");
            }
        }
    }

    private static BlueprintShelf decode(Object value) {
        try {
            if (!(value instanceof CompoundTag root) || !ROOT_FIELDS.equals(root.getAllKeys())
                    || !(root.get("format") instanceof IntTag format) || format.getAsInt() != FORMAT
                    || !(root.get("catalog") instanceof LongTag catalog) || catalog.getAsLong() < 0
                    || !(root.get("entries") instanceof ListTag saved) || saved.size() > MAX_ENTRIES) {
                throw new IllegalArgumentException("Invalid shared blueprint catalog format or limits");
            }
            var shelf = new BlueprintShelf();
            var revisions = new HashSet<Long>();
            long latest = 0;
            for (var valueEntry : saved) {
                if (!(valueEntry instanceof CompoundTag tag) || !ENTRY_FIELDS.equals(tag.getAllKeys())
                        || !(tag.get("shared") instanceof StringTag sharedTag)
                        || !(tag.get("revision") instanceof LongTag revision)
                        || revision.getAsLong() > catalog.getAsLong()
                        || !(tag.get("size") instanceof ListTag size) || !(tag.get("blocks") instanceof IntTag blocks)
                        || !(tag.get("contents") instanceof ByteTag contents)
                        || (contents.getAsByte() != 0 && contents.getAsByte() != 1)
                        || !(tag.get("dataVersion") instanceof IntTag version)
                        || !(tag.get("pages") instanceof ListTag pages) || pages.size() > MAX_PARTS
                        || !(tag.get("rows") instanceof ListTag rows) || rows.size() > MAX_THUMBNAIL) {
                    throw new IllegalArgumentException("Invalid shared blueprint entry");
                }
                String shared = BlueprintPath.check(sharedTag.getAsString(), false);
                if (shelf.entries.containsKey(shared) || !revisions.add(revision.getAsLong())) {
                    throw new IllegalArgumentException("Duplicate shared blueprint path or revision");
                }
                var owner = UUIDUtil.CODEC.parse(NbtOps.INSTANCE, tag.get("owner")).result()
                        .orElseThrow(() -> new IllegalArgumentException("Invalid shared blueprint owner"));
                int remaining = MAX_BYTES - shelf.compressedBytes;
                var entry = checkedEntry(owner, shared, revision.getAsLong(), Structures.readVector(size),
                        blocks.getAsInt(),
                        contents.getAsByte() == 1, version.getAsInt(), readPages(pages, remaining), readRows(rows),
                        remaining);
                validateSavedPages(entry);
                shelf.entries.put(shared, entry);
                shelf.compressedBytes += entry.bytes;
                latest = Math.max(latest, entry.revision);
            }
            if (latest != catalog.getAsLong()) {
                throw new IllegalArgumentException("Shared blueprint catalog revision does not match its entries");
            }
            shelf.catalog = latest;
            return shelf;
        } catch (IllegalArgumentException invalid) {
            return new BlueprintShelf(invalid);
        }
    }

    private static List<Page> readPages(ListTag pages, int remaining) {
        var result = new ArrayList<Page>(pages.size());
        int budget = Math.min(MAX_ENTRY_BYTES, remaining);
        for (var value : pages) {
            if (!(value instanceof CompoundTag page) || !PAGE_FIELDS.equals(page.getAllKeys())
                    || !(page.get("at") instanceof ListTag at)) {
                throw new IllegalArgumentException("Invalid saved shared blueprint part");
            }
            if (!(page.get("data") instanceof ByteArrayTag data)) {
                throw new IllegalArgumentException("Missing saved shared blueprint part bytes");
            }
            byte[] bytes = data.getAsByteArray();
            budget -= bytes.length;
            if (budget < 0) {
                throw new IllegalArgumentException("Saved shared blueprint compressed storage limit exceeded");
            }
            result.add(new Page(Structures.readVector(at), bytes));
        }
        return result;
    }

    private static List<String> readRows(ListTag rows) {
        var result = new ArrayList<String>(rows.size());
        for (var value : rows) {
            if (!(value instanceof StringTag row)) {
                throw new IllegalArgumentException("Invalid saved shared blueprint thumbnail row");
            }
            result.add(row.getAsString());
        }
        return result;
    }

    @Override
    public synchronized CompoundTag save(CompoundTag tag, HolderLookup.Provider registries) {
        requireHealthy();
        return write(tag);
    }

    private synchronized DataResult<Dynamic<?>> encode() {
        return loadFailure == null
                ? DataResult.success(new Dynamic<>(NbtOps.INSTANCE, write(new CompoundTag())))
                : DataResult.error(loadFailure::getMessage);
    }

    private CompoundTag write(CompoundTag root) {
        root.putInt("format", FORMAT);
        root.putLong("catalog", catalog);
        var saved = new ListTag();
        for (var entry : entries.values()) {
            var tag = new CompoundTag();
            tag.putString("shared", entry.shared);
            tag.put("owner", UUIDUtil.CODEC.encodeStart(NbtOps.INSTANCE, entry.owner).getOrThrow());
            tag.putLong("revision", entry.revision);
            tag.put("size", Structures.vector(entry.size));
            tag.putInt("blocks", entry.blocks);
            tag.putBoolean("contents", entry.contents);
            tag.putInt("dataVersion", entry.dataVersion);
            var pages = new ListTag();
            for (var page : entry.pages) {
                var part = new CompoundTag();
                part.put("at", Structures.vector(page.at));
                part.putByteArray("data", page.bytes.clone());
                pages.add(part);
            }
            tag.put("pages", pages);
            var rows = new ListTag();
            entry.rows.forEach(row -> rows.add(StringTag.valueOf(row)));
            tag.put("rows", rows);
            saved.add(tag);
        }
        root.put("entries", saved);
        return root;
    }
}
