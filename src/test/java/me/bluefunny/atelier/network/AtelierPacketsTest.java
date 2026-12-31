package me.bluefunny.atelier.network;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.UUID;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonPrimitive;

import org.junit.jupiter.api.Test;

import io.netty.buffer.Unpooled;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.RegistryAccess;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

import me.bluefunny.atelier.geometry.ShapeMask;
import me.bluefunny.atelier.network.AtelierPackets.Reply;
import me.bluefunny.atelier.network.AtelierPackets.ReplyAssembly;
import me.bluefunny.atelier.network.AtelierPackets.Request;
import me.bluefunny.atelier.network.AtelierPackets.RequestPart;
import me.bluefunny.atelier.protocol.PonderData;
import me.bluefunny.atelier.protocol.Values;

final class AtelierPacketsTest {
    private static final Identifier WORLD = Identifier.withDefaultNamespace("overworld");
    private static final String NBT = "atelier_nbt";
    private static final String BUILD = "atelier_build";
    private static final String SCRATCH = "atelier_scratch";
    private static final long ID = 41L;

    private final Object player = new Object();
    private final Object level = new Object();
    private final Object origin = new Object();

    @Test
    void onlyPonderQueriesAreSafeToRepeat() {
        var args = operation("ponder");
        assertFalse(AtelierPackets.readOnly(SCRATCH, args));
        for (var action : List.of("list", "inspect", "load", "next", "previous", "jump", "reset", "unknown")) {
            args.addProperty("action", action);
            assertEquals(action.equals("list") || action.equals("inspect"), AtelierPackets.readOnly(SCRATCH, args));
            assertFalse(AtelierPackets.receiptLookup(SCRATCH, args));
        }
    }

    @Test
    void onlyBoundedPonderFramesCanUseTheExpandedScratchTransfer() {
        var args = operation("ponder");
        args.addProperty("action", "load");
        args.addProperty("item", "create:shaft");
        args.addProperty("lease", UUID.randomUUID().toString());
        var lesson = new JsonObject();
        args.add("lesson", lesson);
        var palette = new JsonArray();
        palette.add("minecraft:stone");
        palette.add("create:shaft[axis=x]");
        lesson.add("palette", palette);
        var frames = new JsonArray();
        lesson.add("frames", frames);
        var blocks = new JsonArray();
        frames.add(blocks);
        for (int i = 0; i < 4096; i++) {
            blocks.add(PonderData.pack(new BlockPos(i >> 8, i >> 4 & 15, i & 15), i & 1));
        }
        var received = checked(assemble(fragments(ID, SCRATCH, args)));
        assertEquals(args, received);
        int last = received.getAsJsonObject("lesson").getAsJsonArray("frames").get(0).getAsJsonArray().get(4095)
                .getAsInt();
        assertEquals(new BlockPos(15, 15, 15), PonderData.position(last));
        assertEquals(1, PonderData.index(last));
        args.addProperty("action", "next");
        rejectsExcess(SCRATCH, args);
        args.addProperty("action", "load");
        args.addProperty("extra", "a".repeat(10_000));
        rejectsExcess(SCRATCH, args);
        args.remove("extra");
        for (Number conflict : List.of(last - 1, last + 1, last + .5, -1, 1L << 32)) {
            blocks.add(conflict);
            rejectsExcess(SCRATCH, args);
            blocks.remove(blocks.size() - 1);
        }
    }

    @Test
    void ponderLoadUsesTheCompleteRoutedUtf8BudgetAtLegalCellAndPaletteCounts() {
        var palette = new JsonArray();
        for (int i = 0; i < 96; i++) {
            palette.add("test:state_" + i);
        }
        var cells = new JsonArray();
        cells.add(PonderData.pack(0, 0, 0, 0));
        for (int i = 1; i < 32_768; i++) {
            cells.add(PonderData.pack(96 + (i >> 10), i >> 5 & 31, i & 31, i % palette.size()));
        }
        var load = ponderRequests(palette, cells);
        var args = load.packet();
        int spare = 384 * 1024 - args.toString().getBytes(StandardCharsets.UTF_8).length;
        for (int i = 0; spare > 0; i++) {
            String state = palette.get(i).getAsString();
            int extra = Math.min(spare, 511 - state.length());
            palette.set(i, new JsonPrimitive(state + "x".repeat(extra)));
            spare -= extra;
        }
        AtelierPackets.checkPonderLoad(load.inspected());
        var request = assemble(fragments(ID, SCRATCH, args).stream().map(AtelierPacketsTest::wire).toList());
        assertEquals(384 * 1024, request.arguments().getBytes(StandardCharsets.UTF_8).length);
        assertEquals(args, AtelierPackets.parseArguments(request));
        var expected = args.deepCopy();
        expected.remove("accessGeneration");
        assertEquals(expected, checked(request));

        palette.set(0, new JsonPrimitive(palette.get(0).getAsString() + "x"));
        PonderData.validate(args.get("lesson"));
        assertEquals(384 * 1024 + 1, args.toString().getBytes(StandardCharsets.UTF_8).length);
        assertThrows(IllegalArgumentException.class, () -> AtelierPackets.checkPonderLoad(load.inspected()));
        rejectsExcess(SCRATCH, args);
    }

