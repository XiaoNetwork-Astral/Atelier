package me.bluefunny.atelier.client;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.blaze3d.platform.InputConstants;

import org.lwjgl.sdl.SDLKeyboard;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.CharacterEvent;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.input.MouseButtonInfo;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;

import me.bluefunny.atelier.client.ui.AtelierScreen;
import me.bluefunny.atelier.client.ui.FeedbackWindows;
import me.bluefunny.atelier.client.ui.SelectionDetailsChecks;
import me.bluefunny.atelier.protocol.ModelConnection;
import me.bluefunny.atelier.protocol.Values;

/** Drive the real model mailbox and network using deterministic local replies. */
public final class FeedbackProbe implements ModelConnection {
    private static final Logger LOG = LoggerFactory.getLogger("AtelierFeedback");
    private static final String PLAN_NEXT = "规划下一阶段";
    private static final String QUEUE_FIRST = "先检查传动轴";
    private static final String QUEUE_SECOND = "再核对离合器";
    private static final String MERGED = QUEUE_FIRST + "\n" + QUEUE_SECOND;
    private static final String COMPOSER_DRAFT = "继续保留这段草稿";
    private static final String DETACH_FIRST = "核对未发送的轴承说明";
    private static final String DETACH_SECOND = "补充间隙测量";
    private static final String UNDELIVERED_EDIT = "未发前改为确认轴承间隙";
    private static final String SEND_BLOCKER = "等待测量结果";
    private static final String SEND_FIRST = "记录左侧刻度";
    private static final String SEND_SECOND = "核对右侧刻度";
    private static final String EDIT_SUFFIX = " + verify";
    private static final String STOP_PENDING = "保留停工前的说明";
    private static final String STOP_EDIT = "停工后检查尚未确定的项目";
    private static final String FULL_LENGTH = "x".repeat(8192);
    private static final String DISCONNECT_BLOCKER = "等待复查结果";
    private static final String DISCONNECT_PENDING = "检查恢复后的公差";
    private static final String DISCONNECT_EDIT = "断线后保留这条改动";
    private final AtelierSession session = AtelierClient.session();
    private final Anchors anchors = session.anchors();
    private final FeedbackWindows windows = new FeedbackWindows();
    private CompletableFuture<JsonObject> response;
    private CompletableFuture<JsonObject> result;
    private CompletableFuture<Void> accessUpdate;
    private int modelRequests;
    private int expectedRequests;
    private int editedRegion;
    private JsonObject modelInput;
    private String prompt;
    private String ticket;
    private int surveys;
    private int scratchStep;
    private String lease;
    private AtelierSession composerPrevious;
    private AtelierSession composerChat;
    private String composerScope;
    private int composerStep;
    private int composerWait;

    public String startTrial() {
        session.connectApi(this);
        anchors.add(new BlockPos(0, 150, 0));
        session.conversations().syncInitial();
        return session.scope;
    }

    public CompletableFuture<JsonObject> modelScratch(JsonObject args) {
        return session.invoke("atelier_scratch", args).thenApply(reply -> {
            var text = reply.getAsJsonArray("content").get(0).getAsJsonObject();
            return JsonParser.parseString(Values.required(text, "text")).getAsJsonObject();
        });
    }

    public boolean notified() {
        return prompt != null && prompt.contains("草稿维度") && prompt.contains("租约") && prompt.contains("保留")
                && prompt.contains("静态设计") && prompt.contains("排队") && prompt.contains("试跑结果已清除")
                && prompt.contains("read") && !prompt.contains("租约已失效");
    }

    public static long quotaNotices() {
        var notice = I18n.get("atelier.scratch.diskReset", 1);
        return AtelierClient.session().lines().stream().filter(line -> notice.equals(line.text())).count();
    }

    public boolean diskNotified() {
        return notified() && prompt.contains("1 MiB") && prompt.contains("冻结") && prompt.contains("管理员");
    }

    public static long resetNotices() {
        var notice = I18n.get("atelier.scratch.reset");
        return AtelierClient.session().lines().stream().filter(line -> notice.equals(line.text())).count();
    }

