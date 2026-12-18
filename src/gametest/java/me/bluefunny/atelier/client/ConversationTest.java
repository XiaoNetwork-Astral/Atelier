package me.bluefunny.atelier.client;

import java.util.concurrent.CompletableFuture;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.block.Blocks;

import me.bluefunny.atelier.client.ui.AtelierScreen;
import me.bluefunny.atelier.client.ui.ConnectionScreenTest;
import me.bluefunny.atelier.protocol.ModelConnection;

public final class ConversationTest {
    private static final class Local implements ModelConnection {
        private final CompletableFuture<JsonObject> turn = new CompletableFuture<>();
        public String provider() {
            return "Local";
        }
        public ModelConnection fork() {
            return new Local();
        }
        public CompletableFuture<JsonObject> complete(JsonArray history) {
            return turn;
        }
        public void close() {
            turn.cancel(false);
        }
    }
    private static void require(boolean ok, String reason) {
        if (!ok)
            throw new AssertionError(reason);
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
    private static void claim(AtelierSession s, int region) {
        s.invoke("atelier_action", data("{'op':'claim','regions':[" + region + "]}")).join();
        require(s.results().owns(region), "Missing session lock");
    }
    private static CompletableFuture<JsonObject> build(AtelierSession s, int x) {
        return s.invoke("atelier_build", data("{'parts':[{'from':[" + x + ",100,2],'to':[" + x
                + ",100,10],'block':'stone'}],'options':{'pace':1,'interval':6}}"));
    }
    public static void run(ClientGameTestContext context) {
        var reload = context.computeOnClient(c -> {
            c.getLanguageManager().setSelected("zh_cn");
            return c.reloadResourcePacks();
        });
        context.waitFor(c -> reload.isDone() && c.getOverlay() == null, 400);
        reload.join();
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
            require(book.all().isEmpty() && button(c, "atelier.create_selection") != null
                    && !button(c, "atelier.conversation.new").active, "Created a session with no selection");
        });
        snap(context, "no-selection");
        context.runOnClient(c -> {
            anchors.add(new BlockPos(10, 100, 2));
            c.screen.tick();
            anchors.clear();
            c.screen.tick();
            require(button(c, "atelier.create_selection") != null && !button(c, "atelier.conversation.new").active
                    && root.draft().equals("灯室"), "Clearing selections lost the prompt or draft");
            anchors.add(new BlockPos(12, 100, 2));
            anchors.extend(new BlockPos(12, 100, 10));
            anchors.rename(0, "旧塔与礁岸");
            c.screen.tick();
            Button pending = button(c, "atelier.conversation.pending"),
                    manage = button(c, "atelier.conversation.manage");
            pending.onPress();
            for (var target : java.util.List.of(manage, pending)) {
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
            second.team().call(null, data("{'op':'permission','region':" + a.id() + ",'question':'允许在这里铺设接坡吗？'}"));
            return anchors.entries().getFirst().id();
        });
        int other = context.computeOnClient(c -> anchors.entries().getLast().id());
        context.runOnClient(c -> {
            require(!book.remove(second), "Deleted pending conversation");
            ConnectionScreenTest.press(c, "atelier.conversation.pending");
            require(button(c, "北岬灯塔") == null && button(c, "东港栈桥") != null, "Pending filter");
        });
        snap(context, "pending");
        context.runOnClient(c -> ConnectionScreenTest.press(c, "东港栈桥"));
        snap(context, "permission");
        context.runOnClient(c -> {
            require(book.linked(other) == second, "Pending session not linked");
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
            rename.onPress();
            require(button(c, "gui.done").getY() == rename.getY(), "Rename jumped");
        });
        snap(context, "rename");
        context.runOnClient(c -> {
            button(c, "gui.cancel").onPress();
            c.screen.onClose();
        });
        context.waitTicks(6);
        boolean direct = context.computeOnClient(c -> root.design().direct());
        var previous = context.computeOnClient(c -> anchors.find(first));
        var resizeReply = context.computeOnClient(c -> {
            ConnectionScreenTest.press(c, "atelier.team.allow");
            require(!anchors.readOnly(anchors.find(other)), "Approval not applied");
            if (direct)
                root.design().toggle();
            claim(root, first);
            claim(second, other);
            require(book.linked(first) == root && book.linked(other) == second, "Crossed ownership");
            require(root.results().phase().equals("inspect"),
                    "Expected inspection for resize, got " + root.results().phase());
            var expand = data("{'op':'resize','region':" + first + ",'area':{'from':[11,99,1],'to':[13,101,11]}}");
            var team = root.team();
            var denied = team.call(null, expand);
            require(!denied.isDone() && previous.equals(anchors.find(first)), "Resized before approval");
            team.question().answer(1);
            require(!denied.join().get("allowed").getAsBoolean() && previous.equals(anchors.find(first)),
                    "Declining changed the selection");
            try {
                second.team().call(null, expand);
                throw new AssertionError("Foreign resize");
            } catch (IllegalArgumentException expected) {
                require(second.team().question() == null, "Foreign resize prompted");
            }
            var stale = team.call(null, expand);
            root.results().phase("building");
            team.question().answer(0);
            require(stale.isDone() && previous.equals(anchors.find(first)), "Accepted resize during construction");
            root.results().phase("inspect");
            book.select(root);
            return team.call(null, expand);
        });
        snap(context, "resize");
        context.runOnClient(c -> {
            ConnectionScreenTest.press(c, "atelier.team.resize.accept");
            require(anchors.find(first).from().equals(new BlockPos(11, 99, 1))
                    && anchors.locked(anchors.find(first)) && book.linked(first) == root, "Lost ownership on resize");
            root.team().call(null, data("{'op':'resize','region':" + first
                    + ",'area':{'from':[12,100,2],'to':[12,100,10]}}"));
            root.team().question().answer(0);
            require(previous.equals(anchors.find(first)) && book.linked(first) == root, "Resize did not round trip");
            if (direct)
                root.design().toggle();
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
            } catch (IllegalStateException expected) {
                denied = true;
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
        snap(context, "question");
        context.runOnClient(c -> ConnectionScreenTest.press(c, "atelier.agents"));
        snap(context, "agents");
        context.runOnClient(c -> {
            ConnectionScreenTest.press(c, "塔顶设计");
            require(c.screen.children().stream().noneMatch(EditBox.class::isInstance), "Writable worker");
        });
        snap(context, "worker");
        context.runOnClient(c -> {
            var back = button(c, "gui.back");
            c.screen.mouseClicked(back.getX() + 16, back.getY() + 68, 0);
            require(button(c, "atelier.rename") != null && button(c, "atelier.remove") == null,
                    "Linked child not opened");
        });
        snap(context, "child");
        context.runOnClient(c -> c.screen.onClose());
        context.waitTicks(6);
        context.runOnClient(c -> {
            ConnectionScreenTest.press(c, "gui.back");
            ConnectionScreenTest.press(c, "石砖平顶");
            require(root.team().question() == null, "Question not resolved");
            boolean leftShown = button(c, "atelier.conversation.new") != null;
            c.setScreen(new AtelierScreen(root, anchors));
            require((button(c, "atelier.conversation.new") != null) == leftShown && button(c, "塔顶设计") != null,
                    "Sidebar preference lost");
            if (!leftShown)
                ConnectionScreenTest.press(c, "atelier.conversations");
        });
        context.waitTicks(8);
        context.runOnClient(c -> {
            ConnectionScreenTest.press(c, "atelier.conversation.manage");
        });
        snap(context, "conversations");
        context.runOnClient(c -> {
            var search = c.screen.children().stream().filter(EditBox.class::isInstance).map(EditBox.class::cast)
                    .findFirst().orElseThrow();
            search.setValue("栈桥");
            require(button(c, "北岬灯塔") == null && button(c, "东港栈桥") != null, "Conversation filter");
            require(button(c, "atelier.manage") == null, "Redundant region shortcut");
            ConnectionScreenTest.press(c, "gui.back");
            c.setScreen(new me.bluefunny.atelier.client.ui.SelectionScreen(c.screen, anchors, null));
        });
        snap(context, "tree");
        context.runOnClient(c -> {
            var search = c.screen.children().stream().filter(EditBox.class::isInstance).map(EditBox.class::cast)
                    .findFirst().orElseThrow();
            search.setValue("无匹配");
            require(button(c, "旧塔与礁岸") == null, "Unfiltered selections");
            search.setValue("礁岸");
            require(c.screen.getFocused() == search && button(c, "引桥落点") == null, "Lost search focus or leaked rows");
            ConnectionScreenTest.press(c, "旧塔与礁岸");
            require(button(c, "atelier.conversation.open") != null, "Missing backlink");
        });
        snap(context, "management");
        context.runOnClient(c -> {
            ConnectionScreenTest.press(c, "atelier.conversation.open");
            require(c.screen instanceof AtelierScreen, "Backlink didn't raise chat");
            root.team().call(null, data("{'op':'delegate','region':" + first
                    + ",'name':'核对岸线','selection':'外侧','area':{'from':[20,100,3],'to':[21,101,4]},'task':'检查外侧'}"));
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
            c.setScreen(null);
        });
        var forbidden = context.computeOnClient(c -> build(root, 17));
        context.waitFor(c -> forbidden.isDone(), 100);
        require(forbidden.isCompletedExceptionally() || forbidden.join().has("isError"),
                "Overlapping session accepted " + forbidden);
        var a = context.computeOnClient(c -> build(root, 12));
        var b = context.computeOnClient(c -> build(second, 17));
        context.waitFor(c -> a.isDone() && b.isDone(), 80);
        require(!a.join().has("isError") && !b.join().has("isError"), "Build failed " + a.join() + b.join());
        context.waitFor(c -> root.results().building() && second.results().building(), 40);
        context.waitFor(c -> c.level.getBlockState(new BlockPos(12, 100, 2)).is(Blocks.STONE), 40);
        context.runOnClient(c -> {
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
            root.disconnect();
            root.connectApi(new me.bluefunny.atelier.protocol.ChatApi(
                    java.net.URI.create("http://127.0.0.1:1/v1/chat/completions"), "local-model", "", false));
            if (root.design().direct())
                root.design().toggle();
            book.create();
            c.setScreen(new AtelierScreen(root, anchors));
            ConnectionScreenTest.press(c, "atelier.conversation.settings");
        });
        snap(context, "settings");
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
        context.runOnClient(c -> {
            claim(root, first);
            claim(otherPlan, other);
        });
        var left = context.computeOnClient(c -> build(root, 13));
        var right = context.computeOnClient(c -> build(otherPlan, 18));
        context.waitFor(c -> left.isDone() && right.isDone(), 100);
        var reviewA = context.computeOnClient(c -> root.design().present());
        var reviewB = context.computeOnClient(c -> otherPlan.design().present());
        context.waitFor(c -> reviewA.isDone() && reviewB.isDone(), 100);
        require(root.design().ready() && otherPlan.design().ready(),
                "Review routing " + reviewA.join() + reviewB.join());
        snap(context, "review");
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
            ConnectionScreenTest.press(c, "atelier.conversation.delete");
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
            for (int i = 0; i < 10; i++)
                book.create();
            c.screen.tick();
            ConnectionScreenTest.press(c, "atelier.conversation.manage");
            var next = button(c, "atelier.next");
            require(next != null && next.active, "No paging for long session list");
            next.onPress();
            require(button(c, "atelier.previous").active, "Manager did not advance");
            ConnectionScreenTest.press(c, "gui.back");
            if (button(c, "atelier.agent.main") != null)
                ConnectionScreenTest.press(c, "atelier.agents");
        });
        context.waitTicks(7);
        context.runOnClient(c -> {
            if (button(c, "atelier.conversation.new") != null)
                ConnectionScreenTest.press(c, "atelier.conversations");
        });
        context.waitTicks(7);
        context.runOnClient(c -> {
            ConnectionScreenTest.press(c, "atelier.conversation.manage");
            ConnectionScreenTest.press(c, "atelier.conversation.pending");
        });
        snap(context, "pending-compact");
        context.runOnClient(c -> {
            c.setScreen(null);
            root.disconnect();
        });
        context.waitFor(c -> root.link().idle(), 80);
    }
}
