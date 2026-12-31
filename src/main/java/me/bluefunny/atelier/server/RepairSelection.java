package me.bluefunny.atelier.server;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

import com.google.gson.JsonArray;

import net.minecraft.core.BlockPos;

import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.protocol.Values;

/** Transport state for a single ticket; applying a decision is a separate operation. */
final class RepairSelection {
    final UUID id;
    private final String decision;
    private final ArrayList<BlockPos> ordered = new ArrayList<>();
    private final Set<BlockPos> positions = new HashSet<>();

    RepairSelection(UUID id, String decision) {
        if (!decision.equals("repair_apply") && !decision.equals("repair_accept")
                && !decision.equals("repair_replan")) {
            throw new IllegalArgumentException("Unknown repair decision");
        }
        this.id = id;
        this.decision = decision;
    }

    int append(String operation, int offset, JsonArray points, int maximum) {
        requireDecision(operation);
        if (points == null || points.isEmpty() || points.size() > AtelierPackets.MAX_REPAIR_SELECTION_PAGE
                || offset < 0 || offset > ordered.size() || points.size() > maximum - offset) {
            throw new IllegalArgumentException("Invalid repair selection page");
        }
        int end = offset + points.size();
        if (offset < ordered.size()) {
            if (end > ordered.size()) {
                throw new IllegalArgumentException("Repair selection overlaps a previous page");
            }
            for (int i = 0; i < points.size(); i++) {
                if (!ordered.get(offset + i).equals(Values.point(points.get(i), "positions"))) {
                    throw new IllegalArgumentException("Repair selection page changed");
                }
            }
            return end;
        }

        var page = new ArrayList<BlockPos>(points.size());
        var distinct = new HashSet<BlockPos>();
        for (var point : points) {
            var pos = Values.point(point, "positions");
            if (positions.contains(pos) || !distinct.add(pos)) {
                throw new IllegalArgumentException("Duplicate repair position");
            }
            page.add(pos);
        }
        ordered.addAll(page);
        positions.addAll(distinct);
        return end;
    }

    Set<BlockPos> complete(String operation, int count) {
        requireDecision(operation);
        if (count != ordered.size()) {
            throw new IllegalArgumentException("Incomplete repair selection");
        }
        return positions;
    }

    private void requireDecision(String operation) {
        if (!decision.equals(operation)) {
            throw new IllegalArgumentException("Repair selection belongs to another decision");
        }
    }
}
