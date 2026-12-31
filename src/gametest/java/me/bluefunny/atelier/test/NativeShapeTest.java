package me.bluefunny.atelier.test;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.zip.DeflaterOutputStream;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.moulberry.axiom.clipboard.Clipboard;
import com.moulberry.axiom.tools.ToolManager;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.Half;

import me.bluefunny.atelier.axiom.AxiomTool;
import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.NativeShape;
import me.bluefunny.atelier.client.axiom.EditorChecks;
import me.bluefunny.atelier.edit.BuildMaterials;
import me.bluefunny.atelier.geometry.ShapeMask;
import me.bluefunny.atelier.protocol.ToolCatalog;
import me.bluefunny.atelier.protocol.Values;

public final class NativeShapeTest {
    private NativeShapeTest() {
    }

    public static void run() {
        var selection = AxiomBaseline.SelectionSnapshot.capture();
        var clipboard = Clipboard.INSTANCE.getClipboard();
        int tool = ToolManager.getCurrentToolIndex();
        for (String type : List.of("torus", "capsule", "pyramid", "cone")) {
            JsonObject args = shape(type, 9, 7, 9);
            if (type.equals("torus")) {
                args.addProperty("ringH", 3);
                args.addProperty("ringV", 3);
            }

            var points = NativeShape.calculate(args);
            require(!points.isEmpty() && points.size() == new HashSet<>(points).size(),
                    type + " is empty or duplicated");
            require(points.stream().allMatch(p -> Math.abs(p.getX()) <= 10 && Math.abs(p.getZ()) <= 10
                    && Math.abs(p.getY() - 80) <= 10), type + " exceeded its expected bounds");
            if (type.equals("torus")) {
                require(!points.contains(new BlockPos(0, 80, 0)), "Torus should have an open center");
            }
        }

        JsonObject box = shape("cuboid", 9, 3, 3);
        var unrotated = NativeShape.calculate(box);
        box.addProperty("yaw", 90);
        var rotated = NativeShape.calculate(box);
        require(span(unrotated, true) > span(unrotated, false), "Cuboid is not elongated on X");
        require(span(rotated, false) > span(rotated, true), "Yaw did not rotate the cuboid");
        alignmentAndFilters();
        JsonObject hollow = shape("sphere", 9, 9, 9);
        hollow.addProperty("hollow", true);
        require(!NativeShape.calculate(hollow).contains(new BlockPos(0, 80, 0)), "Hollow sphere retained its center");
        JsonObject diameter32 = shape("sphere", 32, 32, 32);
        diameter32.addProperty("hollow", true);
        var largeShell = NativeShape.calculate(diameter32);
        require(largeShell.size() > 1_000 && largeShell.size() < NativeShape.MAX_OUTPUT_BLOCKS
                && !largeShell.contains(new BlockPos(0, 80, 0)), "A diameter-32 hollow sphere should fit the budget");
        diameter32.addProperty("yaw", 45);
        var rotatedShell = NativeShape.calculate(diameter32);
        require(rotatedShell.size() > 1_000 && !rotatedShell.contains(new BlockPos(0, 80, 0)),
                "The diagonal raster bounds rejected or filled a diameter-32 hollow sphere");
        JsonObject tooLarge = shape("cuboid", 64, 64, 64);
        rejects(() -> NativeShape.calculate(tooLarge), "candidate cells");
        rejects(() -> NativeShape.masks(tooLarge), "candidate cells");
        rejects(() -> NativeShape.calculate(shape("cuboid", 33, 33, 33)), "blocks (limit");
        JsonObject invalid = shape("cone", 9, 9, 9);
        invalid.addProperty("coneRounding", 2);
        rejects(() -> NativeShape.calculate(invalid), "coneRounding");
        nativeMaskWindows();
        variableWidthPath();
        absoluteElevation();
        scriptErrors();
        require(selection.equals(AxiomBaseline.SelectionSnapshot.capture())
                && clipboard == Clipboard.INSTANCE.getClipboard() && tool == ToolManager.getCurrentToolIndex(),
                "Shape calculation changed player editing state");
    }

