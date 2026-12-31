package me.bluefunny.atelier.client.axiom;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.moulberry.axiom.render.regions.ChunkedBlockRegion;

import org.joml.Vector3d;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.WallBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.AttachFace;
import net.minecraft.world.level.block.state.properties.BedPart;
import net.minecraft.world.level.block.state.properties.BellAttachType;
import net.minecraft.world.level.block.state.properties.BooleanProperty;
import net.minecraft.world.level.block.state.properties.DoorHingeSide;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.level.block.state.properties.Half;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.block.state.properties.RailShape;
import net.minecraft.world.level.block.state.properties.RedstoneSide;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.minecraft.world.level.block.state.properties.StairsShape;
import net.minecraft.world.level.block.state.properties.WallSide;

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;

import me.bluefunny.atelier.axiom.AxiomTool;
import me.bluefunny.atelier.protocol.Values;

/** Clipboard operations use fresh native block regions with the origin at the low corner. */
final class Transform {
    private Transform() {
    }

    static void apply(Canvas c, AxiomTool tool, JsonObject cfg) {
        if (tool == AxiomTool.STAMP) {
            var copy = new Copy(c, false);
            int unsupported = stamp(copy, cfg);
            copy.commit();
            if (unsupported != 0) {
                c.report("stampUnsupportedColumns", unsupported);
            }
            return;
        }

        boolean move = tool == AxiomTool.BUILDER_MOVE
                || tool == AxiomTool.MODIFY && Values.text(cfg, "mode", "").equals("twist");
        var copy = new Copy(c, move);
        apply(copy, tool, cfg);
        copy.commit();
    }

    private static void apply(Copy copy, AxiomTool tool, JsonObject cfg) {
        var c = copy.canvas;
        if (tool == AxiomTool.BUILDER_ERASE) {
            erase(copy, cfg);
            return;
        }
        if (tool == AxiomTool.BUILDER_MOVE || tool == AxiomTool.BUILDER_CLONE || tool == AxiomTool.BUILDER_STACK
                || tool == AxiomTool.BUILDER_MIRROR) {
            builder(copy, tool, cfg);
            return;
        }

        var box = c.inside(Values.box(cfg.getAsJsonObject("source")));
        boolean air = Values.flag(cfg, "air", false);
        int turns = turns(cfg);
        var source = orient(read(c, box), cfg, turns);
        if (tool == AxiomTool.MODIFY) {
            var at = cfg.has("at") ? c.point(cfg, "at") : box.min();
            if (cfg.has("mode") || cfg.has("revolve") || cfg.has("copies") || cfg.has("offset")) {
                modify(copy, source, box, at, cfg, air);
            } else {
                if (cfg.has("angle") || cfg.has("center") || cfg.has("translation") || cfg.has("relative")) {
                    throw new IllegalArgumentException("Specify a transform mode for angle, center or translation;"
                            + " relative also needs offset");
                }
                if (cfg.has("axis") && !cfg.has("rotate")) {
                    throw new IllegalArgumentException("axis requires rotate or a rotation mode");
                }
                paste(copy, source, at, air, Values.integer(cfg, "scale", 1, 1, 8));
            }

            return;
        }
        smear(copy, source, box, Values.point(cfg, "offset"), air);
    }

    private static int turns(JsonObject cfg) {
        int angle = Values.integer(cfg, "rotate", 0, -360, 360);
        if (angle % 90 != 0) {
            throw new IllegalArgumentException("rotate must be a multiple of 90 degrees");
        }
        return angle / 90;
    }

    private static Clip orient(Clip clip, JsonObject cfg, int turns) {
        String mirror = Canvas.choice(cfg, "mirror", "none", "x", "y", "z");
        if (!mirror.equals("none")) {
            clip = clip.flip(Direction.Axis.valueOf(mirror.toUpperCase(Locale.ROOT)));
        }
        return clip.rotate(Canvas.axis(cfg), turns);
    }

    private record BuilderSource(BlockBox box, Set<BlockPos> members) {
        static BuilderSource read(Canvas c, JsonObject cfg) {
            if (cfg.has("source") == cfg.has("sourceSelector")) {
                throw new IllegalArgumentException("Provide exactly one of source or sourceSelector");
            }
            if (cfg.has("source")) {
                return new BuilderSource(c.inside(Values.box(cfg.getAsJsonObject("source"))), null);
            }

            var members = ToolSelection.combine(c, cfg.getAsJsonObject("sourceSelector"));
            if (members.isEmpty()) {
                throw new IllegalArgumentException("Empty sourceSelector");
            }
            var first = members.iterator().next();
            int minX = first.getX(), minY = first.getY(), minZ = first.getZ();
            int maxX = minX, maxY = minY, maxZ = minZ;
            for (var p : members) {
                c.cost(1);
                minX = Math.min(minX, p.getX());
                minY = Math.min(minY, p.getY());
                minZ = Math.min(minZ, p.getZ());
                maxX = Math.max(maxX, p.getX());
                maxY = Math.max(maxY, p.getY());
                maxZ = Math.max(maxZ, p.getZ());
            }
            var bounds = BlockBox.of(new BlockPos(minX, minY, minZ), new BlockPos(maxX, maxY, maxZ));
            return new BuilderSource(c.inside(bounds), members);
        }

        boolean contains(BlockPos pos) {
            return members == null ? box.contains(pos) : members.contains(pos);
        }

        Iterable<BlockPos> positions() {
            return members == null ? BlockPos.betweenClosed(box.min(), box.max()) : members;
        }
    }

    private static void builder(Copy copy, AxiomTool tool, JsonObject cfg) {
        var c = copy.canvas;
        var source = BuilderSource.read(c, cfg);
        var box = source.box;
        var origin = box.min();
        boolean air = Values.flag(cfg, "air", false);
        boolean keepExisting = Values.flag(cfg, "keepExisting", false);
        var clip = read(c, origin, source.positions(), copy.move && keepExisting);

        if (tool == AxiomTool.BUILDER_MIRROR) {
            var axis = Canvas.axis(cfg);
            var center = c.point(cfg, "center");
            long delta = 2L * center.get(axis) - origin.get(axis) - box.max().get(axis)
                    + (Values.flag(cfg, "even", false) ? 1 : 0);
            var at = anchor(c, origin, axis == Direction.Axis.X ? delta : 0, axis == Direction.Axis.Y ? delta : 0,
                    axis == Direction.Axis.Z ? delta : 0);
            pasteBuilder(copy, source, clip.flip(axis), at, air, false);
            return;
        }
        if (tool == AxiomTool.BUILDER_STACK && cfg.has("repeat")) {
            repeat(copy, source, clip, cfg, air);
            return;
        }

        var offset = Values.point(cfg, "offset");
        clip = orient(clip, cfg, turns(cfg));
        if (tool == AxiomTool.BUILDER_STACK) {
            int count = Values.integer(cfg, "count", 1, 1, 256);
            for (int i = 1; i <= count; i++) {
                var at = anchor(c, origin, (long) offset.getX() * i, (long) offset.getY() * i,
                        (long) offset.getZ() * i);
                pasteBuilder(copy, source, clip, at, air, keepExisting);
            }
            return;
        }

        if (copy.move) {
            // Stage clearing first; all pastes still use the original snapshot.
            for (var pos : source.positions()) {
                c.cost(1);
                if (air || !c.at(pos).isAir()) {
                    requireMoveTarget(c, pos);
                    copy.put(pos, Canvas.AIR, null);
                }
            }
        }

        // A parity change may leave a half-cell tie. Use the lower of the two integer anchors.
        var span = clip.blocks.max().subtract(clip.blocks.min());
        var at = anchor(c, origin, (long) offset.getX() + Math.floorDiv(box.sizeX() - 1 - span.getX(), 2),
                (long) offset.getY() + Math.floorDiv(box.sizeY() - 1 - span.getY(), 2),
                (long) offset.getZ() + Math.floorDiv(box.sizeZ() - 1 - span.getZ(), 2));
        pasteBuilder(copy, source, clip, at, air, keepExisting);
    }

