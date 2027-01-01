package me.bluefunny.atelier.client;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.core.BlockBox;
import net.minecraft.network.chat.Component;

import me.bluefunny.atelier.axiom.AnnotationSpec;
import me.bluefunny.atelier.client.ui.AtelierScreen;
import me.bluefunny.atelier.client.ui.AtelierScreen.Line;
import me.bluefunny.atelier.client.ui.RegionCoordinates;
import me.bluefunny.atelier.protocol.CodexChat;
import me.bluefunny.atelier.protocol.CodexRequests;
import me.bluefunny.atelier.protocol.ConversationStore.PersistenceReceipt;
import me.bluefunny.atelier.protocol.McpServer;
import me.bluefunny.atelier.protocol.ToolArguments;
import me.bluefunny.atelier.protocol.ToolCatalog;
import me.bluefunny.atelier.protocol.ToolRole;
import me.bluefunny.atelier.protocol.Values;

/** Player decisions and temporary assignments live only as long as the owning conversation. */
public final class Team {
    private static final long QUESTION_WAIT_NANOS = 180_000_000_000L;
    private final AtelierSession owner;
    private final Anchors anchors;
    private final List<Agent> agents = new ArrayList<>();
    private final List<Question> questions = new ArrayList<>();
    private final List<Question> detachedAnswers = new ArrayList<>();
    private final List<Delegation> queued = new ArrayList<>();
    private final List<Continuation> deliveries = new ArrayList<>();
    private final Set<Integer> announced = new HashSet<>();
    private int revision;
    private int workEpoch;
    private int acquiringSlots;

    Team(AtelierSession owner) {
        this.owner = owner;
        anchors = owner.anchors();
    }

    public int revision() {
        return revision;
    }

    private List<Agent> tree = List.of();
    private int treeRevision = -1;

    public List<Agent> agents() {
        if (treeRevision != revision) {
            treeRevision = revision;
            var ordered = new ArrayList<Agent>();
            append(ordered, null);
            tree = List.copyOf(ordered);
        }

        return tree;
    }

    private void append(List<Agent> result, Agent parent) {
        for (var a : agents) {
            if (a.parent == parent) {
                if (!a.hidden) {
                    result.add(a);
                }

                append(result, a);
            }
        }
    }

    void reset() {
        cancel();
        agents.clear();
        tree = List.of();
        revision++;
    }

    public Agent agent(int id) {
        return id > 0 && id <= agents.size() ? agents.get(id - 1) : null;
    }

    public Question question() {
        return questions.isEmpty() ? null : questions.getFirst();
    }

    boolean working() {
        return pendingWork() || agents.stream().anyMatch(a -> a.active);
    }

    boolean blocksDelivery() {
        return pendingWork() || agents.stream().anyMatch(a -> a.active && !a.passiveObserver);
    }

    private boolean pendingWork() {
        return owner.nativeAgents.pending() || !questions.isEmpty() || !queued.isEmpty() || acquiringSlots > 0;
    }

    private boolean accessReady() {
        var access = owner.accessReady();
        return owner.siteReadable() && access.isDone() && !access.isCompletedExceptionally();
    }

    boolean references(int id) {
        return !questions.isEmpty() && questions.stream().anyMatch(q -> q.region() == id);
    }

    void clients(List<AtelierSession> list) {
        for (var a : agents) {
            if (a.client != null) {
                list.add(a.client);
            }
        }
    }

    void tick() {
        long now = System.nanoTime();
        for (var q : List.copyOf(questions)) {
            if (!q.valid()) {
                q.cancel();
            } else if (q.scratchRenewal) {
                q.observeRenewalScreen();
            } else if (q.requestId != null && now - q.since > QUESTION_WAIT_NANOS) {
                q.detach();
            }
        }

        var currentAgents = List.copyOf(agents);
        for (var a : currentAgents) {
            if (a.active && !a.validAssignment()) {
                a.complete(false);
            }
            if (now - a.since > 150_000_000_000L) {
                a.detach();
            }

            if (a.success && !a.hidden && !"pending".equals(a.delivery) && now - a.finishedAt >= 2_000_000_000L) {
                a.hidden = true;
                revision++;
            }
            if (a.client != null) {
                a.client.tick();
                if (a.started && a.client != null && !a.client.ready() && !a.client.connecting()) {
                    a.complete(false);
                }
            }
        }
        startQueued();
        for (var d : List.copyOf(deliveries)) {
            d.deliver();
        }
        for (var a : currentAgents) {
            if (a.finishPending && !a.awaitingWork() && (a.client == null || a.client.ready() && !a.client.busy())) {
                a.complete(true);
            }
        }
        announced.removeIf(id -> !owner.results().owns(id));
    }

    void cancel() {
        workEpoch++;
        acquiringSlots = 0;
        for (var q : List.copyOf(questions)) {
            q.cancel();
        }
        for (var d : List.copyOf(queued)) {
            d.cancel("The original delegation ended.");
        }
        for (var a : List.copyOf(agents)) {
            a.complete(false);
        }
        for (var d : deliveries) {
            d.state.accept("cancelled");
        }
        deliveries.clear();
        detachedAnswers.clear();

        announced.clear();
    }

    private AtelierSession recipient(Agent worker) {
        return worker == null ? owner : worker.client;
    }

    void detachRequests(AtelierSession target) {
        for (var q : List.copyOf(questions)) {
            if (recipient(q.worker) == target) {
                if (q.selectionPolicyChange() || q.actionApproval() || q.scratchRenewal) {
                    q.cancel();
                } else {
                    q.detach();
                }
            }
        }
        for (var a : List.copyOf(agents)) {
            if (recipient(a.parent) == target) {
                a.detach();
            }
        }
    }

    private boolean hasActiveChildren(Agent worker) {
        return agents.stream().anyMatch(a -> a.active && a.parent == worker);
    }

    private boolean canReleaseSlot(Agent worker) {
        return agents.stream().anyMatch(a -> a.active && !worker.includes(a) && !hasActiveChildren(a)
                && queued.stream().noneMatch(d -> d.worker == a));
    }

    private void startQueued() {
        for (var request : List.copyOf(queued)) {
            if (!request.valid()) {
                request.cancel("The original delegation or selection changed while waiting for a worker slot.");
            }
        }
        while (!queued.isEmpty() && availableWorkers() > owner.nativeAgents.pendingCount()) {
            var request = queued.removeFirst();
            revision++;
            try {
                delegate(request.worker, request.args, 0, true).whenComplete((result, error) -> {
                    if (error == null) {
                        request.reply.complete(result);
                    } else {
                        request.reply.completeExceptionally(error);
                    }
                });
            } catch (RuntimeException failure) {
                request.reply.completeExceptionally(failure);
            }
        }
    }

    private final class Delegation {
        final Agent worker;
        final JsonObject args;
        final AtelierSession caller;
        final long lease;
        final long access;
        final int privacy;
        final Anchors.Anchor source;
        final long sourceRevision;
        final BlockBox bounds;
        final CompletableFuture<JsonObject> reply = new CompletableFuture<>();

        Delegation(Agent worker, JsonObject args, AtelierSession caller, long lease, long access,
                Anchors.Anchor source, long sourceRevision, BlockBox bounds) {
            this.worker = worker;
            this.args = args;
            this.caller = caller;
            this.lease = lease;
            this.access = access;
            privacy = owner.privacyVersion();
            this.source = source;
            this.sourceRevision = sourceRevision;
            this.bounds = bounds;
        }

        boolean valid() {
            return lease == caller.teamRequestLease() && access == owner.accessGeneration()
                    && privacy == owner.privacyVersion() && accessReady() && source.equals(anchors.find(source.id()))
                    && anchors.here(source) && anchors.revision(source) == sourceRevision && !anchors.hidden(bounds)
                    && (worker == null || worker.active && worker.validAssignment());
        }

        void cancel(String reason) {
            queued.remove(this);
            revision++;
            reply.complete(Values.error(reason));
        }
    }

    private void queueDelivery(Agent worker, Agent source, BlockBox bounds, Supplier<String> task,
            Consumer<String> state) {
        state.accept("pending");
        deliveries.add(new Continuation(worker, source, bounds, task, state));
    }

