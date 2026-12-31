package me.bluefunny.atelier.client;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Predicate;
import java.util.function.Supplier;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.lwjgl.glfw.GLFW;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestServerContext;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.toasts.SystemToast;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.resources.language.ClientLanguage;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.locale.Language;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.RedStoneWireBlock;
import net.minecraft.world.level.block.RotatedPillarBlock;
import net.minecraft.world.level.block.entity.ChestBlockEntity;

import me.bluefunny.atelier.AtelierPaths;
import me.bluefunny.atelier.client.preview.PreviewMotionChecks;
import me.bluefunny.atelier.client.ui.AtelierScreen;
import me.bluefunny.atelier.client.ui.ConnectionScreenTest;
import me.bluefunny.atelier.client.ui.LayoutChecks;
import me.bluefunny.atelier.client.ui.SelectionScreen;
import me.bluefunny.atelier.edit.BuildPlan;
import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.protocol.ApiOptions;
import me.bluefunny.atelier.protocol.ChatApi;
import me.bluefunny.atelier.protocol.CodexRequests;
import me.bluefunny.atelier.protocol.ConversationStore;
import me.bluefunny.atelier.protocol.ModelConnection;
import me.bluefunny.atelier.protocol.Values;

public final class ConversationTest {
    private static final String PERSISTENT_SELECTION = "塔坪长期选区";
    private static final BlockPos PERSISTENT_FROM = new BlockPos(22, 101, 6);
    private static final BlockPos PERSISTENT_TO = new BlockPos(23, 102, 7);
    private static final String QUEUE_DRAFT = "另留的输入";
    private static final String QUEUE_MERGED = "第二条\n第二段";
    private static final String QUEUE_ESCAPED = "第二条只留本地";
    private static final String QUEUE_CLOSED = "第四条关窗保留";
    private static final String QUEUE_RESUBMITTED = "第三条已改";

    // A simulated client reconnect keeps the server and its original access epoch alive.
    public static void rejoin(ClientLevel level) {
        var s = AtelierClient.session();
        long serial = s.accessGeneration();
        s.leave();
        s.join(level);
        s.usage(true, serial);
    }

    public static boolean paused(AtelierSession session) {
        return session.constructionPaused();
    }

    public static Runnable stoppedCodexSnapshot(AtelierSession session) {
        require(session.constructionPaused(), "Expected an explicit player stop");
        String scope = session.scope;
        String title = session.title();
        String draft = session.draft();
        var history = session.lines().stream().filter(line -> !line.event()).map(line -> line.completed("")).toList();
        var progress = session.tasks().steps();
        return () -> {
            var current = session.lines().stream().filter(line -> !line.event())
                    .map(line -> line.completed("")).toList();
            require(scope.equals(session.scope) && title.equals(session.title()) && draft.equals(session.draft())
                    && history.equals(current),
                    "Codex recovery cleared the local conversation or rewrote visible history");
            require(session.constructionPaused() && !session.design().automatic()
                    && progress.equals(session.tasks().steps()) && session.queued().isEmpty(),
                    "Codex recovery resumed stopped work, transferred a grant or lost confirmed progress");
        };
    }

    public static void pendingCodexAccess(AtelierSession session) {
        require(session.ready() && !session.constructionPaused(), "Expected live work before the access check");
        long generation = session.accessGeneration();
        var status = new JsonObject();
        status.addProperty("usageAllowed", true);
        status.addProperty("accessPending", true);
        status.addProperty("accessGeneration", generation);
        session.usage(status);
        try {
            require(!session.ready() && session.constructionPaused()
                    && !session.send("Do not send while permissions are pending"),
                    "Pending permissions did not stop the verified connection");
        } finally {
            session.usage(true, generation);
        }
        require(session.constructionPaused(), "Restoring permissions cleared a work stop");
    }

    public static Runnable stopBeforeMcpRestart(AtelierSession root, AtelierSession other) {
        var book = root.conversations();
        require(other != root && other.ready() && !other.constructionPaused(),
                "Expected an independent HTTP conversation");
        String stopped = root.scope;
        String selected = other.scope;
        root.interrupt();
        book.select(other);
        return () -> {
            require(book.active() == root && root.localMcp() && !selected.equals(root.scope)
                    && !stopped.equals(root.scope)
                    && root.lines().stream().noneMatch(line -> line.text().equals("Primary HTTP")
                            || line.text().equals("Secondary HTTP")),
                    "A new stdio transport inherited HTTP history");
            var original = book.all().stream().filter(s -> stopped.equals(s.scope)).findFirst().orElseThrow();
            var sibling = book.all().stream().filter(s -> selected.equals(s.scope)).findFirst().orElseThrow();
            require(!original.connected() && original.constructionPaused()
                    && original.lines().stream().anyMatch(line -> line.text().equals("Primary HTTP")),
                    "MCP restart lost the original HTTP conversation's history or stop");
            require(!sibling.connected(), "Stopped HTTP peer remained connected");
            require(!sibling.constructionPaused(), "MCP restart transferred a player stop to the idle HTTP chat");
            require(sibling.lines().stream().anyMatch(line -> line.text().equals("Fresh HTTP after resume"))
                    && sibling.lines().stream().anyMatch(line -> line.text().equals("Secondary HTTP complete")),
                    "MCP restart lost the completed HTTP turn");
        };
    }

    static JsonObject tool(ClientGameTestContext ctx, AtelierSession s, String name, String payload) {
        var future = ctx.computeOnClient(c -> s.invoke("atelier_" + name, data(payload)));
        ctx.waitFor(c -> future.isDone(), 100);
        return future.join();
    }

    public static void conflicts(ClientGameTestContext ctx, TestServerContext server) {
        var s = AtelierClient.session();
        var model = new Local();
        var pos = new BlockPos(7, 167, 4);
        int work = ctx.computeOnClient(c -> {
            s.connectApi(model);
            var anchors = s.anchors();
            anchors.clear();
            require(anchors.add(pos) && anchors.extend(pos.east(2)), "Missing work region");
            int region = anchors.lastId();
            require(anchors.add(pos) && anchors.extend(pos.south()), "Missing overlapping region");
            s.conversations().create();
            return region;
        });

        ctx.waitFor(c -> s.link().idle(), 80);
        claim(ctx, s, work);
        String query = "{'from':[7,167,4],'to':[7,167,4],'source':'world'}";
        String write = "{'parts':[{'from':[7,167,4],'to':[8,167,4],'block':'stone'}]}";
        require(tool(ctx, s, "section", query).toString().contains("air"), "Read fixture");
        server.runOnServer(game -> game.overworld().setBlock(pos, Blocks.GOLD_BLOCK.defaultBlockState(), 2));
        var rejected = tool(ctx, s, "build", write);
        require(rejected.has("isError") && rejected.toString().contains("world_changed") && s.design().size() == 0,
                "Partial stale draft " + rejected);
        require(tool(ctx, s, "section", query).toString().contains("gold_block"), "Read real change");
        var dependent = write.replace("'parts'", "'options':{'depends':[[9,167,4]]},'parts'");
        require(!tool(ctx, s, "build", dependent).has("isError"), "Dependency refused");
        server.runOnServer(game -> game.overworld().setBlock(pos.east(2), Blocks.IRON_BLOCK.defaultBlockState(), 2));
        require(tool(ctx, s, "action", "{'op':'present'}").toString().contains("world_changed"), "Stale dependency");
        require(tool(ctx, s, "build", dependent).has("isError"), "Retry skipped dependency read");
        require(tool(ctx, s, "section", query.replace("[7,", "[9,")).toString().contains("iron_block"),
                "Dependency read");
        require(!tool(ctx, s, "build", dependent).has("isError"), "Reread dependency still blocked");
        require(!tool(ctx, s, "build", write).has("isError") && s.design().size() == 2, "Re-read refused");
        server.runOnServer(game -> game.overworld().setBlock(pos, Blocks.GLASS.defaultBlockState(), 2));
        require(tool(ctx, s, "action", "{'op':'present'}").toString().contains("world_changed"), "Stale presentation");
        require(tool(ctx, s, "section", "{'from':[7,167,4],'to':[7,167,4]}").toString().contains("stone"),
                "Lost projection");
        require(tool(ctx, s, "build", write).has("isError"), "Projection accepted as a real read");
        tool(ctx, s, "section", query);
        require(!tool(ctx, s, "build", write.replace("'parts'", "'protect':['gold_block'],'parts'")).has("isError"),
                "Revision failed");
        require(!tool(ctx, s, "action", "{'op':'present'}").has("isError"), "Presentation failed");
        ctx.waitTicks(5);
        ctx.runOnClient(c -> require(s.anchors().activity(s.anchors().find(s.anchors().lastId())).equals("idle"),
                "Unclaimed overlapping region became busy"));
        server.runOnServer(game -> game.overworld().setBlock(pos, Blocks.COPPER_BLOCK.defaultBlockState(), 2));
        ctx.runOnClient(c -> s.design().approve());
        ctx.waitFor(c -> s.design().canOverride() && model.history != null, 100);
        require(model.history.toString().contains("siteChange"), "No automatic review in originating conversation");
        require(tool(ctx, s, "build", write).has("isError") && ctx.computeOnClient(c -> s.design().canOverride()),
                "Rejected stale retry disarmed the player");
        server.runOnServer(game -> game.overworld().setBlock(pos, Blocks.GOLD_BLOCK.defaultBlockState(), 2));
        ctx.waitTicks(9);
        ctx.runOnClient(c -> s.design().approve());
        ctx.waitFor(c -> !s.design().ready() && s.link().idle(), 80);
        ctx.waitTicks(8);
        ctx.runOnClient(c -> s.design().approve());
        require(!s.design().canOverride()
                && server.computeOnServer(game -> game.overworld().getBlockState(pos).is(Blocks.GOLD_BLOCK)
                        && game.overworld().getBlockState(pos.east()).isAir()),
                "Confirmation bypassed protected material");
        ctx.runOnClient(c -> model.turn.complete(data("{'role':'assistant','content':'已复核'}")));
        ctx.waitFor(c -> !s.busy(), 100);
        server.runOnServer(game -> game.overworld().setBlock(pos, Blocks.GLASS.defaultBlockState(), 2));
        tool(ctx, s, "section", query);
        require(!tool(ctx, s, "build", write).has("isError"), "Protected revision failed");
        require(!tool(ctx, s, "action", "{'op':'present'}").has("isError"), "Revised design presentation failed");
        server.runOnServer(game -> game.overworld().setBlock(pos, Blocks.COPPER_BLOCK.defaultBlockState(), 2));
        ctx.runOnClient(c -> s.design().approve());
        ctx.waitFor(c -> s.design().canOverride(), 100);
        server.runOnServer(game -> game.overworld().setBlock(pos, Blocks.IRON_BLOCK.defaultBlockState(), 2));
        ctx.waitTicks(9);
        ctx.runOnClient(c -> s.design().approve());
        ctx.waitFor(c -> s.design().canOverride() && s.link().idle(), 80);
        require(server.computeOnServer(game -> game.overworld().getBlockState(pos).is(Blocks.IRON_BLOCK)
                && game.overworld().getBlockState(pos.east()).isAir()), "Expired override or partial dispatch");
        ctx.waitTicks(9);
        ctx.runOnClient(c -> s.design().approve());
        ctx.waitFor(c -> c.level.getBlockState(pos.east()).is(Blocks.STONE), 100);
        require(server.computeOnServer(game -> game.overworld().getBlockState(pos).is(Blocks.STONE)),
                "Confirmed overwrite missing");
        ctx.waitFor(c -> !s.results().verifying() && !s.results().building() && s.link().idle(), 100);
        frozenReview(ctx, server, s);
        sparseChanges(ctx, server, s);
        shapeFilter(ctx, server, s);
        ctx.waitFor(c -> !s.results().verifying() && s.link().idle(), 100);
        inventoryConflict(ctx, server, s);
        ctx.runOnClient(c -> s.disconnect());
    }

    private static void frozenReview(ClientGameTestContext ctx, TestServerContext server, AtelierSession s) {
        var pos = new BlockPos(7, 167, 9);
        var spare = pos.east();
        server.runOnServer(game -> {
            var level = game.overworld();
            level.setBlock(pos, Blocks.AIR.defaultBlockState(), 2);
            level.setBlock(spare, Blocks.AIR.defaultBlockState(), 2);
        });
        int region = ctx.computeOnClient(c -> {
            require(s.anchors().add(pos) && s.anchors().extend(spare), "Missing frozen review area");
            return s.anchors().lastId();
        });
        ctx.waitFor(c -> s.link().idle(), 80);
        var lateClaim = tool(ctx, s, "action", "{'op':'claim','regions':[" + region + "]}");
        require(lateClaim.has("isError") && lateClaim.toString().contains("Player started original design")
                && !ctx.computeOnClient(c -> s.results().owns(region)), "Old review acquired a new area " + lateClaim);
        ctx.runOnClient(c -> require(s.send("核对新选区的方案"), "Could not request a fresh review"));
        ctx.waitFor(c -> !s.busy() && s.link().idle(), 100);
        claim(ctx, s, region);
        String write = "{'parts':[{'from':[7,167,9],'block':'stone'}]}";
        String present = "{'op':'present'}";
        require(!tool(ctx, s, "build", write).has("isError") && !tool(ctx, s, "action", present).has("isError"),
                "Could not publish the initial review");
        var rejected = ctx.computeOnClient(c -> {
            require(s.design().canApprove(), "Initial review was not ready");
            var edit = s.invoke("atelier_build", data(write.replace("stone", "atelier:unknown_block")));
            require(!s.design().canApprove(), "An in-flight edit left the old review startable");
            s.design().approve();
            return edit;
        });
        ctx.waitFor(c -> rejected.isDone(), 100);
        require(rejected.join().has("isError") && ctx.computeOnClient(c -> s.design().canApprove()),
                "Rejected edit disarmed the original review");
        require(!tool(ctx, s, "build", "{'parts':[{'from':[8,167,9],'block':'air'}]}").has("isError")
                && ctx.computeOnClient(c -> s.design().canApprove() && s.design().size() == 1),
                "An unchanged cell invalidated the published proposal");
        require(!tool(ctx, s, "build", write).has("isError")
                && ctx.computeOnClient(c -> s.design().canApprove() && s.design().size() == 1),
                "Repeating the same proposal invalidated its published review");

        require(!tool(ctx, s, "build", write.replace("stone", "gold_block")).has("isError"),
                "A substantive edit could not revise a published proposal");
        ctx.runOnClient(c -> {
            require(!s.design().canApprove(), "The revised proposal reused the old approval");
            s.design().approve();
        });
        require(tool(ctx, s, "action", "{'op':'finish'}").has("isError")
                && server.computeOnServer(game -> game.overworld().getBlockState(pos).isAir()),
                "Finishing accepted an unreviewed edit or started construction");
        require(!tool(ctx, s, "action", present).has("isError"), "Could not re-present the revised review");
        ctx.runOnClient(c -> s.design().approve());
        ctx.waitFor(c -> c.level.getBlockState(pos).is(Blocks.GOLD_BLOCK)
                && !s.results().building() && !s.results().verifying() && s.link().idle(), 100);
    }

    private static void sparseChanges(ClientGameTestContext ctx, TestServerContext server, AtelierSession s) {
        var target = new BlockPos(7, 169, 4);
        var left = target.above();
        var right = left.east(2);
        var hole = left.east();
        int height = 17;
        server.runOnServer(game -> {
            var level = game.overworld();
            level.setBlock(target, Blocks.AIR.defaultBlockState(), 2);
            for (int i = 0; i < height; i++) {
                level.setBlock(left.above(i), Blocks.STONE.defaultBlockState(), 2);
                level.setBlock(right.above(i), Blocks.STONE.defaultBlockState(), 2);
            }
        });
        ctx.runOnClient(c -> {
            s.anchors().add(hole);
            s.anchors().extend(hole.above(height - 1));
            s.anchors().permission(s.anchors().find(s.anchors().lastId()), Anchors.Permission.DENY);
            s.anchors().add(target);
        });

        ctx.waitFor(c -> s.link().idle() && s.accessReady().isDone()
                && !s.accessReady().isCompletedExceptionally(), 80);
        int region = ctx.computeOnClient(c -> {
            require(s.anchors().hidden(BlockBox.of(hole)) && !s.anchors().hidden(BlockBox.of(target)),
                    "The privacy gap did not leave a writable target");
            return s.anchors().lastId();
        });
        ctx.runOnClient(c -> require(s.send("核对两列支撑的变化"), "Could not start the next request"));
        ctx.waitFor(c -> !s.busy() && s.link().idle(), 100);
        claim(ctx, s, region);
        String leftRead = section(left, left.above(height - 1));
        String rightRead = section(right, right.above(height - 1));
        require(tool(ctx, s, "section", section(left, right.above(height - 1))).has("isError"),
                "Fixture did not hide the gap");
        require(!tool(ctx, s, "section", leftRead).has("isError") && !tool(ctx, s, "section", rightRead).has("isError"),
                "Selected dependency cells were not readable");

        var payload = data("""
                {"parts":[{"from":[7,169,4],"to":[7,169,4],"block":"stone"}],"options":{}}
                """);
        var depends = new JsonArray();
        for (int i = 0; i < height; i++) {
            depends.add(Values.point(left.above(i)));
            depends.add(Values.point(right.above(i)));
        }
        payload.getAsJsonObject("options").add("depends", depends);
        String build = payload.toString();
        require(!tool(ctx, s, "build", build).has("isError"), "Sparse dependency draft refused");
        server.runOnServer(game -> {
            var level = game.overworld();
            for (int i = 0; i < height; i++) {
                level.setBlock(left.above(i), Blocks.IRON_BLOCK.defaultBlockState(), 2);
                level.setBlock(right.above(i), Blocks.GOLD_BLOCK.defaultBlockState(), 2);
            }
        });

        var first = toolData(tool(ctx, s, "action", "{'op':'present'}"));
        require(first.has("code") && first.get("code").getAsString().equals("world_changed")
                && first.getAsJsonArray("changes").size() == 32 && !first.has("from") && !first.has("to"),
                "Sparse conflict did not return exact first page: " + first);
        var second = toolData(tool(ctx, s, "action", "{'op':'change_page','ticket':'"
                + first.get("ticket").getAsString() + "','options':{'offset':" + first.get("nextOffset").getAsInt()
                + "}}"));
        var actual = new HashSet<BlockPos>();
        for (var page : List.of(first, second)) {
            require(page.get("total").getAsInt() == depends.size(), "Wrong conflict count: " + page);
            page.getAsJsonArray("changes").forEach(point -> actual.add(Values.point(point, "changes")));
        }
        require(second.getAsJsonArray("changes").size() == 2 && !second.has("nextOffset")
                && actual.size() == depends.size()
                && depends.asList().stream().allMatch(point -> actual.contains(Values.point(point, "depends"))),
                "Sparse pages included hidden cells, duplicates, or missed dependencies: " + actual);

        require(tool(ctx, s, "build", build).has("isError")
                && server.computeOnServer(game -> game.overworld().getBlockState(target).isAir()),
                "Reading a change page bypassed dependency read or started construction");
        require(!tool(ctx, s, "section", leftRead).has("isError") && !tool(ctx, s, "section", rightRead).has("isError")
                && !tool(ctx, s, "build", build).has("isError"), "Exact dependency read did not unblock replan");
        ctx.runOnClient(c -> s.design().discard());
        ctx.waitFor(c -> s.link().idle(), 80);
    }

