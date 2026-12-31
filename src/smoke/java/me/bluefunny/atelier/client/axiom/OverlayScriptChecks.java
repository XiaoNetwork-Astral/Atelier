package me.bluefunny.atelier.client.axiom;

import static me.bluefunny.atelier.client.axiom.CanvasExamples.canvas;
import static me.bluefunny.atelier.client.axiom.CanvasExamples.changes;
import static me.bluefunny.atelier.client.axiom.CanvasExamples.config;
import static me.bluefunny.atelier.client.axiom.CanvasExamples.reject;
import static me.bluefunny.atelier.client.axiom.CanvasExamples.verify;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.moulberry.axiom.annotations.data.BoxOutlineAnnotationData;
import com.moulberry.axiom.annotations.data.LineAnnotationData;
import com.moulberry.axiom.annotations.data.LinesOutlineAnnotationData;
import com.moulberry.axiom.annotations.data.TextAnnotationData;
import com.moulberry.axiom.render.annotations.Annotations;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;

import me.bluefunny.atelier.axiom.AxiomTool;
import me.bluefunny.atelier.client.Anchors;
import me.bluefunny.atelier.protocol.Values;

final class OverlayScriptChecks {
    private static final BlockPos A = new BlockPos(0, 64, 0);
    private static final BlockPos B = A.east();
    private static final BlockPos C = B.east();

    private OverlayScriptChecks() {
    }

    static void run() {
        verify(OverlayScriptChecks::outlines, OverlayScriptChecks::annotationLifecycle,
                OverlayScriptChecks::annotationVisibleTime, OverlayScriptChecks::sharedAnnotationLifecycle,
                OverlayScriptChecks::sharedAnnotationCollision, OverlayScriptChecks::sharedImageAuthorization,
                OverlayScriptChecks::rebuildSeeds,
                OverlayScriptChecks::rebuildBoundaries,
                OverlayScriptChecks::scriptSourceAndTarget, OverlayScriptChecks::scriptCommandAndHeight,
                OverlayScriptChecks::scriptParameters, OverlayScriptChecks::scriptRefusals);
    }

    private static void outlines() {
        var tip = C.south().above();
        outline(List.of(A, C.south(), tip), A, B, B.south(), C.south(), tip);
        outline(List.of(B.south().above(), A), B.south().above(), A.south().above(), A.south(), A);
        reject(() -> EditorOverlays.outline(List.of(A, A.east(8193))), "Shorten the outline");

        var overlay = new EditorOverlays(url -> false);
        var c = canvas(A, tip, Map.of());
        var anchors = new Anchors();
        try {
            for (var entry : Map.of("draw", LineAnnotationData.class, "lines", LinesOutlineAnnotationData.class,
                    "freehand", LinesOutlineAnnotationData.class, "box", BoxOutlineAnnotationData.class).entrySet()) {
                var input = config("{'points':[[2,65,1],[0,64,0]]}");
                input.addProperty("mode", entry.getKey());
                var id = Values.id(overlay.show(c, AxiomTool.ANNOTATION, input), "id");
                overlay.tick(anchors, true);
                var data = Annotations.getData(id);
                require(hudHidden() ? data == null : entry.getValue().isInstance(data),
                        "Wrong renderer for annotation mode " + entry.getKey());
            }
            reject(() -> overlay.show(c, AxiomTool.ANNOTATION,
                    config("{'mode':'image','points':[[0,64,0]],'url':'https://atelier.invalid/local.png'}")),
                    "player's latest message");
            changes(c, Map.of());
        } finally {
            overlay.clear();
        }
    }

    private static void outline(List<BlockPos> input, BlockPos... expected) {
        var actual = Arrays.stream(EditorOverlays.outline(input)).mapToObj(BlockPos::of).toList();
        require(actual.equals(List.of(expected)), "Outline at unexpected surface blocks: " + actual);
    }

