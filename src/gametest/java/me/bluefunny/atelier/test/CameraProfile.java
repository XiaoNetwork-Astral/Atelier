package me.bluefunny.atelier.test;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestServerContext;
import net.minecraft.client.InactivityFpsLimit;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import me.bluefunny.atelier.camera.Framing;
import me.bluefunny.atelier.camera.PngImage;
import me.bluefunny.atelier.camera.RasterCamera;
import me.bluefunny.atelier.camera.SurfaceQuality;
import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.camera.WorldMesh;

public final class CameraProfile {
    private static final Logger LOGGER = LoggerFactory.getLogger(CameraProfile.class);
    private static final int CAPTURES = 5;
    private static final int CHOICES = 1000;
    private static final int IMAGES = 5;
    private static final int WARMUP_CHOICES = 40;
    private static final String QUALITY = "auto";
    private static final int PROFILE_HEIGHT_OFFSET = 144;
    private static final BlockBox CITY = BlockBox.of(new BlockPos(0, 64, 0), new BlockPos(47, 87, 47));
    private static final BlockState[] WALLS = {
            Blocks.OAK_PLANKS.defaultBlockState(), Blocks.SPRUCE_PLANKS.defaultBlockState(),
            Blocks.BIRCH_PLANKS.defaultBlockState(), Blocks.ACACIA_PLANKS.defaultBlockState(),
            Blocks.DARK_OAK_PLANKS.defaultBlockState(), Blocks.MANGROVE_PLANKS.defaultBlockState(),
            Blocks.BAMBOO_PLANKS.defaultBlockState(), Blocks.CHERRY_PLANKS.defaultBlockState(),
            Blocks.STONE_BRICKS.defaultBlockState()
    };

    private CameraProfile() {
    }

    public static void run(ClientGameTestContext context, TestServerContext server) {
        run(context);
        int repetitions = Integer.getInteger("atelier.test.profileShots", 0);
        if (repetitions > 0) {
            profileCaptures(context, server, repetitions);
        }
    }

