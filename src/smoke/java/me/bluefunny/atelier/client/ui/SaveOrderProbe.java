package me.bluefunny.atelier.client.ui;

import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Predicate;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.blaze3d.platform.InputConstants;

import org.lwjgl.sdl.SDLKeyboard;

import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.input.MouseButtonInfo;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.players.NameAndId;
import net.minecraft.world.level.GameType;

import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.protocol.Values;

public final class SaveOrderProbe {
    private static final String SELECTION = "atelier.selections";
    private static final String SCRATCH = "atelier.scratch.tab";
    private static final String ADVANCED = "atelier.advanced";
    private static final String LIMIT = "atelier.management.limit";
    private static final String PLOTS = "atelier.scratch.perPlayer";
    private static final String LIFETIME = "atelier.scratch.lifetimeMinutes";
    private static final String APPLY = "atelier.apply";
    private static final String RESET = "atelier.settings.restore";
    private static final long SETTLE = 360_000_000L;
    private static final long TIMEOUT = 12_000_000_000L;
    private static final MouseButtonInfo LEFT = new MouseButtonInfo(InputConstants.MOUSE_BUTTON_LEFT, 0);

    private enum Step {
        START,
        TAP,
        BASE,
        SELECTION_PAGE,
        EDIT_SELECTION,
        CONCURRENT,
        SCRATCH_PAGE,
        EDIT_SCRATCH,
        SELECTION_ONLY,
        PENDING,
        HELD,
        FIRST,
        SECOND,
        CONFLICT_FRAME,
        VERIFY_CONFLICT,
        RETRY,
        APPLIED_FRAME,
        VERIFY_RETRY,
        NUMERIC,
        DETACH,
        RESTORE_READ,
        RESTORE_WRITE,
        RESTORE_VERIFY,
        DONE
    }

    private record Settings(JsonObject selection, JsonObject scratch) {
    }

    private static final class Group {
        volatile boolean submitted;
        volatile AtelierPackets.Request write;
        AtelierPackets.Reply packet;
        Runnable deliver;

        void release() {
            if (deliver != null) {
                var original = deliver;
                deliver = null;
                original.run();
            }
        }
    }

    private static final class Cross {
        final Group selection = new Group();
        final Group scratch = new Group();
        volatile boolean reviewing;
        volatile boolean retrying;
        volatile long reviewId;
        volatile AtelierPackets.Request retryWrite;
        volatile String wireProblem;
        AtelierPackets.Reply review;
        AtelierPackets.Reply retry;
    }

    private final Consumer<String> capture;
    private Step step = Step.START;
    private long deadline;
    private long settledAt;
    private MinecraftServer server;
    private CompletableFuture<Runnable> serverTap;
    private CompletableFuture<?> detached;
    private Runnable clientUntap;
    private volatile Cross armed;
    private Cross cross;
    private CompletableFuture<JsonObject> selection;
    private CompletableFuture<JsonObject> scratch;
    private Settings baseline;
    private Settings before;
    private JsonObject desiredScratch;
    private AssertionError failure;
    private boolean conflictFirst = true;
    private int editedLimit;
    private int concurrentLimit;
    private int editedPlots;
    private int nextSaveTick;
    private AtelierScreen chat;
    private ConnectionScreen settings;
    private Screen background;
    private ScreenRectangle bounds;
    private MouseButtonEvent limitTarget;
    private MouseButtonEvent plotsTarget;
    private MouseButtonEvent applyTarget;
    private MouseButtonEvent resetTarget;
    private final Set<String> numericSignals = new HashSet<>();
    private ScratchPopupPeer numericEditor;
    private ScratchPopupPeer numericWriter;

    public SaveOrderProbe(Consumer<String> capture) {
        this.capture = capture;
    }

    public boolean tick(Minecraft client) {
        if (step == Step.DONE) {
            return true;
        }
        try {
            require(step == Step.START || System.nanoTime() < deadline, "Save-order probe stalled");
            advance(client);
            return step == Step.DONE;
        } catch (RuntimeException | AssertionError cause) {
            if (cause == failure) {
                throw failure;
            }
            if (step.ordinal() >= Step.DETACH.ordinal()) {
                if (failure != null) {
                    failure.addSuppressed(cause);
                    throw new AssertionError("Save-order replay and settings restoration failed", failure);
                }
                throw cause;
            }
            failure = new AssertionError(order() + " at " + step, cause);
            go(Step.DETACH);
            return false;
        }
    }

