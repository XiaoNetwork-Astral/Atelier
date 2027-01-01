package me.bluefunny.atelier.client;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.IntFunction;
import java.util.function.Supplier;

import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.core.BlockPos;

import me.bluefunny.atelier.edit.SectionCells;
import me.bluefunny.atelier.edit.Structures;
import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.protocol.BlueprintPath;
import me.bluefunny.atelier.protocol.Values;

/** Explicit file sharing never installs a clipboard or sends a local path to the server. */
final class BlueprintExchange {
    private static final String GET = "blueprint_get";
    private static final String UPLOAD = "blueprint_upload";
    private static final String IMPORT = "structure_import";
    private static final int MAX_PARTS = 2048;
    private static final int MAX_BLOCKS = 1 << 20;
    private static final int MAX_BYTES = 8 << 20;

    private final ServerLink link;
    private final BooleanSupplier live;
    private final String shared;
    private final long revision;

    private BlueprintExchange(ServerLink link, BooleanSupplier live, String shared, long revision) {
        this.link = link;
        this.live = live;
        this.shared = shared;
        this.revision = revision;
    }

    static CompletableFuture<JsonObject> exchange(Path game, ServerLink link, JsonObject args, BooleanSupplier live,
            Team team) {
        String op = Values.required(args, "op");
        boolean downloading = op.equals("download");
        try {
            for (String key : List.of("format", "data", "partAt", "partIndex", "lastPart", "accessGeneration")) {
                if (args.has(key)) {
                    throw new IllegalArgumentException("Unknown shared blueprint option " + key);
                }
            }
            String shared = BlueprintPath.check(Values.text(args, "shared", ""), false);
            long revision = Values.whole(args, "revision", 0);
            if (revision == 0 && (!op.equals("upload") || args.has("revision"))) {
                throw new IllegalArgumentException("Specify a positive blueprint revision");
            }
            var world = AtelierClient.workLevel();
            var connection = Minecraft.getInstance().getConnection();
            if (world == null || connection == null || !live.getAsBoolean()) {
                return done(failed("The shared blueprint transfer is no longer available.", downloading));
            }
            var exchange = new BlueprintExchange(link, () -> live.getAsBoolean()
                    && Minecraft.getInstance().getConnection() == connection && AtelierClient.inWorkLevel(world),
                    shared, revision);
            return switch (op) {
                case "upload" -> exchange.upload(archive(game, args, false), args, team);
                case "download" -> exchange.download(archive(game, args, true), team);
                case "import" -> exchange.importShared(args);
                default -> throw new IllegalArgumentException("Use upload, download or import for shared transfers");
            };
        } catch (IllegalArgumentException | IllegalStateException invalid) {
            return done(failed(invalid.getMessage(), downloading));
        }
    }

    private static AxiomArchive archive(Path game, JsonObject args, boolean saving) {
        String name = Values.required(args, "name");
        if (name.indexOf('.') >= 0 && !name.toLowerCase(Locale.ROOT).endsWith(".bp")) {
            throw new IllegalArgumentException("Use a local .bp file name");
        }
        var file = new JsonObject();
        file.addProperty("name", name);
        file.addProperty("format", "bp");
        return AxiomArchive.resolve(game, file, saving);
    }

