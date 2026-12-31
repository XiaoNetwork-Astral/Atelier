package me.bluefunny.atelier.client;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.BitSet;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

import com.google.common.io.ByteStreams;
import com.google.gson.JsonObject;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.moulberry.axiom.Axiom;
import com.moulberry.axiom.block_maps.LegacyBlocks;
import com.moulberry.axiom.blueprint.BlueprintHeader;
import com.moulberry.axiom.blueprint.BlueprintIo;
import com.moulberry.axiom.clipboard.ClipboardObject;
import com.moulberry.axiom.downgrade.DowngradeVersion;
import com.moulberry.axiom.downgrade.DowngradeVersionList;
import com.moulberry.axiom.editor.schematic.SchematicLoader;
import com.moulberry.axiom.editor.windows.save_world.SaveSchematicAction;
import com.moulberry.axiom.utils.Authorization;
import com.moulberry.axiom.utils.DFUHelper;
import com.moulberry.axiom.world_modification.CompressedBlockEntity;

import io.netty.buffer.Unpooled;

import net.minecraft.client.Minecraft;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.ShortTag;
import net.minecraft.nbt.StreamTagVisitor;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.TagType;
import net.minecraft.nbt.visitors.CollectFields;
import net.minecraft.nbt.visitors.CollectToTag;
import net.minecraft.nbt.visitors.FieldSelector;
import net.minecraft.network.FriendlyByteBuf;

import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;

import me.bluefunny.atelier.AtelierPaths;
import me.bluefunny.atelier.edit.Structures;
import me.bluefunny.atelier.protocol.Values;

/** Axiom owns the location, on-disk format and version conversion. No editor clipboard is installed. */
record AxiomArchive(Path file, String name, String format, DowngradeVersion target) {

    private static final Pattern INVALID = Pattern
            .compile("[\\\\/:*?\"<>|\\p{Cntrl}]|(?i)^(?:CON|PRN|AUX|NUL|(?:COM|LPT)[0-9¹²³])(?:\\.|$)");

    static AxiomArchive resolve(Path game, JsonObject args, boolean exporting) {
        var format = Values.text(args, "format", "bp").toLowerCase(Locale.ROOT);
        var name = Values.required(args, "name");
        if (name.isBlank() || name.endsWith(".") || name.endsWith(" ") || INVALID.matcher(name).find()) {
            throw new IllegalArgumentException("Specify a valid file name without folders or device names");
        }

        Path directory = switch (format) {
            case "bp" -> Axiom.getInstance().getBlueprintDirectory();
            case "schem", "schematic", "litematic" -> SchematicLoader.getDefaultSchematicDir();
            case "nbt" -> AtelierPaths.directory(game).resolve("structures");
            default -> throw new IllegalArgumentException("Use bp, schem, schematic, litematic or nbt");
        };

        if (directory == null) {
            throw new IllegalStateException("Axiom has not initialized its structure directory yet");
        }
        if (name.toLowerCase(Locale.ROOT).endsWith("." + format)) {
            name = name.substring(0, name.length() - format.length() - 1);
        }

        if (name.isBlank() || name.endsWith(".") || name.endsWith(" ")) {
            throw new IllegalArgumentException("Missing file name before the suffix");
        }
        Path file = directory.resolve(name + "." + format);
        if (Files.isSymbolicLink(directory) || Files.isSymbolicLink(file)
                || format.equals("nbt") && Files.isSymbolicLink(directory.getParent())) {
            throw new IllegalArgumentException("Use a regular structure file");
        }

        DowngradeVersion target = null;
        if (exporting && (format.equals("schem") || format.equals("schematic"))) {
            var versions = DowngradeVersionList.getVersions();
            String selected = Values.text(args, "version", format.equals("schematic") ? "1.12" : "");
            int data = Structures.currentVersion();
            target = versions.stream()
                    .filter(v -> selected.isBlank()
                            ? v.getMinDataVersion() <= data && v.getMaxDataVersion() >= data
                            : v.getVersionString().equals(selected)
                                    || v.name().substring(1).replace('_', '.').equals(selected))
                    .findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("Use one of Axiom's schematic versions: " +
                            versions.stream().map(DowngradeVersion::getVersionString).toList()));
        } else if (args.has("version")) {
            throw new IllegalArgumentException("Specify version only when exporting a schematic");
        }

