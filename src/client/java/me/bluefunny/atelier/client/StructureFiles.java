package me.bluefunny.atelier.client;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.BooleanSupplier;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.moulberry.axiom.downgrade.Downgrader;

import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.ListTag;

import me.bluefunny.atelier.edit.Structures;
import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.protocol.Values;

/** One explicit user file, regardless of the number of network pages. */
final class StructureFiles {
    private static final String IMPORT_TOOL = "structure_import";

    private StructureFiles() {
    }

    static JsonObject inspect(Path game, JsonObject args) {
        return AxiomArchive.resolve(game, args, false).inspect();
    }

    static CompletableFuture<JsonObject> exchange(Path game, ServerLink link, JsonObject args, BooleanSupplier live) {
        for (String internal : List.of("data", "partAt", "partIndex", "lastPart", "accessGeneration")) {
            if (args.has(internal)) {
                throw new IllegalArgumentException("Unknown structure option " + internal);
            }
        }

        String op = Values.required(args, "op");
        return switch (op) {
            case "export" -> new Export(AxiomArchive.resolve(game, args, true), link, args, live).next();
            case "import" -> startImport(game, link, args, live);
            default -> throw new IllegalArgumentException("Use export or import for structure transfers");
        };
    }

    private static CompletableFuture<JsonObject> startImport(Path game, ServerLink link, JsonObject args,
            BooleanSupplier live) {
        if (!live.getAsBoolean()) {
            return CompletableFuture.completedFuture(cancelled());
        }
        Import upload;
        try {
            AtelierPackets.checkToolOptions(IMPORT_TOOL, args);
            upload = new Import(AxiomArchive.resolve(game, args, false), link, args, live);
        } catch (IllegalArgumentException | IllegalStateException failure) {
            return CompletableFuture.completedFuture(importError("structure_failed", failure.getMessage()));
        }
        return upload.next();
    }

    private static JsonObject importError(String code, String message) {
        var result = Values.error(message);
        result.addProperty("code", code);
        return result;
    }

    private static JsonObject cancelled() {
        return importError("structure_cancelled", "Stopped before the final structure upload page was sent.");
    }

    private static final class Import {
        private final ServerLink link;
        private final JsonObject args;
        private final BooleanSupplier live;
        private final long generation;
        private final StructureClipboard clipboard;
        private final ArrayDeque<StructureClipboard.Part> parts;
        private final BlockPos origin;
        private final boolean contents;
        private final JsonObject omitted;
        private int received;

        Import(AxiomArchive archive, ServerLink link, JsonObject args, BooleanSupplier live) {
            this.link = link;
            this.args = args;
            this.live = live;
            generation = AtelierClient.session().accessGeneration();
            clipboard = archive.read();
            origin = archive.format().equals("nbt") ? BlockPos.ZERO : clipboard.region().min();
            contents = Values.flag(args, "contents", false);
            parts = clipboard.parts(Values.flag(args, "air", false));
            omitted = clipboard.validateContents(contents);
        }