    @Test
    void ponderLoadRejectsAnOverlongStateEvenInAnOtherwiseSmallLesson() {
        var palette = new JsonArray();
        String state = "test:" + "x".repeat(507);
        palette.add(state);
        var cells = new JsonArray();
        cells.add(0);
        var load = ponderRequests(palette, cells);
        var args = load.packet();
        AtelierPackets.checkPonderLoad(load.inspected());
        var accepted = assertInstanceOf(Request.class, AtelierPackets.requestPayloads(ID, WORLD, SCRATCH, args)
                .getFirst());
        assertEquals(state, checked(accepted).getAsJsonObject("lesson").getAsJsonArray("palette").get(0)
                .getAsString());

        palette.set(0, new JsonPrimitive(state + "x"));
        assertThrows(IllegalArgumentException.class, () -> AtelierPackets.checkPonderLoad(load.inspected()));
        rejectsExcess(SCRATCH, args);
    }

    private record PonderRequests(JsonObject inspected, JsonObject packet) {
    }

    private static PonderRequests ponderRequests(JsonArray palette, JsonArray cells) {
        var inspect = operation("ponder");
        inspect.addProperty("action", "inspect");
        inspect.addProperty("item", "create:shaft");
        inspect.addProperty("conversation", "00000000-0000-0000-0000-000000000002");
        inspect.addProperty("conversationTitle", "界".repeat(256));
        inspect.addProperty("operator", 17);
        inspect.addProperty("operatorName", "造".repeat(256));
        var lesson = new JsonObject();
        lesson.add("palette", palette);
        var frames = new JsonArray();
        frames.add(cells);
        lesson.add("frames", frames);
        var load = inspect.deepCopy();
        load.addProperty("action", "load");
        load.addProperty("scene", 1);
        load.addProperty("lease", "00000000-0000-0000-0000-000000000003");
        load.addProperty("step", 1);
        load.add("lesson", lesson);
        load.addProperty("accessGeneration", Long.MAX_VALUE);
        return new PonderRequests(AtelierPackets.ponderLoadRequest(inspect, lesson, 1, 1, Long.MAX_VALUE), load);
    }

    @Test
    void sharedAnnotationTicketsAreNotRecoverableAsWriteResults() {
        var args = new JsonObject();
        args.addProperty("op", "annotation");
        var config = new JsonObject();
        config.addProperty("scope", "shared");
        args.add("config", config);
        for (var mode : List.of("list", "get", "text", "move", "edit", "rotate", "erase")) {
            config.addProperty("mode", mode);
            assertEquals(mode.equals("get") || mode.equals("list"), AtelierPackets.readOnly("annotation_shared", args));
            assertFalse(AtelierPackets.receiptLookup("annotation_shared", args));
            assertFalse(AtelierPackets.readOnly("annotation_commit", args));
            assertTrue(AtelierPackets.receiptLookup("annotation_commit", args));
        }
    }

    @Test
    void entityPreviewsNeverPersistApprovalTicketsInWriteReceipts() {
        var args = new JsonObject();
        for (var op : List.of("list", "history", "delete", "copy", "move", "undo", "group", "unknown")) {
            args.addProperty("op", op);
            assertEquals(op.equals("list") || op.equals("history"), AtelierPackets.readOnly("atelier_entity", args));
            assertFalse(AtelierPackets.receiptLookup("atelier_entity", args));
            assertTrue(AtelierPackets.receiptLookup("entity_commit", args));
            assertFalse(AtelierPackets.readOnly("entity_commit", args));
        }
    }

    @Test
    void decodesChineseAcrossPacketBoundariesAndExposesOnlyTheCompleteRequest() {
        String chinese = "界".repeat(14_000);
        var args = nbt("simulate", chinese);
        int marker = args.toString().indexOf('界');
        int capacity = RequestParts.capacity(WORLD, NBT);
        if ((capacity - marker) % 3 == 0) {
            args.add("nbt", patch("x" + chinese));
        }
        var frames = fragments(ID, NBT, args);
        assertTrue(frames.size() > 1);
        assertEquals(0x80, frames.get(1).bytes()[0] & 0xc0);

        var receiver = new RequestParts();
        for (int i = 0; i < frames.size() - 1; i++) {
            assertNull(accept(receiver, wire(frames.get(i)), 0));
        }
        var request = accept(receiver, wire(frames.getLast()), 1);
        assertEquals(ID, request.id());
        assertEquals(WORLD, request.dimension());
        assertEquals(NBT, request.tool());
        assertEquals(args, checked(request));
        assertNull(accept(receiver, frames.getLast(), 2));
        assertNull(accept(receiver, frames.getFirst(), 3));
    }

    @Test
    void allowsTheFullUtf8BudgetButNotOneByteMore() {
        var args = build("界".repeat(31_000), "界".repeat(31_000), "界".repeat(31_000), "界".repeat(31_000), "");
        var last = args.getAsJsonArray("parts").get(4).getAsJsonObject();
        var fill = "x".repeat(384 * 1024 - args.toString().getBytes(StandardCharsets.UTF_8).length);
        last.add("nbt", patch(fill));
        var request = assemble(fragments(ID, BUILD, args));
        assertEquals(384 * 1024, request.arguments().getBytes(StandardCharsets.UTF_8).length);
        assertEquals(args, checked(request));

        last.add("nbt", patch(fill + "x"));
        assertThrows(IllegalArgumentException.class, () -> AtelierPackets.requestPayloads(ID, WORLD, BUILD, args));
        var tooLarge = new Request(ID, WORLD, BUILD, args.toString());
        assertThrows(IllegalArgumentException.class, () -> checked(tooLarge));
    }

