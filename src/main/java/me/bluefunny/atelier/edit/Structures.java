package me.bluefunny.atelier.edit;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonPrimitive;
import com.moulberry.axiom.restrictions.AxiomPermission;

import net.minecraft.SharedConstants;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.ByteTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.GameMasterBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;

import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.protocol.StrictJson;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.server.AtelierPermission;
import me.bluefunny.atelier.server.AtelierPermission.Decision;
import me.bluefunny.atelier.server.SelectionAccess;
import me.bluefunny.atelier.server.WorkOrigin;
import me.bluefunny.atelier.survey.WorldSurvey;

/** Server-side, bounded vanilla structure exchange without shared clipboards. */
public final class Structures {
    private static final int MAX_BYTES = AtelierPackets.MAX_STRUCTURE_BYTES;
    private static final int MAX_NBT_MEMORY = 16 * 1024 * 1024;
    private static final int MAX_EXPORT_DATA = MAX_NBT_MEMORY / 2;
    private static final int MAX_PALETTE_REPORT_LENGTH = 100_000;

    private Structures() {
    }

    public static CompletableFuture<JsonObject> export(ServerPlayer player, JsonObject args) {
        requireExportAccess(player, args);
        var bounds = Values.box(args);
        boolean preview = Values.flag(args, "preview", false);
        boolean contents = Values.flag(args, "contents", false);
        boolean load = !preview || Values.flag(args, "load", true);
        var initialContents = contentsDecision(player);
        if (contents && initialContents == Decision.UNAVAILABLE) {
            throw new AccessFailure(initialContents, "Block entity contents access changed.");
        }
        String format = Values.text(args, "format", "");
        boolean legacyPalette = preview && (format.equals("schem") || format.equals("schematic"));
        if (!WorldSurvey.fitsWindow(bounds, BuildPlan.MAX_BLOCKS)) {
            var report = new ExportReport(bounds, preview, contents, initialContents == Decision.ALLOWED);
            return CompletableFuture.completedFuture(report.fail(
                    "Region exceeds the block or chunk limit; no world data was inspected", true));
        }

        var level = WorkOrigin.level(player);
        var reading = WorldSurvey.read(player, bounds, false);
        return reading.thenCompose(view -> {
            if (load && missingChunks(view, bounds) > 0) {
                var request = WorkOrigin.axiomDecision(player, AxiomPermission.CHUNK_REQUEST);
                if (request == Decision.UNAVAILABLE) {
                    throw new AccessFailure(request, "Axiom chunk request permission changed.");
                }
                if (request == Decision.ALLOWED) {
                    return WorldSurvey.read(player, bounds, true);
                }
            }
            return CompletableFuture.completedFuture(view);
        }).thenApply(view -> {
            requireExportAccess(player, args);
            if (WorkOrigin.level(player) != level) {
                throw new IllegalStateException("Player changed worlds");
            }

            SelectionAccess.current(player).checkRead(bounds);
            var currentContents = contentsDecision(player);
            if (contents && currentContents != initialContents) {
                String changed = "Block entity contents access changed.";
                throw currentContents == Decision.ALLOWED
                        ? new AccessFailure("access_changed", changed)
                        : new AccessFailure(currentContents, changed);
            }
            var report = new ExportReport(bounds, preview, contents, currentContents == Decision.ALLOWED);
            int missing = missingChunks(view, bounds);
            if (missing != 0) {
                report.result.addProperty("missingChunks", missing);
                return report.fail("Structure page contains unloaded chunks", false);
            }
            var palette = new ListTag();
            var indices = new LinkedHashMap<BlockState, Integer>();
            var stateCounts = legacyPalette ? new LinkedHashMap<BlockState, Integer>() : null;
            var blocks = new ListTag();
            long dataSize = 0;
            String issue = null;

            for (var pos : bounds) {
                var chunk = view.chunk(pos);
                report.blocks++;
                var state = chunk.getBlockState(pos);
                if (restricted(state.getBlock())) {
                    report.unsupportedBlocks++;
                    count(report.unsupportedBlockTypes, state);
                    if (issue == null) {
                        issue = "Restricted structure block at " + pos.toShortString();
                    }
                    continue;
                }

                if (stateCounts != null) {
                    stateCounts.merge(state, 1, Integer::sum);
                }
                var block = new CompoundTag();
                block.put("pos", vector(pos.subtract(bounds.min())));
                block.putInt("state", indices.computeIfAbsent(state, key -> {
                    palette.add(NbtUtils.writeBlockState(key));
                    return palette.size() - 1;
                }));
                try {
                    var entity = BlockImage.liveEntity(chunk, pos, state);
                    if (entity != null) {
                        report.entities++;
                        if (contents && report.allowedContents) {
                            String type = requireContainer(state);
                            if (!type.equals(String.valueOf(
                                    BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(entity.getType())))) {
                                throw new IllegalArgumentException("Unexpected block entity type");
                            }
                            CompoundTag data;
                            try {
                                data = entity.saveWithoutMetadata(level.registryAccess());
                            } catch (RuntimeException failure) {
                                throw new IllegalArgumentException("Could not serialize block entity contents");
                            }
                            data.putString("id", type);
                            validateBlockData(state, data);
                            dataSize += data.sizeInBytes();
                            if (dataSize <= MAX_EXPORT_DATA) {
                                block.put("nbt", data);
                            }
                        } else {
                            report.omitted++;
                            count(report.omittedTypes, state);
                        }
                    }
                } catch (IllegalArgumentException failure) {
                    report.unsupported++;
                    count(report.unsupportedTypes, state);
                    if (issue == null) {
                        issue = failure instanceof BlockImage.EntityUnavailable
                                ? failure.getMessage()
                                : failure.getMessage() + " at " + pos.toShortString();
                    }
                }

                blocks.add(block);
            }

            report.result.addProperty("blockEntityDataBytes", dataSize);
            if (stateCounts != null) {
                var encoded = new JsonObject();
                long length = 0;
                for (var entry : stateCounts.entrySet()) {
                    String state = BlockStateParser.serialize(entry.getKey());
                    // Budget the serialized key, JSON separators and the number of cells.
                    length += state.length() + 10L;
                    if (length > MAX_PALETTE_REPORT_LENGTH) {
                        return report.fail("Palette report exceeds the response limit for one page", true);
                    }
                    encoded.addProperty(state, entry.getValue());
                }
                report.result.add("palette", encoded);
            }
            if (issue != null) {
                return report.fail(issue, false);
            }
            if (contents && !report.allowedContents) {
                return report.fail("Contents permission unavailable; no block entity data was inspected", false);
            }

            var root = new CompoundTag();
            root.putInt("DataVersion", currentVersion());
            root.put("size", vector(bounds.max().subtract(bounds.min()).offset(1, 1, 1)));
            root.put("palette", palette);
            root.put("blocks", blocks);
            root.put("entities", new ListTag());
            if (dataSize > MAX_EXPORT_DATA) {
                return report.fail("Block entity data exceeds the 8 MiB export limit for one page", true);
            }
            if (root.sizeInBytes() > MAX_NBT_MEMORY) {
                return report.fail("Structure exceeds the NBT memory limit for one page", true);
            }

            var compressed = new CompressedPage(preview);
            try {
                NbtIo.writeCompressed(root, compressed);
            } catch (IOException e) {
                throw new IllegalArgumentException("Could not encode structure", e);
            }
            if (compressed.count > MAX_BYTES) {
                report.result.addProperty("compressedBytes", compressed.count);
                return report.fail("Compressed structure exceeds 120000 bytes", true);
            }

            report.result.addProperty("compressedBytes", compressed.count);
            if (compressed.bytes != null) {
                report.result.addProperty("data", Base64.getEncoder().encodeToString(compressed.bytes.toByteArray()));
            }
            report.result.addProperty("ready", true);
            return report.summary();
        });
    }