    private static void annotationLifecycle() {
        var mine = new EditorOverlays(url -> false);
        var other = new EditorOverlays(url -> false);
        var c = canvas(A, C, Map.of(A, Blocks.STONE.defaultBlockState(), C, Blocks.DIRT.defaultBlockState()));
        var anchors = new Anchors();
        try {
            var input = config("{'mode':'text','points':[[0,64,0]],'direction':'north','billboard':0}");
            input.addProperty("text", "Entrance\nSection A");
            var transparentText = input.deepCopy();
            transparentText.addProperty("opacity", 0);
            reject(() -> mine.show(c, AxiomTool.ANNOTATION, transparentText), "'opacity' for mode=text");
            var id = Values.id(mine.show(c, AxiomTool.ANNOTATION, input), "id");
            var otherId = Values.id(other.show(c, AxiomTool.ANNOTATION, input), "id");
            var get = action("get", id);
            var edit = action("edit", id);
            reject(() -> other.show(c, AxiomTool.ANNOTATION, get), "in this task");
            reject(() -> other.show(c, AxiomTool.ANNOTATION, edit), "in this task");
            require(!other.show(null, AxiomTool.ANNOTATION, action("erase", id)).get("removed").getAsBoolean(),
                    "Erased another task's note");
            mine.tick(anchors, true);
            other.tick(anchors, true);
            var original = Annotations.getData(id);
            var foreign = Annotations.getData(otherId);
            require(hudHidden() ? original == null : original instanceof TextAnnotationData && foreign != null,
                    "Multiline note not displayed as text");

            edit.addProperty("text", "Entrance\nBalcony");
            var unsupportedEdit = edit.deepCopy();
            unsupportedEdit.addProperty("opacity", 0);
            reject(() -> mine.show(c, AxiomTool.ANNOTATION, unsupportedEdit), "'opacity' for mode=text");
            mine.tick(anchors, true);
            require(Annotations.getData(id) == original
                    && mine.show(c, AxiomTool.ANNOTATION, get).get("config").equals(input),
                    "Unsupported edit changed the existing annotation");

            require(id.equals(Values.id(mine.show(c, AxiomTool.ANNOTATION, edit), "id")), "Edit changed the id");
            require(Annotations.getData(id) == null, "Original rendering survived the text edit");
            var expected = input.deepCopy();
            expected.addProperty("text", "Entrance\nBalcony");
            require(mine.show(c, AxiomTool.ANNOTATION, get).get("config").equals(expected),
                    "Text edit changed unrelated attributes");

            var move = action("edit", id);
            move.add("points", config("{'points':[[2,64,0]]}").get("points"));
            move.addProperty("direction", "east");
            var destinationOnly = canvas(C, C, Map.of(C, Blocks.DIRT.defaultBlockState()));
            reject(() -> mine.show(destinationOnly, AxiomTool.ANNOTATION, get), "Include");
            reject(() -> mine.show(destinationOnly, AxiomTool.ANNOTATION, move), "Include");
            mine.tick(anchors, true);
            var oldLocation = Annotations.getData(id);
            require(id.equals(Values.id(mine.show(c, AxiomTool.ANNOTATION, move), "id")), "Move changed the id");
            require(Annotations.getData(id) == null, "A rendering remained at the old location");
            mine.tick(anchors, true);
            var moved = Annotations.getData(id);
            require(hudHidden() ? moved == null : moved instanceof TextAnnotationData && moved != oldLocation,
                    "Moved text was not displayed as a replacement");
            expected.add("points", move.get("points"));
            expected.addProperty("direction", "east");
            require(mine.show(c, AxiomTool.ANNOTATION, get).get("config").equals(expected),
                    "Wrong moved location, orientation or text");

            edit.addProperty("text", "   ");
            reject(() -> mine.show(c, AxiomTool.ANNOTATION, edit), "Provide text");
            require(Annotations.getData(id) == moved, "Rejected edit removed the valid note");
            require(mine.show(null, AxiomTool.ANNOTATION, config("{'mode':'clear'}")).get("cleared").getAsInt() == 1,
                    "Editing did not retain exactly one note");
            require(Annotations.getData(id) == null && Annotations.getData(otherId) == foreign,
                    "Clear left a local rendering or disturbed a foreign rendering");
            reject(() -> mine.show(c, AxiomTool.ANNOTATION, get), "in this task");
            require(other.show(c, AxiomTool.ANNOTATION, action("get", otherId)).get("config").equals(input),
                    "Clear changed the other task's note");
            require(other.show(null, AxiomTool.ANNOTATION, action("erase", otherId)).get("removed").getAsBoolean()
                    && Annotations.getData(otherId) == null, "Erase left a rendering behind");
            changes(c, Map.of());
        } finally {
            mine.clear();
            other.clear();
        }
    }

