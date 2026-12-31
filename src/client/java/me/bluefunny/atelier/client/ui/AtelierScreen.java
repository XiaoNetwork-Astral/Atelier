package me.bluefunny.atelier.client.ui;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.function.Consumer;

import com.mojang.blaze3d.platform.InputConstants;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;

import me.bluefunny.atelier.client.Anchors;
import me.bluefunny.atelier.client.AtelierSession;
import me.bluefunny.atelier.client.AtelierSession.PersistenceStatus;
import me.bluefunny.atelier.client.AtelierSession.RewindCheck;
import me.bluefunny.atelier.client.AtelierSession.RewindScope;
import me.bluefunny.atelier.client.Team;
import me.bluefunny.atelier.protocol.ConversationStore.PersistenceReceipt;

public final class AtelierScreen extends Window {
    public record Line(String author, String text, String status, boolean player, int region, int worker,
            boolean event, Component styled, boolean delivered, String turn, PersistenceReceipt persistence) {
        public Line(String author, String text, String status, boolean player, int region, int worker, boolean event,
                Component styled, boolean delivered) {
            this(author, text, status, player, region, worker, event, styled, delivered, "", null);
        }

        public String statusText() {
            return player && !status.isEmpty() ? Component.translatable(status).getString() : status;
        }

        public Line completed(String id) {
            return new Line(author, text, status, player, region, worker, event, styled, delivered, id, persistence);
        }

        public Line(String author, String text, String status, boolean player, int region, int worker, boolean event,
                Component styled) {
            this(author, text, status, player, region, worker, event, styled, status.isEmpty());
        }

        public Line(String author, String text, String status, boolean player, int region, int worker, boolean event) {
            this(author, text, status, player, region, worker, event, null);
        }

        public Line(String author, Component body) {
            this(author, body.getString(), "", false, 0, 0, false, body);
        }

        public Line(String author, String text, String status, boolean player) {
            this(author, text, status, player, 0, 0, false);
        }

        public Line(String author, String text, String status) {
            this(author, text, status, false);
        }
    }

    private record Row(FormattedCharSequence text, int color, Line event, int bubbleWidth) {
        Row(FormattedCharSequence text, int color) {
            this(text, color, null, 0);
        }

        boolean player() {
            return bubbleWidth > 0;
        }
    }

    private static final int HISTORY = Panel.HEADER + 10;
    private static final int BAR_GAP = 8;
    private static final int CHOICE_STRIP = 11;
    private static final int CURRENT_CHOICE = 0xffffbf61;
    private static final int OTHER_CHOICE = 0xff82bfe5;
    private static final Component CHOOSE_HERE = Component.translatable("atelier.choice.current");
    private static final Component CHOOSE_ELSEWHERE = Component.translatable("atelier.choice.other");
    private static final Component WAITING_SEND = Component.translatable("atelier.waiting_send");
    private static final Component SEND_NOW = Component.translatable("atelier.send_now");
    private static final Component SEND_UNAVAILABLE = Component.translatable("atelier.send_now.unavailable");
    private Panel.Action managerShortcut;
    private final TaskScreen taskView = new TaskScreen();
    private boolean showTasks;
    private final AtelierSession root;
    private AtelierSession session;
    private Team.Agent worker;
    private Team.Question prompt;
    private boolean showLeft;
    private boolean showRight;
    private boolean collapsed;
    private boolean review;
    private int fromRail;
    private int fromTree;
    private long slide;
    private int rail;
    private int tree;
    private int leftStart;
    private int treeStart;
    private int bookRevision;
    private int teamRevision;
    private int footer;
    private final Map<Object, Integer> offsets = new WeakHashMap<>();
    private Line rewindLine;
    private RewindCheck workRewind;
    private int rewindQuery;
    private int conflicts;
    private boolean restoring;
    private final Map<Integer, Line> playerRows = new HashMap<>();
    private final Map<Integer, Line> rewindHits = new HashMap<>();

    private void rewindPrompt(int x, int bottom, int w) {
        boolean conflict = conflicts != 0;
        var chosen = rewindLine;
        var check = workRewind;
        var scope = check == null ? RewindScope.UNAVAILABLE : check.scope();
        boolean canRestore = scope != RewindScope.UNAVAILABLE;
        var options = session.workOnly(rewindLine)
                ? (conflict ? List.of("cancel") : List.of("work", "cancel"))
                : conflict ? List.of("cancel", "chat_only") : List.of("chat", "work", "both", "cancel");
        int row = Panel.STEP;
        footer = (options.size() + 1) * row + 9;
        int y = bottom - footer + Panel.GAP;
        String label = conflicts < 0
                ? "thread"
                : conflict
                        ? "conflict"
                        : restoring
                                ? "pending"
                                : check == null
                                        ? "checking"
                                        : session.workOnly(rewindLine) && !canRestore
                                                ? "unavailable"
                                                : scope == RewindScope.WORK && session.design().hasDraft()
                                                        ? "keep"
                                                        : "title";
        addRenderableWidget(Panel.action(Component.translatable("atelier.rewind." + label, conflicts), b -> {
        }).aligned().bounds(x, y, w, Panel.CONTROL)).active = false;

        for (String option : options) {
            y += row;
            var target = session;
            boolean work = option.equals("work") || option.equals("both");
            String key = work && scope == RewindScope.DRAFT ? "draft_" + option : option;
            addRenderableWidget(Panel.action(Component.translatable("atelier.rewind." + key), b -> {
                if (option.equals("cancel")) {
                    dismissRewindPrompt();
                    rebuildWidgets();
                    return;
                }

                restoring = true;
                rebuildWidgets();
                target.rewind(chosen, !option.equals("work"), work ? check : null)
                        .whenComplete((count, error) -> {
                            if (target != session || chosen != rewindLine) {
                                return;
                            }

                            restoring = false;
                            if (error != null && work && scope == RewindScope.DRAFT) {
                                checkRewindPrompt(target, chosen);
                                return;
                            }
                            conflicts = error == null ? count : 0;
                            if (conflicts == 0) {
                                dismissRewindPrompt();
                            }

                            footerChange = System.nanoTime();
                            if (minecraft.gui.screen() == this) {
                                rebuildWidgets();
                            }
                        });
            }).aligned().tonal().bounds(x, y, w, Panel.CONTROL)).active = !restoring
                    && (!work || canRestore);
        }
    }

    private final Map<Integer, Line> hits = new HashMap<>();
    private final Map<Integer, Line> messageRows = new HashMap<>();
    private int firstVisible;
    private int visibleMessages;
    private long copiedUntil;
    private int copiedX;
    private int copiedY;

    @Override
    protected boolean contextClick(double x, double y) {
        if (getChildAt(x, y).orElse(null) instanceof SessionRow row) {
            ConversationMenu.show(this, this, row.target, x, y);
            return true;
        }
        if (rewindLine != null || !inHistory(x, y)) {
            return false;
        }

        int row = ((int) y - top - HISTORY + 2) / 12;
        if (row >= visibleMessages) {
            return false;
        }
        var line = messageRows.get(firstVisible + row);
        if (line == null
                || line.player() && x < bodyRight() - Panel.INSET - wrappedRows.get(firstVisible + row).bubbleWidth()) {
            return false;
        }

        var options = new ArrayList<Component>();
        options.add(Component.translatable("atelier.conversation.copy"));
        var target = session;
        var book = target.conversations();
        if (worker == null && book.canBranch(target, line)) {
            options.add(Component.translatable("atelier.conversation.branch"));
        }

        popup(x, y, options, index -> {
            if (index == 0) {
                minecraft.keyboardHandler.setClipboard(line.text());
                copiedUntil = System.nanoTime() + 1_300_000_000L;
                copiedX = (int) x;
                copiedY = (int) y;
            } else {
                book.branch(target, line);
            }
        });

        return true;
    }

    private int bodyLeft() {
        return left + rail;
    }

    private int bodyRight() {
        return left + panelWidth - tree;
    }

    private ScreenRectangle detailArea;

    ScreenRectangle detailBounds(int width, int height) {
        if (this.width != width || this.height != height || slide != 0) {
            resize(width, height);
        }
        return detailBounds();
    }

    ScreenRectangle detailBounds() {
        int x = bodyLeft();
        int y = top + Panel.HEADER;
        int w = bodyRight() - x;
        int h = panelHeight - Panel.HEADER;
        if (detailArea == null || detailArea.left() != x || detailArea.top() != y
                || detailArea.width() != w || detailArea.height() != h) {
            detailArea = new ScreenRectangle(x, y, w, h);
        }
        return detailArea;
    }

    private Object view() {
        return worker == null ? session : worker;
    }

    void select(AtelierSession target) {
        select(target, false);
    }

    void showResult(AtelierSession target) {
        select(target, true);
    }

    private void select(AtelierSession target, boolean reveal) {
        var book = root.conversations();
        boolean switching = target != session || worker != null;
        if (!switching && target == book.active() && !reveal) {
            return;
        }

        if (switching) {
            refreshContent();
            offsets.put(view(), scroll);
            cancelQueueEdit();
            dismissRewindPrompt();
            restoring = false;
            queueStart = 0;
            session = target;
            worker = null;
            cachedLines = null;
        }
        if (target != book.active()) {
            book.select(target);
        }
        if (switching || reveal) {
            collapsed = false;
            scroll = reveal ? 0 : offsets.getOrDefault(target, 0);
        }
        if (reveal || minecraft != null) {
            rebuildWidgets();
        }
    }

    private void agent(Team.Agent next) {
        if (worker == next) {
            return;
        }
        refreshContent();
        offsets.put(view(), scroll);
        worker = next;
        scroll = offsets.getOrDefault(view(), 0);
        cachedLines = null;
        rebuildWidgets();
    }

    private void details(int id, AtelierSession source) {
        if (source == session && source == root.conversations().active()) {
            SelectionDetails.openLocal(this, anchors, id, source);
        }
    }

    private boolean inHistory(double x, double y) {
        return x >= bodyLeft() + Panel.INSET && x < bodyRight() - Panel.INSET && y >= top + HISTORY - 2
                && y < top + panelHeight - footer - queueHeight();
    }

