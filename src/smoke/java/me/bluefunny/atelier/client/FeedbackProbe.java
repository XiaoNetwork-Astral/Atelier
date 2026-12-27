package me.bluefunny.atelier.client;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;

import me.bluefunny.atelier.client.ui.FeedbackWindows;
import me.bluefunny.atelier.protocol.ModelConnection;
import me.bluefunny.atelier.protocol.Values;

/** Drive the real model mailbox and network using deterministic local replies. */
public final class FeedbackProbe implements ModelConnection {
    private static final Logger LOG = LoggerFactory.getLogger("AtelierFeedback");
    private final AtelierSession session = AtelierClient.session();
    private final Anchors anchors = session.anchors();
    private final FeedbackWindows windows = new FeedbackWindows();
    private CompletableFuture<JsonObject> response;
    private CompletableFuture<JsonObject> result;
    private String prompt;
    private String ticket;
    private boolean surveyed;
    private int scratchStep;
    private String lease;

    public String startTrial() {
        session.connectApi(this);
        anchors.add(new BlockPos(0, 150, 0));
        session.conversations().syncInitial();
        return session.scope;
    }

    public boolean notified() {
        return prompt != null && prompt.contains("草稿维度") && prompt.contains("已分地的租约已失效")
                && prompt.contains("排队租约") && prompt.contains("read");
    }

    public static long quotaNotices() {
        var notice = I18n.get("atelier.scratch.diskReset", 1);
        return AtelierClient.session().lines().stream().filter(line -> notice.equals(line.text())).count();
    }

    public boolean diskNotified() {
        return notified() && prompt.contains("1 MiB");
    }

    public static long resetNotices() {
        var notice = I18n.get("atelier.scratch.reset");
        return AtelierClient.session().lines().stream().filter(line -> notice.equals(line.text())).count();
    }

    private int stage;
    private int elapsed;
    private int delay;
    private int round;
    private final BlockPos mark = new BlockPos(1, 166, -34);

    @Override
    public String provider() {
        return "Port fixture";
    }

    @Override
    public ModelConnection fork() {
        return new FeedbackProbe();
    }

    @Override
    public CompletableFuture<JsonObject> complete(JsonArray history) {
        var last = history.asList().getLast().getAsJsonObject();
        prompt = JsonParser.parseString(last.get("content").getAsString()).getAsJsonObject().get("text").getAsString();
        return response = new CompletableFuture<>();
    }

    private void answer() {
        var reply = new JsonObject();
        reply.addProperty("role", "assistant");
        reply.addProperty("content", "ok");
        require(response.complete(reply), "Missing local request");
    }

    @Override
    public void close() {
        if (response != null) {
            response.cancel(false);
        }
    }