    @Test
    void onlyEligiblePatchFieldsMayUseAnExpandedBudget() {
        var oversized = "x".repeat(11_000);
        var nbt = nbt("patch", oversized);
        assertEquals(nbt, checked(assemble(fragments(ID, NBT, nbt))));
        nbt.addProperty("op", "diff");
        rejectsExcess(NBT, nbt);
        nbt.addProperty("op", "patch");
        nbt.add("nbt", patch("small"));
        nbt.addProperty("source", oversized);
        rejectsExcess(NBT, nbt);

        var build = build(oversized);
        var part = build.getAsJsonArray("parts").get(0).getAsJsonObject();
        part.addProperty("block", oversized);
        rejectsExcess(BUILD, build);
        part.addProperty("block", "chest");
        build.addProperty("op", "write");
        assertEquals(build, checked(assemble(fragments(ID, SCRATCH, build))));
        build.addProperty("op", "read");
        rejectsExcess(SCRATCH, build);
        build.addProperty("op", "write");
        var patch = part.remove("nbt");
        build.add("nbt", patch);
        rejectsExcess(SCRATCH, build);
        rejectsExcess(BUILD, build);

        var padded = build(oversized);
        var forged = new Request(ID, WORLD, NBT, nbt("patch", oversized).toString().replace("{", "{ "));
        assertThrows(IllegalArgumentException.class, () -> checked(forged));
        padded.addProperty("accessGeneration", "0".repeat(11_000) + "1");
        var generationPadding = new Request(ID, WORLD, BUILD, padded.toString());
        assertThrows(IllegalArgumentException.class, () -> checked(generationPadding));
    }

    @Test
    void rejectsNoncanonicalAccessGenerationsForOrdinaryAndExpandedRequests() {
        for (String value : List.of("\"7\"", "-0", "7.0", "1e999999999", "9223372036854775808")) {
            var ordinary = new Request(ID, WORLD, BUILD, "{\"accessGeneration\":" + value + "}");
            assertThrows(IllegalArgumentException.class, () -> checked(ordinary));

            var expanded = new Request(ID, WORLD, NBT,
                    "{\"accessGeneration\":" + value + "," + nbt("patch", "x".repeat(11_000)).toString().substring(1));
            assertThrows(IllegalArgumentException.class, () -> checked(expanded));
        }
    }

    @Test
    void exemptsInsertValuesButChargesPatchPathsAndMetadata() {
        var args = nbt("simulate", "x".repeat(11_000));
        var patch = args.getAsJsonObject("nbt");
        var insert = patch.remove("set").getAsJsonArray();
        var path = insert.get(0).getAsJsonObject().getAsJsonArray("path");
        path.set(0, new JsonPrimitive("Names"));
        path.add("append");
        patch.add("insert", insert);
        assertEquals(args, checked(assemble(fragments(ID, NBT, args))));

        var longPath = new JsonArray();
        for (int i = 0; i < 24; i++) {
            longPath.add("k".repeat(256));
        }
        var remove = new JsonArray();
        for (int i = 0; i < 2; i++) {
            var row = new JsonObject();
            row.add("path", longPath);
            row.addProperty("ifPresent", true);
            remove.add(row);
        }
        patch.add("remove", remove);
        rejectsExcess(NBT, args);
    }

    @Test
    void keepsOrdinaryPlacementProjectAndStructureBudgets() {
        var args = new JsonObject();
        args.addProperty("field", "");
        args.addProperty("field", "a".repeat(10_000 - args.toString().length()));
        var direct = AtelierPackets.requestPayloads(ID, WORLD, "atelier_stamp", args);
        assertEquals(args, checked(assertInstanceOf(Request.class, direct.getFirst())));
        args.addProperty("field", args.get("field").getAsString() + "a");
        assertThrows(IllegalArgumentException.class,
                () -> AtelierPackets.requestPayloads(ID, WORLD, "atelier_stamp", args));

        args.addProperty("field", "界".repeat(args.get("field").getAsString().length() - 1));
        assertEquals(args, checked(assemble(fragments(ID, "atelier_stamp", args))));

        var build = build("short");
        var rules = new JsonObject();
        rules.addProperty("example", "");
        rules.addProperty("example", "r".repeat(65_536 - rules.toString().length()));
        build.add("placementRules", rules);
        assertEquals(build, checked(assemble(fragments(ID, BUILD, build))));
        var padded = new Request(ID, WORLD, BUILD, " " + build);
        assertThrows(IllegalArgumentException.class, () -> checked(padded));
        build.getAsJsonArray("parts").get(0).getAsJsonObject().add("nbt", patch("x".repeat(11_000)));
        assertEquals(build, checked(assemble(fragments(ID, BUILD, build))));
        rules.addProperty("example", rules.get("example").getAsString() + "r");
        rejectsExcess(BUILD, build);

        var project = new JsonObject();
        project.addProperty("projectRoots", "");
        project.addProperty("projectRoots", "x".repeat(131_072 - project.toString().length()));
        assertEquals(project, checked(assemble(fragments(ID, "atelier_project", project))));
        project.addProperty("projectRoots", project.get("projectRoots").getAsString() + "x");
        assertThrows(IllegalArgumentException.class,
                () -> AtelierPackets.requestPayloads(ID, WORLD, "atelier_project", project));

        var structure = new JsonObject();
        structure.addProperty("description", "");
        structure.addProperty("description", "r".repeat(10_000 - structure.toString().length()));
        structure.addProperty("data", "A".repeat(120_000 / 3 * 4));
        structure.addProperty("request", "5b858383-1d85-49c7-8a09-46dd41d26e65");
        structure.addProperty("partIndex", 3);
        structure.addProperty("lastPart", true);
        AtelierPackets.checkToolOptions("structure_import", structure);
        assertEquals(structure, checked(assemble(fragments(ID, "structure_import", structure))));
        structure.addProperty("data", structure.get("data").getAsString() + "A");
        rejectsExcess("structure_import", structure);
    }

