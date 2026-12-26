package me.bluefunny.atelier.mixin;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.phys.AABB;

import me.bluefunny.atelier.server.ScratchSpace;

/** The active lease sees its own entities and probes, never real spectators or other leases. */
@Mixin(Level.class)
abstract class ScratchEntitiesMixin {
    @Inject(method = "getEntities(Lnet/minecraft/world/entity/Entity;Lnet/minecraft/world/phys/AABB;Ljava/util/function/Predicate;)Ljava/util/List;", at = @At("HEAD"), cancellable = true)
    private void atelier$probes(Entity except, AABB area, Predicate<? super Entity> filter,
            CallbackInfoReturnable<List<Entity>> result) {
        var actors = ScratchSpace.probes((Level) (Object) this, area);
        if (actors != null) {
            actors.removeIf(e -> e == except || !filter.test(e));
            result.setReturnValue(actors);
        }
    }

    @Inject(method = "getEntities(Lnet/minecraft/world/level/entity/EntityTypeTest;Lnet/minecraft/world/phys/AABB;Ljava/util/function/Predicate;)Ljava/util/List;", at = @At("HEAD"), cancellable = true)
    private <T extends Entity> void atelier$typedProbes(EntityTypeTest<Entity, T> type, AABB area,
            Predicate<? super T> filter, CallbackInfoReturnable<List<T>> result) {
        var actors = ScratchSpace.probes((Level) (Object) this, area);
        if (actors == null) {
            return;
        }

        var matches = new ArrayList<T>();
        for (var actor : actors) {
            T value = type.tryCast(actor);
            if (value != null && filter.test(value)) {
                matches.add(value);
            }
        }

        result.setReturnValue(matches);
    }
}
