package me.bluefunny.atelier.client.axiom;

import java.util.function.Function;
import java.util.function.Supplier;

import com.moulberry.axiom.mask.MaskElement;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;

/** Only synchronous kernels may run here. No change to the player's editor, buffers or global masks. */
public record EditorInput(Function<BlockPos, BlockState> source, BlockState active, MaskElement mask) {

    private static final ThreadLocal<EditorInput> CURRENT = new ThreadLocal<>();

    public static EditorInput current() {
        return CURRENT.get();
    }

    static <T> T run(Canvas canvas, BlockState active, MaskElement mask, Supplier<T> call) {
        if (current() != null) {
            throw new IllegalStateException("Nested Axiom drawing");
        }
        CURRENT.set(new EditorInput(canvas::at, active, mask));
        try {
            return call.get();
        } finally {
            CURRENT.remove();
        }
    }
}
