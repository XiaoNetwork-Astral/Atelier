package me.bluefunny.atelier.client.camera;

import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

import me.bluefunny.atelier.camera.Framing;
import me.bluefunny.atelier.camera.Orientation;
import me.bluefunny.atelier.camera.PngImage;
import me.bluefunny.atelier.camera.RasterCamera;
import me.bluefunny.atelier.camera.ScenePlan;
import me.bluefunny.atelier.camera.SurfaceQuality;
import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.ServerLink;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.survey.SceneData;

public final class PictureTools {
    private final ServerLink link;
    private Snapshot last;

    public PictureTools(ServerLink link) {
        if (link == null) {
            throw new IllegalArgumentException("Server link is required");
        }
        this.link = link;
    }

    public void clear() {
        last = null;
    }

    public CompletableFuture<JsonObject> capture(JsonObject args) {
        return capture(args, null);
    }

    public CompletableFuture<JsonObject> capture(JsonObject args, String version) {
        var client = Minecraft.getInstance();
        if (!client.isSameThread() || AtelierClient.workLevel() == null) {
            throw new IllegalStateException("Capture requires a world on the client thread");
        }
        if (args.has("camera")) {
            if (args.has("save")) {
                throw new IllegalArgumentException("Choose camera to reshoot or save to record a new view.");
            }

            var query = new JsonObject();
            query.addProperty("kind", "camera");
            query.addProperty("op", "get");
            query.addProperty("name", Values.required(args, "camera"));
            identifyCamera(args, query);
            return link.call("atelier_project", query).thenCompose(entry -> {
                checkCamera(entry);
                if (!entry.has("data")) {
                    throw new IllegalArgumentException("The named camera is not available in this project");
                }

                return frame(entry.getAsJsonObject("data"), version).thenApply(RenderedShot::response);
            });
        }
        var world = AtelierClient.workLevel();
        var shot = captureNew(args, version);
        if (!args.has("save")) {
            return shot.thenApply(RenderedShot::response);
        }

        String name = Values.required(args, "save");
        return shot.thenComposeAsync(result -> {
            if (!AtelierClient.inWorkLevel(world)) {
                throw new IllegalStateException("World changed before saving the camera");
            }

            var info = result.info();
            var view = new JsonObject();
            for (var key : List.of("from", "to", "regions", "anchors", "focus", "eye", "target", "rotation", "fov",
                    "orthoWidth", "width", "height", "quality")) {
                if (info.has(key)) {
                    view.add(key, info.get(key));
                }
            }

            var record = new JsonObject();
            record.addProperty("op", "put");
            record.addProperty("kind", "camera");
            record.addProperty("name", name);
            record.add("data", view);
            record.add("area", Values.box(Values.box(info)));
            identifyCamera(args, record);
            return link.call("atelier_project", record).thenApply(saved -> {
                checkCamera(saved);
                info.addProperty("saved", name);
                return result.response();
            });
        }, client);
    }

    private static void identifyCamera(JsonObject args, JsonObject query) {
        if (args.has("region")) {
            query.add("region", args.get("region"));
        }
        if (args.has("cameraSource")) {
            query.addProperty("source", Values.required(args, "cameraSource"));
        }
    }

    private static void checkCamera(JsonObject result) {
        if (result.has("error")) {
            throw new IllegalStateException("Camera request failed: " + Values.required(result, "error"));
        }
    }

    private CompletableFuture<RenderedShot> captureNew(JsonObject args, String version) {
        if (args.has("regions") && (args.has("action") || args.has("from") || args.has("to"))) {
            throw new IllegalArgumentException("Use regions on their own, or provide an action or from/to");
        }
        if (args.has("action") && !args.has("from")) {
            var level = AtelierClient.workLevel();
            var query = new JsonObject();
            query.addProperty("op", "status");
            query.addProperty("action", Values.required(args, "action"));
            return link.call("atelier_action", query).thenCompose(action -> {
                requireWorld(level);
                if (!action.has("bounds")) {
                    throw new IllegalArgumentException("Action has no visible bounds. Provide from and to.");
                }

                var target = Values.box(action.getAsJsonObject("bounds"));
                var options = args.deepCopy();
                var scene = context(target);
                options.add("from", Values.point(scene.min()));
                options.add("to", Values.point(scene.max()));
                if (!options.has("focus")) {
                    options.add("focus", Values.box(target));
                }

                if (!ScenePlan.fits(scene)) {
                    return actionAnchors(level, query, action).thenCompose(anchors -> {
                        requireWorld(level);
                        options.add("anchors", anchors);
                        return frame(options, version);
                    });
                }

                return frame(options, version);
            });
        }
        return frame(args, version);
    }

