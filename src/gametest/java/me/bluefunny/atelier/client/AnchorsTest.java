package me.bluefunny.atelier.client;

import java.util.List;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.moulberry.axiom.UserAction;
import com.moulberry.axiom.buildertools.BuilderToolManager;

import net.minecraft.client.Minecraft;
import net.minecraft.commands.arguments.EntityAnchorArgument;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.entity.player.Input;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;

import me.bluefunny.atelier.client.ui.SelectionTool;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.survey.Survey;

public final class AnchorsTest {
    private AnchorsTest() {
    }

    public static void run(Minecraft client, BlockPos target) {
        checkEditing();
        checkOverlapEditing();
        checkViewRelativeWheel(client);
        var single = new Anchors();
        single.begin(BlockPos.ZERO);
        single.begin(BlockPos.ZERO.above());
        require(single.size() == 2 && single.entries().getFirst().isPoint(), "Second click dropped first cell");
        single.drag(new BlockPos(2, 5, 7));
        single.drag(new BlockPos(5, 6, 7));
        single.finishDrag();
        require(single.entries().getLast().to().equals(new BlockPos(5, 6, 7)), "Drag endpoint");
        single.remove(1);
        require(single.size() == 1 && single.entries().getFirst().isPoint(), "Removing the box also removed the point");

        var snapshot = single.snapshot(client);
        single.rename(0, "Garden");
        single.add(BlockPos.ZERO.north());
        require(single.entries().getLast().number() == 1 && single.lastId() != 1, "Number reuse changed IDs");
        require(!snapshot.toString().contains("Garden"), "Changed submitted selection");
        single.remove(1);
        single.remove(0);
        single.add(BlockPos.ZERO);
        require(single.entries().getFirst().number() == 1, "Empty list failed to restart numbering");
        verifyEmptySelection();
        verifyPointAndBox();
        verifyNamesAndLocks();
        verifyFrozenCoordinatesAndSnapshots(client);
        verifyPointSpans(client);
        builderMode(client, target);
    }

    private static void checkEditing() {
        var a = new Anchors();
        a.add(new BlockPos(5, 70, 6));
        require(a.extend(new BlockPos(1, 70, 1)) && a.rename(0, "Glass"), "Selection setup");
        var box = a.entries().getFirst();
        var up = Direction.UP;
        require(a.beginEdit(box, box.to(), false), "Resize grip");
        a.scroll(up, -1, p -> true);
        require(a.find(box.id()).to().equals(box.to().below()), "Backwards from one layer");
        a.scroll(up, 1, p -> true);
        require(a.find(box.id()).equals(box), "Return to one layer");
        a.scroll(up, 2, p -> true);
        a.drag(box.to());
        a.finishDrag();
        var current = a.find(box.id());
        require(current.from().equals(box.from()) && current.to().getY() == 72 && current.name().equals("Glass"),
                "Thickness or identity");
        require(a.beginEdit(current, current.from(), false) && a.movingCorner(current, true)
                && !a.movingCorner(current, false), "First grip");
        a.scroll(Direction.WEST, 2, p -> true);
        a.scroll(up, 1, p -> true);
        a.scroll(Direction.SOUTH, -20, p -> true);

        var changed = a.find(current.id());
        require(changed.to().equals(current.to()) && changed.from().equals(new BlockPos(3, 71, -14)),
                "Old grip, reversed look, axis change and thin layer " + changed);
        a.cancelDrag();
        require(a.find(box.id()).equals(current), "Cancel did not restore both corners");
        require(a.beginEdit(current, current.from(), false), "First corner");
        a.drag(current.from().east());
        a.drag(current.from().east(2));
        a.finishDrag();
        var resized = a.find(box.id());
        require(resized.from().equals(current.from().east(2)) && resized.to().equals(current.to()),
                "Corner edit moved the fixed endpoint or did not commit");
        require(a.beginEdit(resized, resized.to(), true), "Move grip");
        a.drag(resized.to().north(3));
        a.finishDrag();
        var moved = a.find(box.id());
        require(moved.from().equals(resized.from().north(3)) && moved.to().equals(resized.to().north(3)), "Move");
        var session = AtelierClient.session();
        a.result(moved, session, "conflict", true);
        require(!a.beginEdit(moved, moved.from(), false), "Unresolved conflict allowed a corner edit");
        a.result(moved, session, "complete", false);
        require(a.beginEdit(moved, moved.from(), false), "Completed result still occupied the selection");
        a.drag(moved.from().above());
        a.cancelDrag();
        require(a.find(box.id()).equals(moved) && !a.dragging(), "Cancel did not restore the most recent geometry");

        int size = a.size();
        a.begin(box.from());
        a.holdAir();
        a.drag(box.to());
        a.cancelDrag();
        require(a.size() == size && !a.airDrag(), "New region survived cancellation");
        a.begin(box.from());
        a.drag(box.to());
        a.scroll(up, 4, p -> true);
        a.scroll(Direction.SOUTH, 1, p -> true);
        a.scroll(up, -6, p -> true);
        a.scroll(up, -1, p -> true);
        a.drag(box.to());
        var drawn = a.find(a.lastId());
        require(drawn.from().equals(box.from()) && drawn.to().equals(box.to().south().below(3)),
                "Wheel changed the fixed endpoint");
        a.finishDrag();
    }