    private static String section(BlockPos from, BlockPos to) {
        var args = new JsonObject();
        args.add("from", Values.point(from));
        args.add("to", Values.point(to));
        args.addProperty("source", "world");
        return args.toString();
    }

    private static JsonObject toolData(JsonObject result) {
        return data(result.getAsJsonArray("content").get(0).getAsJsonObject().get("text").getAsString());
    }

    private static void shapeFilter(ClientGameTestContext ctx, TestServerContext server, AtelierSession s) {
        var center = new BlockPos(7, 168, 4);
        var east = center.east();
        var west = center.west();
        var verticalLog = Blocks.OAK_LOG.defaultBlockState().setValue(RotatedPillarBlock.AXIS, Direction.Axis.Y);
        var horizontalLog = verticalLog.setValue(RotatedPillarBlock.AXIS, Direction.Axis.X);
        server.runOnServer(game -> {
            var level = game.overworld();
            level.setBlock(west, horizontalLog, 2);
            level.setBlock(center, Blocks.IRON_BLOCK.defaultBlockState(), 2);
            level.setBlock(east, verticalLog, 2);
        });
        ctx.runOnClient(c -> {
            s.anchors().add(west);
            s.anchors().extend(east);
        });
        claim(ctx, s, ctx.computeOnClient(c -> s.anchors().lastId()));

        var preview = tool(ctx, s, "shape", """
                {"type":"cuboid","center":[7,168,4],"size":[3,1,1],"block":"waxed_copper_block",
                 "options":{"only":["oak_log[axis=x]","iron_block"]}}
                """);
        require(!preview.has("isError") && toolData(preview).get("planned").getAsInt() == 2
                && server.computeOnServer(game -> game.overworld().getBlockState(west).equals(horizontalLog)
                        && game.overworld().getBlockState(center).is(Blocks.IRON_BLOCK)
                        && game.overworld().getBlockState(east).equals(verticalLog)),
                "Shape preview ignored its match array or edited the world: " + preview);
        require(!tool(ctx, s, "action", "{'op':'present'}").has("isError"), "Filtered shape could not be presented");
        ctx.runOnClient(c -> {
            require(s.design().canApprove(), "Filtered shape did not reach manual review");
            s.design().approve();
        });
        ctx.waitFor(c -> c.level.getBlockState(center).is(Blocks.WAXED_COPPER_BLOCK) && !s.results().building(), 100);
        require(server.computeOnServer(game -> game.overworld().getBlockState(west).is(Blocks.WAXED_COPPER_BLOCK)
                && game.overworld().getBlockState(center).is(Blocks.WAXED_COPPER_BLOCK)
                && game.overworld().getBlockState(east).equals(verticalLog)),
                "Shape construction differed from the filtered preview");
    }

    private static void inventoryConflict(ClientGameTestContext ctx, TestServerContext server, AtelierSession s) {
        var pos = new BlockPos(7, 168, 6);
        var adjacent = pos.east();
        server.runOnServer(game -> {
            var level = game.overworld();
            level.setBlock(pos, Blocks.CHEST.defaultBlockState(), 2);
            level.setBlock(adjacent, Blocks.AIR.defaultBlockState(), 2);
        });
        ctx.runOnClient(c -> {
            s.anchors().add(pos);
            s.anchors().extend(adjacent);
        });
        claim(ctx, s, ctx.computeOnClient(c -> s.anchors().lastId()));
        require(!tool(ctx, s, "build", "{'parts':[{'from':[7,168,6],'to':[8,168,6],'block':'stone'}]}")
                .has("isError") && !tool(ctx, s, "action", "{'op':'present'}").has("isError"),
                "Empty container fixture could not be presented");
        server.runOnServer(game -> {
            var chest = (ChestBlockEntity) game.overworld().getBlockEntity(pos);
            chest.setItem(0, new ItemStack(Items.DIAMOND, 3));
            chest.setChanged();
        });

        ctx.runOnClient(c -> s.design().approve());
        ctx.waitFor(c -> !s.design().locked() && s.link().idle(), 100);
        ctx.runOnClient(c -> {
            require(s.design().size() == 2 && !s.design().canOverride(),
                    "An inventory change was offered as an ordinary overwrite");
            s.design().approve();
        });
        require(server.computeOnServer(game -> {
            var level = game.overworld();
            return level.getBlockEntity(pos) instanceof ChestBlockEntity chest && chest.getItem(0).is(Items.DIAMOND)
                    && chest.getItem(0).getCount() == 3 && level.getBlockState(adjacent).isAir();
        }), "Inventory and neighboring cells must survive failed approval");
        ctx.runOnClient(c -> s.design().discard());
    }

    public static String leaveAutomaticApi() {
        var session = AtelierClient.session();
        session.connectApi(new Local());
        session.tasks().update(data("{'op':'set','steps':[{'id':'api','title':'Private API task'}]}"), false);
        session.design().automatic(true);
        require(session.tasks().active().equals("api"), "API task fixture");
        session.disconnect();
        return session.scope;
    }

    public static String checkCodexScope(String apiScope) {
        var session = AtelierClient.session();
        require(!apiScope.equals(session.scope) && !session.design().automatic() && session.tasks().steps().isEmpty(),
                "Codex inherited the API conversation");
        return session.scope;
    }

    private static final class Local implements ModelConnection {
        private JsonArray history;
        private Local child;
        private int requests;
        private final CompletableFuture<JsonObject> turn = new CompletableFuture<>();
        private CompletableFuture<JsonObject> followup;

        public String provider() {
            return "Local";
        }

        public ModelConnection fork() {
            return child = new Local();
        }

        public CompletableFuture<JsonObject> complete(JsonArray history) {
            this.history = history;
            requests++;
            return followup != null ? followup : turn;
        }

        public void close() {
            turn.cancel(false);
            if (followup != null) {
                followup.cancel(false);
            }
        }
    }

    private static void require(boolean ok, String reason) {
        if (!ok) {
            throw new AssertionError(reason);
        }
    }

    private static JsonObject data(String json) {
        return JsonParser.parseString(json).getAsJsonObject();
    }

    private static Button button(Minecraft c, String key) {
        String label = Component.translatable(key).getString();
        return c.screen.children().stream()
                .filter(b -> b instanceof Button a && a.getMessage().getString().equals(label))
                .map(Button.class::cast).findFirst().orElse(null);
    }

    private static boolean newConversationDisabled(Minecraft client) {
        var unavailable = button(client, "atelier.need_selection");
        return button(client, "atelier.conversation.new") == null
                && unavailable != null && unavailable.visible && !unavailable.active;
    }

    private static void snap(ClientGameTestContext context, String id) {
        context.waitTicks(9);
        context.waitFor(c -> c.getOverlay() == null, 200);
        context.takeScreenshot("atelier-session-" + id);
    }

    public static void expireUnclaimedReport(AtelierSession session) {
        require(session.tasks().awaitingVerification() && session.anchors().hasLocks(),
                "An unknown delivery was treated as a rejection");
        for (int tick = 0; tick < 3601; tick++) {
            session.results().tick(true);
        }
    }

    public static void claim(ClientGameTestContext context, AtelierSession s, int region) {
        HistoryProbe.awaitSite(context, true);
        var claim = context
                .computeOnClient(c -> s.invoke("atelier_action", data("{'op':'claim','regions':[" + region + "]}")));
        context.waitFor(c -> claim.isDone(), 100);
        require(!claim.join().has("isError") && context.computeOnClient(c -> s.results().owns(region)),
                "Missing session lock " + claim.join());
    }

    private static CompletableFuture<JsonObject> build(AtelierSession s, int x) {
        return s.invoke("atelier_build", data("{'parts':[{'from':[" + x + ",100,2],'to':[" + x
                + ",100,10],'block':'stone'}],'options':{'pace':1,'interval':6}}"));
    }

    private static void verifyUpdates(ClientGameTestContext context, TestServerContext server, AtelierSession session,
            int first, int other) {
        BlockPos wire = new BlockPos(12, 100, 4);
        server.runOnServer(game -> {
            var level = game.overworld();
            level.setBlock(wire.below(), Blocks.STONE.defaultBlockState(), 2);
            level.setBlock(wire, Blocks.REDSTONE_WIRE.defaultBlockState(), 2);
            level.setBlock(wire.north(), Blocks.REDSTONE_BLOCK.defaultBlockState(), 2);
            require(level.getBlockState(wire).getValue(RedStoneWireBlock.POWER) == 0,
                    "Fixture updated before notification");
        });

        String single = "{'op':'update','at':[12,100,4]}";
        var whole = context.computeOnClient(c -> {
            var team = session.team();
            var owned = session.anchors().find(first);
            var foreign = session.anchors().find(other);
            require(session.results().owns(first) && foreign.bounds().contains(new BlockPos(17, 100, 4))
                    && session.anchors().locked(foreign) && !session.results().owns(other), "Missing overlap fixture");
            for (var invalid : List.of("{'op':'update','at':[14,100,4]}",
                    "{'op':'update','from':[13,100,4],'to':[17,100,4]}")) {
                try {
                    team.call(null, data(invalid));
                    throw new AssertionError("An uncovered or foreign update was offered for approval: " + invalid);
                } catch (IllegalStateException expected) {
                    require(team.question() == null, "Rejected update left a pending confirmation");
                }
            }

            var refused = team.call(null, data(single));
            require(!refused.isDone() && team.question().originalBounds().equals(BlockBox.of(wire)),
                    "Single-cell update skipped exact confirmation");
            team.question().answer(1);
            require(refused.isDone() && !Values.flag(refused.join(), "allowed", true), "Ignored declined update");
            return owned.bounds();
        });
        require(server.computeOnServer(game -> game.overworld().getBlockState(wire)
                .getValue(RedStoneWireBlock.POWER) == 0), "Declining update notified redstone");

        require(approveUpdate(context, session, data(single), BlockBox.of(wire)) == 1,
                "Single-cell update notified the wrong number of cells");
        require(server.computeOnServer(game -> game.overworld().getBlockState(wire)
                .getValue(RedStoneWireBlock.POWER) == 15), "Approved update did not notify redstone");

        var radius = BlockBox.of(wire.offset(-1, -1, -1), wire.offset(1, 1, 1));
        require(approveUpdate(context, session, data("{'op':'update','at':[12,100,4],'radius':1}"), radius) >= 3,
                "Radius update omitted the support, wire, or power source");
        var rectangle = Values.box(whole);
        rectangle.addProperty("op", "update");
        require(approveUpdate(context, session, rectangle, whole) >= 3,
                "A rectangular update of the entire claim did not reach the live circuit");

        server.runOnServer(game -> {
            for (var pos : List.of(wire, wire.north(), wire.below())) {
                game.overworld().setBlock(pos, Blocks.AIR.defaultBlockState(), 2);
            }
        });
    }

    private static int approveUpdate(ClientGameTestContext context, AtelierSession session, JsonObject args,
            BlockBox expected) {
        var result = context.computeOnClient(c -> {
            var team = session.team();
            var reply = team.call(null, args);
            require(!reply.isDone() && team.question().originalBounds().equals(expected),
                    "Update confirmation displayed a different range");
            team.question().answer(0);
            return reply;
        });
        context.waitFor(c -> result.isDone(), 100);
        var receipt = result.join();
        require(!receipt.has("error") && receipt.has("notified"), "Unexpected update receipt: " + receipt);
        return receipt.get("notified").getAsInt();
    }

    private static void language(ClientGameTestContext context, String language, String expected) {
        context.runOnClient(c -> {
            // Reload only the translations. A full resource reload also rebuilds Axiom's native font atlas.
            var original = Language.getInstance();
            var translations = ClientLanguage.loadFrom(c.getResourceManager(),
                    List.of("en_us", language), false);
            try {
                Language.inject(translations);
                require(Component.translatable("atelier.waiting_send").getString().equals(expected),
                        "Queue translation or fallback failed for " + language);
            } finally {
                Language.inject(original);
            }
        });
    }

    private static void selectNode(Minecraft c, int dx, int dy) {
        var graph = button(c, "atelier.region.tree");
        int px = graph.getX() + graph.getWidth() / 2 + dx;
        int py = graph.getY() + dy;
        require(c.screen.mouseClicked(px, py, 0), "Tree did not receive click");
        c.screen.mouseReleased(px, py, 0);
    }

    private static String detailName(Minecraft c) {
        button(c, "atelier.rename").onPress();
        String value = c.screen.children().stream().filter(EditBox.class::isInstance).map(EditBox.class::cast)
                .findFirst().orElseThrow().getValue();
        button(c, "gui.cancel").onPress();
        return value;
    }

    public static Runnable managedTree(Anchors tree) {
        var root = tree.managed().stream().filter(a -> a.name().equals("Bridge B")).findFirst().orElseThrow();
        var task = new Anchors.Task(109, 909);
        tree.lock(task, root.id(), "survey");
        var child = tree.child(root, root.bounds(), "外廊", true);
        tree.lock(task, child.id(), "survey");
        return () -> {
            tree.release(task);
            tree.retireChildren();
            require(tree.find(child.id()) == null, "Released delegated selection was not retired");
        };
    }

    private static int selectionActionWidth(Minecraft c) {
        var visit = button(c, "atelier.visit");
        var keep = button(c, "atelier.region.temporary");
        var visibility = button(c, "atelier.region.shown");
        require(visit.getY() == keep.getY() && keep.getY() == visibility.getY()
                && visit.getX() + visit.getWidth() < keep.getX()
                && keep.getX() + keep.getWidth() < visibility.getX(),
                "Visit, persistence and local visibility must be separate controls on one row");
        return visibility.getX() + visibility.getWidth() - visit.getX();
    }

    private static void deepTree(ClientGameTestContext context) {
        context.runOnClient(c -> {
            var tree = new Anchors();
            tree.add(new BlockPos(1, 80, 1));
            tree.rename(0, "主灯塔");
            var first = tree.find(tree.lastId());
            var parent = first;

            for (int i = 1; i <= 8; i++) {
                tree.lock(new Anchors.Task(1, i), parent.id(), "survey");
                parent = tree.child(parent, parent.bounds(), "灯室 " + i, true);
            }
            tree.child(first, first.bounds(), "旁支", true);
            for (int i = 1; i <= 8; i++) {
                tree.release(new Anchors.Task(1, i));
            }
            tree.selectionLimit(47);
            var snapshot = tree.snapshot(c);
            require(snapshot.get("aiParentLimit").getAsInt() == 47 && snapshot.getAsJsonArray("points").size() == 10,
                    "Missing configured limit or descendants");

            for (var item : snapshot.getAsJsonArray("points")) {
                require(item.getAsJsonObject().get("projectRegion").getAsInt() == first.id(),
                        "Child lost the project leader");
            }
            require(SelectionPanelData.groups(tree, "").getFirst().descendants() == 9, "Incomplete root count");
            var match = SelectionPanelData.groups(tree, "灯室 8").getFirst();
            require(match.root() == parent && match.descendants() == 0, "Search replaced the match with its ancestor");
            c.options.guiScale().set(2);
            c.resizeDisplay();
            c.setScreen(new SelectionScreen(null, tree, null));
            c.screen.resize(c, 320, 180);
            require(button(c, "灯室 8") == null && button(c, "主灯塔").getWidth() >= 260, "A child occupied its own row");
            button(c, "主灯塔").onPress();
            c.screen.resize(c, 320, 180);
            require(selectionActionWidth(c) == 284, "Detail width lost to tree");
            button(c, "atelier.region.tree_open").onPress();
            require(button(c, "atelier.visit") == null && button(c, "atelier.region.temporary") == null
                    && button(c, "atelier.region.shown") == null, "Narrow view drew details under graph");

            var graph = button(c, "atelier.region.tree");
            require(c.screen.mouseScrolled(graph.getX() + 10, graph.getY() + 10, 0, -12),
                    "Scroll did not reach diagram");
        });
        snap(context, "tree-narrow");
        context.runOnClient(c -> {
            selectNode(c, -64, button(c, "atelier.region.tree").getHeight() - 20);
            require(detailName(c).equals("灯室 8"), "Wrong deep selection");
            c.options.guiScale().set(1);
            c.resizeDisplay();
            if (button(c, "atelier.region.tree_open") != null) {
                button(c, "atelier.region.tree_open").onPress();
            }

            var graph = button(c, "atelier.region.tree");
            var visit = button(c, "atelier.visit");
            int formWidth = selectionActionWidth(c);
            require(graph != null && graph.getWidth() > 300 && formWidth >= 320
                    && graph.getX() > visit.getX() + formWidth && graph.getX() + graph.getWidth() <= c.screen.width,
                    "Wide view squeezed original form");
            c.screen.mouseScrolled(graph.getX() + 10, graph.getY() + 10, 0, 12);
            selectNode(c, 64, 66);
            require(detailName(c).equals("旁支"), "Selection did not switch to sibling");
            int origin = button(c, "atelier.visit").getX();
            button(c, "atelier.region.tree_close").onPress();
            require(button(c, "atelier.region.tree") == null && button(c, "atelier.visit").getX() == origin
                    && selectionActionWidth(c) == formWidth, "Collapsing changed details");
            button(c, "atelier.region.tree_open").onPress();
        });

        snap(context, "tree-deep");
        context.runOnClient(c -> {
            var graph = button(c, "atelier.region.tree");
            c.screen.mouseScrolled(graph.getX() + 10, graph.getY() + 10, 0, 12);
            selectNode(c, -64, 66);
            require(detailName(c).equals("灯室 1"), "Normal branch did not update details");
            c.setScreen(null);
            c.options.guiScale().set(2);
            c.resizeDisplay();
        });
    }

