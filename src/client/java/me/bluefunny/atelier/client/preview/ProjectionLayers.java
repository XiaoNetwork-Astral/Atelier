package me.bluefunny.atelier.client.preview;

import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import me.bluefunny.atelier.client.Anchors;
import me.bluefunny.atelier.client.Design;

final class ProjectionLayers {
    private record Key(Design design, Object area) {
    }

    private final Map<Key, Layer> layers = new HashMap<>();
    private List<Anchors.Anchor> snapshot = List.of();
    boolean dirty = true;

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

            area = area == null ? box : area.minmax(box);
            min = Math.min(min, y);
            max = Math.max(max, y);
        }

        boolean partial() {
            return top != Integer.MAX_VALUE || Double.isFinite(ceiling);
        }

        void step(int by, Vec3 eye, long now) {
            if (!resident || area.distanceToSqr(eye) > 64) {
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
        dirty = true;
        snapshot = List.of();
    }

    void step(int by, Vec3 eye) {
        long now = System.nanoTime();
        layers.forEach((key, layer) -> {
            if (key.design() == null || key.design().projectionVisible()) {
                layer.step(by, eye, now);
            }
        });
    }

    void update(Anchors anchors, Collection<Preview> previews, long now) {
        var entries = anchors.entries();
        if (dirty || !entries.equals(snapshot)) {
            rebuild(entries, previews);
            snapshot = List.copyOf(entries);
            dirty = false;
        }

        layers.values().forEach(l -> l.advance(now));
    }

    private void rebuild(List<Anchors.Anchor> entries, Collection<Preview> previews) {
        for (var layer : layers.values()) {
            layer.area = null;
            layer.resident = false;
            layer.min = Integer.MAX_VALUE;
            layer.max = Integer.MIN_VALUE;
        }

        Map<Design, List<Anchors.Anchor>> owners = new HashMap<>();
        Map<BlockPos, Preview.Cell> removed = new HashMap<>();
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
                    for (var span : preview.coverage.spans) {
                        Object key = span.owner == null ? preview.streamRoot : span.owner.id();
                        var area = span.owner == null ? span.box : span.owner.bounds().aabb();
                        span.layer = layers.computeIfAbsent(new Key(preview.design, key), k -> new Layer());
                        span.layer.resident = true;
                        span.layer.include(area, (int) span.box.minY);
                        span.layer.include(area, (int) span.box.maxY - 1);
                    }
                }

                for (var cell : preview.cells) {
                    Object key = preview.streamRoot == null ? preview : preview.streamRoot;
                    AABB area = cell.box;
                    for (var anchor : regions) {
                        if (anchor.bounds().contains(cell.pos)) {
                            key = anchor.id();
                            area = anchor.bounds().aabb();
                            break;
                        }
                    }

                    Layer layer = layers.computeIfAbsent(new Key(preview.design, key), k -> new Layer());
                    layer.resident = true;
                    layer.include(area, cell.pos.getY());
                    cell.layer = layer;
                    if (cell.removal()) {
                        removed.put(cell.pos, cell);
                    }
                }
            }
        }

        for (var cell : removed.values()) {
            cell.edges = Preview.edgeMask(cell, removed);
        }
        layers.values().removeIf(layer -> layer.area == null);
        for (var layer : layers.values()) {
            if (layer.top != Integer.MAX_VALUE) {
                layer.top = layer.top >= layer.max ? Integer.MAX_VALUE : Math.max(layer.min, layer.top);
            }
        }
    }
}
