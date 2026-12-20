package me.bluefunny.atelier.client;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestServerContext;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;

import me.bluefunny.atelier.protocol.ModelConnection;

public final class StageTest {
    private final ClientGameTestContext ctx;
    private final TestServerContext server;
    private final AtelierSession session = AtelierClient.session();
    private final Design design = session.design();
    private final Anchors anchors = session.anchors();
    private final Model model = new Model();

    private StageTest(ClientGameTestContext ctx, TestServerContext server) {
        this.ctx = ctx;
        this.server = server;
    }
    public static void run(ClientGameTestContext ctx, TestServerContext server) {
        var test = new StageTest(ctx, server);
        test.setup();
        test.modeChanges();
        ctx.runOnClient(c -> test.session.disconnect());
    }
    private static final class Model implements ModelConnection {
        final List<JsonArray> turns = new ArrayList<>();
        CompletableFuture<JsonObject> response;
        public String provider() {
            return "Stage fixture";
        }
        public ModelConnection fork() {
            return new Model();
        }
        public CompletableFuture<JsonObject> complete(JsonArray history) {
            turns.add(history.deepCopy());
            return response = new CompletableFuture<>();
        }
        void done() {
            var answer = new JsonObject();
            answer.addProperty("role", "assistant");
            answer.addProperty("content", "ok");
            require(response.complete(answer), "No active turn");
        }
        public void close() {
            if (response != null)
                response.cancel(false);
        }
    }
    private static void require(boolean ok, String why) {
        if (!ok)
            throw new AssertionError(why);
    }
    private JsonObject tool(String name, String payload) {
        return ConversationTest.tool(ctx, session, name, payload);
    }
    private JsonObject ok(String name, String payload) {
        var result = tool(name, payload);
        require(!result.has("isError"), name + " " + result);
        return result;
    }
    private JsonObject action(String op) {
        return ok("action", "{'op':'" + op + "'}");
    }
    private void setup() {
        ctx.runOnClient(c -> {
            session.connectApi(model);
            anchors.clear();
            anchors.add(new BlockPos(0, 160, 0));
            anchors.extend(new BlockPos(31, 190, 31));
        });
        ctx.waitFor(c -> session.link().idle(), 80);
    }
    private void claim() {
        ConversationTest.claim(ctx, session, anchors.lastId());
    }
    private void modeChanges() {
        var pos = new BlockPos(1, 161, 2);
        String write = "{'parts':[{'from':[1,161,2],'block':'stone'}]}";
        ctx.runOnClient(c -> require(session.send("test"), "Task rejected"));
        ctx.waitFor(c -> session.busy() && model.response != null, 80);
        claim();
        ok("build", write);
        ctx.runOnClient(c -> {
            design.automatic(true);
            design.projectionVisible(true);
            require(!design.projectionVisible() && !design.ready() && !design.canApprove(), "Automatic preview leaked");
            design.automatic(false);
            require(design.projected() && !design.ready(), "Switch delivered an unfinished stage");
        });
        require(action("present").toString().contains("awaitingPlayer"), "No manual approval");
        ctx.runOnClient(c -> {
            require(session.busy() && !design.ready() && !session.waitingForPlayer(),
                    "Grey review buttons during response");
            model.done();
        });
        ctx.waitFor(c -> design.ready() && design.canApprove() && !session.busy(), 80);
        ctx.runOnClient(c -> {
            require(c.level.isEmptyBlock(pos), "Premature world mutation");
            design.automatic(true);
            require(!design.ready() && !design.projectionVisible(), "Automatic review");
        });
        ctx.waitFor(c -> !design.hasDraft(), 80);
        ctx.runOnClient(c -> design.automatic(false));
        ctx.waitFor(c -> c.level.getBlockState(pos).is(Blocks.STONE) && !anchors.hasLocks(), 120);
        claim();
        ctx.runOnClient(c -> design.automatic(true));
        String next = write.replace("[1,", "[2,");
        ok("survey", "{'from':[2,161,2],'options':{'source':'world'}}");
        server.runOnServer(s -> s.overworld().setBlock(pos.east(), Blocks.GOLD_BLOCK.defaultBlockState(), 2));
        require(tool("build", next).toString().contains("world_changed"), "Unnoticed site change");
        ok("survey", "{'from':[2,161,2],'options':{'source':'world'}}");
        ok("build", next);
        var receipt = action("present");
        require(receipt.toString().contains("started") && !receipt.toString().contains("awaitingPlayer"),
                "Retry incorrectly required approval " + receipt);
        ctx.waitFor(c -> c.level.getBlockState(pos.east()).is(Blocks.STONE) && !anchors.hasLocks(), 120);
        ctx.runOnClient(c -> design.automatic(false));
    }
}
