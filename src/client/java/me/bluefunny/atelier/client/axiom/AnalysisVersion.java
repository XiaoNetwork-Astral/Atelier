package me.bluefunny.atelier.client.axiom;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.SortedMap;

import com.google.gson.JsonObject;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

import me.bluefunny.atelier.protocol.Values;

/** Bind result pages to the ordered samples, full states and biome counts, not a transient canvas ID. */
final class AnalysisVersion {
    private final MessageDigest digest;
    private final ByteBuffer row = ByteBuffer.allocate(16);

    AnalysisVersion() {
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }

    void include(BlockPos p, BlockState state) {
        row.clear().putInt(p.getX()).putInt(p.getY()).putInt(p.getZ()).putInt(Block.getId(state));
        digest.update(row.array());
    }

    void publish(JsonObject args, JsonObject result, SortedMap<String, Integer> biomes) {
        String source = Values.text(args, "source", "design");
        digest.update((byte) (source.equals("world") ? 1 : 0));
        row.clear().putInt(result.get("count").getAsInt());
        digest.update(row.array(), 0, Integer.BYTES);
        biomes.forEach((id, count) -> {
            var key = id.getBytes(StandardCharsets.UTF_8);
            row.clear().putInt(key.length).putInt(count);
            digest.update(row.array(), 0, Integer.BYTES * 2);
            digest.update(key);
        });
        var version = Base64.getUrlEncoder().withoutPadding().encodeToString(digest.digest());
        if (args.has("analysisVersion") && !version.equals(Values.required(args, "analysisVersion"))) {
            throw new IllegalArgumentException("Analysis changed. Restart pagination.");
        }
        if (!args.has("analysisVersion") && (positive(args, "blockOffset") || positive(args, "stateOffset")
                || positive(args, "sampleOffset") || positive(args, "biomeOffset"))) {
            result.addProperty("independentPage", true);
            result.addProperty("pageNotice",
                    "Recomputed independently. Do not merge with earlier pages. Restart with analysisVersion.");
        }
        result.addProperty("source", source);
        result.addProperty("analysisVersion", version);
    }

    private static boolean positive(JsonObject args, String key) {
        return args.has(key) && args.get(key).getAsInt() > 0;
    }
}
