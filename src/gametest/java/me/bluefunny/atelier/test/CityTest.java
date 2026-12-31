package me.bluefunny.atelier.test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestServerContext;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;

import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.HistoryProbe;

/** Fixed-input project recovery check, not a model or aesthetic evaluation. */
final class CityTest {
    private static final Logger LOGGER = LoggerFactory.getLogger(CityTest.class);
    private static final BlockBox CITY = BlockBox.of(new BlockPos(-20, 220, -12), new BlockPos(20, 235, 12));

    private CityTest() {
    }

    static void prepare(ClientGameTestContext context, TestServerContext server, StdioClient mcp) {
        server.runOnServer(game -> {
            var level = game.overworld();
            var area = CITY;
            for (var pos : area) {
                require(level.getBlockState(pos).isAir(), "City fixture is occupied at " + pos);
            }
            // A contained river and two supported banks make the elevated fixture readable.
            for (int x = -20; x <= 20; x++) {
                for (int z = -12; z <= 12; z++) {
                    for (int y = 220; y <= 222; y++) {
                        level.setBlock(new BlockPos(x, y, z), Blocks.STONE.defaultBlockState(), 2);
                    }

                    if (Math.abs(x) <= 5 && Math.abs(z) < 12) {
                        level.setBlock(new BlockPos(x, 223, z), Blocks.WATER.defaultBlockState(), 2);
                    } else {
                        boolean edge = Math.abs(x) == 6 || (Math.abs(x) <= 5 && Math.abs(z) == 12);
                        level.setBlock(new BlockPos(x, 223, z),
                                (edge ? Blocks.STONE_BRICKS : Blocks.DIRT).defaultBlockState(), 2);
                        level.setBlock(new BlockPos(x, 224, z),
                                (edge ? Blocks.STONE_BRICKS : Blocks.GRASS_BLOCK).defaultBlockState(), 2);
                    }
                }
            }

            for (var pos : BlockBox.of(new BlockPos(7, 224, -9), new BlockPos(10, 224, -6))) {
                level.setBlock(pos, Blocks.OAK_PLANKS.defaultBlockState(), 2);
            }
        });
        GameMeasurements.baseline(context, "city-prepare-baseline");
        long start = System.nanoTime();
        mcp.beginCounts();
        GameMeasurements.begin("city-prepare-test");

        try {
            int region = DesignTest.claimArea(context, mcp, CITY.min(), CITY.max());
            put(mcp, region, "goal", "crossing", "Connect both banks and districts", "active",
                    JsonParser.parseString("{\"deckY\":225,\"width\":3}"));
            put(mcp, region, "joint", "midspan", "Continue east from this completed endpoint", "ready",
                    JsonParser.parseString("{\"x\":0,\"y\":225,\"z\":0}"));
            String request = UUID.randomUUID().toString();
            String first = """
                    {"label":"West approach and half bridge","options":{"request":"%s","pace":2048},
                     "parts":[{"from":[-18,225,-1],"to":[0,225,1],"block":"stone_bricks"}]}
                    """.formatted(request);
            String action = build(context, mcp, first, 57);
            put(mcp, region, "component", "west-half", "Completed approach and bridge", "complete",
                    JsonParser
                            .parseString("{\"action\":\"%s\",\"request\":\"%s\",\"from\":[-18,225,-1],\"to\":[0,225,1]}"
                                    .formatted(action, request)));
            JsonObject cityPlan = new JsonObject();
            cityPlan.addProperty("endX", 18);
            cityPlan.add("districts", districtPlan());
            require(cityPlan.toString().getBytes(StandardCharsets.UTF_8).length < 10_000,
                    "City plan exceeds the test request budget");
            put(mcp, region, "task", "finish-city", "Check the river and finish the crossing and districts", "pending",
                    cityPlan);
            server.runOnServer(game -> {
                for (var pos : BlockBox.of(new BlockPos(7, 224, -8), new BlockPos(9, 224, -6))) {
                    game.overworld().setBlock(pos, Blocks.GOLD_BLOCK.defaultBlockState(), 2);
                }
            });
        } finally {
            try {
                context.waitFor(c -> !AtelierClient.session().anchors().hasLocks(), 200);
            } finally {
                GameMeasurements.end();
                LOGGER.info("City preparation: {} including checks, {} ms", mcp.endCounts(),
                        elapsed(start));
            }
        }
    }

