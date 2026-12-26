package me.bluefunny.atelier.server;

import java.util.ArrayList;
import java.util.Base64;
import java.util.BitSet;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.phys.Vec3;

import me.bluefunny.atelier.edit.ActionReport;
import me.bluefunny.atelier.edit.BiomePatch;
import me.bluefunny.atelier.edit.BuildAction;
import me.bluefunny.atelier.edit.EditPages;
import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.network.ProjectionRange;
import me.bluefunny.atelier.network.ProjectionWire;

/** Approval names complete server actions. View windows have no effect on the approval set. */
final class ProjectionStream {
    static final int LIVE_CELLS = 32768;
    static final int SEND_CELLS = 4096;
    private static final int LIVE_SECTIONS = 256;
    private static final int SEND_SECTIONS = 12;
    private final Map<UUID, Source> sources = new LinkedHashMap<>();
    private final Map<UUID, Integer> enabled = new HashMap<>();
    private final Set<Tile> visible = new HashSet<>();
    private final ArrayList<Tile> waiting = new ArrayList<>();
    private Vec3 center;
    private int radius;
    private int next;
    private long sequence;

    private record Source(BuildAction action, EditPages pages, long revision) {
        @Override
        public int hashCode() {
            return Long.hashCode(revision);
        }

        @Override
        public boolean equals(Object other) {
            return this == other;
        }
    }

    private record Tile(Source source, EditPages.Page page, boolean overview) {
        JsonObject packet(boolean add) {
            var action = source.action();
            var event = new JsonObject();
            event.addProperty("agent", action.agent());
            event.addProperty("design", action.design().toString());
            event.addProperty("action", action.id().toString());
            event.addProperty("stream", source.revision());
            event.addProperty("section", page.section());
            if (add && overview) {
                // The outline only describes edited locations. Keep per-block models in the detail budget.
                var removed = new BitSet();
                if (page.uniform() == 1) {
                    removed.or(page.cells());
                } else if (page.uniform() < 0) {
                    for (int i = page.start(); i < page.start() + page.count(); i++) {
                        var edit = source.pages().get(i);
                        if (edit.target().state().isAir()) {
                            removed.set(SectionPos.sectionRelativePos(edit.pos()));
                        }
                    }
                }

                event.addProperty("coverage", Base64.getEncoder().encodeToString(page.cells().toByteArray()));
                event.addProperty("removed", Base64.getEncoder().encodeToString(removed.toByteArray()));
            } else if (add) {
                event.addProperty("runs", ProjectionWire.encode(source.pages(), page));
                if (page.linked()) {
                    var biomes = new JsonObject();
                    for (int i = page.start(); i < page.start() + page.count(); i++) {
                        var edit = source.pages().get(i);
                        if (edit.changesBiome()
                                && BiomePatch.origin(edit.pos()).equals(edit.pos())) {
                            biomes.addProperty(Long.toString(edit.pos().asLong()),
                                    edit.target().biome().identifier().toString());
                        }
                    }

                    if (!biomes.isEmpty()) {
                        event.add("biomes", biomes);
                    }
                }
            }

            return event;
        }
    }

    void setVisible(UUID version, boolean show, int overview) {
        Integer previous = show ? enabled.put(version, overview) : enabled.remove(version);
        if (show ? previous == null || previous != overview : previous != null) {
            center = null;
        }
    }

    void remove(BuildAction action) {
        var source = sources.remove(action.id());
        if (source == null) {
            return;
        }

        visible.removeIf(tile -> tile.source() == source);
        waiting.clear();
        center = null;
        if (sources.values().stream().noneMatch(s -> s.action.design().equals(action.design()))) {
            enabled.remove(action.design());
        }
    }

    boolean contains(BuildAction action) {
        return sources.containsKey(action.id());
    }

    void describe(ServerPlayer player, BuildAction action, String owner, Map<Integer, BlockBox> areas) {
        var source = sources.get(action.id());
        if (source == null || source.pages() != action.pages()) {
            Integer viewing = enabled.get(action.design());
            remove(action);
            if (viewing != null) {
                enabled.put(action.design(), viewing);
            }

            source = new Source(action, action.pages(), ++sequence);
            sources.put(action.id(), source);
            center = null;
        }
        var info = ActionReport.display(action, owner, false);
        info.addProperty("agent", action.agent());
        info.addProperty("stream", source.revision());
        info.add("heights", heights(source.pages(), areas));
        send(player, info);
    }

