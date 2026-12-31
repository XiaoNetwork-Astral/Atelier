package me.bluefunny.atelier.client.preview;

import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import me.bluefunny.atelier.client.Anchors;
import me.bluefunny.atelier.client.Design;

final class ProjectionLayers {
    private record Key(Design design, Object area) {
    }

    private static final Direction[] DIRECTIONS = Direction.values();
    private static final int UP = Direction.UP.ordinal();
    private final Map<Key, Layer> layers = new HashMap<>();
    private List<Anchors.Anchor> snapshot = List.of();
    boolean dirty = true;
    private boolean clipped;

    private record Seam(Layer owner, Layer neighbor, int deltaY) {
    }

    private static final class Levels {
        int any;
        int continuous;
    }

    static final class SectionCut {
        final Map<Layer, Levels> tops = new HashMap<>();
        final int baseY;
        Map<Seam, Levels> seams;

        SectionCut(int y) {
            baseY = y & ~15;
        }

        boolean exposesInterior() {
            for (var entry : tops.entrySet()) {
                double ceiling = entry.getKey().ceiling;
                if (ceiling > baseY && ceiling <= baseY + 16) {
                    int level = (int) Math.ceil(ceiling) - 1 - baseY;
                    var levels = entry.getValue();
                    if (((ceiling == baseY + level + 1 ? levels.continuous : levels.any) & 1 << level) != 0) {
                        return true;
                    }
                }
            }

            if (seams != null) {
                for (var entry : seams.entrySet()) {
                    var seam = entry.getKey();
                    double neighbor = seam.neighbor().ceiling;
                    if (!Double.isFinite(neighbor)) {
                        continue;
                    }
                    double own = seam.owner().ceiling;
                    for (int bits = entry.getValue().any; bits != 0; bits &= bits - 1) {
                        int y = baseY + Integer.numberOfTrailingZeros(bits);
                        if (own > y && uncovers(own, neighbor, y, seam.deltaY())) {
                            return true;
                        }
                    }
                }
            }
            return false;
        }
    }

    private static boolean uncovers(double own, double neighbor, int y, int deltaY) {
        return switch (deltaY) {
            case 1 -> neighbor <= y + 1;
            case -1 -> neighbor < y;
            default -> neighbor < Math.min(own, y + 1);
        };
    }

    List<Preview.Cell> selection(Preview.Section section, boolean full) {
        return section.visible(full || clipped && section.cut != null && section.cut.exposesInterior());
    }

    int hiddenFaces(Preview.Cell cell) {
        int mask = cell.hiddenFaces;
        if (mask == 0 || !clipped) {
            return mask;
        }

        double own = cell.layer.ceiling;
        int y = cell.pos.getY();
        var adjacent = cell.layerNeighbors;
        if (own < y + 1 || own == y + 1 && (adjacent == null || adjacent[UP] == null)) {
            mask &= ~(1 << UP);
        }
        if (adjacent != null) {
            for (var direction : DIRECTIONS) {
                int face = direction.ordinal();
                var layer = adjacent[face];
                if (layer != null && uncovers(own, layer.ceiling, y, direction.getStepY())) {
                    mask &= ~(1 << face);
                }
            }
        }
        return mask;
    }

    static final class Layer {
        private int top = Integer.MAX_VALUE;
        double ceiling = Double.POSITIVE_INFINITY;
        private long frame;
        private AABB area;
        private int min;
        private int max;
        private boolean resident;

        void include(AABB box, int y) {
            if (area == null) {
                min = Integer.MAX_VALUE;
                max = Integer.MIN_VALUE;
            }

            if (area == null) {
                area = box;
            } else if (!area.equals(box)) {
                area = area.minmax(box);
            }
            min = Math.min(min, y);
            max = Math.max(max, y);
        }

        void step(int by, Vec3 eye, long now) {
            if (!resident || area.distanceToSqr(eye) > 64) {
                if (by == 0) {
                    top = Integer.MAX_VALUE;
                    ceiling = Double.POSITIVE_INFINITY;
                }
                return;
            }
            advance(now);
            if (!Double.isFinite(ceiling)) {
                ceiling = max + 1d;
            }

            top = by == 0 ? max : Math.clamp((long) Math.min(top, max) + by, min, max);
            if (top == max) {
                top = Integer.MAX_VALUE;
            }
        }

        void advance(long now) {
            if (Double.isFinite(ceiling)) {
                double target = Math.min(top, max) + 1d;
                ceiling += (target - ceiling) * (1 - Math.pow(.5, Math.max(0, now - frame) / 50_000_000d));
                if (Math.abs(ceiling - target) < .01) {
                    ceiling = top == Integer.MAX_VALUE ? Double.POSITIVE_INFINITY : target;
                }
            }

            frame = now;
        }
    }

    void clear() {
        layers.clear();
        clipped = false;
        dirty = true;
        snapshot = List.of();
    }

    void step(Design active, int by, Vec3 eye) {
        if (by != 0 && !active.projectionVisible()) {
            return;
        }
        long now = System.nanoTime();
        layers.forEach((key, layer) -> {
            if (key.design() == active) {
                layer.step(by, eye, now);
            }
        });
    }

    void update(List<Anchors.Anchor> entries, Collection<Preview> previews, long now) {
        if (dirty || !entries.equals(snapshot)) {
            rebuild(entries, previews);
            snapshot = entries;
            dirty = false;
        }

        clipped = false;
        for (var layer : layers.values()) {
            layer.advance(now);
            clipped |= layer.resident && Double.isFinite(layer.ceiling);
        }
    }

