package me.bluefunny.atelier.client.axiom;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;

import com.google.gson.JsonObject;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;

import me.bluefunny.atelier.axiom.AxiomCanvas;
import me.bluefunny.atelier.axiom.AxiomTool;
import me.bluefunny.atelier.axiom.CanvasPages;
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
        var exchange = new Exchange(link, args, tool, overlays, live);
        return exchange.read().whenComplete((value, failure) -> {
            if (failure != null || value.has("error")) {
                exchange.cancel();
            }
        });
    }

    private record Output(int window, String data) {
    }

    private static final class Exchange {
        final ServerLink link;
        final JsonObject args;
        final AxiomTool tool;
        final EditorOverlays overlays;
        final BooleanSupplier live;
        final List<BlockBox> windows;
        final Canvas canvas;
        final List<Output> outputs = new ArrayList<>();
        private UUID id;
        private int next;
        private int sent;

        Exchange(ServerLink link, JsonObject args, AxiomTool tool, EditorOverlays overlays, BooleanSupplier live) {
            this.link = link;
            this.args = args.deepCopy();
            this.tool = tool;
            this.overlays = overlays;
            this.live = live;
            var area = Values.box(args);
            windows = CanvasPages.split(area);
            canvas = new Canvas(area);
        }

        private JsonObject packet() {
            var packet = new JsonObject();
            packet.addProperty("canvas", id.toString());
            packet.add("conversation", args.get("conversation"));
            if (tool.edit()) {
                packet.add("request", args.get("request"));
            }
            return packet;
        }

        private void check() {
            if (!live.getAsBoolean()) {
                throw new IllegalStateException("Session or assignment changed");
            }
        }

        void cancel() {
            if (id != null && (tool.edit() || next < windows.size())) {
                var abandon = packet();
                abandon.addProperty("abandon", true);
                link.call("axiom_scene", abandon);
            }
        }

        CompletableFuture<JsonObject> read() {
            check();
            var request = next == 0 ? args : packet();
            if (next > 0) {
                request.addProperty("partIndex", next);
            }
            return link.call("axiom_scene", request).thenCompose(scene -> {
                if (scene.has("error")) {
                    return CompletableFuture.completedFuture(scene);
                }
                if (id == null) {
                    id = Values.id(scene, "canvas");
                }
                check();
                if (!id.equals(Values.id(scene, "canvas"))
                        || next != Values.integer(scene, "partIndex", -1, 0, windows.size() - 1)
                        || (next + 1 == windows.size()) != Values.flag(scene, "lastPart", false)) {
                    throw new IllegalStateException("Unexpected Axiom scene page");
                }

                canvas.append(windows.get(next++), scene);
                if (next < windows.size()) {
                    return read();
                }
                try {
                    var result = calculate(canvas, tool, args, overlays, windows, outputs);
                    return tool.edit() ? send() : CompletableFuture.completedFuture(result);
                } catch (IllegalArgumentException | IllegalStateException failure) {
                    return CompletableFuture.completedFuture(Values.error(failure.getMessage()));
                }
            });
        }

        private CompletableFuture<JsonObject> send() {
            check();
            var packet = packet();
            var output = outputs.get(sent);
            packet.addProperty("partIndex", sent++);
            packet.addProperty("window", output.window());
            packet.addProperty("data", output.data());
            if (sent == outputs.size()) {
                return link.call("axiom_apply", packet);
            }
            return link.call("axiom_buffer", packet).thenCompose(reply -> {
                if (reply.has("error")) {
                    return CompletableFuture.completedFuture(reply);
                }
                if (!Values.flag(reply, "received", false)) {
                    throw new IllegalStateException("Axiom page was not accepted");
                }
                return send();
            });
        }
    }

    static JsonObject calculate(JsonObject scene, AxiomTool tool, JsonObject args) {
        var canvas = new Canvas(scene);
        var outputs = new ArrayList<Output>();
        var result = calculate(canvas, tool, args, null, List.of(canvas.area), outputs);
        if (tool.edit()) {
            result.addProperty("data", outputs.getFirst().data());
        }
        return result;
    }

    private static JsonObject calculate(Canvas canvas, AxiomTool tool, JsonObject args, EditorOverlays overlays,
            List<BlockBox> windows, List<Output> outputs) {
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

        Set<BlockPos> origins = null;
        switch (tool) {
            case BIOME_PAINTER, SET_BIOME -> origins = biomes(canvas, tool, config);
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

        for (int i = 0; i < windows.size(); i++) {
            var page = windows.get(i);
            if (origins != null) {
                var selected = new LinkedHashSet<BlockPos>();
                for (var pos : BlockPos.betweenClosed(page.min(), page.max())) {
                    if (origins.contains(pos)) {
                        selected.add(pos.immutable());
                    }
                }
                if (!selected.isEmpty()) {
                    outputs.add(new Output(i, BiomePatch.encode(selected)));
                }
            } else {
                var changed = canvas.changed(page);
                if (!changed.isEmpty()) {
                    outputs.add(new Output(i, AxiomCanvas.encode(page, changed)));
                }
            }
        }
        if (outputs.isEmpty()) {
            throw new IllegalArgumentException("Already matches or no selected cells. Nothing submitted.");
        }

        return new JsonObject();
    }

    private static Set<BlockPos> biomes(Canvas c, AxiomTool tool, JsonObject cfg) {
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

        return origins;
    }
}
