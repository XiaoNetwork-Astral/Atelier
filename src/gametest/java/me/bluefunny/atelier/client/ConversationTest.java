package me.bluefunny.atelier.client;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.lwjgl.glfw.GLFW;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestServerContext;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.toasts.SystemToast;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.resources.language.ClientLanguage;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.locale.Language;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.RedStoneWireBlock;

import me.bluefunny.atelier.client.ui.AtelierScreen;
import me.bluefunny.atelier.client.ui.ConnectionScreenTest;
import me.bluefunny.atelier.client.ui.LayoutChecks;
import me.bluefunny.atelier.client.ui.SelectionScreen;
import me.bluefunny.atelier.edit.BuildPlan;
import me.bluefunny.atelier.protocol.ApiOptions;
import me.bluefunny.atelier.protocol.ChatApi;
import me.bluefunny.atelier.protocol.CodexRequests;
import me.bluefunny.atelier.protocol.ConversationStore;
import me.bluefunny.atelier.protocol.ModelConnection;

public final class ConversationTest {
    // A simulated client reconnect keeps the server and its original access epoch alive.
    public static void rejoin(ClientLevel level) {
        var s = AtelierClient.session();
        long serial = s.accessGeneration();
        s.leave();
        s.join(level);
        s.usage(true, serial);
    }

