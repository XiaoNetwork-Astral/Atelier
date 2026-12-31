package me.bluefunny.atelier.server;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

import com.google.gson.JsonObject;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.ButtonBlock;
import net.minecraft.world.level.block.LeverBlock;

import me.bluefunny.atelier.protocol.Values;

/** Parse everything before the first frame. A pause keeps the frame number and all future inputs. */
final class ScratchInput {
    // A bad route or an entity without a spawn factory only invalidates this request.
    static final class Invalid extends IllegalArgumentException {
        Invalid(String message) {
            super(message);
        }
    }

    private record Action(BlockPos pos, String kind, BiConsumer<ServerLevel, BlockPos> apply) {
    }

    private final Set<BlockPos> starts = new LinkedHashSet<>();
    private final Map<Integer, List<Action>> actions = new HashMap<>();

    ScratchInput(JsonObject args, BlockBox box, int ticks) {
        if (args.has("press")) {
            var pos = Values.point(args, "press");
            add(0, box, pos, "script interaction", (world, p) -> use(world, p, Direction.UP, ItemStack.EMPTY));
        }

        if (args.has("presses")) {
            for (var value : args.getAsJsonArray("presses")) {
                var action = value.getAsJsonObject();
                var face = Direction.byName(Values.text(action, "face", "up"));
                if (face == null) {
                    throw new IllegalArgumentException("Expected a valid block face");
                }

                var held = action.has("item") ? stack(action) : ItemStack.EMPTY;
                add(Values.integer(action, "tick", 0, 0, ticks - 1), box, Values.point(action, "at"),
                        "script interaction", (world, p) -> use(world, p, face, held));
            }
        }

        if (args.has("entities")) {
            for (var value : args.getAsJsonArray("entities")) {
                var action = value.getAsJsonObject();
                var pos = Values.point(action, "at");
                int frame = Values.integer(action, "tick", 0, 0, ticks - 1);
                if (action.has("item") == action.has("type")) {
                    throw new IllegalArgumentException("Choose one item stack or an entity type");
                }
                if (action.has("item")) {
                    var item = stack(action);
                    add(frame, box, pos, "script item spawn", (world, p) -> world.addFreshEntity(
                            new ItemEntity(world, p.getX() + .5, p.getY() + .25, p.getZ() + .5, item, 0, 0, 0)));
                } else {
                    var type = BuiltInRegistries.ENTITY_TYPE.getOptional(Identifier.parse(
                            Values.required(action, "type")))
                            .orElseThrow(() -> new IllegalArgumentException("Unknown entity type"));
                    add(frame, box, pos, "script entity spawn", (world, p) -> {
                        var entity = type.create(world, EntitySpawnReason.COMMAND);
                        if (entity == null) {
                            throw new Invalid("Entity cannot be created from its type alone");
                        }

                        entity.setPos(p.getX() + .5, p.getY(), p.getZ() + .5);
                        world.addFreshEntity(entity);
                    });
                }
            }
        }
    }

    private static ItemStack stack(JsonObject action) {
        var item = BuiltInRegistries.ITEM.getOptional(Identifier.parse(Values.required(action, "item")))
                .orElseThrow(() -> new IllegalArgumentException("Unknown item"));
        var stack = new ItemStack(item);
        stack.setCount(Values.integer(action, "count", 1, 1, stack.getMaxStackSize()));
        return stack;
    }

    private static void use(ServerLevel world, BlockPos p, Direction face, ItemStack held) {
        var state = world.getBlockState(p);
        if (held.isEmpty() && state.getBlock() instanceof ButtonBlock button) {
            if (!state.getValue(ButtonBlock.POWERED)) {
                button.press(state, world, p, null);
            }
        } else if (held.isEmpty() && state.getBlock() instanceof LeverBlock lever) {
            lever.pull(state, world, p, null);
        } else {
            ScratchPlayers.interact(world, p, face, held);
        }
    }

    private void add(int tick, BlockBox box, BlockPos pos, String kind, BiConsumer<ServerLevel, BlockPos> action) {
        if (!box.contains(pos)) {
            throw new IllegalArgumentException("Interaction or spawn outside the scratch area");
        }
        starts.add(pos);
        actions.computeIfAbsent(tick, key -> new ArrayList<>()).add(new Action(pos, kind, action));
    }

    void prepare(Consumer<BlockPos> hold) {
        starts.forEach(hold);
    }

    void apply(ScratchTrial trial, int frame) {
        var scheduled = actions.get(frame);
        if (scheduled == null) {
            return;
        }
        for (var action : scheduled) {
            var pos = trial.base.offset(action.pos());
            if (!trial.beginCallback(pos, action.kind())) {
                return;
            }
            action.apply().accept(trial.world, pos);
            if (!trial.endCallback()) {
                return;
            }
        }
    }
}
