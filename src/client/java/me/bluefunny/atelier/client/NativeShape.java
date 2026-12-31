package me.bluefunny.atelier.client;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.function.IntConsumer;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.moulberry.axiom.render.regions.ChunkedBlockRegion;
import com.moulberry.axiom.tools.shape.ShapeCalculation;

import org.joml.Quaternionf;
import org.joml.Vector3f;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;

import me.bluefunny.atelier.geometry.ShapeMask;
import me.bluefunny.atelier.protocol.Values;

public final class NativeShape {
    public static final int MAX_RASTER_CELLS = 131_072;
    public static final int MAX_OUTPUT_BLOCKS = 32_768;
    private static final int MASK_WINDOW_CELLS = 32_768;

    private NativeShape() {
    }

    public static List<BlockPos> calculate(JsonObject args) {
        var region = calculateRegion(args, null);
        int count = region.count();
        if (count > MAX_OUTPUT_BLOCKS) {
            throw new IllegalArgumentException("Shape emits " + count + " blocks (limit "
                    + MAX_OUTPUT_BLOCKS + " for immediate output); use a budgeted build");
        }
        return cells(region);
    }

    /** A budgeted caller reserves candidate visits separately from subsequent writes. */
    public static List<BlockPos> calculate(JsonObject args, IntConsumer reserveCandidates) {
        return cells(calculateRegion(args, reserveCandidates));
    }

    /** Encode one native calculation as disjoint wire windows, in the original Y, Z, X cell order. */
    public static List<JsonObject> masks(JsonObject args) {
        var region = calculateRegion(args, null);
        if (region.count() == 0) {
            throw new IllegalArgumentException("Axiom produced an empty shape");
        }
        var min = region.min();
        var max = region.max();
        int width = max.getX() - min.getX() + 1;
        int plane = width * (max.getZ() - min.getZ() + 1);
        int height = max.getY() - min.getY() + 1;
        int rows = MASK_WINDOW_CELLS / plane;
        var windows = new BitSet[Math.ceilDiv(height, rows)];
        region.forEachEntry((x, y, z, state) -> {
            int localY = y - min.getY();
            int window = localY / rows;
            if (windows[window] == null) {
                windows[window] = new BitSet();
            }
            windows[window].set(localY % rows * plane + (z - min.getZ()) * width + x - min.getX());
        });

        var result = new ArrayList<JsonObject>(windows.length);
        for (int i = 0; i < windows.length; i++) {
            if (windows[i] != null) {
                int first = i * rows;
                var bounds = BlockBox.of(
                        new BlockPos(min.getX(), min.getY() + first, min.getZ()),
                        new BlockPos(max.getX(), min.getY() + Math.min(first + rows, height) - 1, max.getZ()));
                result.add(ShapeMask.encode(bounds, windows[i]));
            }
        }
        return Collections.unmodifiableList(result);
    }

    private static List<BlockPos> cells(ChunkedBlockRegion region) {
        var positions = new ArrayList<BlockPos>(region.count());
        region.forEachEntry((x, y, z, state) -> positions.add(new BlockPos(x, y, z)));
        positions.sort(Comparator.<BlockPos>comparingInt(BlockPos::getY).thenComparingInt(BlockPos::getZ)
                .thenComparingInt(BlockPos::getX));
        return Collections.unmodifiableList(positions);
    }