    @Test
    void onlyTheLastSharedPageCanPublishAndUntrustedMetadataDoesNotUseTheDataBudget() {
        var page = new JsonObject();
        page.addProperty("data", "A".repeat(AtelierPackets.MAX_STRUCTURE_BYTES / 3 * 4));
        page.addProperty("partIndex", 1);
        page.addProperty("lastPart", false);
        assertEquals(page, checked(assemble(fragments(ID, "blueprint_upload", page))));
        assertFalse(AtelierPackets.readOnly("blueprint_upload", page));
        assertFalse(AtelierPackets.receiptLookup("blueprint_upload", page));
        page.addProperty("lastPart", true);
        assertTrue(AtelierPackets.receiptLookup("blueprint_upload", page));
        page.addProperty("shared", "x".repeat(AtelierPackets.MAX_ARGUMENTS_LENGTH));
        rejectsExcess("blueprint_upload", page);
        var query = new JsonObject();
        for (var op : List.of("list", "inspect", "download")) {
            query.addProperty("op", op);
            assertTrue(AtelierPackets.readOnly("blueprint_get", query));
        }
        query.addProperty("op", "upload");
        assertFalse(AtelierPackets.readOnly("blueprint_get", query));
    }

    @Test
    void keepsOrdinaryOptionsAvailableAfterAttachingBoundedRoutingMetadata() {
        var args = new JsonObject();
        args.addProperty("material", "");
        args.addProperty("material", "界".repeat(10_000 - args.toString().length()));
        args.addProperty("accessGeneration", Long.MAX_VALUE);
        args.addProperty("conversation", "5b858383-1d85-49c7-8a09-46dd41d26e65");
        args.addProperty("request", "013b0280-524f-483d-a080-1ccf57a1aee8");
        args.addProperty("agent", "Codex-1@5b858383-1d85-49c7-8a09-46dd41d26e65");
        var request = assemble(fragments(ID, "atelier_stamp", args));
        assertEquals(args, AtelierPackets.parseArguments(request));
        args.remove("accessGeneration");
        assertEquals(args, checked(request));

        args.addProperty("material", args.get("material").getAsString() + "界");
        rejectsExcess("atelier_stamp", args);
        args.addProperty("material", args.get("material").getAsString().substring(1));
        args.addProperty("conversation", "not a UUID");
        rejectsExcess("atelier_stamp", args);
    }

    @Test
    void transfersMultilingualPersistentSnapshotsWithoutRelaxingToolLimits() {
        var rows = new JsonObject();
        for (int i = 1; i <= 256; i++) {
            var row = new JsonObject();
            row.addProperty("name", "东侧观众席 " + i);
            row.addProperty("number", 0);
            row.addProperty("box", true);
            row.addProperty("created", String.valueOf(i));
            row.addProperty("ai", true);
            row.addProperty("adopted", false);
            row.addProperty("permission", "READ");
            row.add("from", Values.point(new BlockPos(i, 65, 4)));
            row.add("to", Values.point(new BlockPos(i, 68, 24)));
            rows.add(new UUID(0, i).toString(), row);
        }
        var args = new JsonObject();
        args.addProperty("dimension", "minecraft:overworld");
        args.add("expected", rows);
        var changed = rows.deepCopy();
        changed.remove(new UUID(0, 128).toString());
        args.add("persistent", changed);
        assertEquals(args, checked(assemble(fragments(ID, "selection_access", args))));
        rejectsExcess("atelier_mark", args);
        changed.addProperty("overflow", "x".repeat(AtelierPackets.MAX_REPLY_JSON_LENGTH));
        rejectsExcess("selection_access", args);
    }

    @Test
    void transfersLargeTemporaryOutlinesWithinTheSelectionLimit() {
        var outlines = new JsonObject();
        for (int i = 1; i <= 1024; i++) {
            var from = new BlockPos(i, 64, -4);
            outlines.add(new UUID(0, i).toString(), Values.box(BlockBox.of(from, from.above(10))));
        }
        var args = new JsonObject();
        args.addProperty("dimension", "minecraft:overworld");
        args.add("outlines", outlines);
        assertEquals(args, checked(assemble(fragments(ID, "selection_outlines", args))));
        rejectsExcess("atelier_mark", args);
        outlines.addProperty("overflow", "x".repeat(AtelierPackets.MAX_REPLY_JSON_LENGTH));
        rejectsExcess("selection_outlines", args);
    }

