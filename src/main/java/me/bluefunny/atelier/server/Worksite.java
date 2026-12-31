package me.bluefunny.atelier.server;

import java.util.ArrayDeque;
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
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;

import me.bluefunny.atelier.axiom.AxiomTool;
import me.bluefunny.atelier.camera.ScenePlan;
import me.bluefunny.atelier.edit.ActionReport;
import me.bluefunny.atelier.edit.BlockLinks;
import me.bluefunny.atelier.edit.BlueprintUploads;
import me.bluefunny.atelier.edit.BuildAction;
import me.bluefunny.atelier.edit.BuildAction.RewindInterruption;
import me.bluefunny.atelier.edit.BuildHistory;
import me.bluefunny.atelier.edit.BuildPlan;
import me.bluefunny.atelier.edit.Connections;
import me.bluefunny.atelier.edit.ConstructionWrites;
import me.bluefunny.atelier.edit.EditPages;
import me.bluefunny.atelier.edit.HistoryStorage;
import me.bluefunny.atelier.edit.NativeBatch;
import me.bluefunny.atelier.edit.ObservedBlock;
import me.bluefunny.atelier.edit.SectionCells;
import me.bluefunny.atelier.edit.Stamp;
import me.bluefunny.atelier.edit.StructureUploads;
import me.bluefunny.atelier.edit.Structures;
import me.bluefunny.atelier.edit.Terrain;
import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.network.ProjectionRange;
import me.bluefunny.atelier.protocol.HistoryAreas;
import me.bluefunny.atelier.protocol.ProjectRegions;
import me.bluefunny.atelier.protocol.ToolArguments;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.server.AtelierPermission.Decision;
import me.bluefunny.atelier.survey.ExactSurvey;
import me.bluefunny.atelier.survey.WorldSurvey;

/** All callbacks run on the owning server's thread. Reconnecting does not grant a new action id. */
final class Worksite {
    private static final int REPAIR_TICKET_TICKS = 12_000;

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

    private record DraftSnapshot(UUID design, List<NativeBatch.Edit> edits) {
    }

    private record Boundary(String conversation, int size, Map<UUID, Integer> offsets,
            Map<UUID, DraftSnapshot> drafts, List<BuildAction> archived) {
        List<BuildAction> entries(BuildHistory history) {
            return archived == null ? history.conversation(conversation) : archived;
        }

        int start(BuildAction action, int index) {
            return index < size && !offsets.containsKey(action.id())
                    ? action.changes().size()
                    : offsets.getOrDefault(action.id(), 0);
        }
    }

    void retainHistory(boolean enabled) {
        entities.retainHistory(enabled);
        book.undo().retain(enabled ? marks.undo() : null);
    }

    private final Map<Object, String> readingHistory = new HashMap<>();

    private CompletableFuture<ProjectUndo.Point> loadHistory(ServerPlayer player, ProjectUndo.Query query) {
        requireBuild(player);
        var mask = access();
        var token = new Object();
        String conversation = query.conversation();
        boolean latest = query.target() == null;
        int size = liveCount(conversation);
        var pending = latest
                ? history.pending().stream()
                        .filter(action -> !action.finished() && (conversation.isEmpty()
                                || action.conversation().equals(conversation)))
                        .toList()
                : List.<BuildAction>of();
        readingHistory.put(token, conversation);
        return book.undo().load(level, owner, history, book.actionOrder(), query, slices,
                visitor -> scratch == null ? Decision.DENIED : scratch.writeNbtDecision(visitor),
                () -> !readingHistory.containsKey(token) || !mask.equals(access())
                        || player.isRemoved() || WorkOrigin.level(player) != level || !NativeBatch.canBuild(player)
                        || latest && (size != liveCount(conversation)
                                || pending.stream().anyMatch(BuildAction::finished)))
                .whenComplete((point, error) -> readingHistory.remove(token));
    }

    private int liveCount(String conversation) {
        return conversation.isEmpty() ? history.actions().size() : history.conversation(conversation).size();
    }

    CompletableFuture<JsonObject> rewind(ServerPlayer player, JsonObject args, boolean apply) {
        requireBuild(player);
        var marker = Values.id(args, "marker");
        var conversation = Values.id(args, "conversation").toString();
        var current = boundaries.get(marker);
        if (current == null && apply && Values.flag(args, "restoreDraft", false)) {
            throw draftRewindUnavailable();
        }
        var query = current == null ? book.undo().rewind(marker, conversation, book.actionNamespace()) : null;
        if (query == null) {
            return apply ? prepareRewind(player, args, current, true) : checkRewindPoint(player, args, current);
        }

        return loadHistory(player, query).thenCompose(point -> {
            var boundary = point == null
                    ? null
                    : new Boundary(conversation, 0, point.offsets(), Map.of(), point.actions());
            return apply ? prepareRewind(player, args, boundary, true) : checkRewindPoint(player, args, boundary);
        });
    }

    private final Map<UUID, Boundary> boundaries = new LinkedHashMap<>();

    private record DraftCheck(UUID ticket, UUID version, Object revision) {
    }

    private final Map<UUID, DraftCheck> draftChecks = new HashMap<>();
    private final Map<String, Object> loadingRewinds = new HashMap<>();

    JsonObject markRewind(ServerPlayer player, JsonObject args) {
        requireBuild(player);
        var marker = Values.id(args, "marker");
        var conversation = Values.id(args, "conversation").toString();
        var offsets = new HashMap<UUID, Integer>();
        var drafts = new HashMap<UUID, DraftSnapshot>();
        for (var a : history.pending()) {
            if (a.finished() || !a.conversation().equals(conversation)) {
                continue;
            }
            if (a.unconfirmed() != 0) {
                return rewindPointReply(boundaries.containsKey(marker)
                        && conversation.equals(boundaries.get(marker).conversation()), false);
            }

            offsets.put(a.id(), a.changes().size());
            if (a.staged()) {
                drafts.put(a.id(), new DraftSnapshot(a.design(), a.draftSnapshot()));
            }
        }

        // Draft snapshots live only as long as the editable version that owns them.
        var retained = book.undo().retainPoint(marker, conversation, book.actionNamespace(), offsets, drafts.isEmpty());
        if (retained.evicted() != null) {
            boundaries.remove(retained.evicted());
            draftChecks.remove(retained.evicted());
            book.setDirty();
        }
        if (retained.created()) {
            boundaries.put(marker, new Boundary(conversation, history.conversation(conversation).size(), offsets,
                    drafts, null));
        }
        if (retained.persistent()) {
            book.setDirty();
        }
        var boundary = boundaries.get(marker);
        var reply = rewindPointReply(retained.accepted(),
                retained.accepted() && boundary != null && !rewindDraft(player, args, boundary).isEmpty());
        reply.addProperty("persistent", retained.persistent());
        return reply;
    }

    private CompletableFuture<JsonObject> checkRewindPoint(ServerPlayer player, JsonObject args, Boundary boundary) {
        if (boundary == null || !boundary.conversation().equals(Values.id(args, "conversation").toString())) {
            return CompletableFuture.completedFuture(rewindPointReply(false, false));
        }
        try {
            return prepareRewind(player, args, boundary, false).handle((result, failure) -> {
                if (failure != null || result.has("phase")) {
                    return rewindPointReply(false, false);
                }
                var reply = rewindPointReply(!result.has("conflict"), result.has("draftTicket"));
                if (result.has("draftTicket")) {
                    reply.add("draftTicket", result.get("draftTicket"));
                }
                if (result.has("conflict")) {
                    reply.add("conflict", result.get("conflict"));
                }
                return reply;
            });
        } catch (IllegalArgumentException | IllegalStateException unavailable) {
            return CompletableFuture.completedFuture(rewindPointReply(false, false));
        }
    }

    private static JsonObject rewindPointReply(boolean available, boolean draftAvailable) {
        var result = new JsonObject();
        result.addProperty("available", available);
        result.addProperty("draftAvailable", draftAvailable);
        return result;
    }

    private List<BuildAction> rewindDraft(ServerPlayer player, JsonObject args, Boundary boundary) {
        if (!args.has("version") || boundary.drafts().isEmpty()) {
            return List.of();
        }
        var entries = boundary.entries(history);
        for (int i = 0; i < entries.size(); i++) {
            var action = entries.get(i);
            if (boundary.start(action, i) < action.changes().size() || action.unconfirmed() > 0) {
                return List.of();
            }
        }

        var version = Values.id(args, "version");
        var staged = stagedDesign(version);
        if (staged.isEmpty() || staged.stream().anyMatch(a -> !boundary.conversation().equals(a.conversation()))) {
            return List.of();
        }
        var ids = new HashSet<UUID>();
        var mask = access();
        try {
            for (var action : staged) {
                action.checkInstruments(player);
                mask.checkRead(action);
                ids.add(action.id());
            }
            boolean found = false;
            for (var entry : boundary.drafts().entrySet()) {
                var saved = entry.getValue();
                if (version.equals(saved.design())) {
                    if (!ids.contains(entry.getKey())) {
                        return List.of();
                    }
                    mask.checkWrite(saved.edits());
                    checkAssignment(args, saved.edits());
                    found = true;
                }
            }
            return found ? staged : List.of();
        } catch (IllegalStateException | IllegalArgumentException denied) {
            return List.of();
        }
    }

    private CompletableFuture<JsonObject> prepareRewind(ServerPlayer player, JsonObject args, Boundary boundary,
            boolean apply) {
        requireBuild(player);
        var conversation = Values.id(args, "conversation").toString();
        if (boundary == null || !conversation.equals(boundary.conversation())) {
            throw new IllegalStateException("Unknown rewind point in this conversation");
        }
        if (planning.values().stream().anyMatch(plan -> plan.agent().endsWith("@" + conversation))) {
            throw new IllegalStateException("Wait for planning to finish");
        }

        var marker = Values.id(args, "marker");
        boolean restoreDraft = apply && Values.flag(args, "restoreDraft", false);
        boolean compensation = apply && args.has("compensate");
        if (restoreDraft) {
            var checked = draftChecks.get(marker);
            if (boundary != boundaries.get(marker) || compensation || checked == null
                    || !args.has("draftTicket") || !args.has("version")
                    || !checked.ticket().equals(Values.id(args, "draftTicket"))
                    || !checked.version().equals(Values.id(args, "version"))
                    || checked.revision() != revisions.get(checked.version())) {
                throw draftRewindUnavailable();
            }
        }

        UUID request = apply ? requestId(args) : new UUID(0, 0);
        if (apply && history.contains(request)) {
            var existing = history.get(request);
            var parameters = book.parameters(request);
            if (restoreDraft || existing.rewindRemaining() < 0 || !existing.agent().equals("Player@" + conversation)
                    || !args.get("marker").equals(parameters.get("marker"))
                    || !java.util.Objects.equals(args.get("compensate"), parameters.get("compensate"))) {
                throw new IllegalStateException("Rewind id already used");
            }

            access().checkRead(existing);
            var result = receipt(existing);
            addRewindOutcome(player, existing, result);
            return CompletableFuture.completedFuture(result);
        }
        if (apply && (book.contains(request) || planning.containsKey(request))) {
            throw new IllegalStateException("Rewind id already used");
        }

        var live = history.conversation(conversation);
        int liveCount = live.size();
        var sourceAccess = access();
        var plan = restoreDraft ? null : new RewindPlan();
        List<BuildAction> reversing = restoreDraft ? List.of() : new ArrayList<>();
        if (compensation) {
            var original = history.get(Values.id(args, "compensate"));
            if (!conversation.equals(original.conversation()) || !canCompensate(player, args, original)) {
                throw new IllegalStateException("No interrupted rewind available for recovery");
            }
            reversing.add(original);
            plan.add(original.id(), original.changes(), 0);
        } else if (!restoreDraft) {
            var entries = boundary.entries(history);
            for (int i = 0; i < entries.size(); i++) {
                var action = entries.get(i);
                if (i < boundary.size() && !boundary.offsets().containsKey(action.id())) {
                    continue;
                }
                if (action.unconfirmed() != 0 || !action.finished() && !action.staged()) {
                    throw new IllegalStateException("Wait for construction readback to finish");
                }

                int start = boundary.start(action, i);
                if (start < action.changes().size()) {
                    reversing.add(action);
                    var approval = history.approvalOf(action.id());
                    plan.add(approval == null ? action.id() : approval.id(), action.changes(), start);
                }
            }
        }
        var token = new Object();
        if (loadingRewinds.putIfAbsent(conversation, token) != null) {
            throw new IllegalStateException("Rewind in progress");
        }

        Supplier<RewindInterruption> cancellation = () -> {
            if (!sourceAccess.equals(access()) || WorkOrigin.level(player) != level || player.isRemoved()
                    || !NativeBatch.canBuild(player)) {
                return RewindInterruption.ACCESS;
            }
            if (loadingRewinds.get(conversation) != token || history.conversation(conversation).size() != liveCount
                    || (boundary.archived() == null ? boundary != boundaries.get(marker) : !book.undo().enabled())
                    || live.stream().anyMatch(a -> !a.finished() && !a.staged())
                    || planning.values().stream().anyMatch(a -> a.agent().endsWith("@" + conversation))) {
                return RewindInterruption.STOPPED;
            }
            return null;
        };
        BooleanSupplier cancelled = () -> cancellation.get() != null;
        try {
            if (restoreDraft) {
                return recoverDraft(player, args, boundary, cancelled, true)
                        .whenComplete((v, e) -> loadingRewinds.remove(conversation, token));
            }
            if (!apply) {
                draftChecks.remove(marker);
            }
            return plan.prepare(slices, cancelled).thenCompose(projection -> {
                var action = BuildAction.restoration(request, owner, "Player@" + conversation,
                        compensation ? "Rewind recovery" : "Rewind", 4096, projection.edits());
                try {
                    if (cancelled.getAsBoolean()) {
                        throw new IllegalStateException("Rewind cancelled");
                    }
                    reversing.forEach(action::reverseOf);
                    var readOnly = new BuildAction(request, owner, action.agent(), action.label(), 1,
                            projection.witnesses(), Map.of());
                    return checkRewind(player, action, readOnly, args, cancelled, plan.conflicts, projection.writes(),
                            apply)
                            .whenComplete((v, error) -> {
                                projection.closeWitnesses();
                                if (!apply || !history.contains(request)) {
                                    action.releaseStorage();
                                }
                            }).thenCompose(result -> !apply && result.isEmpty() && reversing.isEmpty()
                                    ? recoverDraft(player, args, boundary, cancelled, false)
                                    : CompletableFuture.completedFuture(result));
                } catch (RuntimeException failure) {
                    action.releaseStorage();
                    projection.closeWitnesses();
                    throw failure;
                }
            }).exceptionally(failure -> {
                var interruption = apply && history.contains(request) ? null : cancellation.get();
                if (interruption != null) {
                    return interrupted(interruption);
                }
                throw new CompletionException(failure);
            }).whenComplete((v, e) -> loadingRewinds.remove(conversation, token));
        } catch (RuntimeException failure) {
            loadingRewinds.remove(conversation, token);
            throw failure;
        }
    }