        return new AxiomArchive(file, name, format, target);
    }

    boolean writable() {
        return !format.equals("litematic") && !format.equals("nbt");
    }

    boolean downgrades() {
        return target != null && target.getMaxDataVersion() < Structures.currentVersion();
    }

    String exportProblem(BlockPos size) {
        if (!writable()) {
            return "This format is import-only; export bp, schem or schematic";
        }
        if (target == null) {
            return null;
        }
        if (target.getMinDataVersion() > Structures.currentVersion()
                || (target.getMaxDataVersion() < 1631) != format.equals("schematic")) {
            return "Use schematic through 1.12 or schem for newer versions up to this game version";
        }
        if (downgrades() && !Authorization.hasCommercialLicense()) {
            return "Axiom requires a commercial license to export older versions";
        }
        int maxDimension = format.equals("schem") ? 0xffff : Short.MAX_VALUE;
        if (size.getX() > maxDimension || size.getY() > maxDimension || size.getZ() > maxDimension) {
            return "The dimensions exceed the schematic format limit";
        }
        return null;
    }

    long save(StructureClipboard data) {
        var problem = exportProblem(data.region().max().subtract(data.region().min()).offset(1, 1, 1));
        if (problem != null) {
            throw new IllegalStateException(problem);
        }
        var author = Minecraft.getInstance().getUser().getName();
        try {
            Files.createDirectories(file.getParent());
            var tmp = Files.createTempFile(file.getParent(), ".atelier-", ".tmp");
            try {
                if (format.equals("bp")) {
                    var header = new BlueprintHeader(name, author, List.of(), 45, 35, false, data.region().count(),
                            data.containsAir());
                    try (var image = thumbnail(data); var out = Files.newOutputStream(tmp)) {
                        BlueprintIo.write(out, header, image, data.region(), data.entities(), List.of());
                    }
                    if (!data.entities().isEmpty()) {
                        try (var channel = FileChannel.open(tmp, StandardOpenOption.READ); var in = input(channel)) {
                            verifyRoundTrip(data, readBlueprint(channel, in));
                        }
                    }
                } else {
                    if (!new SaveSchematicAction(tmp, data.region(), data.entities(), target, name, author,
                            new CompoundTag()).run()) {
                        throw new IllegalArgumentException("Axiom could not encode this schematic without conversion");
                    }
                    try (var in = Files.newInputStream(tmp)) {
                        verifyRoundTrip(data, readSchematic(in));
                    }
                }

                long size = Files.size(tmp);
                if (size == 0) {
                    throw new IOException("Axiom returned no structure");
                }
                Files.move(tmp, file);
                return size;
            } finally {
                Files.deleteIfExists(tmp);
            }
        } catch (IOException e) {
            throw new IllegalStateException("Could not save this structure without overwriting an existing file", e);
        }
    }

    JsonObject inspect() {
        var result = new JsonObject();
        result.addProperty("file", file.getFileName().toString());
        result.addProperty("format", format);
        result.addProperty("formatWritable", writable());
        result.addProperty("payloadChecked", false);
        result.addProperty("transferVerified", false);
        result.addProperty("transport", "paged");
        if (format.equals("nbt")) {
            result.addProperty("requirements", "Same DataVersion, one palette and no ordinary entities");
        }
        try (var channel = open(); var in = input(channel)) {
            result.addProperty("fileBytes", channel.size());
            String problem;
            if (format.equals("bp")) {
                var header = BlueprintIo.readHeader(in);
                result.addProperty("fileVersion", header.version());
                result.addProperty("blocks", header.blockCount());
                result.addProperty("containsAir", header.containsAir());
                problem = blueprintProblem(header);
                if (problem == null) {
                    var metadata = readMetadata(blueprintPayload(in), new FieldSelector(IntTag.TYPE, "DataVersion"));
                    version(result, metadata.getIntOr("DataVersion", -1));
                    problem = blueprintVersionProblem(metadata);
                } else {
                    version(result, -1);
                }
            } else {
                var metadata = readMetadata(in, metadataFields());
                var root = format.equals("schem") ? metadata.getCompound("Schematic").orElse(metadata) : metadata;
                version(result, sourceVersion(root));
                root.getInt("Version").ifPresent(number -> result.addProperty("fileVersion", number));
                var size = dimensions(root);
                if (size != null) {
                    result.add("size", Values.point(size));
                }
                root.getCompoundOrEmpty("Metadata").getInt("TotalBlocks")
                        .ifPresent(count -> result.addProperty("blocks", count));
                problem = sourceProblem(root, size);
            }

            result.addProperty("formatReadable", problem == null);
            if (problem != null) {
                result.addProperty("reason", problem);
            }
            return result;
        } catch (IOException e) {
            throw new IllegalArgumentException("Invalid structure header", e);
        }
    }

    StructureClipboard read() {
        try (var channel = open(); var in = input(channel)) {
            if (channel.size() > memoryBudget()) {
                throw new IllegalArgumentException("Structure file exceeds available client memory");
            }

            if (format.equals("bp")) {
                return readBlueprint(channel, in);
            }
            if (format.equals("nbt")) {
                return StructureClipboard.fromTemplate(NbtIo.readCompressed(in, NbtAccounter.create(memoryBudget())));
            }
            return readSchematic(in);
        } catch (IOException e) {
            throw new IllegalArgumentException("Invalid or unsupported structure", e);
        }
    }

    private static StructureClipboard readBlueprint(FileChannel channel, InputStream in) throws IOException {
        require(blueprintProblem(BlueprintIo.readHeader(in)));
        var payload = scanBlueprint(in);
        require(blueprintVersionProblem((CompoundTag) payload.getResult()));
        channel.position(0);
        var raw = BlueprintIo.readRawBlueprint(in);
        if (raw.blocks().size() != payload.sections || raw.blockEntities().size() != payload.blockEntities
                || !raw.entities().isEmpty()) {
            throw new IllegalArgumentException("Axiom cannot load all blueprint blocks and block entities");
        }
        try (var bp = BlueprintIo.createFromRaw(raw)) {
            if (bp.blockEntities().size() != payload.blockEntities) {
                throw new IllegalArgumentException("Axiom cannot preserve all blueprint block entities");
            }
            return new StructureClipboard(bp.blockRegion(), bp.blockEntities());
        }
    }

    private FileChannel open() throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("No such file in the configured structure directory");
        }
        return FileChannel.open(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
    }

    private static InputStream input(FileChannel channel) {
        return new FilterInputStream(Channels.newInputStream(channel)) {
            @Override
            public int available() throws IOException {
                return Math.clamp(channel.size() - channel.position(), 0, Integer.MAX_VALUE);
            }
        };
    }

    private static long memoryBudget() {
        return Math.min(Runtime.getRuntime().maxMemory() / 8, 256L << 20);
    }

    private static InputStream blueprintPayload(InputStream in) throws IOException {
        var prefix = new DataInputStream(in);
        int thumbnailBytes = prefix.readInt();
        if (thumbnailBytes < 0 || thumbnailBytes > 1_000_000) {
            throw new IllegalArgumentException("Invalid blueprint thumbnail size");
        }
        prefix.skipNBytes(thumbnailBytes);
        int payloadBytes = prefix.readInt();
        if (payloadBytes <= 0 || payloadBytes > in.available()) {
            throw new IllegalArgumentException("Invalid blueprint payload size");
        }
        return ByteStreams.limit(in, payloadBytes);
    }

    private static BlueprintContents scanBlueprint(InputStream in) throws IOException {
        var visitor = new BlueprintContents();
        scanMetadata(blueprintPayload(in), visitor);
        if (!(visitor.getResult() instanceof CompoundTag) || visitor.sections == 0) {
            throw new IllegalArgumentException("Blueprint has no block sections");
        }
        return visitor;
    }

    private static final class BlueprintContents extends CollectToTag {
        private String list;
        private int blockEntities;
        private int sections;

        @Override
        public EntryResult visitEntry(TagType<?> type, String name) {
            switch (name) {
                case "DataVersion" -> {
                    if (type != IntTag.TYPE) {
                        throw new IllegalArgumentException("Invalid blueprint DataVersion");
                    }
                }
                case "BlockRegion", "BlockEntities", "Entities" -> {
                    if (type != ListTag.TYPE) {
                        throw new IllegalArgumentException("Invalid blueprint " + name);
                    }
                    list = name;
                }
                default -> {
                    return EntryResult.SKIP;
                }
            }
            return super.visitEntry(type, name);
        }

        @Override
        public ValueResult visitList(TagType<?> type, int count) {
            if (count > 0 && type != CompoundTag.TYPE) {
                throw new IllegalArgumentException("Invalid blueprint entries in " + list);
            }
            switch (list) {
                case "BlockRegion" -> sections = count;
                case "BlockEntities" -> blockEntities = count;
                case "Entities" -> {
                    if (count != 0) {
                        throw new IllegalArgumentException(
                                "Ordinary entities cannot be transferred from this blueprint");
                    }
                }
            }
            return ValueResult.BREAK;
        }
    }

    private static String blueprintProblem(BlueprintHeader header) {
        return header.version() < 0 || header.version() > BlueprintHeader.CURRENT_VERSION
                ? "Unsupported Axiom blueprint format version " + header.version()
                : null;
    }

    private static String blueprintVersionProblem(CompoundTag metadata) {
        int source = metadata.getIntOr("DataVersion", -1);
        return metadata.contains("DataVersion") && source <= 0
                ? "Invalid blueprint DataVersion"
                : newerVersion(source);
    }

    private FieldSelector[] metadataFields() {
        return switch (format) {
            case "nbt" -> new FieldSelector[]{new FieldSelector(IntTag.TYPE, "DataVersion"),
                    new FieldSelector(ListTag.TYPE, "size")};
            case "litematic" -> new FieldSelector[]{new FieldSelector(IntTag.TYPE, "Version"),
                    new FieldSelector(IntTag.TYPE, "MinecraftDataVersion"),
                    new FieldSelector("Metadata", IntTag.TYPE, "TotalBlocks"),
                    new FieldSelector("Metadata", "EnclosingSize", IntTag.TYPE, "x"),
                    new FieldSelector("Metadata", "EnclosingSize", IntTag.TYPE, "y"),
                    new FieldSelector("Metadata", "EnclosingSize", IntTag.TYPE, "z")};
            default -> new FieldSelector[]{new FieldSelector(IntTag.TYPE, "Version"),
                    new FieldSelector(StringTag.TYPE, "Materials"), new FieldSelector(IntTag.TYPE, "DataVersion"),
                    new FieldSelector(ShortTag.TYPE, "Width"),
                    new FieldSelector(ShortTag.TYPE, "Height"), new FieldSelector(ShortTag.TYPE, "Length"),
                    new FieldSelector("Schematic", IntTag.TYPE, "Version"),
                    new FieldSelector("Schematic", IntTag.TYPE, "DataVersion"),
                    new FieldSelector("Schematic", ShortTag.TYPE, "Width"),
                    new FieldSelector("Schematic", ShortTag.TYPE, "Height"),
                    new FieldSelector("Schematic", ShortTag.TYPE, "Length")};
        };
    }

    private static CompoundTag readMetadata(InputStream in, FieldSelector... fields) throws IOException {
        var visitor = new CollectFields(fields);
        scanMetadata(in, visitor);
        if (!(visitor.getResult() instanceof CompoundTag root)) {
            throw new IllegalArgumentException("Expected a structure compound");
        }
        return root;
    }

    private static void scanMetadata(InputStream in, StreamTagVisitor visitor) throws IOException {
        var unowned = new FilterInputStream(in) {
            @Override
            public void close() {
            }
        };
        try (var gzip = new GZIPInputStream(unowned);
                var data = new DataInputStream(new BufferedInputStream(ByteStreams.limit(gzip, 256L << 20)))) {
            NbtIo.parse(data, visitor, NbtAccounter.create(64L << 10));
        }
    }

    private int sourceVersion(CompoundTag root) {
        return root.get(format.equals("litematic") ? "MinecraftDataVersion" : "DataVersion") instanceof IntTag source
                ? source.value()
                : -1;
    }

    private static void version(JsonObject result, int source) {
        if (source >= 0) {
            result.addProperty("dataVersion", source);
        }
        result.addProperty("currentDataVersion", Structures.currentVersion());
    }

    private BlockPos dimensions(CompoundTag root) {
        if (format.equals("nbt")) {
            return root.getList("size").map(Structures::readVector).orElse(null);
        }
        if (format.equals("litematic")) {
            return root.getCompoundOrEmpty("Metadata").getCompound("EnclosingSize")
                    .map(size -> new BlockPos(size.getIntOr("x", 0), size.getIntOr("y", 0), size.getIntOr("z", 0)))
                    .orElse(null);
        }
        return new BlockPos(dimension(root, "Width"), dimension(root, "Height"), dimension(root, "Length"));
    }

    private int dimension(CompoundTag root, String key) {
        if (!(root.get(key) instanceof ShortTag size)) {
            return 0;
        }
        return format.equals("schem") ? Short.toUnsignedInt(size.value()) : size.value();
    }

    private String sourceProblem(CompoundTag root, BlockPos size) {
        int source = sourceVersion(root);
        if (format.equals("nbt") && source != Structures.currentVersion()) {
            return "Vanilla NBT DataVersion must match this game (" + Structures.currentVersion()
                    + "); use a native conversion tool before importing";
        }
        var newer = newerVersion(source);
        if (newer != null) {
            return newer;
        }
        int version = root.getIntOr("Version", -1);
        if (format.equals("schem") && (source <= 0 || version != 2 && version != 3)) {
            return "Axiom requires Sponge schematic format version 2 or 3 and a DataVersion";
        }
        if (format.equals("schematic") && !root.getStringOr("Materials", "Alpha").equals("Alpha")) {
            return "Axiom only supports Alpha legacy schematic materials";
        }
        if (format.equals("litematic") && source <= 0) {
            return "Litematic MinecraftDataVersion is missing or invalid";
        }
        if (size == null
                ? !format.equals("litematic")
                : size.getX() <= 0 || size.getY() <= 0 || size.getZ() <= 0) {
            return "Missing or invalid structure dimensions";
        }
        return null;
    }

    private static String newerVersion(int source) {
        return source > Structures.currentVersion()
                ? "File DataVersion " + source + " is newer than this game ("
                        + Structures.currentVersion() + ")"
                : null;
    }

    private StructureClipboard readSchematic(InputStream in) throws IOException {
        var nbt = NbtIo.readCompressed(in, NbtAccounter.create(memoryBudget()));
        var root = format.equals("schem") ? nbt.getCompound("Schematic").orElse(nbt) : nbt;
        var size = dimensions(root);
        require(sourceProblem(root, size));
        long cells = 0;
        if (!format.equals("litematic")) {
            if (size.getX() > memoryBudget() / size.getY() / size.getZ()) {
                throw new IllegalArgumentException("Structure dimensions exceed available client memory");
            }
            cells = (long) size.getX() * size.getY() * size.getZ();
        }

        rejectEntities(root);
        if (root != nbt) {
            rejectEntities(nbt);
        }
        if (root.contains("Biomes") || root.contains("BiomeData")
                || nbt.contains("Biomes") || nbt.contains("BiomeData")) {
            throw new IllegalArgumentException("Schematic biome data cannot be transferred");
        }
        int expectedBlockEntities;
        if (format.equals("litematic")) {
            expectedBlockEntities = 0;
            long remaining = memoryBudget();
            var regions = root.getCompound("Regions")
                    .orElseThrow(() -> new IllegalArgumentException("Missing litematic regions"));
            for (var entry : regions.entrySet()) {
                if (!(entry.getValue() instanceof CompoundTag region)) {
                    throw new IllegalArgumentException("Invalid litematic region");
                }
                var extent = region.getCompoundOrEmpty("Size");
                long x = Math.abs((long) extent.getIntOr("x", 0));
                long y = Math.abs((long) extent.getIntOr("y", 0));
                long z = Math.abs((long) extent.getIntOr("z", 0));
                if (x == 0 || y == 0 || z == 0 || x > remaining / y / z) {
                    throw new IllegalArgumentException("Invalid or oversized litematic region: " + entry.getKey());
                }
                long volume = x * y * z;
                remaining -= volume;
                cells += volume;
                var origin = region.getCompound("Position")
                        .orElseThrow(() -> new IllegalArgumentException("Missing litematic region position"));
                if (!StructureClipboard.packed(litematicCorner(origin, extent, false))
                        || !StructureClipboard.packed(litematicCorner(origin, extent, true))) {
                    throw new IllegalArgumentException("Litematic region is outside the clipboard bounds");
                }
                rejectEntities(region);
                expectedBlockEntities = Math.addExact(expectedBlockEntities, count(region, "TileEntities"));
                validateLitematicPalette(region, entry.getKey(), volume, sourceVersion(root));
            }
        } else if (format.equals("schematic")) {
            if (count(root, "TileEntities") != 0) {
                throw new IllegalArgumentException("Axiom's legacy schematic loader cannot preserve tile entities");
            }
            expectedBlockEntities = 0;
            var ids = byteArray(root, "Blocks");
            var variants = byteArray(root, "Data");
            if (ids.length != cells || variants.length != cells) {
                throw new IllegalArgumentException("Legacy schematic block data does not match its dimensions");
            }
            var states = LegacyBlocks.getLegacyBlocks();
            for (int i = 0; i < ids.length; i++) {
                int variant = Byte.toUnsignedInt(variants[i]);
                int index = (Byte.toUnsignedInt(ids[i]) << 4) | variant;
                if (variant > 15 || index >= states.length || states[index] == null) {
                    throw new IllegalArgumentException("Axiom cannot preserve a legacy block variant at cell " + i);
                }
            }
            var extended = root.getByteArray("AddBlocks").orElse(null);
            if (extended != null) {
                for (byte highId : extended) {
                    if (highId != 0) {
                        throw new IllegalArgumentException("Axiom cannot import extended legacy block IDs");
                    }
                }
            }
        } else {
            var blocks = root.getIntOr("Version", 2) == 3 ? root.getCompoundOrEmpty("Blocks") : root;
            expectedBlockEntities = spongeBlockEntities(blocks, size);
            if (blocks != root) {
                expectedBlockEntities += spongeBlockEntities(root, size);
            }
            validateSpongePalette(blocks, blocks == root ? "BlockData" : "Data", cells, sourceVersion(root));
        }

        var loaded = loadSchematic(root);
        if (!loaded.entities().isEmpty() || loaded.blockEntities().size() != expectedBlockEntities) {
            throw new IllegalArgumentException("Axiom cannot load all entities from this file without dropping data");
        }
        if (cells != 0 && loaded.blockRegion().count() != cells) {
            throw new IllegalArgumentException("Axiom could not load all schematic blocks");
        }
        return new StructureClipboard(loaded.blockRegion(), loaded.blockEntities());
    }

    private ClipboardObject loadSchematic(CompoundTag root) {
        try {
            return switch (format) {
                case "schematic" -> SchematicLoader.loadLegacy(root);
                case "litematic" -> SchematicLoader.loadLitematic(root);
                default -> SchematicLoader.loadSponge(root);
            };
        } catch (SchematicLoader.SchematicLoadException e) {
            throw new IllegalArgumentException(e.getMessage(), e);
        }
    }

    private static BlockPos litematicCorner(CompoundTag origin, CompoundTag size, boolean max) {
        return new BlockPos(litematicAxis(origin, size, "x", max), litematicAxis(origin, size, "y", max),
                litematicAxis(origin, size, "z", max));
    }

    private static int litematicAxis(CompoundTag origin, CompoundTag size, String axis, boolean max) {
        if (!(origin.get(axis) instanceof IntTag position) || !(size.get(axis) instanceof IntTag length)) {
            throw new IllegalArgumentException("Invalid litematic position or size");
        }
        int offset = max ? Math.max(0, length.value() - 1) : Math.min(0, length.value() + 1);
        return Math.addExact(position.value(), offset);
    }

    private static void validateLitematicPalette(CompoundTag region, String name, long cells, int source) {
        var palette = region.getListOrEmpty("BlockStatePalette");
        var words = region.getLongArray("BlockStates")
                .orElseThrow(() -> new IllegalArgumentException("Missing block data in litematic region " + name));
        int bits = Math.max(2, Integer.SIZE - Integer.numberOfLeadingZeros(palette.size() - 1));
        long length = cells * bits;
        if (palette.isEmpty() || words.length != (length + 63) / 64) {
            throw new IllegalArgumentException("Invalid block data in litematic region " + name);
        }

        long mask = (1L << bits) - 1;
        var used = new BitSet();
        for (long bit = 0; bit < length; bit += bits) {
            int word = (int) (bit >>> 6);
            int shift = (int) bit & 63;
            long value = words[word] >>> shift;
            if (shift + bits > 64) {
                value |= words[word + 1] << (64 - shift);
            }

            int index = (int) (value & mask);
            if (index >= palette.size()) {
                throw new IllegalArgumentException("Invalid palette index in litematic region " + name);
            }
            if (!used.get(index)) {
                if (!(palette.get(index) instanceof CompoundTag block)) {
                    throw new IllegalArgumentException("Invalid block state in litematic region " + name);
                }
                if (source == Structures.currentVersion()) {
                    Structures.readPaletteEntry(BuiltInRegistries.BLOCK, block);
                } else if (DFUHelper.updateBlockState(block, source).result().isEmpty()) {
                    throw new IllegalArgumentException("Unresolvable block state in litematic region " + name);
                }
                used.set(index);
            }
        }
    }

    private static int spongeBlockEntities(CompoundTag root, BlockPos size) {
        if (!root.contains("BlockEntities")) {
            return 0;
        }
        var entities = root.getList("BlockEntities")
                .orElseThrow(() -> new IllegalArgumentException("Invalid BlockEntities"));
        for (var entry : entities) {
            if (!(entry instanceof CompoundTag entity)) {
                throw new IllegalArgumentException("Invalid schematic block entity");
            }
            var pos = entity.getIntArray("Pos").orElseThrow(() -> new IllegalArgumentException("Missing entity Pos"));
            if (pos.length != 3 || pos[0] < 0 || pos[0] >= size.getX()
                    || pos[1] < 0 || pos[1] >= size.getY() || pos[2] < 0 || pos[2] >= size.getZ()) {
                throw new IllegalArgumentException("Schematic block entity position is outside the file dimensions");
            }
            if (entity.contains("Data") && !(entity.get("Data") instanceof CompoundTag)) {
                throw new IllegalArgumentException("Invalid schematic block entity Data");
            }
        }
        return entities.size();
    }

    private static void validateSpongePalette(CompoundTag blocks, String dataKey, long cells, int source) {
        var palette = blocks.getCompound("Palette")
                .orElseThrow(() -> new IllegalArgumentException("Missing schematic palette"));
        var states = new Int2ObjectOpenHashMap<String>();
        for (String state : palette.keySet()) {
            if (!(palette.get(state) instanceof IntTag index) || index.value() < 0
                    || states.put(index.value(), state) != null) {
                throw new IllegalArgumentException("Invalid or duplicate schematic palette index");
            }
        }

        // Axiom's native loader treats missing palette indices and some unresolvable states as air.
        var used = new IntOpenHashSet();
        var data = new FriendlyByteBuf(Unpooled.wrappedBuffer(byteArray(blocks, dataKey)));
        try {
            for (long cell = 0; cell < cells; cell++) {
                int id = data.readVarInt();
                if (used.add(id)) {
                    String state = states.get(id);
                    if (state == null) {
                        throw new IllegalArgumentException("Missing schematic palette index " + id);
                    }
                    requireKnownState(state, source);
                }
            }
            if (data.isReadable()) {
                throw new IllegalArgumentException("Extra schematic block data");
            }
        } catch (IndexOutOfBoundsException e) {
            throw new IllegalArgumentException("Truncated schematic block data", e);
        } finally {
            data.release();
        }
    }

    private static void requireKnownState(String state, int source) {
        try {
            if (source == Structures.currentVersion()) {
                BlockStateParser.parseForBlock(BuiltInRegistries.BLOCK, state, false);
            } else {
                var tag = DFUHelper.createBlockTag(state, source);
                if (DFUHelper.updateBlockState(tag, source).result().isEmpty()) {
                    throw new IllegalArgumentException("Unresolvable schematic block state: " + state);
                }
            }
        } catch (CommandSyntaxException e) {
            throw new IllegalArgumentException("Invalid schematic block state: " + state, e);
        }
    }

    private static byte[] byteArray(CompoundTag root, String field) {
        return root.getByteArray(field).orElseThrow(() -> new IllegalArgumentException("Missing " + field));
    }

    private static void rejectEntities(CompoundTag root) {
        if (count(root, "Entities") > 0 || count(root, "PendingBlockTicks") > 0
                || count(root, "PendingFluidTicks") > 0) {
            throw new IllegalArgumentException("Ordinary entities and scheduled ticks cannot be transferred");
        }
    }

    private static int count(CompoundTag root, String key) {
        return root.contains(key)
                ? root.getList(key)
                        .orElseThrow(() -> new IllegalArgumentException("Invalid " + key)).size()
                : 0;
    }

    private static void require(String problem) {
        if (problem != null) {
            throw new IllegalArgumentException(problem);
        }
    }

    private void verifyRoundTrip(StructureClipboard expected, StructureClipboard written) {
        var kind = format.equals("bp") ? "Blueprint" : "Schematic conversion";
        var min = expected.region().min();
        var actualMin = written.region().min();
        if (expected.region().count() != written.region().count()
                || expected.entities().size() != written.entities().size()
                || !expected.region().max().subtract(min).equals(written.region().max().subtract(actualMin))) {
            throw new IllegalArgumentException(kind + " changes dimensions or loses block entity data");
        }

        var offset = actualMin.subtract(min);
        expected.region().forEachEntry((x, y, z, state) -> {
            var at = new BlockPos(x, y, z);
            if (state != written.region().getBlockState(at.offset(offset))) {
                throw new IllegalArgumentException(kind + " changes block state at " + at.toShortString());
            }
        });
        for (var entry : expected.entities().long2ObjectEntrySet()) {
            var at = BlockPos.of(entry.getLongKey());
            var readback = written.entities().get(at.offset(offset).asLong());
            if (expected.region().getBlockState(at).isAir()
                    || readback == null || !contents(entry.getValue()).equals(contents(readback))) {
                throw new IllegalArgumentException(kind + " changes block data at " + at.toShortString());
            }
        }
    }

    private static CompoundTag contents(CompressedBlockEntity entity) {
        var tag = StructureClipboard.decompress(entity);
        // The block state and relative position are checked separately from the inventory payload.
        tag.remove("id");
        tag.remove("x");
        tag.remove("y");
        tag.remove("z");
        return tag;
    }

    private static NativeImage thumbnail(StructureClipboard data) {
        var region = data.region();
        var low = region.min();
        var high = region.max();
        int width = high.getX() - low.getX() + 1;
        int depth = high.getZ() - low.getZ() + 1;
        int edge = Math.max(width, depth);
        int size = 256;
        var image = new NativeImage(size, size, true);
        int[] top = new int[size * size];
        Arrays.fill(top, Integer.MIN_VALUE);
        region.forEachEntry((x, y, z, state) -> {
            if (state.isAir()) {
                return;
            }

            int u = (int) ((x - low.getX() + (edge - width) * 0.5) * size / edge);
            int v = (int) ((z - low.getZ() + (edge - depth) * 0.5) * size / edge);
            int color = state.getMapColor(region, new BlockPos(x, y, z)).col;
            int scale = (size + edge - 1) / edge;
            for (int px = u; px < Math.min(size, u + scale); px++) {
                for (int pz = v; pz < Math.min(size, v + scale); pz++) {
                    int i = px + pz * size;
                    if (y > top[i]) {
                        top[i] = y;
                        image.setPixel(px, pz, 0xff000000 | (color == 0 ? 0x9ab6bf : color));
                    }
                }
            }
        });

        return image;
    }
}
