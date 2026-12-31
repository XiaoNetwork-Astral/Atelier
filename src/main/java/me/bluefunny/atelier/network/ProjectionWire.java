package me.bluefunny.atelier.network;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Base64;
import java.util.BitSet;

import com.google.gson.JsonObject;

import net.minecraft.core.SectionPos;
import net.minecraft.world.level.block.Block;

import me.bluefunny.atelier.edit.EditPages;

/** A single section of display-only state IDs. No NBT, permissions or edit history on the wire. */
public final class ProjectionWire {
    private ProjectionWire() {
    }

    private static final int SIDE_CUBED = 4096;
    private static final int BYTES = 12;

    public static BitSet coverage(EditPages edits, EditPages.Page page) {
        var cells = page.cells();
        if (page.linked()) {
            for (int i = page.start(); i < page.start() + page.count(); i++) {
                var edit = edits.get(i);
                if (edit.guard()) {
                    cells = withoutCell(cells, page, SectionPos.sectionRelativePos(edit.pos()));
                }
            }
        }
        return cells;
    }

    public static void overview(JsonObject event, EditPages edits, EditPages.Page page) {
        var cells = page.cells();
        BitSet removed = null;
        BitSet biomeOnly = null;
        int uniform = page.uniform();
        boolean linked = page.linked();
        // Biome changes and structural guards both mark their page as linked.
        if (linked || uniform < 0) {
            for (int i = page.start(), end = i + page.count(); i < end; i++) {
                var edit = edits.get(i);
                if (linked && edit.guard()) {
                    cells = withoutCell(cells, page, SectionPos.sectionRelativePos(edit.pos()));
                } else if (linked && edit.onlyBiome()) {
                    if (biomeOnly == null) {
                        biomeOnly = new BitSet();
                    }
                    biomeOnly.set(SectionPos.sectionRelativePos(edit.pos()));
                } else if (uniform < 0 && edit.target().state().isAir()) {
                    if (removed == null) {
                        removed = new BitSet();
                    }
                    removed.set(SectionPos.sectionRelativePos(edit.pos()));
                }
            }
        }
        if (uniform == 1) {
            removed = cells;
            if (biomeOnly != null) {
                removed = (BitSet) cells.clone();
                removed.andNot(biomeOnly);
            }
        }

        String covered = encodeMask(cells);
        event.addProperty("coverage", covered);
        event.addProperty("removed", removed == cells ? covered : removed == null ? "" : encodeMask(removed));
        if (biomeOnly != null) {
            event.addProperty("biomeOnly", encodeMask(biomeOnly));
        }
    }

    private static BitSet withoutCell(BitSet cells, EditPages.Page page, int local) {
        if (cells == page.cells()) {
            cells = (BitSet) cells.clone();
        }
        cells.clear(local);
        return cells;
    }

    private static String encodeMask(BitSet mask) {
        return Base64.getEncoder().encodeToString(mask.toByteArray());
    }

    public static String encode(EditPages edits, EditPages.Page page) {
        long[] states = new long[SIDE_CUBED];
        for (int i = page.start(); i < page.start() + page.count(); i++) {
            var edit = edits.get(i);
            states[SectionPos.sectionRelativePos(edit.pos())] = ((long) Block.getId(edit.target().state()) << 32)
                    | Integer.toUnsignedLong(Block.getId(edit.before().image().state()));
        }

        var runs = ByteBuffer.allocate(page.count() * BYTES);
        var cells = coverage(edits, page);
        for (int first = cells.nextSetBit(0); first >= 0;) {
            int end = first + 1;
            while (end < SIDE_CUBED && cells.get(end) && states[first] == states[end]) {
                end++;
            }

            runs.putShort((short) first).putShort((short) end).putLong(states[first]);
            first = cells.nextSetBit(end);
        }
        return Base64.getEncoder().encodeToString(Arrays.copyOf(runs.array(), runs.position()));
    }

    @FunctionalInterface
    public interface Cell {
        void accept(short local, int target, int before);
    }

    public static void decode(String value, Cell sink) {
        if (value.length() > SIDE_CUBED * BYTES * 4 / 3) {
            throw new IllegalArgumentException("Oversized projection section");
        }
        var data = ByteBuffer.wrap(Base64.getDecoder().decode(value));
        if (data.remaining() % BYTES != 0) {
            throw new IllegalArgumentException("Partial projection run");
        }

        int previous = 0;
        while (data.hasRemaining()) {
            int start = data.getShort();
            int end = data.getShort();
            int target = data.getInt();
            int before = data.getInt();
            if (start < previous || start >= end || end > SIDE_CUBED || target < 0 || before < 0) {
                throw new IllegalArgumentException("Invalid projection run");
            }

            previous = end;
            for (int index = start; index < end; index++) {
                sink.accept((short) index, target, before);
            }
        }
    }
}
