package me.bluefunny.atelier.edit;

import java.util.ArrayList;
import java.util.List;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.AzaleaBlock;
import net.minecraft.world.level.block.BaseTorchBlock;
import net.minecraft.world.level.block.BushBlock;
import net.minecraft.world.level.block.CandleBlock;
import net.minecraft.world.level.block.CarpetBlock;
import net.minecraft.world.level.block.FlowerBedBlock;
import net.minecraft.world.level.block.FlowerBlock;
import net.minecraft.world.level.block.LadderBlock;
import net.minecraft.world.level.block.LanternBlock;
import net.minecraft.world.level.block.MossyCarpetBlock;
import net.minecraft.world.level.block.SaplingBlock;
import net.minecraft.world.level.block.StandingSignBlock;
import net.minecraft.world.level.block.TallGrassBlock;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.chunk.LevelChunk;

import me.bluefunny.atelier.edit.NativeBatch.Change;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.server.SelectionAccess;
import me.bluefunny.atelier.survey.WorldSurvey;

/** Index only decorations whose vanilla survival check reads a single, known neighbor. */
final class SupportCheck {
    private static final int MAX_CHECKS = 512;
    private static final int MAX_SAMPLES = 4;
    private final List<Change> candidates = new ArrayList<>();

    void record(Change change) {
        var block = change.after().image().state().getBlock();
        var type = block.getClass();
        // Restrict ground decorations to known implementations. Subclasses can add other survival rules.
        if (block instanceof LanternBlock || block instanceof CarpetBlock || block instanceof MossyCarpetBlock
                || block instanceof CandleBlock || block instanceof BaseTorchBlock || block instanceof LadderBlock
                || type == FlowerBlock.class || type == FlowerBedBlock.class || type == StandingSignBlock.class
                || type == AzaleaBlock.class || type == BushBlock.class || type == TallGrassBlock.class
                || type == SaplingBlock.class) {
            candidates.add(change);
        }
    }

    void addTo(ServerPlayer player, JsonObject report) {
        if (candidates.isEmpty() || !WorldSurvey.canRead(player)) {
            return;
        }
        var level = player.level();
        var access = SelectionAccess.current(player);
        int size = candidates.size();
        int count = Math.min(size, MAX_CHECKS);
        int unknown = 0;
        int unsupported = 0;
        var samples = new JsonArray();
        for (int i = 0; i < count; i++) {
            // Spread large samples over the entire action, including its first and last decorations.
            var change = candidates.get(size == count ? i : i * (size - 1) / (count - 1));
            var pos = change.pos();
            if (access.hiddenCell(pos))
                continue;
            var chunk = loaded(level, pos);
            if (chunk == null) {
                unknown++;
                continue;
            }
            var state = change.after().image().state();
            // Native readback already tracked this position. Never allocate a revision for its neighbor.
            if (chunk.getBlockState(pos) != state || BlockRevisions.at(chunk, pos) != change.after().revision()) {
                continue;
            }
            var direction = Direction.DOWN;
            if (state.getBlock() instanceof LanternBlock && state.getValue(LanternBlock.HANGING)) {
                direction = Direction.UP;
            } else if ((state.getBlock() instanceof BaseTorchBlock || state.getBlock() instanceof LadderBlock)
                    && state.hasProperty(BlockStateProperties.HORIZONTAL_FACING)) {
                direction = state.getValue(BlockStateProperties.HORIZONTAL_FACING).getOpposite();
            }
            var support = pos.relative(direction);
            if (access.hiddenCell(support) || loaded(level, support) == null) {
                unknown++;
                continue;
            }
            if (!state.canSurvive(level, pos)) {
                unsupported++;
                if (samples.size() < MAX_SAMPLES) {
                    var sample = new JsonObject();
                    sample.add("at", Values.point(pos));
                    sample.addProperty("block", BlockStateParser.serialize(state));
                    sample.addProperty("reason", "在 " + support.toShortString() + " 缺少有效支撑，邻居更新时可能脱落。");
                    samples.add(sample);
                }
            }
        }
        var check = new JsonObject();
        if (unsupported > 0) {
            check.addProperty("unsupported", unsupported);
            check.add("samples", samples);
        }
        if (unknown > 0) {
            check.addProperty("unknown", unknown);
        }
        if (size > count) {
            check.addProperty("unsampled", size - count);
        }
        if (!check.isEmpty()) {
            report.add("supportCheck", check);
        }
    }

    private static LevelChunk loaded(ServerLevel level, BlockPos pos) {
        return level.isInWorldBounds(pos) && level.getWorldBorder().isWithinBounds(pos)
                ? level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4)
                : null;
    }
}
