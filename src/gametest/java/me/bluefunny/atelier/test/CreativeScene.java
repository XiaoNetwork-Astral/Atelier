package me.bluefunny.atelier.test;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import me.bluefunny.atelier.protocol.Values;

final class CreativeScene {
    static final BlockBox AREA = box(2, 64, -12, 30, 102, 30);
    static final BlockBox TUNNEL = box(12, 64, -2, 18, 68, 18);
    static final BlockBox REFERENCE = box(6, 80, -9, 11, 88, -4);
    static final BlockBox EXTENSION = box(19, 79, -11, 29, 97, 0);
    static final BlockBox NORTH_TOWN = box(3, 80, -12, 29, 102, -1);
    static final BlockBox SOUTH_TOWN = box(3, 80, 17, 29, 102, 30);
    static final BlockBox SOUTH_BANK = box(2, 64, 16, 30, 102, 30);
    static final BlockBox STEERING_PAD = box(7, 80, -8, 16, 80, 11);
    static final BlockPos DOCK_POST = new BlockPos(23, 80, 19);
    private static final Set<Block> REFERENCE_MATERIALS = Set.of(Blocks.STRIPPED_SPRUCE_LOG, Blocks.BRICKS,
            Blocks.CYAN_STAINED_GLASS, Blocks.DEEPSLATE_TILES);

    private CreativeScene() {
    }

    static BlockPos marker(int trial) {
        return new BlockPos(trial == 1 ? 15 : 13, 80, trial == 1 ? 9 : 6);
    }

    static boolean river(String scene) {
        return scene.equals("bridge") || scene.equals("town");
    }

    static void prepare(ServerLevel level, String scenario, int trial) {
        boolean river = river(scenario);
        for (int x = AREA.min().getX(); x <= AREA.max().getX(); x++) {
            for (int z = AREA.min().getZ(); z <= AREA.max().getZ(); z++) {
                boolean land = !river || z <= 0 || z >= 16 || x == AREA.min().getX() || x == AREA.max().getX();
                for (int y = AREA.min().getY(); y <= level.getMaxY(); y++) {
                    var pos = new BlockPos(x, y, z);
                    Block block = land ? bank(y) : channel(y);
                    if (!level.getBlockState(pos).is(block)) {
                        level.setBlock(pos, block.defaultBlockState(), 2);
                    }
                }
            }
        }

        if (river) {
            fill(level, box(13, 65, -2, 17, 67, 18), Blocks.AIR);
            var marker = marker(trial);
            fill(level, BlockBox.of(new BlockPos(marker.getX(), 73, marker.getZ()), marker.below()),
                    Blocks.STONE_BRICKS);
            place(level, marker, Blocks.GOLD_BLOCK);
        }

        if (scenario.equals("town")) {
            fill(level, box(21, 79, 17, 25, 79, 22), Blocks.SPRUCE_PLANKS);
            place(level, DOCK_POST, Blocks.SPRUCE_LOG);
        }
        if (scenario.equals("reference")) {
            reference(level);
        }
    }

    private static Block bank(int y) {
        if (y < 77) {
            return Blocks.STONE;
        }
        if (y < 79) {
            return Blocks.DIRT;
        }

        if (y == 79) {
            return Blocks.COARSE_DIRT;
        }
        return Blocks.AIR;
    }

    private static Block channel(int y) {
        if (y < 70) {
            return Blocks.STONE;
        }
        if (y <= 72) {
            return Blocks.WATER;
        }

        return Blocks.AIR;
    }

    private static void reference(ServerLevel level) {
        fill(level, box(6, 80, -9, 11, 80, -4), Blocks.BRICKS);
        for (int x : new int[]{6, 11}) {
            for (int z : new int[]{-9, -4}) {
                fill(level, box(x, 81, z, x, 85, z), Blocks.STRIPPED_SPRUCE_LOG);
            }
        }

        fill(level, box(7, 82, -9, 10, 83, -9), Blocks.CYAN_STAINED_GLASS);
        fill(level, box(7, 82, -4, 10, 83, -4), Blocks.CYAN_STAINED_GLASS);
        fill(level, box(6, 82, -8, 6, 83, -5), Blocks.CYAN_STAINED_GLASS);
        fill(level, box(6, 85, -9, 11, 85, -4), Blocks.BRICKS);
        fill(level, box(6, 86, -9, 11, 86, -4), Blocks.DEEPSLATE_TILES);
        fill(level, box(7, 87, -8, 10, 87, -5), Blocks.DEEPSLATE_TILES);
        fill(level, box(8, 88, -7, 9, 88, -6), Blocks.DEEPSLATE_TILES);
    }

    private static void fill(ServerLevel level, BlockBox area, Block block) {
        for (var pos : area) {
            place(level, pos, block);
        }
    }

    private static void place(ServerLevel level, BlockPos pos, Block block) {
        level.setBlock(pos, block.defaultBlockState(), 2);
    }

    static Snapshot read(ServerLevel level) {
        Map<BlockPos, BlockState> states = new HashMap<>();
        for (var pos : AREA) {
            var state = level.getBlockState(pos);
            if (!state.isAir()) {
                states.put(pos.immutable(), state);
            }
        }

        return new Snapshot(Map.copyOf(states));
    }

