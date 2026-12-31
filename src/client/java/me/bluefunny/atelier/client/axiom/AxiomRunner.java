package me.bluefunny.atelier.client.axiom;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;

import com.google.gson.JsonObject;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;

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

    public static CompletableFuture<JsonObject> edit(ServerLink link, JsonObject args, EditorOverlays overlays,
            BooleanSupplier live) {
        return exchange(link, args, true, overlays, live);
    }

    public static CompletableFuture<JsonObject> query(ServerLink link, JsonObject args, EditorOverlays overlays,
            BooleanSupplier live) {
        return exchange(link, args, false, overlays, live);
    }

    private static CompletableFuture<JsonObject> exchange(ServerLink link, JsonObject args, boolean edit,
            EditorOverlays overlays, BooleanSupplier live) {
        var tool = AxiomTool.check(args, edit);
        if (tool.metadataOnly(args)) {
            check(live);
            var request = args.deepCopy();
            return link.call("axiom_scene", request).thenApply(reply -> {
                if (reply.has("error")) {
                    return reply;
                }
                check(live);
                if (!Values.flag(reply, "metadataOnly", false)) {
                    throw new IllegalStateException("Axiom metadata permission was not confirmed");
                }
                return metadata(tool, request, overlays);
            });
        }

        var exchange = new Exchange(link, args, tool, overlays, live);
        return exchange.read().whenComplete((value, failure) -> {
            if (failure != null || value.has("error")) {
                exchange.cancel();
            }
        });
    }

    private static void check(BooleanSupplier live) {
        if (!live.getAsBoolean()) {
            throw new IllegalStateException("Session or assignment changed");
        }
    }

    private static JsonObject config(JsonObject args) {
        return args.has("config") ? args.getAsJsonObject("config") : new JsonObject();
    }

    private static JsonObject metadata(AxiomTool tool, JsonObject args, EditorOverlays overlays) {
        var cfg = config(args);
        if (tool == AxiomTool.RULER) {
            var area = args.has("from") ? Values.box(args) : null;
            return "compass".equals(Values.text(cfg, "mode", "line"))
                    ? Compass.measure(cfg, area)
                    : ToolSelection.ruler(area, cfg);
        }

        if (tool == AxiomTool.MATERIAL_GRADIENT) {
            return MaterialGradient.query(cfg);
        }

        // Session-local operations need no world snapshot.
        return (overlays == null ? new EditorOverlays(url -> false) : overlays).show(null, tool, cfg);
    }

    private record Output(int window, String data) {
    }

    private static final class Exchange {
        final ServerLink link;
        final JsonObject args;
        final AxiomTool tool;
        final EditorOverlays overlays;
        final BooleanSupplier live;
        final BlockBox area;
        final List<BlockBox> windows;
        final List<Output> outputs = new ArrayList<>();
        private Canvas canvas;
        private Consumer<Canvas> pointwise;
        private UUID id;
        private int next;
        private int sent;

        Exchange(ServerLink link, JsonObject args, AxiomTool tool, EditorOverlays overlays, BooleanSupplier live) {
            this.link = link;
            this.args = args.deepCopy();
            this.tool = tool;
            this.overlays = overlays;
            if (tool.edit() && overlays != null && tool != AxiomTool.BIOME_PAINTER && tool != AxiomTool.SET_BIOME
                    && tool != AxiomTool.BUILDER_MIRROR) {
                long revision = overlays.symmetryRevision();
                this.live = () -> live.getAsBoolean() && revision == overlays.symmetryRevision();
                if (overlays.symmetry.active()) {
                    this.args.addProperty("taskSymmetry", true);
                }
            } else {
                this.live = live;
            }
            area = Values.box(args);
            windows = CanvasPages.split(area);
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

        void cancel() {
            if (id != null && (tool.edit() || next < windows.size())) {
                var abandon = packet();
                abandon.addProperty("abandon", true);
                link.call("axiom_scene", abandon);
            }
        }

        CompletableFuture<JsonObject> read() {
            check(live);
            var request = next == 0 ? args : packet();
            if (next > 0) {
                request.addProperty("partIndex", next);
            }
            return link.call("axiom_scene", request).thenCompose(scene -> {
                if (scene.has("error")) {
                    return CompletableFuture.completedFuture(scene);
                }
                boolean first = id == null;
                if (first) {
                    id = Values.id(scene, "canvas");
                }
                check(live);
                if ((!first && !id.equals(Values.id(scene, "canvas")))
                        || next != Values.integer(scene, "partIndex", -1, 0, windows.size() - 1)
                        || (next + 1 == windows.size()) != Values.flag(scene, "lastPart", false)) {
                    throw new IllegalStateException("Unexpected Axiom scene page");
                }

                try {
                    if (first) {
                        if (tool.edit() && !args.has("selector") && !args.has("taskSymmetry")) {
                            pointwise = RegionOperation.pointwise(tool, config(args));
                        }
                        if (pointwise == null) {
                            canvas = new Canvas(area);
                        }
                    }

                    var window = windows.get(next);
                    if (pointwise == null) {
                        canvas.append(window, scene);
                    } else {
                        var page = new Canvas(window);
                        page.append(window, scene);
                        pointwise.accept(page);
                        encode(page, window, next, outputs);
                    }
                    if (++next < windows.size()) {
                        return read();
                    }
                    if (pointwise != null) {
                        requireOutput(outputs);
                        return send();
                    }

                    var result = calculate(canvas, tool, args, overlays, windows, outputs);
                    if (tool.edit()) {
                        var calculation = result.get("calculation");
                        if (calculation == null) {
                            return send();
                        }
                        return send().thenApply(reply -> {
                            if (!reply.has("error")) {
                                reply.add("calculation", calculation);
                            }
                            return reply;
                        });
                    }
                    if (result.has("selector") || tool == AxiomTool.ANALYZE) {
                        result.addProperty("snapshot", id.toString());
                    }
                    return CompletableFuture.completedFuture(result);
                } catch (IllegalArgumentException | IllegalStateException failure) {
                    return CompletableFuture.completedFuture(Values.error(failure.getMessage()));
                }
            });
        }

        private CompletableFuture<JsonObject> send() {
            check(live);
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
        if (tool.metadataOnly(args)) {
            return metadata(tool, args, null);
        }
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
        var config = config(args);
        var selector = args.getAsJsonObject("selector");
        var mask = selector == null ? null : ToolSelection.combine(canvas, selector);
        if (mask != null && !tool.transformsSelection(config)) {
            canvas.filter(mask::contains);
        }

        if (tool == AxiomTool.ANNOTATION || tool == AxiomTool.REBUILD) {
            return (overlays == null ? new EditorOverlays(url -> false) : overlays).show(canvas, tool, config);
        }
        if (tool == AxiomTool.FLOOD_CHECK) {
            return ToolSelection.leakCheck(canvas, config, selector);
        }
        if (!tool.edit()) {
            return ToolSelection.query(canvas, tool, config, mask, args);
        }

        Set<BlockPos> origins = null;
        Predicate<BlockState> destination = null;
        switch (tool) {
            case BIOME_PAINTER, SET_BIOME -> origins = biomes(canvas, tool, config, selector != null);
            case SHAPE, TEXT, MODELLING, PATH -> destination = Geometry.apply(canvas, tool, config);
            case EXTRUDE, BUILDER_EXTRUDE -> FaceExtrusion.apply(canvas, tool, config);
            case MODIFY, BUILDER_MOVE, BUILDER_CLONE, BUILDER_STACK, BUILDER_SMEAR, BUILDER_ERASE, BUILDER_MIRROR,
                    STAMP ->
                Transform.apply(canvas, tool, config);
            case FREEHAND_DRAW, PAINTER, GRADIENT_PAINTER, NOISE_PAINTER, SHATTER, SCRIPT_BRUSH ->
                Paint.apply(canvas, tool, config);
            case ROCK, WELD, MELT, SCULPT_DRAW, ELEVATION, SLOPE, SMOOTH, DISTORT, ROUGHEN, BLEND, FLUID_BALL ->
                Landscape.apply(canvas, tool, config);
            default -> RegionOperation.apply(canvas, tool, config);
        }
        if (Values.flag(args, "taskSymmetry", false)) {
            if (overlays == null || !overlays.symmetry.active()) {
                throw new IllegalStateException("Task symmetry is no longer active");
            }
            overlays.symmetry.expand(canvas, destination);
        }

        for (int i = 0; i < windows.size(); i++) {
            var page = windows.get(i);
            if (origins != null) {
                var selected = new LinkedHashSet<BlockPos>();
                var targets = origins;
                biomeCells(page, pos -> {
                    if (targets.contains(pos)) {
                        selected.add(pos);
                    }
                });
                if (!selected.isEmpty()) {
                    outputs.add(new Output(i, BiomePatch.encode(selected)));
                }
            } else {
                encode(canvas, page, i, outputs);
            }
        }
        var result = new JsonObject();
        var report = canvas.report();
        if (report != null) {
            if (outputs.isEmpty()) {
                throw new IllegalArgumentException("No changes. Nothing submitted. " + report);
            }
            result.add("calculation", report);
        }
        requireOutput(outputs);
        return result;
    }

    private static void encode(Canvas canvas, BlockBox page, int index, List<Output> outputs) {
        var changed = canvas.changed(page);
        if (!changed.isEmpty()) {
            outputs.add(new Output(index, AxiomCanvas.encode(page, changed)));
        }
    }

    private static void requireOutput(List<Output> outputs) {
        if (outputs.isEmpty()) {
            throw new IllegalArgumentException("Already matches or no selected cells. Nothing submitted.");
        }
    }

    private static void biomeCells(BlockBox area, Consumer<BlockPos> visit) {
        var min = BiomePatch.origin(area.min());
        var max = BiomePatch.origin(area.max());
        for (int y = min.getY(); y <= max.getY(); y += 4) {
            for (int z = min.getZ(); z <= max.getZ(); z += 4) {
                for (int x = min.getX(); x <= max.getX(); x += 4) {
                    visit.accept(new BlockPos(x, y, z));
                }
            }
        }
    }

    static Set<BlockPos> biomes(Canvas c, AxiomTool tool, JsonObject cfg, boolean filtered) {
        var requested = Values.required(cfg, "biome");
        String target = requested.indexOf(':') < 0 ? "minecraft:" + requested : requested;
        var origins = new LinkedHashSet<BlockPos>();
        if (tool == AxiomTool.BIOME_PAINTER) {
            for (var pos : c.stroke(cfg).cells()) {
                if (c.selected(pos)) {
                    origins.add(BiomePatch.origin(pos));
                }
            }
        } else if (cfg.has("sourceSelector")) {
            for (var pos : ToolSelection.combine(c, cfg.getAsJsonObject("sourceSelector"))) {
                origins.add(BiomePatch.origin(pos));
            }
        } else if (filtered) {
            c.each(pos -> {
                if (c.selected(pos)) {
                    origins.add(BiomePatch.origin(pos));
                }
            });
        } else {
            biomeCells(c.area, origins::add);
        }

        if (Values.flag(cfg, "fillVertically", false)) {
            var columns = new LinkedHashSet<BlockPos>();
            for (var origin : origins) {
                columns.add(origin.atY(0));
            }
            origins.clear();
            int minY = BiomePatch.origin(c.area.min()).getY();
            int maxY = BiomePatch.origin(c.area.max()).getY();
            for (var column : columns) {
                for (int y = minY; y <= maxY; y += 4) {
                    origins.add(column.atY(y));
                }
            }
        }
        c.cost(origins.size());
        c.report("touchedBiomeCells", origins.size());
        for (var it = origins.iterator(); it.hasNext();) {
            var base = it.next();
            var cell = BiomePatch.cell(base);
            requireBiomeBounds(c.area, cell);
            if (filtered) {
                c.cost(64);
                for (var pos : BlockPos.betweenClosed(cell.min(), cell.max())) {
                    if (!c.selected(pos)) {
                        throw partialBiome(base, "selector");
                    }
                }
            }
            var prior = c.biome(base);
            if (prior == null) {
                throw new IllegalArgumentException("Missing original biome at " + base.toShortString());
            }
            if (prior.equals(target)) {
                it.remove();
            }
        }
        c.report("changedBiomeCells", origins.size());
        c.report("biomeVolume", origins.size() * 64);
        return origins;
    }

    private static void requireBiomeBounds(BlockBox area, BlockBox cell) {
        if (!area.contains(cell.min()) || !area.contains(cell.max())) {
            throw partialBiome(cell.min(), "from/to");
        }
    }

    private static IllegalArgumentException partialBiome(BlockPos base, String boundary) {
        return new IllegalArgumentException(
                "The " + boundary + " cuts the 4x4x4 biome cell at " + base.toShortString() + ". No edit submitted.");
    }
}
