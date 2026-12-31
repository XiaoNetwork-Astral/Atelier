package me.bluefunny.atelier.edit;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.DoublePlantBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BedPart;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.level.block.state.properties.Property;

import me.bluefunny.atelier.edit.NativeBatch.Change;
import me.bluefunny.atelier.edit.NativeBatch.Edit;

public final class BlockLinks {
    private static final ResourceLocation CREATE_BELT = ResourceLocation.fromNamespaceAndPath("create", "belt");
    // Create's initialization walk stops after this many segments, regardless of the connector's configured range.
    private static final int MAX_BELT_SEGMENTS = 1000;

    public enum BeltStatus {
        COMPLETE,
        INCOMPLETE,
        UNLOADED
    }

    public record BeltChain(BeltStatus status, List<BlockPos> positions, BlockPos at) {
    }

    public record BeltMember(BlockPos pos, BlockState state, boolean guard) {
    }

    public record ApprovedBelt(List<BeltMember> members, boolean complete) {
    }

    private record BeltIssue(BeltStatus status, BlockPos at) {
    }

    private BlockLinks() {
    }

    public static BlockPos partner(Edit edit) {
        if (edit.changesBiome()) {
            return BiomePatch.next(edit.pos());
        }
        var original = representative(edit.pos(), edit.before().image().state());
        return original == null ? representative(edit.pos(), edit.target().state()) : original;
    }

    private static BlockPos representative(BlockPos pos, BlockState state) {
        if (isBelt(state)) {
            var next = beltNeighbor(pos, state, true);
            if (next != null) {
                return next;
            }
            var previous = beltNeighbor(pos, state, false);
            return previous == null ? pos : previous;
        }
        return partner(pos, state);
    }

    public static boolean linked(BlockState state) {
        var block = state.getBlock();
        return block instanceof DoorBlock || block instanceof DoublePlantBlock || block instanceof BedBlock
                || block instanceof ChestBlock && state.getValue(ChestBlock.TYPE) != ChestType.SINGLE
                || isBelt(state);
    }

    static boolean linked(Change change) {
        var before = change.before().image();
        var after = change.after().image();
        return before.biome() != after.biome() || linked(before.state()) || linked(after.state());
    }

    public static void visit(Edit edit, Predicate<BlockPos> structural, Consumer<BlockPos> visit) {
        visit(edit, structural, null, visit);
    }

    public static void visitMembers(Edit edit, Function<BlockPos, Edit> lookup, Consumer<BlockPos> visit) {
        visit(edit, pos -> {
            var member = lookup.apply(pos);
            return member != null && !member.onlyBiome();
        }, lookup, visit);
    }

    private static void visit(Edit edit, Predicate<BlockPos> structural, Function<BlockPos, Edit> lookup,
            Consumer<BlockPos> visit) {
        if (edit.changesBiome()) {
            visit.accept(BiomePatch.next(edit.pos()));
        }

        var pos = edit.pos();
        var original = edit.before().image().state();
        var before = partner(pos, original);
        if (edit.onlyBiome()) {
            // Two independent biome repaints on an existing structure must not acquire a structural dependency.
            if (before != null && structural.test(before)) {
                visit.accept(before);
            }
            return;
        }

        var target = edit.target().state();
        var after = partner(pos, target);
        if (before != null) {
            visit.accept(before);
        }
        if (after != null && !after.equals(before)) {
            visit.accept(after);
        }
        if (isBelt(original) || isBelt(target)) {
            visitBeltNeighbors(pos, original, target, lookup, false, before, after, visit);
        }
    }

    /** Observations belong to the structural half of this edit, not to nearby cells or biome neighbors. */
    public static void visitGuards(Edit edit, Function<BlockPos, Edit> lookup, Consumer<Edit> visit) {
        if (edit.guard() || edit.onlyBiome()) {
            return;
        }

        var original = edit.before().image().state();
        var target = edit.target().state();
        var before = partner(edit.pos(), original);
        var after = partner(edit.pos(), target);
        if (before != null) {
            var guard = lookup.apply(before);
            if (guard != null && guard.guard()
                    && paired(edit.pos(), original, before, guard.before().image().state())) {
                visit.accept(guard);
            }
        }
        if (after != null && !after.equals(before)) {
            var guard = lookup.apply(after);
            if (guard != null && guard.guard() && paired(edit.pos(), target, after, guard.target().state())) {
                visit.accept(guard);
            }
        }
        if (isBelt(original) || isBelt(target)) {
            visitBeltNeighbors(edit.pos(), original, target, lookup, true, before, after,
                    pos -> visit.accept(lookup.apply(pos)));
        }
    }

