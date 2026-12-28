package me.bluefunny.atelier.client;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.core.BlockBox;
import net.minecraft.network.chat.Component;

import me.bluefunny.atelier.client.ui.AtelierScreen.Line;
import me.bluefunny.atelier.client.ui.RegionCoordinates;
import me.bluefunny.atelier.protocol.CodexRequests;
import me.bluefunny.atelier.protocol.ToolCatalog;
import me.bluefunny.atelier.protocol.ToolRole;
import me.bluefunny.atelier.protocol.Values;

/** Player decisions and temporary assignments live only as long as the owning conversation. */
public final class Team {
    private final AtelierSession owner;
    private final Anchors anchors;
    private final List<Agent> agents = new ArrayList<>();
    private final List<Question> questions = new ArrayList<>();
    private final Set<Integer> announced = new HashSet<>();
    private int revision;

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
        return owner.nativeAgents.pending() || !questions.isEmpty() || agents.stream().anyMatch(a -> a.active);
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
        for (var q : List.copyOf(questions)) {
            if (!q.valid()) {
                q.cancel();
            } else if (!q.renewal && !q.nativeRequest() && !q.reply.isDone()
                    && System.nanoTime() - q.since > 180_000_000_000L) {
                var pending = new JsonObject();
                pending.addProperty("waitingForPlayer", true);
                pending.addProperty("question", q.requestId);
                pending.addProperty("next",
                        "End this turn quietly. The answer will arrive as a new message. Do not ask again or assume permission.");
                q.detached = true;
                q.reply.complete(pending);
            }
        }

        for (var a : List.copyOf(agents)) {
            if (a.active && a.client != null && !a.reply.isDone() && System.nanoTime() - a.since > 150_000_000_000L) {
                a.detached = true;
                var status = a.info();
                status.addProperty("next",
                        "The worker is still active. Do not repeat delegate. Work on other areas or end this turn quietly. The report will arrive in this conversation.");
                a.reply.complete(status);
            }

            if (a.success && !a.hidden && System.nanoTime() - a.finishedAt >= 2_000_000_000L) {
                a.hidden = true;
                revision++;
            }
            if (a.client != null) {
                a.client.tick();
            }

            if (a.active && (!owner.results().controls(a.region) || anchors.find(a.region) == null
                    || a.started && a.client != null && !a.client.ready() && !a.client.connecting())) {
                a.complete(false);
            }
        }