    private int stage;
    private int elapsed;
    private int delay;
    private int round;
    private int region;
    private int historyRegion;
    private int maskRegion;
    private final BlockPos mark = new BlockPos(1, 166, -34);
    private final BlockPos hole = new BlockPos(4, 166, -34);
    private final BlockPos revokedHistory = new BlockPos(5, 166, -34);
    private final BlockPos hiddenMark = new BlockPos(7, 166, -34);
    private Redaction redaction = Redaction.NONE;

    private enum Redaction {
        NONE,
        PLANNED,
        HIDDEN,
        RESTORED,
        REFRESHING,
        PAGED
    }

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
        modelInput = JsonParser.parseString(last.get("content").getAsString()).getAsJsonObject();
        prompt = modelInput.get("text").getAsString();
        modelRequests++;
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

    private void readBarrel(BlockPos at) {
        call("nbt", "{'op':'read','at':[" + at.getX() + ",166,-34],'source':'world'}");
    }

    private void call(String tool, String args) {
        result = session.invoke("atelier_" + tool, JsonParser.parseString(args).getAsJsonObject());
    }

    private void access(boolean hide, boolean sparse) {
        if (sparse) {
            var mask = anchors.find(maskRegion);
            var permission = hide ? Anchors.Permission.DENY : Anchors.Permission.WRITE;
            anchors.permission(mask, permission);
            require(anchors.permission(mask) == permission, "Could not change the sparse privacy mask");
            accessUpdate = session.accessReady();
            return;
        }
        var rules = anchors.restrictions(AtelierClient.workLevel().dimension().identifier().toString());
        rules.remove("persistent");
        if (hide) {
            rules.getAsJsonArray("private").add(Values.box(BlockBox.of(hiddenMark)));
        }
        result = session.link().call("selection_access", rules);
    }

    private void visibleDifference(JsonObject report) {
        require(Values.flag(report, "redacted", false) && Values.flag(report, "interrupted", false),
                "Lost interruption on the remaining verification");
        var differences = report.getAsJsonArray("differences");
        require(report.get("remaining").getAsInt() == 1 && differences.size() == 1
                && Values.point(differences.get(0).getAsJsonObject(), "at").equals(mark),
                "Verification mixed the hidden target into the independent result");
    }

    private static Button composerButton(Screen screen, String key) {
        String label = I18n.get(key);
        return screen.children().stream().filter(Button.class::isInstance).map(Button.class::cast)
                .filter(button -> button.visible && button.getMessage().getString().equals(label))
                .findFirst().orElse(null);
    }

    private static boolean click(Button button) {
        return button.mouseClicked(new MouseButtonEvent(button.getX() + 3, button.getY() + 3,
                new MouseButtonInfo(InputConstants.MOUSE_BUTTON_LEFT, 0)), false);
    }

    private static boolean press(Screen screen, int scan) {
        return screen.keyPressed(new KeyEvent(scan, SDLKeyboard.SDL_GetKeyFromScancode(scan, (short) 0, true), 0));
    }

    private EditBox composer(Screen screen) {
        require(screen instanceof AtelierScreen && screen.getFocused() instanceof EditBox,
                "Expected the focused chat composer");
        return (EditBox) screen.getFocused();
    }

    private void submit(Screen screen, String text) {
        composer(screen).setValue(text);
        var send = composerButton(screen, "screen.atelier.send");
        require(send != null && send.active && press(screen, InputConstants.KEY_RETURN)
                && composer(screen).getValue().isEmpty() && session.draft().isEmpty(),
                "The real composer did not enqueue input or clear the submitted draft");
    }

    private void queued(String... expected) {
        require(session.queued().stream().map(AtelierScreen.Line::text).toList().equals(List.of(expected)),
                "Unexpected queued entry count, order, or text");
    }

    private void expectComposer(Screen screen, String draft) {
        require(draft.equals(session.draft()) && draft.equals(composer(screen).getValue())
                && composerButton(screen, "atelier.queue.save") == null, "The regular draft was not restored");
    }

    private void editQueue(Screen screen, int direction, String text, String draft, String... remaining) {
        require(press(screen, direction), "The queue navigation key did not open its editor");
        queued(remaining);
        var save = composerButton(screen, "atelier.queue.save");
        require(text.equals(composer(screen).getValue()) && draft.equals(session.draft())
                && save != null && save.active && composerButton(screen, "atelier.stop") == null,
                "The editor lost the queued payload or replaced the separate draft");
    }

