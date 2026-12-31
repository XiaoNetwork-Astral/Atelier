package me.bluefunny.atelier.server;

import com.google.gson.JsonObject;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;

import me.bluefunny.atelier.edit.BlueprintShelf;
import me.bluefunny.atelier.protocol.Values;

/** A shared import pins an existing server revision, never a client-supplied replacement page. */
final class BlueprintRequests {
    private BlueprintRequests() {
    }

    static JsonObject read(ServerPlayer player, JsonObject args) {
        var op = Values.required(args, "op");
        var shelf = BlueprintShelf.get(player);
        if (op.equals("list")) {
            return shelf.list(player.getUUID(), args);
        }
        if (op.equals("inspect")) {
            return lookup(shelf, args, true).describe(player.getUUID(), true);
        }
        if (!op.equals("download")) {
            throw new IllegalArgumentException("Expected list, inspect or download for shared blueprints");
        }
        var item = lookup(shelf, args, false);
        int index = part(item, args);
        var page = item.page(index);
        var reply = new JsonObject();
        reply.add("shared", args.get("shared"));
        reply.addProperty("revision", item.revision());
        reply.addProperty("partIndex", index);
        reply.addProperty("lastPart", index + 1 == item.parts());
        reply.add("partAt", Values.point(page.at()));
        reply.addProperty("data", page.data());
        return reply;
    }

    static void checkImportPage(JsonObject args) {
        if (args.has("data") || args.has("partAt") || args.has("name") || args.has("format") || !args.has("lastPart")) {
            throw new IllegalArgumentException("Select a shared revision without local page data");
        }
        if (!args.has("partIndex")) {
            throw new IllegalArgumentException("Expected partIndex for a shared blueprint page");
        }
    }

    static void importPage(ServerPlayer player, JsonObject args) {
        var item = lookup(BlueprintShelf.get(player), args, false);
        int index = part(item, args);
        if (Values.flag(args, "lastPart", false) != (index + 1 == item.parts())) {
            throw new IllegalArgumentException("Shared blueprint size changed; inspect it again");
        }
        var page = item.page(index);
        var target = Values.point(args, "at");
        var delta = page.at();
        try {
            var at = new BlockPos(Math.addExact(target.getX(), delta.getX()),
                    Math.addExact(target.getY(), delta.getY()),
                    Math.addExact(target.getZ(), delta.getZ()));
            args.add("partAt", Values.point(at));
        } catch (ArithmeticException overflow) {
            throw new IllegalArgumentException("Shared blueprint target is outside the coordinate range", overflow);
        }
        args.addProperty("data", page.data());
    }

    private static BlueprintShelf.Entry lookup(BlueprintShelf shelf, JsonObject args, boolean metadata) {
        String path = Values.text(args, "shared", "");
        long revision = Values.whole(args, "revision", 0);
        if (revision == 0 && (!metadata || args.has("revision"))) {
            throw new IllegalArgumentException("Pin the revision returned by the shared blueprint catalog");
        }
        var item = shelf.entry(path, revision);
        if (!metadata && item.contents() != Values.flag(args, "contents", false)) {
            throw new IllegalArgumentException("Shared blueprint contents do not match the requested transfer");
        }
        return item;
    }

    private static int part(BlueprintShelf.Entry item, JsonObject args) {
        return Values.integer(args, "partIndex", -1, 0, item.parts() - 1);
    }
}