    private record ResizeDecision(CompletableFuture<JsonObject> reply, Runnable settled) {
    }

    public static void run(ClientGameTestContext context, TestServerContext server) {
        String image = "https://host/a.png?part=1";
        String imageQuery = "使用“" + image + "，2”标注";
        String path = "请用「https://host/a.png（大图）.png」";
        require(AtelierSession.suppliedImage(imageQuery, image + "，2")
                && !AtelierSession.suppliedImage(imageQuery, image)
                && AtelierSession.suppliedImage(path, "https://host/a.png（大图）.png")
                && !AtelierSession.suppliedImage(path, "https://host/a.png")
                && AtelierSession.suppliedImage("参考：" + image + "，别改颜色", image)
                && !AtelierSession.suppliedImage(image + "23", image),
                "Player image matching lost an address or accepted an unrequested prefix");
        ApiSwitchChecks.run(context);
        deepTree(context);
        language(context, "fr_fr", "Queued to send");
        language(context, "zh_cn", "等待发送");
        var bulk = data("{'parts':[{'shape':'box','from':[0,80,0],'to':[7,87,7],'block':'air'}]}");
        require(BuildPlan.pace(bulk) == 4096,
                "Default cap did not use the adaptive construction budget");
        bulk.addProperty("interval", 2);
        require(BuildPlan.pace(bulk) == 32, "Explicit timing ignored");
        bulk.addProperty("pace", 7);
        require(BuildPlan.pace(bulk) == 7, "Explicit pace ignored");

        var root = AtelierClient.session();
        var anchors = root.anchors();
        var book = root.conversations();
        context.runOnClient(c -> {
            c.options.guiScale().set(2);
            c.resizeDisplay();
            root.connectApi(new Local());
            root.title("北岬灯塔");
            root.draft("灯室");
            c.setScreen(new AtelierScreen(root, anchors));
            require(book.all().equals(List.of(root)) && !anchors.hasSelection(),
                    "The current named draft was not the only visible history before creation: " + book.all());
            book.create();
            require(book.all().equals(List.of(root)) && book.active() == root && !book.opening() && !book.canCreate(),
                    "Created a session with no selection");
            require(newConversationDisabled(c), "The empty-selection control remained available");
        });

        snap(context, "no-selection");
        context.runOnClient(c -> {
            var results = root.results();
            anchors.begin(new BlockPos(8, 100, 2));
            try {
                results.claim(data("{'regions':[" + anchors.lastId() + "]}"));
                throw new AssertionError("Claimed an active drag");
            } catch (IllegalArgumentException expected) {
                require(anchors.dragging(), "Claim interrupted a drag");
            }

            anchors.finishDrag();
            anchors.clear();
            for (int i = 1; i <= 4; i++) {
                results.notify("complete", "测试 " + i);
            }
        });
        snap(context, "toasts");
        context.runOnClient(c -> {
            var notices = root.workspace().notices();
            int width = c.screen.width;
            var stack = notices.bounds(width);
            var close = button(c, "screen.atelier.close");
            require(stack.height() == 3 * 36, "Incorrect toast limit");
            require(close.getX() + close.getWidth() <= stack.left() || close.getY() + close.getHeight() <= stack.top()
                    || close.getY() >= stack.bottom(), "Notifications block the close button");
            require(!notices.click(width, 0, 0) && notices.click(width, width - 14, stack.top() + 47),
                    "Toast hit boxes");
        });

        context.waitTicks(6);
        context.runOnClient(c -> {
            var notices = root.workspace().notices();
            int width = c.screen.width;
            var stack = notices.bounds(width);
            require(stack.height() == 3 * 36, "An unseen notice from the burst was dropped");
            notices.add(root, "complete", Component.literal("测试 5"), 93);
            require(!notices.click(width, width - 14, stack.top() + 2 * 36 + 13),
                    "A displaced card accepted input before the next frame");
        });
        context.waitTicks(6);
        context.runOnClient(c -> {
            var notices = root.workspace().notices();
            int width = c.screen.width;
            var stack = notices.bounds(width);
            require(stack.height() == 3 * 36 && notices.click(width, width - 14, stack.top() + 13),
                    "The newest card did not take the first slot");
            require(notices.bounds(width).height() == 2 * 36, "A displaced painted card replayed after dismissal");
            notices.clearCompletion(root, 93);
            require(notices.bounds(width).height() == 2 * 36, "The first slot dismissed the wrong notice");
        });
        context.waitFor(c -> root.workspace().notices().bounds(c.screen.width) == null, 280);
        context.runOnClient(c -> {
            var notices = root.workspace().notices();
            notices.add(root, "failed", Component.literal("Long diagnostic\n".repeat(64)), 91);
            notices.add(root, "complete", Component.literal("Done"), 92);
            var stack = notices.bounds(c.screen.width);
            require(stack != null && stack.height() == 25 + 4 * 11 + 36,
                    "A long notification blocked its successor");
            notices.clearCompletion(root, 91);
            notices.clearCompletion(root, 92);
            anchors.add(new BlockPos(10, 100, 2));
            c.screen.tick();
            anchors.clear();
            c.screen.tick();
            require(newConversationDisabled(c) && root.draft().equals("灯室"),
                    "Clearing selections lost the prompt or draft");
            anchors.add(new BlockPos(12, 100, 2));
            anchors.extend(new BlockPos(12, 100, 10));
            anchors.rename(0, "旧塔与礁岸");
            c.screen.tick();
            Button pending = button(c, "atelier.conversation.pending");
            Button manage = button(c, "atelier.conversation.manage");
            pending.onPress();

            for (var target : List.of(manage, pending)) {
                require(c.screen.mouseClicked(target.getX() + 4, target.getY() + 4, 0)
                        && c.screen.getTitle().getString().equals(target.getMessage().getString()),
                        "Sidebar did not switch to " + target.getMessage().getString());
                var before = c.screen;
                require(c.screen.mouseClicked(target.getX() + 4, target.getY() + 4, 0) && c.screen == before,
                        "Sidebar reopened the active page");
            }

            require(button(c, "北岬灯塔") == null && button(c, "gui.back") != null, "Missing pending empty page");
        });
        snap(context, "pending-empty");
        context.runOnClient(c -> ConnectionScreenTest.press(c, "gui.back"));
        emptyRewind(context, root);
        stopReceiptActivity(context, server, root);
        context.runOnClient(c -> ConnectionScreenTest.press(c, "atelier.conversation.new"));
        context.waitTicks(3);
        var second = context.computeOnClient(c -> book.active());
        require(root != second, "Second session not created");
        var approval = context.computeOnClient(c -> {
            second.title("东港栈桥");
            second.draft("引桥");
            require(root.draft().equals("灯室"), "Shared drafts");

            anchors.add(new BlockPos(17, 100, 2));
            anchors.extend(new BlockPos(17, 100, 10));
            var a = anchors.entries().getLast();
            anchors.rename(anchors.managed().indexOf(a), "引桥落点");
            anchors.permission(anchors.find(a.id()), Anchors.Permission.READ);
            return second.team().call(null, data("{'op':'permission','region':" + a.id()
                    + ",'question':'已在原选区正下方标出「日轮神殿地宫」（13×14 格，Y=57~62）。是否允许写入这个 AI 选区，建造小密室和通往殿内的楼梯？'}"));
        });
        int other = context.computeOnClient(c -> anchors.entries().getLast().id());
        choiceEdges(context, root, second, approval);
        context.runOnClient(c -> {
            require(!book.remove(second), "Deleted pending conversation");
            ConnectionScreenTest.press(c, "atelier.conversation.pending");
            require(button(c, "北岬灯塔") == null && button(c, "东港栈桥") != null, "Pending filter");

            var field = c.screen.children().stream()
                    .filter(EditBox.class::isInstance)
                    .map(EditBox.class::cast).findFirst().orElseThrow();
            field.setValue("日轮神殿");
            require(button(c, "东港栈桥") != null && button(c, "东港栈桥").getHeight() == 26,
                    "Pending search lost the second line");
            field.setValue("");
        });
        snap(context, "pending");
        context.runOnClient(c -> ConnectionScreenTest.press(c, "东港栈桥"));
        snap(context, "permission");
        context.runOnClient(c -> {
            require(book.linked(other) == second, "Pending session not linked");

            var pending = anchors.find(other);
            require(anchors.activity(pending).equals("inspect") && anchors.readOnly(pending)
                    && !anchors.locked(pending) && !anchors.editable(pending),
                    "Pending approval showed a terminal state or took control");
            ConnectionScreenTest.press(c, "引桥落点");
        });
        snap(context, "detail");
        context.runOnClient(c -> {
            var rename = button(c, "atelier.rename");
            require(rename != null && button(c, "atelier.visit").getY() == rename.getY()
                    && rename.getX() >= c.getWindow().getGuiScaledWidth() / 4
                    && button(c, "atelier.remove") == null
                    && button(c, "atelier.locked") == null && button(c, "atelier.conversation.open") == null,
                    "Wrong detail actions");
            LayoutChecks.rename(c, "atelier.visit", true);
            LayoutChecks.rename(c, "atelier.visit", false);
        });

        snap(context, "rename");
        context.runOnClient(c -> {
            button(c, "gui.cancel").onPress();
            c.screen.onClose();
        });
        context.waitTicks(6);
        var previous = context.computeOnClient(c -> anchors.entries().getFirst());
        int first = previous.id();
        context.runOnClient(c -> {
            ConnectionScreenTest.press(c, "atelier.team.allow");
            require(!anchors.readOnly(anchors.find(other)), "Approval not applied");
            require(book.linked(other) == null && !anchors.locked(anchors.find(other))
                    && anchors.activity(anchors.find(other)).equals("idle"), "Approval was treated as a claim");
        });
        context.waitFor(c -> approval.isDone(), 100);
        var granted = approval.join();
        require(Values.flag(granted, "allowed", false), "Server did not acknowledge selection approval: " + granted);
        snap(context, "choice-cleared");

        claim(context, root, first);
        claim(context, second, other);
        var resizeReply = context.computeOnClient(c -> {
            require(book.linked(first) == root && book.linked(other) == second, "Crossed ownership");
            require(root.results().phase().equals("inspect"),
                    "Expected inspection for resize, got " + root.results().phase());
            var expand = data("{'op':'resize','region':" + first + ",'area':{'from':[11,99,1],'to':[13,101,11]}}");
            var team = root.team();
            var denied = team.call(null, expand);
            require(!denied.isDone() && previous.equals(anchors.find(first)), "Resized before approval");
            var question = team.question();
            PreviewMotionChecks.currentAdjustment(c, root, second, question);
            var retracted = PreviewMotionChecks.adjustment(anchors, question, Team.AdjustmentState.REJECTED);
            question.answer(1);
            retracted.run();
            require(denied.isDone() && !denied.join().get("allowed").getAsBoolean()
                    && previous.equals(anchors.find(first)),
                    "Declining changed the selection");

            try {
                second.team().call(null, expand);
                throw new AssertionError("Foreign resize");
            } catch (IllegalArgumentException expected) {
                require(second.team().question() == null, "Foreign resize prompted");
            }

            root.results().phase("building");
            book.select(root);
            var reply = team.call(null, expand);
            var settled = PreviewMotionChecks.adjustment(anchors, team.question(), Team.AdjustmentState.ACCEPTED);
            return new ResizeDecision(reply, settled);
        });
        snap(context, "resize");
        context.runOnClient(c -> {
            ConnectionScreenTest.press(c, "atelier.team.resize.accept");
        });
        context.waitFor(c -> resizeReply.reply().isDone(), 100);
        context.runOnClient(c -> {
            require(anchors.find(first).from().equals(new BlockPos(11, 99, 1))
                    && anchors.locked(anchors.find(first)) && book.linked(first) == root, "Lost ownership on resize");
            resizeReply.settled().run();
        });
        verifyUpdates(context, server, root, first, other);
        var shrink = context.computeOnClient(c -> {
            var response = root.team().call(null, data("{'op':'resize','region':" + first
                    + ",'area':{'from':[12,100,2],'to':[12,100,10]}}"));
            root.team().question().answer(0);
            return response;
        });

        context.waitFor(c -> shrink.isDone(), 100);
        context.runOnClient(c -> {
            require(root.results().phase().equals("building"), "Resize changed the phase");
            root.results().phase("inspect");
            require(previous.equals(anchors.find(first)) && book.linked(first) == root, "Resize did not round trip");
        });
        context.waitFor(c -> root.link().idle(), 100);
        require(resizeReply.reply().join().has("selection"), "Missing resized selection receipt");
        context.runOnClient(c -> {
            root.team().call(null, data(
                    "{'op':'delegate','region':" + first + ",'name':'塔顶设计','selection':'灯室','task':'沿用旧塔身，保留入口。'}"));
            var agent = root.team().agent(1);
            require(agent.active() && agent.started(), "Assignment did not start");

            int region = agent.info().get("region").getAsInt();
            require(anchors.parent(anchors.find(region)) == first, "Wrong parent");
            root.team().call(agent,
                    data("{'op':'delegate','region':" + region + ",'name':'核对尺寸','readOnly':true,'task':'核对挑出空间。'}"));
            var nested = root.team().agent(2);
            require(nested.active() && nested.depth() == 2 && nested.info().get("readOnly").getAsBoolean(),
                    "Nested permissions");
            var part = Values.box(anchors.find(nested.info().get("region").getAsInt()).bounds());
            part.addProperty("block", "stone");
            var build = new JsonObject();
            build.add("parts", new JsonArray());
            build.getAsJsonArray("parts").add(part);
            try {
                nested.invoke("atelier_build", build, root, null);
                throw new AssertionError("Read-only assignment allowed write");
            } catch (IllegalArgumentException expected) {
                require(expected.getMessage().contains("observers") && expected.getMessage().contains("lead"),
                        "Expected an observer restriction, got " + expected.getMessage());
            }
            try {
                root.team().call(nested, data("{'op':'delegate','region':" + nested.info().get("region")
                        + ",'name':'extra','task':'check'}"));
                throw new AssertionError("Depth exceeded");
            } catch (IllegalStateException expected) {
                require(expected.getMessage().contains("limit"), "Unexpected rejection");
            }

            root.team().call(agent, data("{'op':'ask','question':'屋顶用哪种做法？','choices':['氧化铜尖顶','石砖平顶']}"));
        });
        context.runOnClient(c -> require(root.runState() == AtelierSession.RunState.QUESTION
                && root.team().agent(1).waitingForPlayer() && !root.team().agent(2).waitingForPlayer(),
                "Worker question was attributed to the wrong agent"));
        snap(context, "question");
        context.runOnClient(c -> {
            LayoutChecks.question(c);
            c.screen.resize(c, 320, 180);
            LayoutChecks.question(c);
            c.screen.resize(c, c.getWindow().getGuiScaledWidth(), c.getWindow().getGuiScaledHeight());
        });

        context.runOnClient(c -> ConnectionScreenTest.press(c, "atelier.agents"));
        snap(context, "agents");
        context.runOnClient(c -> {
            ConnectionScreenTest.press(c, "塔顶设计");
            require(c.screen.children().stream().noneMatch(EditBox.class::isInstance), "Writable worker");
        });
        snap(context, "worker");
        context.runOnClient(c -> {
            ConnectionScreenTest.clickLinkedRegion(c);
            require(button(c, "atelier.rename") != null && button(c, "atelier.remove") == null,
                    "Linked child not opened");
        });

        snap(context, "child");
        context.runOnClient(c -> c.screen.onClose());
        context.waitTicks(6);
        context.runOnClient(c -> {
            ConnectionScreenTest.press(c, "gui.back");
            ConnectionScreenTest.press(c, "石砖平顶");
            require(root.team().question() == null && !root.team().agent(1).waitingForPlayer(),
                    "Question not resolved");
            boolean leftShown = button(c, "atelier.conversation.new") != null;
            c.setScreen(new AtelierScreen(root, anchors));
            require((button(c, "atelier.conversation.new") != null) == leftShown && button(c, "塔顶设计") != null,
                    "Sidebar preference lost");
            if (!leftShown) {
                ConnectionScreenTest.press(c, "atelier.conversations");
            }
        });

        context.waitTicks(8);
        context.runOnClient(c -> {
            ConnectionScreenTest.press(c, "atelier.conversation.manage");
        });
        snap(context, "conversations");
        ConnectionScreenTest.stackedPages(context);
        context.runOnClient(c -> {
            var search = c.screen.children().stream().filter(EditBox.class::isInstance).map(EditBox.class::cast)
                    .findFirst().orElseThrow();
            search.setValue("栈桥");
            require(button(c, "北岬灯塔") == null && button(c, "东港栈桥") != null, "Conversation filter");
            require(button(c, "atelier.manage") == null, "Redundant region shortcut");
            ConnectionScreenTest.press(c, "gui.back");
            c.setScreen(new SelectionScreen(c.screen, anchors, null));
        });

        snap(context, "tree");
        context.runOnClient(c -> {
            var tower = button(c, "旧塔与礁岸");
            var lamp = button(c, "灯室");
            var child = button(c, "核对尺寸");
            require(tower != null && lamp == null && child == null, "Family occupied more than one row");
            var search = c.screen.children().stream().filter(EditBox.class::isInstance).map(EditBox.class::cast)
                    .findFirst().orElseThrow();
            search.setValue("核对尺寸");
            require(button(c, "核对尺寸") != null && button(c, "旧塔与礁岸") == null,
                    "Finding a delegated selection returned its parent instead");
            search.setValue("无匹配");
            require(button(c, "旧塔与礁岸") == null, "Unfiltered selections");
            search.setValue("礁岸");
            require(c.screen.getFocused() == search && button(c, "引桥落点") == null, "Lost search focus or leaked rows");
            ConnectionScreenTest.press(c, "旧塔与礁岸");
            require(button(c, "atelier.conversation.open") != null &&
                    button(c, "atelier.conversation.open").getY() == button(c, "screen.atelier.close").getY(),
                    "Missing header backlink");
            c.options.guiScale().set(1);
            c.resizeDisplay();
        });

        snap(context, "management");
        context.runOnClient(c -> root.title("北岬灯塔的海岸线、引桥、灯室与夜间通行复查记录"));
        context.waitFor(c -> {
            var link = button(c, "atelier.conversation.open");
            return link != null && link.getWidth() >= 160;
        }, 60);
        snap(context, "management-long");
        var delegated = context.computeOnClient(c -> {
            var link = button(c, "atelier.conversation.open");
            var close = button(c, "screen.atelier.close");
            require(link.active && close.active && link.getX() + link.getWidth() <= close.getX()
                    && link.getY() == close.getY(), "Long session title covered close button");
            ConnectionScreenTest.press(c, "atelier.conversation.open");
            root.title("北岬灯塔");
            c.options.guiScale().set(2);
            c.resizeDisplay();
            require(c.screen instanceof AtelierScreen, "Backlink didn't raise chat");
            return root.team().call(null, data("{'op':'delegate','region':" + first
                    + ",'name':'核对岸线','selection':'外侧','area':{'from':[20,100,3],'to':[21,101,4]},'task':'检查外侧'}"));
        });

        context.waitFor(c -> root.team().agent(3) != null || delegated.isDone(), 100);
        if (delegated.isDone()) {
            delegated.join();
        }
        context.runOnClient(c -> {
            var external = anchors.find(root.team().agent(3).info().get("region").getAsInt());
            var parent = anchors.find(anchors.parent(external));
            require(parent != null && parent.ai() && anchors.readOnly(parent) && anchors.readOnly(external)
                    && parent.bounds().equals(external.bounds()), "Outside assignment bypassed parent permissions");
            root.team().call(null, data("{'op':'delegate','region':" + first
                    + ",'name':'核对朝向','readOnly':true,'task':'检查朝向'}"));

            try {
                root.team().call(null, data("{'op':'delegate','region':" + first
                        + ",'name':'多余任务','readOnly':true,'task':'检查朝向'}"));
                throw new AssertionError("Agent count exceeded");
            } catch (IllegalStateException expected) {
                var status = root.team().call(null, data("{'op':'status'}")).join();
                require(root.team().availableWorkers() == 0 && root.team().agent(5) == null
                        && status.get("queued").getAsInt() == 0 && status.getAsJsonArray("agents").size() == 4,
                        "Excess delegation created a worker or left a queued assignment: " + status);
            }
        });
        context.waitFor(c -> root.team().agent(3).started() && root.team().agent(4).started(), 100);
        context.runOnClient(c -> {
            root.team().agent(4).complete(true);
            root.team().agent(3).complete(true);
            root.team().agent(2).complete(true);
            root.team().agent(1).complete(true);
            require(root.team().agent(1).runState() == AtelierSession.RunState.COMPLETE
                    && root.team().agents().contains(root.team().agent(1)), "No green completion interval");
            c.setScreen(null);
        });

        context.waitFor(c -> root.team().agents().isEmpty(), 100);
        context.runOnClient(c -> require(root.team().agent(1) != null, "Worker report was lost"));
        var forbidden = context.computeOnClient(c -> build(root, 17));
        context.waitFor(c -> forbidden.isDone(), 100);
        require(forbidden.isCompletedExceptionally() || forbidden.join().has("isError"),
                "Overlapping session accepted " + forbidden);
        var a = context.computeOnClient(c -> build(root, 12));
        var b = context.computeOnClient(c -> build(second, 17));
        context.waitFor(c -> a.isDone() && b.isDone(), 80);
        require(!a.join().has("isError") && !b.join().has("isError"), "Build failed " + a.join() + b.join());
        var plans = context
                .computeOnClient(c -> CompletableFuture.allOf(root.design().present(), second.design().present()));
        context.waitFor(c -> plans.isDone(), 100);
        context.runOnClient(c -> {
            require(root.design().ready() && second.design().ready(), "No review");
            require(root.design().canApprove() && second.design().canApprove(),
                    "Cannot approve " + root.busy() + " " + second.busy() + " " + root.design().locked() + " "
                            + second.design().locked());
            root.design().approve();
            second.design().approve();
        });

        context.waitFor(c -> root.results().building() && second.results().building(), 40);
        context.waitFor(c -> c.level.getBlockState(new BlockPos(12, 100, 2)).is(Blocks.STONE), 40);
        var liveResize = context.computeOnClient(c -> {
            var reply = root.invoke("atelier_team", data("{'op':'resize','region':" + first
                    + ",'area':{'from':[12,99,2],'to':[12,100,10]}}"));
            require(!reply.isDone() && anchors.find(first).equals(previous), "Live resize bypassed confirmation");
            root.team().question().answer(0);
            return reply;
        });

        context.waitFor(c -> liveResize.isDone(), 40);
        require(!liveResize.join().has("isError"), "Live resize failed " + liveResize.join());
        context.runOnClient(c -> {
            require(anchors.find(first).from().getY() == 99 && book.linked(first) == root
                    && root.results().building(), "Live resize lost the running job");
            require(c.level.getBlockState(new BlockPos(12, 100, 10)).isAir(), "Testing stop too late");
            root.interrupt();
        });

        context.waitFor(c -> c.level.getBlockState(new BlockPos(17, 100, 10)).is(Blocks.STONE), 160);
        context.waitFor(c -> !root.results().building() && !second.results().building(), 80);
        context.waitFor(c -> second.results().canAcknowledge(anchors.find(other)), 100);
        context.runOnClient(c -> {
            var completed = anchors.find(other);
            require(anchors.editable(completed) && anchors.activity(completed).equals("complete")
                    && book.linked(other) == null && anchors.resultSource(other) == second,
                    "A completed secondary job still occupied or lost its selection");
            c.setScreen(new SelectionScreen(null, anchors, null));
            ConnectionScreenTest.press(c, "引桥落点");
            require(button(c, "atelier.ack") != null, "A result without a problem label could not be cleared");
            ConnectionScreenTest.press(c, "atelier.conversation.open");
            require(book.active() == second && c.screen instanceof AtelierScreen,
                    "Selection details returned to the root instead of the result's source");

            c.setScreen(new SelectionScreen(null, anchors, null));
            ConnectionScreenTest.press(c, "引桥落点");
            ConnectionScreenTest.press(c, "atelier.ack");
            require(anchors.activity(completed).equals("idle") && anchors.resultSource(other) == null
                    && !second.results().canAcknowledge(completed), "Acknowledgement did not clear the result");
            c.setScreen(null);
            book.select(root);

            require(c.level.getBlockState(new BlockPos(12, 100, 10)).isAir(), "Stopped job kept writing before undo");
            root.history(false);
        });
        context.waitFor(c -> c.level.getBlockState(new BlockPos(12, 100, 2)).isAir(), 80);
        context.waitFor(c -> !root.results().building(), 80);
        context.runOnClient(c -> {
            require(c.level.getBlockState(new BlockPos(17, 100, 2)).is(Blocks.STONE), "Undo crossed sessions");
            root.history(true);
        });

        context.waitFor(c -> c.level.getBlockState(new BlockPos(12, 100, 2)).is(Blocks.STONE), 80);
        context.waitFor(c -> !root.results().building(), 80);
        context.runOnClient(c -> {
            require(c.level.getBlockState(new BlockPos(12, 100, 10)).isAir(), "Stopped session kept writing");
            require(anchors.managed().size() == 3
                    && anchors.managed().stream().allMatch(item -> anchors.parent(item) == 0),
                    "Leaked temporary selections");
            var restart = new Local();
            root.connectApi(restart);
            require(root.constructionPaused(), "Reconnect resumed a player stop");
            require(root.send("继续下一阶段"), "Could not send a new instruction");
            restart.turn.complete(data("{'role':'assistant','content':'继续'}"));
        });

        context.waitFor(c -> !root.constructionPaused() && !root.busy(), 100);
        var source = context.computeOnClient(c -> {
            String scope = second.scope;
            root.disconnect();
            var restored = book.all().stream().filter(chat -> chat.scope.equals(scope)).findFirst().orElseThrow();
            var saved = restored.snapshot();
            restored.connectApi(new Local());
            restored.restore(saved, true);
            book.select(restored);
            return restored;
        });
        context.waitFor(c -> source.selectionReferenceProblem(anchors.find(other)) == null, 100);
        var config = FabricLoader.getInstance().getConfigDir();
        var original = AtelierPaths.conversationDirectory(AtelierPaths.configuration(config),
                AtelierPaths.legacy(config));
        context.runOnClient(c -> {
            require(!root.ready() && source.ready(), "Missing ready secondary chat with a disconnected root");
            var prior = root.draft();
            var inactive = book.all().stream().filter(chat -> chat != source).findFirst().orElseThrow();
            LayoutChecks.selectionReference(c, source, inactive, anchors.find(other));
            require(root.draft().equals(prior) && !anchors.locked(anchors.find(other)),
                    "A reference edited the root draft or gave the source control");
            book.select(inactive);
            require(book.all().size() == 2 && book.all().stream().anyMatch(chat -> chat.title().equals("北岬灯塔"))
                    && book.all().stream().anyMatch(chat -> chat.title().equals("东港栈桥")),
                    "Disconnect failed to retain both conversations");
            openArchive(c, root, original.resolve("delete-all"));
            root.connectApi(new ChatApi(
                    URI.create("http://127.0.0.1:1/v1/chat/completions"), "local-model", "", false));
            book.create();
            c.setScreen(new AtelierScreen(root, anchors));
            ConnectionScreenTest.press(c, "atelier.conversation.settings");
        });

        snap(context, "settings");
        context.runOnClient(c -> {
            LayoutChecks.session(c);
            c.screen.resize(c, 320, 180);
            LayoutChecks.session(c);
            c.screen.resize(c, c.getWindow().getGuiScaledWidth(), c.getWindow().getGuiScaledHeight());
        });
        context.runOnClient(c -> {
            var fields = c.screen.children().stream().filter(EditBox.class::isInstance).map(EditBox.class::cast)
                    .toList();
            fields.getFirst().setValue("松林驿站");
            fields.getLast().setValue("second-model");
        });
        snap(context, "settings-save-enabled");
        var otherPlan = context.computeOnClient(c -> {
            ConnectionScreenTest.press(c, "atelier.settings.save_short");
            require(book.active().chatApi().options().model().equals("second-model")
                    && root.chatApi().options().model().equals("local-model"), "Model choice leaked");
            return book.active();
        });
        // The second pair of designs uses the empty column beside each completed row.
        context.runOnClient(c -> {
            anchors.resize(anchors.find(first), BlockBox.of(new BlockPos(12, 99, 2), new BlockPos(13, 100, 10)));
            anchors.resize(anchors.find(other), BlockBox.of(new BlockPos(17, 100, 2), new BlockPos(18, 100, 10)));
        });
        claim(context, root, first);
        claim(context, otherPlan, other);
        var left = context.computeOnClient(c -> build(root, 13));
        var right = context.computeOnClient(c -> build(otherPlan, 18));
        context.waitFor(c -> left.isDone() && right.isDone(), 100);
        String query = "{'from':[13,100,10],'to':[13,100,10]}";
        var mine = context.computeOnClient(c -> root.invoke("atelier_section", data(query)));
        var theirs = context.computeOnClient(c -> otherPlan.invoke("atelier_section", data(query)));
        context.waitFor(c -> mine.isDone() && theirs.isDone(), 100);
        require(mine.join().toString().contains("stone"), "First survey lost its own projection");
        String otherProjection = theirs.join().toString();
        require(otherProjection.contains("air") && !otherProjection.contains("stone"), "Crossed survey projections");
        var reviewA = context.computeOnClient(c -> root.design().present());
        var reviewB = context.computeOnClient(c -> otherPlan.design().present());
        context.waitFor(c -> reviewA.isDone() && reviewB.isDone(), 100);
        require(root.design().ready() && otherPlan.design().ready(),
                "Review routing " + reviewA.join() + reviewB.join());
        snap(context, "review");
        context.runOnClient(LayoutChecks::chatNotification);
        context.runOnClient(c -> {
            root.design().approve();
            otherPlan.design().discard();
        });

        context.waitFor(c -> c.level.getBlockState(new BlockPos(13, 100, 10)).is(Blocks.STONE), 160);
        context.runOnClient(c -> {
            require(c.level.getBlockState(new BlockPos(18, 100, 10)).isAir(), "Approval crossed sessions");
            require(root.lines().size() >= 2, "Review cleared chat");
            book.select(root);
        });
        snap(context, "approved");
        context.waitFor(c -> book.removable(root) && book.removable(otherPlan), 100);
        context.runOnClient(c -> {
            ConnectionScreenTest.press(c, "atelier.conversation.manage");
            LayoutChecks.replace(c, "atelier.conversation.delete", "atelier.conversation.confirm_delete");
            require(book.all().size() == 2, "Deleted before confirmation");
            ConnectionScreenTest.press(c, "atelier.conversation.confirm_delete");
        });
        context.waitFor(c -> !book.all().contains(root), 120);
        context.runOnClient(c -> {
            require(book.active() == otherPlan && otherPlan.ready() && root.ready() && root.lines().isEmpty()
                    && !root.send("removed"), "Primary removal interrupted another session or accepted a message");
            ConnectionScreenTest.press(c, "atelier.conversation.delete");
            ConnectionScreenTest.press(c, "atelier.conversation.confirm_delete");
        });
        context.waitFor(c -> book.all().isEmpty(), 120);
        context.runOnClient(c -> {
            ConnectionScreenTest.press(c, "gui.back");
            require(book.all().isEmpty(), "Empty book recreated the deleted primary");
            ConnectionScreenTest.press(c, "atelier.conversation.new");
            require(book.all().size() == 1 && book.active() != root && book.active().ready(),
                    "Could not create after deleting all sessions");

            var firstNew = book.active();
            require(firstNew.number == 1, "Deleted sessions held numbers");
            firstNew.title("Custom");
            book.create();
            var nextNew = book.active();
            require(nextNew.number == 1, "Renamed session held number");
            firstNew.title("");
            require(firstNew.number == 2 && nextNew.number == 1, "Cleared title changed existing numbers");
            require(book.remove(nextNew), "Could not remove test session");

            for (int i = 0; i < 10; i++) {
                book.create();
            }
            c.screen.tick();
            ConnectionScreenTest.press(c, "atelier.conversation.manage");
            var next = button(c, "atelier.next");
            require(next != null && next.active, "No paging for long session list");
            next.onPress();
            require(button(c, "atelier.previous").active, "Manager did not advance");
            ConnectionScreenTest.press(c, "gui.back");
            if (button(c, "atelier.agent.main") != null) {
                ConnectionScreenTest.press(c, "atelier.agents");
            }
        });

        context.waitTicks(7);
        context.runOnClient(c -> {
            if (button(c, "atelier.conversation.new") != null) {
                ConnectionScreenTest.press(c, "atelier.conversations");
            }
        });
        context.waitTicks(7);
        context.runOnClient(c -> {
            ConnectionScreenTest.press(c, "atelier.conversation.manage");
            LayoutChecks.switchPage(c, "atelier.conversation.pending", "gui.back", "atelier.search");
        });

        snap(context, "pending-compact");
        context.runOnClient(c -> {
            c.setScreen(null);
            root.disconnect();
        });
        context.waitFor(c -> root.link().idle(), 80);
        var local = new Local();
        context.runOnClient(c -> {
            openArchive(c, root, original);
            root.connectApi(local);
            if (!anchors.hasSelection()) {
                anchors.add(new BlockPos(12, 100, 2));
            }

            require(root.lines().stream().filter(l -> !l.event()).map(AtelierScreen.Line::text).toList()
                    .equals(List.of("继续下一阶段", "继续")),
                    "Earlier instruction and reply were not restored: " + root.lines());
            root.title("消息顺序");
            root.design().automatic(true);
            c.setScreen(new AtelierScreen(root, anchors));
        });
        // Until publication completes, both inputs intentionally have the same chat-only context.
        context.waitFor(c -> root.siteReadable() && root.selectionReady(), 100);
        context.runOnClient(c -> require(root.send("第一条") && root.send("第二条") && root.send("第二段")
                && anchors.add(new BlockPos(31, 100, 2)), "Could not queue the first selection"));
        context.waitFor(c -> root.selectionReady(), 100);
        context.runOnClient(c -> require(root.send("第三条") && anchors.add(new BlockPos(32, 100, 2)),
                "Could not queue the second selection"));
        context.waitFor(c -> root.selectionReady(), 100);
        context.runOnClient(c -> {
            require(root.send("第四条"), "Could not queue the newest selection");
            requireQueue(root, QUEUE_MERGED, "第三条", "第四条");
            require(root.runState() == AtelierSession.RunState.WORKING && local.requests == 1
                    && root.lines().stream().filter(l -> !l.event()).count() == 3,
                    "The pending messages did not stay behind the active turn");
        });

        snap(context, "queue");
        context.runOnClient(c -> {
            var sendNow = button(c, "atelier.send_now");
            require(sendNow != null && sendNow.visible && !sendNow.active && !root.canSendNow(),
                    "A running API turn did not disable immediate send");
            var screen = c.screen;
            var composer = screen.getFocused();
            click(c, sendNow);
            require(!sendNow.keyPressed(GLFW.GLFW_KEY_ENTER, 0, 0) && screen.getFocused() == composer,
                    "Disabled immediate send took keyboard input or composer focus");
            requireQueue(root, QUEUE_MERGED, "第三条", "第四条");
            require(local.requests == 1, "Disabled immediate send dispatched or interrupted the active turn");
        });
        editQueue(context, root, local);
        context.runOnClient(c -> {
            c.screen.onClose();
            require(c.screen == null, "Could not leave chat in the background");
            local.followup.complete(data("{'role':'assistant','content':'已收到'}"));
        });
        context.waitFor(c -> root.runState() == AtelierSession.RunState.COMPLETE, 80);
        context.runOnClient(c -> {
            requireQueue(root);
            require(root.lines().stream().filter(l -> !l.event()).map(AtelierScreen.Line::text).toList()
                    .equals(List.of("继续下一阶段", "继续", "第一条", QUEUE_CLOSED, QUEUE_ESCAPED, "已收到",
                            QUEUE_RESUBMITTED, "已收到")),
                    "Incorrect turn order: " + root.lines());
            requireUndelivered(root, QUEUE_CLOSED);
            requireUndelivered(root, QUEUE_ESCAPED);
            var resent = root.lines().stream().filter(l -> l.player() && l.text().equals(QUEUE_RESUBMITTED))
                    .findFirst().orElseThrow();
            require(local.requests == 2 && resent.delivered() && root.canRewind(resent)
                    && root.draft().equals(QUEUE_DRAFT),
                    "The explicitly resubmitted message lost its chat rewind or the independent draft");
            require(root.results().phase().equals("idle"), "Unexpected workspace activity");
        });

        snap(context, "completed-passive");
        context.runOnClient(
                c -> require(root.runState() == AtelierSession.RunState.COMPLETE, "Passive chat consumed a result"));
        context.getInput().pressKey(ConnectionScreenTest.binding(context, "key.axiom_atelier.open"));
        context.waitFor(c -> c.screen instanceof AtelierScreen, 40);
        snap(context, "completed");
        context.runOnClient(c -> {
            require(root.runState() == AtelierSession.RunState.COMPLETE, "Scrolled-away result marked read");

            for (int i = 0; i < 32; i++) {
                c.screen.mouseScrolled(c.screen.width / 2, c.screen.height / 2, 0, -1);
            }
        });
        context.waitFor(c -> root.runState() == AtelierSession.RunState.IDLE, 40);
        context.runOnClient(c -> {
            if (button(c, "消息顺序") == null) {
                ConnectionScreenTest.press(c, "atelier.conversations");
            }
        });

        snap(context, "completed-sidebar");
        branchChoices(context, root, local);
        context.runOnClient(c -> {
            ConnectionScreenTest.press(c, "消息顺序");
            require(root.runState() == AtelierSession.RunState.IDLE, "Viewing did not clear completion");
            c.setScreen(null);
            require(book.all().size() == 2 && book.all().getLast().title().equals("东港栈桥")
                    && book.remove(book.all().getLast()), "Previous provider chat not retained or removable");
            root.draft("继续修桥");
            book.create();
            var secondChat = book.active();
            require(secondChat != root, "Missing second chat");
            require(root.design().automatic() && !secondChat.design().automatic(),
                    "Queued messages reset build mode or a new conversation inherited it");
            secondChat.title("另一个会话");
            secondChat.draft("未发送");
            book.select(root);
        });

        context.waitFor(c -> root.link().idle(), 80);
        var firstBox = context.computeOnClient(c -> {
            anchors.clear();
            require(anchors.add(new BlockPos(10, 102, 6)), "Could not select the area to stash");
            anchors.extend(new BlockPos(9, 100, 3));
            anchors.rename(0, "跨次选区");
            var area = anchors.managed().getFirst();
            anchors.permission(area, Anchors.Permission.READ);
            require(anchors.add(new BlockPos(20, 101, 1)), "Could not select the second area");
            return area;
        });
        context.waitFor(c -> root.consentReady(), 100);
        context.runOnClient(c -> {
            var team = root.team();
            var obsolete = team.call(null, data("{'op':'stash','region':" + anchors.lastId() + "}"));
            require(anchors.rename(1, "已修改"), "Could not revise the selection to invalidate its stash");
            team.question().answer(0);
            require(Values.text(obsolete.join(), "error", "").contains("expired"),
                    "An outdated stash request was accepted");
        });
        context.waitFor(c -> root.consentReady(), 100);
        var receipt = context.computeOnClient(c -> {
            var team = root.team();
            var declined = team.call(null, data("{'op':'stash','region':" + anchors.lastId() + "}"));
            team.question().answer(1);
            require(!declined.join().get("saved").getAsBoolean(), "Declined stash was saved");
            var accepted = team.call(null, data("{'op':'stash','region':" + firstBox.id() + "}"));
            require(!accepted.isDone() && team.question().text().contains("跨次选区"), "Missing stash confirmation");
            team.question().answer(0);
            return accepted;
        });
        context.waitFor(c -> receipt.isDone(), 80);
        require(Values.flag(receipt.join(), "saved", false), "Missing stash receipt: " + receipt.join());
        int persistent = selectionPolicies(context, root, firstBox);
        questionHistory(context, root);
        notificationHistory(context, root);
        claim(context, root, persistent);

        var saved = selectionMasks(context, root);
        var key = persistentSelectionKey(saved);
        require(saved.has("version") && saved.has("entries"), "Missing one-time stash: " + saved);
        var entries = saved.getAsJsonObject("entries");
        require(entries.size() == 1 && !entries.has(key), "Persistent selection leaked into stash: " + saved);
        var stashed = entries.entrySet().iterator().next().getValue().getAsJsonObject();
        require(Values.text(stashed, "name", "").equals("跨次选区") && Values.flag(stashed, "readOnly", false)
                && !stashed.has("permission"), "The live permission change rewrote the stash: " + stashed);
        context.runOnClient(c -> require(anchors.locked(anchors.find(persistent)) && root.results().claimed()
                && anchors.permission(firstBox) == Anchors.Permission.WRITE,
                "Reload fixture lost its live work or permission"));
    }

