package me.bluefunny.atelier.survey;

import com.google.gson.JsonObject;

import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

/** One descending scan. Only a first hit above the first unread cell establishes a height. */
final class ColumnProfile {
    static final String DEFINITION = "Top includes all non-air blocks. Canopy is leaves. Water is a water block. Ground excludes air, fluids, leaves and logs and may include roofs or vegetation. Heights are clipped to the survey bounds.";
    Integer top;
    Integer canopy;
    Integer water;
    Integer ground;
    boolean missing;

    boolean visible() {
        return top == null && !missing;
    }

    boolean unknown(Integer height) {
        return height == null && missing;
    }

    void visit(int y, BlockState state) {
        if (state == null) {
            missing = true;
            return;
        }
        if (missing || state.isAir()) {
            return;
        }
        if (top == null) {
            top = y;
        }

        if (state.is(BlockTags.LEAVES)) {
            if (canopy == null) {
                canopy = y;
            }
        } else if (state.is(Blocks.WATER)) {
            if (water == null) {
                water = y;
            }
        } else if (ground == null && !state.is(BlockTags.LOGS) && state.getFluidState().isEmpty()) {
            ground = y;
        }
    }

    static final class Summary {
        private final Range top = new Range();
        private final Range canopy = new Range();
        private final Range water = new Range();
        private final Range ground = new Range();

        void add(ColumnProfile c) {
            top.include(c.top, c.missing);
            canopy.include(c.canopy, c.missing);
            water.include(c.water, c.missing);
            ground.include(c.ground, c.missing);
        }

        JsonObject json() {
            JsonObject terrain = new JsonObject();
            terrain.add("topY", top.json());
            terrain.add("canopyY", canopy.json());
            terrain.add("waterSurfaceY", water.json());
            terrain.add("groundY", ground.json());
            terrain.addProperty("definition", DEFINITION);
            return terrain;
        }
    }

    private static final class Range {
        private int count;
        private int unknown;
        private Integer min;
        private Integer max;

        void include(Integer y, boolean missing) {
            if (y != null) {
                count++;
                if (min == null || min > y) {
                    min = y;
                }

                if (max == null || max < y) {
                    max = y;
                }
            } else if (missing) {
                unknown++;
            }
        }

        JsonObject json() {
            var out = new JsonObject();
            out.addProperty("measuredColumns", count);
            out.addProperty("unknownColumns", unknown);
            out.addProperty("min", min);
            out.addProperty("max", max);
            return out;
        }
    }
}
