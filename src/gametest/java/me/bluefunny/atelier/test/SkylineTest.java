package me.bluefunny.atelier.test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Base64;

import javax.imageio.ImageIO;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestServerContext;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import me.bluefunny.atelier.camera.ScenePlan;
import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.HistoryProbe;
import me.bluefunny.atelier.protocol.Values;

/** End-to-end geometry and saved-view checks in an isolated empty region. */
final class SkylineTest {
    private static final Logger LOGGER = LoggerFactory.getLogger(SkylineTest.class);
    private static final BlockBox AREA = BlockBox.of(new BlockPos(-10, 176, -10), new BlockPos(28, 205, 28));
    private static final BlockBox OBLIQUE_DOME_AREA = BlockBox.of(new BlockPos(-8, 176, -9), new BlockPos(12, 195, 9));
    private static final double DOME_TOLERANCE = 1.25;
    private static final int DOME_SHELL = 2;
    private static final String CAMERA = "skyline_test";
    private static final BlockPos FIRST_DISTRICT = new BlockPos(-31, 177, -31);
    private static final BlockPos LAST_DISTRICT = new BlockPos(34, 215, 34);

    private SkylineTest() {
    }

    static void run(ClientGameTestContext context, TestServerContext server, StdioClient mcp) {
        server.runOnServer(game -> {
            for (var pos : AREA) {
                require(game.overworld().getBlockState(pos).isAir(), "Skyline fixture must be empty: " + pos);
            }
        });
        DesignTest.claimArea(context, mcp, new BlockPos(-31, 176, -31), LAST_DISTRICT);

        try {
            checkObliqueDome(context, server, mcp);
            build(context, mcp, """
                    {"parts":[{"shape":"revolve","block":"quartz_block","center":[16,180,16],
                     "points":[[24,180,16],[24,186,16],[16,192,16]],"shell":2}],"options":{"pace":2048}}
                    """);
            checkDome(server);
            build(context, mcp, """
                    {"parts":[{"from":[-2,178,18],"to":[2,196,22],"block":"gold_block"}],
                     "options":{"pace":2048}}
                    """);
            server.runOnServer(game -> prepareScene(game.overworld()));
            var before = mcp.raw("capture", """
                    {"from":[-8,176,-8],"to":[8,205,24],"save":"skyline_test",
                     "options":{"focus":{"from":[-2,177,18],"to":[2,202,22]},
                     "eye":[0.5,190,-10],"target":[0.5,190,20.5],"fov":56,"width":800,"height":600}}
                    """);
            var beforeInfo = StdioClient.read(before, 0);
            byte[] first = image(before);
            save(context, "atelier-skyline-before.png", first);
            int visibleBefore = goldPixels(first);
            require(visibleBefore > 100, "Clock tower is not visibly rendered: " + visibleBefore);
            require(!camera(mcp).has("review"), "A newly saved camera should not need review");

            // A natural state change inside the scene, below the sightlines to the tower.
            server.runOnServer(game -> game.overworld().setBlock(new BlockPos(-5, 176, 8),
                    Blocks.DIRT.defaultBlockState(), 2));
            build(context, mcp, """
                    {"parts":[{"from":[26,176,26],"block":"stone"},{"from":[6,188,8],"block":"stone"}],
                     "options":{"pace":2048}}
                    """);
            var unrelated = camera(mcp);
            require(!unrelated.has("review"), "Unrelated edit incorrectly flagged the saved view: " + unrelated);
            for (String state : new String[]{"open", "done", "cancelled"}) {
                mcp.call("project", """
                        {"op":"put","kind":"task","name":"roof-%s","state":"%s","area":{"from":[0,190,5]}}
                        """.formatted(state, state));
            }
            var roof = build(context, mcp, roofRequest());
            server.runOnServer(game -> {
                var level = game.overworld();
                require(level.getBlockState(new BlockPos(0, 201, 20)).is(Blocks.DEEPSLATE_BRICKS),
                        "Tower spire is missing");

                for (int z = 2; z <= 10; z++) {
                    int y = (int) Math.floor(190 + 11 * (z + 10) / 30.5);
                    require(level.getBlockState(new BlockPos(0, y, z)).isAir(),
                            "Roof obstructs the sightline to the tower spire");
                }
            });
            var flagged = camera(mcp);
            require(flagged.has("review") && flagged.get("review").getAsString().equals(roof),
                    "View was not marked for the overlapping roof: " + flagged);

            for (String state : new String[]{"open", "done", "cancelled"}) {
                var task = mcp.call("project", """
                        {"op":"get","kind":"task","name":"roof-%s"}
                        """.formatted(state));
                require(state.equals("open")
                        ? task.has("review") && task.get("review").getAsString().equals(roof)
                        : !task.has("review"), "Unexpected review state for roof-" + state + ": " + task);
            }

            var after = mcp.raw("capture", "{\"camera\":\"" + CAMERA + "\"}");
            var afterInfo = StdioClient.read(after, 0);
            for (String key : new String[]{"from", "to", "focus", "eye", "target", "fov", "width", "height"}) {
                require(beforeInfo.get(key).equals(afterInfo.get(key)), "Saved camera changed " + key);
            }

            byte[] second = image(after);
            save(context, "atelier-skyline-after.png", second);
            int visibleAfter = goldPixels(second);
            LOGGER.info("Skyline gold pixels before={}, after={}, remaining={}%, obscured={}%", visibleBefore,
                    visibleAfter, 100.0 * visibleAfter / visibleBefore,
                    100.0 * (visibleBefore - visibleAfter) / visibleBefore);
            require(visibleAfter >= visibleBefore * 0.25 && visibleAfter <= visibleBefore * 0.55,
                    "Roof must obscure 45% to 75% of the gold tower: " + visibleBefore + " -> " + visibleAfter);
            require(flagged.equals(camera(mcp)), "A normal recapture must leave the review available");
            acknowledgeCamera(mcp, CAMERA, flagged);
            mcp.call("action", "{\"op\":\"stop\",\"action\":\"" + roof + "\"}");
            require(!camera(mcp).has("review"), "Stopping a finished action flagged an already reviewed change");
            verifyOtherProject(context, mcp, flagged);
            verifyOverview(context, mcp);
        } finally {
            server.runOnServer(game -> {
                for (var pos : AREA) {
                    if (!game.overworld().getBlockState(pos).isAir()) {
                        game.overworld().setBlock(pos, Blocks.AIR.defaultBlockState(), 2);
                    }
                }

                game.overworld().setBlock(FIRST_DISTRICT, Blocks.AIR.defaultBlockState(), 2);
                game.overworld().setBlock(LAST_DISTRICT, Blocks.AIR.defaultBlockState(), 2);
            });
        }
    }

