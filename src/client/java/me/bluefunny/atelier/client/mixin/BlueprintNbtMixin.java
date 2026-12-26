package me.bluefunny.atelier.client.mixin;

import com.moulberry.axiom.VersionUtilsNbt;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Desc;
import org.spongepowered.asm.mixin.injection.Redirect;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;

/**
 * Axiom 6.2.0 for 1.21.8 accidentally calls legacyRemove inside itself. Match only the recursive invocation. 6.2.1
 * calls CompoundTag.remove directly.
 */
@Mixin(value = VersionUtilsNbt.class, remap = false)
abstract class BlueprintNbtMixin {
    @Redirect(method = "legacyRemove", at = @At(value = "INVOKE", desc = @Desc(value = "legacyRemove", owner = VersionUtilsNbt.class, args = {
            CompoundTag.class, String.class}, ret = Tag.class)), require = 0, expect = 0)
    private static Tag atelier$removeOnce(CompoundTag data, String name) {
        var value = data.get(name);
        data.remove(name);
        return value;
    }
}
