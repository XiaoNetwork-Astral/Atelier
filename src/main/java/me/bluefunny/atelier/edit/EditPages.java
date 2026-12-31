package me.bluefunny.atelier.edit;

import java.io.EOFException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.RandomAccess;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;

import me.bluefunny.atelier.edit.NativeBatch.Edit;
import me.bluefunny.atelier.edit.NativeBatch.Support;

/**
 * Immutable section pages. While a proposal is live only the spatial index, palettes and a small read cache reside in
 * memory. The server owns the channel, including in single player. This is a scratch format; it never reads or writes a
 * player blueprint.
 */
public final class EditPages extends AbstractList<Edit> implements RandomAccess, AutoCloseable {
    public static final int THRESHOLD = 8192;
    private static final int STRIDE = Short.BYTES + Integer.BYTES + Long.BYTES;

    private record Material(BlockImage before, BlockImage after, Support support, Set<String> pins) {
        Material(Edit edit) {
            this(edit.before().image(), edit.target(), edit.support(), edit.pinned());
        }
    }

    public record Page(long section, int start, int diskStart, int count, BlockBox bounds, BitSet cells, boolean shaped,
            boolean supported, boolean linked, int uniform) {
        public boolean contains(BlockPos pos) {
            return SectionPos.asLong(pos) == section && cells.get(SectionPos.sectionRelativePos(pos));
        }

        boolean copyable() {
            return uniform >= 0 && !supported && !linked;
        }
    }

    private final List<Material> palette = new ArrayList<>();
    private final Map<Long, Page> bySection = new LinkedHashMap<>();
    private final List<Page> pages = new ArrayList<>();
    private final LinkedHashMap<Integer, ByteBuffer> cached = new LinkedHashMap<>(16, 0.75f, true);
    private FileChannel file;
    private int length;
    private BlockBox bounds;
    private boolean shaped;
    private final List<Edit> linked = new ArrayList<>();
    private final Set<BlockPos> supports = new HashSet<>();
    private boolean projectedSupports;
    private Page recent;
    private ByteBuffer buffer;
    private Page indexed;
    private short[] positions;
    private Map<Page, HistoryStorage.Block> archived;

    public static final class Writer implements AutoCloseable {
        private EditPages result;
        private EditPages source;
        private final Map<Material, Integer> indices = new HashMap<>();

        public Writer() {
            this(false);
        }

        public static Writer forHistory() {
            return new Writer(true);
        }

        private Writer(boolean recordedOrder) {
            result = new EditPages(recordedOrder);
            try {
                // A single atomic create/open allows the OS to reclaim the file even on process exit.
                Path path = Path.of(System.getProperty("java.io.tmpdir"), "atelier-" + UUID.randomUUID() + ".pages");
                result.file = FileChannel.open(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.READ,
                        StandardOpenOption.WRITE, StandardOpenOption.DELETE_ON_CLOSE);
            } catch (IOException error) {
                throw new UncheckedIOException("Cannot reserve temporary storage for the design", error);
            }
        }

        public void append(List<Edit> input) {
            var grouped = new LinkedHashMap<Long, List<Edit>>();
            for (var edit : input) {
                grouped.computeIfAbsent(SectionPos.asLong(edit.pos()), ignored -> new ArrayList<>()).add(edit);
            }

            grouped.forEach(this::page);
        }

        private void page(long section, List<Edit> edits) {
            if (result.bySection.containsKey(section)) {
                throw new IllegalArgumentException("Section supplied twice");
            }
            if (!result.recordedOrder) {
                edits.sort(Comparator.comparingInt(edit -> BuildOrder.cell(edit.pos())));
            }

            var data = ByteBuffer.allocate(edits.size() * STRIDE);
            var cells = new BitSet();
            BlockBox area = BlockBox.of(edits.getFirst().pos());
            boolean shaped = false;
            boolean supported = false;
            int beforeLinks = result.linked.size();
            int uniform = edits.getFirst().target().state().isAir() ? 1 : 0;

            for (var edit : edits) {
                var at = SectionPos.sectionRelativePos(edit.pos());
                if (cells.get(at)) {
                    throw new IllegalArgumentException("Duplicate edit at " + edit.pos());
                }

                cells.set(at);
                var key = new Material(edit);
                var index = indices.computeIfAbsent(key, k -> {
                    result.palette.add(k);
                    return result.palette.size() - 1;
                });
                data.putShort(at).putInt(index).putLong(edit.before().revision());
                area = area.include(edit.pos());
                int type = edit.target().state().isAir() ? 1 : 0;
                if (type != uniform) {
                    uniform = -1;
                }

                shaped |= Connections.shaped(edit);
                if (BlockLinks.partner(edit) != null) {
                    result.linked.add(edit);
                }

                var support = edit.support();
                if (support != null) {
                    supported = true;
                    result.supports.add(support.pos());
                    result.projectedSupports |= support.projectedState() != null;
                }
            }
            data.flip();
            write(data);
            record(new Page(section, result.length, result.length, edits.size(), area, cells, shaped, supported,
                    result.linked.size() != beforeLinks, uniform));
        }

