package me.bluefunny.atelier.client;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayDeque;
import java.util.Base64;
import java.util.BitSet;
import java.util.HashSet;
import java.util.LinkedHashMap;

import com.google.gson.JsonObject;
import com.moulberry.axiom.render.regions.ChunkedBlockRegion;
import com.moulberry.axiom.world_modification.CompressedBlockEntity;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.world.level.block.state.BlockState;

import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;

import me.bluefunny.atelier.edit.BlockImage;
import me.bluefunny.atelier.edit.SectionCells;
import me.bluefunny.atelier.edit.Structures;
import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.protocol.Values;

/** The small vanilla envelope is a transport, independent from the actual file format. */
record StructureClipboard(ChunkedBlockRegion region, Long2ObjectMap<CompressedBlockEntity> entities) {
    private static final long MAX_NBT_BYTES = 16L << 20;

    StructureClipboard() {
        this(new ChunkedBlockRegion(), new Long2ObjectOpenHashMap<>());
    }

    boolean containsAir() {
        boolean[] air = {false};
        region.forEachEntry((x, y, z, state) -> air[0] |= state.isAir());
        return air[0];
    }

    static CompoundTag readPage(String encoded) {
        if (encoded.length() > ((AtelierPackets.MAX_STRUCTURE_BYTES + 2) / 3) * 4) {
            throw new IllegalArgumentException("Structure page exceeds the network limit");
        }
        return readBoundedPage(Base64.getDecoder().decode(encoded));
    }

    static CompoundTag readPage(byte[] data) {
        try {
            return readBoundedPage(data);
        } catch (RuntimeException invalid) {
            throw new IllegalArgumentException("Invalid or oversized shared blueprint page", invalid);
        }
    }

    private static CompoundTag readBoundedPage(byte[] data) {
        if (data.length > AtelierPackets.MAX_STRUCTURE_BYTES) {
            throw new IllegalArgumentException("Structure page exceeds the network limit");
        }
        try {
            return NbtIo.readCompressed(new ByteArrayInputStream(data), NbtAccounter.create(MAX_NBT_BYTES));
        } catch (IOException e) {
            throw new IllegalArgumentException("Invalid structure page", e);
        }
    }

    static StructureClipboard fromTemplate(CompoundTag root) {
        var size = Structures.validateTemplate(root);
        var clipboard = new StructureClipboard();
        clipboard.appendTemplate(root, BlockPos.ZERO, size, false, null);
        return clipboard;
    }

    void append(BlockPos origin, BlockBox area, CompoundTag page) {
        var size = area.max().subtract(area.min()).offset(1, 1, 1);
        if (!Structures.validateTemplate(page).equals(size)) {
            throw new IllegalArgumentException("Unexpected structure page dimensions");
        }
        if (appendTemplate(page, area.min().subtract(origin), size, true, null) != size.getX() * size.getY()
                * size.getZ()) {
            throw new IllegalArgumentException("Incomplete export");
        }
    }

    record SharedCells(BlockPos size, boolean contents, SectionCells positions) {
    }

    void appendShared(BlockPos at, CompoundTag page, SharedCells shared) {
        var size = Structures.validateTemplate(page);
        int pageLimit = 32_768;
        int count = page.getListOrEmpty("blocks").size();
        if (count == 0 || count > pageLimit || page.getListOrEmpty("palette").size() > pageLimit
                || size.getX() > pageLimit / size.getY() / size.getZ()) {
            throw new IllegalArgumentException("Invalid shared blueprint page dimensions or block count");
        }
        appendTemplate(page, at, size, true, shared);
    }

