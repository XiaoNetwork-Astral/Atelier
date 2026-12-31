package me.bluefunny.atelier.client.axiom;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.moulberry.axiom.block_maps.HDVoxelMap;
import com.moulberry.axiom.render.regions.ChunkedBlockRegion;
import com.moulberry.axiom.tools.shape.ShapeCalculation;
import com.moulberry.axiom.tools.text.TextDrawing;

import org.joml.Quaternionf;
import org.joml.Vector3f;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.state.BlockState;

import me.bluefunny.atelier.axiom.AxiomTool;
import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.NativeShape;
import me.bluefunny.atelier.client.mixin.ModelSurfaceInvoker;
import me.bluefunny.atelier.edit.BuildMaterials;
import me.bluefunny.atelier.protocol.Values;

final class Geometry {
    private Geometry() {
    }

    static Predicate<BlockState> apply(Canvas canvas, AxiomTool tool, JsonObject cfg) {
        if (tool == AxiomTool.PATH && Values.text(cfg, "section", "sphere").equals("template")) {
            GeometryPath.apply(canvas, cfg, null);
            return null;
        }
        var block = Canvas.block(cfg);
        if (block.is(Blocks.VOID_AIR)) {
            throw new IllegalArgumentException("VOID_AIR is not a geometry material");
        }
        switch (tool) {
            case SHAPE -> {
                return shape(canvas, cfg, block);
            }
            case MODELLING -> surface(canvas, cfg, block);
            case TEXT -> text(canvas, cfg, block);
            case PATH -> GeometryPath.apply(canvas, cfg, block);
            default -> throw new IllegalArgumentException(tool.id());
        }
        return null;
    }