    private final class Continuation {
        final Agent worker;
        final Agent source;
        final BlockBox bounds;
        final Supplier<String> task;
        final Consumer<String> state;
        final int epoch = workEpoch;
        final int privacy = owner.privacyVersion();
        boolean submitted;

        Continuation(Agent worker, Agent source, BlockBox bounds, Supplier<String> task, Consumer<String> state) {
            this.worker = worker;
            this.source = source;
            this.bounds = bounds;
            this.task = task;
            this.state = state;
        }

        private boolean permitted() {
            return privacy == owner.privacyVersion() && (worker == null || worker.active && worker.validAssignment())
                    && (source == null || source == worker || source.validAssignment())
                    && (bounds == null ? !anchors.hasHidden() : !anchors.hidden(bounds));
        }

        void deliver() {
            var target = recipient(worker);
            if (!permitted() || target == null) {
                deliveries.remove(this);
                state.accept("cancelled");
            } else if (!submitted && target.ready() && !target.constructionPaused() && accessReady()) {
                submitted = target.continueTeam(task.get(), false, this::receipt);
            }
        }

        private void receipt(CodexChat.Delivery result) {
            if (epoch != workEpoch || !permitted()) {
                return;
            }
            deliveries.remove(this);
            if (result == CodexChat.Delivery.ACCEPTED && worker != null) {
                // A new input was accepted. The previous turn's completion no longer finishes this worker.
                worker.finishPending = false;
            }
            state.accept(switch (result) {
                case ACCEPTED -> "accepted";
                case UNKNOWN -> "unknown";
                case REJECTED -> "rejected";
            });
        }
    }

    void claimed(int id) {
        if (announced.add(id)) {
            owner.event(I18n.get("atelier.team.claim", anchors.find(id).title()), id, 0);
        }
    }

    private static String shortText(String text, int limit) {
        if (text.isBlank() || text.length() > limit || text.codePoints()
                .anyMatch(c -> Character.isISOControl(c) || c == 167 || Character.getType(c) == Character.FORMAT)) {
            throw new IllegalArgumentException("Use short plain text, up to " + limit + " characters");
        }

        return text.strip();
    }

    void promptRejected(String reason) {
        owner.event(reason, 0, 0);
    }

    CompletableFuture<CodexRequests.Answer> codexPrompt(CodexRequests.Prompt prompt, Agent worker) {
        if (worker != null && (!worker.active || !worker.validAssignment())) {
            return CompletableFuture.completedFuture(null);
        }
        if (questions.size() >= CodexRequests.MAX_PENDING) {
            promptRejected("The Atelier question queue is full. Resolve earlier questions first.");
            return CompletableFuture.completedFuture(null);
        }
        var q = new Question(worker, prompt);
        questions.add(q);
        revision++;
        q.record("question", "");
        q.nativeReply.whenComplete((answer, error) -> {
            if (questions.remove(q)) {
                q.record("expired", "");
                revision++;
            }
        });

        return q.nativeReply;
    }

    public enum AdjustmentState {
        PENDING,
        APPLYING,
        ACCEPTED,
        REJECTED,
        INVALID
    }

    private enum SelectionPolicy {
        PERSIST("persist", "persistent"),
        PROMOTE("promote", "adopted"),
        READ_ONLY("read_only", "readOnly");

        final String op;
        final String receipt;

        SelectionPolicy(String op, String receipt) {
            this.op = op;
            this.receipt = receipt;
        }
    }

    private final class ConsentBatch {
        private final List<Question> items = new ArrayList<>();
        private List<Question> pending = List.of();
        private Line entry;
        private boolean submitting;

        boolean compatible(Question next) {
            return !submitting && items.size() < CodexRequests.MAX_PENDING
                    && pending.stream().allMatch(item -> !item.conflicts(next));
        }

        Component title() {
            return Component.translatable("atelier.decision.batch", pending.isEmpty() ? items.size() : pending.size());
        }

        void record() {
            pending = items.stream().filter(q -> q.status.equals("question")).toList();
            var item = items.getFirst();
            boolean waiting = !pending.isEmpty();
            boolean answered = items.stream().anyMatch(q -> q.status.equals("answered"));
            String status = waiting ? "question" : answered ? "decision" : "expired";
            Component display = items.size() > 1
                    ? title()
                    : waiting ? item.itemLabel() : Component.literal(item.summary);
            var response = new StringBuilder();
            for (var q : items) {
                if (!q.response.isEmpty()) {
                    if (!response.isEmpty()) {
                        response.append('\n');
                    }
                    if (items.size() > 1) {
                        response.append(q.summary).append(": ");
                    }
                    response.append(q.response);
                }
            }
            var next = new Line(response.toString(), display.getString(), status, false, 0, 0, true, display);
            owner.questionLine(entry, next);
            entry = next;
        }
    }

    public final class Question {
        private final long since;
        private final String requestId;
        private final int privacyAtRequest = owner.privacyVersion();
        private final int epochAtRequest = workEpoch;
        private boolean detached;
        private JsonObject detachedAnswer;
        private String delivery;
        private Line entry;
        private PersistenceReceipt persistence;
        private final String summary;
        private ConsentBatch batch;
        private String status;
        private String response;
        private AdjustmentState adjustment;
        private Anchors.Anchor committed;
        private long committedRevision;

        public boolean represents(Line line) {
            return (batch == null ? entry : batch.entry) == line
                    || persistence != null && persistence.equals(line.persistence());
        }

        public boolean skippable() {
            return scratchRenewal || !approval && region == 0;
        }

        private void record(String status, String response) {
            if (batch != null) {
                this.status = status;
                this.response = response;
                batch.record();
                return;
            }

            // The full native approval payload exists only in the live prompt.
            String title = summary == null ? text : summary;
            var display = actionApproval() || approval && nativeRequest() ? Component.literal(title) : label();
            if (summary != null && status.equals("answered")) {
                status = "decision";
            }

            var next = new Line(response, title, status, false, 0, 0, true, display, false, "", persistence);
            owner.questionLine(entry, next);
            if (worker != null && worker.client != null) {
                worker.client.questionLine(entry, next);
            }

            entry = next;
        }

        private final CompletableFuture<CodexRequests.Answer> nativeReply;
        private boolean free = true;
        private boolean approval;
        private final boolean scratchRenewal;
        private AtelierScreen renewalScreen;
        private final BooleanSupplier renewalValid;
        private final BooleanSupplier consent;
        private final BooleanSupplier updateLease;
        private final Supplier<CompletableFuture<JsonObject>> changeProtection;
        private final Supplier<CompletableFuture<JsonObject>> applyReviewed;

        public boolean actionApproval() {
            return applyReviewed != null;
        }

        public boolean approval() {
            return approval || region != 0;
        }

        public boolean free() {
            return free;
        }

        public boolean nativeRequest() {
            return nativeReply != null;
        }

        Question(Agent worker, CodexRequests.Prompt prompt) {
            this.worker = worker;
            since = 0;
            requestId = null;
            scratchRenewal = false;
            renewalValid = null;
            consent = null;
            updateLease = null;
            changeProtection = null;
            applyReviewed = null;
            reply = null;
            region = 0;
            revisionAtRequest = 0;
            bounds = proposed = null;
            target = null;
            stash = false;
            selectionPolicy = null;
            free = prompt.free();
            approval = !prompt.type().equals("input");
            summary = approval ? I18n.get("atelier.prompt." + prompt.type()) : null;
            nativeReply = new CompletableFuture<>();
            text = I18n.get("atelier.prompt." + prompt.type()) + "\n" + prompt.detail();
            if (prompt.type().equals("input")) {
                choices.addAll(prompt.choices());
            } else {
                choices.add(I18n.get("atelier.prompt.accept"));
                choices.add(I18n.get("atelier.prompt.deny"));
            }
        }

        private final Agent worker;
        private final String text;
        private final int region;
        private final long revisionAtRequest;
        private final BlockBox bounds;
        private final BlockBox proposed;
        private final Anchors.Anchor target;
        private final boolean stash;
        private final SelectionPolicy selectionPolicy;
        private Anchors.Task readOnlyTask;
        private final List<String> choices = new ArrayList<>();
        private CompletableFuture<JsonObject> reply;
        private String draft = "";