    Line historyAction(double x, double y) {
        if (!inHistory(x, y)) {
            return null;
        }
        if (rewindLine == null && x >= bodyRight() - 30) {
            var point = rewindHits.get(((int) y - top - HISTORY + 2) / 12);
            if (point != null && session.canRewind(point)) {
                return point;
            }
        }
        return eventAt(y);
    }

    @Override
    protected int afterContent(int left, int y, int height) {
        if (bodyRight() - Panel.INSET + Panel.GAP <= left || activePage() != null) {
            return y;
        }

        int next = y;
        for (int row = 0; row < visibleMessages; row++) {
            int text = top + HISTORY + row * 12;
            if (y + height <= text - 5 || y >= text + 13 + Panel.GAP) {
                continue;
            }
            var line = wrappedRows.get(firstVisible + row);
            if (line.player() || line.event() != null || (line.text() != FormattedCharSequence.EMPTY
                    && bodyLeft() + 23 + font.width(line.text()) + Panel.GAP > left)) {
                next = Math.max(next, text + 13 + Panel.GAP);
            }
        }

        int end = top + panelHeight - footer;
        int queue = queueHeight();
        if (queue > 0 && y + height > end - queue && y < end + Panel.GAP) {
            next = Math.max(next, end + Panel.GAP);
        }

        return next;
    }

    Line eventAt(double y) {
        return hits.get(Math.floorDiv((int) y - top - HISTORY + 2, 12));
    }

    private void dismissRewindPrompt() {
        rewindLine = null;
        workRewind = null;
    }

    private void checkRewindPrompt(AtelierSession target, Line line) {
        int request = ++rewindQuery;
        workRewind = null;
        conflicts = 0;
        footerChange = System.nanoTime();
        if (minecraft.gui.screen() == this) {
            rebuildWidgets();
        }
        target.checkWorkRewind(line).thenAccept(check -> {
            if (request == rewindQuery && target == session && line == rewindLine && !restoring
                    && target.canRewind(line)) {
                workRewind = check;
                conflicts = check.conflicts();
                if (minecraft.gui.screen() == this) {
                    rebuildWidgets();
                }
            }
        });
    }

    @Override
    protected boolean contentClick(double x, double y) {
        var line = historyAction(x, y);
        if (line == null) {
            return false;
        }
        if (line.player()) {
            rewindLine = line;
            checkRewindPrompt(session, line);
            return true;
        }
        if (line.status().startsWith("scratch:")) {
            open(new ScratchScreen(this));
        } else if (line.status().equals("plan")) {
            openTasks();
        } else if (foldable.contains(line)) {
            expandedEvent = expandedEvent == line ? null : line;
            cachedLines = null;
            wrappedByLine = Map.of();
        } else if (line.worker() != 0) {
            agent(session.team().agent(line.worker()));
        } else if (line.region() != 0) {
            details(line.region(), session);
        }

        return true;
    }

    private final Anchors anchors;
    private final Workspace state;
    private DraftField input;
    private final Map<Object, DraftField.History> histories = new WeakHashMap<>();
    private int left;
    private int top;
    private int panelWidth;
    private int panelHeight;
    private int scroll;
    private int maxScroll;
    private boolean ready;
    private boolean hasSelection;
    private boolean showGuide;
    private boolean canCreate;
    private boolean canResume;

    private boolean needsGuide() {
        var mode = session.activeMode();
        boolean text = session.ready() && (mode == AtelierSession.Mode.API || mode == AtelierSession.Mode.SUBSCRIPTION
                || mode == AtelierSession.Mode.CODEX);
        return !text && (root.conversations().all().isEmpty() || guideCandidate() && session.queued().isEmpty());
    }

    private boolean guideCandidate() {
        return edit == null && !hasSelection && worker == null && session.lines().isEmpty() && !session.stoppable()
                && !session.design().hasDraft() && !session.waitingForPlayer() && session.activityLabel().isBlank();
    }

    private int designControls;
    private int promptPage;
    private int reviewPageWidth;
    private int reviewPageSize;
    private boolean promptSeen;
    private boolean confirmingDiscard;
    private long footerChange;

    private void fold(boolean fold) {
        collapsed = fold;
        confirmingDiscard = false;
        footerChange = System.nanoTime();
        rebuildWidgets();
    }

    private int controls() {
        var plan = session.design();
        return (plan.ready() ? 1 : 0) | (plan.hasDraft() ? 2 : 0) | (plan.automatic() ? 4 : 0) | (plan.locked() ? 8 : 0)
                | (session.stoppable() ? 16 : 0) | (plan.canOverride() ? 32 : 0) | (plan.canApprove() ? 64 : 0);
    }

    private long resumed;
    private float fromOpacity;

    void resume() {
        resumeWindow();
        resumed = System.nanoTime();
        fromOpacity = passiveOpacity(resumed);
    }

    private float passiveOpacity(long now) {
        float t = Math.clamp((now - blurred) / 260_000_000f, 0f, 1f);
        return 1f - .55f * t * (2 - t);
    }

    private Line expandedEvent;
    private boolean passiveRows;
    private final Set<Line> foldable = Collections.newSetFromMap(new IdentityHashMap<>());
    private List<Line> cachedLines;
    private PersistenceStatus cachedPersistence;
    private int cachedWrapWidth = -1;
    private String cachedLive = "";
    private String cachedActivity = "";
    private String cachedSpeaker = "";
    private List<Row> wrappedRows = List.of();
    private Map<Line, List<Row>> wrappedByLine = Map.of();

    public AtelierScreen(AtelierSession session, Anchors anchors) {
        super(Component.translatable("screen.atelier.title"), null);
        this.root = session.rootSession();
        this.session = root.conversations().active();
        this.anchors = anchors;
        this.state = session.workspace();
        showLeft = !state.flag("hideSessions");
        showRight = state.flag("showAgents");
    }

    private void openTasks() {
        showTasks = true;
        if (!showRight) {
            toggleSidebar(false);
        } else {
            rebuildWidgets();
        }
    }

    private void toggleSidebar(boolean leftSide) {
        fromRail = rail;
        fromTree = tree;
        if (leftSide) {
            showLeft = !showLeft || rail == 0 && slide == 0;
            if (showLeft && width < 478) {
                showRight = false;
            }
        } else {
            showRight = !showRight;
            if (showRight && width < 478) {
                showLeft = false;
            }
        }

        state.sidebars(showLeft, showRight);
        slide = System.nanoTime();
        rebuildWidgets();
    }

    private void layout(int width, int height) {
        boolean dock = session.ready() || !root.conversations().all().isEmpty();
        rail = showLeft && dock ? Math.min(92, Math.max(82, width - 224)) : 0;
        tree = showRight && dock ? Math.min(126, Math.max(104, width - 212)) : 0;
        if (width - 16 - rail - tree < 190 && tree != 0) {
            rail = 0;
        }

        int body = Math.clamp(width * 3 / 8, 284, 316);
        if (slide != 0) {
            float t = Motion.progress(System.nanoTime() - slide, Motion.OPEN);
            if (t >= 1 || !dock || minecraft.gui.screen() != this || menuOpen()) {
                slide = 0;
            } else {
                // Spend the overshoot on free space, never on another reflow of the transcript.
                int available = width - 16;
                int space = Math.clamp(Math.max(Math.max(rail + tree, fromRail + fromTree), available - body), 0,
                        Math.max(0, available - 190));
                rail = Math.min(space, Motion.sidebar(fromRail, rail, t));
                tree = Math.min(space - rail, Motion.sidebar(fromTree, tree, t));
            }
        }

        panelWidth = Math.min(body + rail + tree, Math.max(1, width - 16));
        panelHeight = Math.min(Math.clamp(height / 2, 202, 248), Math.max(1, height - 16));
        left = Math.clamp(state.left, 4, Math.max(4, width - panelWidth - 4));
        top = Math.clamp(state.top < 0 ? (height - panelHeight) / 2 : state.top, 4,
                Math.max(4, height - panelHeight - 4));
    }

    private void syncSelection() {
        if (root.conversations().active() != session) {
            offsets.put(view(), scroll);
            cancelQueueEdit();
            queueStart = 0;
            session = root.conversations().active();
            int activeIndex = root.conversations().all().indexOf(session);
            if (activeIndex >= 0 && rail >= 55) {
                leftStart = Math.clamp(leftStart, Math.max(0, activeIndex - sideRows() + 1), activeIndex);
            }

            worker = null;
            dismissRewindPrompt();
            restoring = false;
            scroll = offsets.getOrDefault(session, 0);
            cachedLines = null;
            collapsed = false;
        }
    }