    private static void repeat(Copy copy, BuilderSource source, Clip clip, JsonObject cfg, boolean air) {
        if (cfg.has("offset") || cfg.has("count") || cfg.has("rotate") || cfg.has("mirror") || cfg.has("axis")) {
            throw new IllegalArgumentException("repeat cannot be combined with offset, count, rotate, mirror or axis");
        }
        var repeat = Values.point(cfg, "repeat");
        long nx = Math.abs((long) repeat.getX());
        long ny = Math.abs((long) repeat.getY());
        long nz = Math.abs((long) repeat.getZ());
        if (nx > 256 || ny > 256 || nz > 256 || (nx + 1) * (ny + 1) * (nz + 1) - 1 > 256) {
            throw new IllegalArgumentException("repeat accepts at most 256 additional copies");
        }
        var box = source.box;
        int sx = box.sizeX() * Integer.signum(repeat.getX());
        int sy = box.sizeY() * Integer.signum(repeat.getY());
        int sz = box.sizeZ() * Integer.signum(repeat.getZ());
        for (int z = 0; z <= nz; z++) {
            for (int y = 0; y <= ny; y++) {
                for (int x = 0; x <= nx; x++) {
                    if (x != 0 || y != 0 || z != 0) {
                        var at = anchor(copy.canvas, box.min(), (long) sx * x, (long) sy * y, (long) sz * z);
                        pasteBuilder(copy, source, clip, at, air, false);
                    }
                }
            }
        }
    }

    private static BlockPos anchor(Canvas c, BlockPos base, long dx, long dy, long dz) {
        long x = base.getX() + dx;
        long y = base.getY() + dy;
        long z = base.getZ() + dz;
        var min = c.area.min();
        var max = c.area.max();
        if (x < min.getX() || x > max.getX() || y < min.getY() || y > max.getY() || z < min.getZ()
                || z > max.getZ()) {
            throw new IllegalArgumentException("Include " + x + ", " + y + ", " + z + " in from/to");
        }
        return new BlockPos((int) x, (int) y, (int) z);
    }

    private static void pasteBuilder(Copy copy, BuilderSource source, Clip clip, BlockPos at, boolean air,
            boolean keepExisting) {
        var c = copy.canvas;
        var low = clip.blocks.min();
        var sources = clip.sources();
        clip.blocks.forEachEntry((x, y, z, state) -> {
            c.cost(1);
            if (state.isAir() && !air) {
                return;
            }

            var pos = anchor(c, at, x - low.getX(), y - low.getY(), z - low.getZ());
            var old = destination(c, pos);
            if (copy.move) {
                requireMoveTarget(c, pos);
            }
            if (keepExisting && !old.isAir() && (!copy.move || !source.contains(pos))) {
                if (copy.move && !state.isAir()) {
                    var original = BlockPos.of(sources.position(x, y, z));
                    throw new IllegalArgumentException("keepExisting would lose source at " + original.toShortString()
                            + "; destination " + pos.toShortString() + " is occupied");
                }
                return;
            }
            if (!copy.move && old != state && !c.selected(pos)) {
                throw new IllegalArgumentException("Selector excludes builder write at " + pos.toShortString());
            }
            copy.put(pos, state, sources == null ? null : sources.at(x, y, z));
        });
    }

    private static void erase(Copy copy, JsonObject cfg) {
        var c = copy.canvas;
        boolean box = cfg.has("source");
        if (box == cfg.has("at") || box && cfg.has("limit")) {
            throw new IllegalArgumentException(
                    "Supply source for box erase or at with optional limit for connected erase");
        }
        if (box) {
            c.each(Values.box(cfg.getAsJsonObject("source")), p -> {
                if (!c.at(p).isAir()) {
                    copy.put(p, Canvas.AIR, null);
                }
            });
            return;
        }

        var start = c.point(cfg, "at");
        int limit = Values.integer(cfg, "limit", 100000, 1, 100000);
        var seed = c.at(start);
        if (seed.isAir()) {
            return;
        }

        var pending = new ArrayDeque<BlockPos>();
        var visited = new BitSet();
        pending.add(start);
        visited.set(c.index(start));
        var cursor = new BlockPos.MutableBlockPos();
        int matched = 1;
        while (!pending.isEmpty()) {
            var pos = pending.removeFirst();
            c.cost(1);
            if (!c.selected(pos)) {
                throw new IllegalArgumentException("Selector excludes connected erase at " + pos.toShortString());
            }
            copy.put(pos, Canvas.AIR, null);
            for (int dy = -1; dy <= 1; dy++) {
                for (int dz = -1; dz <= 1; dz++) {
                    for (int dx = -1; dx <= 1; dx++) {
                        cursor.set(pos.getX() + dx, pos.getY() + dy, pos.getZ() + dz);
                        if (!c.area.contains(cursor)) {
                            continue;
                        }
                        int index = c.index(cursor);
                        if (visited.get(index)) {
                            continue;
                        }
                        c.cost(1);
                        visited.set(index);
                        if (c.at(cursor).is(seed.getBlock())) {
                            if (++matched > limit) {
                                throw new IllegalArgumentException("Connected erase exceeds limit " + limit);
                            }
                            pending.addLast(cursor.immutable());
                        }
                    }
                }
            }
        }
    }

    private static void clearSource(Copy copy, BlockBox box, boolean air) {
        var c = copy.canvas;
        c.each(box, p -> {
            if (!air && c.at(p).isAir()) {
                return;
            }
            requireMoveTarget(c, p);
            copy.put(p, Canvas.AIR, null);
        });
    }

    private static void requireMoveTarget(Canvas c, BlockPos pos) {
        if (!c.selected(pos)) {
            throw new IllegalArgumentException("A move needs the complete source and destination");
        }
    }

    private static BlockState destination(Canvas c, BlockPos pos) {
        var old = c.at(pos);
        if (old.is(Blocks.VOID_AIR)) {
            throw new IllegalArgumentException("Destination is void air at " + pos.toShortString());
        }
        return old;
    }

