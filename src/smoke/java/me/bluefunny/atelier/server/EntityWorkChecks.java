package me.bluefunny.atelier.server;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.moulberry.axiom.restrictions.AxiomPermission;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import me.bluefunny.atelier.protocol.Values;

public final class EntityWorkChecks implements AutoCloseable {
    private final ServerPlayer player;
    private final ServerLevel level;
    private final BlockPos base;
    private final AABB fixtureSpace;
    private final Worksite site;
    private final UUID conversation = UUID.randomUUID();
    private final UUID task = UUID.randomUUID();
    private final Set<UUID> owned = new HashSet<>();

    private EntityWorkChecks(ServerPlayer player, BlockPos base) {
        this.player = player;
        this.level = player.serverLevel();
        this.base = base;
        fixtureSpace = new AABB(base.getX() - 7, base.getY() - 7, base.getZ() - 7,
                base.getX() + 8, base.getY() + 8, base.getZ() + 8);
        require(level.getServer().isSameThread() && fixtures().isEmpty(), "Expected an empty synchronous fixture area");
        site = new Worksite(player);
    }

    public static void run(ServerPlayer player, BlockPos base) {
        try (var check = new EntityWorkChecks(player, base)) {
            check.claimFull();
            require(check.history(check.conversation).isEmpty(), "A new conversation already had entity actions");
            check.ordinary();
            check.displays();
            check.markers();
            check.sharedNotes();
            require(check.history(check.conversation).isEmpty(), "Undone fixture actions remained in entity history");
        }
        System.out.println("Atelier shared annotations: approvals, claim denials, revisions and deletion passed");
    }

    private void sharedNotes() {
        var create = new JsonObject();
        create.addProperty("mode", "text");
        create.addProperty("text", "Screen\nEntrance");
        create.addProperty("direction", "north");
        var points = new JsonArray();
        points.add(Values.point(base));
        create.add("points", points);
        deniedNative(AxiomPermission.TOOL_ANNOTATION, () -> annotation(create));
        var destination = base.east();
        claim(BlockBox.of(destination));
        reject("creating a shared annotation outside the write claim", () -> annotation(create));
        claimFull();

        var interrupted = annotation(create);
        stop();
        reject("stopped annotation ticket", () -> commitNote(interrupted));
        claimFull();
        reject("stopped annotation ticket after reclaiming", () -> commitNote(interrupted));
        require(!listedNote(id(interrupted, "id")), "A stopped annotation was published");

        var preview = annotation(create);
        var noteId = id(preview, "id");
        require("create".equals(Values.required(preview, "operation")), "Missing shared annotation create preview");
        var get = new JsonObject();
        get.addProperty("mode", "get");
        get.addProperty("id", noteId.toString());
        reject("reading an unapproved note", () -> annotation(get));
        require(!listedNote(noteId), "A create preview appeared in the shared annotation list");
        var first = commitNote(preview);
        require(id(first, "id").equals(noteId) && Values.flag(first, "persistent", false)
                && Values.flag(first, "mine", false), "Wrong shared annotation identity or persistence");
        require(noteAt(first, base) && preview.get("after").equals(first.get("config")),
                "Approval did not publish the proposed annotation");
        reject("replayed annotation ticket", () -> commitNote(preview));
        require(first.equals(annotation(get)) && listedNote(noteId), "The approved note was missing or changed");

        var move = get.deepCopy();
        move.addProperty("mode", "move");
        move.add("revision", first.get("revision"));
        move.add("offset", xyz(1, 0, 0));
        var revoked = annotation(move);
        claim(BlockBox.of(destination));
        reject("annotation move ticket after claim revocation", () -> commitNote(revoked));
        reject("annotation move without write access to its old location", () -> annotation(move));
        require(first.equals(annotation(get)), "Revoking the source claim changed the note");
        claim(BlockBox.of(base));
        reject("annotation move without write access to its destination", () -> annotation(move));
        require(first.equals(annotation(get)), "A move to an unclaimed location changed the note");
        claim(BlockBox.of(base, destination));
        reject("revoked annotation move ticket after restoring access", () -> commitNote(revoked));
        var movePreview = annotation(move);
        require(first.equals(annotation(get)), "An annotation move changed the note before approval");
        var moved = commitNote(movePreview);
        require(id(moved, "id").equals(noteId) && noteAt(moved, destination)
                && Values.whole(moved, "revision", 0) > Values.whole(first, "revision", 0),
                "Move did not preserve the note identity and update its location and revision");
        reject("annotation move at an old revision", () -> annotation(move));
        require(moved.equals(annotation(get)), "A stale annotation revision changed the note");

        var rotate = get.deepCopy();
        rotate.addProperty("mode", "rotate");
        rotate.addProperty("angle", 90);
        rotate.add("revision", moved.get("revision"));
        var rotated = commitNote(annotation(rotate));
        require(id(rotated, "id").equals(noteId) && noteAt(rotated, destination)
                && Values.whole(rotated, "revision", 0) > Values.whole(moved, "revision", 0)
                && "west".equals(Values.required(rotated.getAsJsonObject("config"), "direction"))
                && rotated.equals(annotation(get)), "The note rotation did not persist the expected direction");

        var erase = get.deepCopy();
        erase.addProperty("mode", "erase");
        erase.add("revision", rotated.get("revision"));
        var erasePreview = annotation(erase);
        require(rotated.equals(annotation(get)), "A deletion preview removed the note before approval");
        var erased = commitNote(erasePreview);
        require(id(erased, "id").equals(noteId) && Values.flag(erased, "removed", false), "Shared note not removed");
        reject("reading a deleted note", () -> annotation(get));
        require(!listedNote(noteId), "A deleted note remained listed");
    }

