package me.bluefunny.atelier.server;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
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

    void send(ServerPlayer player, Plot plot, int ticks) {
        var position = player.blockPosition();
        var center = SectionPos.of(position);
        var tracking = player.getChunkTrackingView();
        var nearby = new LinkedHashSet<SectionPos>();
        var min = SectionPos.of(plot.bounds.min());
        var max = SectionPos.of(plot.bounds.max());
        for (int x = Math.max(center.x() - 4, min.x()); x <= Math.min(center.x() + 4, max.x()); ++x) {
            for (int z = Math.max(center.z() - 4, min.z()); z <= Math.min(center.z() + 4, max.z()); ++z) {
                if (tracking.contains(x, z)) {
                    int worldX = x;
                    int worldZ = z;
                    plot.cells.forEachSectionY(x - min.x(), z - min.z(),
                            y -> nearby.add(SectionPos.of(worldX, min.y() + y, worldZ)));
                }
            }
        }

        // A client can retain chunks beyond the scan radius. Repaint deletions there until vanilla unloads them.
        shown.keySet().removeIf(section -> !tracking.contains(section.x(), section.z()));
        nearby.addAll(shown.keySet());
        pending.retainAll(nearby);
        nearby.stream().filter(section -> !pending.contains(section))
                .sorted(Comparator.comparingDouble(section -> distanceSquared(section, position)))
                .forEach(pending::add);
        resend.retainAll(nearby);
        if (ticks == 12 || ticks % 80 == 0) {
            resend.addAll(nearby);
        }

        for (int i = 0; i < SECTIONS_PER_PASS && !pending.isEmpty(); ++i) {
            var section = pending.removeFirst();
            boolean force = resend.remove(section);
            paint(player, plot, section, force);
        }
    }

    private static double distanceSquared(SectionPos section, BlockPos position) {
        double x = (section.x() << 4) + 8.0 - position.getX();
        double y = (section.y() << 4) + 8.0 - position.getY();
        double z = (section.z() << 4) + 8.0 - position.getZ();
        return x * x + y * y + z * z;
    }

    void clear(ServerPlayer player) {
        if (!shown.isEmpty()) {
            // Revocation cannot wait behind normal repaint work. Send bounded bundles of erasures now.
            var air = emptyImage(player);
            var bundle = new ArrayList<Packet<? super ClientGamePacketListener>>(SECTIONS_PER_PASS);
            for (var entry : shown.entrySet()) {
                var image = entry.getValue();
                var occupied = new ShortOpenHashSet();
                for (short i = 0; i < 4096; ++i) {
                    if (!image.getBlockState(SectionPos.sectionRelativeX(i), SectionPos.sectionRelativeY(i),
                            SectionPos.sectionRelativeZ(i)).isAir()) {
                        occupied.add(i);
                    }
                }
                bundle.add(new ClientboundSectionBlocksUpdatePacket(entry.getKey(), occupied, air));
                if (bundle.size() == SECTIONS_PER_PASS) {
                    player.connection.send(new ClientboundBundlePacket(bundle));
                    bundle = new ArrayList<>(SECTIONS_PER_PASS);
                }
            }
            if (!bundle.isEmpty()) {
                player.connection.send(new ClientboundBundlePacket(bundle));
            }
            shown.clear();
        }
        pending.clear();
        resend.clear();
    }

    private static LevelChunkSection emptyImage(ServerPlayer player) {
        return new LevelChunkSection(player.registryAccess().registryOrThrow(Registries.BIOME));
    }

    private void paint(ServerPlayer player, Plot plot, SectionPos section, boolean force) {
        var min = plot.bounds.min();
        int localX = (section.x() << 4) - min.getX();
        int localY = (section.y() << 4) - min.getY();
        int localZ = (section.z() << 4) - min.getZ();
        var image = shown.computeIfAbsent(section, pos -> emptyImage(player));
        var air = Blocks.AIR.defaultBlockState();
        ShortOpenHashSet changed = null;
        boolean occupied = false;
        for (short i = 0; i < 4096; ++i) {
            int x = SectionPos.sectionRelativeX(i);
            int y = SectionPos.sectionRelativeY(i);
            int z = SectionPos.sectionRelativeZ(i);
            var state = plot.cells.get(x + localX, y + localY, z + localZ);
            if (state == null) {
                state = air;
            } else {
                occupied = true;
            }

            if (image.getBlockState(x, y, z) != state) {
                image.setBlockState(x, y, z, state, false);
            } else if (!force || state.isAir()) {
                continue;
            }
            if (changed == null) {
                changed = new ShortOpenHashSet();
            }
            changed.add(i);
        }

        if (changed != null) {
            player.connection.send(new ClientboundSectionBlocksUpdatePacket(section, changed, image));
        }
        if (!occupied) {
            shown.remove(section);
        }
    }
}
