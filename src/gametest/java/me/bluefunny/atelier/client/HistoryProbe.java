package me.bluefunny.atelier.client;

import java.util.Set;
import java.util.UUID;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;

public final class HistoryProbe {
    public static final String VISIT_LABEL = "Return with pending receipt";
    private final JsonObject point = new JsonObject();
    private final ClientGameTestContext ctx;
    private final AtelierSession session = AtelierClient.session();

    /** Exercise the internal history engine independently of the model-facing tool catalog. */
    public static JsonObject playerAction(ClientGameTestContext ctx, String input) {
        var args = JsonParser.parseString(input).getAsJsonObject();
        if (!Set.of("undo", "redo", "replace_remaining").contains(args.get("op").getAsString())) {
            throw new IllegalArgumentException("Expected an internal history operation");
        }

        var response = ctx.computeOnClient(c -> {
            var active = AtelierClient.session();
            args.addProperty("conversation", active.scope);
            args.addProperty("agent", "Player@" + active.scope);
            active.team().guard(null, args);
            if (!args.has("request")) {
                args.addProperty("request", UUID.randomUUID().toString());
            }

            return active.link().call("atelier_action", args);
        });
        ctx.waitFor(c -> response.isDone(), 200);
        return response.join();
    }

    public static String scope(ClientGameTestContext ctx) {
        return ctx.computeOnClient(c -> AtelierClient.session().scope);
    }

    public static void stash(ClientGameTestContext ctx, int region) {
        var receipt = ctx.computeOnClient(c -> {
            var team = AtelierClient.session().team();
            var args = new JsonObject();
            args.addProperty("op", "stash");
            args.addProperty("region", region);
            var response = team.call(null, args);
            if (response.isDone() || team.question() == null) {
                throw new AssertionError("No player decision requested for selection " + region);
            }

            team.question().answer(0);
            return response;
        });
        ctx.waitFor(c -> receipt.isDone(), 160);
        if (!receipt.join().has("saved") || !receipt.join().get("saved").getAsBoolean()) {
            throw new AssertionError("Stash was not saved: " + receipt.join());
        }
    }

    public HistoryProbe(ClientGameTestContext ctx) {
        this.ctx = ctx;
        point.addProperty("marker", UUID.randomUUID().toString());
        point.addProperty("conversation", session.scope);
        var saved = ctx.computeOnClient(c -> session.link().call("rewind_mark", point));
        ctx.waitFor(c -> saved.isDone(), 180);
        if (saved.join().has("error")) {
            throw new AssertionError("Cannot create marker " + saved.join());
        }
    }

    /** Match the player's rewind gate. A final write receipt can precede the world verification. */
    public static void awaitVerified(ClientGameTestContext ctx) {
        ctx.waitFor(c -> {
            var results = AtelierClient.session().results();
            return !results.building() && !results.verifying();
        }, 1200);
    }

    private JsonObject apply() {
        awaitVerified(ctx);
        point.addProperty("request", UUID.randomUUID().toString());
        var prepared = ctx.computeOnClient(c -> session.link().call("rewind_apply", point));
        ctx.waitFor(c -> prepared.isDone(), 3600);
        return prepared.join();
    }

    public void rejected(int conflicts) {
        var report = apply();
        if (report.has("action") || !report.has("conflict") || report.get("conflict").getAsInt() != conflicts) {
            throw new AssertionError("Unexpected rejected rewind " + report);
        }
    }

    public void rewind(int expected) {
        JsonObject report = apply();
        if (!report.has("planned") || report.get("planned").getAsInt() != expected) {
            throw new AssertionError("Unexpected rewind receipt " + report);
        }

        for (int n = 0; n < 12 && !report.get("phase").getAsString().equals("complete"); n++) {
            var id = report.get("action").getAsString();
            var finished = ctx.computeOnClient(c -> session.link().waitForAction(id));
            ctx.waitFor(c -> finished.isDone(), 1800);
            report = finished.join();
            if (report.has("error") || report.get("skipped").getAsInt() != 0) {
                throw new AssertionError("Rewind interrupted " + report);
            }
        }

        if (!"complete".equals(report.get("phase").getAsString()) || report.get("changed").getAsInt() != expected) {
            throw new AssertionError("Incomplete rewind " + report);
        }
    }
}