    private static boolean noteAt(JsonObject note, BlockPos point) {
        return BlockBox.of(point).equals(Values.box(note.getAsJsonObject("bounds")));
    }

    private boolean listedNote(UUID noteId) {
        var list = new JsonObject();
        list.addProperty("mode", "list");
        return annotation(list).getAsJsonArray("entries").asList().stream()
                .anyMatch(entry -> id(entry.getAsJsonObject(), "id").equals(noteId));
    }

    private JsonObject annotation(JsonObject config) {
        var args = request("annotation");
        var shared = config.deepCopy();
        shared.addProperty("scope", "shared");
        args.add("config", shared);
        return site.annotations(player, "annotation_shared", args);
    }

    private JsonObject commitNote(JsonObject preview) {
        var args = new JsonObject();
        args.addProperty("conversation", conversation.toString());
        args.add("annotationTicket", preview.get("annotationTicket"));
        return site.annotations(player, "annotation_commit", args);
    }

    private void deniedNative(AxiomPermission permission, Runnable operation) {
        EntityScenarios.whileNativeDenied(player, permission, () -> reject("denied " + permission.name(), operation));
    }

    private void ordinary() {
        var from = base.offset(-4, 1, -3);
        var to = from.east();
        var origin = Vec3.atLowerCornerOf(from).add(.25, .25, .75);
        var otherAt = Vec3.atLowerCornerOf(to).add(.25, .25, .75);
        var source = stand(origin, "Original");
        var other = stand(otherAt, "Unselected");
        var selected = Set.of(source.getUUID());

        deniedNative(AxiomPermission.ENTITY_REQUESTDATA, () -> query(ordinaryRequest("list", from, to)));
        var listing = query(ordinaryRequest("list", from, to));
        var rows = listing.getAsJsonArray("entities");
        require(listing.get("count").getAsInt() == 1 && rows.size() == 1, "List ignored the exact cell selection");
        var row = rows.get(0).getAsJsonObject();
        require(id(row, "id").equals(source.getUUID()) && row.get("type").getAsString().equals("minecraft:armor_stand"),
                "List did not identify the selected armor stand");
        at(point(row.getAsJsonArray("position")), origin, "Listed armor stand position");

        var copy = ordinaryRequest("copy", from, to);
        copy.add("offset", xyz(5, 0, 0));
        deniedNative(AxiomPermission.ENTITY_SPAWN, () -> query(copy));
        var revoked = preview(copy, 1, 0, 0);
        deniedNative(AxiomPermission.ENTITY_SPAWN, () -> approve(revoked.ticket(), conversation));
        reject("replaying a ticket rejected on revocation", () -> approve(revoked.ticket(), conversation));
        require(level.getEntity(only(revoked.ids())) == null, "Revoked permission spawned a copy");
        var oldSource = preview(copy, 1, 0, 0);
        name(source, "External source edit");
        reject("copy after a source edit", () -> approve(oldSource.ticket(), conversation));
        require(level.getEntity(only(oldSource.ids())) == null, "Stale source approval spawned a copy");
        standAt(source, origin, "External source edit");

        var freshCopy = preview(copy, 1, 0, 0);
        var copyId = only(freshCopy.ids());
        var stranger = UUID.randomUUID();
        reject("approval in another conversation", () -> approve(freshCopy.ticket(), stranger));
        reject("approval with an unknown ticket", () -> approve(UUID.randomUUID(), conversation));
        require(history(conversation).isEmpty(), "Previews or invalid approvals wrote entity history");
        var copyAction = apply(freshCopy);
        require(history(conversation).equals(List.of(copyAction)) && history(stranger).isEmpty(),
                "Copy action was missing from its own history or leaked into another conversation");
        var copied = live(copyId);
        var copyAt = origin.add(5, 0, 0);
        standAt(copied, copyAt, "External source edit");
        standAt(source, origin, "External source edit");
        standAt(other, otherAt, "Unselected");
        reject("replay of a consumed copy ticket", () -> approve(freshCopy.ticket(), conversation));
        var foreignUndo = undoRequest(copyAction);
        foreignUndo.addProperty("conversation", stranger.toString());
        reject("undo in another conversation", () -> query(foreignUndo));

        deniedNative(AxiomPermission.ENTITY_DELETE, () -> query(undoRequest(copyAction)));
        var oldUndo = previewUndo(copyAction, 0, 1, 0, freshCopy.ids());
        name(copied, "External destination edit");
        reject("undo after a destination edit", () -> approve(oldUndo.ticket(), conversation));
        standAt(copied, copyAt, "External destination edit");
        require(history(conversation).equals(List.of(copyAction)), "Failed undo removed the action from history");
        name(copied, "External source edit");
        reject("replay after a failed undo and state restoration", () -> approve(oldUndo.ticket(), conversation));
        name(source, "Source after completed copy");
        undo(copyAction, 0, 1, 0, freshCopy.ids());
        require(level.getEntity(copyId) == null, "Copy undo did not remove the approved copy");
        standAt(source, origin, "Source after completed copy");
        name(source, "External source edit");

        var move = ordinaryRequest("move", from, to);
        move.add("offset", xyz(0, 1, 4));
        deniedNative(AxiomPermission.ENTITY_MANIPULATE, () -> query(move));
        var stopped = preview(move, 0, 0, 1, selected);
        stop();
        reject("approval after scoped stop", () -> approve(stopped.ticket(), conversation));
        claimFull();
        reject("approval of a stopped ticket after reclaiming", () -> approve(stopped.ticket(), conversation));

        // A boundary change must invalidate a ticket even if the player restores the claim before confirming.
        var beforeResize = preview(move, 0, 0, 1, selected);
        claim(BlockBox.of(base.offset(-6, -6, -6), base.offset(6, 6, 0)));
        claimFull();
        reject("approval after a transient shrink", () -> approve(beforeResize.ticket(), conversation));
        var narrowed = preview(move, 0, 0, 1, selected);
        claim(BlockBox.of(base.offset(-6, -6, -6), base.offset(6, 6, 0)));
        reject("approval after the write claim shrank", () -> approve(narrowed.ticket(), conversation));
        claimFull();
        reject("approval after restoring the older claim", () -> approve(narrowed.ticket(), conversation));

        var moveAction = apply(preview(move, 0, 0, 1, selected));
        require(live(source.getUUID()) == source, "Move replaced the live armor stand instead of moving it");
        standAt(source, origin.add(0, 1, 4), "External source edit");
        standAt(other, otherAt, "Unselected");
        name(other, "Unrelated later edit");
        undo(moveAction, 0, 0, 1, selected);
        standAt(source, origin, "External source edit");
        standAt(other, otherAt, "Unrelated later edit");
    }

