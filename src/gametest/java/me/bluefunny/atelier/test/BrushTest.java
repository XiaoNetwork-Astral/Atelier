package me.bluefunny.atelier.test;

import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.RotatedPillarBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;

import me.bluefunny.atelier.edit.BuildAction;
import me.bluefunny.atelier.edit.BuildHistory;
import me.bluefunny.atelier.edit.BuildPlan;
import me.bluefunny.atelier.edit.NativeBatch;
import me.bluefunny.atelier.edit.Stamp;
import me.bluefunny.atelier.edit.Structures;
import me.bluefunny.atelier.geometry.NativeBrush;
import me.bluefunny.atelier.geometry.ShapeMask;
import me.bluefunny.atelier.protocol.Values;

public final class BrushTest {
    static final BlockPos DECORATIVE_LEAF = new BlockPos(4, 317, 4);
    private static final int BUILD_Y = 120;
    private static final BlockBox PALETTE_AREA = BlockBox.of(new BlockPos(0, BUILD_Y, 0),
            new BlockPos(15, BUILD_Y, 15));

    private record TiledPatch(JsonObject request, Map<BlockPos, BlockState> expected, List<NativeBatch.Edit> left,
            List<NativeBatch.Edit> right) {
    }

    private BrushTest() {
    }

    public static void run(ClientGameTestContext context, TestSingleplayerContext world) {
        world.getServer().runOnServer(server -> {
            var player = server.getPlayerList().getPlayers().getFirst();
            checkBrushes(player);
            checkBoxRaster(player);
            checkPathStampSafety(player);
            for (BlockPos pos : PALETTE_AREA) {
                require(server.overworld().getBlockState(pos).isAir(), "Palette fixture must start empty");
            }
            checkOverlappingMaterials(player);
        });
        StampTest.paced(context, world);

        try {
            var patch = world.getServer().computeOnServer(server -> {
                for (BlockPos pos : PALETTE_AREA) {
                    server.overworld().setBlock(pos, source(pos), 2);
                }

                return prepareTiles(server.getPlayerList().getPlayers().getFirst());
            });
            apply(context, world, patch.right);
            apply(context, world, patch.left);
            var repair = world.getServer().computeOnServer(server -> {
                var player = server.getPlayerList().getPlayers().getFirst();
                checkPatch(player, patch.expected);
                require(draft(player, patch.request).edits().isEmpty(),
                        "Retrying the same recipe changed settled cells");
                BlockPos damaged = patch.left.getFirst().pos();
                player.level().setBlock(damaged, source(damaged), 2);
                var edits = draft(player, patch.request).edits();
                require(edits.size() == 1 && edits.getFirst().pos().equals(damaged)
                        && edits.getFirst().target().state() == patch.expected.get(damaged),
                        "Repair chose a different coordinate or material");
                return edits;
            });

            apply(context, world, repair);
            world.getServer().runOnServer(server -> checkPatch(server.getPlayerList().getPlayers().getFirst(),
                    patch.expected));
        } finally {
            world.getServer().runOnServer(server -> PALETTE_AREA.forEach(
                    pos -> server.overworld().setBlock(pos, Blocks.AIR.defaultBlockState(), 2)));
        }

        checkLeaves(context, world);
    }