        announced.removeIf(id -> !owner.results().owns(id));
    }

    void cancel() {
        for (var q : List.copyOf(questions)) {
            q.cancel();
        }
        for (var a : List.copyOf(agents)) {
            a.complete(false);
        }

        announced.clear();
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

    CompletableFuture<CodexRequests.Answer> codexPrompt(CodexRequests.Prompt prompt, Agent worker) {
        if (questions.size() >= 16 || worker != null && !worker.active) {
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

    public final class Question {
        private final long since = System.nanoTime();
        private final String requestId = UUID.randomUUID().toString();
        private boolean detached;
        private boolean requestedDuringTurn;
        private Line entry;
        private final String summary;

        public boolean represents(Line line) {
            return entry == line;
        }

        public boolean skippable() {
            return !approval && region == 0;
        }

        private void record(String status, String response) {
            // The full native approval payload exists only in the live prompt.
            String title = summary == null ? text : summary;
            var display = approval && nativeRequest() ? Component.literal(title) : label();
            if (summary != null && status.equals("answered")) {
                status = "decision";
            }

            var next = new Line(response, title, status, false, 0, 0, true, display);
            owner.questionLine(entry, next);
            if (worker != null && worker.client != null) {
                worker.client.questionLine(entry, next);
            }

            entry = next;
        }

        private CompletableFuture<CodexRequests.Answer> nativeReply;
        private boolean free = true;
        private boolean approval;
        private boolean renewal;
        private Supplier<CompletableFuture<JsonObject>> changeProtection;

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
            region = 0;
            revisionAtRequest = 0;
            bounds = proposed = null;
            stash = null;
            update = false;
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
        private final Anchors.Anchor stash;
        private final boolean update;
        private final List<String> choices = new ArrayList<>();
        private CompletableFuture<JsonObject> reply = new CompletableFuture<>();
        private String draft = "";

        Question(Agent worker, JsonObject args, String op) {
            var targetSession = worker != null && worker.client != null ? worker.client : owner;
            requestedDuringTurn = targetSession.busy();
            this.worker = worker;
            boolean resize = op.equals("resize");
            summary = op.equals("ask") ? null : I18n.get("atelier.decision." + op);
            renewal = op.equals("renewal");
            region = renewal || op.equals("ask") || op.equals("protection")
                    ? 0
                    : Values.integer(args, "region", 0, 1, Integer.MAX_VALUE);
            var target = anchors.find(region);
            revisionAtRequest = target == null ? 0 : anchors.revision(target);
            bounds = target == null ? null : target.bounds();
            proposed = resize ? adjustedBounds(bounds, args) : null;
            stash = op.equals("stash") ? target : null;
            update = op.equals("update");
            if (renewal) {
                free = false;
                approval = true;
                text = Values.required(args, "question");
                choices.add(I18n.get("atelier.repair.extend"));
                choices.add(I18n.get("atelier.repair.stop"));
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
                    throw new IllegalStateException("Live update area changed");
                }

                text = label().getString();
                choices.add(I18n.get("atelier.update.allow"));
                choices.add(I18n.get("gui.cancel"));
                return;
            }
            if (op.equals("stash")) {
                if (worker != null || !anchors.canStash(target)) {
                    throw new IllegalArgumentException("Only the main agent can request a visible parent selection");
                }

                text = I18n.get("atelier.stash.question", target.title());
                choices.add(I18n.get("atelier.stash.accept"));
                choices.add(I18n.get("gui.cancel"));
                return;
            }
            if (resize) {
                if (target == null || !valid()) {
                    throw new IllegalArgumentException(
                            "Adjust only a controlled parent, keeping child areas and respecting other claims.");
                }

                text = label().getString();
                choices.add(I18n.get("atelier.team.resize.accept"));
                choices.add(I18n.get("atelier.team.resize.reject"));
                return;
            }

            text = shortText(Values.required(args, "question"), 120);
            if (op.equals("permission")) {
                if (region == 0 || worker != null || !valid() || owner.conversations().linked(region) != null) {
                    throw new IllegalArgumentException("Request access before claiming a read-only parent selection.");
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

        private static Component range(BlockBox box) {
            return Component.empty()
                    .append(RegionCoordinates.point(box.min())).append(" → ")
                    .append(RegionCoordinates.point(box.max()));
        }

        public Component label() {
            if (update) {
                return Component.translatable("atelier.update.confirm",
                        anchors.find(region) == null ? "" : anchors.find(region).title(), range(bounds));
            }

            if (proposed != null) {
                return Component.translatable("atelier.team.resize", range(bounds),
                        range(proposed));
            }
            return Component.literal(text);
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

        private boolean valid() {
            if (worker != null && !worker.active) {
                return false;
            }
            if (region == 0) {
                return bounds == null;
            }

            var a = anchors.find(region);
            if (update) {
                return a != null && bounds.equals(a.bounds()) && anchors.revision(a) == revisionAtRequest
                        && anchors.here(a) && anchors.parent(a) != 0 && !anchors.readOnly(a) && !anchors.hidden(bounds)
                        && owner.results().controls(region) && !owner.design().hasDraft()
                        && agents.stream()
                                .noneMatch(agent -> agent.active && agent.bounds.aabb().intersects(bounds.aabb()));
            }

            if (stash != null) {
                return stash.equals(a) && anchors.canStash(a) && anchors.revision(a) == revisionAtRequest;
            }
            if (proposed != null) {
                return worker == null && a != null && bounds.equals(a.bounds())
                        && anchors.revision(a) == revisionAtRequest && owner.results().controls(region)
                        && anchors.canResize(a, proposed, owner.identity);
            }

            return a != null && anchors.here(a) && anchors.parent(a) == 0 && bounds.equals(a.bounds())
                    && anchors.revision(a) == revisionAtRequest
                    && !anchors.locked(a) && anchors.readOnly(a) && !anchors.hidden(bounds);
        }

        void cancel() {
            if (!questions.remove(this)) {
                return;
            }
            record("expired", I18n.get("atelier.question.expired"));
            revision++;
            if (nativeReply != null) {
                nativeReply.complete(null);
            } else {
                reply.complete(Values.error("The question has expired. Refresh context."));
            }
        }

        public void skip() {
            if (skippable()) {
                resolve(-1, true);
            }
        }

        public void answer(int index) {
            resolve(index, false);
        }

        private void resolve(int index, boolean skipped) {
            if (this != question()) {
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

            var text = skipped ? I18n.get("atelier.question.skipped") : index < 0 ? draft.strip() : choices.get(index);
            questions.remove(this);
            revision++;
            record(skipped ? "skipped" : "answered", text);
            if (renewal) {
                var decision = new JsonObject();
                decision.addProperty("extend", index == 0);
                reply.complete(decision);
                return;
            }
            if (!nativeRequest()) {
                var target = worker != null && worker.client != null ? worker.client : owner;
                boolean resume = detached || requestedDuringTurn && target.managedModel() && !target.busy();
                if (detached) {
                    reply = new CompletableFuture<>();
                }

                reply.whenComplete((result, failure) -> {
                    if (failure != null || result == null || result.has("error")) {
                        record("expired", text + "\n" + I18n.get("atelier.question.failed"));
                    }
                    if (resume) {
                        String followup = "[Atelier] 继续原任务。问题 " + requestId + " " + this.text + "\n玩家回复 " + text
                                + "\n执行回执 " + result;
                        if (!target.continueQuestion(followup)) {
                            record("expired", text + "\n" + I18n.get("atelier.question.undelivered"));
                        }
                    }
                });
            }

            if (nativeReply != null) {
                nativeReply.complete(skipped ? CodexRequests.Answer.skipped() : new CodexRequests.Answer(index, text));
                return;
            }
            var answer = new JsonObject();
            answer.addProperty("answer", text);
            if (skipped) {
                answer.addProperty("skipped", true);
                answer.addProperty("next", "Continue without an answer. No permission has been granted.");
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
            if (update) {
                if (index != 0) {
                    answer.addProperty("allowed", false);
                    reply.complete(answer);
                } else {
                    owner.results().updateArea(anchors.find(region), false).whenComplete((result, error) -> reply
                            .complete(error == null ? result : Values.error(AtelierSession.describe(error))));
                }

                return;
            }
            if (stash != null) {
                if (index != 0) {
                    answer.addProperty("saved", false);

                    reply.complete(answer);
                    return;
                }
                owner.link().call("selection_stash", anchors.stash(stash)).whenComplete((result, error) -> {
                    boolean saved = error == null && Values.flag(result, "saved", false);
                    reply.complete(saved ? result : Values.error("Selection save was not confirmed."));
                });
                return;
            }
            if (region != 0) {
                if (index == 0 && proposed != null) {
                    owner.results().resize(region, proposed, this::valid).thenCompose(selection -> {
                        answer.add("selection", selection);
                        answer.addProperty("allowed", true);
                        return owner.accessReady();
                    }).whenComplete((ignored, failure) -> {
                        if (failure == null) {

                            reply.complete(answer);
                        } else {
                            record("expired", text + "\n" + I18n.get("atelier.resize.conflict"));
                            reply.complete(Values.error(AtelierSession.describe(failure)));
                        }
                    });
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
        var old = Question.range(Values.box(request.getAsJsonObject("previous"))).getString();
        var next = request.has("proposed")
                ? Question.range(Values.box(request.getAsJsonObject("proposed"))).getString()
                : I18n.get("atelier.protection.none");
        args.addProperty("question", I18n.get("atelier.protection.confirm", name, old, next));
        var pending = ask(null, args, "protection");
        questions.getLast().changeProtection = apply;
        return pending;
    }

    CompletableFuture<JsonObject> renewRepairs(int rounds, int count) {
        var args = new JsonObject();
        args.addProperty("question", I18n.get("atelier.repair.renew", rounds, count));
        return ask(null, args, "renewal");
    }

    private CompletableFuture<JsonObject> ask(Agent worker, JsonObject args, String op) {
        if (questions.size() >= 16) {
            throw new IllegalArgumentException("Resolve pending questions first");
        }
        Question q = new Question(worker, args, op);
        questions.add(q);
        revision++;
        q.record("question", "");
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
            case "outline", "update" -> {
                if (worker != null || owner.design().hasDraft()) {
                    throw new IllegalStateException(
                            "Only the main agent can request live updates without a pending design");
                }

                boolean outline = op.equals("outline");
                int id = Values.integer(args, "region", 0, 1, Integer.MAX_VALUE);
                var region = anchors.find(id);
                if (region == null || !owner.results().controls(id) || anchors.readOnly(region)
                        || !anchors.here(region) || anchors.hidden(region.bounds())
                        || outline != (anchors.parent(region) == 0)) {
                    throw new IllegalArgumentException(
                            "Outline a smaller area of a controlled writable parent, then use its child ID");
                }

                var area = outline ? Values.box(args.getAsJsonObject("area")) : region.bounds();
                if (agents.stream().anyMatch(a -> a.active && a.bounds.aabb().intersects(area.aabb()))) {
                    throw new IllegalStateException("A worker is using this area");
                }
                if (!outline) {
                    return ask(worker, args, op);
                }

                if (area.equals(region.bounds())
                        || area.aabb().getXsize() * area.aabb().getYsize() * area.aabb().getZsize() > 4096) {
                    throw new IllegalArgumentException("Use a smaller child area of at most 4096 cells");
                }
                var child = anchors.child(region, area, shortText(Values.required(args, "name"), 30), false);
                owner.results().attach(child.id());
                return owner.results().updateArea(child, true).handle((receipt, failure) -> {
                    if (failure != null) {
                        owner.results().discardChild(child.id());
                        return Values.error(AtelierSession.describe(failure));
                    }

                    if (receipt.has("error") || !owner.results().controls(child.id())) {
                        owner.results().discardChild(child.id());
                        return receipt.has("error") ? receipt : Values.error("Task expired");
                    }
                    owner.event(I18n.get("atelier.update.outline", child.title()), child.id(), 0, "selection");
                    return anchors.describe(child);
                });
            }

            case "permission", "resize", "ask", "stash" -> {
                return ask(worker, args, op);
            }
            case "delegate" -> {
                return delegate(worker, args);
            }

            case "report" -> {
                if (worker == null || worker.client != null) {
                    throw new IllegalArgumentException("Only external workers can report");
                }
                worker.history.add(new Line(worker.name, Values.required(args, "text"), ""));
                worker.complete(true);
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
        return CompletableFuture.completedFuture(status);
    }

    Agent external(JsonObject args) {
        if (!args.has("worker")) {
            return null;
        }
        int id = Values.integer(args, "worker", 0, 1, Integer.MAX_VALUE);
        args.remove("worker");
        var a = agent(id);
        if (a == null || !a.active || a.client != null || a.nativeWorker) {
            throw new IllegalArgumentException("Unknown external worker");
        }

        return a;
    }

    int availableWorkers() {
        return owner.workspace().limit(false) - (int) agents.stream().filter(a -> a.active).count();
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
                    var reply = delegate(parent, args, scope.depth()).getNow(null);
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
        return delegate(worker, args, 0);
    }

    private CompletableFuture<JsonObject> delegate(Agent worker, JsonObject args, int nativeDepth) {
        boolean nativeWorker = nativeDepth > 0;
        int depth = nativeWorker ? nativeDepth : worker == null ? 1 : worker.depth + 1;
        if (depth > owner.workspace().limit(true) || availableWorkers() <= 0) {
            throw new IllegalStateException("Agent count or nesting limit reached");
        }

        var name = shortText(Values.required(args, "name"), 24);
        var task = Values.required(args, "task");
        if (task.length() > 4096) {
            throw new IllegalArgumentException("Shorten the assignment");
        }

        var parent = anchors.find(Values.integer(args, "region", 0, 1, Integer.MAX_VALUE));
        if (parent == null || !owner.results().controls(parent.id()) || anchors.hidden(parent.bounds()) ||
                (worker == null ? anchors.parent(parent) != 0 : parent.id() != worker.region)) {
            throw new IllegalArgumentException("Claim the parent selection first");
        }

        var bounds = args.has("area") ? Values.box(args.getAsJsonObject("area")) : parent.bounds();
        if (anchors.hidden(bounds)) {
            throw new IllegalArgumentException("Selection unavailable");
        }
        boolean read = Values.flag(args, "readOnly", false) || anchors.readOnly(parent)
                || worker != null && worker.read;
        for (var other : agents) {
            if (other.active && (worker == null || !worker.includes(other)) && !other.read && !read
                    && other.bounds.aabb().intersects(bounds.aabb())) {
                throw new IllegalStateException("Another worker controls part of this selection");
            }
        }

        String label = shortText(Values.text(args, "selection", name), 30);
        if (!anchors.availableName(label)) {
            throw new IllegalArgumentException("Use a unique child selection name");
        }
        if (!parent.bounds().contains(bounds.min()) || !parent.bounds().contains(bounds.max())) {
            if (worker != null || nativeWorker) {
                throw new IllegalArgumentException("A worker cannot expand its assignment");
            }

            for (var existing : anchors.entries()) {
                if (anchors.foreign(existing, owner.identity) && existing.bounds().aabb().intersects(bounds.aabb())) {
                    throw new IllegalStateException("Area belongs to another session");
                }
            }

            var mark = Values.box(bounds);
            mark.addProperty("name", label + " " + I18n.get("atelier.team.parent"));
            parent = anchors.find(anchors.mark(Minecraft.getInstance(), mark).get("id").getAsInt());
            if (anchors.parent(parent) != 0 || anchors.locked(parent) && !owner.results().controls(parent.id())) {
                throw new IllegalStateException("Selection in use");
            }

            var request = new JsonObject();
            var ids = new JsonArray();
            int added = parent.id();
            ids.add(added);
            request.add("regions", ids);
            return owner.results().claim(request).thenCompose(reply -> {
                claimed(added);
                var expanded = args.deepCopy();
                expanded.addProperty("region", added);
                return delegate(null, expanded);
            });
        }

        var child = anchors.child(parent, bounds, label, read);
        owner.results().attach(child.id());
        var agent = new Agent(worker, name, task, child, depth);
        agent.nativeWorker = nativeWorker;
        agents.add(agent);
        revision++;
        owner.event(I18n.get("atelier.team.delegate", name), 0, agent.id);
        if (worker != null) {
            worker.clientEvent(I18n.get("atelier.team.delegate", name), 0, agent.id);
        }

        if (nativeWorker || !owner.managedModel()) {
            return CompletableFuture.completedFuture(agent.info());
        }
        agent.client = new AtelierSession(owner, agent);
        try {
            owner.fork(agent.client).thenCompose(ignored -> owner.accessReady()).whenComplete((ignored, error) -> {
                if (!agent.active) {
                    return;
                }
                if (error != null || !owner.results().controls(agent.region) || !agent.client.send(task)) {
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
        private final List<Line> history = new ArrayList<>();
        private final CompletableFuture<JsonObject> reply = new CompletableFuture<>();
        private AtelierSession client;
        private boolean started;
        private boolean active = true;
        private boolean success;
        private boolean hidden;
        private boolean nativeWorker;
        private long finishedAt;
        private final long since = System.nanoTime();
        private boolean detached;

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

        Agent(Agent parent, String name, String task, Anchors.Anchor a, int depth) {
            this.parent = parent;
            this.depth = depth;
            id = agents.size() + 1;
            this.name = name;
            region = a.id();
            bounds = a.bounds();
            read = anchors.readOnly(a);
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

        JsonObject info() {
            var value = new JsonObject();
            value.addProperty("worker", id);
            value.addProperty("region", region);
            value.addProperty("name", name);
            value.addProperty("readOnly", read);
            value.addProperty("status", active ? "active" : success ? "completed" : "failed");
            if (!active) {
                for (var line : history.reversed()) {
                    if (!line.player() && !line.event()) {
                        value.addProperty("report", line.text());
                        break;
                    }
                }
            }

            return value;
        }

        void complete(boolean ok) {
            if (!active) {
                return;
            }
            active = false;
            success = ok;
            finishedAt = System.nanoTime();

            for (var q : List.copyOf(questions)) {
                if (q.worker == this) {
                    q.cancel();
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
                var target = parent == null ? owner : parent.client;
                if (target != null && (parent == null || parent.active)) {
                    target.continueQuestion("[Atelier] 委托完成，检查结果并继续原任务。" + info());
                }
            } else {
                reply.complete(info());
            }
        }

        void describe(JsonObject context) {
            owner.design().describe(context);
            context.addProperty("assignedRegion", region);
            context.addProperty("assignmentRule",
                    "Already claimed. Work only in this region. Return a report; the main agent handles present and finish.");
            context.add("assignment", Values.box(bounds));
            context.addProperty("readOnly", read);
        }

        CompletableFuture<JsonObject> invoke(String tool, JsonObject args) {
            if (!active || !owner.ready()) {
                throw new IllegalStateException("Assignment expired");
            }
            return owner.invoke(tool, args, this);
        }

        ToolRole role() {
            return read ? ToolRole.OBSERVER : ToolRole.BUILDER;
        }

        void check(String tool, JsonObject args) {
            var a = anchors.find(region);
            if (!active || a == null || !owner.results().controls(region) || anchors.hidden(bounds)) {
                throw new IllegalStateException("Assignment expired");
            }

            role().check(tool, args);
            if (tool.equals("atelier_context") && args.has("message_id")) {
                throw new IllegalArgumentException("Use your current assignment");
            }
        }
    }
}
