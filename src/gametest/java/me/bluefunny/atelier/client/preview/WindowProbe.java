package me.bluefunny.atelier.client.preview;

import java.util.Map;
import java.util.Properties;

import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;

import me.bluefunny.atelier.client.ui.Workspace;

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

    // Change the live fixture without saving its preference file.
    public static String selectionPreference(Workspace workspace, String key, String value) {
        try {
            var access = Workspace.class.getDeclaredField("settings");
            access.setAccessible(true);
            var settings = (Properties) access.get(workspace);
            return (String) (value == null ? settings.remove(key) : settings.setProperty(key, value));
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
                for (var part : preview.coverage.parts) {
                    count += part.mask.cardinality();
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
            if (p.coverage != null && p.coverage.bounds.contains(pos.getCenter())) {
                int slot = SectionPos.sectionRelativePos(pos);
                for (var part : p.coverage.parts) {
                    if (part.mask.get(slot) && part.layer != null) {
                        return part.layer.ceiling;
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