    private void advance(Minecraft client) {
        if (step.ordinal() < Step.DETACH.ordinal() && cross != null && cross.wireProblem != null) {
            throw new AssertionError(cross.wireProblem);
        }
        switch (step) {
            case START -> {
                server = client.getSingleplayerServer();
                require(server != null && client.player != null && client.player.isCreative()
                        && client.level != null && AtelierClient.workLevel() == client.level,
                        "Expected a fresh integrated creative world with its local owner");
                require(client.gui.screen() == null && !client.gui.hud.isHidden()
                        && !AtelierClient.session().workspace().hasPassive(), "Expected an unobstructed game viewport");
                require(ClientPlayNetworking.canSend(AtelierPackets.REQUEST_TYPE), "Atelier networking is not ready");
                clientUntap = observeReplies();
                UUID owner = client.player.getUUID();
                serverTap = server.submit(() -> observeRequests(owner));
                go(Step.TAP);
            }
            case TAP -> {
                if (serverTap.isDone()) {
                    serverTap.join();
                    readSettings();
                    go(Step.BASE);
                }
            }
            case BASE -> {
                if (!ready()) {
                    return;
                }
                before = readResult();
                if (baseline == null) {
                    require(!Values.flag(before.scratch(), "diskReviewRequired", false)
                            && !Values.flag(before.scratch(), "sizeReviewRequired", false),
                            "The fresh world needs usable scratch storage and quota settings");
                    baseline = before;
                }
                int prior = limit(before.selection());
                editedLimit = prior == 256 ? prior - 1 : prior + 1;
                concurrentLimit = prior == 0 ? 2 : prior == 256 ? 254 : prior - 1;
                desiredScratch = limits(before.scratch()).deepCopy();
                int plots = perPlayer(desiredScratch);
                editedPlots = plots == 20 ? plots - 1 : plots + 1;
                desiredScratch.addProperty("perPlayer", editedPlots);
                var session = AtelierClient.session();
                chat = new AtelierScreen(session, session.anchors());
                client.gui.setScreen(chat);
                settings = new ConnectionScreen(chat, session);
                chat.open(settings);
                go(Step.SELECTION_PAGE);
                settle();
            }
            case SELECTION_PAGE -> {
                if (settled()) {
                    openAdvanced(client, SELECTION);
                    go(Step.EDIT_SELECTION);
                }
            }
            case EDIT_SELECTION -> {
                if (active(LIMIT) && server.getTickCount() >= nextSaveTick) {
                    int prior = limit(before.selection());
                    choose(client, LIMIT, prior, editedLimit);
                    limitTarget = at(button(LIMIT));
                    selection = saveLimit(before.selection(), concurrentLimit);
                    go(Step.CONCURRENT);
                }
            }
            case CONCURRENT -> {
                if (!selection.isDone()) {
                    return;
                }
                checkSelection(selection.join(), concurrentLimit, revision(before.selection()) + 1);
                armed = cross = new Cross();
                click(client, SCRATCH);
                go(Step.SCRATCH_PAGE);
            }
            case SCRATCH_PAGE -> {
                if (active(ADVANCED)) {
                    click(client, ADVANCED);
                    go(Step.EDIT_SCRATCH);
                }
            }
            case EDIT_SCRATCH -> {
                if (!active(PLOTS)) {
                    return;
                }
                choose(client, PLOTS, perPlayer(limits(before.scratch())), editedPlots);
                plotsTarget = at(button(PLOTS));
                applyTarget = at(button(APPLY));
                resetTarget = at(button(RESET));
                bounds = settings.frameBounds();
                if (conflictFirst) {
                    click(client, "screen.atelier.close");
                    require(client.gui.screen() instanceof SettingsPrompt && settings.present(),
                            "Closing with both drafts did not open the unsaved settings dialog");
                    cross.selection.submitted = true;
                    cross.scratch.submitted = true;
                    click(client, client.gui.screen(), Component.translatable("atelier.settings.save"));
                    checkForeground(client);
                    go(Step.PENDING);
                    // The dismissing prompt still covers part of the editor until its exit animation ends.
                    settle();
                } else {
                    openAdvanced(client, SELECTION);
                    checkRow(client, LIMIT, editedLimit);
                    cross.selection.submitted = true;
                    click(client, APPLY);
                    checkPending(client, false);
                    go(Step.SELECTION_ONLY);
                }
            }
            case SELECTION_ONLY -> {
                if (cross.selection.packet == null) {
                    return;
                }
                require(cross.scratch.write == null && cross.scratch.packet == null,
                        "Selection Apply also sent the staged scratch quota");
                openAdvanced(client, SCRATCH);
                choose(client, PLOTS, editedPlots, editedPlots);
                cross.scratch.submitted = true;
                click(client, APPLY);
                go(Step.PENDING);
                settle();
            }
            case PENDING -> {
                if (!settled()) {
                    return;
                }
                checkPending(client, true);
                openAdvanced(client, SELECTION);
                checkPending(client, false);
                if (!conflictFirst) {
                    openAdvanced(client, SCRATCH);
                    checkPending(client, true);
                }
                blur(client);
                go(Step.HELD);
            }
            case HELD -> {
                checkBackground(client);
                if (cross.selection.packet == null || cross.scratch.packet == null) {
                    return;
                }
                require(!active(conflictFirst ? LIMIT : PLOTS) && !active(APPLY) && !active(RESET),
                        "Held receipts unlocked the current category or its actions");
                checkSelectionWrite(cross.selection.write, revision(before.selection()));
                require(saveArgs(desiredScratch.deepCopy(), before.scratch())
                        .equals(writeArguments(cross.scratch.write)),
                        "The UI did not send its original scratch revision and edited quota");
                require("revision_conflict".equals(Values.text(reply(cross.selection.packet), "code", "")),
                        "Selection did not return a real revision conflict");
                checkScratch(reply(cross.scratch.packet), desiredScratch, revision(before.scratch()) + 1);
                checkNoReview();
                release(conflictFirst);
                checkBackground(client);
                go(Step.FIRST);
            }
            case FIRST -> {
                checkBackground(client);
                if (!active(conflictFirst ? LIMIT : PLOTS)) {
                    return;
                }
                if (conflictFirst) {
                    checkReview();
                } else {
                    checkNoReview();
                }
                var first = conflictFirst ? cross.selection : cross.scratch;
                var second = conflictFirst ? cross.scratch : cross.selection;
                require(first.deliver == null && second.deliver != null, "The second receipt was not still held");
                refocus(client);
                int value = conflictFirst ? editedLimit : editedPlots;
                choose(client, conflictFirst ? LIMIT : PLOTS, value, value);
                openAdvanced(client, conflictFirst ? SCRATCH : SELECTION);
                checkPending(client, conflictFirst);
                if (!conflictFirst) {
                    blur(client);
                }
                // Finish the global save in front on its originating page, where success could close it.
                release(!conflictFirst);
                go(Step.SECOND);
            }
            case SECOND -> {
                if (conflictFirst) {
                    checkForeground(client);
                } else {
                    checkBackground(client);
                }
                if (!active(conflictFirst ? PLOTS : LIMIT)) {
                    return;
                }
                checkReview();
                if (!conflictFirst) {
                    refocus(client);
                    openAdvanced(client, SCRATCH);
                }
                choose(client, PLOTS, editedPlots, editedPlots);
                click(client, APPLY);
                openAdvanced(client, SELECTION);
                go(Step.CONFLICT_FRAME);
                settle();
            }
            case CONFLICT_FRAME -> {
                if (!settled()) {
                    return;
                }
                checkForeground(client);
                require(active(APPLY) && active(RESET), "Refocusing did not leave a retryable selection draft");
                checkRow(client, LIMIT, editedLimit);
                capture.accept("save-order-" + order() + "-conflict");
                choose(client, LIMIT, editedLimit, editedLimit);
                readSettings();
                nextSaveTick = server.getTickCount() + 4;
                go(Step.VERIFY_CONFLICT);
            }
            case VERIFY_CONFLICT -> {
                if (!ready() || server.getTickCount() < nextSaveTick) {
                    return;
                }
                var current = readResult();
                checkSelection(current.selection(), concurrentLimit, revision(before.selection()) + 1);
                checkScratch(current.scratch(), desiredScratch, revision(before.scratch()) + 1);
                cross.retrying = true;
                click(client, APPLY);
                checkPending(client, false);
                openAdvanced(client, SCRATCH);
                choose(client, PLOTS, editedPlots, editedPlots);
                openAdvanced(client, SELECTION);
                go(Step.RETRY);
            }
            case RETRY -> {
                if (cross.retry == null || !active(LIMIT)) {
                    return;
                }
                checkSelectionWrite(cross.retryWrite, revision(before.selection()) + 1);
                checkSelection(reply(cross.retry), editedLimit, revision(before.selection()) + 2);
                require(!active(RESET), "Retry left an uncommitted draft");
                nextSaveTick = server.getTickCount() + 4;
                go(Step.APPLIED_FRAME);
                settle();
            }
            case APPLIED_FRAME -> {
                if (settled()) {
                    checkForeground(client);
                    require(active(APPLY) && !active(RESET),
                            "Successful retry did not leave the selection page settled");
                    checkRow(client, LIMIT, editedLimit);
                    capture.accept("save-order-" + order() + "-applied");
                    readSettings();
                    go(Step.VERIFY_RETRY);
                }
            }
            case VERIFY_RETRY -> {
                if (ready() && server.getTickCount() >= nextSaveTick) {
                    var current = readResult();
                    checkSelection(current.selection(), editedLimit, revision(before.selection()) + 2);
                    checkScratch(current.scratch(), desiredScratch, revision(before.scratch()) + 1);
                    armed = null;
                    cross = null;
                    closeWindows(client);
                    if (conflictFirst) {
                        conflictFirst = false;
                        readSettings();
                        go(Step.BASE);
                    } else {
                        beginNumeric(true);
                    }
                }
            }
            case NUMERIC -> {
                var previous = numericEditor.phase;
                boolean editorDone = numericEditor.tick(client);
                boolean writerDone = numericWriter.tick(client);
                if (previous == ScratchPopupPeer.Phase.POLL && previous != numericEditor.phase) {
                    capture.accept(numericEditor.sameField
                            ? "save-order-number-conflict"
                            : "save-order-number-unrelated");
                }
                if (editorDone && writerDone) {
                    if (numericEditor.sameField) {
                        beginNumeric(false);
                    } else {
                        go(Step.DETACH);
                    }
                }
            }
            case DETACH -> detach(client);
            case RESTORE_READ -> {
                if (!ready() || server.getTickCount() < nextSaveTick) {
                    return;
                }
                var current = readResult();
                selection = limit(current.selection()) == limit(baseline.selection())
                        ? null
                        : saveLimit(current.selection(), limit(baseline.selection()));
                var originalLimits = limits(baseline.scratch());
                scratch = limits(current.scratch()).equals(originalLimits)
                        ? null
                        : AtelierClient.scratch(saveArgs(originalLimits.deepCopy(), current.scratch()));
                before = current;
                go(Step.RESTORE_WRITE);
            }
            case RESTORE_WRITE -> {
                if (ready()) {
                    if (selection != null) {
                        checkSelection(selection.join(), limit(baseline.selection()), revision(before.selection()) + 1);
                    }
                    if (scratch != null) {
                        checkScratch(scratch.join(), limits(baseline.scratch()), revision(before.scratch()) + 1);
                    }
                    readSettings();
                    go(Step.RESTORE_VERIFY);
                }
            }
            case RESTORE_VERIFY -> {
                if (ready()) {
                    var restored = readResult();
                    require(limit(restored.selection()) == limit(baseline.selection())
                            && limits(restored.scratch()).equals(limits(baseline.scratch())),
                            "The server did not retain its restored settings");
                    finish();
                }
            }
            case DONE -> {
            }
        }
    }

