package me.bluefunny.atelier.server;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

import com.google.gson.JsonObject;
import com.mojang.serialization.Codec;
import com.mojang.serialization.MapCodec;

import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.NbtOps;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.ValueInput;

/** Record fields actually queried by the block's decoder, even when the default save omits them. */
final class NbtFields implements ValueInput {
    private final ValueInput delegate;
    private final String prefix;
    private final Map<String, String> requested;

    NbtFields(ValueInput input) {
        this(input, "", new LinkedHashMap<>());
    }

    private NbtFields(ValueInput input, String prefix, Map<String, String> requested) {
        this.delegate = input;
        this.prefix = prefix;
        this.requested = requested;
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

    private NbtFields nested(String key, ValueInput input) {
        return new NbtFields(input, prefix + key + ".", requested);
    }

    private static String type(Codec<?> codec) {
        if (codec == ItemStack.CODEC || codec == ItemStack.OPTIONAL_CODEC) {
            return "item_stack";
        }
        if (codec == BlockState.CODEC) {
            return "block_state";
        }

        if (codec == Codec.STRING) {
            return "string";
        }
        if (codec == Codec.BOOL) {
            return "boolean";
        }

        if (codec == Codec.INT) {
            return "int";
        }
        if (codec == Codec.LONG) {
            return "long";
        }

        if (codec == Codec.FLOAT) {
            return "float";
        }
        if (codec == Codec.DOUBLE) {
            return "double";
        }

        if (codec == Codec.BYTE) {
            return "byte";
        }
        if (codec == Codec.SHORT) {
            return "short";
        }

        return "codec";
    }

    @Override
    public <T> Optional<T> read(String key, Codec<T> codec) {
        record(key, type(codec));
        return delegate.read(key, codec);
    }

    @Override
    public <T> Optional<T> read(MapCodec<T> codec) {
        codec.keys(NbtOps.INSTANCE).limit(128).forEach(k -> k.asString().ifPresent(name -> record(name, "codec")));
        return delegate.read(codec);
    }

    @Override
    public Optional<ValueInput> child(String key) {
        record(key, "compound");
        return delegate.child(key).map(input -> nested(key, input));
    }

    @Override
    public ValueInput childOrEmpty(String key) {
        record(key, "compound");
        return nested(key, delegate.childOrEmpty(key));
    }

    @Override
    public Optional<ValueInputList> childrenList(String key) {
        record(key, "list<compound>");
        return delegate.childrenList(key);
    }

    @Override
    public ValueInputList childrenListOrEmpty(String key) {
        record(key, "list<compound>");
        return delegate.childrenListOrEmpty(key);
    }

    @Override
    public <T> Optional<TypedInputList<T>> list(String key, Codec<T> codec) {
        record(key, "list<" + type(codec) + ">");
        return delegate.list(key, codec);
    }

    @Override
    public <T> TypedInputList<T> listOrEmpty(String key, Codec<T> codec) {
        record(key, "list<" + type(codec) + ">");
        return delegate.listOrEmpty(key, codec);
    }

    @Override
    public boolean getBooleanOr(String key, boolean fallback) {
        record(key, "boolean");
        return delegate.getBooleanOr(key, fallback);
    }

    @Override
    public byte getByteOr(String key, byte fallback) {
        record(key, "byte");
        return delegate.getByteOr(key, fallback);
    }

    @Override
    public int getShortOr(String key, short fallback) {
        record(key, "short");
        return delegate.getShortOr(key, fallback);
    }

    @Override
    public Optional<Integer> getInt(String key) {
        record(key, "int");
        return delegate.getInt(key);
    }

    @Override
    public int getIntOr(String key, int fallback) {
        record(key, "int");
        return delegate.getIntOr(key, fallback);
    }

    @Override
    public long getLongOr(String key, long fallback) {
        record(key, "long");
        return delegate.getLongOr(key, fallback);
    }

    @Override
    public Optional<Long> getLong(String key) {
        record(key, "long");
        return delegate.getLong(key);
    }

    @Override
    public float getFloatOr(String key, float fallback) {
        record(key, "float");
        return delegate.getFloatOr(key, fallback);
    }

    @Override
    public double getDoubleOr(String key, double fallback) {
        record(key, "double");
        return delegate.getDoubleOr(key, fallback);
    }

    @Override
    public Optional<String> getString(String key) {
        record(key, "string");
        return delegate.getString(key);
    }

    @Override
    public String getStringOr(String key, String fallback) {
        record(key, "string");
        return delegate.getStringOr(key, fallback);
    }

    @Override
    public Optional<int[]> getIntArray(String key) {
        record(key, "int_array");
        return delegate.getIntArray(key);
    }

    @Override
    public HolderLookup.Provider lookup() {
        return delegate.lookup();
    }
}