    @Override
    protected void init() {
        if (input != null) {
            input.rememberSelection();
        }
        syncSelection();
        queueSend = null;

        if (worker != null && session.team().agent(worker.id()) != worker) {
            worker = null;
        }
        root.conversations().syncInitial();
        hasSelection = anchors.hasSelection();
        bookRevision = root.conversations().revision();
        teamRevision = session.team().revision();
        taskRevision = session.tasks().revision();
        pendingCount = pendingCount();
        cachedLines = null;
        visibleMessages = 0;
        hits.clear();
        rewindHits.clear();
        layout(width, height);
        place(panelWidth, panelHeight, left, top);
        ready = session.ready();
        showGuide = needsGuide();
        canCreate = root.conversations().canCreate();
        canResume = !ready && root.conversations().canResume(session);
        designControls = controls();

        int right = left + panelWidth;
        int bottom = top + panelHeight;
        addRenderableWidget(Panel.icon(right - Panel.ICON_END, top + Panel.HEADER_Y, "screen.atelier.close",
                Panel.Icon.CLOSE, super::onClose));
        addRenderableWidget(
                Panel.icon(right - Panel.ICON_END - Panel.STEP, top + Panel.HEADER_Y, "screen.atelier.connections",
                        Panel.Icon.GEAR,
                        () -> open(new ConnectionScreen(this, root))));
        input = null;
        if (prompt != session.team().question() || review != session.design().ready()) {
            promptPage = 0;
            promptSeen = false;
            confirmingDiscard = false;
            // A new question must not release the message currently being edited.
            collapsed = edit != null && edit.active();
            footerChange = System.nanoTime();
        }
        prompt = session.team().question();
        review = session.design().ready();
        if (edit != null && (!edit.active() || !ready || worker != null || showGuide)) {
            cancelQueueEdit();
        }

        footer = 9 + Panel.STEP;
        managerShortcut = null;
        boolean hasConversations = !root.conversations().all().isEmpty();
        if (ready || hasConversations) {
            navigation(hasConversations);
        }

        if (!ready) {
            String action = root.conversations().resuming(session)
                    ? "atelier.conversation.resuming"
                    : canResume
                            ? "atelier.conversation.resume"
                            : canCreate ? "atelier.conversation.new" : "atelier.setup";
            int y = session.lines().isEmpty() ? top + panelHeight / 2 + 12 : bottom - 33;
            addRenderableWidget(Panel.button((bodyLeft() + bodyRight() - 142) / 2, y, 142,
                    Component.translatable(action), () -> {
                        if (canResume) {
                            root.conversations().resume(session);
                        } else if (canCreate) {
                            root.conversations().create();
                        } else {
                            open(new ConnectionScreen(this, root));
                        }
                    }).primary()).active = !root.conversations().opening();
            return;
        }
        if (showGuide) {
            if (canCreate) {
                addRenderableWidget(Panel.button((bodyLeft() + bodyRight() - 154) / 2, top + panelHeight / 2 + 12, 154,
                        Component.translatable("atelier.conversation.new"), root.conversations()::create).primary());
            }

            return;
        }
        if (worker != null) {
            footer = 10;
            return;
        }

        int x = bodyLeft() + Panel.INSET;
        int w = bodyRight() - x - Panel.INSET;
        var q = prompt;
        var batch = q == null ? List.<Team.Question>of() : q.batch();
        if (batch.size() > 1) {
            collapsed = true;
        }
        if (rewindLine != null && (restoring || session.canRewind(rewindLine))) {
            rewindPrompt(x, bottom, w);
            return;
        }

        dismissRewindPrompt();
        if ((q != null || review) && !collapsed) {
            decision(x, bottom, w, batch);
            return;
        }
        if (!session.tasks().steps().isEmpty()) {
            footer += TaskScreen.Progress.HEIGHT + Panel.GAP;
            addRenderableWidget(
                    new TaskScreen.Progress(font, session.tasks(), x, bottom - footer + Panel.GAP, w, this::openTasks));
        }

        if (q != null || review) {
            var source = session;
            boolean combined = batch.size() > 1;
            Component label = q == null
                    ? Component.translatable("atelier.design.ready")
                    : combined ? q.label() : q.itemLabel();
            footer += Panel.STEP;
            var card = addRenderableWidget(Panel.button(x, bottom - footer + 4, w, label, () -> {
                if (minecraft.gui.screen() != this || !activeSource(source) || source.team().question() != q) {
                    return;
                }
                if (combined) {
                    if (!q.batchSubmitting() && q.batch().equals(batch)) {
                        open(new TaskScreen.Review(this, source, q, batch));
                    }
                } else {
                    fold(false);
                }
            }).aligned().arrow());
            card.active = q == null || !q.batchSubmitting();
        }

        int composer = bottom - 9 - Panel.CONTROL;
        if (edit != null) {
            var pending = edit;
            input = field(x, composer, w - Panel.STEP, pending.text(), null, "atelier.queue.edit");
            var save = addRenderableWidget(Panel.icon(x + w - Panel.CONTROL, composer, "atelier.queue.save",
                    Panel.Icon.CHECK, () -> {
                        if (edit == pending && editingQueue()) {
                            send();
                        }
                    }).primary());
            save.active = pending.valid();
            input.setResponder(value -> {
                if (edit == pending && pending.active()) {
                    pending.text(value);
                }
                save.active = edit == pending && pending.valid();
            });
            addQueueSend();
            return;
        }
        input = field(x, composer, w - Panel.STEP, session.draft(), session::draft,
                review ? "atelier.design.revise" : "screen.atelier.input_hint");
        var button = addRenderableWidget(
                Panel.icon(x + w - Panel.CONTROL, composer, "screen.atelier.send", Panel.Icon.SUBMIT, () -> {
                    if (session.stoppable() && input.getValue().isEmpty()) {
                        session.interrupt();
                    } else {
                        send();
                    }
                }));

        Consumer<String> updateButton = text -> {
            boolean stopping = session.stoppable() && text.isEmpty();
            button.icon(stopping ? "atelier.stop" : "screen.atelier.send",
                    stopping ? Panel.Icon.STOP : Panel.Icon.SUBMIT);
            button.primary(!stopping);
            button.active = stopping || AtelierSession.validInput(text);
        };
        updateButton.accept(input.getValue());
        input.setResponder(text -> {
            session.draft(text);
            updateButton.accept(text);
        });
        addQueueSend();
    }

    private DraftField field(int x, int y, int w, String value, Consumer<String> change, String hint) {
        Object owner = prompt != null && !collapsed ? prompt : session;
        var history = editingQueue()
                ? editHistory
                : histories.computeIfAbsent(owner, ignored -> new DraftField.History());
        var box = addRenderableWidget(new DraftField(font, x, y, w, history, value));
        box.setResponder(change);
        box.setHint(Component.translatable(hint));
        setInitialFocus(box);
        return box;
    }

    private final class SelectionLink extends Button {
        SelectionLink(AtelierSession source, Anchors.Anchor a, int x, int y, int w) {
            super(x, y, w, Panel.CONTROL, Component.literal(a.title()), b -> details(a.id(), source),
                    DEFAULT_NARRATION);
        }

        @Override
        protected void extractContents(GuiGraphicsExtractor g, int mx, int my, float delta) {
            int x = getX();
            int y = getY();
            int w = getWidth();
            int color = Panel.alpha(isHoveredOrFocused() ? Panel.INK : 0xffffbc52, alpha);
            Panel.Icon.BOX.draw(g, x + 12, y + getHeight() / 2, color);
            var name = Panel.fit(font, getMessage().getString(), w - 45);
            g.text(font, name, x + 26, y + (getHeight() - 8) / 2, color, false);
            Panel.Icon.NEXT.draw(g, x + w - 11, y + getHeight() / 2, color);
            if (isHoveredOrFocused()) {
                g.fill(x + 26, y + getHeight() - 3, x + 26 + font.width(name), y + getHeight() - 2, color);
                if (!name.equals(getMessage().getString())) {
                    Panel.tooltip(g, font, getMessage(), mx, my);
                }
            }
        }
    }

    private void decision(int x, int bottom, int w, List<Team.Question> batch) {
        var source = session;
        var plan = source.design();
        var q = prompt;
        var approve = q == null ? plan.approvalAction() : null;
        boolean auth = q != null && q.region() != 0;
        boolean resize = auth && q.proposedBounds() != null;
        boolean reviewed = q != null && q.actionApproval();
        List<Component> options = q == null
                ? confirmingDiscard
                        ? List.of(Component.translatable("gui.cancel"),
                                Component.translatable("atelier.design.confirm_discard"))
                        : List.of(
                                Component.translatable(
                                        plan.canOverride() ? "atelier.design.confirm_build" : "atelier.design.build"),
                                Component.translatable("atelier.design.discard"))
                : resize
                        ? List.of(Component.translatable("atelier.team.resize.accept"),
                                Component.translatable("atelier.team.resize.reject"))
                        : q.choices().stream().map(s -> (Component) Component.literal(s)).toList();
        Component label = q == null
                ? Component.translatable("atelier.design.ready")
                : resize ? Component.translatable("atelier.team.resize.title") : q.itemLabel();

        int lines = font.split(label, w - 30).size();
        boolean reply = !auth && (q == null || q.free());
        boolean skip = q != null && q.skippable();
        int count = 1 + options.size() + (auth ? 1 : 0) + (reply || skip ? 1 : 0);
        int resizeHeight = resize ? RegionCoordinates.Adjustment.HEIGHT : 0;
        int room = panelHeight - Panel.HEADER - (CHOICE_STRIP - 6) - 9 - resizeHeight;
        int row = Math.min(Panel.STEP, room / count);
        int gap = Math.clamp(row - Panel.CONTROL, 2, Panel.GAP);
        int control = row - gap;
        int rest = 9 + gap + resizeHeight + (count - 1) * row;
        int titleHeight = Math.clamp(11 * lines + 7, control, Math.max(control, panelHeight - HISTORY - rest));
        footer = rest + titleHeight;
        int y = bottom - footer + gap;
        if (q != null && (reviewed || q.nativeRequest() || q.skippable() || q.selectionPolicyChange())
                && lines * 11 + 1 > titleHeight) {
            int pageWidth = w - 46 - gap - 30;
            var wrapped = font.split(label, pageWidth);
            int pageSize = Math.max(1, (titleHeight - 1) / 11);
            if (reviewed && (reviewPageWidth != pageWidth || reviewPageSize != pageSize)) {
                reviewPageWidth = pageWidth;
                reviewPageSize = pageSize;
                promptPage = 0;
            }
            int pages = Math.ceilDiv(wrapped.size(), pageSize);
            promptPage = Math.min(promptPage, pages - 1);

            int start = promptPage * pageSize;
            int rowY = y + (titleHeight - Math.min(pageSize, wrapped.size() - start) * 11 + 3) / 2;
            boolean lastPage = promptPage == pages - 1;
            if (reviewed || lastPage) {
                promptSeen = lastPage;
            }

            addRenderableWidget(Panel.action(Component.empty(), b -> fold(true)).aligned().dropdown().bounds(x, y,
                    w - 46 - gap, titleHeight));
            addRenderableOnly((g, mx, my, delta) -> {
                for (int i = 0; i < pageSize && start + i < wrapped.size(); i++) {
                    g.text(font, wrapped.get(start + i), x + 9, rowY + 11 * i, Panel.alpha(Panel.INK, opacity),
                            false);
                }
            });
            addRenderableWidget(Panel.action(Component.literal((promptPage + 1) + "/" + pages + " >"), b -> {
                promptPage = (promptPage + 1) % pages;
                rebuildWidgets();
            }).bounds(x + w - 46, y, 46, titleHeight));
        } else {
            promptSeen = true;
            addRenderableWidget(
                    Panel.action(label, b -> fold(true)).aligned().dropdown().wrapped().bounds(x, y, w, titleHeight));
        }

        y += titleHeight + gap;
        if (auth) {
            var a = anchors.find(q.region());
            if (a != null) {
                addRenderableWidget(new SelectionLink(source, a, x, y, w)).setHeight(control);
            }

            y += row;
        }
        if (resize) {
            var coordinates = new RegionCoordinates.Adjustment(font, q.originalBounds(), q.proposedBounds());
            int offset = y - (bottom - footer) + 1;
            addRenderableOnly((g, mx, my, delta) -> coordinates.draw(g, font, bodyLeft() + 12,
                    top + panelHeight - footer + offset, bodyRight() - bodyLeft() - 24, opacity));
            y += resizeHeight;
        }
        for (int i = 0; i < options.size(); i++) {
            int index = i;
            var button = addRenderableWidget(Panel.action(options.get(i), b -> {
                if (minecraft.gui.screen() != this || !activeSource(source) || source.team().question() != q) {
                    return;
                }
                if (q != null) {
                    if (batch.isEmpty()) {
                        q.answer(index);
                    } else {
                        q.answerBatch(batch, batch, index == 0);
                    }
                } else if (plan.ready() && (!plan.locked() || index == 0 && plan.canApprove())) {
                    if (confirmingDiscard) {
                        confirmingDiscard = false;
                        if (index == 1) {
                            plan.discard();
                        }
                    } else if (index == 0) {
                        approve.run();
                    } else if (Minecraft.getInstance().hasShiftDown()) {
                        plan.discard();
                    } else {
                        confirmingDiscard = true;
                    }
                }

                rebuildWidgets();
            }).aligned().tonal().danger(q == null && confirmingDiscard && index == 1)
                    .warning(q == null && !confirmingDiscard && plan.canOverride() && index == 0)
                    .leading(q != null
                            ? null
                            : index == 1
                                    ? Panel.Icon.BIN
                                    : confirmingDiscard
                                            ? Panel.Icon.CLOSE
                                            : plan.canOverride() ? Panel.Icon.CHECK : Panel.Icon.BUILD)
                    .confirm(q == null && confirmingDiscard && index == 1).bounds(x, y, w, control));
            button.active = q == null
                    ? index == 0 && !confirmingDiscard ? plan.canApprove() : !plan.locked()
                    : !q.batchSubmitting() && (!q.approval() || index != 0 || promptSeen);
            y += row;
        }

        int actionWidth = Math.min(46, (w - 56) / 2 - gap);
        int submit = q == null ? control : actionWidth;
        int remaining = reply ? w - submit - gap : w;
        if (skip) {
            int size = reply ? actionWidth : w;
            addRenderableWidget(
                    Panel.button(x + remaining - size, y, size, Component.translatable("atelier.question.skip"), () -> {
                        q.skip();
                        rebuildWidgets();
                    })).setHeight(control);
            remaining -= size + gap;
        }

        if (reply) {
            input = field(x, y, remaining, q == null ? session.draft() : q.draft(),
                    q == null ? session::draft : q::draft,
                    q == null ? "atelier.design.revise" : "atelier.team.write");
            input.setHeight(control);
            var action = addRenderableWidget((q == null
                    ? Panel.icon(x + w - submit, y, "screen.atelier.send", Panel.Icon.SUBMIT, this::send)
                    : Panel.button(x + w - submit, y, submit, Component.translatable("atelier.team.reply"), this::send))
                    .primary());
            action.setHeight(control);
            if (q == null) {
                action.active = AtelierSession.validInput(input.getValue());
                input.setResponder(text -> {
                    session.draft(text);
                    action.active = AtelierSession.validInput(text);
                });
            }
        }
    }

