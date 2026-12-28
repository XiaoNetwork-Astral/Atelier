package me.bluefunny.atelier.edit;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.moulberry.axiom.restrictions.AxiomPermission;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.GameMasterBlock;
import net.minecraft.world.level.block.state.BlockState;

import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.server.AtelierPermission;
import me.bluefunny.atelier.server.WorkOrigin;
import me.bluefunny.atelier.survey.WorldSurvey;

/** Server-side, bounded vanilla structure exchange without shared clipboards. */
public final class Structures {
    private static final int MAX_BYTES = AtelierPackets.MAX_STRUCTURE_BYTES;
    private static final int MAX_NBT_MEMORY = 16 * 1024 * 1024;

    private Structures() {
    }

    public static CompletableFuture<JsonObject> export(ServerPlayer player, JsonObject args) {
        var bounds = Values.box(args);
        boolean preview = Values.flag(args, "preview", false);
        boolean contents = Values.flag(args, "contents", false);
        authorize(player, false, preview ? false : contents);
        try {
            WorldSurvey.validateVolume(bounds, BuildPlan.MAX_BLOCKS);
        } catch (IllegalArgumentException e) {
            if (!preview) {
                throw e;
            }

            var result = previewBase(bounds, contents, canReadContents(player));
            result.addProperty("ready", false);
            result.addProperty("reason", "Region exceeds the 32768 block limit; no world data was inspected");
            result.add("suggestedParts", split(bounds));
            result.addProperty("sliceInstructions",
                    "Preview each inclusive part again; split further if it exceeds a limit, then export each part" +
                            " separately with a distinct name.");
            return CompletableFuture.completedFuture(result);
        }

        var level = WorkOrigin.level(player);
        return WorldSurvey.read(player, bounds, true).thenApply(view -> {
            authorize(player, false, preview ? false : contents);
            if (WorkOrigin.level(player) != level) {
                throw new IllegalStateException("Player changed worlds");
            }

            var palette = new ListTag();
            var indices = new LinkedHashMap<BlockState, Integer>();
            var blocks = new ListTag();
            int entities = 0;
            int omitted = 0;
            int unsupported = 0;
            boolean allowedContents = canReadContents(player);
            var omittedTypes = new JsonObject();
            long dataSize = 0;

            for (var pos : bounds) {
                var chunk = view.chunk(pos);
                if (chunk == null || !NativeBatch.mayEdit(player, pos)) {
                    throw new IllegalArgumentException("Region unavailable or inaccessible: " + pos.toShortString());
                }

                var state = chunk.getBlockState(pos);
                checkState(state);
                int index = indices.computeIfAbsent(state, key -> {
                    palette.add(NbtUtils.writeBlockState(key));
                    return palette.size() - 1;
                });
                var block = new CompoundTag();
                block.put("pos", vector(pos.subtract(bounds.min())));
                block.putInt("state", index);
                if (state.hasBlockEntity()) {
                    entities++;
                    var entity = chunk.getBlockEntity(pos);
                    if (entity == null) {
                        throw new IllegalArgumentException("Missing block entity at " + pos.toShortString());
                    }
                    if (contents && (!preview || allowedContents)) {
                        if (preview) {
                            try {
                                checkContainer(state);
                                checkData(entity.saveWithoutMetadata(level.registryAccess()));
                            } catch (IllegalArgumentException e) {
                                unsupported++;

                                String type = BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
                                omittedTypes.addProperty(type,
                                        omittedTypes.has(type) ? omittedTypes.get(type).getAsInt() + 1 : 1);
                                continue;
                            }
                        }

                        checkContainer(state);
                        var data = entity.saveWithoutMetadata(level.registryAccess());
                        checkData(data);
                        dataSize += data.sizeInBytes();
                        if (dataSize > MAX_NBT_MEMORY / 2) {
                            throw new IllegalArgumentException("Block entity data exceeds the export memory limit");
                        }

                        var metadata = entity.saveWithFullMetadata(level.registryAccess());
                        if (metadata.contains("id", Tag.TAG_STRING)) {
                            data.putString("id", metadata.getString("id"));
                        }
                        block.put("nbt", data);
                    } else {
                        omitted++;
                        String type = BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
                        omittedTypes.addProperty(type,
                                omittedTypes.has(type) ? omittedTypes.get(type).getAsInt() + 1 : 1);
                    }
                }

                blocks.add(block);
            }
            if (preview && (unsupported > 0 || contents && !allowedContents)) {
                var result = previewBase(bounds, contents, allowedContents);
                result.addProperty("ready", false);
                result.addProperty("blockEntities", entities);
                result.add("omittedBlockEntityTypes", omittedTypes);
                result.addProperty("unsupportedBlockEntities", unsupported);
                result.addProperty("reason",
                        unsupported > 0
                                ? "Some block entity data is unsupported; compressed size is unavailable"
                                : "Contents permission unavailable; compressed size is unavailable");
                return result;
            }

            var root = new CompoundTag();
            root.putInt("DataVersion", currentVersion());
            root.put("size", vector(bounds.max().subtract(bounds.min()).offset(1, 1, 1)));
            root.put("palette", palette);
            root.put("blocks", blocks);
            root.put("entities", new ListTag());
            try {
                var bytes = new ByteArrayOutputStream();
                var count = new long[1];
                NbtIo.writeCompressed(root, new OutputStream() {
                    @Override
                    public void write(int value) throws IOException {
                        count[0]++;
                        if (count[0] <= MAX_BYTES) {
                            bytes.write(value);
                        } else if (!preview) {
                            throw new IOException("Compressed structure exceeds 120000 bytes");
                        }
                    }

                    @Override
                    public void write(byte[] value, int offset, int length) throws IOException {
                        long next = count[0] + length;
                        if (next <= MAX_BYTES) {
                            bytes.write(value, offset, length);
                        } else if (!preview) {
                            throw new IOException("Compressed structure exceeds 120000 bytes");
                        }

                        count[0] = next;
                    }
                });
                if (preview) {
                    var result = previewBase(bounds, contents, allowedContents);
                    result.addProperty("ready", count[0] <= MAX_BYTES);
                    result.addProperty("compressedBytes", count[0]);
                    result.addProperty("blocks", blocks.size());
                    result.addProperty("materialsOmitted", 0);
                    result.addProperty("blockEntities", entities);
                    result.addProperty("blockEntityContentsOmitted", omitted);
                    result.add("omittedBlockEntityTypes", omittedTypes);
                    if (count[0] > MAX_BYTES) {
                        result.addProperty("reason", "Compressed structure exceeds 120000 bytes");
                        result.add("suggestedParts", split(bounds));
                        result.addProperty("sliceInstructions",
                                "Preview each inclusive part again; split further if it exceeds a limit, then export" +
                                        " each part separately with a distinct name. A single oversized block" +
                                        " cannot be split.");
                    }

                    return result;
                }
                var result = new JsonObject();
                result.addProperty("data", Base64.getEncoder().encodeToString(bytes.toByteArray()));
                result.addProperty("blocks", blocks.size());
                result.addProperty("blockEntities", entities);
                result.addProperty("blockEntityContentsOmitted", omitted);
                result.addProperty("entitiesOmitted", true);
                result.addProperty("contents", contents);
                result.addProperty("dataVersion", currentVersion());
                result.addProperty("limitations",
                        "Entities are omitted; block entity data supports chests and barrels only; same data version" +
                                " required");
                return result;
            } catch (IOException e) {
                throw new IllegalArgumentException("Could not encode structure", e);
            }
        });
    }

