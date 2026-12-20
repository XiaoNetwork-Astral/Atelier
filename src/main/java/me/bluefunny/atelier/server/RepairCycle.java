package me.bluefunny.atelier.server;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockPos;

import me.bluefunny.atelier.edit.BlockLinks;
import me.bluefunny.atelier.edit.BuildAction;
import me.bluefunny.atelier.edit.BuildHistory;
import me.bluefunny.atelier.edit.NativeBatch.Edit;
import me.bluefunny.atelier.edit.ObservedBlock;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.survey.WorldSurvey;

/** One immutable approval, including its support conditions, can span many repair rounds. */
final class RepairCycle {
    private static final int GROUP = 3;
    final BuildHistory project;
    final String conversation;
    List<BuildAction> goals, last;
    Map<BlockPos, ObservedBlock> references;
    long expires = Long.MAX_VALUE;
    private final List<Edit> differences = new ArrayList<>();
    private final Set<BlockPos> blocked = new HashSet<>();
    private final Map<BlockPos, Edit> linked = new java.util.HashMap<>();
    private UUID ticket;
    private int rounds, limit = GROUP;
    boolean checking;
    UUID staged;

    RepairCycle(BuildHistory project, List<BuildAction> goals, Map<BlockPos, ObservedBlock> references) {
        this.project = project;
        this.conversation = goals.getFirst().conversation();
        this.goals = last = goals;
        this.references = references;
    }
    void start(List<BuildAction> actions, Map<BlockPos, ObservedBlock> refs) {
        if (actions.size() > 1) {
            var combined = new ArrayList<>(goals);
            for (var a : actions)
                if (a.repair() == null && !a.edits().isEmpty())
                    combined.add(a);
            goals = List.copyOf(combined);
        }
        references = refs;
        last = actions;
        staged = null;
        rounds++;
        expires = Long.MAX_VALUE;
        clear();
    }
    private void clear() {
        ticket = null;
        differences.clear();
        linked.clear();
        blocked.clear();
    }
    void checkRead(SelectionAccess access) {
        if (!access.hidden().isEmpty()) {
            goals.forEach(access::checkRead);
            references.keySet().forEach(access::checkRead);
        }
    }
    Set<BlockPos> positions() {
        var result = new HashSet<>(references.keySet());
        for (var goal : goals)
            goal.collectValidationPositions(result);
        return result;
    }
    void begin() {
        if (checking || staged != null)
            throw new IllegalStateException("Verification already pending");
        checking = true;
        clear();
    }
    JsonObject inspect(net.minecraft.server.level.ServerLevel level, WorldSurvey view, SelectionAccess access,
            Predicate<BlockPos> protectedArea) {
        var reshaped = me.bluefunny.atelier.edit.Connections.changed(level, goals, pos -> !access.hiddenCell(pos));
        boolean changedReference = references.entrySet().stream()
                .anyMatch(e -> !e.getValue().equals(ObservedBlock.read(view.chunk(e.getKey()), e.getKey())));
        for (var goal : goals) {
            for (var e : goal.edits()) {
                var pos = e.pos();
                var chunk = view.chunk(pos);
                if (chunk == null)
                    throw new IllegalStateException("Verification unavailable");
                if (!reshaped.contains(pos) && e.target().state() == chunk.getBlockState(pos)
                        && e.target().data() == null)
                    continue;
                var current = ObservedBlock.read(chunk, pos);
                if (!reshaped.contains(pos) && e.target().matches(current.image()))
                    continue;
                var retry = new Edit(pos, current, e.target(), e.support(), e.pinned());
                differences.add(retry);
                if (changedReference || reshaped.contains(pos) || current.image().data() != null
                        || e.target().data() != null
                        || goal.protectedAt(pos, current.image().state()) || protectedArea.test(pos)
                        || access.restricted(List.of(retry))
                        || e.support() != null && !ObservedBlock.read(view.chunk(e.support().pos()), e.support().pos())
                                .equals(e.support().observed()))
                    blocked.add(pos);
            }
        }
        // Report a broken pair to the model. A partial repair is never promoted
        // to a complete structure merely because its other half was not selected.
        for (var edit : differences)
            if (BlockLinks.partner(edit) != null)
                linked.put(edit.pos(), edit);
        for (var edit : linked.values())
            if (!BlockLinks.complete(edit, linked))
                blocked.add(edit.pos());
        expandPairs(blocked);
        if (!differences.isEmpty())
            ticket = UUID.randomUUID();
        return page(0, false);
    }
    private void expandPairs(Set<BlockPos> positions) {
        if (linked.isEmpty())
            return;
        var queue = new java.util.ArrayDeque<BlockPos>();
        for (var pos : linked.keySet())
            if (positions.contains(pos))
                queue.add(pos);
        while (!queue.isEmpty())
            BlockLinks.visit(linked.get(queue.remove()), pos -> {
                if (linked.containsKey(pos) && positions.add(pos))
                    queue.add(pos);
            });
    }