    private record Risk(BlockPos pos, int entity) {
        static Risk read(Canvas canvas, BlockPos pos) {
            int entity = canvas.entity(pos);
            return entity == Canvas.ENTITY_NONE ? null : new Risk(pos.immutable(), entity);
        }

        void reject(String role) {
            String issue = switch (entity) {
                case Canvas.ENTITY_PRESENT -> " contains a block entity";
                case Canvas.ENTITY_MISSING -> " is missing its block entity";
                default -> " block entity could not be verified";
            };
            String help = entity == Canvas.ENTITY_PRESENT
                    ? ". This operation does not transfer contents; use atelier_structure export/import with "
                            + "options.contents=true for supported containers."
                    : "";
            throw new IllegalArgumentException(role + issue + " at " + pos.toShortString() + help);
        }
    }

    private record Edit(BlockState state, Risk source) {
    }

    private static final class Copy {
        private final Canvas canvas;
        private final boolean move;
        private final Map<BlockPos, Edit> edits = new LinkedHashMap<>();
        private int attempts;
        private int admitted;

        Copy(Canvas canvas, boolean move) {
            this.canvas = canvas;
            this.move = move;
        }

        void put(BlockPos pos, BlockState state, Risk source) {
            canvas.requireCost(++attempts);
            canvas.inside(pos);
            if (!canvas.selected(pos)) {
                return;
            }
            var before = destination(canvas, pos);
            admitted++;
            if (state != before || state != canvas.result(pos) || relocatesEntity(pos, source)) {
                edits.put(pos.immutable(), new Edit(state, source));
            } else {
                edits.remove(pos);
            }
        }

        private static boolean relocatesEntity(BlockPos pos, Risk source) {
            return source != null && !source.pos.equals(pos);
        }

        void commit() {
            int writes = 0;
            for (var entry : edits.entrySet()) {
                var pos = entry.getKey();
                var edit = entry.getValue();
                if (edit.source != null && (edit.state != canvas.at(pos) || relocatesEntity(pos, edit.source))) {
                    edit.source.reject("Source");
                }
                if (edit.state != canvas.result(pos)) {
                    writes++;
                }
            }
            for (var entry : edits.entrySet()) {
                var pos = entry.getKey();
                if (entry.getValue().state != canvas.at(pos)) {
                    var risk = Risk.read(canvas, pos);
                    if (risk != null) {
                        risk.reject("Destination");
                    }
                }
            }

            // Charge all attempts, including filtered and shadowed writes, before publishing any change.
            canvas.requireCost(attempts);
            canvas.cost(attempts - writes);
            edits.forEach((pos, edit) -> {
                if (edit.state != canvas.result(pos)) {
                    canvas.put(pos, edit.state);
                }
            });
        }
    }

    private record SourceMap(BlockPos origin, BlockPos base, BlockPos xAxis, BlockPos yAxis, BlockPos zAxis,
            Long2ObjectMap<Risk> risks) {
        Risk at(int x, int y, int z) {
            return risks == null ? null : risks.get(position(x, y, z));
        }

        long position(int x, int y, int z) {
            int dx = x - base.getX();
            int dy = y - base.getY();
            int dz = z - base.getZ();
            return BlockPos.asLong(origin.getX() + dot(xAxis, dx, dy, dz),
                    origin.getY() + dot(yAxis, dx, dy, dz), origin.getZ() + dot(zAxis, dx, dy, dz));
        }

        private static int dot(BlockPos axis, int x, int y, int z) {
            return axis.getX() * x + axis.getY() * y + axis.getZ() * z;
        }
    }

    private record Clip(ChunkedBlockRegion blocks, BlockPos origin, ChunkedBlockRegion basis,
            Long2ObjectMap<Risk> risks) {
        Clip flip(Direction.Axis axis) {
            return transform(region -> region.flip(axis));
        }

        Clip rotate(Direction.Axis axis, int quarters) {
            return transform(region -> region.rotate(axis, quarters));
        }

        private Clip transform(UnaryOperator<ChunkedBlockRegion> transform) {
            return new Clip(transform.apply(blocks), origin, basis == null ? null : transform.apply(basis), risks);
        }

        SourceMap sources() {
            if (basis == null) {
                return null;
            }
            var mapped = new BlockPos[4];
            basis.forEachEntry((x, y, z, state) -> {
                int index = state.is(Blocks.IRON_BLOCK)
                        ? 0
                        : state.is(Blocks.GOLD_BLOCK)
                                ? 1
                                : state.is(Blocks.DIAMOND_BLOCK) ? 2 : state.is(Blocks.EMERALD_BLOCK) ? 3 : -1;
                if (index >= 0) {
                    mapped[index] = new BlockPos(x, y, z);
                }
            });
            var base = mapped[0];
            return new SourceMap(origin, base, axis(mapped[1], base), axis(mapped[2], base), axis(mapped[3], base),
                    risks);
        }

        private static BlockPos axis(BlockPos end, BlockPos base) {
            return end == null ? BlockPos.ZERO : end.subtract(base);
        }
    }

    private static Clip read(Canvas c, BlockBox box) {
        return read(c, box.min(), BlockPos.betweenClosed(box.min(), box.max()), false);
    }

    private static Clip read(Canvas c, BlockPos origin, Iterable<BlockPos> positions, boolean trackSources) {
        var source = new ChunkedBlockRegion();
        Long2ObjectMap<Risk> risks = null;
        for (var pos : positions) {
            c.cost(1);
            var state = c.at(pos);
            if (state.is(Blocks.VOID_AIR)) {
                throw new IllegalArgumentException("Source is void air at " + pos.toShortString());
            }
            source.addBlock(pos.subtract(origin), state);
            var risk = Risk.read(c, pos);
            if (risk != null) {
                if (risks == null) {
                    risks = new Long2ObjectOpenHashMap<>();
                }
                risks.put(pos.asLong(), risk);
            }
        }
        if (source.isEmpty()) {
            throw new IllegalArgumentException("Empty source region");
        }
        if (risks == null && !trackSources) {
            return new Clip(source, origin, null, null);
        }

        // Apply Axiom's exact coordinate convention, including any rebasing, to an affine basis.
        var basis = new ChunkedBlockRegion();
        var low = source.min();
        var high = source.max();
        basis.addBlock(high, Blocks.COAL_BLOCK.defaultBlockState());
        basis.addBlock(low, Blocks.IRON_BLOCK.defaultBlockState());
        if (high.getX() > low.getX()) {
            basis.addBlock(low.east(), Blocks.GOLD_BLOCK.defaultBlockState());
        }
        if (high.getY() > low.getY()) {
            basis.addBlock(low.above(), Blocks.DIAMOND_BLOCK.defaultBlockState());
        }
        if (high.getZ() > low.getZ()) {
            basis.addBlock(low.south(), Blocks.EMERALD_BLOCK.defaultBlockState());
        }
        return new Clip(source, origin.offset(low), basis, risks);
    }