    private CompletableFuture<JsonArray> actionAnchors(ClientLevel level, JsonObject query, JsonObject action) {
        var points = new JsonArray();
        for (var key : List.of("lastChanged", "cursor")) {
            if (action.has(key)) {
                points.add(action.get(key));
            }
        }

        boolean preview = "preview".equals(Values.text(action, "phase", ""));
        int count = Values.integer(action, preview ? "planned" : "changed", 0, 0, Integer.MAX_VALUE);
        String list = preview ? "proposed" : "changes";
        var result = CompletableFuture.completedFuture(points);
        // Receipt coordinates guide sampling. The scene read supplies the rendered states.
        for (int offset : new LinkedHashSet<>(List.of(0, count / 3, count * 2 / 3))) {
            if (count <= 0) {
                break;
            }
            var detail = query.deepCopy();
            detail.addProperty("op", "details");
            detail.addProperty("offset", offset);
            detail.addProperty("limit", 1);
            result = result.thenCompose(current -> {
                requireWorld(level);
                return link.call("atelier_action", detail).thenApply(reply -> {
                    if (reply.has(list) && !reply.getAsJsonArray(list).isEmpty()) {
                        current.add(reply.getAsJsonArray(list).get(0).getAsJsonObject().get("at"));
                    }

                    return current;
                });
            });
        }
        return result;
    }

    private static BlockBox context(BlockBox subject) {
        var level = AtelierClient.workLevel();
        validateBounds(level, subject);
        var border = level.getWorldBorder();
        BlockBox outer = subject;
        for (int padding = 6; padding > 0; padding--) {
            var min = subject.min();
            var max = subject.max();
            // A thin deck or roof needs more context underneath than above it.
            var area = BlockBox.of(
                    new BlockPos(Math.max((int) Math.ceil(border.getMinX()), min.getX() - padding),
                            Math.max(level.getMinY(), min.getY() - 3 * padding),
                            Math.max((int) Math.ceil(border.getMinZ()), min.getZ() - padding)),
                    new BlockPos(Math.min((int) Math.ceil(border.getMaxX()) - 1, max.getX() + padding),
                            Math.min(level.getMaxY(), max.getY() + padding),
                            Math.min((int) Math.ceil(border.getMaxZ()) - 1, max.getZ() + padding)));
            if (padding == 6) {
                outer = area;
            }

            if (ScenePlan.fits(area)) {
                return area;
            }
        }
        return ScenePlan.fits(subject) ? subject : outer;
    }

    private CompletableFuture<RenderedShot> frame(JsonObject args, String version) {
        var minecraft = Minecraft.getInstance();
        var level = AtelierClient.workLevel();
        var regions = regions(args);
        regions.forEach(region -> validateBounds(level, region));
        var area = ScenePlan.enclosing(regions);
        var focus = args.has("focus") ? Values.box(args.getAsJsonObject("focus")) : area;
        var view = Values.text(args, "view", "auto");
        if (view.equals("auto") && (regions.size() > 1 || !ScenePlan.fits(area))) {
            view = "overview";
        }

        var quality = Values.text(args, "quality", view.equals("detail") ? "detail" : "auto");
        double ortho = number(args, "orthoWidth", 0);
        if (args.has("orthoWidth") && ortho <= 0) {
            throw new IllegalArgumentException("orthoWidth must be positive");
        }

        var options = new Framing.Options(view, quality, vector(args, "eye"), vector(args, "target"),
                rotation(args), number(args, "fov", 46), ortho,
                args.has("width") ? Values.integer(args, "width", 0, 1, 2048) : 0,
                args.has("height") ? Values.integer(args, "height", 0, 1, 2048) : 0);
        if (!area.contains(focus.min()) || !area.contains(focus.max())) {
            throw new IllegalArgumentException("Keep the focus inside the surveyed volume");
        }

        var anchors = new ArrayList<BlockPos>();
        if (args.has("anchors")) {
            args.getAsJsonArray("anchors").forEach(pos -> anchors.add(Values.point(pos, "anchors")));
        }
        var plan = ScenePlan.tiles(regions, focus, anchors, true);
        var timings = ShotTimings.start();
        return readTiles(level, plan, timings, version).thenComposeAsync(packets -> {
            if (packets.size() == 1 && SceneData.REPLY_TOO_LARGE.equals(Values.text(packets.getFirst(), "error", ""))) {
                return readTiles(level, ScenePlan.tiles(regions, focus, anchors, false), timings, version);
            }

            return CompletableFuture.completedFuture(packets);
        }, minecraft).thenComposeAsync(packets -> {
            requireWorld(level);
            timings.sceneReadDone();
            var info = Values.box(area);
            info.addProperty("source", version == null ? "world" : "design");
            info.add("focus", Values.box(focus));
            info.addProperty("quality", quality);
            if (args.has("regions")) {
                info.add("regions", args.getAsJsonArray("regions").deepCopy());
            }

            if (!anchors.isEmpty()) {
                info.add("anchors", args.getAsJsonArray("anchors").deepCopy());
            }
            if (args.has("rotation")) {
                info.add("rotation", args.get("rotation").deepCopy());
            }

            info.addProperty("rendering",
                    "Baked block models and textures, approximate light and fluids. Entities, block entity renderers" +
                            " and geometry outside the scene are excluded. Hatched ground marks unsurveyed tiles" +
                            " and chunks with missing cells.");
            // Always read the server first. Reuse only an identical snapshot with the same loaded resources.
            var model = minecraft.getModelManager().getBlockStateModelSet().get(Blocks.STONE.defaultBlockState());
            if (last != null && last.level == level && last.model == model && last.scene.bounds.equals(area)
                    && last.scene.packets.equals(packets)) {
                return CompletableFuture.completedFuture(new Capture(last, info, timings));
            }

            return CompletableFuture.supplyAsync(() -> {
                long started = timings.now();
                var scene = SceneTiles.decode(area, packets);
                timings.decode = timings.elapsed(started);
                return scene;
            }).thenApplyAsync(scene -> {
                requireWorld(level);
                var currentModel = minecraft.getModelManager().getBlockStateModelSet()
                        .get(Blocks.STONE.defaultBlockState());
                long started = timings.now();
                last = new Snapshot(level, currentModel, scene,
                        WorldMesh.captureSnapshot(level, scene.blocks, scene.unavailable));
                timings.mesh += timings.elapsed(started);
                return new Capture(last, info, timings);
            }, minecraft);
        }, minecraft).thenApplyAsync(capture -> render(capture, area, focus, options)).thenApplyAsync(result -> {
            requireWorld(level);
            return result;
        }, minecraft);
    }