    private static CompletableFuture<JsonObject> selectionPolicy(AtelierSession root, String op, int region) {
        return root.invoke("atelier_team", data("{'op':'" + op + "','region':" + region + "}"))
                .thenApply(ConversationTest::toolData);
    }

    private static CompletableFuture<JsonObject> pendingSelectionPolicy(AtelierSession root, String op, int region) {
        var reply = selectionPolicy(root, op, region);
        var question = root.team().question();
        require(!reply.isDone() && question != null && question.selectionPolicyChange() && question.region() == region
                && question.batch().isEmpty() && question.text().contains(root.anchors().find(region).title()),
                op + " did not ask independently for the selected area");
        return reply;
    }

    private static void rejectPersistence(AtelierSession root, Anchors.Anchor area, Anchors.Permission permission) {
        require(root.anchors().permission(area) == permission, "Unexpected permission before persist: " + permission);
        try {
            selectionPolicy(root, "persist", area.id());
            throw new AssertionError("A " + permission + " selection could request persistence");
        } catch (IllegalArgumentException expected) {
            require(expected.getMessage().contains("read-only") && root.team().question() == null
                    && !root.anchors().persistent(area), "Unexpected persist rejection: " + expected);
        }
    }

    private static void refuseAndExpireSelectionPolicy(ClientGameTestContext context, AtelierSession root, int region,
            String op, String receipt, String rename) {
        context.runOnClient(c -> {
            var anchors = root.anchors();
            var declined = pendingSelectionPolicy(root, op, region);
            root.team().question().answer(1);
            require(!Values.flag(declined.join(), receipt, true) && root.team().question() == null
                    && !selectionPolicyApplied(anchors, anchors.find(region), op),
                    op + " refusal changed the selection: " + declined.join());

            var expired = pendingSelectionPolicy(root, op, region);
            var question = root.team().question();
            require(anchors.rename(anchors.find(region), rename), "Could not change the target of " + op);
            question.answer(0);
            require(Values.text(expired.join(), "error", "").contains("expired") && root.team().question() == null
                    && !selectionPolicyApplied(anchors, anchors.find(region), op),
                    "An outdated " + op + " request was accepted: " + expired.join());
        });
        context.waitFor(c -> root.consentReady(), 100);
    }