    ScreenRectangle managementBounds(int width, int height) {
        var body = detailBounds(width, height);
        return new ScreenRectangle(body.left(), body.top(), body.width() + tree, body.height());
    }

    private Panel.Action pendingButton;
    private Panel.Action manageButton;

    boolean clickManager(ConversationManager current, double x, double y) {
        if (!hasSessionRail() || pendingButton == null || manageButton == null) {
            return false;
        }
        boolean pending = pendingButton.isMouseOver(x, y);
        if (!pending && !manageButton.isMouseOver(x, y)) {
            return false;
        }
        if (current.pending() != pending) {
            (pending ? pendingButton : manageButton).playDownSound(minecraft.getSoundManager());
            current.switchPage(pending);
        }

        return true;
    }

    boolean hasSessionRail() {
        return rail >= 55;
    }

    private void manager(boolean pending) {
        open(new ConversationManager(this, root.conversations(), pending));
    }

    private int sideRows() {
        return Math.max(1, (panelHeight - 105) / Panel.ITEM_STEP);
    }

    private int treeRows() {
        return Math.max(1, (panelHeight - 62) / Panel.STEP);
    }

    private AtelierSession.QueueEdit edit;
    private DraftField.History editHistory;
    private boolean refocusComposer;

    private boolean editingQueue() {
        return edit != null && (collapsed || prompt == null && !review);
    }

    private boolean handleQueueArrow(boolean newest) {
        if (edit != null) {
            // Keep focus in the detached editor instead of navigating to the buttons.
            return true;
        }
        if (input.hasTextSelection() || queueRows() == 0 || !activeSource(session)) {
            return false;
        }

        edit = session.editQueued(newest);
        if (edit == null) {
            return false;
        }
        editHistory = new DraftField.History();
        rebuildWidgets();
        return true;
    }

    private void clearQueueEdit() {
        edit = null;
        editHistory = null;
    }

    void cancelQueueEdit() {
        if (edit != null) {
            edit.finish(false);
            clearQueueEdit();
        }
    }

    @Override
    protected void dispose() {
        cancelQueueEdit();
    }

    private int queueStart;
    private Panel.Action queueSend;

    private void addQueueSend() {
        var source = session;
        queueSend = addRenderableWidget(Panel.action(SEND_NOW, b -> {
            if (b.active && b.visible && minecraft.gui.screen() == this && !minecraft.gui.hud.isHidden()
                    && !menuOpen() && activePage() == null && activeSource(source)) {
                source.sendNow();
            }
        }).primary());
        queueSend.visible = false;
    }

    private int queueRows() {
        int capacity = queueCapacity(false);
        return capacity == 0 ? 0 : Math.min(session.queued().size(), capacity);
    }

    private int queueCapacity(boolean passive) {
        if (worker != null || showGuide
                || !passive && (!ready || input == null || (prompt != null || review) && !collapsed)) {
            return 0;
        }

        int available = panelHeight - (passive ? 9 : footer) - HISTORY - 20;
        return Math.max(available >= 13 ? 1 : 0, (available - 50) / 13);
    }

    private int queueHeight() {
        return queueHeight(queueRows());
    }

    private static int queueHeight(int rows) {
        return rows == 0 ? 0 : rows * 13 + 20;
    }

    private void drawQueue(GuiGraphicsExtractor g, int y, int mx, int my, float opacity, List<Line> queue, int rows,
            int left, int end, boolean passive) {
        int start = Math.clamp(queueStart, 0, queue.size() - rows);
        if (!passive) {
            queueStart = start;
        }
        int x = left + Panel.INSET;
        int right = end - Panel.INSET;
        int labelWidth = right - x - 14;
        if (!passive && queueSend != null) {
            int actionWidth = Math.min(font.width(SEND_NOW) + 14, labelWidth / 2);
            if (actionWidth >= 14) {
                queueSend.bounds(right - actionWidth - 3, y + 2, actionWidth, 14);
                queueSend.visible = true;
                queueSend.active = minecraft.gui.screen() == this && !menuOpen() && activeSource(session)
                        && session.canSendNow();
                queueSend.help(queueSend.active ? null : SEND_UNAVAILABLE);
                labelWidth -= actionWidth + 3;
            }
        }
        Panel.Shape.PANE.fill(g, x, y, right - x, queueHeight(rows) - 3, Panel.alpha(Panel.CANVAS, opacity));
        g.text(font, Panel.fit(font, WAITING_SEND.getString(), labelWidth), x + 6, y + 4,
                Panel.alpha(Panel.AQUA, opacity), false);

        for (int i = 0; i < rows; i++) {
            String text = queue.get(start + i).text();
            int top = y + 17 + 13 * i;
            String fitted = Panel.fit(font, DraftField.inline(text), right - x - 14);
            g.text(font, fitted, x + 6, top, Panel.alpha(Panel.INK, opacity), false);
            if (!fitted.equals(text) && mx >= x && mx < right && my >= top && my < top + 13) {
                Panel.tooltip(g, font, Component.literal(text), mx, my);
            }
        }
    }

    private long taskRevision;
    private int pendingCount;

    private int pendingCount() {
        int count = 0;
        for (var entry : root.conversations().all()) {
            if (entry.waitingForPlayer()) {
                count++;
            }
        }

        return count;
    }

    private int modeWidth(boolean hasConversations) {
        if (worker != null || !hasConversations) {
            return 0;
        }
        return Math.max(font.width(Component.translatable("atelier.design.manual")),
                font.width(Component.translatable("atelier.design.automatic"))) + 28;
    }

