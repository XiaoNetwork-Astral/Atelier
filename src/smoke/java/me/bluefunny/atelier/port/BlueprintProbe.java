package me.bluefunny.atelier.port;

import static me.bluefunny.atelier.port.PortChecks.require;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import com.google.gson.JsonObject;
import com.moulberry.axiom.annotations.data.TextAnnotationData;
import com.moulberry.axiom.render.annotations.Annotations;

import net.minecraft.client.resources.language.I18n;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.Blocks;

import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.edit.BlueprintUploads;
import me.bluefunny.atelier.edit.Structures;
import me.bluefunny.atelier.protocol.Values;

/** Two versions of a two-page, content-bearing fixture, shared by the reopen and cinema probes. */
public final class BlueprintProbe {
    static final String CINEMA = "atelier-test/cinema";
    public static final String REVISION_CHANGED = "Shared blueprint revision changed; inspect it again";
    public static final String AUTHOR_ONLY = "Only the original author can replace this shared blueprint";
    public static final int PARTS = 2;
    private static final BlockPos LAST_ORIGIN = new BlockPos(2, 1, 1);
    private static final BlockPos SIZE = LAST_ORIGIN.offset(1, 1, 1);

    private BlueprintProbe() {
    }

    public static long publish(ServerPlayer owner, String path, long expected, boolean current) {
        var upload = new BlueprintUploads();
        var args = new JsonObject();
        args.addProperty("shared", path);
        if (expected != 0) {
            args.addProperty("revision", expected);
        }
        args.addProperty("request", UUID.randomUUID().toString());
        args.addProperty("conversation", UUID.randomUUID().toString());
        args.addProperty("contents", true);
        args.add("size", Values.point(SIZE));
        var first = upload.receive(owner, uploadPage(args, false, current));
        require(Values.flag(first, "received", false) && first.get("partIndex").getAsInt() == 0,
                "Blueprint upload did not accept its first page");
        var reply = upload.receive(owner, uploadPage(args, true, current));
        long revision = Values.whole(reply, "revision", 0);
        require(Values.flag(reply, "published", false) && revision > expected, "Blueprint was not published");
        checkMetadata(reply, path, true, revision, current, false);
        return revision;
    }

    public static JsonObject request(String op, String path, long revision) {
        var args = new JsonObject();
        args.addProperty("op", op);
        args.addProperty("contents", true);
        if (op.equals("list")) {
            args.addProperty("directory", "atelier-test");
        } else {
            args.addProperty("shared", path);
            args.addProperty("revision", revision);
        }
        return args;
    }

    public static JsonObject download(String path, long revision, int part) {
        var args = request("download", path, revision);
        args.addProperty("partIndex", part);
        return args;
    }

    public static long checkCatalog(JsonObject reply, String path, boolean mine, boolean current) {
        var entries = reply.getAsJsonArray("entries");
        require(Values.flag(reply, "replace", false) && entries != null && entries.size() == 1,
                "Expected one shared test blueprint in the catalog: " + reply);
        var row = entries.get(0).getAsJsonObject();
        long revision = Values.whole(row, "revision", 0);
        require(revision > 0 && Values.whole(reply, "catalog", 0) >= revision, "Invalid blueprint catalog revision");
        checkMetadata(row, path, mine, revision, current, false);
        return revision;
    }

