package me.bluefunny.atelier.server;

import java.util.function.Function;

import com.google.gson.JsonObject;

import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockBox;
import net.minecraft.world.level.block.state.BlockState;

import me.bluefunny.atelier.protocol.PonderData;
import me.bluefunny.atelier.protocol.Values;

/** Validated static frames retained independently of the edits made to the current draft. */
final class PonderLesson {
    private final String item;
    private final int scene;
    private final BlockState[] palette;
    private final int[][] frames;

    private PonderLesson(String item, int scene, BlockState[] palette, int[][] frames) {
        this.item = item;
        this.scene = scene;
        this.palette = palette;
        this.frames = frames;
    }

    static PonderLesson read(JsonObject args, BlockBox box, Function<String, BlockState> parseState) {
        String item = PonderData.item(args).toString();
        int scene = Values.integer(args, "scene", 1, 1, Integer.MAX_VALUE);
        var lesson = args.get("lesson");
        PonderData.validate(lesson);
        var payload = lesson.getAsJsonObject();
        var states = payload.getAsJsonArray("palette");
        var palette = new BlockState[states.size()];
        for (int i = 0; i < palette.length; i++) {
            String specification = states.get(i).getAsString();
            BlockState state;
            try {
                state = parseState.apply(specification);
            } catch (IllegalArgumentException invalid) {
                throw new IllegalArgumentException("Invalid block state in Ponder lesson");
            }
            // A recording must specify the exact state, not depend on the parser's defaults.
            if (state.isAir() || !BlockStateParser.serialize(state).equals(specification)) {
                throw new IllegalArgumentException("Ponder lesson requires canonical non-air block states");
            }
            palette[i] = state;
        }

        var encodedFrames = payload.getAsJsonArray("frames");
        var frames = new int[encodedFrames.size()][];
        for (int i = 0; i < frames.length; i++) {
            var encoded = encodedFrames.get(i).getAsJsonArray();
            var frame = new int[encoded.size()];
            for (int j = 0; j < frame.length; j++) {
                int cell = encoded.get(j).getAsInt();
                if (!box.contains(PonderData.position(cell))) {
                    throw new IllegalArgumentException("Ponder lesson does not fit in the scratch area");
                }
                frame[j] = cell;
            }
            frames[i] = frame;
        }
        return new PonderLesson(item, scene, palette, frames);
    }

    int steps() {
        return frames.length;
    }

    ScratchCells<BlockState> design(BlockBox box, int step) {
        var result = new ScratchCells<BlockState>(box);
        for (int cell : frames[step - 1]) {
            result.put(PonderData.position(cell), palette[PonderData.index(cell)]);
        }
        return result;
    }

    JsonObject info(int step) {
        var result = new JsonObject();
        result.addProperty("item", item);
        result.addProperty("scene", scene);
        result.addProperty("step", step);
        result.addProperty("steps", steps());
        return result;
    }
}