    private void navigation(boolean hasConversations) {
        int x = left + 7;
        int end = left + panelWidth;
        int y = top + Panel.HEADER_Y;
        int tools = end - Panel.ICON_END - 3 * Panel.STEP - Panel.GAP;
        addRenderableWidget(Panel.icon(x, y, "atelier.conversations", Panel.Icon.LEFT, () -> toggleSidebar(true))
                .selected(rail != 0));
        if (worker != null) {
            addRenderableWidget(Panel.icon(x + Panel.STEP, y, "gui.back", Panel.Icon.BACK,
                    () -> agent(session.team().agent(worker.parent()))));
        } else if (rail == 0) {
            managerShortcut = addRenderableWidget(Panel.icon(x + Panel.STEP, y, "atelier.conversation.manage",
                    Panel.Icon.UNFOLD, () -> manager(pendingCount > 0)));
        }

        int w = modeWidth(hasConversations);
        if (w > 0) {
            var plan = session.design();
            var modes = List.<Component>of(Component.translatable("atelier.design.manual"),
                    Component.translatable("atelier.design.automatic"));
            addRenderableWidget(Panel.action(modes.get(plan.automatic() ? 1 : 0),
                    src -> choices(src, modes, plan.automatic() ? 1 : 0, i -> plan.automatic(i == 1)))
                    .dropdown().inset(6).bounds(tools - w - Panel.GAP, y, w, Panel.CONTROL))
                    .help(Component.translatable("atelier.permission_mode"));
            addRenderableWidget(Panel.icon(tools, y, "atelier.conversation.settings", Panel.Icon.SLIDERS,
                    () -> open(new ConversationSettings(this, session)))).active = ready || session.localMcp();
        }

        addRenderableWidget(Panel.icon(end - Panel.ICON_END - 2 * Panel.STEP, y, "atelier.agents", Panel.Icon.RIGHT,
                () -> toggleSidebar(false)).selected(tree != 0));
        y = top + Panel.HEADER + Panel.GAP;
        end = bodyRight();
        if (rail >= 55) {
            var book = root.conversations();
            var entries = book.all();
            leftStart = Math.clamp(leftStart, 0, Math.max(0, entries.size() - sideRows()));
            addRenderableWidget(Panel.icon(left + rail - 6 - Panel.CONTROL, y,
                    hasSelection ? "atelier.conversation.new" : "atelier.need_selection", Panel.Icon.ADD, () -> {
                        book.create();
                        leftStart = Math.max(0, book.all().size() - sideRows());
                        rebuildWidgets();
                    })).active = canCreate;

            for (int i = leftStart; i < Math.min(entries.size(), leftStart + sideRows()); i++) {
                var s = entries.get(i);
                int yy = top + Panel.HEADER + Panel.PAGE_FIRST + (i - leftStart) * Panel.ITEM_STEP;
                addRenderableWidget(new SessionRow(s, left + 7, yy, rail - 13));
            }

            int b = top + panelHeight;
            pendingButton = addRenderableWidget(Panel
                    .button(left + 7, b - 9 - Panel.CONTROL - Panel.STEP, rail - 13,
                            Component.translatable("atelier.conversation.pending"),
                            () -> manager(true))
                    .aligned().value(pendingCount == 0 ? "" : String.valueOf(pendingCount)));
            manageButton = addRenderableWidget(Panel.button(left + 7, b - 9 - Panel.CONTROL, rail - 13,
                    Component.translatable("atelier.conversation.manage"), () -> manager(false)).aligned());
        }

        if (tree >= 90 && !root.conversations().all().isEmpty()) {
            int tab = (tree - 12 - Panel.GAP) / 2;
            addRenderableWidget(Panel.button(end + 6, y, tab, Component.translatable("atelier.agent.tab"),
                    () -> {
                        showTasks = false;
                        rebuildWidgets();
                    }).quiet().selected(!showTasks));
            addRenderableWidget(Panel.button(end + 6 + tab + Panel.GAP, y, tree - 12 - tab - Panel.GAP,
                    Component.translatable("atelier.task.tab"),
                    this::openTasks).quiet().selected(showTasks));
            if (showTasks) {
                taskView.layout(font, session.tasks(), tree - 12, panelHeight - 62);
                return;
            }

            var agents = session.team().agents();
            treeStart = Math.clamp(treeStart, 0, Math.max(0, agents.size() + 1 - treeRows()));
            for (int i = treeStart; i < Math.min(agents.size() + 1, treeStart + treeRows()); i++) {
                var a = i == 0 ? null : agents.get(i - 1);
                int inset = a == null ? 0 : Math.min(tree - 54, 10 * a.depth());
                int yy = top + Panel.HEADER + Panel.PAGE_FIRST + (i - treeStart) * Panel.STEP;
                var label = a == null ? Component.translatable("atelier.agent.main") : Component.literal(a.name());
                addRenderableWidget(Panel.button(end + 6 + inset, yy, tree - 12 - inset, label, () -> agent(a))
                        .selected(worker == a).aligned().status(a == null ? session::runState : a::runState,
                                a == null ? session::waitingForPlayer : a::waitingForPlayer));
            }
        }
    }

    static String railStatus(AtelierSession.RunState state) {
        return switch (state) {
            case INTERRUPTED -> Component.translatable("atelier.rail.interrupted").getString();
            case QUESTION -> Component.translatable("atelier.rail.question").getString();
            case APPROVAL -> Component.translatable("atelier.rail.approval").getString();
            case REVIEW -> Component.translatable("atelier.rail.review").getString();
            default -> state.label();
        };
    }

    private final class SessionRow extends Button {
        private final AtelierSession target;

        SessionRow(AtelierSession target, int x, int y, int w) {
            super(x, y, w, Panel.ITEM, Component.literal(target.title()), b -> select(target), DEFAULT_NARRATION);
            this.target = target;
        }

        @Override
        protected void extractContents(GuiGraphicsExtractor g, int mx, int my, float delta) {
            int x = getX();
            int y = getY();
            int r = x + getWidth();
            boolean current = target == session;
            if (current || isHoveredOrFocused()) {
                Panel.Shape.PANE.fill(g, x, y, r - x, Panel.ITEM,
                        Panel.alpha(current ? Panel.SELECTED : Panel.FLOATING, alpha));
            }

            if (isFocused() && minecraft.getLastInputType().isKeyboard()) {
                Panel.outline(g, x - 1, y - 1, r - x + 2, Panel.ITEM + 2, Panel.alpha(Panel.FOCUS, alpha));
            }
            boolean waiting = target.waitingForPlayer();
            if (waiting) {
                g.text(font, "?", r - 12, y + 3, Panel.alpha(Panel.AQUA, alpha), false);
            }

            String title = Panel.fit(font, target.title(), getWidth() - (waiting ? 24 : 14));
            g.text(font, title, x + 7, y + 3, Panel.alpha(current ? Panel.ON_SELECTED : Panel.INK, alpha), false);
            if (isHovered() && !title.equals(target.title())) {
                Panel.tooltip(g, font, Component.literal(target.title()), mx, my);
            }

            var state = target.runState();
            int tint = !current ? state.color : switch (state) {
                case IDLE -> Panel.ON_SELECTED;
                case INTERRUPTED -> Panel.WARN;
                case WORKING -> Panel.AQUA;
                default -> state.color;
            };
            Panel.Shape.DOT.fill(g, x + 7, y + 17, 4, 4, Panel.alpha(state.color, alpha));
            g.text(font, Panel.fit(font, railStatus(state), getWidth() - 20), x + 15, y + 15,
                    Panel.alpha(tint, alpha), false);
        }
    }

    @Override
    protected void update() {
        if (minecraft.gui.screen() == this && !menuOpen()) {
            root.conversations().resumeSelected();
        }
        if (refocusComposer) {
            refocusComposer = false;
            if (input != null && (getFocused() == null || !children().contains(getFocused()))) {
                setFocused(input);
            }
        }
        if (menuOpen() && ready == session.ready() && root.conversations().active() == session
                && (edit == null || edit.active())) {
            return;
        }
        if (edit != null && !edit.active() || hasSelection != anchors.hasSelection() || showGuide != needsGuide()
                || bookRevision != root.conversations().revision()
                || canCreate != root.conversations().canCreate()
                || canResume != (!session.ready() && root.conversations().canResume(session))
                || teamRevision != session.team().revision()
                || taskRevision != session.tasks().revision()
                || pendingCount != pendingCount()) {
            rebuildWidgets();
        }

        if (ready != session.ready()) {
            refreshContent();
            rebuildWidgets();
        }
        if (ready && designControls != controls()) {
            rebuildWidgets();
        }
    }

    private boolean activeSource(AtelierSession source) {
        return source == session && source == root.conversations().active() && worker == null;
    }

    boolean canInsertSelection(AtelierSession source) {
        return activeSource(source) && source.ready() && input != null;
    }

    void insert(String label) {
        if (canInsertSelection(session)) {
            input.insertText(label);
            setFocused(input);
        }
    }

    private void send() {
        if (editingQueue()) {
            if (!activeSource(session) || !session.ready()) {
                cancelQueueEdit();
            } else if ((edit.valid() && edit.finish(true)) || !edit.active()) {
                clearQueueEdit();
            } else {
                return;
            }
            rebuildWidgets();
            // A click may give focus back to the check button after this rebuild removes it.
            refocusComposer = true;
            return;
        }
        if (prompt != null && !collapsed) {
            prompt.answer(-1);
            rebuildWidgets();
            return;
        }
        if (input != null && session.send(input.getValue())) {
            input.setValue("");
            scroll = 0;
            setFocused(input);
        }
    }

    @Override
    public boolean keyPressed(KeyEvent event) {
        int key = event.key();
        int mods = event.modifiers();
        if (menuOpen()) {
            return super.keyPressed(event);
        }

        if (key == InputConstants.KEY_ESCAPE) {
            if (edit != null) {
                cancelQueueEdit();
                rebuildWidgets();
                return true;
            }
            if (confirmingDiscard) {
                confirmingDiscard = false;
                rebuildWidgets();
                return true;
            }
            if (worker != null) {
                agent(session.team().agent(worker.parent()));
                return true;
            }

            onClose();
            return true;
        }
        if (input != null && getFocused() == input && session.ready()) {
            if ((key == InputConstants.KEY_UP || key == InputConstants.KEY_DOWN)
                    && (mods & (InputConstants.MOD_SHIFT | InputConstants.MOD_CONTROL | InputConstants.MOD_ALT
                            | InputConstants.MOD_SUPER)) == 0
                    && handleQueueArrow(key == InputConstants.KEY_UP)) {
                return true;
            }
            if (key == InputConstants.KEY_I && Minecraft.getInstance().hasControlDown()) {
                open(new SelectionScreen(this, anchors, session));
                return true;
            }
            if (key == InputConstants.KEY_RETURN || key == InputConstants.KEY_NUMPADENTER) {
                send();
                return true;
            }
        }

        return super.keyPressed(event);
    }

    @Override
    protected void positioned(int x, int y) {
        state.left = left = x;
        state.top = top = y;
    }

    void reset() {
        state.left = 8;
        state.top = -1;
        resetPosition();
    }