        private void write(ByteBuffer data) {
            try {
                while (data.hasRemaining()) {
                    result.file.write(data);
                }
            } catch (IOException error) {
                throw new UncheckedIOException("Could not store the complete design", error);
            }
        }

        private void record(Page page) {
            result.shaped |= page.shaped;
            result.length = Math.addExact(result.length, page.count);
            result.pages.add(page);
            result.bySection.put(page.section, page);
            var area = page.bounds;
            result.bounds = result.bounds == null ? area : result.bounds.include(area.min()).include(area.max());
        }

        // Raw pages contain palette indices. Seed the writer before adding any new material.
        Writer(EditPages source, Predicate<Page> keep) {
            this(source.recordedOrder);
            // If every surviving page will be re-encoded, retain only its live materials.
            if (source.pages.stream().noneMatch(page -> page.copyable() && keep.test(page))) {
                return;
            }
            this.source = source;
            for (var value : source.palette) {
                indices.put(value, result.palette.size());
                result.palette.add(value);
            }
        }

        // Unchanged homogeneous pages need no materialization, grouping, or cell-level validation.
        boolean copy(Page p) {
            if (source == null || !p.copyable()) {
                return false;
            }
            write(source.read(p).duplicate());
            record(new Page(p.section, result.length, result.length, p.count, p.bounds, p.cells, p.shaped, false, false,
                    p.uniform));
            return true;
        }

        public Edit find(BlockPos pos) {
            return result.find(pos);
        }

        public EditPages finish() {
            var pages = result;
            if (!pages.recordedOrder) {
                pages.orderSections();
            }

            result = null;
            indices.clear();
            return pages;
        }

        @Override
        public void close() {
            if (result != null) {
                result.close();
            }
        }
    }

    private final boolean recordedOrder;

    private EditPages(boolean recordedOrder) {
        this.recordedOrder = recordedOrder;
    }

    // Swap only the page index, never materialize the whole on-disk proposal to order its blocks.
    private void orderSections() {
        pages.sort((a, b) -> BuildOrder.compareSections(a.bounds.min(), b.bounds.min()));
        int start = 0;
        for (int i = 0; i < pages.size(); i++) {
            var p = pages.get(i);
            if (p.start != start) {
                var moved = new Page(p.section, start, p.diskStart, p.count, p.bounds, p.cells, p.shaped,
                        p.supported, p.linked, p.uniform);
                pages.set(i, moved);
                bySection.put(p.section, moved);
            }

            start += p.count;
        }
        cached.clear();
        recent = indexed = null;
        buffer = null;
    }

    public List<Page> pages() {
        return Collections.unmodifiableList(pages);
    }

    public Page page(long section) {
        return bySection.get(section);
    }

    List<Edit> linked() {
        return linked;
    }

    public Iterable<Edit> guards() {
        return () -> linked.stream().filter(Edit::guard).iterator();
    }

    public void addWrites(SectionCells writes) {
        Map<Long, BitSet> guarded = null;
        for (var edit : guards()) {
            if (guarded == null) {
                guarded = new HashMap<>();
            }
            var pos = edit.pos();
            guarded.computeIfAbsent(SectionPos.asLong(pos), key -> new BitSet(0))
                    .set(SectionPos.sectionRelativePos(pos));
        }

        for (var page : pages) {
            var guard = guarded == null ? null : guarded.get(page.section());
            if (guard == null) {
                writes.add(page.section(), page.cells());
            } else {
                var written = (BitSet) page.cells().clone();
                written.andNot(guard);
                if (!written.isEmpty()) {
                    writes.add(page.section(), written);
                }
            }
        }
    }

