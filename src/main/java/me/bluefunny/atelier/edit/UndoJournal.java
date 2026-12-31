package me.bluefunny.atelier.edit;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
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
import me.bluefunny.atelier.server.AtelierPermission.Decision;

/** Versioned, server-owned changes. World data holds only complete entries, split below the NBT string limit. */
public final class UndoJournal implements AutoCloseable {
    private static final int VERSION = 4;
    private static final int PAGE = 24 * 1024;
    private static final int ENCODED_PAGE = PAGE / 3 * 4;
    private static final int IMAGE_LIMIT = 16 * 1024 * 1024;
    private final Pages pages = new Pages();
    private final DataOutputStream out;
    private final Map<BlockImage, Integer> palette = new HashMap<>();
    private int written;
    private boolean writable = true;

    public UndoJournal(UUID world, BuildAction action) throws IOException {
        out = output(pages);
        out.writeInt(VERSION);
        out.writeUTF(world.toString());
        out.writeUTF(action.owner().toString());
        out.writeUTF(action.id().toString());
    }

    public void append(BuildAction action) throws IOException {
        beginWrite();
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
        writable = true;
    }

    public void finish(Map<String, String> records, BuildAction action, BuildHistory.Inverse inverse,
            BuildHistory.Approval approval) throws IOException {
        beginWrite();
        if (!action.finished() || action.unconfirmed() != 0 || action.changes().size() != written) {
            throw new IllegalStateException("Incomplete undo receipt");
        }
        requirements(action.requirements());
        requirements(action.reverseRequirements());
        out.writeBoolean(inverse != null);
        if (inverse != null) {
            out.writeUTF(inverse.original().toString());
            out.writeBoolean(inverse.undone());
            ids(out, inverse.companions());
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
        out.writeBoolean(approval != null);
        if (approval != null) {
            writeId(out, approval.id());
        }
        out.close();
        if (approval != null) {
            saveApproval(records, action.id(), approval);
        }
        if (inverse != null) {
            records.put("undoOf/" + action.id(), inverse.original().toString());
        }
        publish(records, "undo/" + action.id(), pages);
    }

    private void beginWrite() throws IOException {
        if (!writable) {
            throw new IOException("Undo journal is no longer writable");
        }
        writable = false;
    }

    private static DataOutputStream output(Pages pages) throws IOException {
        return new DataOutputStream(new BufferedOutputStream(new GZIPOutputStream(pages)));
    }

    private static void writeId(DataOutputStream out, UUID id) throws IOException {
        out.writeLong(id.getMostSignificantBits());
        out.writeLong(id.getLeastSignificantBits());
    }

    private static UUID readId(DataInputStream in) throws IOException {
        return new UUID(in.readLong(), in.readLong());
    }

    private static void ids(DataOutputStream out, List<UUID> ids) throws IOException {
        out.writeInt(ids.size());
        for (var id : ids) {
            writeId(out, id);
        }
    }

    private static List<UUID> ids(DataInputStream in, int limit) throws IOException {
        int size = in.readInt();
        if (size < 0 || size > limit) {
            throw new IOException("Invalid undo group size");
        }
        if (size == 0) {
            return List.of();
        }
        var ids = new ArrayList<UUID>();
        for (int i = 0; i < size; i++) {
            ids.add(readId(in));
        }
        return ids;
    }

    private static void saveApproval(Map<String, String> records, UUID action, BuildHistory.Approval approval)
            throws IOException {
        String key = "undoGroup/" + approval.id();
        if (!records.containsKey(key)) {
            var pages = new Pages();
            try (var out = output(pages)) {
                out.writeUTF(approval.conversation());
                ids(out, approval.members());
            }
            publish(records, key, pages);
        }
        records.put("undoApproval/" + action, approval.id().toString());
    }

    private static void publish(Map<String, String> records, String key, Pages pages) {
        for (int i = 0; i < pages.complete.size(); i++) {
            records.put(key + "/" + i, pages.complete.get(i));
        }
        records.put(key, Integer.toString(pages.complete.size()));
    }

    public static boolean complete(Map<String, String> records, UUID action) {
        String key = "undo/" + action;
        try {
            int count = pageCount(records, key);
            for (int i = 0; i < count; i++) {
                page(records, key, i);
            }
            return true;
        } catch (IOException invalid) {
            return false;
        }
    }

    private static int pageCount(Map<String, String> records, String key) throws IOException {
        String value = records.get(key);
        if (value != null) {
            try {
                int count = Integer.parseInt(value);
                if (count > 0 && count < records.size()) {
                    return count;
                }
            } catch (NumberFormatException invalid) {
                throw new IOException("Invalid undo page count", invalid);
            }
        }
        throw new IOException("Invalid undo page count");
    }

    private static String page(Map<String, String> records, String key, int index) throws IOException {
        String encoded = records.get(key + "/" + index);
        if (encoded == null || encoded.isEmpty() || encoded.length() > ENCODED_PAGE) {
            throw new IOException("Invalid undo page");
        }
        return encoded;
    }

    public static final class Approvals {
        private final Map<String, String> records;
        private final Map<UUID, BuildHistory.Approval> groups = new HashMap<>();

        public Approvals(Map<String, String> records) {
            this.records = records;
        }

        public BuildHistory.Approval action(UUID action) throws IOException {
            String id = records.get("undoApproval/" + action);
            if (id == null) {
                return null;
            }
            var key = UUID.fromString(id);
            var approval = groups.get(key);
            if (approval != null) {
                return approval;
            }
            try (var in = input(records, "undoGroup/" + key)) {
                String conversation = in.readUTF();
                var members = ids(in, records.size());
                if (members.isEmpty() || in.read() != -1) {
                    throw new IOException("Invalid undo approval");
                }
                approval = new BuildHistory.Approval(key, conversation, members);
                groups.put(key, approval);
                return approval;
            }
        }
    }

    private void requirements(BuildAction.Requirements requirements) throws IOException {
        out.writeBoolean(requirements.scratch());
        out.writeBoolean(requirements.nbt() != null);
        out.writeBoolean(requirements.nbtRead());
        out.writeUTF(requirements.imported().name());
        out.writeInt(requirements.tools().size());
        for (var tool : requirements.tools()) {
            out.writeUTF(tool.name());
        }
    }

    @Override
    public void close() throws IOException {
        writable = false;
        out.close();
    }

    private void observation(ObservedBlock observation) throws IOException {
        out.writeLong(observation.revision());
        image(observation.image());
    }

    private void image(BlockImage image) throws IOException {
        try {
            writeImage(image);
        } catch (StackOverflowError invalid) {
            throw new IOException("Undo block entity is nested too deeply", invalid);
        }
    }

    private void writeImage(BlockImage image) throws IOException {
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
            var buffer = new ImageBuffer();
            NbtIo.writeCompressed(image.data(), buffer);
            var decoded = readImage(new ByteArrayInputStream(buffer.bytes, 0, buffer.size));
            if (!image.data().equals(decoded)) {
                throw new IOException("Block entity cannot be encoded exactly for undo");
            }
            out.writeInt(buffer.size);
            out.write(buffer.bytes, 0, buffer.size);
        }
    }

