package me.bluefunny.atelier.server;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Predicate;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerPlayer;

import me.bluefunny.atelier.edit.BlockLinks;
import me.bluefunny.atelier.edit.BuildAction;
import me.bluefunny.atelier.edit.BuildHistory;
import me.bluefunny.atelier.edit.EditPages;
import me.bluefunny.atelier.edit.NativeBatch.Edit;
import me.bluefunny.atelier.edit.ObservedBlock;
import me.bluefunny.atelier.edit.SectionCells;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.survey.WorldSurvey;

/** One immutable approval, including its support conditions, can span many repair rounds. */
final class RepairCycle {
    private static final int GROUP = 3;
    final BuildHistory project;
    final String conversation;
    final SectionCells targets;
    List<BuildAction> goals;
    List<BuildAction> last;
    Map<BlockPos, ObservedBlock> references;
    long expires = Long.MAX_VALUE;
    private List<Edit> differences = new ArrayList<>();
    private EditPages.Writer spool;
    private long section;
    private final Set<BlockPos> blocked = new SectionCells();
    private final Map<BlockPos, Edit> linked = new HashMap<>();
    // An accepted deviation is tied to one exact observation, never to a block type or field name.
    private final Map<BlockPos, ObservedBlock> accepted = new HashMap<>();
    private final Map<BlockPos, BuildAction> corrections = new HashMap<>();
    private final SectionCells shown = new SectionCells();
    private final Map<BlockPos, NbtDifferences.Cursor> cursors = new HashMap<>();
    private Set<BlockPos> revising = Set.of();
    private int confirmed;
    private UUID ticket;
    private int rounds;
    private int limit = GROUP;
    boolean checking;
    UUID staged;

    RepairCycle(BuildHistory project, List<BuildAction> goals, Map<BlockPos, ObservedBlock> references,
            SectionCells targets) {
        this.targets = targets;
        this.project = project;
        this.conversation = goals.getFirst().conversation();
        this.goals = last = goals;
        this.references = references;
    }

    // Only a later approval in this conversation changes the final targets. Keep the original
    // actions intact for history and protection checks, even if every target was replaced.
    boolean supersede(SectionCells later) {
        if (!targets.subtract(later)) {
            return false;
        }
        accepted.keySet().removeIf(later::contains);
        corrections.keySet().removeIf(later::contains);
        if (ticket != null) {
            staged = null;
            clear();
        }

        return true;
    }

    void start(List<BuildAction> actions, Map<BlockPos, ObservedBlock> refs, SectionCells occupied) {
        occupied.sections(targets::add);
        if (!revising.isEmpty()) {
            for (var action : actions) {
                // Approval detaches linked edits from the pages into a dispatch tail.
                var pages = action.pages();
                if (pages != null) {
                    for (var pos : revising) {
                        if (pages.containsCell(pos)) {
                            corrected(pos, action);
                        }
                    }
                }
                var edits = action.edits();
                for (int i = pages == null ? 0 : pages.size(); i < edits.size(); i++) {
                    var pos = edits.get(i).pos();
                    if (revising.contains(pos)) {
                        corrected(pos, action);
                    }
                }
            }
        }

        if (actions.size() > 1 || !revising.isEmpty()) {
            var combined = new ArrayList<>(goals);
            for (var a : actions) {
                if ((replanning() || a.repair() == null) && !a.edits().isEmpty()) {
                    combined.add(a);
                }
            }

            goals = List.copyOf(combined);
        }
        references = refs;
        last = actions;
        staged = null;
        rounds++;
        expires = Long.MAX_VALUE;
        clear();
    }

    private void corrected(BlockPos pos, BuildAction action) {
        corrections.put(pos, action);
        accepted.remove(pos);
    }

    void clear() {
        if (spool != null) {
            spool.close();
            spool = null;
        }

        if (differences instanceof EditPages pages) {
            pages.close();
        }
        ticket = null;
        differences = new ArrayList<>();
        shown.clear();
        cursors.clear();
        revising = Set.of();
        confirmed = 0;
        linked.clear();
        blocked.clear();
    }

