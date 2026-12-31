package me.bluefunny.atelier.test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;

import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.HistoryProbe;
import me.bluefunny.atelier.protocol.Values;

final class FurnitureTest {
    private static final String MOD = "mcwfurnitures";
    private static final BlockBox FILL = BlockBox.of(new BlockPos(10, 288, 1), new BlockPos(21, 288, 10));
    private static final BlockBox FIXTURE = BlockBox.of(FILL.min().offset(-1, -1, -1), FILL.max().offset(1, 1, 1));
    private static final BlockPos MARKER = FILL.min().west();
    private static final int CELLS = FILL.sizeX() * FILL.sizeZ();

    private FurnitureTest() {
    }

    static void run(ClientGameTestContext context, TestSingleplayerContext world) {
        var mod = FabricLoader.getInstance().getModContainer(MOD)
                .orElseThrow(() -> new AssertionError("Install Macaw's Furniture 3.4.1 for Fabric 1.21.8"));
        var version = mod.getMetadata().getVersion().getFriendlyString();
        require("3.4.1".equals(version), "Expected Macaw's Furniture 3.4.1, found " + version);

        var server = world.getServer();
        var furniture = server.computeOnServer(game -> placeFurniture(game.overworld()));
        context.waitFor(client -> furniture.entrySet().stream()
                .allMatch(entry -> client.level.getBlockState(entry.getKey()) == entry.getValue()), 100);

        var session = AtelierClient.session();
        var descriptor = context.computeOnClient(client -> {
            try {
                session.connectMcp();
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
            session.anchors().clear();
            session.design().automatic(false);
            return session.descriptor().toAbsolutePath();
        });
        try (var mcp = new StdioClient(context, descriptor)) {
            if (mcp.call("context", "{}").get("constructionPaused").getAsBoolean()) {
                WorkflowTest.resume(context, mcp);
            }
            DesignTest.claimArea(context, mcp, FILL.min(), FILL.max());
            mcp.reread(FILL.min(), FILL.max());
            var draft = mcp.call("build", """
                    {"label":"End stone backfill","parts":[{"from":%s,"to":%s,"block":"minecraft:end_stone"}]}
                    """.formatted(Values.point(FILL.min()), Values.point(FILL.max())));
            require(draft.get("planned").getAsInt() == CELLS, "Backfill omitted cells from the design: " + draft);
            String action = draft.get("action").getAsString();

            DesignTest.present(context, mcp);
            server.runOnServer(game -> verifyWorld(game.overworld(), furniture, false, "Before approval"));
            DesignTest.approvePresented(context);
            await(context, mcp, action);
            server.runOnServer(game -> verifyWorld(game.overworld(), furniture, true, "Backfill"));

            var inverse = HistoryProbe.playerAction(context, """
                    {"op":"undo","action":"%s"}
                    """.formatted(action));
            require(!inverse.has("error") && inverse.has("action") && inverse.get("planned").getAsInt() == CELLS,
                    "Undo did not admit every backfill cell: " + inverse);
            String undo = inverse.get("action").getAsString();
            require(!action.equals(undo), "Undo did not have its own write receipt: " + inverse);
            await(context, mcp, undo);
            server.runOnServer(game -> verifyWorld(game.overworld(), furniture, false, "Undo"));
            DesignTest.release(context, mcp);
        } finally {
            context.runOnClient(client -> session.disconnect());
        }
    }

    private static Map<BlockPos, BlockState> placeFurniture(ServerLevel level) {
        var spruce = furniture("spruce_modern_chair");
        var rows = List.of(spruce, spruce, furniture("dark_oak_modern_chair"), furniture("dark_oak_modern_desk"));
        for (var pos : FIXTURE) {
            if (!level.getBlockState(pos).isAir()) {
                throw new AssertionError("Furniture fixture requires empty space at " + pos.toShortString());
            }
        }
        for (var pos : FIXTURE) {
            if (pos.getY() == FIXTURE.min().getY()) {
                level.setBlockAndUpdate(pos, Blocks.STONE.defaultBlockState());
            }
        }
        level.setBlockAndUpdate(MARKER, Blocks.GOLD_BLOCK.defaultBlockState());

        var placed = new HashMap<BlockPos, BlockState>();
        for (int row = 0; row < rows.size(); row++) {
            var state = rows.get(row);
            if (!state.hasBlockEntity() || !(state.getBlock() instanceof EntityBlock factory)) {
                throw new AssertionError("Furniture no longer advertises a block entity: " + state);
            }
            // Leave room around each piece and put two columns on each side of the chunk seam.
            for (int column = 0; column < 4; column++) {
                var pos = FILL.min().offset(1 + 3 * column, 0, 3 * row);
                if (!state.canSurvive(level, pos) || !level.setBlockAndUpdate(pos, state)
                        || level.getBlockState(pos) != state) {
                    throw new AssertionError("Could not place " + state + " at " + pos.toShortString());
                }
                if (factory.newBlockEntity(pos, state) != null || hasEntity(level, pos)) {
                    throw new AssertionError("Expected furniture with a null entity factory: " + state + " at "
                            + pos.toShortString());
                }
                placed.put(pos, state);
            }
        }
        return placed;
    }

    private static BlockState furniture(String name) {
        var id = ResourceLocation.fromNamespaceAndPath(MOD, name);
        return BuiltInRegistries.BLOCK.getOptional(id)
                .orElseThrow(() -> new AssertionError("Missing registered furniture block " + id)).defaultBlockState();
    }

    private static boolean hasEntity(ServerLevel level, BlockPos pos) {
        return level.getChunkAt(pos).getBlockEntity(pos, LevelChunk.EntityCreationType.CHECK) != null;
    }

    private static void verifyWorld(ServerLevel level, Map<BlockPos, BlockState> furniture, boolean filled,
            String stage) {
        for (var pos : FIXTURE) {
            BlockState expected;
            if (filled && FILL.contains(pos)) {
                expected = Blocks.END_STONE.defaultBlockState();
            } else if (pos.getY() == FIXTURE.min().getY()) {
                expected = Blocks.STONE.defaultBlockState();
            } else if (pos.equals(MARKER)) {
                expected = Blocks.GOLD_BLOCK.defaultBlockState();
            } else {
                expected = furniture.getOrDefault(pos, Blocks.AIR.defaultBlockState());
            }
            var actual = level.getBlockState(pos);
            if (actual != expected || hasEntity(level, pos)) {
                throw new AssertionError(stage + " at " + pos.toShortString() + ": expected " + expected
                        + " with no block entity, found " + actual);
            }
        }
    }

    private static void await(ClientGameTestContext context, StdioClient mcp, String id) {
        var status = mcp.call("action", """
                {"op":"wait","action":"%s"}
                """.formatted(id));
        HistoryProbe.awaitVerified(context);
        require("complete".equals(status.get("phase").getAsString()) && status.get("changed").getAsInt() == CELLS
                && status.get("processed").getAsInt() == CELLS && status.get("skipped").getAsInt() == 0
                && status.get("unconfirmed").getAsInt() == 0, "Incomplete furniture action: " + status);

        var details = mcp.call("action", """
                {"op":"details","action":"%s","options":{"limit":%d}}
                """.formatted(id, CELLS));
        var positions = new HashSet<BlockPos>();
        for (var entry : details.getAsJsonArray("changes")) {
            var pos = Values.point(entry.getAsJsonObject(), "at");
            if (!FILL.contains(pos) || !positions.add(pos)) {
                throw new AssertionError("Unexpected or duplicate furniture action write at " + pos.toShortString());
            }
        }
        require(positions.size() == CELLS && !details.has("nextOffset"), "Furniture action lost writes: " + details);
    }

    private static void require(boolean success, String message) {
        if (!success) {
            throw new AssertionError(message);
        }
    }
}