        Question(String summary, String text, BlockBox bounds, Supplier<CompletableFuture<JsonObject>> apply) {
            worker = null;
            scratchRenewal = false;
            renewalValid = null;
            changeProtection = null;
            applyReviewed = Objects.requireNonNull(apply);
            nativeReply = null;
            reply = new CompletableFuture<>();
            since = System.nanoTime();
            requestId = null;
            this.summary = summary;
            region = 0;
            target = null;
            revisionAtRequest = 0;
            this.bounds = bounds;
            proposed = null;
            stash = false;
            selectionPolicy = null;
            consent = owner.consentLease();
            updateLease = null;
            free = false;
            approval = true;
            this.text = text;
            choices.add(I18n.get("atelier.prompt.accept"));
            choices.add(I18n.get("atelier.prompt.deny"));
        }

        Question(Agent worker, JsonObject args, String op, BooleanSupplier renewalValid,
                Supplier<CompletableFuture<JsonObject>> changeProtection) {
            this.worker = worker;
            scratchRenewal = op.equals("scratch_renew");
            this.renewalValid = renewalValid;
            this.changeProtection = changeProtection;
            applyReviewed = null;
            nativeReply = null;
            reply = new CompletableFuture<>();
            boolean renewal = renewalValid != null;
            since = renewal ? 0 : System.nanoTime();
            requestId = renewal ? null : UUID.randomUUID().toString();
            boolean resize = op.equals("resize");
            boolean update = op.equals("update");
            summary = op.equals("ask") ? null : I18n.get("atelier.decision." + op);
            region = renewal || op.equals("ask") || changeProtection != null || update
                    ? 0
                    : Values.integer(args, "region", 0, 1, Integer.MAX_VALUE);
            target = anchors.find(region);
            revisionAtRequest = target == null ? 0 : anchors.revision(target);
            bounds = update
                    ? ToolArguments.updateArea(args)
                    : changeProtection != null
                            ? Values.box(args.getAsJsonObject("previous"))
                            : target == null ? null : target.bounds();
            proposed = resize ? adjustedBounds(bounds, args) : null;
            stash = op.equals("stash");
            selectionPolicy = switch (op) {
                case "read_only" -> SelectionPolicy.READ_ONLY;
                case "persist" -> SelectionPolicy.PERSIST;
                case "promote" -> SelectionPolicy.PROMOTE;
                default -> null;
            };
            consent = region != 0 || update || changeProtection != null ? owner.consentLease() : null;
            updateLease = update ? owner.results().updateLease(bounds) : null;
            if (renewal) {
                free = false;
                approval = true;
                text = Values.required(args, "question");
                choices.add(I18n.get(scratchRenewal ? "atelier.scratch.renew" : "atelier.repair.extend"));
                choices.add(I18n.get(scratchRenewal ? "atelier.prompt.deny" : "atelier.repair.stop"));
                return;
            }

            if (op.equals("protection")) {
                free = false;
                approval = true;
                text = Values.required(args, "question");
                choices.add(I18n.get("atelier.prompt.accept"));
                choices.add(I18n.get("atelier.prompt.deny"));
                return;
            }
            if (update) {
                if (!valid()) {
                    throw new IllegalStateException("The update requires a current writable claim for this area.");
                }

                free = false;
                approval = true;
                text = itemLabel().getString();
                choices.add(I18n.get("atelier.update.allow"));
                choices.add(I18n.get("gui.cancel"));
                return;
            }
            if (stash) {
                if (worker != null || !anchors.canStash(target)) {
                    throw new IllegalArgumentException("Only the main agent can request a visible parent selection");
                }

                text = I18n.get("atelier.stash.question", target.title());
                choices.add(I18n.get("atelier.stash.accept"));
                choices.add(I18n.get("gui.cancel"));
                return;
            }
            if (selectionPolicyChange()) {
                if (selectionPolicy == SelectionPolicy.READ_ONLY) {
                    readOnlyTask = owner.results().controllingTask(region);
                }
                if (worker != null || !valid()) {
                    throw new IllegalArgumentException(switch (selectionPolicy) {
                        case PERSIST ->
                            "The lead must choose a visible, unlocked, non-persistent read-only parent selection.";
                        case PROMOTE -> "The lead must choose a visible, unlocked, unadopted AI parent selection.";
                        case READ_ONLY ->
                            "Choose an idle writable parent or one claimed by this job, not already scheduled.";
                    });
                }
                free = false;
                text = selectionPolicyPrompt();
                choices.add(I18n.get(readOnlyTask == null
                        ? "atelier.team." + op + ".accept"
                        : "atelier.team.read_only.schedule"));
                choices.add(I18n.get("gui.cancel"));
                return;
            }
            if (resize) {
                if (target == null || !valid()) {
                    throw new IllegalArgumentException(
                            "Adjust only a controlled parent, keeping child areas and respecting other claims.");
                }

                adjustment = AdjustmentState.PENDING;
                text = itemLabel().getString();
                choices.add(I18n.get("atelier.team.resize.accept"));
                choices.add(I18n.get("atelier.team.resize.reject"));
                return;
            }

            text = shortText(Values.required(args, "question"), 120);
            if (op.equals("permission")) {
                if (worker != null) {
                    throw new IllegalArgumentException("Only the lead can request changes to selection permissions.");
                }
                if (target == null || !anchors.here(target) || anchors.hidden(bounds)) {
                    throw new IllegalArgumentException("Selection unavailable. Check current context for visible IDs.");
                }
                if (anchors.parent(target) != 0) {
                    throw new IllegalArgumentException(
                            "Request permission for the parent selection, not its child ID.");
                }
                if (!anchors.readOnly(target)) {
                    throw new IllegalArgumentException("This selection is already writable. Check its claim status.");
                }
                if (!anchors.canSetPermission(target, Anchors.Permission.WRITE)
                        || owner.conversations().linked(region) != null) {
                    throw new IllegalStateException("Use a stable, unclaimed parent not linked to a conversation.");
                }

                choices.add(I18n.get("atelier.team.allow"));
                choices.add(I18n.get("atelier.team.deny"));
            } else if (args.has("choices")) {
                var values = args.getAsJsonArray("choices");
                if (values.size() > ToolCatalog.MAX_QUESTION_CHOICES) {
                    throw new IllegalArgumentException(
                            "Provide up to " + ToolCatalog.MAX_QUESTION_CHOICES + " choices.");
                }

                for (var choice : values) {
                    choices.add(shortText(choice.getAsString(), 40));
                }
            }
        }

        private String selectionPolicyPrompt() {
            String title = target.title();
            String dimension = target.worldName();
            String heading;
            String effects;
            if (selectionPolicy == SelectionPolicy.READ_ONLY) {
                heading = I18n.get(readOnlyTask == null
                        ? "atelier.team.read_only.now"
                        : "atelier.team.read_only.after", title, dimension);
                effects = I18n.get(target.ai() && !anchors.adopted(target)
                        ? "atelier.team.persist.own"
                        : "atelier.team.persist.all");
                return heading + "\n" + effects + "\n" + I18n.get("atelier.team.read_only.scope");
            }
            if (selectionPolicy == SelectionPolicy.PERSIST) {
                heading = I18n.get("atelier.team.persist.question", title, dimension);
                effects = I18n.get(target.ai() && !anchors.adopted(target)
                        ? "atelier.team.persist.own"
                        : "atelier.team.persist.all");
            } else {
                heading = I18n.get("atelier.team.promote.question", title, dimension);
                effects = I18n.get(anchors.readOnly(target)
                        ? "atelier.team.promote.read_only"
                        : "atelier.team.promote.writable")
                        + "\n" + I18n.get(anchors.persistent(target)
                                ? "atelier.team.promote.persistent"
                                : "atelier.team.promote.temporary");
            }

            return heading + "\n" + effects + "\n" + I18n.get("atelier.team.selection_policy.no_claim");
        }

        public boolean selectionPolicyChange() {
            return selectionPolicy != null;
        }

        private static Component range(BlockBox box) {
            return Component.empty()
                    .append(RegionCoordinates.point(box.min())).append(" → ")
                    .append(RegionCoordinates.point(box.max()));
        }

        public Component label() {
            return batch != null && batch.items.size() > 1 ? batch.title() : itemLabel();
        }

        public Component itemLabel() {
            if (updateLease != null) {
                return Component.translatable("atelier.update.confirm", range(bounds));
            }
            if (proposed != null) {
                return Component.translatable("atelier.team.resize.target", target.title(), range(bounds),
                        range(proposed));
            }
            if (stash || selectionPolicyChange()) {
                return Component.literal(text).append("\n").append(range(bounds));
            }
            return Component.literal(text);
        }

