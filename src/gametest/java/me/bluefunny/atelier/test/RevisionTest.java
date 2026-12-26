package me.bluefunny.atelier.test;

import java.util.Set;
import java.util.UUID;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import me.bluefunny.atelier.edit.BlockRevisions;
import me.bluefunny.atelier.edit.PlayerEdit;
import me.bluefunny.atelier.server.StopReceiptTest;

public final class RevisionTest {
    private RevisionTest() {
    }

    public static void run(ServerLevel level) {
        BlockPos pos = new BlockPos(0, level.getMinY() + 4, 0);
        BlockPos neighbor = pos.east();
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

            PlayerEdit.allow(neighbor);
            if (!author.equals(PlayerEdit.author(neighbor))) {
                throw new AssertionError("Actual placement target was not added to the player scope");
            }
            return null;
        });
        if (PlayerEdit.author(pos) != null) {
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

        StopReceiptTest.run(level.players().getFirst());
    }
}
