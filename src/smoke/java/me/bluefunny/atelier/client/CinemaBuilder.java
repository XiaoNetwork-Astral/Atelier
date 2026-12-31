package me.bluefunny.atelier.client;

import static me.bluefunny.atelier.port.CinemaSite.BLOCKS;
import static me.bluefunny.atelier.port.CinemaSite.BOUNDS;
import static me.bluefunny.atelier.port.CinemaSite.LABEL;
import static me.bluefunny.atelier.port.CinemaSite.MAX;
import static me.bluefunny.atelier.port.CinemaSite.MIN;
import static me.bluefunny.atelier.port.CinemaSite.SCREEN;
import static me.bluefunny.atelier.port.CinemaSite.VOLUME;
import static me.bluefunny.atelier.port.CinemaSite.at;
import static me.bluefunny.atelier.port.CinemaSite.reached;
import static me.bluefunny.atelier.port.CinemaSite.signal;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockBox;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.block.Block;

import me.bluefunny.atelier.protocol.ModelConnection;
import me.bluefunny.atelier.protocol.Values;

/** Uses the loaded player's session; the offline reply only keeps the instruction turn open. */
public final class CinemaBuilder {
    private static final Logger LOGGER = LoggerFactory.getLogger("AtelierPeer");
    private static final Block SCREEN_BLOCK = BuiltInRegistries.BLOCK
            .get(ResourceLocation.withDefaultNamespace("white_concrete"));
    private final String buildId = UUID.randomUUID().toString();
    private final OfflineTurn model = new OfflineTurn();
    private AtelierSession session;
    private CinemaEntityPlayer entities;
    private CompletableFuture<JsonObject> pending;
    private Stage stage = Stage.SITE;
    private int offset;
    private int pollDelay;
    private String undoId;

    private enum Stage {
        SITE,
        ORDER,
        CLAIM,
        CLAIMED,
        ENTITIES,
        READ,
        PLAN,
        PRESENT,
        APPROVE,
        BUILD,
        VERIFY,
        UNDO,
        FIND_UNDO,
        UNDO_RECEIPT,
        READBACK
    }