        CompletableFuture<JsonObject> next() {
            var request = args.deepCopy();
            if (!live.getAsBoolean()) {
                return CompletableFuture.completedFuture(failure(cancelled(), request));
            }

            try {
                clipboard.uploadNext(parts, request, received, origin, contents, generation);
            } catch (IllegalArgumentException error) {
                return CompletableFuture.completedFuture(
                        failure(importError("structure_bad_part", error.getMessage()), request));
            } catch (ArithmeticException overflow) {
                return CompletableFuture.completedFuture(failure(importError("structure_bad_part",
                        "Structure page position is outside the integer coordinate range"), request));
            }
            if (!live.getAsBoolean()) {
                return CompletableFuture.completedFuture(failure(cancelled(), request));
            }

            boolean last = parts.isEmpty();
            return link.call(IMPORT_TOOL, request).exceptionally(error -> {
                var cause = error instanceof CompletionException && error.getCause() != null
                        ? error.getCause()
                        : error;
                if (cause instanceof IllegalArgumentException invalid) {
                    return importError("structure_failed", invalid.getMessage());
                }
                if (last) {
                    throw new CompletionException(cause);
                }
                if (!live.getAsBoolean()) {
                    return cancelled();
                }
                return importError("structure_failed",
                        "The structure page could not be confirmed. No construction was submitted.");
            }).thenCompose(reply -> {
                if (reply.has("error")) {
                    return CompletableFuture.completedFuture(failure(reply, request));
                }
                if (!last) {
                    if (!(reply.get("received") instanceof JsonPrimitive ack) || !ack.isBoolean()
                            || !ack.getAsBoolean()) {
                        return CompletableFuture.completedFuture(failure(importError("structure_failed",
                                "Missing structure page acknowledgment. No construction was submitted."), request));
                    }
                    received++;
                    return next();
                }

                String action = Values.id(request, "request").toString();
                if (!(reply.get("action") instanceof JsonPrimitive id) || !id.isString()
                        || !action.equals(id.getAsString())) {
                    var unknown = Values.error(
                            "Missing verified structure import receipt. Check action status before retrying.");
                    unknown.addProperty("submission", "unconfirmed");
                    unknown.addProperty("action", action);
                    return CompletableFuture.completedFuture(failure(unknown, request));
                }

                reply.addProperty("uploadedParts", received + 1);
                if (!omitted.isEmpty()) {
                    reply.addProperty("blockEntityContentsOmitted", clipboard.entities().size());
                    reply.add("omittedBlockEntityTypes", omitted);
                }
                return CompletableFuture.completedFuture(reply);
            });
        }

        private JsonObject failure(JsonObject reply, JsonObject request) {
            reply.addProperty("uploadedParts", received);
            reply.addProperty("nextPartIndex", received);
            if ("access_pending".equals(Values.text(reply, "code", ""))) {
                if (Values.flag(request, "lastPart", false)
                        && "unconfirmed".equals(Values.text(reply, "submission", ""))) {
                    reply.add("action", request.get("request"));
                    reply.addProperty("nextStep", "Wait for access to recover, then check the action before retrying.");
                } else {
                    reply.addProperty("nextStep",
                            "No construction was submitted. Start a new import after access recovers.");
                }
            }
            if (request.has("partAt")) {
                reply.add("partAt", request.get("partAt"));
            }
            return reply;
        }
    }

    private static final class Export {
        private static final List<String> TOTALS = List.of("blocks", "blockEntities", "blockEntityContentsOmitted",
                "unsupportedBlocks", "unsupportedBlockEntities", "blockEntityDataBytes", "compressedBytes");
        private static final List<String> TYPES = List.of("omittedBlockEntityTypes", "unsupportedBlockTypes",
                "unsupportedBlockEntityTypes");

        private final AxiomArchive archive;
        private final ServerLink link;
        private final JsonObject args;
        private final JsonObject report = new JsonObject();
        private final JsonArray blockedParts = new JsonArray();
        private final JsonObject incompatible = new JsonObject();
        private final BooleanSupplier live;
        private final BlockBox bounds;
        private final boolean preview;
        private final Downgrader downgrade;
        private final HashMap<String, Boolean> stateCompatibility = new HashMap<>();
        private final StructureClipboard clipboard;
        private final ArrayDeque<BlockBox> remaining = new ArrayDeque<>();
        private long clipboardBytes;
        private int pages;
        private int blocked;
        private int splits;
        private int missingParts;
        private JsonObject firstMissing;
        private BlockBox abortedAt;

