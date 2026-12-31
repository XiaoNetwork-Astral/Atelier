package me.bluefunny.atelier.server;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Supplier;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import org.slf4j.LoggerFactory;

import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BedPart;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;

import me.bluefunny.atelier.edit.HistoryStorage;
import me.bluefunny.atelier.edit.NativeBatch;
import me.bluefunny.atelier.edit.ObservedBlock;
import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.protocol.Values;

/** One approval may span actions and sections, but never players or conversations. */
public final class LinkProbe {
    private enum Path {
        ONLINE,
        RETAINED,
        MISSING
    }

    private enum Stage {
        BUILD,
        UNDO,
        REDO,
        REWIND
    }

    private record Target(BlockPos pos, String spec, BlockState state) {
    }

    private record Fixture(List<Target> targets, List<BlockPos> supports) {
        static Fixture near(ServerPlayer player) {
            int x = (player.getBlockX() & ~15) + 15;
            int z = (player.getBlockZ() & ~15) + 9;
            var bed = new BlockPos(x, 134, z);
            var door = new BlockPos(x, 143, z + 2);
            var bedState = Blocks.RED_BED.defaultBlockState().setValue(BedBlock.FACING, Direction.EAST);
            var doorState = Blocks.OAK_DOOR.defaultBlockState().setValue(DoorBlock.FACING, Direction.NORTH);
            var head = bed.east();
            var upper = door.above();
            var separate = head.south(2);
            require((bed.getX() >> 4) != (head.getX() >> 4)
                    && SectionPos.asLong(door) != SectionPos.asLong(upper), "Fixture does not cross boundaries");
            return new Fixture(List.of(
                    new Target(bed, "red_bed[facing=east,part=foot]", bedState.setValue(BedBlock.PART, BedPart.FOOT)),
                    new Target(door, "oak_door[facing=north,half=lower]",
                            doorState.setValue(DoorBlock.HALF, DoubleBlockHalf.LOWER)),
                    new Target(head, "red_bed[facing=east,part=head]", bedState.setValue(BedBlock.PART, BedPart.HEAD)),
                    new Target(upper, "oak_door[facing=north,half=upper]",
                            doorState.setValue(DoorBlock.HALF, DoubleBlockHalf.UPPER)),
                    new Target(separate, "gold_block", Blocks.GOLD_BLOCK.defaultBlockState())),
                    List.of(bed.below(), head.below(), door.below()));
        }

        List<Target> left() {
            return targets.subList(0, 2);
        }

        List<Target> right() {
            return targets.subList(2, targets.size());
        }

        List<Target> linked() {
            return targets.subList(0, targets.size() - 1);
        }

        boolean loaded(ServerLevel level) {
            var cache = level.getChunkSource();
            return targets.stream().map(Target::pos)
                    .allMatch(p -> cache.getChunkNow(p.getX() >> 4, p.getZ() >> 4) != null);
        }

        void empty(ServerLevel level) {
            for (var target : targets) {
                require(level.isEmptyBlock(target.pos()), "Expected air at " + target.pos());
            }
        }

        void verifyPlaced(ServerLevel level) {
            for (var target : targets) {
                var actual = level.getBlockState(target.pos());
                require(actual == target.state(), "At " + target.pos() + ": expected " + target.state() + ", got "
                        + actual);
            }
        }

        void support(ServerLevel level) {
            for (var pos : supports) {
                require(level.setBlock(pos, Blocks.STONE.defaultBlockState(), Block.UPDATE_CLIENTS),
                        "Could not place link support at " + pos);
            }
        }

        void clear(ServerLevel level) {
            int flags = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE;
            for (var target : targets) {
                level.setBlock(target.pos(), Blocks.AIR.defaultBlockState(), flags);
            }
            for (var pos : supports) {
                level.setBlock(pos, Blocks.AIR.defaultBlockState(), flags);
            }
        }

        List<ObservedBlock> observations(ServerLevel level) {
            return targets.stream().map(Target::pos).map(p -> ObservedBlock.read(level.getChunkAt(p), p)).toList();
        }
    }

    private final HistoryStorage storage = new HistoryStorage();
    private Fixture fixture;
    private Worksite site;
    private ProjectBook book;
    private boolean previousRetention;
    private boolean prepared;
    private boolean done;
    private int ticks;
    private Path path = Path.ONLINE;
    private Stage stage = Stage.BUILD;
    private JsonObject point;
    private UUID conversation;
    private String left;
    private String right;
    private String inverse;
    private List<ObservedBlock> unbuilt;
    private List<ObservedBlock> built;

