package me.bluefunny.atelier.server;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import me.bluefunny.atelier.axiom.AxiomCanvas;
import me.bluefunny.atelier.edit.ActionReport;
import me.bluefunny.atelier.edit.BlockLinks;
import me.bluefunny.atelier.edit.BuildAction;
import me.bluefunny.atelier.edit.BuildHistory;
import me.bluefunny.atelier.edit.BuildPlan;
import me.bluefunny.atelier.edit.Connections;
import me.bluefunny.atelier.edit.EditPages;
import me.bluefunny.atelier.edit.HistoryStorage;
import me.bluefunny.atelier.edit.NativeBatch;
import me.bluefunny.atelier.edit.ObservedBlock;
import me.bluefunny.atelier.edit.SectionCells;
import me.bluefunny.atelier.edit.Stamp;
import me.bluefunny.atelier.edit.StructureUploads;
import me.bluefunny.atelier.edit.Terrain;
import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.network.ProjectionRange;
import me.bluefunny.atelier.protocol.HistoryAreas;
import me.bluefunny.atelier.protocol.ProjectRegions;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.survey.ExactSurvey;
import me.bluefunny.atelier.survey.WorldSurvey;

/** All callbacks run on the owning server's thread. Reconnecting does not grant a new action id. */
final class Worksite {
    private static int viewerRadiusSquared(ServerPlayer player) {
        int distance = ProjectionRange.blocks(Math.min(player.requestedViewDistance(),
                player.serverLevel().getServer().getPlayerList().getViewDistance()));
        return distance * distance;
    }

    private final Map<UUID, Set<ServerPlayer>> viewers = new HashMap<>();

    private static boolean publicGeometry(BuildAction a) {
        return a.design() == null && !a.agent().startsWith("Player@") && !a.edits().isEmpty()
                && a.edits().size() <= EditPages.THRESHOLD;
    }

    private final ServerLevel level;
    private final UUID owner;
    private final Map<String, BuildHistory> projects = new HashMap<>();

    private record Boundary(String conversation, BuildHistory project, int size, Map<UUID, Integer> offsets,
            Map<UUID, List<NativeBatch.Edit>> drafts, List<BuildAction> archived) {
    }

    void retainHistory(boolean enabled) {
        book.undo().retain(enabled ? marks.undo() : null);
    }

    private final Map<Object, String> readingHistory = new HashMap<>();

    private CompletableFuture<ProjectUndo.Point> loadHistory(ServerPlayer player, ProjectUndo.Query query) {
        requireBuild(player);
        var project = history;
        var mask = access();
        var token = new Object();
        String conversation = query.conversation();
        boolean latest = query.target() == null;
        int size = liveCount(project, conversation);
        var pending = latest
                ? project.pending().stream()
                        .filter(action -> !action.finished() && (conversation.isEmpty()
                                || action.conversation().equals(conversation)))
                        .toList()
                : List.<BuildAction>of();
        readingHistory.put(token, conversation);
        return book.undo().load(level, owner, project, book.actionOrder(), query, slices,
                visitor -> scratch != null && scratch.canEditNbt(visitor),
                () -> !readingHistory.containsKey(token) || project != history || !mask.equals(access())
                        || player.isRemoved() || WorkOrigin.level(player) != level || !NativeBatch.canBuild(player)
                        || latest && (size != liveCount(project, conversation)
                                || pending.stream().anyMatch(BuildAction::finished)))
                .whenComplete((point, error) -> readingHistory.remove(token));
    }

    private static int liveCount(BuildHistory project, String conversation) {
        return conversation.isEmpty() ? project.actions().size() : project.conversation(conversation).size();
    }

    CompletableFuture<JsonObject> rewind(ServerPlayer player, JsonObject args, boolean apply) {
        requireBuild(player);
        var marker = Values.id(args, "marker");
        var conversation = Values.id(args, "conversation").toString();
        var current = boundaries.get(marker);
        var query = current == null ? book.undo().rewind(marker, conversation, book.selected()) : null;
        if (query == null) {
            return apply
                    ? prepareRewind(player, args, current)
                    : CompletableFuture.completedFuture(checkRewindPoint(player, args, current));
        }

        return loadHistory(player, query).thenCompose(point -> {
            var boundary = point == null
                    ? null
                    : new Boundary(conversation, history, 0, point.offsets(), Map.of(), point.actions());
            return apply
                    ? prepareRewind(player, args, boundary)
                    : CompletableFuture.completedFuture(checkRewindPoint(player, args, boundary));
        });
    }

    private final Map<UUID, Boundary> boundaries = new LinkedHashMap<>();

    private final Map<String, Object> loadingRewinds = new HashMap<>();

    JsonObject markRewind(ServerPlayer player, JsonObject args) {
        requireBuild(player);
        var marker = Values.id(args, "marker");
        var conversation = Values.id(args, "conversation").toString();
        var offsets = new HashMap<UUID, Integer>();
        var drafts = new HashMap<UUID, List<NativeBatch.Edit>>();
        for (var a : history.pending()) {
            if (!a.conversation().equals(conversation)) {
                continue;
            }

            offsets.put(a.id(), a.changes().size());
            if (a.staged() && !a.finished() && a.agent().endsWith("@" + conversation)) {
                drafts.put(a.id(), a.draftSnapshot());
            }
        }

        if (boundaries.size() >= ProjectUndo.POINTS && !boundaries.containsKey(marker)) {
            boundaries.remove(boundaries.keySet().iterator().next());
        }
        var previous = boundaries.putIfAbsent(marker,
                new Boundary(conversation, history, history.conversation(conversation).size(), offsets, drafts, null));
        // A staged design needs its original in-memory snapshot and review. Never resurrect it from a chat.
        if (previous == null && drafts.isEmpty() && book.undo().enabled()) {
            book.undo().mark(marker, conversation, book.selected(), offsets);
            book.setDirty();
        }
        var reply = checkRewindPoint(player, args, boundaries.get(marker));
        reply.addProperty("persistent", previous == null && drafts.isEmpty() && book.undo().enabled());
        return reply;
    }

    private JsonObject checkRewindPoint(ServerPlayer player, JsonObject args, Boundary boundary) {
        requireBuild(player);
        var result = new JsonObject();
        result.addProperty("available", boundary != null && boundary.project() == history
                && boundary.conversation().equals(Values.id(args, "conversation").toString()));
        return result;
    }

    private CompletableFuture<JsonObject> prepareRewind(ServerPlayer player, JsonObject args, Boundary boundary) {
        requireBuild(player);
        var conversation = Values.id(args, "conversation").toString();
        if (boundary == null || !conversation.equals(boundary.conversation()) || boundary.project() != history) {
            throw new IllegalStateException("Unknown rewind point in this conversation");
        }
        if (planning.values().stream().anyMatch(plan -> plan.agent().endsWith("@" + conversation))) {
            throw new IllegalStateException("Wait for planning to finish");
        }

        UUID request = requestId(args);
        if (history.contains(request)) {
            var existing = history.get(request);
            if (!existing.agent().equals("Player@" + conversation)
                    || !existing.label().equals(args.has("compensate") ? "Rewind recovery" : "Rewind")) {
                throw new IllegalStateException("Rewind id already used");
            }

            access().checkRead(existing);
            return CompletableFuture.completedFuture(receipt(existing));
        }
        if (book.contains(request) || planning.containsKey(request)) {
            throw new IllegalStateException("Rewind id already used");
        }

        var live = history.conversation(conversation);
        int liveCount = live.size();
        var entries = boundary.archived() == null ? live : boundary.archived();
        if (args.has("compensate")) {
            var original = history.get(Values.id(args, "compensate"));
            if (entries.isEmpty() || entries.getLast() != original || !original.agent().equals("Player@" + conversation)
                    || !original.label().equals("Rewind") || !original.finished()
                    || !original.reason().equals("Rewind interrupted by a change") || original.changes().isEmpty()) {
                throw new IllegalStateException("No interrupted rewind available for recovery");
            }
        }

        var sourceAccess = access();
        var plan = new RewindPlan();
        var reversing = new ArrayList<BuildAction>();
        int count = entries.size();
        for (int i = 0; i < count; i++) {
            var action = entries.get(i);
            if (args.has("compensate") && !action.id().equals(Values.id(args, "compensate"))) {
                continue;
            }
            if (i < boundary.size() && !boundary.offsets().containsKey(action.id())) {
                continue;
            }
            if (!action.finished() && !action.staged()) {
                throw new IllegalStateException("Wait for construction to finish");
            }

            int start = boundary.offsets().getOrDefault(action.id(), 0);
            if (start < action.changes().size()) {
                if (history.contains(action.id())) {
                    access().checkRead(action);
                } else {
                    previous(args, action.id());
                }
                reversing.add(action);
                plan.add(action.changes(), start);
            }
        }
        var token = new Object();
        if (loadingRewinds.putIfAbsent(conversation, token) != null) {
            throw new IllegalStateException("Rewind in progress");
        }

        BooleanSupplier cancelled = () -> loadingRewinds.get(conversation) != token
                || !sourceAccess.equals(access())
                || WorkOrigin.level(player) != level || player.isRemoved() || history != boundary.project()
                || !NativeBatch.canBuild(player) || history.conversation(conversation).size() != liveCount
                || boundary.archived() != null && !book.undo().enabled()
                || planning.values().stream().anyMatch(a -> a.agent().endsWith("@" + conversation));
        try {
            return plan.prepare(slices, cancelled).thenCompose(edits -> {
                try {
                    if (cancelled.getAsBoolean()) {
                        throw new IllegalStateException("Rewind cancelled");
                    }
                    if (!plan.conflicts.isEmpty()) {
                        return CompletableFuture.completedFuture(conflicted(plan.conflicts.size()));
                    }

                    if (edits.isEmpty()) {
                        return recoverDraft(player, args, boundary, cancelled);
                    }
                    var action = BuildAction.restoration(request, owner, "Player@" + conversation,
                            args.has("compensate") ? "Rewind recovery" : "Rewind", 4096, edits);
                    reversing.forEach(action::reverseOf);
                    action.checkInstruments(player);
                    return checkRewind(player, action, args, cancelled)
                            .whenComplete((v, error) -> {
                                if (!history.contains(request)) {
                                    action.releaseStorage();
                                }
                            });
                } catch (RuntimeException failure) {
                    if (edits instanceof EditPages pages) {
                        pages.close();
                    }

                    throw failure;
                } finally {
                    if ((!plan.conflicts.isEmpty() || edits.isEmpty()) && edits instanceof EditPages pages) {
                        pages.close();
                    }
                }
            }).whenComplete((v, e) -> loadingRewinds.remove(conversation, token));
        } catch (RuntimeException failure) {
            loadingRewinds.remove(conversation, token);
            throw failure;
        }
    }