    Set<BlockPos> supports() {
        return supports;
    }

    boolean hasProjectedSupports() {
        return projectedSupports;
    }

    boolean shaped() {
        return shaped;
    }

    public BlockBox bounds() {
        return bounds;
    }

    public boolean onDisk() {
        return file != null;
    }

    @Override
    public int size() {
        return length;
    }

    private Page locate(int index) {
        if (recent != null && recent.start <= index && index < recent.start + recent.count) {
            return recent;
        }
        int lo = 0;
        int hi = pages.size();
        while (lo + 1 < hi) {
            int mid = (lo + hi) >>> 1;
            if (pages.get(mid).start <= index) {
                lo = mid;
            } else {
                hi = mid;
            }
        }

        return pages.get(lo);
    }

    private ByteBuffer read(Page page) {
        if (archived != null) {
            return archived.get(page).read();
        }
        if (recent == page) {
            return buffer;
        }

        var data = cached.get(page.start);
        if (data == null) {
            if (file == null) {
                throw new IllegalStateException("Design closed");
            }

            data = ByteBuffer.allocate(page.count * STRIDE);
            try {
                while (data.hasRemaining()) {
                    if (file.read(data, (long) page.diskStart * STRIDE + data.position()) < 0) {
                        throw new EOFException("Incomplete design page");
                    }
                }
            } catch (IOException error) {
                throw new UncheckedIOException("Cannot read pending design", error);
            }

            data.flip();
            if (cached.size() >= 8) {
                cached.remove(cached.firstEntry().getKey());
            }
            cached.put(page.start, data);
        }

        recent = page;
        buffer = data;
        return data;
    }

    @Override
    public Edit get(int index) {
        Objects.checkIndex(index, length);
        var page = locate(index);
        var data = read(page);
        int offset = (index - page.start) * STRIDE;
        var pos = SectionPos.of(page.section).relativeToBlockPos(data.getShort(offset));
        var material = palette.get(data.getInt(offset + 2));
        return new Edit(pos, new ObservedBlock(material.before, data.getLong(offset + 6)), material.after,
                material.support, material.pins);
    }

    public boolean containsCell(BlockPos pos) {
        var page = bySection.get(SectionPos.asLong(pos));
        return page != null && page.contains(pos);
    }

    public Edit find(BlockPos pos) {
        var page = bySection.get(SectionPos.asLong(pos));
        if (page == null || !page.contains(pos)) {
            return null;
        }

        var data = read(page);
        short key = SectionPos.sectionRelativePos(pos);
        if (indexed != page) {
            if (positions == null) {
                positions = new short[4096];
            }

            for (int i = 0; i < page.count; i++) {
                positions[data.getShort(i * STRIDE)] = (short) i;
            }
            indexed = page;
        }

        return get(page.start + positions[key]);
    }

    public static EditPages store(List<Edit> edits) {
        return store(edits, false);
    }

    static EditPages store(List<Edit> edits, boolean recordedOrder) {
        if (edits instanceof EditPages packed) {
            return packed.rewrite(UnaryOperator.identity(), p -> false);
        }
        try (var writer = new Writer(recordedOrder)) {
            writer.append(edits);
            return writer.finish();
        }
    }

    EditPages rewrite(UnaryOperator<Edit> map) {
        return rewrite(map, p -> true);
    }

    EditPages rewrite(UnaryOperator<Edit> map, Set<BlockPos> changed) {
        var touched = changed instanceof SectionCells cells ? cells : new SectionCells();
        if (touched != changed) {
            touched.addAll(changed);
        }

        return rewrite(map, touched::intersects);
    }

    EditPages detachLinked() {
        return rewrite(e -> BlockLinks.partner(e) == null ? e : null, Page::linked);
    }

    private EditPages rewrite(UnaryOperator<Edit> map, Predicate<Page> touched) {
        try (var writer = new Writer(this, touched.negate())) {
            for (var page : pages) {
                if (!touched.test(page) && writer.copy(page)) {
                    continue;
                }

                var part = new ArrayList<Edit>(page.count);
                for (int i = 0; i < page.count; i++) {
                    var value = map.apply(get(page.start + i));
                    if (value != null) {
                        part.add(value);
                    }
                }

                if (!part.isEmpty()) {
                    writer.page(page.section, part);
                }
            }
            return writer.finish();
        }
    }

