package me.bluefunny.atelier.server;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;

import me.bluefunny.atelier.edit.BuildPlan;
import me.bluefunny.atelier.protocol.Values;

/** Check the effective restriction of a different connected player, not the owner's UI copy. */
public final class SelectionRestrictionChecks {
    public static final BlockPos POINT = new BlockPos(23, 91, 7);

    private SelectionRestrictionChecks() {
    }

    public static void check(ServerPlayer viewer, boolean limited) {
        var server = viewer.level().getServer();
        var home = SelectionAccess.current(server.overworld(), viewer.getUUID());
        var remote = SelectionAccess.current(server.getLevel(Level.NETHER), viewer.getUUID());
        if (home.readOnly().stream().anyMatch(box -> box.contains(POINT)) != limited || home.hiddenCell(POINT)
                || remote.hiddenCell(POINT) != limited) {
            throw new AssertionError("Wrong effective cross-world restrictions for " + viewer.getScoreboardName());
        }
    }

    public static void checkPersistence(ServerPlayer player, BlockPos target) {
        var level = player.serverLevel();
        var owner = player.getUUID();
        var ledger = PersistentSelections.get(level);
        var original = ledger.entries(owner);
        var a = target.east(2);
        var b = target.east(3);
        var kept = original.deepCopy();
        kept.add(UUID.randomUUID().toString(), new PersistentSelections.Entry(a, a, false, 0,
                "Persistence regression", 1, false, false, PersistentSelections.Permission.READ).encode());
        var site = new Worksite(player);
        var scope = new JsonObject();
        scope.addProperty("conversation", UUID.randomUUID().toString());
        var approval = scope.deepCopy();
        UUID note = null;
        try {
            require(apply(player, site, original, original, a, b), "Temporary read-only selections did not apply");
            var before = SelectionAccess.current(player);
            var global = SelectionAccess.current(level);

            var claim = scope.deepCopy();
            claim.addProperty("task", UUID.randomUUID().toString());
            var region = Values.box(BlockBox.of(target, target.above()));
            region.addProperty("id", 1);
            var regions = new JsonArray();
            regions.add(region);
            claim.add("regions", regions);
            site.claimSelection(player, claim);

            var request = scope.deepCopy();
            request.addProperty("request", UUID.randomUUID().toString());
            request.addProperty("agent", "MCP@" + Values.required(scope, "conversation"));
            var part = Values.box(BlockBox.of(target.above()));
            part.addProperty("block", "minecraft:stone");
            var parts = new JsonArray();
            parts.add(part);
            request.add("parts", parts);
            var queued = site.submit(player, request,
                    () -> CompletableFuture.completedFuture(BuildPlan.request(level, request))).getNow(null);
            require(queued != null && "queued".equals(Values.required(queued, "phase")),
                    "Expected real construction queued before moving the selection");
            var status = scope.deepCopy();
            status.add("action", queued.get("action"));

            var proposal = scope.deepCopy();
            proposal.addProperty("op", "annotation");
            var config = new JsonObject();
            config.addProperty("scope", "shared");
            config.addProperty("mode", "text");
            config.addProperty("text", "Persistence approval");
            config.addProperty("direction", "north");
            var points = new JsonArray();
            points.add(Values.point(target));
            config.add("points", points);
            proposal.add("config", config);
            var preview = site.annotations(player, "annotation_shared", proposal);
            note = Values.id(preview, "id");
            approval.add("annotationTicket", preview.get("annotationTicket"));

            require(!apply(player, site, original, kept, b) && kept.equals(ledger.entries(owner))
                    && SelectionAccess.current(player) == before && SelectionAccess.current(level) == global,
                    "Keeping the first of two read-only selections changed effective access");
            require(!apply(player, site, kept, original, a, b) && original.equals(ledger.entries(owner)),
                    "Moving it back to the temporary layer changed effective access");
            require(SelectionAccess.current(player) == before && SelectionAccess.current(level) == global
                    && "queued".equals(Values.required(site.action(player, status), "phase")),
                    "The switch replaced a receipt's access mask or interrupted queued construction");
            require(note.equals(Values.id(site.annotations(player, "annotation_commit", approval), "id")),
                    "The pending note could not be approved in its original claim");

            preview = site.annotations(player, "annotation_shared", proposal);
            approval.add("annotationTicket", preview.get("annotationTicket"));
            require(apply(player, site, original, original, a, b, target.above())
                    && SelectionAccess.current(player) != before
                    && "stopped".equals(Values.required(site.action(player, status), "phase")),
                    "A new read-only restriction did not stop queued construction");
            try {
                site.annotations(player, "annotation_commit", approval);
                throw new AssertionError("A real access change kept a stale annotation approval");
            } catch (IllegalStateException rejected) {
                require("Shared annotation approval expired; request a new preview".equals(rejected.getMessage())
                        && AnnotationLedger.get(level).find(Values.id(preview, "id")) == null,
                        "The stale approval did not fail before changing the ledger");
            }
        } finally {
            site.stop("Persistence regression finished");
            site.clearClaims();
            var annotations = AnnotationLedger.get(level);
            var committed = note == null ? null : annotations.find(note);
            if (committed != null) {
                annotations.erase(owner, note, committed.revision());
            }
            apply(player, site, ledger.entries(owner), original);
        }
    }

    private static boolean apply(ServerPlayer player, Worksite site, JsonObject expected, JsonObject next,
            BlockPos... readOnly) {
        var args = new JsonObject();
        var boxes = new JsonArray(readOnly.length);
        for (var point : readOnly) {
            boxes.add(Values.box(BlockBox.of(point)));
        }
        args.add("read_only", boxes);
        args.add("outlines", new JsonObject());
        args.add("expected", expected);
        args.add("persistent", next);
        if (!SelectionAccess.apply(player.serverLevel(), player, args)) {
            return false;
        }
        site.restrict(SelectionAccess.current(player));
        return true;
    }

    private static void require(boolean condition, String reason) {
        if (!condition) {
            throw new AssertionError(reason);
        }
    }
}
