package me.bluefunny.atelier.server;

import java.io.IOException;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.biome.Biomes;

import me.bluefunny.atelier.edit.BiomePatch;
import me.bluefunny.atelier.edit.BlockRevisions;
import me.bluefunny.atelier.edit.BuildPlan;
import me.bluefunny.atelier.edit.EditPages;
import me.bluefunny.atelier.edit.ObservedBlock;
import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.network.ProjectionRange;
import me.bluefunny.atelier.protocol.Values;

/** Cross a chunk seam and keep both physical writes and read-only companion observations visible to the checks. */
public final class ContainerProbe extends ChestFixture {
    private enum Run {
        PAGED,
        BOTH,
        BIOME,
        INTERRUPTED
    }

    private enum Stage {
        PLAN,
        PROJECTION,
        PRESENT,
        APPROVE,
        BUILD,
        VERIFY,
        REWIND,
        RESTORE
    }

    private final Set<String> actions = new LinkedHashSet<>();
    private Run run = Run.PAGED;
    private Stage stage;
    private Pair pair;
    private BlockBox fill;
    private UUID other;
    private UUID reverse;
    private int writes;
    private CompletableFuture<JsonObject> pending;
    private StreamProbe.Capture capture;
    private CompletableFuture<StreamProbe.Delivery> projected;
    private BlockRevisions observed;
    private BlockRevisions.Listener original;
    private boolean changed;