    private static void annotationVisibleTime() {
        long second = 1_000_000_000L;
        long[] now = {0};
        var overlay = new EditorOverlays(url -> false, () -> now[0]);
        var c = canvas(A, C, Map.of(A, Blocks.STONE.defaultBlockState()));
        var anchors = new Anchors();
        var input = config("{'mode':'text','points':[[0,64,0]],'text':'Entrance','duration':2}");
        var id = Values.id(overlay.show(c, AxiomTool.ANNOTATION, input), "id");
        var get = action("get", id);
        var occupied = new BoxOutlineAnnotationData(0, 64, 0, 0, 64, 0, 0xff79deff);
        try {
            now[0] = 4 * second;
            require(overlay.show(c, AxiomTool.ANNOTATION, get).get("config").equals(input),
                    "The annotation expired before its first display tick");
            var edit = action("edit", id);
            edit.addProperty("text", "Balcony");
            overlay.show(c, AxiomTool.ANNOTATION, edit);
            input.addProperty("text", "Balcony");

            Annotations.add(id, occupied);
            overlay.tick(anchors, true);
            now[0] = 10 * second;
            overlay.tick(anchors, true);
            require(Annotations.getData(id) == occupied
                    && overlay.show(c, AxiomTool.ANNOTATION, get).get("config").equals(input),
                    "A blocked id replaced the foreign annotation or used the local note's timer");
            Annotations.remove(id);
            overlay.tick(anchors, true);

            now[0] += second / 2;
            overlay.tick(anchors, false);
            now[0] += 8 * second;
            require(Annotations.getData(id) == null
                    && overlay.show(c, AxiomTool.ANNOTATION, get).get("config").equals(input),
                    "The inactive annotation remained displayed or expired while paused");
            overlay.tick(anchors, true);
            if (!hudHidden()) {
                require(Annotations.getData(id) instanceof TextAnnotationData, "The annotation did not resume");
                now[0] += second;
                require(overlay.show(c, AxiomTool.ANNOTATION, get).get("config").equals(input),
                        "The resumed annotation expired early");
                now[0] += second / 2;
                reject(() -> overlay.show(c, AxiomTool.ANNOTATION, get), "in this task");
                require(Annotations.getData(id) == null,
                        "Get left an expired annotation displayed until the next tick");
            }

            var protectedId = Values.id(overlay.show(c, AxiomTool.ANNOTATION, input), "id");
            Annotations.add(protectedId, occupied);
            try {
                overlay.tick(anchors, false);
                require(anchors.add(A), "Could not create the protected selection");
                anchors.permission(anchors.find(anchors.lastId()), Anchors.Permission.DENY);
                require(anchors.hidden(BlockBox.of(A)), "The selection did not become private");
                overlay.tick(anchors, false);
                anchors.clear();
                reject(() -> overlay.show(c, AxiomTool.ANNOTATION, action("get", protectedId)), "in this task");
                overlay.tick(anchors, true);
                require(Annotations.getData(protectedId) == occupied,
                        "Privacy cleanup removed foreign data at the same id");
            } finally {
                if (Annotations.getData(protectedId) == occupied) {
                    Annotations.remove(protectedId);
                }
            }
        } finally {
            overlay.clear();
            if (Annotations.getData(id) == occupied) {
                Annotations.remove(id);
            }
        }
    }