    private static int missingChunks(WorldSurvey view, BlockBox bounds) {
        var min = bounds.min();
        var max = bounds.max();
        var cell = new BlockPos.MutableBlockPos();
        int missing = 0;
        for (int x = min.getX() >> 4; x <= max.getX() >> 4; x++) {
            for (int z = min.getZ() >> 4; z <= max.getZ() >> 4; z++) {
                cell.set(Math.max(x << 4, min.getX()), min.getY(), Math.max(z << 4, min.getZ()));
                if (view.chunk(cell) == null) {
                    missing++;
                }
            }
        }
        return missing;
    }

    private static final class CompressedPage extends OutputStream {
        final ByteArrayOutputStream bytes;
        long count;

        CompressedPage(boolean preview) {
            bytes = preview ? null : new ByteArrayOutputStream();
        }

        @Override
        public void write(int value) {
            if (++count <= MAX_BYTES && bytes != null) {
                bytes.write(value);
            }
        }

        @Override
        public void write(byte[] value, int offset, int length) {
            count += length;
            if (count <= MAX_BYTES && bytes != null) {
                bytes.write(value, offset, length);
            }
        }
    }

    private static final class ExportReport {
        final BlockBox bounds;
        final boolean preview;
        final boolean allowedContents;
        final JsonObject result = new JsonObject();
        final JsonObject omittedTypes = new JsonObject();
        final JsonObject unsupportedTypes = new JsonObject();
        final JsonObject unsupportedBlockTypes = new JsonObject();
        int blocks;
        int entities;
        int omitted;
        int unsupported;
        int unsupportedBlocks;

