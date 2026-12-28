package me.bluefunny.atelier.edit;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Predicate;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.DoublePlantBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BedPart;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;

import me.bluefunny.atelier.edit.NativeBatch.Edit;

public final class BlockLinks {
    private BlockLinks() {
    }

    public static BlockPos partner(Edit edit) {
        if (edit.changesBiome()) {
            return BiomePatch.next(edit.pos());
        }
        var original = partner(edit.pos(), edit.before().image().state());
        var next = partner(edit.pos(), edit.target().state());
        return original == null ? next : original;
    }

    public static void visit(Edit edit, Predicate<BlockPos> structural, Consumer<BlockPos> visit) {
        if (edit.changesBiome()) {
            visit.accept(BiomePatch.next(edit.pos()));
        }
        var before = partner(edit.pos(), edit.before().image().state());
        if (edit.onlyBiome()) {
            // An unchanged half can guard a partner's NBT update. Two independent biome
            // repaints on an existing structure must not acquire a structural dependency.
            if (before != null && structural.test(before)) {
                visit.accept(before);
            }
            return;
        }
        var after = partner(edit.pos(), edit.target().state());
        if (before != null) {
            visit.accept(before);
        }

        if (after != null && !after.equals(before)) {
            visit.accept(after);
        }
    }

    public static void validate(List<BuildAction> actions) {
        var links = new LinkedHashMap<BlockPos, Edit>();
        for (var action : actions) {
            for (var edit : action.linkedEdits()) {
                if (partner(edit) != null) {
                    links.put(edit.pos(), edit);
                }
            }
        }

        for (var edit : links.values()) {
            if (!complete(edit, links)) {
                throw new IllegalArgumentException("Incomplete linked structure at " + edit.pos().toShortString()
                        + ". Include both halves with matching states in this design, including removed halves.");
            }
        }
    }

    public static boolean complete(Edit edit, Map<BlockPos, Edit> batch) {
        if (edit.changesBiome()) {
            var neighbor = batch.get(BiomePatch.next(edit.pos()));
            if (neighbor == null || !neighbor.changesBiome() || neighbor.target().biome() != edit.target().biome()) {
                return false;
            }
            if (edit.onlyBiome()) {
                return true;
            }
        }

        var original = edit.before().image().state();
        var next = edit.target().state();
        var before = partner(edit.pos(), original);
        var after = partner(edit.pos(), next);
        if (before != null) {
            var other = batch.get(before);
            if (other == null || !paired(edit.pos(), original, before, other.before().image().state())) {
                return false;
            }
            // A biome-only neighbor never reaches the block palette. Its existing half can
            // accompany a data-only change, not a removal or replacement.
            if (other.onlyBiome()) {
                return original == next;
            }
        }

        if (after != null) {
            var other = batch.get(after);
            if (other == null || other.onlyBiome() || !paired(edit.pos(), next, after, other.target().state())) {
                return false;
            }
        }

        return true;
    }

    public static BlockPos partner(BlockPos pos, BlockState state) {
        Objects.requireNonNull(pos, "pos");
        Objects.requireNonNull(state, "state");

        if (state.getBlock() instanceof DoorBlock) {
            return pos.relative(state.getValue(DoorBlock.HALF).getDirectionToOther());
        }
        if (state.getBlock() instanceof DoublePlantBlock) {
            return pos.relative(state.getValue(DoublePlantBlock.HALF).getDirectionToOther());
        }

        if (state.getBlock() instanceof BedBlock) {
            return pos.relative(BedBlock.getConnectedDirection(state));
        }
        if (state.getBlock() instanceof ChestBlock) {
            ChestType type = state.getValue(ChestBlock.TYPE);
            return type == ChestType.SINGLE ? null : pos.relative(ChestBlock.getConnectedDirection(state));
        }

        return null;
    }

    public static boolean paired(BlockPos pos, BlockState state, BlockPos other, BlockState counterpart) {
        Objects.requireNonNull(pos, "pos");
        Objects.requireNonNull(state, "state");
        Objects.requireNonNull(other, "other");
        Objects.requireNonNull(counterpart, "counterpart");

        BlockPos expectedPartner = partner(pos, state);
        if (expectedPartner == null
                || !expectedPartner.equals(other)
                || counterpart.getBlock() != state.getBlock()
                || !pos.equals(partner(other, counterpart))) {
            return false;
        }

        if (state.getBlock() instanceof DoorBlock) {
            DoubleBlockHalf half = state.getValue(DoorBlock.HALF);
            return state.setValue(DoorBlock.HALF, half.getOtherHalf()).equals(counterpart)
                    && counterpart.setValue(DoorBlock.HALF, half).equals(state);
        }

        if (state.getBlock() instanceof DoublePlantBlock) {
            DoubleBlockHalf half = state.getValue(DoublePlantBlock.HALF);
            return state.setValue(DoublePlantBlock.HALF, half.getOtherHalf()).equals(counterpart)
                    && counterpart.setValue(DoublePlantBlock.HALF, half).equals(state);
        }

        if (state.getBlock() instanceof BedBlock) {
            BedPart part = state.getValue(BedBlock.PART);
            BedPart otherPart = part == BedPart.HEAD ? BedPart.FOOT : BedPart.HEAD;
            return state.setValue(BedBlock.PART, otherPart).equals(counterpart)
                    && counterpart.setValue(BedBlock.PART, part).equals(state);
        }

        if (state.getBlock() instanceof ChestBlock) {
            ChestType type = state.getValue(ChestBlock.TYPE);
            if (type == ChestType.SINGLE) {
                return false;
            }

            return state.setValue(ChestBlock.TYPE, type.getOpposite()).equals(counterpart)
                    && counterpart.setValue(ChestBlock.TYPE, type).equals(state);
        }
        return false;
    }
}