    private void displays() {
        var rootCell = base.offset(-4, 1, 3);
        var childCell = base.offset(-2, 2, 4);
        var otherCell = base.offset(0, 1, 5);
        var rootAt = Vec3.atLowerCornerOf(rootCell);
        var childAt = Vec3.atLowerCornerOf(childCell);
        var otherAt = Vec3.atLowerCornerOf(otherCell);
        var rootMade = createDisplay(rootCell, "Balcony", new Vec3(0, 0, 0));
        var initialShift = new Vec3(.25, .5, .75);
        var childMade = createDisplay(childCell, "Aisle", initialShift);
        var otherMade = createDisplay(otherCell, "Unrelated", new Vec3(0, 0, 0));
        UUID root = rootMade.id(), child = childMade.id(), other = otherMade.id();
        var both = Set.of(root, child);

        var group = displayRequest("group", child, root);
        reject("group without a root", () -> query(group));
        group.addProperty("root", other.toString());
        reject("group with an unselected root", () -> query(group));
        group.addProperty("root", root.toString());
        var groupAction = apply(preview(group, 0, 0, 2, both));
        // At zero yaw, moving the child's physical anchor by (-2,-1,-1) adds (2,1,1) to its visual offset.
        var groupedShift = new Vec3(2.25, 1.5, 1.75);
        graph(root, child, rootAt);
        displayAt(child, rootAt, "Aisle", groupedShift, false);

        var partialGroup = displayRequest("group", root, other);
        partialGroup.addProperty("root", root.toString());
        reject("regroup without the first group's child", () -> query(partialGroup));
        var edit = displayRequest("edit", child, root);
        var patch = new JsonObject();
        patch.addProperty("text", "Exit");
        patch.addProperty("shadow", true);
        edit.add("config", patch);
        var partialEdit = displayRequest("edit", child);
        partialEdit.add("config", patch.deepCopy());
        reject("edit with only the passenger", () -> query(partialEdit));
        var editAction = apply(preview(edit, 0, 0, 2, both));
        require(history(conversation).subList(0, 2).equals(List.of(editAction, groupAction)),
                "Entity history did not list the latest actions first");
        graph(root, child, rootAt);
        displayAt(root, rootAt, "Exit", Vec3.ZERO, true);
        displayAt(child, rootAt, "Exit", groupedShift, true);

        var copy = displayRequest("copy", child, root);
        bounds(copy, rootCell, childCell);
        copy.add("offset", xyz(5, 0, 0));
        var partialCopy = copy.deepCopy();
        partialCopy.add("ids", ids(root));
        reject("copy without the passenger", () -> query(partialCopy));
        var frozenCopy = preview(copy, 2, 0, 0);
        var copyAction = apply(frozenCopy);
        var newRoot = frozenCopy.ids().stream().map(this::live).filter(e -> e.getVehicle() == null).findFirst()
                .orElseThrow(() -> new AssertionError("The copied group has no root"));
        require(newRoot.getPassengers().size() == 1, "The copied root did not get exactly one passenger");
        var newChild = newRoot.getPassengers().getFirst().getUUID();
        require(frozenCopy.ids().equals(Set.of(newRoot.getUUID(), newChild)), "Copy mounted a source or unrelated ID");
        var copyAt = rootAt.add(5, 0, 0);
        graph(newRoot.getUUID(), newChild, copyAt);
        displayAt(newRoot.getUUID(), copyAt, "Exit", Vec3.ZERO, true);
        displayAt(newChild, copyAt, "Exit", groupedShift, true);
        graph(root, child, rootAt);
        undo(copyAction, 0, 2, 0, frozenCopy.ids());
        require(frozenCopy.ids().stream().noneMatch(id -> level.getEntity(id) != null),
                "Group copy undo left a member");

        var ungroup = displayRequest("ungroup", root, child);
        reject("ungroup without a root", () -> query(ungroup));
        ungroup.addProperty("root", child.toString());
        reject("ungroup with a passenger as root", () -> query(ungroup));
        ungroup.addProperty("root", root.toString());
        var partialUngroup = ungroup.deepCopy();
        partialUngroup.add("ids", ids(root));
        reject("ungroup without the passenger", () -> query(partialUngroup));
        var ungroupAction = apply(preview(ungroup, 0, 0, 2, both));
        require(live(child).getVehicle() == null && live(root).getPassengers().isEmpty(), "Ungroup retained the edge");
        displayAt(child, rootAt, "Exit", groupedShift, true);
        undo(ungroupAction, 0, 0, 2, both);
        graph(root, child, rootAt);

        reject("delete without the passenger", () -> query(displayRequest("delete", root)));
        var deleteAction = apply(preview(displayRequest("delete", child, root), 0, 2, 0, both));
        require(level.getEntity(root) == null && level.getEntity(child) == null, "Delete left part of the group");
        displayAt(other, otherAt, "Unrelated", Vec3.ZERO, false);
        undo(deleteAction, 2, 0, 0, both);
        graph(root, child, rootAt);
        displayAt(root, rootAt, "Exit", Vec3.ZERO, true);
        displayAt(child, rootAt, "Exit", groupedShift, true);

        undo(editAction, 0, 0, 2, both);
        graph(root, child, rootAt);
        displayAt(root, rootAt, "Balcony", Vec3.ZERO, false);
        displayAt(child, rootAt, "Aisle", groupedShift, false);
        undo(groupAction, 0, 0, 2, both);
        require(live(child).getVehicle() == null && live(root).getPassengers().isEmpty(),
                "Group undo retained the edge");
        displayAt(child, childAt, "Aisle", initialShift, false);
        displayAt(other, otherAt, "Unrelated", Vec3.ZERO, false);
        for (var creation : List.of(otherMade, childMade, rootMade)) {
            undo(creation.action(), 0, 1, 0, Set.of(creation.id()));
            require(level.getEntity(creation.id()) == null, "Create undo left its display in the world");
        }
    }