    private static void sharedAnnotationLifecycle() {
        var anchors = new Anchors();
        var local = new EditorOverlays(url -> false);
        var shared = new SharedOverlays(url -> false);
        var c = canvas(A, C, Map.of(A, Blocks.STONE.defaultBlockState(), C, Blocks.DIRT.defaultBlockState()));
        var id = UUID.randomUUID();
        var peerId = UUID.randomUUID();
        var input = config("{'mode':'text','points':[[0,64,0]],'direction':'north','billboard':0}");
        input.addProperty("text", "Entrance\nSection A");
        var peer = config("{'mode':'text','points':[[1,64,0]],'text':'Other entrance'}");
        try {
            var localId = Values.id(local.show(c, AxiomTool.ANNOTATION, peer), "id");
            var peerEntry = sharedEntry(peerId, 2, peer);
            shared.update(sharedChange(true, null, sharedEntry(id, 1, input), peerEntry));
            local.tick(anchors, true);
            shared.tick(anchors, true);
            var original = Annotations.getData(id);
            var foreign = Annotations.getData(peerId);
            require(hudHidden() ? original == null : original instanceof TextAnnotationData && foreign != null,
                    "Shared multiline text was not displayed");

            var edit = input.deepCopy();
            edit.addProperty("text", "Entrance\nBalcony");
            shared.update(sharedChange(false, null, sharedEntry(id, 3, edit)));
            require(Annotations.getData(id) == null && Annotations.getData(peerId) == foreign,
                    "Shared text edit kept the old rendering or disturbed another note");
            shared.tick(anchors, true);
            var edited = Annotations.getData(id);
            require(hudHidden() ? edited == null : edited instanceof TextAnnotationData && edited != original,
                    "Shared text edit did not replace the rendering at the same id");

            var move = edit.deepCopy();
            move.add("points", config("{'points':[[2,64,0]]}").get("points"));
            move.addProperty("direction", "east");
            shared.update(sharedChange(true, null, sharedEntry(id, 4, move), peerEntry));
            require(Annotations.getData(id) == null, "Full replacement left text at the old position");
            shared.tick(anchors, true);
            var moved = Annotations.getData(id);
            require(hudHidden() ? moved == null : moved instanceof TextAnnotationData && moved != edited,
                    "Moved shared text was not replaced at the same id");
            require(Annotations.getData(peerId) == foreign, "A full sync rebuilt an unchanged rendering");

            require(anchors.add(A), "Could not protect the former note position");
            anchors.permission(anchors.find(anchors.lastId()), Anchors.Permission.DENY);
            require(anchors.hidden(BlockBox.of(A)), "Former note position did not become private");
            shared.tick(anchors, true);
            require(Annotations.getData(id) == moved, "A moved note still uses its old bounds");
            anchors.clear();

            require(anchors.add(C), "Could not protect the new note position");
            anchors.permission(anchors.find(anchors.lastId()), Anchors.Permission.DENY);
            require(anchors.hidden(BlockBox.of(C)), "New note position did not become private");
            shared.tick(anchors, true);
            require(Annotations.getData(id) == null && Annotations.getData(peerId) == foreign,
                    "A private note remained displayed or hid an unrelated note");
            anchors.clear();
            shared.tick(anchors, true);
            require(Annotations.getData(id) == moved, "Removing a restriction did not restore cached shared text");

            shared.tick(anchors, false);
            require(Annotations.getData(id) == null && Annotations.getData(peerId) == null,
                    "Inactive shared annotations remained visible");
            shared.tick(anchors, true);
            require(Annotations.getData(id) == moved && Annotations.getData(peerId) == foreign,
                    "Reactivating shared annotations rebuilt or lost cached renderings");

            local.show(null, AxiomTool.ANNOTATION, config("{'mode':'clear'}"));
            require(Annotations.getData(localId) == null && Annotations.getData(id) == moved,
                    "Local clear also removed a shared note");
            shared.update(sharedChange(false, id));
            require(Annotations.getData(id) == null && Annotations.getData(peerId) == foreign,
                    "Shared deletion left its rendering or deleted a neighboring note");
            shared.update(sharedChange(true, null));
            shared.tick(anchors, true);
            require(Annotations.getData(peerId) == null, "Empty full sync did not clear the shared layer");
            changes(c, Map.of());
        } finally {
            shared.clear();
            local.clear();
        }
    }