    @Test
    void transfersTheEntireManagementTreeButRejectsOversizedQueryAndEnvelope() {
        var rows = new JsonArray();
        for (int i = 1; i <= 2_000; i++) {
            var row = new JsonObject();
            row.addProperty("id", i);
            row.addProperty("parent", i - 1);
            row.addProperty("title", "界🙂\"\\".repeat(20));
            row.addProperty("activity", "idle");
            row.addProperty("ai", false);
            rows.add(row);
        }
        var data = new JsonObject();
        data.add("tree", rows);
        var args = new JsonObject();
        args.addProperty("op", "response");
        args.addProperty("ticket", "5b858383-1d85-49c7-8a09-46dd41d26e65");
        args.add("data", data);
        assertEquals(args, checked(assemble(fragments(ID, "management", args))));
        args.addProperty("op", "inspect");
        rejectsExcess("management", args);
        args.addProperty("op", "response");
        data.addProperty("overflow", "x".repeat(AtelierPackets.MAX_REPLY_JSON_LENGTH));
        assertThrows(IllegalArgumentException.class,
                () -> AtelierPackets.requestPayloads(ID, WORLD, "management", args));
    }

    @Test
    void replyPartsUseOrdinaryFramesAndNeverExposeAPartialReply() {
        var data = new JsonObject();
        data.addProperty("detail", "界🙂\"\\".repeat(45_000));
        String json = data.toString();
        var parts = AtelierPackets.replyPayloads(ID, json);
        assertTrue(parts.size() > 2);

        var wrongOrder = new ReplyAssembly();
        assertThrows(IllegalArgumentException.class, () -> wrongOrder.accept(parts.get(1)));
        var first = parts.getFirst();
        var unsupported = new Reply(ID, first.json().replace("\"atelierReplyPart\":1", "\"atelierReplyPart\":2"));
        assertThrows(IllegalArgumentException.class, () -> wrongOrder.accept(unsupported));
        var mixed = new ReplyAssembly();
        assertNull(mixed.accept(parts.getFirst()));
        assertThrows(IllegalArgumentException.class, () -> mixed.accept(new Reply(ID + 1, parts.get(1).json())));
        assertThrows(IllegalArgumentException.class, () -> mixed.accept(new Reply(ID, "{}")));

        var assembly = new ReplyAssembly();
        for (int i = 0; i < parts.size() - 1; i++) {
            assertNull(assembly.accept(wire(parts.get(i))));
        }
        assertEquals(json, assembly.accept(wire(parts.getLast())));
    }

    @Test
    void rejectsRoutingMetadataThatWouldBorrowThePatchTransferBudget() {
        var args = nbt("simulate", "x".repeat(11_000));
        var areas = reservedAreas(500);
        args.add("reserved", areas);
        assertEquals(args, checked(assemble(fragments(ID, NBT, args))));

        var badArea = areas.get(0).getAsJsonObject().deepCopy();
        badArea.getAsJsonArray("from").set(0, new JsonPrimitive((long) Integer.MAX_VALUE + 1));
        areas.set(0, badArea);
        rejectsExcess(NBT, args);

        args.add("reserved", reservedAreas(1_200));
        rejectsExcess(NBT, args);
    }

    @Test
    void transfersNativeMasksAsOneBuildWithoutExpandingOtherFields() {
        var random = new Random(51);
        var cells = new ArrayList<BlockPos>();
        for (int i = 0; i < 32_768; i++) {
            if (random.nextInt(5) == 0) {
                cells.add(new BlockPos(i % 32, i / 1024, i / 32 % 32));
            }
        }
        var first = new JsonObject();
        first.addProperty("shape", "native");
        first.addProperty("block", "stone");
        first.add("mask", ShapeMask.encode(cells));
        var parts = new JsonArray();
        parts.add(first);
        for (int i = 1; i < 8; i++) {
            var window = first.deepCopy();
            var mask = window.getAsJsonObject("mask");
            for (var field : List.of("from", "to")) {
                mask.add(field, Values.point(Values.point(mask, field).offset(32 * i, 0, 0)));
            }
            parts.add(window);
        }
        var args = new JsonObject();
        args.add("parts", parts);
        var frames = fragments(ID, BUILD, args).stream().map(AtelierPacketsTest::wire).toList();
        assertTrue(frames.size() > 1);
        assertEquals(args, checked(assemble(frames)));

        var expired = started(frames.getFirst());
        assertNull(accept(expired, frames.get(1), AtelierPackets.REPLY_TIMEOUT_NANOS));

        args.addProperty("only", "x".repeat(10_000));
        rejectsExcess(BUILD, args);
        args.remove("only");
        rejectsExcess(SCRATCH, args);
        parts.forEach(part -> part.getAsJsonObject().addProperty("shape", "box"));
        rejectsExcess(BUILD, args);
        parts.forEach(part -> part.getAsJsonObject().addProperty("shape", "native"));
        first.getAsJsonObject("mask").addProperty("data", "A".repeat(23 * 1024));
        rejectsExcess(BUILD, args);
    }