    private CompletableFuture<JsonObject> checkRewind(ServerPlayer player, BuildAction action, JsonObject args,
            BooleanSupplier cancelled) {
        var mask = access();
        var protections = book.protections();
        var edits = action.edits();
        try {
            checkAssignment(args, edits);
            mask.checkWrite(edits);
        } catch (IllegalStateException | IllegalArgumentException rejected) {
            return CompletableFuture.completedFuture(conflicted(1));
        }

        var linked = new HashMap<BlockPos, NativeBatch.Edit>();
        for (var e : action.linkedEdits()) {
            if (BlockLinks.partner(e) != null) {
                linked.put(e.pos(), e);
            }
        }

        var conflicts = new SectionCells();
        var scan = new EditScan(List.of(action), player, marks, scope, false);
        return scan.run(slices, cancelled, Set.of(), (a, range, view, ignored) -> {
            for (var e : range) {
                if (!NativeBatch.canRestore(player, e, linked) ||
                        !e.before().equals(ObservedBlock.read(view.chunk(e.pos()), e.pos())) ||
                        !protections.isEmpty()
                                && protections.values().stream().anyMatch(box -> box.contains(e.pos()))) {
                    conflicts.add(e.pos());
                }
            }
        }, changed -> {
            conflicts.addAll(changed);
            if (!conflicts.isEmpty()) {
                return conflicted(conflicts.size());
            }

            if (history.contains(action.id()) || book.contains(action.id()) || planning.containsKey(action.id())) {
                throw new IllegalStateException("Rewind id already used");
            }
            action.checkInstruments(player);
            checkAssignment(args, edits);
            if (!protections.equals(book.protections())) {
                return conflicted(1);
            }
            // Bridge the gap between the last read and first dispatch without reloading every chunk.
            var watch = marks.new Inspection();
            if (edits instanceof EditPages pages) {
                for (var page : pages.pages()) {
                    watch.read.add(page.section(), page.cells());
                }
            } else {
                for (var e : edits) {
                    watch.read.add(e.pos());
                }
            }

            action.watchRestore(watch::close);
            action.guardRestore(() -> watch.changed.isEmpty(),
                    () -> mask.equals(access()) && protections.equals(book.protections()));
            try {
                action.start(level.getGameTime() + 1);
                history.add(action);
            } catch (RuntimeException failure) {
                watch.close();
                throw failure;
            }

            book.accept(action, args.deepCopy());
            publish(action);
            return receipt(action);
        });
    }

    private CompletableFuture<JsonObject> recoverDraft(ServerPlayer player, JsonObject args, Boundary boundary,
            BooleanSupplier cancelled) {
        var result = new JsonObject();
        if (!args.has("version") || boundary.drafts().isEmpty()) {
            return CompletableFuture.completedFuture(result);
        }

        UUID version = Values.id(args, "version");
        var staged = history.pending().stream()
                .filter(a -> a.staged() && !a.finished() && version.equals(a.design())
                        && a.conversation().equals(boundary.conversation()))
                .toList();
        if (!staged.stream().map(BuildAction::id).toList().containsAll(boundary.drafts().keySet())) {
            throw new IllegalStateException("Previous draft is no longer available");
        }

        var snapshots = new ArrayList<BuildAction>();
        for (var a : staged) {
            var saved = boundary.drafts().getOrDefault(a.id(), List.of());
            access().checkWrite(saved);
            checkAssignment(args, saved);
            if (!saved.isEmpty()) {
                snapshots.add(new BuildAction(a.id(), owner, a.agent(), a.label(), 1, saved, Map.of()));
            }
        }

        var conflicts = new SectionCells();
        var revision = revisions.get(version);
        return new EditScan(snapshots, player, marks, scope, false).run(slices, () -> cancelled.getAsBoolean()
                || revision != revisions.get(version) || staged.stream().anyMatch(a -> a.finished() || !a.staged()),
                Set.of(), (a, range, view, ignored) -> {
                    for (var e : range) {
                        if (!e.before().equals(ObservedBlock.read(view.chunk(e.pos()), e.pos()))) {
                            conflicts.add(e.pos());
                        }
                    }
                }, changed -> {
                    conflicts.addAll(changed);
                    if (!conflicts.isEmpty()) {
                        return conflicted(conflicts.size());
                    }

                    for (var saved : snapshots) {
                        checkAssignment(args, saved.edits());
                    }
                    reviews.remove(version);
                    confirmations.remove(version);
                    for (var a : staged) {
                        a.restoreDraft(boundary.drafts().getOrDefault(a.id(), List.of()));
                        project(player, a);
                    }

                    result.addProperty("restoredDraft", true);
                    return result;
                });
    }

    private static JsonObject conflicted(int count) {
        var result = new JsonObject();
        result.addProperty("conflict", count);
        return result;
    }

    private BuildHistory history;
    private SiteMarks.Scope scope;
    private final SiteMarks marks;
    private final Map<UUID, PendingPlan> planning = new HashMap<>();
    private final String displayName;
    private final ProjectBook book;
    private final Map<UUID, RepairCycle> repairs = new HashMap<>();
    private final Map<UUID, List<BuildAction>> reviews = new HashMap<>();

    private record Confirmation(String token, Map<BlockPos, ObservedBlock> changes) {
    }

    private final Map<UUID, Confirmation> confirmations = new HashMap<>();

    private JsonObject reread(Collection<BlockPos> positions) {
        var answer = Values.error(
                "World changed since survey. No writes accepted. Read changes with atelier_section (from, to, source=world), then resubmit affected parts.");
        var sample = new JsonArray();
        BlockBox bounds = null;
        for (var pos : positions) {
            access().checkRead(pos);
            bounds = bounds == null ? BlockBox.of(pos) : bounds.include(pos);
            if (sample.size() < 32) {
                sample.add(Values.point(pos));
            }
        }

        if (positions.size() > 32) {
            answer.add("from", Values.point(bounds.min()));
            answer.add("to", Values.point(bounds.max()));
        }
        answer.addProperty("code", "world_changed");
        answer.addProperty("total", positions.size());
        answer.add("changes", sample);
        return answer;
    }

    // These operations are player control packets, never exported as model tools.
    private static final class Preparation {
        final UUID conversation;
        final UUID automatic;
        boolean cancelled;

        Preparation(String operation, JsonObject args) {
            conversation = Values.id(args, "conversation");
            automatic = operation.equals("design_approve") && args.has("automaticApproval")
                    ? Values.id(args, "automaticApproval")
                    : null;
        }
    }

    private final Map<UUID, Preparation> preparing = new HashMap<>();

    CompletableFuture<JsonObject> prepareDesign(ServerPlayer player, String operation, JsonObject args) {
        var id = Values.id(args, "version");
        if (operation.equals("design_cancel_approval")) {
            var pending = preparing.get(id);
            var answer = new JsonObject();
            if (pending != null && Values.id(args, "automaticApproval").equals(pending.automatic)
                    && Values.id(args, "conversation").equals(pending.conversation)) {
                pending.cancelled = true;
                answer.addProperty("cancelled", true);
            }

            return CompletableFuture.completedFuture(answer);
        }
        if (!operation.equals("design_present") && !operation.equals("design_approve")) {
            var result = design(player, operation, args);
            if (!operation.equals("projection_view")) {
                preparing.remove(id);
            }

            return CompletableFuture.completedFuture(result);
        }
        requireBuild(player);
        var project = history;
        var actions = history.pending().stream().filter(a -> id.equals(a.design()) && a.staged() && !a.finished())
                .toList();
        if (actions.isEmpty()) {
            throw new IllegalStateException("No complete design available");
        }

        for (var a : actions) {
            access().checkRead(a);
            checkOwner(args, a);
            a.checkInstruments(player);
            checkConstruction(Values.id(args, "conversation").toString(), a.edits());
        }

        var check = new Validation();
        var revision = revisions.get(id);
        var token = new Preparation(operation, args);
        if (preparing.putIfAbsent(id, token) != null) {
            throw new IllegalStateException("Review in progress");
        }

        BooleanSupplier stale = () -> token.cancelled || preparing.get(id) != token
                || history != project
                || WorkOrigin.level(player) != level || player.isRemoved();
        try {
            var validation = new EditScan(actions, player, marks, scope);
            return validation.run(slices, () -> stale.getAsBoolean() || revisions.get(id) != revision, Set.of(),
                    (action, range, view, reshaped) -> {
                        action.validateRange(level, player, range, check.changes, check.dependencies);
                        check.dependencies.addAll(reshaped);
                    }, changed -> {
                        if (!actions.equals(history.pending().stream()
                                .filter(a -> id.equals(a.design()) && a.staged() && !a.finished()).toList())) {
                            throw new IllegalStateException("Design changed while loading chunks");
                        }

                        check.dependencies.addAll(changed);
                        return design(player, operation, args, check);
                    }).handle((result, failure) -> {
                        preparing.remove(id, token);
                        if (token.cancelled) {
                            var reply = new JsonObject();
                            reply.addProperty("cancelled", true);
                            reply.addProperty("awaitingPlayer", true);
                            return reply;
                        }

                        if (failure != null) {
                            throw new CompletionException(failure);
                        }
                        return result;
                    });
        } catch (RuntimeException failure) {
            preparing.remove(id, token);
            throw failure;
        }
    }

    private static final class Validation {
        final Map<BlockPos, ObservedBlock> changes = new LinkedHashMap<>();
        final Set<BlockPos> dependencies = new LinkedHashSet<>();
    }

    JsonObject design(ServerPlayer player, String operation, JsonObject args) {
        return design(player, operation, args, null);
    }

