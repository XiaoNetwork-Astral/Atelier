package me.bluefunny.atelier.client;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.world.phys.AABB;

import me.bluefunny.atelier.client.ui.RegionCoordinates;
import me.bluefunny.atelier.protocol.Values;

public final class WorkResults {
    private final Anchors anchors;
    private final List<Job> jobs = new ArrayList<>();
    private final Map<String, Job> running = new HashMap<>();
    private final Map<Integer, Visit> visits = new HashMap<>();
    private final Map<Integer, Component> problems = new HashMap<>();
    private final Map<Integer, Set<BlockPos>> outstanding = new HashMap<>();
    private final ArrayDeque<Toast> notices = new ArrayDeque<>();
    private Job current;
    private long nextTask;
    private final AtelierSession session;
    private int tick;
    private static final long LIFETIME = 5_000_000_000L;
    private static final long SLIDE = 160_000_000L;
    private static final class Toast {
        final String state;
        final Component message;
        final long start;
        long end, frame;
        double y = 7;
        Toast(String state, Component message, long now) {
            this.state = state;
            this.message = message;
            start = now;
            end = now + LIFETIME;
        }
        void dismiss(long now) {
            end = Math.min(end, now + SLIDE);
        }
    }
    private static final class Visit {
        final List<AABB> areas = new ArrayList<>();
        int nearby;
        Anchors.Outcome outcome;
    }
    private static final class Verification {
        final String id;
        final Set<String> actions = new HashSet<>();
        String ticket;
        int waitUntil, failedRepairs, checks;
        boolean checking, staged;
        int remaining;
        Verification(String id) {
            this.id = id;
        }
    }
    private static final class Job {
        final Anchors.Task owner;
        String phase;
        boolean claimed, reserving;
        final UUID task = UUID.randomUUID();
        final Map<Integer, BlockBox> reserved = new HashMap<>();
        Job(Anchors.Task owner, String phase) {
            this.owner = owner;
            this.phase = phase;
        }
        final Set<Integer> regions = new HashSet<>();
        final Set<String> pending = new HashSet<>();
        final List<AABB> areas = new ArrayList<>();
        String name = "", reason = "";
        Component reference;
        final Set<BlockPos> missed = new HashSet<>(), inherited = new HashSet<>();
        final Map<String, Integer> reported = new HashMap<>();
        int unknown, quiet;
        int count() {
            return unknown + missed.size();
        }
        String state(int count) {
            return !reason.isEmpty() ? "failed" : count > 0 ? "conflict" : stopped ? "stopped" : "complete";
        }
        Component detail(int count) {
            var text = reference != null && reference.getString().equals(reason)
                    ? reference.copy()
                    : Component.literal(reason);
            if (count > 0)
                text.append(reason.isEmpty() ? "" : "  ").append(Component.translatable("atelier.conflicts", count));
            return text;
        }
        void outcomes(String id, JsonObject event, boolean end) {
            if (event.has("missedAt")) {
                var items = event.getAsJsonArray("missedAt");
                reported.merge(id, items.size(), Integer::sum);
                for (var item : items)
                    missed.add(BlockPos.of(item.getAsLong()));
            }
            if (!missed.isEmpty() && event.has("verifiedAt"))
                for (var item : event.getAsJsonArray("verifiedAt")) {
                    missed.remove(BlockPos.of(item.getAsLong()));
                    inherited.remove(BlockPos.of(item.getAsLong()));
                }
            if (end) {
                // Retain a warning for older servers or missing deltas.
                unknown += Math.max(0, event.get("skipped").getAsInt() - reported.getOrDefault(id, 0));
                reported.remove(id);
            }
        }
        boolean stopped, sealed, disconnected;
        final java.util.LinkedHashMap<String, Verification> checks = new java.util.LinkedHashMap<>();
        Verification next() {
            return checks.isEmpty() ? null : checks.firstEntry().getValue();
        }
    }
    WorkResults(AtelierSession session) {
        this.session = session;
        this.anchors = session.anchors();
    }
    void removed(int id) {
        visits.remove(id);
        problems.remove(id);
        outstanding.remove(id);
        for (var job : jobs)
            job.regions.remove(id);
    }
    boolean owns(int id) {
        return anchors.heldBy(id, session.identity);
    }
    boolean claimed() {
        return current != null && !current.regions.isEmpty();
    }
    boolean controls(int id) {
        return current != null && current.regions.contains(id);
    }
    void attach(int id) {
        var j = job("inspect");
        j.claimed = true;
        lock(j, id);
    }
    String phase() {
        return building() ? "building" : current == null ? "idle" : current.phase;
    }
    public String problem(Anchors.Anchor a) {
        return problemLabel(a).getString();
    }
    public Component problemLabel(Anchors.Anchor a) {
        return problems.getOrDefault(a.id(), Component.empty());
    }
    public void acknowledge(Anchors.Anchor a) {
        problems.remove(a.id());
        outstanding.remove(a.id());
        anchors.result(a, null);
    }
    private Job job(String phase) {
        if (current == null) {
            current = new Job(new Anchors.Task(session.identity, ++nextTask), phase);
            jobs.add(current);
        }
        return current;
    }