    // Use the same smallest-containing-selection rule as the renderer. A boundary section
    // can straddle several regions, so its box alone cannot determine their height limits.
    static JsonArray heights(EditPages edits, Map<Integer, BlockBox> bounds) {
        var areas = bounds.entrySet().stream()
                .sorted(Comparator.<Map.Entry<Integer, BlockBox>>comparingDouble(a -> a.getValue().aabb().getSize())
                        .thenComparingInt(Map.Entry::getKey))
                .toList();
        var limits = new HashMap<Integer, int[]>();
        for (var page : edits.pages()) {
            var box = page.bounds();
            var candidates = areas.stream().filter(a -> a.getValue().aabb().intersects(box.aabb())).toList();
            if (candidates.isEmpty() || candidates.getFirst().getValue().contains(box.min())
                    && candidates.getFirst().getValue().contains(box.max())) {
                include(limits, candidates.isEmpty() ? 0 : candidates.getFirst().getKey(), box.min().getY(),
                        box.max().getY());
                continue;
            }

            var section = SectionPos.of(page.section());
            for (int i = page.cells().nextSetBit(0); i >= 0; i = page.cells().nextSetBit(i + 1)) {
                BlockPos pos = section.relativeToBlockPos((short) i);
                int id = 0;
                for (var entry : candidates) {
                    if (entry.getValue().contains(pos)) {
                        id = entry.getKey();
                        break;
                    }
                }

                include(limits, id, pos.getY(), pos.getY());
            }
        }
        var out = new JsonArray();
        limits.forEach((id, range) -> {
            var row = new JsonArray();
            row.add(id);
            row.add(range[0]);
            row.add(range[1]);
            out.add(row);
        });

        return out;
    }

    private static void include(Map<Integer, int[]> limits, int id, int min, int max) {
        var range = limits.computeIfAbsent(id, k -> new int[]{min, max});
        range[0] = Math.min(range[0], min);
        range[1] = Math.max(range[1], max);
    }

    private record Candidate(Tile tile, double distance) {
    }

    private void refresh(ServerPlayer player, Vec3 eye) {
        radius = ProjectionRange.blocks(player.requestedViewDistance());
        var candidates = new ArrayList<Candidate>();
        for (var source : sources.values()) {
            Integer overview = enabled.get(source.action().design());
            if (overview == null) {
                continue;
            }

            double limit = Math.max(overview, radius) + 2d;
            for (var page : source.pages.pages()) {
                var bounds = page.bounds().aabb();
                double distance = ProjectionRange.horizontalSquared(bounds, eye);
                if (distance <= limit * limit) {
                    // Distant pages carry masks only. Never query terrain or load a chunk for a distant view.
                    boolean distant = distance > (radius + 2) * (radius + 2);
                    candidates.add(new Candidate(new Tile(source, page, distant), bounds.distanceToSqr(eye)));
                }
            }
        }

        candidates.sort(Comparator.comparingDouble(Candidate::distance));
        var desired = new HashSet<Tile>();
        waiting.clear();
        next = 0;
        int remaining = LIVE_CELLS;
        int detailed = 0;
        for (var c : candidates) {
            var tile = c.tile();
            if (!tile.overview) {
                if (tile.page.count() > remaining || detailed >= LIVE_SECTIONS) {
                    tile = new Tile(tile.source, tile.page, true);
                } else {
                    remaining -= tile.page.count();
                    detailed++;
                }
            }

            desired.add(tile);
            if (!visible.contains(tile)) {
                waiting.add(tile);
            }
        }

        visible.removeIf(tile -> {
            if (desired.contains(tile)) {
                return false;
            }
            send(player, tile.packet(false));
            return true;
        });
        center = eye;
    }

    void tick(ServerPlayer player, SelectionAccess access) {
        if (sources.isEmpty()) {
            return;
        }
        var eye = player.getEyePosition();
        if (center == null || center.distanceToSqr(eye) >= 4
                || radius != ProjectionRange.blocks(player.requestedViewDistance())) {
            refresh(player, eye);
        }

        int left = SEND_CELLS;
        for (int sent = 0; sent < SEND_SECTIONS && next < waiting.size(); sent++) {
            var tile = waiting.get(next);
            int cost = tile.overview && tile.page.uniform() >= 0 ? 1 : tile.page.count();
            if (left < cost) {
                break;
            }

            next++;
            if (access.privateArea(tile.page.bounds()) && access.privateAction(tile.source.action())) {
                continue;
            }
            left -= cost;
            send(player, tile.packet(true));
            visible.add(tile);
        }
    }

    private static void send(ServerPlayer player, JsonObject data) {
        ServerPlayNetworking.send(player, new AtelierPackets.Display(data.toString()));
    }
}