    private void beginNumeric(boolean sameField) {
        numericSignals.clear();
        numericEditor = new ScratchPopupPeer(true, sameField, sameField, numericSignals::add, numericSignals::contains);
        numericWriter = new ScratchPopupPeer(false, sameField, sameField, numericSignals::add,
                numericSignals::contains);
        go(Step.NUMERIC);
    }

    public static final class ScratchPopupPeer {
        private static final String OPEN = "scratch-popup-open";
        private static final String WRITTEN = "scratch-popup-written";
        private static final String RESTORED = "scratch-popup-restored";
        private static final String DONE = "gui.done";
        private static final Component CONFLICT = Component.translatable("atelier.settings.number_conflict");

        private enum Phase {
            START,
            READ,
            CATEGORY,
            ADVANCED,
            OPEN_NUMBER,
            POLL,
            CHECK_BLOCKED,
            REOPEN,
            CONFIRM,
            APPLY,
            VERIFY,
            CLOSE,
            WAIT_VIEWPORT,
            WRITE,
            WAIT_RESTORE,
            VERIFY_RESTORE,
            DONE
        }

        private final boolean editor;
        private final boolean sameField;
        private final boolean stagePlots;
        private final Consumer<String> signal;
        private final Predicate<String> reached;
        private Phase phase = Phase.START;
        private long deadline;
        private CompletableFuture<JsonObject> pending;
        private JsonObject baseline;
        private ConnectionScreen settings;
        private ScratchNumber popup;
        private Panel.Action confirm;
        private Panel.Action reset;
        private long readableAt;