    public static boolean canReadContents(ServerPlayer player) {
        return WorkOrigin.creative(player) && hasContentsPermission(player);
    }

    public static boolean hasContentsPermission(ServerPlayer player) {
        return AtelierPermission.STRUCTURE_CONTENTS.allowed(player)
                && WorkOrigin.hasPermission(player, AxiomPermission.BUILD_NBT)
                && WorkOrigin.hasPermission(player, AxiomPermission.CHUNK_REQUESTBLOCKENTITY);
    }

    private static JsonObject previewBase(BlockBox bounds, boolean contents, boolean allowedContents) {
        var result = new JsonObject();
        result.addProperty("preview", true);
        result.add("bounds", Values.box(bounds));
        result.addProperty("contents", contents);
        result.addProperty("contentsPermission", allowedContents);
        result.addProperty("entitiesOmitted", true);
        result.addProperty("entityCount", "not inspected");
        result.addProperty("dataVersion", currentVersion());
        result.addProperty("limitations",
                "Block states and orientation are stored; entities are omitted; only chest, trapped chest and barrel" +
                        " item data is supported with permissions and contents enabled on both export and import;" +
                        " import skips air unless enabled; same data version required. World changes after preview" +
                        " can change the result.");
        return result;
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
        return BuildPlan.imported(decode(player, args), args);
    }

