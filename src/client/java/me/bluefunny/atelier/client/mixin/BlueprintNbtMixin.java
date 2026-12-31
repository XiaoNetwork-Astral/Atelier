package me.bluefunny.atelier.client.mixin;

import com.moulberry.axiom.VersionUtilsNbt;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Desc;
import org.spongepowered.asm.mixin.injection.Redirect;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;

/** Redirect only the self-call to {@code legacyRemove}; no match is required when that call is absent. */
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
