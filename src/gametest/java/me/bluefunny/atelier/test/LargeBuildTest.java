package me.bluefunny.atelier.test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import javax.imageio.ImageIO;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;

import me.bluefunny.atelier.camera.ScenePlan;
import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.HistoryProbe;
import me.bluefunny.atelier.edit.BuildPlan;
import me.bluefunny.atelier.protocol.Values;

final class LargeBuildTest {
    private static final Logger LOGGER = LoggerFactory.getLogger(LargeBuildTest.class);
    private static final int WIDTH = 32;
    private static final int HEIGHT = 65;
    private static final int LENGTH = 16;
    private static final int CHANGED = WIDTH * HEIGHT * LENGTH - 1;
    private static final int PACE = 2048;
    private static final int COLD_WIDTH = 9;
    private static final int COLD_TARGETS = 65;
    private static final AtomicReference<BatchTrace> ACTIVE_TRACE = new AtomicReference<>();

    static {
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            var trace = ACTIVE_TRACE.get();
            if (trace != null && trace.level == server.overworld()) {
                trace.read();
            }
        });
    }

    private LargeBuildTest() {
    }

    static void run(ClientGameTestContext context, TestSingleplayerContext world) {
        var fixture = world.getServer().computeOnServer(server -> {
            var level = server.overworld();
            var chunk = server.getPlayerList().getPlayers().getFirst().chunkPosition();
            var min = new BlockPos(chunk.getMinBlockX(), level.getMaxY() - HEIGHT - 16, chunk.getMinBlockZ());
            var bounds = BlockBox.of(min, min.offset(WIDTH - 1, HEIGHT - 1, LENGTH - 1));
            var marker = min.offset(16, 3, 4);
            require(level.getChunkSource().getChunkNow(chunk.x, chunk.z) != null
                    && level.getChunkSource().getChunkNow(chunk.x + 1, chunk.z) != null,
                    "Both large build fixture chunks must already be loaded");

            for (var pos : bounds) {
                require(level.getBlockState(pos).isAir(), "Large build requires empty fixture space at " + pos);
            }
            require(level.setBlock(marker, Blocks.GOLD_BLOCK.defaultBlockState(), 2),
                    "Could not place protected marker");
            var trace = new BatchTrace(level, bounds);
            ACTIVE_TRACE.set(trace);
            return new Fixture(bounds, marker, trace);
        });

        var session = AtelierClient.session();
        try {
            var descriptor = context.computeOnClient(client -> {
                try {
                    session.connectMcp();
                } catch (IOException failure) {
                    throw new UncheckedIOException(failure);
                }

                return session.descriptor().toAbsolutePath();
            });
            try (var mcp = new StdioClient(context, descriptor)) {
                mcp.call("context", "{}");
                context.runOnClient(c -> session.anchors().clear());
                DesignTest.claimArea(context, mcp, fixture.bounds.min(), fixture.bounds.max().offset(16 * 65, 0, 0));
                checkLargePreviewCapture(context, world, mcp, fixture.bounds);
                DesignTest.reclaim(context, mcp);
                var start = mcp.call("build", """
                        {"label":"Large cross-chunk panel","options":{"pace":%d,"interval":2},
                         "protect":[{"from":%s}],"parts":[{
                         "block":"minecraft:blue_terracotta","from":%s,"to":%s}]}
                        """.formatted(PACE, Values.point(fixture.marker), Values.point(fixture.bounds.max()),
                        Values.point(fixture.bounds.min())));
                require(CHANGED > BuildPlan.MAX_BLOCKS && start.get("planned").getAsInt() == CHANGED
                        && start.get("excludedTotal").getAsInt() == 1,
                        "Large build was not admitted as one action: " + start);
                require(Values.box(start.getAsJsonObject("bounds")).equals(fixture.bounds),
                        "Large build bounds differ");
                String id = start.get("action").getAsString();
                world.getServer().runOnServer(server -> {
                    var level = server.overworld();
                    require(level.getBlockState(fixture.bounds.min()).isAir()
                            && level.getBlockState(fixture.bounds.max()).isAir()
                            && level.getBlockState(fixture.marker).is(Blocks.GOLD_BLOCK),
                            "Generating multiple windows changed the world before approval");
                });
                DesignTest.approve(context, mcp);
                await(context, mcp, id, true);
                HistoryProbe.awaitVerified(context);
                world.getServer().runOnServer(server -> {
                    fixture.trace.read();
                    fixture.trace.verify();
                    ACTIVE_TRACE.set(null);
                    checkWorld(server.overworld(), fixture, true);
                });

                var details = mcp.call("action", """
                        {"op":"details","action":"%s","options":{"offset":%d,"limit":1}}
                        """.formatted(id, BuildPlan.MAX_BLOCKS));
                var changes = details.getAsJsonArray("changes");
                require(changes.size() == 1
                        && fixture.bounds.contains(Values.point(changes.get(0).getAsJsonObject(), "at"))
                        && details.get("nextOffset").getAsInt() == BuildPlan.MAX_BLOCKS + 1,
                        "Public action details missed changes beyond the first batch: " + details);

                var inverse = HistoryProbe.playerAction(context, "{\"op\":\"undo\",\"action\":\"" + id + "\"}");
                require(inverse.get("planned").getAsInt() == CHANGED,
                        "Undo omitted part of the large build: " + inverse);
                await(context, mcp, inverse.get("action").getAsString(), false);
                world.getServer().runOnServer(server -> checkWorld(server.overworld(), fixture, false));
                LOGGER.info(
                        "Atelier large MCP build placed and undid {} cells across a chunk seam after {} placement" +
                                " batches",
                        CHANGED, fixture.trace.batches.size());
                checkColdWideBuild(context, world, mcp, false);
                checkColdWideBuild(context, world, mcp, true);
            }
        } finally {
            ACTIVE_TRACE.set(null);
            context.runOnClient(client -> session.disconnect());
            world.getServer().runOnServer(
                    server -> server.overworld().setBlock(fixture.marker, Blocks.AIR.defaultBlockState(), 2));
        }
    }

    private static void checkLargePreviewCapture(ClientGameTestContext context, TestSingleplayerContext world,
            StdioClient mcp, BlockBox bounds) {
        var far = bounds.min().offset(16 * 65, 0, 0);
        var preview = mcp.call("build", """
                {"label":"Large sparse capture","parts":[
                 {"block":"minecraft:blue_terracotta","from":%s,"to":%s},
                 {"block":"minecraft:blue_terracotta","from":%s}]}
                """.formatted(Values.point(bounds.min()), Values.point(bounds.min().offset(31, 63, 15)),
                Values.point(far)));
        String id = preview.get("action").getAsString();
        try {
            var status = action(mcp, "status", id);
            require("preview".equals(status.get("phase").getAsString())
                    && status.get("planned").getAsInt() == BuildPlan.MAX_BLOCKS + 1
                    && !ScenePlan.fits(Values.box(status.getAsJsonObject("bounds"))),
                    "Large capture preconditions failed: " + status);
            String camera = "large-preview-" + UUID.randomUUID();
            var shot = mcp.raw("capture", """
                    {"action":"%s","save":"%s","options":{"quality":"draft"}}
                    """.formatted(id, camera));
            require(!shot.has("isError") || !shot.get("isError").getAsBoolean(), "Capture failed: " + shot);
            var query = """
                    {"op":"get","kind":"camera","name":"%s"}
                    """.formatted(camera);
            try {
                require(camera.equals(StdioClient.read(shot, 0).get("saved").getAsString()),
                        "Action capture did not save the requested camera");
                var content = shot.getAsJsonArray("content");
                require(content.size() > 1
                        && "image".equals(content.get(1).getAsJsonObject().get("type").getAsString()),
                        "Capture returned no image: " + shot);
                var image = ImageIO.read(new ByteArrayInputStream(Base64.getDecoder().decode(
                        content.get(1).getAsJsonObject().get("data").getAsString())));
                require(image != null && image.getWidth() > 0 && image.getHeight() > 0,
                        "Capture returned an invalid image");

                var saved = mcp.call("project", query);
                var area = Values.box(saved.getAsJsonObject("area"));
                require(ScenePlan.volume(area) > 262144 && !saved.has("reviewUnavailable") && !saved.has("review"),
                        "Large capture did not start with an available review: " + saved);
                var change = bounds.min().offset(WIDTH, 8, 4);
                require(!bounds.contains(change)
                        && Values.box(saved.getAsJsonObject("data").getAsJsonObject("focus")).contains(change),
                        "Review probe must be in focus and outside the next build");
                var previous = world.getServer().computeOnServer(server -> {
                    var level = server.overworld();
                    var chunk = level.getChunkSource().getChunkNow(change.getX() >> 4, change.getZ() >> 4);
                    require(chunk != null, "Review probe chunk must already be loaded");

                    var state = chunk.getBlockState(change);
                    require(state.isAir() && level.setBlock(change, Blocks.STONE.defaultBlockState(), 2),
                            "Could not add an obstruction in the large camera focus");
                    return state;
                });
                try {
                    var changed = mcp.call("project", query);
                    require("site changed".equals(Values.text(changed, "review", "")),
                            "The world change did not flag the saved large camera: " + changed);
                } finally {
                    world.getServer().runOnServer(server -> require(server.overworld().setBlock(change, previous, 2),
                            "Could not restore the large camera probe"));
                }
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            } finally {
                mcp.call("project", "{\"op\":\"remove\",\"kind\":\"camera\",\"name\":\"" + camera + "\"}");
            }
        } finally {
            context.runOnClient(c -> AtelierClient.session().design().discard());
            context.waitFor(c -> !AtelierClient.session().design().hasDraft(), 120);
        }
    }

    private static void checkColdWideBuild(ClientGameTestContext context, TestSingleplayerContext world,
            StdioClient mcp, boolean paced) {
        var targets = world.getServer().computeOnServer(game -> {
            var level = game.overworld();
            var origin = new BlockPos(paced ? -3576 : -1528, level.getMaxY() - 16, -1784);
            var positions = new ArrayList<BlockPos>();
            for (int i = 0; i < COLD_TARGETS; i++) {
                var pos = origin.offset(16 * (i % COLD_WIDTH), 0, 16 * (i / COLD_WIDTH));
                var chunk = new ChunkPos(pos);
                require(level.getChunkSource().getChunkNow(chunk.x, chunk.z) == null
                        && !level.getForceLoadedChunks().contains(chunk.toLong()),
                        "Wide build fixture was loaded or held before the MCP request: " + chunk);
                positions.add(pos);
            }

            return List.copyOf(positions);
        });
        require(targets.stream().map(ChunkPos::new).distinct().count() == COLD_TARGETS,
                "The remote grid did not cross the 64-chunk survey limit");
        var parts = new JsonArray();
        for (var target : targets) {
            var part = new JsonObject();
            part.add("from", Values.point(target));
            part.addProperty("block", "minecraft:quartz_block");
            parts.add(part);
        }

        String id = UUID.randomUUID().toString();
        var options = new JsonObject();
        options.addProperty("request", id);
        // Automatic scheduling can finish all nine native batches between two public status reads.
        // Keep that cold start and require visible intermediate progress on a second, paced grid.
        if (paced) {
            options.addProperty("interval", 4);
        }
        var build = new JsonObject();
        build.addProperty("label", "Remote 65-chunk grid");
        build.add("options", options);
        build.add("parts", parts);

        var bounds = BlockBox.of(targets.getFirst(), targets.getFirst().offset(16 * (COLD_WIDTH - 1), 0, 16 * 7));
        context.waitFor(c -> !AtelierClient.session().anchors().hasLocks(), 200);
        context.runOnClient(c -> AtelierClient.session().anchors().clear());
        DesignTest.claimArea(context, mcp, bounds.min(), bounds.max());
        var response = mcp.raw("build", build.toString());
        var accepted = StdioClient.read(response, 0);
        if (response.has("isError") && response.get("isError").getAsBoolean()) {
            var observed = mcp.raw("action", "{\"op\":\"status\",\"action\":\"" + id + "\"}");
            throw new AssertionError("Cold 65-chunk action returned a preparation error: " + accepted
                    + ". Public status: " + StdioClient.read(observed, 0));
        }

        require(id.equals(accepted.get("action").getAsString()) && accepted.get("planned").getAsInt() == COLD_TARGETS
                && Values.box(accepted.getAsJsonObject("bounds")).equals(bounds),
                "Cold grid did not plan one edit in all 65 requested chunks: " + accepted);
        DesignTest.approve(context, mcp);
        awaitColdBuild(context, mcp, id, paced);
        HistoryProbe.awaitVerified(context);
        verifyColdChanges(mcp, id, targets, "minecraft:air", "minecraft:quartz_block");
        verifyColdSamples(mcp, targets, "quartz_block");
        LOGGER.info("Atelier completed one action in {} initially unloaded chunks ({})", COLD_TARGETS,
                paced ? "intermediate status verified" : "automatic");

        var inverse = HistoryProbe.playerAction(context, "{\"op\":\"undo\",\"action\":\"" + id + "\"}");
        String undo = inverse.get("action").getAsString();
        require(!id.equals(undo) && inverse.get("planned").getAsInt() == COLD_TARGETS,
                "Cold grid undo did not contain the original 65 writes: " + inverse);
        awaitColdBuild(context, mcp, undo, false);
        verifyColdChanges(mcp, undo, targets, "minecraft:quartz_block", "minecraft:air");
        verifyColdSamples(mcp, targets, "air");
        LOGGER.info("Atelier restored and sampled the 65-chunk grid after undo");
    }

    private static void awaitColdBuild(ClientGameTestContext context, StdioClient mcp, String id,
            boolean requireProgress) {
        boolean partial = false;
        for (int attempt = 0; attempt < 100; attempt++) {
            var status = action(mcp, "status", id);
            int changed = status.get("changed").getAsInt();
            partial |= changed > 0 && changed < COLD_TARGETS;

            switch (status.get("phase").getAsString()) {
                case "queued", "running" -> context.waitTicks(requireProgress ? 2 : 8);
                case "complete" -> {
                    require(changed == COLD_TARGETS && status.get("processed").getAsInt() == COLD_TARGETS
                            && status.get("unconfirmed").getAsInt() == 0 && status.get("skipped").getAsInt() == 0,
                            "Cold grid reported incomplete writes: " + status);
                    require(!requireProgress || partial, "No intermediate cold-grid progress was observed: " + status);
                    return;
                }

                default -> {
                    var details = mcp.call("action", """
                            {"op":"details","action":"%s","options":{"limit":3}}
                            """.formatted(id));
                    throw new AssertionError("Cold grid did not finish: " + status + ". First details: " + details);
                }
            }
        }

        throw new AssertionError("Cold grid action timed out: " + action(mcp, "status", id));
    }

    private static void verifyColdChanges(StdioClient mcp, String id, List<BlockPos> targets, String from, String to) {
        var details = mcp.call("action", """
                {"op":"details","action":"%s","options":{"limit":65}}
                """.formatted(id));
        var remaining = new HashSet<>(targets);
        for (var entry : details.getAsJsonArray("changes")) {
            var change = entry.getAsJsonObject();
            require(remaining.remove(Values.point(change, "at"))
                    && from.equals(change.get("from").getAsString()) && to.equals(change.get("to").getAsString()),
                    "Cold grid recorded a duplicate, extra or incorrect edit: " + change);
        }

        require(remaining.isEmpty() && !details.has("nextOffset"), "Cold grid history missed targets: " + remaining);
    }

    private static void verifyColdSamples(StdioClient mcp, List<BlockPos> targets, String block) {
        for (var pos : List.of(targets.getFirst(), targets.get(targets.size() / 2), targets.getLast())) {
            var survey = mcp.call("survey", """
                    {"from":%s,"mode":"match","block":"%s"}
                    """.formatted(Values.point(pos), block));
            require(survey.get("matched").getAsInt() == 1 && survey.get("unknown").getAsInt() == 0,
                    "Cold grid world readback differed at " + pos + ": " + survey);
        }
    }

    private static void checkWorld(ServerLevel level, Fixture fixture, boolean built) {
        for (var pos : fixture.bounds) {
            var actual = level.getBlockState(pos);
            boolean expected = pos.equals(fixture.marker)
                    ? actual.is(Blocks.GOLD_BLOCK)
                    : built ? actual.is(Blocks.BLUE_TERRACOTTA) : actual.isAir();
            require(expected, "Large action " + (built ? "write" : "undo") + " differs at " + pos + ": " + actual);
        }

        require(level.getBlockState(fixture.bounds.max().above()).isAir(), "Large build crossed its vertical boundary");
    }

    private static void await(ClientGameTestContext context, StdioClient mcp, String id, boolean requireProgress) {
        boolean partial = false;
        for (int i = 0; i < 90; i++) {
            var status = action(mcp, "status", id);
            int processed = status.get("processed").getAsInt();
            partial |= processed > 0 && processed < CHANGED;
            String phase = status.get("phase").getAsString();
            if (phase.equals("queued") || phase.equals("running")) {
                context.waitTicks(requireProgress ? 2 : 8);
                continue;
            }

            require(phase.equals("complete") && processed == CHANGED && status.get("changed").getAsInt() == CHANGED
                    && status.get("skipped").getAsInt() == 0 && status.get("unconfirmed").getAsInt() == 0,
                    "Large action did not finish all batches: " + status);
            require(!requireProgress || partial, "No confirmed intermediate batch observed for " + id);
            return;
        }

        throw new AssertionError("Large action timed out: " + id);
    }

    private static JsonObject action(StdioClient mcp, String op, String id) {
        return mcp.call("action", """
                {"op":"%s","action":"%s"}
                """.formatted(op, id));
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private record Fixture(BlockBox bounds, BlockPos marker, BatchTrace trace) {
    }

    private record Batch(int east, int west) {
    }

    private static final class BatchTrace {
        private final ServerLevel level;
        private final BlockBox bounds;
        private final List<Batch> batches = new ArrayList<>();
        private int eastBefore;
        private int westBefore;

        BatchTrace(ServerLevel level, BlockBox bounds) {
            this.level = level;
            this.bounds = bounds;
        }

        void read() {
            int seam = bounds.max().getX() >> 4;
            int z = bounds.min().getZ() >> 4;
            var eastChunk = level.getChunkSource().getChunkNow(seam, z);
            var westChunk = level.getChunkSource().getChunkNow(seam - 1, z);
            require(eastChunk != null && westChunk != null, "Large build fixture lost one of its loaded chunks");
            int east = 0;
            int west = 0;

            for (var pos : bounds) {
                if (pos.getX() >> 4 == seam) {
                    if (eastChunk.getBlockState(pos).is(Blocks.BLUE_TERRACOTTA)) {
                        east++;
                    }
                } else if (westChunk.getBlockState(pos).is(Blocks.BLUE_TERRACOTTA)) {
                    west++;
                }
            }

            if (east != eastBefore || west != westBefore) {
                batches.add(new Batch(east - eastBefore, west - westBefore));
                eastBefore = east;
                westBefore = west;
            }
        }

        void verify() {
            // Dispatch follows locality and the live server budget. A batch may straddle the seam.
            int perChunk = WIDTH / 2 * HEIGHT * LENGTH;
            int east = 0;
            int west = 0;
            int crossings = 0;
            for (var batch : batches) {
                int changes = batch.east + batch.west;
                require(changes > 0 && changes <= PACE && batch.east >= 0 && batch.west >= 0,
                        "Dispatch exceeded the requested limit or reverted earlier work: " + batch);
                if (batch.east > 0 && batch.west > 0) {
                    crossings++;
                }

                east += batch.east;
                west += batch.west;
                require(east == 0 || west == 0 || east == perChunk - 1 || west == perChunk,
                        "Spreading work across chunks before either was complete: " + batches);
            }

            require(east == perChunk - 1 && west == perChunk && crossings <= 1 && batches.size() > 1,
                    "Lost changes or repeatedly crossed the chunk seam: " + batches);
        }
    }
}