    private long playerLines(String text, String status) {
        return session.lines().stream().filter(line -> line.player() && text.equals(line.text())
                && status.equals(line.statusText())).count();
    }

    private void undelivered(String text) {
        require(playerLines(text, I18n.get("atelier.undelivered")) == 1 && playerLines(text, "") == 0,
                "Detached or interrupted input was not retained once as undelivered history");
    }

    private boolean received(String text) {
        if (modelRequests < expectedRequests) {
            return false;
        }
        require(modelRequests == expectedRequests && text.equals(prompt) && !response.isDone(),
                "Unexpected model delivery count or payload");
        return true;
    }

    private boolean checkComposer(Minecraft mc, Consumer<Screen> show, Consumer<String> capture) {
        String message = "检查空会话";
        var book = session.conversations();
        switch (composerStep) {
            case 0 -> {
                var access = session.accessReady();
                if (!session.siteReadable() || !access.isDone() || access.isCompletedExceptionally()
                        || !session.link().idle()) {
                    return false;
                }
                book.syncInitial();
                composerPrevious = book.active();
                book.select(session);
                book.create();
                composerChat = book.active();
                require(composerChat != session && composerChat.ready(), "Could not open a fresh chat");
                composerScope = composerChat.scope;
                windows.show(show, session);
                composerWait = 8;
            }
            case 1 -> {
                if (--composerWait > 0) {
                    return false;
                }
                var screen = mc.gui.screen();
                var input = (EditBox) screen.getFocused();
                var send = composerButton(screen, "screen.atelier.send");
                require(input.getValue().isEmpty() && send != null && !send.active
                        && composerButton(screen, "atelier.stop") == null,
                        "An idle empty composer offered an active send or stop");
                capture.accept("empty-send");
                input.setValue("   ");
                require(!send.active && !click(send) && composerChat.lines().isEmpty(), "Whitespace activated send");
                String oversized = FULL_LENGTH.substring(1) + "\uD840\uDC00";
                input.setValue(oversized);
                require(!send.active && !click(send) && !composerChat.send(input.getValue())
                        && composerChat.lines().isEmpty() && composerChat.queued().isEmpty()
                        && composerChat.draft().equals(oversized) && input.getValue().equals(oversized),
                        "An oversized restored draft was submitted or truncated");
                input.setValue(FULL_LENGTH);
                require(send.active, "A draft at the exact UTF-16 input limit was blocked");
                input.setValue(message);
                require(send.active && click(send), "Entering a message did not enable send");
            }
            case 2 -> {
                if (!composerChat.busy() || composerChat.lines().stream().noneMatch(l -> l.text().equals(message))) {
                    return false;
                }
                var screen = mc.gui.screen();
                screen.tick();
                var input = (EditBox) screen.getFocused();
                require(input.getValue().isEmpty() && composerButton(screen, "atelier.stop").active
                        && composerButton(screen, "screen.atelier.send") == null,
                        "Sending did not switch the empty composer to stop");
                input.setValue("Another message");
                require(composerButton(screen, "screen.atelier.send").active
                        && composerButton(screen, "atelier.stop") == null, "A running turn blocked valid new input");
                input.setValue("");
                require(click(composerButton(screen, "atelier.stop")), "Could not stop the current turn");
                var line = composerChat.lines().stream().filter(l -> l.player() && l.text().equals(message))
                        .findFirst().orElseThrow();
                require(composerChat.rewind(line, true, null).join() == 0 && composerChat.lines().isEmpty()
                        && composerChat.activityLabel().equals(I18n.get("atelier.stopping")),
                        "Rewinding the only turn hid the pending stop");
                composerWait = 8;
            }
            case 3 -> {
                if (!composerChat.link().idle() || --composerWait > 0) {
                    return false;
                }
                var screen = mc.gui.screen();
                require(composerChat.scope.equals(composerScope) && book.active() == composerChat
                        && composerChat.constructionPaused() && composerChat.lines().isEmpty()
                        && composerChat.queued().isEmpty() && composerChat.activityLabel().isEmpty()
                        && composerChat.draft().equals(message)
                        && ((EditBox) screen.getFocused()).getValue().equals(message)
                        && composerButton(screen, "screen.atelier.send").active,
                        "An empty rewind did not restore the initial chat and draft without lifting the stop");
                capture.accept("rewind-empty");
                composerChat.interrupt();
                require(!composerChat.activityLabel().isEmpty(), "A new stop was hidden by the earlier empty rewind");
            }
            case 4 -> {
                if (!composerChat.link().idle()) {
                    return false;
                }
                require(composerChat.activityLabel().equals(I18n.get("atelier.paused")),
                        "The empty transcript hid a subsequent confirmed construction stop");
                composerChat.interrupt();
                composerChat.link().disconnect();
                require(composerChat.lines().isEmpty() && composerChat.constructionPaused()
                        && composerChat.activityLabel().equals(I18n.get("atelier.unknown")),
                        "The empty transcript hid an unconfirmed stop result");
                book.select(composerPrevious);
                require(book.remove(composerChat), "Could not remove the temporary chat");
                ((AtelierScreen) mc.gui.screen()).onClose();
            }
            default -> {
                return true;
            }
        }
        composerStep++;
        return false;
    }