    private JsonObject design(ServerPlayer player, String operation, JsonObject args, Validation checked) {
        UUID id = Values.id(args, "version");
        var actions = history.pending().stream().filter(a -> id.equals(a.design()) && a.staged() && !a.finished())
                .toList();
        var conversation = Values.id(args, "conversation").toString();
        for (var action : actions) {
            checkOwner(args, action);
        }

        for (var plan : planning.values()) {
            if (id.toString().equals(Values.text(plan.arguments(), "review", ""))
                    && !conversation.equals(Values.text(plan.arguments(), "conversation", ""))) {
                throw new IllegalStateException("This design belongs to another conversation");
            }
        }

        var report = new JsonObject();
        if (operation.equals("projection_view")) {
            requireBuild(player);
            if (actions.isEmpty()) {
                throw new IllegalStateException("Draft no longer exists");
            }

            window.setVisible(id, Values.flag(args, "visible", false),
                    Values.integer(args, "overviewRadius", 0, 0,
                            ProjectionRange.MAX_OVERVIEW));
            return report;
        }

        var prior = confirmations.remove(id);
        if (operation.equals("design_revise")) {
            reviews.remove(id);
            report.addProperty("revising", true);
            return report;
        }

        if (operation.equals("design_discard")) {
            revisions.remove(id);
            reviews.remove(id);
            for (var a : actions) {
                stop(a, "Design discarded");
            }

            for (var entry : Map.copyOf(planning).entrySet()) {
                var pending = entry.getValue();
                if (id.toString().equals(Values.text(pending.arguments(), "review", ""))) {
                    planning.remove(entry.getKey());
                    pending.receipt().completeExceptionally(new IllegalStateException("Design discarded"));
                }
            }

            for (var cycle : repairs.values()) {
                if (id.equals(cycle.staged) && conversation.equals(cycle.conversation)) {
                    cycle.staged = null;
                }
            }

            report.addProperty("discarded", true);
            return report;
        }
        requireBuild(player);
        if (actions.isEmpty() || planning.values().stream()
                .anyMatch(p -> id.toString().equals(Values.text(p.arguments(), "review", "")))) {
            throw new IllegalStateException("No complete design available");
        }

        var ids = new HashSet<String>();
        var occupied = new SectionCells();
        for (var a : actions) {
            access().checkRead(a);
            a.checkInstruments(player);
            if (a.phase() != BuildAction.Phase.PREVIEW) {
                throw new IllegalStateException("Design changed");
            }

            ids.add(a.id().toString());
            if (a.pages() != null) {
                if (occupied.intersects(a.pages())) {
                    throw new IllegalArgumentException("Overlapping edits. Combine the affected parts into one build.");
                }

                for (var page : a.pages().pages()) {
                    occupied.add(page.section(), page.cells());
                }
            } else {
                for (var edit : a.edits()) {
                    if (!occupied.add(edit.pos())) {
                        throw new IllegalArgumentException(
                                "Overlapping edits. Combine the affected parts into one build.");
                    }
                }
            }
        }

        if (!AtelierPackets.matchesDesign(ids, args.get("actions"))) {
            throw new IllegalStateException("Review the entire current design");
        }
        var source = actions.getFirst().repair();
        var retry = source == null ? null : repairs.get(source);
        if (source != null && (retry == null || !id.equals(retry.staged) || retry.project != history
                || !conversation.equals(retry.conversation))) {
            throw new IllegalStateException("Repair expired");
        }
        if (retry != null) {
            retry.checkRead(access());
            retry.checkRevision(occupied);
        }

        boolean presenting = operation.equals("design_present");
        if (!presenting && !actions.equals(reviews.get(id))) {
            throw new IllegalStateException("Review expired");
        }
        var validation = checked == null ? new Validation() : checked;
        var changes = validation.changes;
        var dependencies = validation.dependencies;
        if (book.protections().values().stream().anyMatch(occupied::overlaps)) {
            throw new IllegalStateException("Project protection");
        }

        for (var a : actions) {
            checkConstruction(conversation, a.edits());
            if (checked == null) {
                a.validateDesign(level, player, changes, dependencies);
            }
        }

        if (checked == null) {
            var selections = access();
            dependencies.addAll(Connections.changed(level, actions, pos -> selections.readableNeighbor(level, pos)));
        }
        if (!dependencies.isEmpty()) {
            dependencies.addAll(changes.keySet());
            reviews.remove(id);
            return reread(dependencies);
        }

        var supplied = Values.text(args, "confirm", "");
        if (!changes.isEmpty()) {
            if (!presenting && prior != null && prior.token().equals(supplied) && changes.equals(prior.changes())) {
                BuildAction.rebase(actions, changes);
            } else {
                var conflict = reread(changes.keySet());
                if (!presenting) {
                    var challenge = new Confirmation(UUID.randomUUID().toString(), changes);
                    confirmations.put(id, challenge);
                    conflict.addProperty("confirm", challenge.token());
                }

                return conflict;
            }
        } else if (!supplied.isEmpty()) {
            throw new IllegalStateException("Confirmation expired");
        }

        BlockLinks.validate(actions);
        if (presenting) {
            reviews.put(id, actions);
            for (var a : actions) {
                project(player, a);
            }

            report.addProperty("presented", true);
            return report;
        }
        // Complete the entire preflight before dispatching the first cell.
        var references = BuildAction.approveDesign(actions, level.getGameTime() + 1);
        var recheck = new JsonArray();
        repairs.forEach((key, priorCycle) -> {
            if (priorCycle != retry && priorCycle.project == history && priorCycle.conversation.equals(conversation)
                    && priorCycle.supersede(occupied)) {
                recheck.add(key.toString());
            }
        });

        if (!recheck.isEmpty()) {
            report.add("recheck", recheck);
        }
        if (retry != null) {
            retry.start(actions, references, occupied);
        } else if (!actions.getFirst().conversation().isEmpty()) {
            repairs.put(id, new RepairCycle(history, actions, references, occupied));
        }

        reviews.remove(id);
        revisions.remove(id);
        for (var a : actions) {
            book.progress(level, a);
            publish(a);
        }

        report.addProperty("started", true);
        return report;
    }

    private final ProjectionStream window = new ProjectionStream();
    private final Map<UUID, Object> revisions = new HashMap<>();

    private void releaseRevision(UUID design) {
        if (design == null || !revisions.containsKey(design)) {
            return;
        }
        if (history.pending().stream().noneMatch(a -> design.equals(a.design()) && a.staged() && !a.finished())
                && planning.values().stream()
                        .noneMatch(p -> design.toString().equals(Values.text(p.arguments(), "review", "")))) {
            revisions.remove(design);
        }
    }

    private void project(ServerPlayer player, BuildAction action) {
        revisions.put(action.design(), new Object());
        access().checkRead(action);
        var staged = history.pending().stream().filter(other -> other.staged() && !other.finished()
                && action.design().equals(other.design())).toList();
        if (!action.edits().isEmpty() && (action.pages() != null || staged.stream().mapToLong(a -> a.edits().size())
                .sum() > EditPages.THRESHOLD)) {
            var areas = new HashMap<Integer, BlockBox>();
            claims.values().stream().filter(c -> c.conversation.equals(action.conversation()))
                    .forEach(c -> areas.putAll(c.areas));

            for (var part : staged) {
                if (part.edits().isEmpty() || part != action && window.contains(part)) {
                    continue;
                }
                access().checkRead(part);
                part.persist();
                window.describe(player, part, displayName, areas);
            }

            return;
        }
        window.remove(action);
        for (int i = 0; i < action.edits().size() || i == 0;) {
            var page = ActionReport.projection(action, displayName, i);
            page.addProperty("agent", action.agent());
            ServerPlayNetworking.send(player, new AtelierPackets.Display(page.toString()));
            if (action.edits().isEmpty()) {
                break;
            }

            i += page.getAsJsonArray("projection").size();
        }
    }

    private record PendingPlan(UUID request, JsonObject arguments, String agent, String label, int pace, int interval,
            UUID design, boolean preview, CompletableFuture<JsonObject> receipt, SiteMarks.Inspection inspection) {
    }

    private final HistoryStorage storage;
    private final ScratchSpace scratch;
    private final Map<UUID, Worksite> peers;
    private final Map<UUID, Claim> claims = new HashMap<>();

    Worksite(ServerPlayer player) {
        this(player, new HashMap<>());
        peers.put(owner, this);
    }

    Worksite(ServerPlayer player, Map<UUID, Worksite> peers) {
        this(player, peers, new HistoryStorage());
    }

    Worksite(ServerPlayer player, Map<UUID, Worksite> peers, HistoryStorage storage) {
        this(player, peers, storage, null);
    }

    Worksite(ServerPlayer player, Map<UUID, Worksite> peers, HistoryStorage storage, ScratchSpace scratch) {
        this.scratch = scratch;
        this.storage = storage;
        this.peers = peers;
        level = WorkOrigin.level(player);
        owner = player.getUUID();
        book = ProjectBook.get(level, owner);
        select();
        marks = SiteMarks.get(level);
        marks.restoreProtections(owner, book.protectionAreas(owner));
        marks.restoreReviews(level, owner, book.reviewAreas(owner));
        displayName = player.getScoreboardName();
    }

    // Mutated only on the server thread. A task replaces its entire claim atomically.
    private record Claim(String conversation, Map<Integer, BlockBox> areas, Map<Integer, BlockBox> outlines) {
    }

    void clearClaims() {
        claims.clear();
        confirmations.clear();
    }

    private List<BlockBox> controlled(String conversation) {
        return claims.values().stream().filter(c -> c.conversation.equals(conversation))
                .flatMap(c -> c.areas.values().stream()).toList();
    }

    private static boolean covers(List<BlockBox> areas, BlockPos pos) {
        for (var area : areas) {
            if (area.contains(pos)) {
                return true;
            }
        }

        return false;
    }

    private void checkConstruction(String conversation, List<NativeBatch.Edit> edits) {
        access().checkWrite(edits);
        var areas = controlled(conversation);
        if (edits instanceof EditPages pages) {
            for (var page : pages.pages()) {
                if (!areas.stream()
                        .anyMatch(area -> area.contains(page.bounds().min()) && area.contains(page.bounds().max()))) {
                    SectionCells.each(page.section(), page.cells(), pos -> requireClaim(areas, pos));
                }
            }
        } else {
            for (var edit : edits) {
                requireClaim(areas, edit.pos());
            }
        }
    }

    private static void requireClaim(List<BlockBox> areas, BlockPos pos) {
        if (!covers(areas, pos)) {
            throw new SelectionAccess.MissingPermission("Missing writable claim at " + pos.toShortString()
                    + ". Inspect context, mark missing selections, request permission if read-only, then claim and retry.");
        }
    }

    private void stopUncovered(String conversation) {
        var remaining = controlled(conversation);
        for (var action : List.copyOf(history.pending())) {
            if (action.finished() || action.phase() == BuildAction.Phase.PREVIEW
                    || !conversation.equals(action.conversation()) || action.agent().startsWith("Player@")) {
                continue;
            }
            if (!action.targetsFrom(action.processed()).coveredBy(remaining)) {
                stop(action, "Player restricted access to this selection");
            }
        }
    }

    private void checkClaims(String conversation, Collection<BlockPos> positions) {
        for (var site : peers.values()) {
            for (var claim : site.claims.values()) {
                if (site == this && claim.conversation.equals(conversation)) {
                    continue;
                }

                for (var box : claim.areas.values()) {
                    if (positions instanceof SectionCells packed
                            ? packed.overlaps(box)
                            : positions.stream().anyMatch(box::contains)) {
                        throw new IllegalStateException("Another conversation has reserved this selection");
                    }
                }
            }
        }
    }

    private void available(String conversation, BlockBox area) {
        access().checkRead(area);
        for (var site : peers.values()) {
            for (var claim : site.claims.values()) {
                if ((site != this || !claim.conversation.equals(conversation)) &&
                        claim.areas.values().stream().anyMatch(b -> b.aabb().intersects(area.aabb()))) {
                    throw new IllegalStateException("Selection overlaps another player's or conversation's claim");
                }
            }

            for (var action : site.history.pending()) {
                if (!action.finished() && (site != this || !action.agent().endsWith("@" + conversation))
                        && action.reserves(area)) {
                    throw new IllegalStateException("Another conversation is editing this area");
                }
            }
        }
    }

    JsonObject selection(ServerPlayer player, String tool, JsonObject args) {
        UUID task = Values.id(args, "task");
        String conversation = Values.id(args, "conversation").toString();
        var claim = claims.get(task);
        if (claim != null && !conversation.equals(claim.conversation)) {
            throw new IllegalArgumentException("This claim belongs to a different conversation");
        }

        var reply = new JsonObject();
        if (tool.equals("selection_claim")) {
            var regions = args.getAsJsonArray("regions");
            if (regions.isEmpty()) {
                if (claims.remove(task) != null) {
                    stopUncovered(conversation);
                }

                return reply;
            }
            if (regions.size() > 128 || claim == null && claims.size() >= 128 || !WorldSurvey.canRead(player)) {
                throw new IllegalArgumentException("Selection limit or access denied");
            }

            var next = new HashMap<Integer, BlockBox>();
            for (var entry : regions) {
                var region = entry.getAsJsonObject();
                var area = Values.box(region);
                int id = Values.integer(region, "id", 0, 1, Integer.MAX_VALUE);
                available(conversation, area);
                var old = claim == null ? null : claim.areas.get(id);
                if (old != null && !area.equals(old) && (!area.contains(old.min()) || !area.contains(old.max()))) {
                    for (var a : history.pending()) {
                        if (!a.finished() && a.agent().endsWith("@" + conversation)
                                && a.edits().stream().skip(a.processed())
                                        .anyMatch(e -> old.contains(e.pos()) && !area.contains(e.pos()))) {
                            throw new IllegalStateException(
                                    "The new boundary cuts through queued edits. Revise those edits first.");
                        }
                    }
                }

                if (next.put(id, area) != null) {
                    throw new IllegalArgumentException("Duplicate selection id");
                }
            }
            claims.put(task, new Claim(conversation, next, claim == null ? new HashMap<>() : claim.outlines));
            if (claim != null && !next.keySet().containsAll(claim.areas.keySet())) {
                stopUncovered(conversation);
            }

            return reply;
        }
        requireBuild(player);
        int id = Values.integer(args, "region", 0, 1, Integer.MAX_VALUE);
        int child = Values.integer(args, "child", 0, 1, Integer.MAX_VALUE);
        var parent = claim == null ? null : claim.areas.get(id);
        var box = Values.box(args.getAsJsonObject("area"));
        if (parent == null || child == id || !parent.contains(box.min()) || !parent.contains(box.max())
                || parent.equals(box) || box.aabb().getXsize() * box.aabb().getYsize() * box.aabb().getZsize() > 4096) {
            throw new IllegalArgumentException("Choose a smaller child within a claimed parent (up to 4096 blocks)");
        }

        var rules = access();
        rules.checkRead(box);
        if (rules.readOnly().stream().anyMatch(b -> b.aabb().intersects(box.aabb()))
                || book.protections().values().stream().anyMatch(b -> b.aabb().intersects(box.aabb()))) {
            throw new IllegalArgumentException("The update area intersects a protected region");
        }
        if (tool.equals("selection_outline")) {
            if (claim.outlines.size() >= 128) {
                throw new IllegalArgumentException("Too many update selections");
            }

            claim.outlines.put(child, box);
            return reply;
        }
        if (!box.equals(claim.outlines.get(child))) {
            throw new IllegalArgumentException("Outline this update area first");
        }

        var changes = new ArrayList<BlockPos>();
        for (var pos : box) {
            if (!level.hasChunkAt(pos) || !NativeBatch.mayEdit(player, pos)) {
                throw new IllegalStateException("Update area unavailable");
            }
            if (marks.stale(scope, conversation, pos)) {
                changes.add(pos.immutable());
            }
        }

        if (!changes.isEmpty()) {
            return reread(changes);
        }
        int count = 0;
        for (var pos : box) {
            if (!level.getBlockState(pos).isAir()) {
                // Deliver to the target, not to all six of its neighbours. Vanilla propagation may continue.
                var target = pos.immutable();
                level.neighborChanged(target, Blocks.AIR, target);
                count++;
            }
        }

        reply.addProperty("notified", count);
        reply.addProperty("verify",
                "Survey again after game ticks. Secondary changes can propagate outside the child.");
        return reply;
    }

