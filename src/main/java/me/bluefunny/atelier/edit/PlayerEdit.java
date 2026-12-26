package me.bluefunny.atelier.edit;

import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

import org.jetbrains.annotations.Nullable;

import net.minecraft.core.BlockPos;

/** Attribution is scoped to the actual server mutation. Later world ticks do not inherit it. */
public final class PlayerEdit {
    private record Scope(UUID author, @Nullable Set<BlockPos> positions) {
    }

    private static final ThreadLocal<Scope> AUTHOR = new ThreadLocal<>();

    private PlayerEdit() {
    }

    public static @Nullable UUID author() {
        Scope scope = AUTHOR.get();
        return scope == null ? null : scope.author();
    }

    public static @Nullable UUID author(BlockPos pos) {
        Scope scope = AUTHOR.get();
        return scope != null && (scope.positions() == null || scope.positions().contains(pos)) ? scope.author() : null;
    }

    public static <T> T by(UUID author, Supplier<T> edit) {
        return scoped(new Scope(author, null), edit);
    }

    public static <T> T by(UUID author, Set<BlockPos> positions, Supplier<T> edit) {
        return scoped(new Scope(author, new HashSet<>(positions)), edit);
    }

    public static void allow(BlockPos pos) {
        Scope scope = AUTHOR.get();
        if (scope != null && scope.positions() != null) {
            scope.positions().add(pos.immutable());
        }
    }

    public static void retarget(Set<BlockPos> positions) {
        Scope scope = AUTHOR.get();
        if (scope != null && scope.positions() != null) {
            scope.positions().clear();
            scope.positions().addAll(positions);
        }
    }

    private static <T> T scoped(Scope scope, Supplier<T> edit) {
        Scope previous = AUTHOR.get();
        AUTHOR.set(scope);
        try {
            return edit.get();
        } finally {
            if (previous == null) {
                AUTHOR.remove();
            } else {
                AUTHOR.set(previous);
            }
        }
    }
}
