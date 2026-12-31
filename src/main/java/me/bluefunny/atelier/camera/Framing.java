package me.bluefunny.atelier.camera;

import java.util.ArrayList;
import java.util.List;

import org.jetbrains.annotations.Nullable;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;

import me.bluefunny.atelier.camera.RasterCamera.View;

/** Fit a box or keep an explicit camera. Only the chosen angle gets a detailed surface estimate. */
public final class Framing {
    @FunctionalInterface
    public interface Terrain {
        /** Positive for an occluder, zero for clear, negative for missing data. */
        int sample(BlockPos pos);
    }

    public record Options(String view, String quality, @Nullable Vec3 eye, @Nullable Vec3 target,
            @Nullable Orientation rotation, double fov, double orthoWidth, int width, int height) {
        public Options(String view, String quality, Vec3 eye, Vec3 target, double fov, double orthoWidth,
                int width, int height) {
            this(view, quality, eye, target, null, fov, orthoWidth, width, height);
        }
    }

    public record Shot(View camera, Vec3 target, double pixelsPerBlock, SurfaceQuality.Estimate surfaces,
            double visible, double unknown, boolean clipped, int candidates, int rays) {
        public double detail() {
            return surfaces.seen() == 0 ? pixelsPerBlock : Math.min(pixelsPerBlock, surfaces.density());
        }
    }

    private static final int MAX_FACE_SAMPLES = 96;
    private static final int MAX_RAY_CELLS = 384;
    private static final int FACE_RAYS_PER_ANGLE = 5;
    private final BlockBox scene;
    private final BlockBox subject;
    private final Terrain terrain;
    private final Vec3 center;
    private final List<Vec3> corners = new ArrayList<>(8);
    private final List<SurfaceQuality.Face> faces;

    public Framing(BlockBox scene, BlockBox subject, Terrain terrain) {
        this(scene, subject, terrain, List.of());
    }

    public Framing(BlockBox scene, BlockBox subject, Terrain terrain, List<SurfaceQuality.Face> faces) {
        if (!scene.contains(subject.min()) || !scene.contains(subject.max())) {
            throw new IllegalArgumentException("Keep the focus inside the surveyed volume");
        }
        this.scene = scene;
        this.subject = subject;
        this.terrain = terrain;
        this.faces = faces.subList(0, Math.min(MAX_FACE_SAMPLES, faces.size()));
        var box = subject.aabb();
        center = box.getCenter();

        for (double x : new double[]{box.minX, box.maxX}) {
            for (double y : new double[]{box.minY, box.maxY}) {
                for (double z : new double[]{box.minZ, box.maxZ}) {
                    corners.add(new Vec3(x, y, z));
                }
            }
        }
    }