    @Override
    protected void outside() {
        if (!state.flag("closeOnEscape")) {
            onClose();
        }
    }

    @Override
    protected boolean scroll(double x, double y, double dx, double dy) {
        if (rail > 0 && x < bodyLeft()) {
            leftStart = Math.clamp(leftStart - (int) Math.signum(dy), 0,
                    Math.max(0, root.conversations().all().size() - sideRows()));
            rebuildWidgets();
            return true;
        }
        if (tree > 0 && x >= bodyRight()) {
            if (showTasks) {
                taskView.scroll(dy);
                return true;
            }

            treeStart = Math.clamp(treeStart - (int) Math.signum(dy), 0,
                    Math.max(0, session.team().agents().size() + 1 - treeRows()));
            rebuildWidgets();
            return true;
        }
        int end = top + panelHeight - footer;
        int capacity = queueCapacity(false);
        if (capacity > 0 && y < end && y >= end - queueHeight(capacity)) {
            int count = session.queued().size();
            int rows = Math.min(count, capacity);
            if (rows > 0 && y >= end - queueHeight(rows)) {
                queueStart = Math.clamp(queueStart - (int) Math.signum(dy), 0, count - rows);
                return true;
            }
        }
        if (x >= left && x < left + panelWidth && y > top + Panel.HEADER && y < top + panelHeight - 9 - Panel.STEP) {
            scroll = Math.clamp(scroll + (int) Math.signum(dy) * 3, 0, maxScroll);
            return true;
        }

        return false;
    }

    @Override
    public void onClose() {
        blurred = System.nanoTime();
        boolean close = state.flag("closeOnEscape");
        if (close) {
            dismiss(true);
        } else {
            suspend();
        }
    }

    ScreenRectangle bounds(int width, int height) {
        layout(width, height);
        return new ScreenRectangle(left, top, panelWidth, panelHeight);
    }

    void hudChat(GuiGraphicsExtractor g, boolean covered) {
        syncSelection();
        hasSelection = anchors.hasSelection();
        var conversations = root.conversations().all();
        boolean emptyBook = conversations.isEmpty();
        var queue = !emptyBook && guideCandidate() ? session.queued() : null;
        showGuide = emptyBook || queue != null && queue.isEmpty();
        layout(g.guiWidth(), g.guiHeight());
        drawPanel(g, -1, -1, passiveOpacity(System.nanoTime()), true, covered, conversations, queue);
    }

    @Override
    protected void rebuildWidgets() {
        boolean restoreFocus = input != null && input.isFocused();
        super.rebuildWidgets();
        if (restoreFocus && input != null) {
            setFocused(input);
        }
    }

    @Override
    protected void paint(GuiGraphicsExtractor g, int mx, int my, float delta) {
        if (slide != 0 && !menuOpen()) {
            rebuildWidgets();
        }

        float t = resumed == 0 ? 1f : Math.clamp((System.nanoTime() - resumed) / 180_000_000f, 0f, 1f);
        if (hasSessionRail() && pendingButton != null && manageButton != null) {
            var manager = find(ConversationManager.class);
            pendingButton.selected(manager != null && manager.pending());
            manageButton.selected(manager != null && !manager.pending());
        }

        var page = activePage();
        if (queueSend != null) {
            queueSend.visible = false;
        }
        int queue = drawPanel(g, mx, my, opacity * (1 - (1 - fromOpacity) * (1 - t) * (1 - t)), false, page != null,
                root.conversations().all(), null);
        for (var widget : children()) {
            if (widget instanceof AbstractWidget control) {
                float a = t * opacity;
                if (slide != 0 && control.getY() >= top + Panel.HEADER) {
                    if (control.getX() < bodyLeft()) {
                        a *= Math.clamp((rail - 54) / 30f, 0, 1);
                    } else if (control.getX() >= bodyRight()) {
                        a *= Math.clamp((tree - 54) / 30f, 0, 1);
                    }
                }

                control.setAlpha(a);
            }
        }
        if (page != null) {
            for (var widget : children()) {
                if (widget instanceof AbstractWidget control
                        && !page.overlaps(control)) {
                    control.extractRenderState(g, -1, -1, delta);
                }
            }

            return;
        }
        widgets(g, mx, my, delta);
        if (System.nanoTime() < copiedUntil && minecraft.gui.screen() == this) {
            Panel.tooltip(g, font, Component.translatable("atelier.conversation.copied"), copiedX, copiedY);
        }

        float progress = Math.clamp((System.nanoTime() - footerChange) / 160_000_000f, 0, 1);
        if (progress < 1 && !showGuide && worker == null) {
            g.nextStratum();
            int bottom = top + panelHeight;
            g.fill(bodyLeft() + 6, bottom - Math.min(panelHeight - 52, Math.max(110, footer)), bodyRight() - 6, bottom,
                    Panel.alpha(Panel.SURFACE, opacity * (1 - progress) * (1 - progress)));
        }

        int historyHeight = panelHeight - footer - queue - (HISTORY - 5);
        if (historyHeight > 0) {
            paintRefresh(g, bodyLeft() + Panel.INSET, top + HISTORY - 5, bodyRight() - bodyLeft() - 2 * Panel.INSET,
                    historyHeight);
        }

        if (quotaX >= 0 && !menuOpen() && minecraft.gui.screen() == this) {
            CodexScreen.allowanceTooltip(g, font, session.allowance(), quotaX, top + Panel.HEADER / 2, mx, my);
        }
    }

    private int quotaX = -1;

    private void header(GuiGraphicsExtractor g, int mx, int my, float opacity, boolean passive, boolean covered,
            boolean hasConversations) {
        int right = left + panelWidth;
        int cy = top + Panel.HEADER / 2;
        boolean nav = !passive && (session.ready() || hasConversations);
        int tx = left + (nav ? 7 + Panel.STEP + (worker == null ? 0 : Panel.STEP) : 11);
        int mode = nav ? modeWidth(hasConversations) : 0;
        int tools = Panel.ICON_END + (nav ? 2 : 1) * Panel.STEP;
        if (mode > 0) {
            tools += BAR_GAP + Panel.CONTROL + Panel.GAP + mode;
        }

        int end = right - (passive ? 11 : tools + BAR_GAP);
        int shortcut = nav && managerShortcut != null ? Panel.CONTROL : 0;
        String label = session.title();
        if (worker != null) {
            label += "  /  " + worker.name();
        }

        var waiting = session.waitingForPlayer() ? session.runState() : null;
        String badge = waiting == null ? session.badge() : waiting.label();
        boolean quota = session.ready() && session.activeMode() == AtelierSession.Mode.CODEX;
        boolean full = !passive
                && end - tx - shortcut >= Math.min(140, font.width(label)) + font.width(badge) + (quota ? 48 : 25);
        int dot = end - (full ? font.width(badge) + 10 : 2);
        if (full) {
            g.text(font, badge, dot + 10, cy - 4,
                    Panel.alpha(waiting == null ? Panel.MUTED : waiting.color, opacity), false);
        }

        g.fill(dot - 2, cy - 2, dot + 2, cy + 2, Panel.alpha(Panel.connectionColor(session), opacity));
        quotaX = quota ? dot - 18 : -1;
        if (quota) {
            CodexScreen.allowance(g, session.allowance(), quotaX, cy, opacity);
        }

        int room = Math.max(0, (quota ? quotaX - 9 : dot - 2) - 6 - tx - shortcut);
        String title = Panel.fit(font, label, room);
        if (shortcut > 0) {
            managerShortcut.setPosition(tx + font.width(title), top + Panel.HEADER_Y);
        }

        g.text(font, title, tx, cy - 4, Panel.alpha(Panel.INK, opacity), false);
        if (!passive && !covered && !menuOpen() && Math.abs(my - cy) <= 11) {
            if (mx >= dot - 7 && mx <= end + 4 && !full) {
                Panel.tooltip(g, font, Component.literal(badge), mx, my);
            }

            if (mx >= tx && mx < tx + font.width(title) && !title.equals(label)) {
                Panel.tooltip(g, font, Component.literal(label), mx, my);
            }
        }
    }

    private static boolean otherChoice(List<AtelierSession> conversations, AtelierSession active) {
        for (var entry : conversations) {
            if (entry != active && entry.waitingForPlayer()) {
                return true;
            }
        }
        return false;
    }

    private static void choiceDiamond(GuiGraphicsExtractor g, int x, int y, int color) {
        g.fill(x - 1, y - 1, x + 2, y + 2, color);
        g.fill(x, y - 2, x + 1, y + 3, color);
        g.fill(x - 2, y, x + 3, y + 1, color);
    }

    private void choiceFrame(GuiGraphicsExtractor g, boolean current, boolean other, float opacity) {
        if (panelWidth < 42 || panelHeight < 42) {
            return;
        }
        if (current) {
            int color = Panel.alpha(CURRENT_CHOICE, opacity);
            Panel.outline(g, left + 1, top + 1, panelWidth - 2, panelHeight - 2, color);
            Panel.outline(g, left + 2, top + 2, panelWidth - 4, panelHeight - 4, color);
            if (other) {
                choiceDiamond(g, left + panelWidth - 7, top + 7, Panel.alpha(OTHER_CHOICE, opacity));
            }
        } else {
            int right = left + panelWidth;
            int bottom = top + panelHeight;
            int color = Panel.alpha(OTHER_CHOICE, opacity * .8f);
            g.fill(left + 6, top + 2, left + 20, top + 3, color);
            g.fill(right - 20, top + 2, right - 6, top + 3, color);
            g.fill(left + 6, bottom - 3, left + 20, bottom - 2, color);
            g.fill(right - 20, bottom - 3, right - 6, bottom - 2, color);
            g.fill(left + 2, top + 6, left + 3, top + 20, color);
            g.fill(right - 3, top + 6, right - 2, top + 20, color);
            g.fill(left + 2, bottom - 20, left + 3, bottom - 6, color);
            g.fill(right - 3, bottom - 20, right - 2, bottom - 6, color);
        }
    }