        public ScratchPopupPeer(boolean editor, Consumer<String> signal, Predicate<String> reached) {
            this(editor, true, false, signal, reached);
        }

        private ScratchPopupPeer(boolean editor, boolean sameField, boolean stagePlots, Consumer<String> signal,
                Predicate<String> reached) {
            this.editor = editor;
            this.sameField = sameField;
            this.stagePlots = stagePlots;
            this.signal = signal;
            this.reached = reached;
        }

        public boolean tick(Minecraft client) {
            if (phase != Phase.DONE) {
                require(deadline == 0 || System.nanoTime() < deadline,
                        "Scratch popup " + (editor ? "editor" : "writer") + " stalled at " + phase);
                if (editor) {
                    if (client.gui.screen() instanceof GuideScreen guide && (phase == Phase.START
                            || phase == Phase.READ || phase == Phase.WAIT_VIEWPORT)) {
                        guide.onClose();
                        return false;
                    }
                    if (client.gui.screen() instanceof Window page && page.guiding()) {
                        require(page.keyPressed(key(InputConstants.KEY_ESCAPE)) && !page.guiding()
                                && client.gui.screen() == page, "Settings guide did not release the foreground page");
                        return false;
                    }
                    edit(client);
                } else {
                    write();
                }
            }
            return phase == Phase.DONE;
        }