    private static void checkLeaves(ClientGameTestContext context, TestSingleplayerContext world) {
        var server = world.getServer();
        var old = DECORATIVE_LEAF.east(2);
        var attached = Blocks.FLOWERING_AZALEA_LEAVES.defaultBlockState().setValue(LeavesBlock.DISTANCE, 1);
        var history = server.computeOnServer(
                game -> new BuildHistory(game.getPlayerList().getPlayers().getFirst().getUUID()));
        var build = server.computeOnServer(game -> {
            var player = game.getPlayerList().getPlayers().getFirst();
            var level = player.level();

            for (var pos : BlockBox.of(DECORATIVE_LEAF, old.east().above())) {
                require(level.getBlockState(pos).isAir(), "Leaf fixture occupied at " + pos);
            }
            level.setBlock(old.east(), Blocks.OAK_LOG.defaultBlockState(), 18);
            level.setBlock(old, attached.setValue(LeavesBlock.WATERLOGGED, true), 18);
            checkLeafMaterials(player, old);
            level.setBlock(old, attached, 18);
            var fresh = Values.box(BlockBox.of(DECORATIVE_LEAF));
            fresh.addProperty("block", "flowering_azalea_leaves");
            var replace = Values.box(BlockBox.of(old));
            replace.addProperty("block", "stone");
            var parts = new JsonArray();
            parts.add(fresh);
            parts.add(replace);
            var recipe = new JsonObject();
            recipe.add("parts", parts);

            var draft = draft(player, recipe);
            return history.add(new BuildAction(UUID.randomUUID(), player.getUUID(), "test", "leaf placement", 32,
                    draft.edits(), draft.dependencies()));
        });
        HistoryTest.finish(context, world, history, build, 2, 0);
        var undo = server.computeOnServer(game -> history.inverse(UUID.randomUUID(), build.id(), false, null, "test"));
        HistoryTest.finish(context, world, history, undo, 2, 0);
        var redo = server.computeOnServer(game -> {
            require(game.overworld().getBlockState(DECORATIVE_LEAF).isAir()
                    && game.overworld().getBlockState(old) == attached, "Undo changed the original natural leaves");
            return history.inverse(UUID.randomUUID(), build.id(), true, null, "test");
        });

        HistoryTest.finish(context, world, history, redo, 2, 0);
        server.runOnServer(game -> {
            var level = game.overworld();
            checkDecorativeLeaf(level);
            level.setBlock(old, Blocks.AIR.defaultBlockState(), 18);
            level.setBlock(old.east(), Blocks.AIR.defaultBlockState(), 18);
        });
    }

    static void checkDecorativeLeaf(ServerLevel level) {
        var placed = level.getBlockState(DECORATIVE_LEAF);
        require(placed == Blocks.FLOWERING_AZALEA_LEAVES.defaultBlockState().setValue(LeavesBlock.PERSISTENT, true)
                && !placed.isRandomlyTicking(), "Decorative leaves lost their persistent state");
        placed.randomTick(level, DECORATIVE_LEAF, level.getRandom());
        require(level.getBlockState(DECORATIVE_LEAF) == placed, "A forced decay tick removed the decoration");
    }

