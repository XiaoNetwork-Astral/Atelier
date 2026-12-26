package me.bluefunny.atelier.client.camera;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;

import me.bluefunny.atelier.camera.Framing;
import me.bluefunny.atelier.camera.ScenePlan;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.survey.SceneData;

final class SceneTiles implements Framing.Terrain {
    final BlockBox bounds;
    final List<JsonObject> packets;
    final Map<BlockPos, BlockState> blocks;
    final List<BlockBox> unavailable;
    private final List<SceneData.Snapshot> samples;
    private final JsonObject coverage;

    private SceneTiles(BlockBox bounds, List<JsonObject> packets, Map<BlockPos, BlockState> blocks,
            List<BlockBox> unavailable,
            List<SceneData.Snapshot> samples, JsonObject coverage) {
        this.bounds = bounds;
        this.packets = List.copyOf(packets);
        this.blocks = blocks;
        this.unavailable = unavailable;
        this.samples = samples;
        this.coverage = coverage;
    }

    static SceneTiles decode(BlockBox area, List<JsonObject> packets) {
        var blocks = new HashMap<BlockPos, BlockState>();
        var samples = new ArrayList<SceneData.Snapshot>();
        var tiles = new ArrayList<BlockBox>();
        var unavailable = new ArrayList<BlockBox>();
        var chunks = new LinkedHashSet<JsonElement>();
        var sampledAreas = new JsonArray();
        long sampled = 0;
        int missing = 0;

        for (var packet : packets) {
            if (!packet.has("ok") || !packet.get("ok").getAsBoolean()) {
                throw new IllegalStateException(Values.text(packet, "error", "Scene unavailable"));
            }
            var tile = Values.box(packet);
            tiles.add(tile);
            var snapshot = SceneData.snapshot(packet);
            samples.add(snapshot);
            blocks.putAll(snapshot.blocks());
            int unknown = packet.get("unknown").getAsInt();
            long volume = ScenePlan.volume(tile);
            var item = Values.box(tile);
            item.addProperty("unknown", unknown);
            sampledAreas.add(item);
            sampled += volume;
            missing += unknown;

            for (var entry : packet.getAsJsonArray("missingChunks")) {
                chunks.add(entry);
                var pair = entry.getAsJsonArray();
                int x = pair.get(0).getAsInt() << 4;
                int z = pair.get(1).getAsInt() << 4;
                unavailable.add(BlockBox.of(
                        new BlockPos(Math.max(tile.min().getX(), x), tile.min().getY(), Math.max(tile.min().getZ(), z)),
                        new BlockPos(Math.min(tile.max().getX(), x + 15), tile.max().getY(),
                                Math.min(tile.max().getZ(), z))));
            }
        }

        long unsurveyed = ScenePlan.volume(area) - sampled;
        var unknownChunks = new JsonArray();
        chunks.forEach(unknownChunks::add);
        var coverage = new JsonObject();
        coverage.add("sampledRegions", sampledAreas);
        coverage.addProperty("blocksPerSample", 1);
        coverage.addProperty("known", sampled - missing);
        coverage.addProperty("unsurveyed", unsurveyed);
        coverage.addProperty("unknown", unsurveyed + missing);
        coverage.add("missingChunks", unknownChunks);
        if (unsurveyed != 0) {
            var omitted = ScenePlan.uncovered(area, tiles);
            unavailable.addAll(omitted);
            var omittedAreas = new JsonArray();
            omitted.forEach(box -> omittedAreas.add(Values.box(box)));
            coverage.add("unsurveyedRegions", omittedAreas);
        }

        return new SceneTiles(area, packets, blocks, List.copyOf(unavailable), samples, coverage);
    }

    void describe(JsonObject info) {
        coverage.entrySet().forEach(entry -> info.add(entry.getKey(), entry.getValue()));
    }

    @Override
    public int sample(BlockPos pos) {
        var block = blocks.get(pos);
        if (block != null) {
            return block.canOcclude() ? 1 : 0;
        }

        for (var sample : samples) {
            if (sample.knows(pos)) {
                return 0;
            }
        }

        return -1;
    }
}