    CompletableFuture<JsonObject> claim(JsonObject args) {
        if (!args.has("regions") || !args.get("regions").isJsonArray())
            throw new IllegalArgumentException("Pass regions as an array of selection IDs from context");
        var ids = args.getAsJsonArray("regions");
        if (ids.isEmpty() || ids.size() > 128)
            throw new IllegalArgumentException("Select 1 to 128 regions");
        var selected = new HashSet<Integer>();
        var available = anchors.entries();
        for (var value : ids) {
            var region = new JsonObject();
            region.add("id", value);
            int id = Values.integer(region, "id", 0, 1, Integer.MAX_VALUE);
            var a = available.stream().filter(candidate -> candidate.id() == id).findFirst().orElse(null);
            if (a == null || anchors.parent(a) != 0 || anchors.hidden(a.bounds()))
                throw new IllegalArgumentException("Selection unavailable. Refresh context before retrying.");
            if (anchors.dragging(a))
                throw new IllegalArgumentException("The player is adjusting this selection. Wait until the drag ends.");
            if (anchors.locked(a) && !controls(id) || !anchors.readOnly(a) && available.stream()
                    .anyMatch(b -> anchors.foreign(b, session.identity) && !anchors.readOnly(b)
                            && b.bounds().aabb().intersects(a.bounds().aabb())))
                throw new IllegalStateException("Another task already controls this selection or an overlapping area");
            selected.add(id);
        }
        var job = job("inspect");
        var next = new HashMap<>(job.reserved);
        var snapshot = new HashMap<Integer, Anchors.Anchor>();
        for (int id : selected) {
            var a = anchors.find(id);
            snapshot.put(id, a);
            if (!anchors.readOnly(a))
                next.put(id, a.bounds());
        }
        return reserve(job, next, () -> {
            for (var a : snapshot.values())
                if (anchors.find(a.id()) != a || anchors.dragging(a) || anchors.hidden(a.bounds())
                        || anchors.foreign(a, session.identity) || anchors.readOnly(a) == next.containsKey(a.id()))
                    throw new IllegalStateException("Selection changed during claim. Refresh context.");
            job.claimed = true;
            selected.forEach(id -> lock(job, id));
            var reply = new JsonObject();
            reply.add("regions", ids.deepCopy());
            reply.addProperty("phase", job.phase);
            return reply;
        });
    }

    private JsonObject taskRequest(Job job) {
        var args = new JsonObject();
        args.addProperty("conversation", session.scope);
        args.addProperty("task", job.task.toString());
        return args;
    }

    private CompletableFuture<JsonObject> sync(Job job, Map<Integer, BlockBox> regions) {
        var args = taskRequest(job);
        var boxes = new JsonArray();
        regions.forEach((id, b) -> {
            var area = Values.box(b);
            area.addProperty("id", id);
            boxes.add(area);
        });
        args.add("regions", boxes);
        return session.link().call("selection_claim", args);
    }

    private CompletableFuture<JsonObject> reserve(Job job, Map<Integer, BlockBox> next,
            java.util.function.Supplier<JsonObject> commit) {
        if (job.reserving)
            return CompletableFuture.failedFuture(new IllegalStateException("Wait for the pending selection request"));
        job.reserving = true;
        return sync(job, next).thenApply(reply -> {
            if (reply.has("error"))
                throw new IllegalStateException(reply.get("error").getAsString());
            if (current != job)
                throw new IllegalStateException("Task expired");
            var result = commit.get();
            job.reserved.clear();
            job.reserved.putAll(next);
            return result;
        }).whenComplete((reply, error) -> {
            job.reserving = false;
            if (error != null && current == job) {
                sync(job, job.reserved);
                if (job.regions.isEmpty() && job.areas.isEmpty())
                    cancelDraft();
            }
        });
    }

