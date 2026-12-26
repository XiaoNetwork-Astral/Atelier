package me.bluefunny.atelier.client.preview;

import java.util.Map;

import net.minecraft.core.BlockPos;

public final class WindowProbe {
    private final Map<String, Preview> previews;

    public WindowProbe(PreviewRenderer renderer) {
        try {
            var access = PreviewRenderer.class.getDeclaredField("previews");
            access.setAccessible(true);
            @SuppressWarnings("unchecked")
            var map = (Map<String, Preview>) access.get(renderer);
            previews = map;
        } catch (ReflectiveOperationException error) {
            throw new AssertionError(error);
        }
    }

    public int resident() {
        int count = 0;
        for (var preview : previews.values()) {
            if (preview.projection) {
                count += preview.cells.size();
            }
        }

        return count;
    }

    public long overview() {
        long count = 0;
        for (var preview : previews.values()) {
            if (preview.coverage != null) {
                for (var span : preview.coverage.spans) {
                    count += (long) (span.box.getXsize() * span.box.getYsize() * span.box.getZsize());
                }
            }
        }

        return count;
    }

    public double ceiling(BlockPos pos) {
        for (var p : previews.values()) {
            if (p.projection) {
                for (var cell : p.cells) {
                    if (cell.pos.equals(pos) && cell.layer != null) {
                        return cell.layer.ceiling;
                    }
                }
            }
        }

        return Double.NaN;
    }

    public double overviewCeiling(BlockPos pos) {
        for (var p : previews.values()) {
            if (p.coverage != null) {
                for (var span : p.coverage.spans) {
                    if (span.box.contains(pos.getCenter()) && span.layer != null) {
                        return span.layer.ceiling;
                    }
                }
            }
        }

        return Double.NaN;
    }

    public boolean loaded(BlockPos pos) {
        return !Double.isNaN(ceiling(pos));
    }
}
