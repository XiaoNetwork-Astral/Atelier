package me.bluefunny.atelier.client;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.BitSet;
import java.util.LinkedHashMap;

import com.google.gson.JsonObject;
import com.moulberry.axiom.render.regions.ChunkedBlockRegion;
import com.moulberry.axiom.world_modification.CompressedBlockEntity;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.world.level.block.state.BlockState;

import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;

import me.bluefunny.atelier.edit.SectionCells;
import me.bluefunny.atelier.edit.Structures;
import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.protocol.Values;

/** The small vanilla envelope is a transport, independent from the actual file format. */
record StructureClipboard(ChunkedBlockRegion region, Long2ObjectMap<CompressedBlockEntity> entities) {
    StructureClipboard() {
        this(new ChunkedBlockRegion(), new Long2ObjectOpenHashMap<>());
    }

    boolean containsAir() {
        boolean[] air = {false};
        region.forEachEntry((x, y, z, state) -> air[0] |= state.isAir());
        return air[0];
    }

    void append(BlockPos origin, BlockBox area, String encoded) {
        CompoundTag page;
        try {
            var data = Base64.getDecoder().decode(encoded);
            page = NbtIo.readCompressed(new ByteArrayInputStream(data), NbtAccounter.create(16L << 20));
        } catch (IOException e) {
            throw new IllegalArgumentException("Invalid structure page", e);
        }

        var registry = Minecraft.getInstance().level.registryAccess().lookupOrThrow(Registries.BLOCK);
        var palette = new ArrayList<BlockState>();
        for (var state : page.getList("palette", CompoundTag.TAG_COMPOUND)) {
            palette.add(NbtUtils.readBlockState(registry, (CompoundTag) state));
        }

        var buffer = new ByteArrayOutputStream();
        var cells = new SectionCells();
        for (var tag : page.getList("blocks", CompoundTag.TAG_COMPOUND)) {
            var block = (CompoundTag) tag;
            var world = area.min().offset(Structures.readVector(block.getList("pos", CompoundTag.TAG_INT)));
            if (!area.contains(world) || !cells.add(world)) {
                throw new IllegalArgumentException("Invalid export position");
            }

            var pos = world.subtract(origin);
            var state = palette.get(block.contains("state", CompoundTag.TAG_ANY_NUMERIC) ? block.getInt("state") : -1);
            region.addBlock(pos, state);
            if (block.get("nbt") instanceof CompoundTag nbt) {
                nbt.putInt("x", pos.getX());
                nbt.putInt("y", pos.getY());
                nbt.putInt("z", pos.getZ());
                buffer.reset();
                entities.put(pos.asLong(), CompressedBlockEntity.compress(nbt, buffer));
            }
        }

        if (cells.size() != area.sizeX() * area.sizeY() * area.sizeZ()) {
            throw new IllegalArgumentException("Incomplete export");
        }
    }

    record Part(long section, BitSet cells) {
    }

    ArrayDeque<Part> parts(boolean air) {
        var sections = new SectionCells();
        region.forEachEntry((x, y, z, state) -> {
            if (air || !state.isAir()) {
                sections.add(new BlockPos(x, y, z));
            }
        });
        var parts = new ArrayDeque<Part>();
        sections.sections((id, bits) -> parts.add(new Part(id, bits)));
        if (parts.isEmpty()) {
            throw new IllegalArgumentException("Structure has no blocks to import. Enable air to include empty cells.");
        }

        return parts;
    }

    void uploadNext(ArrayDeque<Part> queue, JsonObject args, int partIndex, boolean contents) {
        var origin = Values.point(args, "at");
        while (!queue.isEmpty()) {
            var part = queue.remove();
            var anchor = SectionPos.of(part.section()).origin();
            byte[] encoded = encode(part, anchor, contents);
            if (encoded.length <= AtelierPackets.MAX_STRUCTURE_BYTES) {
                var offset = anchor.subtract(region.min());
                var target = new BlockPos(Math.addExact(origin.getX(), offset.getX()),
                        Math.addExact(origin.getY(), offset.getY()), Math.addExact(origin.getZ(), offset.getZ()));
                args.add("partAt", Values.point(target));
                args.addProperty("partIndex", partIndex);
                args.addProperty("lastPart", queue.isEmpty());
                args.addProperty("data", Base64.getEncoder().encodeToString(encoded));
                return;
            }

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

        throw new IllegalArgumentException("Empty structure upload");
    }

    private byte[] encode(Part part, BlockPos anchor, boolean contents) {
        var palette = new ListTag();
        var states = new LinkedHashMap<BlockState, Integer>();
        var blocks = new ListTag();
        var limiter = new CompressedBlockEntity.DecompressionLimiter(16L << 20, false);
        SectionCells.each(part.section(), part.cells(), pos -> {
            var block = new CompoundTag();
            block.put("pos", Structures.vector(pos.subtract(anchor)));
            block.putInt("state", states.computeIfAbsent(region.getBlockState(pos), state -> {
                palette.add(NbtUtils.writeBlockState(state));
                return palette.size() - 1;
            }));

            if (contents && entities.containsKey(pos.asLong())) {
                var data = entities.get(pos.asLong()).decompress(limiter);
                if (data == null) {
                    throw new IllegalArgumentException("Unsupported block entity in structure");
                }

                block.put("nbt", data);
            }
            blocks.add(block);
        });
        var root = new CompoundTag();
        root.putInt("DataVersion", Structures.currentVersion());
        root.put("size", Structures.vector(new BlockPos(16, 16, 16)));
        root.put("palette", palette);
        root.put("blocks", blocks);
        var bytes = new ByteArrayOutputStream();

        try {
            NbtIo.writeCompressed(root, bytes);
        } catch (IOException e) {
            throw new IllegalArgumentException("Invalid structure data", e);
        }

        return bytes.toByteArray();
    }
}