    private static void paste(Copy copy, Clip clip, BlockPos anchor, boolean air, int scale) {
        var c = copy.canvas;
        var region = clip.blocks;
        var low = region.min();
        var sources = clip.sources();
        region.forEachEntry((x, y, z, state) -> {
            c.cost(1);
            if (state.isAir() && !air) {
                return;
            }

            var at = anchor.offset((x - low.getX()) * scale, (y - low.getY()) * scale, (z - low.getZ()) * scale);
            var source = sources == null ? null : sources.at(x, y, z);
            for (int i = 0; i < scale; i++) {
                for (int j = 0; j < scale; j++) {
                    for (int k = 0; k < scale; k++) {
                        var pos = at.offset(i, j, k);
                        if (copy.move) {
                            requireMoveTarget(c, pos);
                        }
                        copy.put(pos, state, source);
                    }
                }
            }
        });
    }

    private record SmearCell(BlockState state, Risk risk, long distance) {
    }

    private static void smear(Copy copy, Clip clip, BlockBox box, BlockPos offset, boolean air) {
        long steps = Math.max(Math.abs((long) offset.getX()),
                Math.max(Math.abs((long) offset.getY()), Math.abs((long) offset.getZ())));
        if (steps == 0) {
            return;
        }

        var c = copy.canvas;
        var low = clip.blocks.min();
        var origin = box.min().subtract(low);
        var sources = clip.sources();
        var winners = new LinkedHashMap<BlockPos, SmearCell>();
        var pos = new BlockPos.MutableBlockPos();
        clip.blocks.forEachEntry((x, y, z, state) -> {
            c.cost(1);
            boolean empty = state.isAir();
            if (empty && !air) {
                return;
            }
            var risk = sources == null ? null : sources.at(x, y, z);
            for (long i = 1; i <= steps; i++) {
                c.cost(1);
                int dx = smearStep(offset.getX(), i, steps);
                int dy = smearStep(offset.getY(), i, steps);
                int dz = smearStep(offset.getZ(), i, steps);
                pos.set(origin.getX() + x + dx, origin.getY() + y + dy, origin.getZ() + z + dz);
                c.inside(pos);

                boolean insideSource = box.contains(pos);
                if (!empty && insideSource && air) {
                    continue;
                }
                var target = destination(c, pos);
                if (!empty && !target.canBeReplaced()) {
                    if (insideSource) {
                        continue;
                    }
                    break;
                }

                long distance = (long) dx * dx + (long) dy * dy + (long) dz * dz;
                var previous = winners.get(pos);
                if (previous == null || distance < previous.distance) {
                    winners.put(pos.immutable(), new SmearCell(state, risk, distance));
                }
            }
        });
        winners.forEach((target, cell) -> copy.put(target, cell.state, cell.risk));
    }

    private static int smearStep(int offset, long step, long count) {
        long magnitude = (Math.abs((long) offset) * step + count / 2) / count;
        return (int) (offset < 0 ? -magnitude : magnitude);
    }

    private static Vector3d vector(JsonObject cfg, String field, double minY, double maxY) {
        if (!cfg.has(field)) {
            return new Vector3d();
        }
        if (!cfg.get(field).isJsonArray() || cfg.getAsJsonArray(field).size() != 3) {
            throw new IllegalArgumentException("Use [x,y,z] for " + field);
        }

        var raw = cfg.getAsJsonArray(field);
        return new Vector3d(Canvas.number(raw.get(0), field, -30000000, 30000000),
                Canvas.number(raw.get(1), field, minY, maxY), Canvas.number(raw.get(2), field, -30000000, 30000000));
    }

    private static void modify(Copy copy, Clip clip, BlockBox box, BlockPos at, JsonObject cfg, boolean air) {
        var c = copy.canvas;
        var source = clip.blocks;
        var sources = clip.sources();
        String mode = Canvas.choice(cfg, "mode", cfg.has("revolve") ? "revolve" : "translate", "translate", "rotate",
                "twist", "revolve");
        var axis = Canvas.axis(cfg);
        var orientation = Direction.fromAxisAndDirection(axis, Direction.AxisDirection.POSITIVE);
        boolean sweep = mode.equals("revolve");
        boolean twist = mode.equals("twist");
        boolean translate = mode.equals("translate");
        boolean rotate = mode.equals("rotate");
        if (cfg.has("scale")) {
            throw new IllegalArgumentException("Use scale separately from a compound transform");
        }

        if ((sweep || twist) && cfg.has("copies")) {
            throw new IllegalArgumentException("Use copies for translate or rotate");
        }
        if (cfg.has("revolve") && (!sweep || cfg.has("angle"))) {
            throw new IllegalArgumentException("Use revolve only in revolve mode and without angle");
        }
        if (translate && (cfg.has("angle") || cfg.has("center") || cfg.has("axis") && !cfg.has("rotate"))) {
            throw new IllegalArgumentException("angle, center and axis require a rotation; use rotate for base axis");
        }
        if (cfg.has("relative") && !cfg.has("offset")) {
            throw new IllegalArgumentException("relative requires offset");
        }

        int copies = Values.integer(cfg, "copies", rotate ? 7 : 1, 1, 256);
        double degrees = cfg.has("revolve")
                ? Canvas.number(cfg, "revolve", 360, -360, 360)
                : Canvas.number(cfg, "angle", 360, -3600, 3600);
        var offset = vector(cfg, "offset", -65536, 65536);
        var translation = vector(cfg, "translation", -65536, 65536);
        var lo = source.min();
        var size = source.max().subtract(lo);
        if (offset.length() > 131072 || translation.length() > 131072) {
            throw new IllegalArgumentException("Offset exceeds workspace");
        }
        if (Values.flag(cfg, "relative", false)) {
            offset.mul(size.getX() + 1, size.getY() + 1, size.getZ() + 1);
        }

        Vector3d pivot;
        if (cfg.has("center")) {
            pivot = vector(cfg, "center", c.area.min().getY(), c.area.max().getY() + 1d);
            c.inside(BlockPos.containing(pivot.x, pivot.y, pivot.z));
            pivot.sub(at.getX(), at.getY(), at.getZ());
        } else {
            pivot = sweep ? new Vector3d() : new Vector3d(size.getX() * .5, size.getY() * .5, size.getZ() * .5);
        }

        if (translate && offset.lengthSquared() == 0 && translation.lengthSquared() == 0 && copies > 1) {
            throw new IllegalArgumentException("Give the copies an offset");
        }
        int twistSpan = size.get(axis);
        if (twist) {
            if (twistSpan == 0) {
                return;
            }
            clearSource(copy, box, air);
        }

        double radians = Math.toRadians(degrees);
        var arc = sweep ? new Revolve(copy, axis, at, pivot, offset.add(translation), radians) : null;
        double rotationStep = radians / (cfg.has("angle") ? 1 : copies + 1);
        source.forEachEntry((x, y, z, state) -> {
            c.cost(1);
            if (state.isAir() && !air) {
                return;
            }

            var risk = sources == null ? null : sources.at(x, y, z);
            if (arc != null) {
                arc.trace(x - lo.getX(), y - lo.getY(), z - lo.getZ(), state, risk);
                return;
            }

            var delta = new Vector3d(x - lo.getX(), y - lo.getY(), z - lo.getZ());
            double fraction = twist ? delta.get(axis.ordinal()) / twistSpan : 0;
            delta.sub(pivot);
            var result = new Vector3d();
            c.cost(copies);
            for (int i = 1; i <= copies; i++) {
                double t = twist ? fraction : (double) i / copies;
                double angle = translate ? 0 : rotate ? rotationStep * i : radians * t;
                delta.rotateAxis(angle, orientation.getStepX(), orientation.getStepY(), orientation.getStepZ(), result);
                result.add(pivot).fma(twist ? t : i, offset);
                if (rotate) {
                    result.add(Math.round(t * translation.x), Math.round(t * translation.y),
                            Math.round(t * translation.z));
                } else {
                    result.fma(t, translation);
                }
                requireWorkspace(result.x, result.y, result.z);
                var pos = at.offset((int) Math.round(result.x), (int) Math.round(result.y), (int) Math.round(result.z));
                if (twist) {
                    requireMoveTarget(c, pos);
                }
                copy.put(pos, rotateState(state, axis, (int) Math.round(angle * 2 / Math.PI)), risk);
            }
        });
    }