    void checkRead(SelectionAccess access) {
        if (!access.hidden().isEmpty()) {
            goals.forEach(access::checkRead);
            references.keySet().forEach(access::checkRead);
        }
    }

    void begin() {
        if (checking || staged != null) {
            throw new IllegalStateException("Verification already pending");
        }
        checking = true;
        clear();
    }

    void inspect(BuildAction goal, List<Edit> range, WorldSurvey view, SelectionAccess access,
            Predicate<BlockPos> protectedArea, Set<BlockPos> reshaped) {
        long key = SectionPos.asLong(range.getFirst().pos());
        if (section != key && (spool != null || differences.size() >= EditPages.THRESHOLD)) {
            if (spool == null) {
                spool = new EditPages.Writer();
            }

            spool.append(differences);
            differences.clear();
        }
        section = key;
        boolean changedReference = references.entrySet().stream()
                .anyMatch(e -> !e.getValue().equals(ObservedBlock.read(view.chunk(e.getKey()), e.getKey())));
        for (var e : range) {
            var pos = e.pos();
            if (!targets.contains(pos) || corrections.getOrDefault(pos, goal) != goal) {
                continue;
            }

            var chunk = view.chunk(pos);
            if (chunk == null) {
                throw new IllegalStateException("Verification unavailable");
            }
            if (!reshaped.contains(pos) && e.target().state() == chunk.getBlockState(pos)
                    && e.target().data() == null && !e.changesBiome()) {
                continue;
            }

            var current = ObservedBlock.read(chunk, pos);
            if (!reshaped.contains(pos) && e.target().matches(current.image())) {
                continue;
            }
            if (!reshaped.contains(pos) && current.equals(accepted.get(pos))) {
                confirmed++;
                continue;
            }

            accepted.remove(pos);
            var retry = new Edit(pos, current, e.target(), e.support(), e.pinned());
            if (BlockLinks.partner(retry) != null) {
                linked.put(retry.pos(), retry);
            }

            differences.add(retry);
            if (changedReference || reshaped.contains(pos) || current.image().data() != null
                    || e.target().data() != null
                    || goal.protectedAt(pos, current.image().state()) || protectedArea.test(pos)
                    || access.restricted(List.of(retry))
                    || e.support() != null && !ObservedBlock.read(view.chunk(e.support().pos()), e.support().pos())
                            .equals(e.support().observed())) {
                blocked.add(pos);
            }
        }
    }

    JsonObject finish(ServerPlayer player) {
        // Report a broken pair to the model. A partial repair is never promoted
        // to a complete structure merely because its other half was not selected.
        if (spool != null || differences.size() > EditPages.THRESHOLD) {
            if (spool == null) {
                spool = new EditPages.Writer();
            }
            spool.append(differences);
            differences = spool.finish();
            spool = null;
        }

        for (var edit : linked.values()) {
            if (!BlockLinks.complete(edit, linked)) {
                blocked.add(edit.pos());
            }
        }

        expandPairs(blocked);
        if (!differences.isEmpty()) {
            ticket = UUID.randomUUID();
        }
        return page(player, 0, false, "");
    }

    private void expandPairs(Set<BlockPos> positions) {
        if (linked.isEmpty()) {
            return;
        }
        var queue = new ArrayDeque<BlockPos>();
        for (var pos : linked.keySet()) {
            if (positions.contains(pos)) {
                queue.add(pos);
            }
        }

        while (!queue.isEmpty()) {
            BlockLinks.visit(linked.get(queue.remove()), p -> linked.containsKey(p) && !linked.get(p).onlyBiome(),
                    pos -> {
                        if (linked.containsKey(pos) && positions.add(pos)) {
                            queue.add(pos);
                        }
                    });
        }
    }

    boolean waitingForPlayer() {
        return checking || staged != null || ticket != null && rounds >= limit;
    }

    boolean clean() {
        return differences.isEmpty();
    }

    void authorize(JsonObject args) {
        if (ticket == null || !ticket.equals(Values.id(args, "ticket")) || checking) {
            throw new IllegalStateException("Expired repair ticket");
        }
    }