        Export(AxiomArchive archive, ServerLink link, JsonObject args, BooleanSupplier live) {
            this.archive = archive;
            this.link = link;
            this.args = args;
            this.live = live;
            bounds = Values.box(args);
            preview = Values.flag(args, "preview", false);
            if (!StructureClipboard.packed(bounds.min()) || !StructureClipboard.packed(bounds.max())) {
                throw new IllegalArgumentException("Structure bounds are outside the representable world");
            }

            var extent = bounds.max().subtract(bounds.min());
            var size = extent.offset(1, 1, 1);
            long bytesPerSlice = 48L * size.getY() * size.getZ();
            long estimatedBytes = size.getX() > Long.MAX_VALUE / bytesPerSlice
                    ? Long.MAX_VALUE
                    : size.getX() * bytesPerSlice;
            clipboardBytes = estimatedBytes;
            boolean memoryFits = estimatedBytes <= Runtime.getRuntime().maxMemory()
                    && StructureClipboard.packed(extent);
            boolean conflict = Files.exists(archive.file(), LinkOption.NOFOLLOW_LINKS);
            String targetProblem = archive.exportProblem(size);
            if (!preview) {
                if (conflict) {
                    throw new IllegalArgumentException("Structure already exists. Use another name.");
                }
                if (targetProblem != null) {
                    throw new IllegalArgumentException(targetProblem);
                }
                if (!memoryFits) {
                    throw new IllegalArgumentException(
                            "This native clipboard exceeds available client memory or bounds");
                }
            }

            clipboard = preview ? null : new StructureClipboard();
            downgrade = targetProblem == null && archive.downgrades() ? new Downgrader(archive.target()) : null;
            remaining.add(bounds);
            report.addProperty("preview", preview);
            report.add("bounds", Values.box(bounds));
            report.addProperty("format", archive.format());
            report.addProperty("file", archive.file().getFileName().toString());
            report.addProperty("contents", Values.flag(args, "contents", false));
            report.addProperty("entitiesOmitted", true);
            report.addProperty("entityCount", "not inspected");
            report.addProperty("fileConflict", conflict);
            report.addProperty("estimatedClipboardBytes", estimatedBytes);
            report.addProperty("clientMemoryFits", memoryFits);
            report.add("blockedParts", blockedParts);
            report.add("targetIncompatibleBlockTypes", incompatible);
            if (archive.target() != null) {
                report.addProperty("targetVersion", archive.target().getVersionString());
                report.addProperty("targetDataVersion", archive.target().getMinDataVersion());
            }
            if (targetProblem != null) {
                report.addProperty("targetReason", targetProblem);
            }
        }

        private void split(BlockBox area) {
            var lo = area.min();
            var hi = area.max();
            int x = area.sizeX();
            int y = area.sizeY();
            int z = area.sizeZ();
            var step = x >= y && x >= z
                    ? new BlockPos(1, 0, 0)
                    : y >= z ? new BlockPos(0, 1, 0) : new BlockPos(0, 0, 1);
            var mid = lo.offset(step.multiply(Math.max(x, Math.max(y, z)) / 2));
            remaining.addFirst(BlockBox.of(mid, hi));
            remaining.addFirst(BlockBox.of(lo, new BlockPos(step.getX() == 0 ? hi.getX() : mid.getX() - 1,
                    step.getY() == 0 ? hi.getY() : mid.getY() - 1, step.getZ() == 0 ? hi.getZ() : mid.getZ() - 1)));
        }

        CompletableFuture<JsonObject> next() {
            if (!live.getAsBoolean()) {
                return abort(remaining.peek(), "structure_interrupted", "Stopped while exporting structure");
            }
            if (remaining.isEmpty()) {
                return finish(null);
            }
            while (remaining.peek().sizeX() > 16 || remaining.peek().sizeY() > 16 || remaining.peek().sizeZ() > 16) {
                split(remaining.remove());
            }

            var area = withinChunk();
            var request = args.deepCopy();
            request.addProperty("format", archive.format());
            Values.box(area).entrySet().forEach(e -> request.add(e.getKey(), e.getValue()));
            return link.call("structure_export", request)
                    .exceptionally(error -> Values.error("The structure page could not be confirmed."))
                    .thenCompose(reply -> {
                        if (!live.getAsBoolean()) {
                            return abort(area, "structure_interrupted", "Stopped while exporting structure");
                        }
                        if (reply.has("error") && !reply.has("ready")) {
                            return abort(area, Values.text(reply, "code", "structure_failed"),
                                    Values.required(reply, "error"));
                        }
                        if (Values.flag(args, "contents", false) && report.has("contentsPermission")
                                && Values.flag(report, "contentsPermission", false) != Values.flag(reply,
                                        "contentsPermission", false)) {
                            return abort(area, "access_changed", "Block entity contents access changed.");
                        }
                        if (reply.has("suggestedParts") && !reply.getAsJsonArray("suggestedParts").isEmpty()
                                && !area.min().equals(area.max())) {
                            splits++;
                            split(area);
                            return next();
                        }

                        collect(reply);
                        if (downgrade != null && preview && reply.has("palette")) {
                            reply.getAsJsonObject("palette").entrySet()
                                    .forEach(entry -> inspectTarget(entry.getKey(), entry.getValue().getAsLong()));
                        }
                        if (!Values.flag(reply, "ready", false)) {
                            var part = block(area,
                                    Values.text(reply, "reason", "Structure page cannot be transferred"));
                            if (reply.has("missingChunks")) {
                                part.add("missingChunks", reply.get("missingChunks"));
                                if (missingParts++ == 0) {
                                    firstMissing = part;
                                }
                            }
                            return next();
                        }

                        pages++;
                        if (!preview) {
                            try {
                                var page = StructureClipboard.readPage(Values.required(reply, "data"));
                                inspectTarget(page);
                                if (blocked == 0 && !report.has("targetReason") && incompatible.isEmpty()
                                        && Values.flag(report, "clientMemoryFits", false)) {
                                    clipboard.append(bounds.min(), area, page);
                                }
                            } catch (IllegalArgumentException failure) {
                                return abort(area, "structure_bad_part", failure.getMessage());
                            }
                        }
                        return next();
                    });
        }

