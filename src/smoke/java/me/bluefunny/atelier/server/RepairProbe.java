package me.bluefunny.atelier.server;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import org.slf4j.LoggerFactory;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ShortTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.FurnaceBlockEntity;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.storage.TagValueInput;

import me.bluefunny.atelier.edit.BlockImage;
import me.bluefunny.atelier.edit.BuildAction;
import me.bluefunny.atelier.edit.NativeBatch.Change;
import me.bluefunny.atelier.edit.NativeBatch.Edit;
import me.bluefunny.atelier.edit.ObservedBlock;
import me.bluefunny.atelier.edit.SectionCells;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.survey.WorldSurvey;

/** Exercise the server's real readback path with divergent NBT and a concurrent change in the test world. */
public final class RepairProbe {
    private static final int BARRELS = 10;
    private static final int BURN_TIME = 30_000;
    private static final String COUNTDOWN = "lit_time_remaining";
    private final SectionCells positions = new SectionCells();
    private BlockPos base;
    private RepairCycle cycle;
    private long placedAt;
    private BuildAction correction;

    private static void require(boolean condition, String problem) {
        if (!condition) {
            throw new AssertionError(problem);
        }
    }

    public boolean step(ServerLevel level, ServerPlayer player) {
        try {
            if (cycle == null) {
                place(level, player);
                return false;
            }
            if (correction == null) {
                if (level.getGameTime() > placedAt) {
                    review(level, player);
                }
                return false;
            }

            correction.tick(level, player);
            if (!correction.finished()) {
                return false;
            }
            require(correction.changes().size() == BARRELS + 1, "Repair skipped " + correction.skipped());
            var report = scan(player);
            counts(report, 0, 1);
            require(report.get("rounds").getAsInt() == 1, "Revised target not verified: " + report);
        } catch (RuntimeException | Error failure) {
            clean(level);
            throw failure;
        }
        clean(level);
        LoggerFactory.getLogger("AtelierRepair").info("Ten NBT conflicts, stale snapshot, revision and recheck passed");
        return true;
    }

    private void place(ServerLevel level, ServerPlayer player) {
        base = new BlockPos(player.getBlockX() & ~15, 148, player.getBlockZ());
        var edits = new ArrayList<Edit>();
        var receipts = new ArrayList<Change>(2);
        var fuel = new CompoundTag();
        fuel.putShort(COUNTDOWN, (short) BURN_TIME);
        fuel.putShort("lit_total_time", (short) BURN_TIME);
        for (int i = 0; i < BARRELS + 2; i++) {
            var pos = base.offset(i, 0, 0);
            require(level.isEmptyBlock(pos), "Fixture occupied: " + pos);
            positions.add(pos);
            if (i < 2) {
                var before = read(level, pos);
                placeFurnace(level, pos, fuel);
                var after = read(level, pos);
                require(after.image().data().get(COUNTDOWN) instanceof ShortTag timer && timer.value() == BURN_TIME,
                        "Furnace was not burning at placement");
                edits.add(new Edit(pos, before, after.image()));
                receipts.add(new Change(pos, before, after, null));
            } else {
                level.setBlock(pos, Blocks.BARREL.defaultBlockState(), Block.UPDATE_CLIENTS);
                var observed = read(level, pos);
                var tag = observed.image().data().copy();
                tag.putBoolean("NeedsSpeedUpdate", true);
                tag.putFloat("Speed", 0);
                edits.add(new Edit(pos, observed, new BlockImage(observed.image().state(), tag)));
            }
        }
        var goal = action(player, "verify", edits);
        cycle = new RepairCycle(List.of(goal), Map.of(), positions);
        receipts.forEach(change -> cycle.record(goal, change, level));
        placedAt = level.getGameTime();
    }

