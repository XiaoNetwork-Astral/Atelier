package me.bluefunny.atelier.survey;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Base64;
import java.util.BitSet;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.InflaterInputStream;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import me.bluefunny.atelier.camera.ScenePlan;
import me.bluefunny.atelier.protocol.Values;

public final class SceneData {
    private static final int MAX_REPLY = 200000;
    public static final String REPLY_TOO_LARGE = "Scene reply is too large; split the region into smaller parts";

    private SceneData() {
    }

    public static CompletableFuture<JsonObject> read(ServerPlayer player, JsonObject args) {
        return read(player, args, Map.of());
    }

    public static CompletableFuture<JsonObject> read(ServerPlayer player, JsonObject args,
            Map<BlockPos, BlockState> projection) {
        if (args == null || !args.has("from") || !args.has("to")) {
            throw new IllegalArgumentException("Both from and to are required");
        }

        BlockBox bounds = Values.box(args);
        WorldSurvey.validateVolume(bounds, ScenePlan.MAX_VOLUME);
        return WorldSurvey.read(player, bounds, true)
                .thenApply(view -> encode(bounds, view.withProjection(projection)));
    }

    public static JsonObject encode(BlockBox bounds, WorldSurvey view) {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            int unknown = 0;
            Set<Long> missingChunks = new LinkedHashSet<>();
            try (DataOutputStream output = new DataOutputStream(new DeflaterOutputStream(bytes))) {
                var pos = new BlockPos.MutableBlockPos();
                int previous = Integer.MIN_VALUE;
                int count = 0;

                for (int y = bounds.min().getY(); y <= bounds.max().getY(); y++) {
                    for (int z = bounds.min().getZ(); z <= bounds.max().getZ(); z++) {
                        for (int x = bounds.min().getX(); x <= bounds.max().getX(); x++) {
                            BlockState state = view.state(pos.set(x, y, z));
                            int id = state == null ? -1 : Block.getId(state);
                            if (state == null) {
                                unknown++;
                                missingChunks.add(((long) (x >> 4) << 32) | ((z >> 4) & 0xffffffffL));
                            }

                            if (id != previous && count != 0) {
                                output.writeInt(previous);
                                output.writeInt(count);
                                count = 0;
                            }

                            previous = id;
                            count++;
                        }
                    }
                }

                output.writeInt(previous);
                output.writeInt(count);
            }
            JsonObject result = Values.box(bounds);
            result.addProperty("ok", true);
            result.addProperty("encoding", "block-state-rle-deflate-v1");
            result.addProperty("unknown", unknown);
            JsonArray missing = new JsonArray();

            for (long chunk : missingChunks) {
                JsonArray coordinate = new JsonArray();
                coordinate.add((int) (chunk >> 32));
                coordinate.add((int) chunk);
                missing.add(coordinate);
            }

            result.add("missingChunks", missing);
            result.addProperty("data", Base64.getEncoder().encodeToString(bytes.toByteArray()));
            if (result.toString().length() > MAX_REPLY) {
                return Values.error(REPLY_TOO_LARGE);
            }

            return result;
        } catch (IOException e) {
            throw new IllegalStateException("Could not encode scene", e);
        }
    }

    public static Map<BlockPos, BlockState> decode(JsonObject scene) {
        return snapshot(scene).blocks();
    }

    public static Snapshot snapshot(JsonObject scene) {
        return snapshot(scene, false);
    }

    /** Preserve distinct air blocks while leaving ordinary air implicit. */
    public static Snapshot snapshotWithAirVariants(JsonObject scene) {
        return snapshot(scene, true);
    }

    private static Snapshot snapshot(JsonObject scene, boolean preserveAirVariants) {
        if (scene == null || scene.toString().length() > MAX_REPLY || !scene.has("encoding")
                || !"block-state-rle-deflate-v1".equals(scene.get("encoding").getAsString())
                || !scene.has("from") || !scene.has("to") || !scene.has("data")) {
            throw new IllegalArgumentException("Invalid scene reply");
        }

        BlockBox bounds = Values.box(scene);
        WorldSurvey.validateVolume(bounds, ScenePlan.MAX_VOLUME);
        int sx = bounds.max().getX() - bounds.min().getX() + 1;
        int sz = bounds.max().getZ() - bounds.min().getZ() + 1;
        int sy = bounds.max().getY() - bounds.min().getY() + 1;
        int volume = sx * sy * sz;
        Map<BlockPos, BlockState> blocks = new HashMap<>();
        Set<Long> missingChunks = new LinkedHashSet<>();
        BitSet missingCells = new BitSet();
        int unknown = 0;

        try {
            byte[] compressed = Base64.getDecoder().decode(scene.get("data").getAsString());
            try (DataInputStream input = new DataInputStream(
                    new InflaterInputStream(new ByteArrayInputStream(compressed)))) {
                int offset = 0;
                while (offset < volume) {
                    int id = input.readInt();
                    int count = input.readInt();
                    if (id < -1 || count <= 0 || count > volume - offset) {
                        throw new IllegalArgumentException("Invalid scene run");
                    }

                    BlockState state = id == -1 ? null : Block.BLOCK_STATE_REGISTRY.byId(id);
                    if (id != -1 && state == null) {
                        throw new IllegalArgumentException("Unknown block state ID");
                    }
                    if (state == null) {
                        unknown += count;
                        missingCells.set(offset, offset + count);

                        for (int i = offset; i < offset + count; i++) {
                            int x = bounds.min().getX() + i % sx;
                            int z = bounds.min().getZ() + i / sx % sz;
                            missingChunks.add(((long) (x >> 4) << 32) | ((z >> 4) & 0xffffffffL));
                        }
                    } else if (preserveAirVariants ? state != Blocks.AIR.defaultBlockState() : !state.isAir()) {
                        for (int i = offset; i < offset + count; i++) {
                            int x = bounds.min().getX() + i % sx;
                            int z = bounds.min().getZ() + i / sx % sz;
                            int y = bounds.min().getY() + i / sx / sz;
                            blocks.put(new BlockPos(x, y, z), state);
                        }
                    }

                    offset += count;
                }
                if (input.read() != -1 || !scene.has("unknown")
                        || scene.get("unknown").getAsInt() != unknown) {
                    throw new IllegalArgumentException("Invalid scene length or unknown count");
                }

                JsonArray missing = scene.getAsJsonArray("missingChunks");
                if (missing == null || missing.size() != missingChunks.size()) {
                    throw new IllegalArgumentException("Invalid missing chunk list");
                }
                for (var entry : missing) {
                    var pair = entry.getAsJsonArray();
                    if (pair.size() != 2 || !missingChunks.remove(((long) pair.get(0).getAsInt() << 32)
                            | (pair.get(1).getAsInt() & 0xffffffffL))) {
                        throw new IllegalArgumentException("Invalid missing chunk list");
                    }
                }
            }
        } catch (IOException | RuntimeException e) {
            throw new IllegalArgumentException("Invalid scene data", e);
        }

        return new Snapshot(blocks, new Coverage(bounds, missingCells, sx, sz));
    }

    public static final class Snapshot {
        private final Map<BlockPos, BlockState> blocks;
        private final Coverage coverage;

        private Snapshot(Map<BlockPos, BlockState> blocks, Coverage coverage) {
            this.blocks = blocks;
            this.coverage = coverage;
        }

        public Map<BlockPos, BlockState> blocks() {
            return blocks;
        }

        public Coverage coverage() {
            return coverage;
        }

        public boolean knows(BlockPos pos) {
            return coverage.knows(pos);
        }
    }

    public static final class Coverage {
        private final BlockBox bounds;
        private final BitSet missing;
        private final int width;
        private final int depth;

        private Coverage(BlockBox bounds, BitSet missing, int width, int depth) {
            this.bounds = bounds;
            this.missing = missing;
            this.width = width;
            this.depth = depth;
        }

        public boolean knows(BlockPos pos) {
            if (!bounds.contains(pos)) {
                return false;
            }
            int x = pos.getX() - bounds.min().getX();
            int y = pos.getY() - bounds.min().getY();
            int z = pos.getZ() - bounds.min().getZ();
            return !missing.get((y * depth + z) * width + x);
        }
    }
}
