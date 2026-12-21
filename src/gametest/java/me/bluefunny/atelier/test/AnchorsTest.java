package me.bluefunny.atelier.test;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.moulberry.axiom.UserAction;
import com.moulberry.axiom.buildertools.BuilderToolManager;

import net.minecraft.client.Minecraft;
import net.minecraft.commands.arguments.EntityAnchorArgument;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;

import me.bluefunny.atelier.client.Anchors;
import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.ui.SelectionTool;

public final class AnchorsTest {
    private AnchorsTest() {
    }

    public static void run(Minecraft client) {
        checkEditing();
        checkViewRelativeWheel(client);
        var single = new Anchors();
        single.begin(BlockPos.ZERO);
        single.begin(BlockPos.ZERO.above());
        require(single.size() == 2 && single.entries().getFirst().isPoint(), "Second click dropped first cell");
        single.drag(new BlockPos(2, 5, 7));
        single.drag(new BlockPos(5, 6, 7));
        single.finishDrag();
        require(single.entries().getLast().to().equals(new BlockPos(5, 6, 7)), "Drag endpoint");
        single.undo();
        require(single.size() == 1, "Drag must be a single undo");
        var snapshot = single.snapshot(client);
        single.rename(0, "Garden");
        single.add(BlockPos.ZERO.north());
        require(single.entries().getLast().number() == 1 && single.lastId() != 1, "Number reuse changed IDs");
        require(!snapshot.toString().contains("Garden"), "Changed submitted selection");
        single.remove(1);
        single.remove(0);
        single.add(BlockPos.ZERO);
        require(single.entries().getFirst().number() == 1, "Empty list failed to restart numbering");
        verifyEmptyAndUndo();
        verifyPointAndBox();
        verifyFrozenCoordinatesAndSnapshots(client);
        verifyPointSpans(client);
        builderMode(client);
    }

    private static void checkEditing() {
        var a = new Anchors();
        a.add(new BlockPos(5, 70, 6));
        require(a.extend(new BlockPos(1, 70, 1)) && a.rename(0, "Glass"), "Selection setup");
        var box = a.entries().getFirst();
        var up = net.minecraft.core.Direction.UP;
        require(a.beginEdit(box, box.to(), false), "Resize grip");
        a.scroll(up, -1);
        require(a.find(box.id()).to().equals(box.to().below()), "Backwards from one layer");
        a.scroll(up, 1);
        require(a.find(box.id()).equals(box), "Return to one layer");
        a.scroll(up, 2);
        a.drag(box.to());
        a.finishDrag();
        var current = a.find(box.id());
        require(current.from().equals(box.from()) && current.to().getY() == 72 && current.name().equals("Glass"),
                "Thickness or identity");
        require(a.beginEdit(current, current.from(), false) && a.movingCorner(current, true)
                && !a.movingCorner(current, false), "First grip");
        a.scroll(net.minecraft.core.Direction.WEST, 2);
        a.scroll(up, 1);
        a.scroll(net.minecraft.core.Direction.SOUTH, -20);
        var changed = a.find(current.id());
        require(changed.to().equals(current.to()) && changed.from().equals(new BlockPos(3, 71, -14)),
                "Old grip, reversed look, axis change and thin layer " + changed);
        a.cancelDrag();
        require(a.beginEdit(current, current.from(), false), "First corner");
        a.drag(current.from().east());
        a.drag(current.from().east(2));
        a.finishDrag();
        require(a.find(box.id()).from().equals(current.from().east(2)) && a.undo() && a.find(box.id()).equals(current),
                "Handle undo");
        require(a.beginEdit(current, current.to(), true), "Move grip");
        a.drag(current.to().north(3));
        a.finishDrag();
        require(a.find(box.id()).from().equals(current.from().north(3))
                && a.find(box.id()).to().equals(current.to().north(3)) && a.undo(), "Move");
        a.result(current, "building");
        require(!a.beginEdit(current, current.from(), false) && !a.undo(), "Busy selection");
        a.result(current, null);
        require(a.undo() && a.find(box.id()).equals(box), "Undo thickness");
        require(a.beginEdit(box, box.from(), false), "Could not start cancel test");
        a.drag(box.from().above());
        a.cancelDrag();
        require(a.find(box.id()).equals(box) && !a.dragging(), "Cancel moved a previous region");
        int size = a.size();
        a.begin(box.from());
        a.holdAir();
        a.drag(box.to());
        a.cancelDrag();
        require(a.size() == size && !a.airDrag(), "New region survived cancellation");
        a.begin(box.from());
        a.drag(box.to());
        a.scroll(up, 4);
        a.scroll(net.minecraft.core.Direction.SOUTH, 1);
        a.scroll(up, -6);
        a.scroll(up, -1);
        a.drag(box.to());
        var drawn = a.find(a.lastId());
        require(drawn.from().equals(box.from()) && drawn.to().equals(box.to().south().below(3)),
                "Wheel changed the fixed endpoint");
        a.finishDrag();
    }
    private static void checkViewRelativeWheel(Minecraft client) {
        var center = new BlockPos(4, 77, 3);
        for (var dir : net.minecraft.core.Direction.values()) {
            for (boolean first : new boolean[]{true, false}) {
                var a = new Anchors();
                var behind = center.relative(dir, -2);
                a.add(first ? behind : center);
                a.extend(first ? center : behind);
                var original = a.entries().getFirst();
                require(a.beginEdit(original, behind, false), "Grab corner " + dir);
                int position = -2;
                for (int steps : new int[]{1, 1, 1, -1, -1, 3, -4}) {
                    a.scroll(dir, steps);
                    a.drag(behind);
                    position += steps;
                    var current = a.find(original.id());
                    require((first ? current.to() : current.from()).equals(center)
                            && (first ? current.from() : current.to()).equals(center.relative(dir, position)),
                            "Reversed endpoint at " + dir + " first=" + first + " step=" + steps);
                }
                a.cancelDrag();
                require(a.find(original.id()).equals(original), "Cancel lost original corner");
            }
        }
        var a = new Anchors();
        var top = new BlockPos(0, client.level.getMaxY(), 0);
        var low = new BlockPos(0, client.level.getMinY(), 0);
        require(!a.add(top.above()) && !a.add(low.below()) && a.size() == 0, "Invalid point stored");
        a.begin(top);
        a.drag(top.above());
        require(a.rejectedDrag() != null && a.entries().getFirst().to().equals(top), "Invalid drag entered model");
        a.finishDrag();
        require(a.size() == 0 && !a.undo(), "Released invalid region created an undo entry");
        a.add(low);
        require(!a.extend(low.below()) && a.extend(top), "Invalid extension");
        var box = a.entries().getFirst();
        require(a.beginEdit(box, top, false), "Top grip");
        a.scroll(net.minecraft.core.Direction.UP, 2);
        require(a.rejectedDrag().to().equals(top.above(2)), "Red preview did not follow scroll");
        a.scroll(net.minecraft.core.Direction.UP, -3);
        require(a.rejectedDrag() == null && a.find(box.id()).to().equals(top.below()), "Drag did not recover");
        a.drag(top.above(2));
        a.finishDrag();
        require(a.find(box.id()).equals(box) && a.rejectedDrag() == null, "Invalid edit must restore both endpoints");
        require(a.beginEdit(box, low, true), "Move grip");
        a.drag(low.below());
        require(a.rejectedDrag() != null && a.find(box.id()).equals(box), "Move through floor was accepted");
        a.finishDrag();
    }