    private static void checkLeafMaterials(ServerPlayer player, BlockPos old) {
        var level = player.level();
        String leaves = "flowering_azalea_leaves";
        var natural = Values.state(level, leaves);
        var fresh = natural.setValue(LeavesBlock.PERSISTENT, true);
        var existing = level.getBlockState(old);
        require(natural.isRandomlyTicking(), "Bare state parsing changed the vanilla decay condition");
        var part = new JsonObject();
        part.addProperty("shape", "native");
        part.add("mask", ShapeMask.encode(List.of(DECORATIVE_LEAF, old)));
        var parts = new JsonArray();
        parts.add(part);
        var recipe = new JsonObject();
        recipe.add("parts", parts);
        part.addProperty("block", leaves);
        require(targets(draft(player, recipe).edits()).equals(Map.of(DECORATIVE_LEAF, fresh)),
                "Bare leaves rewrote existing foliage or left new foliage perishable");
        part.addProperty("block", leaves + "[persistent=false]");
        require(targets(draft(player, recipe).edits()).equals(Map.of(DECORATIVE_LEAF, natural)),
                "Explicitly natural leaves became persistent");
        part.addProperty("block", leaves + "[persistent=true]");
        require(targets(draft(player, recipe).edits()).equals(Map.of(DECORATIVE_LEAF, fresh,
                old, existing.setValue(LeavesBlock.PERSISTENT, true))),
                "An explicit change reset other leaf properties");
        part.remove("block");

        var palette = new JsonArray();
        palette.add(material(leaves + "[distance=3]", 1));
        part.add("palette", palette);
        require(targets(draft(player, recipe).edits()).equals(Map.of(
                DECORATIVE_LEAF, fresh.setValue(LeavesBlock.DISTANCE, 3),
                old, existing.setValue(LeavesBlock.DISTANCE, 3))), "A palette entry lost partial leaf properties");

        part.remove("palette");
        part.addProperty("block", "stone");
        part.addProperty("only", leaves + "[distance=1,waterlogged=true]");
        require(targets(draft(player, recipe).edits()).keySet().equals(Set.of(old)), "Leaf state filtering changed");
        part.remove("only");
        var action = new BuildAction(UUID.randomUUID(), player.getUUID(), "test", "leaf replacement", 32,
                draft(player, recipe).edits(), Map.of());
        require(action.replaceRemaining(level, leaves, null, "stone") == 2
                && targets(action.edits()).equals(Map.of(DECORATIVE_LEAF, fresh, old, existing))
                && action.revisions().get(0).getAsJsonObject().get("block").getAsString().equals(leaves),
                "Replacement lost either the original leaf specification or the per-cell state");

        var source = Values.box(BlockBox.of(old));
        var stamp = new JsonObject();
        stamp.add("source", source);
        stamp.add("at", Values.point(DECORATIVE_LEAF));
        var structure = Structures.export(player, source).join();
        structure.add("at", Values.point(DECORATIVE_LEAF));
        for (var plan : List.of(Stamp.plan(player, stamp).join(), Structures.importPlan(player, structure))) {
            require(targets(TerrainTest.prepare(player, plan).edits()).equals(Map.of(DECORATIVE_LEAF, existing)),
                    "Copy or structure import changed the original leaf state");
        }

        var terrain = Values.box(BlockBox.of(DECORATIVE_LEAF, DECORATIVE_LEAF.above()));
        terrain.addProperty("block", leaves);
        terrain.addProperty("surface", leaves + "[persistent=false]");
        terrain.addProperty("y", DECORATIVE_LEAF.getY() + 1);
        require(targets(TerrainTest.terrain(player, terrain).edits())
                .equals(Map.of(DECORATIVE_LEAF, fresh, DECORATIVE_LEAF.above(), natural)),
                "Terrain fill or surface ignored the chosen leaf persistence");
    }