    private static boolean selectionPolicyApplied(Anchors anchors, Anchors.Anchor area, String op) {
        return op.equals("persist") ? anchors.persistent(area) : anchors.adopted(area);
    }

    private static void approveSelectionPolicy(ClientGameTestContext context, AtelierSession root, int region,
            String op, String receipt) {
        var reply = context.computeOnClient(c -> {
            var pending = pendingSelectionPolicy(root, op, region);
            c.setScreen(new AtelierScreen(root, root.anchors()));
            return pending;
        });
        snap(context, "selection-" + op);
        context.runOnClient(c -> {
            var accept = button(c, "atelier.team." + op + ".accept");
            require(accept != null && accept.visible && accept.active
                    && c.screen.mouseClicked(accept.getX() + accept.getWidth() / 2,
                            accept.getY() + accept.getHeight() / 2, 0),
                    "Could not click the " + op + " approval");
            require(!reply.isDone(), op + " reported success before the server confirmed the change");
            c.setScreen(null);
        });
        context.waitFor(c -> reply.isDone(), 100);
        require(Values.flag(reply.join(), receipt, false), "Missing " + op + " receipt: " + reply.join());
    }

    private static int selectionPolicies(ClientGameTestContext context, AtelierSession root, Anchors.Anchor stashed) {
        var anchors = root.anchors();
        context.runOnClient(c -> anchors.permission(stashed, Anchors.Permission.DENY));
        context.waitFor(c -> root.consentReady(), 100);
        context.runOnClient(c -> {
            rejectPersistence(root, stashed, Anchors.Permission.DENY);
            anchors.permission(stashed, Anchors.Permission.WRITE);
        });
        context.waitFor(c -> root.consentReady(), 100);
        context.runOnClient(c -> rejectPersistence(root, stashed, Anchors.Permission.WRITE));

        var mark = Values.box(BlockBox.of(PERSISTENT_FROM, PERSISTENT_TO));
        mark.addProperty("name", "塔坪AI选区");
        int region = toolData(tool(context, root, "mark", mark.toString())).get("id").getAsInt();
        context.runOnClient(c -> {
            var a = anchors.find(region);
            require(a.ai() && anchors.readOnly(a) && !anchors.adopted(a) && !anchors.persistent(a),
                    "An AI mark did not start as a temporary, unadopted READ selection");
        });

        refuseAndExpireSelectionPolicy(context, root, region, "persist", "persistent", "塔坪留存选区");
        approveSelectionPolicy(context, root, region, "persist", "persistent");
        context.runOnClient(c -> {
            var a = anchors.find(region);
            require(anchors.persistent(a) && !anchors.adopted(a) && anchors.readOnly(a) && !anchors.locked(a),
                    "Persistence also adopted, upgraded or locked the AI selection");
        });

        refuseAndExpireSelectionPolicy(context, root, region, "promote", "adopted", PERSISTENT_SELECTION);
        approveSelectionPolicy(context, root, region, "promote", "adopted");
        context.runOnClient(c -> {
            var a = anchors.find(region);
            require(a.ai() && anchors.adopted(a) && anchors.persistent(a) && anchors.readOnly(a) && !anchors.locked(a),
                    "Adoption lost the AI origin or persistence, upgraded access, or granted a claim");
            anchors.permission(a, Anchors.Permission.WRITE);
        });
        context.waitFor(c -> root.consentReady(), 100);
        return region;
    }

    private static JsonObject selectionMasks(ClientGameTestContext context, AtelierSession root) {
        var future = context.computeOnClient(c -> root.link().call("selection_masks", data("{'restore':true}")));
        context.waitFor(c -> future.isDone(), 80);
        var reply = future.join();
        require(!reply.has("error"), "Could not read saved selections: " + reply);
        return reply;
    }

    private static String persistentSelectionKey(JsonObject reply) {
        require(reply.has("persistent") && reply.getAsJsonObject("persistent").size() == 1,
                "Expected one persistent selection outside the stash: " + reply);
        var entry = reply.getAsJsonObject("persistent").entrySet().iterator().next();
        var a = entry.getValue().getAsJsonObject();
        require(Values.text(a, "name", "").equals(PERSISTENT_SELECTION) && Values.flag(a, "ai", false)
                && Values.flag(a, "adopted", false) && Values.text(a, "permission", "").equals("WRITE")
                && Values.flag(a, "box", false) && Values.point(a, "from").equals(PERSISTENT_FROM)
                && Values.point(a, "to").equals(PERSISTENT_TO), "Wrong persistent selection metadata: " + a);
        return entry.getKey();
    }

    private static JsonObject consumedStash(ClientGameTestContext context, AtelierSession root) {
        var reply = selectionMasks(context, root);
        require(!reply.has("entries") && !reply.has("version"), "Stashed selections were not consumed: " + reply);
        persistentSelectionKey(reply);
        return reply.getAsJsonObject("persistent");
    }

    private static void restoredPersistentSelection(AtelierSession root) {
        var anchors = root.anchors();
        var a = anchors.managed().stream().filter(area -> area.name().equals(PERSISTENT_SELECTION)).findFirst()
                .orElseThrow(() -> new AssertionError("Missing restored persistent selection"));
        require(a.ai() && anchors.adopted(a) && anchors.persistent(a)
                && anchors.permission(a) == Anchors.Permission.WRITE && a.box()
                && a.from().equals(PERSISTENT_FROM) && a.to().equals(PERSISTENT_TO),
                "Restored the wrong persistent selection: " + a);
        require(!anchors.locked(a) && !root.results().owns(a.id()) && !root.results().claimed()
                && root.results().phase().equals("idle") && !root.design().hasDraft()
                && root.conversations().linked(a.id()) == null, "Persistent selection restored transient work");
    }

    private static void openArchive(Minecraft client, AtelierSession root, Path directory) {
        var book = root.conversations();
        book.closeOthers(false);
        book.leave();
        root.clearConversation();
        book.enter(directory, client);
    }