    private static Predicate<BlockState> shape(Canvas canvas, JsonObject cfg, BlockState block) {
        if (!Minecraft.getInstance().isSameThread()) {
            throw new IllegalStateException("Native shapes must be calculated on the client thread");
        }
        var center = Values.point(cfg, "center");
        var type = Values.required(cfg, "type");
        int metaballRange = AxiomTool.metaballRange(cfg);
        boolean fusion = metaballRange != 0;
        int kind = switch (type) {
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
            case "disk", "rectangle", "polygon", "superellipse", "spiral" -> -1;
            default -> throw new IllegalArgumentException("Unsupported native shape type " + type);
        };
        var size = cfg.get("size");
        var axes = size != null && size.isJsonArray() ? size.getAsJsonArray() : null;
        if (axes == null || axes.size() != 3) {
            throw new IllegalArgumentException("size must be [x,y,z]");
        }
        double width = Canvas.number(axes.get(0), "size", 1, 64);
        double heightInput = Canvas.number(axes.get(1), "size", 1, 64);
        double depth = Canvas.number(axes.get(2), "size", 1, 64);
        var destination = BuildMaterials.shapeDestination(AtelierClient.workLevel(), cfg, fusion);
        if (kind == -1) {
            if (fusion) {
                throw new IllegalArgumentException("metaballRange is not supported for planar shapes");
            }
            boolean extend = Values.flag(cfg, "extendToGround", false);
            var rotation = shapeRotation(angle(cfg, "yaw"), angle(cfg, "pitch"), angle(cfg, "roll"));
            place(canvas, PlanarShape.raster(canvas, cfg, type, center, width, heightInput, depth, rotation, block),
                    destination, extend);
            return destination;
        }
        float x = (float) width, y = (float) heightInput, z = (float) depth;
        float ringH = (float) Canvas.number(cfg, "ringH", 2, 1, 64);
        float ringV = (float) Canvas.number(cfg, "ringV", 2, 1, 64);
        float cap = (float) Canvas.number(cfg, "capHeight", 1, 0, 1);
        float rounding = (float) Canvas.number(cfg, "coneRounding", 0, 0, 1);
        float thickness = (float) Canvas.number(cfg, "thickness", 1, 1, 64);
        float exponent = (float) Canvas.number(cfg, "exponent", 2, .5, 20);
        double cutoff = Canvas.number(cfg, "cutoff", 0, 0, 1);
        boolean fromBase = Values.flag(cfg, "pivotFromBase", false);
        boolean hollow = Values.flag(cfg, "hollow", false);
        boolean centered = Values.flag(cfg, "centerEvenDiameters", true);
        boolean extend = Values.flag(cfg, "extendToGround", false);
        if ((cfg.has("ringH") || cfg.has("ringV")) && kind != 10
                || cfg.has("capHeight") && kind != 6 || cfg.has("coneRounding") && kind != 8
                || cfg.has("thickness") && kind != 7 || cfg.has("exponent") && kind != 4 && kind != 5
                || cfg.has("sides") || cfg.has("turns")) {
            throw new IllegalArgumentException("A shape parameter does not apply to type " + type);
        }
        if (!fusion && cutoff > 0 && switch (kind) {
            case 0, 2, 4, 5, 10, 11, 12 -> false;
            default -> true;
        }) {
            throw new IllegalArgumentException("cutoff is not supported for shape type " + type);
        }

        float yaw = angle(cfg, "yaw"), pitch = angle(cfg, "pitch"), roll = angle(cfg, "roll");
        var rotation = shapeRotation(yaw, pitch, roll);
        float height = kind == 10 ? ringV : y;
        if (!fusion) {
            var extent = shapeExtent(rotation, kind == 10 ? Math.max(x, ringH) : x, height,
                    kind == 10 ? Math.max(z, ringH) : z, fromBase);
            long volume = (2L * extent.getX() + 1) * (2L * extent.getY() + 1) * (2L * extent.getZ() + 1);
            if (volume > NativeShape.MAX_RASTER_CELLS) {
                throw new IllegalArgumentException("Shape needs " + volume + " candidate cells (limit "
                        + NativeShape.MAX_RASTER_CELLS + ")");
            }
            if (Math.abs((long) center.getX()) + extent.getX() > 29999999L
                    || Math.abs((long) center.getZ()) + extent.getZ() > 29999999L
                    || (long) center.getY() - extent.getY() < -2048 || (long) center.getY() + extent.getY() > 2047) {
                throw new IllegalArgumentException("Shape exceeds supported coordinate limits");
            }
            canvas.cost((int) volume);
        }
        var positions = new LinkedHashMap<BlockPos, BlockState>();
        // Use geometric faces for a sphere shell: the cut must not create any new shell faces.
        boolean sphere = !fusion && kind == 0 && x == y && y == z && x % 2 == 1 && !fromBase;
        boolean box = !fusion && kind == 1 && centered && !fromBase && yaw == 0 && pitch == 0 && roll == 0
                && x % 1 == 0 && y % 1 == 0 && z % 1 == 0;
        if (sphere) {
            double r2 = x * x / 4d;
            int r = (int) (x / 2);
            var local = new Vector3f();
            for (int dy = -r; dy <= r; dy++) {
                for (int dz = -r; dz <= r; dz++) {
                    for (int dx = -r; dx <= r; dx++) {
                        int d2 = dx * dx + dy * dy + dz * dz;
                        int farthest = Math.max(Math.abs(dx), Math.max(Math.abs(dy), Math.abs(dz)));
                        if (d2 <= r2 && (!hollow || d2 + 2 * farthest + 1 > r2)
                                && belowCut(rotation, local, dx, dy, dz, cutoff, height, false)) {
                            positions.put(center.offset(dx, dy, dz), block);
                        }
                    }
                }
            }
        } else if (box) {
            int w = (int) x, h = (int) y, d = (int) z;
            for (int dy = 0; dy < h; dy++) {
                for (int dz = 0; dz < d; dz++) {
                    for (int dx = 0; dx < w; dx++) {
                        if (!hollow || dx == 0 || dy == 0 || dz == 0 || dx == w - 1 || dy == h - 1 || dz == d - 1) {
                            positions.put(center.offset(dx - (w - 1) / 2, dy - (h - 1) / 2, dz - (d - 1) / 2), block);
                        }
                    }
                }
            }
        } else {
            var shape = new ShapeCalculation();
            shape.shapeCategory = 0;
            shape.shapeType = kind;
            shape.targetPosition = center;
            shape.blockState = Blocks.STONE.defaultBlockState();
            shape.centerEvenDiameters = centered;
            shape.hollow = hollow;
            shape.metaballRange = metaballRange;
            shape.cutoffAmount = 0;
            shape.pivotFromBase = fromBase;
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
            if (fusion) {
                ShapeFusion.calculate(canvas, shape)
                        .forEachEntry((bx, by, bz, state) -> positions.put(new BlockPos(bx, by, bz), block));
            } else {
                var local = new Vector3f();
                shape.calculate().forEachEntry((bx, by, bz, state) -> {
                    if (belowCut(rotation, local, bx - center.getX(), by - center.getY(), bz - center.getZ(),
                            cutoff, height, fromBase)) {
                        positions.put(new BlockPos(bx, by, bz), block);
                    }
                });
            }
        }
        place(canvas, positions, destination, extend);
        return destination;
    }