    private static void checkBrushes(ServerPlayer player) {
        var sphere = brushCells(player, "sphere", 1, 0);
        require(sphere.size() == 19 && sphere.contains(new BlockPos(0, 10, 0))
                && sphere.contains(new BlockPos(1, 10, 0)) && sphere.contains(new BlockPos(1, 11, 0))
                && !sphere.contains(new BlockPos(1, 11, 1)), "Sphere boundary was incorrect");

        var cube = brushCells(player, "cube", 1, 0);
        require(cube.size() == 27 && cube.contains(new BlockPos(1, 11, 1)), "Cube bounds were incorrect");

        var cylinder = brushCells(player, "cylinder", 1, 1);
        require(cylinder.contains(new BlockPos(1, 10, 0)) && cylinder.contains(new BlockPos(0, 11, 0))
                && !cylinder.contains(new BlockPos(1, 12, 1)), "Cylinder slice was incorrect");

        var cone = brushCells(player, "cone", 1, 2);
        require(cone.contains(new BlockPos(0, 10, 0)) && cone.contains(new BlockPos(0, 12, 0)),
                "Cone center axis was incorrect");

        var capsule = brushCells(player, "capsule", 1, 1);
        require(capsule.contains(new BlockPos(0, 12, 0)) && !capsule.contains(new BlockPos(0, 13, 0)),
                "Capsule end cap was incorrect");

        var disk = brushCells(player, "disk", 1, 0);
        require(disk.size() == 9 && disk.contains(new BlockPos(1, 10, 1))
                && !disk.contains(new BlockPos(0, 11, 0)), "Disk slice was incorrect");

        var octahedron = brushCells(player, "octahedron", 1, 0);
        require(octahedron.contains(new BlockPos(1, 10, 0))
                && !octahedron.contains(new BlockPos(1, 11, 0)), "Octahedron boundary was incorrect");

        var path = brush("disk", 0);
        var points = new JsonArray();
        points.add(point(0, 10, 0));
        points.add(point(4, 10, 0));
        path.add("points", points);
        var stroke = rasterCells(player, build(path));
        require(stroke.size() == 5, "Brush stroke should connect all five path samples without duplicates");

        for (int x = 0; x <= 4; x++) {
            require(stroke.contains(new BlockPos(x, 10, 0)), "Brush stroke omitted x=" + x);
        }

        var oversized = brush("cube", 128);
        oversized.add("center", point(0, 0, 0));
        int[] sinkCalls = {0};
        rejects(() -> NativeBrush.emit(oversized, ignored -> sinkCalls[0]++));
        require(sinkCalls[0] == 0, "Rejected synchronous brush must not partially call its sink");

        var unknown = brush("unknown", 1);
        unknown.add("center", point(0, 0, 0));
        rejects(() -> BuildPlan.request(player.level(), build(unknown)));

        var wide = brush("disk", 129);
        wide.add("center", point(-16, 10, 0));
        var clipped = build(wide);
        clipped.add("tile", Values.box(BlockBox.of(new BlockPos(112, 10, 0), new BlockPos(114, 10, 0))));
        require(rasterCells(player, clipped).equals(List.of(new BlockPos(112, 10, 0), new BlockPos(113, 10, 0))),
                "Scheduled clipping changed the original brush origin or extended its radius");

        for (var name : List.of("sphere", "cube", "cone")) {
            var overflow = brush(name, 46_341);
            overflow.add("center", point(0, 0, 0));
            require(rejects(() -> BuildPlan.request(player.level(), build(overflow))).getMessage()
                    .contains("overflow"), "Scheduled brush did not reject native arithmetic overflow: " + name);
        }
    }