    private SelectionAccess access() {
        return SelectionAccess.current(level);
    }

    void restrict(SelectionAccess rules) {
        // Stopping also invalidates the guard of an already queued native batch.
        for (var action : List.copyOf(history.pending())) {
            if (action.finished()) {
                continue;
            }
            if (rules.privateAction(action) ||
                    action.phase() != BuildAction.Phase.PREVIEW && rules.restricted(action)) {
                stop(action, "Player restricted access to this selection");
            }
        }
    }

    private void select() {
        scope = new SiteMarks.Scope(owner, book.selected());
        history = projects.computeIfAbsent(book.selected(), name -> new BuildHistory(owner, storage));
    }

    // The draft belongs to this player, project and revision. A client never supplies block data here.
    DraftProjection projection(JsonObject args) {
        if (!args.has("review")) {
            return new DraftProjection();
        }
        UUID version = Values.id(args, "review");
        var states = new DraftProjection();
        for (var action : history.pending()) {
            if (version.equals(action.design()) && action.staged() && !action.finished()) {
                checkOwner(args, action);
                access().checkRead(action);
                states.include(action);
            }
        }

        return states;
    }

    private final Map<Object, String> surveys = new HashMap<>();

    CompletableFuture<JsonObject> measure(ServerPlayer player, JsonObject args) {
        var target = scope;
        var overlay = projection(args);
        String reader = Values.text(args, "conversation", "");
        var scan = ExactSurvey.begin(player, args, overlay);
        if (scan == null) {
            return WorldSurvey.measure(player, args, (view, cells) -> marks.observe(target, reader, view, cells),
                    overlay);
        }

        var rules = access();
        UUID design = args.has("review") ? Values.id(args, "review") : null;
        var revision = design == null ? null : revisions.get(design);
        var inspection = marks.new Inspection();
        var token = new Object();
        surveys.put(token, reader);
        BooleanSupplier cancelled = () -> !surveys.containsKey(token) || !target.equals(scope)
                || player.isRemoved() || WorkOrigin.level(player) != level || !WorldSurvey.canRead(player)
                || !rules.equals(access()) || !inspection.changed.isEmpty()
                || design != null && revision != revisions.get(design);
        return slices.run(() -> scan.advance(player, cancelled, inspection::source), () -> {
            if (cancelled.getAsBoolean()) {
                throw new IllegalStateException("Survey, source or permissions changed during measurement");
            }

            return scan.finish();
        }).thenCompose(result -> {
            if (result.has("error")) {
                return CompletableFuture.completedFuture(result);
            }
            return marks.observe(target, reader, inspection, scan.observed(), slices, cancelled)
                    .thenApply(ignored -> result);
        }).whenComplete((value, failure) -> {
            surveys.remove(token);
            inspection.close();
        });
    }

    // Retry only verified differences. Extra supports pass through ordinary draft
    // checks, including the original protections and the session approval mode.
    private void removeRepairs(Predicate<RepairCycle> expired) {
        repairs.values().removeIf(r -> {
            if (!expired.test(r)) {
                return false;
            }

            r.clear();
            return true;
        });
    }

    private RepairCycle activeRepair(ServerPlayer player, JsonObject args) {
        requireBuild(player);
        var r = repairs.get(Values.id(args, "design"));
        if (r == null || r.project != history || !r.conversation.equals(Values.required(args, "conversation")) ||
                !r.waitingForPlayer() && r.expires <= level.getGameTime()
                || r.last.stream().anyMatch(a -> !a.finished() || a.phase() == BuildAction.Phase.STOPPED)) {
            throw new IllegalStateException("Approval expired or construction still active");
        }

        r.checkRead(access());
        return r;
    }

    CompletableFuture<JsonObject> verify(ServerPlayer player, JsonObject args) {
        var r = activeRepair(player, args);
        var id = Values.id(args, "design");
        r.begin();
        try {
            int count = r.targets.size();
            var scan = new EditScan(r.goals, player, marks, scope).bySection(r.targets);
            var protections = book.protections();
            BooleanSupplier stale = () -> WorkOrigin.level(player) != level || player.isRemoved()
                    || repairs.get(id) != r || r.project != history || r.targets.size() != count;
            return scan.run(
                    slices, stale, r.references.keySet(), (goal, range, view, reshaped) -> r.inspect(goal, range, view,
                            access(), pos -> protections.values().stream().anyMatch(b -> b.contains(pos)), reshaped),
                    changed -> {
                        activeRepair(player, args);
                        if (!changed.isEmpty() || !protections.equals(book.protections())) {
                            throw new IllegalStateException("World changed during verification. Retry the check.");
                        }

                        var result = r.finish(player);
                        if (r.clean()) {
                            repairs.remove(id, r);
                        } else {
                            r.expires = level.getGameTime() + 12000;
                        }

                        return result;
                    }).whenComplete((output, failure) -> {
                        r.checking = false;
                        if (failure != null) {
                            r.clear();
                        }
                    });
        } catch (RuntimeException ex) {
            r.clear();
            r.checking = false;
            throw ex;
        }
    }

    JsonObject repairReport(ServerPlayer player, String operation, JsonObject args) {
        var r = activeRepair(player, args);
        r.authorize(args);
        if (operation.equals("repair_close")) {
            if (r.staged != null) {
                throw new IllegalStateException("Dismiss the staged repair first");
            }

            repairs.remove(Values.id(args, "design"), r);
            r.clear();
            return new JsonObject();
        }
        r.expires = level.getGameTime() + 12000;
        if (operation.equals("repair_extend")) {
            return r.extend();
        }

        if (operation.equals("repair_accept")) {
            return r.decide(player, args, null);
        }
        if (operation.equals("repair_replan")) {
            var version = Values.id(args, "review");
            if (repairs.containsKey(version) || reviews.containsKey(version) || revisions.containsKey(version)
                    || repairs.values().stream().anyMatch(c -> version.equals(c.staged))
                    || history.pending().stream().anyMatch(a -> version.equals(a.design()))) {
                throw new IllegalArgumentException("Use a fresh design for a correction");
            }

            return r.decide(player, args, version);
        }
        return r.page(player, Values.integer(args, "offset", 0, 0, Integer.MAX_VALUE),
                Values.flag(args, "points", false), Values.text(args, "nbtCursor", ""));
    }

    CompletableFuture<JsonObject> repair(ServerPlayer player, JsonObject args) {
        var r = activeRepair(player, args);
        var version = Values.id(args, "review");
        if (history.pending().stream().anyMatch(a -> version.equals(a.design())) || reviews.containsKey(version)) {
            throw new IllegalStateException("Use a new design for the repair");
        }

        return r.select(args, slices).thenApply(edits -> {
            boolean accepted = false;
            try {
                if (activeRepair(player, args) != r || r.staged != null || reviews.containsKey(version)
                        || history.pending().stream().anyMatch(a -> version.equals(a.design()))) {
                    throw new IllegalStateException("Repair review changed");
                }

                r.authorize(args);
                var retry = stageRepair(player, args, r, version, edits);
                accepted = true;
                project(player, retry);
                return receipt(retry);
            } finally {
                if (!accepted && edits instanceof EditPages pages) {
                    pages.close();
                }
            }
        });
    }

    private BuildAction stageRepair(ServerPlayer player, JsonObject args, RepairCycle r, UUID version,
            List<NativeBatch.Edit> edits) {
        checkConstruction(r.conversation, edits);
        checkAssignment(args, edits);
        var protections = book.protections().values();
        if (!protections.isEmpty() && new SelectionAccess(List.of(), List.copyOf(protections)).restricted(edits)) {
            throw new IllegalStateException("Project protection");
        }

        var retry = new BuildAction(UUID.randomUUID(), owner, r.goals.getFirst().agent(), "Atelier", 4096, edits,
                r.references);
        retry.applyProtections(r.goals);
        retry.checkInstruments(player);
        retry.stageRepair(version, Values.id(args, "design"));
        access().checkRead(retry);
        history.add(retry);
        r.staged = version;
        r.expires = Long.MAX_VALUE;
        book.accept(retry, args);
        return retry;
    }

    private void watch(BlockPos pos) {
        var chunk = level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
        if (chunk != null) {
            marks.watch(scope, chunk, pos);
        }
    }

    <T> CompletableFuture<T> copyArea(Iterator<BlockPos> positions, Runnable check,
            Consumer<BlockPos> copy,
            Supplier<T> finish) {
        return slices.run(() -> {
            check.run();
            for (int i = 0; i < 4096 && positions.hasNext(); ++i) {
                copy.accept(positions.next());
            }

            return CompletableFuture.completedFuture(positions.hasNext());
        }, finish);
    }

    CompletableFuture<JsonObject> stamp(ServerPlayer player, JsonObject args) {
        return submit(player, args, (cancelled, inspection) -> {
            var stamp = Stamp.begin(player, args, projection(args), inspection::source);
            return slices.run(() -> stamp.advance(cancelled), stamp::finish);
        });
    }

    CompletableFuture<JsonObject> terrain(ServerPlayer player, JsonObject args) {
        return submit(player, args,
                (cancelled, inspection) -> Terrain.plan(player, args, projection(args), inspection::source));
    }

    CompletableFuture<JsonObject> build(ServerPlayer player, JsonObject args) {
        return submit(player, args, (cancelled, inspection) -> {
            var shapes = BuildPlan.rasterize(level, args);
            return slices.run(() -> {
                if (cancelled.getAsBoolean()) {
                    throw new IllegalStateException("Cancelled while preparing geometry");
                }
                return CompletableFuture.completedFuture(shapes.advance());
            }, shapes::finish);
        });
    }

