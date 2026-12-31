package me.bluefunny.atelier.client.axiom;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;

import com.google.gson.JsonObject;

import org.joml.Vector3d;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.SlabType;

import me.bluefunny.atelier.client.axiom.GeometryPath.Profile;
import me.bluefunny.atelier.client.axiom.GeometryPath.Raster;
import me.bluefunny.atelier.protocol.Values;

/** Locally oriented path cross-sections, planned completely before touching the canvas output. */
record PathSection(String kind, int thickness, double sin, double cos, BlockBox source,
        JsonObject sourceSelector, double spacing, boolean air) {

    private static final double EPSILON = 1e-9;
    private static final Vector3d SOUTH = new Vector3d(0, 0, 1);

    static PathSection read(Canvas canvas, JsonObject cfg, boolean bresenham) {
        String kind = Canvas.choice(cfg, "section", "sphere", "ribbon", "stairs", "slabs", "template");
        if (bresenham && !kind.equals("sphere")) {
            throw new IllegalArgumentException("Bresenham draws a centerline only; oriented sections require DDA");
        }
        if (!kind.equals("ribbon")) {
            exclude(cfg, "a ribbon section", "thickness", "roll");
        }
        if (!kind.equals("sphere") && !kind.equals("ribbon") && Values.flag(cfg, "extendToGround", false)) {
            throw new IllegalArgumentException("extendToGround does not support " + kind + " sections");
        }
        if (!kind.equals("template")) {
            exclude(cfg, "a template section", "source", "sourceSelector", "spacing", "air");
            double angle = Math.toRadians(Canvas.number(cfg, "roll", 0, -180, 180));
            int thickness = Values.integer(cfg, "thickness", 1, 1, 16);
            return new PathSection(kind, thickness, Math.sin(angle), Math.cos(angle), null, null, 0, false);
        }
        exclude(cfg, "a material section", "block", "pointBlocks", "radius", "endRadius", "pointRadii", "radiusEasing");
        var raw = cfg.get("source");
        if (raw == null || !raw.isJsonObject() || !raw.getAsJsonObject().has("to")) {
            throw new IllegalArgumentException("A template section needs an explicit source {from,to} box");
        }
        var selector = cfg.get("sourceSelector");
        if (selector != null && !selector.isJsonObject()) {
            throw new IllegalArgumentException("sourceSelector must be an object");
        }
        return new PathSection(kind, 0, 0, 1, canvas.inside(Values.box(raw.getAsJsonObject())),
                selector == null ? null : selector.getAsJsonObject(), Canvas.number(cfg, "spacing", 1, .5, 4096),
                Values.flag(cfg, "air", false));
    }

    private static void exclude(JsonObject cfg, String required, String... keys) {
        for (String key : keys) {
            if (cfg.has(key)) {
                throw new IllegalArgumentException(key + " requires " + required);
            }
        }
    }

    boolean sphere() {
        return kind.equals("sphere");
    }

    boolean template() {
        return kind.equals("template");
    }

    boolean treads() {
        return kind.equals("stairs") || kind.equals("slabs");
    }

    void sweep(Raster raster, List<Vector3d> samples, double[] arc, Profile profile, boolean loop) {
        boolean treads = treads();
        if (treads) {
            for (var state : profile.blocks()) {
                validateTread(state);
            }
        }
        double maxRadius = treads ? 0 : profile.maxRadius(0, arc[arc.length - 1]);
        if (samples.size() == 1) {
            var point = samples.getFirst();
            if (treads) {
                treadSpan(raster, point, point, SOUTH, 0, 0, 0, profile);
            } else {
                ribbonSpan(raster, point, point, frame(SOUTH), 0, 0, 0, profile);
            }
            return;
        }

        Vector3d first = null, previous = null;
        for (int i = 1; i < samples.size(); i++) {
            double from = arc[i - 1], to = arc[i];
            if (from == to) {
                continue;
            }
            var a = samples.get(i - 1);
            var b = samples.get(i);
            var heading = new Vector3d(b).sub(a);
            if (treads) {
                double rise = heading.y;
                heading.y = 0;
                double run = Math.max(Math.abs(heading.x), Math.abs(heading.z));
                double limit = kind.equals("slabs") ? .5 : 1;
                if (run < EPSILON || Math.abs(rise) > limit * run + EPSILON) {
                    throw new IllegalArgumentException(kind + " path is too steep for its horizontal tread spacing");
                }
                double horizontal = heading.length();
                heading.div(horizontal);
                GeometryPath.walk(raster.canvas, new Vector3d(a.x, 0, a.z), new Vector3d(b.x, 0, b.z),
                        (x, y, z, t, d) -> addTread(raster, x, z, a.y + rise * t, d, heading, rise < 0,
                                profile.block(from + (to - from) * t)));
                if (profile.maxRadius(from, to) > 0) {
                    treadSpan(raster, a, b, heading, horizontal, from, to, profile);
                }
            } else {
                GeometryPath.centerline(raster, a, b, from, to, profile);
                heading.div(to - from);
                if (maxRadius > 0) {
                    ribbonSpan(raster, a, b, frame(heading), to - from, from, to, profile);
                }
            }
            double radius = profile.radius(from);
            if (previous != null && (radius > 0 || !treads && maxRadius > 0 && thickness > 1)) {
                joint(raster, a, previous, heading, radius, profile.block(from), treads && b.y < a.y);
            }
            if (first == null) {
                first = heading;
            }
            previous = heading;
        }
        if (loop && previous != null && (profile.radius(0) > 0 || !treads && maxRadius > 0 && thickness > 1)) {
            joint(raster, samples.getFirst(), previous, first, profile.radius(0), profile.block(0),
                    treads && samples.get(1).y < samples.getFirst().y);
        }
    }

    private void validateTread(BlockState state) {
        boolean allowed = kind.equals("stairs")
                ? state.getBlock() instanceof StairBlock
                : state.getBlock() instanceof SlabBlock
                        && state.getValue(BlockStateProperties.SLAB_TYPE) != SlabType.DOUBLE;
        if (!allowed) {
            throw new IllegalArgumentException(kind + " requires matching stair or single-slab materials");
        }
    }

    private void addTread(Raster raster, int x, int z, double elevation, double d, Vector3d heading,
            boolean descending, BlockState state) {
        if (kind.equals("stairs")) {
            var face = horizontalFacing(heading);
            raster.add(x, nearest(elevation), z, d, state.setValue(StairBlock.FACING,
                    descending ? face.getOpposite() : face));
        } else {
            int halves = nearest(elevation * 2);
            raster.add(x, Math.floorDiv(halves, 2), z, d,
                    state.setValue(BlockStateProperties.SLAB_TYPE, (halves & 1) == 0 ? SlabType.BOTTOM : SlabType.TOP));
        }
    }

    private void treadSpan(Raster raster, Vector3d a, Vector3d b, Vector3d heading, double length,
            double from, double to, Profile profile) {
        int slices = Math.max(1, (int) Math.ceil(length));
        double dx = b.x - a.x, dz = b.z - a.z, rise = b.y - a.y;
        for (int i = 0; i < slices; i++) {
            double t0 = (double) i / slices, t1 = (double) (i + 1) / slices;
            double maxRadius = profile.maxRadius(from + (to - from) * t0, from + (to - from) * t1);
            double ex = Math.abs(heading.z) * maxRadius, ez = Math.abs(heading.x) * maxRadius;
            int loX = lower(a.x, dx, t0, t1, ex), hiX = upper(a.x, dx, t0, t1, ex);
            int loZ = lower(a.z, dz, t0, t1, ez), hiZ = upper(a.z, dz, t0, t1, ez);
            raster.canvas.cost((hiX - loX + 1) * (hiZ - loZ + 1));
            for (int z = loZ; z <= hiZ; z++) {
                for (int x = loX; x <= hiX; x++) {
                    double rx = x - a.x, rz = z - a.z;
                    double t = length == 0 ? 0 : (rx * heading.x + rz * heading.z) / length;
                    if (t < t0 - EPSILON || t > t1 + EPSILON) {
                        continue;
                    }
                    t = Math.clamp(t, 0, 1);
                    double distance = from + (to - from) * t;
                    double cross = rx * heading.z - rz * heading.x;
                    if (Math.abs(cross) <= profile.radius(distance) + EPSILON) {
                        addTread(raster, x, z, a.y + rise * t, cross * cross, heading, rise < 0,
                                profile.block(distance));
                    }
                }
            }
        }
    }

    private void ribbonSpan(Raster raster, Vector3d a, Vector3d b, Frame frame, double length,
            double from, double to, Profile profile) {
        int slices = Math.max(1, (int) Math.ceil(length));
        double dx = b.x - a.x, dy = b.y - a.y, dz = b.z - a.z;
        double height = thickness - .5;
        var side = frame.side;
        var up = frame.up;
        var forward = frame.forward;
        for (int i = 0; i < slices; i++) {
            double t0 = (double) i / slices, t1 = (double) (i + 1) / slices;
            double radius = profile.maxRadius(from + (to - from) * t0, from + (to - from) * t1);
            var bounds = bounds(a, dx, dy, dz, t0, t1,
                    Math.abs(side.x) * radius + Math.abs(up.x) * height,
                    Math.abs(side.y) * radius + Math.abs(up.y) * height,
                    Math.abs(side.z) * radius + Math.abs(up.z) * height);
            scan(raster, bounds, (x, y, z) -> {
                double rx = x - a.x, ry = y - a.y, rz = z - a.z;
                double projection = dot(forward, rx, ry, rz);
                if (projection < length * t0 - EPSILON || projection > length * t1 + EPSILON) {
                    return;
                }
                double t = length == 0 ? 0 : Math.clamp(projection / length, 0, 1);
                double distance = from + (to - from) * t;
                double cross = dot(side, rx, ry, rz), normal = dot(up, rx, ry, rz);
                if (withinRibbon(cross, normal, profile.radius(distance))) {
                    raster.add(x, y, z, cross * cross + normal * normal, profile.block(distance));
                }
            });
        }
    }

    private void joint(Raster raster, Vector3d point, Vector3d incoming, Vector3d outgoing, double radius,
            BlockState block, boolean descending) {
        var axis = new Vector3d(incoming).cross(outgoing);
        if (axis.lengthSquared() < EPSILON * EPSILON) {
            if (incoming.dot(outgoing) < 0) {
                throw new IllegalArgumentException("An oriented section cannot round an exact path reversal");
            }
            return;
        }
        axis.normalize();
        boolean treads = treads();
        double extent = treads ? radius : Math.hypot(radius, thickness - .5);
        var plane = treads ? new Vector3d(point.x, 0, point.z) : point;
        var bounds = bounds(plane, 0, 0, 0, 0, 0, extent, treads ? 0 : extent, extent);
        var forward = new Vector3d();
        var frame = treads ? null : new Frame(new Vector3d(), new Vector3d(), forward);
        scan(raster, bounds, (x, y, z) -> {
            double rx = x - plane.x, ry = y - plane.y, rz = z - plane.z;
            // Only the wedge beyond the incoming end and behind the outgoing start needs a round join.
            if (dot(incoming, rx, ry, rz) < -EPSILON || dot(outgoing, rx, ry, rz) > EPSILON) {
                return;
            }
            double d = rx * rx + ry * ry + rz * rz;
            if (treads) {
                if (d <= radius * radius + EPSILON) {
                    addTread(raster, x, z, point.y, d, outgoing, descending, block);
                }
            } else if (d <= extent * extent + EPSILON) {
                forward.set(axis.y * rz - axis.z * ry, axis.z * rx - axis.x * rz, axis.x * ry - axis.y * rx);
                if (forward.lengthSquared() < EPSILON * EPSILON) {
                    forward.set(incoming);
                } else {
                    forward.normalize();
                }
                orient(frame);
                if (withinRibbon(dot(frame.side, rx, ry, rz), dot(frame.up, rx, ry, rz), radius)) {
                    raster.add(x, y, z, d, block);
                }
            }
        });
    }

    private boolean withinRibbon(double side, double up, double radius) {
        return Math.abs(side) <= radius + EPSILON && up >= -.5 - EPSILON && up < thickness - .5 - EPSILON;
    }

    private Frame frame(Vector3d heading) {
        var frame = new Frame(new Vector3d(), new Vector3d(), heading);
        orient(frame);
        return frame;
    }

    private void orient(Frame frame) {
        var heading = frame.forward;
        var side = frame.side;
        var up = frame.up;
        double run = Math.hypot(heading.x, heading.z);
        if (run < EPSILON) {
            side.set(1, 0, 0);
        } else {
            side.set(heading.z / run, 0, -heading.x / run);
        }
        up.set(heading).cross(side);
        if (sin != 0 || cos != 1) {
            double x = side.x * cos + up.x * sin, y = up.y * sin, z = side.z * cos + up.z * sin;
            up.mul(cos).fma(-sin, side);
            side.set(x, y, z);
        }
    }

    private record Frame(Vector3d side, Vector3d up, Vector3d forward) {
    }

    private record Bounds(int loX, int hiX, int loY, int hiY, int loZ, int hiZ) {
    }

    private static Bounds bounds(Vector3d p, double dx, double dy, double dz, double t0, double t1,
            double ex, double ey, double ez) {
        return new Bounds(lower(p.x, dx, t0, t1, ex), upper(p.x, dx, t0, t1, ex),
                lower(p.y, dy, t0, t1, ey), upper(p.y, dy, t0, t1, ey),
                lower(p.z, dz, t0, t1, ez), upper(p.z, dz, t0, t1, ez));
    }

    private static int lower(double start, double delta, double t0, double t1, double extent) {
        return (int) Math.ceil(start + Math.min(delta * t0, delta * t1) - extent - EPSILON);
    }

    private static int upper(double start, double delta, double t0, double t1, double extent) {
        return (int) Math.floor(start + Math.max(delta * t0, delta * t1) + extent + EPSILON);
    }

    @FunctionalInterface
    private interface Cell {
        void visit(int x, int y, int z);
    }

    private static void scan(Raster raster, Bounds box, Cell visitor) {
        if (box.loX > box.hiX || box.loY > box.hiY || box.loZ > box.hiZ) {
            return;
        }
        raster.canvas.cost((box.hiX - box.loX + 1) * (box.hiY - box.loY + 1) * (box.hiZ - box.loZ + 1));
        for (int y = box.loY; y <= box.hiY; y++) {
            for (int z = box.loZ; z <= box.hiZ; z++) {
                for (int x = box.loX; x <= box.hiX; x++) {
                    visitor.visit(x, y, z);
                }
            }
        }
    }

    void repeat(Canvas canvas, List<Vector3d> samples, double[] arc, boolean loop, boolean keep) {
        var members = sourceSelector == null ? null : ToolSelection.combine(canvas, sourceSelector);
        var template = new ArrayList<TemplateCell>();
        var anchor = source.min().offset((source.sizeX() - 1) / 2, 0, 0);
        canvas.each(source, pos -> {
            if (members == null || members.contains(pos)) {
                var state = canvas.at(pos);
                requireKnown(canvas, pos, state, "Template source");
                if (air || !state.isAir()) {
                    template.add(new TemplateCell(pos.subtract(anchor), pos, state));
                }
            }
        });
        if (template.isEmpty()) {
            canvas.report("templateCells", 0);
            canvas.report("templateStations", 0);
            return;
        }

        double length = arc[arc.length - 1];
        int stations = loop
                ? (int) Math.ceil((length - EPSILON) / spacing)
                : (int) Math.floor((length + EPSILON) / spacing) + 1;
        long attempts = (long) stations * template.size();
        canvas.requireCost(attempts);
        canvas.cost((int) attempts);
        var cells = new LinkedHashMap<BlockPos, BlockState>();
        var stationCells = new HashSet<BlockPos>();
        var origin = new Vector3d();
        int leg = 0;
        for (int i = 0; i < stations; i++) {
            double at = Math.min(i * spacing, length);
            var forward = SOUTH;
            if (samples.size() == 1) {
                origin.set(samples.getFirst());
            } else {
                while (leg + 2 < arc.length && arc[leg + 1] <= at + EPSILON) {
                    leg++;
                }
                while (leg > 0 && arc[leg] == arc[leg + 1]) {
                    leg--;
                }
                double segment = arc[leg + 1] - arc[leg];
                if (segment == 0) {
                    throw new IllegalArgumentException("A repeated template needs a path tangent");
                }
                var start = samples.get(leg);
                var end = samples.get(leg + 1);
                origin.set(start).lerp(end, Math.clamp((at - arc[leg]) / segment, 0, 1));
                forward = new Vector3d(end).sub(start).div(segment);
            }
            var frame = frame(forward);
            var yaw = switch (horizontalFacing(forward)) {
                case EAST -> Rotation.COUNTERCLOCKWISE_90;
                case WEST -> Rotation.CLOCKWISE_90;
                case NORTH -> Rotation.CLOCKWISE_180;
                default -> Rotation.NONE;
            };
            stationCells.clear();
            for (var cell : template) {
                var p = cell.offset;
                var target = new BlockPos(
                        nearest(origin.x + p.getX() * frame.side.x + p.getY() * frame.up.x + p.getZ() * forward.x),
                        nearest(origin.y + p.getX() * frame.side.y + p.getY() * frame.up.y + p.getZ() * forward.y),
                        nearest(origin.z + p.getX() * frame.side.z + p.getY() * frame.up.z + p.getZ() * forward.z));
                if (!stationCells.add(target)) {
                    throw new IllegalArgumentException(
                            "Template rotation merges source cells at " + target.toShortString());
                }
                var state = templateState(canvas, cell, frame, yaw);
                var previous = cells.putIfAbsent(target, state);
                if (previous != null && previous != state) {
                    throw new IllegalArgumentException("Conflicting template repetitions at " + target.toShortString());
                }
            }
        }
        for (var entry : cells.entrySet()) {
            var pos = canvas.inside(entry.getKey());
            var before = canvas.at(pos);
            if (canvas.selected(pos) && (!keep || before.isAir()) && before != entry.getValue()) {
                requireKnown(canvas, pos, before, "Template destination");
            }
        }
        Geometry.place(canvas, cells, keep ? BlockState::isAir : null, false);
        canvas.report("templateCells", template.size());
        canvas.report("templateStations", stations);
    }

    private record TemplateCell(BlockPos offset, BlockPos source, BlockState state) {
    }

    private static void requireKnown(Canvas canvas, BlockPos pos, BlockState state, String role) {
        if (state.is(Blocks.VOID_AIR)) {
            throw new IllegalArgumentException(role + " is unknown at " + pos.toShortString());
        }
        int entity = canvas.entity(pos);
        if (entity != Canvas.ENTITY_NONE || state.hasBlockEntity()) {
            String issue = switch (entity) {
                case Canvas.ENTITY_PRESENT -> " contains a block entity";
                case Canvas.ENTITY_MISSING -> " is missing its block entity";
                case Canvas.ENTITY_UNKNOWN -> " block entity presence is unverified";
                default -> " is a block entity state";
            };
            throw new IllegalArgumentException(role + issue + " at " + pos.toShortString());
        }
    }

    private static BlockState templateState(Canvas canvas, TemplateCell cell, Frame frame, Rotation yaw) {
        var state = cell.state;
        if (Math.abs(frame.forward.y) < EPSILON || state.isAir()) {
            return state.rotate(yaw);
        }
        var properties = state.getProperties();
        var axis = BlockStateProperties.AXIS;
        if (!state.isCollisionShapeFullBlock(canvas, cell.source)
                || !properties.isEmpty() && !(properties.size() == 1 && state.hasProperty(axis))) {
            throw new IllegalArgumentException("Cannot pitch the template state at " + cell.source.toShortString());
        }
        if (properties.isEmpty()) {
            return state;
        }
        var vector = switch (state.getValue(axis)) {
            case X -> frame.side;
            case Y -> frame.up;
            case Z -> frame.forward;
        };
        return state.setValue(axis, Math.abs(vector.y) > Math.max(Math.abs(vector.x), Math.abs(vector.z)) + EPSILON
                ? Direction.Axis.Y
                : horizontalFacing(vector).getAxis());
    }

    private static Direction horizontalFacing(Vector3d heading) {
        if (Math.abs(heading.x) < EPSILON && Math.abs(heading.z) < EPSILON) {
            return Direction.SOUTH;
        }
        if (Math.abs(heading.x) + EPSILON >= Math.abs(heading.z)) {
            return heading.x >= 0 ? Direction.EAST : Direction.WEST;
        }
        return heading.z >= 0 ? Direction.SOUTH : Direction.NORTH;
    }

    private static double dot(Vector3d vector, double x, double y, double z) {
        return vector.x * x + vector.y * y + vector.z * z;
    }

    private static int nearest(double coordinate) {
        return (int) Math.floor(coordinate + .5);
    }
}