    private CompletableFuture<JsonObject> upload(AxiomArchive archive, JsonObject args, Team team) {
        if (team == null) {
            return done(failed("Player approval is required to share a local blueprint.", false));
        }
        String id = Values.id(args, "request").toString();
        String conversation = Values.id(args, "conversation").toString();
        boolean include = Values.flag(args, "contents", false);
        var snapshot = archive.read();
        long count = snapshot.region().count();
        if (count <= 0 || count > MAX_BLOCKS) {
            throw new IllegalArgumentException("Shared blueprint block count is outside the transfer limit");
        }
        int blocks = (int) count;
        var origin = snapshot.region().min();
        var size = snapshot.region().max().subtract(origin).offset(1, 1, 1);
        checkSize(size, blocks);
        var omitted = snapshot.validateContents(include);
        int blockEntities = snapshot.entities().size();
        var remaining = snapshot.parts(true);
        // Keep the exact pages that the player reviews, not a path to reopen after approval.
        var pages = new ArrayList<StructureClipboard.EncodedPart>();
        int total = 0;
        while (!remaining.isEmpty()) {
            if (pages.size() + remaining.size() > MAX_PARTS) {
                throw new IllegalArgumentException("Shared blueprint exceeds the page limit");
            }
            var page = snapshot.encodeShared(remaining, origin, include);
            total += page.bytes().length;
            if (total > MAX_BYTES) {
                throw new IllegalArgumentException("Shared blueprint exceeds the 8 MiB compressed limit");
            }
            pages.add(page);
        }

        var request = reference();
        request.addProperty("request", id);
        request.addProperty("conversation", conversation);
        request.addProperty("contents", include);
        request.add("size", Values.point(size));
        String contents = I18n.get(include
                ? "atelier.blueprint.contents_upload_included"
                : "atelier.blueprint.contents_upload_omitted", blockEntities);
        String path = displayPath(archive.file());
        String prompt = revision == 0
                ? I18n.get("atelier.blueprint.confirm_upload_new", path, shared, contents)
                : I18n.get("atelier.blueprint.confirm_upload_replace", path, shared, revision, contents);
        var submission = new Submission(UPLOAD, id, pages.size(), index -> {
            var page = pages.get(index);
            request.add("partAt", Values.point(page.at()));
            request.addProperty("data", Base64.getEncoder().encodeToString(page.bytes()));
            return request;
        }, reply -> {
            var meta = metadata(reply, 0);
            if (!Values.flag(reply, "published", false) || !id.equals(Values.text(reply, "request", ""))
                    || meta.revision() <= revision || meta.parts() != pages.size() || meta.blocks() != blocks
                    || !meta.size().equals(size) || meta.contents() != (include && blockEntities != 0)) {
                throw new IllegalArgumentException("Mismatched blueprint publication receipt");
            }
            var result = describe(meta);
            result.addProperty("published", true);
            result.addProperty("request", id);
            result.addProperty("uploadedParts", pages.size());
            if (!omitted.isEmpty()) {
                result.addProperty("blockEntityContentsOmitted", blockEntities);
                result.add("omittedBlockEntityTypes", omitted);
            }
            return result;
        });
        return confirm(team, prompt, false, () -> submit(submission, 0), () -> unknown(submission, 0));
    }

    private CompletableFuture<JsonObject> download(AxiomArchive archive, Team team) {
        if (team == null) {
            return done(failed("Player approval is required to save a shared blueprint.", true));
        }
        requireNewFile(archive.file());
        return inspect(true, meta -> {
            String contents = I18n.get(meta.contents()
                    ? "atelier.blueprint.contents_download_present"
                    : "atelier.blueprint.contents_download_absent");
            String prompt = I18n.get("atelier.blueprint.confirm_download", shared, meta.revision(),
                    displayPath(archive.file()), contents);
            return confirm(team, prompt, true, () -> {
                try {
                    requireNewFile(archive.file());
                } catch (IllegalArgumentException conflict) {
                    return done(failed(conflict.getMessage(), true));
                }
                return new Download(archive, meta).next(0);
            }, BlueprintExchange::saveUnconfirmed);
        });
    }

    private static CompletableFuture<JsonObject> confirm(Team team, String prompt, boolean downloading,
            Supplier<CompletableFuture<JsonObject>> apply, Supplier<JsonObject> unconfirmed) {
        return team.confirmBlueprint(prompt, apply).thenApply(result -> {
            if (result.get("allowed") instanceof JsonPrimitive decision && decision.isBoolean()
                    && !decision.getAsBoolean()) {
                var declined = failed(downloading
                        ? "The player did not approve saving the shared blueprint. No file was saved."
                        : "The player did not approve sharing the local blueprint. No publication was submitted.",
                        downloading);
                declined.addProperty("allowed", false);
                return declined;
            }
            var success = result.get(downloading ? "saved" : "published");
            return result.has("error")
                    || success instanceof JsonPrimitive flag && flag.isBoolean() && flag.getAsBoolean()
                            ? result
                            : unconfirmed.get();
        });
    }

