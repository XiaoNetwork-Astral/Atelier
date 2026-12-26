package me.bluefunny.atelier.client;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.moulberry.axiom.tools.shape.ShapeCalculation;

import org.joml.Quaternionf;
import org.joml.Vector3f;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;

import me.bluefunny.atelier.protocol.Values;

public final class NativeShape {
    public static final int MAX_RASTER_CELLS = 131_072;
    public static final int MAX_OUTPUT_BLOCKS = 32_768;

    private NativeShape() {
    }

    public static List<BlockPos> calculate(JsonObject args) {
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
            throw new IllegalArgumentException("Shape raster bounds need " + volume + " candidate cells (limit "
                    + MAX_RASTER_CELLS + "); reduce size or change yaw");
        }

        if (Math.abs((long) center.getX()) + extent.getX() > 29999999L
                || Math.abs((long) center.getZ()) + extent.getZ() > 29999999L
                || Math.abs((long) center.getY()) + extent.getY() > 2047L) {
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

        var region = shape.calculate();
        if (region.count() > MAX_OUTPUT_BLOCKS) {
            throw new IllegalArgumentException("Shape emits " + region.count() + " blocks (limit "
                    + MAX_OUTPUT_BLOCKS + "); reduce its size");
        }

        List<BlockPos> positions = new ArrayList<>();
        region.forEachEntry((px, py, pz, state) -> positions.add(new BlockPos(px, py, pz)));
        positions.sort(Comparator.<BlockPos>comparingInt(BlockPos::getY).thenComparingInt(BlockPos::getZ)
                .thenComparingInt(BlockPos::getX));
        return List.copyOf(positions);
    }

    private static BlockPos rasterExtent(Quaternionf rotation, float x, float y, float z) {
        float rx = (float) Math.ceil((x - 1) / 2);
        float ry = (float) Math.ceil((y - 1) / 2);
        float rz = (float) Math.ceil((z - 1) / 2);
        float maxX = 0;
        float maxY = 0;
        float maxZ = 0;
        var corner = new Vector3f();
        // Axiom bounds the loop by its inverse-rotated raster corners. Leave room for center rounding.
        for (int sx : new int[]{-1, 1}) {
            for (int sy : new int[]{-1, 1}) {
                for (int sz : new int[]{-1, 1}) {
                    rotation.transformInverse(corner.set(sx * rx, sy * ry, sz * rz));
                    maxX = Math.max(maxX, Math.abs(corner.x));
                    maxY = Math.max(maxY, Math.abs(corner.y));
                    maxZ = Math.max(maxZ, Math.abs(corner.z));
                }
            }
        }

        return new BlockPos((int) Math.ceil(maxX) + 2, (int) Math.ceil(maxY) + 2, (int) Math.ceil(maxZ) + 2);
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