    private void markers() {
        var original = new MarkerArea(base.offset(-4, 0, 0), base.offset(-2, 1, 1), "Lookout");
        var addition = new MarkerDelta(null, original, original.box());
        var create = markerRequest("create", original.to(), original.from());
        var config = new JsonObject();
        config.addProperty("name", original.name());
        create.add("config", config);

        claim(BlockBox.of(original.from(), original.from()));
        try {
            reject("marker creation with only its anchor claimed", () -> query(create));
        } finally {
            claimFull();
        }
        var cancelled = markerPreview(create, null, addition);
        stop();
        claimFull();
        reject("approval of a cancelled marker creation", () -> approve(cancelled.ticket(), conversation));
        require(level.getEntity(only(cancelled.ids())) == null && history(conversation).isEmpty(),
                "Cancelling a marker preview left an entity or action");

        var creation = markerPreview(create, null, addition);
        UUID sourceId = only(creation.ids());
        UUID createAction = markerApply(creation, addition);
        var source = markerAt(sourceId, original);
        var cell = original.from();
        var metadata = new CompoundTag();
        metadata.putString("owner", "other_mod");
        metadata.putIntArray("payload", new int[]{3, 1, 4});
        var foreignData = new CompoundTag();
        foreignData.put("other_mod:metadata", metadata);
        var mixedData = EntityImage.capture(source).data().getCompound("data");
        require(mixedData.contains("atelier:area"), "Expected a valid Atelier payload for the mixed marker fixture");
        mixedData.put("other_mod:metadata", metadata);
        var external = List.of(externalMarker(source.position(), new CompoundTag()),
                externalMarker(source.position(), foreignData), externalMarker(source.position(), mixedData));

        var selection = markerRequest("list", original.from(), original.to());
        var cells = new JsonArray();
        cells.add(Values.point(original.to()));
        selection.add("selection", cells);
        require(markerRows(selection).isEmpty(), "Marker selection matched a non-anchor cell of its area");
        cells.set(0, Values.point(original.from()));
        var selected = markerRows(selection);
        require(selected.size() == 1 && id(selected.get(0).getAsJsonObject(), "id").equals(sourceId),
                "Marker selection did not isolate the Atelier marker at its anchor");

        var ordinaryList = request("list");
        bounds(ordinaryList, cell, cell);
        require(markerRows(ordinaryList).isEmpty(), "Ordinary entity list exposed a marker");
        for (var fixture : external) {
            var target = fixture.entity().getUUID();
            var delete = markerRequest("delete", cell, cell, target);
            reject("deleting external marker " + target, () -> query(delete));
            delete.remove("type");
            reject("deleting external marker through ordinary selection " + target, () -> query(delete));

            var editExternal = markerRequest("edit", cell, cell, target);
            var rename = new JsonObject();
            rename.addProperty("name", "Not an Atelier area");
            editExternal.add("config", rename);
            reject("editing external marker " + target, () -> query(editExternal));

            var transform = markerRequest("move", cell, cell, target);
            transform.add("offset", xyz(0, 0, 2));
            reject("moving external marker " + target, () -> query(transform));
            transform.addProperty("op", "copy");
            reject("copying external marker " + target, () -> query(transform));
        }
        var untyped = markerRequest("delete", cell, cell, sourceId);
        untyped.remove("type");
        reject("mutating a marker through ordinary entity selection", () -> query(untyped));

        var standLabel = "Ordinary beside markers";
        var colocated = stand(source.position(), standLabel);
        var colocatedIds = Set.of(colocated.getUUID());
        var ordinaryMove = ordinaryRequest("move", cell, cell);
        ordinaryMove.add("offset", xyz(0, 0, 2));
        var ordinaryAction = apply(preview(ordinaryMove, 0, 0, 1, colocatedIds));
        standAt(colocated, source.position().add(0, 0, 2), standLabel);
        undo(ordinaryAction, 0, 0, 1, colocatedIds);
        standAt(colocated, source.position(), standLabel);
        colocated.discard();

        var resized = new MarkerArea(base.offset(-3, 1, 0), base.offset(-1, 2, 2), "");
        var resize = new MarkerDelta(original, resized, BlockBox.of(original.from(), resized.to()));
        var edit = markerRequest("edit", original.from(), original.from());
        var patch = new JsonObject();
        patch.addProperty("name", resized.name());
        patch.add("area", Values.box(resized.box()));
        edit.add("config", patch);
        reject("marker edit without explicit IDs", () -> query(edit));

        var single = new MarkerArea(cell, cell, "");
        var singleDelta = new MarkerDelta(null, single, single.box());
        var singlePreview = markerPreview(markerRequest("create", cell, cell), null, singleDelta);
        UUID singleId = only(singlePreview.ids());
        UUID singleAction = markerApply(singlePreview, singleDelta);
        markerAt(singleId, single);
        edit.add("ids", ids(sourceId, singleId));
        reject("marker edit with more than one eligible ID", () -> query(edit));
        markerUndo(singleAction, singleId, singleDelta);
        require(level.getEntity(singleId) == null, "Undoing single-cell marker creation left the marker live");

        edit.add("ids", ids(sourceId));
        UUID editAction = markerApply(markerPreview(edit, sourceId, resize), resize);
        require(markerAt(sourceId, resized) == source, "Marker edit replaced the source");

        var moved = new MarkerArea(base.offset(-1, 1, -4), base.offset(1, 2, -2), resized.name());
        var shift = new MarkerDelta(resized, moved, BlockBox.of(base.offset(-3, 1, -4), base.offset(1, 2, 2)));
        var move = markerRequest("move", resized.from(), resized.from(), sourceId);
        move.add("offset", xyz(2, 0, -4));
        UUID moveAction = markerApply(markerPreview(move, sourceId, shift), shift);
        require(markerAt(sourceId, moved) == source, "Marker move replaced the source");

        var copied = new MarkerArea(base.offset(2, 0, -1), base.offset(4, 1, 1), moved.name());
        var copyDelta = new MarkerDelta(null, copied, copied.box());
        var copy = markerRequest("copy", moved.from(), moved.from(), sourceId);
        copy.add("destination", Values.point(copied.from()));
        var ambiguousCopy = copy.deepCopy();
        ambiguousCopy.add("offset", xyz(1, 0, 0));
        reject("marker copy with both offset and destination", () -> query(ambiguousCopy));

        // Copy writes only its destination, even when the source is outside the claim.
        claim(copied.box());
        var stale = markerPreview(copy, null, copyDelta);
        var beforeCopy = EntityImage.capture(source);
        float yaw = source.getYRot();
        source.setYRot(yaw + 30);
        try {
            reject("marker copy approval after its source changed", () -> approve(stale.ticket(), conversation));
        } finally {
            source.setYRot(yaw);
        }
        reject("replaying rejected marker copy approval", () -> approve(stale.ticket(), conversation));
        require(level.getEntity(only(stale.ids())) == null, "Stale marker approval inserted a copy");
        var fresh = markerPreview(copy, null, copyDelta);
        UUID copyId = only(fresh.ids());
        require(!copyId.equals(sourceId), "Marker copy reused the source ID");
        UUID copyAction = markerApply(fresh, copyDelta);
        markerAt(copyId, copied);
        require(markerAt(sourceId, moved) == source && EntityImage.capture(source).equals(beforeCopy),
                "Marker copy changed its source");
        markerUndo(copyAction, copyId, copyDelta);
        require(level.getEntity(copyId) == null && live(sourceId) == source
                && EntityImage.capture(source).equals(beforeCopy), "Undoing marker copy did not isolate the copy");
        claimFull();

        var removal = new MarkerDelta(moved, null, moved.box());
        var delete = markerRequest("delete", moved.from(), moved.from(), sourceId);
        UUID deleteAction = markerApply(markerPreview(delete, sourceId, removal), removal);
        require(level.getEntity(sourceId) == null, "Approved deletion left the marker live");
        require(history(conversation).equals(List.of(deleteAction, moveAction, editAction, createAction)),
                "Marker history included failed, cancelled, or undone actions");
        markerUndo(deleteAction, sourceId, removal);
        require(EntityImage.capture(markerAt(sourceId, moved)).equals(beforeCopy),
                "Undoing marker deletion did not restore the original marker");
        markerUndo(moveAction, sourceId, shift);
        markerAt(sourceId, resized);
        markerUndo(editAction, sourceId, resize);
        markerAt(sourceId, original);
        markerUndo(createAction, sourceId, addition);
        require(level.getEntity(sourceId) == null, "Undoing marker creation left the marker live");
        for (var fixture : external) {
            var marker = fixture.entity();
            require(level.getEntity(marker.getUUID()) == marker && marker.getPassengers().isEmpty()
                    && EntityImage.capture(marker).equals(fixture.before()),
                    "Atelier entity operations changed external marker NBT: " + marker.getUUID());
        }
    }

