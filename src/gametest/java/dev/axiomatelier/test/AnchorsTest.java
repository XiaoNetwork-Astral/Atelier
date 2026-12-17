package dev.axiomatelier.test;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;

import dev.axiomatelier.client.Anchors;

public final class AnchorsTest {
    private AnchorsTest() {
    }

    public static void run(Minecraft client) {
        verifyEmptyAndUndo();
        verifyPointAndBox();
        verifyFrozenCoordinatesAndSnapshots(client);
        verifyPointSpans(client);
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