    public boolean tick(Minecraft client) {
        if (pending != null && !pending.isDone()) {
            return false;
        }
        switch (stage) {
            case SITE -> {
                session = AtelierClient.session();
                if (!reached("site") || !session.reviewAccessible() || !client.level.hasChunkAt(SCREEN)) {
                    return false;
                }
                session.connectApi(model);
                session.design().automatic(false);
                var anchors = session.anchors();
                anchors.clear();
                require(anchors.add(MIN) && anchors.extend(MAX), "Could not make cinema selection");
                require(anchors.all().stream().anyMatch(box -> MIN.equals(box.min()) && MAX.equals(box.max())),
                        "Selection does not cover the cinema site");
                stage = Stage.ORDER;
            }
            case ORDER -> {
                if (!session.reviewAccessible() || !session.link().idle()) {
                    return false;
                }
                var instruction = "Stage a cinema with a wide roof, framed screen, stepped seats and two lit wings.";
                require(session.send(instruction), "Cinema instruction was not accepted");
                stage = Stage.CLAIM;
            }
            case CLAIM -> {
                if (model.response == null) {
                    return false;
                }
                var claim = action("claim");
                var regions = new JsonArray();
                regions.add(session.anchors().lastId());
                claim.add("regions", regions);
                tool("atelier_action", claim);
                stage = Stage.CLAIMED;
            }
            case CLAIMED -> {
                var regions = reply().getAsJsonArray("regions");
                require(regions != null && regions.size() == 1
                        && regions.get(0).getAsInt() == session.anchors().lastId(),
                        "Cinema claim did not reserve the selected region");
                entities = new CinemaEntityPlayer(session);
                stage = Stage.ENTITIES;
            }
            case ENTITIES -> {
                if (!entities.tick()) {
                    return false;
                }
                survey();
                stage = Stage.READ;
            }
            case READ -> {
                var read = reply();
                var volume = read.getAsJsonObject("volume");
                require("world".equals(Values.text(read, "source", "")) && number(read, "totalCells") == VOLUME
                        && number(read, "offset") == offset && number(volume, "unknown") == 0,
                        "Cinema survey did not read the selected world at offset " + offset);
                int end = read.has("nextOffset") ? number(read, "nextOffset") : VOLUME;
                require(end > offset && end <= VOLUME && number(volume, "known") == end - offset,
                        "Cinema survey did not cover its complete page");
                if (end < VOLUME) {
                    offset = end;
                    survey();
                    return false;
                }
                tool("atelier_build", blueprint());
                stage = Stage.PLAN;
            }
            case PLAN -> {
                var receipt = reply();
                require(buildId.equals(Values.required(receipt, "action")) && phase(receipt).equals("preview")
                        && number(receipt, "planned") == BLOCKS && number(receipt, "changed") == 0,
                        "Cinema build was not a complete unwritten preview: " + receipt);
                tool("atelier_action", action("present"));
                stage = Stage.PRESENT;
            }
            case PRESENT -> {
                var presented = reply();
                require(Values.flag(presented, "presented", false), "Cinema design was not presented: " + presented);
                signal("presented");
                stage = Stage.APPROVE;
            }
            case APPROVE -> {
                if (!reached("approve") || !session.design().canApprove()) {
                    return false;
                }
                require(client.level.isEmptyBlock(SCREEN) && !session.design().canOverride(),
                        "Cinema approval must not start early or require a force override");
                session.design().approve();
                var reply = new JsonObject();
                reply.addProperty("role", "assistant");
                reply.addProperty("content", "The cinema design is ready for the player to review.");
                require(model.response.complete(reply), "Cinema instruction ended before player approval");
                stage = Stage.BUILD;
            }
            case BUILD -> {
                var receipt = poll("status", buildId);
                if (receipt == null || !settled(receipt)) {
                    return false;
                }
                checkReceipt(receipt, buildId, "complete", BLOCKS, 0);
                stage = Stage.VERIFY;
            }
            case VERIFY -> {
                if (session.results().active() || session.design().hasDraft()
                        || !client.level.getBlockState(SCREEN).is(SCREEN_BLOCK)) {
                    return false;
                }
                signal("native-complete");
                stage = Stage.UNDO;
            }
            case UNDO -> {
                if (!reached("undo")) {
                    return false;
                }
                // This is the player's Undo button entry, not the model's action tool or a world write.
                session.history(false);
                stage = Stage.FIND_UNDO;
            }
            case FIND_UNDO -> {
                var history = poll("list", null);
                if (history == null) {
                    return false;
                }
                for (var item : history.getAsJsonArray("actions")) {
                    var receipt = item.getAsJsonObject();
                    if (("Undo " + LABEL).equals(Values.text(receipt, "label", ""))) {
                        undoId = Values.required(receipt, "action");
                        stage = Stage.UNDO_RECEIPT;
                        break;
                    }
                }
            }
            case UNDO_RECEIPT -> {
                var receipt = poll("status", undoId);
                if (receipt == null || !settled(receipt)) {
                    return false;
                }
                checkReceipt(receipt, undoId, "conflict", BLOCKS - 1, 1);
                signal("native-undo");
                stage = Stage.READBACK;
            }
            case READBACK -> {
                return reached("restored") && client.level.hasChunkAt(SCREEN) && client.level.isEmptyBlock(SCREEN);
            }
        }
        return false;
    }

    private void survey() {
        var args = Values.box(BOUNDS);
        args.addProperty("offset", offset);
        args.addProperty("load", false);
        tool("atelier_section", args);
    }

    private JsonObject poll(String operation, String id) {
        if (pending != null) {
            return reply();
        }
        if (pollDelay > 0) {
            pollDelay--;
            return null;
        }
        var args = action(operation);
        if (id != null) {
            args.addProperty("action", id);
        }
        tool("atelier_action", args);
        pollDelay = 20;
        return null;
    }

    private void tool(String operation, JsonObject args) {
        pending = session.invoke(operation, args);
    }

    private JsonObject reply() {
        var envelope = pending.join();
        pending = null;
        var data = JsonParser.parseString(envelope.getAsJsonArray("content").get(0).getAsJsonObject()
                .get("text").getAsString()).getAsJsonObject();
        require(!envelope.has("isError") && !data.has("error"), "Cinema tool failed in " + stage + ": " + data);
        return data;
    }

    private static JsonObject action(String operation) {
        var args = new JsonObject();
        args.addProperty("op", operation);
        return args;
    }

    private static String phase(JsonObject receipt) {
        return Values.required(receipt, "phase");
    }

    private static boolean settled(JsonObject receipt) {
        return switch (phase(receipt)) {
            case "complete", "conflict", "stopped" -> number(receipt, "unconfirmed") == 0;
            default -> false;
        };
    }

