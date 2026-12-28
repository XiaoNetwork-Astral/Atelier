package me.bluefunny.atelier.test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.HashSet;
import java.util.Set;

import com.google.gson.JsonObject;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestDedicatedServerContext;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;

import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.HistoryProbe;
import me.bluefunny.atelier.protocol.Values;

/** Exercises a real dimension transition on the dedicated test connection. */
final class DimensionHandoffTest {
    private static final Logger LOGGER = LoggerFactory.getLogger(DimensionHandoffTest.class);
    private static final BlockBox ROW = BlockBox.of(new BlockPos(4, 151, 3), new BlockPos(11, 151, 3));
    private static final Vec3 NETHER_ARRIVAL = new Vec3(8.5, 151.5, 7.5);
    private static final int BATCH_INTERVAL = 60;

    private record ReturnPoint(Vec3 position, float yaw, float pitch) {
    }

    private DimensionHandoffTest() {
    }

    static void run(ClientGameTestContext context, TestDedicatedServerContext server, StdioClient overworldMcp) {
        var connection = context.computeOnClient(client -> client.getConnection());
        var home = server.computeOnServer(game -> {
            var player = game.getPlayerList().getPlayers().getFirst();
            require(player.level() == game.overworld(), "Dimension test did not start in the Overworld");
            var nether = game.getLevel(Level.NETHER);
            require(nether != null, "Nether is unavailable in the dedicated test world");
            require(written(game.overworld()).isEmpty() && written(nether).isEmpty(),
                    "Dimension test row must start empty in both worlds");
            return new ReturnPoint(player.position(), player.getYRot(), player.getXRot());
        });

        var part = Values.box(ROW);
        part.addProperty("block", "sea_lantern");
        DesignTest.claimArea(context, overworldMcp, ROW.min(), ROW.max());
        var draft = overworldMcp.call("build", """
                {"label":"Dimension change with an unfinished row","options":{"pace":1,"interval":%d},"parts":[%s]}
                """.formatted(BATCH_INTERVAL, part));
        String id = draft.get("action").getAsString();
        require(draft.get("planned").getAsInt() == ROW.sizeX(), "Wrong dimension test plan: " + draft);
        DesignTest.approve(context, overworldMcp);
        var partial = awaitPartial(context, overworldMcp, id);
        var scope = HistoryProbe.scope(context);

        try {
            var beforeSwitch = server.computeOnServer(game -> {
                var player = game.getPlayerList().getPlayers().getFirst();
                var placed = written(game.overworld());
                require(placed.size() == partial.get("changed").getAsInt(),
                        "The partial receipt did not match the switch-time blocks: " + partial + " / " + placed);
                teleport(player, game.getLevel(Level.NETHER), NETHER_ARRIVAL, home.yaw(), home.pitch());
                return placed;
            });

            awaitWorld(context, connection, Level.NETHER);
            try (var netherMcp = reconnect(context, server)) {
                require(HistoryProbe.scope(context).equals(scope),
                        "Tool-only session changed identity entering Nether");
                var hidden = netherMcp.raw("action", actionArgs("status", id));
                require(hidden.has("isError") && hidden.get("isError").getAsBoolean()
                        && StdioClient.read(hidden, 0).get("error").getAsString()
                                .contains("No action with that id in this project"),
                        "The original action was visible in the Nether: " + hidden);
                verifyNetherAir(netherMcp);
                context.waitTicks(BATCH_INTERVAL + 5);
                server.runOnServer(game -> {
                    require(Level.NETHER.equals(game.getPlayerList().getPlayers().getFirst().level().dimension()),
                            "Player did not stay in the Nether for the dispatch interval");
                    require(written(game.overworld()).equals(beforeSwitch),
                            "The old action added blocks after leaving the Overworld");
                    require(written(game.getLevel(Level.NETHER)).isEmpty(), "Old action changed the Nether row");
                });

                returnHome(server, home);
                awaitWorld(context, connection, Level.OVERWORLD);
            }

            try (var resumed = reconnect(context, server)) {
                require(HistoryProbe.scope(context).equals(scope), "Tool-only session changed identity on return");
                verifyStopped(resumed, id, beforeSwitch);
                server.runOnServer(game -> require(written(game.overworld()).equals(beforeSwitch),
                        "Returning to the Overworld resumed the old action"));
                VisitPermissionTest.run(context, server, resumed);
            }

            LOGGER.info("Dedicated dimension handoff kept {} of {} cells and wrote none in the Nether (action {})",
                    beforeSwitch.size(), ROW.sizeX(), id);
        } finally {
            returnHome(server, home);
        }
    }

