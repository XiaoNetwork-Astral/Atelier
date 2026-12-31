package me.bluefunny.atelier.server;

import static me.bluefunny.atelier.port.BlueprintProbe.AUTHOR_ONLY;
import static me.bluefunny.atelier.port.BlueprintProbe.PARTS;
import static me.bluefunny.atelier.port.BlueprintProbe.REVISION_CHANGED;
import static me.bluefunny.atelier.port.BlueprintProbe.download;
import static me.bluefunny.atelier.port.BlueprintProbe.rejected;
import static me.bluefunny.atelier.port.BlueprintProbe.request;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import com.google.gson.JsonObject;

import org.slf4j.LoggerFactory;

import net.minecraft.server.level.ServerPlayer;

import me.bluefunny.atelier.edit.BlueprintShelf;
import me.bluefunny.atelier.edit.StructureUploads;
import me.bluefunny.atelier.edit.Structures;
import me.bluefunny.atelier.port.BlueprintProbe;
import me.bluefunny.atelier.protocol.Values;

/** Keep only the published tickets and page bytes across the server restart. */
final class SavedBlueprintCheck {
    private static final String PATH = "atelier-test/reopen";
    private final UUID author;
    private final long oldRevision;
    private final long revision;
    private final List<String> data;

    private SavedBlueprintCheck(UUID author, long oldRevision, long revision, List<String> data) {
        this.author = author;
        this.oldRevision = oldRevision;
        this.revision = revision;
        this.data = List.copyOf(data);
    }

    static SavedBlueprintCheck publish(ServerPlayer owner) {
        long oldRevision = BlueprintProbe.publish(owner, PATH, 0, false);
        BlueprintProbe.checkMetadata(read(owner, request("inspect", PATH, oldRevision)), PATH, true, oldRevision,
                false, true);
        long revision = replaceDuringImport(owner, oldRevision);
        var data = new ArrayList<String>(PARTS);
        for (int part = 0; part < PARTS; part++) {
            data.add(Values.required(read(owner, download(PATH, revision, part)), "data"));
        }
        return new SavedBlueprintCheck(owner.getUUID(), oldRevision, revision, data);
    }

    private static long replaceDuringImport(ServerPlayer owner, long oldRevision) {
        var site = new Worksite(owner);
        var first = new JsonObject();
        var conversation = UUID.randomUUID();
        first.addProperty("conversation", conversation.toString());
        first.addProperty("agent", "MCP@" + conversation);
        first.addProperty("request", UUID.randomUUID().toString());
        first.addProperty("shared", PATH);
        first.addProperty("revision", oldRevision);
        first.addProperty("contents", true);
        first.add("at", Values.point(owner.blockPosition()));
        first.addProperty("partIndex", 0);
        first.addProperty("lastPart", false);
        try {
            acceptFirst(site, owner, first.deepCopy());
            for (int i = 1; i < 4; i++) {
                var other = first.deepCopy();
                other.addProperty("request", UUID.randomUUID().toString());
                acceptFirst(site, owner, other);
            }

            long revision = BlueprintProbe.publish(owner, PATH, oldRevision, true);
            var waiting = first.deepCopy();
            waiting.addProperty("request", UUID.randomUUID().toString());
            waiting.addProperty("revision", revision);

            var tail = first.deepCopy();
            tail.addProperty("partIndex", 1);
            tail.addProperty("lastPart", true);
            var invalid = tail.deepCopy();
            invalid.addProperty("conversation", UUID.randomUUID().toString());
            rejectImport(site, owner, invalid, "structure_bad_part");
            invalid = tail.deepCopy();
            invalid.addProperty("partIndex", 0);
            rejectImport(site, owner, invalid, "structure_bad_part");
            invalid = tail.deepCopy();
            invalid.add("at", Values.point(owner.blockPosition().east()));
            rejectImport(site, owner, invalid, "structure_bad_part");
            invalid = tail.deepCopy();
            invalid.addProperty("request", UUID.randomUUID().toString());
            rejectImport(site, owner, invalid, "structure_unknown");

            var unpaged = tail.deepCopy();
            unpaged.remove("partIndex");
            rejected(() -> site.importStructure(owner, unpaged), "Expected partIndex for a shared blueprint page");
            var forged = tail.deepCopy();
            forged.add("data", read(owner, download(PATH, revision, 1)).get("data"));
            rejected(() -> site.importStructure(owner, forged), "Select a shared revision without local page data");

            rejectImport(site, owner, waiting, "structure_busy");
            rejected(() -> site.importStructure(owner, tail), REVISION_CHANGED);
            var actions = site.action(owner, new JsonObject());
            require(actions.get("planning").getAsInt() == 0 && actions.get("total").getAsInt() == 0,
                    "Rejected shared import created a construction plan or action: " + actions);

            acceptFirst(site, owner, waiting);
            var another = first.deepCopy();
            another.addProperty("request", UUID.randomUUID().toString());
            another.addProperty("revision", revision);
            rejectImport(site, owner, another, "structure_busy");
            return revision;
        } finally {
            site.stop("Shared blueprint import test finished");
        }
    }

    private static void acceptFirst(Worksite site, ServerPlayer owner, JsonObject first) {
        var reply = site.importStructure(owner, first).join();
        require(Values.flag(reply, "received", false) && !reply.has("action"),
                "Expected an accepted partial shared import, not a construction action: " + reply);
    }

    private static void rejectImport(Worksite site, ServerPlayer owner, JsonObject page, String code) {
        try {
            site.importStructure(owner, page);
        } catch (StructureUploads.Rejected rejected) {
            require(code.equals(rejected.code()), "Wrong shared import rejection: " + rejected.code());
            return;
        }
        throw new AssertionError("Expected shared import rejection: " + code);
    }

    void verify(ServerPlayer owner) {
        require(author.equals(owner.getUUID()), "Blueprint owner changed across reopen");
        rejected(() -> read(owner, request("inspect", PATH, oldRevision)), REVISION_CHANGED);
        rejected(() -> read(owner, download(PATH, oldRevision, 0)), REVISION_CHANGED);
        rejected(() -> read(owner, download(PATH, revision, PARTS)), "partIndex must be between 0 and 1");

        var shelf = BlueprintShelf.get(owner);
        var entry = shelf.entry(PATH, revision);
        var outsider = new UUID(author.getMostSignificantBits() ^ 1, author.getLeastSignificantBits());
        var foreign = entry.describe(outsider, false);
        BlueprintProbe.checkMetadata(foreign, PATH, false, revision, true, false);
        rejected(() -> shelf.publish(outsider, PATH, revision, Values.point(foreign, "size"), 3, true,
                List.of(entry.page(0), entry.page(1)), List.of("0Z.", "..Z")), AUTHOR_ONLY);

        require(BlueprintProbe.checkCatalog(read(owner, request("list", PATH, 0)), PATH, true, true) == revision,
                "Wrong shared blueprint revision after reopen");
        BlueprintProbe.checkMetadata(read(owner, request("inspect", PATH, revision)), PATH, true, revision, true, true);
        for (int part = 0; part < PARTS; part++) {
            String actual = BlueprintProbe.checkPage(read(owner, download(PATH, revision, part)), PATH, revision, part);
            require(data.get(part).equals(actual), "Compressed blueprint page changed across reopen: " + part);
        }
        LoggerFactory.getLogger("AtelierSmoke").info("Atelier shared blueprint survived world reopen");
    }

    private static JsonObject read(ServerPlayer player, JsonObject args) {
        Structures.requireExportAccess(player, args);
        return BlueprintRequests.read(player, args);
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