    public static void run(ClientGameTestContext context) {
        Map<BlockPos, BlockState> city = city();
        Framing.Terrain terrain = pos -> {
            BlockState state = city.get(pos);
            return state != null && state.canOcclude() ? 1 : 0;
        };

        context.computeOnClient(client -> WorldMesh.capture(client.level, city));
        WorldMesh mesh = null;
        long[] captureTimes = new long[CAPTURES];
        for (int i = 0; i < CAPTURES; i++) {
            long start = System.nanoTime();
            mesh = context.computeOnClient(client -> WorldMesh.capture(client.level, city));
            captureTimes[i] = System.nanoTime() - start;
        }

        if (mesh == null || mesh.quadCount() == 0) {
            throw new AssertionError("Synthetic city did not produce a mesh");
        }

        mesh.surfaces(CITY);
        long[] faceTimes = new long[CAPTURES];
        List<SurfaceQuality.Face> faces = List.of();
        for (int i = 0; i < faceTimes.length; i++) {
            long start = System.nanoTime();
            faces = mesh.surfaces(CITY);
            faceTimes[i] = System.nanoTime() - start;
        }

        var automatic = new Framing.Options("auto", QUALITY, null, null, 46, 0, 0, 0);
        for (int i = 0; i < WARMUP_CHOICES; i++) {
            chooseAuto(mesh, terrain, automatic);
        }
        long[] autoTimes = new long[CHOICES];
        Framing.Shot autoShot = null;
        for (int i = 0; i < autoTimes.length; i++) {
            long start = System.nanoTime();
            autoShot = chooseAuto(mesh, terrain, automatic);
            autoTimes[i] = System.nanoTime() - start;
            if (autoShot.rays() > 168) {
                throw new AssertionError("Automatic framing exceeded 168 sightline rays");
            }
        }

        if (autoShot == null) {
            throw new AssertionError("Automatic framing exceeded 168 sightline rays");
        }

        var view = autoShot.camera();
        var fixedOptions = new Framing.Options("auto", QUALITY, view.eye(), autoShot.target(), null,
                view.fov(), view.orthoWidth(), view.width(), view.height());
        for (int i = 0; i < WARMUP_CHOICES; i++) {
            chooseFixed(terrain, fixedOptions);
        }

        long[] fixedTimes = new long[CHOICES];
        Framing.Shot fixedShot = null;
        for (int i = 0; i < fixedTimes.length; i++) {
            long start = System.nanoTime();
            fixedShot = chooseFixed(terrain, fixedOptions);
            fixedTimes[i] = System.nanoTime() - start;
        }

        if (fixedShot == null || fixedShot.rays() != 0 || !view.equals(fixedShot.camera())) {
            throw new AssertionError("Fixed framing changed the camera or performed sightline rays");
        }

        boolean oversample = !QUALITY.equals("draft") && (long) view.width() * view.height() <= 1_048_576;
        var paint = oversample ? view.resize(view.width() * 2, view.height() * 2) : view;
        render(mesh, paint, oversample);
        long[] renderTimes = new long[IMAGES];
        BufferedImage[] images = new BufferedImage[IMAGES];
        for (int i = 0; i < IMAGES; i++) {
            long start = System.nanoTime();
            images[i] = render(mesh, paint, oversample);
            renderTimes[i] = System.nanoTime() - start;
        }

        PngImage.encode(images[0]);
        long[] pngTimes = new long[IMAGES];
        byte[][] pngs = new byte[IMAGES][];
        for (int i = 0; i < IMAGES; i++) {
            long start = System.nanoTime();
            pngs[i] = PngImage.encode(images[i]);
            pngTimes[i] = System.nanoTime() - start;
        }

        Path output = Path.of("atelier-city.png").toAbsolutePath();
        try {
            Files.write(output, pngs[0]);
        } catch (IOException e) {
            throw new IllegalStateException("Could not write camera profile image to " + output, e);
        }

        LOGGER.info("CameraProfile blocks={} quads={} sampledFaces={} autoRays={} fixedRays={}",
                city.size(), mesh.quadCount(), faces.size(), autoShot.rays(), fixedShot.rays());
        LOGGER.info("CameraProfile view={}x{} paint={}x{} oversample={} imageBytes={}", view.width(), view.height(),
                paint.width(), paint.height(), oversample, pngs[0].length);
        LOGGER.info("CameraProfile capture={} faces={} autoChoose={} fixedChoose={} render={} png={} output={}",
                summary(captureTimes), summary(faceTimes), summary(autoTimes), summary(fixedTimes),
                summary(renderTimes), summary(pngTimes), output);
    }