    public static Runnable stopBeforeMcpRestart(AtelierSession root) {
        var book = root.conversations();
        var other = book.all().getLast();
        require(other != root && !other.constructionPaused(), "Expected an independent HTTP conversation");
        String stopped = root.scope;
        String selected = other.scope;
        root.interrupt();
        book.select(other);
        return () -> {
            require(book.active() == root && selected.equals(root.scope), "The selected HTTP conversation was lost");
            require(!root.constructionPaused(), "MCP restart transferred a player stop to another conversation");
            require(book.all().stream().anyMatch(s -> s != root && stopped.equals(s.scope) && s.constructionPaused()),
                    "MCP restart lost the original conversation's stop");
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
        ctx.runOnClient(c -> {
            s.connectApi(model);
            s.anchors().clear();
            s.anchors().add(pos);
            s.anchors().extend(pos.east(2));
            s.conversations().create();
        });

        ctx.waitFor(c -> s.link().idle(), 80);
        claim(ctx, s, s.anchors().lastId());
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
        ctx.runOnClient(c -> {
            s.anchors().add(pos);
            s.anchors().extend(pos.south());
        });

        ctx.waitTicks(5);
        ctx.runOnClient(c -> require(
                s.anchors().activity(s.anchors().find(s.anchors().lastId()), System.nanoTime()).equals("idle"),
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
        ctx.runOnClient(c -> s.disconnect());
    }

    public static String leaveAutomaticApi() {
        var session = AtelierClient.session();
        session.connectApi(new Local());
        session.tasks().update(data("{'op':'set','steps':[{'id':'api','title':'Private API task'}]}"));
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
        private final CompletableFuture<JsonObject> turn = new CompletableFuture<>();

        public String provider() {
            return "Local";
        }

        public ModelConnection fork() {
            return child = new Local();
        }

        public CompletableFuture<JsonObject> complete(JsonArray history) {
            this.history = history;
            return turn;
        }

        public void close() {
            turn.cancel(false);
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

    private static void snap(ClientGameTestContext context, String id) {
        context.waitTicks(9);
        context.waitFor(c -> c.getOverlay() == null, 200);
        context.takeScreenshot("atelier-session-" + id);
    }

    public static void claim(ClientGameTestContext context, AtelierSession s, int region) {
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
            int first) {
        BlockPos wire = new BlockPos(12, 100, 4);
        server.runOnServer(game -> {
            var level = game.overworld();
            level.setBlock(wire.below(), Blocks.STONE.defaultBlockState(), 2);
            level.setBlock(wire, Blocks.REDSTONE_WIRE.defaultBlockState(), 2);
            level.setBlock(wire.north(), Blocks.REDSTONE_BLOCK.defaultBlockState(), 2);
            require(level.getBlockState(wire).getValue(RedStoneWireBlock.POWER) == 0,
                    "Fixture updated before notification");
        });

        var outline = context.computeOnClient(c -> {
            try {
                session.team().call(null, data("{'op':'update','region':" + first + "}"));
                throw new AssertionError("Allowed update of an entire parent");
            } catch (IllegalArgumentException expected) {
                require(expected.getMessage().contains("child"), "Wrong update error");
            }

            return session.team().call(null, data(
                    "{'op':'outline','region':" + first + ",'name':'电路','area':{'from':[12,100,4],'to':[12,100,4]}}"));
        });
        context.waitFor(c -> outline.isDone(), 100);
        int child = outline.join().get("id").getAsInt();
        var result = context.computeOnClient(c -> {
            require(session.anchors().parent(session.anchors().find(child)) == first, "Missing update outline");
            var update = data("{'op':'update','region':" + child + "}");
            var refused = session.team().call(null, update);
            require(!refused.isDone(), "Live update skipped confirmation");
            session.team().question().answer(1);
            require(!refused.join().get("allowed").getAsBoolean(), "Ignored declined update");

            var approved = session.team().call(null, update);
            session.team().question().answer(0);
            return approved;
        });
        context.waitFor(c -> result.isDone(), 100);
        require(result.join().has("notified") && result.join().get("notified").getAsInt() == 1,
                "Unexpected update receipt " + result.join());
        server.runOnServer(game -> {
            var level = game.overworld();
            require(level.getBlockState(wire).getValue(RedStoneWireBlock.POWER) == 15, "Wire stayed unpowered");

            for (var pos : List.of(wire, wire.north(), wire.below())) {
                level.setBlock(pos, Blocks.AIR.defaultBlockState(), 2);
            }
        });
        context.runOnClient(c -> session.results().discardChild(child));
    }

    private static void language(ClientGameTestContext context, String language, String expected) {
        context.runOnClient(c -> {
            // Reload only the translations. A full resource reload also rebuilds Axiom's native font atlas.
            var original = Language.getInstance();
            var translations = ClientLanguage.loadFrom(c.getResourceManager(),
                    List.of("en_us", language), false);
            try {
                Language.inject(translations);
                require(Component.translatable("atelier.waiting_send", 2).getString().equals(expected),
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
        tree.lock(task, child.id(), "building");
        return () -> {
            tree.discardChild(task, child.id());
            tree.release(task);
        };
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
            tree.selectionLimit(47);
            var snapshot = tree.snapshot(c);
            require(snapshot.get("aiParentLimit").getAsInt() == 47 && snapshot.getAsJsonArray("points").size() == 10,
                    "Missing configured limit or descendants");

            for (var item : snapshot.getAsJsonArray("points")) {
                require(item.getAsJsonObject().get("projectRegion").getAsInt() == first.id(),
                        "Child lost the project leader");
            }
            require(SelectionPanelData.groups(tree, "灯室 8").getFirst().descendants() == 9, "Incomplete root count");
            c.options.guiScale().set(2);
            c.resizeDisplay();
            c.setScreen(new SelectionScreen(null, tree, null));
            c.screen.resize(c, 320, 180);
            require(button(c, "灯室 8") == null && button(c, "主灯塔").getWidth() >= 260, "A child occupied its own row");
            button(c, "主灯塔").onPress();
            c.screen.resize(c, 320, 180);
            require(button(c, "atelier.visit").getWidth() == 284, "Detail width lost to tree");
            button(c, "atelier.region.tree_open").onPress();
            require(button(c, "atelier.visit") == null, "Narrow view drew details under graph");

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
            int formWidth = visit.getWidth();
            require(graph != null && graph.getWidth() > 300 && formWidth >= 320
                    && graph.getX() > visit.getX() + formWidth && graph.getX() + graph.getWidth() <= c.screen.width,
                    "Wide view squeezed original form");
            c.screen.mouseScrolled(graph.getX() + 10, graph.getY() + 10, 0, 12);
            selectNode(c, 64, 66);
            require(detailName(c).equals("旁支"), "Selection did not switch to sibling");
            int origin = button(c, "atelier.visit").getX();
            button(c, "atelier.region.tree_close").onPress();
            require(button(c, "atelier.region.tree") == null && button(c, "atelier.visit").getX() == origin
                    && button(c, "atelier.visit").getWidth() == formWidth, "Collapsing changed details");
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

    public static void run(ClientGameTestContext context, TestServerContext server) {
        ApiSwitchChecks.run(context);
        deepTree(context);
        language(context, "fr_fr", "Waiting to send (2)");
        language(context, "zh_cn", "等待发送（2）");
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
            book.create();
            require(book.all().isEmpty() && button(c, "atelier.create_selection") == null
                    && !button(c, "atelier.need_selection").active, "Created a session with no selection");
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
        context.runOnClient(
                c -> require(root.workspace().notices().bounds(c.screen.width).height() == 2 * 36,
                        "An evicted toast returned after dismissal"));
        context.waitFor(c -> root.workspace().notices().bounds(c.screen.width) == null, 280);
        context.runOnClient(c -> {
            var notices = root.workspace().notices();
            notices.add(root, "failed", Component.literal("Long diagnostic\n".repeat(64)), 91);
            notices.add(root, "complete", Component.literal("Done"), 92);
            var stack = notices.bounds(c.screen.width);
            require(stack != null && stack.height() == 25 + 4 * 11 + 36,
                    "A long notification blocked its successor");
            notices.clearCompletion(91);
            notices.clearCompletion(92);
            anchors.add(new BlockPos(10, 100, 2));
            c.screen.tick();
            anchors.clear();
            c.screen.tick();
            require(button(c, "atelier.create_selection") == null && !button(c, "atelier.need_selection").active
                    && root.draft().equals("灯室"), "Clearing selections lost the prompt or draft");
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
        context.runOnClient(c -> {
            ConnectionScreenTest.press(c, "gui.back");
            ConnectionScreenTest.press(c, "atelier.conversation.new");
        });
        context.waitTicks(3);
        var second = context.computeOnClient(c -> book.active());
        require(root != second, "Second session not created");
        int first = context.computeOnClient(c -> {
            second.title("东港栈桥");
            second.draft("引桥");
            require(root.draft().equals("灯室"), "Shared drafts");

            anchors.add(new BlockPos(17, 100, 2));
            anchors.extend(new BlockPos(17, 100, 10));
            var a = anchors.entries().getLast();
            anchors.rename(anchors.managed().indexOf(a), "引桥落点");
            anchors.permission(anchors.find(a.id()), Anchors.Permission.READ);
            second.team().call(null, data("{'op':'permission','region':" + a.id()
                    + ",'question':'已在原选区正下方标出「日轮神殿地宫」（13×14 格，Y=57~62）。是否允许写入这个 AI 选区，建造小密室和通往殿内的楼梯？'}"));
            return anchors.entries().getFirst().id();
        });
        int other = context.computeOnClient(c -> anchors.entries().getLast().id());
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
            require(anchors.activity(pending, 0).equals("inspect") && anchors.readOnly(pending)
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
        var previous = context.computeOnClient(c -> anchors.find(first));
        context.runOnClient(c -> {
            ConnectionScreenTest.press(c, "atelier.team.allow");
            require(!anchors.readOnly(anchors.find(other)), "Approval not applied");
            require(book.linked(other) == null && !anchors.locked(anchors.find(other))
                    && anchors.activity(anchors.find(other), 0).equals("idle"), "Approval was treated as a claim");
        });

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
            team.question().answer(1);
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
            return team.call(null, expand);
        });
        snap(context, "resize");
        context.runOnClient(c -> {
            ConnectionScreenTest.press(c, "atelier.team.resize.accept");
        });
        context.waitFor(c -> resizeReply.isDone(), 100);
        var shrink = context.computeOnClient(c -> {
            require(anchors.find(first).from().equals(new BlockPos(11, 99, 1))
                    && anchors.locked(anchors.find(first)) && book.linked(first) == root, "Lost ownership on resize");
            var response = root.team().call(null, data("{'op':'resize','region':" + first
                    + ",'area':{'from':[12,100,2],'to':[12,100,10]}}"));
            root.team().question().answer(0);
            return response;
        });

        context.waitFor(c -> shrink.isDone(), 100);
        verifyUpdates(context, server, root, first);
        context.runOnClient(c -> {
            require(root.results().phase().equals("building"), "Resize changed the phase");
            root.results().phase("inspect");
            require(previous.equals(anchors.find(first)) && book.linked(first) == root, "Resize did not round trip");
        });
        context.waitFor(c -> resizeReply.isDone() && root.link().idle(), 100);
        require(resizeReply.join().has("selection"), "Missing resized selection receipt");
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
            boolean denied = false;

            try {
                nested.invoke("atelier_build", new JsonObject());
            } catch (IllegalArgumentException expected) {
                denied = "Read-only assignment".equals(expected.getMessage());
            }

            require(denied, "Read-only assignment allowed write");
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
            require(button(c, "核对尺寸") == null && button(c, "旧塔与礁岸") != null, "Missing parent when searching child");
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
                require(expected.getMessage().contains("limit"), "Unexpected count rejection");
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
            require(c.level.getBlockState(new BlockPos(12, 100, 10)).isAir() && root.results().building(),
                    "Testing stop too late");
            root.interrupt();
        });

        context.waitFor(c -> c.level.getBlockState(new BlockPos(17, 100, 10)).is(Blocks.STONE), 160);
        context.waitFor(c -> !root.results().building() && !second.results().building(), 80);
        context.runOnClient(c -> {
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
        context.runOnClient(c -> {
            root.disconnect();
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
        var otherPlan = context.computeOnClient(c -> {
            var fields = c.screen.children().stream().filter(EditBox.class::isInstance).map(EditBox.class::cast)
                    .toList();
            fields.getFirst().setValue("松林驿站");
            fields.getLast().setValue("second-model");
            ConnectionScreenTest.press(c, "gui.done");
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
        require(mine.join().toString().contains("stone") && theirs.join().toString().contains("air")
                && !theirs.join().toString().contains("stone"), "Crossed survey projections");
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
            require(book.active() == otherPlan && otherPlan.ready() && root.ready() && root.lines().isEmpty()
                    && !root.send("removed"), "Primary removal interrupted another session or accepted a message");
            ConnectionScreenTest.press(c, "atelier.conversation.delete");
            ConnectionScreenTest.press(c, "atelier.conversation.confirm_delete");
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
            require(root.send("第一条") && root.send("第二条") && root.send("第三条"), "Queue unavailable");
            require(root.runState() == AtelierSession.RunState.WORKING && root.queued().size() == 2
                    && root.lines().stream().filter(l -> !l.event()).count() == 3,
                    "Expected one delivered message and two queued, got " + root.lines().size() + " / "
                            + root.queued().size() + " in " + root.runState());
        });

        snap(context, "queue");
        editQueue(context, root, local);
        context.runOnClient(c -> {
            c.screen.onClose();
            require(c.screen == null, "Could not leave chat in the background");
        });
        context.waitFor(c -> root.runState() == AtelierSession.RunState.COMPLETE, 80);
        context.runOnClient(c -> {
            require(root.queued().isEmpty()
                    && root.lines().stream().filter(l -> !l.event()).map(AtelierScreen.Line::text).toList()
                            .equals(List.of("继续下一阶段", "继续", "第一条", "已收到", "第二条已改", "第三条", "已收到")),
                    "Incorrect turn order");
            require(local.history.toString().contains("第二条已改"), "Model did not receive the edit");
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
        var receipt = context.computeOnClient(c -> {
            anchors.clear();
            anchors.add(new BlockPos(10, 102, 6));
            anchors.extend(new BlockPos(9, 100, 3));
            anchors.rename(0, "跨次选区");
            var firstBox = anchors.managed().getFirst();
            anchors.permission(firstBox, Anchors.Permission.READ);
            anchors.add(new BlockPos(20, 101, 1));
            var team = root.team();
            var obsolete = team.call(null, data("{'op':'stash','region':" + anchors.lastId() + "}"));
            anchors.rename(1, "已修改");
            team.question().answer(0);
            require(obsolete.join().has("error"), "An outdated stash request was accepted");

            var declined = team.call(null, data("{'op':'stash','region':" + anchors.lastId() + "}"));
            team.question().answer(1);
            require(!declined.join().get("saved").getAsBoolean(), "Declined stash was saved");
            var accepted = team.call(null, data("{'op':'stash','region':" + firstBox.id() + "}"));
            require(!accepted.isDone() && team.question().text().contains("跨次选区"), "Missing stash confirmation");
            team.question().answer(0);
            return accepted;
        });
        context.waitFor(c -> receipt.isDone(), 80);
        require(receipt.join().get("saved").getAsBoolean(), "Missing stash receipt");
        questionHistory(context, root);
        notificationHistory(context, root);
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
                    && branch.lines().stream().filter(l -> !l.event()).count() == 7 && local.child.history == null,
                    "Branch copied live state or started work");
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
        context.runOnClient(c -> {
            ConnectionScreenTest.press(c, "atelier.conversation.confirm_delete");
            ConnectionScreenTest.press(c, "消息顺序");
            var earlier = before.stream().filter(l -> l.text().equals("已收到")).findFirst().orElseThrow();
            require(book.active() == root && book.all().size() == 2 && book.branch(root, earlier),
                    "Earlier answer not branchable");
            var first = book.active();
            require(first.send("分支独立消息") && local.child.history.toString().contains("第一条") &&
                    !local.child.history.toString().contains("第二条"), "Earlier branch included subsequent input");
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
            notices.add(other, "complete", Component.literal("桥面施工完成"), 81);
            notices.clearCompletion(82);
        });

        context.waitTicks(9);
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

    private static void editQueue(ClientGameTestContext context, AtelierSession root, Local local) {
        context.runOnClient(c -> {
            var screen = c.screen;
            var draft = root.draft();
            var input = (EditBox) screen.getFocused();
            require(input != null && input.getValue().equals(draft), "Missing original draft");
            require(screen.keyPressed(GLFW.GLFW_KEY_UP, 0, 0), "Did not enter queue editing");
            var last = (EditBox) screen.getFocused();
            require(last.getValue().equals("第三条"), "Up did not choose the newest queued message");
            last.insertText("撤销");
            screen.keyPressed(GLFW.GLFW_KEY_UP, 0, 0);
            require(((EditBox) screen.getFocused()).getValue().equals("第二条"), "Up did not move to older input");
            screen.keyPressed(GLFW.GLFW_KEY_DOWN, 0, 0);
            require(((EditBox) screen.getFocused()).getValue().equals("第三条撤销"), "Queue navigation lost edits");
            screen.keyPressed(GLFW.GLFW_KEY_ESCAPE, 0, 0);
            require(c.screen == screen && ((EditBox) screen.getFocused()).getValue().equals(draft)
                    && root.draft().equals(draft) && root.queued().getLast().text().equals("第三条"),
                    "Cancel changed chat, draft or queued text");
            screen.keyPressed(GLFW.GLFW_KEY_DOWN, 0, 0);

            var first = (EditBox) screen.getFocused();
            require(first.getValue().equals("第二条"), "Down did not choose the oldest queued message");
            first.setValue("");
            screen.keyPressed(GLFW.GLFW_KEY_ENTER, 0, 0);
            require(root.queued().size() == 2 && button(c, "atelier.queue.save") != null
                    && !button(c, "atelier.queue.save").active, "Empty edit was accepted or interrupted the model");
            first.setValue("第二条");
            screen.keyPressed(GLFW.GLFW_KEY_LEFT, 0, 0);
            require(first.getCursorPosition() == 2, "Left did not move inside queued text");
            screen.keyPressed(GLFW.GLFW_KEY_RIGHT, 0, 0);
            first.insertText("已改");
            require(first.getValue().equals("第二条已改") && root.draft().equals(draft), "Queue changed ordinary draft");
            first.setCursorPosition(1);
            first.setHighlightPos(3);
            int w = screen.width;
            int h = screen.height;
            screen.resize(c, w + 32, h + 12);
            screen.resize(c, w, h);

            var resized = (EditBox) screen.getFocused();
            require(resized.getCursorPosition() == 1 && resized.getHighlighted().equals("二条"),
                    "Resizing lost the selection inside a queued message");
            resized.moveCursorToEnd(false);
        });
        snap(context, "queue-edit");
        context.runOnClient(c -> {
            var question = root.team().call(null, data("{'op':'ask','question':'继续铺路？','choices':['继续','暂停']}"));
            c.screen.tick();
            require(((EditBox) c.screen.getFocused()).getValue().equals("第二条已改")
                    && root.queued().size() == 2, "New question displaced the pending edit");
            ConnectionScreenTest.press(c, "继续铺路？");
            var answer = (EditBox) c.screen.getFocused();
            answer.insertText("靠左");
            c.screen.keyPressed(GLFW.GLFW_KEY_ENTER, 0, 0);
            require(question.isDone() && "靠左".equals(question.join().get("answer").getAsString())
                    && root.queued().size() == 2, "Answer committed queued text");
            require(((EditBox) c.screen.getFocused()).getValue().equals("第二条已改"), "Answer erased queued draft");
        });

        context.runOnClient(c -> local.turn.complete(data("{'role':'assistant','content':'已收到'}")));
        context.waitFor(c -> !root.busy(), 40);
        context.waitTicks(4);
        context.runOnClient(c -> {
            require(root.queued().size() == 2 && !local.history.toString().contains("第二条"),
                    "Pending edit was delivered when the previous response arrived");
            require(((EditBox) c.screen.getFocused()).getValue().equals("第二条已改"), "Reply erased queued draft");
            c.screen.mouseScrolled(c.screen.width / 2, c.screen.height / 2, 0, 1);
            c.screen.keyPressed(GLFW.GLFW_KEY_ENTER, 0, 0);
            require(((EditBox) c.screen.getFocused()).getValue().equals(root.draft()), "Save lost ordinary draft");
        });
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
            require(archive.available() && archive.save(key, List.of(root), root, false), "Save fixture");
            Files.move(folder, backup);
            Files.createFile(folder);
            require(!archive.save(key, List.of(), root, true) && archive.page(key) != null,
                    "Reported a deletion that failed to persist");
            Files.delete(folder);
            Files.move(backup, folder);
            archive.close();
            require(archive.open(files, client) != null, "Failed delete lost history");
            require(archive.save(key, List.of(), root, true), "Failed to retry deletion");
            archive.close();
            require(archive.open(files, client) == null && archive.available(), "Deleted chat returned");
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

    private static void failedSave(ClientGameTestContext context) {
        var files = Path.of("save-failure-" + UUID.randomUUID());
        var folder = files.resolve("conversations");
        var root = AtelierClient.session();
        var book = root.conversations();
        try {
            Files.createDirectory(files);

            context.runOnClient(c -> {
                root.disconnect();
                book.leave();
                root.clearConversation();
                root.usage(true, root.accessGeneration());
                book.enter(files, c);
                root.connectApi(new Local());
            });
            Files.createFile(folder);
            context.runOnClient(c -> {
                root.draft("Kept after switch");
                root.connectApi(new Local());
                require(root.draft().equals("Kept after switch"), "Lost unsaved draft on reconnect");
            });

            context.waitTicks(2);
            context.runOnClient(c -> {
                require(c.getToastManager().getToast(SystemToast.class,
                        ConversationArchive.SAVE_FAILED) != null, "Save warning cleared by session reset");
                root.draft("Kept after exit");
                root.leave();
            });
            context.waitTicks(2);
            context.runOnClient(c -> require(c.getToastManager().getToast(
                    SystemToast.class,
                    ConversationArchive.SAVE_FAILED) != null, "Save warning cleared on exit"));
            Files.delete(folder);
            context.runOnClient(c -> {
                book.enter(files, c);
                book.leave();
                var archive = new ConversationArchive();
                var saved = archive.open(files, c);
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

    public static void restored(ClientGameTestContext context) {
        var root = AtelierClient.session();
        context.waitFor(c -> root.accessReady().isDone() && root.link().idle(), 100);
        var book = root.conversations();
        context.runOnClient(c -> {
            require(book.all().stream().noneMatch(s -> s.design().automatic()),
                    "Build authorization crossed a world reload");
            require(!root.connected() && !root.busy() && root.queued().isEmpty(),
                    "Reconnected or replayed automatically");
            require(book.all().size() == 2 && book.active() == root && root.title().equals("消息顺序")
                    && root.lines().stream().filter(l -> !l.event()).count() == 7 && root.draft().equals("继续修桥"),
                    "Did not restore primary chat: " + book.all().size() + "/" + root.title() + "/"
                            + root.lines().size());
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
            require(root.lines().stream().filter(l -> !l.event()).count() == 7 && !root.busy() && local.history == null,
                    "Lost or replayed restored context");
            var other = book.all().getLast();
            book.select(other);
            book.resume(other);
            require(other.ready() && other.title().equals("另一个会话") && other.lines().isEmpty()
                    && other.draft().equals("未发送"), "Second chat mixed with primary");
            book.select(root);
            require(root.send("下一条") && local.history != null, "Restored conversation did not reach the provider");
            String history = local.history.toString();
            require(history.contains("第三条") && history.contains("桥面材质") && history.contains("桥面两侧放置末地烛")
                    && !history.contains("未发送") && !history.contains("sensitive-sample-command")
                    && history.contains("not authorization"), "Wrong provider context");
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

        var check = context.computeOnClient(c -> {
            var anchors = root.anchors();
            require(anchors.managed().size() == 1, "Restored the wrong selections");
            var a = anchors.managed().getFirst();
            require(a.name().equals("跨次选区") && a.box() && a.from().equals(new BlockPos(10, 102, 6))
                    && a.to().equals(new BlockPos(9, 100, 3)) && anchors.readOnly(a) && !anchors.locked(a)
                    && !root.results().owns(a.id()), "Selection data or lock changed on reopen");
            return root.link().call("selection_masks", data("{'restore':true}"));
        });

        context.waitFor(c -> check.isDone(), 80);
        require(check.join().size() == 0, "Stashed selections were not consumed");
        context.runOnClient(c -> {
            failedDeletion(c, root);
            String first = root.scope;
            root.design().automatic(true);
            root.tasks().update(data("{'op':'set','steps':[{'id':'a','title':'A-private'}]}"));
            root.connectApi(new ChatApi(
                    URI.create("http://127.0.0.1:2/v1/chat/completions"), "fixture-secret",
                    ApiOptions.defaults("saved-model", false).withModel("saved-model",
                            "high")));
            require(root.lines().isEmpty() && root.draft().isEmpty(), "History leaked to a different API endpoint");

            String second = root.scope;
            require(!first.equals(second) && !root.design().automatic() && root.tasks().steps().isEmpty()
                    && !root.constructionPaused(), "New endpoint inherited permissions, stop or plan");
            root.tasks().update(data("{'op':'set','steps':[{'id':'b','title':'B-private'}]}"));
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
            root.leave();
            root.join(c.level);
        });
        context.waitFor(c -> root.accessReady().isDone() && root.link().idle(), 100);
        context.runOnClient(c -> {
            var defaults = book.defaults(AtelierSession.Mode.API, "", "");
            require(!root.connected() && book.active().title().equals("Model test")
                    && defaults.model().equals("other-model") && defaults.effort().equals("medium"),
                    "Selected conversation or model settings changed");
        });

        failedSave(context);
    }
}
