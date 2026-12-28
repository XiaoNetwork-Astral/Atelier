package me.bluefunny.atelier.edit;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.state.BlockState;

import me.bluefunny.atelier.axiom.AxiomTool;
import me.bluefunny.atelier.edit.NativeBatch.Change;
import me.bluefunny.atelier.edit.NativeBatch.Edit;

/** Versioned, server-owned changes. World data holds only complete entries, split below the NBT string limit. */
public final class UndoJournal implements AutoCloseable {
    private static final int VERSION = 2;
    private static final int PAGE = 24 * 1024;
    private static final int IMAGE_LIMIT = 16 * 1024 * 1024;
    private final Pages pages = new Pages();
    private final DataOutputStream out;
    private final Map<BlockImage, Integer> palette = new HashMap<>();
    private int written;

    public UndoJournal(UUID world, BuildAction action) throws IOException {
        out = new DataOutputStream(new BufferedOutputStream(new GZIPOutputStream(pages)));
        out.writeInt(VERSION);
        out.writeUTF(world.toString());
        out.writeUTF(action.owner().toString());
        out.writeUTF(action.id().toString());
    }

    public void append(BuildAction action) throws IOException {
        var changes = action.changes();
        while (written < changes.size()) {
            var change = changes.get(written);
            if (written % 1024 == 0) {
                palette.clear();
            }

            out.writeLong(change.pos().asLong());
            observation(change.before());
            observation(change.after());
            var pins = change.pinned();
            out.writeInt(pins == null ? -1 : pins.size());
            if (pins != null) {
                for (var pin : pins) {
                    out.writeUTF(pin);
                }
            }
            out.writeBoolean(change.companion() != null);
            if (change.companion() != null) {
                observation(change.companion());
            }
            written++;
        }
    }

    public void finish(Map<String, String> records, BuildAction action, BuildHistory.Inverse inverse)
            throws IOException {
        if (!action.finished() || action.unconfirmed() != 0 || action.changes().size() != written) {
            throw new IllegalStateException("Incomplete undo receipt");
        }
        requirements(action.requirements());
        requirements(action.reverseRequirements());
        out.writeBoolean(inverse != null);
        if (inverse != null) {
            out.writeUTF(inverse.original().toString());
            out.writeBoolean(inverse.undone());
        }

        // A failed inverse can remember a conflict on one half of a linked pair.
        var skipped = action.skipped();
        out.writeInt(skipped.size());
        for (var entry : skipped.entrySet()) {
            out.writeLong(entry.getKey().asLong());
            out.writeUTF(entry.getValue());
        }
        if (inverse != null && skipped.containsValue(NativeBatch.CHANGED_SINCE_READ)) {
            palette.clear();
            for (var edit : action.edits()) {
                var reason = skipped.get(edit.pos());
                if (NativeBatch.CHANGED_SINCE_READ.equals(reason) || NativeBatch.LINKED_BLOCK_CHANGED.equals(reason)) {
                    out.writeBoolean(true);
                    out.writeLong(edit.pos().asLong());
                    observation(edit.before());
                    image(edit.target());
                }
            }
        }
        out.writeBoolean(false);
        out.close();
        String key = "undo/" + action.id();
        for (int i = 0; i < pages.complete.size(); i++) {
            records.put(key + "/" + i, pages.complete.get(i));
        }
        if (inverse != null) {
            records.put("undoOf/" + action.id(), inverse.original().toString());
        }
        records.put(key, Integer.toString(pages.complete.size()));
    }

    private void requirements(BuildAction.Requirements requirements) throws IOException {
        out.writeBoolean(requirements.scratch());
        out.writeBoolean(requirements.nbt() != null);
        out.writeUTF(requirements.imported().name());
        out.writeInt(requirements.tools().size());
        for (var tool : requirements.tools()) {
            out.writeUTF(tool.name());
        }
    }

    @Override
    public void close() throws IOException {
        out.close();
    }

    private void observation(ObservedBlock observation) throws IOException {
        out.writeLong(observation.revision());
        image(observation.image());
    }

