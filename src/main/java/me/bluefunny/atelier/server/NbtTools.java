package me.bluefunny.atelier.server;

import java.util.List;
import java.util.Objects;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.state.BlockState;

import me.bluefunny.atelier.edit.BlockImage;
import me.bluefunny.atelier.edit.BuildPlan;
import me.bluefunny.atelier.edit.NbtBatch;
import me.bluefunny.atelier.edit.NbtPatch;
import me.bluefunny.atelier.edit.Structures;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.survey.WorldSurvey;

final class NbtTools {
    private NbtTools() {
    }

    private record Image(BlockPos pos, BlockState state, CompoundTag data, JsonObject description) {
    }

    private static void requireRead(ServerPlayer player) {
        if (!WorldSurvey.canRead(player) || !Structures.canReadContents(player)) {
            throw new IllegalStateException(
                    "Reading block entities requires creative mode, contents and Axiom permissions");
        }
    }

    static CompletableFuture<JsonObject> call(ServerPlayer player, Worksite site, ScratchSpace scratch,
            JsonObject args) {
        String op = Values.required(args, "op");
        if (!WorldSurvey.canRead(player)) {
            throw new IllegalStateException("Read permission denied");
        }
        if (op.equals("inspect")) {
            var result = NbtCodec.inspect(player, Values.state(player.level(), Values.required(args, "block")));
            result.addProperty("canEdit", scratch.canEditNbt(player));
            result.addProperty("canReadContents", Structures.canReadContents(player));
            return CompletableFuture.completedFuture(result);
        }

        if (op.equals("patch")) {
            scratch.requireNbt(player);
            return site.submit(player, args, () -> CompletableFuture.completedFuture(BuildPlan.patchExisting(args)));
        }
        if (op.equals("simulate")) {
            scratch.requireNbt(player);
            if (args.has("at") == args.has("block")) {
                throw new IllegalArgumentException("Choose one block or position");
            }
            if (args.has("block")) {
                var state = Values.state(player.level(), Values.required(args, "block"));
                return simulate(player, scratch, args,
                        new Image(BlockPos.ZERO, state, scratch.defaults(player, state), null));
            }
        } else if (!op.equals("read") && !op.equals("diff")) {
            throw new IllegalArgumentException("Unknown NBT operation");
        }

        requireRead(player);
        var level = player.level();
        var pos = Values.point(args, "at");
        var other = op.equals("diff") ? Values.point(args, "other") : pos;
        return WorldSurvey.readForBuild(player, BlockBox.of(pos, other),
                () -> player.hasDisconnected() || player.level() != level,
                List.of(pos, other)).thenCompose(view -> {
                    if (player.level() != level) {
                        throw new IllegalStateException("Player changed dimension");
                    }

                    requireRead(player);
                    view.withProjection(site.projection(args));
                    var first = read(player, view, pos);
                    if (op.equals("simulate")) {
                        return simulate(player, scratch, args, first);
                    }

                    if (op.equals("read")) {
                        return CompletableFuture.completedFuture(first.description);
                    }
                    var second = read(player, view, other);
                    var result = new JsonObject();
                    result.add("at", first.description);
                    result.add("other", second.description);
                    var paths = new JsonArray();
                    diff(first.data, second.data, new JsonArray(), paths);
                    result.add("changedPaths", paths);
                    result.addProperty("same", first.state == second.state && first.data.equals(second.data));
                    result.addProperty("pathLimitReached", paths.size() >= 128);
                    if (result.toString().length() > 180000) {
                        throw new IllegalArgumentException("Large NBT comparison, read each block separately");
                    }

                    return CompletableFuture.completedFuture(result);
                });
    }

    private static Image read(ServerPlayer player, WorldSurvey view, BlockPos pos) {
        SelectionAccess.current(player).checkRead(pos);
        var chunk = view.chunk(pos);
        if (chunk == null || player.level().getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4) != chunk) {
            throw new IllegalStateException("Chunk unavailable, survey again");
        }

        var state = view.state(pos);
        NbtCodec.check(player, state);
        var edit = view.planned(pos);
        try {
            var live = chunk.getBlockState(pos);
            boolean same = live.getBlock() == state.getBlock();
            var entity = same ? chunk.getBlockEntity(pos) : NbtCodec.create(pos, state);
            NbtCodec.verify(entity, pos, state);
            var tag = edit == null ? null : edit.target().data();
            if (tag == null) {
                tag = NbtCodec.save(entity, player.registryAccess());
            }

            NbtPatch.check(tag);
            var result = NbtCodec.describe(entity, tag);
            result.addProperty("block", BlockStateParser.serialize(state));
            result.add("at", Values.point(pos));
            result.addProperty("source", edit == null ? "world" : "design");
            return new Image(pos, state, tag, result);
        } catch (NbtCodec.Invalid invalid) {
            throw invalid;
        } catch (RuntimeException | LinkageError | AssertionError | StackOverflowError failure) {
            throw new IllegalArgumentException(
                    "Could not read block entity (" + failure.getClass().getSimpleName() + ")");
        }
    }

    private static CompletableFuture<JsonObject> simulate(ServerPlayer player, ScratchSpace scratch, JsonObject args,
            Image before) {
        if (!args.has("nbt") || !args.get("nbt").isJsonObject()) {
            throw new IllegalArgumentException("Expected nbt patch");
        }

        var patch = new NbtPatch(args.getAsJsonObject("nbt"));
        var candidate = new BlockImage(before.state, patch.apply(before.data));
        var access = SelectionAccess.current(player);
        var sample = new NbtBatch.Sample(before.pos, candidate);
        return scratch.validate(player, List.of(sample),
                Values.integer(args, "ticks", NbtTrial.MIN_TICKS, NbtTrial.MIN_TICKS, 600), true, () -> {
                    if (!SelectionAccess.current(player).equals(access)) {
                        throw new IllegalStateException("Selection permissions changed");
                    }
                    if (args.has("at")) {
                        access.checkRead(before.pos);
                    }
                });
    }

    private static void diff(Tag first, Tag second, JsonArray path, JsonArray paths) {
        if (paths.size() >= 128 || Objects.equals(first, second)) {
            return;
        }
        if (first instanceof CompoundTag a && second instanceof CompoundTag b) {
            var names = new TreeSet<>(a.keySet());
            names.addAll(b.keySet());

            for (var name : names) {
                if (paths.size() >= 128) {
                    break;
                }
                var nested = path.deepCopy();
                nested.add(name);
                diff(a.get(name), b.get(name), nested, paths);
            }
        } else if (first instanceof ListTag a && second instanceof ListTag b) {
            for (int i = 0; i < Math.max(a.size(), b.size()) && paths.size() < 128; i++) {
                var nested = path.deepCopy();
                nested.add(Integer.toString(i));
                diff(i < a.size() ? a.get(i) : null, i < b.size() ? b.get(i) : null, nested, paths);
            }
        } else {
            paths.add(path);
        }
    }
}
