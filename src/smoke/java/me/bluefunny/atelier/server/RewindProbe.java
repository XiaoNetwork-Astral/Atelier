package me.bluefunny.atelier.server;

import java.util.ArrayDeque;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;

import me.bluefunny.atelier.edit.BuildPlan;
import me.bluefunny.atelier.edit.NativeBatch;
import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.protocol.Values;

public final class RewindProbe {
    private final String conversation = UUID.randomUUID().toString();
    private final String other = UUID.randomUUID().toString();
    private final ArrayDeque<BooleanSupplier> steps = new ArrayDeque<>();
    private Worksite site;
    private ServerLevel level;
    private ServerPlayer player;
    private List<BlockPos> fixture = List.of();
    private CompletableFuture<JsonObject> pending;
    private JsonObject stoppedDraft;
    private int allowance = 4096;
    private int ticks;
    private boolean done;

    public boolean step(ServerLevel level, ServerPlayer player) {
        return step(level, player, null);
    }

    public boolean stepPeers(ServerLevel level, ServerPlayer player, ServerPlayer peer) {
        return step(level, player, peer);
    }

    private boolean step(ServerLevel level, ServerPlayer player, ServerPlayer peer) {
        if (done) {
            return true;
        }
        try {
            require(++ticks <= 600, "Timed out waiting for Worksite; remaining steps: " + steps.size());
            if (site == null) {
                if (!NativeBatch.canBuild(player)) {
                    return false;
                }
                start(level, player, peer);
            }
            require(this.level == level && this.player == player, "Rewind fixture lost its owner or level");
            while (!steps.isEmpty() && steps.getFirst().getAsBoolean()) {
                steps.removeFirst();
            }
            if (!steps.isEmpty()) {
                site.tick(allowance, 4_000_000L);
                return false;
            }
            clean();
            done = true;
            return true;
        } catch (RuntimeException | AssertionError failure) {
            try {
                clean();
            } catch (RuntimeException | AssertionError cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw new AssertionError("Worksite rewind smoke failed", failure);
        }
    }

    private void start(ServerLevel level, ServerPlayer player, ServerPlayer peer) {
        this.level = level;
        this.player = player;
        var before = new BlockPos((player.getBlockX() & ~15) + 15, 111, player.getBlockZ());
        var lead = before.west(2);
        var worker = before.west(4);
        var foreign = before.east(2);
        var west = before.above(7);
        var east = west.east(3);
        var stopped = before.above(12);
        var positions = List.of(before, lead, worker, foreign, west.below(), west, west.above(),
                east.below(), east, east.above(), stopped);
        for (var pos : positions) {
            require(level.hasChunkAt(pos) && level.isEmptyBlock(pos), "Rewind fixture unavailable at " + pos);
        }
        fixture = positions;
        site = new Worksite(player);
        claim(conversation, BlockBox.of(worker, before), BlockBox.of(west, west.above()),
                BlockBox.of(east, east.above()), BlockBox.of(stopped));
        claim(other, BlockBox.of(foreign));
        set(west.below(), Blocks.STONE);
        set(east.below(), Blocks.STONE);
        var foreignPoint = point(other);
        act(() -> mark(foreignPoint));
        messageBoundary(before, lead, worker, foreign);
        aba(before, lead);
        interruptDoors(west, east, foreignPoint, peer);
        lateStop(stopped);
    }

    private void messageBoundary(BlockPos before, BlockPos lead, BlockPos worker, BlockPos foreign) {
        var point = point(conversation);
        liveBuild(conversation, "Codex", before, "stone");
        afterIdle(() -> {
            block(before, Blocks.STONE);
            mark(point);
        });
        liveBuild(conversation, "Codex", lead, "stone");
        liveBuild(conversation, "Codex/worker", worker, "stone");
        liveBuild(other, "Codex", foreign, "stone");
        var wrong = point.deepCopy();
        wrong.addProperty("conversation", other);
        afterIdle(() -> {
            for (var pos : List.of(before, lead, worker, foreign)) {
                block(pos, Blocks.STONE);
            }
            denied("conversation", () -> site.rewind(player, wrong, true));
        });
        request(() -> site.rewind(player, wrong, false), reply -> expect(reply, "available", false));
        request(() -> site.rewind(player, point, false), reply -> expect(reply, "available", true));
        var id = Values.required(point, "request");
        request(() -> site.rewind(player, point, true), reply -> receipt(reply, id, "queued", 2, 0));
        request(() -> site.rewind(player, point, true), reply -> expect(reply, "action", id));
        afterIdle(() -> {
            receipt(status(point), id, "complete", 2, 2);
            block(before, Blocks.STONE);
            block(lead, Blocks.AIR);
            block(worker, Blocks.AIR);
            block(foreign, Blocks.STONE);
        });
    }

    private void aba(BlockPos witness, BlockPos target) {
        var point = point(conversation);
        var id = Values.required(point, "request");
        act(() -> mark(point));
        liveBuild(conversation, "Codex", witness, "gold_block");
        afterIdle(() -> block(witness, Blocks.GOLD_BLOCK));
        liveBuild(conversation, "Codex", witness, "stone");
        liveBuild(conversation, "Codex/worker", target, "gold_block");
        afterIdle(() -> {
            block(witness, Blocks.STONE);
            block(target, Blocks.GOLD_BLOCK);
        });
        request(() -> site.rewind(player, point, false), reply -> expect(reply, "available", true));
        request(() -> site.rewind(player, point, true), reply -> {
            receipt(reply, id, "queued", 1, 0);
            // This net-zero witness looks unchanged, but its latest recorded revision is gone.
            set(witness, Blocks.AIR);
            set(witness, Blocks.STONE);
        });
        afterIdle(() -> {
            var reply = status(point);
            receipt(reply, id, "stopped", 1, 0);
            expect(reply, "remaining", 1);
            expect(reply, "reasonCode", "world_changed");
            expect(reply, "conflict", 1);
            expect(reply, "compensatable", false);
            block(witness, Blocks.STONE);
            block(target, Blocks.GOLD_BLOCK);
        });
        var fresh = retry(point);
        request(() -> site.rewind(player, fresh, true), reply -> {
            expect(reply, "conflict", 1);
            require(!reply.has("action"), "A stale boundary queued another restoration: " + reply);
        });
        request(() -> site.rewind(player, fresh, false), reply -> {
            expect(reply, "available", false);
            expect(reply, "conflict", 1);
            block(witness, Blocks.STONE);
            block(target, Blocks.GOLD_BLOCK);
        });
    }

    private void interruptDoors(BlockPos west, BlockPos east, JsonObject foreignPoint, ServerPlayer peer) {
        var point = point(conversation);
        var id = Values.required(point, "request");
        act(() -> mark(point));
        var version = UUID.randomUUID().toString();
        var build = buildArgs(conversation, "Codex", part(west, "oak_door[half=lower]"),
                part(west.above(), "oak_door[half=upper]"), part(east, "oak_door[half=lower]"),
                part(east.above(), "oak_door[half=upper]"));
        build.addProperty("review", version);
        submit(build, BlockBox.of(west.below(), east.above()), "preview", 4);
        var approval = approval(build, version);
        present(approval);
        approve(approval);
        afterIdle(() -> {
            receipt(status(build), Values.required(build, "request"), "complete", 4, 4);
            door(west, true);
            door(east, true);
        });
        request(() -> site.rewind(player, point, true), reply -> {
            receipt(reply, id, "queued", 4, 0);
            allowance = 0;
        });
        var recovery = retry(point);
        recovery.addProperty("compensate", id);
        steps.add(() -> {
            var progress = status(point);
            int changed = progress.get("changed").getAsInt();
            if (changed == 0) {
                require(Set.of("queued", "running").contains(Values.required(progress, "phase")),
                        "Rewind ended before its first linked receipt: " + progress);
                // Each door is a separate native batch because its bottom is in a different chunk.
                allowance = progress.get("unconfirmed").getAsInt() == 0 ? 1 : 0;
                return false;
            }
            receipt(progress, id, "running", 4, 2);
            expect(progress, "remaining", 2);
            require(level.isEmptyBlock(west) != level.isEmptyBlock(east), "Expected exactly one reverted door");
            var reverted = level.isEmptyBlock(west) ? west : east;
            var retained = reverted.equals(west) ? east : west;
            door(reverted, false);
            door(retained, true);
            revoke(point, recovery, reverted, retained);
            if (peer != null) {
                wrongOwner(peer, point, recovery, reverted, retained);
            }
            allowance = 4096;
            return true;
        });
        act(() -> {
            expect(status(point), "compensatable", true);
            var wrong = retry(foreignPoint);
            wrong.addProperty("compensate", id);
            denied("interrupted rewind", () -> site.rewind(player, wrong, true));
        });
        var recoveryId = Values.required(recovery, "request");
        request(() -> site.rewind(player, recovery, true), reply -> receipt(reply, recoveryId, "queued", 2, 0));
        afterIdle(() -> {
            var reply = status(recovery);
            receipt(reply, recoveryId, "complete", 2, 2);
            expect(reply, "remaining", 0);
            expect(status(point), "compensatable", false);
            denied("interrupted rewind", () -> site.rewind(player, retry(recovery), true));
            door(west, true);
            door(east, true);
        });
    }

    private void revoke(JsonObject point, JsonObject recovery, BlockPos reverted, BlockPos retained) {
        var prior = SelectionAccess.current(level);
        require(prior.hidden().isEmpty() && prior.readOnly().isEmpty(), "Expected an unrestricted isolated world");
        var readOnly = new JsonArray();
        readOnly.add(Values.box(BlockBox.of(reverted, reverted.above())));
        readOnly.add(Values.box(BlockBox.of(retained, retained.above())));
        var rules = new JsonObject();
        rules.add("private", new JsonArray());
        rules.add("read_only", readOnly);
        try {
            SelectionAccess.install(level, player.getUUID(), rules);
            site.restrict(SelectionAccess.current(level));
            site.tick(4096, 4_000_000L);
            var stopped = status(point);
            receipt(stopped, Values.required(point, "request"), "stopped", 4, 2);
            expect(stopped, "remaining", 2);
            expect(stopped, "reasonCode", "access_changed");
            expect(stopped, "compensatable", false);
            require(!stopped.has("conflict"), "Lost permission was reported as conflicting blocks: " + stopped);
            denied("interrupted rewind", () -> site.rewind(player, recovery, true));
            door(reverted, false);
            door(retained, true);
        } finally {
            rules.add("read_only", new JsonArray());
            SelectionAccess.install(level, player.getUUID(), rules);
        }
    }

    private void wrongOwner(ServerPlayer peer, JsonObject point, JsonObject recovery, BlockPos reverted,
            BlockPos retained) {
        var players = level.getServer().getPlayerList();
        require(!player.getUUID().equals(peer.getUUID()) && players.getPlayer(peer.getUUID()) == peer
                && !peer.isRemoved() && !peer.hasDisconnected() && WorkOrigin.level(peer) == level
                && NativeBatch.canBuild(player) && NativeBatch.canBuild(peer),
                "Expected two distinct, authorized Axiom builders in the same world");
        require(NativeBatch.mayEdit(peer, reverted) && NativeBatch.mayEdit(peer, reverted.above()),
                "The peer cannot write both compensation targets");

        var before = status(point);
        expect(before, "compensatable", true);
        denied("The worksite is no longer available to this player.", () -> site.rewind(peer, recovery, true));
        require(!site.active() && before.equals(status(point)), "Peer compensation changed the interrupted rewind");
        door(reverted, false);
        door(retained, true);
    }

    private void lateStop(BlockPos target) {
        var build = buildArgs(conversation, "Codex", part(target, "stone"));
        read(conversation, BlockBox.of(target));
        act(() -> {
            var delayed = new CompletableFuture<BuildPlan>();
            var result = site.submit(player, build, () -> delayed);
            require(!result.isDone(), "Expected planning to be pending at stop");
            var id = Values.required(build, "request");
            var stop = scope(conversation);
            stop.addProperty("op", "stop");
            stop.addProperty("stopSource", "player");
            var reply = site.action(player, stop);
            expect(reply, "cancelledPlans", 1);
            receipt(reply.getAsJsonArray("actions").get(0).getAsJsonObject(), id, "stopped", 0, 0);
            require(delayed.complete(BuildPlan.request(level, build)), "Expected the late plan to finish");
            require(result.isDone(), "Stopped plan never issued a terminal receipt");
            receipt(result.join(), id, "stopped", 0, 0);
            receipt(status(build), id, "stopped", 0, 0);
            var repeated = site.submit(player, build.deepCopy(), () -> {
                throw new AssertionError("A stopped request started planning again");
            });
            require(repeated.isDone(), "Stopped retry did not return its terminal receipt");
            receipt(repeated.join(), id, "stopped", 0, 0);
            block(target, Blocks.AIR);
        });

        var version = UUID.randomUUID().toString();
        var old = retry(build);
        old.addProperty("review", version);
        submit(old, BlockBox.of(target), "preview", 1);
        var stopOld = action(old, "stop");
        act(() -> {
            stoppedDraft = site.action(player, stopOld);
            receipt(stoppedDraft, Values.required(old, "request"), "stopped", 1, 0);
        });
        var replacement = retry(old);
        submit(replacement, BlockBox.of(target), "preview", 1);
        var approval = approval(replacement, version);
        present(approval);
        act(() -> require(stoppedDraft.equals(site.action(player, stopOld)), "Late stop changed the terminal receipt"));
        approve(approval);
        afterIdle(() -> {
            receipt(status(replacement), Values.required(replacement, "request"), "complete", 1, 1);
            block(target, Blocks.STONE);
        });
    }

    private void liveBuild(String thread, String agent, BlockPos pos, String block) {
        submit(buildArgs(thread, agent, part(pos, block)), BlockBox.of(pos), "queued", 1);
    }

    private void submit(JsonObject args, BlockBox area, String phase, int planned) {
        read(Values.required(args, "conversation"), area);
        request(() -> site.build(player, args), reply -> receipt(reply, Values.required(args, "request"),
                phase, planned, 0));
    }

    private void read(String thread, BlockBox area) {
        var args = Values.box(area);
        args.addProperty("conversation", thread);
        args.addProperty("mode", "section");
        request(() -> site.measure(player, args), reply -> require(!reply.has("error"), reply.toString()));
    }

    private void claim(String thread, BlockBox... areas) {
        var claim = scope(thread);
        claim.addProperty("task", UUID.randomUUID().toString());
        var regions = new JsonArray();
        for (var area : areas) {
            var region = Values.box(area);
            region.addProperty("id", regions.size() + 1);
            regions.add(region);
        }
        claim.add("regions", regions);
        site.claimSelection(player, claim);
    }

    private void present(JsonObject approval) {
        request(() -> site.prepareDesign(player, "design_present", approval),
                reply -> expect(reply, "presented", true));
    }

    private void approve(JsonObject approval) {
        request(() -> site.prepareDesign(player, "design_approve", approval),
                reply -> expect(reply, "started", true));
    }

    private void mark(JsonObject point) {
        expect(site.markRewind(player, point), "available", true);
    }

    private JsonObject status(JsonObject request) {
        return site.action(player, action(request, "status"));
    }

    private void act(Runnable action) {
        steps.add(() -> {
            action.run();
            return true;
        });
    }

    private void afterIdle(Runnable action) {
        steps.add(() -> {
            if (site.active()) {
                return false;
            }
            action.run();
            return true;
        });
    }

    private void request(Supplier<CompletableFuture<JsonObject>> start, Consumer<JsonObject> check) {
        steps.add(() -> {
            if (pending == null) {
                pending = start.get();
            }
            if (!pending.isDone()) {
                return false;
            }
            var reply = pending.join();
            pending = null;
            check.accept(reply);
            return true;
        });
    }

    private void door(BlockPos bottom, boolean present) {
        block(bottom.below(), Blocks.STONE);
        for (var pos : List.of(bottom, bottom.above())) {
            block(pos, present ? Blocks.OAK_DOOR : Blocks.AIR);
            if (present) {
                var expected = pos.equals(bottom) ? DoubleBlockHalf.LOWER : DoubleBlockHalf.UPPER;
                require(level.getBlockState(pos).getValue(DoorBlock.HALF) == expected, "Wrong door half at " + pos);
            }
        }
    }

    private void block(BlockPos pos, Block block) {
        var state = level.getBlockState(pos);
        require(state.is(block), "Unexpected block at " + pos + ": " + state + ", expected " + block);
    }

    private void set(BlockPos pos, Block block) {
        require(level.setBlock(pos, block.defaultBlockState(), Block.UPDATE_CLIENTS), "Fixture did not change " + pos);
    }

    private void clean() {
        try {
            if (site != null) {
                site.stop("End rewind smoke");
                site.clearClaims();
            }
        } finally {
            for (var pos : fixture) {
                level.setBlock(pos, Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS);
            }
            fixture = List.of();
        }
    }

    private static JsonObject scope(String thread) {
        var args = new JsonObject();
        args.addProperty("conversation", thread);
        return args;
    }

    private static JsonObject retry(JsonObject request) {
        var args = request.deepCopy();
        args.addProperty("request", UUID.randomUUID().toString());
        return args;
    }

    private static JsonObject point(String thread) {
        var args = retry(scope(thread));
        args.addProperty("marker", UUID.randomUUID().toString());
        return args;
    }

    private static JsonObject part(BlockPos pos, String block) {
        var part = new JsonObject();
        part.add("from", Values.point(pos));
        part.addProperty("block", "minecraft:" + block);
        return part;
    }

    private static JsonObject buildArgs(String thread, String agent, JsonObject... parts) {
        var args = retry(scope(thread));
        args.addProperty("agent", agent + "@" + thread);
        var list = new JsonArray();
        for (var part : parts) {
            list.add(part);
        }
        args.add("parts", list);
        return args;
    }

    private static JsonObject approval(JsonObject build, String version) {
        var args = scope(Values.required(build, "conversation"));
        args.addProperty("version", version);
        args.add("actions", AtelierPackets.designActions(Set.of(Values.required(build, "request"))));
        return args;
    }

    private static JsonObject action(JsonObject request, String operation) {
        var args = scope(Values.required(request, "conversation"));
        args.addProperty("op", operation);
        args.add("action", request.get("request"));
        return args;
    }

    private static void receipt(JsonObject reply, String id, String phase, int planned, int changed) {
        expect(reply, "action", id);
        expect(reply, "phase", phase);
        expect(reply, "planned", planned);
        expect(reply, "processed", changed);
        expect(reply, "changed", changed);
        expect(reply, "unconfirmed", 0);
        expect(reply, "skipped", 0);
    }

    private static void expect(JsonObject reply, String key, Object expected) {
        require(reply.has(key) && reply.get(key).isJsonPrimitive()
                && expected.toString().equals(reply.get(key).getAsString()),
                "Expected " + key + "=" + expected
                        + ", got " + reply);
    }

    private static void denied(String reason, Supplier<CompletableFuture<JsonObject>> call) {
        try {
            var reply = call.get();
            require(reply.isDone(), "Unauthorized rewind started a pending operation");
            throw new AssertionError("Unauthorized rewind returned " + reply.join());
        } catch (IllegalStateException denied) {
            require(denied.getMessage().contains(reason), "Unexpected rewind denial: " + denied);
        } catch (CompletionException denied) {
            require(denied.getCause() instanceof IllegalStateException
                    && denied.getCause().getMessage().contains(reason), "Unexpected rewind denial: " + denied);
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