        // A page never couples an unloaded column with data from a loaded one.
        private BlockBox withinChunk() {
            var area = remaining.remove();
            var lo = area.min();
            var hi = area.max();
            if (lo.getZ() >> 4 != hi.getZ() >> 4) {
                int seam = ((lo.getZ() >> 4) + 1) << 4;
                remaining.addFirst(BlockBox.of(new BlockPos(lo.getX(), lo.getY(), seam), hi));
                hi = new BlockPos(hi.getX(), hi.getY(), seam - 1);
            }
            if (lo.getX() >> 4 != hi.getX() >> 4) {
                int seam = ((lo.getX() >> 4) + 1) << 4;
                remaining.addFirst(BlockBox.of(new BlockPos(seam, lo.getY(), lo.getZ()), hi));
                hi = new BlockPos(seam - 1, hi.getY(), hi.getZ());
            }
            return hi.equals(area.max()) ? area : BlockBox.of(lo, hi);
        }

        private CompletableFuture<JsonObject> abort(BlockBox area, String code, String reason) {
            abortedAt = area;
            report.addProperty("aborted", true);
            report.addProperty("code", code);
            if (code.startsWith("access_") || code.equals("selection_required")
                    || code.equals("structure_interrupted")) {
                TOTALS.forEach(report::remove);
                TYPES.forEach(report::remove);
                report.remove("estimatedClipboardBytes");
                report.remove("targetReason");
                incompatible.asMap().clear();
                blockedParts.asList().clear();
                blocked = 0;
                missingParts = 0;
                firstMissing = null;
            }
            return finish(reason);
        }

        private void inspectTarget(CompoundTag page) {
            if (downgrade == null) {
                return;
            }

            var registry = AtelierClient.workLevel().registryAccess().lookupOrThrow(Registries.BLOCK);
            if (!(page.get("palette") instanceof ListTag palette) || !(page.get("blocks") instanceof ListTag blocks)) {
                throw new IllegalArgumentException("Missing structure palette or blocks");
            }
            var counts = new int[palette.size()];
            for (var tag : blocks) {
                int index = tag instanceof CompoundTag block && block.get("state") instanceof IntTag number
                        ? number.getAsInt()
                        : -1;
                if (index < 0 || index >= counts.length) {
                    throw new IllegalArgumentException("Invalid palette index");
                }
                counts[index]++;
            }
            for (int i = 0; i < counts.length; i++) {
                if (counts[i] > 0) {
                    if (!(palette.get(i) instanceof CompoundTag entry)) {
                        throw new IllegalArgumentException("Invalid palette entry");
                    }
                    var state = Structures.readPaletteEntry(registry, entry);
                    inspectTarget(BlockStateParser.serialize(state), counts[i]);
                }
            }
        }

        private void inspectTarget(String state, long count) {
            if (!stateCompatibility.computeIfAbsent(state, this::compatible)) {
                int properties = state.indexOf('[');
                sum(incompatible, properties < 0 ? state : state.substring(0, properties), count);
            }
        }

        private boolean compatible(String state) {
            var converted = downgrade.downgrade(state);
            return converted != null && !converted.isEmpty() && !converted.startsWith("?");
        }

