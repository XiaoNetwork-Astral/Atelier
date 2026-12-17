package dev.axiomatelier.client;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;

public final class Anchors {
    private static final int SURVEY_MARGIN = 3;
    private static final int SURVEY_DEPTH = 8;
    private static final int MAX_SUGGESTED_SURVEY_BLOCKS = 8_192;
    private static final int MAX_SUGGESTED_SURVEY_CHUNKS = 64;

    private final List<Anchor> anchors = new ArrayList<>();
    private final List<Edit> edits = new ArrayList<>();

    public void add(BlockPos point) {
        BlockPos fixedPoint = copy(point);
        anchors.add(new Anchor(fixedPoint, fixedPoint, false));
        edits.add(Edit.ADD);
    }

    public boolean extend(BlockPos second) {
        if (anchors.isEmpty()) {
            return false;
        }
        int lastIndex = anchors.size() - 1;
        Anchor last = anchors.get(lastIndex);
        if (!last.isPoint()) {
            return false;
        }
        anchors.set(lastIndex, new Anchor(last.from(), copy(second), true));
        edits.add(Edit.EXTEND);
        return true;
    }

    public boolean undo() {
        if (edits.isEmpty()) {
            return false;
        }
        Edit edit = edits.remove(edits.size() - 1);
        int lastIndex = anchors.size() - 1;
        if (edit == Edit.ADD) {
            anchors.remove(lastIndex);
        } else {
            Anchor last = anchors.get(lastIndex);
            anchors.set(lastIndex, new Anchor(last.from(), last.from(), false));
        }
        return true;
    }

    public void clear() {
        anchors.clear();
        edits.clear();
    }

    public List<BlockBox> all() {
        List<BlockBox> result = new ArrayList<>(anchors.size());
        for (Anchor anchor : anchors) {
            result.add(BlockBox.of(anchor.from(), anchor.to()));
        }
        return List.copyOf(result);
    }

    public JsonObject snapshot(Minecraft client) {
        if (client == null || client.level == null || client.player == null) {
            JsonObject error = new JsonObject();
            error.addProperty("ok", false);
            error.addProperty("error", "A player and world are required to capture anchor context.");
            return error;
        }

        JsonObject snapshot = new JsonObject();
        snapshot.addProperty("ok", true);
        snapshot.addProperty("dimension", client.level.dimension().location().toString());
        snapshot.add("position", positionJson(client.player.blockPosition()));
        snapshot.addProperty("yaw", client.player.getYRot());
        snapshot.addProperty("pitch", client.player.getXRot());
        JsonArray points = new JsonArray();
        for (int index = 0; index < anchors.size(); index++) {
            Anchor anchor = anchors.get(index);
            JsonObject point = new JsonObject();
            point.addProperty("id", index + 1);
            point.add("from", positionJson(anchor.from()));
            point.add("to", positionJson(anchor.to()));
            points.add(point);
        }
        snapshot.add("points", points);
        if (anchors.size() == 2 && anchors.getFirst().isPoint() && anchors.getLast().isPoint()) {
            var level = client.level;
            snapshot.add("pointSpan", pointSpan(anchors.getFirst().from(), anchors.getLast().from(),
                    pos -> level.isInWorldBounds(pos) && level.getWorldBorder().isWithinBounds(pos)));
        }
        return snapshot;
    }

    public static JsonObject pointSpan(BlockPos first, BlockPos second) {
        return pointSpan(first, second, pos -> true);
    }

    private static JsonObject pointSpan(BlockPos first, BlockPos second, Predicate<BlockPos> insideWorld) {
        long dx = (long) second.getX() - first.getX();
        long dy = (long) second.getY() - first.getY();
        long dz = (long) second.getZ() - first.getZ();
        var delta = new JsonArray();
        delta.add(dx);
        delta.add(dy);
        delta.add(dz);

        String northSouth = dz < 0 ? "north" : dz > 0 ? "south" : "";
        String eastWest = dx < 0 ? "west" : dx > 0 ? "east" : "";
        var span = new JsonObject();
        span.add("from", positionJson(first));
        span.add("to", positionJson(second));
        span.add("delta", delta);
        span.addProperty("horizontalDirection", dx == 0 && dz == 0 ? "none" : northSouth + eastWest);
        span.addProperty("horizontalDistance", Math.hypot(dx, dz));
        span.addProperty("verticalDelta", dy);
        if ((dx == 0) != (dz == 0)) {
            span.addProperty("lengthAxis", dx == 0 ? "z" : "x");
            span.addProperty("widthAxis", dx == 0 ? "x" : "z");
        }
        long width = Math.abs(dx) + 2 * SURVEY_MARGIN + 1;
        long height = Math.abs(dy) + SURVEY_DEPTH + SURVEY_MARGIN + 1;
        long length = Math.abs(dz) + 2 * SURVEY_MARGIN + 1;
        if (width <= MAX_SUGGESTED_SURVEY_BLOCKS / height / length) {
            var bounds = BlockBox.of(first, second);
            var from = bounds.min().offset(-SURVEY_MARGIN, -SURVEY_DEPTH, -SURVEY_MARGIN);
            var to = bounds.max().offset(SURVEY_MARGIN, SURVEY_MARGIN, SURVEY_MARGIN);
            var firstChunk = new ChunkPos(from);
            var lastChunk = new ChunkPos(to);
            long chunks = ((long) lastChunk.x - firstChunk.x + 1) * ((long) lastChunk.z - firstChunk.z + 1);
            if (from.getX() <= to.getX() && from.getY() <= to.getY() && from.getZ() <= to.getZ()
                    && chunks <= MAX_SUGGESTED_SURVEY_CHUNKS && insideWorld.test(from) && insideWorld.test(to)) {
                var survey = new JsonObject();
                survey.add("from", positionJson(from));
                survey.add("to", positionJson(to));
                span.add("survey", survey);
            }
        }
        return span;
    }

    private static JsonArray positionJson(BlockPos position) {
        JsonArray result = new JsonArray();
        result.add(position.getX());
        result.add(position.getY());
        result.add(position.getZ());
        return result;
    }

    private static BlockPos copy(BlockPos position) {
        if (position == null) {
            throw new IllegalArgumentException("Anchor position is required.");
        }
        return new BlockPos(position.getX(), position.getY(), position.getZ());
    }

    private record Anchor(BlockPos from, BlockPos to, boolean box) {
        private boolean isPoint() {
            return !box;
        }
    }

    private enum Edit {
        ADD, EXTEND
    }
}
