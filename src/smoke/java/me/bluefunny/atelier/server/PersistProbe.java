package me.bluefunny.atelier.server;

import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import com.google.gson.JsonObject;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.Items;

import me.bluefunny.atelier.edit.NativeBatch;
import me.bluefunny.atelier.protocol.Values;

/** Exercise the archived companion proof across an actual integrated server restart. */
public final class PersistProbe extends ChestFixture {
    private enum Stage {
        START,
        PLAN,
        PRESENT,
        APPROVE,
        BUILD,
        SAVE_SELECTIONS,
        RESTART,
        REJOIN,
        RESTORE_SELECTIONS,
        VERIFY_WORLD_ASSETS,
        UNDO_REQUEST,
        UNDO,
        REDO_REQUEST,
        REDO,
        REWIND_CHECK,
        REWIND_REQUEST,
        REWIND,
        ABA_CHECK,
        ABA_REWIND,
        ABA_UNDO_REQUEST,
        ABA_UNDO,
        DONE
    }

    private final SelectionRestoreProbe selections = new SelectionRestoreProbe();
    private volatile Stage stage = Stage.START;
    private ServerLevel fixtureLevel;
    private SiteMarks originalMarks;
    private Pair ordinary;
    private Pair message;
    private Pair aba;
    private Pair building;
    private UUID owner;
    private WorldAssetProbe worldAssets;
    private CompletableFuture<JsonObject> pending;
    private String action;
    private int ticks;

    public boolean restart() {
        return stage == Stage.RESTART;
    }