    private static void checkBoxRaster(ServerPlayer player) {
        var min = new BlockPos(-16, 0, 0);
        var max = new BlockPos(15, 64, 15);
        var forward = rasterCells(player, build(box(min, max, "stone")));
        var reverse = rasterCells(player, build(box(max, min, "stone")));
        var whole = BlockBox.of(min, max);
        require(forward.size() == 33_280 && forward.stream().allMatch(whole::contains) && reverse.equals(forward)
                && forward.getFirst().equals(min) && forward.getLast().equals(max)
                && forward.subList(0, 16_640).stream().allMatch(pos -> pos.getX() < 0)
                && forward.subList(16_640, forward.size()).stream().allMatch(pos -> pos.getX() >= 0),
                "A reversed large box lost cells or broke chunk-local paging");

        min = new BlockPos(0, 239, -16);
        max = new BlockPos(31, 302, -1);
        var boundary = rasterCells(player, build(box(min, max, "stone")));
        var boundaryBox = BlockBox.of(min, max);
        require(boundary.size() == 32_768 && boundary.stream().allMatch(boundaryBox::contains)
                && boundary.getFirst().equals(min) && boundary.getLast().equals(max)
                && boundary.subList(0, 16_384).stream().allMatch(pos -> pos.getX() < 16)
                && boundary.subList(16_384, boundary.size()).stream().allMatch(pos -> pos.getX() >= 16),
                "A box at the build window boundary did not keep its chunks and endpoints");

        min = new BlockPos(-35, -4, -34);
        max = new BlockPos(-14, 5, -7);
        var negativeTile = BlockBox.of(min, max);
        var negative = build(box(max.offset(4, 2, 6), min.offset(-4, -2, -6), "stone"));
        negative.add("tile", Values.box(negativeTile));
        var clipped = rasterCells(player, negative);
        require(clipped.size() == 6_160 && clipped.stream().allMatch(negativeTile::contains)
                && clipped.getFirst().equals(min) && clipped.getLast().equals(max)
                && clipped.stream().map(ChunkPos::asLong).distinct().count() == 9,
                "A reversed tile lost endpoints, cells or negative chunks");

        min = new BlockPos(-17, 0, -17);
        max = new BlockPos(-14, 1, -14);
        var small = rasterCells(player, build(box(max, min, "stone")));
        var smallBox = BlockBox.of(min, max);
        require(small.size() == 32 && small.stream().allMatch(smallBox::contains)
                && small.equals(rasterCells(player, build(box(min, max, "stone"))))
                && small.getFirst().equals(min) && small.getLast().equals(max),
                "Changing endpoints reordered a small box across section seams");

        min = new BlockPos(15, 0, 0);
        max = new BlockPos(16, 0, 1_023);
        var thin = rasterCells(player, build(box(min, max, "stone")));
        var thinBox = BlockBox.of(min, max);
        require(thin.size() == 2_048 && thin.stream().allMatch(thinBox::contains)
                && thin.get(15).equals(new BlockPos(15, 0, 15)) && thin.get(16).equals(new BlockPos(15, 0, 16))
                && thin.get(1_024).equals(new BlockPos(16, 0, 0)) && thin.getLast().equals(max),
                "A thin box lost sections or revisited its first chunk column");

        min = new BlockPos(-17, 0, 0);
        max = new BlockPos(32, 7, 32);
        var shell = box(max, min, "stone");
        shell.addProperty("shell", 1);
        var tile = BlockBox.of(new BlockPos(-16, 1, 0), new BlockPos(31, 6, 31));
        var tiled = build(shell);
        tiled.add("tile", Values.box(tile));
        var wall = rasterCells(player, tiled);
        require(wall.size() == 288 && wall.stream().allMatch(pos -> tile.contains(pos) && pos.getZ() == 0),
                "Clipping a shell introduced a tile cap or dropped the original wall");
        var otherDirection = box(min, max, "stone");
        otherDirection.addProperty("shell", 1);
        var forwardTile = build(otherDirection);
        forwardTile.add("tile", Values.box(tile));
        require(wall.equals(rasterCells(player, forwardTile)), "Changing shell endpoints changed the clipped raster");
        tiled.add("tile", Values.box(BlockBox.of(tile.min().south(), tile.max())));
        rejects(() -> BuildPlan.request(player.level(), tiled));
        rejects(() -> BuildPlan.request(player.level(), build()));
    }

    private static void checkOverlappingMaterials(ServerPlayer player) {
        var start = PALETTE_AREA.min();
        var end = start.east(3);
        var recipe = build(box(start, end, "stone"), box(start, end, "dirt"),
                box(start.east(), start.east(2), "granite"), box(start.east(2), end.east(), "stone"));
        var edits = draft(player, recipe).edits();
        require(edits.stream().map(NativeBatch.Edit::pos).toList().equals(
                List.of(start, start.east(), start.east(2), end, end.east()))
                && targets(edits).equals(Map.of(start, Blocks.DIRT.defaultBlockState(),
                        start.east(), Blocks.GRANITE.defaultBlockState(),
                        start.east(2), Blocks.STONE.defaultBlockState(),
                        end, Blocks.STONE.defaultBlockState(), end.east(), Blocks.STONE.defaultBlockState())),
                "Overlapping parts did not keep first-visit order and last-part materials");
    }