        public List<Question> batch() {
            return batch == null ? List.of() : batch.pending;
        }

        public boolean batchSubmitting() {
            return batch != null && batch.submitting;
        }

        public boolean answerBatch(List<Question> shown, Collection<Question> selected, boolean approve) {
            if (this != question() || batch == null || batch.submitting || selected.isEmpty()
                    || !batch.pending.equals(shown) || !shown.containsAll(selected)) {
                return false;
            }

            batch.submitting = true;
            revision++;
            var decisions = shown.stream().filter(selected::contains).toList();
            CompletableFuture<Void> next = CompletableFuture.completedFuture(null);
            for (var item : decisions) {
                next = next.thenCompose(ignored -> {
                    item.resolve(approve ? 0 : 1, false);
                    return item.reply.handle((result, failure) -> null);
                });
            }
            next.whenComplete((ignored, failure) -> {
                batch.submitting = false;
                revision++;
            });
            return true;
        }

        private boolean conflicts(Question other) {
            return region == other.region || overlap(bounds, other.bounds)
                    || overlap(proposed, other.bounds) || overlap(bounds, other.proposed)
                    || overlap(proposed, other.proposed);
        }

        private boolean overlap(BlockBox first, BlockBox second) {
            if (first == null || second == null) {
                return false;
            }

            var min = first.min();
            var max = first.max();
            var otherMin = second.min();
            var otherMax = second.max();
            return min.getX() <= otherMax.getX() && otherMin.getX() <= max.getX()
                    && min.getY() <= otherMax.getY() && otherMin.getY() <= max.getY()
                    && min.getZ() <= otherMax.getZ() && otherMin.getZ() <= max.getZ();
        }

        public int region() {
            return region;
        }

        public BlockBox originalBounds() {
            return bounds;
        }

        public BlockBox proposedBounds() {
            return proposed;
        }

        public long selectionRevision() {
            return revisionAtRequest;
        }

        public AdjustmentState adjustmentState() {
            if (adjustment == null || adjustment == AdjustmentState.INVALID) {
                return adjustment;
            }
            if (adjustment == AdjustmentState.PENDING || adjustment == AdjustmentState.APPLYING && committed == null) {
                return valid() ? adjustment : AdjustmentState.INVALID;
            }
            if (!requestValid() || anchors.hidden(bounds) || anchors.hidden(proposed)) {
                return AdjustmentState.INVALID;
            }

            var current = anchors.find(region);
            boolean rejected = adjustment == AdjustmentState.REJECTED;
            return current != null && current == (rejected ? target : committed) && anchors.here(current)
                    && anchors.revision(current) == (rejected ? revisionAtRequest : committedRevision)
                            ? adjustment
                            : AdjustmentState.INVALID;
        }

        public String text() {
            return text;
        }

        public String draft() {
            return draft;
        }

        public void draft(String value) {
            draft = value;
        }

        public List<String> choices() {
            return List.copyOf(choices);
        }

        private boolean requestValid() {
            return epochAtRequest == workEpoch && (consent == null || consent.getAsBoolean());
        }

        private boolean valid() {
            if (!requestValid() || worker != null && (!worker.active || !worker.validAssignment())) {
                return false;
            }
            if (renewalValid != null) {
                return renewalValid.getAsBoolean();
            }
            if (updateLease != null) {
                return updateLease.getAsBoolean() && !owner.design().hasDraft()
                        && agents.stream().noneMatch(a -> a.active && overlap(a.bounds, bounds));
            }
            if (changeProtection != null) {
                return !anchors.hidden(bounds);
            }
            if (actionApproval()) {
                return !reply.isDone() && System.nanoTime() - since < QUESTION_WAIT_NANOS
                        && (bounds == null || !anchors.hidden(bounds));
            }
            if (region == 0) {
                return true;
            }

            var a = anchors.find(region);
            if (a == null || a != target || !bounds.equals(a.bounds()) || anchors.revision(a) != revisionAtRequest) {
                return false;
            }
            if (stash) {
                return anchors.canStash(a);
            }
            if (selectionPolicy == SelectionPolicy.READ_ONLY) {
                return owner.results().canRequestReadOnly(a, readOnlyTask);
            }
            if (selectionPolicyChange()) {
                return anchors.canStash(a) && !anchors.locked(a) && !selectionPolicyApplied()
                        && (selectionPolicy == SelectionPolicy.PERSIST ? anchors.readOnly(a) : a.ai());
            }
            if (proposed != null) {
                return worker == null && owner.results().controls(region)
                        && anchors.canResize(a, proposed, owner.identity);
            }

            var linked = owner.conversations().linked(region);
            return anchors.here(a) && anchors.readOnly(a) && anchors.canSetPermission(a, Anchors.Permission.WRITE)
                    && !anchors.hidden(bounds) && (linked == null || linked == owner);
        }

        private boolean selectionPolicyApplied() {
            return switch (selectionPolicy) {
                case PERSIST -> anchors.persistent(target);
                case PROMOTE -> anchors.adopted(target);
                case READ_ONLY -> anchors.readOnly(target);
            };
        }

        private boolean selectionPolicyCurrent() {
            return requestValid() && anchors.canStash(target) && !anchors.locked(target)
                    && anchors.revision(target) == committedRevision && selectionPolicyApplied();
        }

        private JsonObject currentReceipt(JsonObject result) {
            if (selectionPolicyChange() && result != null && Values.flag(result, selectionPolicy.receipt, false)
                    && !selectionPolicyCurrent()) {
                return Values.error("The approved selection or access changed. Refresh context.");
            }
            return result;
        }

        private void applySelectionPolicy(int index, JsonObject answer) {
            answer.addProperty("op", selectionPolicy.op);
            answer.addProperty("region", region);
            if (index != 0) {
                finishSelectionPolicy(index, answer, false);
                return;
            }

            if (readOnlyTask != null) {
                owner.results().onCompletionReadOnly(target, consent);
                answer.addProperty("scheduled", true);
                finishSelectionPolicy(index, answer, true);
                return;
            }

            var previous = owner.accessReady();
            boolean changed = switch (selectionPolicy) {
                case PERSIST -> anchors.setPersistent(target, true);
                case PROMOTE -> anchors.promote(target);
                case READ_ONLY -> {
                    anchors.permission(target, Anchors.Permission.READ);
                    yield anchors.readOnly(target);
                }
            };
            var access = owner.accessReady();
            if (!changed || access == previous) {
                finishSelectionPolicy(index, answer, false);
                return;
            }

            committedRevision = anchors.revision(target);
            access.whenCompleteAsync((ignored, failure) -> finishSelectionPolicy(index, answer,
                    failure == null && access == owner.accessReady() && owner.consentReady()
                            && selectionPolicyCurrent()),
                    Minecraft.getInstance());
        }

        private void finishSelectionPolicy(int index, JsonObject answer, boolean confirmed) {
            boolean failed = index == 0 && !confirmed;
            record(responseStatus(index, false, failed),
                    responseText(index, Values.required(answer, "answer"), failed));
            if (failed) {
                reply.complete(Values.error("The selection change was not confirmed. Refresh context."));
            } else {
                answer.addProperty(selectionPolicy.receipt, confirmed && readOnlyTask == null);
                reply.complete(answer);
            }
        }

        private String responseText(int index, String text, boolean failed) {
            if (!failed) {
                return index == 0 && selectionPolicy == SelectionPolicy.PERSIST
                        ? I18n.get("atelier.team.persist.confirmed")
                        : text;
            }
            return (selectionPolicyChange() ? I18n.get("atelier.question.expired") : text)
                    + "\n" + I18n.get("atelier.question.failed");
        }

        private String responseStatus(int index, boolean skipped, boolean failed) {
            return failed
                    ? "expired"
                    : selectionPolicyChange() && index != 0
                            ? "denied"
                            : skipped ? "skipped" : "answered";
        }

        void detach() {
            if (requestId == null || detached || reply.isDone()) {
                return;
            }
            var pending = new JsonObject();
            pending.addProperty("waitingForPlayer", true);
            pending.addProperty("question", requestId);
            pending.addProperty("next",
                    "Wait for the answer to this question. Do not ask again or assume permission.");
            detached = true;
            reply.complete(pending);
        }

