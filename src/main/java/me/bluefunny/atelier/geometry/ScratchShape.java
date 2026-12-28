package me.bluefunny.atelier.geometry;

import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import com.google.gson.JsonObject;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;

/** Advance one candidate at a time. Even empty portions of a long path count toward a server slice. */
public final class ScratchShape {
    private ScratchShape() {
    }

    public static BooleanSupplier write(JsonObject part, BlockBox bounds, Consumer<BlockPos> sink) {
        Consumer<BlockPos> checked = pos -> {
            if (!bounds.contains(pos)) {
                throw new IllegalArgumentException("Shape crosses scratch boundary");
            }

            sink.accept(pos);
        };
        var step = ShapeSteps.prepare(part, bounds, checked, null);
        return () -> {
            long deadline = System.nanoTime() + 1_000_000;
            for (int i = 0; i < 4096; i++) {
                if (!step.getAsBoolean()) {
                    return false;
                }
                if (System.nanoTime() >= deadline) {
                    break;
                }
            }

            return true;
        };
    }
}