    private static CompoundTag readImage(InputStream payload) throws IOException {
        try {
            return NbtIo.readCompressed(payload, NbtAccounter.create(IMAGE_LIMIT));
        } catch (RuntimeException invalid) {
            throw new IOException("Invalid or oversized undo block entity", invalid);
        }
    }

    private static final class ImageBuffer extends OutputStream {
        private byte[] bytes = new byte[1024];
        private int size;

        private void reserve(int amount) throws IOException {
            if (amount > IMAGE_LIMIT - size) {
                throw new IOException("Block entity exceeds the undo image budget");
            }
            int length = size + amount;
            if (length > bytes.length) {
                bytes = Arrays.copyOf(bytes, Math.min(IMAGE_LIMIT, Math.max(length, bytes.length * 2)));
            }
        }

        @Override
        public void write(int value) throws IOException {
            reserve(1);
            bytes[size++] = (byte) value;
        }

        @Override
        public void write(byte[] values, int offset, int length) throws IOException {
            reserve(length);
            System.arraycopy(values, offset, bytes, size, length);
            size += length;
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

        private PageInput(Map<String, String> records, String key) throws IOException {
            this.records = records;
            this.key = key;
            pages = pageCount(records, key);
        }

        private boolean availablePage() throws IOException {
            if (page.available() == 0 && index < pages) {
                try {
                    page = new ByteArrayInputStream(Base64.getDecoder().decode(page(records, key, index++)));
                } catch (IllegalArgumentException invalid) {
                    throw new IOException("Invalid undo page encoding", invalid);
                }
            }
            return page.available() > 0;
        }

        @Override
        public int read() throws IOException {
            return availablePage() ? page.read() : -1;
        }

        @Override
        public int read(byte[] data, int offset, int length) throws IOException {
            return length == 0 ? 0 : availablePage() ? page.read(data, offset, length) : -1;
        }
    }