    private static void visitBeltNeighbors(BlockPos pos, BlockState before, BlockState after,
            Function<BlockPos, Edit> lookup, boolean guards, BlockPos first, BlockPos second,
            Consumer<BlockPos> visit) {
        var previous = beltNeighbor(pos, before, false, lookup, true, guards);
        var next = beltNeighbor(pos, before, true, lookup, true, guards);
        var targetPrevious = beltNeighbor(pos, after, false, lookup, false, guards);
        var targetNext = beltNeighbor(pos, after, true, lookup, false, guards);
        if (previous != null && !previous.equals(first) && !previous.equals(second)) {
            visit.accept(previous);
        }
        if (next != null && !next.equals(first) && !next.equals(second)) {
            visit.accept(next);
        }
        if (targetPrevious != null && !targetPrevious.equals(previous) && !targetPrevious.equals(next)
                && !targetPrevious.equals(first) && !targetPrevious.equals(second)) {
            visit.accept(targetPrevious);
        }
        if (targetNext != null && !targetNext.equals(previous) && !targetNext.equals(next)
                && !targetNext.equals(first) && !targetNext.equals(second)) {
            visit.accept(targetNext);
        }
    }

    private static BlockPos beltNeighbor(BlockPos pos, BlockState state, boolean forward,
            Function<BlockPos, Edit> lookup, boolean before, boolean guards) {
        var neighbor = beltNeighbor(pos, state, forward);
        if (neighbor == null || lookup == null) {
            return neighbor;
        }

        var edit = lookup.apply(neighbor);
        if (edit == null || edit.onlyBiome() || guards && !edit.guard()) {
            return null;
        }
        var counterpart = before ? edit.before().image().state() : edit.target().state();
        return continuesBelt(state, counterpart, forward) ? neighbor : null;
    }

    public static void validate(List<BuildAction> actions) {
        var links = new LinkedHashMap<BlockPos, Edit>();
        for (var action : actions) {
            for (var edit : action.linkedEdits()) {
                if (partner(edit) != null && links.putIfAbsent(edit.pos(), edit) != null) {
                    throw new IllegalArgumentException("A linked cell has more than one writer at "
                            + edit.pos().toShortString());
                }
            }
        }

        var complete = completeness(links);
        for (var edit : links.values()) {
            if (!complete.test(edit)) {
                var detail = isBelt(edit.before().image().state()) || isBelt(edit.target().state())
                        ? ". Include every segment from start to end in this design, including removed segments."
                        : ". Include both halves with matching states in this design, including removed halves.";
                throw new IllegalArgumentException("Incomplete linked structure at " + edit.pos().toShortString()
                        + detail);
            }
        }
    }

    public static boolean complete(Edit edit, Map<BlockPos, Edit> batch) {
        return complete(edit, batch, null);
    }

    /** Reuse checked chains while validating multiple edits in one unchanged batch. */
    public static Predicate<Edit> completeness(Map<BlockPos, Edit> batch) {
        var checks = new BeltChecks();
        return edit -> complete(edit, batch, checks);
    }

    private static final class BeltChecks {
        private Set<BlockPos> before;
        private Set<BlockPos> after;
        private ArrayList<BlockPos> members;

        boolean complete(BlockPos pos, BlockState state, Map<BlockPos, Edit> batch, boolean original) {
            var known = original ? before : after;
            if (known != null && known.contains(pos)) {
                return true;
            }
            if (members == null) {
                members = new ArrayList<>();
            }

            members.clear();
            if (inspectBelt(pos, state, member -> batchState(batch, member, original), members) != null) {
                return false;
            }
            if (known == null) {
                known = new HashSet<>();
                if (original) {
                    before = known;
                } else {
                    after = known;
                }
            }
            known.addAll(members);
            return true;
        }
    }