    public static void checkMetadata(JsonObject row, String path, boolean mine, long revision, boolean current,
            boolean detail) {
        require(path.equals(Values.required(row, "shared")) && Values.whole(row, "revision", 0) == revision
                && row.get("mine").getAsBoolean() == mine && row.get("parts").getAsInt() == PARTS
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

    public static String checkPage(JsonObject reply, String path, long revision, int part) {
        boolean last = part == PARTS - 1;
        require(path.equals(Values.required(reply, "shared")) && Values.whole(reply, "revision", 0) == revision
                && reply.get("partIndex").getAsInt() == part && reply.get("lastPart").getAsBoolean() == last
                && (last ? LAST_ORIGIN : BlockPos.ZERO).equals(Values.point(reply, "partAt")), "Wrong blueprint page");
        String data = Values.required(reply, "data");
        try (var input = new ByteArrayInputStream(Base64.getDecoder().decode(data))) {
            var decoded = NbtIo.readCompressed(input, NbtAccounter.create(64 * 1024));
            require(page(last, true).equals(decoded), "Wrong decoded block states, coordinates or inventory");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return data;
    }

    public static void rejected(Runnable check, String reason) {
        try {
            check.run();
        } catch (IllegalArgumentException failure) {
            require(reason.equals(failure.getMessage()), "Unexpected blueprint rejection: " + failure.getMessage());
            return;
        }
        throw new AssertionError("Blueprint operation did not reject: " + reason);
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

    private static JsonObject uploadPage(JsonObject args, boolean last, boolean current) {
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

    static final class Observer {
        private static final List<String> COMPLETED = List.of("blueprint-seen", "blueprint-verified",
                "blueprint-contents-denied", "blueprint-denied");
        private long oldRevision;
        private long revision;
        private int phase;
        private CompletableFuture<Void> pending;

        void tick() {
            if (pending != null) {
                if (!pending.isDone()) {
                    return;
                }
                pending.join();
                pending = null;
                CinemaSite.signal(COMPLETED.get(phase++));
            }
            if (phase == 0 && CinemaSite.reached("blueprint-ready")) {
                pending = catalog(false).thenCompose(found -> {
                    oldRevision = found;
                    return call(request("inspect", CINEMA, found));
                }).thenAccept(row -> checkMetadata(row, CINEMA, false, oldRevision, false, true));
            } else if (phase == 1 && CinemaSite.reached("blueprint-replaced")) {
                pending = catalog(true).thenCompose(found -> {
                    require(found > oldRevision, "Observer did not see the replacement revision");
                    revision = found;
                    return call(request("inspect", CINEMA, revision));
                }).thenAccept(row -> checkMetadata(row, CINEMA, false, revision, true, true))
                        .thenCompose(ignored -> call(request("inspect", CINEMA, oldRevision)))
                        .thenAccept(Observer::checkStale)
                        .thenCompose(ignored -> call(download(CINEMA, oldRevision, 0)))
                        .thenAccept(Observer::checkStale);
            } else if (phase == 2 && CinemaSite.reached("blueprint-restricted")
                    && Annotations.getData(CinemaSite.RESTRICTED_NOTE) instanceof TextAnnotationData) {
                pending = call(request("inspect", CINEMA, revision)).thenAccept(reply -> require(
                        "access_revoked".equals(Values.text(reply, "code", ""))
                                && Values.required(reply, "error").startsWith("Block entity contents require")
                                && !reply.has("rows") && !reply.has("data"),
                        "Remote content inspection ignored the contents denial: " + reply));
            } else if (phase == 3 && CinemaSite.reached("blueprint-revoked")
                    && I18n.get("atelier.access.revoked").equals(AtelierClient.session().externalAccessProblem())
                    && Annotations.getData(CinemaSite.RESTRICTED_NOTE) == null) {
                pending = call(request("inspect", CINEMA, revision)).thenAccept(reply -> require(
                        "access_revoked".equals(Values.text(reply, "code", ""))
                                && "rejected".equals(Values.text(reply, "submission", ""))
                                && Values.required(reply, "error").startsWith("Atelier use requires")
                                && !reply.has("rows") && !reply.has("data"),
                        "The demoted observer retained remote blueprint access: " + reply));
            }
        }

        private static CompletableFuture<Long> catalog(boolean current) {
            return call(request("list", CINEMA, 0)).thenApply(reply -> checkCatalog(reply, CINEMA, false, current));
        }

        private static CompletableFuture<JsonObject> call(JsonObject args) {
            return AtelierClient.session().link().call("blueprint_get", args);
        }

        private static void checkStale(JsonObject reply) {
            require(REVISION_CHANGED.equals(Values.text(reply, "error", "")) && !reply.has("rows")
                    && !reply.has("data"), "Remote blueprint read accepted an obsolete revision: " + reply);
        }
    }
}