        private void observeRenewalScreen() {
            if (this != question()) {
                return;
            }
            var screen = Minecraft.getInstance().gui.screen();
            boolean active = owner.conversations().active() == owner;
            if (renewalScreen != null && (!active || screen != renewalScreen)) {
                cancel("The scratch renewal prompt was closed without approval.");
            } else if (active && screen instanceof AtelierScreen chat) {
                renewalScreen = chat;
            }
        }

        void cancel() {
            cancel(scratchRenewal ? "Scratch renewal approval expired." : "The question has expired. Refresh context.");
        }

        private void cancel(String reason) {
            if (!questions.remove(this)) {
                return;
            }
            if (adjustment != null) {
                adjustment = AdjustmentState.INVALID;
            }
            record("expired", I18n.get("atelier.question.expired"));
            revision++;
            if (nativeReply != null) {
                nativeReply.complete(null);
            } else {
                var expired = Values.error(reason);
                if (detached && requestValid()) {
                    detachedAnswer = expired;
                    delivery = "available";
                    detachedAnswers.add(this);
                }
                reply.complete(expired);
            }
        }

        public void skip() {
            if (this == question() && skippable()) {
                resolve(-1, true);
            }
        }

        public void answer(int index) {
            if (this != question()) {
                return;
            }
            if (batch == null) {
                resolve(index, false);
            } else if (batch.pending.size() == 1 && (index == 0 || index == 1)) {
                answerBatch(batch.pending, batch.pending, index == 0);
            }
        }

        private void resolve(int index, boolean skipped) {
            if (!questions.contains(this)) {
                return;
            }
            if (!valid()) {
                cancel();
                return;
            }
            if (!skipped && (index >= choices.size()
                    || index < 0 && (index != -1 || !free || !skippable() || draft.isBlank()))) {
                return;
            }
            if (index == 0 && consent != null && !owner.consentReady()) {
                cancel();
                return;
            }

            var text = skipped ? I18n.get("atelier.question.skipped") : index < 0 ? draft.strip() : choices.get(index);
            if (adjustment != null) {
                adjustment = index == 0 ? AdjustmentState.APPLYING : AdjustmentState.REJECTED;
            }
            questions.remove(this);
            revision++;
            if (!selectionPolicyChange()) {
                record(skipped ? "skipped" : "answered", text);
            }
            if (renewalValid != null) {
                if (scratchRenewal && index != 0) {
                    reply.complete(Values.error(skipped
                            ? "The player skipped scratch renewal."
                            : "The player declined scratch renewal."));
                    return;
                }
                var decision = new JsonObject();
                decision.addProperty("extend", index == 0);
                reply.complete(decision);
                return;
            }
            if (nativeReply != null) {
                nativeReply.complete(skipped ? CodexRequests.Answer.skipped() : new CodexRequests.Answer(index, text));
                return;
            }

            if (detached) {
                reply = new CompletableFuture<>();
                delivery = "pending";
                detachedAnswers.add(this);
            }

            int epoch = workEpoch;
            reply.whenComplete((result, failure) -> {
                if (epoch != workEpoch) {
                    return;
                }
                boolean failed = failure != null || result == null || result.has("error");
                if (adjustment == AdjustmentState.APPLYING) {
                    adjustment = failed ? AdjustmentState.INVALID : AdjustmentState.ACCEPTED;
                }
                boolean recordFailure = failed && !selectionPolicyChange();
                if (!recordFailure && !detached) {
                    return;
                }
                String response = responseText(index, text, failed);
                String status = responseStatus(index, skipped, failed);
                if (recordFailure) {
                    record(status, response);
                }
                if (detached) {
                    detachedAnswer = result;
                    if (privacyAtRequest != owner.privacyVersion()) {
                        delivery = "cancelled";
                    } else if (recipient(worker) != null) {
                        queueDelivery(worker, worker, bounds,
                                () -> "[Atelier] 继续原任务。问题 " + requestId + " " + this.text + "\n玩家回复 " + text
                                        + "\n执行回执 " + currentReceipt(result),
                                state -> {
                                    delivery = state;
                                    if (!state.equals("pending")) {
                                        record(status, state.equals("accepted")
                                                ? response
                                                : response + "\n" + I18n.get("atelier.question.undelivered"));
                                    }
                                });
                    } else {
                        delivery = "available";
                        record(status, response);
                    }
                }
            });

            var answer = new JsonObject();
            answer.addProperty("answer", text);
            if (skipped) {
                answer.addProperty("skipped", true);
                answer.addProperty("next", "Continue without an answer. No permission has been granted.");
            }

            if (actionApproval()) {
                if (index != 0) {
                    answer.addProperty("allowed", false);
                    reply.complete(answer);
                } else {
                    CompletableFuture.completedFuture(null).thenCompose(ignored -> applyReviewed.get())
                            .whenCompleteAsync((receipt, failure) -> {
                                if (failure != null) {
                                    reply.complete(Values.error(AtelierSession.describe(failure)));
                                } else if (receipt == null) {
                                    reply.complete(Values.error("No confirmed result. Check before retrying."));
                                } else {
                                    reply.complete(receipt);
                                }
                            }, Minecraft.getInstance());
                }
                return;
            }
            if (changeProtection != null) {
                if (index != 0) {
                    answer.addProperty("allowed", false);
                    reply.complete(answer);
                } else {
                    changeProtection.get().whenComplete((receipt, failure) -> reply
                            .complete(failure == null ? receipt : Values.error(AtelierSession.describe(failure))));
                }

                return;
            }
            if (updateLease != null) {
                if (index != 0) {
                    answer.addProperty("allowed", false);
                    reply.complete(answer);
                } else {
                    owner.results().updateArea(bounds).whenComplete((result, error) -> reply
                            .complete(error == null ? result : Values.error(AtelierSession.describe(error))));
                }

                return;
            }
            if (stash) {
                if (index != 0) {
                    answer.addProperty("saved", false);

                    reply.complete(answer);
                    return;
                }
                owner.link().call("selection_stash", anchors.stash(target)).whenComplete((result, error) -> {
                    boolean saved = error == null && Values.flag(result, "saved", false);
                    reply.complete(saved ? result : Values.error("Selection save was not confirmed."));
                });
                return;
            }
            if (selectionPolicyChange()) {
                applySelectionPolicy(index, answer);
                return;
            }
            if (region != 0) {
                if (index == 0 && proposed != null) {
                    owner.results().resize(region, proposed, () -> valid() && owner.consentReady())
                            .thenCompose(selection -> {
                                committed = anchors.find(region);
                                committedRevision = anchors.revision(committed);
                                answer.add("selection", selection);
                                answer.addProperty("allowed", true);
                                return owner.accessReady();
                            }).whenComplete((ignored, failure) -> reply
                                    .complete(
                                            failure == null ? answer : Values.error(AtelierSession.describe(failure))));
                    return;
                }
                if (index == 0) {
                    anchors.permission(anchors.find(region), Anchors.Permission.WRITE);
                }

                answer.addProperty("allowed", index == 0);
            }
            if (region != 0 && index == 0) {
                owner.accessReady().whenComplete((ignored, failure) -> reply
                        .complete(failure == null ? answer : Values.error("Server did not confirm access.")));
            } else {
                reply.complete(answer);
            }
        }
    }

    static BlockBox adjustedBounds(BlockBox old, JsonObject args) {
        if (old == null || args.has("area") == args.has("faces")) {
            throw new IllegalArgumentException("Provide a valid region and exactly one of area or faces.");
        }
        if (args.has("area")) {
            var area = args.getAsJsonObject("area");
            if (!area.has("from") || !area.has("to")) {
                throw new IllegalArgumentException("Provide both from and to.");
            }

            return Values.box(area);
        }
        var faces = args.getAsJsonObject("faces");
        if (faces.isEmpty()
                || !Set.of("west", "east", "down", "up", "north", "south").containsAll(faces.keySet())) {
            throw new IllegalArgumentException("Use signed face offsets: west east down up north south.");
        }

        var min = old.min().offset(-amount(faces, "west"), -amount(faces, "down"), -amount(faces, "north"));
        var max = old.max().offset(amount(faces, "east"), amount(faces, "up"), amount(faces, "south"));
        if (min.getX() > max.getX() || min.getY() > max.getY() || min.getZ() > max.getZ()) {
            throw new IllegalArgumentException("Opposite faces cannot cross.");
        }

        return BlockBox.of(min, max);
    }

