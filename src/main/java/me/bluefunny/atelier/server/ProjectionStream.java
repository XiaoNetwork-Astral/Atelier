package me.bluefunny.atelier.server;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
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
    private static final int NEAR_SQUARED = 16 * 16;
    private static final int DISTANT_RANK = 4;
    private static final int AIM_INTERVAL = 4;
    private static final int MAX_AIM_PITCH = 75;
    private static final double MIN_AIM_HORIZONTAL = Math.cos(Math.toRadians(MAX_AIM_PITCH));
    private static final double TURN_DOT = Math.cos(Math.toRadians(5));
    private final Map<UUID, Source> sources = new LinkedHashMap<>();
    private final Map<UUID, JsonObject> manifests = new HashMap<>();
    private final Map<UUID, Integer> enabled = new HashMap<>();
    private final Set<Tile> visible = new HashSet<>();
    private final ArrayList<Tile> waiting = new ArrayList<>();
    private UUID focus;
    private boolean suspended;
    private SelectionAccess previousAccess;
    private Vec3 center;
    private Vec3 aim;
    private Vec3 observedAim;
    private float pitch;
    private float yaw;
    private int aimStill;
    private int aimCooldown;
    private int radius;
    private int next;
    private long sequence;

    record Source(BuildAction action, EditPages pages, long revision, boolean drawable) {
        @Override
        public int hashCode() {
            return Long.hashCode(revision);
        }

        @Override
        public boolean equals(Object other) {
            return this == other;
        }
    }

    enum Mode {
        DETAIL,
        OVERVIEW,
        DISTANT
    }

    record Tile(Source source, EditPages.Page page, Mode mode) {
        JsonObject packet(boolean add) {
            var action = source.action();
            var event = new JsonObject();
            event.addProperty("agent", action.agent());
            event.addProperty("design", action.design().toString());
            event.addProperty("action", action.id().toString());
            event.addProperty("stream", source.revision());
            event.addProperty("section", page.section());
            if (add && mode != Mode.DETAIL) {
                ProjectionWire.overview(event, source.pages(), page);
                if (mode == Mode.DISTANT) {
                    event.addProperty("distant", true);
                }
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

    void setVisible(UUID version, boolean show, int overview, boolean focused) {
        Integer previous = show ? enabled.put(version, overview) : enabled.remove(version);
        if (show ? previous == null || previous != overview : previous != null) {
            center = null;
        }
        if (show && focused && sources.values().stream()
                .anyMatch(source -> source.drawable() && version.equals(source.action().design()))) {
            if (!version.equals(focus)) {
                focus = version;
                center = null;
            }
        } else {
            clearFocus(version);
        }
    }

    private void clearFocus(UUID version) {
        if (version.equals(focus)) {
            focus = null;
            center = null;
        }
    }

    private static boolean drawable(Source source, SelectionAccess access) {
        return source.drawable() && !access.privateAction(source.action());
    }

    void remove(BuildAction action) {
        var source = sources.remove(action.id());
        if (source == null) {
            return;
        }

        manifests.remove(action.id());
        if (sources.isEmpty()) {
            suspended = false;
        }
        visible.removeIf(tile -> tile.source() == source);
        waiting.clear();
        center = null;
        var version = action.design();
        boolean focused = version.equals(focus);
        boolean versionPresent = false;
        for (var remaining : sources.values()) {
            if (!version.equals(remaining.action().design())) {
                continue;
            }
            versionPresent = true;
            if (!focused || remaining.drawable()) {
                return;
            }
        }
        if (!versionPresent) {
            enabled.remove(version);
        }
        clearFocus(version);
    }

    boolean contains(BuildAction action) {
        return sources.containsKey(action.id());
    }

    void describe(ServerPlayer player, BuildAction action, Map<Integer, BlockBox> areas) {
        var info = ActionReport.display(action, false);
        boolean drawable = info.get("planned").getAsInt() > 0;
        var source = sources.get(action.id());
        if (source == null || source.pages() != action.pages()) {
            if (source != null) {
                clearFocus(action.design());
            }
            Integer viewing = enabled.get(action.design());
            remove(action);
            if (viewing != null) {
                enabled.put(action.design(), viewing);
            }

            source = new Source(action, action.pages(), ++sequence, drawable);
            sources.put(action.id(), source);
            center = null;
        }

        info.addProperty("agent", action.agent());
        info.addProperty("stream", source.revision());
        // Guard-only revisions still acknowledge the action without displaying its check positions.
        info.add("heights", source.drawable() ? heights(source.pages(), areas) : new JsonArray());
        manifests.put(action.id(), info);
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
            var cells = ProjectionWire.coverage(edits, page);
            if (cells == page.cells() && (candidates.isEmpty() || candidates.getFirst().getValue().contains(box.min())
                    && candidates.getFirst().getValue().contains(box.max()))) {
                include(limits, candidates.isEmpty() ? 0 : candidates.getFirst().getKey(), box.min().getY(),
                        box.max().getY());
                continue;
            }

            var section = SectionPos.of(page.section());
            for (int i = cells.nextSetBit(0); i >= 0; i = cells.nextSetBit(i + 1)) {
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

    private record RayAxis(double eye, double inverse) {
        static RayAxis of(double eye, double direction) {
            return new RayAxis(eye, Math.abs(direction) < 1e-7 ? 0 : 1 / direction);
        }

        double enter(int min) {
            if (inverse == 0) {
                return eye >= min && eye < min + 16 ? Double.NEGATIVE_INFINITY : Double.POSITIVE_INFINITY;
            }
            return ((inverse > 0 ? min : min + 16) - eye) * inverse;
        }

        double exit(int min) {
            if (inverse == 0) {
                return Double.POSITIVE_INFINITY;
            }
            return ((inverse > 0 ? min + 16 : min) - eye) * inverse;
        }
    }

    private record Aim(RayAxis x, RayAxis y, RayAxis z) {
        Aim(Vec3 eye, Vec3 direction) {
            this(RayAxis.of(eye.x, direction.x), RayAxis.of(eye.y, direction.y), RayAxis.of(eye.z, direction.z));
        }

        boolean intersects(long key) {
            var section = SectionPos.of(key);
            int sx = section.minBlockX();
            int sy = section.minBlockY();
            int sz = section.minBlockZ();
            double enter = Math.max(0, Math.max(x.enter(sx), Math.max(y.enter(sy), z.enter(sz))));
            double exit = Math.min(x.exit(sx), Math.min(y.exit(sy), z.exit(sz)));
            return enter < exit;
        }
    }

    private record Candidate(Source source, EditPages.Page page, double distance, int rank) {
        Tile tile(Mode mode) {
            return new Tile(source, page, mode);
        }
    }

    static ArrayList<Tile> select(Collection<Source> sources, Map<UUID, Integer> enabled, UUID focus,
            SelectionAccess access, Vec3 eye, Vec3 direction, int radius) {
        // Steep looks should not trade the local work surface for a high section in the same column.
        var ray = direction == null || direction.horizontalDistanceSqr() < MIN_AIM_HORIZONTAL * MIN_AIM_HORIZONTAL
                ? null
                : new Aim(eye, direction);
        var candidates = new ArrayList<Candidate>();
        double detailLimit = (radius + 2d) * (radius + 2d);
        for (var source : sources) {
            var version = source.action().design();
            Integer overview = enabled.get(version);
            if (overview == null || !drawable(source, access)) {
                continue;
            }

            boolean active = version.equals(focus);
            double limit = Math.max(overview, radius) + 2d;
            for (var page : source.pages().pages()) {
                var bounds = page.bounds().aabb();
                double horizontal = ProjectionRange.horizontalSquared(bounds, eye);
                if (horizontal > limit * limit) {
                    continue;
                }
                boolean distant = horizontal > detailLimit;
                boolean aimed = !distant && ray != null && ray.intersects(page.section());
                int rank = distant ? DISTANT_RANK : (aimed ? 0 : 2) + (active ? 0 : 1);
                candidates.add(new Candidate(source, page, bounds.distanceToSqr(eye), rank));
            }
        }

        // Stable distance order keeps the original source and page order for equal candidates.
        candidates.sort(Comparator.comparingDouble(Candidate::distance));
        var tiles = new ArrayList<Tile>(candidates.size());
        var overviews = new ArrayList<Tile>();
        int remaining = LIVE_CELLS;
        int detailed = 0;
        // Keep immediate neighbors stable without letting them consume all room for the aim or focus.
        for (int i = 0; i < candidates.size() && detailed < LIVE_SECTIONS / 2; i++) {
            var candidate = candidates.get(i);
            if (candidate.distance() > NEAR_SQUARED) {
                break;
            }
            int count = candidate.page().count();
            if (candidate.rank() != DISTANT_RANK && remaining - count >= LIVE_CELLS / 2) {
                tiles.add(candidate.tile(Mode.DETAIL));
                remaining -= count;
                detailed++;
                candidates.set(i, null);
            }
        }
        for (int rank = 0; rank <= DISTANT_RANK; rank++) {
            for (var candidate : candidates) {
                if (candidate == null || candidate.rank() != rank) {
                    continue;
                }
                int count = candidate.page().count();
                if (rank == DISTANT_RANK) {
                    overviews.add(candidate.tile(Mode.DISTANT));
                } else if (count <= remaining && detailed < LIVE_SECTIONS) {
                    tiles.add(candidate.tile(Mode.DETAIL));
                    remaining -= count;
                    detailed++;
                } else {
                    overviews.add(candidate.tile(Mode.OVERVIEW));
                }
            }
        }
        tiles.addAll(overviews);
        return tiles;
    }

    private void refresh(ServerPlayer player, SelectionAccess access, Vec3 eye, int currentRadius) {
        radius = currentRadius;
        aim = observedAim;
        aimCooldown = AIM_INTERVAL;
        var desired = new HashSet<Tile>();
        waiting.clear();
        next = 0;
        for (var tile : select(sources.values(), enabled, focus, access, eye, aim, radius)) {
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

    private boolean turned(ServerPlayer player, boolean atWorksite) {
        var previous = observedAim;
        if (!atWorksite) {
            observedAim = null;
        } else {
            float currentPitch = player.getXRot();
            float currentYaw = player.getYRot();
            if (Math.abs(currentPitch) > MAX_AIM_PITCH) {
                observedAim = null;
            } else if (observedAim == null || currentPitch != pitch || currentYaw != yaw) {
                pitch = currentPitch;
                yaw = currentYaw;
                observedAim = player.getLookAngle();
            }
        }

        aimStill = Objects.equals(previous, observedAim) ? Math.min(aimStill + 1, AIM_INTERVAL) : 0;
        if (aimCooldown > 0) {
            aimCooldown--;
        }
        // A settled smaller turn can still enter a different section at the edge of the view.
        return !atWorksite && aim != null || aimCooldown == 0 && !Objects.equals(aim, observedAim)
                && (aim == null || observedAim == null || aimStill == AIM_INTERVAL || aim.dot(observedAim) <= TURN_DOT);
    }

    void suspend(ServerPlayer player) {
        clearTiles(player);
        suspended = !sources.isEmpty();
        previousAccess = null;
    }

    void withdraw(ServerPlayer player) {
        clearTiles(player);
        suspended = false;
        focus = null;
    }

    private void clearTiles(ServerPlayer player) {
        if (player != null && !visible.isEmpty() && ServerPlayNetworking.canSend(player, AtelierPackets.DISPLAY_TYPE)) {
            for (var tile : visible) {
                send(player, tile.packet(false));
            }
        }
        visible.clear();
        waiting.clear();
        next = 0;
        center = null;
    }

    void tick(ServerPlayer player, SelectionAccess access, boolean atWorksite) {
        if (sources.isEmpty()) {
            return;
        }
        var eye = WorkOrigin.eye(player);
        int currentRadius = ProjectionRange.blocks(player.requestedViewDistance());
        boolean turned = turned(player, atWorksite);
        if (!access.equals(previousAccess)) {
            previousAccess = access;
            if (focus != null && sources.values().stream()
                    .anyMatch(source -> focus.equals(source.action().design())
                            && access.privateAction(source.action()))) {
                focus = null;
            }
            center = null;
        }
        if (suspended) {
            suspended = false;
            // Access loss also discards the client's manifests. Restore them before sending any sections.
            for (var source : sources.values()) {
                if (drawable(source, access)) {
                    send(player, manifests.get(source.action().id()));
                }
            }
        }
        if (center == null || center.distanceToSqr(eye) >= 4 || radius != currentRadius || turned) {
            refresh(player, access, eye, currentRadius);
        }

        int left = SEND_CELLS;
        for (int sent = 0; sent < SEND_SECTIONS && next < waiting.size(); sent++) {
            var tile = waiting.get(next);
            int cost = tile.mode() != Mode.DETAIL && !tile.page().linked() && tile.page().uniform() >= 0
                    ? 1
                    : tile.page().count();
            if (left < cost) {
                break;
            }

            next++;
            left -= cost;
            send(player, tile.packet(true));
            visible.add(tile);
        }
    }

    private static void send(ServerPlayer player, JsonObject data) {
        ServerPlayNetworking.send(player, new AtelierPackets.Display(data.toString()));
    }
}