    CompletableFuture<JsonObject> submit(ServerPlayer player, JsonObject args,
            Supplier<CompletableFuture<BuildPlan>> make) {
        return submit(player, args, (cancelled, inspection) -> make.get());
    }

    private CompletableFuture<JsonObject> submit(ServerPlayer player, JsonObject args,
            BiFunction<BooleanSupplier, SiteMarks.Inspection, CompletableFuture<BuildPlan>> make) {
        UUID request = requestId(args);
        if (history.contains(request)) {
            checkOwner(args, history.get(request));
            access().checkRead(history.get(request));
            return CompletableFuture.completedFuture(receipt(history.get(request)));
        }

        if (book.contains(request)) {
            return CompletableFuture.completedFuture(previous(args, request));
        }

        // A retried request must join the original computation before capacity is charged again.
        var existing = planning.get(request);
        if (existing != null) {
            checkOwner(args, existing.agent());
            return existing.receipt();
        }

        requireBuild(player);
        if (planning.size() + history.pending().stream().filter(a -> !a.staged() && !a.finished())
                .count() >= BuildHistory.MAX_CONCURRENT) {
            throw new IllegalStateException("Finish or stop some outstanding actions before adding more");
        }

        String label = Values.text(args, "label", "Atelier");
        String agent = Values.text(args, "agent", "MCP");
        var conversation = Values.id(args, "conversation").toString();
        if (!agent.endsWith("@" + conversation) || agent.startsWith("Player@")) {
            throw new IllegalArgumentException("Invalid conversation for build");
        }
        if (label.length() > 120 || agent.length() > 80) {
            throw new IllegalArgumentException("Use a short action label and agent name");
        }

        UUID design = args.has("review") ? Values.id(args, "review") : null;
        if (design != null && reviews.containsKey(design) && !confirmations.containsKey(design)) {
            throw new IllegalStateException("Design is already presented");
        }
        boolean preview = design != null || Values.flag(args, "preview", false);
        int pace = BuildPlan.pace(args);
        int interval = Values.integer(args, "interval", 0, 0, 200);

        var receipt = new CompletableFuture<JsonObject>();
        var inspection = marks.new Inspection();
        var pending = new PendingPlan(request, args, agent, label, pace, interval, design, preview, receipt,
                inspection);
        receipt.whenComplete((ignored, failure) -> inspection.close());
        planning.put(request, pending);
        try {
            var rules = access();
            var version = design == null ? null : revisions.get(design);
            BooleanSupplier cancelled = () -> receipt.isDone() || player.isRemoved()
                    || WorkOrigin.level(player) != level
                    || !rules.equals(access()) || !NativeBatch.canBuild(player) || !inspection.changed.isEmpty()
                    || design != null && version != revisions.get(design);
            make.apply(cancelled, inspection)
                    .thenCompose(plan -> {
                        if (cancelled.getAsBoolean()) {
                            throw new IllegalStateException(
                                    "Source, projection or permissions changed during planning");
                        }
                        return preparePlan(player, pending, plan);
                    })
                    .whenComplete((result, failure) -> completePlan(pending, result, failure));
        } catch (RuntimeException failure) {
            completePlan(pending, null, failure);
        }

        return receipt;
    }

    private void completePlan(PendingPlan pending, JsonObject result, Throwable failure) {
        planning.remove(pending.request(), pending);
        releaseRevision(pending.design());
        if (failure == null) {
            pending.receipt().complete(result);
        } else {
            pending.receipt().completeExceptionally(failure);
        }
    }

    private CompletableFuture<JsonObject> preparePlan(ServerPlayer player, PendingPlan pending, BuildPlan plan) {
        var receipt = pending.receipt();
        var args = pending.arguments();
        var design = pending.design();
        boolean preview = pending.preview();
        if (receipt.isDone()) {
            throw new IllegalStateException("Cancelled before survey");
        }
        if (plan.nbt() != null) {
            if (scratch == null || !preview) {
                throw new IllegalStateException("Use a reviewed design for NBT edits");
            }

            scratch.requireNbt(player);
            plan.nbt().bind(state -> scratch.defaults(player, state));
        }

        var revision = design == null ? null : revisions.get(design);
        var overlay = projection(args);
        var protections = book.protections();
        var rules = access();
        var reader = Values.text(args, "conversation", "");
        boolean connect = args.has("parts") || plan.fromScratch()
                || args.has("instrument") && !plan.feedback().has("biome");
        var regions = controlled(reader);
        var links = connect
                ? new Connections.Plan(level, pos -> rules.readableNeighbor(level, pos), overlay::find,
                        neighbors(player, args, plan, regions), pending.inspection()::source)
                : null;
        var allowed = args.has("assignment") ? Values.box(args.getAsJsonObject("assignment")) : null;
        var reserved = args.has("reserved")
                ? args.getAsJsonArray("reserved").asList().stream().map(e -> Values.box(e.getAsJsonObject())).toList()
                : List.<BlockBox>of();
        Predicate<BlockPos> mayReplace;
        if (!reserved.isEmpty()) {
            mayReplace = pos -> (allowed == null || allowed.contains(pos)) && !covers(reserved, pos);
        } else {
            mayReplace = allowed == null ? null : allowed::contains;
        }
        var assembled = new DraftAssembly(plan.paged(), links, marks.new Proposal(scope), regions);

        // Permissions, protections and the reviewed version can change between survey pages.
        Runnable guard = () -> {
            requireBuild(player);
            plan.checkScratchAccess();
            if (plan.workspace()) {
                WorldSurvey.checkRegion(player, Values.box(args));
                AxiomCanvas.tools(args).forEach(tool -> tool.require(player));
            }
            plan.importAccess().require(player);
            if (plan.requiresNbt()) {
                if (!preview || scratch == null) {
                    throw new IllegalStateException("Use a reviewed design for NBT edits");
                }

                scratch.requireNbt(player);
            }
            if (!pending.inspection().changed.isEmpty() || assembled.proposal.changed()) {
                throw new IllegalStateException("The source or target changed between pages. Read it again.");
            }
            if (receipt.isDone() || design != null && revision != revisions.get(design)
                    || !rules.equals(access()) || !protections.equals(book.protections())) {
                throw new IllegalStateException(
                        "Plan, permissions or protections changed during preparation. Retry.");
            }
        };

        Supplier<CompletableFuture<Boolean>> step = () -> {
            guard.run();
            if (plan.paged()) {
                if (plan.scanningGround()) {
                    return plan.scanGround(player, overlay, receipt::isDone, guard);
                }
                if (!plan.nextPage()) {
                    return CompletableFuture.completedFuture(false);
                }

                if (!plan.hasPage()) {
                    return CompletableFuture.completedFuture(true);
                }
            }
            return plan.survey(player, receipt::isDone).thenApply(view -> {
                guard.run();
                var positions = new SectionCells();
                positions.addAll(plan.observedReferences());
                positions.addAll(plan.observedTargets());
                positions.sections((id, cells) -> {
                    var pos = SectionPos.of(id).relativeToBlockPos((short) cells.nextSetBit(0));
                    var chunk = view.chunk(pos);
                    if (chunk == null) {
                        throw new IllegalStateException("No current data at " + pos.toShortString());
                    }
                    assembled.proposal.watch(chunk, id, cells);
                });

                if (!marks.stale(scope, reader, positions).isEmpty()) {
                    return false;
                }
                var part = plan.prepare(player, view.withProjection(overlay), protections);
                assembled.append(plan, part, mayReplace);
                return plan.paged();
            });
        };

        Supplier<CompletableFuture<JsonObject>> finish = () -> finishPlan(player, pending, plan, assembled, reader,
                guard);
        receipt.whenComplete((ignored, failure) -> assembled.close());
        if (plan.paged()) {
            return slices.run(step, finish).thenCompose(future -> future);
        }

        return step.get().thenCompose(last -> finish.get());
    }

    private CompletableFuture<JsonObject> finishPlan(ServerPlayer player, PendingPlan pending, BuildPlan plan,
            DraftAssembly assembled, String reader, Runnable guard) {
        guard.run();
        var changes = marks.stale(scope, reader, assembled.observed);
        if (!changes.isEmpty()) {
            return CompletableFuture.completedFuture(reread(changes));
        }
        if (assembled.needsConnections()) {
            return slices.run(() -> assembled.connect(player, pending.receipt()::isDone, guard),
                    () -> finishPlan(player, pending, plan, assembled, reader, guard)).thenCompose(future -> future);
        }

        var args = pending.arguments();
        var draft = assembled.finish(plan);
        var targets = assigned(args, draft.edits());
        boolean construction = !pending.preview() || plan.requiresNbt();
        if (construction) {
            checkConstruction(reader, draft.edits());
        }
        checkPlan(targets, construction, assembled, reader);
        Supplier<CompletableFuture<JsonObject>> prepare = () -> {
            guard.run();
            var design = pending.design();
            if (design != null) {
                for (var old : history.pending()) {
                    if (design.equals(old.design()) && old.staged() && !old.finished()) {
                        access().checkRead(old);
                        assembled.revise(old);
                    }
                }
            }

            if (!assembled.preparing()) {
                return CompletableFuture.completedFuture(accept(player, pending, plan, draft, assembled));
            }

            return slices.run(() -> {
                guard.run();
                return CompletableFuture.completedFuture(assembled.advance(draft.edits()));
            }, () -> {
                guard.run();
                var stale = marks.stale(scope, reader, assembled.observed);
                if (!stale.isEmpty()) {
                    return reread(stale);
                }
                checkPlan(targets, construction, assembled, reader);
                return accept(player, pending, plan, draft, assembled);
            });
        };

        if (plan.nbt() != null && !draft.edits().isEmpty()) {
            var samples = plan.nbt().samples(draft.edits());
            if (!samples.isEmpty()) {
                return scratch.validate(player, samples, NbtTrial.MIN_TICKS, false, guard,
                        plan.fromScratch() ? Values.id(args, "lease") : null)
                        .thenCompose(report -> {
                            guard.run();
                            var stale = marks.stale(scope, reader, assembled.observed);
                            if (!stale.isEmpty()) {
                                return CompletableFuture.completedFuture(reread(stale));
                            }

                            checkPlan(targets, construction, assembled, reader);
                            plan.feedback().add("nbtTrial", report);
                            return prepare.get();
                        });
            }
        }

        return prepare.get();
    }

    private void checkPlan(SectionCells targets, boolean construction, DraftAssembly assembled, String reader) {
        // The request bounds are immutable and the guard pins masks and protections. Only the
        // live claims and pending actions can change while validating NBT or copying old pages.
        if (construction || !assembled.indirect.isEmpty()) {
            var current = controlled(reader);
            if (!assembled.regions.equals(current)
                    && (construction && !targets.coveredBy(current) || !assembled.indirect.coveredBy(current))) {
                throw new IllegalStateException("Writable selections changed during preparation. Retry.");
            }
        }
        checkConflicts(reader, targets);
        if (!assembled.indirect.isEmpty()) {
            checkConflicts(reader, assembled.indirect);
        }
    }