    private static Quaternionf shapeRotation(float yaw, float pitch, float roll) {
        return new Quaternionf().rotationY(yaw).rotateX(pitch).rotateZ(roll);
    }

    private static float angle(JsonObject cfg, String name) {
        return (float) Math.toRadians(Canvas.number(cfg, name, 0, -360, 360));
    }

    private static boolean belowCut(Quaternionf rotation, Vector3f local, int x, int y, int z, double cutoff,
            float height, boolean fromBase) {
        return cutoff == 0 || rotation.transform(
                local.set(x, y, z)).y <= (fromBase ? (1 - cutoff) * (height - 1) : (.5 - cutoff) * height) + 1e-5;
    }

    private static BlockPos shapeExtent(Quaternionf rotation, float x, float y, float z, boolean fromBase) {
        return rotatedExtent(rotation, (int) Math.ceil((x - 1) / 2),
                (int) Math.ceil((y - 1) / (fromBase ? 1 : 2)), (int) Math.ceil((z - 1) / 2));
    }

    static BlockPos rotatedExtent(Quaternionf rotation, int rx, int ry, int rz) {
        var corner = new Vector3f();
        var extent = new Vector3f();
        for (int sx = -1; sx <= 1; sx += 2) {
            for (int sy = -1; sy <= 1; sy += 2) {
                for (int sz = -1; sz <= 1; sz += 2) {
                    rotation.transformInverse(corner.set(sx * rx, sy * ry, sz * rz));
                    extent.max(corner.absolute());
                }
            }
        }
        return new BlockPos((int) Math.ceil(extent.x), (int) Math.ceil(extent.y), (int) Math.ceil(extent.z));
    }

    static void place(Canvas canvas, Map<BlockPos, BlockState> cells, Predicate<BlockState> destination,
            boolean extend) {
        for (var p : cells.keySet()) {
            canvas.inside(p);
        }
        if (destination != null) {
            cells.keySet().removeIf(p -> !destination.test(canvas.at(p)));
        }
        if (extend) {
            var feet = new LinkedHashMap<BlockPos, BlockPos>();
            for (var entry : cells.entrySet()) {
                var p = entry.getKey();
                if (!entry.getValue().isAir() && canvas.selected(p) && !canvas.at(p).is(Blocks.VOID_AIR)) {
                    feet.merge(p.atY(0), p, (a, b) -> a.getY() <= b.getY() ? a : b);
                }
            }
            feet.values().forEach(p -> {
                var block = cells.get(p);
                for (var down = p.below();; down = down.below()) {
                    canvas.cost(1);
                    canvas.inside(down);
                    var state = canvas.at(down);
                    if (state.is(Blocks.VOID_AIR)) {
                        throw new IllegalArgumentException("Unknown ground at " + down.toShortString());
                    }
                    if (!state.canBeReplaced()) {
                        break;
                    }
                    if (destination == null || destination.test(state)) {
                        cells.put(down, block);
                    }
                }
            });
        }
        canvas.requireCost(cells.size());
        cells.forEach(canvas::put);
    }