    public boolean tick(Minecraft mc, Consumer<Screen> show, Consumer<String> capture) {
        require(++elapsed < 200, "Timed out, " + session.runState() + ", " + session.status());
        boolean historical = round == 3;
        boolean sparse = round == 4;
        boolean redacting = round == 1 || sparse;
        if (accessUpdate != null) {
            if (!accessUpdate.isDone()) {
                return false;
            }
            accessUpdate.join();
            accessUpdate = null;
        }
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
            if (stage == 8 && redacting && redaction == Redaction.PAGED) {
                visibleDifference(report);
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

                if (historical) {
                    require(anchors.add(hole) && anchors.extend(revokedHistory), "Cannot select the historical cells");
                    historyRegion = anchors.lastId();
                } else if (sparse) {
                    require(anchors.add(revokedHistory) && anchors.extend(hiddenMark),
                            "Cannot select the privacy mask");
                    maskRegion = anchors.lastId();
                    redaction = Redaction.NONE;
                } else {
                    session.connectApi(this);
                    session.design().automatic(true);
                    anchors.clear();
                    anchors.add(new BlockPos(0, 158, -36));
                    anchors.extend(new BlockPos(70, 170, -32));
                    region = anchors.lastId();
                    delay = 4;
                }
            }

            case 1 -> {
                if ((round == 0 && !checkComposer(mc, show, capture)) || !session.link().idle()) {
                    return false;
                }
                require(session.send("检查机械装置"), "Cannot submit");
            }

            case 2 -> {
                if (response == null || response.isDone()) {
                    return false;
                }
                call("action", "{'op':'claim','regions':[" + region
                        + (historical ? "," + historyRegion : "") + "]}");
            }

            case 3 -> call("task", "{'op':'set','steps':[{'id':'check" + round + "','title':'核对施工结果'}]}");
            case 4 -> {
                if (surveys < (sparse ? 2 : 1)) {
                    if (round == 2 || sparse) {
                        readBarrel(surveys == 0 ? mark : hiddenMark);
                    } else {
                        call("survey", "{'from':[" + (historical ? "4" : "1")
                                + ",166,-34],'options':{'source':'world'}}");
                    }
                    surveys++;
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
                        surveys = 0;
                    }
                } else {
                    surveys = 0;
                    if (historical) {
                        call("build", "{'parts':[{'from':[4,166,-34],'block':'stone'},"
                                + "{'from':[5,166,-34],'block':'stone'}]}");
                    } else if (sparse) {
                        call("build", "{'parts':[{'from':[1,166,-34],'block':'stone'},"
                                + "{'from':[7,166,-34],'block':'polished_diorite'}]}");
                        redaction = Redaction.PLANNED;
                    } else {
                        call("build", "{'parts':[{'from':[1,166,-34],'block':'stone'}]}");
                    }
                }
            }