    private static boolean complete(Edit edit, Map<BlockPos, Edit> batch, BeltChecks belts) {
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
        if (!completeBelt(edit.pos(), original, batch, true, belts)
                || !completeBelt(edit.pos(), next, batch, false, belts)) {
            return false;
        }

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

    private static boolean completeBelt(BlockPos pos, BlockState state, Map<BlockPos, Edit> batch, boolean original,
            BeltChecks checks) {
        if (!isBelt(state)) {
            return true;
        }
        return checks == null
                ? inspectBelt(pos, state, member -> batchState(batch, member, original), null) == null
                : checks.complete(pos, state, batch, original);
    }

    private static BlockState batchState(Map<BlockPos, Edit> batch, BlockPos member, boolean original) {
        var other = batch.get(member);
        if (other == null || other.onlyBiome()) {
            return null;
        }
        return original ? other.before().image().state() : other.target().state();
    }

    static boolean beltData(CompoundTag data, BlockPos start, int length, int index) {
        return data != null && data.contains("Length", Tag.TAG_ANY_NUMERIC) && data.getInt("Length") == length
                && data.contains("Index", Tag.TAG_ANY_NUMERIC) && data.getInt("Index") == index
                && data.getBoolean("IsController") == (index == 0)
                && NbtUtils.readBlockPos(data, "Controller").filter(start::equals).isPresent();
    }

    public static boolean isBelt(BlockState state) {
        return CREATE_BELT.equals(BuiltInRegistries.BLOCK.getKey(state.getBlock()));
    }

    public static BlockPos beltNeighbor(BlockPos pos, BlockState state, boolean forward) {
        if (!isBelt(state) || !state.hasProperty(BlockStateProperties.HORIZONTAL_FACING)) {
            return null;
        }

        var part = beltProperty(state, "part");
        return validPart(part) && !beltEnd(part, forward)
                ? beltStep(pos, state.getValue(BlockStateProperties.HORIZONTAL_FACING), beltProperty(state, "slope"),
                        forward)
                : null;
    }

    /**
     * Inspect a belt without loading chunks. The lookup supplies null only for unavailable cells, not loaded air.
     * Successful positions are ordered from the controller to the end; a failed walk exposes no partial positions.
     */
    public static BeltChain beltChain(BlockPos pos, BlockState state, Function<BlockPos, BlockState> lookup) {
        var members = new ArrayList<BlockPos>();
        var issue = inspectBelt(pos.immutable(), state, lookup, members);
        return issue == null
                ? new BeltChain(BeltStatus.COMPLETE, List.copyOf(members), null)
                : new BeltChain(issue.status(), List.of(), issue.at());
    }

    private static BeltIssue inspectBelt(BlockPos pos, BlockState state, Function<BlockPos, BlockState> lookup,
            List<BlockPos> members) {
        if (!isBelt(state) || !state.hasProperty(BlockStateProperties.HORIZONTAL_FACING)) {
            return new BeltIssue(BeltStatus.INCOMPLETE, pos);
        }

        var facing = state.getValue(BlockStateProperties.HORIZONTAL_FACING);
        var slope = beltProperty(state, "slope");
        var part = beltProperty(state, "part");
        if (!validPart(part)) {
            return new BeltIssue(BeltStatus.INCOMPLETE, pos);
        }

        if (members != null) {
            members.add(pos);
        }
        BeltIssue unloaded = null;
        int length = 1;
        boolean forward = false;
        while (true) {
            var cursor = pos;
            var currentPart = part;
            while (!beltEnd(currentPart, forward)) {
                var next = beltStep(cursor, facing, slope, forward);
                if (next == null || length == MAX_BELT_SEGMENTS) {
                    return new BeltIssue(BeltStatus.INCOMPLETE, cursor);
                }

                var other = lookup.apply(next);
                if (other == null) {
                    if (unloaded == null) {
                        unloaded = new BeltIssue(BeltStatus.UNLOADED, next);
                    }
                    break;
                }
                if (!continuesBelt(state, other, forward)) {
                    return new BeltIssue(BeltStatus.INCOMPLETE, next);
                }

                cursor = next;
                currentPart = beltProperty(other, "part");
                length++;
                if (members != null) {
                    members.add(cursor);
                }
            }
            if (forward) {
                return unloaded;
            }
            if (members != null) {
                Collections.reverse(members);
            }
            forward = true;
        }
    }

    private static BlockPos beltStep(BlockPos pos, Direction facing, String slope, boolean forward) {
        int step = forward ? 1 : -1;
        return switch (slope) {
            case "horizontal", "sideways" -> pos.relative(facing, step);
            case "upward" -> pos.offset(facing.getStepX() * step, step, facing.getStepZ() * step);
            case "downward" -> pos.offset(facing.getStepX() * step, -step, facing.getStepZ() * step);
            case "vertical" -> pos.above(facing.getAxisDirection().getStep() * step);
            default -> null;
        };
    }

    private static boolean continuesBelt(BlockState state, BlockState other, boolean forward) {
        if (other.getBlock() != state.getBlock()
                || other.getValue(BlockStateProperties.HORIZONTAL_FACING) != state
                        .getValue(BlockStateProperties.HORIZONTAL_FACING)
                || !beltProperty(state, "slope").equals(beltProperty(other, "slope"))) {
            return false;
        }

        var part = beltProperty(other, "part");
        return validPart(part) && !beltEnd(part, !forward);
    }

    private static boolean beltEnd(String part, boolean forward) {
        return part.equals(forward ? "end" : "start");
    }

    private static boolean validPart(String part) {
        return switch (part) {
            case "start", "middle", "pulley", "end" -> true;
            default -> false;
        };
    }

    private static String beltProperty(BlockState state, String name) {
        var property = state.getBlock().getStateDefinition().getProperty(name);
        return property == null ? "" : propertyName(state, property);
    }

    private static <T extends Comparable<T>> String propertyName(BlockState state, Property<T> property) {
        return property.getName(state.getValue(property));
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

        if (isBelt(state)) {
            return other.equals(beltNeighbor(pos, state, true)) && continuesBelt(state, counterpart, true)
                    || other.equals(beltNeighbor(pos, state, false)) && continuesBelt(state, counterpart, false);
        }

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
            return state.setValue(ChestBlock.TYPE, type.getOpposite()).equals(counterpart)
                    && counterpart.setValue(ChestBlock.TYPE, type).equals(state);
        }
        return false;
    }
}