        private void edit(Minecraft client) {
            switch (phase) {
                case START -> {
                    require(client.gui.screen() == null,
                            "Expected an unobstructed scratch settings viewport, got " + client.gui.screen());
                    read(Phase.READ);
                }
                case READ -> {
                    if (pending.isDone()) {
                        rememberBaseline();
                        settings = new ConnectionScreen(null, AtelierClient.session());
                        client.gui.setScreen(settings);
                        go(Phase.CATEGORY);
                    }
                }
                case CATEGORY -> {
                    if (exposed(settings)) {
                        click(client, settings, Component.translatable(SCRATCH));
                        go(Phase.ADVANCED);
                    }
                }
                case ADVANCED -> {
                    var advanced = button(settings, Component.translatable(ADVANCED));
                    if (advanced == null || !advanced.active) {
                        return;
                    }
                    click(client, settings, Component.translatable(ADVANCED));
                    if (stagePlots) {
                        reveal(PLOTS);
                        click(client, settings, Component.translatable(PLOTS));
                        click(client, settings, Component.literal(Integer.toString(nextPlots())));
                    }
                    go(Phase.OPEN_NUMBER);
                }
                case OPEN_NUMBER -> {
                    if (exposed(settings)) {
                        openNumber(client, lifetime(), sameField ? lifetime() : nextLifetime());
                        signal.accept(OPEN);
                        go(Phase.POLL);
                    }
                }
                case POLL -> {
                    if (!reached.test(WRITTEN) || !exposed(popup)) {
                        return;
                    }
                    if (!sameField) {
                        var plots = button(settings, Component.translatable(PLOTS));
                        if (plots == null || !Integer.toString(nextPlots()).equals(plots.visibleValue(client.font))) {
                            return;
                        }
                    } else if (!CONFLICT.equals(popup.feedback())) {
                        return;
                    }
                    if (readableAt == 0) {
                        readableAt = System.nanoTime() + SETTLE;
                        return;
                    }
                    if (System.nanoTime() < readableAt) {
                        return;
                    }
                    require(confirm.visible && popup.children().contains(confirm),
                            "Remote write removed the numeric confirmation");
                    if (!sameField) {
                        require(confirm.active, "Unrelated settings changes blocked numeric confirmation");
                        go(Phase.CONFIRM);
                    } else {
                        require(!confirm.active, "Stale numeric confirmation remained clickable");
                        var click = at(confirm);
                        popup.mouseClicked(click, false);
                        popup.mouseReleased(click);
                        popup.setFocused(numberField());
                        require(popup.keyPressed(key(InputConstants.KEY_RETURN)) && client.gui.screen() == popup
                                && CONFLICT.equals(popup.feedback()),
                                "Click or Enter confirmed a stale numeric value");
                        read(Phase.CHECK_BLOCKED);
                    }
                }
                case CHECK_BLOCKED -> {
                    if (pending.isDone()) {
                        checkScratch(pending.join(), remoteLimits(), revision(baseline) + 1);
                        click(client, popup, Component.translatable("gui.cancel"));
                        go(Phase.REOPEN);
                    }
                }
                case REOPEN -> {
                    if (exposed(settings)) {
                        if (stagePlots) {
                            var plots = button(settings, Component.translatable(PLOTS));
                            require(plots != null
                                    && Integer.toString(nextPlots()).equals(plots.visibleValue(client.font)),
                                    "Closing the conflicted popup lost the already staged quota");
                        }
                        openNumber(client, nextLifetime(), lifetime());
                        go(Phase.CONFIRM);
                    }
                }
                case CONFIRM -> {
                    if (exposed(popup)) {
                        click(client, popup, Component.translatable(DONE));
                        require(client.gui.screen() == settings, "Numeric confirmation did not return to settings");
                        go(Phase.APPLY);
                    }
                }
                case APPLY -> {
                    if (exposed(settings)) {
                        var apply = button(settings, Component.translatable(APPLY));
                        reset = button(settings, Component.translatable(RESET));
                        require(apply != null && reset != null && reset.active,
                                "Confirming the numeric change did not stage the draft");
                        click(client, settings, Component.translatable(APPLY));
                        require(!footerAt(apply).active, "Numeric Apply ignored the staged scratch settings");
                        go(Phase.VERIFY);
                    }
                }
                case VERIFY -> {
                    var plots = button(settings, Component.translatable(PLOTS));
                    if (exposed(settings) && plots != null && plots.active && !footerAt(reset).active) {
                        read(Phase.CLOSE);
                    }
                }
                case CLOSE -> {
                    if (pending.isDone()) {
                        checkScratch(pending.join(), finalLimits(), revision(baseline) + 2);
                        click(client, settings, Component.translatable("screen.atelier.close"));
                        require(client.gui.screen() == null, "Scratch settings did not close after confirmation");
                        go(Phase.WAIT_VIEWPORT);
                    }
                }
                case WAIT_VIEWPORT -> {
                    if (AtelierClient.session().workspace().exit() == null) {
                        signal.accept(RESTORED);
                        go(Phase.DONE);
                    }
                }
                default -> throw new AssertionError("Unexpected scratch editor phase " + phase);
            }
        }

        private void write() {
            switch (phase) {
                case START -> {
                    if (reached.test(OPEN)) {
                        read(Phase.READ);
                    } else if (deadline == 0) {
                        go(Phase.START);
                    }
                }
                case READ -> {
                    if (pending.isDone()) {
                        rememberBaseline();
                        pending = AtelierClient.scratch(saveArgs(remoteLimits(), baseline));
                        go(Phase.WRITE);
                    }
                }
                case WRITE -> {
                    if (pending.isDone()) {
                        checkScratch(pending.join(), remoteLimits(), revision(baseline) + 1);
                        signal.accept(WRITTEN);
                        go(Phase.WAIT_RESTORE);
                    }
                }
                case WAIT_RESTORE -> {
                    if (reached.test(RESTORED)) {
                        read(Phase.VERIFY_RESTORE);
                    }
                }
                case VERIFY_RESTORE -> {
                    if (pending.isDone()) {
                        checkScratch(pending.join(), finalLimits(), revision(baseline) + 2);
                        go(Phase.DONE);
                    }
                }
                default -> throw new AssertionError("Unexpected scratch writer phase " + phase);
            }
        }

        private void read(Phase next) {
            var query = new JsonObject();
            query.addProperty("op", "get");
            pending = AtelierClient.scratch(query);
            go(next);
        }

        private void rememberBaseline() {
            baseline = pending.join();
            require(Values.flag(baseline, "allowed", false) && baseline.has("revision") && baseline.has("limits"),
                    "An administrator could not read scratch settings: " + baseline);
        }

        private int lifetime() {
            return limits(baseline).get("lifetimeMinutes").getAsInt();
        }

        private int nextLifetime() {
            return lifetime() == Integer.MAX_VALUE ? lifetime() - 1 : lifetime() + 1;
        }

        private int nextPlots() {
            int plots = perPlayer(limits(baseline));
            return plots == 20 ? 19 : plots + 1;
        }

        private JsonObject remoteLimits() {
            var expected = limits(baseline).deepCopy();
            expected.addProperty(sameField ? "lifetimeMinutes" : "perPlayer", sameField ? nextLifetime() : nextPlots());
            return expected;
        }