    private static JsonObject awaitPartial(ClientGameTestContext context, StdioClient mcp, String id) {
        for (int i = 0; i < 40; i++) {
            var status = mcp.call("action", actionArgs("status", id));
            String phase = status.get("phase").getAsString();
            int changed = status.get("changed").getAsInt();
            require(phase.equals("queued") || phase.equals("running"), "Finished before dimension switch: " + status);
            if (changed > 0 && status.get("unconfirmed").getAsInt() == 0) {
                require(changed < ROW.sizeX() && status.get("processed").getAsInt() == changed
                        && status.get("skipped").getAsInt() == 0,
                        "No clean partial receipt before changing dimensions: " + status);
                return status;
            }

            context.waitTick();
        }
        throw new AssertionError("Dimension test did not obtain confirmed changes before switching: " + id);
    }

    private static void verifyNetherAir(StdioClient mcp) {
        var args = Values.box(ROW);
        args.addProperty("mode", "match");
        args.addProperty("block", "air");
        var survey = mcp.call("survey", args.toString());
        require(survey.get("unknown").getAsInt() == 0 && survey.get("matched").getAsInt() == ROW.sizeX(),
                "Could not confirm the untouched Nether row: " + survey);
    }

    private static void verifyStopped(StdioClient mcp, String id, Set<BlockPos> beforeSwitch) {
        var status = mcp.call("action", actionArgs("status", id));
        require(id.equals(status.get("action").getAsString()) && "stopped".equals(status.get("phase").getAsString())
                && status.get("changed").getAsInt() == beforeSwitch.size()
                && status.get("processed").getAsInt() == beforeSwitch.size()
                && status.get("planned").getAsInt() == ROW.sizeX()
                && status.get("skipped").getAsInt() == 0 && status.get("unconfirmed").getAsInt() == 0
                && status.has("reason") && status.get("reason").getAsString().contains("Owner left the world"),
                "Overworld progress was not verified after returning: " + status);
        var details = mcp.call("action", actionArgs("details", id));
        var locations = new HashSet<BlockPos>();

        for (var item : details.getAsJsonArray("changes")) {
            var cell = item.getAsJsonObject();
            require(locations.add(Values.point(cell, "at")) && "minecraft:air".equals(cell.get("from").getAsString())
                    && "minecraft:sea_lantern".equals(cell.get("to").getAsString()),
                    "Unexpected or duplicate block in the returned action detail: " + cell);
        }

        require(locations.equals(beforeSwitch) && !details.has("nextOffset"),
                "Returned action detail did not match the switch-time blocks: " + details);
    }

    private static Set<BlockPos> written(ServerLevel level) {
        var locations = new HashSet<BlockPos>();
        for (var pos : ROW) {
            var state = level.getBlockState(pos);
            require(state.isAir() || state.is(Blocks.SEA_LANTERN), "Unexpected state at " + pos + ": " + state);
            if (state.is(Blocks.SEA_LANTERN)) {
                locations.add(pos.immutable());
            }
        }

        return locations;
    }

    private static void teleport(ServerPlayer player, ServerLevel target, Vec3 pos, float yaw, float pitch) {
        require(player.teleportTo(target, pos.x, pos.y, pos.z, Set.of(), yaw, pitch, false)
                && player.level() == target,
                "Server player did not enter " + target.dimension().location());
    }

    private static void returnHome(TestDedicatedServerContext server, ReturnPoint home) {
        server.runOnServer(game -> {
            var players = game.getPlayerList().getPlayers();
            if (!players.isEmpty() && players.getFirst().level() != game.overworld()) {
                teleport(players.getFirst(), game.overworld(), home.position(), home.yaw(), home.pitch());
            }
        });
    }

    private static void awaitWorld(ClientGameTestContext context, ClientPacketListener connection,
            ResourceKey<Level> world) {
        context.waitFor(client -> client.level != null && world.equals(client.level.dimension())
                && client.getConnection() == connection && !AtelierClient.session().connected(), 200);
    }

    static StdioClient reconnect(ClientGameTestContext context, TestDedicatedServerContext server) {
        RiverTest.awaitAxiom(context, server);
        var descriptor = context.computeOnClient(client -> {
            var session = AtelierClient.session();
            try {
                session.connectMcp();
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }

            return session.descriptor().toAbsolutePath();
        });
        return new StdioClient(context, descriptor);
    }

    private static String actionArgs(String operation, String id) {
        return "{\"op\":\"" + operation + "\",\"action\":\"" + id + "\"}";
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