    private static void sharedAnnotationCollision() {
        var shared = new SharedOverlays(url -> false);
        var anchors = new Anchors();
        var id = UUID.randomUUID();
        var occupied = new BoxOutlineAnnotationData(0, 64, 0, 0, 64, 0, 0xff79deff);
        var input = config("{'mode':'text','points':[[0,64,0]],'text':'Entrance'}");
        try {
            Annotations.add(id, occupied);
            shared.update(sharedChange(true, null, sharedEntry(id, 1, input)));
            shared.tick(anchors, true);
            require(Annotations.getData(id) == occupied, "Shared annotation overwrote an occupied native id");

            Annotations.remove(id);
            shared.tick(anchors, true);
            require(hudHidden() || Annotations.getData(id) instanceof TextAnnotationData,
                    "A shared annotation did not appear after its id became free");
            if (Annotations.getData(id) != null) {
                Annotations.remove(id);
            }
            Annotations.add(id, occupied);
            input.addProperty("text", "Balcony");
            shared.update(sharedChange(false, null, sharedEntry(id, 2, input)));
            shared.tick(anchors, false);
            require(Annotations.getData(id) == occupied, "Shared replacement removed the native takeover");

            shared.update(sharedChange(false, id, sharedEntry(id, 3, input)));
            shared.tick(anchors, true);
            shared.clear();
            require(Annotations.getData(id) == occupied, "Clearing shared annotations removed a foreign rendering");
        } finally {
            shared.clear();
            if (Annotations.getData(id) == occupied) {
                Annotations.remove(id);
            }
        }
    }

    private static void sharedImageAuthorization() {
        var id = UUID.randomUUID();
        var input = config("{'mode':'image','points':[[0,64,0]],'url':'https://atelier.invalid/shared.png'}");
        int[] checked = {0};
        var shared = new SharedOverlays(url -> {
            require(url.equals("https://atelier.invalid/shared.png"), "Image authorization checked a different URL");
            checked[0]++;
            return false;
        });
        try {
            shared.update(sharedChange(true, null, sharedEntry(id, 1, input)));
            shared.tick(new Anchors(), true);
            require(Annotations.getData(id) == null && (hudHidden() || checked[0] > 0),
                    "A shared image without player authorization reached the annotation renderer");
            reject(() -> SharedOverlays.requireImage("http://atelier.invalid/shared.png", url -> {
                throw new AssertionError("An insecure image URL reached player authorization");
            }), "player's latest message");
        } finally {
            shared.clear();
        }
    }

    private static JsonObject sharedEntry(UUID id, long revision, JsonObject config) {
        var entry = new JsonObject();
        entry.addProperty("id", id.toString());
        entry.addProperty("revision", revision);
        entry.add("config", config);
        return entry;
    }

    private static JsonObject sharedChange(boolean replace, UUID removed, JsonObject... entries) {
        var change = new JsonObject();
        change.addProperty("annotationSync", true);
        change.addProperty("dimension", "minecraft:overworld");
        change.addProperty("replace", replace);
        var incoming = new JsonArray();
        for (var entry : entries) {
            incoming.add(entry);
        }
        change.add("entries", incoming);
        var deletions = new JsonArray();
        if (removed != null) {
            deletions.add(removed.toString());
        }
        change.add("removed", deletions);
        return change;
    }

