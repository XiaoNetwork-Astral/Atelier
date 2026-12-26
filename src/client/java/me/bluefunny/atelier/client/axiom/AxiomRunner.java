package me.bluefunny.atelier.client.axiom;

import java.util.LinkedHashSet;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;

import com.google.gson.JsonObject;

import net.minecraft.core.BlockPos;

import me.bluefunny.atelier.axiom.AxiomCanvas;
import me.bluefunny.atelier.axiom.AxiomTool;
import me.bluefunny.atelier.client.ServerLink;
import me.bluefunny.atelier.edit.BiomePatch;
import me.bluefunny.atelier.protocol.Values;

/** Invoke the same client adapter from managed and external model connections. */
public final class AxiomRunner {
    private AxiomRunner() {
    }

    public static CompletableFuture<JsonObject> exchange(ServerLink link, JsonObject args, boolean edit,
            BooleanSupplier live) {
        return exchange(link, args, edit, null, live);
    }

    public static CompletableFuture<JsonObject> query(ServerLink link, JsonObject args, EditorOverlays overlays,
            BooleanSupplier live) {
        return exchange(link, args, false, overlays, live);
    }

    private static CompletableFuture<JsonObject> exchange(ServerLink link, JsonObject args, boolean edit,
            EditorOverlays overlays, BooleanSupplier live) {
        var tool = AxiomTool.check(args, edit);
        return link.call("axiom_scene", args).thenCompose(scene -> {
            if (scene.has("error")) {
                return CompletableFuture.completedFuture(scene);
            }

            if (!live.getAsBoolean()) {
                throw new IllegalStateException("Session or assignment changed");
            }
            JsonObject calculated;
            try {
                calculated = calculate(scene, tool, args, overlays);
            } catch (IllegalArgumentException | IllegalStateException failure) {
                return CompletableFuture.completedFuture(Values.error(failure.getMessage()));
            }

            if (!edit) {
                return CompletableFuture.completedFuture(calculated);
            }
            if (!live.getAsBoolean()) {
                throw new IllegalStateException("Session or assignment changed");
            }

            var request = args.deepCopy();
            request.add("data", calculated.get("data"));
            request.add("revision", scene.get("revision"));
            return link.call("axiom_apply", request);
        });
    }

    static JsonObject calculate(JsonObject scene, AxiomTool tool, JsonObject args) {
        return calculate(scene, tool, args, null);
    }

    private static JsonObject calculate(JsonObject scene, AxiomTool tool, JsonObject args, EditorOverlays overlays) {
        var canvas = new Canvas(scene);
        JsonObject config = args.has("config") ? args.getAsJsonObject("config") : new JsonObject();
        if (args.has("selector")) {
            var selector = args.getAsJsonObject("selector");
            var mask = ToolSelection.combine(canvas, selector);
            canvas.filter(mask::contains);
        }

        if (tool == AxiomTool.ANNOTATION || tool == AxiomTool.REBUILD) {
            return (overlays == null ? new EditorOverlays(url -> false) : overlays).show(canvas, tool, config);
        }
        if (!tool.edit()) {
            return ToolSelection.query(canvas, tool, config);
        }

        if (tool == AxiomTool.BIOME_PAINTER || tool == AxiomTool.SET_BIOME) {
            return biomes(canvas, tool, config);
        }
        switch (tool) {
            case SHAPE, TEXT, MODELLING, PATH -> Geometry.apply(canvas, tool, config);
            case MODIFY, BUILDER_MOVE, BUILDER_CLONE, BUILDER_STACK, BUILDER_SMEAR, BUILDER_EXTRUDE, BUILDER_ERASE,
                    BUILDER_MIRROR, STAMP ->
                Transform.apply(canvas, tool, config);
            case FREEHAND_DRAW, PAINTER, GRADIENT_PAINTER, NOISE_PAINTER, SHATTER, SCRIPT_BRUSH ->
                Paint.apply(canvas, tool, config);
            case ROCK, WELD, MELT, SCULPT_DRAW, ELEVATION, SLOPE, SMOOTH, DISTORT, ROUGHEN, BLEND, FLUID_BALL ->
                Landscape.apply(canvas, tool, config);
            default -> RegionOperation.apply(canvas, tool, config);
        }

        if (canvas.changes.isEmpty()) {
            throw new IllegalArgumentException("Already matches or no selected cells. Nothing submitted.");
        }
        var result = new JsonObject();
        result.addProperty("data", AxiomCanvas.encode(canvas.area, canvas.changes));
        return result;
    }

    private static JsonObject biomes(Canvas c, AxiomTool tool, JsonObject cfg) {
        Values.required(cfg, "biome");
        var origins = new LinkedHashSet<BlockPos>();
        boolean vertical = Values.flag(cfg, "fillVertically", false);
        if (tool == AxiomTool.BIOME_PAINTER) {
            for (var pos : c.stroke(cfg)) {
                if (!c.selected(pos)) {
                    continue;
                }

                var base = BiomePatch.origin(pos);
                if (vertical) {
                    for (int y = (c.area.min().getY() + 3) & ~3; y <= c.area.max().getY() - 3; y += 4) {
                        c.cost(1);
                        origins.add(base.atY(y));
                    }
                } else {
                    origins.add(base);
                }
            }
        } else {
            c.each(p -> {
                if (c.selected(p)) {
                    origins.add(BiomePatch.origin(p));
                }
            });
        }

        for (var base : origins) {
            for (var pos : BlockPos.betweenClosed(base, base.offset(3, 3, 3))) {
                if (!c.selected(pos)) {
                    throw new IllegalArgumentException(
                            "Include each targeted 4x4x4 biome cell fully in from/to and selector. First partial cell at "
                                    + base.toShortString());
                }
            }
        }

        var result = new JsonObject();
        result.addProperty("data", BiomePatch.encode(origins));
        return result;
    }
}