    private record MarkerArea(BlockPos from, BlockPos to, String name) {
        BlockBox box() {
            return BlockBox.of(from, to);
        }

        JsonObject data() {
            var data = new JsonObject();
            bounds(data, from, to);
            data.addProperty("name", name);
            return data;
        }
    }

    private record MarkerDelta(MarkerArea before, MarkerArea after, BlockBox writes) {
        void checkSample(JsonObject receipt, UUID target) {
            var sample = receipt.getAsJsonArray("sample");
            require(sample.size() == 1, "Expected exactly one marker sample: " + receipt);
            var row = sample.get(0).getAsJsonObject();
            require(id(row, "id").equals(target) && row.get("type").getAsString().equals("minecraft:marker")
                    && (before == null ? !row.has("beforeMarker") : before.data().equals(row.get("beforeMarker")))
                    && (after == null ? !row.has("afterMarker") : after.data().equals(row.get("afterMarker"))),
                    "Marker receipt did not describe the actual mutation: " + receipt);
        }
    }

    private Preview markerPreview(JsonObject args, UUID target, MarkerDelta delta) {
        var preview = preview(args, delta.before() == null ? 1 : 0, delta.after() == null ? 1 : 0,
                delta.before() != null && delta.after() != null ? 1 : 0);
        UUID actual = only(preview.ids());
        require(target == null || target.equals(actual), "Wrong affected marker ID: " + preview.receipt());
        delta.checkSample(preview.receipt(), actual);
        require(Values.box(delta.writes()).equals(preview.receipt().get("bounds")),
                "Preview bounds did not match the complete written marker areas: " + preview.receipt());
        return preview;
    }