    private CompletableFuture<JsonObject> checkRewind(ServerPlayer player, BuildAction action, BuildAction readOnly,
            JsonObject args, BooleanSupplier cancelled, SectionCells conflicts, int count, boolean apply) {
        SectionCells writes;
        try {
            writes = assigned(args, action.edits());
        } catch (IllegalStateException | IllegalArgumentException denied) {
            return CompletableFuture.completedFuture(interrupted(RewindInterruption.ACCESS));
        }
        var witnesses = readOnly.targetsFrom(0);
        Supplier<RewindInterruption> guard = () -> restoreAccess(player, action, action.conversation(), writes,
                witnesses);
        var interruption = guard.get();
        if (interruption != null) {
            return CompletableFuture.completedFuture(interrupted(interruption));
        }
        if (!conflicts.isEmpty()) {
            return CompletableFuture.completedFuture(conflicted(conflicts.size()));
        }

        var linked = new HashMap<BlockPos, NativeBatch.Edit>();
        for (var e : action.linkedEdits()) {
            if (BlockLinks.partner(e) != null) {
                linked.put(e.pos(), e);
            }
        }
        if (linked.values().stream().anyMatch(e -> !BlockLinks.complete(e, linked))) {
            throw new IllegalStateException("Rewind history lacks a complete linked structure");
        }

        boolean[] denied = {false};
        var scan = new EditScan(List.of(action, readOnly), player, marks, false);
        return scan.run(slices, cancelled, Set.of(), (a, range, view, ignored) -> {
            for (var e : range) {
                if (a == action && !NativeBatch.allowedRestore(player, e)) {
                    denied[0] = true;
                } else if (!e.before().equals(ObservedBlock.read(view.chunk(e.pos()), e.pos()))) {
                    conflicts.add(e.pos());
                }
            }
        }, changed -> {
            var blocked = guard.get();
            if (blocked != null || denied[0]) {
                return interrupted(blocked == null ? RewindInterruption.ACCESS : blocked);
            }
            conflicts.addAll(changed);
            if (!conflicts.isEmpty()) {
                return conflicted(conflicts.size());
            }
            if (!apply || writes.isEmpty()) {
                return new JsonObject();
            }

            if (history.contains(action.id()) || book.contains(action.id()) || planning.containsKey(action.id())) {
                throw new IllegalStateException("Rewind id already used");
            }
            checkExecuting(action.conversation(), writes);
            // Keep the first-dispatch guard through native queueing, not just through submission.
            var watch = marks.new Inspection();
            try {
                watch.source(writes, ObservedBlock.Fields.ALL);
                watch.source(witnesses, ObservedBlock.Fields.ALL);
                watch.requireSameChunks();
                action.watchRestore(watch::close);
                action.guardRewind(() -> watch.sourceChanged() && watch.changed.isEmpty() ? -1 : watch.changed.size(),
                        () -> restoreConstraints(action.conversation(), writes, witnesses), count);
                action.start(level.getGameTime() + 1);
                history.add(action);
                book.accept(action, args);
            } catch (RuntimeException failure) {
                watch.close();
                if (history.contains(action.id())) {
                    action.stop("Rewind receipt could not be saved");
                }
                throw failure;
            }
            publish(action);
            return receipt(action);
        });
    }

    private RewindInterruption restoreAccess(ServerPlayer player, BuildAction action, String conversation,
            SectionCells writes, SectionCells witnesses) {
        try {
            requireBuild(player);
            action.checkInstruments(player);
        } catch (IllegalStateException | IllegalArgumentException denied) {
            return RewindInterruption.ACCESS;
        }
        return restoreConstraints(conversation, writes, witnesses);
    }

    // During execution the dispatch guards handle authorization, including a temporarily unavailable provider.
    private RewindInterruption restoreConstraints(String conversation, SectionCells writes, SectionCells witnesses) {
        var mask = access();
        if (mask.hidden().stream().anyMatch(box -> writes.overlaps(box) || witnesses != null && witnesses.overlaps(box))
                || mask.readOnly().stream().anyMatch(writes::overlaps)) {
            return RewindInterruption.ACCESS;
        }
        try {
            checkConflicts(conversation, writes);
        } catch (IllegalStateException | IllegalArgumentException denied) {
            return RewindInterruption.ACCESS;
        }
        return book.protections().values().stream().anyMatch(writes::overlaps) ? RewindInterruption.PROTECTION : null;
    }

    private static JsonObject interrupted(RewindInterruption interruption) {
        var result = new JsonObject();
        result.addProperty("phase", "stopped");
        result.addProperty("reasonCode", interruption.code());
        result.addProperty("changed", 0);
        result.addProperty("compensatable", false);
        return result;
    }

    private void addRewindOutcome(ServerPlayer player, BuildAction action, JsonObject result) {
        if (action.rewindInterruption() != null && action.finished()) {
            result.addProperty("compensatable", canCompensate(player, book.parameters(action.id()), action));
        }
    }

    private boolean canCompensate(ServerPlayer player, JsonObject args, BuildAction action) {
        if (!action.finished() || action.unconfirmed() != 0 || action.rewindInterruption() == null
                || action.changes().isEmpty()) {
            return false;
        }
        var original = book.parameters(action.id());
        var conversation = action.conversation();
        var entries = history.conversation(conversation);
        if (original.has("compensate") || !args.get("marker").equals(original.get("marker"))
                || entries.isEmpty() || entries.getLast() != action) {
            return false;
        }
        var marker = Values.id(original, "marker");
        if (!boundaries.containsKey(marker)
                && book.undo().rewind(marker, conversation, book.actionNamespace()) == null) {
            return false;
        }
        var writes = new SectionCells();
        var linked = new HashMap<BlockPos, NativeBatch.Edit>();
        try {
            requireBuild(player);
            access().checkRead(action);
            action.checkReverse(player);
            var protections = book.protections().values();
            for (var change : action.changes()) {
                var edit = new NativeBatch.Edit(change.pos(), change.after(), change.before().image());
                if (!canCompensate(player, edit, protections)) {
                    return false;
                }
                writes.add(edit.pos());
                if (BlockLinks.partner(edit) != null) {
                    linked.put(edit.pos(), edit);
                }
                if (change.companion() != null) {
                    var guard = new NativeBatch.Edit(change.companionPos(), change.companion(),
                            change.companion().image());
                    if (!canCompensate(player, guard, protections)) {
                        return false;
                    }
                    linked.putIfAbsent(guard.pos(), guard);
                    writes.add(guard.pos());
                }
            }
            checkConflicts(conversation, writes);
            return linked.values().stream().allMatch(e -> BlockLinks.complete(e, linked));
        } catch (IllegalStateException | IllegalArgumentException denied) {
            return false;
        }
    }

    private boolean canCompensate(ServerPlayer player, NativeBatch.Edit edit, Collection<BlockBox> protections) {
        var pos = edit.pos();
        if (access().restricted(List.of(edit)) || protections.stream().anyMatch(box -> box.contains(pos))
                || !NativeBatch.allowedRestore(player, edit)) {
            return false;
        }
        var chunk = level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
        return chunk != null && edit.before().equals(ObservedBlock.read(chunk, pos));
    }

    private CompletableFuture<JsonObject> recoverDraft(ServerPlayer player, JsonObject args, Boundary boundary,
            BooleanSupplier cancelled, boolean apply) {
        var result = new JsonObject();
        var staged = rewindDraft(player, args, boundary);
        var version = staged.isEmpty() ? null : Values.id(args, "version");
        var revision = version == null ? null : revisions.get(version);
        if (revision == null) {
            if (apply) {
                throw draftRewindUnavailable();
            }
            return CompletableFuture.completedFuture(result);
        }

        var snapshots = new ArrayList<BuildAction>();
        for (var a : staged) {
            var saved = boundary.drafts().get(a.id());
            if (saved != null && !saved.edits().isEmpty()) {
                snapshots.add(new BuildAction(a.id(), owner, a.agent(), a.label(), 1, saved.edits(), Map.of()));
            }
        }

        var conflicts = new SectionCells();
        BooleanSupplier stale = () -> cancelled.getAsBoolean() || revision != revisions.get(version)
                || staged.stream().anyMatch(a -> a.finished() || !a.staged());
        return new EditScan(snapshots, player, marks, false).run(slices, stale,
                Set.of(), (a, range, view, ignored) -> {
                    for (var e : range) {
                        if (!e.before().equals(ObservedBlock.read(view.chunk(e.pos()), e.pos()))) {
                            conflicts.add(e.pos());
                        }
                    }
                }, changed -> {
                    if (stale.getAsBoolean() || !staged.equals(rewindDraft(player, args, boundary))) {
                        throw draftRewindUnavailable();
                    }
                    conflicts.addAll(changed);
                    if (!conflicts.isEmpty()) {
                        return conflicted(conflicts.size());
                    }

                    var marker = Values.id(args, "marker");
                    if (!apply) {
                        var ticket = UUID.randomUUID();
                        draftChecks.put(marker, new DraftCheck(ticket, version, revision));
                        result.addProperty("draftTicket", ticket.toString());
                        return result;
                    }
                    var replacements = new ArrayList<BuildAction.Revision>(staged.size());
                    boolean paged = snapshots.stream().mapToLong(a -> a.edits().size()).sum() > EditPages.THRESHOLD;
                    try {
                        for (var a : staged) {
                            var saved = boundary.drafts().get(a.id());
                            replacements.add(a.prepareDraftRestore(saved == null ? List.of() : saved.edits(), paged));
                        }
                        replacements.forEach(BuildAction.Revision::checkReady);
                        replacements.forEach(BuildAction.Revision::install);
                    } finally {
                        replacements.forEach(BuildAction.Revision::close);
                    }
                    draftChecks.remove(marker);
                    reviews.remove(version);
                    confirmations.remove(version);
                    revisions.put(version, new Object());
                    for (var a : staged) {
                        project(player, a);
                    }

                    result.addProperty("restoredDraft", true);
                    return result;
                });
    }

    private static IllegalStateException draftRewindUnavailable() {
        return new IllegalStateException("The checked draft is no longer available. Check the rewind point again.");
    }

    private static JsonObject conflicted(int count) {
        var result = new JsonObject();
        result.addProperty("conflict", count);
        return result;
    }

    private final BuildHistory history;
    private final SiteMarks.Scope scope;
    private final SiteMarks marks;
    private final Map<UUID, PendingPlan> planning = new LinkedHashMap<>();
    private final Set<UUID> runningPlans = new HashSet<>();
    private final Set<UUID> runningDesigns = new HashSet<>();
    private boolean admittingPlans;
    private boolean admissionQueued;
    private final String displayName;
    private final ProjectBook book;
    private final Map<UUID, RepairCycle> repairs = new HashMap<>();
    private long repairOwnerAwayAt = Long.MAX_VALUE;
    private final Map<UUID, RepairJob> repairJobs = new HashMap<>();
    private final LinkedHashMap<UUID, CompletedCheck> completedChecks = new LinkedHashMap<>();
    private final Map<UUID, List<BuildAction>> reviews = new HashMap<>();

    private record CompletedCheck(String conversation, SelectionAccess mask, long expires, JsonObject result) {
    }

    void invalidateProjectionBaseline() {
        // The access event already clears the client; individual tile removals are redundant.
        window.suspend(null);
    }

    void invalidateRepairAccess() {
        repairJobs.clear();
        completedChecks.clear();
        repairs.values().forEach(RepairCycle::discardUpload);
    }

    void discardRepairs() {
        repairJobs.clear();
        completedChecks.clear();
        repairs.values().forEach(RepairCycle::clear);
        repairs.clear();
    }

    private static final class RepairJob {
        final UUID version;

        RepairJob(UUID version) {
            this.version = version;
        }
    }

    private static final class RepairFailure extends IllegalStateException {
        final String code;

        RepairFailure(String code, String message) {
            super(message);
            this.code = code;
        }
    }

    static String repairErrorCode(Throwable failure) {
        return failure instanceof RepairFailure repair ? repair.code : null;
    }

    private record Confirmation(Object revision, String token, Map<BlockPos, ObservedBlock> changes) {
    }

    private final Map<UUID, Confirmation> confirmations = new HashMap<>();

    private record Reader(String conversation, String worker) {
        static Reader of(JsonObject args) {
            String agent = Values.text(args, "agent", "");
            return new Reader(Values.text(args, "conversation", ""), agent.contains("/worker-") ? agent : "");
        }
    }

    private record ChangedCells(UUID ticket, SectionCells positions) {
        void page(JsonObject result, int offset) {
            var changes = new JsonArray();
            positions.page(offset, 32, pos -> changes.add(Values.point(pos)));
            int next = offset + changes.size();
            result.add("changes", changes);
            result.addProperty("total", positions.size());
            if (ticket != null) {
                result.addProperty("ticket", ticket.toString());
            }
            if (next < positions.size()) {
                result.addProperty("nextOffset", next);
            }
        }
    }

    private final Map<Reader, ChangedCells> changePages = new HashMap<>();

    private JsonObject reread(JsonObject args, Collection<BlockPos> positions) {
        var rules = access();
        SectionCells visible;
        if (positions instanceof SectionCells cells && rules.hidden().isEmpty()) {
            visible = cells;
        } else {
            visible = new SectionCells();
            for (var pos : positions) {
                if (!rules.hiddenCell(pos)) {
                    visible.add(pos);
                }
            }
        }
        return rereadVisible(args, visible);
    }

    private JsonObject rereadVisible(JsonObject args, SectionCells visible) {
        var reader = Reader.of(args);
        var page = new ChangedCells(visible.size() > 32 ? UUID.randomUUID() : null, visible);
        if (page.ticket() != null) {
            changePages.put(reader, page);
        } else {
            changePages.remove(reader);
        }
        var answer = Values.error("World changed since survey. No writes accepted. Read the affected positions again.");
        answer.addProperty("code", "world_changed");
        page.page(answer, 0);
        return answer;
    }

    JsonObject changePage(ServerPlayer player, JsonObject args) {
        requireRead(player);
        var reader = Reader.of(args);
        var page = changePages.get(reader);
        if (page == null || !page.ticket().equals(Values.id(args, "ticket"))
                || access().hidden().stream().anyMatch(page.positions()::overlaps)) {
            throw new IllegalArgumentException("Change list unavailable");
        }
        var result = new JsonObject();
        page.page(result, Values.integer(args, "offset", 0, 0, page.positions().size()));
        return result;
    }

    private void requireRead(ServerPlayer player) {
        requireOwner(player);
        var decision = WorldSurvey.readDecision(player);
        requirePermission(decision, "World read access is required. Ask for atelier.read and active Axiom access.");
    }

    void checkWorldObservation(ServerPlayer player, Set<BlockPos> cells) {
        requireRead(player);
        var mask = access();
        cells.forEach(mask::checkRead);
    }

    void observeWorld(ServerPlayer player, JsonObject args, Map<BlockPos, ObservedBlock.Version> reads, int fields) {
        checkWorldObservation(player, reads.keySet());
        marks.observe(scope, Values.text(args, "conversation", ""), reads, fields);
    }

    // These operations are player control packets, never exported as model tools.
    private static final class Preparation {
        final UUID conversation;
        final UUID automatic;
        boolean manual;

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
                pending.manual = true;
                answer.addProperty("cancelled", true);
            }

