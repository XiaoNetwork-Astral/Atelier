package me.bluefunny.atelier.server;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.WeakHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.moulberry.axiom.restrictions.AxiomPermission;

import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.GameMasterBlock;
import net.minecraft.world.level.block.state.BlockState;

import me.bluefunny.atelier.Atelier;
import me.bluefunny.atelier.edit.BlockImage;
import me.bluefunny.atelier.edit.BuildPlan;
import me.bluefunny.atelier.edit.NativeBatch;
import me.bluefunny.atelier.edit.NbtBatch;
import me.bluefunny.atelier.edit.NbtPatch;
import me.bluefunny.atelier.edit.ObservedBlock;
import me.bluefunny.atelier.edit.Structures;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.server.AtelierPermission.Decision;
import me.bluefunny.atelier.survey.WorldSurvey;

public final class NbtTools {
    private static final Map<Worksite, NbtReadPages> READ_PAGES = Collections.synchronizedMap(new WeakHashMap<>());

    private NbtTools() {
    }

    private record Target(BlockPos pos, NativeBatch.Edit edit, boolean protectedContents) {
        static Target at(DraftProjection projection, BlockPos pos) {
            var edit = projection.find(pos);
            return new Target(pos, edit,
                    edit != null && edit.target().data() != null && projection.protectedContents(pos));
        }

        boolean world() {
            return edit == null || edit.target().data() == null
                    && edit.target().state().hasBlockEntity()
                    && edit.target().state().getBlock() == edit.before().image().state().getBlock();
        }
    }

    private record Image(BlockState state, CompoundTag data, String id, ObservedBlock.Version world,
            boolean design, boolean unmaterialized, boolean requiresContents) {
        JsonObject describe(BlockPos pos) {
            var result = new JsonObject();
            result.add("at", Values.point(pos));
            result.addProperty("block", BlockStateParser.serialize(state));
            result.addProperty("source", design ? "design" : "world");
            if (unmaterialized()) {
                result.addProperty("contentsSource", "not_materialized");
            } else {
                result.addProperty("contentsSource", world != null ? "world" : data != null ? "design" : "none");
                result.addProperty("hasBlockEntity", data != null);
            }
            if (id != null) {
                result.addProperty("id", id);
            }
            return result;
        }
    }

    private record Query(List<String> path, int limit, int offset, String snapshot, boolean paging) {
        static Query parse(JsonObject args) {
            var path = new ArrayList<String>();
            if (args.has("path")) {
                if (!(args.get("path") instanceof JsonArray parts) || parts.size() > 24) {
                    throw new IllegalArgumentException("Expected an NBT path of at most 24 strings");
                }
                for (var part : parts) {
                    if (!part.isJsonPrimitive() || !part.getAsJsonPrimitive().isString()
                            || part.getAsString().isEmpty() || part.getAsString().length() > 256) {
                        throw new IllegalArgumentException("Use literal nonempty strings in NBT paths");
                    }
                    path.add(part.getAsString());
                }
            }
            int limit = Values.integer(args, "limit", NbtDifferences.PAGE_FIELDS, 1, NbtDifferences.PAGE_FIELDS);
            int offset = Values.integer(args, "offset", 0, 0, Integer.MAX_VALUE);
            if (!args.has("snapshot")) {
                if (offset != 0) {
                    throw new IllegalArgumentException("Continue with both nextOffset and snapshot from the last page");
                }
                return new Query(path, limit, 0, null, args.has("limit"));
            }

            String token = Values.required(args, "snapshot");
            if (token.length() != 36 || !args.has("offset")) {
                throw new IllegalArgumentException("Use the snapshot and nextOffset from the last page");
            }
            return new Query(path, limit, offset, token, true);
        }
    }