        ExportReport(BlockBox bounds, boolean preview, boolean contents, boolean allowedContents) {
            this.bounds = bounds;
            this.preview = preview;
            this.allowedContents = allowedContents;
            result.addProperty("preview", preview);
            result.add("bounds", Values.box(bounds));
            result.addProperty("contents", contents);
            result.addProperty("contentsPermission", allowedContents);
            result.addProperty("entitiesOmitted", true);
            result.addProperty("entityCount", "not inspected");
            result.addProperty("dataVersion", currentVersion());
            result.addProperty("limitations",
                    "Entities are omitted. Only chest, trapped chest and barrel item data is supported."
                            + " Import needs the same data version and skips air unless enabled.");
        }

        JsonObject fail(String issue, boolean splittable) {
            result.addProperty("ready", false);
            result.addProperty("reason", issue);
            if (!preview) {
                result.addProperty("error", issue);
            }
            if (splittable) {
                var parts = split(bounds);
                if (!parts.isEmpty()) {
                    result.add("suggestedParts", parts);
                }
            }
            return summary();
        }

        JsonObject summary() {
            result.addProperty("blocks", blocks);
            result.addProperty("materialsOmitted", unsupportedBlocks);
            result.addProperty("blockEntities", entities);
            result.addProperty("blockEntityContentsOmitted", omitted);
            result.add("omittedBlockEntityTypes", omittedTypes);
            result.addProperty("unsupportedBlockEntities", unsupported);
            result.add("unsupportedBlockEntityTypes", unsupportedTypes);
            result.addProperty("unsupportedBlocks", unsupportedBlocks);
            result.add("unsupportedBlockTypes", unsupportedBlockTypes);
            return result;
        }
    }

    private static void count(JsonObject types, BlockState state) {
        String type = BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
        types.addProperty(type, types.has(type) ? types.get(type).getAsInt() + 1 : 1);
    }

    public static void requireExportAccess(ServerPlayer player, JsonObject args) {
        require(transferDecision(player, false), "Atelier or Axiom structure export access is unavailable.");
        if (!Values.flag(args, "preview", false) && Values.flag(args, "contents", false)) {
            require(contentsDecision(player), "Block entity contents require structure contents and Axiom chunk data"
                    + " permission");
        }
    }

    public static boolean canReadContents(ServerPlayer player) {
        return contentsDecision(player) == Decision.ALLOWED;
    }

    public static Decision contentsDecision(ServerPlayer player) {
        return contentsDecision(player, AxiomPermission.CHUNK_REQUESTBLOCKENTITY);
    }

    private static Decision contentsDecision(ServerPlayer player, AxiomPermission permission) {
        var contents = AtelierPermission.STRUCTURE_CONTENTS.decision(player);
        return contents == Decision.DENIED
                ? contents
                : contents.and(WorkOrigin.axiomPermissionDecision(player, permission));
    }

    public static boolean hasContentsPermission(ServerPlayer player) {
        return AtelierPermission.STRUCTURE_CONTENTS.allowed(player);
    }

    private static JsonArray split(BlockBox bounds) {
        var result = new JsonArray();
        var min = bounds.min();
        var max = bounds.max();
        long x = (long) max.getX() - min.getX();
        long y = (long) max.getY() - min.getY();
        long z = (long) max.getZ() - min.getZ();
        if (x == 0 && y == 0 && z == 0) {
            return result;
        }

        BlockPos firstMax;
        BlockPos secondMin;
        if (x >= y && x >= z) {
            int mid = (int) (min.getX() + x / 2);
            firstMax = new BlockPos(mid, max.getY(), max.getZ());
            secondMin = new BlockPos(mid + 1, min.getY(), min.getZ());
        } else if (y >= z) {
            int mid = (int) (min.getY() + y / 2);
            firstMax = new BlockPos(max.getX(), mid, max.getZ());
            secondMin = new BlockPos(min.getX(), mid + 1, min.getZ());
        } else {
            int mid = (int) (min.getZ() + z / 2);
            firstMax = new BlockPos(max.getX(), max.getY(), mid);
            secondMin = new BlockPos(min.getX(), min.getY(), mid + 1);
        }

        result.add(Values.box(BlockBox.of(min, firstMax)));
        result.add(Values.box(BlockBox.of(secondMin, max)));
        return result;
    }

