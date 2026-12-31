package me.bluefunny.atelier.server;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.stream.Stream;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import me.bluefunny.atelier.protocol.Values;

/** Exercise live neighbor updates in the workflow's disposable game world. */
public final class UpdateProbe {
    private enum Stage {
        UNCLAIMED("A writable claim"),
        PARTIAL_CLAIM("Missing writable claim"),
        READ_ONLY("read-only"),
        PRIVATE_BATCH("Private selection"),
        WORLD_BOUNDS("build height"),
        POINT(null),
        RADIUS(null),
        SINGLE_BOX(null),
        SUB_BOX(null),
        FULL_BOX(null),
        PRIVATE_CHAIN(null),
        UNLOADED("No loaded data"),
        LOADED_CONTROL(null);

        final String rejection;

        Stage(String rejection) {
            this.rejection = rejection;
        }
    }

    private record Attempt(JsonObject bounds, int notified, List<BlockPos> removed, List<BlockPos> unchanged,
            List<BlockPos> outside) {
        Attempt(JsonObject bounds, List<BlockPos> removed, List<BlockPos> unchanged) {
            this(bounds, removed.size(), removed, unchanged, List.of());
        }
    }

    private static final Stage[] STAGES = Stage.values();
    private static final int FLAGS = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE;
    private final UUID task = UUID.randomUUID();
    private final UUID conversation = UUID.randomUUID();
    private final Map<BlockPos, BlockState> originals = new LinkedHashMap<>();
    private final Map<BlockPos, BlockState> unchanged = new LinkedHashMap<>();
    private int index;
    private Worksite site;
    private BlockPos base;
    private BlockPos edge;
    private BlockPos cold;
    private boolean masked;
    private Attempt attempt;
    private CompletableFuture<JsonObject> pending;

    public UpdateProbe() {
    }

