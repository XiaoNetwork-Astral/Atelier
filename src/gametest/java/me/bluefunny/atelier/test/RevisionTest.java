package me.bluefunny.atelier.test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.ShortTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
import net.minecraft.world.level.block.entity.BarrelBlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.entity.FurnaceBlockEntity;
import net.minecraft.world.level.block.piston.MovingPistonBlock;
import net.minecraft.world.level.block.piston.PistonMovingBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.level.storage.TagValueInput;

import me.bluefunny.atelier.edit.BlockImage;
import me.bluefunny.atelier.edit.BlockImage.EntityIssue;
import me.bluefunny.atelier.edit.BlockImage.EntityUnavailable;
import me.bluefunny.atelier.edit.BlockRevisions;
import me.bluefunny.atelier.edit.BuildAction;
import me.bluefunny.atelier.edit.NativeBatch.Edit;
import me.bluefunny.atelier.edit.ObservedBlock;
import me.bluefunny.atelier.edit.ObservedBlock.Fields;
import me.bluefunny.atelier.edit.PlayerEdit;
import me.bluefunny.atelier.server.StopReceiptTest;

public final class RevisionTest {
    private RevisionTest() {
    }

    public static void run(ServerLevel level) {
        BlockPos pos = new BlockPos(0, level.getMinY() + 4, 0);
        BlockPos neighbor = pos.east();
        BlockPos partner = neighbor.above();
        UUID author = UUID.randomUUID();
        PlayerEdit.by(author, Set.of(pos), () -> {
            if (!author.equals(PlayerEdit.author(pos)) || PlayerEdit.author(neighbor) != null) {
                throw new AssertionError("Player edit attribution escaped its target");
            }

            try {
                PlayerEdit.by(author, Set.of(neighbor), () -> {
                    if (PlayerEdit.author(pos) != null || !author.equals(PlayerEdit.author(neighbor))) {
                        throw new AssertionError("Nested player edit did not replace its target");
                    }

                    throw new IllegalStateException("scope test");
                });
            } catch (IllegalStateException expected) {
                if (!author.equals(PlayerEdit.author(pos)) || PlayerEdit.author(neighbor) != null) {
                    throw new AssertionError("Player edit scope was not restored after an exception");
                }
            }

            PlayerEdit.retarget(Set.of(neighbor, partner));
            if (PlayerEdit.author(pos) != null || !author.equals(PlayerEdit.author(neighbor))
                    || !author.equals(PlayerEdit.author(partner))) {
                throw new AssertionError("Actual placement targets did not replace the clicked target");
            }
            return null;
        });
        if (PlayerEdit.author(pos) != null || PlayerEdit.author(neighbor) != null
                || PlayerEdit.author(partner) != null) {
            throw new AssertionError("Player edit attribution leaked beyond its scope");
        }

        PlayerEdit.by(author, () -> {
            if (!author.equals(PlayerEdit.author(pos)) || !author.equals(PlayerEdit.author(neighbor))) {
                throw new AssertionError("Native batch attribution lost a direct write");
            }
            return null;
        });
        BlockState original = level.getBlockState(pos);
        BlockState neighborOriginal = level.getBlockState(neighbor);
        BlockState replacement = original.is(Blocks.STONE)
                ? Blocks.DIRT.defaultBlockState()
                : Blocks.STONE.defaultBlockState();

        try {
            long initial = BlockRevisions.at(level.getChunkAt(pos), pos);
            long neighborInitial = BlockRevisions.at(level.getChunkAt(neighbor), neighbor);
            level.setBlock(pos, replacement, 3);
            long changed = BlockRevisions.at(level.getChunkAt(pos), pos);
            if (changed == initial) {
                throw new AssertionError("Replacing a block did not change its revision");
            }

            level.setBlock(pos, original, 3);
            long restored = BlockRevisions.at(level.getChunkAt(pos), pos);
            if (restored == changed || restored == initial) {
                throw new AssertionError("Restoring a block did not advance its revision");
            }
            if (BlockRevisions.at(level.getChunkAt(neighbor), neighbor) != neighborInitial) {
                throw new AssertionError("Changing a block changed its neighbor revision");
            }

            level.setBlock(pos, original, 3);
            if (BlockRevisions.at(level.getChunkAt(pos), pos) != restored) {
                throw new AssertionError("A no-op write changed the revision");
            }
        } finally {
            level.setBlock(pos, original, 3);
            level.setBlock(neighbor, neighborOriginal, 3);
        }

        var fixture = new BlockPos(4, level.getMaxY() - 8, 4);
        observedFields(level, fixture);
        pistonFactory(level, fixture);
        furnaceRuntime(level, fixture);
        linkedGuardContinuity(level);
        StopReceiptTest.run(level.players().getFirst());
    }