    private void rebuild(List<Anchors.Anchor> entries, Collection<Preview> previews) {
        for (var layer : layers.values()) {
            layer.area = null;
            layer.resident = false;
        }

        Map<Design, List<Anchors.Anchor>> owners = new HashMap<>();
        Map<Design, Map<BlockPos, Preview.Cell>> removals = new HashMap<>();
        for (var preview : previews) {
            if (preview.projection) {
                var regions = owners.computeIfAbsent(preview.design, design -> entries.stream()
                        .filter(a -> design == null || design.controls(a.id()))
                        .sorted(Comparator.<Anchors.Anchor>comparingDouble(a -> a.bounds().aabb().getSize())
                                .thenComparingInt(Anchors.Anchor::id))
                        .toList());
                if (preview.heights != null) {
                    for (var item : preview.heights) {
                        var row = item.getAsJsonArray();
                        int id = row.get(0).getAsInt();
                        var anchor = regions.stream().filter(a -> a.id() == id).findFirst().orElse(null);
                        var area = anchor != null ? anchor.bounds().aabb() : preview.bounds;
                        if (area == null) {
                            continue;
                        }

                        var key = new Key(preview.design, anchor != null ? id : preview.streamRoot);
                        var layer = layers.computeIfAbsent(key, k -> new Layer());
                        layer.include(area, row.get(1).getAsInt());
                        layer.include(area, row.get(2).getAsInt());
                    }
                }

                if (preview.coverage != null) {
                    preview.coverage.partition(regions);
                    for (var part : preview.coverage.parts) {
                        Object key = part.owner == null ? preview.streamRoot : part.owner.id();
                        var area = part.owner == null ? preview.coverage.bounds : part.owner.bounds().aabb();
                        part.layer = layers.computeIfAbsent(new Key(preview.design, key), k -> new Layer());
                        part.layer.resident = true;
                        part.layer.include(area, part.minY);
                        part.layer.include(area, part.maxY);
                    }
                }

                Map<BlockPos, Preview.Cell> removed = null;
                Layer lastLayer = null;
                boolean mixed = false;
                Object lastKey = null;
                AABB lastArea = null;
                for (var cell : preview.cells) {
                    Object key = preview.streamRoot == null ? preview : preview.streamRoot;
                    AABB area = cell.box;
                    for (var anchor : regions) {
                        if (anchor.bounds().contains(cell.pos)) {
                            key = anchor.id();
                            area = key.equals(lastKey) ? lastArea : anchor.bounds().aabb();
                            break;
                        }
                    }

                    if (!key.equals(lastKey)) {
                        lastKey = key;
                        mixed |= lastLayer != null;
                        lastLayer = layers.computeIfAbsent(new Key(preview.design, key), k -> new Layer());
                        lastLayer.resident = true;
                    }
                    lastArea = area;
                    lastLayer.include(area, cell.pos.getY());
                    cell.layer = lastLayer;
                    cell.layerNeighbors = null;
                    if (cell.removal()) {
                        if (removed == null) {
                            removed = removals.computeIfAbsent(preview.design, k -> new HashMap<>());
                        }
                        removed.put(cell.pos, cell);
                    }
                }
                index(preview, mixed);
            }
        }

        for (var removed : removals.values()) {
            for (var cell : removed.values()) {
                cell.edges = Preview.edgeMask(cell, removed);
            }
        }
        layers.values().removeIf(layer -> layer.area == null);
        for (var layer : layers.values()) {
            if (layer.top != Integer.MAX_VALUE) {
                layer.top = layer.top >= layer.max ? Integer.MAX_VALUE : Math.max(layer.min, layer.top);
            }
        }
    }

    private static void index(Preview preview, boolean mixed) {
        Map<BlockPos, Preview.Cell> positions = null;
        if (mixed) {
            positions = HashMap.newHashMap(preview.cells.size());
            for (var cell : preview.cells) {
                positions.put(cell.pos, cell);
            }
        }
        // Only faces that the original window culled can be exposed by a layer change.
        var neighborPos = mixed ? new BlockPos.MutableBlockPos() : null;
        for (var section : preview.sections()) {
            section.cut = null;
            if (!mixed && section.visible(false).size() == section.cells.size()) {
                continue;
            }
            SectionCut cut = null;
            for (var cell : section.cells) {
                if (cell.hiddenFaces == 0) {
                    continue;
                }

                boolean interior = cell.hiddenFaces == 63 && cell.edges == 0;
                int y = cell.pos.getY();
                if (interior && cut == null) {
                    cut = new SectionCut(y);
                    section.cut = cut;
                }

                Layer[] adjacent = null;
                if (mixed) {
                    for (var direction : DIRECTIONS) {
                        int face = direction.ordinal();
                        if ((cell.hiddenFaces & 1 << face) == 0) {
                            continue;
                        }
                        neighborPos.set(cell.pos.getX() + direction.getStepX(), y + direction.getStepY(),
                                cell.pos.getZ() + direction.getStepZ());
                        var layer = positions.get(neighborPos).layer;
                        if (layer == cell.layer) {
                            continue;
                        }
                        if (adjacent == null) {
                            adjacent = new Layer[DIRECTIONS.length];
                            cell.layerNeighbors = adjacent;
                        }
                        adjacent[face] = layer;
                        if (interior) {
                            if (cut.seams == null) {
                                cut.seams = new HashMap<>();
                            }
                            var seam = new Seam(cell.layer, layer, direction.getStepY());
                            cut.seams.computeIfAbsent(seam, ignored -> new Levels()).any |= 1 << (y - cut.baseY);
                        }
                    }
                }
                if (interior) {
                    var levels = cut.tops.computeIfAbsent(cell.layer, ignored -> new Levels());
                    int bit = 1 << (y - cut.baseY);
                    levels.any |= bit;
                    if (adjacent == null || adjacent[UP] == null) {
                        levels.continuous |= bit;
                    }
                }
            }
        }
    }
}