    private static int amount(JsonObject faces, String key) {
        return Values.integer(faces, key, 0, -60000000, 60000000);
    }

    CompletableFuture<JsonObject> confirmProtection(String name, JsonObject request,
            Supplier<CompletableFuture<JsonObject>> apply) {
        var args = new JsonObject();
        boolean create = !request.has("previous");
        args.add("previous", request.get(create ? "proposed" : "previous"));
        var next = request.has("proposed")
                ? Question.range(Values.box(request.getAsJsonObject("proposed"))).getString()
                : I18n.get("atelier.protection.none");
        String question = create
                ? I18n.get("atelier.protection.create", name, next)
                : I18n.get("atelier.protection.confirm", name,
                        Question.range(Values.box(request.getAsJsonObject("previous"))).getString(), next);
        args.addProperty("question", question);
        return ask(null, args, "protection", null, apply);
    }

    CompletableFuture<JsonObject> confirmEntities(JsonObject preview, Supplier<CompletableFuture<JsonObject>> apply) {
        var patch = EntityQuestion.format(preview);
        return confirmAction("atelier.decision.entities", patch.text(), patch.bounds(), apply);
    }

    CompletableFuture<JsonObject> confirmAnnotation(JsonObject preview, Supplier<CompletableFuture<JsonObject>> apply) {
        String operation = Values.required(preview, "operation");
        var message = new StringBuilder(I18n.get("atelier.annotation.confirm",
                I18n.get("atelier.annotation.op." + operation), Values.id(preview, "id")));
        if (preview.has("revision")) {
            message.append('\n').append(I18n.get("atelier.annotation.revision", Values.whole(preview, "revision", 0)));
        }
        BlockBox bounds = null;
        for (var phase : List.of("before", "after")) {
            if (!preview.has(phase)) {
                continue;
            }
            var note = AnnotationSpec.parse(preview.getAsJsonObject(phase));
            bounds = note.bounds();
            message.append('\n').append(I18n.get("atelier.annotation." + phase,
                    I18n.get("atelier.annotation.kind." + note.mode()), Question.range(bounds).getString()));
            var config = note.config();
            for (var field : config.entrySet()) {
                String key = field.getKey();
                if (key.equals("mode") || key.equals("points") && note.points().size() == 1) {
                    continue;
                }
                message.append('\n').append(I18n.get("atelier.annotation.field." + key, field.getValue().toString()));
            }
        }
        message.append('\n').append(I18n.get("atelier.annotation.visible"));
        return confirmAction("atelier.decision.annotation", message.toString(), bounds, apply);
    }

    CompletableFuture<JsonObject> confirmBlueprint(String text, Supplier<CompletableFuture<JsonObject>> apply) {
        return confirmAction("atelier.decision.blueprint", text, null, apply);
    }

    private CompletableFuture<JsonObject> confirmAction(String summary, String text, BlockBox bounds,
            Supplier<CompletableFuture<JsonObject>> apply) {
        requireQuestionCapacity();
        var question = new Question(I18n.get(summary), text, bounds, apply);
        if (!question.valid()) {
            return CompletableFuture.completedFuture(Values.error("Player approval is unavailable. Refresh context."));
        }
        return enqueue(question);
    }

    CompletableFuture<JsonObject> renewRepairs(int rounds, int count, BooleanSupplier valid) {
        var args = new JsonObject();
        args.addProperty("question", I18n.get("atelier.repair.renew", rounds, count));
        return ask(null, args, "renewal", valid, null);
    }

    CompletableFuture<JsonObject> renewScratch(Agent worker, int number, boolean allocated, BooleanSupplier valid) {
        requireQuestionCapacity();
        var args = new JsonObject();
        args.addProperty("question", I18n.get(allocated ? "atelier.scratch.renew_plot" : "atelier.scratch.renew_queue",
                number));
        var question = new Question(worker, args, "scratch_renew", valid, null);
        if (!question.valid()) {
            return CompletableFuture.completedFuture(Values.error("Scratch renewal approval expired."));
        }
        return enqueue(question);
    }

    private CompletableFuture<JsonObject> ask(Agent worker, JsonObject args, String op) {
        return ask(worker, args, op, null, null);
    }

    private CompletableFuture<JsonObject> ask(Agent worker, JsonObject args, String op,
            BooleanSupplier renewalValid, Supplier<CompletableFuture<JsonObject>> changeProtection) {
        requireQuestionCapacity();
        return enqueue(new Question(worker, args, op, renewalValid, changeProtection));
    }

    private void requireQuestionCapacity() {
        if (questions.size() >= CodexRequests.MAX_PENDING) {
            throw new IllegalArgumentException("The question queue is full (" + CodexRequests.MAX_PENDING
                    + " pending). Resolve earlier questions first.");
        }
    }

    private CompletableFuture<JsonObject> enqueue(Question q) {
        if (q.selectionPolicy == SelectionPolicy.PERSIST) {
            q.persistence = owner.persistenceReceipt(UUID.fromString(q.requestId), q.target);
        }
        if (q.stash || q.proposed != null) {
            var previous = questions.isEmpty() ? null : questions.getLast().batch;
            q.batch = previous != null && previous.compatible(q) ? previous : new ConsentBatch();
            q.batch.items.add(q);
        }
        questions.add(q);
        revision++;
        q.record("question", "");
        if (q.scratchRenewal) {
            q.observeRenewalScreen();
        }
        return q.reply;
    }

    CompletableFuture<JsonObject> call(Agent worker, JsonObject args) {
        if (worker != null && !worker.active) {
            throw new IllegalStateException("Assignment expired");
        }
        String op = Values.required(args, "op");
        if (op.equals("title")) {
            if (worker != null) {
                throw new IllegalStateException("Only the lead may name a conversation");
            }
            if (owner.usesDefaultTitle()) {
                owner.title(shortText(Values.required(args, "name"), 24));
            }

            var result = new JsonObject();
            result.addProperty("name", owner.title());
            return CompletableFuture.completedFuture(result);
        }
        switch (op) {
            case "update" -> {
                if (worker != null) {
                    throw new IllegalStateException("Only the lead can request live updates.");
                }
                if (owner.design().hasDraft()) {
                    throw new IllegalStateException("Resolve the pending design before requesting a live update.");
                }

                return ask(worker, args, op);
            }

            case "permission", "read_only", "resize", "ask", "stash", "persist", "promote" -> {
                return ask(worker, args, op);
            }
            case "delegate" -> {
                return delegate(worker, args);
            }

            case "report" -> {
                if (worker == null || !worker.externalWorker()) {
                    throw new IllegalArgumentException("Only external MCP or Channel workers use team report.");
                }
                if (!worker.finishPending) {
                    worker.history.add(new Line(worker.name, Values.required(args, "text"), ""));
                    worker.complete(true);
                }
            }

            case "status" -> {
            }
            default -> throw new IllegalArgumentException("Unknown team operation");
        }
        var status = new JsonObject();
        var group = new JsonArray();
        for (var a : agents) {
            group.add(a.info());
        }

        status.add("agents", group);
        if (!detachedAnswers.isEmpty() && accessReady()) {
            var answers = new JsonArray();
            int privacy = owner.privacyVersion();
            for (var q : detachedAnswers) {
                if (q.worker == worker && q.privacyAtRequest == privacy
                        && (q.bounds == null ? !anchors.hasHidden() : !anchors.hidden(q.bounds))) {
                    var answer = new JsonObject();
                    answer.addProperty("question", q.requestId);
                    answer.addProperty("delivery", q.delivery);
                    answer.add("result", q.currentReceipt(q.detachedAnswer));
                    answers.add(answer);
                }
            }
            if (!answers.isEmpty()) {
                status.add("answers", answers);
            }
        }
        status.addProperty("queued", queued.size());
        status.addProperty("nativePending", owner.nativeAgents.pendingCount());
        status.addProperty("acquiring", acquiringSlots);
        status.addProperty("workersAvailable", Math.max(0, availableWorkers()));
        return CompletableFuture.completedFuture(status);
    }

