package me.bluefunny.atelier.server;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import com.google.gson.JsonObject;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.ShortTag;
import net.minecraft.nbt.Tag;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlastFurnaceBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.FurnaceBlockEntity;
import net.minecraft.world.level.block.entity.SmokerBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;

import me.bluefunny.atelier.edit.BlockImage;

/** Older block entities read tags directly. Validate typed reads and observe bounded field hints on detached input. */
final class NbtFields extends CompoundTag {
    private static final String LIT_TIME = "BurnTime";
    private static final int MAX_HINTS = 128;
    private static final int MAX_HINT_LENGTH = 256;

    private static final class Observation {
        final Map<String, String> fields;
        boolean decoded = true;
        boolean omitted;

        Observation(boolean describe) {
            fields = describe ? new LinkedHashMap<>() : null;
        }
    }

    private final String prefix;
    private final Observation observation;

    NbtFields(CompoundTag input) {
        this(input, "", new Observation(true));
    }

    static NbtFields validating(CompoundTag input) {
        return new NbtFields(input, null, new Observation(false));
    }

    private NbtFields(CompoundTag input, String prefix, Observation observation) {
        this.prefix = prefix;
        this.observation = observation;
        for (String key : input.getAllKeys()) {
            put(key, input.get(key));
        }
    }

    JsonObject fields() {
        var fields = new JsonObject();
        observation.fields.forEach(fields::addProperty);
        return fields;
    }

    boolean decoded() {
        return observation.decoded;
    }

    boolean omitted() {
        return observation.omitted;
    }

    static boolean burningFurnace(BlockImage image) {
        var state = image.state();
        return (state.is(Blocks.FURNACE) || state.is(Blocks.BLAST_FURNACE) || state.is(Blocks.SMOKER))
                && state.getValue(BlockStateProperties.LIT) && image.data() != null
                && image.data().get(LIT_TIME) instanceof ShortTag remaining && remaining.getAsShort() > 0;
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
                || end.getAsShort() <= 0 || end.getAsShort() > start.getAsShort()) {
            return -1;
        }

        for (var key : before.getAllKeys()) {
            if (!key.equals(LIT_TIME) && !before.get(key).equals(after.get(key))) {
                return -1;
            }
        }

        return start.getAsShort() - end.getAsShort();
    }

    private void record(String key, String type) {
        var fields = observation.fields;
        if (fields == null) {
            return;
        }
        if (prefix == null || key.length() > MAX_HINT_LENGTH - prefix.length()) {
            observation.omitted = true;
            return;
        }
        var path = prefix + key;
        var previous = fields.get(path);
        if (previous == null) {
            if (fields.size() < MAX_HINTS) {
                fields.put(path, type);
            } else {
                observation.omitted = true;
            }
        } else if (("tag".equals(previous) || "list".equals(previous)) && !previous.equals(type)) {
            fields.put(path, type);
        }
    }

    private static String typeName(int type) {
        return switch (type) {
            case Tag.TAG_BYTE -> "byte";
            case Tag.TAG_SHORT -> "short";
            case Tag.TAG_INT -> "int";
            case Tag.TAG_LONG -> "long";
            case Tag.TAG_FLOAT -> "float";
            case Tag.TAG_DOUBLE -> "double";
            case Tag.TAG_BYTE_ARRAY -> "byte_array";
            case Tag.TAG_STRING -> "string";
            case Tag.TAG_LIST -> "list";
            case Tag.TAG_COMPOUND -> "compound";
            case Tag.TAG_INT_ARRAY -> "int_array";
            case Tag.TAG_LONG_ARRAY -> "long_array";
            default -> "tag";
        };
    }

    // A missing optional field is normal. A typed getter silently replaces a present, incompatible value.
    private void readField(String key, int type) {
        record(key, typeName(type));
        int accepted = type >= Tag.TAG_BYTE && type <= Tag.TAG_DOUBLE ? Tag.TAG_ANY_NUMERIC : type;
        if (super.contains(key) && !super.contains(key, accepted)) {
            observation.decoded = false;
        }
    }

    @Override
    public boolean contains(String key, int type) {
        // A conditional probe is not itself a failed decode.
        record(key, typeName(type));
        return super.contains(key, type);
    }

    @Override
    public CompoundTag getCompound(String key) {
        readField(key, Tag.TAG_COMPOUND);
        var value = super.getCompound(key);
        if (value instanceof NbtFields) {
            return value;
        }

        String path = prefix != null && key.length() < MAX_HINT_LENGTH - prefix.length()
                ? prefix + key + "."
                : null;
        var child = new NbtFields(value, path, observation);
        if (super.contains(key, Tag.TAG_COMPOUND)) {
            put(key, child);
        }
        return child;
    }

    @Override
    public ListTag getList(String key, int type) {
        // ContainerHelper decodes these compounds with the item codec, as on the ValueInput versions.
        String element = type == Tag.TAG_COMPOUND && "Items".equals(key) ? "codec" : typeName(type);
        record(key, "list<" + element + ">");
        var raw = super.get(key);
        if (raw != null && (!(raw instanceof ListTag list) || !list.isEmpty() && list.getElementType() != type)) {
            observation.decoded = false;
        }
        return super.getList(key, type);
    }

    @Override
    public String getString(String key) {
        readField(key, Tag.TAG_STRING);
        return super.getString(key);
    }

    @Override
    public byte getByte(String key) {
        readField(key, Tag.TAG_BYTE);
        return super.getByte(key);
    }

    @Override
    public short getShort(String key) {
        readField(key, Tag.TAG_SHORT);
        return super.getShort(key);
    }

    @Override
    public int getInt(String key) {
        readField(key, Tag.TAG_INT);
        return super.getInt(key);
    }

    @Override
    public long getLong(String key) {
        readField(key, Tag.TAG_LONG);
        return super.getLong(key);
    }

    @Override
    public float getFloat(String key) {
        readField(key, Tag.TAG_FLOAT);
        return super.getFloat(key);
    }

    @Override
    public double getDouble(String key) {
        readField(key, Tag.TAG_DOUBLE);
        return super.getDouble(key);
    }

    @Override
    public boolean getBoolean(String key) {
        record(key, "boolean");
        return getByte(key) != 0;
    }

    @Override
    public byte[] getByteArray(String key) {
        readField(key, Tag.TAG_BYTE_ARRAY);
        return super.getByteArray(key);
    }

    @Override
    public int[] getIntArray(String key) {
        readField(key, Tag.TAG_INT_ARRAY);
        return super.getIntArray(key);
    }

    @Override
    public long[] getLongArray(String key) {
        readField(key, Tag.TAG_LONG_ARRAY);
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