    CompletableFuture<JsonObject> resize(int id, BlockBox area, java.util.function.BooleanSupplier valid) {
        var next = new HashMap<>(current.reserved);
        if (!anchors.readOnly(anchors.find(id)))
            next.put(id, area);
        return reserve(current, next, () -> {
            if (!valid.getAsBoolean())
                throw new IllegalStateException("The selection changed before approval");
            return anchors.resize(anchors.find(id), area);
        });
    }

    void discardChild(int id) {
        if (current != null && current.regions.remove(id))
            anchors.discardChild(current.owner, id);
    }

    CompletableFuture<JsonObject> updateArea(Anchors.Anchor child, boolean outline) {
        var args = taskRequest(current);
        args.addProperty("region", anchors.parent(child));
        args.addProperty("child", child.id());
        args.add("area", Values.box(child.bounds()));
        return session.link().call(outline ? "selection_outline" : "selection_update", args);
    }

    private void release(Job job) {
        anchors.release(job.owner);
        if (job.reserving || !job.reserved.isEmpty())
            sync(job, Map.of());
    }

    private void lock(Job job, int id) {
        if (anchors.dragging(anchors.find(id)) || anchors.foreign(anchors.find(id), job.owner.session()))
            return;
        visits.remove(id);
        job.regions.add(id);
        anchors.lock(job.owner, id, job.phase);
    }

    void phase(String phase) {
        if (current != null) {
            current.phase = phase;
            for (int id : current.regions)
                anchors.lock(current.owner, id, phase);
        }
    }

    void cancelDraft() {
        if (current != null && current.areas.isEmpty()) {
            release(current);
            jobs.remove(current);
            current = null;
        }
    }

    void lostConnection() {
        for (var job : jobs)
            if (!job.sealed || !job.pending.isEmpty())
                job.disconnected = true;
    }
    boolean building() {
        return !running.isEmpty();
    }
    boolean active() {
        return !jobs.isEmpty();
    }
    boolean verifying() {
        return jobs.stream().anyMatch(j -> !j.checks.isEmpty());
    }
    void approved(String version, String repair) {
        var job = job("building");
        if (repair != null) {
            var check = job.checks.computeIfAbsent(repair, Verification::new);
            check.ticket = null;
            check.staged = false;
            check.checking = false;
            check.failedRepairs = 0;
            job.quiet = tick;
            return;
        }
        job.checks.computeIfAbsent(version, Verification::new);
        job.quiet = tick;
        job.sealed = true;
        session.tasks().begin(version);
    }

    void stop() {
        for (var job : jobs) {
            job.stopped = job.sealed = true;
            job.checks.clear();
            if (job.disconnected)
                job.reason = I18n.get("atelier.reason.connection");
        }
        cancelDraft();
        current = null;
    }

    void incomplete() {
        if (current != null) {
            current.reason = I18n.get("atelier.task.stalled");
            current.sealed = true;
        }
    }

