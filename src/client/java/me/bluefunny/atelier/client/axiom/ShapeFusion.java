package me.bluefunny.atelier.client.axiom;

import com.moulberry.axiom.render.regions.ChunkedBlockRegion;
import com.moulberry.axiom.tools.shape.ShapeCalculation;

import org.joml.Vector3d;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.NativeShape;

/** The two native fusion samplers may access only the source snapshot for this calculation. */
public final class ShapeFusion {
    private static final ThreadLocal<Sampling> CURRENT = new ThreadLocal<>();

    private ShapeFusion() {
    }

    static ChunkedBlockRegion calculate(Canvas canvas, ShapeCalculation shape) {
        int range = shape.metaballRange * 2;
        int extra = (int) Math.ceil(Math.sqrt(range * (range - 1) / 2.0F)) + 1;
        boolean torus = shape.shapeType == 10;
        float x = torus ? Math.max(shape.sizeX, shape.ringH) : shape.sizeX;
        float y = torus ? shape.ringV : shape.sizeY;
        float z = torus ? Math.max(shape.sizeZ, shape.ringH) : shape.sizeZ;
        var rotation = shape.rotationQuaternion;
        var radius = Geometry.rotatedExtent(rotation, expandedRadius(x, extra), expandedRadius(y, extra),
                expandedRadius(z, extra));
        long width = 2L * radius.getX() + 1, height = 2L * radius.getY() + 1, depth = 2L * radius.getZ() + 1;
        long cells = width * height * depth;
        if (cells > NativeShape.MAX_RASTER_CELLS) {
            throw new IllegalArgumentException("Shape fusion needs " + cells + " candidate cells (limit "
                    + NativeShape.MAX_RASTER_CELLS + ")");
        }

        var target = shape.targetPosition;
        long cx = target.getX(), cy = target.getY(), cz = target.getZ();
        // Match ShapeCalculation's rounded world-space pivot, not a taller symmetric local box.
        if (shape.pivotFromBase) {
            var vector = new Vector3d(0, Math.floor((y - 1.0F) / 2.0F), 0);
            rotation.transformInverse(vector);
            var pivot = BlockPos.containing(vector.x + 0.5, vector.y + 0.5, vector.z + 0.5);
            cx += pivot.getX();
            cy += pivot.getY();
            cz += pivot.getZ();
        }
        if (Math.abs(cx) + radius.getX() > 29999999L || Math.abs(cz) + radius.getZ() > 29999999L
                || cy - radius.getY() < -2048 || cy + radius.getY() > 2047) {
            throw new IllegalArgumentException("Shape fusion exceeds supported coordinate limits");
        }
        var dimension = AtelierClient.workLevel();
        if (dimension == null) {
            throw new IllegalStateException("Shape fusion requires a loaded work dimension");
        }
        if (cy - radius.getY() < dimension.getMinBuildHeight()
                || cy + radius.getY() > dimension.getMaxBuildHeight() - 1) {
            throw new IllegalArgumentException("Shape fusion sampling exceeds the work dimension's build height");
        }
        var min = new BlockPos((int) cx - radius.getX(), (int) cy - radius.getY(), (int) cz - radius.getZ());
        var max = new BlockPos((int) cx + radius.getX(), (int) cy + radius.getY(), (int) cz + radius.getZ());
        var bounds = canvas.inside(BlockBox.of(min, max));

        // The analytical kernels traverse one padded distance field and then rasterize. The shared
        // metaball kernel traverses two padded fields. Reserve up to one write per candidate as well.
        boolean twoFields = switch (shape.shapeType) {
            case 0, 1, 2, 3, 7, 8 -> false;
            default -> true;
        };
        long padded = (width + 2) * (height + 2) * (depth + 2);
        long work = twoFields ? 4 * cells + 2 * padded : 3 * cells + padded;
        canvas.requireCost(work + cells);
        canvas.cost((int) work);

        return EditorInput.run(canvas, shape.blockState, null, () -> {
            var sampling = new Sampling(canvas, EditorInput.current(), bounds, twoFields, (int) cells);
            CURRENT.set(sampling);
            try {
                var region = shape.calculate();
                if (sampling.remaining != 0) {
                    throw new IllegalStateException("Native shape fusion did not consume the bounded snapshot");
                }
                return region;
            } finally {
                CURRENT.remove();
            }
        });
    }

    private static int expandedRadius(float diameter, int extra) {
        return (int) Math.ceil((diameter - 1.0F) / 2.0F + extra);
    }

    public static Level chamfer(Level level, int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        var sampling = CURRENT.get();
        if (sampling == null) {
            return level;
        }
        sampling.begin(false, minX, minY, minZ, maxX, maxY, maxZ);
        return null;
    }

    public static Level metaball(Level level, BlockPos center, int rx, int ry, int rz) {
        var sampling = CURRENT.get();
        if (sampling == null) {
            return level;
        }
        long x = center.getX(), y = center.getY(), z = center.getZ();
        sampling.begin(true, x - rx, y - ry, z - rz, x + rx, y + ry, z + rz);
        return null;
    }

    public static BlockState sample(Level level, BlockPos pos) {
        var sampling = CURRENT.get();
        if (sampling == null) {
            return level.getBlockState(pos);
        }
        // The sampler's Level argument is deliberately removed at entry. Any unredirected read
        // fails even if the native implementation gains another call site.
        if (level != null || !sampling.started || sampling.remaining == 0 || !sampling.bounds.contains(pos)) {
            throw new IllegalStateException("Native shape fusion attempted an unapproved terrain read at "
                    + pos.toShortString());
        }
        if (sampling.canvas.known(pos)) {
            var state = sampling.input.source().apply(pos);
            if (!state.is(Blocks.VOID_AIR)) {
                sampling.remaining--;
                return state;
            }
        }
        throw new IllegalArgumentException("Unknown terrain for shape fusion at " + pos.toShortString()
                + "; include a complete sampling area in from/to");
    }

    private static final class Sampling {
        final Canvas canvas;
        final EditorInput input;
        final BlockBox bounds;
        final boolean twoFields;
        int remaining;
        boolean started;

        Sampling(Canvas canvas, EditorInput input, BlockBox bounds, boolean twoFields, int remaining) {
            this.canvas = canvas;
            this.input = input;
            this.bounds = bounds;
            this.twoFields = twoFields;
            this.remaining = remaining;
        }

        void begin(boolean two, long minX, long minY, long minZ, long maxX, long maxY, long maxZ) {
            var min = bounds.min();
            var max = bounds.max();
            if (started || two != twoFields || minX != min.getX() || minY != min.getY() || minZ != min.getZ()
                    || maxX != max.getX() || maxY != max.getY() || maxZ != max.getZ()) {
                throw new IllegalStateException("Native shape fusion sampling does not match its validated bounds");
            }
            started = true;
        }
    }
}