    private record SweepPoint(int x, int y, int z, int turns) {
        BlockPos at(BlockPos anchor) {
            return anchor.offset(x, y, z);
        }

        int distance(SweepPoint other) {
            return Math.abs(x - other.x) + Math.abs(y - other.y) + Math.abs(z - other.z)
                    + Math.abs(turns - other.turns);
        }
    }

    private static void requireWorkspace(double x, double y, double z) {
        if (x * x + y * y + z * z > 1e14) {
            throw new IllegalArgumentException("Offset exceeds workspace");
        }
    }

    private static final class Revolve {
        private static final double PERIOD = 2 * Math.PI;
        private final Copy copy;
        private final Direction.Axis axis;
        private final BlockPos anchor;
        private final Vector3d pivot;
        private final Vector3d drift;
        private final double radians;
        private final double[] cuts;
        private int sourceX, sourceY, sourceZ;
        private final Vector3d a = new Vector3d();
        private final Vector3d b = new Vector3d();
        private BlockState state;
        private Risk risk;

        Revolve(Copy copy, Direction.Axis axis, BlockPos anchor, Vector3d pivot, Vector3d drift, double radians) {
            this.copy = copy;
            this.axis = axis;
            this.anchor = anchor;
            this.pivot = pivot;
            this.drift = drift;
            this.radians = radians;
            // Each of the two rotating coordinates has at most two extrema per revolution.
            cuts = new double[2 * ((int) Math.ceil(Math.abs(radians) / Math.PI) + 2)];
        }

        void trace(int x, int y, int z, BlockState state, Risk risk) {
            this.state = state;
            this.risk = risk;
            a.set(x - pivot.x, y - pivot.y, z - pivot.z);
            switch (axis) {
                case X -> {
                    a.x = 0;
                    b.set(0, -a.z, a.y);
                }
                case Y -> {
                    a.y = 0;
                    b.set(a.z, 0, -a.x);
                }
                case Z -> {
                    a.z = 0;
                    b.set(-a.y, a.x, 0);
                }
            }
            sourceX = x;
            sourceY = y;
            sourceZ = z;
            int count = extrema(a.x, b.x, drift.x, 0);
            count = extrema(a.y, b.y, drift.y, count);
            count = extrema(a.z, b.z, drift.z, count);
            Arrays.sort(cuts, 0, count);

            var start = point(0);
            emit(start);
            double from = 0;
            for (int i = 0; i <= count; i++) {
                double to = i == count ? 1 : cuts[i];
                if (to > from) {
                    var end = point(to);
                    visit(from, start, to, end);
                    from = to;
                    start = end;
                }
            }
        }

        private int extrema(double cos, double sin, double linear, int count) {
            double range = radians * Math.hypot(cos, sin);
            if (Math.abs(linear) >= Math.abs(range)) {
                return count;
            }
            // The derivative is range * cos(angle - phase) + linear.
            double phase = Math.atan2(-cos, sin);
            double root = Math.acos(-linear / range);
            count = roots(phase - root, count);
            return roots(phase + root, count);
        }

        private int roots(double angle, int count) {
            double min = Math.min(0, radians);
            double max = Math.max(0, radians);
            for (int k = (int) Math.ceil((min - angle) / PERIOD); angle + k * PERIOD < max; k++) {
                double t = (angle + k * PERIOD) / radians;
                if (t > 0 && t < 1) {
                    cuts[count++] = t;
                }
            }
            return count;
        }

        private SweepPoint point(double time) {
            copy.canvas.cost(1);
            double angle = time * radians;
            // Rotate the basis exactly by a quarter turn, then apply only the residual angle.
            // Rounding displacement before adding the integer source aligns simultaneous crossings.
            int turns = (int) Math.round(angle / (Math.PI * .5));
            double residual = angle - turns * (Math.PI * .5);
            double half = Math.sin(residual * .5);
            double cosMinusOne = -2 * half * half;
            double sin = Math.sin(residual);
            double x = displacement(a.x, b.x, time * drift.x, turns, cosMinusOne, sin);
            double y = displacement(a.y, b.y, time * drift.y, turns, cosMinusOne, sin);
            double z = displacement(a.z, b.z, time * drift.z, turns, cosMinusOne, sin);
            requireWorkspace(sourceX + x, sourceY + y, sourceZ + z);
            return new SweepPoint(sourceX + (int) Math.round(x), sourceY + (int) Math.round(y),
                    sourceZ + (int) Math.round(z), turns);
        }

        private static double displacement(double a, double b, double linear, int turns, double cosMinusOne,
                double sin) {
            double radial = (turns & 1) == 0 ? a : b;
            double tangent = (turns & 1) == 0 ? b : -a;
            if ((turns & 2) != 0) {
                radial = -radial;
                tangent = -tangent;
            }
            double base = radial - a + linear;
            double delta = radial * cosMinusOne + tangent * sin;
            double value = base + delta;
            // Near a tangency the tiny negative correction can round away onto a half-cell face.
            // Keep the approached side until the arc actually reaches the face.
            return value == Math.round(value) - .5 && delta < value - base ? Math.nextDown(value) : value;
        }

        private void visit(double from, SweepPoint start, double to, SweepPoint end) {
            // On each interval every coordinate and the orientation are monotone. If just
            // one grid plane is crossed, there cannot be a third cell between the endpoints.
            int distance = start.distance(end);
            if (distance == 0) {
                return;
            }
            double middle = (from + to) * .5;
            if (distance == 1 || middle <= from || middle >= to) {
                emit(end);
                return;
            }
            var mid = point(middle);
            visit(from, start, middle, mid);
            visit(middle, mid, to, end);
        }

        private void emit(SweepPoint point) {
            copy.put(point.at(anchor), rotateState(state, axis, point.turns), risk);
        }
    }

