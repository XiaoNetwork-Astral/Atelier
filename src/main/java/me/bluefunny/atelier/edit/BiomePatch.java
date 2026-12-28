package me.bluefunny.atelier.edit;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;

import com.google.gson.JsonObject;
import com.moulberry.axiom.packets.AxiomServerboundSetBuffer;
import com.moulberry.axiom.world_modification.BiomeBuffer;
import com.moulberry.axiom.world_modification.ServerChunkLoadProvider.ChunkProcessHandler;

import net.minecraft.Util;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.LevelChunk;

import me.bluefunny.atelier.axiom.AxiomCanvas;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.server.WorkOrigin;
import me.bluefunny.atelier.survey.WorldSurvey;

/** Use the whole 4x4x4 footprint for authorization, exclusion, history and conflict checks. */
public final class BiomePatch extends BiomeBuffer {
    private final ServerPlayer player;
    private final Map<Long, LevelChunk> ready;
    private boolean applied;

    private BiomePatch(ServerPlayer player, Map<Long, LevelChunk> chunks) {
        this.player = player;
        this.ready = chunks;
    }

    public static BlockPos origin(BlockPos p) {
        return new BlockPos(p.getX() & ~3, p.getY() & ~3, p.getZ() & ~3);
    }

    // A cycle of exactly 64 positions, with the low six bits wrapping in either direction.
    static BlockPos next(BlockPos p) {
        return neighbor(p, 1);
    }

    static BlockPos previous(BlockPos p) {
        return neighbor(p, -1);
    }

    private static BlockPos neighbor(BlockPos p, int step) {
        int index = step + (p.getX() & 3) + 4 * (p.getZ() & 3) + 16 * (p.getY() & 3);
        return new BlockPos((p.getX() & ~3) + (index & 3), (p.getY() & ~3) + (index >> 4 & 3),
                (p.getZ() & ~3) + (index >> 2 & 3));
    }

    public static String encode(Set<BlockPos> origins) {
        if (origins.isEmpty()) {
            throw new IllegalArgumentException(
                    "No biome cells selected. Use full 4x4x4 cells aligned on multiples of 4.");
        }

        if (origins.size() > BuildPlan.MAX_BLOCKS / 64) {
            throw new IllegalArgumentException("Too many selected biome cells");
        }
        var result = new StringJoiner(",");
        for (var pos : origins) {
            result.add(Long.toString(pos.asLong()));
        }

        return result.toString();
    }

    static ResourceKey<Biome> key(JsonObject args) {
        var id = ResourceLocation.parse(Values.required(args.getAsJsonObject("config"), "biome"));
        return ResourceKey.create(Registries.BIOME, id);
    }

    static Map<BlockPos, BlockImage> decode(BlockBox area, String data, ResourceKey<Biome> key) {
        WorldSurvey.validateVolume(area, AxiomCanvas.MAX_VOLUME);
        var origins = data.split(",", -1);
        if (origins.length > BuildPlan.MAX_BLOCKS / 64) {
            throw new IllegalArgumentException("Too many biome cells");
        }

        var out = new LinkedHashMap<BlockPos, BlockImage>();
        var material = BlockImage.of(Blocks.AIR.defaultBlockState()).withBiome(key);
        for (var entry : origins) {
            var pos = BlockPos.of(Long.parseLong(entry));
            var end = pos.offset(3, 3, 3);
            if (!area.contains(pos) || !area.contains(end) || !origin(pos).equals(pos) || out.containsKey(pos)) {
                throw new IllegalArgumentException("Invalid or partial biome cell");
            }

            for (var p : BlockPos.betweenClosed(pos, end)) {
                out.put(p.immutable(), material);
            }
        }
        return out;
    }

    static void apply(ServerPlayer player, Map<Long, LevelChunk> ready, Collection<NativeBatch.Edit> edits) {
        BiomePatch patch = null;
        for (var edit : edits) {
            if (!edit.changesBiome()) {
                continue;
            }

            var p = edit.pos();
            if (!origin(p).equals(p)) {
                continue;
            }
            if (patch == null) {
                patch = new BiomePatch(player, ready);
            }

            patch.set(p.getX() >> 2, p.getY() >> 2, p.getZ() >> 2, edit.target().biome());
        }
        if (patch == null) {
            return;
        }

        AxiomServerboundSetBuffer.applyBiomeBufferServer(patch, WorkOrigin.level(player), player);
        if (!patch.applied) {
            throw new IllegalStateException("Axiom biome dispatch unavailable");
        }
    }

    /** Called inside the already authorized block dispatch. Never enqueue a second unguarded write. */
    public boolean process(it.unimi.dsi.fastutil.longs.LongCollection ids, ChunkProcessHandler handler) {
        long now = Util.getMillis();
        for (long id : ids) {
            var chunk = ready.get(id);
            if (chunk == null || chunk.getLevel() != WorkOrigin.level(player)) {
                throw new IllegalStateException("Missing biome chunk");
            }
        }

        try {
            for (long id : ids) {
                handler.processChunk(player, now, new ChunkPos(id), ready.get(id));
            }
        } finally {
            handler.done(player, now);
        }

        applied = true;
        return true;
    }
}