    private UUID markerApply(Preview preview, MarkerDelta delta) {
        var result = commit(preview);
        delta.checkSample(result, only(preview.ids()));
        return id(result, "action");
    }

    private void markerUndo(UUID action, UUID target, MarkerDelta delta) {
        require(history(conversation).contains(action), "Missing marker action before undo preview: " + action);
        var reverse = new MarkerDelta(delta.after(), delta.before(), delta.writes());
        var preview = markerPreview(undoRequest(action), target, reverse);
        require(history(conversation).contains(action), "Marker undo preview retired an action");
        var result = commit(preview);
        reverse.checkSample(result, target);
        retired(result, action);
    }

    private JsonObject markerRequest(String op, BlockPos from, BlockPos to, UUID... selected) {
        var args = request(op);
        args.addProperty("type", "minecraft:marker");
        bounds(args, from, to);
        if (selected.length > 0) {
            args.add("ids", ids(selected));
        }
        return args;
    }

    private JsonArray markerRows(JsonObject args) {
        var result = query(args);
        var rows = result.getAsJsonArray("entities");
        require(result.get("count").getAsInt() == rows.size(), "Incorrect marker list count: " + result);
        return rows;
    }

    private Entity markerAt(UUID target, MarkerArea area) {
        var anchor = Vec3.atCenterOf(area.from());
        var entity = live(target);
        require(entity.getType() == EntityType.MARKER, "Expected a live Minecraft marker: " + target);
        at(entity.position(), anchor, "Live marker anchor");
        var rows = markerRows(markerRequest("list", area.from(), area.from(), target));
        require(rows.size() == 1, "Marker ID query did not find exactly one marker: " + rows);
        var row = rows.get(0).getAsJsonObject();
        require(id(row, "id").equals(target) && row.get("type").getAsString().equals("minecraft:marker")
                && area.data().equals(row.get("marker")), "Incorrect listed marker: " + row);
        at(point(row.getAsJsonArray("position")), anchor, "Listed marker anchor");
        return entity;
    }

    private record ExternalMarker(Entity entity, EntityImage before) {
    }

    private ExternalMarker externalMarker(Vec3 position, CompoundTag data) {
        var marker = EntityType.MARKER.create(level);
        require(marker != null, "Could not create an external marker fixture");
        marker.setPos(position);
        if (!data.isEmpty()) {
            var image = EntityImage.capture(marker);
            var tag = image.data();
            tag.put("data", data);
            new EntityImage(image.id(), image.type(), tag, null).load(marker);
        }
        require(level.getEntity(marker.getUUID()) == null && level.addFreshEntity(marker),
                "Could not insert external marker fixture");
        owned.add(marker.getUUID());
        var before = EntityImage.capture(marker);
        require(data.equals(before.data().getCompound("data")), "External marker fixture lost its data");
        return new ExternalMarker(marker, before);
    }

