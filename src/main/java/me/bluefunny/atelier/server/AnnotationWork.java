package me.bluefunny.atelier.server;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.BiConsumer;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.minecraft.core.BlockBox;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;

import me.bluefunny.atelier.axiom.AnnotationSpec;
import me.bluefunny.atelier.axiom.AxiomTool;
import me.bluefunny.atelier.edit.NativeBatch;
import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.protocol.SharedAnnotation;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.server.AnnotationLedger.Item;
import me.bluefunny.atelier.survey.WorldSurvey;

/** One pending, immutable player decision per conversation, never a write from a query. */
final class AnnotationWork {
    private record Preview(UUID ticket, ServerPlayer player, UUID id, SelectionAccess mask, long expires,
            Item before, AnnotationSpec after) {
    }

    private final Map<UUID, Preview> pending = new HashMap<>();

    static void require(ServerPlayer player, boolean read) {
        AxiomTool.ANNOTATION.require(player);
        if (!read) {
            AtelierServer.require(AtelierPermission.ANNOTATION_SHARE.decision(player),
                    "Requires atelier.annotation.share.");
            AtelierServer.require(NativeBatch.buildDecision(player), "Sharing annotations requires build access.");
        }
    }

    JsonObject handle(ServerPlayer player, String tool, JsonObject args, BiConsumer<String, BlockBox> checkWrite) {
        boolean read = AtelierPackets.readOnly(tool, args);
        require(player, read);
        var level = WorkOrigin.level(player);
        if (level != player.serverLevel() || ScratchSpace.isScratch(level.dimension())) {
            throw new IllegalStateException("Return to the original world before using shared annotations");
        }
        UUID scope = Values.id(args, "conversation");
        var ledger = AnnotationLedger.get(level);
        long now = level.getGameTime();
        expire(now);
        var mask = SelectionAccess.current(player);
        if (tool.equals("annotation_commit")) {
            var draft = pending.get(scope);
            if (draft == null || draft.player() != player || draft.mask() != mask
                    || !draft.ticket().equals(Values.id(args, "annotationTicket"))) {
                throw new IllegalStateException("Shared annotation approval expired; request a new preview");
            }
            pending.remove(scope);
            if (ledger.find(draft.id()) != draft.before()) {
                throw new IllegalArgumentException("The shared annotation changed during approval; inspect it again");
            }
            check(draft, scope, checkWrite);
            return commit(ledger, draft);
        }
        var command = SharedAnnotation.parse(args);
        var owner = player.getUUID();
        if (command.mode().equals("list")) {
            var rows = new JsonArray();
            for (var item : ledger.entries()) {
                if (visible(level, mask, item)) {
                    rows.add(describe(item, owner, false));
                }
            }
            var reply = response();
            reply.add("entries", rows);
            return reply;
        }
        var before = command.id() == null ? null : ledger.find(command.id());
        if (command.id() != null && (before == null || !visible(level, mask, before))) {
            throw new IllegalArgumentException("No visible shared annotation with that ID in this dimension");
        }
        if (before != null && command.revision() != 0 && command.revision() != before.revision()) {
            throw new IllegalArgumentException("Shared annotation revision changed; inspect it again");
        }
        if (read) {
            return describe(before, owner, true);
        }
        if (before != null && !before.owner().equals(owner)) {
            throw new IllegalArgumentException("Only the owner may change a shared annotation");
        }
        if (pending.size() >= 16 && !pending.containsKey(scope)) {
            throw new IllegalStateException("Too many pending annotation approvals");
        }
        var id = before == null ? UUID.randomUUID() : before.id();
        AnnotationSpec after = before == null
                ? AnnotationSpec.parse(command.body())
                : command.mode().equals("erase") ? null : before.spec().change(command.body());
        var preview = new Preview(UUID.randomUUID(), player, id, mask, now + 1200, before, after);
        check(preview, scope, checkWrite);
        var result = response();
        result.addProperty("operation", before == null ? "create" : command.mode());
        result.addProperty("id", id.toString());
        if (before != null) {
            result.addProperty("revision", before.revision());
            result.add("before", before.spec().config());
        }
        if (after != null) {
            result.add("after", after.config());
        }
        result.addProperty("annotationTicket", preview.ticket().toString());
        pending.put(scope, preview);
        return result;
    }

    static boolean visible(ServerLevel level, SelectionAccess mask, Item item) {
        var bounds = item.spec().bounds();
        return !mask.privateArea(bounds) && WorldSurvey.inBounds(level, bounds.min())
                && WorldSurvey.inBounds(level, bounds.max());
    }

    private static void check(Preview draft, UUID scope, BiConsumer<String, BlockBox> checkWrite) {
        if (draft.before() != null) {
            checkWrite.accept(scope.toString(), draft.before().spec().bounds());
        }
        if (draft.after() != null && (draft.before() == null
                || !draft.before().spec().bounds().equals(draft.after().bounds()))) {
            checkWrite.accept(scope.toString(), draft.after().bounds());
        }
    }

    private static JsonObject commit(AnnotationLedger ledger, Preview draft) {
        var owner = draft.player().getUUID();
        if (draft.after() == null) {
            ledger.erase(owner, draft.id(), draft.before().revision());
            var result = response();
            result.addProperty("id", draft.id().toString());
            result.addProperty("removed", true);
            return result;
        }
        var item = draft.before() == null
                ? ledger.create(owner, draft.id(), draft.after())
                : ledger.replace(owner, draft.id(), draft.before().revision(), draft.after());
        return describe(item, owner, true);
    }

    private static JsonObject response() {
        var result = new JsonObject();
        result.addProperty("scope", "shared");
        result.addProperty("persistent", true);
        result.addProperty("local", false);
        return result;
    }

    private static JsonObject describe(Item item, UUID viewer, boolean full) {
        var result = response();
        result.addProperty("id", item.id().toString());
        result.addProperty("revision", item.revision());
        result.addProperty("mine", item.owner().equals(viewer));
        result.addProperty("mode", item.spec().mode());
        result.add("bounds", Values.box(item.spec().bounds()));
        if (full) {
            result.add("config", item.spec().config());
        }
        return result;
    }

    void expire(long now) {
        if (!pending.isEmpty()) {
            pending.values().removeIf(item -> now >= item.expires());
        }
    }

    void cancel(String conversation) {
        if (conversation.isEmpty()) {
            pending.clear();
        } else {
            pending.keySet().removeIf(scope -> scope.toString().equals(conversation));
        }
    }
}
