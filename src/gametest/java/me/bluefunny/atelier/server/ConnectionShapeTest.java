package me.bluefunny.atelier.server;

import java.util.LinkedHashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CrossCollisionBlock;
import net.minecraft.world.level.block.WallBlock;
import net.minecraft.world.level.block.state.properties.WallSide;

import me.bluefunny.atelier.edit.BuildPlan;
import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.protocol.Values;

public final class ConnectionShapeTest {
    private final ServerPlayer player;
    private final Worksite site;
    private final UUID conversation = UUID.randomUUID();
    private final UUID task = UUID.randomUUID();
    private UUID id = UUID.randomUUID();
    private final Set<String> ids = new LinkedHashSet<>();
    private static final BlockPos A = new BlockPos(15, 158, 3);
    private static final BlockPos B = A.east();
    private static final BlockPos WALL = A.south(3);

    private ConnectionShapeTest(ServerPlayer player) {
        this.player = player;
        site = new Worksite(player);
    }

    public static void run(ClientGameTestContext context, TestSingleplayerContext world) {
        var server = world.getServer();
        var fixture = server.computeOnServer(s -> new ConnectionShapeTest(s.getPlayerList().getPlayers().getFirst()));
        try {
            server.runOnServer(s -> fixture.first());
            fixture.waitForCommit(context, world);
            server.runOnServer(s -> fixture.remove());
            fixture.waitForCommit(context, world);
            server.runOnServer(s -> fixture.boundary());
        } finally {
            server.runOnServer(s -> {
                SelectionAccess.leave(fixture.player.getUUID());
                fixture.site.stop("end shape test");
            });
        }
    }

    private void first() {
        var level = player.level();
        level.setBlock(A, Blocks.OAK_FENCE.defaultBlockState(), 2);
        level.setBlock(A.west(), Blocks.OAK_FENCE.defaultBlockState(), 2);
        AccessTest.claim(site, player, conversation, task, A, B, B.east(), WALL, WALL.east(), WALL.west(),
                WALL.above());
        add(B, "oak_fence[east=false]");
        add(B.east(), "oak_fence");
        add(WALL, "stone_brick_wall");
        add(WALL.east(), "stone");
        add(WALL.west(), "stone");
        add(WALL.above(), "stone");
        var proposed = site.projection(args());
        require(proposed.get(A).getValue(CrossCollisionBlock.EAST), "Existing player fence missing");
        require(!proposed.containsKey(A.west()), "Neighbor outside claim");
        require(!proposed.get(B).getValue(CrossCollisionBlock.EAST), "Explicit false lost");
        require(proposed.get(B.east()).getValue(CrossCollisionBlock.WEST), "Second action not connected");
        require(proposed.get(WALL).getValue(WallBlock.EAST) == WallSide.TALL, "Missing wall cap");
        require(!level.getBlockState(A).getValue(CrossCollisionBlock.EAST), "Projection mutated the world");
        commit();
    }

    private void remove() {
        var level = player.level();
        require(level.getBlockState(A).getValue(CrossCollisionBlock.EAST), "First half not connected");
        require(!level.getBlockState(B).getValue(CrossCollisionBlock.EAST), "Pinned false lost on write");
        add(B, "air");
        add(WALL.above(), "air");
        var proposed = site.projection(args());
        require(!proposed.get(A).getValue(CrossCollisionBlock.EAST), "Removal did not disconnect west");
        require(!proposed.get(B.east()).getValue(CrossCollisionBlock.WEST), "Removal did not disconnect east");
        require(proposed.get(WALL).getValue(WallBlock.EAST) == WallSide.LOW
                && !proposed.get(WALL).getValue(WallBlock.UP),
                "No straight low wall after removal");
        commit();
    }

    private void boundary() {
        var level = player.level();
        require(!level.getBlockState(A).getValue(CrossCollisionBlock.EAST), "Stale physical connection");
        AccessTest.claim(site, player, conversation, task, B);
        var masks = new JsonObject();
        masks.add("read_only", new JsonArray());
        var hidden = new JsonArray();
        hidden.add(Values.box(BlockBox.of(A)));
        masks.add("private", hidden);
        SelectionAccess.install(level, player.getUUID(), masks);
        add(B, "spruce_fence");
        var proposed = site.projection(args());
        require(proposed.size() == 1 && !proposed.get(B).getValue(CrossCollisionBlock.WEST),
                "Private neighbor exposed");
        require(proposed.get(B).getValue(CrossCollisionBlock.EAST), "Readable neighbor outside claim ignored");

        var review = args();
        review.add("actions", AtelierPackets.designActions(ids));
        require(site.design(player, "design_present", review).has("presented"), "Private edge blocked submission");
        level.setBlock(B.east(), Blocks.AIR.defaultBlockState(), 2);
        require(!site.design(player, "design_approve", review).has("started"), "Approved changed connection");
    }

    private JsonObject args() {
        var args = new JsonObject();
        args.addProperty("conversation", conversation.toString());
        args.addProperty("agent", "Codex@" + conversation);
        args.addProperty("review", id.toString());
        args.addProperty("version", id.toString());
        return args;
    }

    private void add(BlockPos pos, String state) {
        var args = args();
        args.addProperty("request", UUID.randomUUID().toString());
        var part = Values.box(BlockBox.of(pos));
        part.addProperty("block", state);
        var parts = new JsonArray();
        parts.add(part);
        args.add("parts", parts);
        var result = site
                .submit(player, args, () -> CompletableFuture.completedFuture(BuildPlan.parse(player.level(), args)))
                .join();
        require(result.has("action"), result.toString());
        ids.add(Values.required(result, "action"));
    }

    private void commit() {
        var review = args();
        review.add("actions", AtelierPackets.designActions(ids));
        require(site.design(player, "design_present", review).has("presented"), "Presentation rejected");
        require(site.design(player, "design_approve", review).has("started"), "Design approval rejected");
    }

    private void waitForCommit(ClientGameTestContext context, TestSingleplayerContext world) {
        for (int i = 0; i < 120; i++) {
            if (world.getServer().computeOnServer(s -> {
                site.tick();
                for (var action : ids) {
                    var query = args();
                    query.addProperty("action", action);
                    var receipt = site.action(player, query);
                    if (!Values.text(receipt, "phase", "").equals("complete")) {
                        return false;
                    }
                }

                id = UUID.randomUUID();
                ids.clear();
                return true;
            })) {
                return;
            }

            context.waitTick();
        }
        throw new AssertionError("Shape commit timed out");
    }

    private static void require(boolean check, String why) {
        if (!check) {
            throw new AssertionError(why);
        }
    }
}