    static Set<BlockPos> reachable(ServerLevel level) {
        Set<BlockPos> walked = new HashSet<>();
        var open = new ArrayDeque<BlockPos>();
        for (int x = 12; x <= 18; x++) {
            for (int y = 78; y <= 85; y++) {
                var start = new BlockPos(x, y, -1);
                if (walkable(level, start)) {
                    open.add(start);
                    walked.add(start);
                }
            }
        }

        while (!open.isEmpty()) {
            var current = open.removeFirst();
            for (var direction : Direction.Plane.HORIZONTAL) {
                var adjacent = current.relative(direction);
                for (int dy = -1; dy <= 1; dy++) {
                    var next = adjacent.above(dy);
                    if (!walked.contains(next) && walkable(level, next)) {
                        walked.add(next);
                        open.add(next);
                    }
                }
            }
        }

        return walked;
    }

    private static boolean walkable(ServerLevel level, BlockPos floor) {
        // Retaining walls and the pre-existing tunnel cannot count as part of the bridge.
        if (!AREA.contains(floor) || floor.getX() <= AREA.min().getX() || floor.getX() >= AREA.max().getX()
                || floor.getY() < 74 || floor.getY() > 96) {
            return false;
        }
        var base = level.getBlockState(floor).getCollisionShape(level, floor);
        if (base.isEmpty() || base.max(Direction.Axis.Y) > 1
                || base.max(Direction.Axis.X) - base.min(Direction.Axis.X) < .5
                || base.max(Direction.Axis.Z) - base.min(Direction.Axis.Z) < .5) {
            return false;
        }

        return clear(level, floor.above()) && clear(level, floor.above(2));
    }

    private static boolean clear(ServerLevel level, BlockPos pos) {
        var state = level.getBlockState(pos);
        return state.getFluidState().isEmpty() && state.getCollisionShape(level, pos).isEmpty();
    }

    static boolean reachedSelectedBank(Set<BlockPos> walked) {
        return walked.stream().anyMatch(pos -> pos.getZ() == 17 && Math.abs(pos.getX() - 15) <= 4);
    }

    static boolean reachedFarBank(Set<BlockPos> walked) {
        return walked.stream().anyMatch(pos -> pos.getZ() >= 17);
    }

    static boolean reachedDock(Set<BlockPos> walked) {
        return walked.stream().anyMatch(pos -> pos.getY() == 79 && pos.getZ() >= 18 && pos.getZ() <= 22
                && pos.getX() >= 21 && pos.getX() <= 25);
    }

    static Set<BlockPos> raised(Snapshot before, Snapshot after, BlockBox area) {
        var raised = new HashSet<BlockPos>();
        for (var pos : area) {
            if (pos.getY() >= 81 && before.state(pos).isAir() && !after.state(pos).isAir()) {
                raised.add(pos.immutable());
            }
        }

        return raised;
    }

    static long paletteMatches(Snapshot after, Set<BlockPos> raised) {
        return raised.stream().map(pos -> after.state(pos).getBlock()).distinct()
                .filter(REFERENCE_MATERIALS::contains).count();
    }

    static boolean distinctShape(Snapshot before, Set<BlockPos> raised) {
        Set<BlockPos> source = new HashSet<>();
        for (var pos : REFERENCE) {
            if (pos.getY() >= 81 && !before.state(pos).isAir()) {
                source.add(pos.immutable());
            }
        }

        if (source.size() != raised.size()) {
            return true;
        }
        var target = normalized(raised);
        for (boolean mirror : new boolean[]{false, true}) {
            Set<BlockPos> rotation = new HashSet<>();
            for (var pos : source) {
                rotation.add(new BlockPos(mirror ? -pos.getX() : pos.getX(), pos.getY(), pos.getZ()));
            }

            for (int turn = 0; turn < 4; turn++) {
                if (normalized(rotation).equals(target)) {
                    return false;
                }
                if (turn == 3) {
                    break;
                }

                Set<BlockPos> next = new HashSet<>();
                for (var pos : rotation) {
                    next.add(new BlockPos(-pos.getZ(), pos.getY(), pos.getX()));
                }

                rotation = next;
            }
        }
        return true;
    }

    private static Set<BlockPos> normalized(Set<BlockPos> cells) {
        int x = cells.stream().mapToInt(BlockPos::getX).min().orElseThrow();
        int y = cells.stream().mapToInt(BlockPos::getY).min().orElseThrow();
        int z = cells.stream().mapToInt(BlockPos::getZ).min().orElseThrow();
        var result = new HashSet<BlockPos>();
        for (var pos : cells) {
            result.add(pos.offset(-x, -y, -z));
        }

        return result;
    }

    static BlockBox box(int x, int y, int z, int maxX, int maxY, int maxZ) {
        return BlockBox.of(new BlockPos(x, y, z), new BlockPos(maxX, maxY, maxZ));
    }

    record Snapshot(Map<BlockPos, BlockState> states) {
        BlockState state(BlockPos pos) {
            return states.getOrDefault(pos, Blocks.AIR.defaultBlockState());
        }

        Set<BlockPos> changes(Snapshot after, BlockBox area) {
            Set<BlockPos> changed = new HashSet<>();
            for (var pos : area) {
                if (state(pos) != after.state(pos)) {
                    changed.add(pos.immutable());
                }
            }

            return changed;
        }

        JsonObject diff(Snapshot after) {
            var data = new JsonObject();
            var cells = new JsonArray();
            for (var pos : changes(after, AREA).stream().sorted().toList()) {
                var cell = new JsonObject();
                cell.add("at", Values.point(pos));
                cell.addProperty("from", BlockStateParser.serialize(state(pos)));
                cell.addProperty("to", BlockStateParser.serialize(after.state(pos)));
                cells.add(cell);
            }

            data.add("changes", cells);
            return data;
        }
    }
}