    static void resume(ClientGameTestContext context, TestServerContext server, StdioClient mcp) {
        GameMeasurements.baseline(context, "city-resume-baseline");
        long start = System.nanoTime();
        mcp.beginCounts();
        GameMeasurements.begin("city-resume-test");
        try {
            var restored = context.computeOnClient(c -> {
                var anchors = AtelierClient.session().anchors();
                return anchors.entries().stream().filter(a -> !anchors.persistent(a)).map(a -> a.bounds()).toList();
            });
            require(restored.equals(List.of(CITY)),
                    "City selection did not split from the combined project: " + restored);
            DesignTest.reclaim(context, mcp);
            JsonObject overview = mcp.call("project", "{\"op\":\"resume\"}");
            require(overview.getAsJsonObject("project").getAsJsonArray("members").size() == 1
                    && overview.get("actionCount").getAsInt() == 1, "Wrong saved city project: " + overview);

            int region = overview.getAsJsonObject("project").get("region").getAsInt();
            var goal = get(mcp, "goal", "crossing").getAsJsonObject("data");
            var joint = get(mcp, "joint", "midspan").getAsJsonObject("data");
            var component = get(mcp, "component", "west-half").getAsJsonObject("data");
            var task = get(mcp, "task", "finish-city").getAsJsonObject("data");
            require(goal.get("width").getAsInt() == 3 && joint.get("y").getAsInt() == goal.get("deckY").getAsInt(),
                    "Saved bridge geometry is inconsistent");
            String action = component.get("action").getAsString();
            var receipt = mcp.call("action", "{\"op\":\"status\",\"action\":\"" + action + "\"}");
            require(receipt.get("archived").getAsBoolean() && !receipt.get("undoAvailable").getAsBoolean()
                    && receipt.get("checkWorld").getAsBoolean(), "Missing archived history boundary: " + receipt);
            JsonObject parameters = mcp.call("action", "{\"op\":\"parameters\",\"action\":\"" + action + "\"}");
            require(parameters.get("request").getAsString().equals(component.get("request").getAsString()),
                    "Completed batch parameters do not match the saved component");
            var observed = mcp.call("survey", """
                    {"from":[-18,225,-1],"to":[0,225,1],"mode":"match","block":"stone_bricks"}
                    """);
            require(observed.get("unknown").getAsInt() == 0 && observed.get("matched").getAsInt() == 57,
                    "Saved bridge differs from the actual site: " + observed);
            var dock = mcp.call("survey", """
                    {"from":[7,224,-8],"to":[9,224,-6],"mode":"match","block":"gold_block"}
                    """);
            require(dock.get("unknown").getAsInt() == 0 && dock.get("matched").getAsInt() == 9,
                    "Manual dock not visible after reopening: " + dock);
            JsonObject retryArguments = new JsonObject();
            retryArguments.add("parts", parameters.getAsJsonArray("parts"));
            if (parameters.has("label")) {
                retryArguments.add("label", parameters.get("label"));
            }

            JsonObject retryOptions = new JsonObject();
            retryOptions.add("request", parameters.get("request"));
            if (parameters.has("pace")) {
                retryOptions.add("pace", parameters.get("pace"));
            }

            retryArguments.add("options", retryOptions);
            JsonObject retry = mcp.call("build", retryArguments.toString());
            require(retry.get("action").getAsString().equals(action) && retry.get("archived").getAsBoolean(),
                    "Completed batch was not deduplicated: " + retry);
            require(mcp.call("project", "{\"op\":\"resume\"}").get("actionCount").getAsInt() == 1,
                    "Retry created a second completed batch");

            int jointX = joint.get("x").getAsInt();
            int y = joint.get("y").getAsInt();
            int z = joint.get("z").getAsInt();
            int radius = goal.get("width").getAsInt() / 2;
            var continuation = new JsonObject();
            var continuationOptions = new JsonObject();
            continuationOptions.addProperty("pace", 2048);
            continuation.add("options", continuationOptions);
            continuation.add("parts", JsonParser.parseString("""
                    [{"from":[%d,%d,%d],"to":[%d,%d,%d],"block":"stone_bricks"}]
                    """.formatted(jointX + 1, y, z - radius, task.get("endX").getAsInt(), y, z + radius)));
            build(context, mcp, continuation.toString(), 54);
            var districts = new JsonObject();
            var districtOptions = new JsonObject();
            districtOptions.addProperty("pace", 2048);
            districts.add("options", districtOptions);
            districts.add("parts", task.getAsJsonArray("districts"));
            build(context, mcp, districts.toString(), -1);

            var full = mcp.call("survey", """
                    {"from":[-18,225,-1],"to":[18,225,1],"mode":"match","block":"stone_bricks"}
                    """);
            require(full.get("unknown").getAsInt() == 0 && full.get("matched").getAsInt() == 111,
                    "Bridge and roads do not connect on the saved centerline: " + full);
            var dockAfter = mcp.call("survey", """
                    {"from":[7,224,-8],"to":[9,224,-6],"mode":"match","block":"gold_block"}
                    """);
            require(dockAfter.get("unknown").getAsInt() == 0 && dockAfter.get("matched").getAsInt() == 9,
                    "Continuation changed the manual dock: " + dockAfter);
            server.runOnServer(game -> {
                for (int x = -18; x <= 18; x++) {
                    require(game.overworld().getBlockState(new BlockPos(x, 225, 0)).is(Blocks.STONE_BRICKS),
                            "Centerline is disconnected at x=" + x);
                }

                for (int side : new int[]{-15, 15}) {
                    for (int pathZ = 1; pathZ <= 3; pathZ++) {
                        require(game.overworld().getBlockState(new BlockPos(side, 225, pathZ)).is(Blocks.STONE_BRICKS),
                                "District path is disconnected at " + side + "," + pathZ);
                    }

                    require(game.overworld().getBlockState(new BlockPos(side, 225, 4)).is(Blocks.OAK_PLANKS),
                            "District floor does not connect to its path");
                    require(game.overworld().getBlockState(new BlockPos(side, 226, 4)).is(Blocks.OAK_DOOR)
                            && game.overworld().getBlockState(new BlockPos(side, 226, -4)).is(Blocks.OAK_DOOR)
                            && game.overworld().getBlockState(new BlockPos(side - 2, 227, 4)).is(Blocks.GLASS)
                            && game.overworld().getBlockState(new BlockPos(side - 2, 227, -4)).is(Blocks.GLASS),
                            "District doors or windows are missing");
                }

                require(game.overworld().getBlockState(new BlockPos(8, 224, -5)).is(Blocks.OAK_STAIRS)
                        && game.overworld().getBlockState(new BlockPos(8, 225, -4)).is(Blocks.STONE_BRICKS)
                        && game.overworld().getBlockState(new BlockPos(8, 224, -6)).is(Blocks.GOLD_BLOCK),
                        "Dock access does not meet the player's marker");
                require(game.overworld().getBlockState(new BlockPos(-4, 223, 0)).is(Blocks.STONE_BRICKS)
                        && game.overworld().getBlockState(new BlockPos(4, 223, 0)).is(Blocks.STONE_BRICKS),
                        "Bridge piers are missing");
            });
            put(mcp, region, "task", "finish-city", "Crossing and both districts completed", "complete", task);
            var shot = mcp.raw("capture", """
                    {"from":[-20,220,-12],"to":[20,234,12],
                     "options":{"eye":[39,250,-43],"target":[0,226,0],"fov":45}}
                    """);
            require(!shot.has("isError") && shot.getAsJsonArray("content").size() >= 2,
                    "City capture failed: " + shot);
            byte[] png = Base64.getDecoder().decode(shot.getAsJsonArray("content").get(1).getAsJsonObject()
                    .get("data").getAsString());
            try {
                Files.write(context.computeOnClient(client -> client.gameDirectory.toPath())
                        .resolve("atelier-city-resume.png"), png);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        } finally {
            try {
                context.waitFor(c -> !AtelierClient.session().anchors().hasLocks(), 200);
            } finally {
                GameMeasurements.end();
                LOGGER.info("City continuation: {} including checks, {} ms", mcp.endCounts(),
                        elapsed(start));
            }
        }
    }

    private static long elapsed(long start) {
        return (System.nanoTime() - start) / 1_000_000;
    }

    private static JsonArray districtPlan() {
        var parts = new JsonArray();
        for (int side : new int[]{-15, 15}) {
            part(parts, "stone_bricks", side, 225, 2, side, 225, 3);
            part(parts, "stone_bricks", side, 225, -3, side, 225, -2);
            house(parts, side, 4, 10, "bricks", "dark_oak_stairs");
            house(parts, side, -10, -4, "birch_planks", "spruce_stairs");
        }
        // Supports end below the bridge and do not cross the reserved walking surface.
        for (int x : new int[]{-4, 4}) {
            part(parts, "stone_bricks", x, 223, 0, x, 224, 0);
        }
        part(parts, "oak_fence[east=true,west=true]", -5, 226, -2, 5, 226, -2);
        part(parts, "oak_fence[east=true,west=true]", -5, 226, 2, 5, 226, 2);
        for (int x : new int[]{-10, 10}) {
            for (int z : new int[]{-2, 2}) {
                part(parts, "cobblestone_wall", x, 225, z, x, 227, z);
                part(parts, "glowstone", x, 228, z, x, 228, z);
            }
        }

        part(parts, "stone_bricks", 8, 225, -4, 8, 225, -2);
        part(parts, "oak_stairs[facing=south]", 8, 224, -5, 8, 224, -5);
        require(parts.size() <= 128, "City plan has too many parts");
        return parts;
    }

    private static void house(JsonArray parts, int center, int minZ, int maxZ, String wall, String roof) {
        int left = center - 3;
        int right = center + 3;
        int front = minZ > 0 ? minZ : maxZ;
        int back = minZ > 0 ? maxZ : minZ;
        part(parts, "oak_planks", left, 225, minZ, right, 225, maxZ);
        part(parts, wall, left, 226, minZ, right, 229, minZ);
        part(parts, wall, left, 226, maxZ, right, 229, maxZ);
        part(parts, wall, left, 226, minZ + 1, left, 229, maxZ - 1);
        part(parts, wall, right, 226, minZ + 1, right, 229, maxZ - 1);

        for (int offset : new int[]{-2, 2}) {
            part(parts, "glass", center + offset, 227, front, center + offset, 228, front);
        }
        part(parts, "glass", center, 227, back, center, 228, back);
        String facing = minZ > 0 ? "north" : "south";
        part(parts, "oak_door[facing=" + facing + ",half=lower]", center, 226, front, center, 226, front);
        part(parts, "oak_door[facing=" + facing + ",half=upper]", center, 227, front, center, 227, front);
        // Stepped eaves and a ridge produce a small pitched roof with no empty core.
        for (int offset = -4; offset <= 4; offset++) {
            int y = 230 + Math.min(3, 4 - Math.abs(offset));
            String material = offset == 0
                    ? "dark_oak_planks"
                    : roof + "[facing=" + (offset < 0 ? "east" : "west") + "]";
            part(parts, material, center + offset, y, minZ - 1, center + offset, y, maxZ + 1);
        }

        for (int z : new int[]{minZ, maxZ}) {
            part(parts, wall, center - 2, 230, z, center + 2, 230, z);
            part(parts, wall, center - 1, 231, z, center + 1, 231, z);
            part(parts, wall, center, 232, z, center, 232, z);
        }
    }

    private static void part(JsonArray parts, String block, int x1, int y1, int z1, int x2, int y2, int z2) {
        JsonObject part = new JsonObject();
        part.addProperty("block", block);
        part.add("from", point(x1, y1, z1));
        part.add("to", point(x2, y2, z2));
        parts.add(part);
    }

    private static JsonArray point(int x, int y, int z) {
        var point = new JsonArray();
        point.add(x);
        point.add(y);
        point.add(z);
        return point;
    }

    private static void put(StdioClient mcp, int region, String kind, String name, String note, String state,
            JsonElement data) {
        JsonObject entry = new JsonObject();
        entry.addProperty("op", "put");
        entry.addProperty("region", region);
        entry.addProperty("kind", kind);
        entry.addProperty("name", name);
        entry.addProperty("note", note);
        entry.addProperty("state", state);
        entry.add("data", data);
        mcp.call("project", entry.toString());
    }

    private static JsonObject get(StdioClient mcp, String kind, String name) {
        return mcp.call("project", "{\"op\":\"get\",\"kind\":\"" + kind + "\",\"name\":\"" + name + "\"}");
    }

    private static String build(ClientGameTestContext context, StdioClient mcp, String args, int expected) {
        DesignTest.reclaim(context, mcp);
        JsonObject receipt = mcp.call("build", args);
        DesignTest.approve(context, mcp);
        require(!receipt.has("excludedTotal") || receipt.get("excludedTotal").getAsInt() == 0,
                "City build excluded blocks: " + receipt);
        String id = receipt.get("action").getAsString();
        int planned = receipt.get("planned").getAsInt();
        if (expected < 0) {
            expected = planned;
            require(expected > 0, "City plan contains no edits");
        }

        for (int i = 0; i < 4; i++) {
            var status = mcp.call("action", "{\"op\":\"wait\",\"action\":\"" + id + "\"}");
            String phase = status.get("phase").getAsString();
            if (!phase.equals("queued") && !phase.equals("running")) {
                require(phase.equals("complete") && status.get("changed").getAsInt() == expected
                        && status.get("skipped").getAsInt() == 0 && status.get("unconfirmed").getAsInt() == 0,
                        "City build did not finish: " + status);
                HistoryProbe.awaitVerified(context);
                return id;
            }

            context.waitTicks(2);
        }
        throw new AssertionError("City build timed out: " + id);
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

}
