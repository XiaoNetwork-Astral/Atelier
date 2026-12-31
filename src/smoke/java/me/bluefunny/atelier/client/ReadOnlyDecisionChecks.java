package me.bluefunny.atelier.client;

import java.util.concurrent.CompletableFuture;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import me.bluefunny.atelier.protocol.Values;

final class ReadOnlyDecisionChecks {
    private ReadOnlyDecisionChecks() {
    }

    static CompletableFuture<JsonObject> request(AtelierSession session, Anchors.Anchor region) {
        var args = new JsonObject();
        args.addProperty("op", "read_only");
        args.addProperty("region", region.id());
        return session.invoke("atelier_team", args);
    }

    static Team.Question pending(AtelierSession session, Anchors.Anchor region, CompletableFuture<JsonObject> receipt) {
        var question = session.team().question();
        if (question == null || question.region() != region.id() || !question.approval() || receipt.isDone()
                || session.anchors().permission(region) != Anchors.Permission.WRITE) {
            throw new AssertionError("Read-only request changed access without player approval: " + receipt);
        }
        return question;
    }

    static void receipt(JsonObject envelope, Anchors.Anchor region, boolean readOnly, boolean scheduled) {
        if (envelope.has("isError")) {
            throw new AssertionError("Read-only request failed: " + envelope);
        }
        var result = JsonParser.parseString(envelope.getAsJsonArray("content").get(0).getAsJsonObject().get("text")
                .getAsString()).getAsJsonObject();
        if (!"read_only".equals(Values.required(result, "op")) || result.get("region").getAsInt() != region.id()
                || result.get("readOnly").getAsBoolean() != readOnly
                || Values.flag(result, "scheduled", false) != scheduled) {
            throw new AssertionError("Unexpected read-only receipt: " + result);
        }
    }
}
