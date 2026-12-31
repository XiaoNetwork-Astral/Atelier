package me.bluefunny.atelier.edit;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.ArrayList;
import java.util.Base64;
import java.util.BitSet;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;

import me.bluefunny.atelier.protocol.Values;

/** Lookup by reason stays in section bitmaps. The exact report order shares the level history budget. */
public final class HistoryExceptions extends AbstractMap<BlockPos, String> {
    public static final int PAGE = 1024;
    private static final int STRIDE = Long.BYTES + 1;
    private final Map<String, SectionCells> groups = new LinkedHashMap<>();
    private final List<HistoryStorage.Block> order = new ArrayList<>();
    private final List<String> encoded = new ArrayList<>();
    private final List<BlockPos> retained = new ArrayList<>();
    private BitSet hiddenOrder;
    private int[] visibleThroughPage;
    private int size;

    private HistoryExceptions() {
    }

    static String reasons(Map<BlockPos, String> excluded) {
        return String.join("、", excluded instanceof HistoryExceptions packed
                ? packed.groups.keySet()
                : new LinkedHashSet<>(excluded.values()));
    }

    static List<BlockPos> retained(Map<BlockPos, String> excluded) {
        if (excluded instanceof HistoryExceptions packed) {
            return List.copyOf(packed.retained);
        }

        return excluded.entrySet().stream().filter(entry -> !entry.getValue().equals("filtered by only"))
                .limit(128).map(Entry::getKey).toList();
    }

    // A small visible action can have millions of filtered candidates. Avoid decompressing
    // every page on the server thread just to produce its preview outline.
    private void sample(BlockPos pos, String reason) {
        if (retained.size() < 128 && !reason.equals("filtered by only")) {
            retained.add(pos.immutable());
        }
    }

    /** Pack disjoint proposal pages immediately. Never retain a map entry per excluded world cell. */
    public static final class Builder {
        private final HistoryExceptions result = new HistoryExceptions();
        private final Map<String, Integer> reasons = new LinkedHashMap<>();
        private final long[] positions = new long[PAGE];
        private final byte[] codes = new byte[PAGE];
        private int count;

        public void append(Map<BlockPos, String> input) {
            for (var entry : input.entrySet()) {
                var reason = entry.getValue();
                var at = entry.getKey();
                if (!result.groups.computeIfAbsent(reason, key -> new SectionCells()).add(at)) {
                    throw new IllegalStateException("Repeated exclusion at " + at.toShortString());
                }
                result.sample(at, reason);
                int code = reasons.computeIfAbsent(reason, key -> reasons.size());
                if (code > 255) {
                    throw new IllegalStateException("Too many distinct exclusion reasons in one page");
                }
                positions[count] = at.asLong();
                codes[count] = (byte) code;
                result.size++;
                if (++count == PAGE) {
                    flush();
                }
            }
        }

        public boolean isEmpty() {
            return result.size == 0;
        }

        private void flush() {
            if (count == 0) {
                return;
            }

            var data = ByteBuffer.allocate(count * STRIDE);
            for (int i = 0; i < count; i++) {
                data.putLong(positions[i]);
            }
            data.put(codes, 0, count);
            var bytes = new ByteArrayOutputStream();
            try (var zip = new GZIPOutputStream(bytes)) {
                zip.write(data.array());
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }

            var page = new JsonObject();
            var names = new JsonArray();
            reasons.keySet().forEach(names::add);
            page.add("reasons", names);
            page.addProperty("cells", Base64.getEncoder().encodeToString(bytes.toByteArray()));
            result.encoded.add(page.toString());
            reasons.clear();
            count = 0;
        }

        public Map<BlockPos, String> finish() {
            flush();
            return isEmpty() ? Map.of() : result;
        }
    }

    public List<String> encodedPages() {
        return List.copyOf(encoded);
    }

    void includeIn(SectionCells cells) {
        groups.values().forEach(group -> group.sections(cells::add));
    }

