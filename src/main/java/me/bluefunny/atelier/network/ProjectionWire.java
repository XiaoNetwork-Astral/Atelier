package me.bluefunny.atelier.network;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Base64;

import net.minecraft.core.SectionPos;
import net.minecraft.world.level.block.Block;

import me.bluefunny.atelier.edit.EditPages;

/** A single section of display-only state IDs. No NBT, permissions or edit history on the wire. */
public final class ProjectionWire {
    private ProjectionWire() {
    }

    private static final int SIDE_CUBED = 4096;
    private static final int BYTES = 12;

    public static String encode(EditPages edits, EditPages.Page page) {
        long[] states = new long[SIDE_CUBED];
        for (int i = page.start(); i < page.start() + page.count(); i++) {
            var edit = edits.get(i);
            states[SectionPos.sectionRelativePos(edit.pos())] = ((long) Block.getId(edit.target().state()) << 32)
                    | Integer.toUnsignedLong(Block.getId(edit.before().image().state()));
        }

        var runs = ByteBuffer.allocate(page.count() * BYTES);
        for (int first = page.cells().nextSetBit(0); first >= 0;) {
            int end = first + 1;
            while (end < SIDE_CUBED && page.cells().get(end) && states[first] == states[end]) {
                end++;
            }

            runs.putShort((short) first).putShort((short) end).putLong(states[first]);
            first = page.cells().nextSetBit(end);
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