            case 5 -> {
                if (round == 1 && redaction == Redaction.NONE) {
                    call("build", "{'parts':[{'from':[7,166,-34],'block':'polished_diorite'}]}");
                    redaction = Redaction.PLANNED;
                    stage--;
                } else {
                    call("action", "{'op':'present'}");
                }
            }
            case 6 -> answer();
            case 7 -> {
                var first = historical ? hole : mark;
                if (!mc.level.getBlockState(first).is(Blocks.STONE)
                        || historical && !mc.level.getBlockState(revokedHistory).is(Blocks.STONE)
                        || redacting && !mc.level.getBlockState(hiddenMark).is(Blocks.POLISHED_DIORITE)) {
                    return false;
                }

                var server = mc.getSingleplayerServer();
                result = server.submit(() -> {
                    server.overworld().setBlock(first, Blocks.BARREL.defaultBlockState(), 2);
                    if (historical) {
                        server.overworld().setBlock(revokedHistory, Blocks.BARREL.defaultBlockState(), 2);
                    } else if (redacting) {
                        server.overworld().setBlock(hiddenMark, Blocks.BARREL.defaultBlockState(), 2);
                    }
                    return new JsonObject();
                });
            }

            case 8 -> {
                if (redacting && redaction == Redaction.PLANNED) {
                    access(true, sparse);
                    redaction = Redaction.HIDDEN;
                    stage--;
                    break;
                }
                if (response.isDone()) {
                    return false;
                }
                require(prompt.contains("自动验收") && prompt.contains("requiresReplan"), "Blocked differences skipped");
                var report = JsonParser.parseString(prompt.substring(prompt.indexOf('{'))).getAsJsonObject();
                require(report.get("blocked").getAsInt() == (historical ? 2 : 1), "Wrong defect count");
                var issued = report.get("ticket").getAsString();
                if (redaction == Redaction.REFRESHING) {
                    require(!issued.equals(ticket), "Local mask change reused a retired verification ticket");
                }
                ticket = issued;
                if (redacting) {
                    visibleDifference(report);
                    require(session.results().verifying() && session.tasks().paused(),
                            "Redaction lost the check or completed the interrupted stage");
                    if (sparse) {
                        var markers = session.results().residuals();
                        require(markers.contains(hole) && !markers.contains(revokedHistory),
                                "Mask change lost the hole or retained the revoked historical marker");
                    }
                    if (redaction == Redaction.HIDDEN) {
                        access(false, sparse);
                        redaction = Redaction.RESTORED;
                        stage--;
                        break;
                    }
                    if (redaction == Redaction.RESTORED || redaction == Redaction.REFRESHING) {
                        var args = new JsonObject();
                        args.addProperty("op", "repair_page");
                        args.addProperty("ticket", ticket);
                        if (sparse && redaction == Redaction.RESTORED) {
                            try {
                                session.results().repair(args);
                                throw new AssertionError("Retired repair page remained usable after access changed");
                            } catch (IllegalArgumentException invalid) {
                                require("Expired ticket".equals(invalid.getMessage()), invalid.toString());
                            }
                            answer();
                            redaction = Redaction.REFRESHING;
                        } else {
                            result = session.results().repair(args);
                            redaction = Redaction.PAGED;
                        }
                        stage--;
                        break;
                    }
                }
                if (redacting || historical) {
                    call("action", "{'op':'repair_end','ticket':'" + ticket + "','reason':'需要确认容器用途'}");
                } else {
                    call("action", "{'op':'repair_replan','positions':[[1,166,-34]],'ticket':'" + ticket
                            + "','reason':'重新确认材质'}");
                }
            }