    private static void linkedGuardContinuity(ServerLevel level) {
        var first = new BlockPos(15, level.getMaxY() - 20, 4);
        var second = first.east(16);
        var positions = List.of(first, first.east(), second, second.east());
        var originals = positions.stream().map(level::getBlockState).toList();
        if (originals.stream().anyMatch(state -> !state.isAir())) {
            throw new AssertionError("Linked guards require isolated empty cells");
        }

        var player = level.players().getFirst();
        var design = UUID.randomUUID();
        var chest = Blocks.CHEST.defaultBlockState().setValue(ChestBlock.FACING, Direction.NORTH);
        int flags = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE;
        var guard = first.east();
        var chunk = level.getChunkAt(guard);
        var section = chunk.getSection(chunk.getSectionIndex(guard.getY()));
        var biomes = section.getBiomes();
        int x = guard.getX() >> 2;
        int y = guard.getY() >> 2;
        int z = guard.getZ() >> 2;
        var previous = biomes.get(x & 3, y & 3, z & 3);
        var swapped = level.registryAccess().lookupOrThrow(Registries.BIOME)
                .getOrThrow(previous.is(Biomes.DESERT) ? Biomes.FOREST : Biomes.DESERT);
        try {
            var actions = new ArrayList<BuildAction>();
            for (var pos : List.of(first, second)) {
                level.setBlock(pos, chest.setValue(ChestBlock.TYPE, ChestType.LEFT), flags);
                level.setBlock(pos.east(), chest.setValue(ChestBlock.TYPE, ChestType.RIGHT), flags);
                var targetChunk = level.getChunkAt(pos);
                var entity = (ChestBlockEntity) level.getBlockEntity(pos);
                entity.setItem(0, new ItemStack(Items.DIAMOND));
                var target = ObservedBlock.read(targetChunk, pos).image();
                entity.setItem(0, ItemStack.EMPTY);
                var before = ObservedBlock.read(targetChunk, pos);
                var other = ObservedBlock.read(level.getChunkAt(pos.east()), pos.east());
                var action = new BuildAction(UUID.randomUUID(), player.getUUID(), "MCP@" + design, "link", 1,
                        List.of(new Edit(pos, before, target), new Edit(pos.east(), other, other.image())), Map.of());
                action.stage(design);
                actions.add(action);
            }

            section.fillBiomesFromNoise((bx, by, bz, sampler) -> bx == x && by == y && bz == z
                    ? swapped
                    : biomes.get(bx & 3, by & 3, bz & 3), null, x & ~3, y & ~3, z & ~3);
            section.fillBiomesFromNoise((bx, by, bz, sampler) -> biomes.get(bx & 3, by & 3, bz & 3),
                    null, x & ~3, y & ~3, z & ~3);
            var rebased = new HashMap<BlockPos, ObservedBlock>();
            var conflicts = new HashSet<BlockPos>();
            for (var action : actions) {
                action.validateRange(level, player, action.edits(), rebased, conflicts);
            }
            if (!rebased.isEmpty() || !conflicts.equals(Set.of(guard))) {
                throw new AssertionError("A restored local guard became rebasable or invalidated a different pair");
            }
            for (var pos : positions) {
                if (!((ChestBlockEntity) level.getBlockEntity(pos)).isEmpty()) {
                    throw new AssertionError("Guard preflight modified a live inventory");
                }
            }
        } finally {
            for (int i = 0; i < positions.size(); i++) {
                level.setBlock(positions.get(i), originals.get(i), flags | Block.UPDATE_SUPPRESS_DROPS);
            }
            section.fillBiomesFromNoise((bx, by, bz, sampler) -> biomes.get(bx & 3, by & 3, bz & 3),
                    null, x & ~3, y & ~3, z & ~3);
        }
    }

