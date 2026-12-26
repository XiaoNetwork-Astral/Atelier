package me.bluefunny.atelier.server;

import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.saveddata.SavedDataType;
import net.minecraft.world.level.storage.DimensionDataStorage;

/** Keep writing to the loaded file so upgrades never fork a project's history. */
record WorldData<T extends SavedData>(SavedDataType<T> current, SavedDataType<T> legacy) {
    WorldData(SavedDataType<T> current) {
        this(current, new SavedDataType<>("axiom_" + current.id(), current.constructor(), current.codec(),
                current.dataFixType()));
    }

    T get(DimensionDataStorage storage) {
        T data = storage.get(current);
        if (data != null) {
            return data;
        }

        T previous = storage.get(legacy);
        return previous != null ? previous : storage.computeIfAbsent(current);
    }
}