    boolean clean() {
        return differences.isEmpty();
    }
    void authorize(JsonObject args) {
        if (ticket == null || !ticket.equals(Values.id(args, "ticket")) || checking)
            throw new IllegalStateException("Expired repair ticket");
    }
    JsonObject page(int offset, boolean points) {
        if (offset < 0 || offset > differences.size())
            throw new IllegalArgumentException("Invalid difference offset");
        var report = new JsonObject();
        report.addProperty("remaining", differences.size());
        report.addProperty("blocked", blocked.size());
        report.addProperty("rounds", rounds);
        report.addProperty("roundsLeft", limit - rounds);
        if (ticket != null)
            report.addProperty("ticket", ticket.toString());
        var list = new JsonArray();
        int end = Math.min(differences.size(), offset + (points ? 2048 : 64));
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
            if (blocked.contains(edit.pos()))
                item.addProperty("requiresReplan", true);
            list.add(item);
        }
        report.add(points ? "points" : "differences", list);
        if (end < differences.size())
            report.addProperty("nextOffset", end);
        return report;
    }
    JsonObject extend() {
        if (staged != null || rounds < limit || blocked.size() == differences.size())
            throw new IllegalStateException("No active renewal request");
        limit = Math.addExact(limit, GROUP);
        // A decision only authorizes additional rounds. Re-read before issuing a fresh ticket.
        ticket = null;
        var result = new JsonObject();
        result.addProperty("additional", GROUP);
        return result;
    }
    void checkAddition(BuildAction action, Set<BlockPos> replaced) {
        for (var original : goals) {
            for (var edit : original.edits())
                if (replaced.contains(edit.pos()))
                    throw new IllegalStateException("Original targets cannot be replaced during repair");
            for (var edit : action.edits())
                if (original.excluded().containsKey(edit.pos())
                        || original.protectedAt(edit.pos(), edit.before().image().state()))
                    throw new IllegalStateException("Repair cannot override original protections");
        }
        action.applyProtections(goals);
    }
    List<Edit> select(JsonObject args) {
        authorize(args);
        if (staged != null || rounds >= limit)
            throw new IllegalStateException("Player decision required");
        var positions = new HashSet<BlockPos>();
        if (args.has("positions")) {
            for (var point : args.getAsJsonArray("positions"))
                if (!positions.add(Values.point(point, "positions")))
                    throw new IllegalArgumentException("Duplicate repair position");
            if (positions.isEmpty())
                throw new IllegalArgumentException("Omit positions to repair all eligible targets");
        }
        expandPairs(positions);
        boolean all = positions.isEmpty();
        var chosen = new ArrayList<Edit>();
        for (var e : differences)
            if (!blocked.contains(e.pos()) && (all || positions.remove(e.pos())))
                chosen.add(e);
        if (!positions.isEmpty() || chosen.isEmpty())
            throw new IllegalArgumentException("Select only eligible differences");
        return chosen;
    }
}
