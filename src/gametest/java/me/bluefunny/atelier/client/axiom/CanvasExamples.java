package me.bluefunny.atelier.client.axiom;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Base64;
import java.util.BitSet;
import java.util.Map;
import java.util.zip.DeflaterOutputStream;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

import me.bluefunny.atelier.axiom.CanvasPages;
import me.bluefunny.atelier.protocol.Values;

/** Small, explicit input snapshots for client-side geometry checks. */
final class CanvasExamples {
    private CanvasExamples() {
    }

    static Canvas canvas(BlockPos min, BlockPos max, Map<BlockPos, BlockState> states) {
        return canvas(min, max, states, Map.of());
    }

    static Canvas canvas(BlockPos min, BlockPos max, Map<BlockPos, BlockState> states,
            Map<BlockPos, Integer> entityFlags, String... biomes) {
        var area = BlockBox.of(min, max);
        if (!states.keySet().stream().allMatch(area::contains)) {
            throw new AssertionError("Fixture outside canvas: " + states);
        }

        var canvas = new Canvas(area);
        for (var page : CanvasPages.split(area)) {
            canvas.append(page, scene(page, area, states, entityFlags, biomes));
        }
        return canvas;
    }

    static void appendCell(Canvas canvas, BlockPos pos, BlockState state) {
        var page = BlockBox.of(pos, pos);
        canvas.append(page, scene(page, canvas.area, Map.of(pos, state), Map.of(), new String[0]));
    }

    private static JsonObject scene(BlockBox page, BlockBox area, Map<BlockPos, BlockState> states,
            Map<BlockPos, Integer> entityFlags, String[] biomes) {
        var min = page.min();
        var max = page.max();
        var bytes = new ByteArrayOutputStream();
        try (var data = new DataOutputStream(new DeflaterOutputStream(bytes))) {
            if (states.isEmpty()) {
                data.writeInt(Block.getId(Canvas.AIR));
                data.writeInt(page.sizeX() * page.sizeY() * page.sizeZ());
            } else {
                var p = new BlockPos.MutableBlockPos();
                for (int y = min.getY(); y <= max.getY(); y++) {
                    for (int z = min.getZ(); z <= max.getZ(); z++) {
                        for (int x = min.getX(); x <= max.getX(); x++) {
                            data.writeInt(Block.getId(states.getOrDefault(p.set(x, y, z), Canvas.AIR)));
                            data.writeInt(1);
                        }
                    }
                }
            }
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }

        var scene = Values.box(page);
        scene.addProperty("encoding", "block-state-rle-deflate-v1");
        scene.addProperty("unknown", 0);
        scene.add("missingChunks", new JsonArray());
        String presence = "";
        if (!entityFlags.isEmpty()) {
            var flags = new BitSet();
            int offset = 0;
            for (var p : BlockPos.betweenClosed(min, max)) {
                int value = entityFlags.getOrDefault(p, Canvas.ENTITY_NONE);
                flags.set(offset++, (value & 1) != 0);
                flags.set(offset++, (value & 2) != 0);
            }
            presence = Base64.getEncoder().encodeToString(flags.toByteArray());
        }
        scene.addProperty("entityPresence", presence);
        scene.addProperty("data", Base64.getEncoder().encodeToString(bytes.toByteArray()));
        if (biomes.length > 0) {
            var names = new JsonObject();
            var ids = new JsonArray();
            int x0 = area.min().getX() >> 2;
            int y0 = area.min().getY() >> 2;
            int z0 = area.min().getZ() >> 2;
            int width = (area.max().getX() >> 2) - x0 + 1;
            int height = (area.max().getY() >> 2) - y0 + 1;
            for (int z = min.getZ() >> 2; z <= max.getZ() >> 2; z++) {
                for (int y = min.getY() >> 2; y <= max.getY() >> 2; y++) {
                    for (int x = min.getX() >> 2; x <= max.getX() >> 2; x++) {
                        int i = x - x0 + width * (y - y0 + height * (z - z0));
                        ids.add(i);
                        names.addProperty(Integer.toString(i), "minecraft:" + biomes[i]);
                    }
                }
            }
            scene.add("biomes", ids);
            scene.add("biomeNames", names);
        }
        return scene;
    }

    static JsonObject config(String json) {
        return JsonParser.parseString(json).getAsJsonObject();
    }

    static void changes(Canvas c, Map<BlockPos, BlockState> expected) {
        var actual = c.changed(c.area);
        if (!actual.equals(expected)) {
            throw new AssertionError("Expected changes " + expected + ", got " + actual);
        }
    }

    // All fixtures own their canvases; report every independent mismatch in one game launch.
    static void verify(Runnable... checks) {
        AssertionError errors = null;
        for (Runnable check : checks) {
            try {
                check.run();
            } catch (AssertionError | RuntimeException failure) {
                if (errors == null) {
                    errors = new AssertionError("Tool behavior mismatches");
                }
                errors.addSuppressed(failure);
            }
        }
        if (errors != null) {
            throw errors;
        }
    }

    static void reject(Runnable op, String fragment) {
        try {
            op.run();
        } catch (IllegalArgumentException failure) {
            if (failure.getMessage() != null && failure.getMessage().contains(fragment)) {
                return;
            }
            throw new AssertionError("Expected rejection containing " + fragment, failure);
        }
        throw new AssertionError("Expected rejection containing " + fragment);
    }
}