    private CompletableFuture<JsonObject> importShared(JsonObject args) {
        if (args.has("name")) {
            throw new IllegalArgumentException("Use only the shared path and revision to import a shared blueprint");
        }
        Values.point(args, "at");
        String id = Values.id(args, "request").toString();
        var request = args.deepCopy();
        request.addProperty("request", id);
        request.addProperty("shared", shared);
        request.addProperty("revision", revision);
        boolean include = Values.flag(request, "contents", false);
        AtelierPackets.checkToolOptions(IMPORT, request);
        return inspect(false, meta -> {
            if (meta.contents() && !include) {
                return done(failed(
                        "This shared blueprint contains container data. Explicitly enable contents to import it.",
                        false));
            }
            if (!meta.contents()) {
                request.remove("contents");
            }
            var submission = new Submission(IMPORT, id, meta.parts(), index -> request, reply -> {
                if (!id.equals(Values.text(reply, "action", ""))) {
                    throw new IllegalArgumentException("Missing verified shared blueprint action ID");
                }
                reply.remove("data");
                reply.addProperty("shared", shared);
                reply.addProperty("revision", revision);
                reply.addProperty("uploadedParts", meta.parts());
                return reply;
            });
            return submit(submission, 0);
        });
    }

    private CompletableFuture<JsonObject> inspect(boolean downloading,
            Function<Metadata, CompletableFuture<JsonObject>> use) {
        if (!live.getAsBoolean()) {
            return done(failed("The shared blueprint transfer is no longer available.", downloading));
        }
        var args = reference();
        args.addProperty("op", "inspect");
        return link.call(GET, args).handle((reply, failure) -> {
            if (failure != null || !live.getAsBoolean()) {
                return done(failed("The shared blueprint metadata could not be verified.", downloading));
            }
            if (reply.has("error")) {
                return done(rejected(reply, downloading));
            }
            try {
                return use.apply(metadata(reply, revision));
            } catch (IllegalArgumentException | IllegalStateException invalid) {
                return done(failed(invalid.getMessage(), downloading));
            }
        }).thenCompose(Function.identity());
    }

    private CompletableFuture<JsonObject> submit(Submission submission, int index) {
        if (!live.getAsBoolean()) {
            return done(notSubmitted(submission, index, "The shared blueprint transfer was interrupted."));
        }
        boolean last = index + 1 == submission.parts();
        var request = submission.page().apply(index);
        request.addProperty("partIndex", index);
        request.addProperty("lastPart", last);
        if (!live.getAsBoolean()) {
            return done(notSubmitted(submission, index, "The shared blueprint transfer was interrupted."));
        }
        return link.call(submission.tool(), request).handle((reply, failure) -> {
            var cause = failure instanceof CompletionException ? failure.getCause() : failure;
            if (cause instanceof ServerLink.UnsentRequest) {
                return done(notSubmitted(submission, index, cause.getMessage()));
            }
            if (failure != null || !live.getAsBoolean()) {
                return done(last
                        ? unknown(submission, index)
                        : notSubmitted(submission, index, "A shared blueprint page could not be confirmed."));
            }
            try {
                if (reply.has("error")) {
                    String state = Values.text(reply, "submission", "");
                    if (last && (state.equals("unknown") || state.equals("unconfirmed"))) {
                        return done(unknown(submission, index));
                    }
                    var result = rejected(reply, false);
                    result.addProperty("uploadedParts", index);
                    return done(result);
                }
                if (last) {
                    return done(submission.receipt().apply(reply));
                }
                if (Values.flag(reply, "received", false)
                        && (!submission.upload() || Values.whole(reply, "partIndex", -1) == index)) {
                    return submit(submission, index + 1);
                }
            } catch (IllegalArgumentException | IllegalStateException invalid) {
                // A malformed final reply does not prove that the write failed.
            }
            return done(last
                    ? unknown(submission, index)
                    : notSubmitted(submission, index, "Invalid shared blueprint page acknowledgment."));
        }).thenCompose(Function.identity());
    }