    private static void branchChoices(ClientGameTestContext context, AtelierSession root, Local local) {
        var book = root.conversations();
        var before = context.computeOnClient(c -> root.lines());
        context.runOnClient(c -> {
            var title = button(c, "消息顺序");
            require(c.screen.mouseClicked(title.getX() + 12, title.getY() + 5, 1)
                    && button(c, "atelier.conversation.branch") != null, "No sidebar actions");
        });
        snap(context, "sidebar-actions");
        context.runOnClient(c -> {
            ConnectionScreenTest.press(c, "atelier.conversation.branch");
            var branch = book.active();
            require(branch != root && branch.ready() && !branch.scope.equals(root.scope) && !branch.design().automatic()
                    && branch.team().question() == null && branch.tasks().steps().isEmpty()
                    && !branch.results().claimed()
                    && branch.lines().stream().filter(l -> !l.event()).map(AtelierScreen.Line::text).toList()
                            .equals(List.of("继续下一阶段", "继续", "第一条", "已收到", QUEUE_RESUBMITTED, "已收到"))
                    && local.child.history == null, "Branch copied local undelivered lines or live state");
        });

        context.waitTicks(7);
        context.runOnClient(c -> ConnectionScreenTest.press(c, "atelier.conversation.manage"));
        context.waitTicks(7);
        context.runOnClient(c -> {
            var row = button(c, book.active().title());
            require(row != null && c.screen.mouseClicked(row.getX() + 12, row.getY() + 6, 1),
                    "No right click in full list");
            ConnectionScreenTest.press(c, "atelier.conversation.rename");
            var field = c.screen.children().stream().filter(EditBox.class::isInstance).map(EditBox.class::cast)
                    .findFirst().orElseThrow();
            field.setValue("西侧分支");
            c.screen.keyPressed(GLFW.GLFW_KEY_ENTER, 0, 0);
            require(book.active().title().equals("西侧分支") && root.title().equals("消息顺序"),
                    "Rename targeted the wrong session");
        });

        snap(context, "renamed");
        context.runOnClient(c -> {
            var branch = book.active();
            var row = button(c, branch.title());
            require(c.screen.mouseClicked(row.getX() + 12, row.getY() + 6, 1), "No delete menu");
            var remove = c.screen.children().stream().filter(Button.class::isInstance).map(Button.class::cast)
                    .filter(b -> b.visible && b.active
                            && b.getMessage().getString()
                                    .equals(Component.translatable("atelier.conversation.delete").getString()))
                    .findFirst().orElseThrow();
            require(c.screen.mouseClicked(remove.getX() + 6, remove.getY() + 6, 0),
                    "Context delete missed its hit box");
            require(button(c, "atelier.conversation.confirm_delete") != null && book.active() == branch,
                    "Delete bypassed confirmation");
        });

        context.waitTicks(9);
        var deletedBranch = context.computeOnClient(c -> {
            var target = book.active();
            ConnectionScreenTest.press(c, "atelier.conversation.confirm_delete");
            return target;
        });
        context.waitFor(c -> !book.all().contains(deletedBranch), 120);
        context.runOnClient(c -> {
            ConnectionScreenTest.press(c, "消息顺序");
            var earlier = before.stream().filter(l -> l.text().equals("已收到")).findFirst().orElseThrow();
            require(book.active() == root && book.all().size() == 2 && book.branch(root, earlier),
                    "Earlier answer not branchable");
            var first = book.active();
            require(first.send("分支独立消息"), "Branch rejected the new message");
            String branchHistory = local.child.history.toString();
            require(branchHistory.contains("第一条") && !branchHistory.contains("第二条")
                    && !branchHistory.contains(QUEUE_CLOSED) && !branchHistory.contains(QUEUE_RESUBMITTED),
                    "Earlier branch included subsequent or unsent input");
            local.child.turn.complete(data("{'role':'assistant','content':'新分支回答'}"));
        });

        context.waitFor(c -> !book.active().busy(), 80);
        context.runOnClient(c -> {
            var branch = book.active();
            book.select(root);
            require(book.remove(branch) && root.lines().equals(before) && root.design().automatic()
                    && !local.history.toString().contains("分支独立消息"), "Branch changed original");
        });
        context.waitTicks(8);
        context.runOnClient(c -> {
            for (int i = 0; i < 50; i++) {
                c.screen.mouseScrolled(c.screen.width / 2, c.screen.height / 2, 0, -1);
            }
        });

        context.waitTicks(8);
        context.runOnClient(c -> {
            for (int y = c.screen.height - 4; y >= 60; y -= 6) {
                c.screen.mouseClicked(c.screen.width / 2, y, 1);
                if (button(c, "atelier.conversation.copy") != null) {
                    break;
                }
            }

            require(button(c, "atelier.conversation.copy") != null && button(c, "atelier.conversation.branch") != null,
                    "Message has no menu");
        });
        snap(context, "message-actions");
        context.runOnClient(c -> c.screen.keyPressed(GLFW.GLFW_KEY_ESCAPE, 0, 0));
    }

    private static void notificationHistory(ClientGameTestContext context, AtelierSession root) {
        var book = root.conversations();
        var other = context.computeOnClient(c -> book.all().getLast());
        var notices = root.workspace().notices();
        int scale = context.computeOnClient(c -> c.options.guiScale().get());
        context.runOnClient(c -> {
            // Leave room for both cards beside the interactive decision history.
            c.options.guiScale().set(1);
            c.resizeDisplay();
            c.setScreen(new AtelierScreen(root, root.anchors()));
            notices.remove(root, false);
            notices.remove(other, false);
            notices.add(root, "complete", Component.literal("旧阶段施工完成"), 82);
            root.results().notify("complete", "桥墩施工完成");
            notices.add(other, "complete", Component.literal("桥面施工完成"), 82);
            notices.clearCompletion(root, 82);
        });

        context.waitTicks(9);
        context.runOnClient(c -> {
            int width = c.screen.width;
            var stack = notices.bounds(width);
            require(stack != null && stack.height() == 72, "Expected two active notices");
            // Restrict the window layout without changing the physical viewport or the notice count.
            c.screen.resize(c, width, 55);
            var narrowed = notices.bounds(width);
            require(narrowed == null || narrowed.height() == 36, "The notice layout ignored the smaller window");
            require(!notices.click(width, width - 14, stack.top() + 49),
                    "A card outside the current fit accepted its old hit box");
        });
        context.waitTicks(4);
        context.runOnClient(c -> c.screen.resize(c, c.getWindow().getGuiScaledWidth(),
                c.getWindow().getGuiScaledHeight()));
        context.waitTicks(5);
        snap(context, "other-toast");
        context.runOnClient(c -> {
            int width = c.screen.width;
            require(notices.bounds(width).height() == 72 && book.active() == root, "Missing background card");
            int clickY = notices.bounds(width).top() + 13;
            c.options.hideGui = true;
            require(!notices.click(width, width - 36, clickY), "Hidden card accepted a click");
        });

        context.waitTicks(106);
        context.runOnClient(c -> c.options.hideGui = false);
        context.waitTicks(4);
        context.getInput().pressKey(ConnectionScreenTest.binding(context, "key.atelier.focus"));
        context.waitFor(c -> c.screen instanceof AtelierScreen, 40);
        context.waitTicks(5);
        context.runOnClient(c -> {
            int width = c.screen.width;
            var stack = notices.bounds(width);
            require(stack != null && notices.click(width, width - 36, stack.top() + 13) && book.active() == other,
                    "Card expired or opened the wrong chat");
            require(!notices.click(width, width - 14, stack.top() + 13),
                    "Dismiss accepted a card that has not moved yet");
        });

        context.waitTicks(4);
        context.runOnClient(c -> {
            int width = c.screen.width;
            var stack = notices.bounds(width);
            require(stack.height() == 36 && notices.click(width, width - 14, stack.top() + 13)
                    && book.active() == other && notices.bounds(width) == null, "Dismiss changed the chat");
            c.setScreen(null);
            book.select(root);
            c.options.guiScale().set(scale);
            c.resizeDisplay();
        });
    }

    private static void emptyRewind(ClientGameTestContext context, AtelierSession root) {
        String message = "检查空会话";
        var book = root.conversations();
        context.waitFor(c -> {
            var access = root.accessReady();
            return root.siteReadable() && access.isDone() && !access.isCompletedExceptionally();
        }, 100);
        var chat = context.computeOnClient(c -> {
            book.create();
            require(book.active() != root && book.active().ready(), "Could not open a fresh chat");
            c.setScreen(new AtelierScreen(root, root.anchors()));
            return book.active();
        });
        String scope = chat.scope;
        snap(context, "empty-send");
        context.runOnClient(c -> {
            var input = (EditBox) c.screen.getFocused();
            var send = button(c, "screen.atelier.send");
            require(input.getValue().isEmpty() && send != null && send.visible && !send.active
                    && button(c, "atelier.stop") == null,
                    "An idle empty composer offered an active send or stop");
            input.setValue("   ");
            require(!send.active && !send.mouseClicked(send.getX() + 3, send.getY() + 3, 0) && chat.lines().isEmpty(),
                    "Whitespace activated send");
            input.setValue(message);
            require(send.active && send.mouseClicked(send.getX() + 3, send.getY() + 3, 0),
                    "Entering a message did not enable send");
        });
        context.waitFor(c -> chat.busy() && chat.lines().stream().anyMatch(line -> line.text().equals(message)), 40);
        context.runOnClient(c -> {
            c.screen.tick();
            var input = (EditBox) c.screen.getFocused();
            require(input.getValue().isEmpty() && button(c, "atelier.stop").active
                    && button(c, "screen.atelier.send") == null, "Sending did not switch the empty composer to stop");
            input.setValue("Another message");
            require(button(c, "screen.atelier.send").active && button(c, "atelier.stop") == null,
                    "A running turn blocked valid new input");
            input.setValue("");
            ConnectionScreenTest.stop(c);
            var line = chat.lines().stream().filter(l -> l.player() && l.text().equals(message)).findFirst()
                    .orElseThrow();
            require(chat.rewind(line, true, null).join() == 0 && chat.lines().isEmpty()
                    && chat.activityLabel().equals(Component.translatable("atelier.stopping").getString()),
                    "Rewinding the only turn hid the pending stop");
        });
        context.waitFor(c -> chat.link().idle(), 80);
        snap(context, "rewind-empty");
        context.runOnClient(c -> {
            require(chat.scope.equals(scope) && book.active() == chat && chat.constructionPaused()
                    && chat.lines().isEmpty() && chat.queued().isEmpty() && chat.activityLabel().isEmpty()
                    && chat.draft().equals(message) && ((EditBox) c.screen.getFocused()).getValue().equals(message)
                    && button(c, "screen.atelier.send").active,
                    "An empty rewind did not restore the initial chat and draft without lifting the stop");
            chat.interrupt();
            require(!chat.activityLabel().isEmpty(), "A new stop was hidden by the earlier empty rewind");
        });
        context.waitFor(c -> chat.link().idle(), 80);
        context.runOnClient(c -> {
            require(chat.activityLabel().equals(Component.translatable("atelier.paused").getString()),
                    "The empty transcript hid a subsequent confirmed construction stop");
            chat.interrupt();
            chat.link().disconnect();
            require(chat.lines().isEmpty() && chat.constructionPaused()
                    && chat.activityLabel().equals(Component.translatable("atelier.unknown").getString()),
                    "The empty transcript hid an unconfirmed stop result");
            book.select(root);
            require(book.remove(chat), "Could not remove the temporary chat");
            c.setScreen(new AtelierScreen(root, root.anchors()));
        });
    }

    private static void stopReceiptActivity(ClientGameTestContext context, TestServerContext server,
            AtelierSession root) {
        var book = root.conversations();
        var session = context.computeOnClient(c -> {
            book.create();
            require(book.active() != root, "Could not create the stop receipt chat");
            c.setScreen(new AtelierScreen(root, root.anchors()));
            return book.active();
        });
        var fixture = new StopActivity(session);
        var restore = server.computeOnServer(fixture::install);
        try {
            context.waitFor(c -> session.ready() && session.siteReadable() && session.selectionReady(), 100);
            context.runOnClient(c -> require(session.send("核对停止回执"), "Could not start the stop receipt turn"));
            context.waitFor(c -> session.busy() && session.lines().stream().anyMatch(AtelierScreen.Line::player), 80);
            context.runOnClient(c -> {
                c.screen.tick();
                ConnectionScreenTest.stop(c);
            });
            context.waitFor(c -> c.screen instanceof AtelierScreen chat
                    && fixture.check(key -> showsChatActivity(chat, key)), 160);
        } finally {
            server.runOnServer(game -> restore.run());
            context.runOnClient(c -> {
                book.select(root);
                require(book.remove(session), "Could not remove the stop receipt chat");
                c.setScreen(new AtelierScreen(root, root.anchors()));
            });
        }
    }

    private static boolean showsChatActivity(AtelierScreen chat, String key) {
        var rows = (List<?>) field(AtelierScreen.class, chat, "wrappedRows");
        int first = (int) field(AtelierScreen.class, chat, "firstVisible");
        int visible = (int) field(AtelierScreen.class, chat, "visibleMessages");
        return visible > 0 && first + visible == rows.size()
                && Component.translatable(key).getString().equals(field(AtelierScreen.class, chat, "cachedActivity"));
    }

    private enum StopReport {
        STOPPING("stopping"),
        UNRESOLVED("unresolved"),
        TIMEOUT("stopping"),
        PARTIAL("stopped"),
        CONFIRMED("stopped");

        final String phase;

        StopReport(String phase) {
            this.phase = phase;
        }
    }

    // Answer only this conversation's stop and status requests through the real Fabric connection.
    private static final class StopActivity {
        private static final List<StopReport> CASES = List.of(StopReport.STOPPING, StopReport.UNRESOLVED,
                StopReport.TIMEOUT, StopReport.PARTIAL);
        private final AtelierSession session;
        private final String scope;
        private final String action = UUID.randomUUID().toString();
        private final CompletableFuture<Void> showRequested = new CompletableFuture<>();
        private volatile StopReport reply = StopReport.STOPPING;
        private volatile boolean pageRequested;
        private long pageSequence;
        private int index;
        private boolean expired;

        StopActivity(AtelierSession session) {
            this.session = session;
            scope = session.scope;
        }

        @SuppressWarnings("unchecked")
        Runnable install(MinecraftServer server) {
            var connection = server.getPlayerList().getPlayers().getFirst().connection;
            var type = AtelierPackets.REQUEST_TYPE;
            var original = (ServerPlayNetworking.PlayPayloadHandler<AtelierPackets.Request>) ServerPlayNetworking
                    .unregisterReceiver(connection, type.id());
            require(original != null, "Missing Atelier request receiver");
            ServerPlayNetworking.registerReceiver(connection, type, (packet, handler) -> {
                var args = JsonParser.parseString(packet.arguments()).getAsJsonObject();
                var response = response(packet, args);
                if (response == null) {
                    original.receive(packet, handler);
                } else {
                    var payload = new AtelierPackets.Reply(packet.id(), response.toString());
                    if (showRequested.isDone()) {
                        ServerPlayNetworking.send(handler.player(), payload);
                    } else {
                        showRequested.thenRun(() -> server.execute(() -> ServerPlayNetworking.send(handler.player(),
                                payload)));
                    }
                }
            });
            return () -> {
                ServerPlayNetworking.unregisterReceiver(connection, type.id());
                ServerPlayNetworking.registerReceiver(connection, type, original);
            };
        }

        private JsonObject response(AtelierPackets.Request packet, JsonObject args) {
            if (!scope.equals(Values.text(args, "conversation", ""))) {
                return null;
            }
            if (packet.tool().equals("receipt_lookup") && args.get("sequence").getAsLong() == pageSequence) {
                require(Values.integer(args, "offset", 0, 0, Integer.MAX_VALUE) == 1,
                        "The stop receipt did not request its missing page");
                pageRequested = true;
                var unavailable = new JsonObject();
                unavailable.addProperty("receiptUnavailable", true);
                return unavailable;
            }
            if (!packet.tool().equals("atelier_action")) {
                return null;
            }
            var current = reply;
            var row = new JsonObject();
            row.addProperty("action", action);
            row.addProperty("phase", current.phase);
            row.addProperty("changed", 7);
            row.addProperty("unconfirmed", current.phase.equals("stopped") ? 0 : 1);
            return switch (Values.text(args, "op", "")) {
                case "status" -> action.equals(Values.text(args, "action", "")) ? row : null;
                case "stop" -> {
                    if (!"player".equals(Values.text(args, "stopSource", ""))) {
                        yield null;
                    }
                    var actions = new JsonArray();
                    actions.add(row);
                    var receipt = new JsonObject();
                    receipt.add("actions", actions);
                    if (current == StopReport.PARTIAL) {
                        pageSequence = packet.id();
                        receipt.addProperty("receiptSequence", pageSequence);
                        receipt.addProperty("actionNextOffset", 1);
                        receipt.addProperty("actionTotal", 2);
                    }
                    yield receipt;
                }
                default -> null;
            };
        }

        boolean check(Predicate<String> shown) {
            if (!showRequested.isDone()) {
                if (shown.test("atelier.stopping")) {
                    showRequested.complete(null);
                }
                return false;
            }
            var receipt = (JsonObject) field(AtelierSession.class, session, "lastStop");
            var actions = receipt == null ? null : receipt.getAsJsonArray("actions");
            if (actions == null || actions.size() != 1) {
                return false;
            }
            var row = actions.get(0).getAsJsonObject();
            if (!action.equals(Values.text(row, "action", "")) || !reply.phase.equals(Values.text(row, "phase", ""))) {
                return false;
            }
            if (reply == StopReport.CONFIRMED) {
                if (!"confirmed".equals(Values.text(receipt, "state", "")) || !shown.test("atelier.paused")) {
                    return false;
                }
                assertNoBubble();
                if (++index == CASES.size()) {
                    return true;
                }
                reply = CASES.get(index);
                session.interrupt();
                return false;
            }
            if ((reply == StopReport.PARTIAL && (!pageRequested || !Values.flag(receipt, "receiptIncomplete", false)))
                    || (expired && !Values.flag(row, "observationEnded", false)) || !shown.test("atelier.unknown")) {
                return false;
            }
            assertNoBubble();
            if (reply == StopReport.TIMEOUT && !expired) {
                expired = true;
                endObservation();
                return false;
            }
            boolean observeAgain = reply == StopReport.PARTIAL || reply == StopReport.TIMEOUT;
            expired = false;
            reply = StopReport.CONFIRMED;
            if (observeAgain) {
                // These observations cannot confirm themselves. A complete stop receipt replaces them.
                session.interrupt();
            }
            return false;
        }

