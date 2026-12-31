package me.bluefunny.atelier.server;

import com.google.gson.JsonObject;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestDedicatedServerContext;
import net.minecraft.client.resources.language.I18n;

import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.protocol.Values;

/** A blueprint fixture scoped to the peer test's disposable world. */
public final class PeerBlueprintChecks {
    private static final String PATH = "atelier-peer/blueprint";
    private static final String READ = "blueprint_get";
    private static final String UPLOAD = "blueprint_upload";
    private final long revision;

    private PeerBlueprintChecks(long revision) {
        this.revision = revision;
    }

    public static PeerBlueprintChecks observe(ClientGameTestContext context, TestDedicatedServerContext server) {
        var observer = context.computeOnClient(client -> client.player.getUUID());
        long original = server.computeOnServer(game -> {
            var author = game.getPlayerList().getPlayerByName("AtelierPeer");
            require(author != null && !author.getUUID().equals(observer), "Expected a separate blueprint author");
            return SavedBlueprintCheck.publish(author, PATH, 0, false);
        });
        checkVersion(context, original, false);

        long replacement = server.computeOnServer(game -> SavedBlueprintCheck.publish(
                game.getPlayerList().getPlayerByName("AtelierPeer"), PATH, original, true));
        checkRejectedReplacement(context, replacement);
        checkVersion(context, replacement, true);
        checkStale(context, SavedBlueprintCheck.request("inspect", PATH, original));
        checkStale(context, SavedBlueprintCheck.download(PATH, original, 0));
        return new PeerBlueprintChecks(replacement);
    }

    public void checkRevoked(ClientGameTestContext context) {
        // Wait for the client's access event, not just the server's permission change.
        context.waitFor(client -> I18n.get("atelier.access.revoked")
                .equals(AtelierClient.session().externalAccessProblem()), 200);
        checkDeniedRead(context, SavedBlueprintCheck.request("list", PATH, 0));
        checkDeniedRead(context, SavedBlueprintCheck.request("inspect", PATH, revision));
        checkDeniedRead(context, SavedBlueprintCheck.download(PATH, revision, 0));
    }

    private static void checkVersion(ClientGameTestContext context, long expected, boolean current) {
        var catalog = call(context, READ, SavedBlueprintCheck.request("list", PATH, 0));
        var entries = catalog.getAsJsonArray("entries");
        require(!catalog.has("error") && Values.flag(catalog, "replace", false) && entries != null
                && entries.size() == 1, "Wrong peer blueprint catalog: " + catalog);
        var row = entries.get(0).getAsJsonObject();
        long listed = Values.whole(row, "revision", 0);
        require(listed == expected && Values.whole(catalog, "catalog", 0) >= listed,
                "Wrong revision in peer blueprint catalog: " + catalog);
        SavedBlueprintCheck.checkMetadata(row, PATH, false, listed, current, false);
        var details = call(context, READ, SavedBlueprintCheck.request("inspect", PATH, listed));
        SavedBlueprintCheck.checkMetadata(details, PATH, false, listed, current, true);
        for (int part = 0; part < SavedBlueprintCheck.PARTS; part++) {
            var reply = call(context, READ, SavedBlueprintCheck.download(PATH, listed, part));
            SavedBlueprintCheck.checkPage(reply, PATH, listed, part, current);
        }
    }

    private static void checkRejectedReplacement(ClientGameTestContext context, long revision) {
        var args = SavedBlueprintCheck.uploadRequest(PATH, revision);
        SavedBlueprintCheck.checkReceived(call(context, UPLOAD, SavedBlueprintCheck.uploadPage(args, false, false)));
        var reply = call(context, UPLOAD, SavedBlueprintCheck.uploadPage(args, true, false));
        require(SavedBlueprintCheck.AUTHOR_ONLY.equals(Values.text(reply, "error", ""))
                && !reply.has("published") && !reply.has("revision"), "Non-author replaced the blueprint: " + reply);
    }

    private static void checkStale(ClientGameTestContext context, JsonObject args) {
        var reply = call(context, READ, args);
        require(SavedBlueprintCheck.REVISION_CHANGED.equals(Values.text(reply, "error", "")) && noBlueprint(reply),
                "Peer read accepted a stale blueprint revision: " + reply);
    }

    private static void checkDeniedRead(ClientGameTestContext context, JsonObject args) {
        var reply = call(context, READ, args);
        require("access_revoked".equals(Values.text(reply, "code", ""))
                && "rejected".equals(Values.text(reply, "submission", ""))
                && !Values.text(reply, "error", "").isBlank() && noBlueprint(reply),
                "Expected a server denial for revoked blueprint " + args.get("op") + ": " + reply);
    }

    private static boolean noBlueprint(JsonObject reply) {
        return !reply.has("entries") && !reply.has("shared") && !reply.has("rows") && !reply.has("data");
    }

    private static JsonObject call(ClientGameTestContext context, String tool, JsonObject args) {
        var future = context.computeOnClient(client -> AtelierClient.session().link().call(tool, args));
        context.waitFor(client -> future.isDone(), 200);
        return future.join();
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