    void seal() {
        if (current == null)
            return;
        current.sealed = true;
        if (current.areas.isEmpty() && !session.tasks().running() && !session.team().working() && !session.busy())
            cancelDraft();
    }
    void leave() {
        reset();
        visits.clear();
        problems.clear();
        outstanding.clear();
    }
    void reset() {
        lastVerification = null;
        current = null;
        jobs.forEach(this::release);
        jobs.clear();
        running.clear();
        notices.clear();
    }
    void receive(JsonObject event) {
        if (!Values.flag(event, "personal", false) || !event.has("action") || !event.has("bounds"))
            return;
        String id = Values.required(event, "action");
        String phase = Values.required(event, "phase");
        if (phase.equals("preview"))
            return;
        boolean end = Set.of("complete", "conflict", "stopped").contains(phase);
        var job = running.get(id);
        String verification = Values.text(event, "verify", "");
        if (!verification.isEmpty() && job == null && !end) {
            var previous = jobs.stream().filter(j -> j.checks.containsKey(verification)).findFirst().orElse(null);
            if (previous != null)
                job = previous;
        }
        if (job != null && !running.containsKey(id)) {
            job.pending.add(id);
            job.areas.add(Values.box(event.getAsJsonObject("bounds")).aabb());
            running.put(id, job);
            phase("building");
        }
        if (job == null) {
            if (end)
                return;
            job = job("building");
            phase("building");
            running.put(id, job);
            job.pending.add(id);
            job.name = Values.text(event, "label", "Atelier");
            var area = Values.box(event.getAsJsonObject("bounds")).aabb();
            job.areas.add(area);
            for (var a : anchors.entries())
                if (job.regions.contains(a.id()) && a.bounds().aabb().intersects(area)) {
                    visits.remove(a.id());
                    // Carry unresolved cells into follow-up repairs in this conversation only.
                    var prior = outstanding.remove(a.id());
                    if (prior != null) {
                        job.inherited.addAll(prior);
                        job.missed.addAll(prior);
                    }
                    acknowledge(a);
                }
        }
        if (!verification.isEmpty() && !job.stopped) {
            var check = job.checks.computeIfAbsent(verification, Verification::new);
            check.actions.add(id);
            check.ticket = null;
        }
        job.quiet = tick;
        // The complete world readback supersedes speculative skips. Independent stages never
        // share unresolved results; non-staged edits retain their ordinary action diagnostics.
        if (verification.isEmpty() || phase.equals("stopped"))
            job.outcomes(id, event, end);
        else if (event.has("verifiedAt"))
            for (var item : event.getAsJsonArray("verifiedAt")) {
                var pos = BlockPos.of(item.getAsLong());
                job.inherited.remove(pos);
                job.missed.remove(pos);
            }
        if (!end)
            return;
        running.remove(id);
        job.pending.remove(id);
        if (phase.equals("stopped")) {
            String reason = Values.text(event, "reason", "");
            if ("Stopped by model".equals(reason)) {
                for (var check : List.copyOf(job.checks.values())) {
                    if (check.actions.remove(id) && check.actions.isEmpty()) {
                        job.checks.remove(check.id);
                        if (session.tasks().owns(check.id))
                            session.tasks().pause("replan");
                    }
                }
                if (job.pending.isEmpty())
                    phase("inspect");
                return;
            }
            if (event.has("referencePoint")) {
                job.reference = Component.translatable(
                        Values.flag(event, "referenceUnloaded", false)
                                ? "atelier.reason.unloaded"
                                : "atelier.reason.reference",
                        RegionCoordinates.point(Values.point(event, "referencePoint")));
                job.reason = job.reference.getString();
            } else if (reason.equals("Connection closed") || job.disconnected && reason.equals("Stopped by player"))
                job.reason = I18n.get("atelier.reason.connection");
            else if (reason.equals("Stopped by player"))
                job.stopped = true;
            else
                job.reason = switch (reason) {
                    case "Player restricted access to this selection" -> I18n.get("atelier.reason.access");
                    case "Owner left the world or lost permission" -> I18n.get("atelier.reason.owner");
                    case "A new protection overlaps this action" -> I18n.get("atelier.reason.protected");
                    default -> reason.isBlank() ? I18n.get("atelier.unknown") : reason;
                };
            job.sealed = true;
            job.checks.clear();
            session.tasks().pause("interrupted");
        }
    }

    public Set<BlockPos> residuals() {
        var result = new HashSet<BlockPos>();
        for (var entry : outstanding.entrySet()) {
            var anchor = anchors.find(entry.getKey());
            if (anchor != null && anchors.here(anchor) && !anchors.blocked(anchor))
                result.addAll(entry.getValue());
        }
        return result;
    }
    private JsonObject verification(Verification check) {
        var args = new JsonObject();
        args.addProperty("design", check.id);
        args.addProperty("conversation", session.scope);
        return args;
    }
    private JsonObject ticket(Verification check) {
        var request = verification(check);
        request.addProperty("ticket", check.ticket);
        return request;
    }

    private boolean live(Job job, Verification check) {
        return jobs.contains(job) && job.next() == check && !job.stopped && !job.disconnected;
    }