            case 9 -> {
                if (round == 2) {
                    call("action", "{'op':'repair_end','ticket':'" + ticket + "','reason':'需要确认容器用途'}");
                    stage = 11;
                } else if (redacting || historical) {
                    answer();
                    stage = 13;
                } else {
                    readBarrel(mark);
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
                if (redacting) {
                    var report = new JsonObject();
                    session.results().describe(report);
                    var verification = report.getAsJsonObject("lastVerification");
                    require(Values.flag(verification, "interrupted", false)
                            && !verification.get("verified").getAsBoolean() && session.tasks().completed() == 0,
                            "Interrupted approval was presented as verified");
                    var residuals = session.results().residuals();
                    require(residuals.contains(mark) && !residuals.contains(hiddenMark),
                            "Permission restoration brought back the hidden repair markers");
                }
                if (historical) {
                    var markers = session.results().residuals();
                    require(markers.contains(hole) && markers.contains(revokedHistory),
                            "Could not establish both historical residual markers");
                }
                if (sparse) {
                    anchors.removeAnchor(anchors.find(historyRegion));
                    require(session.results().residuals().equals(Set.of(mark, hole)),
                            "Sparse revision did not deliver the authorized residual and the unrelated hole");
                    anchors.removeAnchor(anchors.find(maskRegion));
                }
                if (round == 0) {
                    round++;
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

                    if (!sparse) {
                        if (round == 1) {
                            session.results().acknowledge(anchors.find(region));
                        }
                        round++;
                        stage = 0;
                        elapsed = 0;
                        return false;
                    }

                    LOG.info("Blocked repair delivered, revised and escalated with explanation and paused session");
                    visits(mc);
                    anchors.permission(anchors.find(region), Anchors.Permission.READ);
                    accessUpdate = session.accessReady();
                }
            }

            case 15 -> {
                if (!session.link().idle() || !session.selectionReady()) {
                    return false;
                }
                var selected = anchors.find(region);
                var expected = List.of(mark, hole);
                var differences = session.results().differences(selected);
                require(differences.positions().equals(expected) && differences.unlocated() == 0,
                        "Reading a released selection lost the displaced cells: " + differences);
                SelectionDetailsChecks.displacedThenDenied(anchors, region, expected);
                require(session.results().differences(selected).positions().isEmpty(),
                        "Denied cells remained in the selection browser");
                accessUpdate = session.accessReady();
                LOG.info("Selection details browsed both displaced cells, denied stale visits and hid coordinates");
            }

            case 16 -> {
                expectedRequests = modelRequests + 1;
                require(session.send(PLAN_NEXT), "Cannot resume");
            }

            case 17 -> {
                if (!received(PLAN_NEXT)) {
                    return false;
                }
                windows.show(show, session);
                delay = 9;
            }

            case 18 -> {
                var screen = mc.gui.screen();
                submit(screen, QUEUE_FIRST);
                submit(screen, QUEUE_SECOND);
                queued(MERGED);
                composer(screen).setValue(COMPOSER_DRAFT);
                delay = 8;
            }

            case 19 -> {
                var screen = mc.gui.screen();
                var send = composerButton(screen, "screen.atelier.send");
                queued(MERGED);
                expectComposer(screen, COMPOSER_DRAFT);
                require(!session.activityLabel().isEmpty() && send != null && send.active,
                        "Queued input hid the activity or disabled the regular composer");
                capture.accept("queue");
                windows.hideChat();
                delay = 9;
            }

            case 20 -> {
                windows.checkPassiveChat(mc);
                queued(MERGED);
                capture.accept("queue-passive");
                windows.resumeChat();
                delay = 8;
            }

            case 21 -> {
                windows.overlap(anchors);
                delay = 8;
            }

            case 22 -> {
                windows.hide();
                require(anchors.add(new BlockPos(2, 176, -33)), "Cannot add the passive selection");
                delay = 9;
            }

            case 23 -> {
                windows.check(anchors.lastId());
                queued(MERGED);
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

            case 24 -> {
                var hud = session.workspace().notices().progress().view(3, System.nanoTime());
                require(hud.tasks().size() == 3 && hud.more() == 2, "Wrong HUD capacity");
                capture.accept("progress");
                expectedRequests++;
                answer();
            }

            case 25 -> {
                if (!received(MERGED)) {
                    return false;
                }
                queued();
                require(playerLines(MERGED, "") == 1 && playerLines(QUEUE_FIRST, "") == 0
                        && playerLines(QUEUE_SECOND, "") == 0, "The merged input was delivered as separate turns");
                session.workspace().notices().progress().clear();
                windows.resumeChat();
                delay = 8;
            }

            case 26 -> {
                var screen = mc.gui.screen();
                expectComposer(screen, COMPOSER_DRAFT);
                submit(screen, DETACH_FIRST);
                submit(screen, DETACH_SECOND);
                String detached = DETACH_FIRST + "\n" + DETACH_SECOND;
                queued(detached);
                composer(screen).setValue(COMPOSER_DRAFT);
                editQueue(screen, InputConstants.KEY_UP, detached, COMPOSER_DRAFT);
                composer(screen).setValue("   ");
                var save = composerButton(screen, "atelier.queue.save");
                require(save != null && !save.active && !click(save) && press(screen, InputConstants.KEY_RETURN)
                        && composer(screen).getValue().equals("   ") && session.draft().equals(COMPOSER_DRAFT),
                        "Submitting blank text closed the editor or disturbed the draft");
                queued();
                composer(screen).setValue(UNDELIVERED_EDIT);
                delay = 8;
            }

            case 27 -> {
                capture.accept("queue-detached");
                answer();
                delay = 8;
            }

            case 28 -> {
                if (session.busy()) {
                    return false;
                }
                var screen = mc.gui.screen();
                require(modelRequests == expectedRequests && composer(screen).getValue().equals(UNDELIVERED_EDIT),
                        "Completing the running turn resent or closed the detached edit");
                queued();
                require(press(screen, InputConstants.KEY_ESCAPE) && mc.gui.screen() == screen,
                        "Escape closed the chat instead of leaving the editor");
                press(screen, InputConstants.KEY_UP);
                press(screen, InputConstants.KEY_DOWN);
                expectComposer(screen, COMPOSER_DRAFT);
                undelivered(UNDELIVERED_EDIT);
                delay = 8;
            }

            case 29 -> {
                require(!session.busy() && modelRequests == expectedRequests,
                        "Leaving the editor automatically resent the undelivered input");
                queued();
                expectedRequests++;
                submit(mc.gui.screen(), SEND_BLOCKER);
            }

            case 30 -> {
                if (!received(SEND_BLOCKER)) {
                    return false;
                }
                var screen = mc.gui.screen();
                submit(screen, SEND_FIRST);
                submit(screen, SEND_SECOND);
                String text = SEND_FIRST + "\n" + SEND_SECOND;
                composer(screen).setValue(COMPOSER_DRAFT);
                editQueue(screen, InputConstants.KEY_DOWN, text, COMPOSER_DRAFT);
                press(screen, InputConstants.KEY_END);
                for (int i = 0; i < EDIT_SUFFIX.length(); i++) {
                    screen.charTyped(new CharacterEvent(EDIT_SUFFIX.charAt(i)));
                }
                require(composer(screen).getValue().equals(text + EDIT_SUFFIX),
                        "Editing through the composer changed the existing multiline payload");
                require(anchors.add(new BlockPos(3, 176, -33)), "Cannot change the selection before resubmission");
                editedRegion = anchors.lastId();
                accessUpdate = session.accessReady();
            }

            case 31 -> {
                var screen = mc.gui.screen();
                require(press(screen, InputConstants.KEY_RETURN), "Enter did not submit the edited queue item");
                expectComposer(screen, COMPOSER_DRAFT);
                queued(SEND_FIRST + "\n" + SEND_SECOND + EDIT_SUFFIX);
                expectedRequests++;
                answer();
            }

            case 32 -> {
                String edited = SEND_FIRST + "\n" + SEND_SECOND + EDIT_SUFFIX;
                if (!received(edited)) {
                    return false;
                }
                var points = modelInput.getAsJsonObject("selection").getAsJsonArray("points");
                require(points != null && points.asList().stream()
                        .anyMatch(point -> point.getAsJsonObject().get("id").getAsInt() == editedRegion)
                        && playerLines(edited, "") == 1 && playerLines(SEND_FIRST + "\n" + SEND_SECOND, "") == 0,
                        "Explicit resubmission did not deliver the full edit once with the current selection");
                queued();
                var screen = mc.gui.screen();
                submit(screen, STOP_PENDING);
                submit(screen, FULL_LENGTH);
                queued(STOP_PENDING, FULL_LENGTH);
                editQueue(screen, InputConstants.KEY_DOWN, STOP_PENDING, "", FULL_LENGTH);
                composer(screen).setValue(STOP_EDIT);
                press(screen, InputConstants.KEY_UP);
                queued(FULL_LENGTH);
                require(composer(screen).getValue().equals(STOP_EDIT), "Queue navigation switched the current edit");
                session.interrupt();
                screen.tick();
                expectComposer(screen, STOP_EDIT);
                undelivered(STOP_PENDING);
                undelivered(FULL_LENGTH);
                queued();
                require(session.constructionPaused(), "Stopping a pending edit did not leave construction paused");
                delay = 8;
            }

            case 33 -> {
                if (!session.link().idle()) {
                    return false;
                }
                require(!session.busy() && modelRequests == expectedRequests,
                        "Stopping automatically delivered a detached or oversized queued message");
                capture.accept("queue-stopped");
                expectedRequests++;
                submit(mc.gui.screen(), DISCONNECT_BLOCKER);
            }

            case 34 -> {
                if (!received(DISCONNECT_BLOCKER)) {
                    return false;
                }
                var screen = mc.gui.screen();
                submit(screen, DISCONNECT_PENDING);
                composer(screen).setValue(COMPOSER_DRAFT);
                editQueue(screen, InputConstants.KEY_DOWN, DISCONNECT_PENDING, COMPOSER_DRAFT);
                composer(screen).setValue(DISCONNECT_EDIT);
                session.disconnect();
                queued();
                undelivered(DISCONNECT_EDIT);
                require(session.draft().equals(COMPOSER_DRAFT) && modelRequests == expectedRequests,
                        "Disconnecting discarded the separate draft or delivered the pending edit");
                delay = 8;
            }

            case 35 -> {
                require(!session.busy() && modelRequests == expectedRequests,
                        "The disconnected session still delivered pending input");
                session.connectApi(this);
                delay = 8;
            }

            default -> {
                queued();
                require(session.ready() && !session.busy() && modelRequests == expectedRequests,
                        "Reconnecting the model automatically resent an undelivered input");
                session.disconnect();
                LOG.info("Passive selection refresh, queue delivery and editing, and construction HUD passed");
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
        var conflicted = anchors.find(region);
        var conflict = anchors.outcome(conflicted, session);
        require(conflict != null && "conflict".equals(conflict.state()), "Missing conflict");
        for (int i = 0; i < 120; i++) {
            results.tick(false);
        }

        require(anchors.outcome(conflicted, session) == conflict, "Conflict cleared on visit");
        var outstanding = Set.copyOf(results.residuals());
        results.acknowledge(conflicted);
        require(!results.canAcknowledge(conflicted) && anchors.outcome(conflicted, session) == conflict
                && outstanding.equals(results.residuals()), "Acknowledgement hid an unresolved conflict");

        // Exercise the same whole-selection visit radius below the unresolved cells at y=166.
        require(anchors.add(new BlockPos(0, 158, -36)) && anchors.extend(new BlockPos(70, 164, -32)),
                "Could not select the clean lower layer");
        var selected = anchors.find(anchors.lastId());
        SelectionDetailsChecks.empty(anchors, selected.id());
        for (int run = 0; run < 2; run++) {
            results.attach(selected.id());
            results.receive(batch(run, "running"));
            results.receive(batch(run, "complete"));
            results.seal();
            results.tick(false);
            require(anchors.outcome(selected, session) != null
                    && "complete".equals(anchors.outcome(selected, session).state()),
                    "No completion");
            var prior = mc.player.position();
            if (run == 1) {
                for (int i = 1; i < 99; i++) {
                    results.tick(false);
                }

                mc.player.setPos(-16.01, 160, -35);
                results.tick(false);
                require(anchors.outcome(selected, session) != null, "Outside radius advanced timer");
                mc.player.setPos(-16, 160, -35);
                results.tick(false);
            }

            for (int i = 1; i < 99; i++) {
                results.tick(false);
            }
            require(anchors.outcome(selected, session) != null, "Completion cleared early");
            results.tick(false);
            require(anchors.outcome(selected, session) == null, "Whole selection or exact radius missed");
            mc.player.setPos(prior.x, prior.y, prior.z);
        }

        require(anchors.outcome(conflicted, session) == conflict && outstanding.equals(results.residuals()),
                "Completion in the lower layer retired unrelated evidence");
        anchors.removeAnchor(selected);
        LOG.info("Whole selection visit, 16-block cutoff, interruption and conflict preservation passed");
    }
}