    private static void rebuildSeeds() {
        var mc = Minecraft.getInstance();
        var seed = mc.player.blockPosition();
        var left = seed.west();
        var right = seed.east();
        var positions = List.of(left, seed, right);
        var before = positions.stream().map(mc.level::getBlockState).toList();
        var blocks = Map.of(left, Blocks.STONE.defaultBlockState(), seed, Blocks.STRUCTURE_BLOCK.defaultBlockState(),
                right, Blocks.DIRT.defaultBlockState());
        var c = canvas(left, right, blocks);
        var cfg = config("{'startDelay':1,'differentBlockDelay':2,'maxDelay':5,'randomExtraDelay':0,'speed':2}");
        long start = System.nanoTime();
        long[] now = {start};
        var playback = new RebuildPlayback(c, cfg, () -> now[0]);
        require(playback.count() == 2, "The structure seed itself must not be displayed");
        arrival(playback, 0, left, 3);
        arrival(playback, 1, right, 3);
        near(playback.duration(), 1.825, "Scaled playback duration");
        require(!playback.finished(start), "Playback finished before starting");
        require(positions.stream().map(mc.level::getBlockState).toList().equals(before), "Playback cleared the site");
        require(playback.finished(start + 2_000_000_000L), "Playback did not expire");
        require(positions.stream().map(mc.level::getBlockState).toList().equals(before), "Completion changed the site");

        var overlay = new EditorOverlays(url -> false, () -> now[0]);
        var anchors = new Anchors();
        try {
            var reply = overlay.show(c, AxiomTool.REBUILD, cfg);
            require(reply.get("local").getAsBoolean() && reply.get("blocks").getAsInt() == 2 && !reply.has("data"),
                    "Playback returned a world edit instead of a local overlay");
            var cancel = config("{'mode':'cancel'}");
            now[0] = start + 1_750_000_000L;
            overlay.tick(anchors, true);
            require(overlay.replaying(), "Tick discarded the final flash before its duration elapsed");
            require(positions.stream().map(mc.level::getBlockState).toList().equals(before),
                    "Playback tick changed the site");
            now[0] = start + 1_900_000_000L;
            overlay.tick(anchors, true);
            require(!overlay.replaying(), "Finished playback remained registered for rendering");
            require(!overlay.show(null, AxiomTool.REBUILD, cancel).get("cancelled").getAsBoolean(),
                    "Naturally completed playback was still cancellable");
            require(positions.stream().map(mc.level::getBlockState).toList().equals(before),
                    "Completion tick changed the site");

            cfg.addProperty("startDelay", 120);
            overlay.show(c, AxiomTool.REBUILD, cfg);
            require(overlay.show(null, AxiomTool.REBUILD, cancel).get("cancelled").getAsBoolean(),
                    "Active playback was not cancelled");
            require(!overlay.replaying(), "Cancelled playback remained registered for rendering");
            require(!overlay.show(null, AxiomTool.REBUILD, cancel).get("cancelled").getAsBoolean(),
                    "Cancelled playback still active");
            require(positions.stream().map(mc.level::getBlockState).toList().equals(before), "Cancel changed the site");
        } finally {
            overlay.clear();
        }
        blocks.forEach((p, state) -> require(c.at(p) == state, "Playback changed the source at " + p));
        changes(c, Map.of());
    }