        private void assertNoBubble() {
            String stopped = Component.translatable("atelier.stopped", 7, 0).getString();
            String outstanding = Component.translatable("atelier.stopped", 7, 1).getString();
            require(session.lines().stream().anyMatch(AtelierScreen.Line::player)
                    && session.lines().stream().noneMatch(line -> line.author().equals("Atelier")
                            && (line.text().contains(stopped) || line.text().contains(outstanding))),
                    "The stop changed the non-empty history or inserted an Atelier statistics bubble");
        }

        private void endObservation() {
            try {
                var check = ServerLink.class.getDeclaredMethod("checkStopped", long.class);
                check.setAccessible(true);
                check.invoke(session.link(), Long.MAX_VALUE);
            } catch (ReflectiveOperationException failure) {
                throw new AssertionError("Could not advance the stop observation clock", failure);
            }
        }
    }

    private static Object field(Class<?> type, Object target, String name) {
        try {
            var member = type.getDeclaredField(name);
            member.setAccessible(true);
            return member.get(target);
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError(failure);
        }
    }

    private static boolean click(Minecraft client, Button button) {
        int x = button.getX() + button.getWidth() / 2;
        int y = button.getY() + button.getHeight() / 2;
        var screen = client.screen;
        boolean handled = screen.mouseClicked(x, y, 0);
        screen.mouseReleased(x, y, 0);
        return handled;
    }

    private static void click(Minecraft client, String key) {
        var target = button(client, key);
        require(target != null && target.visible && target.active && click(client, target), "Could not click " + key);
    }

    private static void choiceEdges(ClientGameTestContext context, AtelierSession root, AtelierSession other,
            CompletableFuture<JsonObject> approval) {
        var book = root.conversations();
        require(context.computeOnClient(c -> book.active() == other && other.waitingForPlayer()
                && !root.waitingForPlayer()), "Missing the current approval fixture");
        snap(context, "choice-current");
        context.runOnClient(c -> click(c, root.title()));
        require(context.computeOnClient(c -> book.active() == root && !root.waitingForPlayer()
                && !approval.isDone()), "Switching conversations answered or lost the other approval");
        snap(context, "choice-other");

        var answer = context.computeOnClient(c -> root.team().call(null,
                data("{'op':'ask','question':'塔灯用哪种玻璃？','choices':['选择琥珀色','选择白色']}")));
        context.waitFor(c -> root.waitingForPlayer() && other.waitingForPlayer()
                && button(c, "选择琥珀色") != null, 40);
        snap(context, "choice-both");

        context.runOnClient(c -> require(c.screen.keyPressed(GLFW.GLFW_KEY_ESCAPE, 0, 0) && c.screen == null
                && !answer.isDone(), "Leaving the focused chat answered the question"));
        snap(context, "choice-passive");
        context.getInput().pressKey(ConnectionScreenTest.binding(context, "key.axiom_atelier.open"));
        context.waitFor(c -> c.screen instanceof AtelierScreen, 40);
        context.waitTicks(9);
        context.runOnClient(c -> click(c, "选择琥珀色"));
        require(answer.isDone() && Values.text(answer.join(), "answer", "").equals("选择琥珀色")
                && !approval.isDone(), "Answering the current question changed the other conversation");
        snap(context, "choice-answered");

        var expired = context.computeOnClient(c -> {
            var result = root.team().call(null,
                    data("{'op':'ask','question':'已取消的塔钟检查？','choices':['继续检查','稍后再看']}"));
            c.screen.onClose();
            require(c.screen == null && !result.isDone(), "Could not leave the new question in passive chat");
            root.team().question().cancel();
            return result;
        });
        require(expired.isDone() && expired.join().has("error")
                && context.computeOnClient(c -> !root.waitingForPlayer() && other.waitingForPlayer()),
                "An expired question retained current attention or affected the other approval");
        snap(context, "choice-expired-passive");
        context.getInput().pressKey(ConnectionScreenTest.binding(context, "key.axiom_atelier.open"));
        context.waitFor(c -> c.screen instanceof AtelierScreen, 40);
    }

    public static void sendNowFromCodexChat(ClientGameTestContext context, AtelierSession session, boolean keyboard) {
        var prompt = context.computeOnClient(c -> {
            require(session.conversations().active() == session && !session.queued().isEmpty(),
                    "Missing the held Codex request and its queued input");
            if (!(c.screen instanceof AtelierScreen)) {
                c.setScreen(new AtelierScreen(session, session.anchors()));
            }
            return session.team().question();
        });
        context.waitTicks(9);
        context.runOnClient(c -> {
            var action = button(c, "atelier.send_now");
            if (prompt != null && (action == null || !action.visible)) {
                click(c, prompt.itemLabel().getString());
            }
        });
        context.waitFor(c -> {
            var action = button(c, "atelier.send_now");
            return action != null && action.visible && action.active;
        }, 40);
        var draft = context.computeOnClient(c -> session.draft());
        if (keyboard) {
            context.runOnClient(c -> {
                var screen = c.screen;
                var action = button(c, "atelier.send_now");
                for (int i = 0; i <= screen.children().size() && screen.getFocused() != action; i++) {
                    screen.keyPressed(GLFW.GLFW_KEY_TAB, 0, 0);
                }
                require(screen.getFocused() == action, "Tab did not reach the immediate send action");
            });
        }
        snap(context, keyboard ? "queue-send-now-keyboard" : "queue-send-now-click");
        context.runOnClient(c -> {
            if (keyboard) {
                require(c.screen.getFocused() == button(c, "atelier.send_now")
                        && c.screen.keyPressed(GLFW.GLFW_KEY_ENTER, 0, 0), "Enter did not activate immediate send");
            } else {
                click(c, "atelier.send_now");
            }
            require(session.team().question() == prompt && session.draft().equals(draft),
                    "Immediate send answered the question or changed the ordinary draft");
        });
    }

    private static void editQueue(ClientGameTestContext context, AtelierSession root, Local local) {
        context.runOnClient(c -> {
            var screen = c.screen;
            var input = (EditBox) screen.getFocused();
            input.setValue("");
            input.insertText(QUEUE_DRAFT);
            var submit = button(c, "screen.atelier.send");
            require(!root.activityLabel().isEmpty() && submit != null && submit.active
                    && root.draft().equals(QUEUE_DRAFT), "Pending messages displaced new player input");
            require(screen.keyPressed(GLFW.GLFW_KEY_UP, 0, 0), "Did not enter queue editing");
            var newest = (EditBox) screen.getFocused();
            require(newest.getValue().equals("第四条"), "Up did not choose the newest queued message");
            requireQueue(root, QUEUE_MERGED, "第三条");
            newest.setValue(QUEUE_CLOSED);
            ConnectionScreenTest.press(c, "screen.atelier.close");
            require(c.screen == null && root.draft().equals(QUEUE_DRAFT) && local.requests == 1,
                    "Closing the editor changed the ordinary draft or sent input");
            requireQueue(root, QUEUE_MERGED, "第三条");
            requireUndelivered(root, QUEUE_CLOSED);
            c.setScreen(new AtelierScreen(root, root.anchors()));
        });
        snap(context, "queue-undelivered");
        context.runOnClient(c -> {
            var screen = c.screen;
            var input = (EditBox) screen.getFocused();
            require(input.getValue().equals(QUEUE_DRAFT), "Reopening did not restore the original composer");
            input.setCursorPosition(1);
            input.setHighlightPos(3);
            int w = screen.width;
            int h = screen.height;
            screen.resize(c, w + 32, h + 12);
            screen.resize(c, w, h);
            var resized = (EditBox) screen.getFocused();
            require(resized.getValue().equals(QUEUE_DRAFT) && resized.getCursorPosition() == 1
                    && resized.getHighlighted().equals("留的"), "Resizing lost the ordinary draft selection");
            resized.moveCursorTo(2, false);

            require(screen.keyPressed(GLFW.GLFW_KEY_DOWN, 0, 0), "Could not withdraw the oldest remaining message");
            var oldest = (EditBox) screen.getFocused();
            require(oldest.getValue().equals(QUEUE_MERGED),
                    "Down did not load the oldest pending input with its newline");
            requireQueue(root, "第三条");
            oldest.setValue(QUEUE_ESCAPED);
            screen.keyPressed(GLFW.GLFW_KEY_UP, 0, 0);
            require(((EditBox) screen.getFocused()).getValue().equals(QUEUE_ESCAPED),
                    "Queue navigation switched away from an active edit");
            requireQueue(root, "第三条");
            screen.keyPressed(GLFW.GLFW_KEY_ESCAPE, 0, 0);
            var restored = (EditBox) screen.getFocused();
            require(c.screen == screen && restored.getValue().equals(QUEUE_DRAFT)
                    && restored.getCursorPosition() == 2 && root.draft().equals(QUEUE_DRAFT) && local.requests == 1,
                    "Esc sent the withdrawn text or lost the original draft and caret");
            requireUndelivered(root, QUEUE_ESCAPED);

            require(screen.keyPressed(GLFW.GLFW_KEY_UP, 0, 0), "Could not withdraw the final queued message");
            var first = (EditBox) screen.getFocused();
            require(first.getValue().equals("第三条"), "The previous edit changed the remaining input");
            requireQueue(root);
            first.setValue("");
            screen.keyPressed(GLFW.GLFW_KEY_ENTER, 0, 0);
            var submit = button(c, "atelier.queue.save");
            require(((EditBox) screen.getFocused()).getValue().isEmpty() && submit != null && !submit.active
                    && root.busy() && local.requests == 1, "Empty edit was accepted or interrupted the model");
            first.setValue("第三条");
            screen.keyPressed(GLFW.GLFW_KEY_LEFT, 0, 0);
            require(first.getCursorPosition() == 2, "Left did not move inside queued text");
            screen.keyPressed(GLFW.GLFW_KEY_RIGHT, 0, 0);
            first.insertText("已改");
            require(first.getValue().equals(QUEUE_RESUBMITTED) && root.draft().equals(QUEUE_DRAFT),
                    "Queue editing changed the ordinary draft");
            first.setCursorPosition(1);
            first.setHighlightPos(3);
            screen.resize(c, w + 32, h + 12);
            screen.resize(c, w, h);
            requireQueueSelection(c, root);
        });
        snap(context, "queue-edit");
        context.runOnClient(c -> {
            var question = root.team().call(null, data("{'op':'ask','question':'继续铺路？','choices':['继续','暂停']}"));
            c.screen.tick();
            require(root.waitingForPlayer() && root.activityLabel().equals(root.runState().label()),
                    "The pending question lost its activity while editing");
            requireQueueSelection(c, root);
            ConnectionScreenTest.press(c, "继续铺路？");
            var answer = (EditBox) c.screen.getFocused();
            answer.insertText("靠左");
            c.screen.keyPressed(GLFW.GLFW_KEY_ENTER, 0, 0);
            require(question.isDone() && "靠左".equals(question.join().get("answer").getAsString())
                    && local.requests == 1, "Answer sent the withdrawn message");
            requireQueueSelection(c, root);
        });

        context.runOnClient(c -> local.turn.complete(data("{'role':'assistant','content':'已收到'}")));
        context.waitFor(c -> !root.busy(), 40);
        context.waitTicks(4);
        var selected = new BlockPos(33, 100, 2);
        context.runOnClient(c -> {
            require(local.requests == 1 && root.lines().stream().noneMatch(l -> l.text().equals(QUEUE_RESUBMITTED)),
                    "Editing did not prevent delivery when the previous reply arrived");
            requireQueueSelection(c, root);
            require(root.anchors().add(selected), "Could not change the selection before explicit submission");
        });
        context.waitFor(c -> root.selectionReady(), 100);
        context.runOnClient(c -> {
            c.screen.tick();
            requireQueueSelection(c, root);
            local.followup = new CompletableFuture<>();
            c.screen.mouseScrolled(c.screen.width / 2, c.screen.height / 2, 0, 1);
            c.screen.keyPressed(GLFW.GLFW_KEY_ENTER, 0, 0);
            var restored = (EditBox) c.screen.getFocused();
            require(restored.getValue().equals(QUEUE_DRAFT) && restored.getCursorPosition() == 2
                    && root.draft().equals(QUEUE_DRAFT), "Resubmitting displaced the original draft");
        });
        context.waitFor(c -> local.requests == 2, 80);
        context.runOnClient(c -> {
            var inputs = local.history.asList().stream().map(entry -> entry.getAsJsonObject())
                    .filter(entry -> Values.text(entry, "role", "").equals("user"))
                    .map(entry -> data(entry.get("content").getAsString())).toList();
            require(inputs.stream().map(entry -> Values.text(entry, "text", "")).toList()
                    .equals(List.of("继续下一阶段", "第一条", QUEUE_RESUBMITTED)), "Incorrect API inputs: " + inputs);
            var points = inputs.getLast().getAsJsonObject("selection").getAsJsonArray("points");
            require(points.asList().stream()
                    .anyMatch(point -> Values.point(selected).equals(point.getAsJsonObject().get("from"))),
                    "Explicit submission reused the original selection");
        });
    }

    private static void requireQueue(AtelierSession root, String... expected) {
        var queued = root.queued().stream().map(AtelierScreen.Line::text).toList();
        require(queued.equals(List.of(expected)), "Unexpected pending messages: " + queued);
    }

    private static void requireQueueSelection(Minecraft c, AtelierSession root) {
        var edit = (EditBox) c.screen.getFocused();
        require(edit.getValue().equals(QUEUE_RESUBMITTED) && edit.getCursorPosition() == 1
                && edit.getHighlighted().equals("三条") && root.draft().equals(QUEUE_DRAFT),
                "The queued edit lost its text or selection, or changed the ordinary draft");
        requireQueue(root);
    }

    private static void requireUndelivered(AtelierSession root, String text) {
        var matching = root.lines().stream().filter(line -> line.player() && line.text().equals(text)).toList();
        require(matching.size() == 1 && !matching.getFirst().delivered() && !root.canRewind(matching.getFirst())
                && matching.getFirst().statusText().equals(Component.translatable("atelier.undelivered").getString()),
                "Missing local-only text or it gained a rewind entry: " + text);
    }

    private static void editDraft(Minecraft c, Supplier<String> draft) {
        var box = c.screen.children().stream().filter(EditBox.class::isInstance).map(EditBox.class::cast).findFirst()
                .orElseThrow();
        c.screen.setFocused(box);
        box.setFocused(true);
        String text = draft.get();
        box.insertText("内容");
        box.moveCursorTo(text.length(), true);
        box.insertText("石砖");
        require(c.screen.keyPressed(GLFW.GLFW_KEY_Z, 0, GLFW.GLFW_MOD_CONTROL)
                && box.getHighlighted().equals("内容") && draft.get().equals(text + "内容"), "Selection undo");
        require(c.screen.keyPressed(GLFW.GLFW_KEY_Y, 0, GLFW.GLFW_MOD_CONTROL) && draft.get().equals(text + "石砖"),
                "Text redo");
        box.deleteChars(-1);
        require(draft.get().equals(text + "石"), "Delete did not update draft");

        for (int i = 0; i < 4; i++) {
            require(c.screen.keyPressed(GLFW.GLFW_KEY_Z, 0, GLFW.GLFW_MOD_CONTROL), "Lost undo shortcut");
        }
        require(draft.get().equals(text), "Undo crossed draft boundary");
    }

    private static void questionHistory(ClientGameTestContext context, AtelierSession root) {
        var team = root.team();
        var question = context.computeOnClient(c -> {
            c.setScreen(new AtelierScreen(root, root.anchors()));
            editDraft(c, root::draft);
            var result = team.call(null, data("{'op':'ask','question':'桥面材质？','choices':['木材','石砖']}"));
            require(root.lines().getLast().status().equals("question"), "Missing live question");
            return result;
        });

        snap(context, "optional-question");
        context.runOnClient(c -> {
            editDraft(c, team.question()::draft);
            require(root.draft().equals("继续修桥"), "Answer editing changed conversation draft");
            ConnectionScreenTest.press(c, "atelier.question.skip");
            require(question.join().get("skipped").getAsBoolean() && !question.join().has("allowed"),
                    "Skip conferred a permission");
        });
        var fourth = context.computeOnClient(c -> team.call(null,
                data("{'op':'ask','question':'桥面材质？','choices':['木材','安山岩','圆石','石砖']}")));
        snap(context, "four-choices");
        context.runOnClient(c -> {
            ConnectionScreenTest.press(c, "石砖");
            require(fourth.isDone() && fourth.join().get("answer").getAsString().equals("石砖"),
                    "The last choice was not reachable");
        });
        var free = context.computeOnClient(c -> {
            String detail = "桥面目前连接旧城门与河岸两侧的小路，保留两旁的栏杆、桥下的航道和靠近村庄的入口。"
                    + "原来的石砖台阶与桥墩已经完工，左侧需要避开树冠，右侧还要给路灯留出位置。请问新桥应当采用哪一种照明方式？";
            return team.call(null, data("{'op':'ask','question':'" + detail + "','choices':['灯笼','火把','海晶灯','不照明']}"));
        });
        snap(context, "long-question");
        context.runOnClient(c -> {
            c.screen.resize(c, 320, 180);
            var page = c.screen.children().stream().filter(Button.class::isInstance).map(Button.class::cast)
                    .map(b -> b.getMessage().getString()).filter(s -> s.matches("1/[0-9]+ >")).findFirst()
                    .orElseThrow();
            int pages = Integer.parseInt(page.substring(2, page.length() - 2));
            require(pages > 1, "Long question was not paginated");
            for (int i = 1; i < pages; i++) {
                ConnectionScreenTest.press(c, i + "/" + pages + " >");
            }
            require(button(c, pages + "/" + pages + " >") != null, "Last question page was lost");
            var field = c.screen.children().stream().filter(EditBox.class::isInstance).map(EditBox.class::cast)
                    .findFirst().orElseThrow();
            field.setValue("桥面两侧放置末地烛");
            ConnectionScreenTest.press(c, "atelier.team.reply");
            require(free.isDone() && free.join().get("answer").getAsString().equals("桥面两侧放置末地烛")
                    && !free.join().has("allowed") && root.draft().equals("继续修桥"), "Free reply affected the draft");
            c.screen.resize(c, c.getWindow().getGuiScaledWidth(), c.getWindow().getGuiScaledHeight());
            var permissions = team.codexPrompt(new CodexRequests.Prompt("command",
                    "sensitive-sample-command", List.of(), false), null);
            team.question().skip();
            require(root.runState() == AtelierSession.RunState.APPROVAL, "Approval indistinguishable from a question");
            require(!permissions.isDone(), "Skipped native approval");
            team.question().answer(1);
            require(permissions.join().index() == 1 && !root.snapshot().toString().contains("sensitive-sample-command"),
                    "Native payload in the saved conversation");
            require(!root.lines().toString().contains("sensitive-sample-command"), "Command leaked to display history");
        });

        snap(context, "question-receipts");
        context.runOnClient(c -> c.setScreen(null));
    }