    private static void pistonFactory(ServerLevel level, BlockPos pos) {
        var original = level.getBlockState(pos);
        if (!original.isAir()) {
            throw new AssertionError("Piston factory fixture requires an empty cell");
        }

        var stone = Blocks.STONE.defaultBlockState();
        if (BlockImage.createEntity(pos, stone) != null) {
            throw new AssertionError("A regular block unexpectedly needed an entity");
        }

        var state = Blocks.MOVING_PISTON.defaultBlockState().setValue(MovingPistonBlock.FACING, Direction.EAST);
        if (!state.hasBlockEntity() || ((MovingPistonBlock) state.getBlock()).newBlockEntity(pos, state) != null) {
            throw new AssertionError("The vanilla moving piston should have entity state but no default factory");
        }
        try {
            BlockImage.createEntity(pos, state);
            throw new AssertionError("A moving piston was treated as a safe entity-free placement");
        } catch (EntityUnavailable expected) {
            if (expected.issue() != EntityIssue.UNKNOWN || !expected.getMessage().contains(pos.toShortString())) {
                throw new AssertionError("Unconfirmed factory result lacked the piston position", expected);
            }
        }

        int flags = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE | Block.UPDATE_SUPPRESS_DROPS;
        var chunk = level.getChunkAt(pos);
        try {
            level.setBlock(pos, state, flags);
            if (BlockImage.read(chunk, pos).entityIssue() != EntityIssue.MISSING) {
                throw new AssertionError("A moving piston without its runtime instance was treated as valid");
            }

            var moving = new PistonMovingBlockEntity(pos, state, stone, Direction.EAST, true, false);
            level.setBlockEntity(moving);
            if (BlockImage.liveEntity(chunk, pos, state) != moving || BlockImage.read(chunk, pos).data() == null) {
                throw new AssertionError("A genuine moving piston was rejected despite its live entity");
            }
        } finally {
            level.removeBlockEntity(pos);
            level.setBlock(pos, original, flags);
        }
    }

    private static void furnaceRuntime(ServerLevel level, BlockPos pos) {
        var original = level.getBlockState(pos);
        if (!original.isAir()) {
            throw new AssertionError("Furnace runtime fixture requires an empty cell");
        }

        var state = Blocks.FURNACE.defaultBlockState().setValue(BlockStateProperties.LIT, true);
        int flags = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE | Block.UPDATE_SUPPRESS_DROPS;
        var chunk = level.getChunkAt(pos);
        var lookup = level.registryAccess();
        try {
            level.setBlock(pos, state, flags);
            var furnace = (FurnaceBlockEntity) level.getBlockEntity(pos);
            var data = furnace.saveWithoutMetadata(lookup);
            data.putShort("lit_time_remaining", (short) 20);
            data.putShort("lit_total_time", (short) 20);
            var problems = new ProblemReporter.Collector();
            furnace.loadWithComponents(TagValueInput.create(problems, lookup, data));
            if (!problems.isEmpty()) {
                throw new AssertionError("Could not initialize the burning furnace");
            }

            var before = ObservedBlock.read(chunk, pos);
            var version = ObservedBlock.version(chunk, pos);
            AbstractFurnaceBlockEntity.serverTick(level, pos, state, furnace);
            var after = ObservedBlock.read(chunk, pos);
            if (!(after.image().data().get("lit_time_remaining") instanceof ShortTag remaining)
                    || remaining.value() != 19 || !version.current(pos)
                    || !before.matches(chunk, pos, Fields.STATE) || before.matches(chunk, pos, Fields.BLOCK)) {
                throw new AssertionError("Furnace countdown was not detected independently of the dirty revision");
            }
        } finally {
            level.setBlock(pos, original, flags);
        }
    }