    private void image(BlockImage image) throws IOException {
        var known = palette.putIfAbsent(image, palette.size());
        if (known != null) {
            out.writeInt(known);
            return;
        }
        out.writeInt(-1);
        out.writeUTF(BlockStateParser.serialize(image.state()));
        out.writeUTF(image.biome() == null ? "" : image.biome().location().toString());
        if (image.data() == null) {
            out.writeInt(0);
        } else {
            var buffer = new ByteArrayOutputStream();
            NbtIo.writeCompressed(image.data(), buffer);
            if (buffer.size() > IMAGE_LIMIT) {
                throw new IOException("Block entity exceeds the undo image budget");
            }
            out.writeInt(buffer.size());
            buffer.writeTo(out);
        }
    }

    private static final class Pages extends OutputStream {
        private final byte[] buffer = new byte[PAGE];
        private final List<String> complete = new ArrayList<>();
        private int size;

        @Override
        public void write(int b) {
            buffer[size++] = (byte) b;
            if (size == buffer.length) {
                flush();
            }
        }

        @Override
        public void write(byte[] data, int offset, int length) {
            while (length > 0) {
                int bytes = Math.min(length, buffer.length - size);
                System.arraycopy(data, offset, buffer, size, bytes);
                offset += bytes;
                length -= bytes;
                size += bytes;
                if (size == buffer.length) {
                    flush();
                }
            }
        }

        @Override
        public void flush() {
            if (size != 0) {
                complete.add(Base64.getEncoder().encodeToString(Arrays.copyOf(buffer, size)));
                size = 0;
            }
        }

        @Override
        public void close() {
            flush();
        }
    }

    private static final class PageInput extends InputStream {
        private final String key;
        private final Map<String, String> records;
        private final int pages;
        private int index;
        private ByteArrayInputStream page = new ByteArrayInputStream(new byte[0]);

        private PageInput(Map<String, String> records, UUID id) throws IOException {
            this.records = records;
            key = "undo/" + id;
            pages = Integer.parseInt(records.get(key));
            if (pages < 1 || pages > records.size()) {
                throw new IOException("Invalid undo page count");
            }
        }

        private boolean availablePage() {
            if (page.available() == 0 && index < pages) {
                page = new ByteArrayInputStream(Base64.getDecoder().decode(records.get(key + "/" + index++)));
            }
            return page.available() > 0;
        }

        @Override
        public int read() {
            return availablePage() ? page.read() : -1;
        }

        @Override
        public int read(byte[] data, int offset, int length) {
            return length == 0 ? 0 : availablePage() ? page.read(data, offset, length) : -1;
        }
    }

    public record Receipt(BuildAction action, BuildAction.Phase phase, String reason, int changes, long sequence) {
    }

    /** Rehydrate in bounded server-thread slices. A cancelled read never publishes a partial action. */
    public static final class Recovery implements AutoCloseable {
        private final DataInputStream in;
        private final int version;
        private final Reader reader;
        private final BuildHistory history;
        private final Receipt receipt;
        private final Predicate<ServerPlayer> canEditNbt;
        private final Map<BlockPos, String> skipped = new LinkedHashMap<>();
        private final List<Edit> conflicts = new ArrayList<>();
        private BuildAction.Requirements requirements;
        private BuildAction.Requirements reverse;
        private BuildHistory.Inverse inverse;
        private int index;
        private int rejected;

        public Recovery(Map<String, String> records, UUID world, long through, BuildHistory history, Receipt receipt,
                Function<String, BlockState> states, Predicate<ServerPlayer> canEditNbt) throws IOException {
            this.history = history;
            this.receipt = receipt;
            this.canEditNbt = canEditNbt;
            var action = receipt.action();
            var stream = new GZIPInputStream(new PageInput(records, action.id()));
            in = new DataInputStream(new BufferedInputStream(stream));
            try {
                version = in.readInt();
                if (version < 1 || version > VERSION || !in.readUTF().equals(world.toString())
                        || !in.readUTF().equals(action.owner().toString())
                        || !in.readUTF().equals(action.id().toString())
                        || receipt.changes() < 0) {
                    throw new IOException("Mismatched undo receipt");
                }
            } catch (IOException | RuntimeException invalid) {
                in.close();
                throw invalid;
            }
            action.storage(history.storage());
            reader = new Reader(in, through, states, new ArrayList<>());
        }