    @Test
    void transfersDenseModellingGridWithoutChangingCanvasOptionsBudget() {
        var sections = new JsonArray();
        for (int row = 0; row < 16; row++) {
            var section = new JsonArray();
            for (int col = 0; col < 32; col++) {
                section.add(Values.point(new BlockPos(29_000_000 + col, 60 + row, -29_000_000)));
            }
            sections.add(section);
        }
        var args = new JsonObject();
        args.addProperty("op", "modelling");
        args.add("from", Values.point(new BlockPos(29_000_000, 60, -29_000_000)));
        args.add("to", Values.point(new BlockPos(29_000_031, 75, -29_000_000)));
        var config = new JsonObject();
        config.add("sections", sections);
        config.addProperty("block", "stone");
        args.add("config", config);
        assertEquals(args, checked(assemble(fragments(ID, "axiom_scene", args))));

        args.addProperty("canvas", "00000000-0000-0000-0000-000000000001");
        args.addProperty("partIndex", 1);
        rejectsExcess("axiom_scene", args);
        args.remove("canvas");
        args.remove("partIndex");

        args.addProperty("op", "text");
        rejectsExcess("axiom_scene", args);
        args.addProperty("op", "modelling");
        config.addProperty("block", "x".repeat(10_000));
        rejectsExcess("axiom_scene", args);
        config.addProperty("block", "stone");
        sections.add(sections.get(0).deepCopy());
        rejectsExcess("axiom_scene", args);

        sections.remove(sections.size() - 1);
        args.add("reserved", reservedAreas(500));
        assertEquals(args, checked(assemble(fragments(ID, "axiom_scene", args))));
        config.addProperty("block", "界".repeat(9_000));
        rejectsExcess("axiom_scene", args);
    }

    @Test
    void discardsMalformedOrMisdirectedGroupsWithoutCompletingThem() {
        var frames = fragments(ID, NBT, nbt("patch", "界".repeat(25_000)));
        var first = frames.getFirst();
        var second = frames.get(1);
        var last = frames.getLast();
        var shuffled = new RequestParts();
        assertThrows(IllegalArgumentException.class, () -> accept(shuffled, second, 0));
        assertNull(accept(shuffled, first, 1));
        assertNull(accept(shuffled, last, 2));

        var wrongSize = started(first);
        var totalMismatch = new RequestPart(second.id(), WORLD, NBT, second.total() + 1,
                second.offset(), second.bytes());
        assertThrows(IllegalArgumentException.class, () -> accept(wrongSize, totalMismatch, 1));
        assertNull(accept(wrongSize, last, 2));

        var wrongTool = started(first);
        var toolMismatch = new RequestPart(second.id(), WORLD, SCRATCH, second.total(),
                second.offset(), second.bytes());
        assertThrows(IllegalArgumentException.class, () -> accept(wrongTool, toolMismatch, 1));
        assertNull(accept(wrongTool, last, 2));

        var wrongPlayer = started(first);
        assertThrows(IllegalArgumentException.class,
                () -> wrongPlayer.accept(second, new Object(), level, origin, WORLD, 1));
        assertNull(accept(wrongPlayer, last, 2));

        var changedWorld = started(first);
        assertThrows(IllegalArgumentException.class,
                () -> changedWorld.accept(second, player, new Object(), origin, WORLD, 1));
        assertNull(accept(changedWorld, last, 2));

        var changedOrigin = started(first);
        assertThrows(IllegalArgumentException.class,
                () -> changedOrigin.accept(second, player, level, new Object(), WORLD, 1));
        assertNull(accept(changedOrigin, last, 2));

        var idZero = new RequestPart(0, WORLD, NBT, first.total(), 0, first.bytes());
        assertThrows(IllegalArgumentException.class, () -> accept(new RequestParts(), idZero, 0));
        var impossible = new RequestPart(ID, WORLD, NBT, Integer.MAX_VALUE, 0, first.bytes());
        assertThrows(IllegalArgumentException.class, () -> accept(new RequestParts(), impossible, 0));
    }

    @Test
    void cannotResumeAnExpiredStoppedOrSupersededRequest() {
        var args = nbt("patch", "界".repeat(14_000));
        var frames = fragments(ID, NBT, args);
        var first = frames.getFirst();
        var last = frames.getLast();
        long timeout = AtelierPackets.REPLY_TIMEOUT_NANOS;

        var expired = started(first);
        expired.expire(timeout);
        assertNull(accept(expired, last, timeout));
        assertNull(accept(expired, first, timeout + 1));

        var stopped = started(first);
        stopped.discard();
        assertNull(accept(stopped, last, 1));
        assertNull(accept(stopped, first, 2));

        var replaced = started(first);
        replaced.nextRequest(ID + 1);
        assertNull(accept(replaced, last, 1));
        assertNull(accept(replaced, first, 2));
        var replacement = fragments(ID + 2, NBT, args);
        assertNull(accept(replaced, replacement.getFirst(), 3));
        assertNull(accept(replaced, last, 4));
        assertEquals(args, checked(accept(replaced, replacement.getLast(), 5)));

        var otherConnection = new RequestParts();
        assertThrows(IllegalArgumentException.class, () -> accept(otherConnection, last, 1));
    }

    @Test
    void laterPartsDoNotResetTheAssemblyDeadline() {
        var frames = fragments(ID, NBT, nbt("patch", "界".repeat(20_000)));
        long timeout = AtelierPackets.REPLY_TIMEOUT_NANOS;
        var receiver = started(frames.getFirst());
        for (int i = 1; i < frames.size() - 1; i++) {
            assertNull(accept(receiver, frames.get(i), timeout - 1));
        }
        assertNull(accept(receiver, frames.getLast(), timeout));
    }