    private void choiceLabel(GuiGraphicsExtractor g, int x, int right, int mx, int my, boolean current, boolean other,
            float opacity, boolean passive) {
        // Stay in the header on the HUD, even when a page covers the transcript.
        int y = top + Panel.HEADER - (passive ? CHOICE_STRIP : 6);
        int end = right - Panel.INSET;
        boolean tooltip = !passive && !menuOpen() && my >= y && my < y + CHOICE_STRIP;
        if (current && end - x >= 14) {
            String label = CHOOSE_HERE.getString();
            String text = Panel.fit(font, label, end - x - (other ? 15 : 0) - 12);
            int width = font.width(text) + 12;
            Panel.Shape.PANE.fill(g, x, y, width, CHOICE_STRIP, Panel.alpha(CURRENT_CHOICE, opacity));
            g.text(font, text, x + 6, y + 2, Panel.alpha(Panel.ON_ACCENT, opacity), false);
            if (tooltip && mx >= x && mx < x + width && !text.equals(label)) {
                Panel.tooltip(g, font, CHOOSE_HERE, mx, my);
            }
            x += width + 5;
        }
        if (other && end - x >= 10) {
            String label = CHOOSE_ELSEWHERE.getString();
            String text = Panel.fit(font, label, end - x - 12);
            int width = 10 + font.width(text);
            Panel.Shape.PANE.fill(g, x, y, width, CHOICE_STRIP, Panel.alpha(Panel.CANVAS, opacity));
            int color = Panel.alpha(OTHER_CHOICE, opacity);
            choiceDiamond(g, x + 4, y + 5, color);
            g.text(font, text, x + 9, y + 2, color, false);
            if (tooltip && mx >= x && mx < x + width && !text.equals(label)) {
                Panel.tooltip(g, font, CHOOSE_ELSEWHERE, mx, my);
            }
        }
    }

    private int drawPanel(GuiGraphicsExtractor g, int mx, int my, float opacity, boolean passive, boolean covered,
            List<AtelierSession> conversations, List<Line> queued) {
        int right = left + panelWidth;
        int bottom = top + panelHeight;
        int ink = Panel.alpha(Panel.INK, opacity);
        int muted = Panel.alpha(Panel.MUTED, opacity);
        frame(g, left, top, panelWidth, panelHeight, opacity);
        var active = root.conversations().active();
        boolean currentChoice = active.waitingForPlayer();
        boolean otherChoice = otherChoice(conversations, active);
        float attention = passive ? Math.max(opacity, currentChoice ? .95f : .72f) : opacity;
        if (currentChoice || otherChoice) {
            choiceFrame(g, currentChoice, otherChoice, attention);
        }
        header(g, mx, my, opacity, passive, covered, !conversations.isEmpty());
        if (passive && (currentChoice || otherChoice)) {
            choiceLabel(g, left + Panel.INSET, right, mx, my, currentChoice, otherChoice, attention, true);
        }
        if (covered && passive) {
            return 0;
        }

        int body = passive ? left : bodyLeft();
        if (!passive && (session.ready() || rail + tree > 0)) {
            right = bodyRight();
            if (rail >= 55) {
                g.text(font, Component.translatable("atelier.conversations"), left + 14, top + Panel.HEADER + 9,
                        muted, false);
            }

            if (tree >= 90 && !(activePage() instanceof ConversationManager)) {
                if (showTasks && !conversations.isEmpty()) {
                    taskView.draw(g, font, right + 6, top + Panel.HEADER + Panel.PAGE_FIRST, panelHeight - 62, opacity);
                } else {
                    var agents = session.team().agents();
                    for (int i = Math.max(1, treeStart); i < Math.min(agents.size() + 1, treeStart + treeRows()); i++) {
                        var a = agents.get(i - 1);
                        int tx = right + 6 + Math.min(tree - 54, 10 * a.depth());
                        int ty = top + Panel.HEADER + Panel.PAGE_FIRST + Panel.CONTROL / 2
                                + (i - treeStart) * Panel.STEP;
                        g.fill(tx - 6, Math.max(top + 55, ty - 14), tx - 5, ty + 1, muted);
                        g.fill(tx - 6, ty, tx, ty + 1, muted);
                    }
                }
            }
        }

        if (covered) {
            return 0;
        }
        if (!passive) {
            Panel.Shape.PANE.fill(g, body + 3, top + Panel.HEADER, right - body - 6, panelHeight - Panel.HEADER - 4,
                    Panel.alpha(Panel.SURFACE, opacity));
        }
        if (!passive && (currentChoice || otherChoice)) {
            choiceLabel(g, body + Panel.INSET, right, mx, my, currentChoice, otherChoice, attention, false);
        }

        int queueSpace;
        boolean empty = session.ready() && showGuide;
        if (!session.ready() && session.lines().isEmpty() || empty) {
            int cx = (body + right) / 2;
            int cy = top + panelHeight / 2;
            String hint = Component.translatable(
                    empty
                            ? hasSelection ? "atelier.conversation.empty" : "atelier.need_selection"
                            : session.connecting()
                                    ? "atelier.codex.connecting"
                                    : session.connected() || root.http() != null
                                            ? "atelier.wait_peer"
                                            : "atelier.setup_hint")
                    .getString();
            hint = Panel.fit(font, hint, right - body - 16);
            var stack = root.workspace().notices().bounds(g.guiWidth());
            if (stack != null && stack.top() < cy && stack.bottom() > cy - 32) {
                cx = Math.max(body + 8 + font.width(hint) / 2, Math.min(cx, stack.left() - 8 - font.width(hint) / 2));
            }

            (empty ? Panel.Icon.BOX : Panel.Icon.LINK).draw(g, cx, cy - 26, Panel.alpha(Panel.AQUA, opacity));
            g.text(font, hint, cx - font.width(hint) / 2, cy - 8, ink, false);
            queueSpace = passive ? 0 : queueHeight();
        } else {
            var current = worker == null ? session.lines() : worker.lines();
            var partial = worker == null ? session.liveText() : worker.live();
            boolean awaitingStop = worker == null && session.awaitingStopConfirmation();
            var activity = worker == null
                    ? session.activityLabel()
                    : worker.waitingForPlayer() ? worker.runState().label() : "";
            if (!passive && worker == null && !collapsed && rewindLine == null && (prompt != null || review)
                    && session.waitingForPlayer() && !awaitingStop) {
                activity = "";
            }

            if (passiveRows != passive) {
                passiveRows = passive;
                cachedLines = null;
            }
            var speaker = worker == null ? session.speaker() : worker.speaker();
            var persistence = session.persistenceStatus();
            int wrapWidth = right - body - 42;
            hits.clear();
            rewindHits.clear();
            visibleMessages = 0;
            if ((worker == null ? current != cachedLines : !current.equals(cachedLines)) || wrapWidth != cachedWrapWidth
                    || persistence != cachedPersistence || !cachedLive.equals(partial)
                    || !cachedActivity.equals(activity) || !cachedSpeaker.equals(speaker)) {
                rebuildRows(current, wrapWidth, partial, activity, speaker, persistence);
            }

            int startY = top + HISTORY;
            int capacity = queueCapacity(passive);
            boolean emptyHistory = current.isEmpty() && wrappedRows.isEmpty();
            var queue = queued != null ? queued : capacity > 0 || emptyHistory ? session.queued() : List.<Line>of();
            int queuedRows = Math.min(queue.size(), capacity);
            queueSpace = queueHeight(queuedRows);
            int limit = bottom - (passive ? 9 : footer) - queueSpace;
            if (queuedRows > 0) {
                drawQueue(g, limit, mx, my, opacity, queue, queuedRows, body, right, passive);
            }
            if (limit - startY < 12) {
                return queueSpace;
            }

            int visibleRows = Math.max(1, (limit - startY) / 12);
            maxScroll = Math.max(0, wrappedRows.size() - visibleRows);
            scroll = Math.clamp(scroll, 0, maxScroll);
            int first = maxScroll - scroll;
            if (!passive && worker == null && exposed() && slide == 0 && !current.isEmpty()
                    && scroll == 0 && rewindLine == null && System.nanoTime() - footerChange >= 160_000_000L) {
                session.viewed();
            }

            if (emptyHistory && queue.isEmpty()
                    && (worker != null || !session.waitingForPlayer() && !session.stoppable())) {
                String prompt = Panel.fit(font, Component.translatable("atelier.empty_chat").getString(), wrapWidth);
                g.text(font, prompt, body + (right - body - font.width(prompt)) / 2, (startY + limit) / 2 - 4,
                        muted, false);
            }

            g.enableScissor(body + Panel.INSET, startY - 5, right - Panel.INSET, limit + 2);
            int hoveredRow = Math.floorDiv(my - startY + 2, 12);
            Line hovered = hoveredRow >= 0 && hoveredRow < visibleRows && first + hoveredRow < wrappedRows.size()
                    && mx >= body + 10 && mx < right - 10 ? wrappedRows.get(first + hoveredRow).event() : null;
            firstVisible = first;
            if (!passive) {
                visibleMessages = Math.min(wrappedRows.size() - first, visibleRows);
            }

            for (int i = first; i < Math.min(wrappedRows.size(), first + visibleRows); i++) {
                var row = wrappedRows.get(i);
                int textLeft = body + 12;
                int y = startY + (i - first) * 12;
                if (row.player() || row.event() != null) {
                    boolean link = row.event() != null
                            && (foldable.contains(row.event()) || row.event().status().equals("plan")
                                    || row.event().status().startsWith("scratch:") || row.event().worker() != 0
                                    || anchors.find(row.event().region()) != null);
                    if (link && !passive) {
                        hits.put(i - first, row.event());
                    }

                    boolean hover = link && row.event() == hovered;
                    boolean firstPart = i == 0 || (row.player()
                            ? !wrappedRows.get(i - 1).player()
                            : wrappedRows.get(i - 1).event() != row.event());
                    boolean lastPart = i + 1 == wrappedRows.size() || (row.player()
                            ? !wrappedRows.get(i + 1).player()
                            : wrappedRows.get(i + 1).event() != row.event());
                    int boxTop = y - (firstPart ? 5 : 2);
                    int boxBottom = y + (lastPart ? 13 : 10);
                    if (row.player()) {
                        int leftEdge = right - Panel.INSET - row.bubbleWidth();
                        textLeft = leftEdge + 8;
                        Panel.Shape.ROUND.fill(g, leftEdge, boxTop, row.bubbleWidth(), boxBottom - boxTop,
                                Panel.alpha(0xff1c5063, opacity), firstPart, lastPart);
                    } else if (link) {
                        Panel.Shape.MEDIUM.fill(g, body + Panel.INSET, boxTop, right - body - 2 * Panel.INSET,
                                boxBottom - boxTop, Panel.alpha(hover ? Panel.TONAL : Panel.FLOATING, opacity),
                                firstPart, lastPart);
                    }

                    var point = playerRows.get(i);
                    if (!passive && point != null && worker == null && rewindLine == null && session.canRewind(point)) {
                        rewindHits.put(i - first, point);
                        boolean over = mx >= right - 30 && mx < right - Panel.INSET && my >= y - 2 && my < y + 10;
                        Panel.Icon.REWIND.draw(g, right - 21, y + 4, over ? Panel.AQUA : muted);
                        if (over) {
                            Panel.tooltip(g, font, Component.translatable("atelier.rewind.title"), mx, my);
                        }
                    }
                    if (link && firstPart) {
                        (foldable.contains(row.event())
                                ? expandedEvent == row.event() ? Panel.Icon.FOLD : Panel.Icon.UNFOLD
                                : Panel.Icon.NEXT).draw(g, right - 21, y + 4, muted);
                    }
                }

                int color = row.color();
                if (row.event() != null) {
                    textLeft = body + 33;
                    if (i == 0 || wrappedRows.get(i - 1).event() != row.event()) {
                        eventIcon(row.event()).draw(g, body + 21, y + 4, Panel.alpha(color, opacity));
                    }
                } else if (i == wrappedRows.size() - 1 && !activity.isBlank()) {
                    boolean stopped = activity.equals(Component.translatable("atelier.paused").getString());
                    if (stopped || awaitingStop || session.busy()) {
                        if (!passive && i >= first + 2
                                && wrappedRows.get(i - 1).text() == FormattedCharSequence.EMPTY) {
                            var above = wrappedRows.get(i - 2);
                            int previousBottom = y - 24 + (above.player() || above.event() != null ? 13 : 8);
                            int nextTop = limit + (queuedRows == 0 ? Panel.GAP : 0);
                            // Balance a short gap without pulling the status away from a short transcript.
                            y = Math.min(y + 2, (previousBottom + nextTop - 8) / 2);
                        }
                        textLeft = body + 23;
                        float pulse = stopped || awaitingStop
                                ? 1f
                                : .6f + .4f * (float) Math.sin(System.nanoTime() / 180_000_000d);
                        color = stopped ? Panel.RED : awaitingStop ? Panel.WARN : Panel.AQUA;
                        g.fill(body + 12, y + 2, body + 16, y + 6, Panel.alpha(color, pulse * opacity));
                    }
                }

                g.text(font, row.text(), textLeft, y, Panel.alpha(color, opacity), false);
            }
            g.disableScissor();
            if (maxScroll > 0) {
                int track = limit - startY;
                int y = startY + (track - 12) * first / maxScroll;
                g.fill(right - 6, y, right - 4, y + 12, muted);
            }
        }
        return queueSpace;
    }