    JsonObject page(ServerPlayer player, int offset, boolean points, String cursor) {
        if (!cursor.isEmpty() && (points || offset == differences.size())) {
            throw new IllegalArgumentException("Expected a difference for NBT continuation");
        }
        if (offset < 0 || offset > differences.size()) {
            throw new IllegalArgumentException("Invalid difference offset");
        }

        var report = new JsonObject();
        report.addProperty("remaining", differences.size());
        report.addProperty("accepted", confirmed);
        report.addProperty("offset", offset);
        report.addProperty("blocked", blocked.size());
        report.addProperty("rounds", rounds);
        report.addProperty("roundsLeft", limit - rounds);
        if (ticket != null) {
            report.addProperty("ticket", ticket.toString());
        }

        var list = new JsonArray();
        int bytes = 0;
        int end = offset + Math.min(differences.size() - offset, points ? 2048 : 64);
        for (int i = offset; i < end; i++) {
            var edit = differences.get(i);
            if (points) {
                list.add(edit.pos().asLong());
                continue;
            }

            var item = new JsonObject();
            item.add("at", Values.point(edit.pos()));
            item.addProperty("target", BlockStateParser.serialize(edit.target().state()));
            item.addProperty("actual", BlockStateParser.serialize(edit.before().image().state()));
            if (edit.changesBiome()) {
                item.addProperty("biome", edit.target().biome().identifier().toString());
                item.addProperty("actualBiome", edit.before().image().biome().identifier().toString());
            }

            if (blocked.contains(edit.pos())) {
                item.addProperty("requiresReplan", true);
            }
            var actual = edit.before().image();
            var start = NbtDifferences.Cursor.START;
            if (i == offset && !cursor.isEmpty()) {
                start = cursors.get(edit.pos());
                if (start == null || !start.token().equals(cursor)) {
                    throw new IllegalArgumentException("Read the previous NBT page for this position first");
                }
            }

            boolean readable = NbtTools.canReadChanges(player, edit.target(), actual);
            NbtDifferences.Cursor next = null;
            if (!readable) {
                item.addProperty("nbtUnavailable", true);
            } else if (edit.target().data() != null && !edit.target().data().equals(actual.data())) {
                next = NbtDifferences.page(edit.target().data(), actual.data(), item, start);
            }

            bytes += item.toString().getBytes(StandardCharsets.UTF_8).length;
            if (i > offset && bytes > 32768) {
                end = i;
                break;
            }

            list.add(item);
            if (next != null) {
                cursors.put(edit.pos(), next);
                report.addProperty("nextNbtCursor", next.token());
                end = i;
                break;
            }

            cursors.remove(edit.pos());
            if (readable) {
                shown.add(edit.pos());
            }
        }

        report.add(points ? "points" : "differences", list);
        if (end < differences.size()) {
            report.addProperty("nextOffset", end);
        }
        return report;
    }

    JsonObject decide(ServerPlayer player, JsonObject args, UUID revision) {
        authorize(args);
        if (staged != null || revision != null && rounds >= limit) {
            throw new IllegalStateException("Wait for review or player permission");
        }
        if (Values.required(args, "reason").length() > 2048) {
            throw new IllegalArgumentException("Decision reason too long");
        }

        var points = args.getAsJsonArray("positions");
        if (points == null || points.isEmpty() || points.size() > 64) {
            throw new IllegalArgumentException("Specify 1 to 64 positions from one difference page");
        }
        var requested = new HashSet<BlockPos>();
        for (var entry : points) {
            if (!requested.add(Values.point(entry, "positions"))) {
                throw new IllegalArgumentException("Duplicate decision position");
            }
        }

        int offset = Values.integer(args, "offset", 0, 0, differences.size());
        var chosen = new HashMap<BlockPos, ObservedBlock>();
        int end = offset + Math.min(64, differences.size() - offset);
        for (int i = offset; i < end; i++) {
            var edit = differences.get(i);
            if (!requested.contains(edit.pos())) {
                continue;
            }
            if (revision == null && (!shown.contains(edit.pos()) || !NbtTools.canReadChanges(player, edit.target(),
                    edit.before().image()))) {
                throw new IllegalArgumentException("Read the full authorized evidence before accepting a difference");
            }

            chosen.put(edit.pos(), edit.before());
        }
        if (chosen.size() != requested.size()) {
            throw new IllegalArgumentException("Select only positions from the specified page");
        }

        var result = new JsonObject();
        if (revision == null) {
            accepted.putAll(chosen);
            result.addProperty("pendingVerification", chosen.size());
            // Invalidate this ticket. The same world scan used after construction must confirm each decision.
            clear();
        } else {
            revising = Set.copyOf(chosen.keySet());
            staged = revision;
            result.addProperty("replan", true);
        }

        return result;
    }