    public static BuildPlan importPlan(ServerPlayer player, JsonObject args) {
        var page = decode(player, args, Values.point(args, "at"));
        return BuildPlan.imported(page.blocks(), importOptions(args, page.contents()));
    }

    record DecodedPage(Map<BlockPos, BlockImage> blocks, boolean contents, int compressedBytes) {
    }

    static JsonObject importOptions(JsonObject args, boolean contents) {
        if (contents || !Values.flag(args, "contents", false)) {
            return args;
        }
        var options = args.deepCopy();
        options.remove("contents");
        return options;
    }

    static DecodedPage decode(ServerPlayer player, JsonObject args, BlockPos at) {
        return decode(player, args, at, false);
    }

    static DecodedPage decode(ServerPlayer player, JsonObject args, BlockPos at, boolean sharing) {
        boolean contents = Values.flag(args, "contents", false);
        boolean air = sharing || Values.flag(args, "air", false);
        ImportAccess.BLOCKS.require(player);
        String encoded = Values.required(args, "data");
        if (encoded.length() > ((MAX_BYTES + 2) / 3) * 4) {
            throw new IllegalArgumentException("Compressed structure exceeds 120000 bytes");
        }

        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(encoded);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Invalid structure base64", e);
        }
        if (bytes.length > MAX_BYTES) {
            throw new IllegalArgumentException("Compressed structure exceeds 120000 bytes");
        }

        CompoundTag root;
        try {
            root = NbtIo.readCompressed(new ByteArrayInputStream(bytes), NbtAccounter.create(MAX_NBT_MEMORY));
        } catch (IOException | RuntimeException e) {
            throw new IllegalArgumentException("Invalid or oversized structure NBT", e);
        }
        var size = validateTemplate(root);
        if (size.getX() > BuildPlan.MAX_BLOCKS / (long) size.getY() / size.getZ()) {
            throw new IllegalArgumentException("Structure page exceeds 32768 positions");
        }

        var list = (ListTag) root.get("blocks");
        if (list.size() > BuildPlan.MAX_BLOCKS) {
            throw new IllegalArgumentException("Structure page exceeds 32768 blocks");
        }
        var paletteTag = (ListTag) root.get("palette");
        if (paletteTag.size() > BuildPlan.MAX_BLOCKS) {
            throw new IllegalArgumentException("Structure page exceeds 32768 palette entries");
        }
        var palette = new BlockState[paletteTag.size()];
        var registry = WorkOrigin.level(player).registryAccess().lookupOrThrow(Registries.BLOCK);
        Map<BlockPos, BlockImage> blocks = new LinkedHashMap<>();
        var seen = new HashSet<BlockPos>();
        boolean carriesContents = false;

