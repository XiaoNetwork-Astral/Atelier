package me.bluefunny.atelier.client.axiom;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.exceptions.CommandSyntaxException;

import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.flag.FeatureFlags;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.GameMasterBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.MapColor;

import me.bluefunny.atelier.protocol.Values;

final class MaterialGradient {
    private static final int MAX_STEPS = 64;
    private static final int MAX_PALETTE = 64;
    private static final HexFormat HEX = HexFormat.of().withUpperCase();
    private static final Set<String> DECORATIVE_BLOCKS = Set.of("andesite", "basalt", "blackstone", "bricks",
            "calcite", "cobblestone", "deepslate", "diorite", "end_stone", "granite", "netherrack", "obsidian",
            "purpur_block", "quartz_block", "red_sandstone", "sandstone", "smooth_stone", "stone", "terracotta",
            "tuff");

    private MaterialGradient() {
    }

    static JsonObject query(JsonObject cfg) {
        int steps = Values.integer(cfg, "steps", 0, 2, MAX_STEPS);
        var start = readMaterial(Values.required(cfg, "start"), "start");
        var end = readMaterial(Values.required(cfg, "end"), "end");
        boolean explicit = cfg.has("palette");
        var candidates = explicit ? readPalette(cfg) : steps > 2 ? AutomaticPalette.MATERIALS : List.<Material>of();

        var palette = new JsonArray(steps);
        var colors = new JsonArray(steps);
        add(palette, colors, start);
        for (int i = 1; i < steps - 1; i++) {
            double t = (double) i / (steps - 1);
            add(palette, colors, nearest(start.lab, end.lab, t, candidates));
        }
        add(palette, colors, end);

        var result = new JsonObject();
        result.addProperty("steps", steps);
        result.add("palette", palette);
        result.add("colors", colors);
        result.addProperty("colorSpace", "Oklab");
        result.addProperty("colorSource", "Unshaded Minecraft map color at (0,0,0) with an empty block getter");
        result.addProperty("paletteSource", explicit ? "explicit" : "vanilla_decorative_blocks");
        result.addProperty("tieBreak", explicit ? "palette_order" : "block_state_order");
        return result;
    }

    private static void add(JsonArray palette, JsonArray colors, Material material) {
        palette.add(material.state);
        colors.add("#" + HEX.toHexDigits(material.rgb, 6));
    }

    private static List<Material> readPalette(JsonObject cfg) {
        var raw = cfg.get("palette");
        var list = raw.isJsonArray() ? raw.getAsJsonArray() : null;
        if (list == null || list.isEmpty() || list.size() > MAX_PALETTE) {
            throw new IllegalArgumentException("Expected 1.." + MAX_PALETTE + " palette entries");
        }
        var materials = new ArrayList<Material>(list.size());
        for (int i = 0; i < list.size(); i++) {
            var entry = list.get(i);
            String field = "palette[" + i + "]";
            if (!entry.isJsonPrimitive() || !entry.getAsJsonPrimitive().isString()) {
                throw new IllegalArgumentException("Expected a block state string for " + field);
            }
            materials.add(readMaterial(entry.getAsString(), field));
        }
        return materials;
    }

    private static Material readMaterial(String spec, String field) {
        var reader = new StringReader(spec.strip());
        BlockState state;
        try {
            state = BlockStateParser.parseForBlock(BuiltInRegistries.BLOCK.asLookup(), reader, false).blockState();
        } catch (CommandSyntaxException failure) {
            throw new IllegalArgumentException("Invalid block state for " + field + ": " + spec, failure);
        }
        if (reader.canRead()) {
            throw new IllegalArgumentException("Invalid block state for " + field + ": " + spec);
        }
        var color = materialColor(state);
        if (color == MapColor.NONE) {
            throw new IllegalArgumentException(field + " needs a colored block without fluid or a block entity: "
                    + spec);
        }
        return Material.of(state, color);
    }

    private static MapColor materialColor(BlockState state) {
        var block = state.getBlock();
        if (state.isAir() || state.hasBlockEntity() || !state.getFluidState().isEmpty()
                || block instanceof GameMasterBlock || !block.isEnabled(FeatureFlags.DEFAULT_FLAGS)) {
            return MapColor.NONE;
        }
        return state.getMapColor(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
    }

    private static Material nearest(Lab start, Lab end, double t, List<Material> candidates) {
        double l = start.l + (end.l - start.l) * t;
        double a = start.a + (end.a - start.a) * t;
        double b = start.b + (end.b - start.b) * t;
        Material best = candidates.getFirst();
        double bestDistance = best.lab.distance(l, a, b);
        for (int i = 1; i < candidates.size(); i++) {
            var candidate = candidates.get(i);
            double distance = candidate.lab.distance(l, a, b);
            // Retain the first candidate on a tie, allowing for roundoff at exact midpoints.
            if (distance < bestDistance - 1e-12) {
                best = candidate;
                bestDistance = distance;
            }
        }
        return best;
    }

    private record Material(String state, int rgb, Lab lab) {
        static Material of(BlockState state, MapColor color) {
            return new Material(BlockStateParser.serialize(state), color.col, Lab.of(color.col));
        }
    }

    private record Lab(double l, double a, double b) {
        static Lab of(int rgb) {
            double r = linear(rgb >> 16 & 255), g = linear(rgb >> 8 & 255), b = linear(rgb & 255);
            double l = Math.cbrt(0.4122214708 * r + 0.5363325363 * g + 0.0514459929 * b);
            double m = Math.cbrt(0.2119034982 * r + 0.6806995451 * g + 0.1073969566 * b);
            double s = Math.cbrt(0.0883024619 * r + 0.2817188376 * g + 0.6299787005 * b);
            return new Lab(0.2104542553 * l + 0.7936177850 * m - 0.0040720468 * s,
                    1.9779984951 * l - 2.4285922050 * m + 0.4505937099 * s,
                    0.0259040371 * l + 0.7827717662 * m - 0.8086757660 * s);
        }

        private static double linear(int srgb) {
            double value = srgb / 255d;
            return value <= 0.04045 ? value / 12.92 : Math.pow((value + 0.055) / 1.055, 2.4);
        }

        double distance(double l, double a, double b) {
            double dl = this.l - l, da = this.a - a, db = this.b - b;
            return dl * dl + da * da + db * db;
        }
    }

    private static final class AutomaticPalette {
        private static final List<Material> MATERIALS = collect();

        private static List<Material> collect() {
            var materials = new ArrayList<Material>();
            for (var block : BuiltInRegistries.BLOCK) {
                var id = BuiltInRegistries.BLOCK.getKey(block);
                if (!id.getNamespace().equals("minecraft") || !decorative(id.getPath())) {
                    continue;
                }
                var state = block.defaultBlockState();
                var color = materialColor(state);
                if (color != MapColor.NONE && state.isSolidRender(EmptyBlockGetter.INSTANCE, BlockPos.ZERO)
                        && state.isCollisionShapeFullBlock(EmptyBlockGetter.INSTANCE, BlockPos.ZERO)) {
                    materials.add(Material.of(state, color));
                }
            }
            materials.sort(Comparator.comparing(Material::state));
            return materials;
        }

        private static boolean decorative(String path) {
            return DECORATIVE_BLOCKS.contains(path) || path.endsWith("_concrete") || path.endsWith("_wool")
                    || path.endsWith("_terracotta") || path.endsWith("_planks");
        }
    }
}