    public boolean step(ServerLevel level, ServerPlayer player) {
        if (stage == Stage.DONE) {
            return true;
        }
        try {
            require(++ticks <= 1200, "Timed out waiting for " + stage);
            if (stage == Stage.START) {
                owner = player.getUUID();
                fixtureLevel = level;
                originalMarks = SiteMarks.get(level);
                var pos = player.blockPosition();
                var west = new BlockPos((pos.getX() & ~15) + 15, 54, (pos.getZ() & ~15) + 5);
                ordinary = new Pair(west);
                message = new Pair(west.above(4));
                aba = new Pair(west.above(11));
                open(player);
                configureNbt(player);
                build(level, player, ordinary);
            } else if (stage == Stage.RESTART || stage == Stage.REJOIN) {
                if (level == fixtureLevel) {
                    return false;
                }
                stage = Stage.REJOIN;
                if (NativeBatch.canBuild(player)) {
                    resume(level, player);
                }
            } else {
                advance(level, player);
            }
            return stage == Stage.DONE;
        } catch (RuntimeException | IOException | AssertionError failure) {
            try {
                cleanup(level);
            } catch (RuntimeException | IOException | AssertionError cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw new AssertionError("Restart persistence: " + stage, failure);
        }
    }

    private void advance(ServerLevel level, ServerPlayer player) throws IOException {
        scratch.maintain(level.getServer());
        site.tick();
        SiteMarks.get(level).maintain();
        if (pending != null && !pending.isDone()) {
            return;
        }
        var reply = pending == null ? null : pending.join();
        pending = null;
        switch (stage) {
            case PLAN -> {
                require("preview".equals(Values.required(reply, "phase")) && count(reply, "planned") == 1,
                        "Single-half draft: " + reply);
                pending = site.prepareDesign(player, "design_present", building.design());
                stage = Stage.PRESENT;
            }
            case PRESENT -> {
                require(Values.flag(reply, "presented", false), "Present single-half patch: " + reply);
                pending = site.prepareDesign(player, "design_approve", building.design());
                stage = Stage.APPROVE;
            }
            case APPROVE -> {
                require(Values.flag(reply, "started", false), "Approve single-half patch: " + reply);
                stage = Stage.BUILD;
            }
            case BUILD -> {
                if (!finished(player, building, building.original.toString(), false)) {
                    return;
                }
                building.built = observe(level, building.west);
                var item = chest(level, building.west).getItem(0);
                require(building.built.image().state() == building.before.image().state()
                        && item.is(Items.STONE) && item.getCount() == 3, "The patch did not edit just the inventory");
                building.check(level, true);
                if (building == ordinary) {
                    build(level, player, message);
                } else if (building == message) {
                    build(level, player, aba);
                } else {
                    put(chest(level, aba.east), Items.GOLD_INGOT, 8);
                    put(chest(level, aba.east), Items.GOLD_INGOT, 7);
                    var restored = observe(level, aba.east);
                    require(restored.image().equals(aba.companion.image())
                            && restored.revision() != aba.companion.revision(), "Companion ABA fixture failed");
                    pending = selections.prepare(level, player, ordinary.west);
                    stage = Stage.SAVE_SELECTIONS;
                }
            }
            case SAVE_SELECTIONS -> {
                selections.beforeRestart(level, player, reply);
                worldAssets = WorldAssetProbe.publish(player);
                closeWork();
                stage = Stage.RESTART;
            }
            case RESTORE_SELECTIONS -> {
                selections.deleted(level, player);
                stage = Stage.VERIFY_WORLD_ASSETS;
            }
            case VERIFY_WORLD_ASSETS -> {
                if (worldAssets.verifyWhenLoaded(player)) {
                    worldAssets = null;
                    inverse(player, ordinary, "undo", Stage.UNDO_REQUEST);
                }
            }
            case UNDO_REQUEST -> accepted(reply, Stage.UNDO);
            case UNDO -> {
                if (finished(player, ordinary, action, false)) {
                    ordinary.check(level, false);
                    inverse(player, ordinary, "redo", Stage.REDO_REQUEST);
                }
            }
            case REDO_REQUEST -> accepted(reply, Stage.REDO);
            case REDO -> {
                if (finished(player, ordinary, action, false)) {
                    ordinary.check(level, true);
                    pending = site.rewind(player, message.point(), false);
                    stage = Stage.REWIND_CHECK;
                }
            }
            case REWIND_CHECK -> {
                require(Values.flag(reply, "available", false), "Persisted message point: " + reply);
                pending = site.rewind(player, message.point(), true);
                stage = Stage.REWIND_REQUEST;
            }
            case REWIND_REQUEST -> accepted(reply, Stage.REWIND);
            case REWIND -> {
                if (finished(player, message, action, false)) {
                    message.check(level, false);
                    pending = site.rewind(player, aba.point(), false);
                    stage = Stage.ABA_CHECK;
                }
            }
            case ABA_CHECK -> {
                require(!Values.flag(reply, "available", false) && count(reply, "conflict") == 1,
                        "Check did not reject the single stale companion: " + reply);
                pending = site.rewind(player, aba.point(), true);
                stage = Stage.ABA_REWIND;
            }
            case ABA_REWIND -> {
                require(!reply.has("action") && count(reply, "conflict") == 1,
                        "Message rewind did not reject the single stale companion: " + reply);
                aba.check(level, true);
                inverse(player, aba, "undo", Stage.ABA_UNDO_REQUEST);
            }
            case ABA_UNDO_REQUEST -> accepted(reply, Stage.ABA_UNDO);
            case ABA_UNDO -> {
                if (finished(player, aba, action, true)) {
                    aba.check(level, true);
                    require(observe(level, aba.west).equals(aba.built), "Blocked reversals touched the written half");
                    cleanup(level);
                    stage = Stage.DONE;
                }
            }
            default -> throw new AssertionError("Unexpected probe stage " + stage);
        }
    }

    private void build(ServerLevel level, ServerPlayer player, Pair pair) {
        building = pair;
        pair.place(level);
        pair.claim(player, site, BlockBox.of(pair.west, pair.east));
        var point = site.markRewind(player, pair.point());
        require(Values.flag(point, "available", false) && Values.flag(point, "persistent", false),
                "Failed to persist message point: " + point);

        pending = NbtTools.call(player, site, scratch, pair.patch(pair.west, pair.original, "stone"), 0);
        stage = Stage.PLAN;
    }

    private void resume(ServerLevel level, ServerPlayer player) {
        var marks = SiteMarks.get(level);
        require(owner.equals(player.getUUID()) && level.getServer() != fixtureLevel.getServer()
                && marks != originalMarks && marks.undo().world().equals(originalMarks.undo().world()),
                "Did not reopen the original world with newly loaded SiteMarks");
        fixtureLevel = level;
        originalMarks = null;
        ordinary.reopened(level, false);
        message.reopened(level, false);
        aba.reopened(level, true);
        open(player);
        scratch.requireNbt(player);
        pending = selections.afterRestart(level, player);
        stage = Stage.RESTORE_SELECTIONS;
    }

    private void inverse(ServerPlayer player, Pair pair, String operation, Stage request) {
        var args = pair.args();
        args.addProperty("op", operation);
        args.addProperty("action", pair.original.toString());
        args.addProperty("request", UUID.randomUUID().toString());
        pending = site.actionRequest(player, args);
        stage = request;
    }

    private void accepted(JsonObject result, Stage next) {
        require(count(result, "planned") == 1, "Reverse expected exactly one write: " + result);
        action = Values.required(result, "action");
        stage = next;
    }

    private boolean finished(ServerPlayer player, Pair pair, String id, boolean conflict) {
        var args = pair.args();
        args.addProperty("action", id);
        var result = site.action(player, args);
        var phase = Values.required(result, "phase");
        if (phase.equals("queued") || phase.equals("running") || phase.equals("stopping")) {
            return false;
        }
        require(phase.equals(conflict ? "conflict" : "complete") && count(result, "planned") == 1
                && count(result, "processed") == 1 && count(result, "changed") == (conflict ? 0 : 1)
                && count(result, "skipped") == (conflict ? 1 : 0) && count(result, "unconfirmed") == 0,
                "Unexpected one-write receipt: " + result);
        if (stage == Stage.REWIND) {
            require(count(result, "remaining") == 0 && !result.has("reasonCode"),
                    "Incomplete message rewind: " + result);
        }
        return true;
    }

    private void cleanup(ServerLevel level) throws IOException {
        try {
            closeWork();
            if (ordinary != null && level == fixtureLevel) {
                ordinary.remove(level);
                message.remove(level);
                aba.remove(level);
                fixtureLevel = null;
            }
        } finally {
            restoreConfig();
        }
    }
}