    private static void observedFields(ServerLevel level, BlockPos pos) {
        var original = level.getBlockState(pos);
        if (!original.isAir()) {
            throw new AssertionError("Revision fixture requires an empty cell");
        }

        var chunk = level.getChunkAt(pos);
        var section = chunk.getSection(chunk.getSectionIndex(pos.getY()));
        var biomes = section.getBiomes();
        int x = pos.getX() >> 2;
        int y = pos.getY() >> 2;
        int z = pos.getZ() >> 2;
        var originalBiome = biomes.get(x & 3, y & 3, z & 3);
        var replacement = level.registryAccess().lookupOrThrow(Registries.BIOME)
                .getOrThrow(originalBiome.is(Biomes.DESERT) ? Biomes.FOREST : Biomes.DESERT);
        try {
            level.setBlock(pos, Blocks.BARREL.defaultBlockState(), 2);
            var barrel = (BarrelBlockEntity) level.getBlockEntity(pos);
            var empty = ObservedBlock.read(chunk, pos);
            var version = ObservedBlock.version(chunk, pos);
            if (BlockImage.liveEntity(chunk, pos, empty.image().state()) != barrel || empty.image().data() == null) {
                throw new AssertionError("An installed barrel did not expose its contents");
            }

            var detached = (BarrelBlockEntity) BlockImage.createEntity(pos, empty.image().state());
            detached.setLevel(level);
            detached.setItem(0, new ItemStack(Items.EMERALD));
            if (!version.current(pos) || !empty.matches(chunk, pos, Fields.ALL) || !barrel.isEmpty()) {
                throw new AssertionError("A detached barrel invalidated or mutated the installed barrel");
            }
            section.fillBiomesFromNoise((bx, by, bz, sampler) -> bx == x && by == y && bz == z
                    ? replacement
                    : biomes.get(bx & 3, by & 3, bz & 3), null, x & ~3, y & ~3, z & ~3);
            if (!empty.matches(chunk, pos, Fields.BLOCK) || empty.matches(chunk, pos, Fields.ALL)
                    || version.current(pos)) {
                throw new AssertionError("Biome change did not distinguish block observation from exact revision");
            }

            var painted = ObservedBlock.read(chunk, pos);
            barrel.setItem(0, new ItemStack(Items.DIAMOND));
            if (!painted.matches(chunk, pos, Fields.STATE | Fields.BIOME)
                    || painted.matches(chunk, pos, Fields.BLOCK)) {
                throw new AssertionError("Inventory edit did not invalidate content observations only");
            }

            barrel.setItem(0, ItemStack.EMPTY);
            if (!painted.image().equals(ObservedBlock.read(chunk, pos).image())
                    || painted.matches(chunk, pos, Fields.BLOCK)) {
                throw new AssertionError("Restoring inventory contents hid an intervening edit");
            }

            var restored = ObservedBlock.read(chunk, pos);
            level.removeBlockEntity(pos);
            long removed = BlockRevisions.at(chunk, pos);
            try {
                BlockImage.liveEntity(chunk, pos, restored.image().state());
                throw new AssertionError("A genuinely missing barrel entity was accepted");
            } catch (EntityUnavailable expected) {
                if (expected.issue() != EntityIssue.MISSING || !expected.getMessage().contains(pos.toShortString())) {
                    throw new AssertionError("Missing barrel did not report its coordinates", expected);
                }
            }
            if (!restored.matches(chunk, pos, Fields.STATE) || restored.matches(chunk, pos, Fields.BLOCK)
                    || BlockImage.read(chunk, pos).entityIssue() != EntityIssue.MISSING
                    || chunk.getBlockEntities().containsKey(pos) || BlockRevisions.at(chunk, pos) != removed) {
                throw new AssertionError("Reading a missing barrel repaired it or treated its contents as known");
            }
        } finally {
            level.setBlock(pos, original, 2);
            section.fillBiomesFromNoise((bx, by, bz, sampler) -> biomes.get(bx & 3, by & 3, bz & 3),
                    null, x & ~3, y & ~3, z & ~3);
        }
    }
}