    public Shot choose(Options options) {
        var target = options.target == null ? center : options.target;
        var search = new Search();
        Orientation axes = options.rotation;
        if (axes == null) {
            axes = options.eye != null ? Orientation.look(target.subtract(options.eye)) : search.select(options.view);
        }

        double halfX = 0;
        double halfY = 0;
        double near = 0;
        double far = 0;
        for (var corner : corners) {
            var delta = corner.subtract(target);
            halfX = Math.max(halfX, Math.abs(delta.dot(axes.right())));
            halfY = Math.max(halfY, Math.abs(delta.dot(axes.up())));
            near = Math.max(near, -delta.dot(axes.forward()));
            far = Math.max(far, delta.dot(axes.forward()));
        }

        double aspect = options.width > 0 && options.height > 0
                ? (double) options.width / options.height
                : Math.clamp(halfX / halfY, 0.68, 1.95);
        double margin = options.view.equals("detail") ? 1.11 : 1.21;
        double tangent = Math.tan(Math.toRadians(options.fov) / 2);
        double ortho = options.orthoWidth;
        if (ortho == 0 && options.view.equals("plan")) {
            ortho = 2 * Math.max(halfX, halfY * aspect) * margin;
        }

        double distance = Math.max(near + 1, 2.5 / tangent);
        if (options.eye == null && ortho == 0) {
            for (var corner : corners) {
                var delta = corner.subtract(target);
                double extent = Math.max(Math.abs(delta.dot(axes.right())) / aspect, Math.abs(delta.dot(axes.up())));
                distance = Math.max(distance, extent * margin / tangent - delta.dot(axes.forward()));
            }
        }

        var eye = options.eye != null ? options.eye : target.subtract(axes.forward().scale(distance));
        if (options.rotation == null && options.eye == null) {
            axes = Orientation.look(target.subtract(eye));
        }
        double backDepth = Math.max(RasterCamera.NEAR, target.subtract(eye).dot(axes.forward()) + far);
        double span = ortho > 0 ? ortho : 2 * backDepth * tangent * aspect;
        var reference = new View(eye, axes, options.fov, ortho, (int) Math.round(1024 * aspect), 1024);
        int width = options.width;
        int height = options.height;
        var detail = new SurfaceQuality.Estimate(0, 0);
        if (width == 0 && height == 0) {
            int density = switch (options.quality) {
                case "draft" -> 16;
                case "auto" -> 38;
                case "detail" -> 64;
                default -> throw new IllegalArgumentException("Use auto, draft or detail quality");
            };

            double desired = Math.max(density == 16 ? 480 : 800, span * density);
            if (density != 16) {
                detail = SurfaceQuality.measure(reference, faces, (a, b) -> search.trace(a, b, true) == 0,
                        options.view.equals("side"));
                if (detail.seen() > 0) {
                    desired = Math.max(desired, reference.width() * density * 0.68 / detail.density());
                }
            }

            double cap = density == 16 ? 768 : 2048;
            double limit = Math.min(Math.min(cap, cap * aspect), Math.sqrt(2097152 * aspect));
            width = (int) (Math.min(limit, desired) / 8) * 8;
            height = Math.max(8, (int) (width / aspect / 8) * 8);
        } else if (width == 0) {
            width = (int) Math.round(height * aspect);
        } else if (height == 0) {
            height = (int) Math.round(width / aspect);
        }

        if (width < 1 || height < 1 || width > 2048 || height > 2048 || (long) width * height > 2097152) {
            throw new IllegalArgumentException("Keep resolution within 2048 per axis and 2097152 pixels");
        }
        var view = reference.resize(width, height);
        RasterCamera.validate(view);
        var measured = new SurfaceQuality.Estimate(detail.density() * view.scale() / reference.scale(), detail.seen());
        return new Shot(view, target, view.scale() / (ortho > 0 ? 1 : backDepth), measured,
                search.visible, search.unknown, clipped(view), search.candidates, search.rays);
    }

    private boolean clipped(View camera) {
        for (var corner : corners) {
            var delta = corner.subtract(camera.eye());
            var axes = camera.orientation();
            double depth = delta.dot(axes.forward());
            double factor = camera.scale() / (camera.orthoWidth() > 0 ? 1 : depth);
            if (depth < RasterCamera.NEAR || Math.abs(delta.dot(axes.right())) * factor > camera.width() * 0.5
                    || Math.abs(delta.dot(axes.up())) * factor > camera.height() * 0.5) {
                return true;
            }
        }

        return false;
    }

    private final class Search {
        private int candidates;
        private int rays;
        private double visible;
        private double unknown;
        private double best = Double.NEGATIVE_INFINITY;
        private Vec3 direction;

        Orientation select(String view) {
            boolean longZ = subject.sizeZ() >= subject.sizeX();
            switch (view) {
                case "plan" -> consider(0, 1, 0);
                case "north" -> consider(0, 0, -1);
                case "south" -> consider(0, 0, 1);
                case "east" -> consider(1, 0, 0);
                case "west" -> consider(-1, 0, 0);
                case "side" -> {
                    for (int sign : new int[]{1, -1}) {
                        consider(longZ ? sign : 0, 0.12, longZ ? 0 : sign);
                        consider(longZ ? sign : 0, 0.36, longZ ? 0 : sign);
                    }
                }

                case "auto", "overview", "detail" -> {
                    double rise = view.equals("overview") ? 1.2 : 0.75;
                    for (int x : new int[]{1, -1}) {
                        for (int z : new int[]{1, -1}) {
                            consider(longZ ? x : x * 0.58, rise, longZ ? z * 0.58 : z);
                        }
                    }

                    consider(1, rise * 0.55, 0);
                    consider(-1, rise * 0.55, 0);
                    consider(0, rise * 0.55, 1);
                    consider(0, rise * 0.55, -1);
                }

                default -> throw new IllegalArgumentException("Unknown camera view: " + view);
            }
            return Orientation.look(direction.scale(-1));
        }