    private static DataInputStream input(Map<String, String> records, String key) throws IOException {
        return new DataInputStream(new BufferedInputStream(new GZIPInputStream(new PageInput(records, key))));
    }

    public record Receipt(BuildAction action, BuildAction.Phase phase, String reason, int changes, long sequence) {
    }

    /** Rehydrate in bounded server-thread slices. A cancelled read never publishes a partial action. */
    public static final class Recovery implements AutoCloseable {
        private final DataInputStream in;
        private final int version;
        private final Reader reader;
        private final BuildHistory history;
        private final Approvals approvals;
        private final int recordsSize;
        private final Receipt receipt;
        private final Function<ServerPlayer, Decision> canEditNbt;
        private final Map<BlockPos, String> skipped = new LinkedHashMap<>();
        private final List<Edit> conflicts = new ArrayList<>();
        private BuildAction.Requirements requirements;
        private BuildAction.Requirements reverse;
        private BuildHistory.Inverse inverse;
        private int index;
        private int rejected;
        private int conflictCount;

        /** Without an approval index, validate the receipt but restore only its confirmed changes. */
        public Recovery(Map<String, String> records, UUID world, long through, BuildHistory history,
                Approvals approvals, Receipt receipt, Function<String, BlockState> states,
                Function<ServerPlayer, Decision> canEditNbt) throws IOException {
            this.history = history;
            this.approvals = approvals;
            recordsSize = records.size();
            this.receipt = receipt;
            this.canEditNbt = canEditNbt;
            var action = receipt.action();
            in = input(records, "undo/" + action.id());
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
                requirements = reader.requirements(canEditNbt, version);
                reverse = reader.requirements(canEditNbt, version);
                if (in.readBoolean()) {
                    var original = UUID.fromString(in.readUTF());
                    boolean undone = in.readBoolean();
                    var companions = version >= 3 ? ids(in, recordsSize) : List.<UUID>of();
                    if (approvals != null) {
                        inverse = new BuildHistory.Inverse(original, undone, companions);
                    }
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
                var pos = BlockPos.of(in.readLong());
                var before = reader.observation();
                var image = reader.image();
                if (approvals != null) {
                    conflicts.add(new Edit(pos, before, image));
                }
                conflictCount++;
                if (--remaining == 0 || System.nanoTime() >= end) {
                    return true;
                }
            }
            BuildHistory.Approval approval = null;
            if (version >= 3 && in.readBoolean()) {
                var id = readId(in);
                if (approvals != null) {
                    approval = approvals.action(action.id());
                    if (approval == null || !approval.id().equals(id)) {
                        throw new IOException("Missing undo approval");
                    }
                }
            }
            // Reading through the trailer checks the checksum before publishing anything.
            if (in.read() != -1 || skipped.size() != rejected || conflictCount > rejected) {
                throw new IOException("Invalid undo receipt");
            }
            action.restoreReceipt(receipt.phase(), receipt.reason(), requirements, reverse, conflicts,
                    approvals == null ? Map.of() : skipped);
            history.restore(action, inverse, receipt.sequence(), approval);
            return false;
        }

        @Override
        public void close() throws IOException {
            in.close();
        }
    }

    private record Reader(DataInputStream in, long through, Function<String, BlockState> states,
            List<BlockImage> palette) {
        BuildAction.Requirements requirements(Function<ServerPlayer, Decision> canEditNbt, int version)
                throws IOException {
            boolean scratch = in.readBoolean();
            boolean nbt = in.readBoolean();
            boolean nbtRead = version >= 4 && in.readBoolean();
            var access = Structures.ImportAccess.valueOf(in.readUTF());
            var tools = EnumSet.noneOf(AxiomTool.class);
            int required = in.readInt();
            if (required < 0 || required > AxiomTool.values().length) {
                throw new IOException("Invalid undo tools");
            }
            for (int i = 0; i < required; i++) {
                tools.add(AxiomTool.valueOf(in.readUTF()));
            }
            return new BuildAction.Requirements(scratch, nbt ? canEditNbt : null, nbtRead, access, Set.copyOf(tools));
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
                data = readImage(new ByteArrayInputStream(payload));
            }
            var value = new BlockImage(state, data, key);
            palette.add(value);
            return value;
        }
    }
}