    private Panel.Icon eventIcon(Line line) {
        if (line.worker() != 0) {
            return Panel.Icon.ROBOT;
        }
        if (line.status().equals("permission") || line.status().equals("question") || line.status().equals("expired")) {
            return Panel.Icon.QUESTION;
        }

        if (line.status().equals("skipped")) {
            return Panel.Icon.NEXT;
        }
        if (line.status().equals("denied")) {
            return Panel.Icon.CLOSE;
        }
        if (line.status().equals("plan")) {
            return Panel.Icon.LIST;
        }

        if (line.status().equals("answered") || line.status().equals("decision")) {
            return Panel.Icon.CHECK;
        }
        return line.region() != 0 || line.status().startsWith("scratch:") || line.status().equals("scratchEnded")
                ? Panel.Icon.BOX
                : Panel.Icon.SEND;
    }

    private boolean shownInFooter(Line line) {
        if (passiveRows || worker != null || !line.event()) {
            return false;
        }
        if (prompt != null) {
            return prompt.represents(line);
        }

        return review && line.text()
                .equals(Component.translatable("atelier.design.ready").getString());
    }

    private void rebuildRows(List<Line> lines, int wrapWidth, String partial, String activity, String speaker,
            PersistenceStatus persistence) {
        boolean sameWidth = wrapWidth == cachedWrapWidth;
        List<Row> rows = new ArrayList<>();
        Map<Line, List<Row>> previous = sameWidth ? wrappedByLine : Map.of();
        Map<Line, List<Row>> current = new IdentityHashMap<>();
        playerRows.clear();
        messageRows.clear();

        for (Line line : lines) {
            if (!line.event() && !line.player() && line.text().isBlank()
                    || line == lines.getLast() && shownInFooter(line)) {
                continue;
            }

            var lineRows = previous.get(line);
            if (lineRows == null || persistence != cachedPersistence && line.persistence() != null
                    && line.status().equals("expired")) {
                lineRows = wrapLine(line, wrapWidth, persistence);
            }
            current.put(line, lineRows);
            if (!rows.isEmpty()) {
                rows.add(new Row(FormattedCharSequence.EMPTY, Panel.INK));
            }

            if (line.player()) {
                playerRows.put(rows.size(), line);
            }
            if (!line.event() && !line.text().isBlank()) {
                for (int j = 0; j < lineRows.size(); j++) {
                    messageRows.put(rows.size() + j, line);
                }
            }

            rows.addAll(lineRows);
        }
        if (!partial.isBlank() || !activity.isBlank()) {
            if (!partial.isBlank()) {
                if (!rows.isEmpty()) {
                    rows.add(new Row(FormattedCharSequence.EMPTY, Panel.INK));
                }

                rows.addAll(wrapLine(new Line(speaker, partial, ""), wrapWidth, null));
            }
            if (!activity.isBlank()) {
                if (!rows.isEmpty()) {
                    rows.add(new Row(FormattedCharSequence.EMPTY, Panel.INK));
                }

                addText(rows, activity, wrapWidth - 12, Panel.MUTED);
            }
        }
        if (sameWidth && scroll > 0 && isPrefix(cachedLines, lines)) {
            scroll = Math.max(0, scroll + rows.size() - wrappedRows.size());
        }

        cachedLines = lines;
        cachedPersistence = persistence;
        cachedWrapWidth = wrapWidth;
        cachedLive = partial;
        cachedSpeaker = speaker;
        cachedActivity = activity;
        wrappedRows = List.copyOf(rows);
        wrappedByLine = current;
        foldable.retainAll(current.keySet());
    }

    private static boolean isPrefix(List<Line> prefix, List<Line> values) {
        if (prefix == null || prefix.size() > values.size()) {
            return false;
        }
        for (int index = 0; index < prefix.size(); index++) {
            if (!prefix.get(index).equals(values.get(index))) {
                return false;
            }
        }

        return true;
    }

    private List<Row> wrapLine(Line line, int wrapWidth, PersistenceStatus persistence) {
        var rows = new ArrayList<Row>();
        if (line.event()) {
            if (line.status().equals("plan")) {
                return List.of(new Row(Component.literal(Panel.fit(font, line.text(), Math.max(8, wrapWidth - 22)))
                        .getVisualOrderText(), Panel.AQUA, line, 0));
            }

            boolean failure = line.status().startsWith("tool:");
            int color = failure || line.status().equals("expired")
                    ? Panel.RED
                    : line.status().equals("question")
                            ? Panel.WARN
                            : line.status().equals("skipped") || line.status().equals("denied")
                                    ? Panel.MUTED
                                    : line.status().equals("answered") || line.status().equals("decision")
                                            ? 0xff84d5ab
                                            : line.worker() != 0
                                                    ? Anchors.AI_COLOR
                                                    : line.region() != 0 ? 0xff87bdf8 : Panel.AQUA;
            int width = Math.max(8, wrapWidth - 26);

            for (var part : font.split(line.styled() == null ? Component.literal(line.text()) : line.styled(), width)) {
                rows.add(new Row(part, color, line, 0));
            }
            if (!line.author().isEmpty()) {
                for (var part : font.split(Component.literal(line.author()), width)) {
                    rows.add(new Row(part, Panel.MUTED, line, 0));
                }
            }

            if (failure || rows.size() > 3) {
                foldable.add(line);
            }
            if (expandedEvent != line && rows.size() > 3) {
                rows.subList(3, rows.size()).clear();
            }

            if (failure && expandedEvent == line) {
                for (var part : font.split(Component.translatable("atelier.tool." + line.status().substring(5)),
                        width)) {
                    rows.add(new Row(part, Panel.MUTED, line, 0));
                }
            }

            if (persistence != null && persistence.keptReadOnly(line)) {
                for (var part : font.split(Component.translatable("atelier.team.persist.current"), width)) {
                    rows.add(new Row(part, Panel.AQUA, line, 0));
                }
            }

            return List.copyOf(rows);
        }
        if (line.player()) {
            wrapWidth = Math.max(36, (wrapWidth + 22) * 85 / 100 - 28);
        }

        addText(rows, line.author(), wrapWidth, line.player() ? Panel.AQUA : Panel.MUTED);
        if (line.styled() != null) {
            for (var part : font.split(line.styled(), wrapWidth)) {
                rows.add(new Row(part, Panel.INK));
            }
        } else {
            addText(rows, line.text(), wrapWidth, Panel.INK);
        }

        if (!line.status().isBlank() && (!line.player() || !line.delivered())) {
            addText(rows, line.statusText(), wrapWidth, Panel.WARN);
        }

        if (line.player()) {
            int width = rows.stream().mapToInt(row -> font.width(row.text())).max().orElse(0) + 28;
            rows.replaceAll(row -> new Row(row.text(), row.color(), null, width));
        }
        return List.copyOf(rows);
    }

    private void addText(List<Row> rows, String text, int width, int color) {
        if (!text.isEmpty()) {
            for (var part : font.split(Component.literal(text), width)) {
                rows.add(new Row(part, color));
            }
        }
    }

}