    private static ByteBuffer data(JsonObject page) {
        var raw = Base64.getDecoder().decode(Values.required(page, "cells"));
        try (var stream = new GZIPInputStream(new ByteArrayInputStream(raw))) {
            byte[] bytes = stream.readNBytes(PAGE * STRIDE + 1);
            if (bytes.length == 0 || bytes.length > PAGE * STRIDE || bytes.length % STRIDE != 0) {
                throw new IllegalArgumentException("Malformed exclusion page");
            }
            return ByteBuffer.wrap(bytes);
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    public static void appendDetails(JsonArray output, String record, int start, int limit) {
        var page = JsonParser.parseString(record).getAsJsonObject();
        var names = page.getAsJsonArray("reasons");
        var data = data(page);
        int size = data.limit() / STRIDE;
        for (int i = start; i < size && output.size() < limit; i++) {
            var entry = new JsonObject();
            entry.add("at", Values.point(BlockPos.of(data.getLong(i * Long.BYTES))));
            entry.add("reason", names.get(Byte.toUnsignedInt(data.get(size * Long.BYTES + i))));
            output.add(entry);
        }
    }

    static Map<BlockPos, String> pack(Map<BlockPos, String> source, HistoryStorage storage) {
        return pack(source, storage, null);
    }

    static Map<BlockPos, String> pack(Map<BlockPos, String> source, HistoryStorage storage, SectionCells hidden) {
        if (source.isEmpty()) {
            return Map.of();
        }
        if (source instanceof HistoryExceptions || storage == null || source.size() < PAGE) {
            return source;
        }

        return new HistoryExceptions(source, storage, hidden);
    }

    private HistoryExceptions(Map<BlockPos, String> source, HistoryStorage storage, SectionCells hidden) {
        size = source.size();
        if (hidden != null && !hidden.isEmpty()) {
            hiddenOrder = new BitSet();
            visibleThroughPage = new int[(size - 1) / PAGE + 1];
        }
        var entries = source.entrySet().iterator();
        int visible = 0;
        for (int start = 0; start < size; start += PAGE) {
            int count = Math.min(PAGE, size - start);
            var data = ByteBuffer.allocate(count * Long.BYTES);
            for (int i = 0; i < count; i++) {
                var entry = entries.next();
                var pos = entry.getKey();
                groups.computeIfAbsent(entry.getValue(), ignored -> new SectionCells()).add(pos);
                sample(pos, entry.getValue());
                data.putLong(pos.asLong());
                if (hiddenOrder != null && hidden.contains(pos)) {
                    hiddenOrder.set(start + i);
                } else {
                    visible++;
                }
            }
            if (visibleThroughPage != null) {
                visibleThroughPage[start / PAGE] = visible;
            }

            order.add(storage.store(data.flip()));
        }
    }

    static Map<BlockPos, String> writeConflicts(Map<BlockPos, String> source, SectionCells guards) {
        if (source instanceof HistoryExceptions) {
            return guards.isEmpty() ? source : new WriteConflicts(source, guards);
        }
        return new WriteConflicts(Collections.unmodifiableMap(source), guards);
    }

    static Iterator<Entry<BlockPos, String>> from(Map<BlockPos, String> source, int offset) {
        if (source instanceof HistoryExceptions packed) {
            return packed.from(offset);
        }
        if (source instanceof WriteConflicts writes) {
            return writes.from(offset);
        }
        return source.entrySet().stream().skip(Math.max(0, offset)).iterator();
    }

    private static final class WriteConflicts extends AbstractMap<BlockPos, String> {
        private final Map<BlockPos, String> source;
        private final SectionCells guards;

        WriteConflicts(Map<BlockPos, String> source, SectionCells guards) {
            this.source = source;
            this.guards = guards;
        }

        @Override
        public int size() {
            return source.size() - guards.size();
        }

        @Override
        public boolean containsKey(Object key) {
            return source.containsKey(key) && !guards.contains(key);
        }

        @Override
        public String get(Object key) {
            var reason = source.get(key);
            return reason == null || guards.contains(key) ? null : reason;
        }

        Iterator<Entry<BlockPos, String>> from(int offset) {
            int start = Math.max(0, offset);
            if (guards.isEmpty()) {
                return HistoryExceptions.from(source, start);
            }
            if (source instanceof HistoryExceptions packed && packed.hiddenOrder != null) {
                return packed.orderedFrom(packed.visibleOffset(start), packed.hiddenOrder);
            }
            return source.entrySet().stream().filter(entry -> !guards.contains(entry.getKey())).skip(start).iterator();
        }

        @Override
        public Set<Entry<BlockPos, String>> entrySet() {
            return new AbstractSet<>() {
                @Override
                public int size() {
                    return WriteConflicts.this.size();
                }

                @Override
                public Iterator<Entry<BlockPos, String>> iterator() {
                    return from(0);
                }
            };
        }
    }

    @Override
    public int size() {
        return size;
    }

    @Override
    public boolean containsValue(Object reason) {
        return groups.containsKey(reason);
    }

    @Override
    public boolean containsKey(Object pos) {
        return get(pos) != null;
    }

    @Override
    public String get(Object pos) {
        for (var group : groups.entrySet()) {
            if (group.getValue().contains(pos)) {
                return group.getKey();
            }
        }

        return null;
    }

    boolean overlaps(List<BlockBox> areas) {
        for (var cells : groups.values()) {
            if (areas.stream().anyMatch(cells::overlaps)) {
                return true;
            }
        }

        return false;
    }

    Iterator<Entry<BlockPos, String>> from(int offset) {
        return orderedFrom(Math.max(0, offset), null);
    }

    private int visibleOffset(int offset) {
        // Find the first page with more visible positions than the requested offset.
        int lo = 0;
        int hi = visibleThroughPage.length;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (visibleThroughPage[mid] <= offset) {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        if (lo == visibleThroughPage.length) {
            return size;
        }
        int index = hiddenOrder.nextClearBit(lo * PAGE);
        int remaining = offset - (lo == 0 ? 0 : visibleThroughPage[lo - 1]);
        while (remaining-- > 0) {
            index = hiddenOrder.nextClearBit(index + 1);
        }
        return index;
    }

    private Iterator<Entry<BlockPos, String>> orderedFrom(int start, BitSet hidden) {
        return new Iterator<>() {
            int index = start;
            int loadedPage = -1;
            ByteBuffer data;

            @Override
            public boolean hasNext() {
                return index < size;
            }

            @Override
            public Entry<BlockPos, String> next() {
                if (!hasNext()) {
                    throw new NoSuchElementException();
                }
                int page = index / PAGE;
                if (loadedPage != page) {
                    data = encoded.isEmpty()
                            ? order.get(page).read()
                            : data(JsonParser.parseString(encoded.get(page)).getAsJsonObject());
                    loadedPage = page;
                }

                var pos = BlockPos.of(data.getLong(index % PAGE * Long.BYTES));
                index = hidden == null ? index + 1 : hidden.nextClearBit(index + 1);
                return Map.entry(pos, get(pos));
            }
        };
    }

    @Override
    public Set<Entry<BlockPos, String>> entrySet() {
        return new AbstractSet<>() {
            @Override
            public int size() {
                return size;
            }

            @Override
            public Iterator<Entry<BlockPos, String>> iterator() {
                return from(0);
            }
        };
    }
}
