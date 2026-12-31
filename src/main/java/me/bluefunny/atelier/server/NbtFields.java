package me.bluefunny.atelier.server;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

import com.google.gson.JsonObject;
import com.mojang.serialization.Codec;
import com.mojang.serialization.MapCodec;

import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.ShortTag;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlastFurnaceBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.FurnaceBlockEntity;
import net.minecraft.world.level.block.entity.SmokerBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.storage.ValueInput;

import me.bluefunny.atelier.edit.BlockImage;

/** Record fields actually queried by the block's decoder, even when the default save omits them. */
final class NbtFields implements ValueInput {
    private static final String LIT_TIME = "lit_time_remaining";
    private static final int MAX_HINTS = 128;
    private static final int MAX_HINT_LENGTH = 256;

    private static final class Hints {
        final Map<String, String> fields = new LinkedHashMap<>();
        boolean omitted;
    }

    private final ValueInput delegate;
    private final String prefix;
    private final Hints hints;

    NbtFields(ValueInput input) {
        this(input, "", new Hints());
    }

    private NbtFields(ValueInput input, String prefix, Hints hints) {
        this.delegate = input;
        this.prefix = prefix;
        this.hints = hints;
    }

    JsonObject fields() {
        var fields = new JsonObject();
        hints.fields.forEach(fields::addProperty);
        return fields;
    }

    boolean omitted() {
        return hints.omitted;
    }

    static boolean burningFurnace(BlockImage image) {
        var state = image.state();
        return (state.is(Blocks.FURNACE) || state.is(Blocks.BLAST_FURNACE) || state.is(Blocks.SMOKER))
                && state.getValue(BlockStateProperties.LIT) && image.data() != null
                && image.data().get(LIT_TIME) instanceof ShortTag remaining && remaining.value() > 0;
    }

    static boolean vanillaFurnaceEntity(BlockState state, BlockEntity entity) {
        if (entity == null || entity.isRemoved()) {
            return false;
        }

        return state.is(Blocks.FURNACE) && entity.getClass() == FurnaceBlockEntity.class
                || state.is(Blocks.BLAST_FURNACE) && entity.getClass() == BlastFurnaceBlockEntity.class
                || state.is(Blocks.SMOKER) && entity.getClass() == SmokerBlockEntity.class;
    }

    // A still-lit furnace can spend already-consumed fuel without changing its contents.
    // Keep inventory, recipe progress, fuel duration and every other field exact.
    static int furnaceCountdown(BlockImage previous, BlockImage current) {
        var before = previous.data();
        var after = current.data();
        if (previous.state() != current.state() || before == null || after == null || before.size() != after.size()
                || !(before.get(LIT_TIME) instanceof ShortTag start) || !(after.get(LIT_TIME) instanceof ShortTag end)
                || end.value() <= 0 || end.value() > start.value()) {
            return -1;
        }

        for (var field : before.entrySet()) {
            if (!field.getKey().equals(LIT_TIME) && !field.getValue().equals(after.get(field.getKey()))) {
                return -1;
            }
        }

        return start.value() - end.value();
    }

    private void record(String key, String type) {
        if (prefix == null || key.length() > MAX_HINT_LENGTH - prefix.length()) {
            hints.omitted = true;
            return;
        }

        var name = prefix + key;
        if (hints.fields.size() < MAX_HINTS) {
            hints.fields.putIfAbsent(name, type);
        } else if (!hints.fields.containsKey(name)) {
            hints.omitted = true;
        }
    }

    private NbtFields nested(String key, ValueInput input) {
        String name = prefix != null && key.length() < MAX_HINT_LENGTH - prefix.length()
                ? prefix + key + "."
                : null;
        return new NbtFields(input, name, hints);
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
        try (var keys = codec.keys(NbtOps.INSTANCE)) {
            var entries = keys.iterator();
            for (int i = 0; i < MAX_HINTS && entries.hasNext(); i++) {
                entries.next().asString().ifPresentOrElse(name -> record(name, "codec"),
                        () -> hints.omitted = true);
            }
            hints.omitted |= entries.hasNext();
        }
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