    private void review(ServerLevel level, ServerPlayer player) {
        var report = scan(player);
        counts(report, BARRELS + 2, 0);
        var retained = base.east();
        var first = read(level, base);
        var second = read(level, retained);
        var goal = cycle.goals.getFirst();
        for (var edit : goal.edits()) {
            var pos = edit.pos();
            var difference = difference(report, pos);
            var target = edit.target().data();
            boolean furnace = pos.equals(base) || pos.equals(retained);
            require(difference.getAsJsonArray("nbtChanges").size() == (furnace ? 1 : 2)
                    && Values.flag(difference, "runtimeOnly", false) == furnace, "Wrong NBT evidence: " + difference);
            if (furnace) {
                var actual = (pos.equals(base) ? first : second).image().data().get(COUNTDOWN);
                require(actual instanceof ShortTag timer && timer.value() > 0 && timer.value() < BURN_TIME,
                        "Furnace did not spend fuel during a server tick: " + difference);
                field(difference, COUNTDOWN, target.get(COUNTDOWN).toString(), actual.toString());
            } else {
                field(difference, "NeedsSpeedUpdate", target.get("NeedsSpeedUpdate").toString(), null);
                field(difference, "Speed", target.get("Speed").toString(), null);
            }
        }
        var mixed = decision(report, List.of(base, base.offset(2, 0, 0)));
        var refused = cycle.decide(player, mixed, null);
        var invalid = refused.getAsJsonArray("unselectable");
        require(invalid != null && invalid.size() == 1 && invalid.get(0).equals(Values.point(base.offset(2, 0, 0)))
                && !refused.has("pendingVerification") && !refused.has("replan") && !refused.has("action"),
                "Mixed decision must reject the entire batch and identify only the barrel: " + refused);
        for (var edit : goal.edits().subList(2, goal.edits().size())) {
            require(edit.before().equals(read(level, edit.pos())), "Rejection changed a barrel: " + edit.pos());
        }
        report = scan(player);
        counts(report, BARRELS + 2, 0);
        var accept = decision(report, List.of(base, retained));
        require(cycle.decide(player, accept, null).get("pendingVerification").getAsInt() == 2,
                "Natural countdowns were not selected");
        reject(IllegalStateException.class, "Verification is stale. Retry the check.",
                () -> cycle.decide(player, accept, null));
        counts(scan(player), BARRELS, 2);
        require(first.equals(read(level, base)) && second.equals(read(level, retained)), "Decision changed a furnace");
        level.setBlock(base, Blocks.STONE.defaultBlockState(), Block.UPDATE_CLIENTS);
        counts(scan(player), BARRELS + 1, 1);
        placeFurnace(level, base, first.image().data());
        require(first.image().equals(read(level, base).image()), "Replacement must restore the same image");
        report = scan(player);
        counts(report, BARRELS + 1, 1);
        require(!Values.flag(difference(report, base), "runtimeOnly", false), "Replacement regained acceptance");

        // The approved edit must have a stable baseline while the native dispatcher runs.
        level.setBlock(base, Blocks.STONE.defaultBlockState(), Block.UPDATE_CLIENTS);
        report = scan(player);
        var selected = new SectionCells();
        var edits = new ArrayList<Edit>();
        var gold = BlockImage.of(Blocks.GOLD_BLOCK.defaultBlockState());
        for (var entry : report.getAsJsonArray("differences")) {
            var pos = Values.point(entry.getAsJsonObject(), "at");
            selected.add(pos);
            edits.add(new Edit(pos, read(level, pos), gold));
        }
        var version = UUID.randomUUID();
        require(cycle.decide(player, decision(report, selected), version).get("replan").getAsBoolean(),
                "Replacement plan was not staged");
        var unreviewed = action(player, "unreviewed", List.of(new Edit(retained, second, gold)));
        reject(IllegalStateException.class, "Original targets require explicit replan positions",
                () -> cycle.checkAddition(unreviewed, Set.of(retained)));

        correction = action(player, "revise", edits);
        correction.stageRepair(version, goal.id());
        cycle.checkAddition(correction, selected);
        cycle.checkRevision(selected);
        for (var edit : edits) {
            require(edit.before().equals(read(level, edit.pos())), "Review changed a block: " + edit.pos());
        }
        var actions = List.of(correction);
        var references = BuildAction.approveDesign(actions, level.getGameTime() + 1);
        cycle.start(actions, references, selected);
    }

