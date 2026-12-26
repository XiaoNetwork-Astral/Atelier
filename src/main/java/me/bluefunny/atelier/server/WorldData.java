package me.bluefunny.atelier.server;

import java.util.function.Supplier;

import com.mojang.serialization.Codec;

import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.util.datafix.DataFixTypes;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.storage.DimensionDataStorage;

/** 1.21.1 stores the data file name separately from the factory. Keep a legacy file in place. */
record WorldData<T extends SavedData>(Type<T> current) {
    record Type<T extends SavedData>(String id, Supplier<T> constructor, Codec<T> codec, DataFixTypes fix) {
        SavedData.Factory<T> factory() {
            return new SavedData.Factory<>(constructor, (tag, registries) -> codec
                    .parse(registries.createSerializationContext(NbtOps.INSTANCE), tag).getOrThrow(), fix);
        }
    }

    static <T> CompoundTag save(Codec<T> codec, T data, CompoundTag tag, HolderLookup.Provider registries) {
        var ops = registries.createSerializationContext(NbtOps.INSTANCE);
        return tag.merge((CompoundTag) codec.encodeStart(ops, data).getOrThrow());
    }

    T get(DimensionDataStorage storage) {
        var factory = current.factory();
        T data = storage.get(factory, current.id());
        if (data != null) {
            return data;
        }

        T previous = storage.get(factory, "axiom_" + current.id());
        return previous != null ? previous : storage.computeIfAbsent(factory, current.id());
    }
}