            return CompletableFuture.completedFuture(answer);
        }
        boolean presenting = operation.equals("design_present");
        if (!presenting && !operation.equals("design_approve")) {
            var result = design(player, operation, args);
            if (!operation.equals("projection_view")) {
                preparing.remove(id);
            }
            return CompletableFuture.completedFuture(result);
        }
        requireBuild(player);
        var actions = stagedDesign(id);
        if (actions.isEmpty() || preparingChanges(id)) {
            throw new IllegalStateException("Wait for the current design changes before reviewing it");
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

        BooleanSupplier stale = () -> token.manual || preparing.get(id) != token || preparingChanges(id)
                || WorkOrigin.level(player) != level || player.isRemoved();
        try {
            var validation = new EditScan(actions, player, marks);
            return validation.validate(slices, () -> stale.getAsBoolean() || revisions.get(id) != revision,
                    (action, refs) -> {
                        requireBuild(player);
                        action.checkInstruments(player);
                        action.validateReferences(level, refs, check.dependencies);
                    },
                    (action, range, view, reshaped) -> {
                        requireBuild(player);
                        action.checkInstruments(player);
                        action.validateTargets(level, player, range, check.changes, check.dependencies);
                        check.dependencies.addAll(reshaped);
                    }, changed -> {
                        if (!actions.equals(stagedDesign(id))) {
                            throw new IllegalStateException("Design changed while loading chunks");
                        }

                        check.dependencies.addAll(changed);
                        return finishDesign(player, presenting, args, id, actions, check);
                    }).handle((result, failure) -> {
                        boolean current = preparing.remove(id, token);
                        if (!current || token.manual) {
                            var reply = new JsonObject();
                            reply.addProperty("cancelled", true);
                            if (current && revisions.get(id) == revision && actions.equals(reviews.get(id))) {
                                reply.addProperty("awaitingPlayer", true);
                            }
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

    private boolean preparingChanges(UUID design) {
        return planning.values().stream().anyMatch(plan -> design.equals(plan.design()));
    }

    private List<BuildAction> stagedDesign(UUID id) {
        return history.pending().stream().filter(a -> id.equals(a.design()) && a.staged() && !a.finished()).toList();
    }

    private void checkDesignOwner(JsonObject args, UUID id, String conversation, List<BuildAction> actions) {
        for (var action : actions) {
            checkOwner(args, action);
        }
        for (var plan : planning.values()) {
            if (id.toString().equals(Values.text(plan.arguments(), "review", ""))
                    && !conversation.equals(Values.text(plan.arguments(), "conversation", ""))) {
                throw new IllegalStateException("This design belongs to another conversation");
            }
        }
    }

    JsonObject design(ServerPlayer player, String operation, JsonObject args) {
        var id = Values.id(args, "version");
        var actions = stagedDesign(id);
        var conversation = Values.id(args, "conversation").toString();
        checkDesignOwner(args, id, conversation, actions);

        switch (operation) {
            case "projection_view" -> {
                requireRead(player);
                if (actions.isEmpty()) {
                    throw new IllegalStateException("Draft no longer exists");
                }

                boolean visible = Values.flag(args, "visible", false);
                boolean focused = visible && Values.flag(args, "focused", false)
                        && actions.stream().noneMatch(access()::privateAction);
                window.setVisible(id, visible,
                        Values.integer(args, "overviewRadius", 0, 0, ProjectionRange.MAX_OVERVIEW), focused);
            }
            case "design_revise", "design_discard" -> {
                confirmations.remove(id);
                reviews.remove(id);
                if (operation.equals("design_discard")) {
                    discardDesign(id, conversation, actions);
                }
            }
            default -> throw new IllegalArgumentException("Unknown design control");
        }
        return new JsonObject();
    }

    private void discardDesign(UUID id, String conversation, List<BuildAction> actions) {
        revisions.remove(id);
        repairJobs.entrySet().removeIf(entry -> {
            var cycle = repairs.get(entry.getKey());
            return id.equals(entry.getValue().version) && cycle != null && conversation.equals(cycle.conversation);
        });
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
            if (conversation.equals(cycle.conversation) && id.equals(cycle.pendingDesign())) {
                cycle.cancelPending("", level.getGameTime() + REPAIR_TICKET_TICKS);
            }
        }
    }

    private JsonObject finishDesign(ServerPlayer player, boolean presenting, JsonObject args, UUID id,
            List<BuildAction> actions, Validation validation) {
        var conversation = Values.id(args, "conversation").toString();
        checkDesignOwner(args, id, conversation, actions);
        var prior = confirmations.get(id);
        var revision = revisions.get(id);
        requireBuild(player);
        if (preparingChanges(id)) {
            throw new IllegalStateException("Wait for the current design changes before reviewing it");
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
        if (source != null && (retry == null || !id.equals(retry.staged)
                || !conversation.equals(retry.conversation))) {
            throw new IllegalStateException("Repair expired");
        }
        if (retry != null) {
            retry.checkRead(access());
        }

        if (!presenting && !actions.equals(reviews.get(id))) {
            throw new IllegalStateException("Review expired");
        }
        var changes = validation.changes;
        var dependencies = validation.dependencies;
        if (book.protections().values().stream().anyMatch(occupied::overlaps)) {
            throw new IllegalStateException("Project protection");
        }

        for (var a : actions) {
            checkConstruction(conversation, a.edits());
        }
        checkExecuting(conversation, occupied);
        if (!dependencies.isEmpty()) {
            dependencies.addAll(changes.keySet());
            reviews.remove(id);
            confirmations.remove(id);
            return reread(args, dependencies);
        }

        var supplied = Values.text(args, "confirm", "");
        if (!changes.isEmpty()) {
            if (!presenting && prior != null && prior.revision() == revision
                    && prior.token().equals(supplied) && changes.equals(prior.changes())) {
                confirmations.remove(id);
                reviews.remove(id);
                revisions.put(id, new Object());
                BuildAction.rebase(actions, changes);
            } else {
                var conflict = reread(args, changes.keySet());
                if (!presenting) {
                    var challenge = new Confirmation(revision, UUID.randomUUID().toString(), changes);
                    confirmations.put(id, challenge);
                    conflict.addProperty("confirm", challenge.token());
                }

                return conflict;
            }
        } else if (!supplied.isEmpty()) {
            throw new IllegalStateException("Confirmation expired");
        }

        if ((retry != null || !presenting)
                && (!changes.isEmpty() || actions.stream().anyMatch(a -> a.plannedWrites() != a.edits().size()))) {
            occupied.clear();
            for (var action : actions) {
                action.addWrites(occupied);
            }
        }
        if (retry != null) {
            retry.checkRevision(occupied);
        }

        var report = new JsonObject();
        if (presenting) {
            BlockLinks.validate(actions);
            reviews.put(id, actions);
            for (var a : actions) {
                project(player, a);
            }

            report.addProperty("presented", true);
            return report;
        }
        // Complete the entire preflight before dispatching the first cell.
        var references = BuildAction.approveDesign(actions, level.getGameTime() + 1);
        history.approved(UUID.randomUUID(), conversation, actions);
        var recheck = new JsonArray();
        repairs.forEach((key, priorCycle) -> {
            if (priorCycle == retry || !priorCycle.conversation.equals(conversation)) {
                return;
            }
            var pending = priorCycle.pendingDesign();
            if (priorCycle.supersede(occupied)) {
                repairJobs.remove(key);
                if (pending != null && priorCycle.pendingDesign() == null) {
                    discardDesign(pending, conversation, stagedDesign(pending));
                }
                recheck.add(key.toString());
            }
        });

        if (!recheck.isEmpty()) {
            report.add("recheck", recheck);
        }
        final RepairCycle cycle;
        if (retry != null) {
            retry.start(actions, references, occupied);
            cycle = retry;
        } else {
            cycle = new RepairCycle(actions, references, occupied);
            completedChecks.remove(id);
            repairs.put(id, cycle);
        }

        reviews.remove(id);
        confirmations.remove(id);
        revisions.remove(id);
        for (var a : actions) {
            a.onVerified(change -> cycle.record(a, change, level));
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
                window.describe(player, part, areas);
            }

            return;
        }
        window.remove(action);
        for (int i = 0; i < action.edits().size() || i == 0;) {
            var page = ActionReport.projection(action, i);
            page.addProperty("agent", action.agent());
            ServerPlayNetworking.send(player, new AtelierPackets.Display(page.toString()));
            if (action.edits().isEmpty()) {
                break;
            }

            i = page.get("nextOffset").getAsInt();
        }
    }

    private record PendingPlan(UUID request, JsonObject arguments, String agent, String label, int pace, int interval,
            UUID design, boolean preview, CompletableFuture<JsonObject> receipt, SiteMarks.Inspection inspection,
            ServerPlayer player, SelectionAccess access,
            BiFunction<BooleanSupplier, SiteMarks.Inspection, CompletableFuture<BuildPlan>> make) {
    }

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
        this.peers = peers;
        level = WorkOrigin.level(player);
        owner = player.getUUID();
        book = ProjectBook.get(level, owner);
        book.migrateProtections(level, player);
        scope = new SiteMarks.Scope(owner, book.actionNamespace());
        history = new BuildHistory(owner, storage);
        marks = SiteMarks.get(level);
        marks.restoreProtections(owner, book.protectionAreas(owner));
        marks.restoreReviews(level, owner, book.reviewAreas(owner));
        displayName = player.getScoreboardName();
    }

    // Mutated only on the server thread. A task replaces its entire claim atomically.
    private record Claim(String conversation, Map<Integer, BlockBox> areas) {
    }

    void clearClaims() {
        entities.cancel("");
        annotations.cancel("");
        claims.clear();
        changePages.clear();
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
                stop(action, "Player restricted access to this selection", RewindInterruption.ACCESS);
            }
        }
    }

    private void checkClaims(String conversation, SectionCells positions) {
        for (var site : peers.values()) {
            for (var claim : site.claims.values()) {
                if (site == this && claim.conversation.equals(conversation)) {
                    continue;
                }

                for (var box : claim.areas.values()) {
                    if (positions.overlaps(box)) {
                        throw new IllegalStateException("Another conversation has reserved this selection");
                    }
                }
            }
        }
    }

    private void available(String conversation, BlockBox area) {
        access().checkRead(area);
        checkOccupancy(conversation, area);
    }

    private void checkOccupancy(String conversation, BlockBox area) {
        var bounds = area.aabb();
        for (var site : peers.values()) {
            for (var claim : site.claims.values()) {
                if ((site != this || !claim.conversation.equals(conversation))
                        && claim.areas.values().stream().anyMatch(box -> box.aabb().intersects(bounds))) {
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

    private static List<BlockBox> outside(BlockBox area, BlockBox retained) {
        if (retained == null || !retained.aabb().intersects(area.aabb())) {
            return List.of(area);
        }
        if (retained.contains(area.min()) && retained.contains(area.max())) {
            return List.of();
        }

        var result = new ArrayList<BlockBox>(6);
        for (var axis : Direction.Axis.values()) {
            int low = coordinate(area.min(), axis);
            int high = coordinate(area.max(), axis);
            int from = Math.max(low, coordinate(retained.min(), axis));
            int to = Math.min(high, coordinate(retained.max(), axis));
            if (low < from) {
                result.add(axisSlice(area, axis, low, from - 1));
            }
            if (to < high) {
                result.add(axisSlice(area, axis, to + 1, high));
            }
            area = axisSlice(area, axis, from, to);
        }
        return result;
    }

    private static int coordinate(BlockPos pos, Direction.Axis axis) {
        return axis.choose(pos.getX(), pos.getY(), pos.getZ());
    }

    private static BlockBox axisSlice(BlockBox box, Direction.Axis axis, int low, int high) {
        var min = box.min();
        var max = box.max();
        return switch (axis) {
            case X -> BlockBox.of(new BlockPos(low, min.getY(), min.getZ()),
                    new BlockPos(high, max.getY(), max.getZ()));
            case Y -> BlockBox.of(new BlockPos(min.getX(), low, min.getZ()),
                    new BlockPos(max.getX(), high, max.getZ()));
            case Z -> BlockBox.of(new BlockPos(min.getX(), min.getY(), low),
                    new BlockPos(max.getX(), max.getY(), high));
        };
    }

    JsonObject claimSelection(ServerPlayer player, JsonObject args) {
        UUID task = Values.id(args, "task");
        String conversation = Values.id(args, "conversation").toString();
        var claim = claims.get(task);
        if (claim != null && !conversation.equals(claim.conversation)) {
            throw new IllegalArgumentException("This claim belongs to a different conversation");
        }

        var regions = args.getAsJsonArray("regions");
        if (regions.isEmpty()) {
            if (claims.remove(task) != null) {
                entities.cancel(conversation);
                annotations.cancel(conversation);
                stopUncovered(conversation);
            }
            return new JsonObject();
        }
        requireRead(player);
        if (regions.size() > 128) {
            throw new IllegalArgumentException("Claim at most 128 selections. Remove unused selections first.");
        }
        if (claim == null && claims.size() >= 128) {
            throw new IllegalStateException("Release an existing claim before opening another.");
        }

        var next = new HashMap<Integer, BlockBox>();
        var rules = access();
        for (var entry : regions) {
            var region = entry.getAsJsonObject();
            var area = Values.box(region);
            int id = Values.integer(region, "id", 0, 1, Integer.MAX_VALUE);
            var old = claim == null ? null : claim.areas.get(id);
            rules.checkRead(area);
            for (var added : outside(area, old)) {
                checkOccupancy(conversation, added);
            }
            if (old != null) {
                for (var removed : outside(old, area)) {
                    for (var action : history.pending()) {
                        if (!action.finished() && action.conversation().equals(conversation)
                                && action.reserves(removed)) {
                            throw new IllegalStateException(
                                    "The new boundary cuts through queued edits. Revise those edits first.");
                        }
                    }
                }
            }

            if (next.put(id, area) != null) {
                throw new IllegalArgumentException("Duplicate selection id");
            }
        }
        if (claim != null && !claim.areas.equals(next)) {
            entities.cancel(conversation);
            annotations.cancel(conversation);
        }
        claims.put(task, new Claim(conversation, next));
        if (claim != null && !next.keySet().containsAll(claim.areas.keySet())) {
            stopUncovered(conversation);
        }
        return new JsonObject();
    }

    private static final Direction[] UPDATE_NEIGHBORS = Direction.values();
    private static final int MAX_OUTSIDE_NOTICES = 8;
    private final Set<SelectionUpdate> updates = new HashSet<>();

    CompletableFuture<JsonObject> updateSelection(ServerPlayer player, JsonObject args) {
        requireBuild(player);
        var task = Values.id(args, "task");
        var conversation = Values.id(args, "conversation").toString();
        var claim = claims.get(task);
        if (claim == null || !claim.conversation.equals(conversation)) {
            throw new SelectionAccess.MissingPermission("A writable claim from this task is required");
        }
        var area = ToolArguments.updateArea(args);
        WorldSurvey.checkRegion(player, area);
        var update = new SelectionUpdate(player, args, task, claim, area);
        updates.add(update);
        update.result = slices.run(() -> CompletableFuture.completedFuture(update.advance()), update::finish);
        return update.result.whenComplete((value, failure) -> {
            updates.remove(update);
            update.inspection.close();
        });
    }

    private final class SelectionUpdate {
        private final ServerPlayer player;
        private final JsonObject args;
        private final UUID task;
        private final Claim claim;
        private final BlockBox area;
        private final SelectionAccess rules = access();
        private final SiteMarks.Inspection inspection = marks.new Inspection();
        private final BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        private final BlockPos.MutableBlockPos sample = new BlockPos.MutableBlockPos();
        private final List<BlockBox> claimed;
        private final Set<BlockPos> outsideChanges = new LinkedHashSet<>();
        private final LevelChunk[] neighborChunks = new LevelChunk[UPDATE_NEIGHBORS.length];
        private final BlockState[] neighborStates = new BlockState[UPDATE_NEIGHBORS.length];
        private SectionCells stale;
        private CompletableFuture<JsonObject> result;
        private JsonObject answer;
        private boolean applying;
        private int notified;

        SelectionUpdate(ServerPlayer player, JsonObject args, UUID task, Claim claim, BlockBox area) {
            this.player = player;
            this.args = args;
            this.task = task;
            this.claim = claim;
            this.area = area;
            this.claimed = List.copyOf(claim.areas.values());
            cursor.set(area.min());
            inspection.requireSameChunks();
        }

        boolean advance() {
            requireBuild(player);
            checkAccess();
            available(claim.conversation, area);
            var bounds = area.aabb();
            if (rules.readOnly().stream().anyMatch(box -> box.aabb().intersects(bounds))) {
                throw new SelectionAccess.MissingPermission("The update area is read-only");
            }
            if (book.protections().values().stream().anyMatch(box -> box.aabb().intersects(bounds))) {
                throw new IllegalArgumentException("The update area intersects a project protection");
            }
            if (inspection.sourceChanged()) {
                var changed = inspection.takeChanges();
                if (inspection.sourceChanged()) {
                    throw new IllegalStateException("A source chunk changed during the update");
                }
                if (applying) {
                    changed.removeIf(this::alreadyVisited);
                }
                if (!changed.isEmpty()) {
                    answer = rereadVisible(args, changed);
                    if (notified != 0) {
                        answer.addProperty("error",
                                "World changed during the update. Read the affected positions again.");
                    }
                    return false;
                }
            }

            int prior = notified;
            for (int i = 0; i < 4096 && notified - prior < 64 && !result.isDone(); i++) {
                if (!covers(claimed, cursor)) {
                    throw new SelectionAccess.MissingPermission("Missing writable claim at " + cursor.toShortString());
                }
                if (!NativeBatch.mayEdit(player, cursor)) {
                    throw new IllegalStateException("Construction is not allowed at " + cursor.toShortString());
                }
                var chunk = level.getChunkSource().getChunkNow(cursor.getX() >> 4, cursor.getZ() >> 4);
                if (chunk == null) {
                    throw new IllegalStateException("No loaded data at " + cursor.toShortString()
                            + ". Survey the area first.");
                }

                if (applying) {
                    if (!chunk.getBlockState(cursor).isAir()) {
                        notifyTarget();
                        notified++;
                        checkAccess();
                    }
                } else {
                    if (marks.stale(scope, claim.conversation, cursor)) {
                        if (stale == null) {
                            stale = new SectionCells();
                        }
                        stale.add(cursor);
                    }
                    inspection.source(chunk, cursor, ObservedBlock.Fields.BLOCK);
                }

                if (!nextCell()) {
                    if (applying) {
                        return false;
                    }
                    if (stale != null) {
                        answer = rereadVisible(args, stale);
                        return false;
                    }

                    cursor.set(area.min());
                    applying = true;
                    return true;
                }
            }

            if (applying) {
                // Synchronous propagation in this slice is part of the requested update, not an external edit.
                inspection.changed.clear();
            }
            return !result.isDone();
        }

        private void checkAccess() {
            if (claims.get(task) != claim || !rules.equals(access())) {
                throw new IllegalStateException("Claim or selection access changed during the update");
            }
        }

        private boolean alreadyVisited(BlockPos pos) {
            int order = Integer.compare(pos.getZ(), cursor.getZ());
            if (order == 0) {
                order = Integer.compare(pos.getY(), cursor.getY());
                if (order == 0) {
                    order = Integer.compare(pos.getX(), cursor.getX());
                }
            }
            return order < 0;
        }

        private boolean nextCell() {
            var min = area.min();
            var max = area.max();
            int x = cursor.getX();
            int y = cursor.getY();
            int z = cursor.getZ();
            if (x < max.getX()) {
                cursor.set(x + 1, y, z);
            } else if (y < max.getY()) {
                cursor.set(min.getX(), y + 1, z);
            } else if (z < max.getZ()) {
                cursor.set(min.getX(), min.getY(), z + 1);
            } else {
                return false;
            }
            return true;
        }

        private void notifyTarget() {
            var min = area.min();
            var max = area.max();
            boolean interior = cursor.getX() > min.getX() && cursor.getX() < max.getX()
                    && cursor.getY() > min.getY() && cursor.getY() < max.getY()
                    && cursor.getZ() > min.getZ() && cursor.getZ() < max.getZ();
            if (interior || outsideChanges.size() >= MAX_OUTSIDE_NOTICES) {
                var target = cursor.immutable();
                level.neighborChanged(target, Blocks.AIR, target);
                return;
            }

            for (int i = 0; i < UPDATE_NEIGHBORS.length; i++) {
                var pos = sampleNeighbor(UPDATE_NEIGHBORS[i]);
                var chunk = area.contains(pos) || outsideChanges.contains(pos)
                        ? null
                        : WorldSurvey.readableLoadedChunk(level, rules, pos);
                neighborChunks[i] = chunk;
                neighborStates[i] = chunk == null ? null : chunk.getBlockState(pos);
            }
            // Sample only synchronous, visible state changes across this call; vanilla propagation is unrestricted.
            var target = cursor.immutable();
            level.neighborChanged(target, Blocks.AIR, target);
            var current = access();
            for (int i = 0; i < UPDATE_NEIGHBORS.length && outsideChanges.size() < MAX_OUTSIDE_NOTICES; i++) {
                var chunk = neighborChunks[i];
                if (chunk == null) {
                    continue;
                }
                var pos = sampleNeighbor(UPDATE_NEIGHBORS[i]);
                if (WorldSurvey.readableLoadedChunk(level, current, pos) == chunk
                        && chunk.getBlockState(pos) != neighborStates[i]) {
                    outsideChanges.add(pos.immutable());
                }
            }
        }

        private BlockPos sampleNeighbor(Direction direction) {
            return sample.set(cursor.getX() + direction.getStepX(), cursor.getY() + direction.getStepY(),
                    cursor.getZ() + direction.getStepZ());
        }

        JsonObject finish() {
            if (answer == null) {
                answer = new JsonObject();
                answer.addProperty("verify",
                        "Survey again after game ticks. Game updates can propagate outside the area.");
            }
            if (applying) {
                answer.addProperty("notified", notified);
            }
            if (!outsideChanges.isEmpty() && WorldSurvey.canRead(player)) {
                var visible = new JsonArray();
                var current = access();
                for (var pos : outsideChanges) {
                    if (!current.hiddenCell(pos)) {
                        visible.add(Values.point(pos));
                    }
                }
                if (!visible.isEmpty()) {
                    answer.add("outsideChanges", visible);
                }
            }
            return answer;
        }
    }

    private SelectionAccess access() {
        return SelectionAccess.current(level, owner);
    }

    void restrict(SelectionAccess rules) {
        entities.cancel("");
        annotations.cancel("");
        repairs.forEach((id, cycle) -> redactRepair(id, cycle, rules));
        // Stopping also invalidates the guard of an already queued native batch.
        for (var action : List.copyOf(history.pending())) {
            if (action.finished()) {
                continue;
            }
            if (rules.privateAction(action) ||
                    action.phase() != BuildAction.Phase.PREVIEW && rules.restricted(action)) {
                stop(action, "Player restricted access to this selection", RewindInterruption.ACCESS);
            }
        }
    }

    private void redactRepair(UUID id, RepairCycle cycle, SelectionAccess rules) {
        var design = cycle.pendingDesign();
        var redacted = cycle.redact(rules);
        if (redacted.isEmpty()) {
            return;
        }

        var player = level.getServer().getPlayerList().getPlayer(owner);
        if (player != null && WorkOrigin.level(player) == level
                && ServerPlayNetworking.canSend(player, AtelierPackets.DISPLAY_TYPE)) {
            for (var source : redacted) {
                var notice = redactedNotice(source);
                notice.addProperty("verify", id.toString());
                notice.addProperty("interrupted", true);
                if (design != null) {
                    notice.addProperty("cancelledReview", design.toString());
                }
                ServerPlayNetworking.send(player, new AtelierPackets.Display(notice.toString()));
            }
        }

        if (design != null) {
            var staged = stagedDesign(design).stream().filter(a -> cycle.conversation.equals(a.conversation()))
                    .toList();
            discardDesign(design, cycle.conversation, staged);
        }
    }

    // The draft belongs to this worksite and revision. A client never supplies block data here.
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
        var overlay = projection(args);
        String reader = Values.text(args, "conversation", "");
        var scan = ExactSurvey.begin(player, args, overlay);
        if (scan == null) {
            return WorldSurvey.measure(player, args, (view, cells) -> marks.observe(scope, reader, view, cells),
                    overlay);
        }

        var rules = access();
        UUID design = args.has("review") ? Values.id(args, "review") : null;
        var revision = design == null ? null : revisions.get(design);
        var inspection = marks.new Inspection();
        var token = new Object();
        surveys.put(token, reader);
        BooleanSupplier cancelled = () -> !surveys.containsKey(token)
                || player.isRemoved() || WorkOrigin.level(player) != level || !WorldSurvey.canRead(player)
                || !rules.equals(access()) || !inspection.changed.isEmpty()
                || design != null && revision != revisions.get(design);
        return slices.run(() -> scan.advance(player, cancelled, inspection::surveyedState), () -> {
            if (cancelled.getAsBoolean()) {
                throw new IllegalStateException("Survey, source or permissions changed during measurement");
            }

            return scan.finish();
        }).thenCompose(result -> {
            if (result.has("error")) {
                return CompletableFuture.completedFuture(result);
            }
            return marks.observe(scope, reader, inspection, scan.observed(), slices, cancelled)
                    .thenApply(ignored -> result);
        }).whenComplete((value, failure) -> {
            surveys.remove(token);
            inspection.close();
        });
    }

    private RepairCycle repairCycle(UUID id, String conversation) {
        var cycle = repairs.get(id);
        if (cycle == null || !cycle.conversation.equals(conversation)) {
            throw new RepairFailure("repair_expired", "Approval or repair ticket expired");
        }
        return cycle;
    }

    private RepairCycle activeRepair(ServerPlayer player, JsonObject args) {
        requireRead(player);
        var id = Values.id(args, "design");
        var r = repairCycle(id, Values.required(args, "conversation"));
        if (r.last.stream().anyMatch(a -> !a.finished())) {
            throw new RepairFailure("repair_busy", "Construction or readback still active");
        }

        redactRepair(id, r, access());
        return r;
    }

    private RepairJob startRepairJob(UUID id, UUID version) {
        var job = new RepairJob(version);
        if (repairJobs.putIfAbsent(id, job) != null) {
            throw new RepairFailure("repair_busy", "Verification already pending");
        }
        return job;
    }

    private static RuntimeException verificationFailure(Throwable failure) {
        while (failure instanceof CompletionException && failure.getCause() != null) {
            failure = failure.getCause();
        }
        var message = failure.getMessage();
        if (message != null && (message.startsWith("Chunk preparation timed out")
                || message.equals("Axiom chunk queue is full") || message.equals("Verification unavailable")
                || message.equals("Observation unavailable") || message.equals("Linked observation unavailable"))) {
            return new RepairFailure("repair_unloaded", message);
        }
        if ("Verification already pending".equals(message)) {
            return new RepairFailure("repair_busy", message);
        }
        if (message != null && (message.startsWith("World changed during verification")
                || message.startsWith("Verification is stale"))) {
            return new RepairFailure("repair_changed", message);
        }
        return failure instanceof RuntimeException runtime ? runtime : new CompletionException(failure);
    }

    CompletableFuture<JsonObject> verify(ServerPlayer player, JsonObject args) {
        requireRead(player);
        var id = Values.id(args, "design");
        var conversation = Values.required(args, "conversation");
        var completed = completedChecks.get(id);
        if (completed != null && completed.conversation().equals(conversation) && completed.mask() == access()
                && completed.expires() > level.getGameTime()) {
            if (completed.result().get("accepted").getAsInt() > 0) {
                NbtTools.requireRead(player);
            }
            return CompletableFuture.completedFuture(completed.result().deepCopy());
        }

        var r = repairCycle(id, conversation);
        if (r.checking || r.last.stream().anyMatch(action -> !action.finished())) {
            var result = new JsonObject();
            result.addProperty("pending", true);
            return CompletableFuture.completedFuture(result);
        }
        redactRepair(id, r, access());
        var job = startRepairJob(id, null);
        try {
            r.begin();
        } catch (RuntimeException ex) {
            repairJobs.remove(id, job);
            throw verificationFailure(ex);
        }
        try {
            int count = r.targets.size();
            var scan = new EditScan(r.goals, player, marks).bySection(r);
            var protections = book.protections();
            var rules = access();
            BooleanSupplier stale = () -> WorkOrigin.level(player) != level || player.isRemoved()
                    || repairJobs.get(id) != job || repairs.get(id) != r || r.targets.size() != count
                    || !rules.equals(access());
            return scan.verify(slices, stale, r::referenceEvidence, action -> {
                var approval = history.approvalOf(action.id());
                return approval == null ? null : approval.id();
            }, (goal, range, view, reshaped, companions, matched, changedReference) -> r.inspect(player, goal, range,
                    view, rules, pos -> protections.values().stream().anyMatch(b -> b.contains(pos)), reshaped,
                    companions, matched, changedReference), r::changedCompanions, r::changedReferences, changed -> {
                        activeRepair(player, args);
                        if (stale.getAsBoolean() || !changed.isEmpty() || !protections.equals(book.protections())) {
                            throw new IllegalStateException("World changed during verification. Retry the check.");
                        }

                        var result = r.finish(player);
                        long now = level.getGameTime();
                        long expires = now + REPAIR_TICKET_TICKS;
                        if (r.clean()) {
                            repairs.remove(id, r);
                            r.clear();
                            result.addProperty("verifiedAtTick", now);
                            completedChecks.put(id, new CompletedCheck(conversation, rules, expires, result));
                            if (completedChecks.size() > 16) {
                                completedChecks.pollFirstEntry();
                            }
                        } else {
                            r.expires = expires;
                        }

                        return result;
                    }).handle((output, failure) -> {
                        repairJobs.remove(id, job);
                        r.checking = false;
                        if (failure != null) {
                            if (repairs.get(id) == r) {
                                r.abort();
                            } else {
                                r.clear();
                            }
                            throw verificationFailure(failure);
                        }
                        return output;
                    });
        } catch (RuntimeException ex) {
            repairJobs.remove(id, job);
            r.checking = false;
            r.abort();
            throw verificationFailure(ex);
        }
    }

    JsonObject repairReport(ServerPlayer player, String operation, JsonObject args) {
        var r = activeRepair(player, args);
        var id = Values.id(args, "design");
        if (repairJobs.containsKey(id)) {
            throw new RepairFailure("repair_busy", "Verification or repair selection already pending");
        }
        boolean points = operation.equals("repair_page") && Values.flag(args, "points", false);
        checkRepairTicket(r, args, points || operation.equals("repair_close"));
        if (operation.equals("repair_close")) {
            if (r.staged != null) {
                throw new IllegalStateException("Dismiss the staged repair first");
            }

            repairs.remove(Values.id(args, "design"), r);
            r.clear();
            return new JsonObject();
        }
        r.checkComparedContents(player);
        if (points && !r.waitingForPlayer() && r.expires <= level.getGameTime()) {
            var markers = r.page(player, Values.integer(args, "offset", 0, 0, Integer.MAX_VALUE), true, "");
            markers.addProperty("stale", true);
            return markers;
        }
        r.expires = level.getGameTime() + REPAIR_TICKET_TICKS;
        if (operation.equals("repair_select")) {
            try {
                if (Values.required(args, "decision").equals("repair_apply")) {
                    requireBuild(player);
                }
                return r.uploadDecision(args);
            } catch (IllegalStateException failure) {
                throw verificationFailure(failure);
            }
        }
        if (operation.equals("repair_extend")) {
            return r.extend();
        }

        if (operation.equals("repair_accept")) {
            return decideRepair(player, args, r, null);
        }
        if (operation.equals("repair_replan")) {
            var version = Values.id(args, "review");
            if (repairs.containsKey(version) || reviews.containsKey(version) || revisions.containsKey(version)
                    || repairs.values().stream().anyMatch(c -> version.equals(c.staged))
                    || history.pending().stream().anyMatch(a -> version.equals(a.design()))) {
                throw new IllegalArgumentException("Use a fresh design for a correction");
            }

            return decideRepair(player, args, r, version);
        }
        return r.page(player, Values.integer(args, "offset", 0, 0, Integer.MAX_VALUE),
                points, Values.text(args, "nbtCursor", ""));
    }

    JsonObject repairManifest(ServerPlayer player, JsonObject args) {
        var cycle = activeRepair(player, args);
        var version = Values.id(args, "review");
        if (cycle.matchesTicket(args)) {
            var job = repairJobs.get(Values.id(args, "design"));
            if (job != null && version.equals(job.version)) {
                throw new RepairFailure("repair_busy", "Repair staging already pending");
            }
            if (version.equals(cycle.staged) && !cycle.manifest.isEmpty()) {
                checkRepairTicket(cycle, args, false);
                cycle.checkRead(access());
                cycle.checkComparedContents(player);
                return manifestPage(player, cycle, Values.integer(args, "offset", 0, 0, Integer.MAX_VALUE));
            }
        }
        throw new RepairFailure("repair_expired", "Staged repair manifest unavailable");
    }

    private JsonObject manifestPage(ServerPlayer player, RepairCycle cycle, int offset) {
        var actions = cycle.manifest;
        if (offset >= actions.size()) {
            throw new IllegalArgumentException("Invalid repair manifest offset");
        }
        int end = offset + Math.min(64, actions.size() - offset);
        var result = offset == 0 ? manifestReceipt(player, actions.getFirst()) : new JsonObject();
        int firstPart = Math.max(offset, 1);
        var parts = new JsonArray(end - firstPart);
        for (int i = firstPart; i < end; i++) {
            parts.add(manifestReceipt(player, actions.get(i)));
        }
        result.addProperty("design", cycle.staged.toString());
        result.addProperty("manifestCount", actions.size());
        result.add("parts", parts);
        if (end < actions.size()) {
            result.addProperty("nextOffset", end);
        }
        return result;
    }

    private JsonObject manifestReceipt(ServerPlayer player, BuildAction action) {
        access().checkRead(action);
        action.checkInstruments(player);
        return receipt(action);
    }

    private static JsonObject decideRepair(ServerPlayer player, JsonObject args, RepairCycle cycle, UUID version) {
        try {
            return cycle.decide(player, args, version);
        } catch (IllegalStateException failure) {
            throw verificationFailure(failure);
        }
    }

    private void checkRepairTicket(RepairCycle cycle, JsonObject args, boolean markers) {
        if (!markers && !cycle.waitingForPlayer() && cycle.expires <= level.getGameTime()) {
            throw new RepairFailure("repair_expired", "Expired repair ticket. Verify the remaining targets again.");
        }
        try {
            cycle.authorize(args, markers);
        } catch (IllegalStateException rejected) {
            if ("Expired repair ticket".equals(rejected.getMessage())) {
                throw new RepairFailure("repair_expired", rejected.getMessage());
            }
            throw verificationFailure(rejected);
        }
    }

    // Retry only verified differences. Extra supports pass through ordinary draft
    // checks, including the original protections and the session approval mode.
    CompletableFuture<JsonObject> repair(ServerPlayer player, JsonObject args) {
        requireBuild(player);
        var r = activeRepair(player, args);
        var id = Values.id(args, "design");
        var version = Values.id(args, "review");
        if (preparingChanges(version) || !stagedDesign(version).isEmpty() || reviews.containsKey(version)) {
            throw new IllegalStateException("Use a new design for the repair");
        }
        checkRepairTicket(r, args, false);
        var job = startRepairJob(id, version);
        Runnable check = () -> {
            requireBuild(player);
            if (repairJobs.get(id) != job || activeRepair(player, args) != r || r.staged != null
                    || preparingChanges(version) || !stagedDesign(version).isEmpty() || reviews.containsKey(version)) {
                throw new IllegalStateException("Repair review changed");
            }
            r.authorize(args, false);
            r.checkComparedContents(player);
        };
        try {
            return r.select(player, args, slices).thenCompose(edits -> partitionRepair(r, edits, check))
                    .thenApply(parts -> stageRepair(player, args, r, version, parts, check))
                    .handle((report, failure) -> {
                        repairJobs.remove(id, job);
                        if (failure == null) {
                            return report;
                        }
                        if (failure.getCause() instanceof RepairCycle.Unselectable unselectable) {
                            return unselectableRepair(unselectable);
                        }
                        throw verificationFailure(failure);
                    });
        } catch (RepairCycle.Unselectable unselectable) {
            repairJobs.remove(id, job);
            return CompletableFuture.completedFuture(unselectableRepair(unselectable));
        } catch (RuntimeException failure) {
            repairJobs.remove(id, job);
            throw verificationFailure(failure);
        }
    }

    private static JsonObject unselectableRepair(RepairCycle.Unselectable failure) {
        var report = failure.report();
        report.addProperty("error", failure.getMessage());
        return report;
    }

    private static BuildAction repairGoal(RepairCycle cycle, BlockPos pos) {
        var goal = cycle.goalAt(pos);
        if (goal == null) {
            throw new IllegalStateException("Repair goal changed. Verify the remaining targets again.");
        }
        return goal;
    }

    private CompletableFuture<Map<BuildAction, List<NativeBatch.Edit>>> partitionRepair(RepairCycle cycle,
            List<NativeBatch.Edit> edits, Runnable check) {
        if (!(edits instanceof EditPages pages)) {
            check.run();
            var parts = new LinkedHashMap<BuildAction, List<NativeBatch.Edit>>();
            for (var edit : edits) {
                parts.computeIfAbsent(repairGoal(cycle, edit.pos()), goal -> new ArrayList<>()).add(edit);
            }
            return CompletableFuture.completedFuture(parts);
        }
        if (cycle.goals.size() == 1) {
            return CompletableFuture.completedFuture(Map.of(cycle.goals.getFirst(), edits));
        }

        var writers = new LinkedHashMap<BuildAction, EditPages.Writer>();
        var next = pages.pages().iterator();
        return slices.<Map<BuildAction, List<NativeBatch.Edit>>>run(() -> {
            check.run();
            var page = next.next();
            var section = new LinkedHashMap<BuildAction, List<NativeBatch.Edit>>();
            for (var edit : pages.subList(page.start(), page.start() + page.count())) {
                section.computeIfAbsent(repairGoal(cycle, edit.pos()), goal -> new ArrayList<>()).add(edit);
            }
            section.forEach((goal, part) -> writers.computeIfAbsent(goal, ignored -> new EditPages.Writer())
                    .append(part));
            return CompletableFuture.completedFuture(next.hasNext());
        }, () -> {
            check.run();
            var parts = new LinkedHashMap<BuildAction, List<NativeBatch.Edit>>();
            boolean transferred = false;
            try {
                writers.forEach((goal, writer) -> parts.put(goal, writer.finish()));
                transferred = true;
                return parts;
            } finally {
                if (!transferred) {
                    parts.values().forEach(Worksite::closePages);
                }
            }
        }).whenComplete((parts, failure) -> {
            writers.values().forEach(EditPages.Writer::close);
            pages.close();
        });
    }

    private static void closePages(List<NativeBatch.Edit> edits) {
        if (edits instanceof EditPages pages) {
            pages.close();
        }
    }

    private JsonObject stageRepair(ServerPlayer player, JsonObject args, RepairCycle cycle, UUID version,
            Map<BuildAction, List<NativeBatch.Edit>> parts, Runnable check) {
        var retries = new ArrayList<BuildAction>(parts.size());
        var protections = new SelectionAccess(List.of(), List.copyOf(book.protections().values()));
        var id = Values.id(args, "design");
        try {
            check.run();
            for (var entry : parts.entrySet()) {
                var edits = entry.getValue();
                checkConstruction(cycle.conversation, edits);
                checkAssignment(args, edits);
                if (!protections.readOnly().isEmpty() && protections.restricted(edits)) {
                    throw new IllegalStateException("Project protection");
                }

                var goal = entry.getKey();
                var retry = new BuildAction(UUID.randomUUID(), owner, goal.agent(), "Atelier", 4096, edits,
                        cycle.referenceEvidence(goal));
                retry.applyProtections(cycle.goals);
                retry.checkInstruments(player);
                retry.stageRepair(version, id);
                access().checkRead(retry);
                retries.add(retry);
            }
            BlockLinks.validate(retries);
        } catch (RuntimeException failure) {
            parts.values().forEach(Worksite::closePages);
            throw failure;
        }
        for (var retry : retries) {
            history.add(retry);
            book.accept(retry, args);
        }
        cycle.staged = version;
        cycle.expires = cycle.retireAt = Long.MAX_VALUE;
        cycle.manifest = retries;
        revisions.put(version, new Object());
        for (var retry : retries) {
            project(player, retry);
        }
        return manifestPage(player, cycle, 0);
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
        var previous = previousReceipt(player, args, request);
        if (previous != null) {
            return CompletableFuture.completedFuture(previous);
        }

        // A retried request must join the original computation before capacity is charged again.
        var existing = planning.get(request);
        if (existing != null) {
            checkOwner(args, existing.agent());
            return existing.receipt();
        }

        requireBuild(player);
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
        if (design != null) {
            checkDesignOwner(args, design, conversation, stagedDesign(design));
            checkDraftEdit(design, args);
        }
        boolean preview = design != null || Values.flag(args, "preview", false);
        int pace = BuildPlan.pace(args);
        int interval = Values.integer(args, "interval", 0, 0, 200);

        var receipt = new CompletableFuture<JsonObject>();
        var inspection = marks.new Inspection();
        var pending = new PendingPlan(request, args, agent, label, pace, interval, design, preview, receipt,
                inspection, player, access(), make);
        receipt.whenComplete((ignored, failure) -> inspection.close());
        planning.put(request, pending);
        admitPlans(1, Long.MAX_VALUE);
        return receipt;
    }

    private void checkDraftEdit(UUID design, JsonObject args) {
        if (preparing.containsKey(design)) {
            throw new IllegalStateException("Review in progress");
        }
        if (reviews.containsKey(design) && !Values.flag(args, "revisePresented", false)) {
            throw new IllegalStateException("Design is already presented");
        }
    }

    private void admitPlans(int starts, long deadline) {
        if (admittingPlans) {
            return;
        }
        admittingPlans = true;
        try {
            while (starts-- > 0 && System.nanoTime() < deadline
                    && runningPlans.size() < BuildHistory.MAX_CONCURRENT) {
                var next = planning.values().stream().filter(this::canAdmit).findFirst().orElse(null);
                if (next == null) {
                    break;
                }
                runningPlans.add(next.request());
                if (next.design() != null) {
                    runningDesigns.add(next.design());
                }
                beginPlan(next);
            }
        } finally {
            admittingPlans = false;
            queueAdmission();
        }
    }

    private boolean canAdmit(PendingPlan plan) {
        return !runningPlans.contains(plan.request()) && !runningDesigns.contains(plan.design());
    }

    private void queueAdmission() {
        if (admittingPlans || admissionQueued || runningPlans.size() >= BuildHistory.MAX_CONCURRENT
                || planning.values().stream().noneMatch(this::canAdmit)) {
            return;
        }
        admissionQueued = true;
        slices.run(() -> {
            admissionQueued = false;
            admitPlans(1, Long.MAX_VALUE);
            return CompletableFuture.completedFuture(false);
        }, () -> null);
    }

    private void beginPlan(PendingPlan pending) {
        var player = pending.player();
        var design = pending.design();
        var inspection = pending.inspection();
        try {
            requireBuild(player);
            if (design != null) {
                checkDraftEdit(design, pending.arguments());
            }
            var revision = design == null ? null : revisions.get(design);
            BooleanSupplier cancelled = () -> pending.receipt().isDone() || player.isRemoved()
                    || WorkOrigin.level(player) != level || !pending.access().equals(access())
                    || !NativeBatch.canBuild(player) || inspection.sourceChanged()
                    || design != null && revision != revisions.get(design);
            if (cancelled.getAsBoolean()) {
                throw new IllegalStateException("Permissions or availability changed before planning");
            }
            pending.make().apply(cancelled, inspection)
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
    }

    private void completePlan(PendingPlan pending, JsonObject result, Throwable failure) {
        runningPlans.remove(pending.request());
        runningDesigns.remove(pending.design());
        if (planning.remove(pending.request(), pending)) {
            releaseRevision(pending.design());
            if (failure == null) {
                pending.receipt().complete(result);
            } else {
                pending.receipt().completeExceptionally(failure);
            }
        }
        queueAdmission();
    }

    private record PlanGuard(Supplier<Decision> access, Runnable integrity) implements Runnable {
        @Override
        public void run() {
            requirePermission(access.get(), "Plan source or construction permission revoked");
            integrity.run();
        }
    }

    private CompletableFuture<JsonObject> preparePlan(ServerPlayer player, PendingPlan pending, BuildPlan plan) {
        var receipt = pending.receipt();
        var args = pending.arguments();
        var design = pending.design();
        if (receipt.isDone()) {
            throw new IllegalStateException("Cancelled before survey");
        }
        plan.bindNbtDefaults(state -> {
            if (scratch == null) {
                throw new IllegalStateException("NBT templates are unavailable");
            }
            return scratch.defaults(player, state);
        });

        var revision = design == null ? null : revisions.get(design);
        var overlay = projection(args);
        var protections = book.protections();
        var rules = access();
        var reader = Values.text(args, "conversation", "");
        boolean connect = args.has("parts") || plan.fromScratch()
                || args.has("instrument") && !plan.paintsBiome()
                        && !AxiomTool.UPDATE_BLOCKS.id().equals(Values.required(args, "instrument"));
        var regions = controlled(reader);
        var links = connect
                ? new Connections.Plan(level, pos -> rules.readableNeighbor(level, pos), overlay::find,
                        neighbors(player, args, plan, regions), pending.inspection()::stateSource)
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
        Predicate<BlockPos> companion = pos -> (mayReplace == null || mayReplace.test(pos))
                && !rules.hiddenCell(pos) && !covers(rules.readOnly(), pos) && covers(controlled(reader), pos);
        var assembled = new DraftAssembly(plan.paged(), links, marks.new Proposal(scope), regions);

        // Permissions, protections and the reviewed version can change between survey pages.
        var tools = plan.workspace() ? AxiomTool.instruments(args).tools() : Set.<AxiomTool>of();
        var guard = new PlanGuard(() -> {
            var result = NativeBatch.buildDecision(player).and(plan.importAccess().decision(player))
                    .and(plan.nbtReadDecision(player));
            for (var tool : tools) {
                result = result.and(tool.decision(player));
            }
            return result;
        }, () -> {
            requireOwner(player);
            if (plan.workspace()) {
                WorldSurvey.checkRegion(player, Values.box(args));
            }
            if (pending.inspection().sourceChanged() || assembled.proposal.changed()) {
                throw new IllegalStateException("The source or target changed between pages. Read it again.");
            }
            if (receipt.isDone() || design != null && revision != revisions.get(design)
                    || !rules.equals(access()) || !protections.equals(book.protections())) {
                throw new IllegalStateException(
                        "Plan, permissions or protections changed during preparation. Retry.");
            }
        });

        Runnable surveyGuard = () -> {
            guard.run();
            plan.checkScratchAccess();
        };
        Supplier<CompletableFuture<Boolean>> surveyPage = () -> plan.survey(player, receipt::isDone, protections)
                .thenCompose(survey -> {
                    surveyGuard.run();
                    var view = survey.withProjection(overlay);
                    var part = plan.preparePage(player, view, protections, companion);
                    var changedTargets = watch(assembled.proposal, view, reader, plan.proposedPositions(part),
                            plan.paintsBiome() ? ObservedBlock.Fields.ALL : ObservedBlock.Fields.BLOCK);
                    if (!changedTargets.isEmpty()) {
                        return CompletableFuture.completedFuture(false);
                    }
                    return plan.surveyReferences(player, receipt::isDone, part, (refView, positions) -> {
                        surveyGuard.run();
                        return watch(assembled.proposal, refView, reader, positions, ObservedBlock.Fields.ALL);
                    }).thenApply(current -> {
                        surveyGuard.run();
                        if (current) {
                            assembled.append(plan, part, mayReplace);
                        }
                        return current && plan.paged();
                    });
                });
        Supplier<CompletableFuture<Boolean>> step = () -> {
            surveyGuard.run();
            if (!plan.paged()) {
                return surveyPage.get();
            }
            if (plan.scanningGround()) {
                return plan.scanGround(player, overlay, receipt::isDone, surveyGuard);
            }
            return plan.nextPage(receipt::isDone).thenCompose(next -> {
                surveyGuard.run();
                if (!next || !plan.hasPage()) {
                    return CompletableFuture.completedFuture(next);
                }
                return surveyPage.get();
            });
        };

        Supplier<CompletableFuture<JsonObject>> finish = () -> finishPlan(player, pending, plan, assembled, overlay,
                reader, guard);
        receipt.whenComplete((ignored, failure) -> assembled.close());
        if (plan.paged()) {
            return slices.run(step, finish).thenCompose(future -> future);
        }

        return step.get().thenCompose(last -> finish.get());
    }

    private Set<BlockPos> watch(SiteMarks.Proposal proposal, WorldSurvey view, String reader,
            Collection<BlockPos> positions, int fields) {
        if (positions.isEmpty()) {
            return Set.of();
        }
        var mask = new SectionCells();
        mask.addAll(positions);
        mask.sections((id, cells) -> {
            var pos = SectionPos.of(id).relativeToBlockPos((short) cells.nextSetBit(0));
            var chunk = view.chunk(pos);
            if (chunk == null) {
                throw new IllegalStateException("No current data at " + pos.toShortString());
            }
            proposal.watch(chunk, id, cells, fields);
        });
        return marks.stale(scope, reader, mask, fields);
    }

    private CompletableFuture<JsonObject> finishPlan(ServerPlayer player, PendingPlan pending, BuildPlan plan,
            DraftAssembly assembled, DraftProjection overlay, String reader, PlanGuard guard) {
        guard.run();
        plan.checkScratchAccess();
        var changes = assembled.proposal.stale(reader);
        if (!changes.isEmpty()) {
            return CompletableFuture.completedFuture(reread(pending.arguments(), changes));
        }
        if (assembled.needsConnections()) {
            return slices.run(() -> assembled.connect(player, pending.receipt()::isDone, guard),
                    () -> finishPlan(player, pending, plan, assembled, overlay, reader, guard))
                    .thenCompose(future -> future);
        }

        var draft = assembled.finish(plan);
        plan.checkDependencies(draft);
        return plan.surveyDependencies(player, pending.receipt()::isDone, draft, (view, positions) -> {
            guard.run();
            return watch(assembled.proposal, view, reader, positions, ObservedBlock.Fields.ALL);
        }).thenCompose(current -> {
            guard.run();
            if (!current) {
                return CompletableFuture.completedFuture(reread(pending.arguments(), assembled.proposal.stale(reader)));
            }
            return installPlan(player, pending, plan, draft, assembled, overlay, reader, guard);
        });
    }

    private CompletableFuture<JsonObject> installPlan(ServerPlayer player, PendingPlan pending, BuildPlan plan,
            BuildPlan.Draft draft, DraftAssembly assembled, DraftProjection overlay, String reader, PlanGuard guard) {
        var args = pending.arguments();
        var targets = assigned(args, draft.edits());
        var nbtTargets = plan.netNbtTargets();
        boolean writesNbt = !nbtTargets.isEmpty();
        var construction = pending.preview() ? nbtTargets : targets;
        guard.run();
        if (writesNbt && (pending.design() == null || scratch == null)) {
            throw new IllegalStateException("Use a reviewed design for NBT edits");
        }
        Supplier<Decision> sourceAccess = () -> guard.access().get()
                .and(overlay.inheritedDataDecision(player, plan.inheritedDataTargets()));
        Runnable integrity = () -> {
            guard.integrity().run();
            checkClaimsCurrent(construction, assembled, reader);
            if (!pending.preview()) {
                checkExecuting(reader, targets);
            }
        };
        Runnable check = () -> {
            requirePermission(sourceAccess.get(), "Plan source or construction permission revoked");
            plan.checkScratchAccess();
            if (writesNbt) {
                scratch.requireWriteNbt(player);
            }
            integrity.run();
        };
        check.run();
        if (writesNbt) {
            checkWritableClaims(reader, nbtTargets);
        } else if (!pending.preview()) {
            checkConstruction(reader, draft.edits());
        }
        checkPlanConflicts(targets, assembled, reader);
        return samePresentedDraft(pending, draft, assembled, check).thenCompose(unchanged -> {
            check.run();
            if (unchanged) {
                var stale = assembled.proposal.stale(reader);
                return CompletableFuture.completedFuture(stale.isEmpty()
                        ? accept(player, pending, plan, draft, assembled, true)
                        : reread(args, stale));
            }
            var samples = plan.samples();
            if (samples.isEmpty()) {
                return revisePlan(player, pending, plan, draft, assembled, reader, check, targets);
            }
            assembled.proposal.allowTrialCountdown(level, reader, draft.edits(), samples);
            return scratch.validate(player, reader, samples, NbtTrial.MIN_TICKS, false, sourceAccess, integrity,
                    plan.fromScratch() ? Values.id(args, "lease") : null)
                    .thenCompose(report -> {
                        check.run();
                        var stale = assembled.proposal.stale(reader);
                        if (!stale.isEmpty()) {
                            return CompletableFuture.completedFuture(reread(args, stale));
                        }
                        plan.feedback().add("nbtTrial", report);
                        return revisePlan(player, pending, plan, draft, assembled, reader, check, targets);
                    });
        });
    }

    private CompletableFuture<JsonObject> revisePlan(ServerPlayer player, PendingPlan pending, BuildPlan plan,
            BuildPlan.Draft draft, DraftAssembly assembled, String reader, Runnable check, SectionCells targets) {
        checkPlanConflicts(targets, assembled, reader);
        var design = pending.design();
        if (design != null) {
            for (var old : stagedDesign(design)) {
                access().checkRead(old);
                assembled.revise(old);
            }
        }

        if (!assembled.preparing()) {
            return CompletableFuture.completedFuture(accept(player, pending, plan, draft, assembled, false));
        }

        return slices.run(() -> {
            check.run();
            return CompletableFuture.completedFuture(assembled.advance(draft.edits()));
        }, () -> {
            check.run();
            var stale = assembled.proposal.stale(reader);
            if (!stale.isEmpty()) {
                return reread(pending.arguments(), stale);
            }
            checkPlanConflicts(targets, assembled, reader);
            return accept(player, pending, plan, draft, assembled, false);
        });
    }

    private CompletableFuture<Boolean> samePresentedDraft(PendingPlan pending, BuildPlan.Draft draft,
            DraftAssembly assembled, Runnable check) {
        var reviewed = reviews.get(pending.design());
        if (reviewed == null) {
            return CompletableFuture.completedFuture(false);
        }
        var replaced = assembled.logicalReplacements();
        if (draft.edits().isEmpty()) {
            return CompletableFuture.completedFuture(replaced.isEmpty()
                    || reviewed.stream().noneMatch(a -> a.intersects(replaced)));
        }
        var input = draftInput(pending.arguments());
        for (var original : reviewed) {
            if (original.edits().size() != draft.edits().size() || !original.sameReferences(draft.dependencies())
                    || !input.equals(draftInput(book.parameters(original.id())))
                    || reviewed.stream().anyMatch(other -> other != original && other.intersects(replaced))) {
                continue;
            }

            var old = original.edits().iterator();
            var proposed = draft.edits().iterator();
            if (draft.edits().size() <= EditPages.THRESHOLD) {
                return CompletableFuture.completedFuture(original.edits().equals(draft.edits()));
            }
            var equal = new boolean[]{true};
            return slices.run(() -> {
                check.run();
                for (int i = 0; i < 4096 && old.hasNext(); i++) {
                    if (!old.next().equals(proposed.next())) {
                        equal[0] = false;
                        break;
                    }
                }
                return CompletableFuture.completedFuture(equal[0] && old.hasNext());
            }, () -> equal[0]);
        }
        return CompletableFuture.completedFuture(false);
    }

    private static JsonObject draftInput(JsonObject args) {
        var input = args.deepCopy();
        input.remove("request");
        input.remove("revisePresented");
        return input;
    }

    private final AnnotationWork annotations = new AnnotationWork();

    JsonObject annotations(ServerPlayer player, String tool, JsonObject args) {
        requireOwner(player);
        return annotations.handle(player, tool, args, (scope, area) -> {
            WorldSurvey.checkRegion(player, area);
            checkOccupancy(scope, area);
            var bounds = area.aabb();
            if (access().readOnly().stream().anyMatch(box -> box.aabb().intersects(bounds))
                    || book.protections().values().stream().anyMatch(box -> box.aabb().intersects(bounds))) {
                throw new SelectionAccess.MissingPermission("The shared annotation intersects a protected selection");
            }
            var areas = controlled(scope);
            if (!areas.stream().anyMatch(box -> box.contains(area.min()) && box.contains(area.max()))
                    && !ScenePlan.uncovered(area, areas).isEmpty()) {
                throw new SelectionAccess.MissingPermission("Claim the complete shared annotation area before editing");
            }
        });
    }

    private final EntityWork entities = new EntityWork();

    JsonObject entities(ServerPlayer player, String tool, JsonObject args) {
        requireOwner(player);
        return entities.handle(player, tool, args, (scope, cells) -> {
            checkWritableClaims(scope, cells);
            checkExecuting(scope, cells);
            if (book.protections().values().stream().anyMatch(cells::overlaps)) {
                throw new IllegalStateException("Entity edit intersects project protection");
            }
        });
    }

    private void checkWritableClaims(String reader, SectionCells targets) {
        var rules = access();
        var regions = controlled(reader);
        if (rules.hidden().stream().noneMatch(targets::overlaps)
                && rules.readOnly().stream().noneMatch(targets::overlaps) && targets.coveredBy(regions)) {
            return;
        }
        for (var pos : targets) {
            rules.checkRead(pos);
            if (covers(rules.readOnly(), pos)) {
                throw new SelectionAccess.MissingPermission("Target is read-only at " + pos.toShortString()
                        + ". Request writable selection access first.");
            }
            requireClaim(regions, pos);
        }
    }

    private void checkClaimsCurrent(SectionCells construction, DraftAssembly assembled, String reader) {
        // The selection mask is pinned, but claims may be dropped while validation is queued or running.
        if (!construction.isEmpty() || !assembled.indirect.isEmpty()) {
            var current = controlled(reader);
            if (!assembled.regions.equals(current)
                    && (!construction.coveredBy(current) || !assembled.indirect.coveredBy(current))) {
                throw new IllegalStateException("Writable selections changed during preparation. Retry.");
            }
        }
    }

    private void checkPlanConflicts(SectionCells targets, DraftAssembly assembled, String reader) {
        checkConflicts(reader, targets);
        if (!assembled.indirect.isEmpty()) {
            checkConflicts(reader, assembled.indirect);
        }
    }

    private JsonObject accept(ServerPlayer player, PendingPlan pending, BuildPlan plan, BuildPlan.Draft draft,
            DraftAssembly assembled, boolean unchanged) {
        var args = pending.arguments();
        var design = pending.design();
        if (design != null) {
            checkDraftEdit(design, args);
        }
        var edits = unchanged ? List.<NativeBatch.Edit>of() : draft.edits();
        var action = new BuildAction(pending.request(), owner, pending.agent(), pending.label(), pending.pace(),
                pending.interval(), edits, unchanged ? Map.of() : draft.dependencies());
        if (unchanged) {
            action.stop("No change to the presented design");
            history.add(action);
            var accepted = args.deepCopy();
            accepted.addProperty("designChanged", false);
            book.accept(action, accepted);
            var result = receipt(action);
            result.addProperty("designChanged", false);
            return result;
        }
        if (design != null) {
            action.stage(design);
        }

        action.requireImport(plan.importAccess());
        if (plan.fromScratch()) {
            action.requireScratch();
        }
        if (plan.requiresNbt()) {
            action.requireNbt(scratch::writeNbtDecision, plan.netNbtTargets());
        }
        action.requireNbtRead(plan.netNbtReadTargets());

        if (args.has("instrument")) {
            action.instruments(AxiomTool.instruments(args).tools());
        }
        action.recordPlan(draft, plan.feedback());
        assembled.inherit(action, plan.inheritedTargets(), plan.inheritedDataTargets());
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
            for (var entry : repairs.entrySet()) {
                var cycle = entry.getValue();
                if (!design.equals(cycle.staged)) {
                    continue;
                }
                if (!cycle.conversation.equals(action.conversation())) {
                    throw new IllegalStateException("Repair belongs to another conversation");
                }

                cycle.checkAddition(action, assembled.logicalReplacements());
                if (cycle.replanning()) {
                    action.stageRepair(design, entry.getKey());
                }
            }

        }

        var changed = assembled.install(history, action);
        if (design != null) {
            revisions.put(design, new Object());
            confirmations.remove(design);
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

    private void checkExecuting(String conversation, SectionCells positions) {
        checkConflicts(conversation, positions);
        for (var action : history.pending()) {
            if (!action.finished() && action.phase() != BuildAction.Phase.PREVIEW
                    && conversation.equals(action.conversation()) && action.reserves(positions)) {
                throw new IllegalStateException("An active action is editing this block. Wait for its readback.");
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

    boolean requireActionReceipt(ServerPlayer player, UUID id, String conversation) {
        requireRead(player);
        if (!history.contains(id)) {
            return book.contains(id) && inConversation(Values.text(book.previous(id), "agent", ""), conversation)
                    && book.historyReadable(id, history, access());
        }

        var action = history.get(id);
        if (!inConversation(action.agent(), conversation)) {
            return false;
        }
        access().checkRead(action);
        action.checkInstruments(player);
        return true;
    }

    private JsonObject receipt(BuildAction action) {
        var result = ActionReport.historySummary(action);
        if (action.staged()) {
            result.addProperty("design", action.design().toString());
            result.addProperty("designChanged", true);
        }

        ActionReport.addExceptions(result, action.excluded(), "excluded");
        addFeedback(result, action);
        return result;
    }

    private JsonObject previousReceipt(ServerPlayer player, JsonObject args, UUID id) {
        if (history.contains(id)) {
            var action = history.get(id);
            checkOwner(args, action);
            if (action.staged()) {
                access().checkRead(action);
                return receipt(action);
            }
            var result = historyInfo(player, args, id, null, false);
            ActionReport.addExceptions(result, action.excluded(), "excluded");
            addFeedback(result, action);
            addUnchangedDraft(args, id, result);
            return result;
        }
        if (!book.contains(id)) {
            return null;
        }

        var result = historyInfo(player, args, id, null, false);
        checkOwner(args, Values.text(book.previous(id), "agent", ""));
        addUnchangedDraft(args, id, result);
        return result;
    }

    private void addUnchangedDraft(JsonObject args, UUID id, JsonObject receipt) {
        if (args.has("review") && !Values.flag(book.parameters(id), "designChanged", true)) {
            receipt.addProperty("designChanged", false);
        }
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
        String op = Values.text(args, "op", "resume");
        if (!op.equals("projects") && !WorldSurvey.canRead(player)) {
            throw new IllegalStateException("Axiom world access is required");
        }
        if (op.equals("select") || args.has("project") || !(args.get("projectRoots") instanceof JsonArray roots)) {
            throw new IllegalArgumentException("Projects follow visible selections. Use projects and region.");
        }

        var query = switch (op) {
            case "resume", "list", "history" -> ProjectBook.Overview.parse(args);
            case "projects", "get", "put", "remove", "ack" -> null;
            default -> throw new IllegalArgumentException("Unknown project operation");
        };
        var mask = access();
        var area = query == null ? ProjectBook.projectArea(args) : query.area();
        if (area != null) {
            mask.checkRead(area);
        }
        var groups = ProjectRegions.groups(ProjectRegions.decode(roots).stream()
                .filter(root -> !mask.privateArea(root.area())).toList());
        if (op.equals("projects")) {
            return projectList(groups);
        }

        int region = args.has("region") ? Values.integer(args, "region", 0, 1, Integer.MAX_VALUE) : 0;
        var matching = groups.stream().filter(item -> region == 0 || item.has(region))
                .filter(item -> area == null || item.touches(area)).toList();
        if (matching.size() > 1 && region == 0) {
            var controlled = controlled(Values.text(args, "conversation", ""));
            if (!controlled.isEmpty()) {
                matching = matching.stream().filter(item -> controlled.stream().anyMatch(item::touches)).toList();
            }
        }

        if (matching.size() != 1) {
            if (op.equals("resume") && region == 0) {
                return projectList(groups);
            }
            throw new IllegalArgumentException(
                    "Use atelier_project projects and pass region for one visible parent touching the requested area.");
        }
        var group = matching.getFirst();
        if (query != null) {
            marks.flushReviews(scope, book);
            return projectOverview(query, mask, group, op.equals("history"), Values.text(args, "conversation", ""));
        }

        var storage = book.resolve(args, group, mask);
        var recordScope = new SiteMarks.Scope(owner, storage);
        book.checkAccess(args, mask, storage);
        boolean protection = op.equals("put") && "protect".equals(Values.text(args, "kind", ""));
        if (protection) {
            if (area == null) {
                throw new IllegalArgumentException("A protection needs an area");
            }
            // Reject ineligible requests before asking, and recheck after the player answers.
            available(Values.text(args, "conversation", ""), area);
        }
        var confirmation = book.protectionDecision(storage, args, op);
        if (confirmation != null) {
            return confirmation;
        }

        if (op.equals("ack")) {
            var result = book.command(args, op, storage);
            String key = Values.required(result, "kind") + "/" + Values.required(result, "name");
            marks.ackReview(new SiteMarks.ReviewKey(recordScope, key));
            return result;
        }

        marks.flushReviews(scope, book);
        var result = book.command(args, op, storage);
        if (op.equals("put") || op.equals("remove")) {
            String kind = protection ? "protect" : Values.required(result, "kind");
            String name = Values.required(result, "name");
            if (kind.equals("protect")) {
                marks.protection(recordScope, name, protection ? area : null);
                SelectionAccess.refresh(level);
                if (protection) {
                    for (var action : List.copyOf(history.pending())) {
                        if (action.bounds() != null && action.bounds().aabb().intersects(area.aabb())
                                && action.targetsFrom(action.processed()).overlaps(area)) {
                            stop(action, "A new protection overlaps this action", RewindInterruption.PROTECTION);
                        }
                    }
                }
                return result;
            }

            var reviewArea = op.equals("put") ? ProjectBook.ReviewArea.of(result) : null;
            var reviewKey = new SiteMarks.ReviewKey(recordScope, kind + "/" + name);
            boolean watching = marks.watchReview(level, reviewKey, reviewArea);
            if (kind.equals("task")) {
                marks.task(recordScope, name, watching && reviewArea != null ? reviewArea.bounds() : null);
            }

            if (!watching) {
                result.addProperty("reviewUnavailable", "area exceeds the world coordinate limits");
            }
        }
        return result;
    }

    private JsonObject projectOverview(ProjectBook.Overview query, SelectionAccess mask, ProjectRegions.Group group,
            boolean log, String conversation) {
        var result = book.overview(query, history, mask, group, log, conversation);
        if (log || query.offset() > 0) {
            return result;
        }

        var sample = new ArrayList<BlockPos>();
        int count = marks.visitChanges(scope, query.area(), pos -> {
            if (!group.contains(pos) || mask.hiddenCell(pos)) {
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
            if (query.resume()) {
                var states = new JsonArray();
                for (var pos : sample) {
                    states.add(currentState(pos));
                }

                result.add("changedStates", states);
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
        if (operation.equals("details")) {
            requireRead(player);
            UUID id = Values.id(args, "action");
            if (!history.recoverable(id) && book.undo().entryState(id) == ProjectUndo.EntryState.AVAILABLE) {
                return archivedChanges(player, args, id);
            }
        }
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
                checkOwner(args, Values.text(book.previous(id), "agent", ""));
            }
        }
        return loadHistory(player, book.undo().inverse(args)).thenApply(ignored -> action(player, args));
    }

    private CompletableFuture<JsonObject> archivedChanges(ServerPlayer player, JsonObject args, UUID id) {
        var mask = access();
        String conversation = Values.text(args, "conversation", "");
        if (!book.historyReadable(id, history, mask)) {
            throw new IllegalArgumentException("Action unavailable");
        }

        var token = new Object();
        var storage = new HistoryStorage();
        var snapshot = new BuildHistory(owner, storage);
        readingHistory.put(token, conversation);
        BooleanSupplier cancelled = () -> !readingHistory.containsKey(token) || !mask.equals(access())
                || player.isRemoved() || WorkOrigin.level(player) != level || !WorldSurvey.canRead(player);
        return book.undo().readAction(level, owner, snapshot, id, slices, cancelled).thenApply(ignored -> {
            if (cancelled.getAsBoolean() || !book.undo().enabled()) {
                throw new IllegalStateException("History request cancelled");
            }
            var loaded = !history.recoverable(id) && snapshot.recoverable(id) ? snapshot.original(id) : null;
            return historyInfo(player, args, id, loaded, true);
        }).whenComplete((ignored, failure) -> {
            readingHistory.remove(token);
            storage.close();
        });
    }

    private JsonObject historyInfo(ServerPlayer player, JsonObject args, UUID id, BuildAction snapshot,
            boolean details) {
        String conversation = Values.text(args, "conversation", "");
        var live = history.contains(id) ? history.get(id) : null;
        if (live != null && !live.finished()) {
            checkOwner(args, live);
        }
        var result = details
                ? book.historyDetails(id, history, snapshot, access(),
                        Values.integer(args, "offset", 0, 0, Integer.MAX_VALUE),
                        Values.integer(args, "limit", 32, 1, 128),
                        (before, after) -> NbtTools.canReadChanges(player, before, after), conversation)
                : book.historySummary(id, history, access(), conversation);
        if (result == null) {
            throw new IllegalArgumentException("Action unavailable");
        }
        if (live != null) {
            live.checkSupport(player, result);
            if (conversation.equals(live.conversation())) {
                addRewindOutcome(player, live, result);
                addAbandoned(result, readableAbandoned(history.abandonedActions(live)));
                if (details && Values.integer(args, "offset", 0, 0, Integer.MAX_VALUE) == 0) {
                    addFeedback(result, live);
                }
            }
        }
        return result;
    }

    private JsonObject readableActions(JsonObject args) {
        var requested = args.getAsJsonArray("actions");
        if (requested == null || requested.size() > 128) {
            throw new IllegalArgumentException("Expected one page of action ids");
        }

        var readable = new JsonArray();
        String conversation = Values.text(args, "conversation", "");
        for (var item : requested) {
            var id = UUID.fromString(item.getAsString());
            if (history.contains(id)) {
                var live = history.get(id);
                if (!live.finished() && !live.conversation().equals(conversation)) {
                    continue;
                }
            }
            if (book.historyReadable(id, history, access())) {
                readable.add(id.toString());
            }
        }

        var result = new JsonObject();
        result.add("actions", readable);
        return result;
    }

    JsonObject action(ServerPlayer player, JsonObject args) {
        String operation = Values.text(args, "op", args.has("action") ? "status" : "list");
        if (operation.equals("stop") && !args.has("action")) {
            return stop(stopReason(args), Values.text(args, "conversation", ""),
                    Values.text(args, "keepDesign", ""));
        }

        if (!operation.equals("stop")) {
            requireRead(player);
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
            for (var action : actions.subList(Math.max(0, end - limit), end)) {
                var summary = book.historySummary(action.id(), history, access(), scope);
                if (summary != null) {
                    recent.add(summary);
                }
            }
            result.add("actions", recent);
            result.addProperty("total", actions.size());
            result.addProperty("planning", planning.values().stream().filter(p -> mine.test(p.agent())).count());
            return result;
        }

        if (operation.equals("undo") || operation.equals("redo")) {
            return inverse(player, args, operation.equals("redo"));
        }
        UUID id = Values.id(args, "action");
        if (operation.equals("stop") || operation.equals("status")) {
            var pending = planning.get(id);
            if (pending != null) {
                checkOwner(args, pending.agent());
                if (operation.equals("stop")) {
                    return stopPlan(pending, stopReason(args));
                }

                var result = new JsonObject();
                result.addProperty("action", id.toString());
                result.addProperty("phase", "queued");
                result.addProperty("planning", true);
                result.addProperty("planned", 0);
                result.addProperty("processed", 0);
                result.addProperty("changed", 0);
                result.addProperty("unconfirmed", 0);
                result.addProperty("skipped", 0);
                return result;
            }
        }
        if (operation.equals("status") || operation.equals("details")) {
            return historyInfo(player, args, id, null, operation.equals("details"));
        }
        if (history.contains(id)) {
            var action = history.get(id);
            checkOwner(args, action);
            access().checkRead(action);
        } else {
            book.checkRead(id, access());
            checkOwner(args, Values.text(book.previous(id), "agent", ""));
            if (!operation.equals("parameters")) {
                throw new IllegalStateException("Only the saved receipt remains. Survey the site before continuing.");
            }
        }
        if (operation.equals("parameters")) {
            var input = book.parameters(id, access());
            if (!Structures.canReadContents(player) && (input.has("nbt") || Values.flag(input, "contents", false)
                    || "patch".equals(Values.text(input, "op", ""))
                    || input.get("parts") instanceof JsonArray parts
                            && parts.asList().stream()
                                    .anyMatch(part -> part instanceof JsonObject row && row.has("nbt")))) {
                throw new IllegalArgumentException("Content access required for these parameters");
            }
            return input;
        }

        var action = history.get(id);
        switch (operation) {
            case "stop" -> stop(action, stopReason(args));
            case "start" -> {
                requireBuild(player);
                action.checkInstruments(player);
                if (action.phase() == BuildAction.Phase.PREVIEW) {
                    checkExecuting(action.conversation(), assigned(args, action.edits()));
                    checkConstruction(action.conversation(), action.edits());
                }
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
        return ActionReport.historySummary(action);
    }

    private JsonObject inverse(ServerPlayer player, JsonObject args, boolean redo) {
        var request = requestId(args);
        var previous = previousReceipt(player, args, request);
        if (previous != null) {
            return previous;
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
        if (!history.recoverable(original) && book.contains(original)) {
            checkOwner(args, Values.text(book.previous(original), "agent", ""));
            throw new IllegalStateException(
                    "No recoverable history for this action. Survey the site before continuing.");
        }
        if (history.recoverable(original)) {
            checkOwner(args, history.original(original));
        }
        var writes = new SectionCells();
        var action = history.inverse(request, original, redo, area, Values.text(args, "agent", "MCP"), protections,
                edits -> {
                    var assigned = assigned(args, edits);
                    checkExecuting(group, assigned);
                    access().checkWrite(edits);
                    assigned.sections(writes::add);
                }, target -> {
                    checkOwner(args, target);
                    if (redo) {
                        target.checkInstruments(player);
                    } else {
                        target.checkReverse(player);
                    }
                });
        var parameters = args.deepCopy();
        parameters.addProperty("action", original.toString());
        var checked = new int[1];
        action.guardWrites(() -> {
            var edits = action.edits();
            int processed = action.processed();
            while (checked[0] < processed) {
                writes.remove(edits.get(checked[0]++).pos());
            }
            return restoreConstraints(group, writes, null) == null;
        });
        try {
            action.start(level.getGameTime() + 1);
            book.accept(action, parameters);
        } catch (RuntimeException failure) {
            action.stop("Undo or redo receipt could not be saved");
            throw failure;
        }
        publish(action);
        return receipt(action);
    }

    private static UUID requestId(JsonObject args) {
        return args.has("request") ? Values.id(args, "request") : UUID.randomUUID();
    }

    private void requireBuild(ServerPlayer player) {
        requireOwner(player);
        var decision = NativeBatch.buildDecision(player);
        requirePermission(decision, "Construction requires world read, atelier.build and Axiom building access.");
    }

    private void requireOwner(ServerPlayer player) {
        if (player.isRemoved() || WorkOrigin.level(player) != level || !owner.equals(player.getUUID())) {
            throw new IllegalStateException("The worksite is no longer available to this player.");
        }
    }

    private static void requirePermission(Decision decision, String denied) {
        if (decision == Decision.UNAVAILABLE) {
            throw new IllegalStateException(
                    "Permissions could not be checked. Try again when the provider is available.");
        }
        if (decision == Decision.DENIED) {
            throw new IllegalStateException(denied);
        }
    }

    private final Map<UUID, CanvasTransfer> canvases = new HashMap<>();
    private final LinkedHashMap<UUID, ClosedCanvas> closedCanvases = new LinkedHashMap<>();

    private record ClosedCanvas(String conversation, CanvasTransfer.End reason, long expires) {
    }

    private void closeCanvases(Function<CanvasTransfer, CanvasTransfer.End> reason) {
        for (var iterator = canvases.values().iterator(); iterator.hasNext();) {
            var transfer = iterator.next();
            var end = reason.apply(transfer);
            if (end != null) {
                iterator.remove();
                closeCanvas(transfer, end);
            }
        }
    }

    private void drop(CanvasTransfer transfer, CanvasTransfer.End reason) {
        if (canvases.remove(transfer.id, transfer)) {
            closeCanvas(transfer, reason);
        }
    }

    private void closeCanvas(CanvasTransfer transfer, CanvasTransfer.End reason) {
        transfer.close();
        closedCanvases.put(transfer.id, new ClosedCanvas(transfer.conversation, reason, level.getGameTime() + 1200));
        if (closedCanvases.size() > 16) {
            closedCanvases.pollFirstEntry();
        }
    }

    private void failCanvas(CanvasTransfer transfer) {
        if (canvases.get(transfer.id) == transfer) {
            var reason = transfer.endReason(level.getGameTime());
            drop(transfer, reason == null ? CanvasTransfer.End.FAILED : reason);
        }
    }

    private CanvasTransfer canvas(JsonObject packet) {
        UUID id = Values.id(packet, "canvas");
        String conversation = Values.required(packet, "conversation");
        var transfer = canvases.get(id);
        if (transfer != null && transfer.conversation.equals(conversation)) {
            var reason = transfer.endReason(level.getGameTime());
            if (reason != null) {
                drop(transfer, reason);
                throw reason.failure();
            }
            return transfer;
        }

        var closed = closedCanvases.get(id);
        if (closed != null && closed.conversation().equals(conversation) && level.getGameTime() < closed.expires()) {
            throw closed.reason().failure();
        }
        throw new IllegalStateException("Unknown Axiom transfer. Read the canvas again.");
    }

    AxiomTool.Instruments canvasTools(JsonObject packet) {
        return canvas(packet).required;
    }

    CompletableFuture<JsonObject> readCanvas(ServerPlayer player, JsonObject packet) {
        CanvasTransfer transfer;
        if (packet.has("canvas")) {
            transfer = canvas(packet);
            if (Values.flag(packet, "abandon", false)) {
                drop(transfer, CanvasTransfer.End.CANCELLED);
                return CompletableFuture.completedFuture(new JsonObject());
            }
        } else {
            if (canvases.size() >= BuildHistory.MAX_CONCURRENT) {
                throw new IllegalStateException("Finish or stop the other Axiom operations first");
            }

            var rules = access();
            boolean metadataOnly = AxiomTool.find(Values.required(packet, "op")).metadataOnly(packet);
            UUID design = !metadataOnly && packet.has("review") ? Values.id(packet, "review") : null;
            var revision = design == null ? null : revisions.get(design);
            transfer = new CanvasTransfer(player, packet, metadataOnly ? Map.of() : projection(packet), marks,
                    () -> player.isRemoved() || WorkOrigin.level(player) != level
                            || !WorldSurvey.canRead(player) || !rules.equals(access())
                            || design != null && revision != revisions.get(design));
            canvases.put(transfer.id, transfer);
        }

        try {
            return transfer.read(player, packet).whenComplete((reply, failure) -> {
                if (failure != null) {
                    failCanvas(transfer);
                } else if (transfer.queryComplete() && canvases.get(transfer.id) == transfer) {
                    try {
                        transfer.finishAnalysis(marks, scope);
                        drop(transfer, CanvasTransfer.End.COMPLETE);
                    } catch (RuntimeException invalid) {
                        failCanvas(transfer);
                        throw invalid;
                    }
                }
            });
        } catch (RuntimeException failure) {
            failCanvas(transfer);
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
            drop(transfer, CanvasTransfer.End.COMPLETE);
            return submit(player, transfer.parameters,
                    (cancelled, inspection) -> transfer.verify(player, slices, cancelled, inspection));
        } catch (RuntimeException failure) {
            failCanvas(transfer);
            throw failure;
        }
    }

    final WorkSlices slices = new WorkSlices();
    private final StructureUploads uploads = new StructureUploads();
    private final BlueprintUploads blueprintUploads = new BlueprintUploads();

    JsonObject shareBlueprint(ServerPlayer player, JsonObject args) {
        requireOwner(player);
        return blueprintUploads.receive(player, args);
    }

    CompletableFuture<JsonObject> importStructure(ServerPlayer player, JsonObject args) {
        requireBuild(player);
        boolean shared = args.has("shared");
        if (shared) {
            BlueprintRequests.checkImportPage(args);
        }
        var parameters = args.deepCopy();
        var plan = uploads.receive(player, args, parameters, shared ? BlueprintRequests::importPage : null);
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

    void schedule(long nanos) {
        var server = level.getServer();
        var turn = prepareTick(ConstructionWrites.planningAllowance(server), nanos);
        if (turn != null) {
            ConstructionWrites.schedule(server, owner, turn);
        }
    }

    void tick(int allowance, long nanos) {
        var turn = prepareTick(allowance, nanos);
        if (turn != null) {
            while (turn.advance()) {
                // A standalone site still submits through the same server-wide native write meter.
            }
            turn.finish();
        }
    }

    private DispatchRound prepareTick(int allowance, long nanos) {
        var player = level.getServer().getPlayerList().getPlayer(owner);
        if (player != null && !WorkOrigin.finishDeparture(player)) {
            return null;
        }
        long end = System.nanoTime() + nanos;
        long now = level.getGameTime();
        uploads.expire(now);
        blueprintUploads.expire(now);
        entities.expire(now);
        annotations.expire(now);
        closedCanvases.values().removeIf(transfer -> now >= transfer.expires());
        completedChecks.values().removeIf(check -> now >= check.expires());
        boolean present = player != null && WorkOrigin.level(player) == level;
        if (present) {
            uploads.recheck(player);
            blueprintUploads.recheck(player);
        }
        var read = present ? WorldSurvey.readDecision(player) : Decision.DENIED;
        boolean hasConstruction = !history.pending().isEmpty() || !planning.isEmpty();
        var build = hasConstruction && read == Decision.ALLOWED ? NativeBatch.buildDecision(player) : read;
        boolean permissionsKnown = read != Decision.UNAVAILABLE && build != Decision.UNAVAILABLE;
        if (permissionsKnown) {
            closeCanvases(transfer -> transfer.endReason(now));
        }
        if (hasConstruction && build == Decision.DENIED) {
            stop("Owner left the world or lost permission", "", "", RewindInterruption.ACCESS);
        }
        if (read == Decision.UNAVAILABLE) {
            window.suspend(present ? player : null);
        } else if (read == Decision.DENIED) {
            window.withdraw(present ? player : null);
        }
        if (permissionsKnown) {
            slices.tick(end);
        }
        maintainRepairs(now, read);
        if (!claims.isEmpty() && read == Decision.DENIED) {
            clearClaims();
        }

        if (history.pending().isEmpty() && planning.isEmpty()) {
            return null;
        }
        if (build == Decision.ALLOWED) {
            admitPlans(BuildHistory.MAX_CONCURRENT, end);
        }
        if (history.pending().isEmpty()) {
            return null;
        }
        // Replaying the owner's projection only needs read access, just like projection_view.
        if (read == Decision.ALLOWED) {
            window.tick(player, access(), player.serverLevel() == level);
        }

        if (build == Decision.ALLOWED && level.getGameTime() % 10 == 0
                && (level.players().size() > 1 || !viewers.isEmpty())) {
            for (var pending : history.pending()) {
                if (publicGeometry(pending) && !pending.finished()
                        && pending.instrumentDecision(player, true, true) == Decision.ALLOWED) {
                    publishViewers(pending, null);
                }
            }
        }

        var round = new DispatchRound(player, allowance, end - System.nanoTime());
        for (var action : history.pending()) {
            if (action.phase() != BuildAction.Phase.PREVIEW) {
                round.queue.addLast(new Progress(action));
                if (round.queue.size() == BuildHistory.MAX_CONCURRENT) {
                    break;
                }
            }
        }
        return round.queue.isEmpty() ? null : round;
    }

    private record Progress(BuildAction action, BuildAction.Phase phase, int processed, int changes, int unconfirmed) {
        Progress(BuildAction action) {
            this(action, action.phase(), action.processed(), action.changes().size(), action.unconfirmed());
        }
    }

    private final class DispatchRound implements ConstructionWrites.Turn {
        private final ArrayDeque<Progress> queue = new ArrayDeque<>();
        private final ServerPlayer player;
        private int allowance;
        private long nanos;

        DispatchRound(ServerPlayer player, int allowance, long nanos) {
            this.player = player;
            this.allowance = allowance;
            this.nanos = nanos;
        }

        @Override
        public boolean advance() {
            var server = level.getServer();
            long before = System.nanoTime();
            long spent = ConstructionWrites.spent(server);
            int share = Math.ceilDiv(allowance, queue.size());
            var progress = queue.removeFirst();
            var action = progress.action();
            int sent = history.advance(action, level, player, share);
            allowance -= sent;
            if (sent > 0 && !action.finished() && action.unconfirmed() == 0) {
                queue.addLast(progress);
            } else {
                report(progress);
            }
            // Time spent in a different owner's turn or charged to the write budget isn't planning time.
            nanos -= System.nanoTime() - before - (ConstructionWrites.spent(server) - spent);
            return allowance > 0 && nanos > 0 && !queue.isEmpty();
        }

        @Override
        public void finish() {
            for (var progress : queue) {
                var action = progress.action();
                if (action.unconfirmed() != 0) {
                    // The last native callback may have exhausted this tick, but its receipt must not wait for credit.
                    history.advance(action, level, player, 0);
                }
                report(progress);
            }
        }

        private void report(Progress progress) {
            var action = progress.action();
            if (action.processed() != progress.processed() || action.phase() != progress.phase()
                    || action.unconfirmed() != progress.unconfirmed()) {
                publish(action, progress.processed(), progress.changes(), record(action, progress.changes()));
            }
        }
    }

    private void maintainRepairs(long now, Decision read) {
        if (repairs.isEmpty()) {
            repairOwnerAwayAt = Long.MAX_VALUE;
            return;
        }
        if (read == Decision.ALLOWED) {
            repairOwnerAwayAt = Long.MAX_VALUE;
        } else if (read == Decision.DENIED) {
            if (repairOwnerAwayAt == Long.MAX_VALUE) {
                repairOwnerAwayAt = now + REPAIR_TICKET_TICKS;
            } else if (now >= repairOwnerAwayAt) {
                discardRepairs();
                return;
            }
        }
        if (now % 20 == 0) {
            repairs.entrySet().removeIf(entry -> {
                var cycle = entry.getValue();
                if (now < cycle.retireAt || cycle.staged != null || repairJobs.containsKey(entry.getKey())
                        || cycle.last.stream().anyMatch(action -> !action.finished())) {
                    return false;
                }
                cycle.clear();
                return true;
            });
        }
    }

    void close() {
        try {
            stop("World closed");
        } finally {
            for (var action : history.pending()) {
                action.releaseStorage();
            }

            discardRepairs();
            retainHistory(false);
            book.undo().clearOnlinePoints();
            boundaries.clear();
            draftChecks.clear();
        }
    }

    JsonObject stop(String reason) {
        return stop(reason, "", "");
    }

    private void checkOwner(JsonObject args, BuildAction action) {
        checkOwner(args, action.agent());
    }

    private void checkOwner(JsonObject args, String agent) {
        if (!inConversation(agent, Values.text(args, "conversation", ""))) {
            throw new IllegalStateException("The action belongs to another conversation");
        }
    }

    private static boolean inConversation(String agent, String group) {
        return group.isEmpty() || agent.endsWith("@" + group);
    }

    private static String stopReason(JsonObject args) {
        return switch (Values.text(args, "stopSource", "model")) {
            case "player" -> "Stopped by player";
            case "connection" -> "Connection closed";
            case "access" -> "Player restricted access to this selection";
            default -> "Stopped by model";
        };
    }

    private JsonObject stop(String reason, String group, String keepDesign) {
        return stop(reason, group, keepDesign, RewindInterruption.STOPPED);
    }

    private JsonObject stop(String reason, String group, String keepDesign, RewindInterruption interruption) {
        entities.cancel(group);
        annotations.cancel(group);
        uploads.stop(group);
        blueprintUploads.stop(group);
        closeCanvases(transfer -> group.isEmpty() || group.equals(transfer.conversation)
                ? CanvasTransfer.End.CANCELLED
                : null);
        readingHistory.values().removeIf(name -> group.isEmpty() || name.equals(group));
        surveys.values().removeIf(name -> group.isEmpty() || name.equals(group));
        for (var update : List.copyOf(updates)) {
            if (group.isEmpty() || group.equals(update.claim.conversation)) {
                update.result.completeExceptionally(new IllegalStateException(reason));
            }
        }
        changePages.keySet().removeIf(reader -> group.isEmpty() || reader.conversation().equals(group));
        var result = new JsonObject();
        var affected = new JsonArray();
        Predicate<String> matches = agent -> group.isEmpty() || agent.endsWith("@" + group);
        if (group.isEmpty()) {
            loadingRewinds.clear();
            draftChecks.clear();
        } else {
            loadingRewinds.remove(group);
            draftChecks.keySet().removeIf(marker -> group.equals(boundaries.get(marker).conversation()));
        }

        preparing.values().removeIf(p -> group.isEmpty() || p.conversation.toString().equals(group));
        repairJobs.keySet().removeIf(id -> {
            var cycle = repairs.get(id);
            return cycle == null || group.isEmpty() || group.equals(cycle.conversation);
        });
        var cancelled = new HashMap<>(planning);
        cancelled.values().removeIf(p -> !matches.test(p.agent()));
        for (var cycle : repairs.values()) {
            if (group.isEmpty() || cycle.conversation.equals(group)) {
                cycle.cancelPending(keepDesign, level.getGameTime() + REPAIR_TICKET_TICKS);
            }
        }
        for (var action : List.copyOf(history.pending())) {
            if (action.finished() || !matches.test(action.agent())
                    || action.staged() && action.design().toString().equals(keepDesign)) {
                continue;
            }

            stop(action, reason, interruption);
            if (!access().privateAction(action)) {
                affected.add(ActionReport.historySummary(action));
            }
        }

        for (var pending : cancelled.values()) {
            affected.add(stopPlan(pending, reason));
        }
        result.addProperty("scope", group.isEmpty() ? "worksite" : "conversation");
        result.addProperty("cancelledPlans", cancelled.size());
        result.add("actions", affected);
        return result;
    }

    private JsonObject stopPlan(PendingPlan pending, String reason) {
        var action = new BuildAction(pending.request(), owner, pending.agent(), pending.label(), 1, List.of(),
                Map.of());
        action.stop(reason);
        // Save the terminal receipt before notifying callers in case they missed the original reply.
        book.accept(action, pending.arguments());
        planning.remove(pending.request(), pending);
        releaseRevision(pending.design());
        var receipt = ActionReport.summary(action);
        pending.receipt().complete(receipt);
        return receipt;
    }

    private void stop(BuildAction action, String reason) {
        stop(action, reason, RewindInterruption.STOPPED);
    }

    private void stop(BuildAction action, String reason, RewindInterruption interruption) {
        if (action.finished() || action.phase() == BuildAction.Phase.STOPPING) {
            return;
        }
        if (action.staged()) {
            preparing.remove(action.design());
            reviews.remove(action.design());
            confirmations.remove(action.design());
            var repair = repairs.get(action.repair());
            if (repair != null && action.design().equals(repair.staged)) {
                repair.manifest = List.of();
                if (history.pending().stream().noneMatch(other -> other != action && !other.finished()
                        && other.staged() && action.design().equals(other.design())
                        && action.repair().equals(other.repair()))) {
                    repair.cancelPending("", level.getGameTime() + REPAIR_TICKET_TICKS);
                }
            }
        }

        int previous = action.changes().size();
        int processed = action.processed();
        action.stop(reason, interruption);
        if (action.staged()) {
            revisions.computeIfPresent(action.design(), (key, prior) -> new Object());
            releaseRevision(action.design());
        }

        publish(action, processed, previous, record(action, previous));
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

    private List<UUID> record(BuildAction action, int previous) {
        var changes = action.changes();
        String writer = action.conversation();
        boolean persistent = previous < changes.size() && book.undo().tracking(action.id());
        for (int i = previous; i < changes.size(); i++) {
            var change = changes.get(i);
            if (change.pinned() != null && !change.pinned().isEmpty()) {
                joined.put(change.pos(), change);
            } else {
                joined.remove(change.pos());
            }

            marks.confirm(scope, writer, level, change, persistent);
        }
        book.undo().progress(history, action);
        book.progress(level, action);
        var abandoned = history.abandonedActions(action);
        if (!abandoned.isEmpty()) {
            var ids = Set.copyOf(abandoned);
            var cycles = repairs.entrySet().iterator();
            while (cycles.hasNext()) {
                var found = cycles.next();
                var cycle = found.getValue();
                var staged = cycle.pendingDesign();
                if (!cycle.conversation.equals(writer) || !cycle.abandon(ids)) {
                    continue;
                }
                repairJobs.remove(found.getKey());
                if (staged != null && cycle.pendingDesign() == null) {
                    discardDesign(staged, writer, stagedDesign(staged));
                }
                if (cycle.targets.isEmpty()) {
                    cycle.clear();
                    cycles.remove();
                }
            }
        }
        return abandoned;
    }

    private List<UUID> readableAbandoned(List<UUID> abandoned) {
        if (abandoned.isEmpty() || access().hidden().isEmpty()) {
            return abandoned;
        }
        var mask = access();
        return abandoned.stream().filter(id -> history.recoverable(id) && !mask.privateAction(history.original(id)))
                .toList();
    }

    private static void addAbandoned(JsonObject result, List<UUID> abandoned) {
        if (!abandoned.isEmpty()) {
            var sources = new JsonArray();
            abandoned.forEach(id -> sources.add(id.toString()));
            result.add("abandonedActions", sources);
        }
    }

    private static JsonObject redactedNotice(BuildAction action) {
        var notice = new JsonObject();
        notice.addProperty("personal", true);
        notice.addProperty("action", action.id().toString());
        notice.addProperty("agent", action.agent());
        notice.addProperty("phase", "stopped");
        notice.addProperty("redacted", true);
        return notice;
    }

    private void publish(BuildAction action) {
        publish(action, action.processed(), action.changes().size(), List.of());
    }

    private void publish(BuildAction action, int processed, int changes, List<UUID> abandoned) {
        if (action.staged() && !action.finished()) {
            return;
        }
        window.remove(action);
        var player = level.getServer().getPlayerList().getPlayer(owner);
        boolean personal = player != null && WorkOrigin.level(player) == level
                && ServerPlayNetworking.canSend(player, AtelierPackets.DISPLAY_TYPE);
        boolean privateAction = access().privateAction(action);
        boolean personalRead = personal && !privateAction && WorldSurvey.canRead(player);
        if (personal && !personalRead && action.finished()) {
            ServerPlayNetworking.send(player, new AtelierPackets.Display(redactedNotice(action).toString()));
        }
        if (privateAction) {
            if (viewers.containsKey(action.id())) {
                publishViewers(action, null);
            }
            return;
        }
        if (action.edits().isEmpty() && action.design() == null) {
            return;
        }

        var event = ActionReport.display(action, false);
        var samples = ActionReport.samples(action, changes);
        if (personalRead) {
            for (var pair : repairs.entrySet()) {
                if (pair.getValue().last.contains(action)) {
                    event.addProperty("verify", pair.getKey().toString());
                }
            }

            event.addProperty("personal", true);
            event.addProperty("agent", action.agent());
            addAbandoned(event, readableAbandoned(abandoned));
            if (action.processed() > processed) {
                ActionReport.outcomes(event, action, processed, changes,
                        !history.isInverse(action.id()) && !action.agent().startsWith("Player@"));
            }

            if (!samples.isEmpty()) {
                event.add("effects", samples);
            }
            AtelierPackets.Display.progress(event, packet -> ServerPlayNetworking.send(player, packet));
        }
        // Keep the opt-in public pointer of small standalone actions, including late arrivals.
        if (publicGeometry(action) && (level.players().size() > 1 || viewers.containsKey(action.id()))) {
            var shared = ActionReport.display(action, processed == 0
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
        var location = access().privateAction(action)
                ? null
                : action.edits().get(Math.min(action.processed(), action.edits().size() - 1)).pos();
        var update = event == null ? null : new AtelierPackets.Display(event.toString());
        var initial = event != null && event.has("cells") ? update : null;
        AtelierPackets.Display dismiss = null;

        for (var viewer : level.players()) {
            if (owner.equals(viewer.getUUID()) || !ServerPlayNetworking.canSend(viewer, AtelierPackets.DISPLAY_TYPE)) {
                continue;
            }
            boolean watched = known.contains(viewer);
            if (location == null || !WorldSurvey.canRead(viewer)
                    || viewer.position().distanceToSqr(location.getX(), viewer.getY(),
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
                    var preview = ActionReport.display(action, true);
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
