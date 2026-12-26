package me.bluefunny.atelier.client.preview;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.BitSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Random;
import java.util.stream.IntStream;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import me.bluefunny.atelier.client.Anchors;
import me.bluefunny.atelier.network.ProjectionRange;

/** Checks render geometry with explicit times so the assertions are independent of frame rate. */
public final class PreviewMotionChecks {
    private static final long START = 1_000_000_000L;

    private PreviewMotionChecks() {
    }

    public static void run() {
        rangeAndCoverage();
        surfaceCoverage();
        stableCallouts();
        followsReverseTurn();
        animatesDefaultBatch();
        animatesConfirmedEdits();
        distinguishesSeparatedParts();
    }

    public static boolean playing(PreviewRenderer renderer, BlockPos pos, Block block, boolean replacing) {
        try {
            var field = PreviewRenderer.class.getDeclaredField("effects");
            field.setAccessible(true);
            var effects = (ConstructionEffects) field.get(renderer);
            var found = new boolean[1];
            effects.visit((cell, time) -> {
                if (cell.pos.equals(pos) && cell.state.is(block) && cell.removal() == (block == Blocks.AIR)
                        && cell.adjustment() == replacing) {
                    found[0] = true;
                }
            });

            return found[0];
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static void rangeAndCoverage() {
        Preview preview = new Preview();
        preview.apply(window(List.of(new BlockPos(455, 230, 0), new BlockPos(528, 100, 0)), true), START);
        int far = ProjectionRange.blocks(32);
        preview.collectNearby(Vec3.ZERO, far * far);
        require(preview.nearby.size() == 1 && preview.nearby.getFirst().cells.getFirst().pos.getX() == 455,
                "32 chunks must include distant, tall previews and still cull beyond 512");
        preview.collectNearby(Vec3.ZERO, 128 * 128);
        require(preview.nearby.isEmpty(), "Reducing view distance retained a distant preview");
        var mask = new BitSet();
        mask.set(0, 4096);
        mask.clear(128);
        var removed = new BitSet();
        removed.set(60, 76);
        var json = new JsonObject();
        json.addProperty("section", 0L);
        json.addProperty("coverage", Base64.getEncoder().encodeToString(mask.toByteArray()));
        json.addProperty("removed", Base64.getEncoder().encodeToString(removed.toByteArray()));

        var merged = new ProjectionCoverage(json);
        merged.partition(List.of());
        for (var part : merged.parts) {
            for (var box : part.boxes()) {
                for (var pos : BlockPos.betweenClosed(BlockPos.containing(box.minX, box.minY, box.minZ),
                        BlockPos.containing(box.maxX - 1, box.maxY - 1, box.maxZ - 1))) {
                    int slot = SectionPos.sectionRelativePos(pos);
                    require(mask.get(slot) && part.removal == removed.get(slot), "Merged across a gap or removal");
                    mask.clear(slot);
                }
            }
        }

        require(mask.isEmpty() && merged.parts.stream().mapToInt(part -> part.boxes().size()).sum() < 24,
                "Missing or fragmented distant projection");
        var inner = new Anchors.Anchor(2, new BlockPos(0, 2, 3), new BlockPos(9, 10, 6),
                true, "", 2, false, "minecraft:overworld");
        var outer = new Anchors.Anchor(1, BlockPos.ZERO, new BlockPos(20, 20, 20),
                true, "", 1, false, "minecraft:overworld");
        merged.partition(List.of(inner, outer));

        for (var part : merged.parts) {
            for (var box : part.boxes()) {
                for (var pos : BlockPos.betweenClosed(BlockPos.containing(box.minX, box.minY, box.minZ),
                        BlockPos.containing(box.maxX - 1, box.maxY - 1, box.maxZ - 1))) {
                    int slot = SectionPos.sectionRelativePos(pos);
                    require(!mask.get(slot) && slot != 128 && part.removal == removed.get(slot)
                            && part.owner == (inner.bounds().contains(pos) ? inner : outer),
                            "Repartitioning lost a gap, removal or selection boundary");
                    mask.set(slot);
                }
            }
        }

        require(mask.cardinality() == 4095, "Repartitioning dropped covered blocks");
    }

    private static void surfaceCoverage() {
        var mask = new BitSet();
        var random = new Random(37);
        int[] shift = {8, 0, 4};
        for (int sample = 0; sample < 10; sample++) {
            for (int i = 0; i < 4096; i++) {
                mask.set(i, random.nextInt(9) < sample);
            }

            for (int axis = 0; axis < 3; axis++) {
                for (boolean high : new boolean[]{false, true}) {
                    int[] seen = new int[256];
                    Arrays.fill(seen, -1);
                    var faces = ProjectionSurface.merge(mask, axis, high);
                    if (sample == 9) {
                        require(faces.length == 1, "Solid plane did not merge");
                    }

                    for (int rect : faces) {
                        for (int u = 0; u <= (rect >> 8 & 15); u++) {
                            for (int v = 0; v <= (rect >> 12 & 15); v++) {
                                int i = (rect & 255) + u + 16 * v;
                                require(seen[i] == -1, "Overlapping surface");
                                seen[i] = (rect >>> 16) - (high ? 1 : 0);
                            }
                        }
                    }

                    for (int i = 0; i < 256; i++) {
                        int base = (i & 15) << shift[(axis + 1) % 3] | (i >>> 4) << shift[(axis + 2) % 3];
                        int expected = -1;
                        for (int j = 0; j < 16; j++) {
                            int depth = high ? 15 - j : j;
                            if (mask.get(base | depth << shift[axis])) {
                                expected = depth;
                                break;
                            }
                        }

                        require(seen[i] == expected, "A distant face filled a gap or hid the first edited block");
                    }
                }
            }
        }
    }

    private static void stableCallouts() {
        var first = new RegionCallout();
        var second = new RegionCallout();
        var crosshair = new RegionCallout.Rect(380, 207, 40, 36);
        var left = new RegionCallout.Rect(0, 0, 370, 450);
        var right = new RegionCallout.Rect(430, 0, 370, 450);
        float[] bounds = {.4f, .6f, .2f, .8f};

        for (int i = 0; i < 45; i++) {
            // Alternating obstacles should not flip the cards. A sustained change should.
            long now = START + i * 16_000_000L;
            var panel = i >= 18 || i % 2 == 1 ? right : left;
            var a = first.place(800, 450, 120, 63, crosshair, List.of(), panel, bounds, now);
            var b = second.place(800, 450, 120, 63, crosshair, List.of(a), panel, bounds, now);
            require(!a.overlaps(b), "Callouts competed for the same slot");
            if (i < 18) {
                require(a.x() >= 400 && b.x() >= 400, "Transient obstruction flipped callouts");
            }

            if (i == 44) {
                require(a.x() < 400 && b.x() < 400, "Callouts did not move after a sustained change");
            }
        }
    }

    private static void followsReverseTurn() {
        Preview preview = new Preview();
        List<BlockPos> cells = List.of(new BlockPos(4, 150, 1), new BlockPos(3, 150, 1), new BlockPos(2, 150, 1),
                new BlockPos(2, 150, 0));
        preview.apply(window(cells, true), START);
        preview.collectNearby(new Vec3(3, 150, 1), 128 * 128);
        var visible = preview.nearby.getFirst().cells;
        require(preview.reveal(START) == 0 && preview.reveal(START + 100_000_000L) < visible.get(2).distance
                && preview.reveal(START + 204_000_000L) > visible.getLast().distance, "Wrong sweep timing");
        require(visible.getFirst().enter == Direction.WEST && visible.get(2).exit == Direction.NORTH,
                "Reverse sweep cut across a turn");
        AABB part = PreviewGeometry.slice(new AABB(cells.getFirst()), Direction.WEST, 0, 0.25);
        require(part.minX == 4.75 && part.maxX == 5 && part.getXsize() == 0.25,
                "Partial selection did not grow inward from the entry face");
    }

    private static void animatesDefaultBatch() {
        var effects = new ConstructionEffects();
        var column = new ArrayList<BlockPos>();
        for (int y = 153; y <= 166; y++) {
            column.add(new BlockPos(0, y, 4));
        }

        effects.receive(window(column, false).getAsJsonArray("cells"), START);
        effects.advance(START, Vec3.ZERO, c -> true, c -> false);
        require(effects.size() == 0, "Animated before the client observed the edit");
        var cells = new LinkedHashSet<Integer>();
        for (int ms = 0; ms <= 1100; ms += 10) {
            effects.advance(START + (130L + ms) * 1_000_000L, Vec3.ZERO, c -> true, c -> true);
            int elapsed = ms;
            effects.visit((cell, time) -> {
                require(time >= 0 && time < 1 && !cell.removal() && !cell.adjustment(),
                        "Unexpected placement animation");
                if (elapsed == 500) {
                    require(time > 0.5 && time < .91, "Playback accelerated");
                }

                cells.add(cell.index);
            });
            if (ms == 90) {
                require(cells.contains(0) && !cells.contains(13), "Column did not sweep in order");
            }

            if (ms == 500) {
                require(effects.size() == 14, "Truncated the lifetime of confirmed placements");
            }
        }
        require(new ArrayList<>(cells).equals(IntStream.range(0, 14).boxed().toList()),
                "Lost placement or wrong sweep direction");
        require(effects.size() == 0, "Material overlay outlived confirmed placements");
    }

    private static void animatesConfirmedEdits() {
        var effects = new ConstructionEffects();
        var points = window(List.of(BlockPos.ZERO, BlockPos.ZERO.above(), BlockPos.ZERO.below()), false)
                .getAsJsonArray("cells");
        points.get(1).getAsJsonArray().add(true);
        points.get(0).getAsJsonArray().set(3,
                new JsonPrimitive(Block.getId(Blocks.AIR.defaultBlockState())));
        effects.receive(points, START);
        effects.advance(START, Vec3.ZERO, c -> c.index != 2, c -> true);
        effects.advance(START + 120_000_000L, Vec3.ZERO, c -> true, c -> true);
        var cells = new ArrayList<Preview.Cell>();
        effects.visit((cell, time) -> cells.add(cell));
        require(cells.size() == 2 && cells.getFirst().removal() && cells.getLast().adjustment(),
                "Lost a mixed batch effect or animated an invisible edit");
        effects.receive(points, START + 130_000_000L);
        effects.advance(START + 1_900_000_000L, Vec3.ZERO, c -> true, c -> true);
        require(effects.size() == 0, "Effects did not expire");

        var batch = new ArrayList<BlockPos>();
        for (int i = 180; i > 0; i--) {
            batch.add(new BlockPos(i, 0, 0));
        }
        effects.receive(window(batch, false).getAsJsonArray("cells"), START);
        effects.advance(START, Vec3.ZERO, c -> true, c -> true);
        require(effects.size() == 16, "Unbounded batch");
        effects.advance(START + 450_000_000L, Vec3.ZERO, c -> true, c -> true);
        effects.visit((cell, time) -> require(cell.pos.getX() <= 16 && time < .81, "Lost nearby priority or rushed"));
    }

    private static void distinguishesSeparatedParts() {
        Preview preview = new Preview();
        List<BlockPos> lamps = List.of(new BlockPos(0, 150, 0), new BlockPos(0, 151, 0),
                new BlockPos(4, 150, 0), new BlockPos(4, 151, 0));
        JsonObject event = window(lamps, false);
        preview.apply(event, START);
        preview.collectNearby(new Vec3(0, 150, 0), 128 * 128);
        var section = preview.nearby.getFirst();
        require(!preview.approximate() && preview.parts == 2 && section.cells.get(0).part == 1
                && section.cells.get(2).part == 2,
                "Separate lamp fixtures shared an identity");

        event.addProperty("planned", 3_000);
        event.addProperty("offset", 1024);
        preview.apply(event, START + 200_000_000L);
        preview.collectNearby(new Vec3(0, 150, 0), 128 * 128);
        require(preview.approximate() && preview.parts == 0
                && preview.nearby.getFirst().cells.stream().noneMatch(cell -> cell.part != 0),
                "Bounded detail window reported complete part numbers after replacing the window");
    }

    private static JsonObject window(List<BlockPos> positions, boolean removal) {
        JsonObject event = new JsonObject();
        event.addProperty("phase", "preview");
        event.addProperty("planned", positions.size());
        JsonArray cells = new JsonArray();
        int state = Block.getId((removal ? Blocks.AIR : Blocks.QUARTZ_BLOCK).defaultBlockState());
        for (BlockPos pos : positions) {
            JsonArray cell = new JsonArray();
            cell.add(pos.getX());
            cell.add(pos.getY());
            cell.add(pos.getZ());
            cell.add(state);
            cells.add(cell);
        }

        event.add("cells", cells);
        return event;
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