    private static TiledPatch prepareTiles(ServerPlayer player) {
        var request = new JsonObject();
        var part = Values.box(PALETTE_AREA);
        var only = new JsonArray();
        only.add("minecraft:stone");
        only.add("minecraft:oak_log[axis=x]");
        part.add("only", only);
        var palette = new JsonArray();
        palette.add(material("minecraft:granite", 3));
        palette.add(material("minecraft:diorite", 1));
        part.add("palette", palette);
        part.addProperty("seed", 4835L);
        var parts = new JsonArray();
        parts.add(part);
        request.add("parts", parts);

        var select = new JsonArray();
        select.add(Values.box(BlockBox.of(new BlockPos(1, BUILD_Y, 1), new BlockPos(14, BUILD_Y, 14))));
        select.add(positions(new BlockPos(0, BUILD_Y, 6)));
        var nativeMask = new JsonObject();
        nativeMask.addProperty("shape", "native");
        nativeMask.add("mask", ShapeMask.encode(List.of(new BlockPos(0, BUILD_Y, 1), new BlockPos(0, BUILD_Y, 5))));
        select.add(nativeMask);
        request.add("select", select);

        var protect = new JsonArray();
        protect.add(positions(new BlockPos(3, BUILD_Y, 1)));
        var brush = new JsonObject();
        brush.addProperty("shape", "brush");
        brush.addProperty("brush", "disk");
        brush.addProperty("radius", 0);
        brush.add("points", positions(new BlockPos(6, BUILD_Y, 6), new BlockPos(8, BUILD_Y, 6)).get("positions"));
        protect.add(brush);
        request.add("protect", protect);

        var whole = draft(player, request);
        var expected = targets(whole.edits());
        int expectedCount = 0;
        for (BlockPos pos : PALETTE_AREA) {
            int x = pos.getX();
            int z = pos.getZ();
            boolean chosen = x >= 1 && x <= 14 && z >= 1 && z <= 14 || x == 0 && (z == 1 || z == 5 || z == 6);
            boolean guarded = x == 3 && z == 1 || x >= 6 && x <= 8 && z == 6;
            boolean accepted = Math.floorMod(x + 2 * z, 5) < 3;
            if (chosen && !guarded && accepted) {
                expectedCount++;
                require(expected.containsKey(pos), "Eligible patch cell omitted " + pos);
            } else {
                require(!expected.containsKey(pos), "Patch bypassed material or spatial masks " + pos);
            }
        }

        require(expected.size() == expectedCount, "Patch target count differs from independently checked selection");
        require("protected".equals(whole.excluded().get(new BlockPos(8, BUILD_Y, 6)))
                && "protected".equals(whole.excluded().get(new BlockPos(3, BUILD_Y, 1)))
                && "filtered by only".equals(whole.excluded().get(new BlockPos(1, BUILD_Y, 1))),
                "Patch did not preserve explicit protection and material-filter outcomes");
        long granite = expected.values().stream().filter(state -> state.is(Blocks.GRANITE)).count();
        require(granite > expectedCount * 0.65 && granite < expectedCount * 0.85,
                "The deterministic 3:1 palette did not produce a weighted mix");

        var huge = request.deepCopy();
        var hugeBox = huge.getAsJsonArray("parts").get(0).getAsJsonObject();
        hugeBox.add("from", point(-1_500_000, BUILD_Y, 0));
        hugeBox.add("to", point(1_500_000, BUILD_Y, 15));
        require(rejects(() -> BuildPlan.request(player.level(), huge)).getMessage().contains("raster budget"),
                "Uncropped build did not fail its raster budget");
        var left = huge.deepCopy();
        left.add("tile", Values.box(BlockBox.of(PALETTE_AREA.min(), new BlockPos(7, BUILD_Y, 15))));
        var right = huge.deepCopy();
        right.add("tile", Values.box(BlockBox.of(new BlockPos(8, BUILD_Y, 0), PALETTE_AREA.max())));
        var leftDraft = draft(player, left);
        var rightDraft = draft(player, right);
        var joined = targets(leftDraft.edits());
        targets(rightDraft.edits()).forEach((pos, state) -> require(joined.putIfAbsent(pos, state) == null,
                "Tiles overlapped at " + pos));
        require(expected.equals(joined), "Changing tile origins changed the palette or mask");

        var inverted = request.deepCopy();
        inverted.getAsJsonArray("select").get(0).getAsJsonObject().addProperty("invert", true);
        rejects(() -> draft(player, inverted));

        var mixedMask = request.deepCopy();
        mixedMask.getAsJsonArray("select").get(2).getAsJsonObject().add("from", Values.point(PALETTE_AREA.min()));
        rejects(() -> draft(player, mixedMask));

        var ambiguous = request.deepCopy();
        ambiguous.getAsJsonArray("parts").get(0).getAsJsonObject().addProperty("block", "minecraft:granite");
        rejects(() -> BuildPlan.request(player.level(), ambiguous));
        var invalidSeed = request.deepCopy();
        invalidSeed.getAsJsonArray("parts").get(0).getAsJsonObject().addProperty("seed", "4835");
        rejects(() -> BuildPlan.request(player.level(), invalidSeed));
        return new TiledPatch(request, expected, leftDraft.edits(), rightDraft.edits());
    }