    private static void checkOverlapEditing() {
        var anchors = new Anchors();
        var start = new BlockPos(2, 76, 3);
        anchors.add(start);
        require(anchors.extend(start.east(6)), "Could not create editable box");
        var original = anchors.entries().getFirst();
        anchors.add(start.east(4));
        require(anchors.extend(start.east(8)), "Could not create overlapping box");
        var occupied = anchors.entries().getLast();
        var task = new Anchors.Task(1L, 1L);
        anchors.lock(task, occupied.id(), "inspect");

        require(anchors.beginEdit(original, original.to(), false), "Existing overlap blocked the grip");
        anchors.drag(start.east(5));
        anchors.finishDrag();
        var reduced = anchors.find(original.id());
        require(reduced.from().equals(start) && reduced.to().equals(start.east(5))
                && occupied.bounds().contains(reduced.to()), "Could not shrink while retaining overlap");

        require(anchors.beginEdit(reduced, reduced.to(), false), "Shrunk selection lost its grip");
        anchors.drag(start.east(7));
        var rejected = anchors.rejectedDrag();
        require(rejected != null && rejected.to().equals(start.east(7))
                && anchors.find(reduced.id()).equals(reduced), "New occupied cells entered the selection");
        anchors.finishDrag();
        require(anchors.find(reduced.id()).equals(reduced) && anchors.find(occupied.id()).equals(occupied)
                && anchors.rejectedDrag() == null && !anchors.dragging(), "Rejected expansion committed on release");
    }