    private static void rebuildBoundaries() {
        var stone = Blocks.STONE.defaultBlockState();
        var x4 = A.east(4);
        var x5 = A.east(5);
        var c = canvas(A, A.east(6), Map.of(A, stone, C, stone, x4, stone, x5, stone));
        c.filter(p -> p.equals(A) || p.equals(x4) || p.equals(x5));
        var playback = new RebuildPlayback(c, config("{'startDelay':0.5,'maxDelay':1,'randomExtraDelay':0}"),
                System::nanoTime);
        require(playback.count() == 3, "Replay included an excluded block or omitted a component");
        arrival(playback, 0, x4, .5);
        arrival(playback, 1, x5, .7);
        arrival(playback, 2, A, 1.7);
        reject(() -> new RebuildPlayback(c, config("{'at':[2,64,0]}"), System::nanoTime), "readable selection");
        changes(c, Map.of());

        var line = canvas(A, C, Map.of(A, stone, B, stone, C, stone));
        var capped = new RebuildPlayback(line, config("{'at':[0,64,0],'startDelay':1,'maxDelay':0.25,"
                + "'sameBlockDelay':0.5,'randomExtraDelay':0}"), System::nanoTime);
        require(capped.count() == 3, "Maximum wait dropped a block");
        arrival(capped, 0, A, 1);
        arrival(capped, 1, B, 1.25);
        arrival(capped, 2, C, 1.5);
        changes(line, Map.of());

        var seeded = canvas(A, B, Map.of(A, stone, B, stone));
        var randomized = new RebuildPlayback(seeded, config("{'at':[0,64,0],'seed':1,'maxDelay':2,"
                + "'randomExtraDelay':1}"), System::nanoTime);
        require(randomized.count() == 2, "Seeded playback omitted part of the line");
        arrival(randomized, 0, A, .5);
        // One edge: start 0.5 + same-block 0.2 + first Java Random(1) sample.
        arrival(randomized, 1, B, 1.4308781907032908);
        changes(seeded, Map.of());

        reject(() -> new RebuildPlayback(canvas(A, A, Map.of(A, Blocks.STRUCTURE_BLOCK.defaultBlockState())),
                new JsonObject(), System::nanoTime), "Empty playback");
    }

    private static void arrival(RebuildPlayback playback, int index, BlockPos pos, double seconds) {
        var actual = playback.arrival(index);
        require(actual.pos().equals(pos), "Expected replay at " + pos + ", got " + actual.pos());
        near(actual.seconds(), seconds, "Arrival at " + pos);
    }

    private static void scriptSourceAndTarget() {
        var stone = Blocks.STONE.defaultBlockState();
        var dirt = Blocks.DIRT.defaultBlockState();
        var gold = Blocks.GOLD_BLOCK.defaultBlockState();
        var cfg = config("{'points':[[0,64,0]],'radius':0,'sourceMatch':'minecraft:stone'}");
        cfg.addProperty("script", "setBlock(x+1,y,z,blocks.gold_block)");

        var blockedSource = canvas(A, C, Map.of(A, dirt, B, stone));
        blockedSource.filter(B::equals);
        ScriptPaint.run(blockedSource, cfg);
        changes(blockedSource, Map.of());

        var blockedTarget = canvas(A, C, Map.of(A, stone, B, dirt));
        blockedTarget.filter(A::equals);
        ScriptPaint.run(blockedTarget, cfg);
        changes(blockedTarget, Map.of());

        var allowed = canvas(A, C, Map.of(A, stone, B, dirt));
        allowed.filter(B::equals);
        ScriptPaint.run(allowed, cfg);
        changes(allowed, Map.of(B, gold));
        require(allowed.at(A) == stone && allowed.at(B) == dirt, "Script changed its input snapshot");
    }

    private static void scriptCommandAndHeight() {
        var c = canvas(A, C, Map.of());
        var command = config("{'mode':'command','at':[1,64,0],'variables':"
                + "{'enabled':true,'steps':2,'fraction':0.25,'material':'minecraft:oak_log[axis=z]'}}");
        command.addProperty("script", "if variables.enabled == true and variables.steps == 2 "
                + "and variables.fraction == 0.25 then return variables.material end");
        ScriptPaint.run(c, command);
        changes(c, Map.of(B, Blocks.OAK_LOG.defaultBlockState().setValue(BlockStateProperties.AXIS, Direction.Axis.Z)));
        var protectedPoint = canvas(A, C, Map.of());
        protectedPoint.filter(C::equals);
        ScriptPaint.run(protectedPoint, command);
        changes(protectedPoint, Map.of());

        var column = canvas(A, C.above(2), Map.of(A, Blocks.STONE.defaultBlockState(),
                A.above(), Blocks.WATER.defaultBlockState(), A.above(2), Blocks.SHORT_GRASS.defaultBlockState()));
        var height = config("{'mode':'command','at':[1,64,0]}");
        height.addProperty("script", "if getHighestBlockYAt(x-1,z) == y then return blocks.gold_block end");
        ScriptPaint.run(column, height);
        changes(column, Map.of(B, Blocks.GOLD_BLOCK.defaultBlockState()));
    }