    private static void checkPathStampSafety(ServerPlayer player) {
        var chest = new BlockPos(2, BUILD_Y + 2, 2);
        var door = chest.east();
        var clear = door.east();
        var floor = door.below();
        var source = chest.offset(0, 0, 3);
        var level = player.level();
        var targets = List.of(chest, door, door.above(), clear);
        var cells = new LinkedHashSet<>(targets);
        cells.add(floor);
        targets.forEach(pos -> cells.add(pos.offset(0, 0, 3)));

        for (var pos : cells) {
            require(level.getBlockState(pos).isAir(), "Automatic stamp safety fixture must start empty");
        }
        try {
            targets.forEach(pos -> level.setBlock(pos.offset(0, 0, 3), Blocks.STONE.defaultBlockState(), 2));
            var automatic = new JsonObject();
            automatic.add("source", Values.box(BlockBox.of(source)));
            var path = new JsonArray();

            for (var pos : targets) {
                path.add(Values.point(pos));
            }
            automatic.add("path", path);
            var routed = Stamp.plan(player, automatic).join();
            var direct = new JsonObject();
            direct.add("source", Values.box(BlockBox.of(source, source.offset(2, 1, 0))));
            direct.add("at", Values.point(chest));
            var directPlan = Stamp.plan(player, direct).join();
            var protections = new JsonArray();
            protections.add(Values.box(BlockBox.of(chest, door.above())));
            automatic.add("protect", protections);
            var protectedPath = Stamp.plan(player, automatic).join();
            level.setBlock(chest, Blocks.CHEST.defaultBlockState(), 2);
            level.setBlock(floor, Blocks.STONE.defaultBlockState(), 2);
            var lower = Blocks.OAK_DOOR.defaultBlockState().setValue(DoorBlock.HALF, DoubleBlockHalf.LOWER);
            level.setBlock(door, lower, 18);
            level.setBlock(door.above(), lower.setValue(DoorBlock.HALF, DoubleBlockHalf.UPPER), 18);

            try {
                TerrainTest.prepare(player, routed);
                throw new AssertionError("Path stamp allowed an unprotected block entity");
            } catch (IllegalArgumentException expected) {
                require(expected.getMessage().startsWith("Placement would replace a sensitive block at "),
                        "The stamp failed for a reason other than a sensitive target");
            }

            var filtered = TerrainTest.prepare(player, protectedPath);
            require(filtered.edits().size() == 1 && filtered.edits().getFirst().pos().equals(clear)
                    && filtered.excluded().keySet().equals(Set.of(chest, door, door.above())),
                    "An automatically placed stamp did not preserve late-arriving linked blocks and block entities");
            try {
                TerrainTest.prepare(player, directPlan);
                throw new AssertionError("Direct state-only stamping would silently remove the chest");
            } catch (IllegalArgumentException expected) {
                require(expected.getMessage().equals("Placement would replace a sensitive block at "
                        + chest.toShortString()), expected.getMessage());
            }
            level.setBlock(chest, Blocks.AIR.defaultBlockState(), 2);
            require(TerrainTest.prepare(player, directPlan).edits().size() == 4,
                    "A direct stamp inherited path placement safety");
        } finally {
            for (var pos : cells) {
                level.setBlock(pos, Blocks.AIR.defaultBlockState(), 2);
            }
        }
    }

    private static TerrainTest.Prepared draft(ServerPlayer player, JsonObject request) {
        return TerrainTest.prepare(player, BuildPlan.request(player.level(), request));
    }