    private static BlockState rotateState(BlockState state, Direction.Axis axis, int quarters) {
        int turns = Math.floorMod(quarters, 4);
        if (turns == 0 || state.isAir()) {
            return state;
        }
        if (axis == Direction.Axis.Y) {
            return state.rotate(switch (turns) {
                case 1 -> Rotation.COUNTERCLOCKWISE_90;
                case 2 -> Rotation.CLOCKWISE_180;
                default -> Rotation.CLOCKWISE_90;
            });
        }

        if (state.getBlock() instanceof StairBlock) {
            return rotateStair(state, axis, turns);
        }

        if (state.getBlock() instanceof WallBlock) {
            // Wall UP is a center post, not a face. Only full-height arms can be inverted.
            for (var property : state.getProperties()) {
                if (state.getValue(property) instanceof WallSide side && (turns != 2 || side == WallSide.LOW)) {
                    throw cannotRotate(state, property, axis);
                }
            }
            return state.mirror(axis == Direction.Axis.X ? Mirror.LEFT_RIGHT : Mirror.FRONT_BACK);
        }

        var result = state;
        for (var property : state.getProperties()) {
            result = rotateProperty(state, result, property, axis, turns);
        }
        return result;
    }

    private static BlockState rotateStair(BlockState state, Direction.Axis axis, int turns) {
        var shape = state.getValue(StairBlock.SHAPE);
        boolean straight = shape == StairsShape.STRAIGHT;
        boolean inner = shape == StairsShape.INNER_LEFT || shape == StairsShape.INNER_RIGHT;
        boolean left = shape == StairsShape.INNER_LEFT || shape == StairsShape.OUTER_LEFT;
        var facing = state.getValue(StairBlock.FACING);
        var side = straight
                ? null
                : rotateDirection(left ? facing.getCounterClockWise() : facing.getClockWise(),
                        axis, turns);
        facing = rotateDirection(facing, axis, turns);
        var base = rotateDirection(state.getValue(StairBlock.HALF) == Half.BOTTOM ? Direction.DOWN : Direction.UP,
                axis, turns);

        if (base.getAxis() != Direction.Axis.Y) {
            // Straight and inner stairs are unions of half-blocks, so any vertical full half can be the base.
            // Outer stairs have only one full half; the corner above or below it cannot become a base.
            if ((straight || inner) && facing.getAxis() == Direction.Axis.Y) {
                var horizontal = base;
                base = facing;
                facing = horizontal;
            } else if (inner && side.getAxis() == Direction.Axis.Y) {
                var horizontal = base;
                base = side;
                side = horizontal;
            } else {
                throw cannotRotate(state, StairBlock.HALF, axis);
            }
        }
        if (!straight) {
            left = side == facing.getCounterClockWise();
            shape = inner
                    ? (left ? StairsShape.INNER_LEFT : StairsShape.INNER_RIGHT)
                    : (left ? StairsShape.OUTER_LEFT : StairsShape.OUTER_RIGHT);
        }
        return state.setValue(StairBlock.FACING, facing).setValue(StairBlock.SHAPE, shape)
                .setValue(StairBlock.HALF, base == Direction.DOWN ? Half.BOTTOM : Half.TOP);
    }

    private static BlockState rotateSide(BlockState source, BlockState result, BooleanProperty side,
            Direction face, Direction.Axis axis, int turns) {
        var definition = source.getBlock().getStateDefinition();
        var to = rotateDirection(face, axis, turns);
        if (source.getValue(side) && !(definition.getProperty(to.getName()) instanceof BooleanProperty)) {
            throw cannotRotate(source, side, axis);
        }
        // Permute the faces simultaneously. A missing incoming face is unconnected.
        var from = rotateDirection(face, axis, 4 - turns);
        var origin = definition.getProperty(from.getName());
        return result.setValue(side, origin instanceof BooleanProperty flag && source.getValue(flag));
    }

    private static <T extends Comparable<T>> BlockState rotateProperty(
            BlockState source, BlockState state, Property<T> property, Direction.Axis axis, int turns) {
        T old = source.getValue(property);
        String name = property.getName();
        if (property instanceof BooleanProperty side) {
            if (name.equals("hanging")) {
                if (turns != 2) {
                    throw cannotRotate(source, property, axis);
                }
                return state.cycle(side);
            }
            var face = Direction.byName(name);
            return face == null || face.getAxis() == axis ? state : rotateSide(source, state, side, face, axis, turns);
        }
        // Floor-only shapes and upright-only orientations cannot be mounted sideways or upside down.
        if (old instanceof RailShape || old instanceof RedstoneSide || old instanceof BedPart
                || name.equals("rotation") || name.equals("orientation")) {
            throw cannotRotate(source, property, axis);
        }
        // A quarter-turn about X/Z takes a horizontal half, attachment or two-block pair
        // out of its representable plane. A half-turn reverses the vertical and handed axes.
        if (turns != 2 && (old instanceof Half || old instanceof DoubleBlockHalf || old instanceof AttachFace
                || old instanceof BellAttachType || old instanceof SlabType slab && slab != SlabType.DOUBLE)) {
            throw cannotRotate(source, property, axis);
        }
        Object next = old;
        if (old instanceof SlabType slab && slab != SlabType.DOUBLE) {
            next = slab == SlabType.BOTTOM ? SlabType.TOP : SlabType.BOTTOM;
        } else if (old instanceof Half half) {
            next = half == Half.BOTTOM ? Half.TOP : Half.BOTTOM;
        } else if (old instanceof DoubleBlockHalf half) {
            next = half.getOtherHalf();
        } else if (old instanceof DoorHingeSide hinge) {
            next = hinge == DoorHingeSide.LEFT ? DoorHingeSide.RIGHT : DoorHingeSide.LEFT;
        } else if (old instanceof AttachFace face && face != AttachFace.WALL) {
            next = face == AttachFace.FLOOR ? AttachFace.CEILING : AttachFace.FLOOR;
        } else if (old instanceof BellAttachType bell) {
            next = switch (bell) {
                case FLOOR -> BellAttachType.CEILING;
                case CEILING -> BellAttachType.FLOOR;
                case SINGLE_WALL, DOUBLE_WALL -> bell;
            };
        } else if (old instanceof Direction facing) {
            next = rotateDirection(facing, axis, turns);
        } else if (old instanceof Direction.Axis facing && facing != axis && turns % 2 == 1) {
            next = quarterTurn(Direction.fromAxisAndDirection(facing, Direction.AxisDirection.POSITIVE), axis)
                    .getAxis();
        }
        if (next == old) {
            return state;
        }
        for (T candidate : property.getPossibleValues()) {
            if (candidate == next) {
                return state.setValue(property, candidate);
            }
        }
        throw cannotRotate(source, property, axis);
    }

    private static IllegalArgumentException cannotRotate(BlockState state, Property<?> property, Direction.Axis axis) {
        return new IllegalArgumentException("Cannot rotate block orientation " + property.getName() + " of " + state
                + " around " + axis);
    }