        for (var tag : list) {
            if (!(tag instanceof CompoundTag block)) {
                throw new IllegalArgumentException("Invalid block entry");
            }
            var relative = validateBlock(block, size, palette.length);
            int index = ((IntTag) block.get("state")).getAsInt();
            BlockPos pos;
            try {
                pos = new BlockPos(Math.addExact(at.getX(), relative.getX()), Math.addExact(at.getY(), relative.getY()),
                        Math.addExact(at.getZ(), relative.getZ()));
            } catch (ArithmeticException overflow) {
                throw new IllegalArgumentException("Structure page position is outside the integer coordinate range",
                        overflow);
            }
            if (!seen.add(pos)) {
                throw new IllegalArgumentException("Duplicate block position");
            }

            var state = palette[index];
            if (state == null) {
                if (!(paletteTag.get(index) instanceof CompoundTag entry)) {
                    throw new IllegalArgumentException("Invalid palette entry at " + pos.toShortString());
                }
                try {
                    state = readPaletteEntry(registry, entry);
                    validateState(state);
                } catch (IllegalArgumentException failure) {
                    throw new IllegalArgumentException(failure.getMessage() + " at " + pos.toShortString());
                }
                palette[index] = state;
            }

            CompoundTag data = null;
            if (block.get("nbt") instanceof CompoundTag input) {
                if (!contents) {
                    throw new IllegalArgumentException("Structure page carries unrequested block entity contents at "
                            + pos.toShortString());
                }
                if (!carriesContents) {
                    ImportAccess.CONTENTS.require(player);
                }
                try {
                    validateBlockData(state, input);
                } catch (IllegalArgumentException failure) {
                    throw new IllegalArgumentException(failure.getMessage() + " at " + pos.toShortString());
                }
                carriesContents = true;
                data = input;
                if (sharing) {
                    // Shared pages retain the validated payload, including empty codec fields.
                    data.putString("id", requireContainer(state));
                } else {
                    data.remove("id");
                }
                data.remove("x");
                data.remove("y");
                data.remove("z");
            }

            if (air || !state.isAir()) {
                blocks.put(pos, new BlockImage(state, data));
            }
        }
        if (sharing) {
            return new DecodedPage(blocks, carriesContents, bytes.length);
        }
        // Template storage order alternates chunks on every row. Keep local order within each chunk.
        var ordered = new LinkedHashMap<BlockPos, BlockImage>();
        blocks.entrySet().stream().sorted(Comparator.comparingLong(entry -> ChunkPos.asLong(entry.getKey())))
                .forEachOrdered(entry -> ordered.put(entry.getKey(), entry.getValue()));
        return new DecodedPage(ordered, carriesContents, bytes.length);
    }

    static byte[] encodeSharedPage(DecodedPage page, BlockPos origin, BlockPos size) {
        var palette = new ListTag();
        var indices = new LinkedHashMap<BlockState, Integer>();
        var blocks = new ListTag();
        page.blocks().entrySet().stream().sorted(Comparator.comparingLong(entry -> entry.getKey().asLong()))
                .forEachOrdered(entry -> {
                    var image = entry.getValue();
                    var block = new CompoundTag();
                    block.put("pos", vector(entry.getKey().subtract(origin)));
                    block.putInt("state", indices.computeIfAbsent(image.state(), state -> {
                        palette.add(NbtUtils.writeBlockState(state));
                        return palette.size() - 1;
                    }));
                    if (image.data() != null) {
                        block.put("nbt", image.data());
                    }
                    blocks.add(block);
                });
        var root = new CompoundTag();
        root.putInt("DataVersion", currentVersion());
        root.put("size", vector(size));
        root.put("palette", palette);
        root.put("blocks", blocks);
        if (root.sizeInBytes() > MAX_NBT_MEMORY) {
            throw new IllegalArgumentException("Normalized blueprint page exceeds the NBT memory limit");
        }
        var compressed = new CompressedPage(false);
        try {
            NbtIo.writeCompressed(root, compressed);
        } catch (IOException failure) {
            throw new IllegalArgumentException("Could not encode blueprint page", failure);
        }
        if (compressed.count > MAX_BYTES) {
            throw new IllegalArgumentException("Normalized blueprint page exceeds 120000 compressed bytes");
        }
        return compressed.bytes.toByteArray();
    }

    public enum ImportAccess {
        NONE,
        BLOCKS,
        CONTENTS;

        static ImportAccess of(JsonObject args) {
            return Values.flag(args, "contents", false) ? CONTENTS : BLOCKS;
        }

        public boolean allowed(ServerPlayer player) {
            return decision(player) == Decision.ALLOWED;
        }

        public Decision decision(ServerPlayer player) {
            if (this == NONE) {
                return Decision.ALLOWED;
            }
            var transfer = transferDecision(player, true);
            return this == CONTENTS && transfer != Decision.DENIED
                    ? transfer.and(contentsDecision(player, AxiomPermission.BUILD_NBT))
                    : transfer;
        }

        public void require(ServerPlayer player) {
            Structures.require(decision(player), this == CONTENTS
                    ? "Importing block entity contents requires structure contents and Axiom NBT write permissions."
                    : "Atelier or Axiom structure import access is unavailable.");
        }
    }

    private static Decision transferDecision(ServerPlayer player, boolean importing) {
        var transfer = (importing ? AtelierPermission.STRUCTURE_IMPORT : AtelierPermission.STRUCTURE_EXPORT)
                .decision(player);
        if (transfer != Decision.DENIED) {
            transfer = transfer.and(importing ? NativeBatch.buildDecision(player) : WorldSurvey.readDecision(player));
        }
        return transfer == Decision.DENIED
                ? transfer
                : transfer.and(WorkOrigin.axiomDecision(player,
                        importing ? AxiomPermission.CAN_IMPORT_BLOCKS : AxiomPermission.CAN_EXPORT_BLOCKS));
    }

    static void require(Decision decision, String denied) {
        if (decision != Decision.ALLOWED) {
            throw new AccessFailure(decision, denied);
        }
    }

    public static final class AccessFailure extends IllegalArgumentException {
        private final String code;

        private AccessFailure(Decision decision, String denied) {
            this(decision == Decision.UNAVAILABLE ? "access_pending" : "access_revoked",
                    decision == Decision.UNAVAILABLE ? "Structure permissions are temporarily unverifiable." : denied);
        }

        private AccessFailure(String code, String message) {
            super(message);
            this.code = code;
        }

        public String code() {
            return code;
        }
    }

    private static <T extends Tag> T requireTag(CompoundTag tag, String key, Class<T> type, String message) {
        var value = tag.get(key);
        if (!type.isInstance(value)) {
            throw new IllegalArgumentException(message);
        }
        return type.cast(value);
    }

    public static BlockPos validateTemplate(CompoundTag root) {
        if (!(root.get("DataVersion") instanceof IntTag version)) {
            throw new IllegalArgumentException("Structure is missing an integer DataVersion");
        }
        if (version.getAsInt() != currentVersion()) {
            throw new IllegalArgumentException("Structure DataVersion " + version.getAsInt()
                    + " cannot be imported into world DataVersion " + currentVersion());
        }
        if (root.contains("palettes")) {
            throw new IllegalArgumentException("Multiple palettes are unsupported");
        }
        for (var key : root.getAllKeys()) {
            switch (key) {
                case "DataVersion", "size", "palette", "blocks", "entities" -> {
                }
                default -> throw new IllegalArgumentException("Unsupported structure field: " + key);
            }
        }
        if (root.contains("entities")
                && (!(root.get("entities") instanceof ListTag entities) || !entities.isEmpty())) {
            throw new IllegalArgumentException("Ordinary entities cannot be imported from structures");
        }

        var size = readVector(requireTag(root, "size", ListTag.class, "Missing size"));
        if (size.getX() <= 0 || size.getY() <= 0 || size.getZ() <= 0) {
            throw new IllegalArgumentException("Invalid structure dimensions");
        }
        int paletteSize = requireTag(root, "palette", ListTag.class, "Missing palette").size();
        var blocks = requireTag(root, "blocks", ListTag.class, "Missing blocks");
        if (paletteSize == 0 && !blocks.isEmpty()) {
            throw new IllegalArgumentException("Missing states for structure blocks");
        }
        return size;
    }

    public static BlockPos validateBlock(CompoundTag block, BlockPos size, int paletteSize) {
        for (var key : block.getAllKeys()) {
            if (!key.equals("pos") && !key.equals("state") && !key.equals("nbt")) {
                throw new IllegalArgumentException("Unsupported structure block field: " + key);
            }
        }
        var pos = readVector(requireTag(block, "pos", ListTag.class, "Missing block position"));
        if (pos.getX() < 0 || pos.getY() < 0 || pos.getZ() < 0
                || pos.getX() >= size.getX() || pos.getY() >= size.getY() || pos.getZ() >= size.getZ()) {
            throw new IllegalArgumentException("Block position outside structure");
        }
        if (!(block.get("state") instanceof IntTag index) || index.getAsInt() < 0 || index.getAsInt() >= paletteSize) {
            throw new IllegalArgumentException("Invalid palette index");
        }
        if (block.contains("nbt") && !(block.get("nbt") instanceof CompoundTag)) {
            throw new IllegalArgumentException("Invalid block data");
        }
        return pos;
    }

    public static BlockState readPaletteEntry(HolderLookup<Block> registry, CompoundTag entry) {
        for (var key : entry.getAllKeys()) {
            if (!key.equals("Name") && !key.equals("Properties")) {
                throw new IllegalArgumentException("Unsupported palette field: " + key);
            }
        }
        var id = readId(entry, "Name");
        var block = registry.get(ResourceKey.create(Registries.BLOCK, id))
                .orElseThrow(() -> new IllegalArgumentException("Unknown structure block: " + id)).value();
        var state = block.defaultBlockState();
        if (entry.contains("Properties")) {
            var properties = requireTag(entry, "Properties", CompoundTag.class, "Invalid block properties");
            for (var key : properties.getAllKeys()) {
                var property = block.getStateDefinition().getProperty(key);
                if (property == null) {
                    throw new IllegalArgumentException("Unknown property " + key + " for " + id);
                }
                String value = requireTag(properties, key, StringTag.class, "Invalid property value: " + key)
                        .getAsString();
                state = withProperty(state, property, value);
            }
        }
        return state;
    }

    private static <T extends Comparable<T>> BlockState withProperty(BlockState state, Property<T> property,
            String value) {
        return state.setValue(property, property.getValue(value)
                .orElseThrow(() -> new IllegalArgumentException("Invalid property value: " + property.getName())));
    }

    public static void validateState(BlockState state) {
        if (restricted(state.getBlock())) {
            throw new IllegalArgumentException("Restricted structure block");
        }
    }

    private static boolean restricted(Block block) {
        return block instanceof GameMasterBlock || block == Blocks.JIGSAW || block == Blocks.STRUCTURE_VOID;
    }

    private static String requireContainer(BlockState state) {
        if (state.is(Blocks.CHEST)) {
            return "minecraft:chest";
        }
        if (state.is(Blocks.TRAPPED_CHEST)) {
            return "minecraft:trapped_chest";
        }
        if (state.is(Blocks.BARREL)) {
            return "minecraft:barrel";
        }
        throw new IllegalArgumentException("Only chest, trapped chest and barrel contents are supported");
    }

    public static void validateBlockData(BlockState state, CompoundTag data) {
        String type = requireContainer(state);
        for (var key : data.getAllKeys()) {
            var value = data.get(key);
            boolean supported = switch (key) {
                case "id" -> value instanceof StringTag id && type.equals(id.getAsString());
                case "x", "y", "z" -> value instanceof IntTag;
                case "components" -> value instanceof CompoundTag components && components.isEmpty();
                case "Items" -> value instanceof ListTag;
                default -> false;
            };
            if (!supported) {
                throw new IllegalArgumentException("Unsupported block entity field: " + key);
            }
        }

        if (!(data.get("Items") instanceof ListTag items)) {
            return; // The field is absent; a present tag already passed the type check above.
        }
        int slots = 0;
        for (var value : items) {
            if (!(value instanceof CompoundTag item) || !(item.get("Slot") instanceof ByteTag slot)
                    || slot.getAsByte() < 0 || slot.getAsByte() >= 27) {
                throw new IllegalArgumentException("Invalid inventory slot");
            }
            int mask = 1 << slot.getAsByte();
            if ((slots & mask) != 0) {
                throw new IllegalArgumentException("Duplicate inventory slot");
            }
            slots |= mask;
            validateItem(item);
        }
    }

    private static ResourceLocation readId(CompoundTag entry, String key) {
        var id = entry.get(key) instanceof StringTag name ? ResourceLocation.tryParse(name.getAsString()) : null;
        if (id == null || id.getPath().isEmpty()) {
            throw new IllegalArgumentException("Invalid resource identifier: " + key);
        }
        return id;
    }

    private static void validateItem(CompoundTag stack) {
        var id = readId(stack, "id");
        var item = BuiltInRegistries.ITEM.getOptional(id)
                .orElseThrow(() -> new IllegalArgumentException("Unknown inventory item: " + id));
        if (item == Items.AIR || item == Items.COMMAND_BLOCK_MINECART || item == Items.DEBUG_STICK
                || item instanceof BlockItem block && restricted(block.getBlock())) {
            throw new IllegalArgumentException("Restricted inventory item: " + id);
        }
        for (var key : stack.getAllKeys()) {
            var value = stack.get(key);
            boolean supported = switch (key) {
                case "Slot", "id" -> true;
                case "count" -> value instanceof IntTag count && count.getAsInt() > 0 && count.getAsInt() <= 99;
                case "components" -> value instanceof CompoundTag;
                default -> false;
            };
            if (!supported) {
                throw new IllegalArgumentException("Unsupported inventory field: " + key);
            }
        }
        if (!(stack.get("components") instanceof CompoundTag components)) {
            return; // The field is absent; a present tag already passed the type check above.
        }
        for (var key : components.getAllKeys()) {
            var value = components.get(key);
            boolean supported = switch (key) {
                case "minecraft:custom_name", "minecraft:item_name" -> plainText(value);
                case "minecraft:lore" -> value instanceof ListTag lines && plainLore(lines);
                case "minecraft:damage", "minecraft:max_damage", "minecraft:max_stack_size",
                        "minecraft:repair_cost" ->
                    value instanceof IntTag;
                case "minecraft:dyed_color" -> value instanceof IntTag
                        || value instanceof CompoundTag color && color.get("rgb") instanceof IntTag
                                && tooltipOnly(color, "rgb");
                case "minecraft:enchantment_glint_override" -> value instanceof ByteTag;
                case "minecraft:unbreakable" -> value instanceof CompoundTag flags && tooltipOnly(flags, null);
                case "minecraft:enchantments", "minecraft:stored_enchantments" ->
                    value instanceof CompoundTag enchantments && plainEnchantments(enchantments);
                default -> false;
            };
            if (!supported) {
                throw new IllegalArgumentException("Unsupported item component: " + key);
            }
        }
    }

    // The legacy container codecs can store the value together with a tooltip flag.
    private static boolean tooltipOnly(CompoundTag data, String field) {
        for (var key : data.getAllKeys()) {
            if (!key.equals(field) && (!key.equals("show_in_tooltip")
                    || !(data.get(key) instanceof ByteTag flag) || flag.getAsByte() < 0 || flag.getAsByte() > 1)) {
                return false;
            }
        }
        return true;
    }

    private static boolean plainEnchantments(CompoundTag data) {
        var levels = data;
        if (data.contains("levels")) {
            if (!(data.get("levels") instanceof CompoundTag wrapped) || !tooltipOnly(data, "levels")) {
                return false;
            }
            levels = wrapped;
        }
        for (var key : levels.getAllKeys()) {
            var id = ResourceLocation.tryParse(key);
            if (id == null || id.getPath().isEmpty() || !(levels.get(key) instanceof IntTag)) {
                return false;
            }
        }
        return true;
    }

    private static boolean plainLore(ListTag lines) {
        for (var line : lines) {
            if (!plainText(line)) {
                return false;
            }
        }
        return true;
    }

    // 1.21.1 stores item text as a JSON string. Validate the decoded tree, not the outer string alone.
    private static boolean plainText(Tag value) {
        if (!(value instanceof StringTag string) || !fitsNbtString(string.getAsString())) {
            return false;
        }
        try {
            return plainText(StrictJson.parse(string.getAsString()), 0);
        } catch (JsonParseException invalid) {
            return false;
        }
    }

    private static boolean plainText(JsonElement value, int depth) {
        if (depth > 128) {
            return false;
        }
        if (value instanceof JsonPrimitive string) {
            return string.isString();
        }
        if (value instanceof JsonArray list) {
            return !list.isEmpty() && plainTextList(list, depth + 1);
        }
        if (!(value instanceof JsonObject text) || text.has("text") == text.has("translate")) {
            return false;
        }

        for (var field : text.entrySet()) {
            var element = field.getValue();
            boolean allowed = switch (field.getKey()) {
                case "text", "translate", "fallback", "color", "font", "insertion" ->
                    element instanceof JsonPrimitive string && string.isString();
                case "bold", "italic", "underlined", "strikethrough", "obfuscated" ->
                    element instanceof JsonPrimitive flag && flag.isBoolean();
                case "extra", "with" -> element instanceof JsonArray parts && plainTextList(parts, depth + 1);
                default -> false;
            };
            if (!allowed) {
                return false;
            }
        }
        return true;
    }

    private static boolean fitsNbtString(String value) {
        if (value.length() <= 65535 / 3) {
            return true;
        }
        int bytes = 0;
        for (int i = 0; i < value.length() && bytes <= 65535; i++) {
            char c = value.charAt(i);
            bytes += c > 0 && c <= 127 ? 1 : c <= 2047 ? 2 : 3;
        }
        return bytes <= 65535;
    }

    private static boolean plainTextList(JsonArray list, int depth) {
        for (var part : list) {
            if (!plainText(part, depth)) {
                return false;
            }
        }
        return true;
    }

    public static int currentVersion() {
        return SharedConstants.getCurrentVersion().getDataVersion().getVersion();
    }

    public static ListTag vector(BlockPos pos) {
        var result = new ListTag();
        result.add(IntTag.valueOf(pos.getX()));
        result.add(IntTag.valueOf(pos.getY()));
        result.add(IntTag.valueOf(pos.getZ()));
        return result;
    }

    public static BlockPos readVector(ListTag list) {
        if (list.size() != 3 || !(list.get(0) instanceof IntTag x) || !(list.get(1) instanceof IntTag y)
                || !(list.get(2) instanceof IntTag z)) {
            throw new IllegalArgumentException("Expected three integer coordinates");
        }
        return new BlockPos(x.getAsInt(), y.getAsInt(), z.getAsInt());
    }
}