    /** Rewrite connection changes one section at a time. Readers see each completed section immediately. */
    public final class Revision implements AutoCloseable {
        private Writer writer;
        private int nextPage;

        public Edit find(BlockPos pos) {
            if (writer != null && writer.result.bySection.containsKey(SectionPos.asLong(pos))) {
                return writer.find(pos);
            }
            return EditPages.this.find(pos);
        }

        public void apply(long section, Map<BlockPos, Edit> changes) {
            if (writer == null) {
                writer = new Writer(EditPages.this, page -> page.section != section);
            }
            var original = bySection.get(section);
            var edits = new ArrayList<Edit>();
            if (original != null) {
                for (int i = 0; i < original.count; i++) {
                    var edit = get(original.start + i);
                    edits.add(changes.getOrDefault(edit.pos(), edit));
                }
            }
            for (var entry : changes.entrySet()) {
                if (original == null || !original.contains(entry.getKey())) {
                    edits.add(entry.getValue());
                }
            }
            writer.page(section, edits);
        }

        public boolean copyNext() {
            if (writer == null || nextPage >= pages.size()) {
                return false;
            }

            var page = pages.get(nextPage++);
            if (!writer.result.bySection.containsKey(page.section) && !writer.copy(page)) {
                apply(page.section, Map.of());
            }
            return nextPage < pages.size();
        }

        public EditPages finish() {
            if (writer == null) {
                return EditPages.this;
            }
            if (nextPage != pages.size()) {
                throw new IllegalStateException("The connection pass has not finished");
            }
            return writer.finish();
        }

        @Override
        public void close() {
            if (writer != null) {
                writer.close();
            }
        }
    }

    // Small actions and dispatch tails cannot be regrouped by section without changing their order.
    static List<Edit> pack(List<Edit> source, HistoryStorage storage) {
        if (storage == null || source.isEmpty()) {
            return List.copyOf(source);
        }
        final int count = source.size();
        final int pageSize = 1024;
        final int stride = 20;
        var blocks = new ArrayList<HistoryStorage.Block>();
        var materials = new ArrayList<Material>();
        var indices = new HashMap<Material, Integer>();

        for (int start = 0; start < count; start += pageSize) {
            int end = Math.min(count, start + pageSize);
            var data = ByteBuffer.allocate((end - start) * stride);
            for (int i = start; i < end; i++) {
                var edit = source.get(i);
                int index = indices.computeIfAbsent(new Material(edit), key -> {
                    materials.add(key);
                    return materials.size() - 1;
                });

                data.putLong(edit.pos().asLong()).putInt(index).putLong(edit.before().revision());
            }
            blocks.add(storage.store(data.flip()));
        }
        return new AbstractList<>() {
            @Override
            public int size() {
                return count;
            }

            @Override
            public Edit get(int index) {
                Objects.checkIndex(index, count);
                var bytes = blocks.get(index / pageSize).read();
                int offset = index % pageSize * stride;
                var material = materials.get(bytes.getInt(offset + 8));
                return new Edit(BlockPos.of(bytes.getLong(offset)),
                        new ObservedBlock(material.before, bytes.getLong(offset + 12)), material.after,
                        material.support, material.pins);
            }
        };
    }

    // History and rollback points keep packed bytes independently of the lifetime of the proposal.
    EditPages snapshot(HistoryStorage storage) {
        if (file == null) {
            return this;
        }
        var copy = new EditPages(recordedOrder);
        copy.palette.addAll(palette);
        copy.bySection.putAll(bySection);
        copy.pages.addAll(pages);
        copy.bounds = bounds;
        copy.length = length;
        copy.shaped = shaped;
        copy.linked.addAll(linked);
        copy.supports.addAll(supports);
        copy.projectedSupports = projectedSupports;
        if (storage != null) {
            copy.archived = new IdentityHashMap<>();
        }

        for (var page : pages) {
            if (storage == null) {
                copy.cached.put(page.start, read(page));
            } else {
                copy.archived.put(page, storage.store(read(page)));
            }
        }

        return copy;
    }

    @Override
    public void close() {
        if (file == null) {
            return;
        }

        try {
            file.close();
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        } finally {
            file = null;
            recent = null;
            buffer = null;
            cached.clear();
        }
    }
}