    Agent external(JsonObject args) {
        if (!args.has("worker")) {
            return null;
        }
        int id = Values.integer(args, "worker", 0, 1, Integer.MAX_VALUE);
        args.remove("worker");
        var a = agent(id);
        if (a == null || !a.active || !a.externalWorker()) {
            throw new IllegalArgumentException("Unknown external worker");
        }

        return a;
    }

    int availableWorkers() {
        return owner.workspace().limit(false) - acquiringSlots - (int) agents.stream().filter(a -> a.active).count();
    }

    JsonObject answerNative(JsonObject args) {
        boolean allow = Values.required(args, "op").equals("allow");
        var child = owner.nativeAgents.decide(Values.required(args, "request"),
                allow ? scope -> {
                    // The lead makes the decision even for a nested worker. Its nearest game assignment
                    // still controls the region and the maximum permission it may pass on.
                    var parent = scope.parent();
                    if (parent != null && (!parent.active || !parent.nativeWorker || parent.depth >= scope.depth())) {
                        throw new IllegalStateException("Parent assignment expired");
                    }
                    var reply = delegate(parent, args, scope.depth(), false).getNow(null);
                    return agent(reply.get("worker").getAsInt());
                } : null, System.nanoTime());
        if (child != null) {
            return child.info();
        }

        var denied = new JsonObject();
        denied.addProperty("denied", true);
        return denied;
    }

    private CompletableFuture<JsonObject> delegate(Agent worker, JsonObject args) {
        return delegate(worker, args, 0, false);
    }

    private CompletableFuture<JsonObject> delegate(Agent worker, JsonObject args, int nativeDepth, boolean fromQueue) {
        boolean nativeWorker = nativeDepth > 0;
        int depth = nativeWorker ? nativeDepth : worker == null ? 1 : worker.depth + 1;
        if (worker != null && (!worker.active || !worker.validAssignment())) {
            throw new IllegalStateException("Parent assignment expired");
        }
        if (depth > owner.workspace().limit(true)) {
            throw new IllegalStateException("Delegation nesting limit reached. Return the work to the parent agent.");
        }
        var name = shortText(Values.required(args, "name"), 24);
        var task = Values.required(args, "task");
        if (task.length() > 4096) {
            throw new IllegalArgumentException("Use an assignment of up to 4096 characters");
        }

        var parent = anchors.find(Values.integer(args, "region", 0, 1, Integer.MAX_VALUE));
        if (parent == null || !anchors.here(parent) || anchors.hidden(parent.bounds())) {
            throw new IllegalArgumentException(
                    "Selection unavailable. Check current context for visible selection IDs.");
        }
        if (worker == null && anchors.parent(parent) != 0) {
            throw new IllegalArgumentException(
                    "Delegation by the lead requires a parent selection ID, not a child ID.");
        }
        if (worker != null && parent.id() != worker.region) {
            throw new IllegalArgumentException("Delegate only within your assigned region. Use assignedRegion.");
        }
        var bounds = args.has("area") ? Values.box(args.getAsJsonObject("area")) : parent.bounds();
        if (anchors.hidden(bounds)) {
            throw new IllegalArgumentException("Selection unavailable");
        }
        boolean explicitRead = Values.flag(args, "readOnly", false);
        boolean read = explicitRead || anchors.readOnly(parent) || worker != null && worker.read;
        boolean reuse = explicitRead && anchors.readOnly(parent) && !args.has("selection")
                && bounds.equals(parent.bounds()) && !anchors.foreign(parent, owner.identity);
        if (!reuse && !owner.results().controls(parent.id())) {
            throw new IllegalStateException(worker == null
                    ? "Claim this parent selection before delegating."
                    : "Assignment no longer controlled. Return the work to the lead.");
        }
        for (var other : agents) {
            if (other.active && (worker == null || !worker.includes(other)) && !other.read && !read
                    && other.bounds.aabb().intersects(bounds.aabb())) {
                throw new IllegalStateException("Another worker controls part of this selection");
            }
        }

        String label = shortText(Values.text(args, "selection", name), 30);
        if (!reuse && !anchors.availableName(label)) {
            throw new IllegalArgumentException("Use a unique child selection name");
        }
        boolean outside = !parent.bounds().contains(bounds.min()) || !parent.bounds().contains(bounds.max());
        if (outside && (worker != null || nativeWorker)) {
            throw new IllegalArgumentException("A worker cannot expand its assignment");
        }

        int reserved = nativeWorker ? 0 : owner.nativeAgents.pendingCount();
        if (availableWorkers() <= reserved || !nativeWorker && !fromQueue && !queued.isEmpty()) {
            var caller = worker != null && worker.client != null ? worker.client : owner;
            long lease = caller.teamRequestLease();
            int limit = owner.workspace().limit(false);
            if (nativeWorker || fromQueue || lease < 0 || queued.size() >= limit
                    || worker != null && availableWorkers() <= 0 && !canReleaseSlot(worker)) {
                throw new IllegalStateException("Worker limit reached. Check team status or keep the work here.");
            }
            var pending = new Delegation(worker, args.deepCopy(), caller, lease, owner.accessGeneration(), parent,
                    anchors.revision(parent), bounds);
            queued.add(pending);
            revision++;
            return pending.reply;
        }
        if (outside) {
            for (var existing : anchors.entries()) {
                if (anchors.foreign(existing, owner.identity) && existing.bounds().aabb().intersects(bounds.aabb())) {
                    throw new IllegalStateException("Area belongs to another session");
                }
            }

            var mark = Values.box(bounds);
            mark.addProperty("name", parentLabel(label));
            parent = anchors.find(anchors.mark(mark).get("id").getAsInt());
            if (anchors.parent(parent) != 0 || anchors.locked(parent) && !owner.results().controls(parent.id())) {
                throw new IllegalStateException("Selection in use");
            }

            var request = new JsonObject();
            var ids = new JsonArray();
            int added = parent.id();
            ids.add(added);
            request.add("regions", ids);
            int epoch = workEpoch;
            long access = owner.accessGeneration();
            long lease = owner.teamRequestLease();
            int privacy = owner.privacyVersion();
            var claim = owner.results().claim(request);
            acquiringSlots++;
            return claim.whenComplete((reply, failure) -> {
                if (epoch == workEpoch) {
                    acquiringSlots--;
                }
            }).thenCompose(reply -> {
                if (epoch != workEpoch || access != owner.accessGeneration() || privacy != owner.privacyVersion()
                        || lease >= 0 && lease != owner.teamRequestLease() || !owner.results().controls(added)) {
                    return CompletableFuture.completedFuture(Values.error("The original delegation ended."));
                }
                claimed(added);
                var expanded = args.deepCopy();
                expanded.addProperty("region", added);
                return delegate(null, expanded, 0, true);
            });
        }

        var child = reuse ? parent : anchors.child(parent, bounds, label, read);
        if (!reuse) {
            owner.results().attach(child.id());
        }
        var agent = new Agent(worker, name, task, child, depth, nativeWorker, reuse, explicitRead);
        agents.add(agent);
        revision++;
        owner.event(I18n.get("atelier.team.delegate", name), 0, agent.id);
        if (worker != null) {
            worker.clientEvent(I18n.get("atelier.team.delegate", name), 0, agent.id);
        }

        if (agent.reply == null) {
            return CompletableFuture.completedFuture(agent.info());
        }
        agent.client = new AtelierSession(owner, agent);
        try {
            owner.fork(agent.client).thenCompose(ignored -> owner.accessReady()).whenComplete((ignored, error) -> {
                if (!agent.active) {
                    return;
                }
                if (error != null || !agent.validAssignment() || !agent.client.send(task)) {
                    agent.complete(false);
                } else {
                    agent.started = true;
                }
            });
        } catch (IOException | RuntimeException e) {
            agent.complete(false);
        }

        return agent.reply;
    }

    private static String parentLabel(String childLabel) {
        String suffix = " " + I18n.get("atelier.team.parent");
        int end = Math.min(childLabel.length(), Anchors.MAX_NAME_LENGTH - suffix.length());
        if (end > 0 && end < childLabel.length() && Character.isHighSurrogate(childLabel.charAt(end - 1))) {
            end--;
        }
        if (end <= 0) {
            throw new IllegalArgumentException("The localized parent suffix is too long for a selection name");
        }

        return childLabel.substring(0, end).stripTrailing() + suffix;
    }