    private static void surface(Canvas canvas, JsonObject cfg, BlockState block) {
        var raw = cfg.get("sections");
        var sections = raw != null && raw.isJsonArray() ? raw.getAsJsonArray() : null;
        if (sections == null || sections.isEmpty() || sections.size() > 16) {
            throw new IllegalArgumentException("Provide 1..16 modelling sections");
        }
        int mode = Values.integer(cfg, "mode", 0, 0, 6);
        int thickness = Values.integer(cfg, "thickness", 1, 1, 4);
        boolean gridColor = Values.flag(cfg, "gridColor", false);
        if (Values.flag(cfg, "hollow", false)) {
            throw new IllegalArgumentException("Modelling does not support hollow; gridColor is diagnostic coloring");
        }
        if (mode <= 2 && (sections.size() < 2 || cfg.has("activeRow"))) {
            throw new IllegalArgumentException("Grid modes need at least two rows and do not take activeRow");
        }
        if (mode >= 3 && sections.size() > 1 && !cfg.has("activeRow")) {
            throw new IllegalArgumentException("Choose activeRow for hull, smart surface, strip or fan");
        }
        int active = Values.integer(cfg, "activeRow", 0, 0, sections.size() - 1);
        var rows = new ArrayList<List<BlockPos>>();
        if (mode <= 2) {
            for (var row : sections) {
                var points = modellingRow(canvas, row, 2);
                if (!rows.isEmpty() && points.size() != rows.getFirst().size()) {
                    throw new IllegalArgumentException("Use equal length rows of 2..32 grid controls");
                }
                rows.add(points);
            }
        } else {
            rows.add(modellingRow(canvas, sections.get(active), mode == 3 ? 4 : 3));
        }
        var first = rows.getFirst().getFirst();
        int padding = mode <= 2 ? thickness - 1 : 0;
        int loX = first.getX(), hiX = loX, loY = first.getY(), hiY = loY, loZ = first.getZ(), hiZ = loZ;
        for (var row : rows) {
            for (var p : row) {
                if (p.distSqr(first) > 128 * 128) {
                    throw new IllegalArgumentException(
                            "Modelling controls must be within 128 blocks of the first point");
                }
                loX = Math.min(loX, p.getX());
                loY = Math.min(loY, p.getY());
                loZ = Math.min(loZ, p.getZ());
                hiX = Math.max(hiX, p.getX());
                hiY = Math.max(hiY, p.getY());
                hiZ = Math.max(hiZ, p.getZ());
            }
        }
        canvas.cost((hiX - loX + 1 + 2 * padding) * (hiY - loY + 1 + 2 * padding)
                * (hiZ - loZ + 1 + 2 * padding));
        var region = ModelSurfaceInvoker.atelier$calculate(mode, rows, block, gridColor, mode <= 2 ? thickness : 1);
        if (region == null || region.isEmpty()) {
            throw new IllegalArgumentException("Invalid modelling grid for mode " + mode);
        }
        canvas.inside(region.min());
        canvas.inside(region.max());
        canvas.requireCost(region.count());
        region.forEachEntry((x, y, z, state) -> canvas.put(new BlockPos(x, y, z), gridColor ? state : block));
    }

    private static List<BlockPos> modellingRow(Canvas canvas, JsonElement row, int min) {
        var points = row.isJsonArray() ? row.getAsJsonArray() : null;
        if (points == null || points.size() > 32) {
            throw new IllegalArgumentException("Use " + min + "..32 modelling controls per row");
        }
        return canvas.points(points, min);
    }