    CompletableFuture<JsonObject> repair(JsonObject args) {
        String token = Values.required(args, "ticket");
        var job = jobs.stream().filter(j -> j.next() != null && token.equals(j.next().ticket)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Expired ticket"));
        var check = job.next();
        if (!live(job, check) || check.checking || check.staged)
            throw new IllegalStateException("Wait for review");
        var request = ticket(check);
        String op = Values.required(args, "op");
        if (op.equals("repair_page")) {
            request.addProperty("offset", Values.integer(args, "offset", 0, 0, Integer.MAX_VALUE));
            return session.link().call("repair_page", request);
        }
        if (op.equals("repair_end")) {
            residuals(job, check, 0);
            var result = new JsonObject();
            result.addProperty("stopped", true);
            return CompletableFuture.completedFuture(result);
        }
        session.team().guard(null, request);
        if (args.has("positions"))
            request.add("positions", args.getAsJsonArray("positions"));
        var result = session.design().repair(check.id, request);
        check.checking = true;
        return result.whenComplete((receipt, error) -> {
            check.checking = false;
            if (!live(job, check))
                return;
            if (error != null || receipt.has("error")) {
                check.failedRepairs++;
                check.waitUntil = tick + 400;
            } else {
                check.staged = true;
                phase("inspect");
            }
        });
    }

    void discardRepair(String id) {
        for (var job : List.copyOf(jobs)) {
            var check = job.next();
            if (check != null && check.id.equals(id) && check.ticket != null && !check.checking) {
                check.staged = false;
                residuals(job, check, 0);
            }
        }
    }

    // The model receives a bounded sample. If work stops, fetch every marker without expanding
    // the model's context or putting a million coordinates into a single network frame.
    private void residuals(Job job, Verification check, int offset) {
        check.checking = true;
        var args = ticket(check);
        args.addProperty("points", true);
        args.addProperty("offset", offset);
        session.link().call("repair_page", args).whenComplete((page, error) -> {
            if (!live(job, check))
                return;
            if (error != null || !page.has("points")) {
                job.unknown += Math.max(0, check.remaining - offset);
                failed(job, check);
                return;
            }
            for (var cell : page.getAsJsonArray("points"))
                job.missed.add(BlockPos.of(cell.getAsLong()));
            if (page.has("nextOffset"))
                residuals(job, check, page.get("nextOffset").getAsInt());
            else
                failed(job, check);
        });
    }

    private void renew(Job job, Verification check, int rounds) {
        check.checking = true;
        session.team().renewRepairs(rounds, check.remaining).whenComplete((answer, error) -> {
            if (!live(job, check) || session.constructionPaused())
                return;
            if (error != null || !Values.flag(answer, "extend", false)) {
                residuals(job, check, 0);
                return;
            }
            session.link().call("repair_extend", ticket(check)).whenComplete((ack, failed) -> {
                if (!live(job, check))
                    return;
                if (failed != null || !ack.has("additional")) {
                    residuals(job, check, 0);
                    return;
                }
                check.ticket = null;
                check.failedRepairs = 0;
                check.checking = false;
                job.quiet = tick;
            });
        });
    }

    private JsonObject lastVerification;
    void describe(JsonObject snapshot) {
        if (lastVerification != null)
            snapshot.add("lastVerification", lastVerification.deepCopy());
    }
    private void recordVerification(Verification check, boolean verified) {
        lastVerification = new JsonObject();
        lastVerification.addProperty("stage", check.id);
        lastVerification.addProperty("verified", verified);
        if (verified || check.remaining > 0)
            lastVerification.addProperty("remaining", verified ? 0 : check.remaining);
    }
    private void verified(Job job, Verification check) {
        recordVerification(check, true);
        job.checks.remove(check.id);
        job.quiet = tick;
        boolean advance = session.tasks().verified(check.id);
        if (advance) {
            phase("inspect");
            var next = session.tasks().describe(false);
            var message = "[Atelier 阶段验收] 已回读世界，阶段 " + check.id + " 与方案一致。" + next
                    + (session.tasks().running() ? " 继续当前未完成项，核对现场后执行。" : " 全部阶段已验收，简短告知玩家结果。");
            if (!session.continueQuestion(message))
                session.tasks().pause("delivery");
        }
    }
    private void failed(Job job, Verification check) {
        recordVerification(check, false);
        job.checks.remove(check.id);
        if (session.tasks().owns(check.id))
            session.tasks().pause("verification");
    }
    private void verify(Job job, Verification check) {
        check.checking = true;
        session.link().call("repair_check", verification(check)).whenComplete((report, error) -> {
            check.checking = false;
            if (!jobs.contains(job) || job.next() != check || job.stopped || job.disconnected)
                return;
            if (error != null || !report.has("differences")) {
                if (++check.checks <= 2) {
                    job.quiet = tick;
                    return;
                }
                job.reason = I18n.get("atelier.repair.unknown");
                failed(job, check);
                return;
            }
            if (report.get("remaining").getAsInt() == 0) {
                verified(job, check);
                return;
            }
            check.remaining = report.get("remaining").getAsInt();
            check.checks = 0;
            check.ticket = Values.required(report, "ticket");
            if (report.get("blocked").getAsInt() >= check.remaining || check.failedRepairs >= 2) {
                residuals(job, check, 0);
                return;
            }
            if (report.get("roundsLeft").getAsInt() == 0) {
                renew(job, check, report.get("rounds").getAsInt());
                return;
            }
            check.waitUntil = tick + 3600;
            if (!session.continueQuestion(
                    "[Atelier 自动验收] 核对支撑与更新顺序。atelier_action op=repair 加 ticket 准备补修草稿，默认覆盖全部可修目标，可传 positions 选子集。可用 repair_page 和 options.offset 查其余差异，需要增补支撑时可在草稿内追加 build。最后 present 交付本轮补修，将自动回读。不能修则用 repair_end 和 ticket 结束并说明。"
                            + report))
                residuals(job, check, 0);
        });
    }
    private void finish(Job job) {
        release(job);
        if (job.areas.isEmpty())
            return;
        String state = job.state(job.count());
        var detail = job.detail(job.count());
        String label = null;
        for (var a : anchors.entries()) {
            if (!job.regions.contains(a.id()))
                continue;
            var bounds = a.bounds().aabb();
            var areas = job.areas.stream().filter(bounds::intersects).toList();
            if (areas.isEmpty())
                continue;
            var remaining = new HashSet<BlockPos>();
            for (var pos : job.missed)
                if (a.bounds().contains(pos))
                    remaining.add(pos);
            if (!remaining.isEmpty())
                outstanding.put(a.id(), remaining);
            int count = job.unknown + remaining.size();
            var local = job.state(count);
            if (label == null && local.equals(state))
                label = a.title();
            anchors.result(a, local);
            if (local.equals("complete")) {
                var visit = new Visit();
                visit.outcome = anchors.outcome(a);
                for (var area : areas)
                    visit.areas.add(bounds.intersect(area));
                visits.put(a.id(), visit);
            } else if (!job.detail(count).getString().isEmpty())
                problems.put(a.id(), job.detail(count));
        }
        if (!state.equals("stopped"))
            notify(state, Component.literal(label == null ? job.name : label)
                    .append(detail.getString().isEmpty() ? "" : "  ").append(detail));
    }

    void tick(boolean busy) {
        var mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null || mc.isPaused())
            return;
        tick++;
        for (var job : List.copyOf(jobs)) {
            if (!job.pending.isEmpty() || job.reserving)
                continue;
            var check = job.next();
            if (check != null && !job.stopped && !job.disconnected) {
                if (check.checking || check.staged || tick - job.quiet < 20
                        || check.ticket != null && (busy || tick < check.waitUntil))
                    continue;
                if (check.ticket != null) {
                    check.failedRepairs = 2;
                    check.ticket = null;
                }
                verify(job, check);
                continue;
            }
            if (!job.stopped && !job.disconnected && (busy || session.design().hasDraft()
                    || session.tasks().running()
                    || !job.sealed && (job.claimed || job.areas.isEmpty() || tick - job.quiet < 45)))
                continue;
            finish(job);
            if (job == current)
                current = null;
            jobs.remove(job);
        }
        if (!visits.isEmpty()) {
            for (var a : anchors.managed()) {
                var visit = visits.get(a.id());
                if (visit == null)
                    continue;
                if (anchors.locked(a) || anchors.outcome(a) != visit.outcome) {
                    visits.remove(a.id());
                    continue;
                }
                if (anchors.here(a)
                        && visit.areas.stream().anyMatch(box -> box.distanceToSqr(mc.player.position()) <= 256)) {
                    if (++visit.nearby >= 100) {
                        visits.remove(a.id());
                        anchors.result(a, null);
                    }
                } else
                    visit.nearby = 0;
            }
        }
        expire(System.nanoTime());
    }

