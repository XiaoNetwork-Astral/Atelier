package me.bluefunny.atelier.camera;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.BiPredicate;

import net.minecraft.world.phys.Vec3;

import me.bluefunny.atelier.camera.RasterCamera.View;

/** Projected detail measured in the most compressed direction on actual model faces. */
public final class SurfaceQuality {
    public record Face(Vec3 center, Vec3 normal, double area) {
    }

    public record Footprint(double shortAxis, double area) {
    }

    public record Estimate(double density, int seen) {
    }

    private SurfaceQuality() {
    }

    public static Estimate measure(View view, List<Face> faces, BiPredicate<Vec3, Vec3> visible, boolean side) {
        var sizes = new ArrayList<Footprint>();
        double total = 0;
        for (var face : faces) {
            if (side && Math.abs(face.normal().y) > 0.9) {
                continue;
            }

            var size = footprint(view, face);
            if (size.area <= 0) {
                continue;
            }
            var start = face.center.add(face.normal.scale(0.01));
            var end = view.orthoWidth() > 0
                    ? start.subtract(view.orientation().forward()
                            .scale(start.subtract(view.eye()).dot(view.orientation().forward())))
                    : view.eye();
            if (visible.test(start, end)) {
                sizes.add(size);
                total += size.area;
            }
        }
        // A thin silhouette should not dictate the budget for the entire picture.
        sizes.sort(Comparator.comparingDouble(Footprint::shortAxis));
        double threshold = total * 0.25;
        for (var size : sizes) {
            threshold -= size.area;
            if (threshold <= 0) {
                return new Estimate(size.shortAxis, sizes.size());
            }
        }

        return new Estimate(0, 0);
    }

    public static Footprint footprint(View view, Face face) {
        var axes = view.orientation();
        var delta = face.center.subtract(view.eye());
        double depth = delta.dot(axes.forward());
        if (depth < RasterCamera.NEAR) {
            return new Footprint(0, 0);
        }

        double u = delta.dot(axes.right());
        double v = delta.dot(axes.up());
        double scale = view.scale() / (view.orthoWidth() > 0 ? 1 : depth);
        double x = view.width() * 0.5 + scale * u;
        double y = view.height() * 0.5 - scale * v;
        if (x < 0 || y < 0 || x >= view.width() || y >= view.height()) {
            return new Footprint(0, 0);
        }

        double nx = face.normal.dot(axes.right());
        double ny = face.normal.dot(axes.up());
        double nz = face.normal.dot(axes.forward());
        double a = view.orthoWidth() > 0 ? 0 : u / depth;
        double b = view.orthoWidth() > 0 ? 0 : v / depth;
        double facing = -(nz + a * nx + b * ny);
        if (facing <= 1e-8) {
            return new Footprint(0, 0);
        }
        // Restrict the perspective Jacobian to the face's tangent plane. The two singular
        // values describe projected lengths per block. Their product is projected area.
        double dx = nx - a * nz;
        double dy = ny - b * nz;
        double xx = 1 + a * a - dx * dx;
        double yy = 1 + b * b - dy * dy;
        double xy = a * b - dx * dy;
        double major = Math.sqrt(0.5 * (xx + yy + Math.hypot(xx - yy, 2 * xy)));
        return new Footprint(scale * facing / major, scale * scale * facing * face.area);
    }
}