    static Map<BlockPos, BlockImage> decode(ServerPlayer player, JsonObject args) {
        boolean contents = Values.flag(args, "contents", false);
        boolean air = Values.flag(args, "air", false);
        authorize(player, true, contents);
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
        if (root.getInt("DataVersion") != currentVersion()) {
            throw new IllegalArgumentException("Structure data version must match this server");
        }
        if (root.contains("palettes")) {
            throw new IllegalArgumentException("Multiple palettes are unsupported");
        }

        var size = readVector(require(root, "size", ListTag.class, "Missing size"));
        if (size.getX() <= 0 || size.getY() <= 0 || size.getZ() <= 0
                || size.getX() > BuildPlan.MAX_BLOCKS / (long) size.getY() / size.getZ()) {
            throw new IllegalArgumentException("Invalid or oversized structure dimensions");
        }

        var paletteTag = require(root, "palette", ListTag.class, "Missing palette");
        if (paletteTag.isEmpty() || paletteTag.size() > BuildPlan.MAX_BLOCKS) {
            throw new IllegalArgumentException("Invalid palette size");
        }
        var palette = new ArrayList<BlockState>();
        for (var tag : paletteTag) {
            if (!(tag instanceof CompoundTag entry)) {
                throw new IllegalArgumentException("Invalid palette entry");
            }

            var name = require(entry, "Name", StringTag.class, "Missing block name").getAsString();
            var spec = new StringBuilder(name);
            if (entry.contains("Properties")) {
                var properties = require(entry, "Properties", CompoundTag.class, "Invalid properties");
                spec.append('[');
                boolean first = true;
                for (var key : properties.getAllKeys()) {
                    if (!first) {
                        spec.append(',');
                    }

                    first = false;
                    spec.append(key).append('=').append(
                            require(properties, key, StringTag.class, "Invalid property value")
                                    .getAsString());
                }

                spec.append(']');
            }
            var state = Values.state(WorkOrigin.level(player), spec.toString());
            checkState(state);
            palette.add(state);
        }

        var list = require(root, "blocks", ListTag.class, "Missing blocks");
        if (list.size() > BuildPlan.MAX_BLOCKS) {
            throw new IllegalArgumentException("Too many blocks");
        }
        var at = Values.point(args, "at");
        Map<BlockPos, BlockImage> blocks = new LinkedHashMap<>();
        var seen = new HashSet<BlockPos>();

        for (var tag : list) {
            if (!(tag instanceof CompoundTag block)) {
                throw new IllegalArgumentException("Invalid block entry");
            }
            var relative = readVector(
                    require(block, "pos", ListTag.class, "Missing block position"));
            if (relative.getX() < 0 || relative.getY() < 0 || relative.getZ() < 0
                    || relative.getX() >= size.getX() || relative.getY() >= size.getY()
                    || relative.getZ() >= size.getZ()) {
                throw new IllegalArgumentException("Block position outside structure");
            }

            int index = block.contains("state", Tag.TAG_ANY_NUMERIC) ? block.getInt("state") : -1;
            if (index < 0 || index >= palette.size()) {
                throw new IllegalArgumentException("Invalid palette index");
            }
            var pos = new BlockPos(Math.addExact(at.getX(), relative.getX()), Math.addExact(at.getY(), relative.getY()),
                    Math.addExact(at.getZ(), relative.getZ()));
            if (!seen.add(pos)) {
                throw new IllegalArgumentException("Duplicate block position");
            }

            var state = palette.get(index);
            CompoundTag data = null;
            if (block.contains("nbt")) {
                var input = require(block, "nbt", CompoundTag.class, "Invalid block data");
                if (contents) {
                    checkContainer(state);
                    data = input.copy();
                    data.remove("id");
                    data.remove("x");
                    data.remove("y");
                    data.remove("z");
                    checkData(data);
                }
            }

            if (air || !state.isAir()) {
                blocks.put(pos, new BlockImage(state, data));
            }
        }
        // Template storage order alternates chunks on every row. Keep local order within each chunk.
        var ordered = new LinkedHashMap<BlockPos, BlockImage>();
        blocks.entrySet().stream().sorted(Comparator.comparingLong(entry -> ChunkPos.asLong(entry.getKey())))
                .forEachOrdered(entry -> ordered.put(entry.getKey(), entry.getValue()));
        return ordered;
    }