    private static void text(Canvas canvas, JsonObject cfg, BlockState block) {
        var at = canvas.point(cfg, "at");
        var value = Values.required(cfg, "text");
        int size = Values.integer(cfg, "size", 64, 8, 256);
        if (value.length() > 128) {
            throw new IllegalArgumentException("Text accepts up to 128 characters");
        }
        long work = (long) size * size * value.length();
        if (work > 524_288) {
            throw new IllegalArgumentException("Text raster estimate (size² × text length) is " + work
                    + " (limit 524288); use shorter text or a smaller font");
        }

        canvas.cost((int) work);
        var direction = Direction.byName(Canvas.choice(cfg, "direction", "south", "west", "north", "east"));
        var region = new ChunkedBlockRegion();
        // Only the built-in font is accessible. No model-provided local paths.
        boolean full = Values.flag(cfg, "useFullBlocks", false);
        var fancy = full ? null : HDVoxelMap.getAssociatedBlocks(block.getBlock());
        if (fancy != null) {
            TextDrawing.drawFancy(region, null, fancy, value, 0, size);
        } else {
            TextDrawing.drawSimple(region, null, block, value, 0, size / 2f);
        }
        if (region.isEmpty()) {
            throw new IllegalArgumentException("No supported glyphs in the Axiom font");
        }

        var frame = TextFrame.between(at, region.min(), region.max(), FontBasis.WRITING, direction);
        var positions = new LinkedHashMap<BlockPos, BlockState>();
        region.forEachEntry((x, y, z, state) -> positions.put(frame.project(new BlockPos(x, y, z)),
                fancy == null ? state : state.rotate(frame.rotation())));
        place(canvas, positions, null, false);
        if (!full && fancy == null) {
            canvas.report("fullBlockFallback", 1);
        }
    }

    record TextFrame(BlockPos at, BlockPos origin, Rotation rotation) {
        static TextFrame between(BlockPos at, BlockPos lo, BlockPos hi, Direction writing, Direction direction) {
            var rotation = switch (Math.floorMod(direction.get2DDataValue() - writing.get2DDataValue(), 4)) {
                case 1 -> Rotation.CLOCKWISE_90;
                case 2 -> Rotation.CLOCKWISE_180;
                case 3 -> Rotation.COUNTERCLOCKWISE_90;
                default -> Rotation.NONE;
            };
            var origin = new BlockPos(writing == Direction.WEST ? hi.getX() : lo.getX(), 0,
                    writing == Direction.NORTH ? hi.getZ() : lo.getZ());
            return new TextFrame(at, origin, rotation);
        }

        BlockPos project(BlockPos glyph) {
            return at.offset(glyph.subtract(origin).rotate(rotation));
        }
    }

    private static final class FontBasis {
        // Probe the fixed renderer, not a user's font or editing state. The direction slot describes
        // the renderer's plane, whereas the API describes the advance of the glyphs on that plane.
        private static final Direction WRITING = writingDirection();

        private static Direction writingDirection() {
            var one = new ChunkedBlockRegion();
            var repeated = new ChunkedBlockRegion();
            var material = Blocks.STONE.defaultBlockState();
            TextDrawing.drawSimple(one, null, material, "H", 0, 8f);
            TextDrawing.drawSimple(repeated, null, material, "HHHH", 0, 8f);
            if (one.isEmpty() || repeated.isEmpty()) {
                throw new IllegalStateException("Cannot determine the built-in font's horizontal advance");
            }
            var lo = repeated.min().subtract(one.min());
            var hi = repeated.max().subtract(one.max());
            if (hi.getX() != lo.getX()) {
                return hi.getX() + lo.getX() < 0 ? Direction.WEST : Direction.EAST;
            }
            if (hi.getZ() != lo.getZ()) {
                return hi.getZ() + lo.getZ() < 0 ? Direction.NORTH : Direction.SOUTH;
            }
            throw new IllegalStateException("Built-in text has no horizontal advance");
        }
    }

}