    public boolean step(ServerLevel level, ServerPlayer player) {
        if (index == STAGES.length) {
            return true;
        }
        var stage = STAGES[index];
        try {
            if (site == null) {
                var access = SelectionAccess.current(level);
                require(access.hidden().isEmpty() && access.readOnly().isEmpty(), "Expected a fresh workflow world");
                base = new BlockPos((player.getBlockX() & ~15) + 8, 180, (player.getBlockZ() & ~15) + 8);
                site = new Worksite(player);
            }
            if (pending == null) {
                start(level, player, stage);
            }
            if (!pending.isDone()) {
                site.tick();
            }
            if (stage == Stage.UNLOADED) {
                checkCold(level);
            }
            if (!pending.isDone()) {
                return false;
            }
            verify(level, stage);
            reset(level, player);
            pending = null;
            if (++index == STAGES.length) {
                site.clearClaims();
                return true;
            }
            return false;
        } catch (RuntimeException | AssertionError problem) {
            var failure = new AssertionError("Live update failed at " + stage, problem);
            try {
                if (site != null) {
                    site.stop("End live update probe");
                    site.clearClaims();
                }
                reset(level, player);
            } catch (RuntimeException | AssertionError cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    private void start(ServerLevel level, ServerPlayer player, Stage stage) {
        var full = BlockBox.of(base.offset(-3, -2, -3), base.offset(3, 2, 3));
        var west = base.west(2);
        var east = base.east(2);
        var high = new BlockPos(base.getX(), level.getMaxBuildHeight() - 3, base.getZ());
        var claim = switch (stage) {
            case UNCLAIMED -> null;
            case PARTIAL_CLAIM -> BlockBox.of(west, east.west());
            case WORLD_BOUNDS -> BlockBox.of(high);
            case UNLOADED -> unloadedEdge(level);
            case LOADED_CONTROL -> BlockBox.of(edge);
            default -> full;
        };
        if (claim != null) {
            claim(player, claim);
        }
        var neighbor = base.east();
        if (stage == Stage.READ_ONLY || stage == Stage.PRIVATE_BATCH || stage == Stage.PRIVATE_CHAIN) {
            masked = true;
            install(level, player, stage == Stage.PRIVATE_CHAIN ? neighbor : stage == Stage.PRIVATE_BATCH ? east : null,
                    stage == Stage.READ_ONLY ? east : null);
        }
        var sentinel = List.of(base.south(5));
        attempt = switch (stage) {
            case UNCLAIMED, PARTIAL_CLAIM, READ_ONLY, PRIVATE_BATCH ->
                new Attempt(box(west, east), List.of(), List.of(west, east));
            case WORLD_BOUNDS -> new Attempt(box(high, high.above(4)), List.of(), List.of(high));
            case POINT -> new Attempt(point(base), 1, List.of(base, neighbor), sentinel, List.of(neighbor));
            case RADIUS -> {
                var args = point(base);
                args.addProperty("radius", 1);
                yield new Attempt(args, List.of(base.offset(-1, -1, -1), base.offset(1, 1, 1)),
                        List.of(base.offset(2, -2, 0)));
            }
            case SINGLE_BOX -> new Attempt(box(base, base), List.of(base), List.of(base.east(3)));
            case SUB_BOX -> {
                var min = base.offset(-2, 0, -1);
                var max = base.offset(2, 1, 1);
                yield new Attempt(box(min, max), List.of(min, base, max), List.of(base.offset(0, -2, 2)));
            }
            case FULL_BOX -> new Attempt(Values.box(full), List.of(full.min(), full.max()), sentinel);
            case PRIVATE_CHAIN -> new Attempt(point(base), 1, List.of(base, neighbor, base.west()), sentinel,
                    List.of(base.west()));
            case UNLOADED -> new Attempt(box(edge, cold), List.of(), List.of(edge));
            case LOADED_CONTROL -> new Attempt(point(edge), List.of(edge), List.of());
        };
        var wires = Stream.concat(attempt.removed().stream(), attempt.unchanged().stream()).toList();
        // A real neighbor notification breaks these wires; removing support silently does not.
        wires.forEach(pos -> place(level, pos.below(), Blocks.STONE));
        wires.forEach(pos -> place(level, pos, Blocks.REDSTONE_WIRE));
        wires.forEach(pos -> require(level.setBlock(pos.below(), Blocks.AIR.defaultBlockState(), FLAGS),
                "Could not remove wire support at " + pos));
        wires.forEach(pos -> require(state(level, pos).is(Blocks.REDSTONE_WIRE), "Expected a wire at " + pos));
        attempt.unchanged().forEach(pos -> unchanged.put(pos, state(level, pos)));
        if (stage == Stage.UNLOADED) {
            checkCold(level);
        }
        var args = attempt.bounds();
        identify(args);
        try {
            pending = site.updateSelection(player, args);
        } catch (IllegalArgumentException | IllegalStateException denial) {
            pending = CompletableFuture.failedFuture(denial);
        }
    }

    private void verify(ServerLevel level, Stage stage) {
        if (stage.rejection != null) {
            try {
                throw new AssertionError("Expected " + stage.rejection + ", got " + pending.join());
            } catch (CompletionException failure) {
                var cause = failure.getCause();
                require((cause instanceof IllegalArgumentException || cause instanceof IllegalStateException)
                        && cause.getMessage() != null && cause.getMessage().contains(stage.rejection),
                        "Expected " + stage.rejection + ", got " + cause);
            }
        } else {
            var result = pending.join();
            require(!result.has("error") && !result.has("reread") && result.has("notified")
                    && result.get("notified").getAsInt() == attempt.notified(), "Unexpected receipt: " + result);
            var expected = new JsonArray();
            attempt.outside().forEach(pos -> expected.add(Values.point(pos)));
            var actual = result.getAsJsonArray("outsideChanges");
            require(actual == null ? expected.isEmpty() : expected.equals(actual),
                    "Unexpected outside changes: " + result);
            for (var pos : attempt.removed()) {
                require(state(level, pos).isAir(), "Update left wire at " + pos);
            }
        }
        unchanged.forEach((pos, original) -> require(state(level, pos) == original, "Update changed wire at " + pos));
    }

    private BlockBox unloadedEdge(ServerLevel level) {
        int origin = base.getX() >> 4;
        for (int chunkX = origin + 40; chunkX >= origin; chunkX--) {
            var witness = new BlockPos((chunkX << 4) + 8, base.getY(), base.getZ());
            var next = witness.east(8);
            if (level.getWorldBorder().isWithinBounds(next) && loaded(level, witness) != null
                    && loaded(level, next) == null) {
                edge = witness;
                cold = next;
                return BlockBox.of(edge, cold);
            }
        }
        throw new AssertionError("No loaded-to-unloaded chunk boundary east of the fixture");
    }

    private void checkCold(ServerLevel level) {
        require(loaded(level, cold) == null, "Update loaded the cold chunk at " + cold);
    }

    private void claim(ServerPlayer player, BlockBox area) {
        var args = new JsonObject();
        identify(args);
        var region = Values.box(area);
        region.addProperty("id", 1);
        var regions = new JsonArray();
        regions.add(region);
        args.add("regions", regions);
        site.claimSelection(player, args);
    }

    private void identify(JsonObject args) {
        args.addProperty("task", task.toString());
        args.addProperty("conversation", conversation.toString());
    }

    private void install(ServerLevel level, ServerPlayer player, BlockPos hidden, BlockPos readOnly) {
        var args = new JsonObject();
        args.add("private", mask(hidden));
        args.add("read_only", mask(readOnly));
        SelectionAccess.install(level, player.getUUID(), args);
        site.restrict(SelectionAccess.current(level));
    }

    private static JsonArray mask(BlockPos pos) {
        var boxes = new JsonArray();
        if (pos != null) {
            boxes.add(Values.box(BlockBox.of(pos)));
        }
        return boxes;
    }

    private void place(ServerLevel level, BlockPos pos, Block block) {
        var previous = state(level, pos);
        require(previous.isAir(), "Occupied wire fixture at " + pos);
        originals.put(pos, previous);
        require(level.setBlock(pos, block.defaultBlockState(), FLAGS), "Could not place fixture at " + pos);
    }

    private void reset(ServerLevel level, ServerPlayer player) {
        if (masked) {
            install(level, player, null, null);
            masked = false;
        }
        originals.forEach((pos, original) -> {
            var chunk = loaded(level, pos);
            if (chunk != null && chunk.getBlockState(pos) != original) {
                require(level.setBlock(pos, original, FLAGS), "Could not restore fixture at " + pos);
            }
        });
        originals.clear();
        unchanged.clear();
    }

    private static net.minecraft.world.level.chunk.LevelChunk loaded(ServerLevel level, BlockPos pos) {
        return level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
    }

    private static BlockState state(ServerLevel level, BlockPos pos) {
        var chunk = loaded(level, pos);
        require(chunk != null, "No loaded fixture chunk at " + pos);
        return chunk.getBlockState(pos);
    }

    private static JsonObject box(BlockPos min, BlockPos max) {
        return Values.box(BlockBox.of(min, max));
    }

    private static JsonObject point(BlockPos pos) {
        var args = new JsonObject();
        args.add("at", Values.point(pos));
        return args;
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