    private static void checkViewRelativeWheel(Minecraft client) {
        var center = new BlockPos(4, 77, 3);
        for (var dir : Direction.values()) {
            for (boolean first : new boolean[]{true, false}) {
                var a = new Anchors();
                var behind = center.relative(dir, -2);
                a.add(first ? behind : center);
                a.extend(first ? center : behind);
                var original = a.entries().getFirst();
                require(a.beginEdit(original, behind, false), "Grab corner " + dir);
                int position = -2;

                for (int steps : new int[]{1, 1, 1, -1, -1, 3, -4}) {
                    a.scroll(dir, steps, p -> true);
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
        require(a.size() == 0 && !a.dragging() && a.rejectedDrag() == null, "Released invalid region survived");
        a.add(low);
        require(!a.extend(low.below()) && a.extend(top), "Invalid extension");

        var box = a.entries().getFirst();
        require(a.beginEdit(box, top, false), "Top grip");
        a.scroll(Direction.UP, 2, p -> true);
        require(a.rejectedDrag().to().equals(top.above(2)), "Red preview did not follow scroll");
        a.scroll(Direction.UP, -3, p -> true);
        require(a.rejectedDrag() == null && a.find(box.id()).to().equals(top.below()), "Drag did not recover");
        a.drag(top.above(2));
        a.finishDrag();
        require(a.find(box.id()).equals(box) && a.rejectedDrag() == null, "Invalid edit must restore both endpoints");
        require(a.beginEdit(box, low, true), "Move grip");
        a.drag(low.below());
        require(a.rejectedDrag() != null && a.find(box.id()).equals(box), "Move through floor was accepted");
        a.finishDrag();
    }

    private static void builderMode(Minecraft client, BlockPos target) {
        int original = BuilderToolManager.getToolSlotSelected();
        var player = client.player;
        var anchors = AtelierClient.session().anchors();
        int slot = BuilderToolManager.getToolCount() - 1;
        boolean previous = BuilderToolManager.isToolSlotActive();
        float yaw = player.getYRot();
        float pitch = player.getXRot();
        var keys = player.input.keyPresses;

        try {
            BuilderToolManager.setToolSlotSelected(slot);
            BuilderToolManager.setToolSlotActive(true, false);
            require(BuilderToolManager.selectedToolIs(SelectionTool.class) && BuilderToolManager.isToolSlotActive(),
                    "Axiom did not activate Atelier");
            player.input.keyPresses = Input.EMPTY;
            player.lookAt(EntityAnchorArgument.Anchor.EYES, Vec3.atCenterOf(target));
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
            player.input.keyPresses = new Input(false, false, false, false, false,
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

    private static void verifyEmptySelection() {
        Anchors anchors = new Anchors();
        require(!anchors.extend(BlockPos.ZERO), "Cannot extend an empty anchor list.");
        anchors.cancelDrag();
        anchors.clear();
        require(anchors.all().isEmpty(), "Cancel and clear changed an empty selection.");
        JsonObject missingContext = anchors.snapshot(null);
        require(!missingContext.get("ok").getAsBoolean(), "Missing client context should return a readable error.");
        require(missingContext.has("error"), "Missing client context omitted its error message.");
    }

    private static void verifyPointAndBox() {
        Anchors anchors = new Anchors();
        BlockPos first = new BlockPos(8, 64, 3);
        BlockPos opposite = new BlockPos(2, 70, 9);
        anchors.add(first);
        require(anchors.all().equals(List.of(BlockBox.of(first))), "Added point was not a single-cell box.");
        require(anchors.extend(opposite), "Last single point could not be extended.");
        BlockBox expected = BlockBox.of(first, opposite);
        require(anchors.all().equals(List.of(expected)), "Extended anchor did not cover both corners.");
        require(!anchors.extend(BlockPos.ZERO), "An already extended box was extended again.");

        var tail = new BlockPos(-4, 80, 12);
        anchors.add(tail);
        require(anchors.all().equals(List.of(expected, BlockBox.of(tail))),
                "Multiple references were not kept in insertion order.");
        anchors.remove(1);
        require(anchors.all().equals(List.of(expected)), "Removing the appended point changed the existing box.");
        anchors.remove(0);
        require(anchors.all().isEmpty(), "Removing the last box left a selection.");

        anchors.add(first);
        require(anchors.extend(first), "A same-coordinate second corner must still form a box reference.");
        require(!anchors.extend(first), "A same-coordinate box was mistaken for an unextended point.");
        anchors.remove(0);
        require(anchors.add(first) && anchors.all().equals(List.of(BlockBox.of(first)))
                && anchors.extend(opposite) && anchors.all().equals(List.of(expected)),
                "A fresh point at the same coordinate could not be extended.");

        anchors.begin(first);
        anchors.drag(opposite);
        anchors.clear();
        anchors.cancelDrag();
        require(anchors.all().isEmpty() && !anchors.dragging(), "Cancel restored a box after clearing.");
    }

    private static void verifyNamesAndLocks() {
        var anchors = new Anchors();
        var from = new BlockPos(4, 75, 4);
        var to = from.offset(2, 2, 2);
        anchors.add(from);
        require(anchors.extend(to) && anchors.rename(0, "Garden"), "Could not name the player box");

        var request = Values.box(BlockBox.of(from, to));
        request.addProperty("name", "Garden");
        requireMarkRejected(anchors, request, "An AI mark claimed the name of a player box.");
        require(!anchors.rename(0, "x".repeat(37)), "Player name was silently truncated");
        require(anchors.rename(0, "Terrace"), "Could not rename the player box");
        var marked = anchors.mark(request);
        int aiId = marked.get("id").getAsInt();
        require(aiId != anchors.entries().getFirst().id() && marked.equals(anchors.mark(request)),
                "An AI mark could not reuse a released name with its own stable ID");
        require(!anchors.rename(0, "garden"), "Player name conflicted with an active AI selection");
        var other = Values.box(BlockBox.of(from));
        other.addProperty("name", "Garden");
        requireMarkRejected(anchors, other, "Same name reused an AI mark with different bounds.");

        var task = new Anchors.Task(1L, 1L);
        var player = anchors.entries().getFirst();
        anchors.lock(task, player.id(), "inspect");
        require(!anchors.beginEdit(player, from, false) && !anchors.rename(0, "Meadow"),
                "Locked player box allowed a resize or rename");
        var plot = anchors.child(player, BlockBox.of(from), "Plot", true);
        other.addProperty("name", "Plot");
        requireMarkRejected(anchors, other, "A child was reused as an AI parent mark.");
        require(!anchors.rename(anchors.managed().indexOf(anchors.find(aiId)), "pLoT"),
                "AI selection name conflicted with an active child");

        anchors.remove(0);
        anchors.clear();
        require(anchors.find(player.id()).equals(player) && anchors.find(plot.id()).equals(plot),
                "Remove or clear deleted a locked parent or its child");
        anchors.release(task);
        anchors.remove(0);
        var reused = anchors.mark(other);
        require(anchors.find(plot.id()) == null && reused.get("id").getAsInt() != plot.id(),
                "Removing the parent did not release its child's name");
    }

    private static void requireMarkRejected(Anchors anchors, JsonObject request, String message) {
        try {
            anchors.mark(request);
        } catch (IllegalArgumentException expected) {
            return;
        }
        throw new AssertionError(message);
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

        var box = anchors.entries().getFirst();
        second.set(4, 5, 6);
        require(anchors.beginEdit(box, second, false), "Could not grab a mutable corner");
        second.set(5, 6, 7);
        anchors.drag(second);
        second.set(-40, -50, -60);
        require(anchors.find(box.id()).to().equals(new BlockPos(5, 6, 7))
                && sentBox.get("to").equals(position(4, 5, 6)), "Drag kept a mutable cursor or changed its snapshot");
        anchors.cancelDrag();
        require(anchors.all().equals(List.of(frozenBox)), "Cancel did not restore the frozen box");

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
        anchors.remove(2);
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

        var longSpan = snapshot(client, northBank, northBank.south(128)).getAsJsonObject("pointSpan");
        var range = Values.box(longSpan.getAsJsonObject("survey"));
        require(range.min().equals(new BlockPos(12, 71, -3)) && range.max().equals(new BlockPos(18, 82, 131)),
                "The longer span should retain its padded absolute range: " + longSpan);
        var summary = Survey.measure(range, "summary", 1, pos -> Blocks.AIR.defaultBlockState());
        var volume = summary.getAsJsonObject("volume");
        require(summary.get("ok").getAsBoolean() && volume.get("known").getAsInt() == 11340
                && volume.get("unsampled").getAsInt() == 0,
                "The recommended range did not support an exact summary: " + summary);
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