    @Test
    void rejectsIncompleteUtf8AndTrailingJsonContent() {
        var args = nbt("patch", "界".repeat(14_000));
        var fragments = fragments(ID, NBT, args);
        var last = fragments.getLast();
        var corrupt = last.bytes().clone();
        corrupt[corrupt.length - 1] = (byte) 0xc2;
        var invalidUtf8 = new RequestPart(last.id(), last.dimension(), last.tool(), last.total(),
                last.offset(), corrupt);
        var receiver = started(fragments.getFirst());
        assertThrows(IllegalArgumentException.class, () -> accept(receiver, invalidUtf8, 1));
        assertNull(accept(receiver, last, 2));

        var invalid = new Request(ID, WORLD, NBT, args + " false");
        var malformed = RequestParts.split(invalid).stream().map(RequestPart.class::cast).toList();
        assertThrows(JsonParseException.class, () -> checked(assemble(malformed)));
    }

    @Test
    void rejectsDeepArgumentsEvenWhenTheyAreSyntacticallyValid() {
        var nested = "{\"extra\":" + "[".repeat(1_000) + "0" + "]".repeat(1_000) + "}";
        assertThrows(IllegalArgumentException.class, () -> checked(new Request(ID, WORLD, NBT, nested)));

        String text = "[".repeat(1_000) + "\"\\" + "]".repeat(1_000);
        var patch = nbt("patch", text);
        assertEquals(patch, checked(new Request(ID, WORLD, NBT, patch.toString())));
    }

    @Test
    void boundedRepairPagesTransportASelectionLargerThanOneControlRequest() {
        var finalRequest = new JsonObject();
        var all = new JsonArray();
        finalRequest.add("positions", all);
        for (int offset = 0; offset < 1024; offset += 128) {
            var batch = new JsonObject();
            var points = new JsonArray();
            for (int x = offset; x < offset + 128; x++) {
                var point = Values.point(new BlockPos(1000 + x, 64, -2000));
                points.add(point);
                all.add(point);
            }
            batch.add("positions", points);
            batch.addProperty("offset", offset);
            batch.addProperty("selection", "3722cb49-3707-4b50-bc9a-4168d32726d2");
            var packets = AtelierPackets.requestPayloads(ID, WORLD, "repair_select", batch);
            assertEquals(batch, checked(assertInstanceOf(Request.class, packets.getFirst())));
            points.add(Values.point(BlockPos.ZERO));
            assertThrows(IllegalArgumentException.class,
                    () -> checked(new Request(ID, WORLD, "repair_select", batch.toString())));
        }
        assertThrows(IllegalArgumentException.class,
                () -> AtelierPackets.requestPayloads(ID, WORLD, "repair_replan", finalRequest));
        finalRequest.remove("positions");
        finalRequest.addProperty("selection", "3722cb49-3707-4b50-bc9a-4168d32726d2");
        finalRequest.addProperty("count", 1024);
        var commit = AtelierPackets.requestPayloads(ID, WORLD, "repair_replan", finalRequest);
        assertEquals(finalRequest, checked(assertInstanceOf(Request.class, commit.getFirst())));
    }

    @Test
    void treatsTrialsExportsUploadsAndActiveSurveysAsSideEffects() {
        assertFalse(AtelierPackets.readOnly(NBT, nbt("simulate", "")));
        assertTrue(AtelierPackets.readOnly(NBT, nbt("diff", "")));
        assertFalse(AtelierPackets.readOnly("axiom_buffer", new JsonObject()));
        assertFalse(AtelierPackets.readOnly("axiom_scene", new JsonObject()));
        assertFalse(AtelierPackets.readOnly("structure_export", new JsonObject()));
        var masks = new JsonObject();
        assertTrue(AtelierPackets.readOnly("selection_masks", masks));
        masks.addProperty("restore", true);
        assertFalse(AtelierPackets.readOnly("selection_masks", masks));
        var survey = new JsonObject();
        assertFalse(AtelierPackets.readOnly("atelier_survey", survey));
        survey.addProperty("load", false);
        assertTrue(AtelierPackets.readOnly("atelier_survey", survey));
    }