    private static ChunkedBlockRegion calculateRegion(JsonObject args, IntConsumer reserveCandidates) {
        if (!Minecraft.getInstance().isSameThread()) {
            throw new IllegalStateException("Native shapes must be calculated on the client thread");
        }
        if (args == null) {
            throw new IllegalArgumentException("Shape arguments are required");
        }

        BlockPos center = Values.point(args, "center");
        int type = switch (Values.required(args, "type")) {
            case "sphere" -> 0;
            case "cuboid" -> 1;
            case "octahedron" -> 2;
            case "cylinder" -> 3;
            case "supersphere" -> 4;
            case "supercylinder" -> 5;
            case "capsule" -> 6;
            case "tube" -> 7;
            case "cone" -> 8;
            case "pyramid" -> 9;
            case "torus" -> 10;
            case "dodecahedron" -> 11;
            case "icosahedron" -> 12;
            default -> throw new IllegalArgumentException("Unsupported native shape type");
        };

        JsonElement sizeElement = args.get("size");
        if (sizeElement == null || !sizeElement.isJsonArray() || sizeElement.getAsJsonArray().size() != 3) {
            throw new IllegalArgumentException("size must be [x,y,z]");
        }
        JsonArray size = sizeElement.getAsJsonArray();
        float x = number(size.get(0), "size", 1, 64);
        float y = number(size.get(1), "size", 1, 64);
        float z = number(size.get(2), "size", 1, 64);
        float yaw = number(args, "yaw", 0, -360, 360);
        float ringH = number(args, "ringH", 2, 1, 64);
        float ringV = number(args, "ringV", 2, 1, 64);
        float cap = number(args, "capHeight", 1, 0, 1);
        float rounding = number(args, "coneRounding", 0, 0, 1);
        float thickness = number(args, "thickness", 1, 1, 64);
        float exponent = number(args, "exponent", 2, 0.5f, 20);
        if ((args.has("ringH") || args.has("ringV")) && type != 10
                || args.has("capHeight") && type != 6 || args.has("coneRounding") && type != 8
                || args.has("thickness") && type != 7
                || args.has("exponent") && type != 4 && type != 5) {
            throw new IllegalArgumentException("A shape parameter does not apply to this type");
        }

        var rotation = new Quaternionf().rotationY((float) Math.toRadians(yaw));
        float rasterX = type == 10 ? Math.max(x, ringH) : x;
        float rasterY = type == 10 ? ringV : y;
        float rasterZ = type == 10 ? Math.max(z, ringH) : z;
        BlockPos extent = rasterExtent(rotation, rasterX, rasterY, rasterZ);
        long volume = (2L * extent.getX() + 1) * (2L * extent.getY() + 1) * (2L * extent.getZ() + 1);
        if (volume > MAX_RASTER_CELLS) {
            throw new IllegalArgumentException("Axiom's synchronous shape raster needs " + volume
                    + " candidate cells (limit " + MAX_RASTER_CELLS + "); output windows cannot reduce this work");
        }

        if (Math.abs((long) center.getX()) + extent.getX() > 29999999L
                || Math.abs((long) center.getZ()) + extent.getZ() > 29999999L
                || (long) center.getY() - extent.getY() < -2048
                || (long) center.getY() + extent.getY() > 2047) {
            throw new IllegalArgumentException("Shape exceeds supported coordinate limits");
        }

        var shape = new ShapeCalculation();
        shape.shapeCategory = 0;
        shape.shapeType = type;
        shape.targetPosition = center;
        shape.blockState = Blocks.STONE.defaultBlockState();
        shape.centerEvenDiameters = Values.flag(args, "centerEvenDiameters", true);
        shape.hollow = Values.flag(args, "hollow", false);
        shape.metaballRange = 0;
        shape.cutoffAmount = 0;
        shape.pivotFromBase = false;
        shape.rotationQuaternion = rotation;
        shape.sizeX = x;
        shape.sizeY = y;
        shape.sizeZ = z;
        shape.ringH = ringH;
        shape.ringV = ringV;
        shape.capHeight = cap;
        shape.coneRounding = rounding;
        shape.thickness = thickness;
        shape.exponent = exponent;

        if (reserveCandidates != null) {
            reserveCandidates.accept((int) volume);
        }
        return shape.calculate();
    }

    private static BlockPos rasterExtent(Quaternionf rotation, float x, float y, float z) {
        float rx = (float) Math.ceil((x - 1) / 2);
        float ry = (float) Math.ceil((y - 1) / 2);
        float rz = (float) Math.ceil((z - 1) / 2);
        float maxX = 0;
        float maxY = 0;
        float maxZ = 0;
        var corner = new Vector3f();
        // Axiom 6.2 visits both endpoints of the inverse-rotated, ceiled bounds.
        for (int sx = -1; sx <= 1; sx += 2) {
            for (int sy = -1; sy <= 1; sy += 2) {
                for (int sz = -1; sz <= 1; sz += 2) {
                    rotation.transformInverse(corner.set(sx * rx, sy * ry, sz * rz));
                    maxX = Math.max(maxX, Math.abs(corner.x));
                    maxY = Math.max(maxY, Math.abs(corner.y));
                    maxZ = Math.max(maxZ, Math.abs(corner.z));
                }
            }
        }

        return new BlockPos((int) Math.ceil(maxX), (int) Math.ceil(maxY), (int) Math.ceil(maxZ));
    }

    private static float number(JsonObject args, String key, float fallback, float min, float max) {
        return args.has(key) ? number(args.get(key), key, min, max) : fallback;
    }

    private static float number(JsonElement value, String key, float min, float max) {
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) {
            throw new IllegalArgumentException(key + " must be a number");
        }
        double n = value.getAsDouble();
        if (!Double.isFinite(n) || n < min || n > max) {
            throw new IllegalArgumentException(key + " is outside the supported range");
        }

        return (float) n;
    }
}
