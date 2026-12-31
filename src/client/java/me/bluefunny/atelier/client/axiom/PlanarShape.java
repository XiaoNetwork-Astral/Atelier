package me.bluefunny.atelier.client.axiom;

import java.awt.BasicStroke;
import java.awt.geom.Path2D;
import java.util.LinkedHashMap;
import java.util.Map;

import com.google.gson.JsonObject;

import org.joml.Quaternionf;
import org.joml.Vector3f;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;

import me.bluefunny.atelier.protocol.Values;

final class PlanarShape {
    private static final double TAU = 2 * Math.PI;
    private static final double EPSILON = 1e-5;

    private PlanarShape() {
    }

    static Map<BlockPos, BlockState> raster(Canvas canvas, JsonObject cfg, String type, BlockPos center,
            double width, double height, double depth, Quaternionf rotation, BlockState block) {
        if (height != 1) {
            throw new IllegalArgumentException("Planar shape size must be [x,1,z]");
        }
        if (cfg.has("ringH") || cfg.has("ringV") || cfg.has("capHeight") || cfg.has("coneRounding")
                || cfg.has("thickness") && !type.equals("spiral")
                || cfg.has("exponent") && !type.equals("superellipse")
                || cfg.has("sides") && !type.equals("polygon") || cfg.has("turns") && !type.equals("spiral")) {
            throw new IllegalArgumentException("A shape parameter does not apply to type " + type);
        }
        if (Canvas.number(cfg, "cutoff", 0, 0, 1) > 0) {
            throw new IllegalArgumentException("cutoff is not supported for planar shapes");
        }
        boolean hollow = Values.flag(cfg, "hollow", false);
        if (hollow && type.equals("spiral")) {
            throw new IllegalArgumentException("Spirals are already a stroke; hollow is not supported");
        }
        // The local base and center coincide for a plane.
        Values.flag(cfg, "pivotFromBase", false);
        boolean centered = Values.flag(cfg, "centerEvenDiameters", true);
        double shiftX = centered && width % 2 == 0 ? .5 : 0;
        double shiftZ = centered && depth % 2 == 0 ? .5 : 0;
        double rx = width / 2, rz = depth / 2;
        var mask = new Footprint(rx, rz, profile(cfg, type, rx, rz));
        requireCoordinates(center.getX(), center.getY(), center.getZ());

        // Intersect rays parallel to the dominant normal axis with the local X/Z plane.
        // Round only along that axis so a tilted plane stays one layer per projected cell.
        var u = rotation.transformInverse(new Vector3f(1, 0, 0));
        var n = rotation.transformInverse(new Vector3f(0, 1, 0));
        var v = rotation.transformInverse(new Vector3f(0, 0, 1));
        int dropped = Math.abs(n.x) > Math.abs(n.y) ? 0 : 1;
        if (Math.abs(n.z) > Math.abs(n.get(dropped))) {
            dropped = 2;
        }
        int a = (dropped + 1) % 3, b = (dropped + 2) % 3;
        double ua = u.get(a), ub = u.get(b), ud = u.get(dropped);
        double va = v.get(a), vb = v.get(b), vd = v.get(dropped);
        double na = n.get(a) / (double) n.get(dropped), nb = n.get(b) / (double) n.get(dropped);
        double originA = shiftX * ua + shiftZ * va, originB = shiftX * ub + shiftZ * vb;
        double extentA = rx * Math.abs(ua) + rz * Math.abs(va), extentB = rx * Math.abs(ub) + rz * Math.abs(vb);
        int loA = (int) Math.ceil(originA - extentA - EPSILON), hiA = (int) Math.floor(originA + extentA + EPSILON);
        int loB = (int) Math.ceil(originB - extentB - EPSILON), hiB = (int) Math.floor(originB + extentB + EPSILON);
        canvas.cost((hiA - loA + 1) * (hiB - loB + 1));

        var positions = new LinkedHashMap<BlockPos, BlockState>();
        for (int i = loA; i <= hiA; i++) {
            for (int j = loB; j <= hiB; j++) {
                double d = -na * i - nb * j;
                double x = ua * i + ub * j + ud * d - shiftX;
                double z = va * i + vb * j + vd * d - shiftZ;
                if (!mask.contains(x, z) || hollow && mask.contains(x - 1, z) && mask.contains(x + 1, z)
                        && mask.contains(x, z - 1) && mask.contains(x, z + 1)) {
                    continue;
                }
                int k = (int) Math.round(d);
                int bx = center.getX() + (dropped == 0 ? k : a == 0 ? i : j);
                int by = center.getY() + (dropped == 1 ? k : a == 1 ? i : j);
                int bz = center.getZ() + (dropped == 2 ? k : a == 2 ? i : j);
                requireCoordinates(bx, by, bz);
                positions.put(new BlockPos(bx, by, bz), block);
            }
        }
        return positions;
    }