    static JsonArray worldReadRequirements(ServerPlayer player) {
        var missing = new JsonArray();
        useRequirements(player, missing);
        requireNode(player, AtelierPermission.READ, missing);
        requireNode(player, AtelierPermission.STRUCTURE_CONTENTS, missing);
        if (!WorkOrigin.hasPermission(player, AxiomPermission.CHUNK_REQUESTBLOCKENTITY)) {
            missing.add("Axiom block entity access");
        }
        return missing;
    }

    private static void useRequirements(ServerPlayer player, JsonArray missing) {
        requireNode(player, AtelierPermission.USE, missing);
        if (!WorkOrigin.canUseAxiom(player, AxiomPermission.USE)) {
            missing.add("Axiom use must be allowed and active");
        }
    }

    private static void requireNode(ServerPlayer player, AtelierPermission permission, JsonArray missing) {
        var decision = permission.decision(player);
        if (decision != AtelierPermission.Decision.ALLOWED) {
            missing.add(decision == AtelierPermission.Decision.UNAVAILABLE
                    ? "Cannot check " + permission.node + "; ask the server administrator"
                    : permission.node);
        }
    }

    public static Decision readDecision(ServerPlayer player) {
        var read = WorldSurvey.readDecision(player);
        return read == Decision.DENIED ? read : read.and(Structures.contentsDecision(player));
    }

    public static void requireRead(ServerPlayer player) {
        requireRead(player, readDecision(player));
    }

    private static void requireRead(ServerPlayer player, Decision decision) {
        if (decision != Decision.ALLOWED) {
            AtelierServer.require(decision, decision == Decision.DENIED
                    ? "Cannot read live block entity contents: " + worldReadRequirements(player)
                    : "");
        }
    }

    private static void requireLiveRead(ServerPlayer player, Worksite site) {
        var decision = readDecision(player);
        if (decision == Decision.DENIED) {
            var pages = READ_PAGES.get(site);
            if (pages != null) {
                pages.revokeLive(player);
            }
        }
        requireRead(player, decision);
    }

    static void requireAccess(ServerPlayer player, Worksite site, ScratchSpace scratch, JsonObject args) {
        authorize(player, site, scratch, args, Values.required(args, "op"));
    }

    private static List<Target> authorize(ServerPlayer player, Worksite site, ScratchSpace scratch,
            JsonObject args, String op) {
        var use = Atelier.useDecision(player);
        if (use != Decision.ALLOWED) {
            var missing = new JsonArray();
            if (use == Decision.DENIED) {
                useRequirements(player, missing);
            }
            AtelierServer.require(use, "Cannot use Atelier: " + missing);
        }
        switch (op) {
            case "inspect" -> {
                var state = Values.state(WorkOrigin.level(player), Values.required(args, "block"));
                checkNative(player, state);
            }
            case "patch" -> {
                if (!AtelierPermission.BUILD.allowed(player)) {
                    throw new IllegalStateException("Patching the worksite requires atelier.build");
                }
                if (!WorldSurvey.canRead(player)) {
                    throw new IllegalStateException("Patching the worksite requires atelier.read");
                }
                if (!NativeBatch.canBuild(player)) {
                    throw new IllegalStateException("Patching the worksite requires Axiom build access");
                }
            }
            case "simulate" -> {
                if (args.has("at") == args.has("block")) {
                    throw new IllegalArgumentException("Choose one block or position");
                }
                scratch.requireSimulation(player);
                if (args.has("block")) {
                    checkNative(player, Values.state(WorkOrigin.level(player), Values.required(args, "block")));
                } else {
                    var targets = targets(player, site, args, false);
                    if (!targets.getFirst().world()) {
                        AtelierServer.require(WorldSurvey.readDecision(player),
                                "Simulating worksite data requires atelier.read");
                    }
                    return targets;
                }
            }
            case "read", "diff" -> {
                return targets(player, site, args, op.equals("diff"));
            }
            default -> throw new IllegalArgumentException("Unknown NBT operation");
        }
        return List.of();
    }