    public enum ImportAccess {
        NONE,
        BLOCKS,
        CONTENTS;

        static ImportAccess of(JsonObject args) {
            return Values.flag(args, "contents", false) ? CONTENTS : BLOCKS;
        }

        public boolean allowed(ServerPlayer player) {
            return this == NONE || (canTransfer(player, true) && (this != CONTENTS || canReadContents(player)));
        }

        public void require(ServerPlayer player) {
            if (!allowed(player)) {
                throw new IllegalStateException("Structure import permission changed");
            }
        }
    }

    private static boolean canTransfer(ServerPlayer player, boolean importing) {
        return (importing ? AtelierPermission.STRUCTURE_IMPORT : AtelierPermission.STRUCTURE_EXPORT).allowed(player)
                && (importing ? NativeBatch.canBuild(player) : WorldSurvey.canRead(player))
                && WorkOrigin.canUseAxiom(player,
                        importing ? AxiomPermission.CAN_IMPORT_BLOCKS : AxiomPermission.CAN_EXPORT_BLOCKS);
    }

    private static void authorize(ServerPlayer player, boolean importing, boolean contents) {
        if (!canTransfer(player, importing)) {
            throw new IllegalArgumentException("Atelier or Axiom structure access is unavailable for this player");
        }
        if (contents && !canReadContents(player)) {
            throw new IllegalArgumentException(
                    "Block entity contents require creative mode, structure contents and Axiom NBT permissions");
        }
    }

    private static void checkState(BlockState state) {
        if (state.getBlock() instanceof GameMasterBlock || state.is(Blocks.JIGSAW) || state.is(Blocks.STRUCTURE_VOID)) {
            throw new IllegalArgumentException("Restricted structure block");
        }
    }

    private static void checkContainer(BlockState state) {
        if (!state.is(Blocks.CHEST) && !state.is(Blocks.TRAPPED_CHEST) && !state.is(Blocks.BARREL)) {
            throw new IllegalArgumentException("Only chest and barrel contents are supported");
        }
    }

    private static <T extends Tag> T require(CompoundTag data, String key, Class<T> type, String message) {
        var value = data.get(key);
        if (!type.isInstance(value)) {
            throw new IllegalArgumentException(message);
        }

        return type.cast(value);
    }

    private static void checkData(CompoundTag data) {
        for (var key : data.getAllKeys()) {
            if (key.equals("components") && data.get(key) instanceof CompoundTag components && components.isEmpty()) {
                continue;
            }
            if (!key.equals("Items")) {
                throw new IllegalArgumentException("Unsupported or privileged block entity data: " + key);
            }
        }

        rejectCommands(data);
    }

    private static void rejectCommands(Tag tag) {
        if (tag instanceof CompoundTag compound) {
            for (var name : compound.getAllKeys()) {
                String key = name.toLowerCase(Locale.ROOT);
                if (key.contains("command") || key.contains("click_event") || key.contains("clickevent")
                        || key.contains("block_entity_data") || key.contains("entity_data")) {
                    throw new IllegalArgumentException("Privileged data is not supported");
                }

                rejectCommands(compound.get(name));
            }
        } else if (tag instanceof ListTag list) {
            list.forEach(Structures::rejectCommands);
        } else if (tag instanceof StringTag value) {
            String text = value.getAsString().toLowerCase(Locale.ROOT);
            if (text.contains("command_block") || text.contains("structure_block") || text.contains("jigsaw")) {
                throw new IllegalArgumentException("Privileged item data is not supported");
            }
        }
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
        if (list.size() != 3 || list.getElementType() != Tag.TAG_INT) {
            throw new IllegalArgumentException("Expected three integer coordinates");
        }
        return new BlockPos(list.getInt(0), list.getInt(1), list.getInt(2));
    }
}
