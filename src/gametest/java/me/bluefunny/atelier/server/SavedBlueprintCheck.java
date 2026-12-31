package me.bluefunny.atelier.server;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

import com.google.gson.JsonObject;

import org.slf4j.LoggerFactory;

import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.Blocks;

import me.bluefunny.atelier.edit.BlueprintShelf;
import me.bluefunny.atelier.edit.BlueprintUploads;
import me.bluefunny.atelier.edit.StructureUploads;
import me.bluefunny.atelier.edit.Structures;
import me.bluefunny.atelier.protocol.Values;

/** Keep only the published tickets and page bytes across the server restart. */
final class SavedBlueprintCheck {
    private static final String PATH = "atelier-test/reopen";
    static final String REVISION_CHANGED = "Shared blueprint revision changed; inspect it again";
    static final String AUTHOR_ONLY = "Only the original author can replace this shared blueprint";
    static final int PARTS = 2;
    private static final BlockPos LAST_ORIGIN = new BlockPos(2, 1, 1);
    private static final BlockPos SIZE = LAST_ORIGIN.offset(1, 1, 1);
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
        long oldRevision = publish(owner, PATH, 0, false);
        checkMetadata(read(owner, request("inspect", PATH, oldRevision)), PATH, true, oldRevision, false, true);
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

            long revision = publish(owner, PATH, oldRevision, true);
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
        checkMetadata(entry.describe(outsider, false), PATH, false, revision, true, false);
        rejected(() -> shelf.publish(outsider, PATH, revision, SIZE, 3, true, List.of(entry.page(0), entry.page(1)),
                List.of("0Z.", "..Z")), AUTHOR_ONLY);