    private void expire(long now) {
        notices.removeIf(t -> now >= t.end);
    }

    public void clearReview() {
        notices.removeIf(t -> t.state.equals("planning") || t.state.equals("blocked"));
    }
    public void notify(String state, String message) {
        notify(state, Component.literal(message));
    }
    private void notify(String state, Component message) {
        long now = System.nanoTime();
        expire(now);
        int limit = session.workspace().toastLimit();
        while (notices.size() >= 2 * limit)
            notices.removeFirst();
        notices.addLast(new Toast(state, message, now));
        trim(now);
    }
    private void trim(long now) {
        int remaining = session.workspace().toastLimit();
        for (var t : notices.reversed())
            if (t.end - now > SLIDE && --remaining < 0)
                t.dismiss(now);
    }

    public ScreenRectangle noticeBounds(int width) {
        expire(System.nanoTime());
        if (notices.isEmpty() || Minecraft.getInstance().options.hideGui)
            return null;
        int height = 0;
        for (var toast : notices) {
            height += 25 + 11 * lines(toast, width).size();
        }
        int w = Math.min(width - 12, 222);
        return new ScreenRectangle(width - w - 6, 7, w, height);
    }

    public void draw(GuiGraphics g) {
        layout(g, g.guiWidth(), -1, -1);
    }

