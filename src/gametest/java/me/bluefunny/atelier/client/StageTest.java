package me.bluefunny.atelier.client;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestServerContext;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;

import me.bluefunny.atelier.client.ui.ConnectionScreenTest;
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
        test.schedule();
        test.stalled();
        test.repairs();
        test.protectedRepairs();
        test.independentChecks();
        test.overlappingChecks();
        test.revisedTicket();
        test.declineRenewal();
        ctx.runOnClient(c -> test.session.disconnect());
    }

    static final class Model implements ModelConnection {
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
            if (response != null) {
                response.cancel(false);
            }
        }
    }

    private static void require(boolean ok, String why) {
        if (!ok) {
            throw new AssertionError(why);
        }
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

    private void startTurn() {
        int count = ctx.computeOnClient(c -> model.turns.size());
        ctx.runOnClient(c -> require(session.send("plan"), "Task rejected"));
        ctx.waitFor(c -> session.busy() && model.turns.size() == count + 1, 80);
    }

    private void complete() {
        ctx.runOnClient(c -> model.done());
    }

    private void schedule() {
        String a = "{'id':'a','title':'外墙'}";
        String b = "{'id':'b','title':'屋顶'}";
        String lights = "{'id':'lights','title':'照明'}";
        String write = "{'parts':[{'from':[3,161,2],'block':'stone'}]}";
        var plan = session.tasks();
        int before = ctx.computeOnClient(c -> model.turns.size());
        startTurn();
        claim();
        ok("task", "{'op':'set','steps':[" + a + "," + b + "]}");
        ok("task", "{'op':'set','steps':[" + a + "," + b + "]}");
        ConnectionScreenTest.schedule(ctx);
        ok("build", write);
        action("present");
        ok("task", "{'op':'set','steps':[" + lights + "," + a + "," + b + "]}");
        ctx.runOnClient(c -> require(plan.active().equals("a") && !design.canApprove(), "Stage binding changed"));
        complete();
        ctx.waitFor(c -> design.canApprove(), 80);
        ctx.runOnClient(c -> design.approve());
        ctx.waitFor(c -> plan.completed() == 1 && session.busy(), 160);
        ctx.waitTicks(108);
        ctx.runOnClient(c -> {
            require(anchors.hasLocks() && session.runState() == AtelierSession.RunState.WORKING,
                    "Between stages the job became idle");
            require(plan.active().equals("lights") && session.snapshot().steps().get(1).receipt() != null,
                    "Active stage or archive does not match receipt");
            design.automatic(true);
        });

        ok("build", write.replace("[3,", "[4,"));
        require(action("present").toString().contains("started"), "No automatic second stage");
        complete();
        ctx.waitFor(c -> plan.completed() == 2 && session.busy(), 160);
        ctx.runOnClient(c -> require(plan.active().equals("b") && !design.ready(), "Bad next stage"));
        ok("build", write.replace("[3,", "[5,"));
        action("present");
        complete();
        ctx.waitFor(c -> plan.completed() == 3 && session.busy(), 160);
        complete();
        ctx.waitFor(c -> !session.busy() && !anchors.hasLocks(), 120);
        ctx.runOnClient(c -> {
            require(model.turns.size() == before + 4 && !plan.running(), "Unexpected continuation count");
            require(c.level.getBlockState(new BlockPos(5, 161, 2)).is(Blocks.STONE), "Last stage missing");
            design.automatic(false);
        });
    }

    private void stalled() {
        int before = ctx.computeOnClient(c -> model.turns.size());
        startTurn();
        claim();
        ok("task", "{'op':'set','steps':[{'id':'d','title':'unfinished'}]}");
        complete();
        ctx.waitFor(c -> model.turns.size() == before + 2, 80);
        complete();
        ctx.waitFor(c -> session.tasks().paused() && !anchors.hasLocks() && !session.busy(), 120);
        ctx.runOnClient(c -> require(model.turns.size() == before + 2, "Stalled task loop"));
    }

    private void damage(BlockPos min, BlockPos max, Block material) {
        ctx.waitFor(
                c -> !session.results().building() && !design.hasDraft() && c.level.getBlockState(max).is(Blocks.STONE),
                500);
        server.runOnServer(s -> {
            for (var pos : BlockPos.betweenClosed(min, max)) {
                s.overworld().setBlock(pos.immutable(), material.defaultBlockState(), 2);
            }
        });
    }

    private String repairTicket(int count) {
        return repairReport(count).get("ticket").getAsString();
    }

    private JsonObject repairReport(int count) {
        ctx.waitFor(c -> session.busy() && model.response != null && !model.response.isDone(), 160);
        return ctx.computeOnClient(c -> {
            var entry = model.turns.getLast().asList().getLast().getAsJsonObject();
            var input = JsonParser.parseString(entry.get("content").getAsString()).getAsJsonObject();
            String prompt = input.get("text").getAsString();
            require(prompt.contains("自动验收"), "Expected a repair report: " + prompt);
            var report = JsonParser.parseString(prompt.substring(prompt.indexOf('{')))
                    .getAsJsonObject();
            require(report.get("remaining").getAsInt() == count, "Wrong defect count: " + report);
            return report;
        });
    }

    private void requestRenewal() {
        var report = repairReport(1);
        require(report.get("rounds").getAsInt() == 3 && report.get("roundsLeft").getAsInt() == 0,
                "Unexpected round limit " + report);
        var result = ok("action", "{'op':'repair','ticket':'" + report.get("ticket").getAsString() + "'}");
        require(result.toString().contains("waitingForPlayer"), "Fourth repair did not ask for permission " + result);
        complete();
        ctx.waitFor(c -> session.team().question() != null && !session.busy(), 120);
        ctx.runOnClient(c -> require(session.runState() == AtelierSession.RunState.APPROVAL && anchors.hasLocks()
                && !design.hasDraft(), "Renewal released the job or staged an unapproved repair"));
    }

    private void repairs() {
        var min = new BlockPos(0, 179, 0);
        var max = new BlockPos(31, 190, 31);
        startTurn();
        claim();
        ok("task", "{'op':'set','steps':[{'id':'verify','title':'修复施工'}]}");
        ok("build", "{'parts':[{'from':[0,179,0],'to':[31,190,31],'block':'stone'}]}");
        action("present");
        complete();
        ctx.waitFor(c -> design.canApprove(), 80);
        ctx.runOnClient(c -> design.approve());
        damage(min, max, Blocks.AIR);
        String previous = "";

        for (int round = 0; round < 4; round++) {
            int count = round == 0 ? 12288 : 1;
            String ticket = repairTicket(count);
            require(!ticket.equals(previous), "Reused repair ticket");
            previous = ticket;
            if (round == 0) {
                var tail = ok("action", "{'op':'repair_page','ticket':'" + ticket + "','options':{'offset':12280}}");
                require(tail.toString().contains("minecraft:stone") && !tail.toString().contains("nextOffset"),
                        "Missing last page " + tail);
            }

            ok("action", "{'op':'repair','ticket':'" + ticket + "'}");
            ctx.runOnClient(c -> require(design.size() == count && !design.ready(), "Missing repair preview"));
            var receipt = action("present");
            complete();
            if (round == 0 || round == 3) {
                ctx.waitFor(c -> design.canApprove(), 80);
                ctx.runOnClient(c -> {
                    require(c.level.isEmptyBlock(min) && design.projectionVisible(), "Repair before review");
                    design.approve();
                });
            } else {
                require(receipt.toString().contains("started") && !receipt.toString().contains("awaitingPlayer"),
                        "Auto repair waited");
            }

            if (round != 3) {
                damage(min, min, Blocks.AIR);
                if (round == 0) {
                    ctx.runOnClient(c -> design.automatic(true));
                }
            }

            if (round == 2) {
                requestRenewal();
                ctx.runOnClient(c -> {
                    design.automatic(false);
                    session.team().question().answer(0);
                });
            }
        }

        ctx.waitFor(c -> session.busy() && session.tasks().completed() == 1, 160);
        complete();
        ctx.waitFor(c -> !session.busy() && !anchors.hasLocks(), 120);
        ctx.runOnClient(
                c -> require(session.results().residuals().isEmpty() && c.level.getBlockState(max).is(Blocks.STONE),
                        "False residual after repairs"));
    }

    private void protectedRepairs() {
        for (int i = 0; i < 2; i++) {
            var min = new BlockPos(0, 169 + i, 0);
            var max = new BlockPos(16, 169 + i, 18);
            startTurn();
            claim();
            ctx.runOnClient(c -> design.automatic(true));
            String guard = i == 0 ? "'protect':['gold_block']" : "'options':{'depends':[[20,170,20]]}";
            ok("build", "{" + guard + ",'parts':[{'from':[0," + min.getY() + ",0],'to':[16," + min.getY()
                    + ",18],'block':'stone'}]}");
            action("present");
            complete();
            damage(min, max, i == 0 ? Blocks.GOLD_BLOCK : Blocks.AIR);
            if (i == 1) {
                server.runOnServer(s -> s.overworld().setBlock(new BlockPos(20, 170, 20),
                        Blocks.GOLD_BLOCK.defaultBlockState(), 2));
            }

            var blocked = repairReport(323);
            require(blocked.get("blocked").getAsInt() == 323, "Unguarded repair targets " + blocked);
            var ticket = blocked.get("ticket").getAsString();
            var refused = tool("action", "{'op':'repair','ticket':'" + ticket + "'}");
            require(refused.has("isError"), "Bypassed repair protection " + refused);
            ok("action", "{'op':'repair_end','ticket':'" + ticket + "','reason':'保护条件或依赖已变化，需重新核对'}");
            complete();
            ctx.waitFor(c -> !anchors.hasLocks(), 160);
            int residuals = 323 * (i + 1);
            ctx.runOnClient(c -> require(
                    !session.busy() && !design.hasDraft() && session.results().residuals().size() == residuals,
                    "Repaired through protection or dependency, residuals " + session.results().residuals().size()));
        }
    }

    private void independentChecks() {
        startTurn();
        claim();
        for (int i = 0; i < 2; i++) {
            ok("build", "{'parts':[{'from':[" + i + ",174,0],'block':'stone'}]}");
            action("present");
        }

        complete();
        var min = new BlockPos(0, 174, 0);
        damage(min, min.east(), Blocks.AIR);
        var first = repairTicket(1);
        ok("action", "{'op':'repair_end','ticket':'" + first + "','reason':'保留第一处差异待复核'}");
        complete();
        var second = repairTicket(1);
        require(!first.equals(second), "Two verifications fused");
        ok("action", "{'op':'repair','ticket':'" + second + "'}");
        ok("build", "{'parts':[{'from':[1,173,0],'block':'cobblestone'}]}");
        action("present");
        complete();
        ctx.waitFor(c -> !anchors.hasLocks(), 180);
        ctx.runOnClient(c -> {
            var missed = session.results().residuals();
            require(missed.contains(min) && !missed.contains(min.east())
                    && c.level.getBlockState(min.east().below()).is(Blocks.COBBLESTONE),
                    "Independent stages lost outcomes");
        });
    }

    private void overlappingChecks() {
        startTurn();
        claim();
        var first = new BlockPos(0, 175, 0);
        var shared = first.east();
        ok("build", "{'parts':[{'from':[0,175,0],'to':[1,175,0],'block':'stone'}]}");
        action("present");
        ctx.waitFor(c -> !session.results().building() && !design.hasDraft()
                && c.level.getBlockState(shared).is(Blocks.STONE), 120);
        ok("build", "{'parts':[{'from':[1,175,0],'block':'glass'}]}");
        action("present");
        ctx.waitFor(c -> !session.results().building() && !design.hasDraft()
                && c.level.getBlockState(shared).is(Blocks.GLASS), 120);
        damage(first, first, Blocks.AIR);
        complete();
        var ticket = repairTicket(1);
        ok("action", "{'op':'repair','ticket':'" + ticket + "'}");
        action("present");
        complete();
        ctx.waitFor(c -> !anchors.hasLocks(), 180);
        ctx.runOnClient(c -> require(c.level.getBlockState(first).is(Blocks.STONE)
                && c.level.getBlockState(shared).is(Blocks.GLASS), "Repair reversed the later approved design"));
    }

    private void revisedTicket() {
        startTurn();
        claim();
        // Overwrite one whole disk page plus a strip of its neighbour after a ticket was issued.
        var pos = new BlockPos(0, 162, 0);
        ok("build", "{'parts':[{'from':[0,160,0],'to':[31,168,31],'block':'stone'}]}");
        action("present");
        complete();
        damage(pos, pos, Blocks.AIR);
        var old = repairTicket(1);
        ok("survey", "{'from':[0,162,0],'options':{'source':'world'}}");
        ok("build", "{'parts':[{'from':[0,160,0],'to':[16,168,15],'block':'glass'}]}");
        action("present");
        ctx.waitFor(c -> !session.results().building() && !design.hasDraft()
                && c.level.getBlockState(pos).is(Blocks.GLASS), 120);
        ctx.runOnClient(c -> {
            var request = new JsonObject();
            request.addProperty("op", "repair");
            request.addProperty("ticket", old);

            try {
                session.invoke("atelier_action", request);
                throw new AssertionError("Old ticket accepted over an approved replacement");
            } catch (IllegalArgumentException expected) {
                require("Expired ticket".equals(expected.getMessage()), "Unexpected rejection " + expected);
            }
        });
        complete();
        ctx.waitFor(c -> !anchors.hasLocks(), 180);
        ctx.runOnClient(c -> require(c.level.getBlockState(pos).is(Blocks.GLASS)
                && c.level.getBlockState(pos.east(16)).is(Blocks.GLASS)
                && c.level.getBlockState(pos.east(17)).is(Blocks.STONE)
                && !session.results().residuals().contains(pos), "New stage reported as a defect"));
    }

    private void declineRenewal() {
        var min = new BlockPos(0, 177, 0);
        startTurn();
        claim();
        ok("build", "{'parts':[{'from':[0,177,0],'block':'stone'}]}");
        action("present");
        complete();

        for (int i = 0; i < 3; i++) {
            damage(min, min, Blocks.AIR);
            var ticket = repairTicket(1);
            ok("action", "{'op':'repair','ticket':'" + ticket + "'}");
            action("present");
            complete();
        }

        damage(min, min, Blocks.AIR);
        requestRenewal();
        ctx.runOnClient(c -> session.team().question().answer(1));
        ctx.waitFor(c -> !anchors.hasLocks() && !session.busy(), 120);
        ctx.runOnClient(c -> require(c.level.isEmptyBlock(min) && session.results().residuals().contains(min)
                && !session.tasks().running(), "Declining renewal did not stop work"));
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