    private static Direction rotateDirection(Direction facing, Direction.Axis axis, int turns) {
        if (facing.getAxis() == axis) {
            return facing;
        }
        return switch (turns) {
            case 1 -> quarterTurn(facing, axis);
            case 2 -> facing.getOpposite();
            default -> quarterTurn(facing.getOpposite(), axis);
        };
    }

    private static Direction quarterTurn(Direction facing, Direction.Axis axis) {
        return switch (facing) {
            case UP -> axis == Direction.Axis.X ? Direction.SOUTH : Direction.WEST;
            case DOWN -> axis == Direction.Axis.X ? Direction.NORTH : Direction.EAST;
            case NORTH, EAST -> Direction.UP;
            case SOUTH, WEST -> Direction.DOWN;
        };
    }

    private static final int STAMP_GROUND_LIMIT = 32;

    private static int stamp(Copy copy, JsonObject cfg) {
        var c = copy.canvas;
        var direction = Canvas.direction(cfg);
        boolean extend = Values.flag(cfg, "extendToGround", false);
        boolean gravity = Values.flag(cfg, "gravity", false) && !extend;
        if ((extend || gravity) && direction != Direction.UP) {
            throw new IllegalArgumentException("Stamp gravity and extendToGround require direction=up");
        }

        var offset = cfg.has("offset") ? Values.point(cfg, "offset") : BlockPos.ZERO;
        if (Math.abs((long) offset.getX()) > 30_000_000 || Math.abs((long) offset.getY()) > 30_000_000
                || Math.abs((long) offset.getZ()) > 30_000_000) {
            throw new IllegalArgumentException("Stamp offset exceeds workspace");
        }

        var templates = stampTemplates(c, cfg);
        var weights = stampWeights(cfg, templates.size());
        var random = Canvas.random(cfg);
        double chance = Canvas.number(cfg, "baseChance", 1, 0, 1);
        double spacing = Canvas.number(cfg, "minSpacingPercentage", 100, 0, 400) / 100;
        boolean yaw = Values.flag(cfg, "randomYaw", false);
        boolean flip = Values.flag(cfg, "randomXZFlip", false);
        var mode = Canvas.choice(cfg, "placeMode", "point", "surface", "replace");
        var mask = Canvas.choice(cfg, "maskMode", "origin", "blocks", "all");
        var match = cfg.has("match") ? CellCondition.compile(c, cfg.get("match")) : null;
        var matchOutput = mask.equals("origin") ? null : match;
        boolean replace = mode.equals("replace");
        boolean air = Values.flag(cfg, "air", replace);
        var axis = direction.getAxis();
        var points = cfg.has("radius") || cfg.has("brush") ? c.stroke(cfg).cells() : c.path(cfg);
        var placed = spacing > 0 ? new ArrayList<StampFootprint>() : null;
        int unsupported = 0;

        candidates : for (var point : points) {
            c.cost(1);
            if (random.nextDouble() >= chance) {
                continue;
            }

            var hit = point;
            var state = stampRead(c, hit, "Stamp anchor");
            if (mode.equals("surface")) {
                var back = direction.getOpposite();
                while (state.isAir()) {
                    c.cost(1);
                    hit = hit.relative(back);
                    state = stampRead(c, hit, "Stamp surface");
                }
            }
            if (match != null && !mask.equals("blocks") && !match.test(hit)) {
                continue;
            }

            var template = templates.get(stampPick(random, templates.size(), weights));
            var orientation = new StampOrientation(flip && random.nextBoolean(), flip && random.nextBoolean(),
                    yaw ? random.nextInt(4) : 0, direction);
            var span = orientation.span(template.span);
            var anchor = replace ? hit : hit.relative(direction);
            boolean negative = direction.getAxisDirection() == Direction.AxisDirection.NEGATIVE;
            var at = anchor.offset(stampShift(span.getX(), axis == Direction.Axis.X, negative),
                    stampShift(span.getY(), axis == Direction.Axis.Y, negative),
                    stampShift(span.getZ(), axis == Direction.Axis.Z, negative)).offset(offset);
            var footprint = placed == null ? null : new StampFootprint(at, span);
            if (placed != null) {
                for (var other : placed) {
                    c.cost(1);
                    if (footprint.near(other, axis, spacing)) {
                        continue candidates;
                    }
                }
            }

            int before = copy.admitted;
            unsupported += stampPaste(copy, orientation.apply(c, template), at, air, gravity, extend, matchOutput);
            if (placed != null && copy.admitted != before) {
                placed.add(footprint);
            }
        }
        return unsupported;
    }

    private record StampTemplate(Clip clip, BlockPos span, int cells) {
        static StampTemplate read(Canvas c, BuilderSource source) {
            var box = source.box;
            var clip = Transform.read(c, box.min(), source.positions(), false);
            int cells = source.members == null ? box.sizeX() * box.sizeY() * box.sizeZ() : source.members.size();
            return new StampTemplate(clip, clip.blocks.max().subtract(clip.blocks.min()), cells);
        }
    }

    private static List<StampTemplate> stampTemplates(Canvas c, JsonObject cfg) {
        var templates = new ArrayList<StampTemplate>();
        if (cfg.has("source") && cfg.has("sourceSelector")) {
            throw new IllegalArgumentException("Stamp source and sourceSelector are mutually exclusive");
        }
        if (cfg.has("source")) {
            templates.add(stampBox(c, cfg.get("source")));
        } else if (cfg.has("sourceSelector")) {
            if (!cfg.get("sourceSelector").isJsonObject()) {
                throw new IllegalArgumentException("Expected a stamp sourceSelector object");
            }
            templates.add(StampTemplate.read(c, BuilderSource.read(c, cfg)));
        }
        if (cfg.has("blueprints")) {
            if (!cfg.get("blueprints").isJsonArray() || cfg.getAsJsonArray("blueprints").size() > 8) {
                throw new IllegalArgumentException("Use at most 8 local blueprint boxes in blueprints");
            }
            for (var raw : cfg.getAsJsonArray("blueprints")) {
                templates.add(stampBox(c, raw));
            }
        }
        if (templates.isEmpty()) {
            throw new IllegalArgumentException("Provide a stamp source, sourceSelector or workspace blueprints");
        }
        return templates;
    }

    private static StampTemplate stampBox(Canvas c, JsonElement raw) {
        if (!raw.isJsonObject() || !Set.of("from", "to").containsAll(raw.getAsJsonObject().keySet())) {
            throw new IllegalArgumentException("Stamp template boxes accept only workspace from/to coordinates");
        }
        return StampTemplate.read(c, new BuilderSource(c.inside(Values.box(raw.getAsJsonObject())), null));
    }