    private static void builderMode(Minecraft client) {
        int original = BuilderToolManager.getToolSlotSelected();
        var player = client.player;
        var anchors = AtelierClient.session().anchors();
        int slot = BuilderToolManager.getToolCount() - 1;
        boolean previous = BuilderToolManager.isToolSlotActive();
        float yaw = player.getYRot(), pitch = player.getXRot();
        var keys = player.input.keyPresses;
        try {
            BuilderToolManager.setToolSlotSelected(slot);
            BuilderToolManager.setToolSlotActive(true, false);
            require(BuilderToolManager.selectedToolIs(SelectionTool.class) && BuilderToolManager.isToolSlotActive(),
                    "Axiom did not activate Atelier");
            player.input.keyPresses = net.minecraft.world.entity.player.Input.EMPTY;
            player.lookAt(EntityAnchorArgument.Anchor.EYES, Vec3.atCenterOf(RiverFixture.NORTH));
            BuilderToolManager.callAction(UserAction.LEFT_MOUSE, null);
            BuilderToolManager.callAction(UserAction.RIGHT_MOUSE, null);
            require(anchors.size() == 1 && anchors.entries().getFirst().box(), "Axiom clicks did not create a region");
            BuilderToolManager.setPos1(player.blockPosition());
            BuilderToolManager.setPos2(player.blockPosition().above(2));
            anchors.rename(1, "Garden");
            var snapshot = anchors.snapshot(client);
            anchors.remove(0);
            require(anchors.size() == 1 && anchors.lastId() == 2 && snapshot.getAsJsonArray("points").size() == 2 &&
                    snapshot.getAsJsonArray("points").get(1).getAsJsonObject().get("name").getAsString()
                            .equals("Garden"),
                    "Editing selections changed an older reference");
            player.input.keyPresses = new net.minecraft.world.entity.player.Input(false, false, false, false, false,
                    true, false);
            BuilderToolManager.callAction(UserAction.RIGHT_MOUSE, null);
            require(client.screen == null, "Sneak and right click opened selection manager");
            BuilderToolManager.setToolSlotSelected(original);
            require(anchors.size() == 1, "Switching Axiom modes erased selections");
        } finally {
            player.input.keyPresses = keys;
            player.setYRot(yaw);
            player.setXRot(pitch);
            BuilderToolManager.setToolSlotSelected(original);
            BuilderToolManager.setToolSlotActive(previous, false);
            anchors.clear();
        }
    }