    private static void checkReceipt(JsonObject receipt, String id, String phase, int changed, int skipped) {
        require(id.equals(Values.required(receipt, "action")) && phase.equals(phase(receipt))
                && number(receipt, "planned") == BLOCKS && number(receipt, "processed") == BLOCKS
                && number(receipt, "changed") == changed && number(receipt, "skipped") == skipped,
                "Unexpected cinema action receipt: " + receipt);
        LOGGER.info("Atelier cinema {} receipt: changed={}, skipped={}", phase, changed, skipped);
    }

    private static int number(JsonObject result, String name) {
        return result.get(name).getAsInt();
    }

    private JsonObject blueprint() {
        var parts = new JsonArray();
        box(parts, "polished_deepslate", 0, 0, 0, 48, 0, 44);
        for (int x : new int[]{0, 48}) {
            box(parts, "black_concrete", x, 1, 0, x, 19, 44);
        }
        box(parts, "black_concrete", 1, 1, 0, 47, 19, 0);
        box(parts, "black_concrete", 1, 5, 44, 47, 19, 44);
        box(parts, "black_concrete", 1, 1, 44, 21, 4, 44);
        box(parts, "black_concrete", 27, 1, 44, 47, 4, 44);
        box(parts, "deepslate_tiles", 0, 20, 0, 48, 20, 44);
        for (int z : new int[]{4, 12, 20, 28, 36, 40}) {
            box(parts, "polished_blackstone", 1, 19, z, 47, 19, z);
        }
        box(parts, "smooth_stone", 8, 1, 2, 40, 1, 7);
        box(parts, "gray_wool", 6, 4, 1, 42, 16, 1);
        box(parts, "white_concrete", 7, 5, 1, 41, 15, 1);
        for (int tier = 1; tier <= 5; tier++) {
            int front = 7 + 5 * tier;
            box(parts, "gray_concrete", 6, 1, front, 42, tier, front + 4);
            box(parts, "polished_blackstone_stairs[facing=south]", 22, tier, front, 26, tier, front);
            box(parts, "crimson_stairs[facing=south]", 6, tier + 1, front + 2, 21, tier + 1, front + 2);
            box(parts, "crimson_stairs[facing=south]", 27, tier + 1, front + 2, 42, tier + 1, front + 2);
        }
        for (int z = 37; z <= 40; z++) {
            int top = 41 - z;
            if (top > 1) {
                box(parts, "gray_concrete", 22, 1, z, 26, top - 1, z);
            }
            box(parts, "polished_blackstone_stairs[facing=north]", 22, top, z, 26, top, z);
        }
        for (int side : new int[]{1, -1}) {
            int edge = side == 1 ? 0 : 48;
            box(parts, "cyan_concrete", edge + side, 1, 6, edge + 5 * side, 1, 38);
            box(parts, "sea_lantern", edge + 3 * side, 1, 8, edge + 3 * side, 1, 36);
            box(parts, "sea_lantern", edge + 4 * side, 18, 3, edge + 4 * side, 18, 41);
            for (int z : new int[]{10, 18, 26, 34}) {
                box(parts, "quartz_pillar", edge + 2 * side, 2, z, edge + 2 * side, 5, z);
            }
            for (int[] rail : new int[][]{{10, 16}, {19, 24}, {27, 32}, {35, 38}}) {
                box(parts, "tinted_glass", edge + 5 * side, 2, rail[0], edge + 5 * side, 2, rail[1]);
            }
        }
        var args = new JsonObject();
        args.addProperty("label", LABEL);
        args.add("parts", parts);
        var options = new JsonObject();
        options.addProperty("request", buildId);
        args.add("options", options);
        return args;
    }

    private static void box(JsonArray parts, String material, int x, int y, int z, int x2, int y2, int z2) {
        var part = Values.box(BlockBox.of(at(Math.min(x, x2), y, z), at(Math.max(x, x2), y2, z2)));
        part.addProperty("block", "minecraft:" + material);
        parts.add(part);
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError("Atelier cinema: " + message);
        }
    }

    private static final class OfflineTurn implements ModelConnection {
        CompletableFuture<JsonObject> response;

        @Override
        public String provider() {
            return "Offline cinema fixture";
        }

        @Override
        public ModelConnection fork() {
            return new OfflineTurn();
        }

        @Override
        public CompletableFuture<JsonObject> complete(JsonArray history) {
            response = new CompletableFuture<>();
            return response;
        }

        @Override
        public void close() {
            if (response != null) {
                response.cancel(false);
            }
        }
    }
}