    private static void profileCaptures(ClientGameTestContext context, TestServerContext server, int repetitions) {
        var city = city();
        var change = new BlockPos(5, 220, 5);
        server.runOnServer(game -> {
            var level = game.overworld();
            for (var pos : city.keySet()) {
                if (!level.getBlockState(pos.above(PROFILE_HEIGHT_OFFSET)).isAir()) {
                    throw new AssertionError("Camera profile fixture must be empty");
                }
            }

            city.forEach((pos, state) -> level.setBlock(pos.above(PROFILE_HEIGHT_OFFSET), state, 2));
        });
        var session = AtelierClient.session();
        boolean activeProfile = repetitions >= 1000;
        var previousInactivityLimit = context.computeOnClient(client -> client.options.inactivityFpsLimit().get());
        try {
            if (activeProfile) {
                context.runOnClient(client -> client.options.inactivityFpsLimit().set(InactivityFpsLimit.MINIMIZED));
            }

            LOGGER.info("CameraProfile inactivity mode={} (previous={})", activeProfile ? "active" : "unchanged",
                    previousInactivityLimit);
            var descriptor = context.computeOnClient(client -> {
                try {
                    session.connectMcp();
                    return session.descriptor().toAbsolutePath();
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });

            try (var mcp = new StdioClient(context, descriptor)) {
                String automatic = """
                        {"from":[0,208,0],"to":[47,231,47],"view":"auto"}
                        """;
                String fixed = """
                        {"from":[0,208,0],"to":[47,231,47],"options":{"eye":[60,255,-18],
                        "target":[24,220,24],"width":960,"height":720}}
                        """;
                mcp.call("capture", automatic);
                GameMeasurements.baseline(context, "CameraProfile baseline");
                var cold = new Captures(repetitions);
                GameMeasurements.begin("CameraProfile changed scene");
                try {
                    reportProgress(context, "changed scene", 0, repetitions);

                    for (int i = 0; i < repetitions; i++) {
                        var state = (i % 2 == 0 ? Blocks.GOLD_BLOCK : Blocks.LAPIS_BLOCK).defaultBlockState();
                        server.runOnServer(game -> game.overworld().setBlock(change, state, 2));
                        cold.capture(mcp, automatic, i, false);
                        if ((i + 1) % 250 == 0) {
                            reportProgress(context, "changed scene", i + 1, repetitions);
                        }
                    }

                    if (repetitions % 250 != 0) {
                        reportProgress(context, "changed scene", repetitions, repetitions);
                    }
                } finally {
                    GameMeasurements.end();
                }

                cold.report("changed scene");
                mcp.call("capture", fixed);
                var repeat = new Captures(repetitions);
                GameMeasurements.begin("CameraProfile same camera");
                try {
                    reportProgress(context, "same camera", 0, repetitions);
                    for (int i = 0; i < repetitions; i++) {
                        repeat.capture(mcp, fixed, i, true);
                        if ((i + 1) % 250 == 0) {
                            reportProgress(context, "same camera", i + 1, repetitions);
                        }
                    }

                    if (repetitions % 250 != 0) {
                        reportProgress(context, "same camera", repetitions, repetitions);
                    }
                } finally {
                    GameMeasurements.end();
                }

                repeat.report("same camera");
            }
        } finally {
            context.runOnClient(client -> {
                try {
                    session.disconnect();
                } finally {
                    if (activeProfile) {
                        client.options.inactivityFpsLimit().set(previousInactivityLimit);
                    }
                }
            });

            server.runOnServer(game -> {
                var level = game.overworld();
                city.keySet().forEach(
                        pos -> level.setBlock(pos.above(PROFILE_HEIGHT_OFFSET), Blocks.AIR.defaultBlockState(), 2));
                level.setBlock(change, Blocks.AIR.defaultBlockState(), 2);
            });
        }
    }

    private static void reportProgress(ClientGameTestContext context, String label, int completed, int total) {
        context.runOnClient(client -> {
            var tracker = client.getFramerateLimitTracker();
            LOGGER.info("CameraProfile progress [{}] captures={}/{} throttle={} fpsLimit={} iconified={}",
                    label, completed, total, tracker.getThrottleReason(), tracker.getFramerateLimit(),
                    client.getWindow().isIconified());
        });
    }

    private static final class Captures {
        private final Map<String, long[]> times = new LinkedHashMap<>();
        private int requests;
        private int cacheHits;

        Captures(int repetitions) {
            for (var stage : List.of("roundTrip", "readNanos", "decodeNanos", "meshNanos", "framingNanos",
                    "renderNanos", "pngNanos")) {
                times.put(stage, new long[repetitions]);
            }
        }

        void capture(StdioClient mcp, String options, int i, boolean cached) {
            long started = System.nanoTime();
            var response = mcp.call("capture", options);
            times.get("roundTrip")[i] = System.nanoTime() - started;
            var data = response.getAsJsonObject("profile");
            for (var name : times.keySet()) {
                if (!name.equals("roundTrip")) {
                    times.get(name)[i] = data.get(name).getAsLong();
                }
            }

            int sceneReads = data.get("sceneRequests").getAsInt();
            int hits = data.get("cachedImages").getAsInt();
            if (sceneReads < 1 || cached && hits < 1 || !cached && hits != 0) {
                throw new AssertionError("Unexpected scene read or image cache during capture profile: " + data);
            }

            requests += sceneReads;
            cacheHits += hits;
        }

        void report(String label) {
            var summary = new LinkedHashMap<String, String>();
            times.forEach((key, samples) -> summary.put(key, summary(samples)));
            LOGGER.info("CameraProfile end-to-end [{}] captures={} sceneReads={} cachedImages={} latency={}",
                    label, times.get("roundTrip").length, requests, cacheHits, summary);
        }
    }

    private static Map<BlockPos, BlockState> city() {
        Map<BlockPos, BlockState> blocks = new HashMap<>(8192);
        BlockState road = Blocks.GRAY_CONCRETE.defaultBlockState();
        for (int x = 0; x < 48; x++) {
            for (int z = 0; z < 48; z++) {
                if ((x >= 12 && x <= 15) || (x >= 26 && x <= 29)
                        || (z >= 12 && z <= 15) || (z >= 26 && z <= 29)) {
                    put(blocks, x, 64, z, road);
                }
            }
        }

        int house = 0;
        for (int row = 0; row < 3; row++) {
            for (int column = 0; column < 3; column++) {
                addHouse(blocks, 2 + column * 14, 2 + row * 14, WALLS[house++]);
            }
        }

        return blocks;
    }

    private static Framing.Shot chooseAuto(WorldMesh mesh, Framing.Terrain terrain, Framing.Options options) {
        var faces = mesh.surfaces(CITY);
        return new Framing(CITY, CITY, terrain, faces).choose(options);
    }

    private static Framing.Shot chooseFixed(Framing.Terrain terrain, Framing.Options options) {
        return new Framing(CITY, CITY, terrain, List.of()).choose(options);
    }

    private static BufferedImage render(WorldMesh mesh, RasterCamera.View paint, boolean oversample) {
        BufferedImage image = mesh.render(paint);
        return oversample ? RasterCamera.downsample2x(image) : image;
    }

    private static void addHouse(Map<BlockPos, BlockState> blocks, int x, int z, BlockState wall) {
        BlockState foundation = Blocks.STONE_BRICKS.defaultBlockState();
        BlockState floor = Blocks.SPRUCE_PLANKS.defaultBlockState();
        BlockState roof = Blocks.DARK_OAK_SLAB.defaultBlockState();
        BlockState glass = Blocks.GLASS_PANE.defaultBlockState();
        for (int dx = 0; dx < 10; dx++) {
            for (int dz = 0; dz < 10; dz++) {
                put(blocks, x + dx, 64, z + dz, foundation);
                put(blocks, x + dx, 65, z + dz, floor);
                put(blocks, x + dx, 73, z + dz, roof);
                boolean edge = dx == 0 || dx == 9 || dz == 0 || dz == 9;
                if (!edge) {
                    continue;
                }

                for (int y = 66; y <= 72; y++) {
                    boolean doorway = dz == 0 && (dx == 4 || dx == 5) && y <= 67;
                    if (doorway) {
                        continue;
                    }

                    boolean window = (y == 69 || y == 70)
                            && ((dz == 0 || dz == 9) && dx >= 3 && dx <= 6
                                    || (dx == 0 || dx == 9) && dz >= 3 && dz <= 6);
                    put(blocks, x + dx, y, z + dz, window ? glass : wall);
                }
            }
        }
    }

    private static void put(Map<BlockPos, BlockState> blocks, int x, int y, int z, BlockState state) {
        blocks.put(new BlockPos(x, y, z), state);
    }

    private static String summary(long[] samples) {
        long[] sorted = Arrays.copyOf(samples, samples.length);
        Arrays.sort(sorted);
        return String.format(Locale.ROOT, "p50=%.3fms/p95=%.3fms/max=%.3fms", millis(percentile(sorted, 0.50)),
                millis(percentile(sorted, 0.95)), millis(sorted[sorted.length - 1]));
    }

    private static long percentile(long[] sorted, double percentile) {
        int index = Math.min(sorted.length - 1, (int) Math.ceil(sorted.length * percentile) - 1);
        return sorted[index];
    }

    private static double millis(long nanos) {
        return nanos / 1_000_000.0;
    }
}