    private record Creation(UUID action, UUID id) {
    }

    private Creation createDisplay(BlockPos cell, String text, Vec3 shift) {
        var request = request("create");
        request.add("at", xyz(cell.getX(), cell.getY(), cell.getZ()));
        var config = new JsonObject();
        config.addProperty("kind", "text");
        config.addProperty("text", text);
        config.add("translation", xyz(shift.x, shift.y, shift.z));
        request.add("config", config);
        var preview = preview(request, 1, 0, 0);
        var id = only(preview.ids());
        var action = apply(preview);
        displayAt(id, Vec3.atLowerCornerOf(cell), text, shift, false);
        return new Creation(action, id);
    }

    private record Preview(UUID ticket, Set<UUID> ids, JsonObject receipt) {
    }

    private Preview preview(JsonObject args, int created, int removed, int changed, Set<UUID> expected) {
        var preview = preview(args, created, removed, changed);
        require(preview.ids().equals(expected), "Wrong preview IDs for " + args.get("op") + ": " + preview.ids());
        return preview;
    }

    private Preview preview(JsonObject args, int created, int removed, int changed) {
        var before = snapshot();
        var receipt = query(args);
        var affected = idSet(receipt);
        var label = "Preview for " + args.get("op");
        if (created > 0 && removed == 0 && changed == 0) {
            for (var id : affected) {
                require(level.getEntity(id) == null, label + " reused a live ID before approval: " + id);
                owned.add(id);
            }
        }
        require(snapshot().equals(before), label + " changed live entities before approval");
        require(receipt.get("created").getAsInt() == created && receipt.get("removed").getAsInt() == removed
                && receipt.get("changed").getAsInt() == changed && affected.size() == created + removed + changed
                && receipt.get("affected").getAsInt() == affected.size(), label + " returned wrong counts: " + receipt);
        return new Preview(id(receipt, "entityTicket"), affected, receipt);
    }

    private UUID apply(Preview preview) {
        return id(commit(preview), "action");
    }

    private JsonObject commit(Preview preview) {
        var result = approve(preview.ticket(), conversation);
        applied(result, preview);
        return result;
    }

    private Preview previewUndo(UUID action, int created, int removed, int changed, Set<UUID> expected) {
        require(history(conversation).contains(action), "Missing action before undo approval: " + action);
        var preview = preview(undoRequest(action), created, removed, changed, expected);
        require(history(conversation).contains(action), "Undo preview retired the action before approval");
        return preview;
    }

    private void undo(UUID action, int created, int removed, int changed, Set<UUID> expected) {
        retired(commit(previewUndo(action, created, removed, changed, expected)), action);
    }

    private void retired(JsonObject result, UUID action) {
        require(id(result, "undone").equals(action) && !history(conversation).contains(action),
                "Undo did not retire the approved original action: " + result);
    }

    private static void applied(JsonObject result, Preview preview) {
        require(result.get("applied").getAsBoolean() && idSet(result).equals(preview.ids()),
                "Approval did not apply exactly the frozen IDs: " + result);
    }

    private void reject(String label, Runnable operation) {
        var before = snapshot();
        try {
            operation.run();
        } catch (IllegalArgumentException | IllegalStateException rejected) {
            if (!snapshot().equals(before)) {
                throw new AssertionError("Rejected " + label + " nevertheless changed live entities", rejected);
            }
            return;
        }
        throw new AssertionError("Expected rejection of " + label);
    }

    private JsonObject query(JsonObject args) {
        return site.entities(player, "atelier_entity", args.deepCopy());
    }

    private JsonObject approve(UUID ticket, UUID scope) {
        var approval = new JsonObject();
        approval.addProperty("entityTicket", ticket.toString());
        approval.addProperty("conversation", scope.toString());
        return site.entities(player, "entity_commit", approval);
    }

    private JsonObject request(String op) {
        var args = new JsonObject();
        args.addProperty("op", op);
        args.addProperty("conversation", conversation.toString());
        return args;
    }

    private JsonObject undoRequest(UUID action) {
        var args = request("undo");
        args.addProperty("action", action.toString());
        return args;
    }

    private List<UUID> history(UUID scope) {
        var args = request("history");
        args.addProperty("conversation", scope.toString());
        return query(args).getAsJsonArray("history").asList().stream()
                .map(value -> UUID.fromString(value.getAsString())).toList();
    }

    private JsonObject ordinaryRequest(String op, BlockPos from, BlockPos to) {
        var args = request(op);
        bounds(args, from, to);
        var selection = new JsonArray();
        selection.add(xyz(from.getX(), from.getY(), from.getZ()));
        args.add("selection", selection);
        return args;
    }

    private JsonObject displayRequest(String op, UUID... selected) {
        var args = request(op);
        bounds(args, base.offset(-6, -6, -6), base.offset(6, 6, 6));
        args.add("ids", ids(selected));
        return args;
    }

    private static void bounds(JsonObject args, BlockPos from, BlockPos to) {
        args.add("from", xyz(from.getX(), from.getY(), from.getZ()));
        args.add("to", xyz(to.getX(), to.getY(), to.getZ()));
    }