    private CompletableFuture<List<JsonObject>> readTiles(ClientLevel level, List<BlockBox> tiles,
            ShotTimings timings, String version) {
        var result = CompletableFuture.<List<JsonObject>>completedFuture(new ArrayList<>());
        for (var tile : tiles) {
            result = result.thenComposeAsync(packets -> {
                requireWorld(level);
                timings.sceneRequests++;
                var query = Values.box(tile);
                if (version != null) {
                    query.addProperty("review", version);
                }

                return link.call("scene", query).thenApply(packet -> {
                    if (!packet.has("ok") || !packet.get("ok").getAsBoolean()) {
                        var reason = Values.text(packet, "error", "Scene unavailable");
                        if (tiles.size() != 1 || !SceneData.REPLY_TOO_LARGE.equals(reason)) {
                            throw new IllegalStateException(reason);
                        }
                    } else if (!tile.equals(Values.box(packet))) {
                        throw new IllegalArgumentException("Server returned a different scene range");
                    }

                    packets.add(packet);
                    return packets;
                });
            }, Minecraft.getInstance());
        }

        return result;
    }

    private static List<BlockBox> regions(JsonObject args) {
        if (!args.has("regions")) {
            return List.of(range(args));
        }
        if (!args.get("regions").isJsonArray()) {
            throw new IllegalArgumentException("Expected a list of regions with from and to");
        }

        var list = args.getAsJsonArray("regions");
        if (list.isEmpty() || list.size() > ScenePlan.MAX_REGIONS) {
            throw new IllegalArgumentException("Provide from one to " + ScenePlan.MAX_REGIONS + " regions");
        }
        var result = new ArrayList<BlockBox>();
        for (var entry : list) {
            if (!entry.isJsonObject()) {
                throw new IllegalArgumentException("Expected a region with from and to");
            }

            result.add(range(entry.getAsJsonObject()));
        }
        return result;
    }

    private static BlockBox range(JsonObject args) {
        if (!args.has("from") || !args.has("to")) {
            throw new IllegalArgumentException("Provide an action id or both from and to");
        }
        return Values.box(args);
    }

    private static void validateBounds(ClientLevel level, BlockBox box) {
        requireWorld(level);
        var border = level.getWorldBorder();
        if (!border.isWithinBounds(box.min()) || !border.isWithinBounds(box.max())
                || box.min().getY() < level.getMinY() || box.max().getY() > level.getMaxY()) {
            throw new IllegalArgumentException("Scene range exceeds the world coordinate limits");
        }
    }