    private void clean(ServerLevel level) {
        if (correction != null && !correction.finished()) {
            correction.stop("Repair smoke stopped");
        }
        for (var pos : positions) {
            level.setBlock(pos, Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS);
        }
        for (var pos : positions) {
            require(level.isEmptyBlock(pos) && level.getBlockEntity(pos) == null, "Fixture not cleared: " + pos);
        }
    }

    private static BuildAction action(ServerPlayer player, String label, List<Edit> edits) {
        return new BuildAction(UUID.randomUUID(), player.getUUID(), "test@scope", label, 32, edits, Map.of());
    }

    private static ObservedBlock read(ServerLevel level, BlockPos pos) {
        return ObservedBlock.read(level.getChunkAt(pos), pos);
    }

    private static void placeFurnace(ServerLevel level, BlockPos pos, CompoundTag data) {
        level.setBlock(pos, Blocks.FURNACE.defaultBlockState().setValue(BlockStateProperties.LIT, true),
                Block.UPDATE_CLIENTS);
        var furnace = level.getBlockEntity(pos);
        require(furnace instanceof FurnaceBlockEntity, "Missing vanilla furnace: " + pos);
        var problems = new ProblemReporter.Collector();
        furnace.loadWithComponents(TagValueInput.create(problems, level.registryAccess(), data));
        require(problems.isEmpty(), "Invalid fuel fixture: " + pos);
        furnace.setChanged();
    }

    private static void reject(Class<? extends RuntimeException> type, String message, Runnable decision) {
        try {
            decision.run();
        } catch (RuntimeException failure) {
            if (type.isInstance(failure) && message.equals(failure.getMessage())) {
                return;
            }
            throw failure;
        }
        throw new AssertionError("Expected rejection: " + message);
    }

    private static void counts(JsonObject report, int remaining, int accepted) {
        require(report.get("remaining").getAsInt() == remaining && report.get("blocked").getAsInt() == remaining
                && report.get("accepted").getAsInt() == accepted, "Unexpected repair report: " + report);
    }

    private static JsonObject difference(JsonObject report, BlockPos pos) {
        for (var entry : report.getAsJsonArray("differences")) {
            var difference = entry.getAsJsonObject();
            if (Values.point(difference, "at").equals(pos)) {
                require(Values.flag(difference, "requiresReplan", false), "Unblocked NBT difference: " + difference);
                return difference;
            }
        }
        throw new AssertionError("Missing difference at " + pos + ": " + report);
    }

    private static void field(JsonObject difference, String name, String target, String actual) {
        for (var entry : difference.getAsJsonArray("nbtChanges")) {
            var field = entry.getAsJsonObject();
            if (field.get("path").toString().equals("[\"" + name + "\"]")) {
                require(field.get("target").getAsString().equals(target)
                        && (actual == null
                                ? field.get("actual").isJsonNull()
                                : field.get("actual").getAsString().equals(actual)),
                        "Wrong NBT field: " + field);
                return;
            }
        }
        throw new AssertionError("Missing NBT field " + name + ": " + difference);
    }

    private static JsonObject decision(JsonObject report, Iterable<BlockPos> selected) {
        var args = new JsonObject();
        args.addProperty("ticket", report.get("ticket").getAsString());
        args.addProperty("reason", "Test observation");
        var points = new JsonArray();
        for (var pos : selected) {
            points.add(Values.point(pos));
        }

        args.add("positions", points);
        return args;
    }

    private JsonObject scan(ServerPlayer player) {
        var view = WorldSurvey.read(player, BlockBox.of(base, base.offset(BARRELS + 1, 0, 0)), false).getNow(null);
        var access = SelectionAccess.current(player);
        cycle.begin();
        for (var goal : cycle.goals) {
            cycle.inspect(player, goal, goal.edits(), view, access, pos -> false, Set.of(), Set.of(), Set.of(), false);
        }

        var result = cycle.finish(player);
        cycle.checking = false;
        return result;
    }
}