    public boolean step(ServerLevel level, ServerPlayer player) {
        if (done) {
            return true;
        }
        try {
            require(++ticks <= 160, "Timed out on linked action: " + path + " at " + stage);
            if (site == null) {
                require(NativeBatch.canBuild(player), "Expected active Axiom construction permission");
                if (fixture == null) {
                    fixture = Fixture.near(player);
                }
                if (!fixture.loaded(level)) {
                    return false;
                }
                fixture.empty(level);
                for (var pos : fixture.supports()) {
                    require(level.isEmptyBlock(pos), "Link support cell is occupied: " + pos);
                }
                prepared = true;
                fixture.support(level);
                book = ProjectBook.get(level, player.getUUID());
                previousRetention = book.undo().enabled();
                fresh(player, false);
                verifyConversationScope(level, player);
                start(level, player);
                return false;
            }

            site.tick();
            if (site.active()) {
                return false;
            }
            switch (stage) {
                case BUILD -> {
                    afterBuild(level, player);
                    if (path != Path.MISSING) {
                        return false;
                    }
                }
                case UNDO -> {
                    verifyInverse(level, player, false);
                    queueInverse(level, player, true);
                    return false;
                }
                case REDO -> {
                    verifyInverse(level, player, true);
                    queueRewind(level, player);
                    return false;
                }
                case REWIND -> {
                    var receipt = expectComplete(site, player, conversation, Values.required(point, "request"),
                            fixture.targets());
                    require(receipt.get("remaining").getAsInt() == 0 && !receipt.has("conflict"),
                            "Finished rewind reported outstanding work: " + receipt);
                    fixture.empty(level);
                    for (var pos : fixture.supports()) {
                        require(level.getBlockState(pos).is(Blocks.STONE),
                                "Rewind touched a fixture support at " + pos);
                    }
                    if (path == Path.ONLINE) {
                        fresh(player, true);
                        unavailable(site, player, point);
                        entry(left, ProjectUndo.EntryState.MISSING);
                        entry(right, ProjectUndo.EntryState.MISSING);
                        entry(Values.required(point, "request"), ProjectUndo.EntryState.MISSING);
                        path = Path.RETAINED;
                    } else {
                        path = Path.MISSING;
                    }
                    start(level, player);
                    return false;
                }
            }
            finish(level);
        } catch (RuntimeException | AssertionError failure) {
            try {
                finish(level);
            } catch (RuntimeException | AssertionError cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw new AssertionError("Linked action probe failed on " + path + " at " + stage, failure);
        }
        done = true;
        LoggerFactory.getLogger(LinkProbe.class).info("Linked door and bed: live, retained and missing rewind passed");
        return true;
    }

    private void fresh(ServerPlayer player, boolean retain) {
        if (site != null) {
            site.clearClaims();
        }
        var peers = new HashMap<UUID, Worksite>();
        site = new Worksite(player, peers, storage);
        peers.put(player.getUUID(), site);
        site.retainHistory(retain);
    }

    private void finish(ServerLevel level) {
        try {
            if (site != null) {
                try {
                    site.stop("End linked rewind probe");
                } finally {
                    site.clearClaims();
                    site.retainHistory(previousRetention);
                }
            }
            storage.close();
        } finally {
            if (prepared) {
                fixture.clear(level);
                prepared = false;
            }
        }
    }

    private void start(ServerLevel level, ServerPlayer player) {
        stage = Stage.BUILD;
        fixture.empty(level);
        if (path == Path.ONLINE) {
            unbuilt = fixture.observations(level);
        }
        conversation = UUID.randomUUID();
        var version = UUID.randomUUID();
        site.retainHistory(path != Path.ONLINE);
        claim(site, player, conversation, fixture.targets());
        point = marker(conversation);
        var marked = site.markRewind(player, point);
        require(Values.flag(marked, "available", false)
                && Values.flag(marked, "persistent", false) == (path != Path.ONLINE), "Wrong marker: " + marked);

        // A retained point must fail closed when one real action was accepted while logging was off.
        site.retainHistory(path == Path.RETAINED);
        left = draft(site, player, conversation, version, "Lead", fixture.left());
        site.retainHistory(path != Path.ONLINE);
        right = draft(site, player, conversation, version, "Worker", fixture.right());
        var review = review(conversation, version, Set.of(left, right));
        var presented = settle(site, site.prepareDesign(player, "design_present", review));
        require(Values.flag(presented, "presented", false), "Linked review not presented: " + presented);
        var approved = settle(site, site.prepareDesign(player, "design_approve", review));
        require(Values.flag(approved, "started", false), "Linked approval not started: " + approved);
        fixture.empty(level);
    }

    private void afterBuild(ServerLevel level, ServerPlayer player) {
        expectComplete(site, player, conversation, left, fixture.left());
        expectComplete(site, player, conversation, right, fixture.right());
        fixture.verifyPlaced(level);
        if (path == Path.ONLINE) {
            var other = point.deepCopy();
            other.addProperty("conversation", UUID.randomUUID().toString());
            built = fixture.observations(level);
            unavailable(site, player, other);
            require(built.equals(fixture.observations(level)), "Another conversation changed the fixture");
            queueInverse(level, player, false);
            return;
        }

        var before = fixture.observations(level);
        entry(left, path == Path.MISSING ? ProjectUndo.EntryState.MISSING : ProjectUndo.EntryState.AVAILABLE);
        entry(right, ProjectUndo.EntryState.AVAILABLE);
        fresh(player, false);
        unavailable(site, player, point);
        site.retainHistory(true);
        String leftState = path == Path.MISSING ? "receiptOnly" : "onDemand";
        archived(site, player, conversation, left, leftState);
        archived(site, player, conversation, right, "onDemand");
        if (path == Path.MISSING) {
            unavailable(site, player, point);
            require(!book.contains(Values.id(point, "request")), "Missing journal registered a partial rewind");
        }
        require(before.equals(fixture.observations(level)), "Unavailable archive rewind changed the fixture");
        if (path != Path.MISSING) {
            queueRewind(level, player);
        }
    }

    private void queueInverse(ServerLevel level, ServerPlayer player, boolean redo) {
        stage = redo ? Stage.REDO : Stage.UNDO;
        inverse = UUID.randomUUID().toString();
        var args = conversation(conversation);
        args.addProperty("op", redo ? "redo" : "undo");
        args.addProperty("action", left);
        args.addProperty("agent", "Lead@" + conversation);
        args.addProperty("request", inverse);
        var before = fixture.observations(level);
        var receipt = settle(site, site.actionRequest(player, args));
        require(inverse.equals(Values.required(receipt, "action")) && "queued".equals(Values.required(receipt, "phase"))
                && receipt.get("planned").getAsInt() == fixture.linked().size()
                && receipt.get("processed").getAsInt() == 0 && receipt.get("changed").getAsInt() == 0
                && receipt.get("unconfirmed").getAsInt() == 0 && receipt.get("skipped").getAsInt() == 0,
                "Incorrect queued linked " + stage + ": " + receipt);
        require(before.equals(fixture.observations(level)), "Queueing linked " + stage + " changed the fixture");
    }

    private void verifyInverse(ServerLevel level, ServerPlayer player, boolean redo) {
        var linked = fixture.linked();
        var receipt = expectComplete(site, player, conversation, inverse, linked);
        var args = conversation(conversation);
        args.addProperty("op", "parameters");
        args.addProperty("action", inverse);
        var params = site.action(player, args);
        require(left.equals(Values.required(params, "action"))
                && (redo ? "redo" : "undo").equals(Values.required(params, "op")),
                "Wrong original action for linked " + stage + ": " + params);

        var actual = fixture.observations(level);
        var from = redo ? unbuilt : built;
        var to = redo ? built : unbuilt;
        var changes = receipt.getAsJsonArray("changes").asList();
        for (int i = 0; i < linked.size(); i++) {
            var pos = linked.get(i).pos();
            var expected = to.get(i).image();
            require(actual.get(i).image().equals(expected), "Wrong linked " + stage + " readback at " + pos);
            String beforeState = BlockStateParser.serialize(from.get(i).image().state());
            String afterState = BlockStateParser.serialize(expected.state());
            require(changes.stream().anyMatch(item -> {
                var change = item.getAsJsonObject();
                return pos.equals(Values.point(change.get("at"), "at"))
                        && beforeState.equals(Values.required(change, "from"))
                        && afterState.equals(Values.required(change, "to"));
            }), "Wrong linked " + stage + " transition at " + pos + ": " + receipt);
        }
        require(actual.getLast().equals(built.getLast()), "Linked " + stage + " touched the unrelated gold block");
        var original = status(site, player, conversation, left);
        var partner = status(site, player, conversation, right);
        require(Values.flag(original, "undoAvailable", !redo) == redo
                && Values.flag(partner, "undoAvailable", false),
                "Wrong source eligibility after linked " + stage + ": " + original + " / " + partner);
    }

    private void queueRewind(ServerLevel level, ServerPlayer player) {
        stage = Stage.REWIND;
        var before = fixture.observations(level);
        var check = settle(site, site.rewind(player, point, false));
        require(Values.flag(check, "available", false), "Complete linked rewind unavailable: " + check);
        var applied = settle(site, site.rewind(player, point, true));
        require(point.get("request").equals(applied.get("action"))
                && applied.get("planned").getAsInt() == fixture.targets().size()
                && applied.get("changed").getAsInt() == 0, "Incorrect queued linked rewind: " + applied);
        require(before.equals(fixture.observations(level)), "Rewind preflight or queueing changed the fixture");
    }

    private void entry(String action, ProjectUndo.EntryState expected) {
        var actual = book.undo().entryState(UUID.fromString(action));
        require(actual == expected, "Journal for " + action + ": expected " + expected + ", got " + actual);
    }

    private void verifyConversationScope(ServerLevel level, ServerPlayer player) {
        var first = UUID.randomUUID();
        var second = UUID.randomUUID();
        var version = UUID.randomUUID();
        var otherVersion = UUID.randomUUID();
        claim(site, player, first, fixture.left());
        claim(site, player, second, fixture.right());
        var a = draft(site, player, first, version, "Lead", fixture.left());
        reject(site, "another conversation", () -> site.build(player,
                build(second, version, "Worker", fixture.right())));
        var b = draft(site, player, second, otherVersion, "Worker", fixture.right());
        reject(site, "Review the entire current design", () -> site.prepareDesign(player, "design_present",
                review(first, version, Set.of(a, b))));
        incomplete(site, player, first, version, a);
        incomplete(site, player, second, otherVersion, b);
        fixture.empty(level);
        site.stop("End cross-conversation link probe");
        site.clearClaims();
    }

    public static void peers(ServerPlayer builder, ServerPlayer observer) {
        var level = builder.serverLevel();
        require(observer.serverLevel() == level && !builder.getUUID().equals(observer.getUUID())
                && NativeBatch.canBuild(builder) && NativeBatch.canBuild(observer),
                "Expected two distinct, authorized Axiom builders in the same world");
        var fixture = Fixture.near(builder);
        require(fixture.loaded(level), "Peer fixture chunks not loaded");
        fixture.empty(level);
        for (var pos : fixture.supports()) {
            require(level.isEmptyBlock(pos), "Peer link support cell is occupied: " + pos);
        }
        try (var storage = new HistoryStorage()) {
            var sites = new HashMap<UUID, Worksite>();
            var first = new Worksite(builder, sites, storage);
            var second = new Worksite(observer, sites, storage);
            sites.put(builder.getUUID(), first);
            sites.put(observer.getUUID(), second);
            try {
                fixture.support(level);
                var conversation = UUID.randomUUID();
                var version = UUID.randomUUID();
                var point = marker(conversation);
                var marked = first.markRewind(builder, point);
                require(Values.flag(marked, "available", false), "Missing builder marker: " + marked);
                unavailable(second, observer, point);
                claim(first, builder, conversation, fixture.left());
                claim(second, observer, conversation, fixture.right());
                var a = draft(first, builder, conversation, version, "Lead", fixture.left());
                var b = draft(second, observer, conversation, version, "Worker", fixture.right());
                var mixed = review(conversation, version, Set.of(a, b));
                reject(first, "Review the entire current design",
                        () -> first.prepareDesign(builder, "design_present", mixed));
                reject(second, "Review the entire current design",
                        () -> second.prepareDesign(observer, "design_present", mixed));
                incomplete(first, builder, conversation, version, a);
                incomplete(second, observer, conversation, version, b);
                fixture.empty(level);
            } finally {
                first.stop("End peer link probe");
                second.stop("End peer link probe");
                fixture.clear(level);
            }
        }
        LoggerFactory.getLogger(LinkProbe.class).info("Two authorized actors cannot combine split door or bed drafts");
    }

    private static void claim(Worksite site, ServerPlayer player, UUID conversation, List<Target> targets) {
        var args = conversation(conversation);
        args.addProperty("task", UUID.randomUUID().toString());
        var regions = new JsonArray();
        for (var target : targets) {
            var box = Values.box(BlockBox.of(target.pos()));
            box.addProperty("id", regions.size() + 1);
            regions.add(box);
        }
        args.add("regions", regions);
        site.claimSelection(player, args);
    }

    private static String draft(Worksite site, ServerPlayer player, UUID conversation, UUID version, String agent,
            List<Target> targets) {
        for (var target : targets) {
            var survey = Values.box(BlockBox.of(target.pos()));
            survey.addProperty("conversation", conversation.toString());
            survey.addProperty("mode", "section");
            var read = settle(site, site.measure(player, survey));
            require(!read.has("error"), "Could not survey linked target: " + read);
        }
        var result = settle(site, site.build(player, build(conversation, version, agent, targets)));
        require("preview".equals(Values.required(result, "phase"))
                && result.get("planned").getAsInt() == targets.size(),
                "Linked half did not remain a distinct draft action: " + result);
        return Values.required(result, "action");
    }

    private static JsonObject build(UUID conversation, UUID version, String agent, List<Target> targets) {
        var args = conversation(conversation);
        args.addProperty("review", version.toString());
        args.addProperty("request", UUID.randomUUID().toString());
        args.addProperty("agent", agent + "@" + conversation);
        var parts = new JsonArray();
        for (var target : targets) {
            var part = Values.box(BlockBox.of(target.pos()));
            part.addProperty("block", target.spec());
            parts.add(part);
        }
        args.add("parts", parts);
        return args;
    }

    private static JsonObject review(UUID conversation, UUID version, Set<String> actions) {
        var args = conversation(conversation);
        args.addProperty("version", version.toString());
        args.add("actions", AtelierPackets.designActions(actions));
        return args;
    }

    private static JsonObject marker(UUID conversation) {
        var args = conversation(conversation);
        args.addProperty("marker", UUID.randomUUID().toString());
        args.addProperty("request", UUID.randomUUID().toString());
        args.addProperty("restoreDraft", false);
        return args;
    }

    private static JsonObject conversation(UUID conversation) {
        var args = new JsonObject();
        args.addProperty("conversation", conversation.toString());
        return args;
    }

    private static JsonObject status(Worksite site, ServerPlayer player, UUID conversation, String action) {
        var args = conversation(conversation);
        args.addProperty("action", action);
        return site.action(player, args);
    }

    private static JsonObject expectComplete(Worksite site, ServerPlayer player, UUID conversation, String action,
            List<Target> targets) {
        var query = conversation(conversation);
        query.addProperty("action", action);
        query.addProperty("op", "details");
        var receipt = site.action(player, query);
        int count = targets.size();
        require(action.equals(Values.required(receipt, "action"))
                && "complete".equals(Values.required(receipt, "phase")) && receipt.get("planned").getAsInt() == count
                && receipt.get("processed").getAsInt() == count && receipt.get("changed").getAsInt() == count
                && receipt.get("unconfirmed").getAsInt() == 0 && receipt.get("skipped").getAsInt() == 0,
                "Wrong linked completion: " + receipt);
        var positions = new HashSet<BlockPos>();
        var changes = receipt.getAsJsonArray("changes");
        require(changes.size() == count, "Wrong linked change count: " + receipt);
        for (var change : changes) {
            positions.add(Values.point(change.getAsJsonObject().get("at"), "at"));
        }
        require(targets.stream().map(Target::pos).allMatch(positions::contains), "Wrong action's changes: " + receipt);
        return receipt;
    }

    private static void archived(Worksite site, ServerPlayer player, UUID conversation, String action, String state) {
        var receipt = status(site, player, conversation, action);
        require(Values.flag(receipt, "archived", false) && state.equals(Values.text(receipt, "changesState", "")),
                "Expected archive-only " + state + " receipt: " + receipt);
    }

    private static void unavailable(Worksite site, ServerPlayer player, JsonObject point) {
        var result = settle(site, site.rewind(player, point, false));
        require(!Values.flag(result, "available", true), "Unexpected rewind availability: " + result);
        reject(site, "Unknown rewind point", () -> site.rewind(player, point, true));
    }

    private static void incomplete(Worksite site, ServerPlayer player, UUID conversation, UUID version, String id) {
        reject(site, "Incomplete linked structure", () -> site.prepareDesign(player, "design_present",
                review(conversation, version, Set.of(id))));
    }

    private static void reject(Worksite site, String reason, Supplier<CompletableFuture<JsonObject>> request) {
        try {
            var result = settle(site, request.get());
            throw new AssertionError("Expected rejection for '" + reason + "', received " + result);
        } catch (RuntimeException failure) {
            Throwable cause = failure;
            while (cause instanceof CompletionException && cause.getCause() != null) {
                cause = cause.getCause();
            }
            if (!(cause instanceof IllegalArgumentException || cause instanceof IllegalStateException)
                    || cause.getMessage() == null || !cause.getMessage().contains(reason)) {
                throw new AssertionError("Expected rejection for '" + reason + "'", cause);
            }
        }
    }

    private static JsonObject settle(Worksite site, CompletableFuture<JsonObject> request) {
        // Every fixture column is loaded. Only the local slices can defer these server-thread requests.
        for (int i = 0; i < 128 && !request.isDone() && !site.slices.idle(); i++) {
            site.slices.advance();
        }
        require(request.isDone(), "Link fixture request did not complete using loaded columns");
        return request.join();
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