        private JsonObject finalLimits() {
            var expected = remoteLimits();
            expected.addProperty("lifetimeMinutes", sameField ? lifetime() : nextLifetime());
            if (stagePlots) {
                expected.addProperty("perPlayer", nextPlots());
            }
            return expected;
        }

        private void openNumber(Minecraft client, int expected, int entered) {
            reveal(LIFETIME);
            click(client, settings, Component.translatable(LIFETIME));
            require(client.gui.screen() instanceof ScratchNumber, "The lifetime control did not open a numeric editor");
            popup = (ScratchNumber) client.gui.screen();
            var input = numberField();
            require(Integer.toString(expected).equals(input.getValue()), "Wrong numeric popup baseline");
            input.setValue(Integer.toString(entered));
            // Track this exact button through the asynchronous refresh, including its disabled state.
            confirm = button(popup, Component.translatable(DONE));
            require(confirm != null && confirm.active, "An in-range lifetime was not confirmable");
        }

        private Panel.Field numberField() {
            return popup.children().stream().filter(Panel.Field.class::isInstance).map(Panel.Field.class::cast)
                    .findFirst().orElseThrow(() -> new AssertionError("Missing numeric field"));
        }

        private Panel.Action footerAt(Panel.Action original) {
            // A settings write rebuilds the footer; check the same visible hit target, even when disabled.
            for (var widget : settings.children()) {
                if (widget instanceof Panel.Action action && action.visible && action.getX() == original.getX()
                        && action.getY() == original.getY() && action.getWidth() == original.getWidth()
                        && action.getHeight() == original.getHeight()) {
                    return action;
                }
            }
            throw new AssertionError("Missing settings action at " + original.getMessage().getString());
        }

        private void reveal(String key) {
            var label = Component.translatable(key);
            var point = at(button(settings, Component.translatable(APPLY)));
            for (int i = 0; i < 24 && button(settings, label) == null; i++) {
                require(settings.mouseScrolled(point.x(), point.y(), 0, -1), "Could not scroll to " + key);
            }
        }

        private static KeyEvent key(int scan) {
            return new KeyEvent(scan, SDLKeyboard.SDL_GetKeyFromScancode(scan, (short) 0, true), 0);
        }

        private static boolean exposed(Window window) {
            return window.exposed() && AtelierClient.session().workspace().exit() == null;
        }

        private void go(Phase next) {
            phase = next;
            deadline = System.nanoTime() + TIMEOUT;
        }
    }

    private void checkSelectionWrite(AtelierPackets.Request write, int expectedRevision) {
        var expected = new JsonObject();
        expected.addProperty("op", "save");
        expected.addProperty("revision", expectedRevision);
        expected.addProperty("selectionLimit", editedLimit);
        require(expected.equals(writeArguments(write)),
                "Selection did not send the edited limit against revision " + expectedRevision);
    }

    private void blur(Minecraft client) {
        if (conflictFirst) {
            chat.raise();
            background = chat;
        } else {
            settings.hideForHud();
            background = null;
        }
        checkBackground(client);
    }

    private void checkBackground(Minecraft client) {
        require(client.gui.screen() == background && settings.present(),
                "A pending save or background receipt stole focus or destroyed the settings window");
    }

    private void refocus(Minecraft client) {
        settings.raise();
        checkForeground(client);
    }

    private void checkForeground(Minecraft client) {
        require(client.gui.screen() == settings && settings.present() && settings.frameBounds().equals(bounds),
                "The save did not retain the same settings window and bounds in the foreground");
    }

    private void checkReview() {
        require(cross.review != null, "Selection unlocked without receiving its authoritative review");
        checkSelection(reply(cross.review), concurrentLimit, revision(before.selection()) + 1);
    }

    private void checkNoReview() {
        require(cross.reviewId == 0 && cross.review == null,
                "Selection review started before its held conflict was delivered");
    }

    private void release(boolean conflict) {
        if (conflict) {
            cross.reviewing = true;
            cross.selection.release();
        } else {
            cross.scratch.release();
        }
    }

    private void openAdvanced(Minecraft client, String tab) {
        click(client, tab);
        var point = at(button(APPLY));
        for (int i = 0; i < 24 && button(ADVANCED) == null; i++) {
            require(settings.mouseScrolled(point.x(), point.y(), 0, -1), "Could not scroll the category: " + tab);
        }
        click(client, ADVANCED);
    }

    private void choose(Minecraft client, String key, int current, int next) {
        checkRow(client, key, current);
        click(client, key);
        require(settings.menuOpen(), "Settings dropdown did not accept input: " + key);
        var label = Component.literal(Integer.toString(next));
        if (button(settings, label) == null) {
            var selected = button(settings, Component.literal(Integer.toString(current)));
            require(selected != null, "Selected setting is not visible: " + key);
            var point = at(selected);
            require(settings.mouseScrolled(point.x(), point.y(), 0, Integer.compare(current, next)),
                    "Could not scroll the settings dropdown: " + key);
        }
        click(client, settings, label);
        require(!settings.menuOpen(), "Settings dropdown did not commit its choice: " + key);
        checkRow(client, key, next);
    }

    private void click(Minecraft client, String key) {
        click(client, settings, Component.translatable(key));
    }

