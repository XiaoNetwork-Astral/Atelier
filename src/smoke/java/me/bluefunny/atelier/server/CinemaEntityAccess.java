package me.bluefunny.atelier.server;

import java.util.UUID;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;

import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.survey.WorldSurvey;

public final class CinemaEntityAccess {
    private CinemaEntityAccess() {
    }

    public static void denied(ServerPlayer observer, BlockPos from, BlockPos to, UUID copyId) {
        if (AtelierPermission.ENTITY_EDIT.decision(observer) != AtelierPermission.Decision.DENIED) {
            throw new AssertionError("Observer retained entity editing rights");
        }
        var site = new Worksite(observer);
        var scope = UUID.randomUUID().toString();
        var claim = new JsonObject();
        claim.addProperty("conversation", scope);
        claim.addProperty("task", UUID.randomUUID().toString());
        var regions = new JsonArray();
        var area = Values.box(BlockBox.of(from, to.above()));
        area.addProperty("id", 1);
        regions.add(area);
        claim.add("regions", regions);
        // Revoking operator status can also remove Axiom scene access from this connected player.
        boolean canRead = WorldSurvey.readDecision(observer) == AtelierPermission.Decision.ALLOWED;
        if (canRead) {
            site.claimSelection(observer, claim);
        }
        try {
            var move = Values.box(BlockBox.of(from, from.above()));
            move.addProperty("conversation", scope);
            move.addProperty("op", "move");
            var ids = new JsonArray();
            ids.add(copyId.toString());
            move.add("ids", ids);
            var offset = new JsonArray();
            offset.add(to.getX() - from.getX());
            offset.add(to.getY() - from.getY());
            offset.add(to.getZ() - from.getZ());
            move.add("offset", offset);
            try {
                site.entities(observer, "atelier_entity", move);
                throw new AssertionError("Observer obtained a proposal to move the builder's armor stand");
            } catch (IllegalStateException denied) {
                if (!"Requires atelier.entity.edit.".equals(denied.getMessage())) {
                    throw new AssertionError("Expected the entity permission gate, not another rejection", denied);
                }
            }
        } finally {
            if (canRead) {
                claim.add("regions", new JsonArray());
                site.claimSelection(observer, claim);
            }
        }
    }
}
