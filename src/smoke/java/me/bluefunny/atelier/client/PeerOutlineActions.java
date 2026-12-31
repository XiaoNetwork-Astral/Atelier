package me.bluefunny.atelier.client;

import java.util.concurrent.CompletableFuture;

import com.google.gson.JsonObject;

import me.bluefunny.atelier.protocol.Values;

public final class PeerOutlineActions {
    private PeerOutlineActions() {
    }

    public static boolean ready() {
        return AtelierClient.session().selectionReady() && AtelierClient.outlines().supported();
    }

    public static void requireLostReceipt() {
        if (!AtelierClient.session().accessReady().isCompletedExceptionally()) {
            throw new AssertionError("A display update or list request replaced an unconfirmed access lease");
        }
    }

    public static String status() {
        var session = AtelierClient.session();
        return "selections=" + session.selectionReady() + ", subscribed=" + AtelierClient.outlines().supported()
                + ", view=" + session.canViewOutlines() + ", worldTools=" + session.siteReadable()
                + ", owned=" + session.anchors().managed().size() + ", peers="
                + AtelierClient.outlines().entries().size();
    }

    public static CompletableFuture<Void> persist(Anchors.Anchor anchor, boolean saved) {
        var session = AtelierClient.session();
        if (!session.anchors().setPersistent(anchor, saved)) {
            throw new AssertionError("Could not change the peer selection's persistence");
        }
        var request = new JsonObject();
        request.addProperty("dimension", anchor.dimension());
        request.addProperty("persistent", true);
        return session.accessReady().thenCompose(ignored -> AtelierClient.ADMIN.call("selection_masks", request))
                .thenAccept(reply -> {
                    var rows = reply.getAsJsonObject("persistent");
                    if (rows == null || rows.entrySet().stream().anyMatch(entry -> anchor.name().equals(
                            Values.text(entry.getValue().getAsJsonObject(), "name", ""))) != saved) {
                        throw new AssertionError("Wrong authoritative persistent peer selection: " + reply);
                    }
                });
    }
}
