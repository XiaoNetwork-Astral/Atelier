package me.bluefunny.atelier.client;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;

import com.google.gson.JsonObject;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;

import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.protocol.Values;

/** One explicit user file, regardless of the number of network pages. */
final class StructureFiles {
    private StructureFiles() {
    }

    static CompletableFuture<JsonObject> exchange(Path game, ServerLink link, JsonObject args, BooleanSupplier live) {
        for (String internal : List.of("data", "partAt", "partIndex", "lastPart")) {
            if (args.has(internal)) {
                throw new IllegalArgumentException("Unknown structure option " + internal);
            }
        }

        String op = Values.required(args, "op");
        var archive = AxiomArchive.resolve(game, args, op.equals("export"));
        return switch (op) {
            case "export" -> {
                if (Files.exists(archive.file(), LinkOption.NOFOLLOW_LINKS)) {
                    throw new IllegalArgumentException("Structure already exists. Use another name.");
                }

                var export = new Export(archive, link, args, live);
                yield export.next();
            }
            case "import" -> {
                if (archive.format().equals("nbt")) {
                    args.addProperty("data", read(archive.file()));
                    yield link.call("structure_import", args);
                }

                var clipboard = archive.read();
                yield upload(link, args, live, clipboard, clipboard.parts(Values.flag(args, "air", false)), 0);
            }
            default -> throw new IllegalArgumentException("Use export or import");
        };
    }

    private static CompletableFuture<JsonObject> upload(ServerLink link, JsonObject args, BooleanSupplier live,
            StructureClipboard clipboard, ArrayDeque<StructureClipboard.Part> parts, int index) {
        if (!live.getAsBoolean()) {
            throw new IllegalStateException("Stopped while importing structure");
        }

        var request = args.deepCopy();
        clipboard.uploadNext(parts, request, index, Values.flag(args, "contents", false));
        return link.call("structure_import", request).thenCompose(reply -> {
            if (parts.isEmpty() || !Values.flag(reply, "received", false)) {
                return CompletableFuture.completedFuture(reply);
            }

            return upload(link, args, live, clipboard, parts, index + 1);
        });
    }

    private static final class Export {
        private final AxiomArchive archive;
        private final ServerLink link;
        private final JsonObject args;
        private final JsonObject report = new JsonObject();
        private final JsonObject omitted = new JsonObject();
        private final BooleanSupplier live;
        private final BlockBox bounds;
        private final boolean preview;
        private final StructureClipboard clipboard = new StructureClipboard();
        private final ArrayDeque<BlockBox> remaining = new ArrayDeque<>();

        Export(AxiomArchive archive, ServerLink link, JsonObject args, BooleanSupplier live) {
            this.archive = archive;
            this.link = link;
            this.args = args;
            this.live = live;
            bounds = Values.box(args);
            preview = Values.flag(args, "preview", false);
            long budget = Runtime.getRuntime().maxMemory() / 48;
            if (bounds.sizeX() <= 0 || bounds.sizeY() <= 0 || bounds.sizeZ() <= 0 ||
                    bounds.sizeX() > budget / bounds.sizeY() / bounds.sizeZ() ||
                    !BlockPos.of(bounds.min().asLong()).equals(bounds.min()) ||
                    !BlockPos.of(bounds.max().asLong()).equals(bounds.max())) {
                throw new IllegalArgumentException(
                        "This native clipboard exceeds available client memory or world bounds");
            }

            remaining.add(bounds);
            report.addProperty("preview", preview);
            report.addProperty("ready", true);
            report.add("bounds", Values.box(bounds));
            report.addProperty("format", archive.format());
            report.addProperty("file", archive.file().getFileName().toString());
            report.addProperty("contents", Values.flag(args, "contents", false));
            report.addProperty("entitiesOmitted", true);
            report.add("omittedBlockEntityTypes", omitted);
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
                throw new IllegalStateException("Stopped while exporting structure");
            }
            if (remaining.isEmpty()) {
                if (!preview) {
                    archive.save(clipboard);
                }

                return CompletableFuture.completedFuture(report);
            }
            while (remaining.peek().sizeX() > 16 || remaining.peek().sizeY() > 16 || remaining.peek().sizeZ() > 16) {
                split(remaining.remove());
            }

            var area = remaining.remove();
            var request = args.deepCopy();
            Values.box(area).entrySet().forEach(e -> request.add(e.getKey(), e.getValue()));
            return link.call("structure_export", request).thenCompose(reply -> {
                if (reply.has("suggestedParts") || Values.text(reply, "error", "").contains("encode structure")) {
                    if (!area.min().equals(area.max())) {
                        split(area);
                        return next();
                    }
                }

                if (reply.has("error")) {
                    return CompletableFuture.completedFuture(reply);
                }
                if (preview && !Values.flag(reply, "ready", false)) {
                    reply.remove("suggestedParts");
                    reply.remove("sliceInstructions");
                    reply.add("blockedPart", Values.box(area));
                    return CompletableFuture.completedFuture(reply);
                }

                if (!preview) {
                    clipboard.append(bounds.min(), area, Values.required(reply, "data"));
                }
                for (String key : List.of("blocks", "blockEntities", "blockEntityContentsOmitted")) {
                    if (reply.has(key)) {
                        sum(report, key, reply.get(key).getAsLong());
                    }
                }

                if (reply.has("omittedBlockEntityTypes")) {
                    reply.getAsJsonObject("omittedBlockEntityTypes").entrySet()
                            .forEach(e -> sum(omitted, e.getKey(), e.getValue().getAsLong()));
                }
                for (String key : List.of("dataVersion", "contentsPermission")) {
                    if (reply.has(key)) {
                        report.add(key, reply.get(key));
                    }
                }

                return next();
            });
        }

        private static void sum(JsonObject object, String key, long amount) {
            object.addProperty(key, amount + (object.has(key) ? object.get(key).getAsLong() : 0));
        }
    }

    private static String read(Path file) {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("No such local structure");
        }
        try (var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = input.readNBytes(AtelierPackets.MAX_STRUCTURE_BYTES + 1);
            check(bytes);
            return Base64.getEncoder().encodeToString(bytes);
        } catch (IOException e) {
            throw new IllegalStateException("Unable to read this structure", e);
        }
    }

    private static void check(byte[] bytes) {
        if (bytes.length > AtelierPackets.MAX_STRUCTURE_BYTES || bytes.length < 2
                || bytes[0] != (byte) 0x1f || bytes[1] != (byte) 0x8b) {
            throw new IllegalArgumentException("Expected a compressed .nbt structure of at most 120000 bytes");
        }
    }
}