    private JsonObject accept(ServerPlayer player, PendingPlan pending, BuildPlan plan, BuildPlan.Draft draft,
            DraftAssembly assembled) {
        var args = pending.arguments();
        var design = pending.design();
        var action = new BuildAction(pending.request(), owner, pending.agent(), pending.label(), pending.pace(),
                pending.interval(), draft.edits(), draft.dependencies());
        if (design != null) {
            action.stage(design);
        }

        action.requireImport(plan.importAccess());
        if (plan.fromScratch()) {
            action.requireScratch();
        }
        if (plan.requiresNbt()) {
            action.requireNbt(scratch::canEditNbt);
        }

        if (args.has("instrument")) {
            action.instruments(AxiomCanvas.tools(args));
        }
        action.recordPlan(draft, plan.feedback());
        assembled.inherit(action, plan.inheritedTargets());
        action.checkInstruments(player);
        if (plan.workspace()) {
            // The editor can sample every input cell, including pages where it submitted no changes.
            action.sourceArea(Values.box(args));
        } else if (args.has("source") && args.get("source").isJsonObject()
                && args.getAsJsonObject("source").has("from")) {
            action.sourceArea(Values.box(args.getAsJsonObject("source")));
        }
        // Terrain and connection reads can extend beyond the nominal canvas or source box.
        action.observedInputs(pending.inspection().read);
        access().checkRead(action);
        if (design != null) {
            if (reviews.containsKey(design) && !confirmations.containsKey(design)) {
                throw new IllegalStateException("Design already under review");
            }

            for (var entry : repairs.entrySet()) {
                var cycle = entry.getValue();
                if (!design.equals(cycle.staged)) {
                    continue;
                }
                if (!cycle.conversation.equals(action.conversation()) || cycle.project != history) {
                    throw new IllegalStateException("Repair belongs to another conversation");
                }

                cycle.checkAddition(action, assembled.replaced);
                if (cycle.replanning()) {
                    action.stageRepair(design, entry.getKey());
                }
            }

        }

        var changed = assembled.install(history, action);
        if (design != null && confirmations.remove(design) != null) {
            reviews.remove(design);
        }

        if (!pending.preview()) {
            action.start(level.getGameTime() + 1);
        }
        book.accept(action, args);
        assembled.proposal.accept();
        if (design != null) {
            for (var old : changed) {
                project(player, old);
            }
            project(player, action);
        }

        publish(action);
        return receipt(action);
    }

    // Validate the actual edits, including expanded shapes, stamps and structure imports.
    private void checkAssignment(JsonObject args, List<NativeBatch.Edit> edits) {
        checkConflicts(Values.text(args, "conversation", ""), assigned(args, edits));
    }

    private static SectionCells assigned(JsonObject args, List<NativeBatch.Edit> edits) {
        var allowed = args.has("assignment") ? Values.box(args.getAsJsonObject("assignment")) : null;
        var positions = new SectionCells();
        boolean outside = false;
        if (edits instanceof EditPages pages) {
            // A single assignment is a box. Its two corners suffice even for sparse, thin pages.
            var bounds = pages.bounds();
            outside = allowed != null && bounds != null
                    && (!allowed.contains(bounds.min()) || !allowed.contains(bounds.max()));
            for (var page : pages.pages()) {
                positions.add(page.section(), page.cells());
            }
        } else {
            for (var edit : edits) {
                if (allowed != null && !allowed.contains(edit.pos())) {
                    outside = true;
                    break;
                }
                positions.add(edit.pos());
            }
        }
        var excluded = args.has("reserved")
                ? args.getAsJsonArray("reserved").asList().stream()
                        .map(e -> Values.box(e.getAsJsonObject())).toList()
                : List.<BlockBox>of();
        if (outside || excluded.stream().anyMatch(positions::overlaps)) {
            throw new IllegalStateException("Edit outside the assigned area or reserved by another agent");
        }
        return positions;
    }

    private void checkConflicts(String scope, SectionCells positions) {
        checkClaims(scope, positions);
        if (!scope.isEmpty()) {
            for (var action : history.pending()) {
                if (!action.finished() && !action.agent().endsWith("@" + scope)
                        && action.reserves(positions)) {
                    throw new IllegalStateException("Another conversation is editing this block");
                }
            }
        }
    }

    private void addFeedback(JsonObject result, BuildAction action) {
        var mask = access();
        if (!action.feedback().isEmpty()
                && (mask.hidden().isEmpty() || HistoryAreas.readable(action.feedback(), mask::privateArea))) {
            result.add("feedback", action.feedback());
        }
    }

    private JsonObject receipt(BuildAction action) {
        var result = ActionReport.summary(action);
        if (action.staged()) {
            result.addProperty("design", action.design().toString());
        }

        ActionReport.addExceptions(result, action.excluded(), "excluded");
        addFeedback(result, action);
        return result;
    }

    private static JsonObject projectList(List<ProjectRegions.Group> groups) {
        var result = new JsonObject();
        var projects = new JsonArray();
        groups.forEach(group -> projects.add(group.metadata()));
        result.add("projects", projects);
        result.addProperty("hint", "Use a parent region id for details. Overlapping selections form one project.");
        return result;
    }

    JsonObject project(ServerPlayer player, JsonObject args) {
        if (!WorldSurvey.canRead(player)) {
            throw new IllegalStateException("Axiom world access is required");
        }
        String op = Values.text(args, "op", "resume");
        ProjectRegions.Group group = null;
        if (args.has("area")) {
            access().checkRead(Values.box(args.getAsJsonObject("area")));
        }

        if (args.has("projectRoots")) {
            if (op.equals("select") || args.has("project")) {
                throw new IllegalArgumentException("Projects follow selections automatically");
            }
            var groups = ProjectRegions.groups(ProjectRegions.decode(args.getAsJsonArray("projectRoots")).stream()
                    .filter(root -> !access().privateArea(root.area())).toList());
            if (op.equals("projects")) {
                return projectList(groups);
            }

            int region = args.has("region") ? Values.integer(args, "region", 0, 1, Integer.MAX_VALUE) : 0;
            var controlled = controlled(Values.text(args, "conversation", ""));
            BlockBox area = args.has("area") ? Values.box(args.getAsJsonObject("area")) : null;
            var matching = groups.stream().filter(item -> region == 0 || item.has(region))
                    .filter(item -> area == null || item.touches(area)).toList();
            if (matching.size() > 1 && region == 0 && !controlled.isEmpty()) {
                matching = matching.stream().filter(item -> controlled.stream().anyMatch(item::touches)).toList();
            }

            if (matching.size() != 1) {
                if (op.equals("resume") && region == 0) {
                    return projectList(groups);
                }
                throw new IllegalArgumentException(
                        "Use atelier_project projects and pass region for one visible parent touching the requested area.");
            }

            group = matching.getFirst();
        }
        boolean selecting = op.equals("select");
        var query = selecting || op.equals("resume") || op.equals("list") || op.equals("history")
                ? ProjectBook.Overview.parse(args, selecting)
                : null;
        boolean switching = selecting && !book.selected().equals(query.project());
        if (switching && (!planning.isEmpty() || history.pending().stream().anyMatch(action -> !action.finished()))) {
            throw new IllegalStateException("Finish or stop pending actions before switching projects");
        }

        boolean record = query == null && !op.equals("projects");
        var storage = record ? book.resolve(args, group, access()) : book.selected();
        var recordScope = new SiteMarks.Scope(owner, storage);
        if (record) {
            book.checkAccess(args, access(), storage);
            var confirmation = book.protectionDecision(storage, args, op);
            if (confirmation != null) {
                return confirmation;
            }
        }

        if (op.equals("ack")) {
            var result = book.command(args, op, storage);
            String key = Values.required(result, "kind") + "/" + Values.required(result, "name");
            marks.ackReview(new SiteMarks.ReviewKey(recordScope, key));
            return result;
        }

        marks.flushReviews(scope, book);
        if (op.equals("put") && "protect".equals(Values.text(args, "kind", ""))) {
            var box = Values.box(args.getAsJsonObject("area"));
            available(Values.text(args, "conversation", ""), box);
            var result = book.command(args, op, storage);
            marks.protection(recordScope, Values.required(result, "name"), box);
            for (var action : List.copyOf(history.pending())) {
                if (action.bounds() != null && action.bounds().aabb().intersects(box.aabb())
                        && action.targetsFrom(action.processed()).overlaps(box)) {
                    stop(action, "A new protection overlaps this action");
                }
            }

            return result;
        }
        if (switching) {
            book.select(query);
            select();
            marks.flushReviews(scope, book);
        }

        if (query != null) {
            var result = book.overview(query, history, access(), group, op.equals("history"));
            if (op.equals("history")) {
                return result;
            }

            var view = group;
            if (query.offset() > 0) {
                return result;
            }
            var sample = new ArrayList<BlockPos>();
            int count = marks.visitChanges(scope, query.area(), pos -> {
                if (view != null && !view.contains(pos)) {
                    return false;
                }
                if (access().hidden().stream().anyMatch(box -> box.contains(pos))) {
                    return false;
                }
                if (sample.size() < 32) {
                    sample.add(pos.immutable());
                }

                return true;
            });

            if (count > 0) {
                var changed = new JsonArray();
                var authors = new JsonArray();
                for (var pos : sample) {
                    changed.add(Values.point(pos));
                    authors.add(marks.author(scope, pos));
                }

                result.add("changedBy", authors);
                result.addProperty("playerChanges", count);
                result.add("changedPositions", changed);
                if (selecting || op.equals("resume")) {
                    var states = new JsonArray();
                    for (var pos : sample) {
                        states.add(currentState(pos));
                    }

                    result.add("changedStates", states);
                }
            }
            return result;
        }

        var result = book.command(args, op, storage);
        if (op.equals("put") || op.equals("remove")) {
            String kind = Values.required(result, "kind");
            String name = Values.required(result, "name");
            if (op.equals("remove") && kind.equals("protect")) {
                marks.protection(recordScope, name, null);
                return result;
            }

            var area = op.equals("put") ? ProjectBook.ReviewArea.of(result) : null;
            boolean watching = marks.watchReview(level, new SiteMarks.ReviewKey(recordScope, kind + "/" + name), area);
            if (kind.equals("task")) {
                marks.task(recordScope, name, watching && area != null ? area.bounds() : null);
            }

            if (!watching) {
                result.addProperty("reviewUnavailable", "area exceeds the world coordinate limits");
            }
        }
        return result;
    }

    private String currentState(BlockPos pos) {
        if (!level.isInWorldBounds(pos) || !level.getWorldBorder().isWithinBounds(pos)) {
            return "unknown";
        }
        var chunk = level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
        return chunk == null ? "unknown" : BlockStateParser.serialize(chunk.getBlockState(pos));
    }

    CompletableFuture<JsonObject> actionRequest(ServerPlayer player, JsonObject args) {
        String operation = Values.text(args, "op", "");
        if (!book.undo().enabled() || !operation.equals("undo") && !operation.equals("redo")) {
            return CompletableFuture.completedFuture(action(player, args));
        }

        requireBuild(player);
        if (args.has("request") && book.contains(Values.id(args, "request"))) {
            return CompletableFuture.completedFuture(action(player, args));
        }
        if (args.has("action")) {
            var id = Values.id(args, "action");
            if (!history.contains(id)) {
                previous(args, id);
            }
        }
        return loadHistory(player, book.undo().inverse(args)).thenApply(ignored -> action(player, args));
    }

    private JsonObject readableActions(JsonObject args) {
        var requested = args.getAsJsonArray("actions");
        if (requested == null || requested.size() > 128) {
            throw new IllegalArgumentException("Expected one page of action ids");
        }

        var readable = new JsonArray();
        for (var item : requested) {
            var id = UUID.fromString(item.getAsString());
            try {
                if (history.contains(id)) {
                    var action = history.get(id);
                    checkOwner(args, action);
                    access().checkRead(action);
                } else {
                    if (!book.contains(id)) {
                        continue;
                    }
                    previous(args, id);
                }

                readable.add(id.toString());
            } catch (IllegalArgumentException | IllegalStateException ignored) {
                // Do not distinguish absent, hidden and out-of-scope receipts.
            }
        }

        var result = new JsonObject();
        result.add("actions", readable);
        return result;
    }

