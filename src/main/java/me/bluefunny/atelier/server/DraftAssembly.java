package me.bluefunny.atelier.server;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.BiPredicate;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;

import me.bluefunny.atelier.edit.BuildPlan;
import me.bluefunny.atelier.edit.Connections;
import me.bluefunny.atelier.edit.EditPages;
import me.bluefunny.atelier.edit.NativeBatch.Edit;
import me.bluefunny.atelier.edit.ObservedBlock;
import me.bluefunny.atelier.edit.SectionCells;

/** A proposal has exactly one receipt. No page becomes visible until all of them have passed validation. */
final class DraftAssembly implements AutoCloseable {
    private final EditPages.Writer writer;
    private final ArrayList<Edit> small = new ArrayList<>();
    private final Map<BlockPos, ObservedBlock> dependencies = new HashMap<>();
    private final Map<BlockPos, String> excluded = new LinkedHashMap<>();
    private final Connections.Plan connections;
    private BiPredicate<BlockPos, BlockState> guard;
    final SectionCells replaced = new SectionCells();
    final SectionCells observed = new SectionCells();
    private EditPages pages;
    private Connections.Plan.Changes patch;

    DraftAssembly(boolean paged, Connections.Plan connections) {
        this.writer = paged ? new EditPages.Writer() : null;
        this.connections = connections;
    }

    void append(BuildPlan plan, BuildPlan.Draft part) {
        part.dependencies().forEach((pos, observation) -> {
            var old = dependencies.putIfAbsent(pos, observation);
            if (old != null && !old.equals(observation)) {
                throw new IllegalStateException("Connection point changed during preparation. Read it again.");
            }
        });
        guard = part.protectedTarget();
        excluded.putAll(part.excluded());
        var positions = plan.proposedPositions(part);
        if (connections != null) {
            connections.collect(part.edits(), positions, replaced);
        }

        replaced.addAll(positions);
        if (writer == null) {
            small.addAll(part.edits());
        } else {
            writer.append(part.edits());
        }
    }

    Map<BlockPos, Edit> updates() {
        return patch == null ? Map.of() : patch.older();
    }

    BuildPlan.Draft finish(BuildPlan plan) {
        if (connections != null) {
            if (writer == null) {
                var byPos = new HashMap<BlockPos, Edit>();
                small.forEach(e -> byPos.put(e.pos(), e));
                patch = connections.finish(byPos::get, replaced);
                small.replaceAll(e -> patch.current().getOrDefault(e.pos(), e));
                small.addAll(patch.extra().values());
            } else {
                patch = connections.finish(writer::find, replaced);
            }

            replaced.addAll(patch.extra().keySet());
            observed.addAll(patch.older().keySet());
            observed.addAll(patch.extra().keySet());
        }
        if (writer != null) {
            pages = writer.finish();
            if (patch != null) {
                pages = pages.apply(patch);
            }

            if (!pages.isEmpty() || !excluded.isEmpty()) {
                plan.feedback().remove("alreadyMatched");
            }
        }
        return new BuildPlan.Draft(pages == null ? small : pages, dependencies, excluded, guard);
    }

    void accepted() {
        pages = null;
    }

    @Override
    public void close() {
        if (pages != null) {
            pages.close();
        }

        if (writer != null) {
            writer.close();
        }
    }
}