    public boolean step(ServerLevel level, ServerPlayer player) {
        try {
            if (site == null) {
                open(player);
                configureNbt(player);
                capture = new StreamProbe.Capture(player);
                plan(level, player);
                return false;
            }
            scratch.maintain(level.getServer());
            site.tick();
            if (!pending.isDone()) {
                return false;
            }
            var result = pending.join();
            require(!result.has("error"), "Inventory operation failed: " + result);
            switch (stage) {
                case PLAN -> {
                    var args = pair.args();
                    args.addProperty("review", pair.review.toString());
                    var projection = site.projection(args);
                    require(projection.size() == writes && projection.containsKey(pair.west)
                            && projection.containsKey(pair.east) == (run == Run.BOTH || run == Run.BIOME),
                            "Wrong projected inventory footprint: " + projection.size());
                    if (run == Run.PAGED) {
                        require(projection.containsKey(fill.min()) && projection.containsKey(fill.max())
                                && projection.requiresNbt(pair.west) && !projection.requiresNbt(pair.east),
                                "Paged draft lost a write or added its companion");
                    }
                    require(actualWrites(player, "proposed") == writes, "Preview history disagrees with projection");
                    pair.check(level, false);
                    if (run == Run.PAGED) {
                        sendProjection(player);
                    } else {
                        present(player);
                    }
                }
                case PROJECTION -> {
                    if (!projected.isDone()) {
                        return false;
                    }
                    var cells = StreamProbe.decode(pair.review, projected.join());
                    checkProjection("runs", cells.runs());
                    checkProjection("coverage", cells.coverage());
                    capture = null;
                    projected = null;
                    present(player);
                }
                case PRESENT -> {
                    require(Values.flag(result, "presented", false), "Present failed: " + result);
                    pending = site.prepareDesign(player, "design_approve", design());
                    stage = Stage.APPROVE;
                }
                case APPROVE -> {
                    require(Values.flag(result, "started", false), "Approval failed: " + result);
                    if (run == Run.INTERRUPTED) {
                        changeDuringDispatch(level);
                    }
                    stage = Stage.BUILD;
                }
                case BUILD -> {
                    if (site.active()) {
                        return false;
                    }
                    restoreObserver();
                    verifyChests(level);
                    require(actualWrites(player, "changes") == writes, "Wrong number of native writes");
                    var request = pair.args();
                    request.addProperty("design", pair.review.toString());
                    pending = site.verify(player, request);
                    stage = Stage.VERIFY;
                }
                case VERIFY -> {
                    if (run == Run.INTERRUPTED) {
                        require(changed && (count(result, "blocked") > 0 || Values.flag(result, "interrupted", false)),
                                "Linked readback was reported clean: " + result);
                        var args = pair.args();
                        args.addProperty("op", "undo");
                        args.addProperty("request", UUID.randomUUID().toString());
                        args.addProperty("action", other.toString());
                        pending = site.actionRequest(player, args);
                    } else {
                        require(count(result, "remaining") == 0 && count(result, "blocked") == 0,
                                "Valid chest failed acceptance: " + result);
                        var args = pair.point();
                        args.addProperty("request", UUID.randomUUID().toString());
                        pending = site.rewind(player, args, true);
                    }
                    stage = Stage.REWIND;
                }
                case REWIND -> {
                    reverse = Values.id(result, "action");
                    stage = Stage.RESTORE;
                }
                case RESTORE -> {
                    if (site.active()) {
                        return false;
                    }
                    var args = pair.args();
                    args.addProperty("action", reverse.toString());
                    var receipt = site.action(player, args);
                    require("complete".equals(Values.required(receipt, "phase"))
                            && count(receipt, "changed") == (run == Run.INTERRUPTED ? 1 : writes),
                            "Reverse did not restore the verified writes: " + receipt);
                    if (run == Run.INTERRUPTED) {
                        verifyChests(level);
                        require(level.isEmptyBlock(fill.min()), "Unrelated write was not reversible");
                        close(level);
                        return true;
                    }
                    require(observe(level, pair.west).image().equals(pair.before.image())
                            && observe(level, pair.east).image().equals(pair.companion.image()),
                            "Original block data or biome was not restored");
                    site.clearClaims();
                    pair.remove(level);
                    run = Run.values()[run.ordinal() + 1];
                    plan(level, player);
                }
            }
            return false;
        } catch (RuntimeException | ReflectiveOperationException | IOException | AssertionError problem) {
            var failure = new AssertionError("Chest " + run + " at " + stage, problem);
            try {
                close(level);
            } catch (RuntimeException | IOException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    private void plan(ServerLevel level, ServerPlayer player) {
        stage = Stage.PLAN;
        int y = 148 + run.ordinal() * 40;
        var west = new BlockPos((player.getBlockX() & ~15) + 15, y, (player.getBlockZ() & ~15) + 4);
        pair = new Pair(west);
        pair.place(level);
        var from = west.offset(-15, 4, -4);
        fill = BlockBox.of(from, run == Run.PAGED ? from.offset(15, 31, 15) : from);
        var area = BlockBox.of(from.below(4), fill.max()).include(pair.east.offset(3, 3, 3));
        pair.claim(player, site, area);
        require(Values.flag(site.markRewind(player, pair.point()), "available", false), "No message boundary");
        actions.clear();
        actions.add(pair.original.toString());
        other = UUID.randomUUID();
        writes = switch (run) {
            case PAGED -> EditPages.THRESHOLD + 1;
            case BOTH -> 2;
            case BIOME, INTERRUPTED -> 65;
        };
        var read = Values.box(area);
        read.addProperty("conversation", pair.conversation.toString());
        read.addProperty("mode", "section");
        pending = site.measure(player, read)
                .thenCompose(r -> NbtTools.call(player, site, scratch, pair.patch(west, pair.original, "stone"), 0))
                .thenCompose(r -> {
                    require(count(r, "planned") == 1, "Unexpected single-half change: " + r);
                    if (run == Run.BOTH) {
                        var query = pair.args();
                        query.addProperty("op", "read");
                        query.addProperty("source", "world");
                        query.add("at", Values.point(pair.east));
                        actions.add(other.toString());
                        return NbtTools.call(player, site, scratch, query, 0).thenCompose(inventory -> {
                            require(Values.required(inventory, "snbt").contains("gold_ingot"), "Missing gold");
                            return NbtTools.call(player, site, scratch, pair.patch(pair.east, other, "copper_ingot"),
                                    0);
                        });
                    }
                    if (run == Run.PAGED) {
                        return fill(player);
                    }
                    var biome = paint(player, run == Run.BIOME ? pair.east : pair.west);
                    return run == Run.BIOME ? biome : biome.thenCompose(painted -> fill(player));
                });
    }

    private CompletableFuture<JsonObject> paint(ServerPlayer player, BlockPos pos) {
        var origin = BiomePatch.origin(pos);
        var area = BlockBox.of(origin, origin.offset(3, 3, 3));
        var args = request(UUID.randomUUID());
        args.add("from", Values.point(area.min()));
        args.add("to", Values.point(area.max()));
        var config = new JsonObject();
        config.addProperty("biome", pair.before.image().biome() == Biomes.DESERT ? "forest" : "desert");
        args.add("config", config);
        args.addProperty("op", "set_biome");
        return site.submit(player, args, () -> {
            var output = new BuildPlan.Workspace(player.serverLevel(), args);
            output.append(area, BiomePatch.encode(Set.of(origin)));
            return CompletableFuture.completedFuture(output.finish());
        });
    }

    private CompletableFuture<JsonObject> fill(ServerPlayer player) {
        var args = request(other);
        var part = Values.box(fill);
        part.addProperty("block", "bricks");
        var parts = new JsonArray();
        parts.add(part);
        args.add("parts", parts);
        return site.build(player, args);
    }

    private JsonObject request(UUID id) {
        var args = pair.args();
        actions.add(id.toString());
        args.addProperty("request", id.toString());
        args.addProperty("review", pair.review.toString());
        return args;
    }

    private JsonObject design() {
        var args = pair.design();
        args.add("actions", AtelierPackets.designActions(actions));
        return args;
    }

    private void sendProjection(ServerPlayer player) {
        var view = design();
        view.addProperty("visible", true);
        site.design(player, "projection_view", view);
        // The fill spans one chunk column, and the linked chest occupies two more action sections.
        int sections = SectionPos.blockToSectionCoord(fill.max().getY())
                - SectionPos.blockToSectionCoord(fill.min().getY()) + 1 + 2;
        tickProjection(sections);
        capture.beginOverview();

        int distance = ProjectionRange.blocks(player.requestedViewDistance()) + 48;
        view.addProperty("overviewRadius", distance + 32);
        site.design(player, "projection_view", view);
        // Sample the overview without leaving the fixture between server ticks.
        var home = player.position();
        try {
            player.setPos(home.x, home.y, home.z + distance);
            tickProjection(sections);
        } finally {
            player.setPos(home.x, home.y, home.z);
        }

        view.addProperty("visible", false);
        site.design(player, "projection_view", view);
        projected = capture.finish();
        stage = Stage.PROJECTION;
    }

    private void tickProjection(int sections) {
        for (int i = 0; i < sections; i++) {
            site.tick();
        }
    }

    private void checkProjection(String encoding, Set<BlockPos> cells) {
        require(!cells.contains(pair.east), encoding + " included the read-only companion " + pair.east);
        require(cells.size() == writes && cells.contains(pair.west),
                encoding + " missed paged writes: received " + cells.size() + " of " + writes);
        for (var pos : cells) {
            if (!pos.equals(pair.west) && !fill.contains(pos)) {
                throw new AssertionError(encoding + " included an unexpected write at " + pos);
            }
        }
    }

    private void present(ServerPlayer player) {
        pending = site.prepareDesign(player, "design_present", design());
        stage = Stage.PRESENT;
    }

    private int actualWrites(ServerPlayer player, String key) {
        int total = 0;
        for (var id : actions) {
            var args = pair.args();
            args.addProperty("action", id);
            var summary = site.action(player, args);
            int expected = count(summary, "planned");
            if (key.equals("changes")) {
                require(count(summary, "changed") == expected && count(summary, "unconfirmed") == 0,
                        "Unaccounted native writes: " + summary);
                boolean affected = run == Run.INTERRUPTED && !id.equals(other.toString()) && expected > 0;
                if (affected) {
                    require(count(summary, "skipped") > 0 && !Values.flag(summary, "undoAvailable", false),
                            "Lost linked failure: " + summary);
                } else if (expected > 0) {
                    require(count(summary, "skipped") == 0 && "complete".equals(Values.required(summary, "phase")),
                            "Independent action failed: " + summary);
                }
            }
            args.addProperty("op", "details");
            args.addProperty("limit", 128);
            int reported = 0;
            JsonObject page;
            do {
                page = site.action(player, args);
                reported += page.getAsJsonArray(key).size();
                if (page.has("nextOffset")) {
                    args.add("offset", page.get("nextOffset"));
                }
            } while (page.has("nextOffset"));
            require(reported == expected, "Action details disagree with write count: " + summary);
            total += reported;
        }
        return total;
    }

    private void verifyChests(ServerLevel level) {
        var item = chest(level, pair.west).getItem(0);
        require(item.is(Items.STONE) && item.getCount() == 3, "Wrong primary inventory: " + item);
        var companion = observe(level, pair.east);
        if (run == Run.BOTH) {
            var copper = chest(level, pair.east).getItem(0);
            require(copper.is(Items.COPPER_INGOT) && copper.getCount() == 3, "Wrong second inventory: " + copper);
        } else if (run == Run.BIOME) {
            require(companion.image().sameBlock(pair.companion.image())
                    && companion.image().biome() != pair.companion.image().biome(), "Biome replaced inventory");
        } else {
            require(companion.image().equals(pair.companion.image())
                    && (companion.revision() != pair.companionRevision) == (run == Run.INTERRUPTED),
                    "Unexpected companion write or missed revision change");
        }
    }

    // Biomes are written after the native block buffer, immediately before receipt readback.
    private void changeDuringDispatch(ServerLevel level) throws ReflectiveOperationException {
        var chunk = level.getChunkAt(pair.west);
        var section = (BlockRevisions) chunk.getSection(chunk.getSectionIndex(pair.west.getY()));
        for (var field : section.getClass().getDeclaredFields()) {
            if (field.getType() == BlockRevisions.Listener.class) {
                field.setAccessible(true);
                original = (BlockRevisions.Listener) field.get(section);
                observed = section;
                section.atelier$observe((cell, fields) -> {
                    if (original != null) {
                        original.changed(cell, fields);
                    }
                    if (!changed && (fields & ObservedBlock.Fields.BIOME) != 0) {
                        changed = true;
                        put(chest(level, pair.east), Items.GOLD_INGOT, 8);
                        put(chest(level, pair.east), Items.GOLD_INGOT, 7);
                    }
                });
                return;
            }
        }
        throw new AssertionError("Missing section observation listener");
    }

    private void restoreObserver() {
        if (observed != null) {
            observed.atelier$observe(original);
            observed = null;
        }
    }

    private void close(ServerLevel level) throws IOException {
        restoreObserver();
        try {
            if (capture != null) {
                capture.close();
            }
            closeWork();
            if (pair != null) {
                pair.remove(level);
            }
        } finally {
            restoreConfig();
        }
    }
}