    private static void verifyEmptyAndUndo() {
        Anchors anchors = new Anchors();
        require(!anchors.extend(BlockPos.ZERO), "Cannot extend an empty anchor list.");
        require(!anchors.undo(), "Empty history reported a successful undo.");
        require(anchors.all().isEmpty(), "Undo on an empty list changed anchors.");
        JsonObject missingContext = anchors.snapshot(null);
        require(!missingContext.get("ok").getAsBoolean(), "Missing client context should return a readable error.");
        require(missingContext.has("error"), "Missing client context omitted its error message.");
    }

    private static void verifyPointAndBox() {
        Anchors anchors = new Anchors();
        BlockPos first = new BlockPos(8, 64, 3);
        BlockPos opposite = new BlockPos(2, 70, 9);
        anchors.add(first);
        require(anchors.all().equals(java.util.List.of(BlockBox.of(first))), "Added point was not a single-cell box.");
        require(anchors.extend(opposite), "Last single point could not be extended.");
        BlockBox expected = BlockBox.of(first, opposite);
        require(anchors.all().equals(java.util.List.of(expected)), "Extended anchor did not cover both corners.");
        require(!anchors.extend(BlockPos.ZERO), "An already extended box was extended again.");

        anchors.add(new BlockPos(-4, 80, 12));
        require(anchors.all().size() == 2, "Multiple references were not kept in insertion order.");
        require(anchors.undo(), "Adding a point should be undoable.");
        require(anchors.all().equals(java.util.List.of(expected)), "Undo did not remove the latest appended point.");
        anchors.undo();
        require(anchors.all().equals(java.util.List.of(BlockBox.of(first))),
                "Undo did not restore the prior single point.");
        anchors.undo();
        require(anchors.all().isEmpty(), "Undo did not remove the original point.");

        anchors.add(first);
        require(anchors.extend(first), "A same-coordinate second corner must still form a box reference.");
        require(!anchors.extend(first), "A same-coordinate box was mistaken for an unextended point.");
        anchors.undo();
        require(anchors.extend(opposite), "Undo did not restore the same-coordinate box to a point.");

        anchors.clear();
        require(!anchors.undo(), "Cleared history reported a successful undo.");
        require(anchors.all().isEmpty(), "Undo after clear restored a cleared anchor.");
    }

    private static void verifyFrozenCoordinatesAndSnapshots(Minecraft client) {
        Anchors anchors = new Anchors();
        BlockPos.MutableBlockPos moving = new BlockPos.MutableBlockPos(1, 2, 3);
        anchors.add(moving);
        moving.set(40, 50, 60);
        require(anchors.all().get(0).min().equals(new BlockPos(1, 2, 3)), "Added mutable position was not copied.");

        BlockPos.MutableBlockPos second = new BlockPos.MutableBlockPos(4, 5, 6);
        require(anchors.extend(second), "Mutable second corner could not extend the point.");
        second.set(-10, -20, -30);
        BlockBox frozenBox = BlockBox.of(new BlockPos(1, 2, 3), new BlockPos(4, 5, 6));
        require(anchors.all().get(0).equals(frozenBox), "Extended mutable position was not copied.");

        JsonObject sent = anchors.snapshot(client);
        require(sent.get("ok").getAsBoolean(), "Live client context did not produce a snapshot: " + sent);
        require(sent.get("dimension").getAsString().equals(client.level.dimension().location().toString()),
                "Snapshot dimension did not match the current world.");
        JsonArray sentPoints = sent.getAsJsonArray("points");
        require(sentPoints.size() == 1, "Snapshot omitted the selected box: " + sent);
        JsonObject sentBox = sentPoints.get(0).getAsJsonObject();
        require(sentBox.get("id").getAsInt() == 1, "Snapshot IDs must start at one.");
        require(sentBox.get("from").equals(position(1, 2, 3)),
                "Snapshot changed the first selected coordinate: " + sent);
        require(sentBox.get("to").equals(position(4, 5, 6)),
                "Snapshot changed the second selected coordinate: " + sent);

        anchors.add(new BlockPos(7, 8, 9));
        JsonObject selectedAgain = anchors.snapshot(client);
        require(sentPoints.size() == 1, "Later selection changed an earlier frozen snapshot.");
        require(selectedAgain.getAsJsonArray("points").size() == 2,
                "New selection was not captured in a new snapshot.");
        require(selectedAgain.getAsJsonArray("points").get(1).getAsJsonObject().get("id").getAsInt() == 2,
                "Later reference did not receive the next ID.");
        require(!selectedAgain.has("pointSpan"), "A box and a point cannot determine a point span.");

        try {
            anchors.all().clear();
            throw new AssertionError("Anchor snapshot list must be read-only.");
        } catch (UnsupportedOperationException expected) {
            // The returned list is a read-only snapshot.
        }
    }