    private static Map<BlockPos, BlockState> targets(List<NativeBatch.Edit> edits) {
        Map<BlockPos, BlockState> targets = new HashMap<>();
        for (var edit : edits) {
            require(targets.put(edit.pos(), edit.target().state()) == null, "Duplicate target " + edit.pos());
        }

        return targets;
    }

    private static void apply(ClientGameTestContext context, TestSingleplayerContext world,
            List<NativeBatch.Edit> edits) {
        var result = NativeEditTest.await(context, world.getServer().computeOnServer(server -> NativeBatch.submit(
                server.getPlayerList().getPlayers().getFirst(), edits, () -> true)));
        require(result.changes().size() == edits.size() && result.skipped().isEmpty(),
                "Native patch failed: " + result);
    }

    private static void checkPatch(ServerPlayer player, Map<BlockPos, BlockState> expected) {
        for (BlockPos pos : PALETTE_AREA) {
            var target = expected.get(pos);
            require(player.level().getBlockState(pos) == (target == null ? source(pos) : target),
                    "Unexpected material after tiled native patch at " + pos);
        }
    }

    private static BlockState source(BlockPos pos) {
        return switch (Math.floorMod(pos.getX() + 2 * pos.getZ(), 5)) {
            case 0, 2 -> Blocks.STONE.defaultBlockState();
            case 1 -> Blocks.OAK_LOG.defaultBlockState().setValue(RotatedPillarBlock.AXIS, Direction.Axis.X);
            case 3 -> Blocks.OAK_LOG.defaultBlockState().setValue(RotatedPillarBlock.AXIS, Direction.Axis.Z);
            default -> Blocks.AIR.defaultBlockState();
        };
    }

    private static JsonObject material(String block, int weight) {
        var result = new JsonObject();
        result.addProperty("block", block);
        result.addProperty("weight", weight);
        return result;
    }

    private static JsonObject positions(BlockPos... positions) {
        var result = new JsonObject();
        var array = new JsonArray();
        for (var position : positions) {
            array.add(Values.point(position));
        }

        result.add("positions", array);
        return result;
    }

    private static List<BlockPos> brushCells(ServerPlayer player, String name, int radius, int height) {
        var part = brush(name, radius);
        part.addProperty("height", height);
        part.add("center", point(0, 10, 0));
        return rasterCells(player, build(part));
    }

    private static JsonObject brush(String name, int radius) {
        var part = new JsonObject();
        part.addProperty("shape", "brush");
        part.addProperty("brush", name);
        part.addProperty("radius", radius);
        part.addProperty("block", "stone");
        return part;
    }

    private static JsonObject box(BlockPos from, BlockPos to, String block) {
        var part = new JsonObject();
        part.add("from", Values.point(from));
        part.add("to", Values.point(to));
        part.addProperty("block", block);
        return part;
    }

    private static JsonObject build(JsonObject... parts) {
        var args = new JsonObject();
        var array = new JsonArray(parts.length);
        for (var part : parts) {
            array.add(part);
        }
        args.add("parts", array);
        return args;
    }

    private static List<BlockPos> rasterCells(ServerPlayer player, JsonObject args) {
        var plan = BuildPlan.request(player.level(), args);
        if (!plan.paged()) {
            return List.copyOf(plan.targets());
        }

        var cells = new LinkedHashSet<BlockPos>();
        while (plan.nextPage()) {
            if (plan.hasPage()) {
                long section = SectionPos.asLong(plan.targets().iterator().next());
                for (var pos : plan.targets()) {
                    require(SectionPos.asLong(pos) == section && cells.add(pos),
                            "Box raster repeated a cell or mixed sections on a page");
                }
            }
        }
        return List.copyOf(cells);
    }

    private static JsonArray point(int x, int y, int z) {
        JsonArray result = new JsonArray(3);
        result.add(x);
        result.add(y);
        result.add(z);
        return result;
    }

    private static IllegalArgumentException rejects(Runnable action) {
        try {
            action.run();
        } catch (IllegalArgumentException expected) {
            return expected;
        }

        throw new AssertionError("Expected build or brush request rejection");
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
