package me.bluefunny.atelier.server;

import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

import net.minecraft.core.BlockBox;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.protocol.game.ClientboundSectionBlocksUpdatePacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;

import it.unimi.dsi.fastutil.shorts.ShortOpenHashSet;

/** A visitor receives only virtual block states in nearby sections. Never copy a live block entity or its data. */
final class ScratchDisplay {
    record Plot(BlockBox bounds, ScratchCells<BlockState> cells) {
    }

    private static final int SECTIONS_PER_PASS = 16;
    private final Map<SectionPos, LevelChunkSection> shown = new HashMap<>();
    private final LinkedHashSet<SectionPos> pending = new LinkedHashSet<>();
    private final LinkedHashSet<SectionPos> resend = new LinkedHashSet<>();

    void send(ServerPlayer player, List<Plot> plots, int ticks) {
        var center = SectionPos.of(player.blockPosition());
        var tracking = player.getChunkTrackingView();
        var nearby = new LinkedHashSet<SectionPos>();
        for (var plot : plots) {
            var min = SectionPos.of(plot.bounds.min());
            var max = SectionPos.of(plot.bounds.max());
            for (int x = Math.max(center.x() - 4, min.x()); x <= Math.min(center.x() + 4, max.x()); ++x) {
                for (int z = Math.max(center.z() - 4, min.z()); z <= Math.min(center.z() + 4, max.z()); ++z) {
                    if (!tracking.contains(x, z)) {
                        continue;
                    }

                    for (int y = min.y(); y <= max.y(); ++y) {
                        var section = SectionPos.of(x, y, z);
                        if (plot.cells.overlapsSection(section.origin().subtract(plot.bounds.min()))) {
                            nearby.add(section);
                        }
                    }
                }
            }
        }

        // A client can retain chunks beyond the scan radius. Repaint deletions there until vanilla unloads them.
        shown.keySet().removeIf(section -> !tracking.contains(section.x(), section.z()));
        nearby.addAll(shown.keySet());
        pending.retainAll(nearby);
        nearby.stream().filter(section -> !pending.contains(section))
                .sorted(Comparator
                        .comparingDouble(section -> section.origin().distSqr(player.blockPosition())))
                .forEach(pending::add);
        resend.retainAll(nearby);
        if (ticks == 12 || ticks % 80 == 0) {
            resend.addAll(nearby);
        }

        for (int i = 0; i < SECTIONS_PER_PASS && !pending.isEmpty(); ++i) {
            var section = pending.removeFirst();
            boolean force = resend.remove(section);
            paint(player, plots, section, force);
        }
    }

    private void paint(ServerPlayer player, List<Plot> plots, SectionPos section, boolean force) {
        var origin = section.origin();
        var image = shown.computeIfAbsent(section,
                pos -> new LevelChunkSection(player.registryAccess().registryOrThrow(Registries.BIOME)));
        var changed = new ShortOpenHashSet();
        var states = new BlockState[4096];
        boolean occupied = false;

        for (var plot : plots) {
            var min = plot.bounds.min().subtract(origin);
            var max = plot.bounds.max().subtract(origin);
            for (int x = Math.max(0, min.getX()); x <= Math.min(15, max.getX()); x++) {
                for (int z = Math.max(0, min.getZ()); z <= Math.min(15, max.getZ()); z++) {
                    for (int y = Math.max(0, min.getY()); y <= Math.min(15, max.getY()); y++) {
                        var state = plot.cells.get(x - min.getX(), y - min.getY(), z - min.getZ());
                        states[(x << 8) | (z << 4) | y] = state;
                        occupied |= state != null;
                    }
                }
            }
        }

        for (short i = 0; i < states.length; i++) {
            var state = states[i] == null ? Blocks.AIR.defaultBlockState() : states[i];
            int x = SectionPos.sectionRelativeX(i);
            int y = SectionPos.sectionRelativeY(i);
            int z = SectionPos.sectionRelativeZ(i);
            if (image.getBlockState(x, y, z) != state) {
                image.setBlockState(x, y, z, state, false);
                changed.add(i);
            } else if (force && !state.isAir()) {
                changed.add(i);
            }
        }

        if (!changed.isEmpty()) {
            player.connection.send(new ClientboundSectionBlocksUpdatePacket(section, changed, image));
        }
        if (!occupied) {
            shown.remove(section);
        }
    }
}
