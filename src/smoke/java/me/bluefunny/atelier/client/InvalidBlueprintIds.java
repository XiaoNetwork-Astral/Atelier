package me.bluefunny.atelier.client;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.List;

import com.google.gson.JsonObject;
import com.moulberry.axiom.blueprint.BlueprintIo;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.Tag;

import me.bluefunny.atelier.protocol.Values;

final class InvalidBlueprintIds {
    static final List<String> IDS = List.of("atelier_test:unregistered_block_entity", "minecraft:barrel");

    private InvalidBlueprintIds() {
    }

    static byte[] withChestId(byte[] blueprint, ListTag cargo, String id) throws IOException {
        var input = new ByteArrayInputStream(blueprint);
        BlueprintIo.readHeader(input);
        var fields = new DataInputStream(input);
        fields.skipNBytes(fields.readInt());
        int lengthOffset = blueprint.length - input.available();
        int payloadSize = fields.readInt();
        var payload = NbtIo.readCompressed(new ByteArrayInputStream(fields.readNBytes(payloadSize)),
                NbtAccounter.create(16L << 20));
        CompoundTag chest = null;
        for (var entity : payload.getList("BlockEntities", Tag.TAG_COMPOUND)) {
            if (entity instanceof CompoundTag record) {
                var match = inventory(record, cargo);
                if (match != null) {
                    if (chest != null) {
                        throw new AssertionError("Duplicate exported chest inventory");
                    }
                    chest = match;
                }
            }
        }
        if (chest == null || chest.contains("id", Tag.TAG_STRING) && !"minecraft:chest".equals(chest.getString("id"))) {
            throw new AssertionError("Exported blueprint has no matching chest inventory");
        }
        chest.putString("id", id);

        // Keep the original header, thumbnail and trailing bytes; reframe only the changed NBT payload.
        var gzip = new ByteArrayOutputStream();
        NbtIo.writeCompressed(payload, gzip);
        var result = new ByteArrayOutputStream(lengthOffset + Integer.BYTES + gzip.size() + input.available());
        var output = new DataOutputStream(result);
        output.write(blueprint, 0, lengthOffset);
        output.writeInt(gzip.size());
        gzip.writeTo(output);
        input.transferTo(output);
        return result.toByteArray();
    }

    private static CompoundTag inventory(CompoundTag record, ListTag cargo) {
        if (record.getList("Items", Tag.TAG_COMPOUND).equals(cargo)) {
            return record;
        }
        for (String key : record.getAllKeys()) {
            if (record.get(key) instanceof CompoundTag child) {
                var match = inventory(child, cargo);
                if (match != null) {
                    return match;
                }
            }
        }
        return null;
    }

    static void requireRefusal(JsonObject reply, String id) {
        String error = Values.text(reply, "error", "");
        boolean invalidEntity = error.startsWith("Unsupported block entity field: id at source ")
                || "Axiom cannot preserve all blueprint block entities".equals(error)
                || "Axiom cannot load all blueprint blocks and block entities".equals(error)
                || error.contains("block entity") && error.contains(id);
        if (!"structure_failed".equals(Values.text(reply, "code", "")) || !invalidEntity
                || reply.has("uploadedParts") || reply.has("nextPartIndex") || reply.has("partAt")
                || reply.has("action") || reply.has("design")) {
            throw new AssertionError("Expected rejection before uploading a chest tagged " + id + ": " + reply);
        }
    }
}