    private int appendTemplate(CompoundTag root, BlockPos offset, BlockPos size, boolean positionEntities,
            SharedCells shared) {
        var registry = AtelierClient.workLevel().registryAccess().lookupOrThrow(Registries.BLOCK);
        var entries = root.getListOrEmpty("palette");
        var palette = new BlockState[entries.size()];
        var buffer = new ByteArrayOutputStream();
        var cells = shared == null ? new SectionCells() : shared.positions();
        int previous = cells.size();

        for (var tag : root.getListOrEmpty("blocks")) {
            if (!(tag instanceof CompoundTag block)) {
                throw new IllegalArgumentException("Invalid block entry");
            }
            var relative = Structures.validateBlock(block, size, palette.length);
            var pos = shared == null ? offset.offset(relative) : sharedPosition(offset, relative, shared.size());
            int index = block.getIntOr("state", -1);
            if (!packed(pos) || !cells.add(pos)) {
                throw new IllegalArgumentException("Invalid or duplicate template position: " + pos.toShortString());
            }
            if (palette[index] == null) {
                if (!(entries.get(index) instanceof CompoundTag entry)) {
                    throw new IllegalArgumentException("Invalid palette entry");
                }
                palette[index] = Structures.readPaletteEntry(registry, entry);
                if (shared != null) {
                    Structures.validateState(palette[index]);
                }
            }

            region.addBlock(pos, palette[index]);
            if (block.get("nbt") instanceof CompoundTag nbt) {
                if (shared != null) {
                    if (!shared.contents()) {
                        throw new IllegalArgumentException("Unexpected container contents in shared blueprint");
                    }
                    Structures.validateBlockData(palette[index], nbt);
                }
                if (positionEntities) {
                    // Archive records use clipboard positions, not coordinates within a transfer page.
                    nbt.putInt("x", pos.getX());
                    nbt.putInt("y", pos.getY());
                    nbt.putInt("z", pos.getZ());
                }
                buffer.reset();
                entities.put(pos.asLong(), CompressedBlockEntity.compress(nbt, buffer));
            }
        }
        return cells.size() - previous;
    }

    private static BlockPos sharedPosition(BlockPos offset, BlockPos relative, BlockPos size) {
        long x = (long) offset.getX() + relative.getX();
        long y = (long) offset.getY() + relative.getY();
        long z = (long) offset.getZ() + relative.getZ();
        if (x < 0 || x >= size.getX() || y < 0 || y >= size.getY() || z < 0 || z >= size.getZ()) {
            throw new IllegalArgumentException("Block lies outside the shared blueprint dimensions");
        }
        return new BlockPos((int) x, (int) y, (int) z);
    }

    static boolean packed(BlockPos pos) {
        return BlockPos.of(pos.asLong()).equals(pos);
    }

    record Part(long section, BitSet cells) {
    }

    ArrayDeque<Part> parts(boolean air) {
        var sections = new SectionCells();
        region.forEachEntry((x, y, z, state) -> {
            if (air || !state.isAir()) {
                var pos = new BlockPos(x, y, z);
                if (!packed(pos)) {
                    throw new IllegalArgumentException(
                            "Source position exceeds clipboard bounds: " + pos.toShortString());
                }

                Structures.validateState(state);
                sections.add(pos);
            }
        });
        var parts = new ArrayDeque<Part>();
        sections.sections((id, bits) -> parts.add(new Part(id, bits)));
        if (parts.isEmpty()) {
            throw new IllegalArgumentException("Structure has no blocks to import. Enable air to include empty cells.");
        }

        return parts;
    }

    JsonObject validateContents(boolean contents) {
        var omitted = new JsonObject();
        var carried = contents ? new HashSet<BlockImage>() : null;
        long total = 0;
        for (var entry : entities.long2ObjectEntrySet()) {
            var pos = BlockPos.of(entry.getLongKey());
            var state = region.getBlockState(pos);
            if (state.isAir()) {
                throw new IllegalArgumentException("Block entity has no block at " + pos.toShortString());
            }

            if (contents) {
                var tag = decompress(entry.getValue());
                try {
                    Structures.validateBlockData(state, tag);
                } catch (IllegalArgumentException e) {
                    throw new IllegalArgumentException(e.getMessage() + " at source " + pos.toShortString(), e);
                }
                tag.remove("id");
                tag.remove("x");
                tag.remove("y");
                tag.remove("z");
                if (carried.add(new BlockImage(state, tag)) && (total += tag.sizeInBytes()) > MAX_NBT_BYTES) {
                    throw new IllegalArgumentException("Imported block entity data exceeds the 16 MiB transfer limit");
                }
            } else {
                String type = BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
                omitted.addProperty(type, 1 + (omitted.has(type) ? omitted.get(type).getAsInt() : 0));
            }
        }
        return omitted;
    }