    private static double[] stampWeights(JsonObject cfg, int count) {
        if (!cfg.has("weights")) {
            return null;
        }
        if (!cfg.get("weights").isJsonArray() || cfg.getAsJsonArray("weights").size() != count) {
            throw new IllegalArgumentException("Stamp weights need one entry per template");
        }
        var raw = cfg.getAsJsonArray("weights");
        var weights = new double[count];
        double max = 0;
        for (int i = 0; i < count; i++) {
            weights[i] = Canvas.number(raw.get(i), "Stamp weight", 0, Double.MAX_VALUE);
            max = Math.max(max, weights[i]);
        }
        if (max == 0) {
            throw new IllegalArgumentException("At least one stamp weight must be positive");
        }

        double total = 0;
        for (int i = 0; i < count; i++) {
            total += weights[i] / max;
            weights[i] = total;
        }
        return weights;
    }

    private static int stampPick(Random random, int count, double[] weights) {
        if (weights == null || count == 1) {
            return random.nextInt(count);
        }
        double total = weights[count - 1];
        double pick = Math.min(random.nextDouble() * total, Math.nextDown(total));
        int i = 0;
        while (pick >= weights[i]) {
            i++;
        }
        return i;
    }

    private record StampOrientation(boolean flipX, boolean flipZ, int yaw, Direction direction) {
        BlockPos span(BlockPos source) {
            int x = yaw % 2 == 0 ? source.getX() : source.getZ();
            int y = source.getY();
            int z = yaw % 2 == 0 ? source.getZ() : source.getX();
            return switch (direction.getAxis()) {
                case X -> new BlockPos(y, x, z);
                case Y -> new BlockPos(x, y, z);
                case Z -> new BlockPos(x, z, y);
            };
        }

        Clip apply(Canvas c, StampTemplate template) {
            int transforms = (flipX ? 1 : 0) + (flipZ ? 1 : 0) + (yaw == 0 ? 0 : 1)
                    + (direction == Direction.UP ? 0 : 1);
            c.cost(template.cells * transforms);
            var clip = template.clip;
            if (flipX) {
                clip = clip.flip(Direction.Axis.X);
            }
            if (flipZ) {
                clip = clip.flip(Direction.Axis.Z);
            }
            if (yaw != 0) {
                clip = clip.rotate(Direction.Axis.Y, yaw);
            }
            return switch (direction) {
                case UP -> clip;
                case DOWN -> clip.flip(Direction.Axis.Y);
                case EAST, WEST -> clip.rotate(Direction.Axis.Z, direction == Direction.EAST ? -1 : 1);
                case NORTH, SOUTH -> clip.rotate(Direction.Axis.X, direction == Direction.NORTH ? -1 : 1);
            };
        }
    }

    private record StampFootprint(BlockPos low, BlockPos span) {
        boolean near(StampFootprint other, Direction.Axis axis, double spacing) {
            return (axis == Direction.Axis.X
                    || near(low.getX(), span.getX(), other.low.getX(), other.span.getX(), spacing))
                    && (axis == Direction.Axis.Y
                            || near(low.getY(), span.getY(), other.low.getY(), other.span.getY(), spacing))
                    && (axis == Direction.Axis.Z
                            || near(low.getZ(), span.getZ(), other.low.getZ(), other.span.getZ(), spacing));
        }

        private static boolean near(int a, int aSpan, int b, int bSpan, double spacing) {
            // Compare doubled centers to keep even-sized footprints centered on their actual cells.
            double distance = Math.abs(2d * (a - (double) b) + aSpan - bSpan);
            return distance <= spacing * (aSpan + bSpan + 2);
        }
    }

    private static int stampShift(int span, boolean normal, boolean negative) {
        return normal ? (negative ? -span : 0) : -(span / 2);
    }

    private static int stampPaste(Copy copy, Clip clip, BlockPos at, boolean air, boolean gravity, boolean extend,
            Predicate<BlockPos> match) {
        var c = copy.canvas;
        var region = clip.blocks;
        var low = region.min();
        var drops = gravity ? new Long2IntOpenHashMap() : null;
        int unsupported = 0;
        if (drops != null) {
            drops.defaultReturnValue(Integer.MAX_VALUE);
            region.forEachEntry((x, y, z, state) -> {
                c.cost(1);
                if (air || !state.isAir()) {
                    long column = BlockPos.asLong(x, 0, z);
                    drops.put(column, Math.min(y, drops.get(column)));
                }
            });
            for (var entry : drops.long2IntEntrySet()) {
                var column = BlockPos.of(entry.getLongKey());
                var bottom = at.offset(column.getX() - low.getX(), entry.getIntValue() - low.getY(),
                        column.getZ() - low.getZ());
                int drop = stampDrop(c, bottom);
                entry.setValue(drop);
                if (drop < 0) {
                    unsupported++;
                }
            }
        }

        var sources = clip.sources();
        region.forEachEntry((x, y, z, state) -> {
            c.cost(1);
            if (state.isAir() && !air) {
                return;
            }
            int drop = drops == null ? 0 : drops.get(BlockPos.asLong(x, 0, z));
            if (drop < 0) {
                return;
            }
            var pos = c.inside(at.offset(x - low.getX(), y - low.getY() - drop, z - low.getZ()));
            if (!c.selected(pos)) {
                return;
            }
            stampRead(c, pos, "Stamp destination");
            if (match != null && !match.test(pos)) {
                return;
            }
            var risk = sources == null ? null : sources.at(x, y, z);
            stampWrite(copy, pos, state, risk);
            if (extend && y == low.getY() && !state.getCollisionShape(c, pos).isEmpty()) {
                stampFoundation(copy, pos, state, risk, match);
            }
        });
        return unsupported;
    }

    private static int stampDrop(Canvas c, BlockPos bottom) {
        c.inside(bottom);
        for (int i = 1; i <= STAMP_GROUND_LIMIT; i++) {
            c.cost(1);
            var pos = bottom.below(i);
            var state = stampRead(c, pos, "Stamp support");
            if (!state.getCollisionShape(c, pos).isEmpty()) {
                return i - 1;
            }
            if (!state.canBeReplaced()) {
                return -1;
            }
        }
        return -1;
    }

    private static void stampFoundation(Copy copy, BlockPos base, BlockState material, Risk risk,
            Predicate<BlockPos> match) {
        var c = copy.canvas;
        for (int i = 1; i <= STAMP_GROUND_LIMIT; i++) {
            c.cost(1);
            var pos = c.inside(base.below(i));
            if (!c.selected(pos)) {
                break;
            }
            var state = stampRead(c, pos, "Stamp foundation");
            if (!state.canBeReplaced() || !state.getCollisionShape(c, pos).isEmpty()
                    || match != null && !match.test(pos)) {
                break;
            }
            stampWrite(copy, pos, material, risk);
        }
    }

    private static void stampWrite(Copy copy, BlockPos pos, BlockState state, Risk risk) {
        // Identical block states do not imply identical block-entity contents.
        if (Copy.relocatesEntity(pos, risk)) {
            risk.reject("Source");
        }
        copy.put(pos, state, risk);
    }

    private static BlockState stampRead(Canvas c, BlockPos pos, String role) {
        var state = c.at(c.inside(pos));
        if (state.is(Blocks.VOID_AIR)) {
            throw new IllegalArgumentException(role + " is unreadable at " + pos.toShortString());
        }
        return state;
    }
}