    private static void nativeMaskWindows() {
        for (String type : List.of("sphere", "cuboid", "octahedron", "cylinder", "supersphere", "supercylinder",
                "capsule", "tube", "cone", "pyramid", "torus", "dodecahedron", "icosahedron")) {
            var args = shape(type, 10, 9, 6);
            args.add("center", Values.point(new BlockPos(-17, 83, 28)));
            args.addProperty("centerEvenDiameters", false);
            args.addProperty("yaw", 37);
            args.addProperty("hollow", type.equals("sphere") || type.equals("cuboid"));
            if (type.equals("torus")) {
                args.addProperty("ringH", 3);
                args.addProperty("ringV", 3);
            }
            var nativeCells = NativeShape.calculate(args);
            var cells = new ArrayList<BlockPos>();
            NativeShape.masks(args).forEach(page -> ShapeMask.emit(page, cells::add));
            require(cells.equals(nativeCells), type + " masks moved, lost, duplicated or reordered native cells");
        }

        var box = shape("cuboid", 33, 33, 33);
        var pages = NativeShape.masks(box);
        require(pages.size() > 1, "Native output larger than the immediate cap was not partitioned");
        var emitted = new ArrayList<BlockPos>();
        for (var page : pages) {
            var area = Values.box(page);
            require((long) area.sizeX() * area.sizeY() * area.sizeZ() <= NativeShape.MAX_OUTPUT_BLOCKS,
                    "Native mask exceeds its transport window");
            ShapeMask.emit(page, emitted::add);
        }
        var expected = NativeShape.calculate(box, candidates -> require(candidates > NativeShape.MAX_OUTPUT_BLOCKS
                && candidates <= NativeShape.MAX_RASTER_CELLS, "Unexpected native candidate cost " + candidates));
        require(emitted.equals(expected) && new HashSet<>(emitted).size() == emitted.size(),
                "Native masks changed the placement order or covered a cell twice");
    }

    private static void variableWidthPath() {
        var area = new BlockBox(new BlockPos(-7, 74, -7), new BlockPos(31, 86, 7));
        var scene = testScene(area, false);
        var first = new BlockPos(0, 80, 0);
        var last = new BlockPos(24, 80, 0);
        for (var controls : List.of(List.of(first, last), List.of(first, first.east(3), last))) {
            var points = new JsonArray();
            controls.forEach(pos -> points.add(Values.point(pos)));
            var args = tool(area, AxiomTool.PATH, points);
            var config = args.getAsJsonObject("config");
            config.addProperty("block", "gold_block");
            config.addProperty("radius", 1);
            config.addProperty("endRadius", 5);
            var changes = EditorChecks.expected(scene, AxiomTool.PATH, args);
            require(!changes.containsKey(first.east(4).south(3)) && changes.containsKey(last.west(2).south(3)),
                    "Path width was not interpolated by distance along the full path");
            for (int x = 0; x <= 24; x++) {
                require(changes.containsKey(first.east(x)), "Path has a gap at " + x);
            }
        }
    }

    private static void absoluteElevation() {
        var base = new BlockPos(0, 299, 0);
        var target = base.above();
        var area = new BlockBox(base, target);
        var points = new JsonArray();
        points.add(Values.point(base));
        var scene = testScene(area, true);
        var args = tool(area, AxiomTool.ELEVATION, points);
        var config = args.getAsJsonObject("config");
        config.addProperty("mode", "absolute");
        config.addProperty("height", target.getY());
        var placed = EditorChecks.expected(scene, AxiomTool.ELEVATION, args).get(target);
        require(placed != null && placed.state().is(Blocks.STONE), "Absolute elevation missed Y=300");

        config.addProperty("mode", "relative");
        rejects(() -> EditorChecks.expected(scene, AxiomTool.ELEVATION, args), "height must be between -256 and 256");
        config.addProperty("mode", "absolute");
        config.addProperty("height", AtelierClient.workLevel().getMaxY() + 1);
        rejects(() -> EditorChecks.expected(scene, AxiomTool.ELEVATION, args), "height must be between");
    }

    private static void scriptErrors() {
        var area = BlockBox.of(new BlockPos(0, 80, 0));
        var points = new JsonArray();
        points.add(Values.point(area.min()));
        var scene = testScene(area, false);
        var args = tool(area, AxiomTool.SCRIPT_BRUSH, points);
        var config = args.getAsJsonObject("config");
        config.addProperty("script", "return (");
        rejects(() -> EditorChecks.expected(scene, AxiomTool.SCRIPT_BRUSH, args), "Lua brush syntax error");
        config.addProperty("script", "return missingFunction()");
        rejects(() -> EditorChecks.expected(scene, AxiomTool.SCRIPT_BRUSH, args), "Lua brush runtime error");
        config.addProperty("script", "while true do end");
        rejects(() -> EditorChecks.expected(scene, AxiomTool.SCRIPT_BRUSH, args), "budget exceeded");
    }

    private static JsonObject tool(BlockBox area, AxiomTool tool, JsonArray points) {
        var args = Values.box(area);
        args.addProperty("op", tool.id());
        var config = new JsonObject();
        config.add("points", points);
        args.add("config", config);
        return args;
    }