        public boolean advance() throws IOException {
            var action = receipt.action();
            int remaining = 256;
            long end = System.nanoTime() + 500_000L;
            while (index < receipt.changes()) {
                if (index++ % 1024 == 0) {
                    reader.palette().clear();
                }
                var pos = BlockPos.of(in.readLong());
                var before = reader.observation();
                var after = reader.observation();
                int size = in.readInt();
                if (size < -1) {
                    throw new IOException("Invalid undo pins");
                }
                Set<String> pins = null;
                if (size >= 0) {
                    pins = new HashSet<>();
                    for (int j = 0; j < size; j++) {
                        pins.add(in.readUTF());
                    }
                    pins = Set.copyOf(pins);
                }
                var companion = version >= 2 && in.readBoolean() ? reader.observation() : null;
                if (companion != null) {
                    var partner = BlockLinks.partner(pos, before.image().state());
                    if (partner == null || before.image().state() != after.image().state()
                            || !BlockLinks.paired(pos, before.image().state(), partner, companion.image().state())) {
                        throw new IOException("Invalid undo companion");
                    }
                }
                action.restoreChange(new Change(pos, before, after, pins, companion));
                if (--remaining == 0 || System.nanoTime() >= end) {
                    return true;
                }
            }
            if (requirements == null) {
                requirements = reader.requirements(canEditNbt);
                reverse = reader.requirements(canEditNbt);
                if (in.readBoolean()) {
                    inverse = new BuildHistory.Inverse(UUID.fromString(in.readUTF()), in.readBoolean());
                }
                rejected = in.readInt();
                reader.palette().clear();
            }

            while (skipped.size() < rejected) {
                if (skipped.put(BlockPos.of(in.readLong()), in.readUTF()) != null) {
                    throw new IOException("Duplicate undo conflict");
                }
                if (--remaining == 0 || System.nanoTime() >= end) {
                    return true;
                }
            }
            while (in.readBoolean()) {
                conflicts.add(new Edit(BlockPos.of(in.readLong()), reader.observation(), reader.image()));
                if (--remaining == 0 || System.nanoTime() >= end) {
                    return true;
                }
            }
            // Reading through the trailer checks the checksum before publishing anything.
            if (in.read() != -1 || skipped.size() != rejected || conflicts.size() > rejected) {
                throw new IOException("Invalid undo receipt");
            }
            action.restoreReceipt(receipt.phase(), receipt.reason(), requirements, reverse, conflicts, skipped);
            history.restore(action, inverse, receipt.sequence());
            return false;
        }

        @Override
        public void close() throws IOException {
            in.close();
        }
    }

    private record Reader(DataInputStream in, long through, Function<String, BlockState> states,
            List<BlockImage> palette) {
        BuildAction.Requirements requirements(Predicate<ServerPlayer> canEditNbt) throws IOException {
            boolean scratch = in.readBoolean();
            boolean nbt = in.readBoolean();
            var access = Structures.ImportAccess.valueOf(in.readUTF());
            var tools = EnumSet.noneOf(AxiomTool.class);
            int required = in.readInt();
            if (required < 0 || required > AxiomTool.values().length) {
                throw new IOException("Invalid undo tools");
            }
            for (int i = 0; i < required; i++) {
                tools.add(AxiomTool.valueOf(in.readUTF()));
            }
            return new BuildAction.Requirements(scratch, nbt ? canEditNbt : null, access, Set.copyOf(tools));
        }

        ObservedBlock observation() throws IOException {
            long revision = in.readLong();
            if (revision <= 0 || revision > through) {
                throw new IOException("Undo revision outside the world history");
            }
            return new ObservedBlock(image(), revision);
        }

        BlockImage image() throws IOException {
            int index = in.readInt();
            if (index != -1) {
                return palette.get(index);
            }
            var state = states.apply(in.readUTF());
            String biome = in.readUTF();
            var key = biome.isEmpty() ? null : ResourceKey.create(Registries.BIOME, ResourceLocation.parse(biome));
            int length = in.readInt();
            if (length < 0 || length > IMAGE_LIMIT) {
                throw new IOException("Invalid undo image");
            }
            CompoundTag data = null;
            if (length > 0) {
                var payload = new byte[length];
                in.readFully(payload);
                data = NbtIo.readCompressed(new ByteArrayInputStream(payload), NbtAccounter.create(IMAGE_LIMIT));
            }
            var value = new BlockImage(state, data, key);
            palette.add(value);
            return value;
        }
    }
}