    void guard(Agent worker, JsonObject args) {
        var unavailable = new JsonArray();
        for (var a : anchors.entries()) {
            if (anchors.foreign(a, owner.identity)) {
                unavailable.add(Values.box(a.bounds()));
            }
        }

        for (var a : agents) {
            if (a.active && !a.read && (worker == null || !worker.includes(a))) {
                unavailable.add(Values.box(a.bounds));
            }
        }

        if (!unavailable.isEmpty()) {
            args.add("reserved", unavailable);
        }
        if (worker != null) {
            args.add("assignment", Values.box(worker.bounds));
        }
    }

    public final class Agent {
        AtelierSession lead() {
            return owner;
        }

        Team ownerTeam() {
            return Team.this;
        }

        private final int id;
        private final int region;
        private final int depth;
        private final String name;
        private final BlockBox bounds;
        private final Agent parent;
        private final boolean read;
        private final boolean passiveObserver;
        private final boolean reusedSelection;
        private final int privacyAtAssignment = owner.privacyVersion();
        private final List<Line> history = new ArrayList<>();
        private final CompletableFuture<JsonObject> reply;
        private AtelierSession client;
        private boolean started;
        private boolean active = true;
        private boolean success;
        private boolean hidden;
        private final boolean nativeWorker;
        private long finishedAt;
        private final long since;
        private boolean detached;
        private boolean finishPending;
        private String delivery;

        public AtelierSession.RunState runState() {
            for (var q : questions) {
                if (q.worker == this) {
                    return q.approval() ? AtelierSession.RunState.APPROVAL : AtelierSession.RunState.QUESTION;
                }
            }

            return active
                    ? AtelierSession.RunState.WORKING
                    : success ? AtelierSession.RunState.COMPLETE : AtelierSession.RunState.INTERRUPTED;
        }

        public boolean waitingForPlayer() {
            return questions.stream().anyMatch(q -> q.worker == this);
        }

        Agent(Agent parent, String name, String task, Anchors.Anchor a, int depth, boolean nativeWorker,
                boolean reusedSelection, boolean explicitRead) {
            this.parent = parent;
            this.depth = depth;
            this.nativeWorker = nativeWorker;
            this.reusedSelection = reusedSelection;
            boolean managed = !nativeWorker && owner.managedModel();
            reply = managed ? new CompletableFuture<>() : null;
            since = managed ? System.nanoTime() : 0;
            id = agents.size() + 1;
            this.name = name;
            region = a.id();
            bounds = a.bounds();
            read = anchors.readOnly(a);
            passiveObserver = explicitRead && read && !managed && !nativeWorker;
            history.add(new Line(parent == null ? I18n.get("atelier.agent.main") : parent.name, task, "", true));
            event(I18n.get("atelier.team.control", a.title()), region);
        }

        public int id() {
            return id;
        }

        public String name() {
            return name;
        }

        int region() {
            return region;
        }

        public int depth() {
            return depth;
        }

        public int parent() {
            return parent == null ? 0 : parent.id;
        }

        public boolean active() {
            return active;
        }

        public boolean started() {
            return started;
        }

        boolean includes(Agent ancestor) {
            for (var a = this; a != null; a = a.parent) {
                if (a == ancestor) {
                    return true;
                }
            }

            return false;
        }

        public List<Line> lines() {
            var result = new ArrayList<>(history);
            if (client != null) {
                for (var line : client.lines()) {
                    if (!line.player()) {
                        result.add(line);
                    }
                }
            }

            return result;
        }

        public String live() {
            return client == null ? "" : client.liveText();
        }

        public String speaker() {
            return client == null ? name : client.speaker();
        }

        void event(String text, int target) {
            clientEvent(text, target, 0);
        }

        void clientEvent(String text, int target, int child) {
            if (client != null) {
                client.event(text, target, child);
            } else {
                history.add(new Line("", text, "", false, target, child, true));
            }
        }

        private Anchors.Anchor readableArea() {
            var a = anchors.find(region);
            return a != null && anchors.here(a) && bounds.equals(a.bounds()) && !anchors.hidden(bounds) ? a : null;
        }

        private boolean validAssignment() {
            var a = readableArea();
            return a != null && (reusedSelection
                    ? anchors.readOnly(a) && !anchors.foreign(a, owner.identity)
                    : owner.results().controls(region));
        }

        private boolean awaitingWork() {
            return waitingForPlayer() || hasActiveChildren(this) || queued.stream().anyMatch(d -> d.worker == this)
                    || detachedAnswers.stream().anyMatch(q -> q.worker == this && "pending".equals(q.delivery))
                    || deliveries.stream().anyMatch(d -> d.worker == this);
        }

        JsonObject info() {
            var value = new JsonObject();
            value.addProperty("worker", id);
            value.addProperty("region", region);
            value.addProperty("name", name);
            value.addProperty("readOnly", read);
            value.addProperty("role", read ? "observer" : "builder");
            value.addProperty("status", active
                    ? awaitingWork() ? "waiting" : "active"
                    : success ? "completed" : "failed");
            if (delivery != null) {
                value.addProperty("delivery", delivery);
            }
            if (!active && privacyAtAssignment == owner.privacyVersion() && accessReady() && readableArea() != null) {
                for (var line : history.reversed()) {
                    if (!line.player() && !line.event()) {
                        value.addProperty("report", line.text());
                        break;
                    }
                }
            }

            return value;
        }

        private void detach() {
            if (!active || reply == null || reply.isDone()) {
                return;
            }
            detached = true;
            var status = info();
            status.addProperty("next", "Wait for the report under this worker ID. Do not repeat delegate.");
            reply.complete(status);
        }

        void complete(boolean ok) {
            if (!active) {
                return;
            }
            if (ok && awaitingWork()) {
                finishPending = true;
                return;
            }
            finishPending = false;
            active = false;
            success = ok;
            finishedAt = System.nanoTime();

            for (var q : List.copyOf(questions)) {
                if (q.worker == this) {
                    q.cancel();
                }
            }

            for (var d : List.copyOf(queued)) {
                if (d.worker == this) {
                    d.cancel("The parent assignment ended.");
                }
            }
            for (var a : List.copyOf(agents)) {
                if (a.parent == this) {
                    a.complete(false);
                }
            }

            if (client != null) {
                var prior = client;
                for (var line : prior.lines()) {
                    if (!line.player()) {
                        history.add(line);
                    }
                }

                client = null;
                prior.retire();
            }
            revision++;
            owner.event(I18n.get(ok ? "atelier.team.done" : "atelier.team.failed", name), 0, id);
            if (detached) {
                if (recipient(parent) != null && (parent == null || parent.active)) {
                    queueDelivery(parent, this, bounds, () -> "[Atelier] 委托回执，检查结果并继续原任务。" + info(),
                            state -> {
                                delivery = state;
                                if (!state.equals("pending")) {
                                    finishedAt = System.nanoTime();
                                }
                                revision++;
                            });
                }
            } else if (reply != null) {
                reply.complete(info());
            }
        }

        void describe(JsonObject context) {
            context.addProperty("assignedRegion", region);
            context.add("assignment", Values.box(bounds));
            context.addProperty("readOnly", read);
            context.addProperty("role", read ? "observer" : "builder");
            context.addProperty("assignmentRule", read
                    ? "Observe only; no changes to the live world or construction design."
                    : "The lead already claimed this area. Modify the design only inside your assignment.");
            context.addProperty("reporting", nativeWorker
                    ? "Return the report to your lead in the Codex thread."
                    : externalWorker()
                            ? "Use atelier_team op=report with your verified worker ID."
                            : "Return the report in your final text. The lead handles approval and delivery.");
        }

        private boolean externalWorker() {
            return reply == null && !nativeWorker;
        }

        CompletableFuture<JsonObject> invoke(String tool, JsonObject args, AtelierSession caller, McpServer.Peer peer) {
            if (!active || !owner.ready()) {
                throw new IllegalStateException("Assignment expired");
            }
            return owner.invoke(tool, args, this, caller, peer);
        }

        ToolRole role() {
            return read ? ToolRole.OBSERVER : ToolRole.BUILDER;
        }

        void check(String tool, JsonObject args) {
            if (!active || !validAssignment()) {
                throw new IllegalStateException("Assignment expired");
            }
            role().check(tool, args);
        }
    }
}