    private void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError("Feedback stage " + stage + " round " + round + ": " + message);
        }
    }

    private void call(String tool, String args) {
        result = session.invoke("atelier_" + tool, JsonParser.parseString(args).getAsJsonObject());
    }

    public boolean tick(Minecraft mc, Consumer<Screen> show, Consumer<String> capture) {
        require(++elapsed < 200, "Timed out, " + session.runState() + ", " + session.status());
        if (result != null) {
            if (!result.isDone()) {
                return false;
            }

            var report = result.join();
            require(!report.has("isError") && !report.has("error"), "Request failed: " + report);
            if (stage == 4 && round == 0 && scratchStep == 1) {
                var message = report.getAsJsonArray("content").get(0).getAsJsonObject();
                var data = JsonParser.parseString(message.get("text").getAsString()).getAsJsonObject();
                lease = data.get("lease").getAsString();
            }

            result = null;
        }
        if (delay > 0) {
            delay--;
            return false;
        }

        switch (stage) {
            case 0 -> {
                if (mc.player.getY() < 150) {
                    return false;
                }

                session.connectApi(this);
                session.design().automatic(true);
                anchors.clear();
                anchors.add(new BlockPos(0, 158, -36));
                anchors.extend(new BlockPos(70, 170, -32));
                delay = 4;
            }

            case 1 -> {
                if (!session.link().idle()) {
                    return false;
                }
                require(session.send("检查机械装置"), "Cannot submit");
            }

            case 2 -> {
                if (response == null || response.isDone()) {
                    return false;
                }
                call("action", "{'op':'claim','regions':[" + anchors.lastId() + "]}");
            }

            case 3 -> call("task", "{'op':'set','steps':[{'id':'check" + round + "','title':'核对施工结果'}]}");
            case 4 -> {
                if (!surveyed) {
                    call("survey", "{'from':[1,166,-34],'options':{'source':'world'}}");
                    surveyed = true;
                    stage--;
                } else if (round == 0) {
                    switch (scratchStep++) {
                        case 0 -> call("scratch", "{'op':'allocate','preset':'small'}");
                        case 1 -> call("scratch", "{'op':'write','lease':'" + lease
                                + "','parts':[{'from':[0,0,0],'block':'stone'}]}");
                        case 2 -> call("scratch", "{'op':'export','lease':'" + lease
                                + "','from':[0,0,0],'target':[1,166,-34]}");
                        case 3 -> call("scratch", "{'op':'release','lease':'" + lease + "'}");
                        default -> throw new AssertionError("Unexpected scratch action");
                    }

                    if (scratchStep < 4) {
                        stage--;
                    } else {
                        surveyed = false;
                    }
                } else {
                    surveyed = false;
                    call("build", "{'parts':[{'from':[1,166,-34],'block':'stone'}]}");
                }
            }

            case 5 -> call("action", "{'op':'present'}");
            case 6 -> answer();
            case 7 -> {
                if (!mc.level.getBlockState(mark).is(Blocks.STONE)) {
                    return false;
                }

                var server = mc.getSingleplayerServer();
                result = server.submit(() -> {
                    server.overworld().setBlock(mark, Blocks.BARREL.defaultBlockState(), 2);
                    return new JsonObject();
                });
            }

            case 8 -> {
                if (response.isDone()) {
                    return false;
                }
                require(prompt.contains("自动验收") && prompt.contains("requiresReplan"), "Blocked differences skipped");
                var report = JsonParser.parseString(prompt.substring(prompt.indexOf('{'))).getAsJsonObject();
                require(report.get("blocked").getAsInt() == 1, "Wrong defect count");
                ticket = report.get("ticket").getAsString();
                if (round != 1) {
                    call("action", "{'op':'repair_replan','positions':[[1,166,-34]],'ticket':'" + ticket
                            + "','reason':'重新确认材质'}");
                } else {
                    call("action", "{'op':'repair_end','ticket':'" + ticket + "','reason':'需要确认容器用途'}");
                }
            }

            case 9 -> {
                if (round == 2) {
                    call("action", "{'op':'repair_end','ticket':'" + ticket + "','reason':'需要确认容器用途'}");
                    stage = 11;
                } else if (round == 1) {
                    answer();
                    stage = 13;
                } else {
                    call("survey", "{'from':[1,166,-34],'options':{'source':'world'}}");
                }
            }

            case 10 -> call("build", "{'parts':[{'from':[1,166,-34],'block':'gold_block'}]}");
            case 11 -> call("action", "{'op':'present'}");
            case 12 -> {
                answer();
                if (round == 2) {
                    stage = 13;
                }
            }

            case 13 -> {
                if (response.isDone() || session.tasks().completed() != 1) {
                    return false;
                }
                require(mc.level.getBlockState(mark).is(Blocks.GOLD_BLOCK), "Correction not placed");
                answer();
            }

            case 14 -> {
                if (session.busy() || anchors.hasLocks() || session.results().active()) {
                    return false;
                }
                if (round++ == 0) {
                    stage = 0;
                } else {
                    require(session.tasks().paused() && session.runState() == AtelierSession.RunState.PAUSED,
                            "Conflict did not pause both views");
                    session.viewed();
                    require(session.runState() == AtelierSession.RunState.PAUSED
                            && session.lines().stream().anyMatch(l -> l.text().contains("需要确认容器用途")),
                            "Lost decision or pause after viewing");
                    var snapshot = session.tasks().steps();
                    session.tasks().restore(snapshot);
                    require(session.runState() == AtelierSession.RunState.PAUSED, "Restored task appears idle");
                    session.tasks().restore(List.of());
                    require(!session.design().hasDraft(), "Unpresented draft survived escalation");

                    if (round == 2) {
                        session.results().acknowledge(anchors.find(anchors.lastId()));
                        stage = 0;
                        elapsed = 0;
                        return false;
                    }

                    LOG.info("Blocked repair delivered, revised and escalated with explanation and paused session");
                    visits(mc);
                    require(session.send("规划下一阶段"), "Cannot resume");
                }
            }

            case 15 -> {
                if (response.isDone()) {
                    return false;
                }
                require(session.send("先检查传动轴") && session.send("再核对离合器") && session.queued().size() == 2,
                        "Queue missing");
                windows.show(show, session);
                delay = 9;
            }

            case 16 -> {
                capture.accept("queue");
                windows.overlap(anchors);
                delay = 8;
            }

            case 17 -> {
                windows.hide();
                anchors.add(new BlockPos(2, 176, -33));
                delay = 9;
            }

            case 18 -> {
                windows.check(anchors.lastId());
                require(session.queued().size() == 2, "Passive chat lost queue");
                capture.accept("passive");
                for (int i = 0; i < 5; i++) {
                    var event = batch(i, "running");
                    event.addProperty("label", "拆除区域 " + (i + 1));
                    event.addProperty("planned", 1000000);
                    event.addProperty("processed", (i + 1) * 150000);
                    session.workspace().notices().progress().receive(event, System.nanoTime());
                }

                delay = 10;
            }
            case 19 -> {
                var hud = session.workspace().notices().progress().view(3, System.nanoTime());
                require(hud.tasks().size() == 3 && hud.more() == 2, "Wrong HUD capacity");
                capture.accept("progress");
            }

            default -> {
                session.workspace().notices().progress().clear();
                session.disconnect();
                LOG.info("Passive selection refresh, queue and construction HUD passed");
                return true;
            }
        }

        elapsed = 0;
        stage++;
        return false;
    }

    private JsonObject batch(int index, String phase) {
        var event = new JsonObject();
        event.addProperty("action", new UUID(0, index + 1).toString());
        event.addProperty("phase", phase);
        event.addProperty("personal", true);
        event.addProperty("skipped", 0);
        event.add("bounds", Values.box(BlockBox.of(new BlockPos(69, 162, -34))));
        return event;
    }

    private void visits(Minecraft mc) {
        var results = session.results();
        var selected = anchors.find(anchors.lastId());
        require("conflict".equals(anchors.outcome(selected).state()), "Missing conflict");
        for (int i = 0; i < 120; i++) {
            results.tick(false);
        }

        require(anchors.outcome(selected) != null, "Conflict cleared on visit");
        // The synthetic far-away build does not repair the earlier barrel. Acknowledge it explicitly.
        results.acknowledge(selected);
        for (int run = 0; run < 2; run++) {
            results.attach(selected.id());
            results.receive(batch(run, "running"));
            results.receive(batch(run, "complete"));
            results.seal();
            results.tick(false);
            require(anchors.outcome(selected) != null && "complete".equals(anchors.outcome(selected).state()),
                    "No completion");
            var prior = mc.player.position();
            if (run == 1) {
                for (int i = 1; i < 99; i++) {
                    results.tick(false);
                }

                mc.player.setPos(-16.01, 160, -35);
                results.tick(false);
                require(anchors.outcome(selected) != null, "Outside radius advanced timer");
                mc.player.setPos(-16, 160, -35);
                results.tick(false);
            }

            for (int i = 1; i < 99; i++) {
                results.tick(false);
            }
            require(anchors.outcome(selected) != null, "Completion cleared early");
            results.tick(false);
            require(anchors.outcome(selected) == null, "Whole selection or exact radius missed");
            mc.player.setPos(prior.x, prior.y, prior.z);
        }

        LOG.info("Whole selection visit, 16-block cutoff, interruption and conflict preservation passed");
    }
}
