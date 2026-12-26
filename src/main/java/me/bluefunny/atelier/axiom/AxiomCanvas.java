package me.bluefunny.atelier.axiom;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.InflaterInputStream;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

import me.bluefunny.atelier.edit.BiomePatch;
import me.bluefunny.atelier.edit.BlockImage;
import me.bluefunny.atelier.edit.BlockRevisions;
import me.bluefunny.atelier.edit.BuildPlan;
import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.server.SelectionAccess;
import me.bluefunny.atelier.survey.SceneData;
import me.bluefunny.atelier.survey.WorldSurvey;

/** A bounded, stateless exchange. Neither editor globals nor client chunk contents are trusted. */
public final class AxiomCanvas {
    public static final int MAX_VOLUME = 65536;

    private AxiomCanvas() {
    }

    public static Set<AxiomTool> tools(JsonObject args) {
        var result = EnumSet.of(AxiomTool.find(Values.required(args, "op")));
        if (args.has("selector")) {
            var selector = args.getAsJsonObject("selector");
            result.add(AxiomTool.find(Values.required(selector, "op")));
            for (var extra : AxiomTool.steps(selector)) {
                result.add(AxiomTool.find(Values.required(extra, "op")));
            }
        }

        return result;
    }

    public static CompletableFuture<JsonObject> read(ServerPlayer player, JsonObject args,
            Map<BlockPos, BlockState> overlay) {
        var tool = AxiomTool.find(Values.required(args, "op"));
        AxiomTool.check(args, tool.edit());
        tools(args).forEach(t -> t.require(player));
        var area = Values.box(args);
        WorldSurvey.validateVolume(area, MAX_VOLUME);
        SelectionAccess.current(player).checkRead(area);
        return WorldSurvey.read(player, area, true).thenApply(world -> {
            tools(args).forEach(t -> t.require(player));
            SelectionAccess.current(player).checkRead(area);
            var view = world.withProjection(overlay);
            var reply = SceneData.encode(area, view);
            if (!reply.has("error") && tool.edit()) {
                reply.addProperty("revision", revision(area, view));
            }

            if (!reply.has("error") && tool == AxiomTool.ANALYZE) {
                var keys = new TreeMap<String, Integer>();
                var data = new JsonArray();
                for (var pos : BlockPos.betweenClosed(area.min(), area.max())) {
                    var origin = BiomePatch.origin(pos);
                    if (!origin.equals(pos) && !(pos.getX() == Math.max(origin.getX(), area.min().getX())
                            && pos.getY() == Math.max(origin.getY(), area.min().getY())
                            && pos.getZ() == Math.max(origin.getZ(), area.min().getZ()))) {
                        continue;
                    }

                    var chunk = view.chunk(pos);
                    if (chunk == null) {
                        data.add(-1);
                        continue;
                    }

                    var prior = view.planned(pos);
                    var biome = prior != null && prior.target().biome() != null
                            ? prior.target().biome()
                            : chunk.getNoiseBiome(pos.getX() >> 2, pos.getY() >> 2, pos.getZ() >> 2).unwrapKey()
                                    .orElse(null);
                    if (biome == null) {
                        data.add(-1);
                        continue;
                    }

                    String code = biome.identifier().toString();
                    data.add(keys.computeIfAbsent(code, k -> keys.size()));
                }
                var lookup = new JsonObject();
                keys.forEach((k, v) -> lookup.addProperty(Integer.toString(v), k));
                reply.add("biomes", data);
                reply.add("biomeNames", lookup);
            }

            return reply;
        });
    }

    // Also compare positions outside the output, e.g. the source of a copy and brush mask inputs.
    public static String revision(BlockBox area, WorldSurvey view) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            ByteBuffer row = ByteBuffer.allocate(24);
            for (BlockPos pos : BlockPos.betweenClosed(area.min(), area.max())) {
                var chunk = view.chunk(pos);
                if (chunk == null) {
                    throw new IllegalStateException("Axiom workspace has missing chunks. Retry.");
                }

                row.clear();
                row.putInt(Block.getId(view.state(pos))).putInt(Block.getId(chunk.getBlockState(pos)))
                        .putLong(BlockRevisions.at(chunk, pos));
                var biome = chunk.getNoiseBiome(pos.getX() >> 2, pos.getY() >> 2, pos.getZ() >> 2);
                var prior = view.planned(pos);
                row.putInt(biome.hashCode()).putInt(
                        prior != null && prior.target().biome() != null ? prior.target().biome().hashCode() : 0);
                digest.update(row.array());
            }

            return Base64.getEncoder().encodeToString(digest.digest());
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }

    /** Encode one state per changed cell. The decoded length is always bounded by the declared canvas. */
    public static String encode(BlockBox area, Map<BlockPos, BlockState> states) {
        WorldSurvey.validateVolume(area, MAX_VOLUME);
        if (states.size() > BuildPlan.MAX_BLOCKS) {
            throw new IllegalArgumentException("Axiom tool result exceeds 32768 changed blocks. Narrow the brush.");
        }

        try {
            var bytes = new ByteArrayOutputStream();
            try (var out = new DataOutputStream(new DeflaterOutputStream(bytes))) {
                int skip = 0;
                int written = 0;
                for (var pos : BlockPos.betweenClosed(area.min(), area.max())) {
                    var state = states.get(pos);
                    if (state == null) {
                        skip++;
                        continue;
                    }

                    out.writeShort(skip);
                    skip = 0;
                    out.writeInt(Block.getId(state));
                    written++;
                }

                if (written != states.size()) {
                    throw new IllegalArgumentException("Axiom edit outside the requested area");
                }
            }
            if (bytes.size() > AtelierPackets.MAX_STRUCTURE_BYTES) {
                throw new IllegalArgumentException("Axiom tool result is too large to transfer.");
            }

            return Base64.getEncoder().encodeToString(bytes.toByteArray());
        } catch (IOException ex) {
            throw new IllegalStateException("Axiom tool result unavailable", ex);
        }
    }

    public static Map<BlockPos, BlockImage> decode(BlockBox area, String data) {
        WorldSurvey.validateVolume(area, MAX_VOLUME);
        int width = area.max().getX() - area.min().getX() + 1;
        int height = area.max().getY() - area.min().getY() + 1;
        int volume = width * height * (area.max().getZ() - area.min().getZ() + 1);
        var result = new LinkedHashMap<BlockPos, BlockImage>();
        var bytes = Base64.getDecoder().decode(data);
        if (bytes.length > AtelierPackets.MAX_STRUCTURE_BYTES) {
            throw new IllegalArgumentException("Invalid Axiom buffer size");
        }

        try (var in = new DataInputStream(new InflaterInputStream(new ByteArrayInputStream(bytes)))) {
            int i = 0;
            for (int high; (high = in.read()) != -1;) {
                i += high * 256 + in.readUnsignedByte();
                if (i >= volume || result.size() >= BuildPlan.MAX_BLOCKS) {
                    throw new IllegalArgumentException("Invalid Axiom buffer bounds");
                }

                int id = in.readInt();
                var state = Block.BLOCK_STATE_REGISTRY.byId(id);
                if (state == null || Block.getId(state) != id) {
                    throw new IllegalArgumentException("Unknown Axiom block state");
                }

                result.put(area.min().offset(i % width, i / width % height, i / width / height), BlockImage.of(state));
                i++;
            }
        } catch (IOException ex) {
            throw new IllegalArgumentException("Invalid Axiom buffer", ex);
        }
        if (result.isEmpty()) {
            throw new IllegalArgumentException("No changes in the Axiom workspace");
        }

        return result;
    }
}