    private static void requireWorld(ClientLevel level) {
        if (level == null || !AtelierClient.inWorkLevel(level)) {
            throw new IllegalStateException("World changed before capture");
        }
    }

    private static RenderedShot render(Capture capture, BlockBox scene, BlockBox focus, Framing.Options options) {
        long started = capture.timings.now();
        var faces = (options.eye() == null && options.rotation() == null
                || options.width() == 0 && options.height() == 0 && !options.quality().equals("draft"))
                        ? capture.scene.mesh.surfaces(focus)
                        : List.<SurfaceQuality.Face>of();
        var shot = new Framing(scene, focus, capture.scene.scene, faces).choose(options);
        capture.timings.framing += capture.timings.elapsed(started);
        var info = capture.info;
        capture.scene.scene.describe(info);
        var image = renderImage(capture, shot, info, options.quality());
        JsonObject detailImage = null;
        if (shot.detail() < 18 && options.eye() == null && options.rotation() == null && options.width() == 0
                && options.height() == 0
                && options.quality().equals("auto") && !options.view().equals("plan")) {
            var box = detailBox(focus, capture.scene.scene.blocks);
            if (box != null && !box.equals(focus)) {
                var inset = Values.box(box);
                var zoom = new Framing.Options("detail", "detail", null, null, 46, 0, 0, 0);
                started = capture.timings.now();

                var local = new Framing(scene, box, capture.scene.scene, capture.scene.mesh.surfaces(box)).choose(zoom);
                capture.timings.framing += capture.timings.elapsed(started);
                detailImage = renderImage(capture, local, inset, "detail");
                info.add("detail", inset);
            }
        }

        capture.timings.describe(info);
        return new RenderedShot(info, image, detailImage);
    }

    private static BlockBox detailBox(BlockBox focus, Map<BlockPos, BlockState> blocks) {
        var center = focus.aabb().getCenter();
        BlockPos nearest = null;
        double distance = Double.POSITIVE_INFINITY;
        for (var pos : blocks.keySet()) {
            if (!focus.contains(pos)) {
                continue;
            }

            double d = pos.distToCenterSqr(center);
            if (d < distance || d == distance && pos.compareTo(nearest) < 0) {
                nearest = pos;
                distance = d;
            }
        }

        if (nearest == null) {
            return null;
        }
        var min = focus.min();
        var max = focus.max();
        return BlockBox.of(new BlockPos(Math.max(min.getX(), nearest.getX() - 5),
                Math.max(min.getY(), nearest.getY() - 5), Math.max(min.getZ(), nearest.getZ() - 5)),
                new BlockPos(Math.min(max.getX(), nearest.getX() + 5),
                        Math.min(max.getY(), nearest.getY() + 5), Math.min(max.getZ(), nearest.getZ() + 5)));
    }

    private static JsonObject renderImage(Capture capture, Framing.Shot shot, JsonObject info, String quality) {
        var view = shot.camera();
        boolean oversample = !quality.equals("draft") && (long) view.width() * view.height() <= 1_048_576;
        info.add("eye", vector(view.eye().x, view.eye().y, view.eye().z));
        if (!info.has("rotation")) {
            info.add("target", vector(shot.target().x, shot.target().y, shot.target().z));
        }

        if (view.orthoWidth() > 0) {
            info.addProperty("orthoWidth", view.orthoWidth());
        } else {
            info.addProperty("fov", view.fov());
        }

        info.addProperty("width", view.width());
        info.addProperty("height", view.height());
        info.addProperty("samplesPerPixel", oversample ? 4 : 1);
        info.addProperty("farPixelsPerBlock", Math.round(shot.pixelsPerBlock() * 10) / 10.0);
        info.addProperty("visibleFaceSamples", shot.surfaces().seen());
        if (shot.surfaces().seen() > 0) {
            info.addProperty("facePixelsPerBlockP25", Math.round(shot.surfaces().density() * 10) / 10.0);
        }

        if (shot.candidates() > 0) {
            info.addProperty("estimatedVisible", Math.round(shot.visible() * 1000) / 1000.0);
            info.addProperty("unknownSightlines", Math.round(shot.unknown() * 1000) / 1000.0);
        }
        info.addProperty("candidates", shot.candidates());
        info.addProperty("rays", shot.rays());
        info.addProperty("clipped", shot.clipped());
        var image = new JsonObject();
        image.addProperty("type", "image");
        image.addProperty("data", capture.scene.image(view, oversample, capture.timings));
        image.addProperty("mimeType", "image/png");
        return image;
    }