    private final class Download {
        private final AxiomArchive archive;
        private final Metadata meta;
        private final StructureClipboard clipboard = new StructureClipboard();
        private final StructureClipboard.SharedCells cells;
        private final JsonObject request = reference();
        private int bytes;

        private Download(AxiomArchive archive, Metadata meta) {
            this.archive = archive;
            this.meta = meta;
            cells = new StructureClipboard.SharedCells(meta.size(), meta.contents(), new SectionCells());
            request.addProperty("op", "download");
            request.addProperty("contents", meta.contents());
        }

        private CompletableFuture<JsonObject> next(int index) {
            if (!live.getAsBoolean()) {
                return done(failed("The shared blueprint download was interrupted.", true));
            }
            boolean last = index + 1 == meta.parts();
            request.addProperty("partIndex", index);
            return link.call(GET, request).handle((reply, failure) -> {
                if (failure != null || !live.getAsBoolean()) {
                    return done(failed("A shared blueprint download page could not be verified.", true));
                }
                if (reply.has("error")) {
                    return done(rejected(reply, true));
                }
                try {
                    if (!shared.equals(Values.text(reply, "shared", ""))
                            || Values.whole(reply, "revision", 0) != meta.revision()
                            || Values.whole(reply, "partIndex", -1) != index
                            || !reply.has("lastPart") || Values.flag(reply, "lastPart", false) != last) {
                        throw new IllegalArgumentException("Mismatched shared blueprint download page");
                    }
                    var at = Values.point(reply, "partAt");
                    var encoded = Values.text(reply, "data", "");
                    if (!StructureClipboard.packed(at) || encoded.isEmpty()
                            || encoded.length() > (AtelierPackets.MAX_STRUCTURE_BYTES + 2) / 3 * 4) {
                        throw new IllegalArgumentException("Invalid shared blueprint download page");
                    }
                    var data = Base64.getDecoder().decode(encoded);
                    if ((bytes += data.length) > MAX_BYTES) {
                        throw new IllegalArgumentException("Shared blueprint download exceeds the compressed limit");
                    }
                    clipboard.appendShared(at, StructureClipboard.readPage(data), cells);
                    int count = cells.positions().size();
                    if (count > meta.blocks() || !last && count == meta.blocks()) {
                        throw new IllegalArgumentException("Shared blueprint block count does not match its metadata");
                    }
                    return last ? finish() : next(index + 1);
                } catch (IllegalArgumentException | IllegalStateException invalid) {
                    return done(failed(invalid.getMessage(), true));
                }
            }).thenCompose(Function.identity());
        }

        private CompletableFuture<JsonObject> finish() {
            if (cells.positions().size() != meta.blocks() || clipboard.region().count() != meta.blocks()
                    || !clipboard.region().min().equals(BlockPos.ZERO)
                    || !clipboard.region().max().equals(meta.size().offset(-1, -1, -1))
                    || meta.contents() != !clipboard.entities().isEmpty()) {
                return done(failed("The shared blueprint download does not match its metadata.", true));
            }
            if (!live.getAsBoolean()) {
                return done(failed("The shared blueprint download was interrupted before saving.", true));
            }
            requireNewFile(archive.file());
            long saved;
            try {
                saved = archive.save(clipboard);
            } catch (IllegalStateException failure) {
                return done(saveUnconfirmed());
            }
            var result = describe(meta);
            result.addProperty("fileBytes", saved);
            result.addProperty("file", archive.file().getFileName().toString());
            result.addProperty("saved", true);
            return done(result);
        }
    }

    private JsonObject reference() {
        var request = new JsonObject();
        request.addProperty("shared", shared);
        if (revision != 0) {
            request.addProperty("revision", revision);
        }
        return request;
    }