    private static void requireCoordinates(int x, int y, int z) {
        if (x < -29999999 || x > 29999999 || z < -29999999 || z > 29999999 || y < -2048 || y > 2047) {
            throw new IllegalArgumentException("Shape exceeds supported coordinate limits");
        }
    }

    private static Profile profile(JsonObject cfg, String type, double rx, double rz) {
        return switch (type) {
            case "rectangle" -> (x, z) -> true;
            case "disk" -> (x, z) -> ellipse(x / rx, z / rz);
            case "polygon" -> polygon(Values.integer(cfg, "sides", 6, 3, 32), rx, rz);
            case "superellipse" -> {
                double exponent = Canvas.number(cfg, "exponent", 2, .5, 20);
                yield exponent == 2
                        ? (x, z) -> ellipse(x / rx, z / rz)
                        : (x, z) -> Math.pow(Math.abs(x / rx), exponent) + Math.pow(Math.abs(z / rz), exponent) <= 1
                                + EPSILON;
            }
            case "spiral" -> spiral(Canvas.number(cfg, "turns", 1, .25, 8),
                    (float) Canvas.number(cfg, "thickness", 1, 1, 64), rx, rz);
            default -> throw new IllegalArgumentException("Unsupported planar shape type " + type);
        };
    }

    private static boolean ellipse(double x, double z) {
        return x * x + z * z <= 1 + EPSILON;
    }

    private static Profile polygon(int sides, double rx, double rz) {
        double step = TAU / sides;
        double limit = Math.cos(step / 2);
        var normals = new double[2 * sides];
        for (int i = 0; i < sides; i++) {
            double angle = (i + .5) * step;
            normals[2 * i] = Math.cos(angle);
            normals[2 * i + 1] = Math.sin(angle);
        }
        return (x, z) -> {
            double u = x / rx, v = z / rz;
            int edge = Math.floorMod((int) Math.floor(Math.atan2(v, u) / step), sides) * 2;
            return u * normals[edge] + v * normals[edge + 1] <= limit + EPSILON;
        };
    }

    private static Profile spiral(double turns, float thickness, double rx, double rz) {
        // At most 32 blocks of radius; 64 chords per turn keep the curve within a small fraction of a block.
        int steps = (int) Math.ceil(64 * turns);
        var path = new Path2D.Double(Path2D.WIND_NON_ZERO, steps + 1);
        path.moveTo(0, 0);
        for (int i = 1; i <= steps; i++) {
            double t = i / (double) steps, angle = t * turns * TAU;
            path.lineTo(t * rx * Math.cos(angle), t * rz * Math.sin(angle));
        }
        var stroke = new BasicStroke(thickness, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND).createStrokedShape(path);
        return (x, z) -> ellipse(x / rx, z / rz) && stroke.contains(x, z);
    }

    private record Footprint(double rx, double rz, Profile profile) {
        boolean contains(double x, double z) {
            // Give exact ties to the lower edge. The optional half-cell offset centers even diameters.
            return x >= -rx - EPSILON && x < rx - EPSILON && z >= -rz - EPSILON && z < rz - EPSILON
                    && profile.contains(x, z);
        }
    }

    @FunctionalInterface
    private interface Profile {
        boolean contains(double x, double z);
    }
}
