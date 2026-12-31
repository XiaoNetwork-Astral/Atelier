package me.bluefunny.atelier.test;

import java.util.function.BiFunction;
import java.util.function.Consumer;

import com.google.gson.JsonObject;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestServerContext;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;

import me.bluefunny.atelier.bridge.LocalBridge.NotificationReceipt;
import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.AtelierSession;
import me.bluefunny.atelier.client.ConversationTest;
import me.bluefunny.atelier.protocol.Values;

public final class VerificationDeliveryTest {
    private static volatile boolean intercept;
    private static volatile Consumer<NotificationReceipt> pending;

    private VerificationDeliveryTest() {
    }

    public static boolean capture(String line, Consumer<NotificationReceipt> receipt) {
        if (!intercept || !line.contains("[Atelier 自动验收]")) {
            return false;
        }
        require(pending == null, "Resent a verification without resolving the first notification");
        pending = receipt;
        return true;
    }

    static void run(ClientGameTestContext context, TestServerContext server) {
        var session = AtelierClient.session();
        var game = context.computeOnClient(c -> c.gameDirectory.toPath());
        var pos = new BlockPos(9, 171, 6);
        try (var fixture = new CodexFixture.Offline(game)) {
            context.runOnClient(c -> session.workspace().rememberProvider(AtelierSession.Mode.CODEX.name()));
            String thread = CodexGameTest.attach(context, fixture.endpoint(), "");
            context.waitFor(c -> session.ready() && session.link().idle(), 160);
            context.runOnClient(c -> require(session.send("Inspect the verification site"), "Codex not ready"));
            context.waitFor(c -> !session.busy() && fixture.submittedTo(thread).size() == 1, 120);
            fixture.rejectVerification = true;
            damage(context, server, pos, (tool, args) -> {
                var reply = fixture.tool(thread, thread, tool, args);
                context.waitFor(c -> reply.isDone(), 120);
                require(!reply.join().has("isError"), "Codex tool rejected: " + reply.join());
                return StdioClient.read(reply.join(), 0);
            });
            stopped(context, server, pos);
            var submissions = fixture.submittedTo(thread);
            require(submissions.size() == 2 && submissions.getLast().contains("[Atelier 自动验收]"),
                    "The rejected verification was not offered exactly once");
        } finally {
            context.runOnClient(c -> session.disconnect());
        }

        channel(context, server, pos.east(), NotificationReceipt.NOT_SENT);
        channel(context, server, pos.east(2), NotificationReceipt.UNCONFIRMED);
    }

    private static void channel(ClientGameTestContext context, TestServerContext server, BlockPos pos,
            NotificationReceipt result) {
        var session = AtelierClient.session();
        try (var channel = new StdioClient(context, ChannelTest.connect(context, true))) {
            channel.call("context", "{}");
            context.runOnClient(c -> require(session.send("Inspect this channel site"), "Channel not ready"));
            channel.readMessage();
            context.waitFor(c -> !ConversationTest.paused(session) && session.link().idle(), 120);
            intercept = true;
            damage(context, server, pos, channel::call);
            context.waitFor(c -> pending != null, 180);
            context.waitTicks(2);
            context.runOnClient(c -> pending.accept(result));
            context.waitTicks(4);
            if (result == NotificationReceipt.UNCONFIRMED) {
                context.runOnClient(c -> ConversationTest.expireUnclaimedReport(session));
            }
            stopped(context, server, pos);
            channel.assertNoNotifications();
        } finally {
            intercept = false;
            pending = null;
            context.runOnClient(c -> session.disconnect());
        }
    }

    private static void damage(ClientGameTestContext context, TestServerContext server, BlockPos pos,
            BiFunction<String, String, JsonObject> tool) {
        var session = AtelierClient.session();
        int region = context.computeOnClient(c -> {
            session.anchors().clear();
            session.anchors().add(pos);
            session.design().automatic(false);
            return session.anchors().lastId();
        });
        tool.apply("action", "{\"op\":\"claim\",\"regions\":[" + region + "]}");
        tool.apply("task", "{\"op\":\"set\",\"steps\":[{\"id\":\"wall\",\"title\":\"Build the wall\"}]}");
        tool.apply("build", "{\"parts\":[{\"from\":" + Values.point(pos) + ",\"block\":\"stone\"}]}");
        tool.apply("action", "{\"op\":\"present\"}");
        context.waitFor(c -> session.design().canApprove(), 100);
        context.runOnClient(c -> session.design().approve());
        context.waitFor(c -> session.tasks().awaitingVerification() && c.level.getBlockState(pos).is(Blocks.STONE),
                160);
        server.runOnServer(s -> s.overworld().setBlock(pos, Blocks.AIR.defaultBlockState(), 2));
    }

    private static void stopped(ClientGameTestContext context, TestServerContext server, BlockPos pos) {
        var session = AtelierClient.session();
        context.waitFor(c -> session.tasks().paused() && !session.anchors().hasLocks() && session.link().idle(), 220);
        context.runOnClient(c -> require(session.tasks().completed() == 0 && !session.design().hasDraft()
                && session.results().residuals().contains(pos), "Lost the failed stage or its remaining work"));
        require(server.computeOnServer(s -> s.overworld().getBlockState(pos).isAir()),
                "A delivery failure started an unauthorized repair");
    }

    private static void require(boolean ok, String message) {
        if (!ok) {
            throw new AssertionError(message);
        }
    }
}