    private static void failedDeletion(Minecraft client, AtelierSession root) {
        var files = Path.of("archive-failure-" + UUID.randomUUID());
        var folder = files.resolve("conversations");
        var backup = files.resolve("backup");
        var archive = new ConversationArchive();
        String key = "API:" + ConversationStore.key("test");
        try {
            archive.open(files, client);
            require(archive.available() && archive.save(Map.of(key, List.of(root)), key, root, null, null, false),
                    "Save fixture");
            Files.move(folder, backup);
            Files.createFile(folder);
            require(!archive.save(Map.of(), key, root, key, root, true) && archive.page(key) != null,
                    "Reported a deletion that failed to persist");
            Files.delete(folder);
            Files.move(backup, folder);
            archive.close();
            archive.open(files, client);
            require(archive.page(key) != null, "Failed delete lost history");
            require(archive.save(Map.of(), key, root, key, root, true), "Failed to retry deletion");
            archive.close();
            archive.open(files, client);
            require(archive.pages().isEmpty() && archive.available(), "Deleted chat returned");
            try (var entries = Files.list(folder)) {
                for (var path : entries.toList()) {
                    Files.delete(path);
                }
            }

            Files.delete(folder);
            Files.delete(files);
        } catch (IOException failure) {
            throw new AssertionError(failure);
        } finally {
            archive.close();
        }
    }

    private static boolean saveWarning(Minecraft client, Conversations book) {
        try {
            var field = Conversations.class.getDeclaredField("archive");
            field.setAccessible(true);
            var token = ConversationArchive.class.getDeclaredField("warningId");
            token.setAccessible(true);
            var id = (SystemToast.SystemToastId) token.get(field.get(book));
            return id != null && client.getToastManager().getToast(SystemToast.class, id) != null;
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError(failure);
        }
    }

    private static void failedSave(ClientGameTestContext context) {
        var files = Path.of("save-failure-" + UUID.randomUUID());
        var folder = files.resolve("conversations");
        var root = AtelierClient.session();
        var book = root.conversations();
        try {
            Files.createDirectory(files);

            context.runOnClient(c -> {
                root.disconnect();
                openArchive(c, root, files);
                root.usage(true, root.accessGeneration());
            });
            Files.createFile(folder);
            context.runOnClient(c -> {
                root.connectApi(new Local());
                root.draft("Kept after switch");
                root.connectApi(new Local());
                require(root.draft().equals("Kept after switch"), "Lost unsaved draft on reconnect");
            });

            context.waitTicks(2);
            context.runOnClient(c -> {
                require(saveWarning(c, book), "Save warning cleared by session reset");
                root.draft("Kept after exit");
                root.leave();
            });
            context.waitTicks(2);
            context.runOnClient(c -> require(saveWarning(c, book), "Save warning cleared on exit"));
            Files.delete(folder);
            context.runOnClient(c -> {
                book.enter(files, c);
                book.leave();
                var archive = new ConversationArchive();
                archive.open(files, c);
                var saved = archive.page(root.workspace().selectedProvider());
                require(saved != null && saved.chats().getFirst().draft().equals("Kept after exit"),
                        "Did not retry unsaved history on re-entry");
                archive.close();
            });

            try (var entries = Files.list(folder)) {
                for (var path : entries.toList()) {
                    Files.delete(path);
                }
            }

            Files.delete(folder);
            Files.delete(files);
        } catch (IOException failure) {
            throw new AssertionError(failure);
        }
    }

    private static void recoveredFirstMessage(ClientGameTestContext context) {
        var root = AtelierClient.session();
        String provider = AtelierSession.Mode.MCP.name();
        String message = "An MCP peer has not collected this first instruction";
        try {
            var files = Files.createTempDirectory("atelier-archive-recovery-");
            try {
                context.runOnClient(c -> {
                    var fixture = new AtelierSession(root, null);
                    fixture.draft("Preserved original draft");
                    var archive = new ConversationArchive();
                    archive.open(files, c);
                    require(archive.save(Map.of(provider, List.of(fixture)), provider, fixture, null, null, false),
                            "Could not write the original fixture");
                    archive.close();
                });
                Path primary;
                try (var entries = Files.list(files.resolve("conversations"))) {
                    primary = entries.findFirst().orElseThrow();
                }
                var repaired = JsonParser.parseString(Files.readString(primary)).getAsJsonObject();
                Files.writeString(primary, "{");
                var descriptor = context.computeOnClient(c -> {
                    root.disconnect();
                    openArchive(c, root, files);
                    try {
                        root.connectMcp();
                        return JsonParser.parseString(Files.readString(root.descriptor())).getAsJsonObject();
                    } catch (IOException failure) {
                        throw new AssertionError(failure);
                    }
                });
                try (var peer = new Socket()) {
                    peer.connect(new InetSocketAddress(descriptor.get("address").getAsString(),
                            descriptor.get("port").getAsInt()), 2000);
                    peer.setSoTimeout(5000);
                    var request = descriptor.get("token").getAsString() + "\n" + """
                            {"jsonrpc":"2.0","id":1,"method":"tools/call","params":{
                              "name":"atelier_context","arguments":{}}}
                            """.replace("\n", "") + "\n";
                    peer.getOutputStream().write(request.getBytes(StandardCharsets.UTF_8));
                    var handshake = CompletableFuture.supplyAsync(() -> {
                        try {
                            var input = new BufferedReader(new InputStreamReader(peer.getInputStream(),
                                    StandardCharsets.UTF_8));
                            var reply = JsonParser.parseString(input.readLine()).getAsJsonObject();
                            return reply.getAsJsonObject("result");
                        } catch (IOException failure) {
                            throw new AssertionError(failure);
                        }
                    });
                    context.waitFor(c -> handshake.isDone(), 100);
                    var reply = handshake.join();
                    require(reply != null && !reply.has("isError"), "MCP pairing failed");

                    var scope = context.computeOnClient(c -> {
                        require(root.ready() && !root.hasHistory() && root.lastThread().isBlank(),
                                "The first message fixture already had history");
                        require(root.send(message) && !root.hasHistory() && root.queued().size() == 1,
                                "The first instruction was collected or added to live history");
                        var cold = new AtelierSession();
                        cold.conversations().enter(files, c);
                        var restored = cold.conversations().all();
                        require(restored.size() == 1, "The first instruction was not available to a fresh archive");
                        var chat = restored.getFirst();
                        require(chat.scope.equals(root.scope) && !chat.connected() && !chat.busy()
                                && chat.queued().isEmpty() && chat.lines().size() == 1,
                                "The saved instruction reconnected, was queued again or was duplicated");
                        var line = chat.lines().getFirst();
                        require(line.player() && !line.delivered() && line.text().equals(message)
                                && line.status().equals("atelier.codex.unknown")
                                && line.statusText().equals(Component.translatable("atelier.codex.unknown").getString())
                                && chat.snapshot().messages().getFirst().card().equals("delivery_unknown"),
                                "The first instruction did not recover as an unconfirmed history item");
                        cold.conversations().leave();
                        return root.scope;
                    });

                    require(Files.readString(primary).equals("{"), "The unreadable original was overwritten");
                    Files.delete(primary);
                    var archive = new ConversationArchive();
                    context.runOnClient(c -> {
                        archive.open(files, c);
                        var recovered = archive.page(provider);
                        require(recovered != null && recovered.chats().size() == 1
                                && recovered.chats().getFirst().messages().getFirst().text().equals(message),
                                "A temporarily missing primary hid the recovery history");
                        require(archive.save(Map.of(), provider, root, null, null, false),
                                "Could not checkpoint while the original was unavailable");
                        archive.close();
                    });
                    require(Files.notExists(primary), "A checkpoint occupied the path of the missing original");

                    repaired.getAsJsonArray("pages").get(0).getAsJsonObject().getAsJsonArray("chats")
                            .get(0).getAsJsonObject().addProperty("scope", scope);
                    Files.writeString(primary, repaired.toString());
                    context.runOnClient(c -> {
                        archive.open(files, c);
                        var merged = archive.page(provider);
                        require(merged != null && merged.chats().size() == 2
                                && merged.chats().getFirst().draft().equals("Preserved original draft")
                                && merged.chats().getLast().messages().getFirst().text().equals(message)
                                && !merged.chats().getFirst().scope().equals(merged.chats().getLast().scope()),
                                "Repair dropped one of the different records sharing the same identity");
                        archive.close();
                        var reopened = new ConversationArchive();
                        reopened.open(files, c);
                        require(merged.equals(reopened.page(provider)),
                                "The repaired and recovered records did not survive a second fresh open");
                        reopened.close();
                    });
                    try (var entries = Files.list(primary.getParent())) {
                        require(entries.toList().equals(List.of(primary)), "Recovery file remained after promotion");
                    }
                }
            } finally {
                context.runOnClient(c -> {
                    root.conversations().leave();
                    root.clearConversation();
                    root.disconnect();
                });
                try (var paths = Files.walk(files)) {
                    for (var path : paths.sorted(Comparator.reverseOrder()).toList()) {
                        Files.delete(path);
                    }
                }
            }
        } catch (IOException failure) {
            throw new AssertionError(failure);
        }
    }

    public static void restored(ClientGameTestContext context) {
        var root = AtelierClient.session();
        context.waitFor(c -> root.accessReady().isDone() && !root.accessReady().isCompletedExceptionally()
                && AtelierClient.ADMIN.idle() && root.link().idle(), 100);
        var book = root.conversations();
        context.runOnClient(c -> {
            require(book.all().stream().noneMatch(s -> s.design().automatic()),
                    "Build authorization crossed a world reload");
            require(!root.connected() && !root.busy() && root.queued().isEmpty(),
                    "Reconnected or replayed automatically");
            require(book.all().size() == 2 && book.active() == root && root.title().equals("消息顺序")
                    && root.lines().stream().filter(l -> !l.event()).count() == 8 && root.draft().equals("继续修桥"),
                    "Did not restore primary chat: " + book.all().size() + "/" + root.title() + "/"
                            + root.lines().size());
            requireUndelivered(root, QUEUE_CLOSED);
            requireUndelivered(root, QUEUE_ESCAPED);
            require(book.all().getLast().draft().equals("未发送"), "Did not restore secondary chat");

            var cards = root.lines().stream().filter(AtelierScreen.Line::event).toList();
            require(root.team().question() == null && cards.stream().filter(l -> l.text().equals("桥面材质？")).count() == 2
                    && cards.stream().anyMatch(l -> l.status().equals("answered") && l.author().equals("石砖"))
                    && cards.stream().anyMatch(l -> l.status().equals("skipped"))
                    && cards.getLast().status().equals("decision"), "Lost or replayed decision cards " + cards);
            c.setScreen(new AtelierScreen(root, root.anchors()));
        });
        snap(context, "reopened");
        var local = new Local();
        context.runOnClient(c -> {
            c.setScreen(null);
            root.connectApi(local);
            require(root.lines().stream().filter(l -> !l.event()).count() == 8 && !root.busy() && local.history == null,
                    "Lost or replayed restored context");
            var other = book.all().getLast();
            book.select(other);
            book.resume(other);
            require(other.ready() && other.title().equals("另一个会话") && other.lines().isEmpty()
                    && other.draft().equals("未发送"), "Second chat mixed with primary");
            book.select(root);
            require(root.send("下一条") && local.history != null, "Restored conversation did not reach the provider");
            String history = local.history.toString();
            require(history.contains(QUEUE_RESUBMITTED) && history.contains("桥面材质")
                    && history.contains("桥面两侧放置末地烛") && !history.contains(QUEUE_CLOSED)
                    && !history.contains(QUEUE_ESCAPED) && !history.contains(QUEUE_DRAFT) && !history.contains("未发送")
                    && !history.contains("sensitive-sample-command") && history.contains("not authorization"),
                    "Wrong provider context");
            String title = Component.translatable("atelier.prompt.command").getString();
            var mentions = local.history.asList().stream().map(v -> v.getAsJsonObject())
                    .filter(m -> m.get("content").getAsString().contains(title)).toList();
            require(mentions.size() == 1 && mentions.getFirst().get("role").getAsString().equals("assistant"),
                    "A native decision was lost or replayed as a request");
            var decision = JsonParser.parseString(mentions.getFirst().get("content").getAsString()).getAsJsonObject();
            require(decision.size() == 2 && decision.get("historical_decision").getAsString().equals(title)
                    && decision.get("result").getAsString()
                            .equals(Component.translatable("atelier.prompt.deny").getString()),
                    "Expected only the historical decision and its refusal");
            local.turn.complete(data("{'role':'assistant','content':'继续'}"));
        });

        context.runOnClient(c -> {
            var anchors = root.anchors();
            require(anchors.managed().size() == 2, "Restored the wrong selections");
            var a = anchors.managed().stream().filter(area -> area.name().equals("跨次选区")).findFirst()
                    .orElseThrow(() -> new AssertionError("Missing one-time stash on reopen"));
            require(!a.ai() && !anchors.persistent(a) && a.box() && a.from().equals(new BlockPos(10, 102, 6))
                    && a.to().equals(new BlockPos(9, 100, 3)) && anchors.readOnly(a) && !anchors.locked(a)
                    && !root.results().owns(a.id()), "Stashed selection data or lock changed on reopen");
            restoredPersistentSelection(root);
        });

        var permanent = consumedStash(context, root);
        String savedProvider = context.computeOnClient(c -> {
            failedDeletion(c, root);
            String first = root.scope;
            root.design().automatic(true);
            root.tasks().update(data("{'op':'set','steps':[{'id':'a','title':'A-private'}]}"), false);
            root.connectApi(new ChatApi(
                    URI.create("http://127.0.0.1:2/v1/chat/completions"), "fixture-secret",
                    ApiOptions.defaults("saved-model", false).withModel("saved-model",
                            "high")));
            require(root.lines().isEmpty() && root.draft().isEmpty(), "History leaked to a different API endpoint");

            String second = root.scope;
            require(!first.equals(second) && !root.design().automatic() && root.tasks().steps().isEmpty()
                    && !root.constructionPaused(), "New endpoint inherited permissions, stop or plan");
            root.tasks().update(data("{'op':'set','steps':[{'id':'b','title':'B-private'}]}"), false);
            root.design().automatic(true);
            var returned = new Local();
            root.connectApi(returned);
            require(root.scope.equals(first) && !root.design().automatic() && root.tasks().active().equals("a"),
                    "Did not restore A in manual mode");
            require(root.send("恢复") && !returned.history.toString().contains("B-private"), "B plan reached A");
            returned.turn.complete(data("{'role':'assistant','content':'完成'}"));
            root.connectApi(new ChatApi(
                    URI.create("http://127.0.0.1:2/v1/chat/completions"), "fixture-secret",
                    ApiOptions.defaults("saved-model", false).withModel("saved-model",
                            "high")));
            require(root.scope.equals(second) && root.tasks().active().equals("b") && !root.design().automatic()
                    && root.lines().isEmpty(), "B history mixed with A");
            book.syncInitial();
            book.create();

            var selected = book.active();
            require(selected != root, "No secondary model");
            selected.title("Model test");
            selected.chatApi().configure(selected.chatApi().options().withModel("other-model", "medium"));
            String key = selected.chatApi().profile().providerKey();
            require(root.usageAllowed(), "Expected a valid server grant before simulating a reconnect");
            rejoin(c.level);
            return key;
        });
        context.waitFor(c -> root.accessReady().isDone() && !root.accessReady().isCompletedExceptionally()
                && AtelierClient.ADMIN.idle() && root.link().idle(), 100);
        context.runOnClient(c -> {
            var defaults = book.defaults(savedProvider, "", "");
            require(!root.connected() && !book.active().connected() && book.active().title().equals("Model test")
                    && defaults.model().equals("other-model") && defaults.effort().equals("medium"),
                    "Selected conversation or model settings changed");
            require(root.anchors().managed().size() == 1, "The one-time stash returned on another reconnect");
            restoredPersistentSelection(root);
        });
        require(consumedStash(context, root).equals(permanent),
                "Reconnect changed the persistent selection key or data");
        context.runOnClient(c -> root.anchors().clear());
        context.waitFor(c -> root.accessReady().isDone() && !root.accessReady().isCompletedExceptionally()
                && AtelierClient.ADMIN.idle(), 100);

        recoveredFirstMessage(context);
        failedSave(context);
    }
}
