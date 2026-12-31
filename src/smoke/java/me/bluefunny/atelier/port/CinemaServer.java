package me.bluefunny.atelier.port;

import static me.bluefunny.atelier.port.CinemaSite.ALTERED;
import static me.bluefunny.atelier.port.CinemaSite.BLOCKS;
import static me.bluefunny.atelier.port.CinemaSite.MAX;
import static me.bluefunny.atelier.port.CinemaSite.MIN;
import static me.bluefunny.atelier.port.PortChecks.BUILDER;
import static me.bluefunny.atelier.port.PortChecks.OBSERVER;
import static me.bluefunny.atelier.port.PortChecks.require;

import java.util.StringJoiner;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.state.BlockState;

/** The dedicated server checks actual chunks independently of the client's build parts and tool counts. */
final class CinemaServer {
    private static final Logger LOGGER = LoggerFactory.getLogger("AtelierPortServer");
    private static final Material[] MATERIALS = Material.values();
    private Stage stage = Stage.START;
    private CinemaEntityWorld entities;
    private int built;

    enum Stage {
        START,
        OLD_ROUND_TRIP,
        LOAD_SITE,
        PRESENT,
        BUILD,
        INTERVENTION,
        UNDO,
        CLIENT_READBACK
    }

    Stage stage() {
        return stage;
    }