    private void claimFull() {
        claim(BlockBox.of(base.offset(-6, -6, -6), base.offset(6, 6, 6)));
    }

    private void claim(BlockBox area) {
        var args = new JsonObject();
        args.addProperty("task", task.toString());
        args.addProperty("conversation", conversation.toString());
        var regions = new JsonArray();
        if (area != null) {
            var region = Values.box(area);
            region.addProperty("id", 1);
            regions.add(region);
        }
        args.add("regions", regions);
        site.claimSelection(player, args);
    }

    private void stop() {
        var args = request("stop");
        args.addProperty("stopSource", "player");
        site.action(player, args);
    }

    @Override
    public void close() {
        try {
            stop();
        } finally {
            try {
                claim(null);
            } finally {
                // The fixture volume was empty on entry and this server-thread run never ticks or yields it.
                // Include unexpected test spawns even when no successful receipt returned their IDs.
                for (var entity : fixtures()) {
                    owned.add(entity.getUUID());
                }
                for (var id : owned) {
                    var entity = level.getEntity(id);
                    if (entity != null && !(entity instanceof ServerPlayer)) {
                        entity.discard();
                    }
                }
            }
        }
    }

    private List<Entity> fixtures() {
        return level.getEntitiesOfClass(Entity.class, fixtureSpace,
                e -> !(e instanceof ServerPlayer) && !e.isRemoved());
    }

    private record State(EntityImage image, List<UUID> passengers) {
    }

    private Map<UUID, State> snapshot() {
        var result = new HashMap<UUID, State>();
        for (var entity : fixtures()) {
            result.put(entity.getUUID(), new State(EntityImage.capture(entity),
                    entity.getPassengers().stream().map(Entity::getUUID).toList()));
        }
        return result;
    }

    private Entity stand(Vec3 position, String label) {
        var stand = EntityType.ARMOR_STAND.create(level);
        require(stand != null, "Could not create an armor stand fixture");
        stand.setPos(position);
        stand.setNoGravity(true);
        stand.setYRot(30);
        stand.setXRot(-15);
        name(stand, label);
        require(level.getEntity(stand.getUUID()) == null && level.addFreshEntity(stand),
                "Could not insert armor stand");
        owned.add(stand.getUUID());
        return stand;
    }

    private void standAt(Entity stand, Vec3 position, String label) {
        require(live(stand.getUUID()) == stand && stand.getType() == EntityType.ARMOR_STAND
                && stand.getYRot() == 30 && stand.getXRot() == -15 && stand.isNoGravity()
                && stand.getCustomName() != null && stand.getCustomName().getString().equals(label),
                "Armor stand data was not preserved for " + stand.getUUID());
        at(stand.position(), position, label);
    }

    private void graph(UUID root, UUID child, Vec3 position) {
        var vehicle = live(root);
        var passenger = live(child);
        require(vehicle.getVehicle() == null && vehicle.getPassengers().equals(List.of(passenger))
                && passenger.getVehicle() == vehicle && passenger.getPassengers().isEmpty(), "Incorrect display graph");
        at(vehicle.position(), position, "Root anchor");
        at(passenger.position(), position, "Passenger anchor");
    }

    private void displayAt(UUID id, Vec3 position, String text, Vec3 translation, boolean shadow) {
        var entity = live(id);
        require(entity.getType() == EntityType.TEXT_DISPLAY, "Wrong live display type for " + id);
        var config = DisplayEdits.describe(entity).getAsJsonObject("config");
        require(config.get("text").getAsString().equals(text) && config.get("shadow").getAsBoolean() == shadow,
                "Incorrect display content for " + id + ": " + config);
        at(entity.position(), position, "Display anchor for " + id);
        at(point(config.getAsJsonArray("translation")), translation, "Display translation for " + id);
    }

    private Entity live(UUID id) {
        var entity = level.getEntity(id);
        require(entity != null && !entity.isRemoved(), "Missing live fixture " + id);
        return entity;
    }

    private static void name(Entity entity, String label) {
        entity.setCustomName(Component.literal(label));
    }

    private static UUID id(JsonObject args, String key) {
        return UUID.fromString(args.get(key).getAsString());
    }

    private static Set<UUID> idSet(JsonObject receipt) {
        var result = new HashSet<UUID>();
        for (var value : receipt.getAsJsonArray("ids")) {
            require(result.add(UUID.fromString(value.getAsString())), "Repeated affected ID: " + receipt);
        }
        return result;
    }

    private static UUID only(Set<UUID> ids) {
        require(ids.size() == 1, "Expected exactly one ID: " + ids);
        return ids.iterator().next();
    }

    private static JsonArray ids(UUID... ids) {
        var result = new JsonArray(ids.length);
        for (var id : ids) {
            result.add(id.toString());
        }
        return result;
    }

    private static JsonArray xyz(Number x, Number y, Number z) {
        var result = new JsonArray(3);
        result.add(x);
        result.add(y);
        result.add(z);
        return result;
    }

    private static Vec3 point(JsonArray xyz) {
        return new Vec3(xyz.get(0).getAsDouble(), xyz.get(1).getAsDouble(), xyz.get(2).getAsDouble());
    }

    private static void at(Vec3 actual, Vec3 expected, String label) {
        require(actual.distanceToSqr(expected) < 1e-10, label + ": expected " + expected + ", got " + actual);
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