    private static void verifyPointSpans(Minecraft client) {
        var northBank = new BlockPos(15, 79, 0);
        var southBank = new BlockPos(15, 79, 16);
        var anchors = new Anchors();
        anchors.add(northBank);
        require(!anchors.snapshot(client).has("pointSpan"), "A single point cannot determine a span.");
        anchors.add(southBank);
        var frozen = anchors.snapshot(client);
        assertSpan(frozen, position(0, 0, 16), "south", 16, 0, "z", "x");
        var span = frozen.getAsJsonObject("pointSpan");
        require(span.get("from").equals(position(15, 79, 0)) && span.get("to").equals(position(15, 79, 16)),
                "Span must keep its endpoints in selection order: " + span);
        var suggested = span.getAsJsonObject("survey");
        require(suggested != null && suggested.get("from").equals(position(12, 71, -3))
                && suggested.get("to").equals(position(18, 82, 19)),
                "Short span should suggest a local summary range: " + span);
        anchors.add(northBank.east());
        require(!anchors.snapshot(client).has("pointSpan"), "Three points cannot determine a single span.");
        anchors.undo();
        require(anchors.extend(southBank), "Unable to extend the second point in this fixture.");
        require(!anchors.snapshot(client).has("pointSpan"),
                "An explicit box remains a box when both corners coincide.");
        assertSpan(frozen, position(0, 0, 16), "south", 16, 0, "z", "x");

        var reversed = snapshot(client, southBank, northBank);
        assertSpan(reversed, position(0, 0, -16), "north", 16, 0, "z", "x");
        var reversedSpan = reversed.getAsJsonObject("pointSpan");
        require(reversedSpan.get("from").equals(span.get("to")) && reversedSpan.get("to").equals(span.get("from"))
                && reversedSpan.get("survey").equals(suggested), "Reversing a span must preserve its survey range.");
        assertSpan(snapshot(client, northBank, northBank.offset(8, 1, 0)), position(8, 1, 0), "east", 8, 1, "x", "z");
        assertSpan(snapshot(client, northBank, northBank.west(8)), position(-8, 0, 0), "west", 8, 0, "x", "z");
        assertSpan(snapshot(client, northBank, northBank.offset(-3, 2, 4)), position(-3, 2, 4), "southwest", 5, 2, null,
                null);
        assertSpan(snapshot(client, northBank, northBank.below(6)), position(0, -6, 0), "none", 0, -6, null, null);

        var longSpan = snapshot(client, northBank, northBank.offset(0, 0, 128));
        require(!longSpan.getAsJsonObject("pointSpan").has("survey"), "A long span should omit a large survey range.");
        var highPoint = new BlockPos(15, client.level.getMaxY(), 0);
        var highSpan = snapshot(client, highPoint, highPoint.east());
        require(!highSpan.getAsJsonObject("pointSpan").has("survey"), "A survey range must fit the world height.");
    }

    private static JsonObject snapshot(Minecraft client, BlockPos first, BlockPos second) {
        var anchors = new Anchors();
        anchors.add(first);
        anchors.add(second);
        return anchors.snapshot(client);
    }

    private static void assertSpan(JsonObject snapshot, JsonArray delta, String direction, double distance,
            int vertical,
            String lengthAxis, String widthAxis) {
        var span = snapshot.getAsJsonObject("pointSpan");
        require(span != null && span.getAsJsonArray("delta").equals(delta)
                && span.get("horizontalDirection").getAsString().equals(direction)
                && span.get("horizontalDistance").getAsDouble() == distance
                && span.get("verticalDelta").getAsInt() == vertical,
                "Incorrect point span: " + span);
        if (lengthAxis == null) {
            require(!span.has("lengthAxis") && !span.has("widthAxis"),
                    "A diagonal or vertical span has no horizontal axes.");
        } else {
            require(span.get("lengthAxis").getAsString().equals(lengthAxis)
                    && span.get("widthAxis").getAsString().equals(widthAxis),
                    "Incorrect length and width axes: " + span);
        }
    }

    private static JsonArray position(int x, int y, int z) {
        JsonArray result = new JsonArray();
        result.add(x);
        result.add(y);
        result.add(z);
        return result;
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