    private static void verifyOtherProject(ClientGameTestContext context, StdioClient mcp, JsonObject savedCamera) {
        String name = "external_skyline";
        var copy = new JsonObject();
        copy.addProperty("op", "put");
        copy.addProperty("kind", "camera");
        copy.addProperty("name", name);
        copy.add("area", savedCamera.get("area"));
        copy.add("data", savedCamera.get("data"));
        mcp.call("project", copy.toString());

        var anchors = AtelierClient.session().anchors();
        context.waitFor(c -> !anchors.hasLocks(), 180);
        int other = context.computeOnClient(c -> {
            require(anchors.add(new BlockPos(55, 188, 7)) && anchors.extend(new BlockPos(58, 192, 10)),
                    "Could not create the independent area");
            return anchors.lastId();
        });
        var separate = mcp.raw("project", """
                {"op":"get","kind":"camera","name":"%s","region":%d}
                """.formatted(name, other));
        require(separate.has("isError"), "A disjoint selection inherited the tower view: " + separate);
        context.runOnClient(c -> {
            anchors.remove(anchors.managed().indexOf(anchors.find(other)));
            require(anchors.find(other) == null, "The independent area could not be removed");
        });
        SiteAuditTest.manualEdit(context, new BlockPos(5, 189, 8), Blocks.STONE);
        var unrelated = camera(mcp, name);
        require(!unrelated.has("review"), "An external off-axis block flagged the view: " + unrelated);

        SiteAuditTest.manualEdit(context, new BlockPos(0, 193, 7), Blocks.STONE);
        var resumed = mcp.call("project", "{\"op\":\"resume\"}");
        require(resumed.has("review") && resumed.getAsJsonArray("review").asList().stream()
                .anyMatch(entry -> entry.getAsJsonObject().get("name").getAsString().equals(name)),
                "Returning to the saved project did not surface the possible obstruction: " + resumed);
        var affected = camera(mcp, name);
        require(affected.has("review") && affected.get("review").getAsString().equals("site changed"),
                "An external block on the sightline was not flagged: " + affected);
        acknowledgeCamera(mcp, name, affected);

        SiteAuditTest.manualEdit(context, new BlockPos(0, 193, 7), Blocks.DEEPSLATE);
        require(camera(mcp, name).has("review"), "A new sightline change after acknowledgment must flag the camera");
    }