    boolean tick(ServerLevel level, ServerPlayer builder, ServerPlayer observer) {
        switch (stage) {
            case START -> {
                signalBoth("round-trip");
                stage = Stage.OLD_ROUND_TRIP;
            }
            case OLD_ROUND_TRIP -> {
                if (bothReached("round-trip-observed")) {
                    move(builder, CinemaSite.BUILDER_STATION);
                    move(observer, CinemaSite.OBSERVER_STATION);
                    stage = Stage.LOAD_SITE;
                }
            }
            case LOAD_SITE -> {
                if (chunksLoaded(level) && CinemaEntityWorld.ready(level)) {
                    verify(level, WorldState.EMPTY, "initial");
                    entities = new CinemaEntityWorld(level);
                    stage = Stage.PRESENT;
                }
            }
            case PRESENT -> {
                if (entities != null) {
                    if (!entities.tick(level, observer)) {
                        return false;
                    }
                    entities = null;
                    LOGGER.info("Atelier cinema entity approvals and rollback passed");
                }
                if (CinemaSite.reached(BUILDER, "presented")) {
                    verify(level, WorldState.EMPTY, "before approval");
                    CinemaSite.signal(BUILDER, "approve");
                    stage = Stage.BUILD;
                }
            }
            case BUILD -> {
                if (CinemaSite.reached(BUILDER, "native-complete")) {
                    built = verify(level, WorldState.BUILT, "approved");
                    move(observer, CinemaSite.INTERVENTION_STATION);
                    // Supply a creative hotbar item; only the observer's native break/place packets edit the world.
                    observer.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.EMERALD_BLOCK));
                    CinemaSite.signal(OBSERVER, "intervene");
                    stage = Stage.INTERVENTION;
                }
            }
            case INTERVENTION -> {
                if (CinemaSite.reached(OBSERVER, "intervened")) {
                    verify(level, WorldState.EDITED, "observer changed one wall block");
                    CinemaSite.signal(BUILDER, "undo");
                    stage = Stage.UNDO;
                }
            }
            case UNDO -> {
                if (CinemaSite.reached(BUILDER, "native-undo")) {
                    int retained = verify(level, WorldState.RESTORED, "undo readback");
                    LOGGER.info("Atelier cinema undo restored {} blocks and retained {} peer block",
                            built - retained, retained);
                    signalBoth("restored");
                    stage = Stage.CLIENT_READBACK;
                }
            }
            case CLIENT_READBACK -> {
                if (bothReached("cleanup-observed")) {
                    return true;
                }
            }
        }
        return false;
    }

    private static void move(ServerPlayer player, BlockPos pos) {
        require(player.isCreative(), "Atelier cinema requires both disposable players in creative mode");
        player.teleportTo(pos.getX() + .5, pos.getY(), pos.getZ() + .5);
    }

    private static boolean chunksLoaded(ServerLevel level) {
        for (int z = (MIN.getZ() - 1) & ~15; z <= MAX.getZ() + 1; z += 16) {
            for (int x = (MIN.getX() - 1) & ~15; x <= MAX.getX() + 1; x += 16) {
                if (!level.hasChunkAt(new BlockPos(x, MIN.getY(), z))) {
                    return false;
                }
            }
        }
        return true;
    }

    private static int verify(ServerLevel level, WorldState world, String phase) {
        require(chunksLoaded(level), "Atelier cinema lost a chunk during " + phase);
        int[] counts = new int[MATERIALS.length];
        int xmin = Integer.MAX_VALUE, ymin = Integer.MAX_VALUE, zmin = Integer.MAX_VALUE;
        int xmax = Integer.MIN_VALUE, ymax = Integer.MIN_VALUE, zmax = Integer.MIN_VALUE;
        int chunks = 0;
        var pos = new BlockPos.MutableBlockPos();
        // Scan the contiguous apron and natural floor too, not only the occupied coordinates of the design.
        for (int z = -1; z <= 45; z++) {
            for (int x = -1; x <= 49; x++) {
                for (int y = -2; y <= 21; y++) {
                    pos.set(MIN.getX() + x, MIN.getY() + y, MIN.getZ() + z);
                    var expected = world.peerBlock && pos.equals(ALTERED)
                            ? Material.PEER
                            : y == -2 ? Material.GROUND : world.cinema ? design(x, y, z) : Material.AIR;
                    var actual = level.getBlockState(pos);
                    if (actual != expected.state) {
                        throw new AssertionError("Atelier cinema " + phase + " at " + pos.toShortString()
                                + ": expected " + expected.state + ", found " + actual);
                    }
                    if (expected == Material.AIR || expected == Material.GROUND) {
                        continue;
                    }
                    counts[expected.ordinal()]++;
                    xmin = Math.min(xmin, x);
                    ymin = Math.min(ymin, y);
                    zmin = Math.min(zmin, z);
                    xmax = Math.max(xmax, x);
                    ymax = Math.max(ymax, y);
                    zmax = Math.max(zmax, z);
                    chunks |= 1 << (4 * (z >> 4) + (x >> 4));
                }
            }
        }
        int total = 0;
        var materials = new StringJoiner(", ");
        for (var material : MATERIALS) {
            int expected = material == Material.PEER
                    ? (world.peerBlock ? 1 : 0)
                    : world.cinema ? material.builtCount : 0;
            if (material == Material.WALL && world == WorldState.EDITED) {
                expected--;
            }
            int found = counts[material.ordinal()];
            require(found == expected, "Atelier cinema " + phase + " " + material + ": " + found + " != " + expected);
            total += found;
            if (found > 0) {
                materials.add(material + "=" + found);
            }
        }
        int chunkCount = Integer.bitCount(chunks);
        var min = total == 0 ? null : CinemaSite.at(xmin, ymin, zmin);
        var max = total == 0 ? null : CinemaSite.at(xmax, ymax, zmax);
        if (world.cinema) {
            require(total == BLOCKS && chunkCount == 12 && MIN.equals(min) && MAX.equals(max),
                    "Atelier cinema footprint does not span the full 49 by 45 site in twelve chunks");
        } else if (world.peerBlock) {
            require(total == 1 && chunkCount == 1 && ALTERED.equals(min) && ALTERED.equals(max),
                    "Atelier cinema did not leave exactly the observer's intervention");
        }
        LOGGER.info("Atelier cinema {}: {} blocks, {} chunks, bounds {} to {} [{}]",
                phase, total, chunkCount, min, max, materials);
        return total;
    }

    private static Material design(int x, int y, int z) {
        if (!between(x, 0, 48) || !between(z, 0, 44) || !between(y, 0, 20)) {
            return Material.AIR;
        }
        if (y == 0) {
            return Material.FLOOR;
        }
        if (y == 20) {
            return Material.ROOF;
        }
        int wingX = Math.min(x, 48 - x);
        if (wingX == 0 || z == 0 || z == 44 && (y >= 5 || wingX < 22)) {
            return Material.WALL;
        }
        if (y == 19 && (z == 4 || z == 12 || z == 20 || z == 28 || z == 36 || z == 40)) {
            return Material.RIB;
        }
        if (y == 18 && wingX == 4 && between(z, 3, 41)) {
            return Material.LIGHT;
        }
        if (z == 1 && wingX >= 6 && between(y, 4, 16)) {
            return wingX == 6 || y == 4 || y == 16 ? Material.FRAME : Material.SCREEN;
        }
        if (y == 1 && wingX >= 8 && between(z, 2, 7)) {
            return Material.STAGE;
        }
        if (wingX <= 5) {
            if (y == 1 && between(z, 6, 38)) {
                return wingX == 3 && between(z, 8, 36) ? Material.LIGHT : Material.WING;
            }
            if (wingX == 2 && between(y, 2, 5) && (z == 10 || z == 18 || z == 26 || z == 34)) {
                return Material.PILLAR;
            }
            if (wingX == 5 && y == 2 && (between(z, 10, 16) || between(z, 19, 24)
                    || between(z, 27, 32) || between(z, 35, 38))) {
                return Material.RAIL;
            }
        } else if (between(z, 12, 36)) {
            int tier = 1 + (z - 12) / 5;
            int row = (z - 12) % 5;
            if (wingX >= 22 && y == tier && row == 0) {
                return Material.AISLE_UP;
            }
            if (wingX < 22 && y == tier + 1 && row == 2) {
                return Material.SEAT;
            }
            if (y <= tier) {
                return Material.TIER;
            }
        } else if (wingX >= 22 && between(z, 37, 40)) {
            int height = 41 - z;
            if (y <= height) {
                return y == height ? Material.AISLE_DOWN : Material.TIER;
            }
        }
        return Material.AIR;
    }

    private static boolean between(int n, int min, int max) {
        return n >= min && n <= max;
    }

    private static void signalBoth(String phase) {
        CinemaSite.signal(BUILDER, phase);
        CinemaSite.signal(OBSERVER, phase);
    }

    private static boolean bothReached(String phase) {
        return CinemaSite.reached(BUILDER, phase) && CinemaSite.reached(OBSERVER, phase);
    }

    private enum WorldState {
        EMPTY(false, false),
        BUILT(true, false),
        EDITED(true, true),
        RESTORED(false, true);

        final boolean cinema;
        final boolean peerBlock;

        WorldState(boolean cinema, boolean peerBlock) {
            this.cinema = cinema;
            this.peerBlock = peerBlock;
        }
    }

    private enum Material {
        AIR(Blocks.AIR, 0),
        GROUND(Blocks.GRASS_BLOCK, 0),
        FLOOR(Blocks.POLISHED_DEEPSLATE, 2205),
        WALL("black_concrete", 3476),
        ROOF(Blocks.DEEPSLATE_TILES, 2205),
        RIB(Blocks.POLISHED_BLACKSTONE, 282),
        STAGE(Blocks.SMOOTH_STONE, 198),
        FRAME("gray_wool", 96),
        SCREEN("white_concrete", 385),
        TIER("gray_concrete", 2780),
        AISLE_UP(Blocks.POLISHED_BLACKSTONE_STAIRS, Direction.SOUTH, 25),
        AISLE_DOWN(Blocks.POLISHED_BLACKSTONE_STAIRS, Direction.NORTH, 20),
        SEAT(Blocks.CRIMSON_STAIRS, Direction.SOUTH, 160),
        WING("cyan_concrete", 272),
        LIGHT(Blocks.SEA_LANTERN, 136),
        PILLAR(Blocks.QUARTZ_PILLAR, 32),
        RAIL(Blocks.TINTED_GLASS, 46),
        PEER(Blocks.EMERALD_BLOCK, 0);

        final BlockState state;
        final int builtCount;

        Material(String id, int count) {
            this(BuiltInRegistries.BLOCK.getValue(Identifier.withDefaultNamespace(id)), count);
        }

        Material(Block block, int count) {
            this(block.defaultBlockState(), count);
        }

        Material(Block block, Direction facing, int count) {
            this(block.defaultBlockState().setValue(StairBlock.FACING, facing), count);
        }

        Material(BlockState state, int count) {
            this.state = state;
            this.builtCount = count;
        }
    }
}