    private static void click(Minecraft client, Screen screen, Component label) {
        require(client.gui.screen() == screen, "Wrong screen in the foreground for " + label.getString());
        var control = button(screen, label);
        require(control != null && control.active, "Missing active control " + label.getString());
        var event = at(control);
        require(screen.mouseClicked(event, false), "Ignored click for " + label.getString());
        screen.mouseReleased(event);
    }

    private static MouseButtonEvent at(Panel.Action control) {
        return new MouseButtonEvent(control.getX() + control.getWidth() / 2.0,
                control.getY() + control.getHeight() / 2.0, LEFT);
    }

    private static Panel.Action button(Screen screen, Component label) {
        for (var child : screen.children()) {
            if (child instanceof Panel.Action action && action.visible && action.getMessage().equals(label)) {
                return action;
            }
        }
        return null;
    }

    private Panel.Action button(String key) {
        return button(settings, Component.translatable(key));
    }

    private boolean active(String key) {
        var control = button(key);
        return control != null && control.active;
    }

    private void checkRow(Minecraft client, String key, int value) {
        var control = button(key);
        if (control == null || !control.active || !Integer.toString(value).equals(control.visibleValue(client.font))) {
            throw new AssertionError(
                    "Expected an editable " + key + " with value " + value + ", got " + describe(client, control));
        }
    }

    private static String describe(Minecraft client, Panel.Action control) {
        return control == null
                ? "missing"
                : control.visibleValue(client.font) + (control.active ? " editable" : " disabled");
    }

    private void checkPending(Minecraft client, boolean areas) {
        checkForeground(client);
        checkBlocked(client, areas ? PLOTS : LIMIT, areas ? plotsTarget : limitTarget,
                Integer.toString(areas ? editedPlots : editedLimit));
        checkBlocked(client, APPLY, applyTarget, null);
        checkBlocked(client, RESET, resetTarget, null);
    }

    private void checkBlocked(Minecraft client, String key, MouseButtonEvent previous, String value) {
        var control = button(key);
        if (control != null && (control.active || value != null && !value.equals(control.visibleValue(client.font)))) {
            throw new AssertionError("Expected a blocked " + key + (value == null ? "" : " with value " + value)
                    + ", got " + describe(client, control));
        }
        // A pending control need not be exposed as a visible child. Try its last visible hit target anyway.
        var event = control == null ? previous : at(control);
        settings.mouseClicked(event, false);
        settings.mouseReleased(event);
        require(client.gui.screen() == settings && !settings.menuOpen() && !active(key),
                "Pending control responded to a real click: " + key);
    }

    @SuppressWarnings("unchecked")
    private Runnable observeRequests(UUID playerId) {
        var players = server.getPlayerList();
        var owner = players.getPlayer(playerId);
        require(players.getPlayers().size() == 1 && owner != null && !owner.hasDisconnected()
                && server.isSingleplayerOwner(new NameAndId(owner.getGameProfile()))
                && owner.gameMode.getGameModeForPlayer() == GameType.CREATIVE,
                "Expected exactly one connected creative player, the integrated server owner");
        var connection = owner.connection;
        var type = AtelierPackets.REQUEST_TYPE;
        var original = (ServerPlayNetworking.PlayPayloadHandler<AtelierPackets.Request>) ServerPlayNetworking
                .unregisterReceiver(connection, type.id());
        require(original != null, "Missing Atelier request receiver");
        ServerPlayNetworking.registerReceiver(connection, type, (packet, context) -> {
            var active = armed;
            if (active != null) {
                var group = switch (packet.tool()) {
                    case "management" -> active.selection;
                    case "scratch_settings" -> active.scratch;
                    default -> null;
                };
                if (group != null) {
                    String op = Values.text(payload(packet.arguments()), "op", "");
                    if ("save".equals(op)) {
                        if (active.retrying && group == active.selection && active.retryWrite == null) {
                            active.retryWrite = packet;
                        } else if (!active.retrying && group.submitted && group.write == null) {
                            group.write = packet;
                        } else {
                            active.wireProblem = "Unexpected " + packet.tool() + " save on the wire";
                        }
                    } else if (group == active.selection && group.write != null && active.reviewId == 0
                            && "get".equals(op) && packet.id() > group.write.id()) {
                        if (!active.reviewing) {
                            active.wireProblem = "Selection requested a review before its conflict was delivered";
                        }
                        active.reviewId = packet.id();
                    }
                }
            }
            original.receive(packet, context);
        });
        return () -> {
            ServerPlayNetworking.unregisterReceiver(connection, type.id());
            ServerPlayNetworking.registerReceiver(connection, type, original);
        };
    }

