package me.bluefunny.atelier.server;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import com.google.gson.JsonObject;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;

/** Older block entities read tags directly. Record typed reads on a detached default tag only. */
final class NbtFields extends CompoundTag {
    private final String prefix;
    private final Map<String, String> requested;

    NbtFields(CompoundTag input) {
        this(input, "", new LinkedHashMap<>());
    }

    private NbtFields(CompoundTag input, String prefix, Map<String, String> requested) {
        this.prefix = prefix;
        this.requested = requested;
        for (String key : input.getAllKeys()) {
            put(key, input.get(key));
        }
    }

    JsonObject fields() {
        var fields = new JsonObject();
        requested.forEach(fields::addProperty);
        return fields;
    }

    private void record(String key, String type) {
        if (requested.size() < 128 && key.length() + prefix.length() <= 256) {
            requested.putIfAbsent(prefix + key, type);
        }
    }

    @Override
    public CompoundTag getCompound(String key) {
        record(key, "compound");
        var value = super.getCompound(key);
        if (value instanceof NbtFields) {
            return value;
        }

        var child = new NbtFields(value, prefix + key + ".", requested);
        if (super.contains(key, Tag.TAG_COMPOUND)) {
            put(key, child);
        }
        return child;
    }

    @Override
    public ListTag getList(String key, int type) {
        record(key, "list");
        return super.getList(key, type);
    }

    @Override
    public String getString(String key) {
        record(key, "string");
        return super.getString(key);
    }

    @Override
    public byte getByte(String key) {
        record(key, "byte");
        return super.getByte(key);
    }

    @Override
    public short getShort(String key) {
        record(key, "short");
        return super.getShort(key);
    }

    @Override
    public int getInt(String key) {
        record(key, "int");
        return super.getInt(key);
    }

    @Override
    public long getLong(String key) {
        record(key, "long");
        return super.getLong(key);
    }

    @Override
    public float getFloat(String key) {
        record(key, "float");
        return super.getFloat(key);
    }

    @Override
    public double getDouble(String key) {
        record(key, "double");
        return super.getDouble(key);
    }

    @Override
    public boolean getBoolean(String key) {
        record(key, "boolean");
        return super.getBoolean(key);
    }

    @Override
    public byte[] getByteArray(String key) {
        record(key, "byte_array");
        return super.getByteArray(key);
    }

    @Override
    public int[] getIntArray(String key) {
        record(key, "int_array");
        return super.getIntArray(key);
    }

    @Override
    public long[] getLongArray(String key) {
        record(key, "long_array");
        return super.getLongArray(key);
    }

    @Override
    public UUID getUUID(String key) {
        record(key, "uuid");
        return super.getUUID(key);
    }

    @Override
    public Tag get(String key) {
        record(key, "tag");
        return super.get(key);
    }
}