    public boolean dismiss(int width, double x, double y) {
        return layout(null, width, x, y);
    }

    private boolean layout(GuiGraphics g, int screenWidth, double mouseX, double mouseY) {
        long now = System.nanoTime();
        expire(now);
        if (Minecraft.getInstance().options.hideGui)
            return false;
        trim(now);
        int target = 7;
        for (var toast : notices.reversed()) {
            if (toast.frame == 0)
                toast.y = target;
            else
                toast.y += (target - toast.y) * (1 - Math.pow(.5, (now - toast.frame) / 38_000_000d));
            toast.frame = now;
            target += 25 + 11 * lines(toast, screenWidth).size();
        }
        for (var toast : g == null ? notices.reversed() : notices) {
            int y = (int) Math.round(toast.y);
            var rows = lines(toast, screenWidth);
            int w = width(toast, screenWidth), height = 21 + rows.size() * 11;
            double slide = Math.max(0, 1 - Math.min(now - toast.start, toast.end - now) / (double) SLIDE);
            int x = screenWidth - w - 6 + (int) ((w + 6) * slide * slide);
            if (g != null)
                drawToast(g, toast, x, y, w, height, rows, now);
            else if (mouseX >= x && mouseX < x + w && mouseY >= y && mouseY < y + height) {
                toast.dismiss(now);
                return true;
            }
        }
        return false;
    }
    private static int width(Toast toast, int screenWidth) {
        return Math.min(screenWidth - 12, Math.clamp(Minecraft.getInstance().font.width(toast.message) + 20, 128, 222));
    }
    private static List<net.minecraft.util.FormattedCharSequence> lines(Toast toast, int screenWidth) {
        return Minecraft.getInstance().font.split(toast.message,
                width(toast, screenWidth) - 17);
    }
    private void drawToast(GuiGraphics g, Toast toast, int x, int y, int w, int height,
            List<net.minecraft.util.FormattedCharSequence> rows, long now) {
        var font = Minecraft.getInstance().font;
        int color = Anchors.tint(toast.state, false);
        boolean error = toast.state.equals("failed") || toast.state.equals("conflict") || toast.state.equals("blocked");
        String title = (error ? "!  " : "") + Anchors.state(toast.state);
        g.fill(x, y, x + w, y + height, 0xf1101f2b);
        g.fill(x, y, x + 2, y + height, color);
        g.drawString(font, title, x + 9, y + 6, color, false);
        for (int i = 0; i < rows.size(); i++)
            g.drawString(font, rows.get(i), x + 9, y + 18 + i * 11, 0xffe9f4fa, false);
        int remaining = (int) (w * (toast.end - now) / LIFETIME);
        g.fill(x, y + height - 1, x + remaining, y + height, color);
    }
}
