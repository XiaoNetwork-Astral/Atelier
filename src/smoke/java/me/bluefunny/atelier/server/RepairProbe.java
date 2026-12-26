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
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.Blocks;

import me.bluefunny.atelier.edit.BlockImage;
import me.bluefunny.atelier.edit.BuildAction;
import me.bluefunny.atelier.edit.BuildHistory;
import me.bluefunny.atelier.edit.NativeBatch.Edit;
import me.bluefunny.atelier.edit.ObservedBlock;
import me.bluefunny.atelier.edit.SectionCells;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.survey.WorldSurvey;

/** Exercise the server's real readback path with divergent NBT and a concurrent change in the test world. */
public final class RepairProbe {
    private RepairProbe() {
    }

    private static void require(boolean condition, String problem) {
        if (!condition) {
            throw new AssertionError(problem);
        }
    }

    public static void run(ServerLevel level, ServerPlayer player) {
        var base = new BlockPos(player.getBlockX() & ~15, 148, player.getBlockZ());
        var positions = new SectionCells();
        var changes = new ArrayList<Edit>();
        var access = SelectionAccess.current(player);
        var view = WorldSurvey.read(player, BlockBox.of(base, base.offset(9, 0, 0)), false).join();
        try {
            for (int i = 0; i < 10; i++) {
                var pos = base.offset(i, 0, 0);
                require(level.getBlockState(pos).isAir(), "Fixture occupied");
                positions.add(pos);
                level.setBlock(pos, Blocks.BARREL.defaultBlockState(), 2);
                var observed = ObservedBlock.read(level.getChunkAt(pos), pos);
                var tag = observed.image().data().copy();
                tag.putBoolean("NeedsSpeedUpdate", true);
                tag.putFloat("Speed", 0);
                changes.add(new Edit(pos, observed, new BlockImage(observed.image().state(), tag)));
            }

            var owner = player.getUUID();
            var goal = new BuildAction(UUID.randomUUID(), owner, "test@scope", "verify", 32, changes, Map.of());
            var cycle = new RepairCycle(new BuildHistory(owner), List.of(goal), Map.of(), positions);
            var report = scan(cycle, player, view, access);
            require(report.get("blocked").getAsInt() == 10 && report.toString().contains("NeedsSpeedUpdate")
                    && report.toString().contains("\"actual\":null"), "Missing NBT evidence: " + report);
            var decision = decision(report, 9);
            cycle.decide(player, decision, null);

            try {
                cycle.decide(player, decision, null);
                throw new AssertionError("Decision replayed");
            } catch (IllegalStateException expected) {
                require(expected.getMessage().contains("ticket"), "Wrong stale ticket error");
            }

            level.setBlock(base, Blocks.STONE.defaultBlockState(), 2);
            report = scan(cycle, player, view, access);
            require(report.get("accepted").getAsInt() == 8 && report.get("remaining").getAsInt() == 2,
                    "Stale observation accepted or unresolved difference lost");
            level.setBlock(base, Blocks.BARREL.defaultBlockState(), 2);
            report = scan(cycle, player, view, access);
            require(report.get("remaining").getAsInt() == 2, "Expected two remaining targets");
            cycle.decide(player, decision(report, 1), null);
            report = scan(cycle, player, view, access);
            var fix = decision(report, 1);
            var version = UUID.randomUUID();
            cycle.decide(player, fix, version);
            var last = base.offset(9, 0, 0);
            var actual = ObservedBlock.read(level.getChunkAt(last), last);
            var correction = new BuildAction(UUID.randomUUID(), owner, "test@scope", "revise", 32,
                    List.of(new Edit(last, actual, BlockImage.of(Blocks.GOLD_BLOCK.defaultBlockState()))), Map.of());

            var target = new SectionCells();
            target.add(last);
            cycle.checkAddition(correction, target);
            cycle.checkRevision(target);
            try {
                cycle.checkAddition(correction, Set.of(base));
                throw new AssertionError("Unreviewed correction accepted");
            } catch (IllegalStateException expected) {
                require(expected.getMessage().contains("Original targets"), "Wrong correction error");
            }

            require(level.getBlockState(last).is(Blocks.BARREL), "Decision changed world");
            cycle.start(List.of(correction), Map.of(), target);
            level.setBlock(last, Blocks.GOLD_BLOCK.defaultBlockState(), 2);
            report = scan(cycle, player, view, access);
            require(report.get("accepted").getAsInt() == 9 && report.get("remaining").getAsInt() == 0
                    && report.get("rounds").getAsInt() == 1, "Revised target not verified: " + report);
            LoggerFactory.getLogger("AtelierRepair")
                    .info("Ten NBT conflicts, stale snapshot, revision and recheck passed");
        } finally {
            for (var pos : positions) {
                level.setBlock(pos, Blocks.AIR.defaultBlockState(), 2);
            }
        }
    }

    private static JsonObject decision(JsonObject report, int count) {
        var args = new JsonObject();
        args.addProperty("ticket", report.get("ticket").getAsString());
        args.addProperty("reason", "Test observation");
        var points = new JsonArray();
        for (int i = 0; i < count; i++) {
            points.add(Values.point(Values.point(report.getAsJsonArray("differences").get(i).getAsJsonObject(), "at")));
        }

        args.add("positions", points);
        return args;
    }

    private static JsonObject scan(RepairCycle cycle, ServerPlayer player, WorldSurvey view, SelectionAccess access) {
        cycle.begin();
        for (var goal : cycle.goals) {
            cycle.inspect(goal, goal.edits(), view, access, pos -> false, Set.of());
        }

        var result = cycle.finish(player);
        cycle.checking = false;
        return result;
    }
}