    boolean replanning() {
        return !revising.isEmpty();
    }

    void checkRevision(SectionCells occupied) {
        if (replanning() && !occupied.containsAll(revising)) {
            throw new IllegalArgumentException("The revised design must address each selected difference");
        }
    }

    JsonObject extend() {
        if (staged != null || rounds < limit) {
            throw new IllegalStateException("No active renewal request");
        }
        limit = Math.addExact(limit, GROUP);
        // A decision only authorizes additional rounds. Re-read before issuing a fresh ticket.
        ticket = null;
        var result = new JsonObject();
        result.addProperty("additional", GROUP);
        return result;
    }

    void checkAddition(BuildAction action, Set<BlockPos> replaced) {
        for (var original : goals) {
            if (original.intersects(replaced) && (revising.isEmpty()
                    || replaced.stream().anyMatch(pos -> targets.contains(pos) && !revising.contains(pos)))) {
                throw new IllegalStateException("Original targets require explicit replan positions");
            }

            for (var edit : action.edits()) {
                if (original.excluded().containsKey(edit.pos())
                        || original.protectedAt(edit.pos(), edit.before().image().state())) {
                    throw new IllegalStateException("Repair cannot override original protections");
                }
            }
        }

        action.applyProtections(goals);
    }

    CompletableFuture<List<Edit>> select(JsonObject args, WorkSlices slices) {
        authorize(args);
        if (staged != null || rounds >= limit) {
            throw new IllegalStateException("Player decision required");
        }

        var positions = new HashSet<BlockPos>();
        if (args.has("positions")) {
            for (var point : args.getAsJsonArray("positions")) {
                if (!positions.add(Values.point(point, "positions"))) {
                    throw new IllegalArgumentException("Duplicate repair position");
                }
            }

            if (positions.isEmpty()) {
                throw new IllegalArgumentException("Omit positions to repair all eligible targets");
            }
        }
        expandPairs(positions);
        boolean all = positions.isEmpty();
        if (!(differences instanceof EditPages pages)) {
            var result = choose(differences, all, positions);
            validate(positions, result.size());
            return CompletableFuture.completedFuture(result);
        }

        var output = new EditPages.Writer();
        var it = pages.pages().iterator();
        checking = true;
        return slices.<List<Edit>>run(() -> {
            if (differences != pages) {
                throw new IllegalStateException("Verification expired");
            }

            var page = it.next();
            var part = choose(pages.subList(page.start(), page.start() + page.count()), all, positions);
            output.append(part);
            return CompletableFuture.completedFuture(it.hasNext() && (all || !positions.isEmpty()));
        }, () -> {
            var result = output.finish();
            try {
                validate(positions, result.size());
                if (result.size() > EditPages.THRESHOLD) {
                    return result;
                }

                return List.copyOf(result);
            } finally {
                if (result.size() <= EditPages.THRESHOLD || !positions.isEmpty()) {
                    result.close();
                }
            }
        }).whenComplete((result, failure) -> {
            output.close();
            checking = false;
        });
    }

    private static void validate(Set<BlockPos> positions, int count) {
        if (!positions.isEmpty() || count == 0) {
            throw new IllegalArgumentException("Select only eligible differences");
        }
    }

    private List<Edit> choose(List<Edit> part, boolean all, Set<BlockPos> positions) {
        var chosen = new ArrayList<Edit>();
        for (var e : part) {
            if (!blocked.contains(e.pos()) && (all || positions.remove(e.pos()))) {
                chosen.add(e);
            }
        }

        return chosen;
    }
}