    @SuppressWarnings("unchecked")
    private Runnable observeReplies() {
        var type = AtelierPackets.REPLY_TYPE;
        var original = (ClientPlayNetworking.PlayPayloadHandler<AtelierPackets.Reply>) ClientPlayNetworking
                .unregisterReceiver(type.id());
        require(original != null, "Missing Atelier reply receiver");
        ClientPlayNetworking.registerReceiver(type, (packet, context) -> {
            var active = armed;
            if (active != null && !AtelierPackets.WORKING.equals(packet.json())) {
                var selectionWrite = active.selection.write;
                var scratchWrite = active.scratch.write;
                var group = selectionWrite != null && packet.id() == selectionWrite.id()
                        ? active.selection
                        : scratchWrite != null && packet.id() == scratchWrite.id() ? active.scratch : null;
                if (group != null) {
                    if (group.packet == null && !packet.fragmented()) {
                        // Retain the real payload and its context; resume the original receiver unchanged.
                        group.packet = packet;
                        group.deliver = () -> original.receive(packet, context);
                        return;
                    }
                    active.wireProblem = "Unexpected duplicate or fragmented settings receipt";
                }
                var retry = active.retryWrite;
                if (packet.id() == active.reviewId) {
                    active.review = packet;
                } else if (retry != null && packet.id() == retry.id()) {
                    active.retry = packet;
                }
            }
            original.receive(packet, context);
        });
        return () -> {
            ClientPlayNetworking.unregisterReceiver(type.id());
            ClientPlayNetworking.registerReceiver(type, original);
        };
    }

    private void closeWindows(Minecraft client) {
        if (chat != null) {
            var front = client.gui.screen();
            if (front == settings || front == chat) {
                client.gui.setScreen(null);
            } else if (chat.present()) {
                chat.discard();
                if (front instanceof SettingsPrompt) {
                    client.gui.setScreen(null);
                }
            }
        }
        chat = null;
        settings = null;
        background = null;
    }

    private void detach(Minecraft client) {
        armed = null;
        closeWindows(client);
        if (numericEditor != null && numericEditor.settings != null && numericEditor.settings.present()) {
            client.gui.setScreen(null);
        }
        if (clientUntap != null) {
            clientUntap.run();
            clientUntap = null;
        }
        if (cross != null) {
            cross.selection.release();
            cross.scratch.release();
            cross = null;
        }
        if (serverTap != null && !serverTap.isDone()) {
            return;
        }
        if (detached == null && serverTap != null && !serverTap.isCompletedExceptionally()) {
            detached = server.submit(serverTap.join());
        }
        if (detached != null && !detached.isDone()) {
            return;
        }
        if (detached != null) {
            detached.join();
        }
        if (baseline == null) {
            finish();
        } else {
            readSettings();
            nextSaveTick = server.getTickCount() + 4;
            go(Step.RESTORE_READ);
        }
    }

    private void finish() {
        if (failure != null) {
            step = Step.DONE;
            throw failure;
        }
        go(Step.DONE);
    }

    private void readSettings() {
        var query = new JsonObject();
        query.addProperty("op", "get");
        selection = AtelierClient.management(query);
        scratch = AtelierClient.scratch(query);
    }

    private boolean ready() {
        return (selection == null || selection.isDone()) && (scratch == null || scratch.isDone());
    }

    private Settings readResult() {
        var result = new Settings(selection.join(), scratch.join());
        require(Values.flag(result.selection(), "allowed", false) && result.selection().has("selectionLimit")
                && result.selection().has("revision") && Values.flag(result.scratch(), "allowed", false)
                && result.scratch().has("limits") && result.scratch().has("revision"),
                "The connected owner could not read usable server settings");
        return result;
    }

    private static CompletableFuture<JsonObject> saveLimit(JsonObject current, int limit) {
        var data = new JsonObject();
        data.addProperty("selectionLimit", limit);
        return AtelierClient.management(saveArgs(data, current));
    }

    private static JsonObject saveArgs(JsonObject data, JsonObject current) {
        data.addProperty("op", "save");
        data.add("revision", current.get("revision"));
        return data;
    }

    private static JsonObject payload(String json) {
        return JsonParser.parseString(json).getAsJsonObject();
    }

    private static JsonObject writeArguments(AtelierPackets.Request write) {
        var args = payload(write.arguments());
        // The transport can attach access metadata to any tool request.
        args.remove("accessGeneration");
        return args;
    }

    private static JsonObject reply(AtelierPackets.Reply packet) {
        require(!packet.fragmented(), "Unexpected fragmented settings receipt");
        return payload(packet.json());
    }

    private static int revision(JsonObject data) {
        return data.get("revision").getAsInt();
    }

    private static int limit(JsonObject data) {
        return data.get("selectionLimit").getAsInt();
    }

    private static JsonObject limits(JsonObject data) {
        return data.getAsJsonObject("limits");
    }

    private static int perPlayer(JsonObject data) {
        return data.get("perPlayer").getAsInt();
    }

    private static void checkSelection(JsonObject actual, int expectedLimit, int expectedRevision) {
        if (!Values.flag(actual, "allowed", false) || !actual.has("selectionLimit") || !actual.has("revision")
                || limit(actual) != expectedLimit || revision(actual) != expectedRevision) {
            throw new AssertionError("Unexpected authoritative selection settings: " + actual);
        }
    }

    private static void checkScratch(JsonObject actual, JsonObject expectedLimits, int expectedRevision) {
        if (!Values.flag(actual, "allowed", false) || !actual.has("revision")
                || !expectedLimits.equals(limits(actual)) || revision(actual) != expectedRevision) {
            throw new AssertionError("Unexpected authoritative scratch settings: " + actual);
        }
    }

    private String order() {
        return conflictFirst ? "conflict-first" : "success-first";
    }

    private void go(Step next) {
        step = next;
        deadline = System.nanoTime() + TIMEOUT;
    }

    private void settle() {
        settledAt = System.nanoTime() + SETTLE;
    }

    private boolean settled() {
        return System.nanoTime() >= settledAt;
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