    JsonObject action(ServerPlayer player, JsonObject args) {
        String operation = Values.text(args, "op", args.has("action") ? "status" : "list");
        if (operation.equals("stop") && !args.has("action")) {
            String reason = switch (Values.text(args, "stopSource", "model")) {
                case "player" -> "Stopped by player";
                case "connection" -> "Connection closed";
                default -> "Stopped by model";
            };
            return stop(reason, Values.text(args, "conversation", ""),
                    Values.text(args, "keepDesign", ""));
        }

        if (!operation.equals("stop") && !WorldSurvey.canRead(player)) {
            throw new IllegalStateException("World read access revoked");
        }
        if (operation.equals("readable")) {
            return readableActions(args);
        }
        if (operation.equals("list")) {
            var result = new JsonObject();
            var recent = new JsonArray();
            String scope = Values.text(args, "conversation", "");
            Predicate<String> mine = agent -> scope.isEmpty() || agent.endsWith("@" + scope);
            var actions = history.actions().stream()
                    .filter(a -> mine.test(a.agent()) && !access().privateAction(a)).toList();
            int limit = Values.integer(args, "limit", 16, 1, 128);
            int end = Math.max(0, actions.size() - Values.integer(args, "offset", 0, 0, Integer.MAX_VALUE));
            actions.subList(Math.max(0, end - limit), end).forEach(action -> recent.add(ActionReport.summary(action)));
            result.add("actions", recent);
            result.addProperty("total", actions.size());
            result.addProperty("planning", planning.values().stream().filter(p -> mine.test(p.agent())).count());
            return result;
        }

        if (operation.equals("undo") || operation.equals("redo")) {
            return inverse(player, args, operation.equals("redo"));
        }
        UUID id = Values.id(args, "action");
        int offset = Values.integer(args, "offset", 0, 0, Integer.MAX_VALUE);
        int limit = Values.integer(args, "limit", 32, 1, 128);
        if (history.contains(id)) {
            checkOwner(args, history.get(id));
            access().checkRead(history.get(id));
        } else if (book.contains(id)) {
            previous(args, id);
        }

        if (operation.equals("parameters")) {
            return book.parameters(id, access());
        }
        if (!history.contains(id) && book.contains(id)) {
            if (operation.equals("status")) {
                return book.previous(id);
            }

            if (operation.equals("details")) {
                return book.archivedDetails(id, offset, limit);
            }
            throw new IllegalStateException("Only the saved receipt remains. Survey the site before continuing.");
        }

        var action = history.get(id);
        switch (operation) {
            case "status" -> {
                var result = ActionReport.summary(action);
                action.checkSupport(player, result);
                return result;
            }

            case "details" -> {
                var details = ActionReport.details(action, offset, limit);
                action.checkSupport(player, details);
                addFeedback(details, action);

                return details;
            }
            case "stop" -> stop(action, "Stopped by model");
            case "start" -> {
                requireBuild(player);
                action.checkInstruments(player);
                checkAssignment(args, action.edits());
                checkConstruction(action.conversation(), action.edits());
                action.start(level.getGameTime() + 1);
                book.progress(level, action);
                publish(action);
            }

            case "replace_remaining" -> {
                if (action.design() != null) {
                    throw new IllegalStateException("Cannot amend a reviewed design");
                }
                requireBuild(player);
                if (history.isInverse(id)) {
                    throw new IllegalStateException("Undo and redo actions cannot be amended");
                }

                var area = args.has("area") ? Values.box(args.getAsJsonObject("area")) : null;
                checkAssignment(args, action.edits().subList(action.processed(), action.edits().size()));
                checkConstruction(action.conversation(),
                        action.edits().subList(action.processed(), action.edits().size()));
                int count = action.replaceRemaining(level, Values.required(args, "block"),
                        area, Values.text(args, "only", null));
                if (count > 0) {
                    book.amend(level, action);
                    publish(action);
                }

                var result = ActionReport.summary(action);
                result.addProperty("replaced", count);
                if (count > 0) {
                    result.add("amendment", action.revisions().get(action.revisions().size() - 1));
                }

                if (!action.changes().isEmpty() || action.unconfirmed() > 0) {
                    result.addProperty("hint", "已派发目标未改。若需补改第 N 次写入起的旧料，按本回执的 changed（已确认写入）和 "
                            + "unconfirmed（待回读）核对尾部。确认后查同一 action 的 details（options.offset=N-1），"
                            + "依据 changes.at/to 定位，用 build 的 only 限定旧材。");
                }

                return result;
            }
            default -> throw new IllegalArgumentException("Unknown action operation: " + operation);
        }
        return ActionReport.summary(action);
    }

    private JsonObject inverse(ServerPlayer player, JsonObject args, boolean redo) {
        var request = requestId(args);
        if (history.contains(request)) {
            checkOwner(args, history.get(request));
            access().checkRead(history.get(request));
            return receipt(history.get(request));
        }

        if (book.contains(request)) {
            return previous(args, request);
        }

        if (planning.containsKey(request)) {
            throw new IllegalStateException("This request is already preparing a build");
        }
        var area = args.has("area") ? Values.box(args.getAsJsonObject("area")) : null;
        requireBuild(player);
        var protections = List.copyOf(book.protections().values());
        String group = Values.text(args, "conversation", "");
        var original = args.has("action")
                ? Values.id(args, "action")
                : history.latest(redo, area, protections, a -> group.isEmpty() || a.agent().endsWith("@" + group));
        if (!history.contains(original) && book.contains(original)) {
            previous(args, original);
            if (!history.recoverable(original)) {
                throw new IllegalStateException("Only the saved receipt remains. Survey the site before continuing.");
            }
        }
        if (history.recoverable(original)) {
            var target = history.original(original);
            checkOwner(args, target);
            access().checkRead(target);
            if (redo) {
                target.checkInstruments(player);
            } else {
                target.checkReverse(player);
            }

            checkAssignment(args, target.edits().stream().filter(e -> area == null || area.contains(e.pos())).toList());
        }
        var action = history.inverse(request, original, redo, area, Values.text(args, "agent", "MCP"), protections,
                access()::checkWrite);
        var parameters = args.deepCopy();
        parameters.addProperty("action", original.toString());
        action.start(level.getGameTime() + 1);
        book.accept(action, parameters);
        publish(action);
        return receipt(action);
    }

    private static UUID requestId(JsonObject args) {
        return args.has("request") ? Values.id(args, "request") : UUID.randomUUID();
    }

    private void requireBuild(ServerPlayer player) {
        if (WorkOrigin.level(player) != level || !owner.equals(player.getUUID()) || !NativeBatch.canBuild(player)) {
            throw new IllegalStateException("Axiom building permission is required");
        }
    }

    private final Map<UUID, CanvasTransfer> canvases = new HashMap<>();

    private void removeCanvases(Predicate<CanvasTransfer> remove) {
        canvases.values().removeIf(transfer -> {
            if (remove.test(transfer)) {
                transfer.close();
                return true;
            }
            return false;
        });
    }

    private void drop(CanvasTransfer transfer) {
        canvases.remove(transfer.id, transfer);
        transfer.close();
    }

    private CanvasTransfer canvas(JsonObject packet) {
        var transfer = canvases.get(Values.id(packet, "canvas"));
        if (transfer == null || !transfer.conversation.equals(Values.required(packet, "conversation"))) {
            throw new IllegalStateException("The Axiom transfer expired or its input changed. Read it again.");
        }
        return transfer;
    }

    CompletableFuture<JsonObject> readCanvas(ServerPlayer player, JsonObject packet) {
        CanvasTransfer transfer;
        if (packet.has("canvas")) {
            transfer = canvas(packet);
            if (Values.flag(packet, "abandon", false)) {
                drop(transfer);
                return CompletableFuture.completedFuture(new JsonObject());
            }
        } else {
            if (canvases.size() >= BuildHistory.MAX_CONCURRENT) {
                throw new IllegalStateException("Finish or stop the other Axiom operations first");
            }

            var target = scope;
            var rules = access();
            UUID design = packet.has("review") ? Values.id(packet, "review") : null;
            var revision = design == null ? null : revisions.get(design);
            transfer = new CanvasTransfer(player, packet, projection(packet), marks,
                    () -> target != scope || player.isRemoved() || WorkOrigin.level(player) != level
                            || !WorldSurvey.canRead(player) || !rules.equals(access())
                            || design != null && revision != revisions.get(design));
            canvases.put(transfer.id, transfer);
        }

        try {
            return transfer.read(player, packet).whenComplete((reply, failure) -> {
                if (failure != null || transfer.queryComplete()) {
                    drop(transfer);
                }
            });
        } catch (RuntimeException failure) {
            drop(transfer);
            throw failure;
        }
    }

    CompletableFuture<JsonObject> receiveCanvas(ServerPlayer player, JsonObject packet, boolean last) {
        requireBuild(player);
        var transfer = canvas(packet);
        try {
            transfer.receive(player, packet);
            if (!last) {
                var reply = new JsonObject();
                reply.addProperty("received", true);
                return CompletableFuture.completedFuture(reply);
            }

            // The pending plan owns the revalidation and all its watches from here on.
            drop(transfer);
            return submit(player, transfer.parameters,
                    (cancelled, inspection) -> transfer.verify(player, slices, cancelled, inspection));
        } catch (RuntimeException failure) {
            drop(transfer);
            throw failure;
        }
    }

    final WorkSlices slices = new WorkSlices();
    private final StructureUploads uploads = new StructureUploads();

    CompletableFuture<JsonObject> importStructure(ServerPlayer player, JsonObject args) {
        requireBuild(player);
        var parameters = args.deepCopy();
        var plan = uploads.receive(player, args, parameters);
        if (plan == null) {
            var reply = new JsonObject();
            reply.addProperty("received", true);
            return CompletableFuture.completedFuture(reply);
        }

        return submit(player, parameters, () -> CompletableFuture.completedFuture(plan));
    }

    boolean active() {
        return !planning.isEmpty() || !slices.idle()
                || history.pending().stream().anyMatch(a -> a.phase() != BuildAction.Phase.PREVIEW);
    }

    void tick() {
        tick(4096, 4_000_000L);
    }

    void tick(int allowance, long nanos) {
        var player = level.getServer().getPlayerList().getPlayer(owner);
        if (player != null && !WorkOrigin.finishDeparture(player)) {
            return;
        }
        long end = System.nanoTime() + nanos;
        uploads.expire(level.getGameTime());
        removeCanvases(transfer -> transfer.expired(level.getGameTime()));
        slices.tick(end);
        long now = level.getGameTime();
        removeRepairs(r -> {
            if (r.waitingForPlayer()) {
                return r.project != history;
            }

            if (r.expires == Long.MAX_VALUE && r.last.stream().allMatch(BuildAction::finished)) {
                r.expires = now + 12000;
            }
            return r.project != history || r.expires < now;
        });
        if (!claims.isEmpty()
                && (player == null || WorkOrigin.level(player) != level || !WorldSurvey.canRead(player))) {
            clearClaims();
        }

        if (history.pending().isEmpty() && planning.isEmpty()) {
            return;
        }
        if (player == null || WorkOrigin.level(player) != level || !NativeBatch.canBuild(player)) {
            stop("Owner left the world or lost permission");
        }

        if (history.pending().isEmpty()) {
            return;
        }
        if (player != null && WorkOrigin.level(player) == level && NativeBatch.canBuild(player)) {
            window.tick(player, access());
        }

        if (level.getGameTime() % 10 == 0 && (level.players().size() > 1 || !viewers.isEmpty())) {
            for (var pending : history.pending()) {
                if (publicGeometry(pending) && !pending.finished()) {
                    publishViewers(pending, null);
                }
            }
        }

        var round = history.pending().stream().filter(a -> a.phase() != BuildAction.Phase.PREVIEW)
                .limit(BuildHistory.MAX_CONCURRENT).toList();
        for (var action : round) {
            var phase = action.phase();
            int processed = action.processed();
            int changes = action.changes().size();
            int sent = action.dispatched();
            history.advance(action, level, player, allowance);
            allowance -= action.dispatched() - sent;
            if (processed != action.processed() || phase != action.phase()) {
                record(action, changes);
                publish(action, processed, changes);
            }

            if (allowance <= 0 || System.nanoTime() >= end) {
                break;
            }
        }
    }