    private static void acknowledgeCamera(StdioClient mcp, String name, JsonObject affected) {
        var acknowledgment = mcp.call("project", """
                {"op":"ack","kind":"camera","name":"%s"}
                """.formatted(name));
        require(acknowledgment.get("acknowledged").getAsBoolean() && !acknowledgment.has("data"),
                "Acknowledgment should confirm by name without repeating the camera data: " + acknowledgment);
        var expected = affected.deepCopy();
        expected.remove("review");
        require(expected.equals(camera(mcp, name)), "Acknowledgment changed saved fields or left a pending review");
    }

    private static void verifyOverview(ClientGameTestContext context, StdioClient mcp) {
        var districts = mcp.raw("capture", """
                {"view":"plan","save":"districts_test","options":{"quality":"draft","width":512,"height":384,
                "regions":[{"from":[-3,176,17],"to":[3,203,23]},{"from":[8,176,8],"to":[24,194,24]}]}}
                """);
        byte[] overview = image(districts);
        var result = StdioClient.read(districts, 0);
        require(result.getAsJsonArray("sampledRegions").size() == 2, "Both districts must be in one frame");
        require(result.get("blocksPerSample").getAsInt() == 1, "Surveyed districts must retain block resolution");
        require(result.get("unsurveyed").getAsLong() > 0 && result.get("unknown").getAsLong() > 0,
                "The space between districts must stay unknown");

        try {
            var png = ImageIO.read(new ByteArrayInputStream(overview));
            require(png.getWidth() == 512 && png.getHeight() == 384, "Overview must honor image dimensions");
            boolean hatched = false;
            for (int y = 0; y < png.getHeight() && !hatched; y++) {
                for (int x = 0; x < png.getWidth(); x++) {
                    int pixel = png.getRGB(x, y);
                    if (pixel == 0xff494155 || pixel == 0xff716782) {
                        hatched = true;
                        break;
                    }
                }
            }

            require(hatched, "Unsampled space must be distinguishable in the overview PNG");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        var fixed = mcp.raw("capture", "{\"camera\":\"districts_test\"}");
        require(Arrays.equals(overview, image(fixed)), "Saved overview lost its regions or camera");
        save(context, "atelier-skyline-districts.png", overview);

        String action = build(context, mcp, """
                {"parts":[{"from":[-31,177,-31],"block":"gold_block"},
                {"from":[34,215,34],"block":"lapis_block"}],"options":{"pace":64}}
                """);
        var shot = mcp.raw("capture", "{\"action\":\"" + action + "\",\"options\":{\"quality\":\"draft\"}}");
        image(shot);
        var coverage = StdioClient.read(shot, 0);
        require(!ScenePlan.fits(Values.box(coverage)), "Sparse action fixture must exceed one scene packet");
        require(coverage.get("unsurveyed").getAsLong() > 0, "Sparse action must disclose gaps");
        for (var target : new BlockPos[]{FIRST_DISTRICT, LAST_DISTRICT}) {
            boolean found = false;

            for (var region : coverage.getAsJsonArray("sampledRegions")) {
                if (Values.box(region.getAsJsonObject()).contains(target)) {
                    found = true;
                    break;
                }
            }

            require(found, "Sparse action location was skipped: " + target);
        }
    }

    private static void prepareScene(ServerLevel level) {
        fill(level, -8, 176, -8, 8, 176, 24, Blocks.GRASS_BLOCK.defaultBlockState());
        fill(level, -2, 176, -8, 2, 176, 18, Blocks.STONE_BRICKS.defaultBlockState());
        // The clock face and spire make the full-height tower recognizable in both captures.
        fill(level, -2, 197, 18, 2, 197, 22, Blocks.DEEPSLATE_BRICKS.defaultBlockState());
        fill(level, -1, 198, 19, 1, 199, 21, Blocks.DEEPSLATE_BRICKS.defaultBlockState());
        fill(level, 0, 200, 20, 0, 202, 20, Blocks.DEEPSLATE_BRICKS.defaultBlockState());
        fill(level, -1, 191, 18, 1, 194, 18, Blocks.QUARTZ_BLOCK.defaultBlockState());
        fill(level, 0, 192, 18, 0, 193, 18, Blocks.BLACK_CONCRETE.defaultBlockState());
        level.setBlock(new BlockPos(1, 192, 18), Blocks.BLACK_CONCRETE.defaultBlockState(), 2);
        fill(level, -2, 177, 18, 2, 177, 22, Blocks.DEEPSLATE_BRICKS.defaultBlockState());
        // An unroofed house provides a foreground before the independently dispatched roof.
        fill(level, -4, 177, 3, -4, 184, 9, Blocks.STONE_BRICKS.defaultBlockState());
        fill(level, 4, 177, 3, 4, 184, 9, Blocks.STONE_BRICKS.defaultBlockState());
        fill(level, -4, 177, 3, 4, 184, 3, Blocks.STONE_BRICKS.defaultBlockState());
        fill(level, -4, 177, 9, 4, 184, 9, Blocks.STONE_BRICKS.defaultBlockState());
        fill(level, -1, 177, 3, 1, 180, 3, Blocks.AIR.defaultBlockState());
        fill(level, -3, 181, 3, -2, 182, 3, Blocks.LIGHT_BLUE_STAINED_GLASS.defaultBlockState());
        fill(level, 2, 181, 3, 3, 182, 3, Blocks.LIGHT_BLUE_STAINED_GLASS.defaultBlockState());

        for (var pos : BlockBox.of(new BlockPos(-8, 176, -8), new BlockPos(8, 176, 24))) {
            if (level.getBlockState(pos).is(Blocks.GRASS_BLOCK) && !level.getBlockState(pos.above()).isAir()) {
                level.setBlock(pos, Blocks.DIRT.defaultBlockState(), 2);
            }
        }
    }

    private static void fill(ServerLevel level, int x1, int y1, int z1, int x2, int y2, int z2, BlockState state) {
        for (var pos : BlockBox.of(new BlockPos(x1, y1, z1), new BlockPos(x2, y2, z2))) {
            level.setBlock(pos, state, 2);
        }
    }

    private static String roofRequest() {
        var parts = new JsonArray();
        for (int step = 0; step <= 5; step++) {
            int radius = 5 - step;
            var part = new JsonObject();
            part.addProperty("block", "deepslate_bricks");
            part.add("from", point(-radius, 185 + step, 2));
            part.add("to", point(radius, 185 + step, 10));
            parts.add(part);
        }

        var args = new JsonObject();
        args.add("parts", parts);
        var options = new JsonObject();
        options.addProperty("pace", 2048);
        args.add("options", options);
        return args.toString();
    }

    private static JsonArray point(int x, int y, int z) {
        var point = new JsonArray();
        point.add(x);
        point.add(y);
        point.add(z);
        return point;
    }

    private static void checkDome(TestServerContext server) {
        server.runOnServer(game -> {
            var level = game.overworld();
            for (int y : new int[]{183, 186, 189}) {
                int inner = 99;
                int outer = -1;
                int count = 0;

                for (int radius = 0; radius <= 9; radius++) {
                    if (level.getBlockState(new BlockPos(16 + radius, y, 16)).is(Blocks.QUARTZ_BLOCK)) {
                        inner = Math.min(inner, radius);
                        outer = radius;
                        count++;
                    }
                }

                double t = (y - 180) / 12.0;
                double analyticRadius = 8 * (1 - t * t);
                double analyticThickness = 2 * Math.sqrt(1 + Math.pow(4 * t / 3, 2));
                require(outer >= 0 && Math.abs(outer - analyticRadius) <= 2,
                        "Dome radius exceeds the two-block tolerance at y=" + y + ": " + outer);
                require(count == outer - inner + 1 && Math.abs(count - analyticThickness) <= 2,
                        "Dome shell thickness exceeds tolerance at y=" + y + ": " + count);
                require(level.getBlockState(new BlockPos(16, y, 16)).isAir(), "Dome interior is not hollow");
            }
        });
    }

    private static void checkObliqueDome(ClientGameTestContext context, TestServerContext server, StdioClient mcp) {
        String help = mcp.call("context", "{\"help\":\"build\"}").get("usage").getAsString();
        require(help.contains("axisDirection") && help.contains("tolerance") && help.contains("shell")
                && help.contains("feedback.profiles"), "Build help omitted the exact revolution parameters");
        var request = JsonParser.parseString("""
                {"parts":[{"shape":"revolve","block":"quartz_block","center":[0,183,0],
                 "axisDirection":[1,1,0],"points":[[0,183,8],[4,187,8],[8,191,0]]}],"options":{"pace":2048}}
                """).getAsJsonObject();
        var profile = request.getAsJsonArray("parts").get(0).getAsJsonObject();
        profile.addProperty("shell", DOME_SHELL);
        profile.addProperty("tolerance", DOME_TOLERANCE);

        var impossible = request.deepCopy();
        var parts = impossible.getAsJsonArray("parts");
        var strict = parts.remove(0).getAsJsonObject();
        strict.addProperty("tolerance", 0.05);
        var ordinary = new JsonObject();
        ordinary.add("from", Values.point(OBLIQUE_DOME_AREA.min()));
        ordinary.addProperty("block", "stone");
        parts.add(ordinary);
        parts.add(strict);
        int prior = mcp.call("action", "{\"op\":\"list\"}").get("total").getAsInt();
        var rejected = mcp.raw("build", impossible.toString());
        require(rejected.has("isError") && rejected.get("isError").getAsBoolean()
                && rejected.toString().contains("face at (")
                && rejected.toString().contains("against tolerance 0.050000"),
                "Overstrict dome should identify an out-of-tolerance or unverifiable face: " + rejected);
        require(mcp.call("action", "{\"op\":\"list\"}").get("total").getAsInt() == prior,
                "Overstrict dome created a construction action");
        requireObliqueDomeAir(server, "The rejected request wrote blocks");

        var preview = mcp.call("build", request.toString());
        var report = preview.getAsJsonObject("feedback").getAsJsonArray("profiles").get(0).getAsJsonObject();
        int planned = preview.get("planned").getAsInt();
        double outerBound = report.get("maxOuterDeviation").getAsDouble();
        double innerBound = report.get("maxInnerDeviation").getAsDouble();
        var outerAt = Values.point(report, "outerAt");
        var innerAt = Values.point(report, "innerAt");
        require(preview.get("phase").getAsString().equals("preview") && planned > 0
                && planned == report.get("blocks").getAsInt()
                && outerBound <= DOME_TOLERANCE && innerBound <= DOME_TOLERANCE
                && OBLIQUE_DOME_AREA.contains(outerAt) && OBLIQUE_DOME_AREA.contains(innerAt),
                "Oblique dome preview did not satisfy the requested tolerance: " + preview);
        requireObliqueDomeAir(server, "Preview wrote blocks before start");

        var action = preview.get("action").getAsString();
        DesignTest.approve(context, mcp);
        require(awaitEdit(context, mcp, action).get("changed").getAsInt() == planned,
                "Oblique dome write did not match its preview");
        server.runOnServer(game -> {
            var level = game.overworld();
            require(level.getBlockState(outerAt).is(Blocks.QUARTZ_BLOCK)
                    && level.getBlockState(innerAt).is(Blocks.QUARTZ_BLOCK),
                    "Reported error locations were not part of the written shell");

            for (int step : new int[]{2, 4, 6}) {
                var axis = new BlockPos(step, 183 + step, 0);
                require(level.getBlockState(axis).isAir(), "Oblique dome was solid at " + axis);
                double t = step / 8.0;
                double radius = 8 * (1 - t * t);
                for (int sign : new int[]{-1, 1}) {
                    int inner = 10;
                    int outer = -1;
                    int cells = 0;

                    for (int radial = 1; radial <= 9; radial++) {
                        if (level.getBlockState(axis.offset(0, 0, radial * sign)).is(Blocks.QUARTZ_BLOCK)) {
                            inner = Math.min(inner, radial);
                            outer = radial;
                            cells++;
                        }
                    }

                    double outerError = Math.abs(outer + 0.5 - radius);
                    double innerError = Math.abs(profileDistance(step * Math.sqrt(2), inner - 0.5) - DOME_SHELL);
                    require(outer > 0 && cells == outer - inner + 1 && outerError <= DOME_TOLERANCE
                            && innerError <= DOME_TOLERANCE,
                            "Oblique dome slice drifted at " + axis + " direction " + sign
                                    + ": outer error " + outerError + ", inner shell error " + innerError);
                }
            }
        });

        HistoryProbe.awaitVerified(context);
        var undo = HistoryProbe.playerAction(context, "{\"op\":\"undo\",\"action\":\"" + action + "\"}").get("action")
                .getAsString();
        require(awaitEdit(context, mcp, undo).get("changed").getAsInt() == planned,
                "Undo did not restore every written dome block");
        requireObliqueDomeAir(server, "Undo left dome blocks");
    }

    // Sample the continuous quadratic profile independently of the rasterizer and its face certification.
    private static double profileDistance(double axial, double radial) {
        double distance = Double.POSITIVE_INFINITY;
        for (int sample = 0; sample <= 4096; sample++) {
            double t = sample / 4096.0;
            distance = Math.min(distance, Math.hypot(8 * Math.sqrt(2) * t - axial, 8 * (1 - t * t) - radial));
        }

        return distance;
    }

    private static void requireObliqueDomeAir(TestServerContext server, String message) {
        server.runOnServer(game -> {
            for (var pos : OBLIQUE_DOME_AREA) {
                require(game.overworld().getBlockState(pos).isAir(), message + " at " + pos);
            }
        });
    }

    private static String build(ClientGameTestContext context, StdioClient mcp, String args) {
        DesignTest.reclaim(context, mcp);
        String id = mcp.call("build", args).get("action").getAsString();
        DesignTest.approve(context, mcp);
        awaitEdit(context, mcp, id);
        HistoryProbe.awaitVerified(context);
        return id;
    }

    private static JsonObject awaitEdit(ClientGameTestContext context, StdioClient mcp, String id) {
        for (int i = 0; i < 100; i++) {
            var state = mcp.call("action", "{\"op\":\"status\",\"action\":\"" + id + "\"}");
            String phase = state.get("phase").getAsString();
            if (!phase.equals("queued") && !phase.equals("running")) {
                require(phase.equals("complete") && state.get("changed").getAsInt() > 0
                        && state.get("unconfirmed").getAsInt() == 0, "Skyline edit failed: " + state);
                return state;
            }

            context.waitTicks(2);
        }
        throw new AssertionError("Skyline edit timed out: " + id);
    }

    private static JsonObject camera(StdioClient mcp) {
        return camera(mcp, CAMERA);
    }

    private static JsonObject camera(StdioClient mcp, String name) {
        return mcp.call("project", "{\"op\":\"get\",\"kind\":\"camera\",\"name\":\"" + name + "\"}");
    }

    private static byte[] image(JsonObject shot) {
        require(!shot.has("isError") || !shot.get("isError").getAsBoolean(), "Capture failed: " + shot);
        return Base64.getDecoder().decode(shot.getAsJsonArray("content").get(1).getAsJsonObject()
                .get("data").getAsString());
    }

    private static int goldPixels(byte[] png) {
        try {
            var image = ImageIO.read(new ByteArrayInputStream(png));
            require(image != null, "Invalid capture PNG");
            int count = 0;
            for (int y = 0; y < image.getHeight(); y++) {
                for (int x = 0; x < image.getWidth(); x++) {
                    int color = image.getRGB(x, y);
                    int r = color >> 16 & 255;
                    int g = color >> 8 & 255;
                    int b = color & 255;
                    if (r > 100 && g > 70 && r > b * 1.4 && g > b * 1.25) {
                        count++;
                    }
                }
            }

            return count;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void save(ClientGameTestContext context, String name, byte[] png) {
        var file = context.computeOnClient(client -> client.gameDirectory.toPath().resolve(name));
        try {
            Files.write(file, png);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
