package me.bluefunny.atelier.test;

import java.util.HashSet;
import java.util.List;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.moulberry.axiom.clipboard.Clipboard;
import com.moulberry.axiom.tools.ToolManager;

import net.minecraft.core.BlockPos;

import me.bluefunny.atelier.client.NativeShape;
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
        rejects(() -> NativeShape.calculate(shape("cuboid", 33, 33, 33)), "blocks (limit");
        JsonObject invalid = shape("cone", 9, 9, 9);
        invalid.addProperty("coneRounding", 2);
        rejects(() -> NativeShape.calculate(invalid), "coneRounding");
        require(selection.equals(AxiomBaseline.SelectionSnapshot.capture())
                && clipboard == Clipboard.INSTANCE.getClipboard() && tool == ToolManager.getCurrentToolIndex(),
                "Shape calculation changed player editing state");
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