    private static String encode(WorldMesh mesh, RasterCamera.View view, boolean oversample, ShotTimings timings) {
        long started = timings.now();
        var paint = oversample ? view.resize(view.width() * 2, view.height() * 2) : view;
        var frame = mesh.render(paint);
        if (oversample) {
            frame = RasterCamera.downsample2x(frame);
        }

        timings.render += timings.elapsed(started);
        started = timings.now();
        var data = Base64.getEncoder().encodeToString(PngImage.encode(frame));
        timings.png += timings.elapsed(started);
        return data;
    }

    private static Orientation rotation(JsonObject args) {
        if (args.has("target") && args.has("rotation")) {
            throw new IllegalArgumentException("Choose a target or a rotation");
        }
        var angles = vector(args, "rotation");
        return angles == null ? null : Orientation.minecraft(angles.x, angles.y, angles.z);
    }

    private static JsonArray vector(double x, double y, double z) {
        var result = new JsonArray();
        result.add(x);
        result.add(y);
        result.add(z);
        return result;
    }

    private static Vec3 vector(JsonObject args, String key) {
        var value = args.get(key);
        if (value == null) {
            return null;
        }

        if (!value.isJsonArray() || value.getAsJsonArray().size() != 3) {
            throw new IllegalArgumentException("Expected " + key + " as [x,y,z]");
        }
        var array = value.getAsJsonArray();
        var point = new Vec3(number(array.get(0), key), number(array.get(1), key), number(array.get(2), key));
        if (Math.max(Math.abs(point.x), Math.max(Math.abs(point.y), Math.abs(point.z))) > 30000000) {
            throw new IllegalArgumentException(key + " coordinate exceeds world limits");
        }

        return point;
    }

    private static double number(JsonObject args, String key, double fallback) {
        return args.has(key) ? number(args.get(key), key) : fallback;
    }

    private static double number(JsonElement value, String key) {
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) {
            throw new IllegalArgumentException("Expected a number for " + key);
        }
        double result = value.getAsDouble();
        if (!Double.isFinite(result)) {
            throw new IllegalArgumentException("Expected a finite number for " + key);
        }

        return result;
    }

    private record Capture(Snapshot scene, JsonObject info, ShotTimings timings) {
    }

    private record RenderedShot(JsonObject info, JsonObject image, JsonObject detailImage) {
        JsonObject response() {
            var content = new JsonArray(detailImage == null ? 2 : 3);
            var text = new JsonObject();
            text.addProperty("type", "text");
            text.addProperty("text", info.toString());
            content.add(text);
            content.add(image);
            if (detailImage != null) {
                content.add(detailImage);
            }

            var result = new JsonObject();
            result.add("content", content);
            return result;
        }
    }

    private static final class Snapshot {
        private final ClientLevel level;
        private final Object model;
        private final SceneTiles scene;
        private final WorldMesh mesh;
        private final Map<ImageKey, String> images = new LinkedHashMap<>();

        Snapshot(ClientLevel level, Object model, SceneTiles scene, WorldMesh mesh) {
            this.level = level;
            this.model = model;
            this.scene = scene;
            this.mesh = mesh;
        }

        synchronized String image(RasterCamera.View camera, boolean oversample, ShotTimings timings) {
            var key = new ImageKey(camera, oversample);
            var png = images.get(key);
            if (png != null) {
                timings.cachedImages++;
                return png;
            }

            png = encode(mesh, camera, oversample, timings);
            if (images.size() == 2) {
                images.remove(images.keySet().iterator().next());
            }
            images.put(key, png);
            return png;
        }
    }

    private record ImageKey(RasterCamera.View camera, boolean oversample) {
    }

    private static final class ShotTimings {
        private static final boolean ENABLED = Integer.getInteger("atelier.test.profileShots", 0) > 0;
        private final long start = now();
        private long read;
        private long decode;
        private long mesh;
        private long framing;
        private long render;
        private long png;
        private int sceneRequests;
        private int cachedImages;

        static ShotTimings start() {
            return new ShotTimings();
        }

        long now() {
            return ENABLED ? System.nanoTime() : 0;
        }

        long elapsed(long started) {
            return now() - started;
        }

        void sceneReadDone() {
            read = elapsed(start);
        }

        void describe(JsonObject info) {
            if (ENABLED) {
                var data = new JsonObject();
                data.addProperty("readNanos", read);
                data.addProperty("decodeNanos", decode);
                data.addProperty("meshNanos", mesh);
                data.addProperty("framingNanos", framing);
                data.addProperty("renderNanos", render);
                data.addProperty("pngNanos", png);
                data.addProperty("sceneRequests", sceneRequests);
                data.addProperty("cachedImages", cachedImages);
                info.add("profile", data);
            }
        }
    }
}