    void close() {
        try {
            stop("World closed");
        } finally {
            for (var project : projects.values()) {
                for (var action : project.pending()) {
                    action.releaseStorage();
                }
            }

            retainHistory(false);
            boundaries.clear();
        }
    }

    JsonObject stop(String reason) {
        return stop(reason, "", "");
    }

    private void checkOwner(JsonObject args, BuildAction action) {
        checkOwner(args, action.agent());
    }

    private JsonObject previous(JsonObject args, UUID id) {
        book.checkRead(id, access());
        var receipt = book.previous(id);
        checkOwner(args, Values.text(receipt, "agent", ""));
        return receipt;
    }

    private void checkOwner(JsonObject args, String agent) {
        String group = Values.text(args, "conversation", "");
        if (!group.isEmpty() && !agent.endsWith("@" + group)) {
            throw new IllegalStateException("The action belongs to another conversation");
        }
    }

    private JsonObject stop(String reason, String group, String keepDesign) {
        uploads.stop(group);
        removeCanvases(transfer -> group.isEmpty() || group.equals(transfer.conversation));
        readingHistory.values().removeIf(name -> group.isEmpty() || name.equals(group));
        surveys.values().removeIf(name -> group.isEmpty() || name.equals(group));
        var result = new JsonObject();
        var affected = new JsonArray();
        Predicate<String> matches = agent -> group.isEmpty() || agent.endsWith("@" + group);
        if (group.isEmpty()) {
            loadingRewinds.clear();
        } else {
            loadingRewinds.remove(group);
        }

        removeRepairs(r -> (group.isEmpty() || r.conversation.equals(group))
                && (r.staged == null || !r.staged.toString().equals(keepDesign)));
        reviews.entrySet().removeIf(entry -> !entry.getKey().toString().equals(keepDesign)
                && entry.getValue().stream().anyMatch(a -> matches.test(a.agent())));
        if (!keepDesign.isEmpty()) {
            confirmations.keySet().removeIf(id -> id.toString().equals(keepDesign));
        }

        var cancelled = new HashMap<>(planning);
        cancelled.values().removeIf(p -> !matches.test(p.agent()));
        for (var action : List.copyOf(history.pending())) {
            if (!matches.test(action.agent()) || !group.isEmpty() && action.staged() && action.design() != null
                    && action.design().toString().equals(keepDesign)) {
                continue;
            }

            stop(action, reason);
            if (!access().privateAction(action)) {
                affected.add(ActionReport.summary(action));
            }
        }

        if (group.isEmpty()) {
            history.stopAll(reason);
        }
        for (var entry : cancelled.entrySet()) {
            var request = entry.getKey();
            var pending = entry.getValue();
            var action = new BuildAction(request, owner, pending.agent(), pending.label(), 1, List.of(), Map.of());
            action.stop(reason);
            // Save the terminal receipt before notifying callers in case they missed the original reply.
            book.accept(action, pending.arguments());
            planning.remove(request, pending);
            if (pending.arguments().has("review")) {
                releaseRevision(Values.id(pending.arguments(), "review"));
            }

            var receipt = ActionReport.summary(action);
            affected.add(receipt);
            pending.receipt().complete(receipt);
        }
        result.addProperty("cancelledPlans", cancelled.size());
        result.add("actions", affected);
        return result;
    }

    private void stop(BuildAction action, String reason) {
        removeRepairs(r -> {
            if (action.repair() != null && action.design().equals(r.staged)) {
                r.staged = null;
                r.expires = level.getGameTime() + 12000;
            }

            if (!r.last.contains(action)) {
                return false;
            }
            if (!"Stopped by model".equals(reason) || r.last.size() == 1) {
                return true;
            }

            r.goals = r.goals.stream().filter(a -> a != action).toList();
            r.last = r.last.stream().filter(a -> a != action).toList();
            return false;
        });
        if (action.design() != null) {
            preparing.remove(action.design());
            reviews.remove(action.design());
            confirmations.remove(action.design());
        }

        int previous = action.changes().size();
        int processed = action.processed();
        action.stop(reason);
        if (action.staged()) {
            revisions.computeIfPresent(action.design(), (key, prior) -> new Object());
            releaseRevision(action.design());
        }

        record(action, previous);
        publish(action, processed, previous);
    }

    private final Map<BlockPos, NativeBatch.Change> joined = new HashMap<>();

    private BiFunction<BlockPos, BlockState, NativeBatch.Edit> neighbors(
            ServerPlayer player, JsonObject args, BuildPlan plan, List<BlockBox> regions) {
        var masks = access();
        var protectedAreas = book.protections().values();
        var allowed = args.has("assignment") ? Values.box(args.getAsJsonObject("assignment")) : null;
        var reserved = args.has("reserved")
                ? args.getAsJsonArray("reserved").asList().stream()
                        .map(e -> Values.box(e.getAsJsonObject())).toList()
                : List.<BlockBox>of();
        return (pos, state) -> {
            if (!covers(regions, pos) || !NativeBatch.mayEdit(player, pos)
                    || allowed != null && !allowed.contains(pos)
                    || reserved.stream().anyMatch(b -> b.contains(pos))
                    || protectedAreas.stream().anyMatch(b -> b.contains(pos))
                    || !plan.allowsNeighbor(level, pos, state)) {
                return null;
            }

            var chunk = level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
            if (chunk == null) {
                return null;
            }
            var observed = ObservedBlock.read(chunk, pos);
            // Only the visible state participates in `only`. Material protections cover both layers.
            if (state != observed.image().state() && plan.protectsMaterial(level, observed.image().state())) {
                return null;
            }
            var old = joined.get(pos);
            // Preserve explicit properties only while this is still the same placed block.
            var pins = old != null && old.after().equals(observed) ? old.pinned() : Set.<String>of();
            var update = new NativeBatch.Edit(pos, observed, observed.image(), null, pins);
            return masks.restricted(List.of(update)) ? null : update;
        };
    }

    private void record(BuildAction action, int previous) {
        var changes = action.changes();
        String writer = action.conversation();
        for (int i = previous; i < changes.size(); i++) {
            var change = changes.get(i);
            if (change.pinned() != null && !change.pinned().isEmpty()) {
                joined.put(change.pos(), change);
            } else {
                joined.remove(change.pos());
            }

            marks.confirm(scope, writer, level, change, book.undo().tracking(action.id()));
        }
        book.undo().progress(history, action);
        book.progress(level, action);
    }

    private void publish(BuildAction action) {
        publish(action, action.processed(), action.changes().size());
    }

    private void publish(BuildAction action, int processed, int changes) {
        if (action.staged() && !action.finished()) {
            return;
        }
        window.remove(action);
        if (action.edits().isEmpty() && action.design() == null) {
            return;
        }

        var event = ActionReport.display(action, displayName, false);
        var samples = ActionReport.samples(action, changes);
        var player = level.getServer().getPlayerList().getPlayer(owner);
        if (player != null && WorkOrigin.level(player) == level
                && ServerPlayNetworking.canSend(player, AtelierPackets.DISPLAY_TYPE)) {
            for (var pair : repairs.entrySet()) {
                if (pair.getValue().last.contains(action)) {
                    event.addProperty("verify", pair.getKey().toString());
                }
            }

            event.addProperty("personal", true);
            event.addProperty("agent", action.agent());
            if (action.processed() > processed) {
                ActionReport.outcomes(event, action, processed, changes,
                        !history.isInverse(action.id()) && !action.agent().startsWith("Player@"));
            }

            if (!samples.isEmpty()) {
                event.add("effects", samples);
            }
            ServerPlayNetworking.send(player, new AtelierPackets.Display(event.toString()));
        }
        // Keep the opt-in public pointer of small standalone actions, including late arrivals.
        if (publicGeometry(action) && (level.players().size() > 1 || viewers.containsKey(action.id()))) {
            var shared = ActionReport.display(action, displayName, processed == 0
                    || ActionReport.needsWindow(processed, action.processed()));
            shared.addProperty("label", displayName);
            if (!samples.isEmpty()) {
                shared.add("effects", samples);
            }

            publishViewers(action, shared);
            return;
        }
        if (samples.isEmpty() || level.players().size() < 2) {
            return;
        }
        // Bystanders may only see effects for nearby, already applied edits.
        for (var viewer : level.players()) {
            if (owner.equals(viewer.getUUID()) || !ServerPlayNetworking.canSend(viewer, AtelierPackets.DISPLAY_TYPE)
                    || !WorldSurvey.canRead(viewer)) {
                continue;
            }

            var visible = new JsonArray();
            int range = viewerRadiusSquared(viewer);
            for (var sample : samples) {
                var xyz = sample.getAsJsonArray();
                if (viewer.position().distanceToSqr(xyz.get(0).getAsDouble(), viewer.getY(),
                        xyz.get(2).getAsDouble()) < range) {
                    visible.add(sample);
                }
            }

            if (!visible.isEmpty()) {
                var effects = new JsonObject();
                effects.add("effects", visible);
                ServerPlayNetworking.send(viewer, new AtelierPackets.Display(effects.toString()));
            }
        }
    }

    private void publishViewers(BuildAction action, JsonObject event) {
        var known = viewers.getOrDefault(action.id(), Set.of());
        var visible = new HashSet<ServerPlayer>();
        var location = action.edits().get(Math.min(action.processed(), action.edits().size() - 1)).pos();
        var update = event == null ? null : new AtelierPackets.Display(event.toString());
        var initial = event != null && event.has("cells") ? update : null;
        AtelierPackets.Display dismiss = null;

        for (var viewer : level.players()) {
            if (owner.equals(viewer.getUUID()) || !ServerPlayNetworking.canSend(viewer, AtelierPackets.DISPLAY_TYPE)) {
                continue;
            }
            boolean watched = known.contains(viewer);
            if (!WorldSurvey.canRead(viewer) || viewer.position().distanceToSqr(location.getX(), viewer.getY(),
                    location.getZ()) >= viewerRadiusSquared(viewer)) {
                if (watched) {
                    if (dismiss == null) {
                        var removal = new JsonObject();
                        removal.addProperty("dismiss", action.id().toString());
                        dismiss = new AtelierPackets.Display(removal.toString());
                    }

                    ServerPlayNetworking.send(viewer, dismiss);
                }
                continue;
            }
            if (action.finished() && !watched) {
                continue;
            }

            var packet = update;
            if (!watched) {
                if (initial == null) {
                    var preview = ActionReport.display(action, displayName, true);
                    if (event != null && event.has("effects")) {
                        preview.add("effects", event.get("effects"));
                    }

                    preview.remove("design");
                    preview.addProperty("label", displayName);
                    initial = new AtelierPackets.Display(preview.toString());
                }
                packet = initial;
            }

            if (packet != null) {
                ServerPlayNetworking.send(viewer, packet);
            }
            visible.add(viewer);
        }

        if (action.finished() || visible.isEmpty()) {
            viewers.remove(action.id());
        } else {
            viewers.put(action.id(), visible);
        }
    }
}