        private void collect(JsonObject reply) {
            if (archive.format().equals("schematic") && !report.has("targetReason")
                    && Values.flag(args, "contents", false) && reply.has("blockEntities")
                    && reply.get("blockEntities").getAsLong() > 0) {
                report.addProperty("targetReason", "Legacy schematic cannot safely round-trip block entity contents");
            }
            if (reply.has("blockEntityDataBytes")) {
                long size = reply.get("blockEntityDataBytes").getAsLong();
                clipboardBytes += Math.min(size, Long.MAX_VALUE - clipboardBytes);
                report.addProperty("estimatedClipboardBytes", clipboardBytes);
                if (Values.flag(report, "clientMemoryFits", false)
                        && clipboardBytes > Runtime.getRuntime().maxMemory()) {
                    report.addProperty("clientMemoryFits", false);
                    report.addProperty("clientMemoryReason",
                            "Block entity data exceeds available client clipboard memory");
                }
            }
            for (String key : TOTALS) {
                if (reply.has(key)) {
                    sum(report, key, reply.get(key).getAsLong());
                }
            }
            for (String key : TYPES) {
                if (reply.has(key)) {
                    if (!report.has(key)) {
                        report.add(key, new JsonObject());
                    }
                    reply.getAsJsonObject(key).entrySet()
                            .forEach(e -> sum(report.getAsJsonObject(key), e.getKey(), e.getValue().getAsLong()));
                }
            }
            if (reply.has("dataVersion")) {
                report.add("dataVersion", reply.get("dataVersion"));
            }
            if (reply.has("contentsPermission")) {
                report.addProperty("contentsPermission", Values.flag(report, "contentsPermission", true)
                        && Values.flag(reply, "contentsPermission", false));
            }
        }

        private JsonObject block(BlockBox area, String reason) {
            var part = Values.box(area);
            part.addProperty("reason", reason);
            if (blocked++ < 8) {
                blockedParts.add(part);
            }
            return part;
        }

        private CompletableFuture<JsonObject> finish(String error) {
            report.addProperty("fileConflict", Files.exists(archive.file(), LinkOption.NOFOLLOW_LINKS));
            boolean coverageComplete = error == null && missingParts == 0 && remaining.isEmpty()
                    && (!Values.flag(args, "contents", false) || Values.flag(report, "contentsPermission", false));
            boolean transferReady = coverageComplete && blocked == 0;
            boolean targetCompatible = transferReady && !report.has("targetReason") && incompatible.isEmpty();
            boolean ready = targetCompatible && Values.flag(report, "clientMemoryFits", false)
                    && !Values.flag(report, "fileConflict", false);
            boolean saved = false;
            if (!preview && ready) {
                try {
                    report.addProperty("fileBytes", archive.save(clipboard));
                    saved = true;
                } catch (IllegalArgumentException | IllegalStateException failure) {
                    error = failure.getMessage();
                    report.addProperty("fileConflict", Files.exists(archive.file(), LinkOption.NOFOLLOW_LINKS));
                }
            }
            report.addProperty("transportReady", transferReady);
            report.addProperty("targetCompatible", targetCompatible && (preview || saved || error == null));
            report.addProperty("targetVerified", saved);
            report.addProperty("saved", saved);
            report.addProperty("ready", preview ? ready : saved);
            report.addProperty("parts", pages);
            report.addProperty("splits", splits);
            report.addProperty("blockedPartCount", blocked);
            report.addProperty("missingPartCount", missingParts);
            report.addProperty("coverageComplete", coverageComplete);
            if (abortedAt != null) {
                report.add("stoppedAt", Values.box(abortedAt));
            }
            if (firstMissing != null) {
                report.add("nextPart", firstMissing);
            } else if (abortedAt != null) {
                report.add("nextPart", Values.box(abortedAt));
            } else if (!blockedParts.isEmpty()) {
                report.add("nextPart", blockedParts.get(0));
            }
            if (error != null || !preview && !saved) {
                report.addProperty("ok", false);
                report.addProperty("error", error != null
                        ? error
                        : "Structure could not be transferred or converted without losing data");
            }
            return CompletableFuture.completedFuture(report);
        }

        private static void sum(JsonObject object, String key, long amount) {
            object.addProperty(key, amount + (object.has(key) ? object.get(key).getAsLong() : 0));
        }
    }
}