        private void consider(double x, double y, double z) {
            candidates++;
            var outward = new Vec3(x, y, z).normalize();
            var eye = center.add(outward.scale(subject.aabb().getSize() * 3 + 1));
            var box = scene.aabb();
            var end = center.add(outward.scale(box.getXsize() + box.getYsize() + box.getZsize() + 1));
            int faceRays = 0;
            int blocked = 0;
            int missing = 0;
            double clarity = 0;
            // Stratify facing surfaces so one wall or roof cannot use the whole ray budget.
            for (int i = 0; i < FACE_RAYS_PER_ANGLE; i++) {
                SurfaceQuality.Face face = null;
                double facing = 0.12;
                for (int j = i; j < faces.size(); j += FACE_RAYS_PER_ANGLE) {
                    var current = faces.get(j);
                    double alignment = current.normal().dot(outward);
                    if (alignment > facing) {
                        face = current;
                        facing = alignment;
                    }
                }

                if (face == null) {
                    continue;
                }
                var start = face.center().add(face.normal().scale(0.02));
                var finish = outward.y > 0.999 ? start.add(outward.scale(eye.y - start.y)) : eye;
                int hit = trace(start, finish, true);
                faceRays++;
                if (hit > 0) {
                    blocked++;
                } else if (hit < 0) {
                    missing++;
                } else {
                    clarity += facing;
                }
            }

            for (int i = 0; i < 9 - faceRays; i++) {
                Vec3 start;
                if (faceRays == 0) {
                    start = i == corners.size() ? center : center.lerp(corners.get(i), 0.75);
                } else {
                    start = i == 0 ? center : center.lerp(corners.get(((i - 1) * 3) % corners.size()), 0.75);
                }

                int hit = trace(start, end, false);
                if (hit > 0) {
                    blocked++;
                } else if (hit < 0) {
                    missing++;
                }
            }

            double score = -blocked - missing * 1.1 + clarity * 0.18 + Math.abs(outward.x * outward.z);
            if (score > best) {
                best = score;
                direction = outward;
                visible = (9 - blocked - missing) / 9.0;
                unknown = missing / 9.0;
            }
        }

        int trace(Vec3 start, Vec3 end, boolean includeSubject) {
            rays++;
            var delta = end.subtract(start);
            var pos = new BlockPos.MutableBlockPos().set(start.x, start.y, start.z);
            int dx = (int) Math.signum(delta.x);
            int dy = (int) Math.signum(delta.y);
            int dz = (int) Math.signum(delta.z);
            double tx = crossing(start.x, pos.getX(), delta.x, dx);
            double ty = crossing(start.y, pos.getY(), delta.y, dy);
            double tz = crossing(start.z, pos.getZ(), delta.z, dz);
            double stepX = Math.abs(1 / delta.x);
            double stepY = Math.abs(1 / delta.y);
            double stepZ = Math.abs(1 / delta.z);

            for (int i = 0; i < MAX_RAY_CELLS; i++) {
                double next = Math.min(tx, Math.min(ty, tz));
                if (next >= 1) {
                    return 0;
                }

                if (tx == next) {
                    pos.setX(pos.getX() + dx);
                    tx += stepX;
                }
                if (ty == next) {
                    pos.setY(pos.getY() + dy);
                    ty += stepY;
                }

                if (tz == next) {
                    pos.setZ(pos.getZ() + dz);
                    tz += stepZ;
                }
                if (!scene.contains(pos)) {
                    return 0;
                }

                if (includeSubject || !subject.contains(pos)) {
                    int state = terrain.sample(pos);
                    if (state != 0) {
                        return state;
                    }
                }
            }
            // Never infer a clear sightline beyond the traversal budget.
            return -1;
        }

        private double crossing(double start, int cell, double delta, int direction) {
            return direction == 0 ? Double.POSITIVE_INFINITY : (cell + (direction > 0 ? 1 : 0) - start) / delta;
        }
    }
}