    private static JsonObject testScene(BlockBox area, boolean stoneFloor) {
        var scene = Values.box(area);
        scene.addProperty("encoding", "block-state-rle-deflate-v1");
        scene.addProperty("unknown", 0);
        scene.add("missingChunks", new JsonArray());
        scene.addProperty("entityPresence", "");
        var bytes = new ByteArrayOutputStream();
        int layer = area.sizeX() * area.sizeZ();
        try (var output = new DataOutputStream(new DeflaterOutputStream(bytes))) {
            if (stoneFloor) {
                output.writeInt(Block.getId(Blocks.STONE.defaultBlockState()));
                output.writeInt(layer);
            }
            output.writeInt(Block.getId(Blocks.AIR.defaultBlockState()));
            output.writeInt(layer * (area.sizeY() - (stoneFloor ? 1 : 0)));
        } catch (IOException e) {
            throw new AssertionError(e);
        }
        scene.addProperty("data", Base64.getEncoder().encodeToString(bytes.toByteArray()));
        return scene;
    }

    private static void alignmentAndFilters() {
        var even = shape("cuboid", 8, 3, 4);
        even.addProperty("block", "gold_block");
        var centered = NativeShape.calculate(even);
        var options = new JsonObject();
        options.addProperty("centerEvenDiameters", true);
        var explicit = even.deepCopy();
        explicit.add("options", options);
        ToolCatalog.expandOptions("atelier_shape", explicit);
        require(centered.equals(NativeShape.calculate(explicit)),
                "Omitting centering must use the native true default");

        String partial = "oak_stairs[facing=east,waterlogged=false]";
        var any = new JsonArray();
        any.add(partial);
        any.add("stone");
        options.add("only", any);
        options.addProperty("centerEvenDiameters", false);
        even.add("options", options);
        ToolCatalog.expandOptions("atelier_shape", even);
        var uncentered = NativeShape.calculate(even);
        require(!uncentered.isEmpty() && !uncentered.equals(centered), "Explicit false did not change even centering");
        even.addProperty("yaw", 90);
        var rotated = NativeShape.calculate(even);
        require(span(uncentered, true) > span(uncentered, false) && span(rotated, false) > span(rotated, true),
                "Uncentered even diameters did not rotate");

        var level = AtelierClient.workLevel();
        var east = Blocks.OAK_STAIRS.defaultBlockState().setValue(StairBlock.FACING, Direction.EAST);
        var eastTop = east.setValue(StairBlock.HALF, Half.TOP);
        var west = east.setValue(StairBlock.FACING, Direction.WEST);
        var wet = east.setValue(BlockStateProperties.WATERLOGGED, true);
        var stone = Blocks.STONE.defaultBlockState();
        var spruce = Blocks.SPRUCE_STAIRS.defaultBlockState().setValue(StairBlock.FACING, Direction.EAST);
        var byId = BuildMaterials.blockMatch(level, "oak_stairs");
        require(byId.test(eastTop) && byId.test(west) && byId.test(wet) && !byId.test(spruce),
                "Omitting attributes did not preserve ID-only matching");
        var one = BuildMaterials.only(level, new JsonPrimitive(partial));
        require(one.test(east) && one.test(eastTop) && !one.test(west) && !one.test(wet)
                && !one.test(spruce) && !one.test(stone), "The single filter did not intersect ID and explicit states");
        var alternatives = BuildMaterials.only(level, even.get("only"));
        require(alternatives.test(eastTop) && alternatives.test(stone) && !alternatives.test(west)
                && !alternatives.test(wet) && !alternatives.test(spruce),
                "The shape options array did not preserve the union of explicit filters");
    }

    private static JsonObject shape(String type, int x, int y, int z) {
        JsonObject args = new JsonObject();
        args.addProperty("type", type);
        args.add("center", Values.point(new BlockPos(0, 80, 0)));
        JsonArray size = new JsonArray();
        size.add(x);
        size.add(y);
        size.add(z);
        args.add("size", size);
        return args;
    }

    private static int span(List<BlockPos> points, boolean x) {
        return points.stream().mapToInt(pos -> x ? pos.getX() : pos.getZ()).max().orElseThrow()
                - points.stream().mapToInt(pos -> x ? pos.getX() : pos.getZ()).min().orElseThrow();
    }

    private static void rejects(Runnable action, String expectedMessage) {
        try {
            action.run();
        } catch (IllegalArgumentException expected) {
            require(expected.getMessage().contains(expectedMessage), "Unexpected shape rejection: " + expected);
            return;
        }

        throw new AssertionError("Expected shape rejection");
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