    void uploadNext(ArrayDeque<Part> queue, JsonObject args, int partIndex, BlockPos sourceOrigin, boolean contents,
            long accessGeneration) {
        var origin = Values.point(args, "at");
        args.addProperty("partIndex", partIndex);
        args.addProperty("data", "");
        int wireLimit = AtelierPackets.argumentLimit("structure_import");
        if (accessGeneration != 0) {
            wireLimit -= ",\"accessGeneration\":".length() + Long.toString(accessGeneration).length();
        }
        while (!queue.isEmpty()) {
            var part = queue.remove();
            var anchor = SectionPos.of(part.section()).origin();
            var offset = anchor.subtract(sourceOrigin);
            var target = new BlockPos(Math.addExact(origin.getX(), offset.getX()),
                    Math.addExact(origin.getY(), offset.getY()), Math.addExact(origin.getZ(), offset.getZ()));
            args.add("partAt", Values.point(target));
            args.addProperty("lastPart", queue.isEmpty());
            int dataLimit = wireLimit - args.toString().length();
            if (dataLimit < 4) {
                throw new IllegalArgumentException("Structure options leave no space for page data");
            }
            int compressedLimit = Math.min(AtelierPackets.MAX_STRUCTURE_BYTES, dataLimit / 4 * 3);
            byte[] encoded = encode(part, anchor, contents, compressedLimit, false);
            if (encoded != null) {
                args.addProperty("data", Base64.getEncoder().encodeToString(encoded));
                return;
            }

            splitPart(queue, part);
        }

        throw new IllegalArgumentException("Empty structure upload");
    }

    record EncodedPart(BlockPos at, byte[] bytes) {
    }

    EncodedPart encodeShared(ArrayDeque<Part> queue, BlockPos origin, boolean contents) {
        while (!queue.isEmpty()) {
            var part = queue.remove();
            var anchor = SectionPos.of(part.section()).origin();
            byte[] encoded = encode(part, anchor, contents, AtelierPackets.MAX_STRUCTURE_BYTES, true);
            if (encoded != null) {
                return new EncodedPart(anchor.subtract(origin), encoded);
            }
            splitPart(queue, part);
        }

        throw new IllegalArgumentException("Empty shared blueprint upload");
    }

    private static void splitPart(ArrayDeque<Part> queue, Part part) {
        var bits = part.cells();
        if (bits.cardinality() < 2) {
            throw new IllegalArgumentException("The data on one block exceeds the network limit");
        }
        int mid = (bits.nextSetBit(0) + bits.length()) / 2;
        var second = (BitSet) bits.clone();
        second.clear(0, mid);
        bits.clear(mid, bits.length());
        queue.addFirst(new Part(part.section(), second));
        queue.addFirst(part);
    }

    private byte[] encode(Part part, BlockPos anchor, boolean contents, int compressedLimit, boolean shared) {
        var palette = new ListTag();
        var states = new LinkedHashMap<BlockState, Integer>();
        var blocks = new ListTag();
        SectionCells.each(part.section(), part.cells(), pos -> {
            var block = new CompoundTag();
            block.put("pos", Structures.vector(pos.subtract(anchor)));
            block.putInt("state", states.computeIfAbsent(region.getBlockState(pos), state -> {
                palette.add(NbtUtils.writeBlockState(state));
                return palette.size() - 1;
            }));

            if (contents) {
                var entity = entities.get(pos.asLong());
                if (entity != null) {
                    var data = decompress(entity);
                    if (shared) {
                        data.remove("x");
                        data.remove("y");
                        data.remove("z");
                    }
                    block.put("nbt", data);
                }
            }
            blocks.add(block);
        });
        var root = new CompoundTag();
        root.putInt("DataVersion", Structures.currentVersion());
        root.put("size", Structures.vector(new BlockPos(16, 16, 16)));
        root.put("palette", palette);
        root.put("blocks", blocks);
        if (root.sizeInBytes() > MAX_NBT_BYTES) {
            return null;
        }

        var bytes = new ByteArrayOutputStream();
        var bounded = new OutputStream() {
            @Override
            public void write(int value) throws IOException {
                reserve(1);
                bytes.write(value);
            }

            @Override
            public void write(byte[] data, int offset, int length) throws IOException {
                reserve(length);
                bytes.write(data, offset, length);
            }

            private void reserve(int length) throws PageTooLarge {
                if (bytes.size() + length > compressedLimit) {
                    throw new PageTooLarge();
                }
            }
        };
        try {
            NbtIo.writeCompressed(root, bounded);
        } catch (PageTooLarge e) {
            return null;
        } catch (IOException e) {
            throw new IllegalArgumentException("Invalid structure data", e);
        }
        return bytes.toByteArray();
    }

    private static final class PageTooLarge extends IOException {
    }

    static CompoundTag decompress(CompressedBlockEntity entity) {
        var data = entity.decompress(new CompressedBlockEntity.DecompressionLimiter(MAX_NBT_BYTES, false));
        if (data == null) {
            throw new IllegalArgumentException("Unusable or oversized block entity data in structure");
        }
        return data;
    }
}