    static CompletableFuture<JsonObject> call(ServerPlayer player, Worksite site, ScratchSpace scratch,
            JsonObject args, long generation) {
        String op = Values.required(args, "op");
        var targets = authorize(player, site, scratch, args, op);
        var level = WorkOrigin.level(player);
        if (op.equals("inspect")) {
            var result = NbtCodec.inspect(player, Values.state(level, Values.required(args, "block")));
            result.addProperty("source", "defaults");
            result.addProperty("canEdit", scratch.canEditNbt(player));
            result.addProperty("canReadContents", worldReadRequirements(player).isEmpty());
            result.add("nbt", scratch.nbtCapabilities(player));
            return CompletableFuture.completedFuture(result);
        }
        if (op.equals("patch")) {
            return site.submit(player, args, () -> CompletableFuture.completedFuture(BuildPlan.patchExisting(args)));
        }
        boolean simulate = op.equals("simulate");
        if (simulate && args.has("block")) {
            var state = Values.state(level, Values.required(args, "block"));
            return simulate(player, scratch, args, BlockPos.ZERO, state, scratch.defaults(player, state), false);
        }

        boolean diff = op.equals("diff");
        var query = simulate ? null : Query.parse(args);
        var pages = simulate ? null : READ_PAGES.computeIfAbsent(site, ignored -> new NbtReadPages());
        var receipt = query != null && query.snapshot() != null
                ? pages.resume(query.snapshot(), query.offset(), player, SelectionAccess.current(player))
                : null;
        boolean loadedOnly = !simulate && !Values.flag(args, "load", true);
        var world = targets.stream().filter(Target::world).map(Target::pos).toList();
        CompletableFuture<WorldSurvey> surveyed;
        if (world.isEmpty() || loadedOnly) {
            surveyed = CompletableFuture.completedFuture(null);
        } else {
            if (!WorldSurvey.canRequestChunks(player) && world.stream()
                    .anyMatch(pos -> level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4) == null)) {
                throw new IllegalStateException("Load the target chunk or obtain Axiom chunk request access");
            }
            var bounds = BlockBox.of(world.getFirst(), world.getLast());
            BooleanSupplier departed = () -> player.hasDisconnected() || WorkOrigin.level(player) != level;
            surveyed = simulate
                    ? scratch.readValidationSource(player, Values.required(args, "conversation"),
                            cancelled -> WorldSurvey.readForBuild(player, bounds, () -> cancelled.getAsBoolean()
                                    || departed.getAsBoolean(), world))
                    : WorldSurvey.readForBuild(player, bounds, departed, world);
        }
        boolean pending = !surveyed.isDone();
        return surveyed.thenCompose(view -> {
            if (player.hasDisconnected() || WorkOrigin.level(player) != level) {
                throw new IllegalStateException("Player changed dimension or disconnected");
            }
            if (pending && !targets.equals(targets(player, site, args, diff))) {
                throw new IllegalStateException("Design changed during read; start again");
            }
            var first = read(player, view, targets.getFirst());
            var pos = targets.getFirst().pos();
            if (simulate) {
                checkVersion(pos, first);
                return simulate(player, scratch, args, pos, first.state(), first.data(), first.requiresContents());
            }
            var other = targets.getLast().pos();
            var second = !diff ? null : pos.equals(other) ? first : read(player, view, targets.getLast());
            return CompletableFuture.completedFuture(report(player, site, args, generation, query, pages, receipt,
                    pos, first, other, second));
        });
    }

    private static List<Target> targets(ServerPlayer player, Worksite site, JsonObject args, boolean diff) {
        var projection = site.projection(args);
        var pos = Values.point(args, "at");
        var first = Target.at(projection, pos);
        checkTargetAccess(player, site, first);
        if (!diff) {
            return List.of(first);
        }
        var other = Values.point(args, "other");
        if (pos.equals(other)) {
            return List.of(first);
        }
        var second = Target.at(projection, other);
        checkTargetAccess(player, site, second);
        return List.of(first, second);
    }

    private static void checkTargetAccess(ServerPlayer player, Worksite site, Target target) {
        var pos = target.pos();
        SelectionAccess.current(player).checkRead(pos);
        var level = WorkOrigin.level(player);
        if (!WorldSurvey.inBounds(level, pos)) {
            throw new IllegalArgumentException("Read position is outside the world: " + pos.toShortString());
        }
        if (target.edit() != null) {
            checkNative(player, target.edit().target().state());
        }
        if (target.world() || target.protectedContents()) {
            requireLiveRead(player, site);
        }
        if (target.world()) {
            var chunk = level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
            if (chunk != null) {
                checkNative(player, chunk.getBlockState(pos));
            }
        }
    }

    private static void checkNative(ServerPlayer player, BlockState state) {
        if (state.getBlock() instanceof GameMasterBlock && !WorkOrigin.canUseGameMasterBlocks(player)) {
            throw new NbtCodec.Invalid("Target requires vanilla game-master block access");
        }
    }

    private static Image read(ServerPlayer player, WorldSurvey view, Target target) {
        var pos = target.pos();
        var edit = target.edit();
        if (!target.world()) {
            var image = edit.target();
            image.requireValidEntity(pos);
            var data = image.data();
            if (data != null) {
                NbtPatch.checkReadable(data);
            }
            boolean unmaterialized = data == null && BlockImage.createEntity(pos, image.state()) != null;
            return new Image(image.state(), data, null, null, true, unmaterialized, target.protectedContents());
        }

        // A null view intentionally means no chunk request was made.
        var chunk = view == null
                ? WorkOrigin.level(player).getChunkSource()
                        .getChunkNow(pos.getX() >> 4, pos.getZ() >> 4)
                : view.chunk(pos);
        if (view == null && chunk == null) {
            throw new IllegalStateException("Target chunk is not loaded; this NBT read does not load chunks");
        }
        var version = chunk == null ? null : ObservedBlock.version(chunk, pos);
        if (version == null || !version.current(pos)) {
            throw new IllegalStateException("Chunk unavailable; survey again");
        }

        var live = chunk.getBlockState(pos);
        var state = edit == null ? live : edit.target().state();
        checkNative(player, live);
        if (live.getBlock() != state.getBlock()) {
            throw new IllegalStateException("Design's live base changed at " + pos.toShortString() + "; survey again");
        }
        try {
            var entity = BlockImage.liveEntity(chunk, pos, live);
            if (entity != null && !entity.getType().isValid(state)) {
                throw new NbtCodec.Invalid("Incompatible block entity at " + pos.toShortString());
            }
            var data = entity == null ? null : NbtCodec.saveForRead(entity, player.registryAccess());
            var id = entity == null ? null : BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(entity.getType()).toString();
            return new Image(state, data, id, version, edit != null, false, true);
        } catch (NbtCodec.Invalid | BlockImage.EntityUnavailable invalid) {
            throw invalid;
        } catch (RuntimeException | LinkageError | AssertionError | StackOverflowError failure) {
            throw new IllegalArgumentException("Could not read block entity at " + pos.toShortString()
                    + " (" + failure.getClass().getSimpleName() + ")");
        }
    }

    private static void checkVersion(BlockPos pos, Image image) {
        if (image.world() != null && !image.world().current(pos)) {
            throw new IllegalStateException("Block entity changed during read at " + pos.toShortString());
        }
    }

    private static JsonObject report(ServerPlayer player, Worksite site, JsonObject args, long generation,
            Query query, NbtReadPages pages, NbtReadPages.Receipt receipt,
            BlockPos pos, Image first, BlockPos other, Image second) {
        checkVersion(pos, first);
        if (second != null && second != first) {
            checkVersion(other, second);
        }
        var left = NbtDifferences.select(first.data(), query.path());
        var right = second == null ? null : NbtDifferences.select(second.data(), query.path());
        boolean requiresContents = first.requiresContents() || second != null && second.requiresContents();
        if (requiresContents) {
            requireLiveRead(player, site);
        }
        var cursor = receipt == null ? NbtDifferences.Cursor.START : receipt.cursor();

        var result = first.describe(pos);
        boolean unknown = first.unmaterialized() || second != null && second.unmaterialized();
        NbtDifferences.Page page = null;
        if (second != null) {
            var diff = new JsonObject();
            diff.add("at", result);
            diff.add("other", second.describe(other));
            boolean sameBlock = first.state() == second.state();
            diff.addProperty("sameBlock", sameBlock);
            if (unknown) {
                diff.addProperty("contentsUnknown", true);
                diff.add("changedPaths", new JsonArray());
                diff.addProperty("pathLimitReached", false);
            } else {
                diff.addProperty("same", (sameBlock || !query.path().isEmpty()) && Objects.equals(left, right));
                page = NbtDifferences.paths(left, right, query.path(), cursor, query.limit());
                diff.add("changedPaths", page.fields());
                diff.addProperty("pathLimitReached", page.fields().size() + page.omitted() >= query.limit());
                if (page.omitted() > 0) {
                    diff.addProperty("omittedPaths", page.omitted());
                }
            }
            result = diff;
        } else if (!query.paging() && query.path().isEmpty() && first.data() != null
                && first.data().size() <= query.limit() && first.data().sizeInBytes() <= NbtDifferences.PAGE_BYTES) {
            var snbt = first.data().toString();
            var raw = new JsonObject();
            raw.addProperty("snbt", snbt);
            if (raw.toString().getBytes(StandardCharsets.UTF_8).length <= NbtDifferences.PAGE_BYTES) {
                result.addProperty("snbt", snbt);
            }
        }
        if (second == null && !result.has("snbt")) {
            page = NbtDifferences.read(left, query.path(), cursor, query.limit());
            result.add("nbtFields", page.fields());
        }
        if (!query.path().isEmpty()) {
            result.add("path", args.get("path"));
            if (!first.unmaterialized()) {
                result.addProperty("present", left != null);
            }
            if (second != null && !second.unmaterialized()) {
                result.addProperty("otherPresent", right != null);
            }
        }

        boolean partial = unknown || query.snapshot() != null || !query.path().isEmpty()
                || page != null && (page.next() != null || page.omitted() > 0);
        result.addProperty("partial", partial);
        boolean continued = page != null && page.next() != null;
        var fingerprint = receipt != null || continued
                ? snapshot(args, generation, query, first, left, second, right)
                : null;
        boolean fullRead = second == null && !unknown && query.path().isEmpty();
        Runnable observe = !continued && fullRead && first.world() != null ? () -> {
            requireLiveRead(player, site);
            site.observeWorld(player, args, Map.of(pos, first.world()),
                    first.design() ? ObservedBlock.Fields.CONTENTS : ObservedBlock.Fields.BLOCK);
        } : null;
        var progress = pages.advance(query.snapshot(), receipt, player, SelectionAccess.current(player),
                fingerprint, page, requiresContents, observe);
        if (continued) {
            result.addProperty("nextOffset", page.next().field());
            result.addProperty("snapshot", progress.snapshot());
        }

        if (fullRead && progress.covered()) {
            result.addProperty("readComplete", true);
        } else if (second != null && !partial && (first.world() != null || second.world() != null)) {
            // Paths are not an observation of either full tag, and projected state is not live state.
            var observed = new HashMap<BlockPos, ObservedBlock.Version>(2);
            if (first.world() != null && !first.design()) {
                observed.put(pos, first.world());
            }
            if (second.world() != null && !second.design()) {
                observed.put(other, second.world());
            }
            if (!observed.isEmpty()) {
                site.observeWorld(player, args, observed, ObservedBlock.Fields.STATE);
            }
        }
        return result;
    }

    private static String snapshot(JsonObject args, long generation, Query query,
            Image first, Tag left, Image second, Tag right) {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException missing) {
            throw new IllegalStateException(missing);
        }
        hash(digest, Long.toString(generation));
        hash(digest, query.limit());
        for (var key : List.of("op", "conversation", "agent", "review", "source")) {
            hash(digest, Values.text(args, key, ""));
        }
        for (var key : List.of("at", "other")) {
            hash(digest, args.has(key) ? args.get(key).toString() : "");
        }
        hash(digest, Integer.toString(query.path().size()));
        for (var part : query.path()) {
            hash(digest, part);
        }
        hash(digest, first, left);
        if (second != null) {
            hash(digest, second, right);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static void hash(MessageDigest digest, Image image, Tag tag) {
        hash(digest, BlockStateParser.serialize(image.state()));
        hash(digest, Boolean.toString(image.design()));
        hash(digest, Boolean.toString(image.requiresContents()));
        var world = image.world();
        hash(digest, world == null ? "" : System.identityHashCode(world.chunk()) + ":" + world.revision());
        hash(digest, tag);
    }

    private static void hash(MessageDigest digest, Tag tag) {
        digest.update(tag == null ? (byte) 0 : tag.getId());
        if (tag instanceof CompoundTag compound) {
            hash(digest, compound.size());
            var keys = new ArrayList<>(compound.getAllKeys());
            keys.sort(String::compareTo);
            for (var key : keys) {
                hash(digest, key);
                hash(digest, compound.get(key));
            }
        } else if (tag instanceof ListTag list) {
            hash(digest, list.size());
            for (var item : list) {
                hash(digest, item);
            }
        } else if (tag != null) {
            hash(digest, tag.toString());
        }
    }

    private static void hash(MessageDigest digest, String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        hash(digest, bytes.length);
        digest.update(bytes);
    }

    private static void hash(MessageDigest digest, int length) {
        digest.update((byte) (length >>> 24));
        digest.update((byte) (length >>> 16));
        digest.update((byte) (length >>> 8));
        digest.update((byte) length);
    }

    private static CompletableFuture<JsonObject> simulate(ServerPlayer player, ScratchSpace scratch, JsonObject args,
            BlockPos pos, BlockState state, CompoundTag before, boolean requiresContents) {
        if (before == null) {
            throw new IllegalArgumentException("No saved block entity data here; use block to test a default template");
        }
        if (!(args.get("nbt") instanceof JsonObject nbt)) {
            throw new IllegalArgumentException("Expected nbt patch");
        }
        var patch = new NbtPatch(nbt);
        var candidate = new BlockImage(state, patch.apply(before));
        var sample = new NbtBatch.Sample(pos, candidate);
        boolean positioned = args.has("at");
        return scratch.validate(player, Values.required(args, "conversation"), List.of(sample),
                Values.integer(args, "ticks", NbtTrial.MIN_TICKS, NbtTrial.MIN_TICKS, 600), true,
                () -> requiresContents
                        ? readDecision(player)
                        : positioned ? WorldSurvey.readDecision(player) : Decision.ALLOWED,
                () -> {
                    checkNative(player, state);
                    if (positioned) {
                        SelectionAccess.current(player).checkRead(pos);
                    }
                }, null);
    }

    /** Include only changed fields. Permission is evaluated again for every page and decision. */
    static boolean canReadChanges(ServerPlayer player, BlockImage target, BlockImage actual) {
        if (Objects.equals(target.data(), actual.data())) {
            return true;
        }
        try {
            requireRead(player);
            checkContents(player, target);
            checkContents(player, actual);
        } catch (IllegalStateException | IllegalArgumentException denied) {
            return false;
        }
        return true;
    }

    private static void checkContents(ServerPlayer player, BlockImage image) {
        if (image.data() != null) {
            checkNative(player, image.state());
            NbtPatch.checkReadable(image.data());
        }
    }
}