    private Metadata metadata(JsonObject reply, long expected) {
        long actual = Values.whole(reply, "revision", 0);
        if (actual == 0 || !shared.equals(Values.text(reply, "shared", ""))
                || expected != 0 && actual != expected || !reply.has("contents")) {
            throw new IllegalArgumentException("Mismatched shared blueprint metadata");
        }
        int parts = Values.integer(reply, "parts", 0, 1, MAX_PARTS);
        int blocks = Values.integer(reply, "blocks", 0, parts, MAX_BLOCKS);
        var size = Values.point(reply, "size");
        checkSize(size, blocks);
        int version = Values.integer(reply, "dataVersion", 0, 1, Integer.MAX_VALUE);
        int currentVersion = Structures.currentVersion();
        if (version != currentVersion) {
            throw new IllegalArgumentException("Shared blueprint DataVersion " + version
                    + " does not match client DataVersion " + currentVersion);
        }
        return new Metadata(actual, parts, blocks, size, Values.flag(reply, "contents", false), version);
    }

    private JsonObject describe(Metadata meta) {
        var result = new JsonObject();
        result.addProperty("shared", shared);
        result.addProperty("revision", meta.revision());
        result.addProperty("parts", meta.parts());
        result.addProperty("blocks", meta.blocks());
        result.add("size", Values.point(meta.size()));
        result.addProperty("contents", meta.contents());
        result.addProperty("dataVersion", meta.dataVersion());
        return result;
    }

    private static void checkSize(BlockPos size, int blocks) {
        if (size.getX() <= 0 || size.getY() <= 0 || size.getZ() <= 0
                || !StructureClipboard.packed(size.offset(-1, -1, -1))
                || (long) size.getX() * size.getY() * size.getZ() < blocks) {
            throw new IllegalArgumentException("Invalid shared blueprint dimensions");
        }
    }

    private static void requireNewFile(Path file) {
        if (Files.isSymbolicLink(file.getParent()) || Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("The destination is not an unused local .bp file name");
        }
    }

    private static String displayPath(Path file) {
        var text = new StringBuilder();
        file.toAbsolutePath().toString().codePoints().forEach(code -> {
            if (Character.isISOControl(code) || Character.getType(code) == Character.FORMAT) {
                text.append(String.format("\\u{%X}", code));
            } else {
                text.appendCodePoint(code);
            }
        });
        return text.toString();
    }

    private static JsonObject rejected(JsonObject reply, boolean downloading) {
        var error = reply.get("error");
        var result = failed(error instanceof JsonPrimitive message && message.isString()
                ? message.getAsString()
                : "The server rejected the shared blueprint transfer.", downloading);
        if (reply.get("code") instanceof JsonPrimitive code && code.isString()) {
            result.add("code", code);
        }
        return result;
    }

    private static JsonObject saveUnconfirmed() {
        return Values.error("Saving the shared blueprint was not confirmed. Check the local file first.");
    }

    private static JsonObject failed(String message, boolean downloading) {
        var result = Values.error(message);
        if (downloading) {
            result.addProperty("saved", false);
        } else {
            result.addProperty("submission", "not_submitted");
        }
        return result;
    }

    private static JsonObject notSubmitted(Submission submission, int index, String message) {
        var result = failed(message + (submission.upload()
                ? " No publication was submitted."
                : " No construction was submitted."), false);
        result.addProperty("uploadedParts", index);
        return result;
    }

    private JsonObject unknown(Submission submission, int index) {
        var result = Values.error(submission.upload()
                ? "Blueprint publication is unconfirmed. Inspect the shared path in the original world before retrying."
                : "Shared blueprint import is unconfirmed. Check the action status in the original world before retrying.");
        result.addProperty("submission", "unknown");
        result.addProperty("request", submission.id());
        result.addProperty("uploadedParts", index);
        result.addProperty("shared", shared);
        if (revision != 0) {
            result.addProperty("revision", revision);
        }
        if (!submission.upload()) {
            result.addProperty("action", submission.id());
            var check = new JsonObject();
            check.addProperty("op", "status");
            check.addProperty("action", submission.id());
            result.add("check", check);
        }
        return result;
    }

    private static CompletableFuture<JsonObject> done(JsonObject value) {
        return CompletableFuture.completedFuture(value);
    }

    private record Metadata(long revision, int parts, int blocks, BlockPos size, boolean contents, int dataVersion) {
    }

    private record Submission(String tool, String id, int parts, IntFunction<JsonObject> page,
            Function<JsonObject, JsonObject> receipt) {
        private boolean upload() {
            return UPLOAD.equals(tool);
        }
    }
}