        var catalog = read(owner, request("list", PATH, 0));
        var entries = catalog.getAsJsonArray("entries");
        require(Values.flag(catalog, "replace", false) && Values.whole(catalog, "catalog", 0) >= revision
                && entries.size() == 1, "Wrong shared blueprint catalog after reopen: " + catalog);
        checkMetadata(entries.get(0).getAsJsonObject(), PATH, true, revision, true, false);
        checkMetadata(read(owner, request("inspect", PATH, revision)), PATH, true, revision, true, true);
        for (int part = 0; part < PARTS; part++) {
            var reply = read(owner, download(PATH, revision, part));
            String actual = checkPage(reply, PATH, revision, part, true);
            require(data.get(part).equals(actual), "Compressed blueprint page changed across reopen: " + part);
        }
        LoggerFactory.getLogger("AtelierGameTest").info("Atelier shared blueprint survived world reopen");
    }

    static String checkPage(JsonObject reply, String path, long revision, int part, boolean current) {
        boolean last = part == PARTS - 1;
        require(!reply.has("error") && path.equals(Values.required(reply, "shared"))
                && Values.whole(reply, "revision", 0) == revision && reply.get("partIndex").getAsInt() == part
                && reply.get("lastPart").getAsBoolean() == last
                && (last ? LAST_ORIGIN : BlockPos.ZERO).equals(Values.point(reply, "partAt")),
                "Wrong blueprint download page " + part + ": " + reply);
        String actual = Values.required(reply, "data");
        try (var input = new ByteArrayInputStream(Base64.getDecoder().decode(actual))) {
            var decoded = NbtIo.readCompressed(input, NbtAccounter.create(64 * 1024));
            require(page(last, current).equals(decoded), "Wrong decoded block states, coordinates or inventory");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return actual;
    }

    static JsonObject request(String op, String path, long revision) {
        var args = new JsonObject();
        args.addProperty("op", op);
        args.addProperty("contents", true);
        if (op.equals("list")) {
            args.addProperty("directory", path.substring(0, Math.max(0, path.lastIndexOf('/'))));
        } else {
            args.addProperty("shared", path);
            args.addProperty("revision", revision);
        }
        return args;
    }

    static JsonObject download(String path, long revision, int part) {
        var args = request("download", path, revision);
        args.addProperty("partIndex", part);
        return args;
    }

    private static JsonObject read(ServerPlayer player, JsonObject args) {
        Structures.requireExportAccess(player, args);
        return BlueprintRequests.read(player, args);
    }

    static void checkMetadata(JsonObject row, String path, boolean mine, long revision, boolean current,
            boolean detail) {
        require(!row.has("error") && path.equals(Values.required(row, "shared"))
                && Values.whole(row, "revision", 0) == revision && row.get("mine").getAsBoolean() == mine
                && row.get("parts").getAsInt() == PARTS
                && row.get("blocks").getAsInt() == 3 && SIZE.equals(Values.point(row, "size"))
                && Values.flag(row, "contents", false) && Values.flag(row, "compatible", false)
                && row.get("dataVersion").getAsInt() == Structures.currentVersion(), "Wrong shared blueprint: " + row);
        if (detail) {
            var rows = row.getAsJsonArray("rows");
            require(rows.size() == 2 && (current ? "0Z." : "0..").equals(rows.get(0).getAsString())
                    && (current ? "..Z" : ".0Z").equals(rows.get(1).getAsString())
                    && "east,south".equals(Values.required(row, "right,down")), "Wrong blueprint thumbnail: " + row);
        } else {
            require(!row.has("rows"), "Catalog entry unexpectedly included its thumbnail");
        }
    }

    static long publish(ServerPlayer owner, String path, long expected, boolean current) {
        var upload = new BlueprintUploads();
        var args = uploadRequest(path, expected);
        checkReceived(upload.receive(owner, uploadPage(args, false, current)));
        var reply = upload.receive(owner, uploadPage(args, true, current));
        long revision = Values.whole(reply, "revision", 0);
        require(Values.flag(reply, "published", false) && revision > expected, "Blueprint was not published");
        checkMetadata(reply, path, true, revision, current, false);
        return revision;
    }

    static JsonObject uploadRequest(String path, long expected) {
        var args = new JsonObject();
        args.addProperty("shared", path);
        if (expected != 0) {
            args.addProperty("revision", expected);
        }
        args.addProperty("request", UUID.randomUUID().toString());
        args.addProperty("conversation", UUID.randomUUID().toString());
        args.addProperty("contents", true);
        args.add("size", Values.point(SIZE));
        return args;
    }

    static void checkReceived(JsonObject reply) {
        require(!reply.has("error") && Values.flag(reply, "received", false) && reply.get("partIndex").getAsInt() == 0,
                "Blueprint upload did not accept its first page: " + reply);
    }

    static JsonObject uploadPage(JsonObject args, boolean last, boolean current) {
        args.addProperty("partIndex", last ? 1 : 0);
        args.addProperty("lastPart", last);
        args.add("partAt", Values.point(last ? LAST_ORIGIN : BlockPos.ZERO));
        var bytes = new ByteArrayOutputStream();
        try {
            NbtIo.writeCompressed(page(last, current), bytes);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        args.addProperty("data", Base64.getEncoder().encodeToString(bytes.toByteArray()));
        return args;
    }

    private static CompoundTag page(boolean last, boolean current) {
        var root = new CompoundTag();
        root.putInt("DataVersion", Structures.currentVersion());
        root.put("size", Structures.vector(last
                ? new BlockPos(1, 1, 1)
                : current ? new BlockPos(2, 2, 1) : new BlockPos(2, 1, 2)));
        var palette = new ListTag();
        var block = last ? Blocks.BARREL : current ? Blocks.GOLD_BLOCK : Blocks.STONE;
        palette.add(NbtUtils.writeBlockState(block.defaultBlockState()));
        root.put("palette", palette);
        var cells = new ListTag();
        var first = cell(BlockPos.ZERO);
        cells.add(first);
        if (last) {
            var item = new CompoundTag();
            item.putByte("Slot", (byte) 3);
            item.putString("id", "minecraft:emerald");
            item.putInt("count", current ? 9 : 7);
            var items = new ListTag();
            items.add(item);
            var inventory = new CompoundTag();
            inventory.putString("id", "minecraft:barrel");
            inventory.put("Items", items);
            first.put("nbt", inventory);
        } else {
            cells.add(cell(current ? new BlockPos(1, 1, 0) : new BlockPos(1, 0, 1)));
        }
        root.put("blocks", cells);
        return root;
    }

    private static CompoundTag cell(BlockPos pos) {
        var cell = new CompoundTag();
        cell.put("pos", Structures.vector(pos));
        cell.putInt("state", 0);
        return cell;
    }

    private static void rejected(Runnable check, String reason) {
        try {
            check.run();
        } catch (IllegalArgumentException failure) {
            require(reason.equals(failure.getMessage()), "Unexpected blueprint rejection: " + failure.getMessage());
            return;
        }
        throw new AssertionError("Blueprint operation did not reject: " + reason);
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