    @Test
    void recoversOnlyOperationsWithAReceiptAndDoesNotTreatControlsAsQueries() {
        for (String op : List.of("players", "get", "list", "inspect")) {
            var args = operation(op);
            assertTrue(AtelierPackets.readOnly("management", args));
            assertFalse(AtelierPackets.receiptLookup("management", args));
        }
        for (String op : List.of("visit", "remove", "rename", "permission", "save", "response", "future")) {
            var args = operation(op);
            assertFalse(AtelierPackets.readOnly("management", args));
            assertFalse(AtelierPackets.receiptLookup("management", args));
        }

        for (String op : List.of("get", "list", "conversationDrafts", "renewReview")) {
            assertTrue(AtelierPackets.readOnly("scratch_settings", operation(op)));
        }
        assertTrue(AtelierPackets.visit(operation("visitDraft")));
        assertTrue(AtelierPackets.visit(operation("back")));
        assertFalse(AtelierPackets.visit(operation("visit")));
        for (String op : List.of("save", "freeze", "resume", "destroy", "visitDraft", "back", "cancelValidation",
                "renewApprove", "releaseDrafts")) {
            var args = operation(op);
            assertFalse(AtelierPackets.readOnly("scratch_settings", args));
            assertFalse(AtelierPackets.receiptLookup("scratch_settings", args));
        }

        assertTrue(AtelierPackets.receiptLookup("atelier_action", operation("stop")));
        assertFalse(AtelierPackets.readOnly("atelier_action", operation("stop")));
        assertFalse(AtelierPackets.receiptLookup("atelier_action", operation("status")));
        assertFalse(AtelierPackets.receiptLookup("axiom_buffer", new JsonObject()));
        assertTrue(AtelierPackets.receiptLookup(SCRATCH, operation("export")));
        assertFalse(AtelierPackets.receiptLookup(SCRATCH, operation("allocate")));
        var preview = operation("export");
        preview.addProperty("preview", true);
        assertFalse(AtelierPackets.readOnly("structure_export", preview));
        preview.addProperty("load", false);
        assertTrue(AtelierPackets.readOnly("structure_export", preview));
        preview.addProperty("preview", false);
        assertFalse(AtelierPackets.readOnly("structure_export", preview));
        var page = new JsonObject();
        page.addProperty("partIndex", 3);
        page.addProperty("lastPart", false);
        assertFalse(AtelierPackets.receiptLookup("structure_import", page));
        page.addProperty("lastPart", true);
        assertTrue(AtelierPackets.receiptLookup("structure_import", page));
        assertTrue(AtelierPackets.receiptLookup("structure_import", new JsonObject()));
    }

    private static JsonObject operation(String op) {
        var args = new JsonObject();
        args.addProperty("op", op);
        return args;
    }

    private static JsonArray reservedAreas(int count) {
        var bounds = new JsonObject();
        bounds.add("from", Values.point(BlockPos.ZERO));
        bounds.add("to", Values.point(BlockPos.ZERO));
        var areas = new JsonArray(count);
        for (int i = 0; i < count; i++) {
            areas.add(bounds);
        }
        return areas;
    }

    private static JsonObject patch(String value) {
        var path = new JsonArray();
        path.add("CustomName");
        var set = new JsonObject();
        set.add("path", path);
        set.addProperty("value", "\"" + value + "\"");
        var changes = new JsonArray();
        changes.add(set);
        var patch = new JsonObject();
        patch.add("set", changes);
        return patch;
    }

    private static JsonObject nbt(String op, String value) {
        var args = new JsonObject();
        args.addProperty("op", op);
        args.add("nbt", patch(value));
        return args;
    }

    private static JsonObject build(String... values) {
        var parts = new JsonArray();
        for (var value : values) {
            var part = new JsonObject();
            part.addProperty("block", "chest");
            part.add("nbt", patch(value));
            parts.add(part);
        }
        var args = new JsonObject();
        args.add("parts", parts);
        return args;
    }

    private static void rejectsExcess(String tool, JsonObject args) {
        assertThrows(IllegalArgumentException.class, () -> AtelierPackets.requestPayloads(ID, WORLD, tool, args));
        assertThrows(IllegalArgumentException.class, () -> checked(new Request(ID, WORLD, tool, args.toString())));
    }

    private static List<RequestPart> fragments(long id, String tool, JsonObject args) {
        List<CustomPacketPayload> payloads = AtelierPackets.requestPayloads(id, WORLD, tool, args);
        return payloads.stream().map(part -> assertInstanceOf(RequestPart.class, part)).toList();
    }

    private static RequestPart wire(RequestPart part) {
        var buffer = new RegistryFriendlyByteBuf(Unpooled.buffer(), RegistryAccess.EMPTY);
        try {
            AtelierPackets.REQUEST_PART_CODEC.encode(buffer, part);
            assertTrue(buffer.readableBytes() <= 24 * 1024);
            return AtelierPackets.REQUEST_PART_CODEC.decode(buffer);
        } finally {
            buffer.release();
        }
    }

    private static Reply wire(Reply reply) {
        var buffer = new RegistryFriendlyByteBuf(Unpooled.buffer(), RegistryAccess.EMPTY);
        try {
            AtelierPackets.REPLY_CODEC.encode(buffer, reply);
            assertTrue(buffer.readableBytes() <= 1_048_576);
            var decoded = AtelierPackets.REPLY_CODEC.decode(buffer);
            assertEquals(ID, decoded.id());
            return decoded;
        } finally {
            buffer.release();
        }
    }

    private static JsonObject checked(Request request) {
        var args = AtelierPackets.parseArguments(request);
        args.remove("accessGeneration");
        AtelierPackets.checkArguments(request, args);
        return args;
    }

    private RequestParts started(RequestPart first) {
        var receiver = new RequestParts();
        assertNull(accept(receiver, first, 0));
        return receiver;
    }

    private Request accept(RequestParts receiver, RequestPart part, long now) {
        return receiver.accept(part, player, level, origin, WORLD, now);
    }

    private Request assemble(List<RequestPart> frames) {
        var receiver = new RequestParts();
        for (int i = 0; i < frames.size() - 1; i++) {
            assertNull(accept(receiver, frames.get(i), i));
        }
        return accept(receiver, frames.getLast(), frames.size() - 1);
    }
}