    private static void scriptParameters() {
        var command = config("""
                {mode:'command',at:[1,64,0],parameters:{
                  shape:{width:{type:'integer',min:1,max:3,default:1},ratio:{type:'float',max:1,default:0.25}},
                  finish:{width:{type:'boolean',default:true},state:{type:'block'}}},
                 variables:{shape:{width:2},finish:{state:'oak_log[axis=z]',width:false}}}
                """);
        command.addProperty("script", "if variables['shape.width'] == 2 and variables['shape.ratio'] == 0.25 "
                + "and variables['finish.width'] == false then return variables['finish.state'] end");
        var c = canvas(A, C, Map.of());
        ScriptPaint.run(c, command);
        changes(c, Map.of(B, Blocks.OAK_LOG.defaultBlockState().setValue(BlockStateProperties.AXIS, Direction.Axis.Z)));
        var target = canvas(A, C, Map.of());
        var bindings = command.getAsJsonObject("variables");
        var shape = bindings.getAsJsonObject("shape");
        for (double width : new double[]{0, 1.5, 4}) {
            shape.addProperty("width", width);
            reject(() -> ScriptPaint.run(target, command), "shape.width");
        }
        shape.addProperty("width", 2);
        bindings.getAsJsonObject("finish").addProperty("extra", true);
        reject(() -> ScriptPaint.run(target, command), "Undeclared variables.finish.extra");
        bindings.remove("finish");
        reject(() -> ScriptPaint.run(target, command), "Missing variables.finish.state");
        command.getAsJsonObject("parameters").getAsJsonObject("shape").getAsJsonObject("width")
                .addProperty("default", 4);
        reject(() -> ScriptPaint.run(target, command), "shape.width");
        changes(target, Map.of());
    }

    private static void scriptRefusals() {
        var local = canvas(A, A, Map.of());
        var cfg = config("{'mode':'command','at':[0,64,0],'script':'setBlock(x+1,y,z,blocks.gold_block)'}");
        reject(() -> ScriptPaint.run(local, cfg), "Include");
        changes(local, Map.of());

        var chest = canvas(A, B, Map.of(B, Blocks.CHEST.defaultBlockState()), Map.of(B, Canvas.ENTITY_PRESENT));
        reject(() -> ScriptPaint.run(chest, cfg), "block entity data");
        changes(chest, Map.of());
        require(chest.at(B) == Blocks.CHEST.defaultBlockState(), "Rejected Lua write replaced the chest");

        var unreadable = canvas(A, B, Map.of(B, Blocks.VOID_AIR.defaultBlockState()));
        reject(() -> ScriptPaint.run(unreadable, cfg), "cannot read");
        changes(unreadable, Map.of());
    }

    private static JsonObject action(String mode, UUID id) {
        var cfg = new JsonObject();
        cfg.addProperty("mode", mode);
        cfg.addProperty("id", id.toString());
        return cfg;
    }

    private static boolean hudHidden() {
        return Minecraft.getInstance().gui.hud.isHidden();
    }

    private static void near(double actual, double expected, String label) {
        require(Math.abs(actual - expected) < 1e-9, label + ": expected " + expected + ", got " + actual);
    }

    private static void require(boolean condition, String detail) {
        if (!condition) {
            throw new AssertionError(detail);
        }
    }
}
